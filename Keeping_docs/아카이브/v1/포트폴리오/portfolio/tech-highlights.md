---
title: Tech Highlights
tags: [아카이브, 포트폴리오]
created: 2026-12-06
updated: 2026-12-06
---

# Tech Highlights

Keeping 백엔드의 엔지니어링 하이라이트를 포트폴리오·인터뷰 관점에서 정리한다. 각 항목은 "왜 했는가 → 어떻게 했는가 → 측정된 결과" 순서다. 상세 구현은 `../patterns/` 참조.

## 프로젝트 한 줄

**Keeping**은 선불 포인트 기반 QR 결제 플랫폼. Spring Boot 3.5.5 모놀리식 백엔드에서 결제 도메인을 qr-service로 분리해 Nginx API Gateway 뒤에 두 Spring Boot 프로세스가 같은 MySQL/Redis를 논리적으로 분할해 운영한다.

**주요 스택**: Java 21/17 · Spring Boot 3.5.5 · Spring Cloud 2024 · MySQL 8 · Redis 7 · Resilience4j · Micrometer + Prometheus + Brave · Spring Cloud Contract · Kakao OAuth + JWT · Toss Payments

---

## 1. 서비스 분리 + 물리적 격리 (52% 응답시간 단축)

### 문제

점심시간 QR 결제 트래픽이 평상시의 약 10배로 튀면서, 같은 JVM 안의 회원·매장 API까지 영향을 받았다. 혼합 부하에서 QR 응답 P95가 평상시 대비 **4.2배 저하**됐다.

### 접근

- **Phase 0 (도메인 디커플링)**: Transaction 등 크로스 도메인 엔티티에서 `@ManyToOne` 직접 참조를 `Long customerId` 같은 ID 참조로 전환. 14개 엔티티 변경.
- **Phase 1 (ACL 분리)**: qr-service가 monolith를 호출할 때 `qr/acl/` 계층으로 타입·계약 격리. monolith DTO는 도메인 계층까지 올라오지 않음.
- **Phase 2 (EC2 분리)**: 코드상 MSA만 해둔 상태에서는 같은 서버 CPU/메모리를 공유해 여전히 3.6배 저하. 별도 EC2(t3.medium + t3.small)로 물리 분리해서 진정한 격리 달성.

### 결과

| 환경 | QR 단독 P95 | 혼합 P95 | 저하 |
|---|---|---|---|
| 모놀리식 | 19.42 ms | 81.61 ms | 4.2× |
| MSA 단일 EC2 | 24.72 ms | 88.99 ms | 3.6× |
| **MSA 서버 분리** | **25 ms** | **43.56 ms** | **1.74×** |

혼합 부하 P95 **88.99 ms → 43.56 ms (-51%)**.

더 자세히: [../history/msa-migration-journey.md](../history/msa-migration-journey.md).

---

## 2. 장애 격리 (Resilience4j 3 프로필 + UNCERTAIN 복구)

### 문제

qr-service는 monolith에 동기 REST로 의존한다. monolith가 느려지면 qr-service 스레드가 30초 동안 블로킹되고, 고객 화면에는 단순히 "응답 없음"이 뜬다.

### 접근

**용도별 RestTemplate 3종 분리**

- `restTemplate` — 읽기, 3s/5s, 재시도 3회.
- `writeRestTemplate` — 자금 쓰기, 2s/3s, 재시도 1회 (fail-fast).
- `recoveryRestTemplate` — 복구 스케줄러 전용, 5s/10s.

**Circuit Breaker 3 프로필**

| 프로필 | 대상 | 실패율 임계 | OPEN 대기 |
|---|---|---|---|
| strict | `WalletClient` | 40% | 30s |
| default | `Customer/Store/Menu` | 50% | 30s |
| lenient | `NotificationClient` | 70% | 15s |

**UNCERTAIN 자동 복구**

`FundsService.capture`가 타임아웃·서킷 오픈으로 실패하면 PaymentIntent를 `UNCERTAIN`으로 전이. `PaymentRecoveryService`(10초 주기, 2-phase)가 monolith에 결제 상태를 재확인하고 필요 시 환불. 외부 호출은 트랜잭션 밖, DB 반영은 짧은 별도 트랜잭션 — 커넥션 고갈 방지.

### 결과

monolith 다운 시뮬레이션 시, qr-service 스레드 블로킹 없이 즉시 202 + `Retry-After`로 응답. monolith 복귀 후 스케줄러가 평균 10–20초 내 자동 복구.

더 자세히: [../patterns/resilience.md](../patterns/resilience.md).

---

## 3. 동시 결제 정합성 (비관락 + 원자적 UPDATE + 멱등성)

### 문제

같은 지갑 잔액을 두 요청이 동시에 차감하면 음수 잔액이 나올 수 있고, 클라이언트 재시도가 오면 같은 결제가 중복 집행될 수 있다.

### 접근

**비관락 (3초 타임아웃)**

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
```

잔액(`WalletStoreBalance`)과 Lot(`WalletStoreLot`)에 적용. 타임아웃 시 `PAYMENT_IN_PROGRESS` 409 + `Retry-After: 2s`.

**원자적 UPDATE (조건부 차감)**

```sql
UPDATE wallet_store_balances
   SET balance = balance - :amount
 WHERE wallet_id = :walletId AND store_id = :storeId
   AND balance >= :amount
```

영향 행 수가 0이면 "잔액 부족"을 확정. 락 경합 없이 원자적으로 결정.

**멱등성 키 + 응답 스냅샷**

- 헤더 `Idempotency-Key` (UUID) 필수.
- 본문을 `canonicalObjectMapper`로 정규화 후 SHA-256.
- 복합 유니크 제약 `(actorType, actorId, path, keyUuid)`.
- 상태 머신: IN_PROGRESS → DONE. DONE 상태로 재요청 오면 저장된 응답을 200으로 **replay**.
- 처리 중 동시 재요청은 202 + `Retry-After: 2s`.

### 결과

동시 10 요청을 같은 잔액에 날려도 최종 잔액 정합성 유지. 멱등성 키로 중복 결제는 발생 구조 자체가 없음.

더 자세히: [../patterns/concurrency-and-idempotency.md](../patterns/concurrency-and-idempotency.md).

---

## 4. PUSH 기반 캐시 (Intent -76%, Approve -47%)

### 문제

매장/메뉴 정보는 변경이 드물지만 결제 때마다 조회되므로 monolith 부하의 큰 부분을 차지한다. 단순 TTL 기반 캐시는 점주가 메뉴를 바꿔도 수 분간 옛 정보가 노출된다.

### 접근

- **기본 모드 PUSH**: monolith가 Store/Menu CUD 시점에 webhook으로 qr-service 캐시를 즉시 갱신. qr-service는 조회 시 Redis 우선.
- **CacheWarming**: qr-service 기동 시 `/internal/stores/all`, `/internal/menus/all`로 전량 프리로드. Cold Start 제거.
- **Fire-and-Forget**: webhook 실패는 Spring Retry 3회 후 로그만 남기고 삼킴. 캐시 불일치는 다음 CUD에서 자동 복구 — Eventually Consistent.
- **폴백 모드**: `CACHE_MODE=PULL`(Cache-Aside), `NONE`(항상 monolith) 런타임 토글.

### 결과

| 모드 | Intent P95 | Approve P95 | TPS |
|---|---|---|---|
| NONE | 1084 ms | 1123 ms | 8.82 |
| PULL | 638 ms | 785 ms | 9.07 |
| **PUSH** | **262 ms** | **597 ms** | **9.70** |

PUSH 기준 Intent **-76%**, Approve **-47%**.

더 자세히: [../patterns/caching.md](../patterns/caching.md), [../architecture/ADR-001-push-based-caching.md](../architecture/ADR-001-push-based-caching.md).

---

## 5. 분산 추적 기반 관측성

### 문제

두 서비스로 분리되고 나니, 하나의 결제 실패를 분석하려면 두 서버 로그를 시간 기준으로 맞춰야 했다. 장애 분석 시간이 길었다.

### 접근

- **Micrometer Tracing + Brave**로 TraceId를 HTTP 헤더(b3·traceparent)로 자동 전파.
- 로그 패턴에 `[${spring.application.name},%X{traceId},%X{spanId}]` 삽입. 두 서비스가 **같은 TraceId**를 공유.
- Zipkin 서버는 의도적으로 비활성 — 서비스가 두 개뿐이라 로그 기반 grep으로 충분. 확장 시 서버만 띄우면 바로 시각화 가능하도록 설계.
- Actuator `/prometheus`에 Resilience4j/HTTP/JVM 메트릭 노출 → Prometheus scrape → Grafana.

### 결과

장애 발생 시 한 TraceId로 두 서비스 로그를 합쳐 보면 전체 호출 체인이 분 단위가 아닌 초 단위 분석 가능. Resilience4j 메트릭으로 CB OPEN 여부를 대시보드에서 직접 확인.

더 자세히: [../patterns/observability.md](../patterns/observability.md).

---

## 6. OAuth + JWT 이원 검증

### 문제

회원 인증은 Kakao OAuth 기반이지만, qr-service는 monolith의 인증 로직을 그대로 복제하기보다 **같은 JWT를 각자 검증**하는 쪽이 단순하다.

### 접근

- 같은 `JWT_SECRET`·issuer(`kakao-oauth2-jwt`)를 두 서비스가 공유.
- Nginx는 JWT를 건드리지 않고 `Authorization` 헤더를 그대로 전달.
- Refresh 토큰은 Redis 싱글 세션 (`auth:refresh:active:{role}:{userId}`). 로테이션 시 직전 토큰 즉시 폐기.
- 내부 서비스 통신은 JWT가 아닌 `X-Internal-Auth` 별도 토큰.

### 결과

qr-service는 토큰 검증 로직만 실행하면 되므로 monolith DB 조회 없이 인증 완료. 결제 임계경로에서 인증 시간이 수 ms 이내.

---

## 의사결정 한 문단 요약

- **Resilience4j over Hystrix**: Hystrix 유지보수 중단. Resilience4j는 Spring Boot 3과 통합.
- **비관락 + 원자적 UPDATE over 순수 낙관락**: 결제는 경합이 실제로 존재하므로 기다려서라도 정합성을 유지하는 편이 낫다. PaymentIntent의 상태 전이에만 `@Version` 낙관락 추가.
- **PUSH over PULL(TTL)**: 점주·고객의 즉시 반영 요구사항을 만족하려면 TTL만으로는 불충분.
- **로그 기반 추적 over Zipkin 필수**: 서비스 2개 규모에서는 TraceId grep만으로 충분. Zipkin은 확장 시 추가.
- **서버 분리 over 파드만 분리**: 단일 EC2에서는 코드상 MSA가 성능 격리를 보장하지 못한다는 것을 실측으로 확인.

## 관련 문서

- 패턴 상세: [../patterns/](../patterns/)
- 아키텍처 전반: [../architecture/overview.md](../architecture/overview.md)
- 이행 기록: [../history/msa-migration-journey.md](../history/msa-migration-journey.md)
- 기타 포트폴리오 자료: [[payment-safety-design]], [[ppt-slides]], [[technical-review]]
