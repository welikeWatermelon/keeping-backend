---
title: 설계 결정 — 결제 알림의 Kafka 전환 (Transactional Outbox)
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 설계 결정 — 결제 알림의 Kafka 전환 (Transactional Outbox)

작성: 코드기획AI · 2026-08-24
요청 원본: [`프롬프트_코드기획AI_3차_Kafka알림.md`](./프롬프트_코드기획AI_3차_Kafka알림.md)
측정 근거: [`docs/측정결과_부하격리/result.md`](../측정결과_부하격리/result.md) §7 · §8 · §9
브로커: `deploy/kafka/docker-compose.yml` · `deploy/kafka/kafkaTroubleShooting.md`

> **이 문서는 "무엇을 얻고 무엇을 내줬는가"의 근거 기록이다.**
> 성능은 주장하지 않는다. 판정은 인프라의 F7 재측정이 한다.

---

## 1. 지금 알림이 어떻게 도는가 (코드를 열어 확인한 것)

`qr-service` → `PaymentNotificationListener`
(`@TransactionalEventListener(AFTER_COMMIT, fallbackExecution=true)` + `@Async("notificationExecutor")`)

```
onPaymentApproved(event)
  ├─ storeClient.getStore(storeId)          → HTTP  monolith
  ├─ notificationClient.sendToOwner(...)    → HTTP  monolith
  └─ notificationClient.sendToCustomer(...) → HTTP  monolith
```

**결제 1건마다 qr 이 monolith 를 HTTP 3번 더 때린다.** `@Async` 라 결제 응답에는 안 잡히지만
monolith 의 톰캣 스레드와 Hikari 커넥션은 실제로 소모된다.

§9 가 확정한 것 — **병목은 monolith 쪽이다.** 구성 2/구성 1 = 2.24× 인데
여전히 못 밝힌 최대 공백이 "MySQL 이 왜 못 받는지"다. **알림 때문에 monolith 를 3번 더 때리는 것은
그 병목을 직접 밀어붙이는 짓이다.**

### ★ 코드를 읽고 추가로 확인한 것

**`InternalStoreController.getStore` 는 쿼리를 2번 쓴다.**
`storeRepository.findById(storeId)` 로 `Store` 를 로드한 뒤 `StoreResponse.from(store)` 가
`store.getOwner().getOwnerId()` 를 건드린다. `Store.owner` 는 `FetchType.LAZY` 다.
**즉 결제 1건당 monolith 는 HTTP 3회 + 매장 조회 쿼리 2회를 더 받는다.**

컨슈머를 monolith 안에 두고 `(storeName, ownerId)` **프로젝션 1쿼리**로 바꾸면
HTTP 3회가 사라지고 쿼리도 2 → 1 이 된다.

---

## 2. 왜 Outbox 인가 — Kafka 만으로는 유실이 안 막힌다

현재 유실 시나리오:

```
approve() 커밋 성공 → @Async 리스너 → HTTP 실패 → catch { log.warn } → 끝
                                                   ^^^^^^^^^^^^^^^^^^
                             결제는 됐는데 알림은 사라진다. 재시도 경로가 없다.
```

**Kafka 로 바꿔도 produce 를 커밋 후에 하면 같은 문제가 남는다.** 그 사이 프로세스가 죽으면 통째로 없어진다.

→ **이벤트를 결제와 같은 트랜잭션에 기록**한다. 커밋되면 이벤트도 있고, 롤백되면 이벤트도 없다.
발행은 별도 폴러가 나중에 한다.

---

## 3. ★ D-1. 아웃박스 insert 를 **어느 트랜잭션에** 넣는가

**요청서가 명시를 요구한 항목이다.** 결론과 근거:

| 경로 | 넣는 곳 | 근거 |
|---|---|---|
| **approve** | **`ApproveTransactionHelper.finalizeApproved()` (TX-B, `REQUIRES_NEW`)** | 여기가 intent 가 `APPROVED` 로 바뀌는 트랜잭션이다. **사실이 참이 되는 곳에 이벤트를 같이 쓴다** |
| **initiate** | `PaymentIntentService.initiate()` 의 `@Transactional` 안 (현재 `publishEvent` 지점과 같은 TX) | intent 생성과 같은 트랜잭션 |

### TX-A 에 넣으면 안 되는 이유

`prepareApproval`(TX-A)은 **아직 승인이 아니다.** PIN 검증도 자금 캡처도 그 뒤다.
여기에 쓰면 **거절된 결제의 승인 알림이 나간다.**

### 현재 발행 지점에 넣으면 안 되는 이유

`approveSplit()` 은 `PaymentApprovedEvent` 를 **모든 트랜잭션이 끝난 뒤** 발행한다
(`PaymentIntentService` 632행 근처, `[AFTER]` 구간). **트랜잭션 밖이다.**
거기에 outbox insert 를 넣으면 **새 트랜잭션이 하나 더 열리고**, 그 사이 프로세스가 죽으면
지금과 똑같이 유실된다. Outbox 를 도입하는 의미가 사라진다.

### ⚠️ F2(트랜잭션 경계 분리)를 깨지 않는가

**안 깬다.** §7 에서 TX 분리가 가장 결정적인 개선이었고(실패 128 → 6건),
그 핵심은 **HTTP 왕복 동안 커넥션을 쥐지 않는 것**이다.
아웃박스 insert 는 **HTTP 가 없는 순수 로컬 DB 쓰기 1건**이다. TX-B 는 이미 열려 있고,
INSERT 하나가 늘 뿐 새 왕복이 생기지 않는다.

**단, TX-B 가 하는 일이 늘어나는 것은 사실이다.** 그 대가는 §8 의 반증 가능성에 적었다.

---

## 4. D-2. 플래그 상호작용 — 조합이 4개가 되면 아무도 이해 못 한다

기존 `payment.notification.async` 와 새 `payment.notification.transport` 가 만난다. **이렇게 정의한다:**

| `transport` | `async` | 동작 |
|---|---|---|
| `http` (기본) | `true` | **현행 그대로.** `AFTER_COMMIT` 리스너 + `@Async` (F6 운영 기본값) |
| `http` | `false` | **현행 동기 폴백 그대로** |
| **`kafka`** | *(무시된다)* | **TX 안에서 아웃박스 insert.** 리스너는 아예 등록되지 않는다 |

**`transport=kafka` 면 `async` 는 의미가 없다.** 알림이 HTTP 로 나가지 않으니까.
문서와 로그에 이 사실을 남긴다 — 안 그러면 인프라가 `async=false` 로 재고
"왜 알림이 여전히 나가지" 로 시간을 버린다.

## 5. 🔴 D-3. `transport=kafka` + `outbox.enabled=false` 는 **기동을 거부한다**

이 조합은 **아웃박스에 행만 쌓이고 아무도 발행하지 않는 상태**다.
결제는 되고 알림은 영원히 안 간다. **로그도 안 남는다** — 실패가 아니라 "아직 PENDING" 이니까.

> **§9 결함 12 가 가르쳐준 것**: "플래그를 안 켰다"는 "기본값이 off 다"가 아니다.
> 조용히 잘못된 상태로 측정이 돌면 원인을 코드에서 찾게 된다.

→ **`@PostConstruct` 검증에서 `IllegalStateException` 을 던져 기동을 막는다.**
측정 중에 부팅이 깨지는 게, 알림이 조용히 사라진 채로 F7 을 재는 것보다 훨씬 낫다.

---

## 6. D-4. 이벤트에는 **사실만** 담는다

현재 리스너가 `"%s에서 %,d원 결제가 완료되었습니다"` 처럼 **문구를 완성해서** 보낸다.
이건 경계 침범이다.

```
payment  = "결제가 승인됐다"              (사실)
monolith = "누구에게 무슨 문구로 알린다"   (결정 + 발송)
```

| | payload |
|---|---|
| 담는다 | `eventId` `eventType` `occurredAt` `intentId` `customerId` `storeId` `amount` |
| **안 담는다** | 매장명, 점주ID, 알림 문구, 수신자 타입 |

얻는 것 2가지:
1. **매장 조회가 로컬이 된다** — HTTP 왕복 1회 + 쿼리 1회가 사라진다 (§1)
2. **문구를 바꾸는 데 payment 재배포가 필요 없다**

### 스키마 진화

토픽 이름에 `v1` 을 박았다. **필드 추가는 허용, 삭제·의미변경은 `v2` 토픽으로.**
컨슈머는 `FAIL_ON_UNKNOWN_PROPERTIES=false` 로 **모르는 필드를 무시**한다.

> ⚠️ 이 저장소는 v2 에서 **Jackson 직렬화 비대칭으로 500** 을 낸 전례가 있다
> (`QrToken.isExpired()` 파생 게터가 JSON 프로퍼티로 나갔다).
> **이벤트 DTO 에 파생 게터를 만들지 마라.** 순수 필드만.

---

## 7. D-5~D-8. 나머지 결정

### D-5. 컨슈머의 매장 조회는 **프로젝션 1쿼리**

`Store.owner` 는 `LAZY` 다. 컨슈머에서 `store.getOwner().getOwnerId()` 를 부르면
**트랜잭션 밖에서 `LazyInitializationException`** 이 나거나 OSIV 에 기대게 된다.

→ `StoreRepository` 에 **`(storeName, ownerId)` 만 뽑는 프로젝션 쿼리를 추가**한다.
엔티티를 로드하지 않는다. **지금 HTTP 경로(2쿼리)보다 더 낫다.**

### D-6. 파티션 키 = `customerId`

같은 고객의 알림이 순서대로 처리되도록 파티션을 고정한다.
"결제 완료"가 "결제 요청"보다 먼저 도착하면 안 된다.

> **수용한 것**: **점주 기준 순서는 보장되지 않는다.** 파티션이 고객으로 갈리기 때문이다.
> 한 점주가 여러 고객의 결제를 동시에 받으면 그 알림들 사이의 순서는 임의다.
> **점주 알림은 서로 독립적인 사건이라 순서가 의미 없다.** 그래서 받아들인다.

### D-7. DLT 도 파티션 **3개**여야 한다

Spring 의 `DeadLetterPublishingRecoverer` 는 기본적으로 **원본과 같은 파티션 번호**로 보낸다.
DLT 파티션이 원본보다 적으면 **DLT 발행 자체가 실패한다.**
`auto-create` 가 꺼져 있으므로 **인프라가 DLT 토픽도 파티션 3으로 만들어야 한다.**

### D-8. 폴러는 **단일 인스턴스 전제**다

지금 qr-service 는 1대라 문제없다. **인스턴스가 늘면 폴러가 같은 행을 중복 발행한다.**

대응은 `SELECT ... FOR UPDATE SKIP LOCKED` 또는 리더 선출(ShedLock — **이 저장소에 이미 있다**,
monolith 가 `LotExpiryScheduler` 에 쓰고 있다)이다.

**지금 구현하지 않는다.** F7 측정에 변수를 늘리지 않기 위해서다.
중복 발행이 나도 **컨슈머가 `event_id` 로 막으므로 사용자에게 보이는 피해는 없다.**

### D-9. `spring-kafka` 의존성을 추가한다

금지 목록에 의존성 추가는 없고, **이 작업은 그것 없이 불가능하다.**
버전은 Spring Boot 3.5.5 BOM 이 관리하므로 **버전을 명시하지 않는다.**

> 안전망: `PostToolUse` 훅이 `.java` 편집마다 `compileJava` 를 돌린다.
> **Gradle 은 컴파일 전에 의존성을 해석하므로, 해석 실패는 훅이 잡는다.**

---

## 8. 수용한 리스크 — 정직하게

| # | 리스크 | 크기 | 왜 받아들이나 |
|---|---|---|---|
| 1 | **`replication.factor=1`** — 브로커·디스크가 죽으면 미소비 메시지 유실 | 큼 | 브로커 1대. 포트폴리오 범위에서 수용한 제약이지 **운영에서 괜찮다는 뜻이 아니다** |
| 2 | **중복 발행** (at-least-once) | 중간 | **유실이 중복보다 나쁘다.** 컨슈머가 `event_id` 로 막는다 |
| 3 | **알림 지연이 늘어난다** | 작음 | 폴링 500ms + 컨슈머 처리. **알림은 초 단위 지연이 허용된다** |
| 4 | **TX-B 가 하는 일이 늘어난다** | 미지 | INSERT 1건. HTTP 없음. 그러나 §8-2 반증 참조 |
| 5 | **폴러가 payment DB 를 계속 때린다** | 미지 | 500ms 마다 `(status,id)` 인덱스 조회. §8-2 반증 참조 |
| 6 | **점주 알림 순서 미보장** | 작음 | D-6 |
| 7 | **폴러 단일 인스턴스 전제** | 작음 | D-8 |

### 8-1. Outbox 가 리스크 1을 **줄이는 범위**

```
[안전]  PENDING 인 행           → 브로커가 죽어도 DB 에 남아 있다. 복구되면 발행된다
[위험]  SENT 로 바뀐 직후 구간   → 브로커가 그 메시지를 잃으면 복구 경로가 없다
```

**Outbox 는 "produce 하기 전"을 지켜준다. "produce 한 뒤 브로커가 잃는 것"은 못 막는다.**
그 구간을 막으려면 replication ≥ 2 가 필요하고, 그건 브로커를 늘리는 일이다.

### 8-2. 🔴 이 작업이 **성능을 악화시킬 가능성** — 미리 적어둔다

가설은 "qr→monolith HTTP 3회가 사라져 monolith 부하가 준다"이다. **그러나 반증 가능성이 있다.**

| | |
|---|---|
| 아웃박스 insert 가 **결제 트랜잭션에 붙는다** | TX-B 가 길어진다 |
| 폴러가 **payment DB 를 500ms 마다 때린다** | 결제와 커넥션을 경쟁한다 |
| 컨슈머가 **monolith DB 에 쓴다** | HTTP 는 없어졌지만 DB 쓰기는 남는다 |

**§7 의 F1(알림 비동기화 단독)이 실제로 −10% 였다.** 동기 대기만 없앴는데 처리량이 떨어졌다.
"부하를 옮겼을 뿐 총량은 그대로"인 개선은 이 프로젝트에서 **이미 두 번 나왔다**
(F1, 그리고 §7-4 ③ 의 intent 토큰).

**나는 성능을 주장하지 않는다. 판정은 F7 이 한다.**
미달로 나오면 `PAYMENT_NOTIFICATION_TRANSPORT=http` 로 되돌리고 그렇게 적으면 된다.
**F6(7.03 건/초)이 이미 확보돼 있고, 그건 이 변경과 무관하게 남는다.**

---

## 9. 이 작업의 진짜 값어치는 성능이 아니다

측정이 좋게 나오면 좋지만, 나오지 않아도 **유실 경로를 없앤 것은 남는다.**

```
[현재]  결제 성공 → 알림 HTTP 실패 → log.warn → 끝.        재시도 경로 없음
[변경]  결제 성공 → 아웃박스에 기록(같은 TX) → 폴러가 재시도 → 상한 초과 시 FAILED + 지표
                                                              ^^^^^^^^^^^^^^^^^^^^^^^
                                                              조용히 사라지지 않는다
```

**"결제는 됐는데 알림이 안 갔다"를 구조적으로 막았다.** 그게 이 작업의 본론이다.

---

## 10. 🔴 이 설계의 결함 — 알림 등급을 구분하지 않았다 (2026-09-01 추가)

> 근거: [`result.md` §24](../측정결과_부하격리/result.md) · §24-9

이 문서는 D-4 에서 *"이벤트에는 사실만 담는다"* 를, D-6 에서 파티션 키를 정했지만
**두 이벤트의 긴급도 차이를 한 줄도 다루지 않았다.** 그래서 지금 이렇게 돈다.

```
PAYMENT_REQUESTED  ┐
                   ├─ 같은 토픽 · 같은 컨슈머 · 같은 우선순위
PAYMENT_APPROVED   ┘
```

**성격이 정반대인데도.**

| | `PAYMENT_REQUESTED` | `PAYMENT_APPROVED` |
|---|---|---|
| 언제 발생 | 점주가 메뉴 입력(intent 생성) | 결제 승인 완료 |
| 누가 기다리나 | 🔴 **손님이 폰을 보면서 대기 중** | 아무도 안 기다림 |
| 안 오면 | 🔴 **손님이 결제를 시작조차 못 한다** | 나중에 알면 됨 |
| 지연 허용 | ❌ **초 단위도 빠듯** | ✅ 분 단위 OK |
| F6r 실측 비중 | **5,331건 (78 %)** | 1,532건 (22 %) |

### 왜 이게 큰 문제인가

§8 의 수용 리스크 3번은 *"알림 지연이 늘어난다 — **크기: 작음** — 알림은 초 단위 지연이 허용된다"*
로 적혀 있다. **`PAYMENT_APPROVED` 에는 맞지만 `PAYMENT_REQUESTED` 에는 틀렸다.**

F7 실측 **부하 하 평균 58초**를 `PAYMENT_REQUESTED` 에 적용하면 —

```
점주 메뉴 입력 → (58초) → 손님 폰에 결제 요청 표시 → 손님 결제
                  ^^^^^^
                  손님은 그 전에 나간다
```

**"알림이 늦었다" 가 아니라 "결제가 안 됐다" 이다.**

> 앞서 정리한 Kafka 적합 조건 셋(유실 존재 · **지연 허용** · 받는 쪽 생사 무관) 중
> **`PAYMENT_REQUESTED` 는 "지연 허용" 을 만족하지 않는다.**
> 이 전환은 그 구분 없이 **78 % 를 통째로 Kafka 에 태웠다.**

### ⚠️ 부하테스트가 이 피해를 재지 못한다

`k6/performance-comparison/02-qr-payment-flow.js`

```javascript
// 3단계: Intent 생성 (점주)
...
sleep(0.3);          // ← 알림을 기다리지 않는다
// 4단계: Approve (소비자)
```

**손님이 알림 없이 0.3초 뒤 그냥 결제한다.** 실서비스는 알림이 와야 결제 화면이 뜬다.

```
부하테스트   알림 유실 → 결제 처리량에 영향 없음
실서비스     알림 유실 → 그 손님은 결제 실패    🔴
```

**측정된 피해보다 실제 피해가 크다.** §10 판정에 이 한계를 반드시 붙여야 한다.

### 처방 (미측정 · 제안)

| 안 | 판정 |
|---|---|
| **C. 손님 앱이 `qr-service` 를 직접 조회 (폴링 또는 SSE)** | 🟢 **권고.** 손님은 이미 QR 화면에서 능동 대기 중이므로 push 가 아니라 **화면 갱신**으로 다루는 게 맞다. 알림 경로가 통째로 불필요해지고, **monolith(CPU 0.97 포화)를 안 거쳐 qr-service(CPU 22 %)로 부하가 간다** |
| **D. `PAYMENT_REQUESTED` 전용 스레드풀 분리** | 🟡 **임시 방어로 유효.** C 는 프론트 작업이 필요하므로 그전까지 2번에 밀리지 않게 격리 |
| A. 결제 요청 트랜잭션에서 동기 발송 | ❌ 점주의 intent 응답이 느려지고, **TX 안에서 HTTP** = §7 F2 가 고친 안티패턴 재현 |
| B. qr-service 를 monolith 에 합침 | 🟡 HTTP 홉은 사라지나 **CPU 총량은 그대로.** 이 문제만으로는 과하다. 격리·독립 배포를 내주는 값이 크므로 **다른 근거로 판단할 문제** |

### 새 토픽을 만든다면

`PAYMENT_REQUESTED` 를 별도 토픽으로 가르는 안도 있으나 **권하지 않는다.**
같은 컨슈머(= 같은 monolith · 같은 Hikari 20개)가 처리하는 한 우선순위가 실제로 갈리지 않고,
토픽·DLT·파티션이 2배가 되어 운영 대상만 늘어난다. **C 가 근본이다.**

## 관련 문서

- [[14-saga-pattern-and-recovery]] — SAGA+Outbox 패턴이 Kafka 알림 전환으로 진화
- [[보고_Kafka구조점검과확대판단]] — Kafka 전환 설계와 구조 점검 보고
