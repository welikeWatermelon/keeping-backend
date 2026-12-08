---
title: 회복탄력성 (Resilience)
tags: [기술패턴]
created: 2026-12-06
updated: 2026-12-06
---

# 회복탄력성 (Resilience)

## 1. 전략 요약

qr-service는 monolith에 **동기 REST**로 의존한다. monolith가 느려지거나 장애가 나면 qr-service의 스레드가 모두 블로킹되어 연쇄 장애가 생긴다. 이를 막기 위해 호출을 **용도에 따라 세 단계**로 분리했다.

| 용도 | 전략 | 타임아웃 | 재시도 | CB 프로필 |
|---|---|---|---|---|
| 자금 쓰기(capture/restore/refund) | **Fail-Fast** | 2s/3s | **1회** | **strict** |
| 일반 읽기(getBalance/PIN/Store/Menu) | 재시도 | 3s/5s | 3회 | default |
| 알림 발송 | 관대 (실패 용인) | 3s/5s | 2회 | lenient |
| 복구 스케줄러 호출 | 여유 있게 | 5s/10s | 3회 | recovery |

핵심은 **"실패를 빨리 알리고 격리"** — 결제 쓰기는 재시도하지 않고 `UNCERTAIN`으로 전이시켜 별도 복구 스케줄러에게 넘긴다.

## 2. RestTemplate 3종 분리

`qr-service/.../config/RestTemplateConfig.java`에서 세 개의 빈을 만든다.

```java
@Bean public RestTemplate restTemplate(...)            // 읽기 3s/5s
@Bean public RestTemplate writeRestTemplate(...)       // 쓰기 2s/3s (Fail-Fast)
@Bean public RestTemplate recoveryRestTemplate(...)    // 복구 5s/10s
```

- **읽기 템플릿**: 재시도를 안전하게 할 수 있는 idempotent한 GET에 사용.
- **쓰기 템플릿**: capture/restore/refund 같은 상태 변경 요청. 짧은 타임아웃으로 UNCERTAIN 전이를 빠르게 유도.
- **복구 템플릿**: `PaymentRecoveryService`가 외부 API에 조회할 때 사용. 트랜잭션과 분리된 구간이므로 타임아웃 여유를 둔다.

## 3. Circuit Breaker 프로필

Resilience4j 설정 `resilience4j.circuitbreaker.configs`.

### 3.1 strict — `WalletClient`

```yaml
slidingWindowSize: 5
minimumNumberOfCalls: 3
failureRateThreshold: 40      # %
waitDurationInOpenState: 30s
permittedNumberOfCallsInHalfOpenState: 3
```

결제는 민감하므로 **작은 장애 신호에도 즉시 차단**. 복구도 신중하게.

### 3.2 default — `CustomerClient`, `StoreClient`, `MenuClient`

```yaml
slidingWindowSize: 10
minimumNumberOfCalls: 5
failureRateThreshold: 50
waitDurationInOpenState: 30s
```

### 3.3 lenient — `NotificationClient`

```yaml
slidingWindowSize: 20
minimumNumberOfCalls: 10
failureRateThreshold: 70
waitDurationInOpenState: 15s
```

알림은 본 비즈니스에 영향 없음 → **높은 실패율 용인**, 빠른 복구 시도.

### 3.4 recovery — 복구 전용

```yaml
failureRateThreshold: 60
waitDurationInOpenState: 15s
```

### 상태 전이

```
CLOSED (정상)
  └─ 실패율 threshold 초과
       ▼
     OPEN (차단: 모든 호출 즉시 실패)
       └─ waitDurationInOpenState 경과
            ▼
          HALF_OPEN (permittedNumberOfCallsInHalfOpenState 만큼 테스트 허용)
            ├─ 성공률 OK → CLOSED
            └─ 실패 → OPEN 재진입
```

## 4. Retry 정책

```yaml
resilience4j.retry.configs:
  default:   maxAttempts: 3, waitDuration: 500ms, exponentialBackoff: 2x
  writeOnly: maxAttempts: 1                                # Fail-Fast
  readOnly:  maxAttempts: 3, waitDuration: 500ms
  lenient:   maxAttempts: 2, waitDuration: 200ms
  recovery:  maxAttempts: 3, waitDuration: 2000ms
```

`WalletClient.capture`는 `writeOnly` 프로필을 써서 재시도 없이 실패하도록 한다.

## 5. UNCERTAIN과 `PaymentRecoveryService`

### 5.1 어떻게 들어가는가

```java
// FundsService.capture(...)
try {
    return walletClient.capture(request, idempotencyKey);
} catch (CustomException e) {
    if (isNetworkOrCircuitError(e)) {
        intent.markUncertain(reason);       // Intent 상태 전이
        hasRecoveryTarget.set(true);        // 스케줄러 플래그
        return FundsResult.uncertain();     // 호출자에겐 202 + Retry-After
    }
    throw e;
}
```

capture 실패(타임아웃·서킷 오픈)는 **실제로 결제가 안 됐는지, 됐는데 응답이 안 돌아왔는지 알 수 없다.** 그래서 `UNCERTAIN`으로 두고 별도 복구 스케줄러가 진실을 확인한다.

### 5.2 복구 스케줄러 — 2-Phase

```java
@Scheduled(fixedRate = 10000)
public void recoverPeriodically() {
    if (!hasRecoveryTarget.get()) return;                    // 빠른 단락
    if (!isRecovering.compareAndSet(false, true)) return;    // 동시 실행 방지
    try {
        List<PaymentIntent> targets = findRecoveryTargets(UNCERTAIN);
        for (PaymentIntent intent : targets) recoverOne(intent);
    } finally {
        isRecovering.set(false);
    }
}

private void recoverOne(PaymentIntent intent) {
    // Phase 1: 외부 API 호출 (트랜잭션 밖 — DB 커넥션 점유 금지)
    RecoveryResult result = performExternalRecovery(intent);   // 10s 여유

    // Phase 2: DB 반영 (짧은 트랜잭션)
    txTemplate.executeWithoutResult(status -> {
        PaymentIntent locked = lockById(intent.getId());       // SELECT ... FOR UPDATE
        persistRecoveryResult(locked, result);                 // ROLLED_BACK / APPROVED 등
    });
}
```

**왜 2-Phase인가**: 외부 API 응답을 기다리는 동안 `@Transactional`이 DB 커넥션을 잡고 있으면 커넥션 풀이 금방 고갈되고 연쇄 장애로 이어진다. Phase 1에서 트랜잭션 밖의 호출로 결과만 확보한 뒤, Phase 2에서 짧은 트랜잭션으로 저장한다.

## 6. monolith Webhook: Fire-and-Forget

monolith가 qr-service의 캐시를 갱신하는 `QrServiceWebhookPublisher`는 Spring Retry를 쓴다.

```java
@Async("webhookExecutor")
@Retryable(
    retryFor = {RestClientException.class, ResourceAccessException.class},
    maxAttempts = 3,
    backoff = @Backoff(delay = 500, multiplier = 2)
)
public void publishStoreUpdate(Store store) {
    restTemplate.postForEntity(qrServiceUrl + "/internal/cache/stores/" + store.getStoreId(),
        request, Void.class);
}

@Recover
public void recoverStoreUpdate(Exception e, Store store) {
    log.error("store cache push failed storeId={}", store.getStoreId());
    // 예외 삼킴 — 캐시 불일치는 다음 CUD에서 자동 복구
}
```

결제 호출과 달리 **알림·캐시 성격**이므로 최종 실패 시 로깅만 하고 예외를 삼킨다. 이것이 "Fire-and-Forget"이다. 이 성격을 결제에 적용하면 위험하다는 점이 핵심 경계.

## 7. 테스트·관측

### Actuator

```bash
curl http://localhost:8081/actuator/health
curl http://localhost:8081/actuator/circuitbreakers
```

응답에는 각 CB의 `state`(CLOSED/OPEN/HALF_OPEN), `failureRate`, `numberOfNotPermittedCalls`가 나온다.

### Prometheus

```promql
resilience4j_circuitbreaker_state{name="walletClient"}
resilience4j_circuitbreaker_calls_total{name="walletClient",kind="failed"}
resilience4j_retry_calls{name="walletClient"}
```

### 장애 시뮬레이션

```bash
docker-compose stop monolith
# qr-service에 approve 요청 10회
for i in {1..10}; do
  curl -H "Authorization: Bearer $TOKEN" \
       -H "Idempotency-Key: $(uuidgen)" \
       -d '{"pin":"123456"}' \
       http://localhost:8081/payments/XXX/approve
done
# CB 상태 확인 → OPEN 됐는지
curl http://localhost:8081/actuator/circuitbreakers
# payment_intent 테이블에서 status=UNCERTAIN 확인
# monolith 재시작 후 ~10초 내 자동 복구 로그 관찰
```

## 8. 요약 표

| 관심사 | 전략 | 구현 |
|---|---|---|
| 결제 쓰기 | Fail-Fast + UNCERTAIN 전이 | `writeRestTemplate` + `strict` CB + `writeOnly` Retry |
| 자동 복구 | 2-Phase 스케줄러 | `PaymentRecoveryService` + `recoveryRestTemplate` |
| 읽기 | 재시도 허용 | `restTemplate` + `default` CB |
| 알림 | 관대 (실패 허용) | `NotificationClient` + `lenient` CB |
| webhook | Fire-and-Forget | `@Async` + Spring `@Retryable` + `@Recover` |

## 9. 관련 문서

- [[concurrency-and-idempotency]] — `Idempotency-Key`가 재시도 안전을 보장
- [[caching]] — PUSH webhook의 fire-and-forget 설계
- [[service-communication]]
- [[acl-pattern]] — ACL에 적용된 Circuit Breaker + Resilience4j 설정
- [[observability]] — Circuit Breaker 상태를 Prometheus 메트릭으로 관측
- [[failures]] — 복원력 설계와 실제 장애 사례의 대응 관계
- [[resttemplate-connection-pool]] — 커넥션풀이 복원력 설계의 핵심 구성요소
- [[02-payment-timeout-handling]] — 결제 타임아웃 학습이 복원력 설계로 발전
