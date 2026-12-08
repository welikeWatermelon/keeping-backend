---
title: 프롬프트 — 코드AI 8차 · 롱폴링 게이트 누락 수정 (세트 #68)
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 프롬프트 — 코드AI 8차 · 롱폴링 게이트 누락 수정 (세트 #68)

작성: 2026-09-01 · 작성자: Kafka 담당
대상 커밋: `0662676` (7차 반려 수정)
판정: **부분 승인 + 재반려.**

7차에서 지적한 6건은 **전부 제대로 고쳐졌다.** 특히 P1-1(b) JSON 캐시는
poll 경로의 DB 왕복 2→0, StoreClient 호출 1→0 으로 요구대로 됐다.
아래는 그 위에서 **새로 발견된 결함 3건**이다.

---

## 0. 규칙 (7차와 동일 — 다시 읽어라)

1. **성능이 좋아졌다고 주장하지 마라. 판정은 측정이 한다.**
   주석·커밋 메시지·보고서에 "빨라진다 / 개선된다 / 부하가 준다" 금지.
   쓸 수 있는 건 "무엇을 바꿨다" 와 "왕복 수가 몇에서 몇이 됐다" 뿐이다.
2. **통제변인이 코드에 박히면 안 된다.** 아래 P0 이 정확히 그 사고의 재발이다.
3. **절대 건드리지 마라.**
   - `QrTokenService.scanAndConsumeQr()` 의 GETDEL(`consumeToken`) 원자성과 호출 순서
   - `PaymentIntentService.initiate()` / `approve*()` 의 `@Transactional` 경계
   - 기존 `PAYMENT_REQUESTED` / `PAYMENT_APPROVED` 알림 발행 블록
   - `notificationExecutor` 의 2/4/64 기본값과 DiscardPolicy
4. **사실이 아닌 로그·주석을 쓰지 마라.** 아래 P1 이 정확히 그 사고다.

---

## 1. 【P0】 `enabled=false` 가 F6r 조건이 아니다 — A/B 가 성립하지 않는다

### 확인된 사실

7차에서 게이트로 감싼 것은 **빈 3개뿐**이다
(`IntentWaitRegistry`, `QrFlowIntentReadyListener`, `intentWaitScheduler`).

그런데 **결제 임계경로에 박힌 Redis 호출은 게이트 밖에 그대로 있다:**

| 파일 | 위치 | 코드 | 게이트 |
|---|---|---|---|
| `QrTokenService.java` | L127~133 | `saveSessionToTokenMapping` + `saveActiveToken` | ❌ 없음 |
| `PaymentIntentService.java` | L272~287 | `getTokenIdForSession` + `publishEvent` | ❌ 없음 |
| `PaymentIntentService.java` | L520~522 (legacy) | `cleanupQrFlowKeys` → `getTokenIdForIntent` | ❌ 없음 |
| `PaymentIntentService.java` | L711~713 (split) | `cleanupQrFlowKeys` → `getTokenIdForIntent` | ❌ 없음 |

검증:

```
grep -rn "intent-wait.enabled" --include=*.java qr-service/src/main/java/
```

→ `AsyncConfig` · `IntentWaitRegistry` · `QrFlowIntentReadyListener` · `QrController`
만 나오고 **`QrTokenService` 와 `PaymentIntentService` 는 안 나온다.**

### 왜 결함인가

`QR_INTENT_WAIT_ENABLED=false` 로 돌려도 결제 1건당 **Redis 왕복이 최대 4회 추가된다**
(scan 2 SET · initiate 1 GET · approve 1 GET + 조건부 DEL).

즉 OFF 러닝이 **F6r 베이스라인이 아니다.** "F6r + α" 다.
그러면 OFF/ON 비교로 나오는 차이는 롱폴링의 효과가 아니라 롱폴링의 **일부** 효과다.

P0-2(게이트)를 넣은 유일한 이유가 "같은 jar 로 깨끗한 A/B 를 돌리는 것" 이었다.
절반만 막혔으므로 목적이 달성되지 않았다.

### 요구 수정

#### (a) `QrTokenService`

```java
@Value("${qr.intent-wait.enabled:false}")
private boolean intentWaitEnabled;
```

> `QrTokenService` 가 `@RequiredArgsConstructor` 라면 `@Value` 필드는 생성자에서
> 빠지므로 그대로 둬도 된다. 생성자를 직접 쓰고 있으면 파라미터로 받아라.

`scanAndConsumeQr()` 의 롱폴링 보조 키 블록 **전체**를 감싼다:

```java
    if (intentWaitEnabled) {
      try {
        qrFlowRedisStore.saveSessionToTokenMapping(sessionToken, tokenId);
        qrFlowRedisStore.saveActiveToken(tokenId);
        log.debug("[QR_FLOW] s2t + active 저장: tokenId={}", tokenId);
      } catch (Exception e) {
        log.warn("[QR_FLOW] 보조 키 저장 실패 — tokenId={} error={}", tokenId, e.getMessage());
      }
    }
```

**GETDEL(`consumeToken`) 호출과 세션 저장 로직은 한 줄도 건드리지 마라.**

#### (b) `PaymentIntentService.initiate()`

`getTokenIdForSession` + `publishEvent(QrFlowIntentReadyEvent)` 블록 전체를 감싼다.
`if (intentWaitEnabled)` 를 **try 바깥**에 둬라 — 꺼져 있으면 Redis 를 아예 안 부른다.
**바로 아래의 기존 알림 발행 블록(`transport=kafka` / `isAsync()` / 동기 폴백)은
절대 건드리지 마라.**

#### (c) `PaymentIntentService.cleanupQrFlowKeys()`

메서드 첫 줄에서 early return:

```java
  private void cleanupQrFlowKeys(UUID intentPublicId) {
    if (!intentWaitEnabled) {
      return;   // 꺼져 있으면 Redis 왕복 0 — OFF 러닝을 F6r 조건과 동일하게 유지
    }
    ...
  }
```

호출부(L521, L713)는 그대로 둔다. 메서드 안에서 막는 게 두 경로 모두 한 번에 처리된다.

#### (d) 확인 방법을 보고서에 써라

`enabled=false` 로 부팅한 뒤 결제 1건을 태우고, Redis `MONITOR` 또는
`INFO commandstats` 로 **`qrflow:` 키에 대한 명령이 0건**임을 보여라.

---

## 2. 【P1】 프로퍼티 2개가 장식이다 — 부팅 로그가 거짓말을 한다

### 확인된 사실

```
IntentWaitRegistry.java:79   scheduleAtFixedRate(this::pollPendingWaiters, 200, 200, MILLISECONDS)
QrController.java:109        new DeferredResult<>(25_000L, ResponseEntity.noContent().build())
AsyncConfig.java:40,43       @Value 로 읽지만 → logIntentWaitStatus() 의 로그에만 쓰인다
```

`QR_INTENT_WAIT_TIMEOUT_MS=5000` 을 줘도 **실제 타임아웃은 25초 그대로**인데,
부팅 로그는 이렇게 찍는다:

```
[INTENT_WAIT] enabled=true timeout=5000ms pollInterval=200ms
```

실험자가 조건을 확인하는 바로 그 로그가 틀린 값을 보여준다.
**프로퍼티가 없는 것보다 나쁘다.** 없으면 하드코딩인 걸 알지만, 있으면 먹는 줄 안다.

### 요구 수정

#### (a) 타임아웃 — `QrController`

```java
@Value("${qr.intent-wait.timeout-ms:25000}")
private long intentWaitTimeoutMs;
...
DeferredResult<...> result =
    new DeferredResult<>(intentWaitTimeoutMs, ResponseEntity.noContent().build());
```

#### (b) 폴링 주기 — `IntentWaitRegistry`

생성자에서 `@Value("${qr.intent-wait.poll-interval-ms:200}") long pollIntervalMs` 를 받고:

```java
@PostConstruct
void startPoller() {
    scheduler.scheduleAtFixedRate(
            this::pollPendingWaiters, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
    log.info("[INTENT_WAIT] 폴러 시작 — 주기 {} ms", pollIntervalMs);
}
```

#### (c) 부팅 로그 — `AsyncConfig`

지금 `logIntentWaitStatus()` 는 세 값을 찍는다. (a)(b) 를 하면 값이 실제와 일치하게 된다.
**로그는 그대로 두되, 값이 실제로 쓰이는지 확인하라.**

#### (d) 검증

`QR_INTENT_WAIT_TIMEOUT_MS=3000 QR_INTENT_WAIT_POLL_INTERVAL_MS=500` 으로 부팅해서
- 부팅 로그가 `timeout=3000ms pollInterval=500ms`
- 폴러 로그가 `주기 500 ms`
- 실제 `curl` 이 **3초**만에 204 를 받는 것
세 개를 다 보여라.

---

## 3. 【P2】 G-10 테스트가 경쟁조건을 테스트하지 않는다

### 확인된 사실

`IntentWaitRegistryTest` 의 G-10 이 스스로 인정하고 있다:

> `DeferredResult.onCompletion()` 은 Spring MVC AsyncWebRequest 가 트리거하므로
> **단위 테스트에서는 호출되지 않는다.** `hasResult()` / `getResult()` 로 직접 확인한다.

`onCompletion` 콜백을 안 부르면 P0-1 이 고친 그 코드 경로를 안 밟는다.
지금 이 테스트는 **`waiters.remove(tokenId, entry)` 를 `waiters.remove(tokenId)` 로
되돌려도 그대로 통과한다.** 회귀 방어력이 0이다.

### 요구 수정

#### (a) 제거 로직을 호출 가능한 메서드로 뺀다

`IntentWaitRegistry`:

```java
    result.onCompletion(() -> onWaiterCompleted(tokenId, entry));

    /** 테스트에서 직접 호출 가능하도록 분리 (Spring MVC 없이 완료 콜백 재현). */
    void onWaiterCompleted(String tokenId, WaiterEntry entry) {
        if (waiters.remove(tokenId, entry)) {
            activeWaiterCount.decrementAndGet();
        }
    }
```

`WaiterEntry` 를 package-private 으로 열어야 하면 열어라 (지금 private record 다).

#### (b) G-10 을 실제 경쟁 시나리오로 다시 쓴다

```
1. register("T", oldResult, 10L)          → oldEntry 확보
2. register("T", newResult, 10L)          → 맵에는 newEntry
3. registry.onWaiterCompleted("T", oldEntry)   ← 구 result 의 뒤늦은 완료 재현
4. resolve("T", ...)                       → newResult 가 200 으로 해소되어야 한다
5. activeWaiters() 와 intent_wait_active 게이지가 음수가 아닐 것
```

3번이 핵심이다. 이게 없으면 테스트가 아니다.

#### (c) 역방향 확인

`waiters.remove(tokenId, entry)` 를 일시적으로 `waiters.remove(tokenId)` 로 되돌리면
**G-10 이 실패해야 한다.** 이걸 확인하고 원복한 뒤, 확인했다고 보고서에 써라.
(테스트가 진짜로 그 결함을 잡는지 증명하는 유일한 방법이다.)

---

## 4. 【확인 요구】 `OutboxPublisherTest` 8건 실패

7차 보고서는 "사전 존재 실패 (이번 변경과 무관)" 이라고 썼다. **근거가 제시되지 않았다.**

무관하다고 보기 어려운 정황:
- 같은 폴더의 `OutboxInsertTest.java` 는 이번에 6곳이 수정됐다
  (`mock(QrFlowRedisStore.class)` 추가 — `PaymentIntentService` 생성자 시그니처 변경 때문)
- `PaymentIntentService` 는 이번에 `initiate()` 와 `approve` **양쪽 경로**가 수정됐다

### 요구

```
git stash
./gradlew test --tests "*OutboxPublisherTest*"
git stash pop
./gradlew test --tests "*OutboxPublisherTest*"
```

**커밋 전과 후의 실패 건수와 실패 테스트 이름을 나란히 붙여라.**
- 전후가 같으면 → 무관. 그대로 두고 별건으로 기록.
- 다르면 → 이번 변경이 깬 것이다. 이 프롬프트 범위에 포함해서 고쳐라.

---

## 5. 손대지 말 것

- 7차에서 고친 6건 (P0-1 2-arg remove · 게이트 빈 3개 · JSON 캐시 · i2t/cleanup ·
  Timer · JavaDoc 수정) — **이미 맞다. 다시 만지지 마라.**
- `IntentArrivalCacheValue` 의 필드 구성과 JSON 형식
- `qrflow:` 키 4종의 이름·TTL(180초)·값 형식
- `payment.notification.transport` / `payment.outbox.enabled` /
  `notification.kafka.consumer.enabled` 관련 어떤 것도
- Kafka 설정·토픽·파티션 (범위 밖)

---

## 6. 완료 판정 체크리스트

명령과 출력을 붙여서 보고하라. "했습니다" 만 쓰지 마라.

- [ ] `grep -rn "intent-wait.enabled" --include=*.java qr-service/src/main/java/`
      → `QrTokenService` 와 `PaymentIntentService` 가 **나온다**
- [ ] `enabled=false` 부팅 + 결제 1건 → Redis 에 `qrflow:*` 명령 **0건**
- [ ] `enabled=true` 부팅 + 결제 1건 → `qrflow:s2t` `qrflow:active` `qrflow:intent`
      `qrflow:i2t` 4종이 생기고, approve 후 `intent`/`active` 가 DEL 된다
- [ ] `QR_INTENT_WAIT_TIMEOUT_MS=3000` → curl 이 **3초**에 204
- [ ] `QR_INTENT_WAIT_POLL_INTERVAL_MS=500` → 폴러 로그가 `주기 500 ms`
- [ ] G-10 이 `onWaiterCompleted` 를 직접 호출한다
- [ ] 1-arg remove 로 되돌리면 G-10 이 **실패**한다 (확인 후 원복)
- [ ] `./gradlew compileJava` · `./gradlew test` 결과
- [ ] `OutboxPublisherTest` 커밋 전/후 실패 건수 비교

---

## 7. 보고 형식

```
### 수정한 것
- P0: (파일:라인) 무엇을 어떻게
- P1: ...
- P2: ...

### 확인한 것
- (명령) → (출력)

### 왕복 수 변화 (enabled=false 기준)
- scan 1건:     Redis 왕복 수정 전 N → 수정 후 M
- initiate 1건: Redis 왕복 수정 전 N → 수정 후 M
- approve 1건:  Redis 왕복 수정 전 N → 수정 후 M

### OutboxPublisherTest
- 커밋 전 실패: N건 (테스트명)
- 커밋 후 실패: M건 (테스트명)
- 판정: 무관 / 이번 변경이 깸

### 못 한 것 / 판단이 갈린 것
- (있으면. 없으면 "없음")
```

성능이 좋아졌다는 문장은 보고서에 쓰지 마라. 왕복 수와 코드 변경만 써라.
판정은 측정이 한다.
