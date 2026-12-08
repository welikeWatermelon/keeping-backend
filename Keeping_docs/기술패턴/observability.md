---
title: 관측성 (Observability)
tags: [기술패턴]
created: 2026-12-06
updated: 2026-12-06
---

# 관측성 (Observability)

## 1. 세 축

- **Metrics**: `Micrometer + Prometheus`. JVM/HTTP/커스텀 지표 수집.
- **Tracing**: `Micrometer Tracing + Brave`. 서비스 간 TraceId 전파.
- **Logging**: `Logback` + MDC에 `traceId`/`spanId` 주입.

## 2. 현재 스택

```
[monolith|qr-service]
    ├─ /actuator/health        (LB/헬스체크)
    ├─ /actuator/metrics
    ├─ /actuator/prometheus    ◄── Prometheus scrape
    │
    ├─ Micrometer Tracing (Brave)
    │    └─ sampling.probability: 1.0 (개발), 0.1 권장(운영)
    │
    └─ Brave Reporter → Zipkin (현재 비활성)
         management.zipkin.tracing.enabled: false
```

Zipkin/Tempo 같은 분산 추적 서버는 아직 띄우지 않고 **로그 기반 추적**을 쓴다. 두 서비스뿐이라 TraceId로 grep만 해도 분석이 된다.

## 3. TraceId 전파

### 3.1 자동 전파 (RestTemplate)

Spring Boot 3.x + Micrometer Tracing이 `RestTemplate`·`WebClient` 호출을 자동 계측한다. 호출자 쪽 `traceId`가 HTTP 헤더(`b3`, `traceparent`)로 실려 수신자가 같은 트레이스로 이어받는다.

```
고객 → Nginx → qr-service (traceId=abc123, span=01)
                     │  POST /internal/wallets/capture  (traceId=abc123)
                     ▼
                monolith   (traceId=abc123, span=02)
```

### 3.2 로그 패턴

```yaml
logging:
  pattern:
    level: "%5p [${spring.application.name:},%X{traceId:-},%X{spanId:-}]"
```

`spring.application.name`은 두 서비스가 각각 `monolith`, `qr-service`로 지정되어 있다. 로그 예:

```
INFO  [qr-service,abc123def456,01] PaymentIntentService - intent created
INFO  [monolith,abc123def456,02]  InternalWalletController - capture ok
```

같은 traceId로 두 서비스 로그를 합쳐 보면 전체 플로우가 재구성된다.

## 4. Actuator 엔드포인트

`application.yml`에서 노출 범위 지정.

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
  endpoint:
    health:
      show-details: always
  metrics:
    tags:
      application: ${spring.application.name}
```

| 엔드포인트 | 용도 |
|---|---|
| `/actuator/health` | LB/헬스체크. 자세한 상태 포함 |
| `/actuator/info` | 빌드 정보 |
| `/actuator/metrics` | 메트릭 목록과 상세값 |
| `/actuator/prometheus` | Prometheus scrape 포맷 |
| `/actuator/circuitbreakers` (qr-service) | Resilience4j CB 상태 |

## 5. `monitoring/` 폴더

`backend/monitoring/` 에 Prometheus + Grafana 구성 예시가 들어 있다(자세한 내용은 폴더 내 `prometheus.yml` 참조).

현재 `monitoring/prometheus.yml`의 실제 내용:

```yaml
global:
  scrape_interval: 15s

scrape_configs:
  - job_name: 'spring-boot-app'
    metrics_path: '/actuator/prometheus'
    static_configs:
      - targets: ['host.docker.internal:8080']
```

현재는 **monolith(8080)만 스크레이프** 설정되어 있다. qr-service(8081)는 누락된 상태 — MSA 구성을 감시하려면 다음과 같이 확장해야 한다:

```yaml
scrape_configs:
  - job_name: 'keeping-monolith'
    metrics_path: /actuator/prometheus
    static_configs:
      - targets: ['monolith:8080']
  - job_name: 'keeping-qr-service'
    metrics_path: /actuator/prometheus
    static_configs:
      - targets: ['qr-service:8081']
```

`monitoring/load-tests/results/` 에는 k6 부하 테스트의 기준선 결과가 쌓여 있다. 성능 회귀 감지에 활용.

## 6. 자주 보는 메트릭

```promql
# 애플리케이션 전반
http_server_requests_seconds_count{application="qr-service", uri="/payments/{id}/approve"}
http_server_requests_seconds{application="qr-service", quantile="0.95"}

# Resilience4j (qr-service)
resilience4j_circuitbreaker_state{name="walletClient"}
resilience4j_retry_calls{name="walletClient", kind="failed_with_retry"}

# JVM
jvm_memory_used_bytes{area="heap"}
jvm_gc_pause_seconds_count
```

## 7. 운영 권장

- **샘플링**: 기본 `1.0` (개발용). 프로덕션은 `management.tracing.sampling.probability: 0.1` 이하 권장.
- **Zipkin/Tempo 도입 시점**: 서비스 수가 늘거나 한 요청이 5개 이상 홉을 거치면 시각화 서버를 띄울 가치가 있다.
- **알람 기준 예시**:
  - `resilience4j_circuitbreaker_state` == 1 (OPEN) 지속 2분 → Slack 알람
  - `http_server_requests_seconds{quantile="0.95"} > 0.5` → P95 경고
  - `jvm_memory_used_bytes / jvm_memory_max_bytes > 0.85` → 힙 포화 경고

## 8. 관련 문서

- [[resilience]] — CB 메트릭 해석
- [[aws-load-test]] — 부하 테스트 결과 수집
- [[service-communication]] — TraceId 전파 구간
- [[04-monitoring]] — 관측성 패턴의 모니터링 학습 배경
- [[Observability고도화todoList]] — 관측성 패턴의 고도화 계획
- [[03-error-tracking]] — 에러 추적 학습이 관측성 패턴으로 발전
