---
title: 04. 모니터링 — 메트릭, 대시보드, 알람
tags: [아카이브, 학습]
created: 2026-12-06
updated: 2026-12-06
---

# 04. 모니터링 — 메트릭, 대시보드, 알람

> Keeping 백엔드(monolith + qr-service)의 관측성(Observability) 스택을 실제 코드/설정에 근거해 설명한다. 이 문서는 **Metrics + 대시보드 + Alerting**에 집중한다. Logs/Traces는 별도 문서에서 다룬다.
> 본 문서의 서술은 `backend/monitoring/prometheus.yml`, 두 서비스의 `application.yml`의 `management` 블록, `docker-compose.msa.yml`, `docs/operations/aws-load-test.md`, `docs/portfolio/loadtest-results.md`의 실제 상태를 기반으로 작성됐다.

---

## 0. 개요 — 왜 모니터링인가

### 0.1 "느려졌다"를 숫자로 증명하는 수단

운영 중 가장 흔한 리포트는 "최근 결제가 좀 느린 것 같다"이다. 이 한 문장을 숫자로 치환하지 못하면 다음 두 가지 문제가 생긴다.

1. **재현 불가**: 재현이 안 되면 원인 분석이 추측으로 전락한다.
2. **개선 여부 판정 불가**: 배포 후 "나아졌다/아니다"를 판단할 기준이 없다.

모니터링은 "어제의 p95 latency는 380ms였고, 오늘은 620ms다. 같은 시간대 RPS는 거의 동일하다. 따라서 단순 트래픽 증가가 아니다"라는 식의 **정량적 관찰·비교**를 가능하게 만든다.

Keeping 프로젝트에서 대표적 사례는 `docs/portfolio/loadtest-results.md`의 Test 2다. 캐시 모드(NONE/PULL/PUSH)에 따라 intent p95 가 **1084ms → 262ms로 76% 개선**됐다는 주장을 **그래프·숫자**로 입증했기에 PUSH 모드 채택이 설득력을 가진다.

### 0.2 3-pillars of Observability

| 축 | 형태 | Keeping 구현 | 사용 목적 |
|---|---|---|---|
| **Metrics** | 숫자 시계열 | Micrometer → Prometheus `/actuator/prometheus` | "전반적 건강" 상태 파악, 알람 |
| **Logs** | 텍스트 이벤트 | Logback + MDC(`traceId`, `spanId`) | 특정 사건의 문맥 파악 |
| **Traces** | 요청 단위 경로 | Micrometer Tracing + Brave (Zipkin reporter **비활성**) | 여러 서비스/컴포넌트를 건너 요청 흐름 추적 |

현재 Keeping은 Zipkin 서버를 띄우지 않고 **traceId를 로그에 주입하는 수준**까지만 트레이싱을 활용한다(`application.yml` 의 `management.zipkin.tracing.enabled: false` 참고). 본 문서는 **Metrics + 대시보드**에 집중하고, Logs/Traces는 필요한 만큼만 언급한다.

### 0.3 이 문서가 커버하는 범위

- 무엇이 실제로 수집되고 있는가 (Micrometer 기본 + Keeping 커스텀)
- 어떻게 수집되는가 (Spring Boot Actuator + Prometheus Pull)
- 어디서 보는가 (Grafana — 현재 구성 상태와 권장 대시보드)
- 무엇을 알람으로 걸 것인가 (임계값과 근거)
- 부하테스트·장애 격리 검증과 어떻게 결합되는가

---

## 1. 메트릭 수집 — Micrometer + Prometheus

### 1.1 Spring Boot Actuator 엔드포인트

두 서비스 모두 `management` 블록에서 동일한 설정을 사용한다.

```yaml
# monolith/src/main/resources/application.yml  (L46-63)
# qr-service/src/main/resources/application.yml (L55-72)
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
  tracing:
    sampling:
      probability: 1.0   # 개발 기준 100%. 운영에서는 0.1 권장
    enabled: true
  zipkin:
    tracing:
      enabled: false
```

핵심 엔드포인트는 세 개다.

| 엔드포인트 | 용도 |
|---|---|
| `GET /actuator/health` | 컨테이너 헬스체크 (compose `healthcheck`) |
| `GET /actuator/metrics` | 사람이 브라우저로 보는 JSON 메트릭 |
| `GET /actuator/prometheus` | Prometheus가 **스크레이프**해 가는 텍스트 포맷 |

`management.metrics.tags.application: ${spring.application.name}` 설정으로 **모든 메트릭에 `application=` 라벨이 자동 부착**된다. Prometheus에서 `application="monolith"` vs `application="qr-service"` 로 손쉽게 분리할 수 있다.

### 1.2 Micrometer가 기본 제공하는 메트릭

Spring Boot가 자동 설정하는 메트릭 중 실전에서 가장 자주 참조하는 것들.

| 메트릭 이름 | 의미 | 대표 라벨 |
|---|---|---|
| `http_server_requests_seconds` (히스토그램) | 엔드포인트별 요청 latency | `uri`, `method`, `status`, `outcome` |
| `http_server_requests_seconds_count` | 요청 수 (누적) | 동일 |
| `jvm_memory_used_bytes` | 힙·논힙 메모리 사용량 | `area`, `id` |
| `jvm_gc_pause_seconds` | GC 일시정지 시간 | `action`, `cause` |
| `jvm_threads_live_threads` | 살아있는 스레드 수 | — |
| `hikaricp_connections_active` | HikariCP 풀의 활성 커넥션 | `pool` |
| `hikaricp_connections_pending` | 커넥션 대기 중인 스레드 | `pool` |
| `jdbc_connections_max` | 풀 최대치 | `name` |
| `logback_events_total` | 로그 이벤트 수 | `level` (INFO/WARN/ERROR) |
| `process_cpu_usage` | JVM 프로세스 CPU 사용률 | — |
| `system_load_average_1m` | OS 1분 Load Average | — |

Keeping의 `spring.application.name`이 설정돼 있기 때문에 모든 라인에 `application="monolith"` (또는 `qr-service`)가 추가로 붙는다. 이를 활용해 같은 메트릭 이름으로 **서비스 간 비교**가 가능하다.

### 1.3 Prometheus의 Pull 모델

`monitoring/prometheus.yml`:

```yaml
global:
  scrape_interval: 15s

scrape_configs:
  - job_name: 'spring-boot-app'
    metrics_path: '/actuator/prometheus'
    static_configs:
      - targets: ['host.docker.internal:8080']
```

- **15초 간격**으로 Prometheus가 대상 엔드포인트를 **HTTP GET**해 메트릭을 끌어온다(Pull).
- 현재 `prometheus.yml`은 **monolith(8080)만 타겟**으로 잡혀 있다. qr-service(8082)는 미등록. → 학습 차원에서 "왜 qr-service도 넣어야 하는지"를 3장에서 다룬다.
- `host.docker.internal`은 Docker Desktop(Windows/Mac)에서 컨테이너가 호스트를 가리키는 특수 DNS다. EC2 리눅스에서는 `extra_hosts` 설정이 필요하거나 서비스명(`monolith`, `qr-service`)을 사용해야 한다.

#### 왜 Pull인가 (Push와의 비교)

| 항목 | Pull (Prometheus) | Push (StatsD, Graphite) |
|---|---|---|
| 장애 감지 | 스크레이프 실패 자체가 신호 (`up == 0`) | 앱이 죽으면 조용히 전송 중단 — 구별 어려움 |
| 네트워크 방향 | 모니터링 서버 → 앱 | 앱 → 모니터링 서버 |
| 서비스 디스커버리 | 필요 (static/DNS/Consul/K8s) | 불필요 (앱이 주소를 알아서 보냄) |
| 단기 작업(Cron, Job) | 불리 (곧 죽어서 스크레이프 타이밍 놓침) | 유리 → Push gateway 패턴 필요 |

Keeping은 장기 실행 컨테이너 두 개(monolith/qr-service)이므로 **Pull이 자연스럽다**. 장애 시 `up{job="..."} == 0`으로 즉시 감지할 수 있다는 것이 결정적 장점이다.

### 1.4 대안 — 왜 Micrometer + Prometheus를 선택했는가

| 대안 | 장점 | 탈락 이유 |
|---|---|---|
| **Datadog APM** | 설치 쉬움, UI 훌륭, 트레이스/로그 통합 | **비용**(월/호스트), 외부 SaaS 데이터 주권 |
| **New Relic** | APM 강력, Java Agent 자동 계측 | 역시 비용. 학습 프로젝트에 과함 |
| **CloudWatch Embedded Metric** | AWS 네이티브, IAM 통합 | 벤더 락인, GUI·쿼리가 약함 |
| **OpenTelemetry Collector + 벤더** | 중립적 표준 | 러닝커브, Keeping 규모엔 Prom 단일로 충분 |

Micrometer + Prometheus는 **OSS · Spring Boot 표준 통합 · Kubernetes/CNCF 생태계**를 고려할 때 현재 단계에선 가장 교과서적 선택이다. Brave 트레이싱과도 자연스럽게 연동된다.

---

## 2. Keeping의 커스텀 메트릭 (monolith + qr-service)

### 2.1 qr-service가 특별히 관리해야 하는 도메인 지표

qr-service는 결제의 **가장 얇은 꼬리**에 해당한다. 지표의 정밀도가 곧 신뢰도다. 다음 지표는 Micrometer 커스텀 메트릭으로 **명시적으로 관리**해야 한다.

| 지표 | Meter 타입 | 권장 이름 | 태그 |
|---|---|---|---|
| PaymentIntent 상태 전이 수 | Counter | `keeping_payment_intent_transitions_total` | `from`, `to` (PENDING→APPROVED 등) |
| UNCERTAIN 발생 건수 | Counter | `keeping_payment_intent_uncertain_total` | `cause` (timeout, circuit_open) |
| UNCERTAIN 복구 성공/실패 | Counter | `keeping_payment_recovery_total` | `result` (approved, rolled_back, still_uncertain) |
| UNCERTAIN 큐 길이 | Gauge | `keeping_payment_intent_uncertain_queue` | — |
| 자금 캡처 latency | Timer | `keeping_funds_capture_seconds` | `outcome` (success, timeout, circuit_open) |
| QR 토큰 발급 수 | Counter | `keeping_qr_token_issued_total` | — |
| QR 스캔 결과 | Counter | `keeping_qr_scan_total` | `result` (hit, expired, mismatch) |
| Idempotency replay 수 | Counter | `keeping_idempotency_replay_total` | `endpoint` |

qr-service의 도메인 상태 머신(`PENDING → APPROVED / DECLINED / CANCELED / EXPIRED / UNCERTAIN → ROLLED_BACK`)이 있기 때문에, **전이 카운터**만 정확히 기록해도 시스템의 건강 상태를 80% 이상 파악할 수 있다. 예를 들어 `UNCERTAIN → ROLLED_BACK`이 평소 대비 10배로 치솟으면 외부 월렛 API의 장애를 강력히 의심할 수 있다.

> [!warning]
> `docs/portfolio/loadtest-results.md` "Recommendations" 4번 항목에서도 **"Circuit Breaker 상태 모니터링(Actuator + Prometheus)"** 및 **"캐시 히트율 모니터링"** 을 명시적으로 권고하고 있다. 본 문서의 권장은 그 연장선이다.

### 2.2 Micrometer 태그 전략

Keeping은 이미 `application`이라는 글로벌 태그를 갖는다(§1.1). 도메인 메트릭을 추가할 때 지키면 좋은 원칙.

1. **카디널리티 주의**: `userId`, `intentPublicId` 같이 고유값이 무한히 늘어나는 값은 **태그로 쓰지 말 것**. 시계열이 폭발해 Prometheus 메모리를 갉아먹는다.
2. **결과 종류(outcome)를 태그화**: `outcome="success|timeout|circuit_open|rolled_back"` 같이 유한한 상태 집합을 태그로 쓰면 필터/분기 쿼리가 쉬워진다.
3. **서비스 경계 식별**: qr-service가 monolith를 호출하는 클라이언트 메트릭은 `remote="monolith", endpoint="/internal/wallets/capture"` 식으로 표기.

### 2.3 대안 — 왜 Micrometer인가

| 대안 | 특징 | 탈락 이유 |
|---|---|---|
| Prometheus Java client 직접 사용 | `io.prometheus.client` 라이브러리 | Spring 자동 계측 혜택 못 받음, 엔드포인트·태그 수동화 |
| StatsD → Prometheus exporter | 전통 스택 | Push 기반, UDP 유실, 2단계 파이프 |
| **Micrometer** ✅ | 벤더 중립(Prometheus/Datadog/New Relic 바꿔끼움), Spring Boot Auto-Config | 현재 선택 |

Micrometer의 또 하나의 중요한 장점은 **Resilience4j·Brave·HikariCP·Caffeine·WebClient 등이 모두 Micrometer로 메트릭을 노출**한다는 점이다. 아래 3장에서 그 예를 본다.

---

## 3. Resilience4j 메트릭 통합

### 3.1 자동 노출

qr-service는 `resilience4j-micrometer` 의존성을 통해 다음 메트릭을 **별도 코드 없이** `/actuator/prometheus`에 공개한다.

| 메트릭 | 의미 | 라벨 |
|---|---|---|
| `resilience4j_circuitbreaker_state` (Gauge) | 현재 상태 (0=CLOSED, 1=OPEN, 2=HALF_OPEN 등) | `name` (strict/lenient/recovery/customerClient) |
| `resilience4j_circuitbreaker_calls_total` (Counter) | 호출 수 | `name`, `kind` (successful/failed/ignored) |
| `resilience4j_circuitbreaker_buffered_calls` | 슬라이딩 윈도 내 버퍼된 호출 | `name`, `kind` |
| `resilience4j_circuitbreaker_slow_calls` | 느린 호출 수 | `name`, `kind` |
| `resilience4j_retry_calls_total` | 재시도 결과 | `name`, `kind` (successful_without_retry, successful_with_retry, failed_with_retry) |

qr-service/CLAUDE.md 에 따르면 **Circuit Breaker 임계값은 strict 40%, lenient 70%, recovery 60%** 로 다르게 설정돼 있다. 따라서 이름별 분리 관찰이 필수다.

### 3.2 대시보드에서 보는 것

- **OPEN 지속 시간 알람**: `resilience4j_circuitbreaker_state{name="strict"} == 1` 이 1분 이상 지속되면 페이지.
- **실제 실패율**: PromQL로 실패 비율을 계산.

  ```promql
  rate(resilience4j_circuitbreaker_calls_total{kind="failed"}[5m])
  /
  rate(resilience4j_circuitbreaker_calls_total[5m])
  ```

- **느린 호출 비율**: 타임아웃 근처에서 실패 직전 신호.

`docs/portfolio/loadtest-results.md`의 **Test 3(Circuit Breaker 장애 격리)** 에서는 38초에 OPEN, 150초에 CLOSED로 복귀하는 라이프사이클이 그대로 메트릭에 찍혀야 한다. 이 곡선을 Grafana에서 단일 패널로 보는 것이 **Circuit Breaker의 진짜 존재 가치**다.

---

## 4. Prometheus 설정 (`monitoring/`)

### 4.1 현재 파일

`backend/monitoring/prometheus.yml` (전체):

```yaml
global:
  scrape_interval: 15s

scrape_configs:
  - job_name: 'spring-boot-app'
    metrics_path: '/actuator/prometheus'
    static_configs:
      - targets: ['host.docker.internal:8080']
```

15초 주기, 단일 타겟(monolith). 이것이 **실제 현재 상태**다.

### 4.2 학습용 권장 보강판

```yaml
global:
  scrape_interval: 15s
  evaluation_interval: 15s   # 알람 규칙 평가 주기

scrape_configs:
  - job_name: 'monolith'
    metrics_path: '/actuator/prometheus'
    static_configs:
      - targets: ['monolith:8080']
        labels: { service: 'monolith' }

  - job_name: 'qr-service'
    metrics_path: '/actuator/prometheus'
    static_configs:
      - targets: ['qr-service:8082']
        labels: { service: 'qr-service' }

  - job_name: 'node-exporter'
    static_configs:
      - targets: ['node-exporter:9100']

rule_files:
  - /etc/prometheus/rules/*.yml
```

- `evaluation_interval`: 알람 규칙이 얼마나 자주 평가되는지.
- `retention`: 실행 플래그 `--storage.tsdb.retention.time=15d` 기본값. 로컬·소형 환경에 충분.
- `node-exporter`: OS 레벨 CPU/메모리/디스크/네트워크. 컨테이너 내부 JVM만으론 호스트 포화를 알 수 없다.

### 4.3 대안 — 장기 저장

| 옵션 | 목적 | Keeping 상황 |
|---|---|---|
| **Thanos / Cortex / Mimir** | 수 개월~수 년 보관, 멀티 클러스터 쿼리 | 과함. 아직 단일 클러스터, 학습용 보관 15일로 충분 |
| **InfluxDB** | 시계열 DB, 장기보관 + 다운샘플링 | Prom 하나로 충분해 이원화 필요성 없음 |
| **Remote Write → S3 (Prometheus Agent + Thanos)** | 싼 장기보관 | 운영팀 없으면 관리 부담 |

**결론**: 현 단계는 단일 Prometheus + 15일 retention. 부하테스트 결과는 별도로 `.md`/JSON 리포트로 남겨 장기 보관한다(`docs/portfolio/loadtest-results.md`가 그 예시).

---

## 5. Grafana 대시보드

### 5.1 현재 구성 상태

`backend/monitoring/` 디렉토리에는 `prometheus.yml`과 k6 스크립트 컬렉션(`load-tests/`)만 존재한다. **Grafana provisioning 파일이나 대시보드 JSON은 아직 없다.**

`docs/operations/aws-load-test.md` 8장에서는 **선택적으로** Prometheus/Grafana 컨테이너를 추가하는 예시 스니펫을 제공한다:

```yaml
prometheus:
  image: prom/prometheus:latest
  ports: ["9090:9090"]
  volumes:
    - ./monitoring/prometheus.yml:/etc/prometheus/prometheus.yml

grafana:
  image: grafana/grafana:latest
  ports: ["3000:3000"]
  environment:
    GF_SECURITY_ADMIN_PASSWORD: admin
```

즉 **현재 `docker-compose.msa.yml` 본체에는 prometheus/grafana가 포함돼 있지 않다**. 필요 시 위 스니펫을 compose에 덧붙이는 구조.

### 5.2 권장 대시보드 — 핵심 패널 10개

실제 Keeping 현장에서 가장 가치 높은 순서.

| # | 패널 | 쿼리 골자 | 왜 이 패널인가 |
|---|---|---|---|
| 1 | **RPS (엔드포인트별)** | `sum(rate(http_server_requests_seconds_count[1m])) by (uri)` | 어디에 부하가 가나 (**R** of RED) |
| 2 | **Latency p50/p95/p99** | `histogram_quantile(0.95, sum(rate(http_server_requests_seconds_bucket[5m])) by (le, uri))` | 사용자 체감 속도 (**D** of RED) |
| 3 | **에러율** | `sum(rate(http_server_requests_seconds_count{status=~"5.."}[5m])) / sum(rate(http_server_requests_seconds_count[5m]))` | (**E** of RED) |
| 4 | **JVM heap / GC pause** | `jvm_memory_used_bytes{area="heap"}`, `rate(jvm_gc_pause_seconds_sum[1m])` | GC 스파이크는 latency 스파이크와 동반 |
| 5 | **DB pool active/idle/pending** | `hikaricp_connections_active`, `hikaricp_connections_pending` | pending > 0 = 병목 발생 중 |
| 6 | **Redis ops/sec** | Micrometer `cache_*` 메트릭 또는 Redis Exporter | 캐시 미스 급증 시 모놀리스 부하로 파급 |
| 7 | **Circuit Breaker state** (strict/lenient/recovery 3종) | `resilience4j_circuitbreaker_state` | 장애 격리 동작 확인 |
| 8 | **PaymentIntent 상태 transitions** | `rate(keeping_payment_intent_transitions_total[5m])` by (to) | 비정상 상태 분포 이상 탐지 |
| 9 | **UNCERTAIN 복구 큐 길이** | `keeping_payment_intent_uncertain_queue` | 길이가 줄지 않으면 스케줄러 문제 |
| 10 | **외부 API(Toss/FCM) 호출 latency** | Micrometer RestTemplate/WebClient 자동 메트릭 | 외부 의존 병목 식별 |

### 5.3 왜 이 10개 — RED + USE

두 프레임워크의 교집합을 채운다.

- **RED (서비스 관점)**
  - **R**ate = 초당 요청 수 (1번)
  - **E**rrors = 에러율 (3번)
  - **D**uration = latency (2번)
- **USE (리소스 관점, Brendan Gregg)**
  - **U**tilization = CPU/힙 사용률 (4, 5번)
  - **S**aturation = pending 큐 길이 (5번의 pending, 9번)
  - **E**rrors = (3, 7번)

추가로 **도메인 특화 3개**(7, 8, 9번)를 올려 Keeping 고유의 결제 흐름을 관찰한다. 10번은 가장 흔한 장애 원인인 "외부 API 느려짐"을 가시화한다.

---

## 6. 알람 (Alerting)

### 6.1 Alertmanager — 현재 미도입

`backend/monitoring/` 에는 `alerts.yml`/`alertmanager.yml` 이 없다. 현재는 **대시보드 수동 관찰 + k6 threshold** 방식. 아래는 학습·도입 가이드다.

### 6.2 권장 알람 규칙 예시

```yaml
# monitoring/rules/keeping-alerts.yml (권장)
groups:
  - name: keeping-api
    rules:
      - alert: HighLatencyP95
        expr: |
          histogram_quantile(0.95,
            sum(rate(http_server_requests_seconds_bucket[5m])) by (le, application)
          ) > 0.5
        for: 5m
        labels: { severity: warning }
        annotations:
          summary: "{{ $labels.application }} p95 latency > 500ms (5m)"

      - alert: ErrorRateHigh
        expr: |
          sum(rate(http_server_requests_seconds_count{status=~"5.."}[3m]))
          /
          sum(rate(http_server_requests_seconds_count[3m])) > 0.01
        for: 3m
        labels: { severity: critical }

      - alert: CircuitBreakerOpen
        expr: resilience4j_circuitbreaker_state == 1
        for: 1m
        labels: { severity: critical }

      - alert: UncertainIntentAccumulation
        expr: keeping_payment_intent_uncertain_queue > 10
        for: 2m
        labels: { severity: warning }

      - alert: DbPoolSaturated
        expr: |
          hikaricp_connections_active / hikaricp_connections_max > 0.8
        for: 5m
        labels: { severity: warning }

      - alert: ServiceDown
        expr: up{job=~"monolith|qr-service"} == 0
        for: 1m
        labels: { severity: critical }
```

### 6.3 임계값 근거

| 임계값 | 근거 |
|---|---|
| p95 < 500ms | `loadtest-results.md` Test 2에서 intent p95 500ms 이하를 목표치로 사용. PUSH 모드가 262ms로 PASS했던 기준 그대로 |
| 에러율 < 1% | `loadtest-results.md` Test 1에서 error_rate 0~0.5% 관찰, 평시 1%는 이상 신호 |
| CB OPEN 1분 | Circuit Breaker 자체가 1분 이상 OPEN이면 재접속 루프가 반복 중이라는 뜻 |
| UNCERTAIN > 10 | 스케줄러 10초 주기(§2.1)인데 10건 이상 누적 = 복구 실패/정체 |
| DB pool 80% | HikariCP 경험칙. 90% 이상에서 `pending` 급증 |

### 6.4 대안

| 방식 | 장점 | 단점 |
|---|---|---|
| **Prometheus Alertmanager + Slack/Email** | OSS, 라우팅·억제(silence) 풍부 | 초기 설정 부담 |
| **Grafana Alerting (UI 기반)** | 대시보드에서 바로 설정 | 규칙 버전 관리 어려움(JSON export 필요) |
| **Alertmanager + PagerDuty** | 24/7 On-call 로테이션 | 비용, 팀 규모 필요 |
| **별도 cronjob + Slack Webhook** | 단순 | 상태 관리 없음(중복 알림) |

**권장**: Prometheus rule → Alertmanager → Slack. 임계치 규칙을 Git으로 관리(IaC)해야 변경 이력이 남는다.

---

## 7. 부하테스트와 모니터링 연계

### 7.1 k6 실행 중 실시간 관찰

`backend/monitoring/load-tests/` 에 k6 스크립트가 구조화돼 있다(smoke, load, stress, breakpoint 4 프로필). 실행 중 Grafana 대시보드를 열어두면:

- **예고된 부하 vs 실제 메트릭** 비교 (VU 증가에 비례해 RPS 패널이 증가하는지)
- **병목 식별**: latency 급등 → 어느 컴포넌트? (DB pool? 외부 API?)
- **임계점 탐지**: breakpoint 시나리오에서 latency가 꺾이는 VU 수

### 7.2 k6 → Prometheus Remote Write

k6 자체도 `--out experimental-prometheus-rw=...` 로 Prometheus에 메트릭을 쏠 수 있다. 그러면 다음이 가능하다.

- k6의 `http_req_duration`과 서버의 `http_server_requests_seconds` 를 **같은 시계열 DB**에서 비교.
- 네트워크 왕복 시간 = k6 측정치 - 서버 측정치.

### 7.3 수치 일치성의 의미

부하테스트 리포트와 실제 모니터링 대시보드의 숫자가 **큰 폭으로 다르면 한쪽의 신뢰도가 무너진다**. 예컨대 `loadtest-results.md`는 "approve p95 = 597ms (PUSH 모드)"라고 말하는데, 같은 시간대 Grafana가 1200ms를 보인다면

- 측정 구간이 다른가? (E2E vs 서버 내부)
- 샘플링이 다른가?
- 캐시 상태가 다른가?

를 추적해야 한다. 모니터링은 **부하테스트의 재현성/신뢰도 검증 도구**이기도 하다.

### 7.4 AWS 원격 부하테스트 구성에서의 모니터링

`docs/operations/aws-load-test.md` 기준 EC2 3서버(Nginx GW / Monolith / QR-Service) 구성이다.

- 각 EC2에 **Prometheus Agent**(또는 scrape 타겟 개방)를 두고 중앙 Prometheus가 pull.
- 또는 한 EC2에 Prometheus + Grafana 같이 띄우고, 보안 그룹으로 9090/3000 포트를 작업자 IP에만 허용.
- `docker stats`로 실시간 CPU/메모리를 SSH 세션에서 보는 것이 최소 대안 (현재 문서가 권장하는 수준).

---

## 8. 로그와의 연계

### 8.1 traceId 주입

두 서비스 모두 logging 패턴이 다음과 같다.

```yaml
logging:
  pattern:
    level: "%5p [${spring.application.name:},%X{traceId:-},%X{spanId:-}]"
```

Micrometer Tracing(Brave)이 MDC에 `traceId`/`spanId`를 넣어주기 때문에, 한 요청이 monolith → qr-service로 넘어가더라도 **같은 traceId**로 로그를 가로지를 수 있다.

### 8.2 메트릭 → 로그 drill-down 흐름

1. Grafana 알람: "p95 latency > 500ms, 5분 지속 (uri=/api/payments/intent/*)"
2. 대시보드 클릭 → 해당 시간 창으로 이동
3. 의심 요청의 traceId 추출 (Exemplar 기능 활용 시 그래프 포인트 클릭으로 즉시)
4. `grep traceId=<id>` 로 두 서비스 로그 동시 조회
5. 원인 식별 (외부 API 타임아웃 / DB 락 대기 / 서킷 오픈)

현재 Keeping은 `zipkin.tracing.enabled: false`로 **Zipkin 서버 없이 로그 grep이 최종 drill-down 수단**이다. 향후 Zipkin/Jaeger 도입 시 5단계는 UI 클릭 한 번으로 단축된다.

---

## 9. SLI / SLO 예시 (학습용)

### 9.1 용어 정리

- **SLI (Indicator)**: 측정 가능한 수치. 예: 결제 승인 API의 p95 latency.
- **SLO (Objective)**: 목표치. 예: "p95 < 500ms를 30일 중 99.5%의 시간 충족".
- **Error Budget**: 1 - SLO. 예: 99.5% → 한 달 3.6시간 장애 허용.

### 9.2 Keeping용 제안 SLO

| SLI | 제안 SLO | 근거 |
|---|---|---|
| `POST /payments/{id}/approve` p95 latency | < 1000ms, 99% 시간 | loadtest Test 2의 threshold |
| `POST /cpqr/{t}/initiate` p95 latency | < 500ms, 99% | 동일 |
| Approve 성공률 (5xx 제외) | > 99.5% | loadtest 에러율 < 1% 관측 |
| `POST /api/qr` 가용성 | > 99.9% | QR은 Redis 직접 + CB 영향 적음 |

### 9.3 Error Budget과 릴리즈 정책

Error budget이 0에 근접하면 **새 배포 동결(feature freeze)**, 안정화 우선. 남아있으면 **실험적 배포 허용**. Keeping은 현재 공식 SLO가 없지만, 도입 시 Prometheus → SLO 계산기(Pyrra/Sloth)로 budget burn rate를 시각화할 수 있다.

---

## 10. 실제 대시보드 접속 방법

### 10.1 현재 상태 요약

| 구성 | 포함 여부 | 파일 |
|---|---|---|
| `docker-compose.msa.yml` | Prometheus/Grafana **미포함** | nginx / monolith / qr-service / mysql / redis 만 |
| `backend/monitoring/` | `prometheus.yml` 만 존재 | Grafana provisioning·대시보드 JSON 없음 |
| AWS 운영 가이드 | Prom/Grafana **선택 스니펫** 제공 | `docs/operations/aws-load-test.md` 8장 |

### 10.2 가장 빠른 기동 방법 (학습용)

`backend/` 루트에서 `docker-compose.monitoring.yml` 을 추가로 만들어 함께 기동:

```bash
docker compose -f docker-compose.msa.yml -f docker-compose.monitoring.yml up -d
```

```yaml
# docker-compose.monitoring.yml  (신설 예시)
services:
  prometheus:
    image: prom/prometheus:latest
    container_name: keeping-prometheus
    volumes:
      - ./monitoring/prometheus.yml:/etc/prometheus/prometheus.yml:ro
    ports: ["9090:9090"]
    networks: [keeping-network]

  grafana:
    image: grafana/grafana:latest
    container_name: keeping-grafana
    environment:
      GF_SECURITY_ADMIN_USER: admin
      GF_SECURITY_ADMIN_PASSWORD: admin
    ports: ["3000:3000"]
    networks: [keeping-network]
    depends_on: [prometheus]

networks:
  keeping-network:
    external: true
```

### 10.3 접속 정보

| 도구 | URL | 기본 계정 |
|---|---|---|
| Prometheus | `http://localhost:9090` | — |
| Grafana | `http://localhost:3000` | `admin` / `admin` (최초 로그인 후 변경) |
| monolith Actuator | `http://localhost:8080/actuator/prometheus` | — |
| qr-service Actuator | 컨테이너 내부 `:8082/actuator/prometheus` (외부 포트 매핑 없음 — `ports`에 `8082:8082` 추가 또는 `docker compose exec`로 조회) |

Grafana 첫 설정:
1. Configuration → Data Sources → **Add Prometheus** → URL `http://prometheus:9090` (네트워크 내부)
2. Explore 탭에서 `up{job=~"monolith|qr-service"}` 입력, 두 서비스 모두 1이 나오면 정상
3. Dashboard → Import → **Spring Boot 2.1 Statistics (ID: 10280)** 또는 **JVM (Micrometer) (ID: 4701)** 임포트하여 기본 패널 확보

---

## 11. 모니터링 도구 비교표

| 도구 | Keeping 채택 | 장점 | 단점 |
|---|---|---|---|
| **Prometheus + Grafana** | ✅ (Prometheus 설정만, Grafana는 선택) | OSS, Spring Boot 표준, Pull 감지, 풍부한 커뮤니티 대시보드 | 장기 저장 부담, 알람 규칙 YAML 러닝커브 |
| Datadog | ✗ | 설치 쉬움, APM+Log+Metric 통합, Auto-instrumentation | 호스트당 과금, SaaS 외부 전송 |
| New Relic | ✗ | APM 강력, Java Agent 자동 | 비용, 코드 주입 방식 선호 안 될 수 있음 |
| ELK Stack (Elastic APM 포함) | ✗ | 로그 검색·시각화 강력 | 메트릭 시계열은 Prometheus만큼 최적 아님, 운영 부담 |
| CloudWatch | ✗ | AWS IAM 통합, 별도 인프라 불필요 | 벤더 락인, 대시보드·쿼리 표현력 제한, 커스텀 메트릭 비용 |
| OpenTelemetry Collector | 부분 | 벤더 중립 표준, 트레이스·메트릭·로그 단일 파이프라인 | 파이프라인 구성 러닝커브, 현 규모엔 오버엔지니어링 |

**판단 기준**: 프로젝트 규모(2 서비스 + MSA 전환 단계), 팀 사이즈(학습·포트폴리오 성격), 비용 제약 → **Prom + Grafana가 최적점**.

---

## 12. 면접 / 시험 대비 Q&A (14개)

**Q1. Pull vs Push 메트릭 모델 차이는? Keeping은 왜 Pull인가?**
A. Pull은 Prometheus가 주기적으로 앱의 `/actuator/prometheus`를 긁어 가고, Push는 앱이 수집 서버로 보낸다. Pull은 스크레이프 실패 = 서비스 다운 시그널로 활용 가능하고 서비스 디스커버리가 쉬워 장기 실행 웹서비스에 적합하다. Keeping은 monolith/qr-service 모두 장기 컨테이너이므로 Pull을 택했다.

**Q2. Micrometer vs Prometheus client 직접 사용 차이?**
A. Micrometer는 벤더 중립 파사드라 Prometheus/Datadog/New Relic로 백엔드를 바꿔도 코드가 그대로다. Spring Boot·Resilience4j·HikariCP·WebClient 등이 이미 Micrometer로 메트릭을 내보내므로 통합이 쉽다.

**Q3. Circuit Breaker에서 어떤 메트릭을 봐야 하나?**
A. `resilience4j_circuitbreaker_state`(0/1/2 gauge), `calls_total{kind=...}`(성공/실패), `slow_calls`(느린 호출), `failure_rate`. Keeping은 strict/lenient/recovery 3개의 CB가 있어 `name` 라벨로 분리 관찰해야 한다.

**Q4. RED method가 뭔가?**
A. Rate(요청률), Errors(에러율), Duration(지연). 사용자 관점 서비스 건강성 3지표. USE(Utilization/Saturation/Errors)는 리소스 관점.

**Q5. p95 latency 500ms 같은 SLO 임계값은 어떻게 정하나?**
A. ① 과거 부하테스트·운영 데이터로 현재 성능 측정 ② 사용자 체감 허용선(결제 승인은 대체로 1초 이내) ③ 목표는 현재와 지향치의 중간쯤부터 시작 후 달성 가능하면 조이기. Keeping의 approve <1000ms는 loadtest threshold를 기준으로 제안됐다.

**Q6. k6 결과와 Grafana 대시보드 수치가 다르면?**
A. 측정 구간 차이(네트워크 포함 E2E vs 서버 내부), 샘플링 차이, 동시 실행된 다른 부하, 캐시 상태(콜드/웜) 등을 점검. 양쪽이 같은 시간대 같은 시나리오에서 일관돼야 신뢰 가능.

**Q7. Grafana 없이 모니터링 가능한가?**
A. 가능. Prometheus 자체 UI(`:9090`)에서 쿼리·그래프를 볼 수 있다. 다만 여러 패널을 한 화면에 구성·공유하려면 Grafana가 사실상 필수.

**Q8. 현재 Keeping `prometheus.yml`은 qr-service를 스크레이프하지 않는다. 어떻게 추가하나?**
A. `scrape_configs`에 `job_name: 'qr-service'` 블록을 추가하고 `targets: ['qr-service:8082']`로 설정. docker 네트워크에서는 컨테이너명이 DNS가 된다.

**Q9. UNCERTAIN 상태가 10건 넘게 누적됐다. 먼저 볼 메트릭은?**
A. ① `keeping_payment_intent_uncertain_queue`(추세) ② `resilience4j_circuitbreaker_state{name="strict"}` (외부 서킷 오픈?) ③ `keeping_funds_capture_seconds{outcome="timeout"}` (월렛 API 타임아웃?) ④ 모놀리스 `hikaricp_connections_pending`(DB 포화?). Test 3 시나리오에서 이런 연쇄를 이미 재현했다.

**Q10. 트레이싱을 안 쓰면 분산 장애 디버깅은 어떻게?**
A. MDC에 주입된 `traceId`/`spanId`로 두 서비스 로그를 grep 교차 조회. 완벽하진 않지만 Zipkin 없이도 한 요청의 흐름을 재구성 가능. Keeping은 현재 이 방식이다.

**Q11. Prometheus retention은 얼마로 잡고, 그 이상은 어떻게?**
A. 기본 15일. 장기 보관은 Thanos/Cortex/Mimir로 원격 쓰기하거나 다운샘플링해 S3 저장. 소규모는 요약 통계(p95, 에러율)만 별도 문서·DB로 남기면 충분.

**Q12. 카디널리티 폭발이란?**
A. 태그 값이 무한 가까이 증가해 시계열 수가 폭발하는 현상. 예) `userId`를 라벨로 넣으면 사용자 수만큼 시계열 생성 → Prometheus 메모리·디스크 과부하. Keeping에선 `intentPublicId`/`userId`/`idempotencyKey` 같은 값은 메트릭 라벨이 아니라 **로그**로 남겨야 한다.

**Q13. 왜 `outcome` 태그를 강조하나?**
A. HTTP 상태(`status=200`)만으론 "200인데 실제 실패"(예: 200 OK + 응답 본문에 에러 코드) 같은 케이스를 거를 수 없다. Micrometer의 `outcome` 태그(`SUCCESS`, `CLIENT_ERROR`, `SERVER_ERROR`)는 의도된 실패 대 서버 실패를 구분한다.

**Q14. 알람을 걸 때 `for: 5m` 같은 지속시간은 왜 필요한가?**
A. 단발 스파이크(GC 한 번, 외부 API 일회성 지연 등)로 알람이 울리면 노이즈가 심해 **알람 피로(alert fatigue)** 에 빠진다. `for`로 지속 시간을 요구해 **실제 지속 장애**만 잡는다. 너무 짧으면 오경보, 너무 길면 대응 지연 — 5분은 일반적 중간값.

---

## 13. 요약 — 모니터링 도입 체크리스트

### 현재 이미 되어 있는 것

- [x] 두 서비스 모두 Actuator `/prometheus` 노출
- [x] `spring.application.name` 기반 글로벌 태그
- [x] Resilience4j 메트릭 자동 노출(qr-service)
- [x] Micrometer Tracing으로 traceId 로그 주입
- [x] `backend/monitoring/prometheus.yml` 최소 구성
- [x] k6 부하테스트 스위트(`monitoring/load-tests/`)

### 학습·도입 시 추가할 것

- [ ] `prometheus.yml`에 qr-service 타겟 추가
- [ ] node-exporter 컨테이너 추가(호스트 리소스 관측)
- [ ] Grafana 컨테이너 compose에 추가 (`docker-compose.monitoring.yml`)
- [ ] Grafana 대시보드 provisioning (JSON 파일 커밋)
- [ ] 도메인 커스텀 메트릭 구현 (`keeping_payment_intent_transitions_total` 등)
- [ ] Prometheus 알람 규칙 파일(`rules/keeping-alerts.yml`) 작성
- [ ] Alertmanager 추가 + Slack/Email 라우팅
- [ ] SLI/SLO 문서화 + Error Budget 대시보드
- [ ] Zipkin/Jaeger 서버 추가(트레이스 UI) — 선택
- [ ] k6 `--out experimental-prometheus-rw`로 부하지표 통합 — 선택
- [ ] 15일 초과 장기 보관 정책(Thanos 등) — 필요 시

### 한 문장 요약

**"숫자 없이 결론 내리지 마라. Metrics는 주장을 증거로 바꾸는 도구다."**
Keeping의 `loadtest-results.md`가 캐시 모드 선정과 Circuit Breaker 검증을 **숫자**로 지탱한 것처럼, 운영 중 모든 장애·개선 의사결정은 Prometheus/Grafana가 찍어주는 시계열 위에서 이뤄져야 한다. 오늘 비어 있는 대시보드 한 칸이 내일 새벽 2시의 장애 대응 시간을 수십 분 단축시킨다.

## 관련 문서

- [[observability]] — 관측성 패턴의 모니터링 학습 배경
