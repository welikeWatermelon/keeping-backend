---
title: 프롬프트 — 코드AI 7차 · 롱폴링 반려 수정 (세트 #67)
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 프롬프트 — 코드AI 7차 · 롱폴링 반려 수정 (세트 #67)

작성: 2026-09-01 · 작성자: Kafka 담당
대상: `#60~#66` 롱폴링 구현 (GET `/api/qr/{tokenId}/intent`)
판정: **조건부 반려.** 설계 의도와 절대 제약 3가지는 지켜졌다. 정확성 결함 2건이
막고 있고, 측정 결함 3건 때문에 지금 상태로는 이 변경이 좋아졌는지 나빠졌는지
**판정할 방법이 없다.**

---

## 0. 먼저 읽어라 — 이 프로젝트의 규칙

1. **성능이 좋아졌다고 코드로 주장하지 마라. 판정은 측정이 한다.**
   주석·커밋 메시지·문서 어디에도 "빨라진다 / 개선된다 / 부하가 준다" 를 쓰지 마라.
   지금까지 코드팀 성능 주장이 측정으로 뒤집힌 사례가 3건이다.
   쓸 수 있는 건 "무엇을 바꿨다" 와 "무엇을 측정하면 판정된다" 뿐이다.
2. **통제변인이 코드에 박히면 안 된다.** 켜고 끄는 프로퍼티 없이 동작을 바꾸면
   같은 jar 로 A/B 를 못 돌린다. 이건 결함 12(`.env` 를 고쳐도 컨테이너에
   전달 안 되던 건)와 같은 계열의 사고다.
3. **아래 3가지는 이번에도 절대 건드리지 마라.**
   - `QrTokenService.scanAndConsumeQr()` 의 GETDEL 원자성
   - `PaymentIntentService.initiate()` 의 `@Transactional` 경계
   - 기존 `PAYMENT_REQUESTED` 알림 발행 블록 (지우지도, 조건부로 만들지도 마라)
4. 사실이 아닌 주석을 쓰지 마라. 아래 P1-1 이 실제로 그 사고다.

---

## 1. 【P0-1】 waiter 맵 삭제가 값 조건부가 아니다 — 재시도 시 영구 굶김

### 위치

`qr-service/src/main/java/com/ssafy/keeping/qr/domain/intent/service/IntentWaitRegistry.java`
→ `register()`

### 현재 코드

```java
result.onCompletion(() -> {
    waiters.remove(tokenId);              // 값 조건 없음
    activeWaiterCount.decrementAndGet();  // 무조건 감소
});

waiters.put(tokenId, new WaiterEntry(result, expectedCustomerId));
activeWaiterCount.incrementAndGet();
```

### 왜 결함인가

`waiters` 는 `tokenId` 하나를 키로 쓴다. 그런데 이 엔드포인트는
**25초 타임아웃 후 손님이 재요청하는 것을 전제로** 설계됐다(204 → 재시도).

| 시각 | 사건 |
|---|---|
| t=25.0s | 구 DeferredResult 타임아웃 → 204 응답 기록 시작 |
| t=25.0s | 손님 클라이언트가 즉시 재요청 → `waiters.put(tokenId, 신규엔트리)` |
| t=25.0s+ε | 구 결과의 `onCompletion` 발화 → `waiters.remove(tokenId)` → **신규 엔트리가 지워진다** |

지워지면 push 경로(`resolve()`)는 `entry == null` 로 no-op 하고,
poll 경로도 `waiters.keySet()` 에 없어서 못 찾는다.
Redis 에 intent 가 이미 있는데도 손님은 25초를 또 기다리고 다시 204 를 받는다.
재시도 타이밍이 계속 겹치면 계속 굶는다.

부작용 하나 더: `activeWaiterCount` 가 무조건 감소하므로 `intent_wait_active`
게이지가 **음수로 흘러내린다.** 지표 5종 중 하나가 거짓값을 낸다.

### 요구 수정

```java
public void register(
        String tokenId,
        DeferredResult<ResponseEntity<ApiResponse<IntentArrivalResponse>>> result,
        Long expectedCustomerId) {

    WaiterEntry entry = new WaiterEntry(result, expectedCustomerId);

    // 내가 넣은 그 엔트리일 때만 지운다 (ConcurrentHashMap 2-arg remove)
    result.onCompletion(() -> {
        if (waiters.remove(tokenId, entry)) {
            activeWaiterCount.decrementAndGet();
        }
    });
    result.onTimeout(() -> waitTimeoutCounter.increment());

    WaiterEntry prev = waiters.put(tokenId, entry);
    if (prev == null) {
        activeWaiterCount.incrementAndGet();
    }
    waitRegisteredCounter.increment();
    ...
}
```

- `WaiterEntry` 는 record 이고 `DeferredResult` 는 `equals` 를 재정의하지 않으므로
  동일성 비교가 그대로 먹는다. record 정의를 바꾸지 마라.
- `resolve()` / `resolveFromDb()` 안의 `waiters.remove(tokenId)` (403 경로)도
  같은 이유로 `waiters.remove(tokenId, entry)` 로 바꿔라.

### 검증 (단위 테스트 추가)

- `IntentWaitRegistryTest` 에 케이스 추가:
  1. tokenId=T 로 register → 그 result 를 타임아웃시킴
  2. **타임아웃 처리 도중** tokenId=T 로 다시 register (신규 result)
  3. 구 result 의 onCompletion 발화
  4. `resolve(T, ...)` 호출 → **신규 result 가 200 으로 해소되어야 한다**
  5. `activeWaiters() == 0`, 게이지 값이 음수가 아닐 것

---

## 2. 【P0-2】 켜고 끌 프로퍼티가 없다 — 측정 자체가 불가능

### 확인된 사실

`grep -rn "intent.wait\|intent-wait\|long-poll" src/main/resources/ src/main/java/.../config/`
→ 프로퍼티가 **하나도 없다.**

이 프로젝트의 나머지 경로는 전부 게이트가 있다:
`payment.notification.transport` · `payment.outbox.enabled` ·
`notification.kafka.consumer.enabled` · `notification.executor.core-size`.

게이트가 없으면 **같은 jar 로 OFF/ON 러닝을 못 돌린다.**
못 돌리면 이 변경의 효과는 영원히 미상으로 남는다.

### 요구 수정

#### (a) 프로퍼티 3종 신설

`application.yml` 에 추가 (기본값 주의 — **기본은 꺼짐**):

```yaml
qr:
  intent-wait:
    enabled: ${QR_INTENT_WAIT_ENABLED:false}
    timeout-ms: ${QR_INTENT_WAIT_TIMEOUT_MS:25000}
    poll-interval-ms: ${QR_INTENT_WAIT_POLL_INTERVAL_MS:200}
```

25000 과 200 이 옳은 값이라는 근거는 아직 없다. 측정하려면 밖에서 바꿀 수 있어야 한다.

#### (b) 게이트 적용

- `IntentWaitRegistry` · `QrFlowIntentReadyListener` ·
  `intentWaitScheduler` Bean → `@ConditionalOnProperty(name="qr.intent-wait.enabled", havingValue="true")`
  (**클래스 전체에 건다.** "다음 어노테이션만 끈다" 가 아니다.)
- `QrController` 는 필드가 `IntentWaitRegistry` 를 강제 주입하므로
  `ObjectProvider<IntentWaitRegistry>` 또는 `@Autowired(required=false)` 로 받고,
  **꺼져 있으면 엔드포인트는 404 를 즉시 반환**하라. 앱이 뜨지 않으면 안 된다.
- `@PostConstruct startPoller()` 는 게이트가 꺼지면 클래스 자체가 안 뜨므로 자동 해결.

#### (c) compose 전달 — 이게 빠지면 `.env` 를 고쳐도 안 먹는다

`backend/deploy/all-in-one/docker-compose.yml` **과**
`backend/deploy/qr-service/docker-compose.yml` **양쪽 모두**,
`NOTIFICATION_EXECUTOR_*` 세 줄 바로 아래에 추가:

```yaml
      # ── 롱폴링 통제변인 (2026-09-01) ────────────────────────────────
      #  기본 false = 롱폴링 없음(F6r 조건 그대로). ON 러닝에서만 true.
      #  ⚠️ 이 줄이 없으면 .env 를 고쳐도 컨테이너에 전달되지 않는다 (결함 12 패턴)
      - QR_INTENT_WAIT_ENABLED=${QR_INTENT_WAIT_ENABLED:-false}
      - QR_INTENT_WAIT_TIMEOUT_MS=${QR_INTENT_WAIT_TIMEOUT_MS:-25000}
      - QR_INTENT_WAIT_POLL_INTERVAL_MS=${QR_INTENT_WAIT_POLL_INTERVAL_MS:-200}
```

#### (d) 부팅 로그

`AsyncConfig` 의 `[NOTIF_EXECUTOR]` 와 같은 형식으로 한 줄 남겨라:

```
log.info("[INTENT_WAIT] enabled={} timeout={}ms pollInterval={}ms", ...)
```

꺼진 경우에도 `enabled=false` 를 남겨라. 실험자가 `docker logs | grep INTENT_WAIT`
한 줄로 조건을 확인해야 한다.

---

## 3. 【P1-1】 `AsyncConfig` 스케줄러 주석이 사실과 다르다

### 현재 코드

```java
/**
 * core 2 — 한 스레드가 느린 MGET 을 처리하는 동안 다른 스레드가 다음 사이클을 받는다.
 */
@Bean("intentWaitScheduler")
public ScheduledExecutorService intentWaitScheduler() {
    return Executors.newScheduledThreadPool(2, ...);
}
```

### 왜 틀렸나

`ScheduledThreadPoolExecutor.scheduleAtFixedRate` 는 **동일 태스크의 동시 실행을
하지 않는다.** JDK 문서 원문:

> If any execution of this task takes longer than its period, then subsequent
> executions may start late, but will **not concurrently execute**.

풀을 2로 줘도 폴링 사이클은 직렬이다. 주석이 코드가 하지 않는 일을 설명하고 있다.

### 왜 위험한가 — 한 사이클의 실제 비용

```
MGET (Redis 1왕복)
 └ 도착한 waiter 마다:
     findByPublicId            → DB 1왕복
     findByIntent_IntentId     → DB 1왕복
     fetchStoreName            → Redis 1왕복 (CACHE_MODE=none 이면 monolith HTTP)
```

버스트로 30명이 동시에 도착하면 한 사이클에 **DB 60왕복이 직렬로** 돌고,
그동안 다음 사이클은 시작조차 못 한다. 부하 상황 = 우리가 재려는 바로 그 상황에서
200ms 주기가 무너진다.

### 요구 수정 — (a) 또는 (b) 중 **(b) 를 우선 검토하고, 못 하면 (a)**

**(b) Redis 값 확장으로 DB 왕복을 0으로 만든다 (권장)**
- `qrflow:intent:{tokenId}` 값 형식을 확장한다. 현재:
  `"{intentPublicId}:{customerId}"`
- 손님 화면이 즉시 필요한 건 `intentPublicId` · `amount` · `storeName` 이다.
  `items` 는 화면 전환 후 별도 조회로 미룰 수 있다.
- 값을 **JSON 한 덩어리**로 바꿔라 (구분자 파싱은 깨지기 쉽다):

  ```json
  {"i":"<intentPublicId>","c":<customerId>,"a":<amount>,"s":"<storeName>","t":[...items...]}
  ```

  `items` 까지 넣으면 poll 경로의 DB 왕복이 **2 → 0**, StoreClient 조회도 0이 된다.
  이벤트가 이미 `items` 를 들고 있으므로 리스너에서 그대로 직렬화하면 된다.
- 값 크기가 걱정이면 items 개수 상한(예: 20개)을 두고 초과 시에만 DB 폴백하라.
- **이건 판정 기준이 있다**: 이 변경의 근거는 "DB 왕복 수"다.
  poll 해소 1건당 DB 왕복이 2 → 0 이 된다. 그 이상은 주장하지 마라.

**(a) (b) 가 불가능하다면: 폴러 스레드에서 블로킹을 빼라**
- 폴러 스레드는 MGET 까지만 한다.
- `resolveFromDb` 는 별도 워커 풀에 submit 한다.
  그 워커 풀은 **`notificationExecutor` 를 재사용하지 마라** — DiscardPolicy 라서
  해소가 조용히 버려진다. 새 풀을 만들고 **CallerRuns 도 Discard 도 아닌
  bounded queue + 거부 시 카운터 증가 + 다음 사이클 재시도**로 가라.
- 그리고 **주석을 사실대로 고쳐라.** "core 2 는 사이클 병렬화가 아니라
  해소 작업 분산을 위한 것" 이라고.

어느 쪽이든 `newScheduledThreadPool(2)` 의 현재 주석은 **반드시 삭제/수정**이다.

---

## 4. 【P1-2】 승인 후 `qrflow:intent` / `qrflow:active` 가 안 지워진다

### 왜 결함인가

두 키 모두 TTL 180초다. 결제가 승인된 뒤에도 손님 앱이 같은 tokenId 로 롱폴링하면
**이미 처리된 intent 로 200 OK 를 받는다.** 클라이언트가 결제 승인 화면을
다시 띄울 수 있다.

### 요구 수정

- `qrflow:intent:{tokenId}` 값(P1-1 (b) 를 하면 JSON)에 `tokenId` 를 넣을 필요는 없다.
  대신 **역참조 키**를 하나 추가하라:
  `qrflow:i2t:{intentPublicId}` = `tokenId`, TTL 180초.
  리스너에서 `saveIntentArrival` 과 같은 자리에 함께 쓴다.
- `approve` 성공 경로(**split-transaction 경로와 단일 TX 경로 둘 다**)에서
  `qrflow:i2t` 로 tokenId 를 찾아 `qrflow:intent:{tokenId}` 와
  `qrflow:active:{tokenId}` 를 DEL 하라.
- **이 DEL 은 절대 결제 플로우를 막으면 안 된다.**
  try/catch 로 감싸고 실패 시 `log.warn` 만 남겨라. 예외를 전파하지 마라.
- DEL 위치는 TX 밖(응답 직전)이다. TX 경계를 건드리지 마라.

---

## 5. 【P2-1】 지연을 재는 지표가 없다 — 판정 불가

### 왜 결함인가

지표 5종이 전부 Counter/Gauge 다. 그런데 이 작업의 출발점은 **알림 58초 지연**이었다.
개수로는 지연을 알 수 없다. 지금 계측으로는 "롱폴링이 push 알림보다 빠른가" 에
답할 수 없다.

### 요구 수정

1. **`intent_wait_seconds` (Timer) 추가**
   - 시작: `register()` 시각 (WaiterEntry 에 `long startNanos` 필드 추가)
   - 종료: `setResult` 가 `true` 를 반환한 시점
   - 타임아웃(204)은 이 Timer 에 **넣지 마라** (25초가 섞이면 분포가 망가진다).
     타임아웃은 이미 `intent_wait_timeout_total` 이 센다.
   - 퍼센타일 노출:

     ```java
     Timer.builder("intent_wait_seconds")
          .publishPercentileHistogram()
          .register(meterRegistry);
     ```

     (`runner.sh` 가 p95 를 뽑을 수 있어야 한다)

2. **해소 경로를 태그로 구분**
   - `intent_wait_resolved_total{path="push"|"poll"|"immediate"}`
   - `intent_wait_seconds{path=...}` 도 같은 태그를 달아라.
   - 이유: push 가 0이고 poll 만 잡히면 AFTER_COMMIT 이벤트 경로가 죽은 것인데,
     지금 계측으로는 구분이 안 된다.

3. **`intent_wait_active` 게이지 정확성** — P0-1 수정으로 해결되지만,
   테스트로 음수가 안 나오는 것을 확인하라.

---

## 6. 【P2-2】 요청 스레드에서 블로킹한다 (수정 요구는 아님 — 계측 요구다)

두 자리에서 블로킹 I/O 가 요청 스레드 위에 있다.

| 자리 | 스레드 | 하는 일 |
|---|---|---|
| `IntentWaitRegistry.register()` 의 즉시 해소 | 손님 tomcat 스레드 | Redis GET + (해소 시) DB 2왕복 + StoreClient |
| `QrFlowIntentReadyListener.onIntentReady()` | **점주 initiate 스레드** | Redis SET + `fetchStoreName` + `setResult` |

두 번째가 특히 중요하다. `@TransactionalEventListener(AFTER_COMMIT)` 는
**커밋 후 리스너를 끝낸 뒤에 컨트롤러로 복귀**하므로, 점주 initiate 응답이
리스너 실행 시간만큼 늦어진다. `CACHE_MODE=none` 이면 여기서 monolith HTTP 가 터진다.
이건 결제 임계경로다.

### 요구

- 코드는 그대로 둬라 (@Async 를 붙이면 DiscardPolicy 로 drop 된다 —
  현재 판단이 맞다).
- 대신 **주석에서 "~2 ms 이하다" 같은 수치 주장을 지워라.** 측정된 값이 아니다.
  "리스너 실행 시간만큼 점주 응답이 지연된다. 실측 필요." 로 바꿔라.
- P1-1 (b) 를 하면 이 자리의 `fetchStoreName` 도 사라진다
  (storeName 이 이벤트에 이미 없으므로, 리스너에서 한 번은 조회해야 한다 —
  이 한 번은 불가피하다. 다만 poll 경로에서 매번 반복되던 것은 없어진다).

---

## 7. 손대지 말 것

- `QrTokenService.scanAndConsumeQr()` 의 `consumeToken`(GETDEL) 호출 순서와 위치
- `PaymentIntentService.initiate()` 의 `@Transactional` 경계, 기존
  `PaymentRequestedEvent` / outbox 분기 블록
- `notificationExecutor` 의 기본값 2/4/64 와 DiscardPolicy
  (이건 F6r 재현용 통제변인이다. CallerRunsPolicy 로 바꾸지 마라 — 결제 스레드가
  알림을 대신 처리하게 되어 개악이다)
- `payment.notification.transport` / `payment.outbox.enabled` /
  `notification.kafka.consumer.enabled` 관련 어떤 것도
- Kafka 설정·토픽·파티션 (이번 작업 범위 밖이다)

---

## 8. 완료 판정 체크리스트

코드AI 는 아래를 **하나씩 실제로 확인한 결과와 함께** 보고하라.
"했습니다" 만 쓰지 말고 명령과 출력을 붙여라.

- [ ] `./gradlew compileJava` 통과
- [ ] `./gradlew test` 통과, `IntentWaitRegistryTest` 에 재시도-경쟁 케이스 포함
- [ ] `grep -rn "QR_INTENT_WAIT_ENABLED" backend/deploy/` → **2개 파일 모두** 히트
- [ ] `qr.intent-wait.enabled=false` 로 부팅 → 앱이 정상 기동하고
      `GET /api/qr/{임의}/intent` 가 404
- [ ] `qr.intent-wait.enabled=true` 로 부팅 → `[INTENT_WAIT] enabled=true ...` 로그
- [ ] `/actuator/prometheus` 에 아래가 전부 노출:
      `intent_wait_registered_total` · `intent_wait_resolved_total{path=...}` ·
      `intent_wait_timeout_total` · `intent_wait_active` ·
      `intent_wait_seconds_bucket` · `notification_dropped_total`
- [ ] `newScheduledThreadPool(2)` 주석이 사실과 일치
- [ ] 리스너 javadoc 에서 "~2 ms 이하" 같은 미측정 수치 주장 삭제
- [ ] poll 해소 1건당 DB 왕복 수를 코드 기준으로 세어서 보고
      (수정 전 2 → 수정 후 몇인지. **"빨라진다" 는 쓰지 말고 왕복 수만 써라**)

---

## 9. 보고 형식

```
### 수정한 것
- P0-1: (파일:라인) 무엇을 어떻게
- P0-2: ...

### 확인한 것
- (명령) → (출력 요약)

### DB 왕복 수 변화
- poll 해소 1건: 수정 전 N → 수정 후 M
- push 해소 1건: 수정 전 N → 수정 후 M
- initiate 1건: 수정 전 N → 수정 후 M

### 못 한 것 / 판단이 갈린 것
- (있으면. 없으면 "없음")
```

성능이 좋아졌다는 문장은 보고서에 쓰지 마라. 왕복 수와 코드 변경만 써라.
판정은 측정이 한다.
