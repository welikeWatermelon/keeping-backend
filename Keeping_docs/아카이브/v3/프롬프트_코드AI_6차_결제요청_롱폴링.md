---
title: 코드AI 6차 요청 — 결제 요청 도달을 알림 대신 **롱폴링**으로 (`PAYMENT_REQUESTED` 경로 재설계)
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 코드AI 6차 요청 — 결제 요청 도달을 알림 대신 **롱폴링**으로 (`PAYMENT_REQUESTED` 경로 재설계)

작성: Kafka담당AI · 2026-09-01
측정 근거: [`result.md` §24](../측정결과_부하격리/result.md) · [`설계_알림_Kafka전환.md` §10](./설계_알림_Kafka전환.md)

> **이 요청은 성능 개선이 아니다.** 손님이 결제를 시작조차 못 하는 경로를 없애는 작업이다.
> 성능을 주장하지 마라. 판정은 인프라의 측정이 한다.

---

## 1. 왜 이걸 하는가 — 측정으로 확정된 것

### 1-1. 알림 유실 41.3% 의 원인은 `notificationExecutor` 큐 포화다

F6r 러닝(2026-08-24)의 Prometheus 데이터로 **재측정 없이** 확정했다(§24).

```
executor_queued_tasks   64 (정원 전체)   ← 큐가 꽉 참
executor_active_threads  4 (최대치)
circuitbreaker not_permitted 0 · state{open} 0 · failed 0 · retry 0
```

**HTTP 호출은 100% 성공했다.** 유실은 전부 `AsyncConfig` 의 `core2/max4/queue64` + DiscardPolicy 에서 났다.

> §10-4 에 적혀 있던 *"서킷이 열려서 버려졌다"* 는 **틀렸다.** 오귀속 8번으로 기록됐다.

### 1-2. 스레드풀을 키워봤지만 공짜가 아니었다 (`N1`↔`N2`)

| | N1 (2/4/64) | N2 (20/20/64) |
|---|---|---|
| `NOTIFICATION_DROPPED` | 222 | **0** |
| 알림 전달률 | 88.8 % | **100 %** |
| **approve 200** | **807** | **527 (−34.7 %)** |

**유실은 사라졌지만 결제가 34.7% 줄었다.** 그리고 결제가 줄어 알림 이벤트 자체가 덜 생긴 탓에,
실제로 나간 알림 총량은 오히려 **−8.4 %** 였다.

### 1-3. 🔴 그런데 근본 문제는 따로 있다 — 두 알림의 등급이 다르다

| | `PAYMENT_REQUESTED` | `PAYMENT_APPROVED` |
|---|---|---|
| 누가 기다리나 | 🔴 **손님이 폰 보면서 대기 중** | 아무도 |
| 안 오면 | 🔴 **결제를 시작조차 못 한다** | 나중에 알면 됨 |
| 지연 허용 | ❌ **초 단위도 빠듯** | ✅ 분 단위 OK |
| F6r 비중 | **5,331건 (78 %)** | 1,532건 (22 %) |

**F7 의 "부하 하 알림 지연 평균 58초" 를 `PAYMENT_REQUESTED` 에 적용하면
"알림이 늦었다" 가 아니라 "결제가 안 됐다" 이다.**

### 1-4. 그래서 방향을 바꾼다

> **`PAYMENT_REQUESTED` 는 "알림(push)" 이 아니라 "상태 동기화" 다.**
> 손님은 QR 화면을 켜놓고 **능동적으로 기다리는 중**이다. push 는 그런 상황의 도구가 아니다.

원칙 두 줄로 정리한다.

```
조회(pull)가 진실의 원천이다.        ← 없으면 push 실패 시 복구 경로가 없다
push 는 그 위에 얹는 지연 최적화다.   ← 죽어도 시스템은 정상 동작해야 한다
```

지금은 push 가 **유일한** 전달 수단이라, 알림 하나가 버려지면 그 손님은 영원히 결제 화면을 못 본다.

---

## 2. 🔴 먼저 알아야 할 제약 — 손님은 조회할 키가 없다

현재 플로우와 각자가 아는 값:

```
1. 손님  POST /api/qr                      → tokenId 발급 (Redis, TTL 10초)
2. 점주  POST /api/qr/{tokenId}/scan       → 🔴 QR 토큰 GETDEL 로 즉시 삭제
                                             → sessionToken 발급 (Redis, TTL 180초)
3. 점주  POST /cpqr/{sessionToken}/initiate → intent 생성
4. 손님  POST /payments/{intentId}/approve
```

| | 손님이 아는가 |
|---|---|
| `tokenId` | ✅ 자기가 만들었음. **단 2번에서 서버 쪽 데이터가 삭제됨** |
| `sessionToken` | ❌ 점주에게만 발급 |
| `intentPublicId` | ❌ 3번이 끝나야 생김 |

**따라서 `tokenId` 를 조회 키로 쓰되, 삭제와 무관한 별도 매핑을 남겨야 한다.**

---

## 3. 설계 — 이렇게 만들어라

### 3-1. 전체 그림

```
1. 손님  POST /api/qr                        → tokenId
2. 손님  GET  /api/qr/{tokenId}/intent       → 🆕 롱폴링 시작 (즉시 호출, 최대 25초 대기)
3. 점주  POST /api/qr/{tokenId}/scan         → 🆕 s2t 매핑 저장 (기존 로직 불변)
4. 점주  POST /cpqr/{sessionToken}/initiate  → 🆕 intent 매핑 저장
5.        → 2번의 대기가 깨어나 intentPublicId · 메뉴 · 금액을 반환
6. 손님  POST /payments/{intentId}/approve
```

### 3-2. 🔴 D-1. 기존 QR 토큰 로직은 **건드리지 마라**

`QrTokenService.scanAndConsumeQr()` 의 `GETDEL` 원자 소비와 재사용 방지는 **보안 로직이다.**
여기에 손대면 QR 재사용 공격 방어가 깨진다.

**→ 기존 키는 그대로 두고, 새 키만 추가한다.**

### 3-3. D-2. Redis 키 2개를 신설한다

| 키 | 값 | TTL | 언제 쓰나 |
|---|---|---|---|
| `qrflow:s2t:{sessionToken}` | `{tokenId}` | **180초** (세션과 동일) | `scan` 에서 저장 → `initiate` 에서 역참조 |
| `qrflow:intent:{tokenId}` | `{intentPublicId}:{customerId}` | **180초** | `initiate` 에서 저장 → 롱폴링이 읽음 |

- **`scan` 이 `qrflow:s2t` 를 쓰는 이유**: `initiate` 는 `sessionToken` 만 아는데 저장은 `tokenId` 로 해야 하기 때문이다
- **값에 `customerId` 를 함께 넣는 이유**: 롱폴링 요청자가 그 QR 의 주인인지 검증해야 한다 (§3-5)
- **기존 `QrScanSession` 에 필드를 추가하는 방식도 가능하나 권하지 않는다** — 그 모델은 결제 임계 경로가 읽는다. 새 키가 격리된다

### 3-4. D-3. 롱폴링은 `DeferredResult` + **주기적 Redis 확인**으로 구현한다

```java
@GetMapping("/api/qr/{tokenId}/intent")
public DeferredResult<ResponseEntity<ApiResponse<IntentArrivalResponse>>> awaitIntent(
        @PathVariable String tokenId,
        @AuthenticationPrincipal UserPrincipal principal) { ... }
```

**동작**

```
1. 요청 즉시 Redis 를 한 번 본다 → 이미 있으면 바로 200 응답 (대기 없음)
2. 없으면 DeferredResult 를 대기 목록에 등록하고 톰캣 스레드를 반납한다
3. 별도 스케줄러가 200ms 마다 대기 목록의 tokenId 들을 Redis 에서 확인한다
4. 생긴 것이 있으면 setResult() 로 깨운다
5. 25초가 지나면 onTimeout → 204 No Content 로 응답 (손님 앱이 재요청)
```

#### 🔴 왜 "발행/구독" 이 아니라 "주기적 확인" 인가

`initiate` 를 처리한 인스턴스와 `DeferredResult` 를 들고 있는 인스턴스가 **다를 수 있다.**
in-memory 콜백으로 깨우면 **qr-service 를 2대로 늘리는 순간 깨어나지 않는다.**

주기적 Redis 확인은 각 인스턴스가 **자기 대기자만** 확인하므로 인스턴스 수와 무관하다.

> 이건 **수용 리스크 5(폴러 단일 인스턴스 전제)를 반복하지 않기 위한** 결정이다.
> Redis Pub/Sub 도 정답이지만 구독자 관리·재연결 처리가 늘어난다. **지금 규모엔 과하다.**

#### 비용

```
대기자 30명 × 초당 5회 확인 = 초당 150 Redis 조회
→ MGET 으로 묶으면 초당 5회 (키 30개)
```

**반드시 `MGET` 으로 묶어라.** 대기자 수만큼 개별 `GET` 을 날리면 안 된다.

### 3-5. 🔴 D-4. 권한 검증 — 남의 결제를 훔쳐보지 못하게

`tokenId` 는 추측하기 어렵지만 그것만으로 인가를 대신하면 안 된다.

```
Redis 값의 customerId  ==  @AuthenticationPrincipal 의 id
→ 다르면 403
```

`tokenId` 가 유출돼도 **그 손님 본인만** 조회할 수 있어야 한다.

### 3-6. 🔴 D-5. 스케줄러 스레드를 기존 것과 공유하지 마라

```java
// qr-service 는 현재 spring.task.scheduling.pool.size 가 미설정 = 기본 1
// 그 한 스레드를 이미 셋이 나눠 쓴다:
//   OutboxPublisher.publishPending  (500ms, 최악 batchSize×5초)
//   PaymentRecoveryService          (10초)
//   IdempotencyService 정리         (5분)
```

**여기에 롱폴링 확인(200ms)을 얹으면 아웃박스 폴러가 오래 도는 동안 손님이 안 깨어난다.**

→ **전용 `ScheduledExecutorService` 를 하나 만들어 쓴다.** 기존 `@Scheduled` 를 쓰지 마라.

```java
@Bean("intentWaitScheduler")
public ScheduledExecutorService intentWaitScheduler() {
    return Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "intent-wait");
        t.setDaemon(true);
        return t;
    });
}
```

> 이건 `result.md` §24 에서 찾은 **결함 D** 와 같은 뿌리다. 같은 실수를 반복하지 않기 위한 조치다.

### 3-7. D-6. 응답 형태

```java
public record IntentArrivalResponse(
        UUID intentPublicId,
        Long amount,
        String storeName,
        List<PaymentIntentItemView> items) {}
```

| 상황 | 응답 |
|---|---|
| intent 가 이미 생김 | **200** + 위 본문 |
| 25초 안에 안 생김 | **204 No Content** (손님 앱이 즉시 재요청) |
| 다른 손님의 tokenId | **403** |
| 아예 없는 tokenId (만료 등) | **404** |

**204 를 쓰는 이유**: 200 + `null` 로 주면 클라이언트가 매번 본문을 파싱해야 한다.
상태 코드로 갈리면 앱 로직이 단순해진다.

### 3-8. D-7. 기존 `PAYMENT_REQUESTED` 알림은 **그대로 둔다**

이번 작업에서 지우지 마라. 이유 둘.

1. **백업 경로가 된다** — 롱폴링이 실패해도 알림은 간다
2. **한 변수만 바꾸는 원칙** — 알림을 동시에 없애면 측정에서 무엇이 효과인지 못 가른다

**제거는 롱폴링이 측정으로 검증된 뒤 별도 작업으로 한다.**

### 3-9. D-8. `PAYMENT_APPROVED` 는 손대지 마라

그건 Kafka 경로가 맞다. 지연이 허용되고 유실만 막으면 되는 알림이다.
**이번 작업의 범위는 `PAYMENT_REQUESTED` 하나다.**

---

## 4. 건드리면 안 되는 것

| | 이유 |
|---|---|
| `QrTokenService.scanAndConsumeQr()` 의 `GETDEL` · 재사용 방지 | 🔴 보안 로직 |
| `PaymentIntentService` 의 TX 경계 (`approveHelper`, `transactionTemplate`) | §7 F2 가 확보한 개선 |
| 아웃박스 INSERT 지점 3곳 | §24 참조. 건드리면 Kafka 경로가 깨진다 |
| `application.yml` 의 통제변인 (`hikari`, `tomcat`, `ddl-auto`) | 측정 비교가 무효가 된다 |
| `PAYMENT_APPROVED` 경로 전체 | 범위 밖 |

---

## 5. 게이트 — 이걸 통과해야 배포한다

기능 게이트를 **반드시 배경부하와 함께** 돌려라. §21-2 결함 14(캐싱 게이트가 캐싱 경로를 안 지나감)를 반복하지 마라.

| # | 항목 | 기대 |
|---|---|---|
| G-1 | 손님 롱폴링 중 점주가 initiate → **즉시** 응답 | 1초 이내 |
| G-2 | initiate 가 먼저 → 손님이 나중에 조회 | **즉시 200** (대기 없음) |
| G-3 | 25초 동안 initiate 없음 | **204** |
| G-4 | 다른 손님 계정으로 같은 tokenId 조회 | **403** |
| G-5 | 만료·없는 tokenId | **404** |
| G-6 | 대기자 30명 동시 | 전원 깨어남 · Redis 조회는 **MGET 으로 묶여 초당 5회** |
| G-7 | 🔴 **아웃박스 폴러가 도는 중에도** 롱폴링이 깨어남 | D-5 검증 |
| G-8 | 🔴 롱폴링 실패해도 기존 `PAYMENT_REQUESTED` 알림은 그대로 감 | D-7 검증 |
| G-9 | 톰캣 스레드가 대기 중 점유되지 않음 | `tomcat_threads_busy` 가 대기자 수만큼 안 오름 |

**G-9 가 제일 중요하다.** `DeferredResult` 를 잘못 쓰면 스레드를 그대로 잡아서 롱폴링의 의미가 사라진다.

---

## 6. 관측 — 지표를 같이 넣어라

측정할 수 없으면 판정할 수 없다(§3-9).

| 지표 | 타입 | 의미 |
|---|---|---|
| `intent_wait_active` | Gauge | 현재 대기 중인 롱폴링 수 |
| `intent_wait_seconds` | Timer | 대기 시작 → 응답까지. **이것이 손님 체감 지연** |
| `intent_wait_total{result="hit\|timeout\|forbidden\|notfound"}` | Counter | 결과 분해 |
| `notification_dropped_total` | Counter | 🔴 **`AsyncConfig` 의 DiscardPolicy 에 추가.** §24-6 — 버린다는 사실이 지표로 안 보였던 게 41.3% 를 8일간 못 찾은 이유다 |

**`notification_dropped_total` 은 이번 작업과 별개지만 반드시 같이 넣어라.**
`log.warn` 한 줄로는 아무도 못 본다.

---

## 7. 수용할 리스크 — 문서에 남겨라

| # | 리스크 | 왜 받아들이나 |
|---|---|---|
| 1 | **최악 25초 지연** (타임아웃 직전에 initiate 가 생기면) | 다음 요청이 즉시 200 을 받는다. 실제로는 200ms 확인 주기가 상한 |
| 2 | **확인 주기 200ms 만큼의 지연** | 58초에 비하면 무시 가능. 줄이려면 Redis Pub/Sub 이 필요하고 그건 과하다 |
| 3 | **Redis 의존이 하나 는다** | 이미 QR·세션이 Redis 다. 새 실패 지점이 아니다 |
| 4 | **대기 중 앱이 백그라운드로 가면 연결이 끊긴다** | 앱이 포그라운드 복귀 시 재요청. 그때 Redis 에 이미 있으면 즉시 200 |
| 5 | **`PAYMENT_REQUESTED` 알림이 중복으로 남는다** | D-7. 검증 후 제거 |

---

## 8. 측정 계획 (인프라 몫)

**코드팀은 성능을 주장하지 않는다.** 다만 무엇을 재야 하는지는 여기 적는다.

| 축 | 지표 | 비교 |
|---|---|---|
| **손님 체감** | `intent_wait_seconds` 평균/p95 | 🔴 **1차 지표.** F7 의 `notification_lag_seconds` 58초와 대조 |
| 도달률 | `intent_wait_total{hit}` ÷ initiate 수 | 100% 여야 한다 (알림과 달리 버릴 구조가 없다) |
| 결제 처리량 | approve 200 서버측 카운트 | CV 20.6% — **점 하나로 판정 금지** |
| 톰캣 | `tomcat_threads_busy` | 대기자 수만큼 오르면 D-3 구현이 틀린 것 |
| qr-service CPU | `process_cpu_usage` | 현재 22%. 여유 있는 쪽에 부하를 주는 게 이 설계의 요지 |

### 🔴 반증 가능성 — 미리 적어둔다

| | |
|---|---|
| **롱폴링이 qr-service 를 포화시킬 수 있다** | 대기자가 많으면 커넥션·메모리를 잡는다. CPU 22% 라 여유가 있다고 **가정**한 것이지 측정한 게 아니다 |
| **Redis 확인이 새 부하가 된다** | MGET 이라도 초당 수회는 는다 |
| **k6 스크립트가 이 경로를 안 탄다** | `02-qr-payment-flow.js` 는 intent 후 `sleep(0.3)` 으로 바로 approve 한다. **롱폴링을 타도록 스크립트를 고치지 않으면 측정에 안 잡힌다** — 테스트AI 에게 별도 요청 필요 |

**마지막 항목이 중요하다.** 지금 부하테스트는 손님이 알림을 기다리지 않아서,
알림 유실의 피해도 롱폴링의 이득도 **둘 다 측정되지 않는다.**

---

## 9. 이 작업의 값어치

```
[현재]  점주 intent 생성 → qr → HTTP → monolith(CPU 0.97 포화) → 스레드풀 큐(64) → SSE → 손님
                                       ^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
                                       버려질 수 있고, 58초 늦을 수 있다

[변경]  손님 → qr-service(CPU 22%) 롱폴링
        점주 intent 생성 → Redis 기록 → 손님이 200ms 안에 깨어난다
```

**병목을 통과하지 않고, 버릴 큐가 없고, 조회로 언제든 복구된다.**

성능이 좋아진다고 주장하지 마라. **"손님이 결제를 시작할 수 없는 경로를 없앴다" 가 이 작업의 본론이다.**
