---
title: 관측성 운영 런북
tags: [운영]
created: 2026-12-06
updated: 2026-12-06
---

# 관측성 운영 런북

두 가지 운영 시나리오에서 **Prometheus / Grafana / Brave Tracing**을 어떻게 쓰는지 정리한다. 일반론은 [`patterns/observability.md`](../기술패턴/observability.md)에 있고, 본 문서는 **"이 상황에서 어떤 PromQL을 보고, 어떤 패널을 띄우고, 어떤 trace를 추적할지"**에 집중한다.

대상 시나리오:

1. **qr-service 분리 운영** — 모놀리식에서 서비스가 떨어져 나갔을 때 두 서비스 사이를 어떻게 본격적으로 감시할지
2. **결제 타임아웃 · 서버 사망 시 데이터 정합성** — `UNCERTAIN` 전이가 발생했을 때 자동/수동 복구가 잘 돌고 있는지

---

## 0. 현재 스택 (확정 상태)

| 항목 | 값 | 위치 |
|---|---|---|
| Metrics | Micrometer + Prometheus | `/actuator/prometheus` (monolith:8080, qr-service:8081) |
| Tracing | Micrometer Tracing + Brave (B3 헤더) | `RestTemplate` 자동 계측 |
| Logging | Logback + MDC | 패턴에 `traceId`/`spanId` 포함 |
| Scrape | Prometheus 컨테이너 (observability 프로파일) | `monitoring/prometheus.yml` |
| 시각화 | Grafana 컨테이너 (observability 프로파일) | `docker-compose.yml` |
| 샘플링 | 개발 1.0 / 운영 권장 0.1 | `application.yml` `management.tracing.sampling.probability` |

이미 정의되어 사용 중인 커스텀 게이지 ([`qr-service/.../config/MetricsConfig.java`](../../qr-service/src/main/java/com/ssafy/keeping/qr/config/MetricsConfig.java)):

- `payment_uncertain_count` — 현재 `UNCERTAIN` 상태 PaymentIntent 개수
- `payment_uncertain_oldest_age_seconds` — 가장 오래된 `UNCERTAIN`의 경과 시간(초)

---

## 1. 시나리오 A — qr-service 분리 운영

### 1.1 분리로 인해 새로 보이지 않게 된 것

모놀리식 한 프로세스 안의 메서드 콜이었던 구간이 두 프로세스 사이의 REST가 되었다. 결과적으로 다음이 "보이지 않는 영역"이 된다.

- 한 결제 요청이 두 서비스에 걸쳐 진행되는 시간 분포
- 두 서비스 간 호출 실패 (네트워크/타임아웃 vs 비즈니스 실패)
- 캐시(`PUSH` webhook) 정합성
- 한쪽 서비스의 자원 포화(커넥션 풀, 스레드)가 다른 쪽에 미치는 파급

이 영역을 메트릭과 트레이스로 다시 보이게 만든다.

### 1.2 Brave Tracing — 한 요청의 전체 여정

`RestTemplate`/`WebClient` 호출에 B3 헤더(`X-B3-TraceId`, `X-B3-SpanId`)가 자동 주입된다. 한 traceId가 두 서비스 로그에 모두 찍힌다.

```
[qr-service,abc123def456,01] PaymentApprovalController - approve start intentPublicId=...
[qr-service,abc123def456,02] FundsService - capture call walletId=12 amount=8000
[monolith,  abc123def456,03] InternalWalletController - capture received idempotencyKey=...
[monolith,  abc123def456,04] InternalWalletService - lock acquired wallet=12 store=44
[monolith,  abc123def456,05] InternalWalletController - capture done elapsed=180ms
[qr-service,abc123def456,06] PaymentApprovalController - approve done APPROVED
```

**활용 패턴**:

```bash
# 한 결제의 전체 흐름을 두 서비스 로그에서 결합
docker logs backend-monolith-1 backend-qr-service-1 2>&1 | grep "abc123def456"
```

운영 진입 시 권장:
- `management.tracing.sampling.probability: 0.1` 로 낮추기 — 샘플링하지 않은 요청도 헤더는 전파되므로 grep 디버깅엔 영향 없음
- Zipkin/Tempo 같은 시각화 서버는 **서비스가 3개 이상 또는 한 요청 홉이 5개를 넘으면** 도입 — 현재 2서비스 구조에서는 비용 대비 효과 낮음

### 1.3 두 서비스 사이 호출 가시화 — 핵심 PromQL

#### 1.3.1 서비스별 RPS / P95 latency

```promql
# qr-service 결제 승인 RPS
sum by (uri) (rate(
  http_server_requests_seconds_count{application="qr-service", uri=~"/payments/.*/approve"}[1m]
))

# 같은 엔드포인트 P95
histogram_quantile(0.95, sum by (le, uri) (rate(
  http_server_requests_seconds_bucket{application="qr-service", uri=~"/payments/.*/approve"}[5m]
)))
```

#### 1.3.2 monolith의 internal API 호출 처리 시간

qr-service가 호출하는 monolith 측 엔드포인트(`/internal/wallets/.../capture`, `/internal/customers/.../pin-verify`, `/internal/stores/{id}` 등)의 처리 분포를 본다.

```promql
# monolith /internal/* P95
histogram_quantile(0.95, sum by (le, uri) (rate(
  http_server_requests_seconds_bucket{application="monolith", uri=~"/internal/.*"}[5m]
)))
```

`/internal/wallets/.../capture`가 평소 50ms인데 200ms로 뛰면 **DB lock 대기**(monolith의 PESSIMISTIC 잔액 락 3초 타임아웃)가 의심된다.

#### 1.3.3 5xx · 4xx 비율

```promql
# qr-service 5xx 비율
sum(rate(http_server_requests_seconds_count{application="qr-service", status=~"5.."}[5m]))
/
sum(rate(http_server_requests_seconds_count{application="qr-service"}[5m]))
```

#### 1.3.4 HikariCP 풀 사용률 — 양쪽 서비스 모두

분리 직후 자주 보는 패턴: **한쪽이 느려져 호출자 측 풀이 차오르는 것**.

```promql
# 사용 중 커넥션 비율
hikaricp_connections_active{application=~"monolith|qr-service"}
/
hikaricp_connections_max{application=~"monolith|qr-service"}

# 풀 대기 중인 스레드
hikaricp_connections_pending{application=~"monolith|qr-service"}
```

`pending > 0`이 지속되면 풀 고갈 직전. 보통 monolith의 capture 처리 지연 → qr-service가 기다리며 자기 풀도 함께 압박 받는 패턴이 나온다.

### 1.4 Resilience4j — Circuit Breaker는 이미 메트릭이 있음

Resilience4j는 `MicrometerRegistry`에 자동 등록한다. CB별로 다음이 노출된다.

```promql
# 상태 (0=CLOSED, 1=OPEN, 2=HALF_OPEN, 3=DISABLED, 4=METRICS_ONLY, 5=FORCED_OPEN)
resilience4j_circuitbreaker_state{name=~"walletClient|customerClient|storeClient|menuClient|notificationClient"}

# 실패율
resilience4j_circuitbreaker_failure_rate{name="walletClient"}

# 차단으로 거부된 호출 수
rate(resilience4j_circuitbreaker_not_permitted_calls_total{name="walletClient"}[1m])

# Retry 성공/실패
rate(resilience4j_retry_calls_total{name="walletClient", kind="failed_with_retry"}[5m])
```

CB 프로필별 임계값은 [`patterns/resilience.md`](../기술패턴/resilience.md)에 정리되어 있다 (strict/default/lenient/recovery).

### 1.5 캐시 정합성 — PUSH Webhook 가시화

`monolith → qr-service`로 Store/Menu 변경을 비동기 푸시한다 (`QrServiceWebhookPublisher`, `@Async` + Spring `@Retryable` 3회). 현재 **성공/실패 카운터가 없다**. 권장 추가 메트릭:

```java
// monolith/.../QrServiceWebhookPublisher.java 에 추가
private final Counter webhookOk;
private final Counter webhookFail;

public QrServiceWebhookPublisher(MeterRegistry registry, ...) {
    this.webhookOk   = Counter.builder("qr_webhook_publish_total")
            .tag("result","ok").register(registry);
    this.webhookFail = Counter.builder("qr_webhook_publish_total")
            .tag("result","fail").register(registry);
}

@Recover
public void recoverStoreUpdate(Exception e, Store store) {
    webhookFail.increment();
    log.error("store cache push failed storeId={}", store.getStoreId());
}
```

```promql
# 실패율 — 5분 내 5% 넘으면 캐시 stale 가능성
sum(rate(qr_webhook_publish_total{result="fail"}[5m]))
/
sum(rate(qr_webhook_publish_total[5m]))
```

### 1.6 Grafana 대시보드 구성 (시나리오 A 패널)

대시보드 이름: **Keeping — Service Split Health**

| Row | 패널 | 쿼리 핵심 |
|---|---|---|
| Overview | 서비스별 RPS / P95 / 5xx율 (3 stat) | `http_server_requests_seconds_count` |
| Cross-call | qr-service → monolith `/internal/*` P95 (선) | `monolith` 측 `http_server_requests_seconds_bucket{uri=~"/internal/.*"}` |
| Resilience | CB state per name (테이블 + 색상) | `resilience4j_circuitbreaker_state` |
| Resilience | 차단된 호출 수 (선) | `not_permitted_calls_total` |
| Capacity | HikariCP active/max/pending (양 서비스) | `hikaricp_connections_*` |
| Cache | Webhook 발송 성공/실패율 (선) | `qr_webhook_publish_total` |
| JVM | heap, GC pause (양 서비스) | `jvm_memory_used_bytes`, `jvm_gc_pause_seconds_count` |

### 1.7 인시던트 런북 — "qr-service 응답이 느려졌다"

```
1) Grafana 첫 화면: qr-service P95가 평소 100ms → 1.5s
2) 동시에 walletClient CB가 HALF_OPEN/OPEN 깜빡거림
   → 의심: monolith 쪽 capture가 느려졌거나 죽었다
3) monolith /internal/wallets/.../capture P95 확인 → 800ms로 점프
4) monolith HikariCP active=20/20, pending=15
   → DB 락/슬로우 쿼리 의심
5) 한 실패 요청의 traceId 골라 grep:
   docker logs backend-monolith-1 backend-qr-service-1 2>&1 | grep <traceId>
   → "lock wait timeout" 로그 확인
6) DB show processlist 또는 PESSIMISTIC 락 보유자 확인
7) 임시 조치: 락 보유 트랜잭션 종료 / DB 연결 재시작
8) 사후: 락 타임아웃을 일으킨 거래 추적 → idempotency_key 로
   /internal/payments/check 로 결과 확인
```

---

## 2. 시나리오 B — 결제 타임아웃 · 서버 사망 시 정합성

### 2.1 무엇이 위험한가

qr-service가 capture를 호출했는데 응답이 안 돌아온 경우, 진실은 둘 중 하나다.

- (a) 실제로 monolith 측 capture가 실패했다 (자금 차감 안 됨)
- (b) 자금은 이미 차감됐는데 응답만 못 받았다

무지성 재시도하면 (b)에서 **중복 차감**. 그래서:

1. capture 호출은 **재시도 1회 후 fail-fast** (`writeOnly` Retry 프로필)
2. 실패 시 PaymentIntent → `UNCERTAIN` 상태 전이
3. 클라이언트엔 `202 Accepted + Retry-After`
4. `PaymentRecoveryService`가 10초 주기로 별도 확인 — `/internal/payments/check?idempotencyKey=...` 결과를 보고 `APPROVED` 또는 `ROLLED_BACK` 으로 확정

이 흐름이 **운영 중 살아있는지** 메트릭/트레이스로 본다.

### 2.2 핵심 메트릭 (이미 구현됨)

```promql
# 현재 UNCERTAIN 개수
payment_uncertain_count{application="qr-service"}

# 가장 오래된 UNCERTAIN의 나이(초)
payment_uncertain_oldest_age_seconds{application="qr-service"}
```

**정상 기준선** (스케줄러 fixedRate=10초 기준):

| 메트릭 | 정상 | 경고 | 심각 |
|---|---|---|---|
| `payment_uncertain_count` | 0~3 | 10 이상 5분 지속 | 50 이상 |
| `payment_uncertain_oldest_age_seconds` | < 30 | 60 이상 | 300 이상 |

`oldest_age`가 60초를 넘는다는 건 **스케줄러가 멈췄거나, 외부 호출 자체가 실패하고 있거나**.

### 2.3 권장 추가 카운터

복구 스케줄러가 무엇을 하고 있는지 보이도록 다음 카운터를 권장한다 (현재 미구현 — 추가 필요).

```java
// PaymentRecoveryService 안에 등록
private final Counter recoveryApproved;     // tag: result=approved
private final Counter recoveryRolledBack;   // tag: result=rolled_back
private final Counter recoveryStillUncertain; // tag: result=still_uncertain
private final Counter recoveryError;        // tag: result=error

// FundsService.capture 결과
private final Counter captureApproved;
private final Counter captureUncertain;
private final Counter captureFailed;
```

```promql
# 복구 처리 결과 분포
sum by (result) (rate(payment_recovery_attempts_total[5m]))

# 캡처 결과 분포 (분당)
sum by (result) (rate(payment_capture_outcome_total[1m]))

# 복구가 한 번에 정리하지 못한 비율 — 누적되면 백로그
sum(rate(payment_recovery_attempts_total{result="still_uncertain"}[5m]))
/
sum(rate(payment_recovery_attempts_total[5m]))
```

### 2.4 AlertManager 규칙 (Prometheus)

```yaml
# monitoring/alerts.yml (신규 — Prometheus rule_files에 등록)
groups:
- name: keeping-payment-safety
  rules:

  - alert: PaymentUncertainAgingHigh
    expr: payment_uncertain_oldest_age_seconds > 60
    for: 2m
    labels: { severity: warning }
    annotations:
      summary: "UNCERTAIN 결제가 60초 이상 미해결"
      description: "PaymentRecoveryService 동작 또는 monolith /internal/payments/check 응답 확인 필요"

  - alert: PaymentUncertainAgingCritical
    expr: payment_uncertain_oldest_age_seconds > 300
    for: 1m
    labels: { severity: critical }

  - alert: PaymentUncertainBacklog
    expr: payment_uncertain_count > 50
    for: 5m
    labels: { severity: critical }

  - alert: WalletClientCircuitOpen
    expr: resilience4j_circuitbreaker_state{name="walletClient"} == 1
    for: 2m
    labels: { severity: warning }
    annotations:
      summary: "walletClient CB가 OPEN — 결제 캡처 차단됨"

  - alert: RecoverySchedulerStalled
    # 평소 10초마다 한 번 이상은 시도가 일어나야 함
    expr: rate(payment_recovery_attempts_total[2m]) == 0 and payment_uncertain_count > 0
    for: 3m
    labels: { severity: critical }
    annotations:
      summary: "UNCERTAIN이 있는데 복구 시도가 멈췄음 (스케줄러 의심)"
```

### 2.5 Brave Tracing — 한 결제의 두 trace 묶기

한 결제는 **두 개의 trace**로 나뉜다.

- **Trace 1 (사용자 요청)**: `PaymentApprovalController.approve` → `FundsService.capture` → `WalletClient.capture` → monolith `InternalWalletController.capture` (응답 없음 — UNCERTAIN으로 전이)
- **Trace 2 (스케줄러 복구)**: `@Scheduled recoverPeriodically` → `WalletClient.checkPaymentForRecovery` → monolith `InternalPaymentController.check`

두 trace를 **`intentPublicId`** 또는 **`idempotencyKey`** 로 연결한다. 로그에 항상 두 값을 남기는 컨벤션을 두면 grep 한 번으로 두 trace가 다 묶인다.

```java
// PaymentRecoveryService 안
log.info("recovery start intentPublicId={} idempotencyKey={} traceId={}",
        intent.getPublicId(), idemKey, MDC.get("traceId"));
```

운영 중 인시던트 분석:

```bash
# UNCERTAIN으로 남은 한 건의 publicId 골라
PUBLIC_ID="b3b5..."

# 두 trace 모두 잡힘 (생성 trace + 복구 trace)
docker logs backend-monolith-1 backend-qr-service-1 2>&1 | grep "$PUBLIC_ID"
```

### 2.6 Grafana 대시보드 구성 (시나리오 B 패널)

대시보드 이름: **Keeping — Payment Integrity**

| Row | 패널 | 쿼리 |
|---|---|---|
| Header | 현재 UNCERTAIN 수 (Stat, threshold 색) | `payment_uncertain_count` |
| Header | 가장 오래된 UNCERTAIN 나이 (Stat) | `payment_uncertain_oldest_age_seconds` |
| Trend | UNCERTAIN 시계열 | `payment_uncertain_count` time series |
| Trend | 복구 결과 분포 (stack bar) | `rate(payment_recovery_attempts_total[5m]) by result` |
| Trend | capture 결과 분포 (stack bar) | `rate(payment_capture_outcome_total[1m]) by result` |
| Resilience | walletClient CB state (heatmap/색) | `resilience4j_circuitbreaker_state{name="walletClient"}` |
| Resilience | walletClient 차단 호출 수 | `rate(...not_permitted_calls_total[1m])` |
| Capacity | monolith `/internal/wallets/.../capture` P95 | `http_server_requests_seconds_bucket{uri=~"/internal/wallets/.*/capture"}` |
| Audit | 최근 24시간 PaymentIntent 상태 분포 (단발 query) | DB에 직접 (Grafana SQL data source 또는 별도 게이지) |

### 2.7 인시던트 런북 — "monolith 죽었다 살아남"

```
1) 알람: WalletClientCircuitOpen + PaymentUncertainAgingHigh 동시 발생
2) Grafana — uncertain_count 시계열이 계단식으로 상승 중
3) 즉시 확인:
   curl -s http://localhost:8080/actuator/health   # monolith 상태
   curl -s http://localhost:8081/actuator/health   # qr-service 상태
   curl -s http://localhost:8081/actuator/circuitbreakers | jq '.circuitBreakers[] | {name, state}'
4) monolith down 확인 → 복구 (재배포/재시작)
5) 복구 후:
   - walletClient CB가 HALF_OPEN → CLOSED 로 자가 복구되는지 확인 (~30초)
   - PaymentRecoveryService 로그에서 `recovery start intentPublicId=...` 가 줄줄이 나오는지 확인
   - uncertain_count 가 5분 내 0 으로 수렴해야 정상
6) 5분 지나도 잔여 UNCERTAIN > 0:
   - DB 직접 조회:
     SELECT public_id, idempotency_key, created_at
     FROM payment_intent
     WHERE status = 'UNCERTAIN'
     ORDER BY created_at;
   - 각 건마다 monolith 에 직접 확인:
     curl -H "X-Internal-Auth: $TOKEN" \
       "http://monolith:8080/internal/payments/check?idempotencyKey=$KEY"
   - 응답이 "DONE" 이면 → DB 에서 status=APPROVED 로 수동 갱신
   - 응답이 "NOT_FOUND" 이면 → status=ROLLED_BACK, 잔액 무관
7) 사후: 어떤 계정/매장에서 어떤 traceId 로 시작됐는지 정리
```

---

## 3. 단계적 도입 로드맵

| Phase | 내용 | 파일 |
|---|---|---|
| 1 (지금) | 두 서비스 scrape, 기본 actuator/Resilience4j 메트릭, `payment_uncertain_*` | ✅ 구현됨 |
| 2 | 추가 카운터 — `qr_webhook_publish_total`, `payment_recovery_attempts_total`, `payment_capture_outcome_total` | `QrServiceWebhookPublisher`, `PaymentRecoveryService`, `FundsService` |
| 3 | Grafana 대시보드 2종 import (Service Split Health / Payment Integrity) | `monitoring/grafana/dashboards/` (신규) |
| 4 | AlertManager 룰 + 알람 채널 (Slack 등) | `monitoring/alerts.yml`, `alertmanager.yml` |
| 5 | 운영 sampling 0.1 + 로그 컨벤션(`intentPublicId`/`idempotencyKey` 항상 포함) | `application-prod.yml`, 로깅 가이드 |
| 6 (선택) | Loki + Promtail — Grafana에서 traceId 클릭 → 양쪽 서비스 로그 조회 | `docker-compose.yml` 확장 |
| 7 (선택) | Tempo/Zipkin — 트레이스 시각화 | 서비스 수가 3개 이상이 되면 도입 |

Phase 2~4는 **서비스 무중단** 으로 적용 가능하며, 이게 갖춰지면 본 문서의 두 시나리오가 모두 사람 눈으로 잡힌다.

---

## 4. 관련 문서

- [`patterns/observability.md`](../기술패턴/observability.md) — 일반론, 트레이스 전파 메커니즘
- [`patterns/resilience.md`](../기술패턴/resilience.md) — Circuit Breaker 임계값과 UNCERTAIN 전이 코드
- [`patterns/concurrency-and-idempotency.md`](../기술패턴/concurrency-and-idempotency.md) — 멱등성 키 의미 (수동 복구 시 사용)
- [`patterns/caching.md`](../기술패턴/caching.md) — PUSH Webhook 설계
- [`operations/aws-load-test.md`](./aws-load-test.md) — 부하 테스트 결과 분석
