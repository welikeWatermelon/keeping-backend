---
title: Keeping 프로젝트 기술 검토 보고서
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# Keeping 프로젝트 기술 검토 보고서

**작성일**: 2026-02-13
**검토 범위**: 모놀리스 + QR Service (MSA 전환 Phase 0 완료 상태)

> ⚠️ **이 문서는 2026-02-13 시점의 검토 기록입니다.** 이후 코드가 상당히 발전했습니다. 아래 "개선 필요 영역" 항목 중 다음은 **현재 구현 완료**되었습니다:
> - ✅ Circuit Breaker (Resilience4j 2.2.0, strict/default/lenient/recovery 4 프로필) — 자세히는 [../patterns/resilience.md](../patterns/resilience.md)
> - ✅ 메뉴/매장 정보 캐싱 (PUSH 기반, Redis) — [../patterns/caching.md](../patterns/caching.md)
> - ✅ 타임아웃 분리 (read/write/recovery RestTemplate)
>
> 현재 시스템 상태는 [tech-highlights.md](./tech-highlights.md) 및 [../architecture/overview.md](../architecture/overview.md) 참고.

---

## 1. Executive Summary

### 핵심 발견사항

1. **MSA 전환 Phase 0 완료**: 14개 엔티티의 JPA 연관관계를 ID 참조로 전환하고, QR Service를 물리적으로 분리하여 **52% 응답 시간 개선** 달성
2. **결제 시스템 안정성 확보**: 멱등성 시스템(SHA-256 + 상태 머신), 비관적 락(3초 타임아웃), Lot 기반 포인트 관리로 동시성 문제 해결
3. **개선 필요 영역**: Circuit Breaker 미적용, 캐싱 전략 부재, 부분 취소 미지원

### 우선순위별 개선 권장사항

| 우선순위 | 항목 | 영향도 |
|---------|------|--------|
| **Critical** | Circuit Breaker 도입 | 장애 전파 방지 |
| **High** | 메뉴/매장 정보 캐싱 | 성능 최적화 |
| **Medium** | 분산 락 적용 (스케줄러) | 데이터 일관성 |
| **Low** | 부분 취소 지원 | 사용자 경험 |

---

## 2. 아키텍처 분석

### 2.1 현재 구조

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                              클라이언트 (앱)                                  │
└─────────────────────────────────────────────────────────────────────────────┘
                    │                               │
                    │ JWT                           │ JWT
                    ▼                               ▼
┌─────────────────────────────┐     ┌─────────────────────────────────────────┐
│       모놀리스 (8080)        │     │           QR Service (8082)             │
│                             │     │                                         │
│  - 사용자 관리 (Customer/Owner)│    │  - QR 토큰 관리 (Redis TTL 10초)        │
│  - 그룹/지갑 관리             │     │  - 결제 의도 (Payment Intent)           │
│  - 매장/메뉴 관리             │     │  - 멱등성 처리                          │
│  - 알림 서비스               │     │  - ACL (Anti-Corruption Layer)         │
│  - Internal API (/internal/*)│◄────┤    └─ WalletClient, MenuClient 등      │
└─────────────────────────────┘     └─────────────────────────────────────────┘
         │                                       │
         ▼                                       ▼
┌─────────────────┐                   ┌─────────────────────┐
│  MySQL (keeping) │                   │ MySQL (payment_service)│
└─────────────────┘                   └─────────────────────┘
         │                                       │
         └──────────────┬────────────────────────┘
                        ▼
                 ┌─────────────┐
                 │    Redis    │
                 └─────────────┘
```

### 2.2 MSA 전환 진행 상황

| Phase | 상태 | 내용 |
|-------|------|------|
| **Phase 0** | ✅ 완료 | 연관관계 끊기 (14개 엔티티 ID 참조 전환) |
| **Step 1-4** | ✅ 완료 | mappedBy 제거, 직접 참조 → ID 참조 |
| **Step 5** | ✅ 완료 | 크로스-도메인 트랜잭션 분리 (Outbox 패턴) |
| **Step 6-8** | ✅ 완료 | JOIN 쿼리 분리, 비정규화, FK 제거 |
| **서버 분리** | ✅ 완료 | EC2-A (QR), EC2-B (모놀리스) |

### 2.3 성능 개선 결과

```
성능 저하 비율 (Mixed Load 환경):

모놀리식 (단일)     ████████████████████████████████████████ 4.2x
MSA (단일 서버)     ██████████████████████████████████ 3.6x
서버 분리           █████████████████ 1.74x ✅

개선율: 52% (3.6x → 1.74x)
```

| 환경 | QR 단독 p(95) | Mixed Load p(95) | 성능 저하 |
|------|---------------|------------------|----------|
| 단일 서버 (모놀리식) | 19.42ms | 81.61ms | 4.2배 |
| 단일 서버 (MSA) | 24.72ms | 88.99ms | 3.6배 |
| **서버 분리** | 25ms | **43.56ms** | **1.74배** |

### 2.4 아키텍처 결정 평가

#### ACL (Anti-Corruption Layer) 패턴 - ✅ 적절

```java
// QR Service → 모놀리스 호출 격리
@Component
public class WalletClient {
    @Value("${monolith.url}")
    private String monolithUrl;

    @Value("${internal.auth-token}")
    private String internalAuthToken;

    public BigDecimal getBalance(Long walletId, Long storeId) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Internal-Auth", internalAuthToken);
        // ... HTTP 호출
    }
}
```

**장점**:
- QR Service가 모놀리스 내부 구조에 의존하지 않음
- 변경 격리: 모놀리스 변경이 QR Service에 영향 없음
- 테스트 용이: Client를 Mock하여 단위 테스트 가능

**개선 권장**:
- Circuit Breaker 패턴 추가 필요
- 재시도 로직 구현 필요

#### Saga/Outbox 패턴 제거 결정 - ✅ 적절 (YAGNI)

```
삭제된 항목:
- saga/constant/SagaEventType.java
- saga/scheduler/OutboxProcessor.java
- saga/service/SagaLogService.java
- gateway/PaymentGateway.java (다중 PG 추상화)
- toss/* (외부 PG 연동)
```

**결정 근거**:
- 현재 규모에서 Saga + Outbox는 오버엔지니어링
- 동기 HTTP 호출로 충분히 처리 가능
- 포인트 기반 결제로 외부 PG 연동 불필요

**위험 요소**:
- 서비스 간 통신 실패 시 보상 트랜잭션 수동 처리 필요
- 규모 확장 시 재도입 검토 필요

---

## 3. 성능 병목점

### 3.1 N+1 쿼리 잠재 위험

**위치**: `WalletService.java:637-643`

```java
List<WalletStoreBalanceDetailDto> storeBalances = page.getContent().stream()
    .map(b -> new WalletStoreBalanceDetailDto(
        b.getStore().getStoreId(),      // Lazy Loading 발생
        b.getStore().getStoreName(),    // Lazy Loading 발생
        b.getBalance(),
        b.getUpdatedAt()))
    .toList();
```

**영향**: 잔액 조회 시 Store 테이블 N번 추가 쿼리

**해결 방안**:
1. `@EntityGraph` 사용하여 Fetch Join
2. `storeNameSnapshot` 필드 활용 (이미 구현됨, 완전 전환 필요)

### 3.2 캐싱 미적용 영역

| 데이터 | 현재 상태 | 권장 캐싱 전략 |
|--------|----------|---------------|
| 메뉴 정보 | 매 요청 DB 조회 | Redis 캐시 (TTL 5분) |
| 매장 정보 | 매 요청 DB 조회 | Redis 캐시 (TTL 10분) |
| 고객 기본정보 | 매 요청 DB 조회 | Redis 캐시 (TTL 30분) |

**영향**: QR 결제 시 MenuClient가 매번 모놀리스 API 호출

### 3.3 락 타임아웃 처리

**위치**: `InternalWalletService.java:88-96`

```java
try {
    balance = balanceRepository.lockByWalletIdAndStoreId(walletId, storeId)
            .orElse(null);
} catch (PessimisticLockException | LockTimeoutException e) {
    log.warn("락 타임아웃: walletId={}, storeId={}", walletId, storeId);
    return FundsResponse.paymentInProgress();  // 클라이언트 재시도 유도
}
```

**현재 구현**: ✅ 적절
- 3초 타임아웃 설정
- 타임아웃 시 명확한 응답 반환

**개선 권장**:
- 재시도 횟수 제한 및 백오프 전략 문서화
- 모니터링 알람 설정

---

## 4. API 설계 품질

### 4.1 RESTful 준수도

| 평가 항목 | 상태 | 비고 |
|----------|------|------|
| 자원 중심 URL | ✅ 준수 | `/api/qr`, `/payments/{id}/approve` |
| HTTP 메서드 활용 | ✅ 준수 | GET/POST 적절 사용 |
| 상태 코드 활용 | ✅ 준수 | 200, 201, 202, 4xx, 5xx |
| 멱등성 보장 | ✅ 준수 | `Idempotency-Key` 헤더 활용 |

### 4.2 에러 처리 일관성

**ErrorCode 체계**: ✅ 잘 구조화됨 (`ErrorCode.java`)

```java
// 도메인별 에러 코드 분류
STORE_NOT_FOUND(HttpStatus.NOT_FOUND, "해당 매장을 찾을 수 없습니다."),
WALLET_NOT_FOUND(HttpStatus.NOT_FOUND, "지갑을 찾을 수 없습니다."),
FUNDS_INSUFFICIENT(HttpStatus.PAYMENT_REQUIRED, "잔액이 부족합니다."),
PAYMENT_IN_PROGRESS(HttpStatus.CONFLICT, "다른 결제가 진행 중입니다."),
```

**개선 필요 영역**:

일부 서비스에서 `IllegalArgumentException` 직접 throw:

```java
// 권장하지 않는 패턴
if (amount <= 0) throw new IllegalArgumentException("금액은 양수여야 합니다");

// 권장 패턴
if (amount <= 0) throw new CustomException(ErrorCode.BAD_REQUEST);
```

### 4.3 멱등성 구현 평가 - ✅ 우수

**IdempotencyService 구현**:

```java
// 1. SHA-256 본문 정규화
public static byte[] sha256(String bodyCanonical) {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    return md.digest(bodyCanonical.getBytes(StandardCharsets.UTF_8));
}

// 2. 상태 머신 (IN_PROGRESS → DONE)
public IdemBegin beginOrLoad(...) {
    Optional<IdempotencyKey> existing = repository.findBy...(...);
    if (existing.isPresent()) return new IdemBegin(existing.get(), false);

    IdempotencyKey idem = IdempotencyKey.builder()
        .status(IdemStatus.IN_PROGRESS)
        .build();
    return new IdemBegin(repository.save(idem), true);
}

// 3. 본문 충돌 감지
public boolean isBodyConflict(IdempotencyKey row, byte[] bodyHash) {
    return !Arrays.equals(row.getBodyHash(), bodyHash);
}
```

**처리 흐름**:

```
클라이언트 ──► 요청 (Idempotency-Key: uuid)
                │
                ▼
        [키 존재 확인]
          │     │
    신규  │     │ 기존
          ▼     ▼
   IN_PROGRESS  ├── DONE → 캐시된 응답 반환
          │     └── IN_PROGRESS → 202 Accepted (재시도 요청)
          │
          ▼
     [비즈니스 로직]
          │
          ▼
       [DONE]
```

---

## 5. 코드 구조 및 패턴

### 5.1 계층 분리

**모놀리스 구조**:

```
monolith/src/main/java/com/ssafy/keeping/
├── domain/
│   ├── wallet/
│   │   ├── controller/
│   │   ├── service/
│   │   ├── model/
│   │   ├── repository/
│   │   └── dto/
│   ├── internal/           # Internal API (QR Service 호출용)
│   │   ├── controller/
│   │   ├── service/
│   │   └── dto/
│   └── ...
├── global/
│   ├── exception/
│   ├── config/
│   └── util/
```

**QR Service 구조**:

```
qr-service/src/main/java/com/ssafy/keeping/qr/
├── acl/                    # Anti-Corruption Layer
│   ├── WalletClient.java
│   ├── MenuClient.java
│   ├── CustomerClient.java
│   └── NotificationClient.java
├── domain/
│   ├── intent/
│   ├── qr/
│   └── idempotency/
└── config/
```

**평가**: ✅ 도메인 중심 패키지 구조, 계층 분리 명확

### 5.2 ID 참조 전환 완료 상태

**변경된 엔티티 (14개)**: ✅ 완료

| 엔티티 | 변경 전 | 변경 후 |
|--------|---------|---------|
| Store | `Owner owner` | `Long ownerId` |
| Wallet | `Customer customer` | `Long customerId` |
| Transaction | `Customer, Store, Wallet` | `Long customerId, storeId, walletId` |
| WalletStoreLot | `Transaction` | `Long transactionId` |
| GroupMember | `Customer user` | `Long customerId` |

### 5.3 트랜잭션 관리

**3-Phase 패턴 적용** (외부 API 호출 분리):

```java
// Phase 1: 트랜잭션 내에서 검증 및 정보 수집
@Transactional
public PrepareResult prepare(...) {
    // 예약 조회 (비관적 락), 검증, 지갑 조회
}

// Phase 2: 트랜잭션 외부에서 외부 API 호출
public Result execute(PrepareResult prepared) {
    try {
        ExternalResponse response = externalClient.call(...);
        return complete(prepared, response);  // Phase 3 성공
    } catch (Exception e) {
        compensate(prepared);  // 보상 트랜잭션
        throw e;
    }
}

// Phase 3: DB 업데이트
@Transactional
public Result complete(PrepareResult prepared, ExternalResponse response) {
    // Transaction 생성, 상태 업데이트
}
```

---

## 6. 잠재적 버그/취약점

### 6.1 Circuit Breaker 부재 - ⚠️ Critical

**위치**: 모든 ACL Client (`WalletClient`, `MenuClient` 등)

**현재 상태**:

```java
public BigDecimal getBalance(Long walletId, Long storeId) {
    // 단순 HTTP 호출 - 실패 시 예외 전파
    return restTemplate.exchange(url, GET, entity, Response.class)
            .getBody().getBalance();
}
```

**위험**:
- 모놀리스 장애 시 QR Service 전체 마비
- 연쇄 장애 (Cascading Failure) 가능성

**권장 해결책**:

```java
@CircuitBreaker(name = "walletService", fallbackMethod = "getBalanceFallback")
public BigDecimal getBalance(Long walletId, Long storeId) {
    // ...
}

public BigDecimal getBalanceFallback(Long walletId, Long storeId, Exception e) {
    log.warn("Wallet service unavailable, returning cached value");
    return cachedBalanceService.get(walletId, storeId);
}
```

### 6.2 분산 락 미적용 (스케줄러) - ⚠️ High

**위치**: `OutboxProcessor.java`, `SettlementScheduler.java`

**현재 상태**:

```java
@Scheduled(fixedRate = 5000)
public void processOutbox() {
    List<OutboxEvent> events = repository.findPending();
    // 다중 인스턴스 환경에서 중복 처리 가능
}
```

**권장 해결책**:

```java
@Scheduled(fixedRate = 5000)
@SchedulerLock(name = "outboxProcessor", lockAtMostFor = "4s")
public void processOutbox() {
    // ShedLock 등 분산 락 라이브러리 활용
}
```

### 6.3 부분 취소 미지원 - ⚠️ Medium

**현재 상태**: 전체 주문 취소만 지원

**사용자 시나리오**:
- 5개 메뉴 중 1개만 취소 불가
- 전체 취소 후 재주문 필요

**구현 복잡도**: 높음 (Lot 분할 로직 필요)

### 6.4 QR 토큰 보안

**현재 구현**: ✅ 적절
- Redis TTL 10초
- UUID 기반 토큰
- 매장 바인딩 검증

**추가 권장**:
- Rate Limiting (토큰 생성 빈도 제한)
- 토큰 사용 후 즉시 무효화 명시적 처리

---

## 7. 권장 개선사항

### Critical (즉시 적용 권장)

| 항목 | 현재 상태 | 권장 조치 | 예상 효과 |
|------|----------|----------|----------|
| Circuit Breaker | 미적용 | Resilience4j 도입 | 장애 전파 방지 |
| ACL 재시도 로직 | 미적용 | Exponential Backoff | 일시적 장애 복구 |

### High (단기 적용 권장)

| 항목 | 현재 상태 | 권장 조치 | 예상 효과 |
|------|----------|----------|----------|
| 메뉴/매장 캐싱 | 매번 DB 조회 | Redis 캐시 | 응답 시간 30%↓ |
| 분산 락 (스케줄러) | 미적용 | ShedLock 도입 | 중복 처리 방지 |
| N+1 쿼리 해결 | 일부 존재 | Fetch Join/스냅샷 | DB 부하 감소 |

### Medium (중기 적용 권장)

| 항목 | 현재 상태 | 권장 조치 | 예상 효과 |
|------|----------|----------|----------|
| 부분 취소 | 미지원 | Lot 분할 로직 구현 | UX 개선 |
| 모니터링 | 기본 로깅 | Prometheus/Grafana | 운영 가시성 |
| API 버저닝 | 미적용 | `/v1/` prefix | 호환성 관리 |

### Low (장기 고려)

| 항목 | 현재 상태 | 권장 조치 | 예상 효과 |
|------|----------|----------|----------|
| Event Sourcing | Outbox 패턴 | 이벤트 스토어 도입 | 감사 추적 강화 |
| CQRS | 단일 모델 | 읽기/쓰기 분리 | 조회 성능 최적화 |

---

## 부록: 코드 품질 메트릭

### 테스트 커버리지

| 모듈 | 상태 | 비고 |
|------|------|------|
| 모놀리스 | ⚠️ 확인 필요 | 테스트 파일 검토 필요 |
| QR Service | ⚠️ 확인 필요 | 테스트 파일 검토 필요 |

### 의존성 현황

| 항목 | 상태 |
|------|------|
| Spring Boot | 확인 필요 |
| 보안 취약점 | `dependency-check` 실행 권장 |

---

**문서 버전**: 1.0
**검토자**: Technical Review
**다음 검토 예정일**: MSA Phase 1 완료 후

## 관련 문서

- [[technical-review]] — 포트폴리오판과 아카이브판 기술 검토 보고서
