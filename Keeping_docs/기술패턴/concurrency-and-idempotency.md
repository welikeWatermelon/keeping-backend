---
title: 동시성·멱등성 가이드
tags: [기술패턴]
created: 2026-12-06
updated: 2026-12-06
---

# 동시성·멱등성 가이드

## 1. 왜 이 두 축이 함께 필요한가

자금 이동(충전 승인, 결제 캡처, 환불, 포인트 공유)에서 두 가지 실패 양상을 동시에 막아야 한다.

- **동시성 붕괴**: 같은 잔액 행을 여러 요청이 동시에 읽고 차감하면 잔액이 음수가 되거나 Lot 합이 어긋난다.
- **중복 요청 처리**: 네트워크 실패로 클라이언트가 재시도하면 결제가 이중으로 찍힐 수 있다.

이 프로젝트는 두 문제를 **비관락(pessimistic locking) + 원자적 UPDATE + 멱등성 키 + 응답 스냅샷 replay**의 조합으로 해결한다.

## 2. 비관락 적용 지점

### 2.1 잔액

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
@Query("""
    select b from WalletStoreBalance b
     where b.wallet.walletId = :walletId
       and b.store.storeId   = :storeId
""")
Optional<WalletStoreBalance> lockByWalletIdAndStoreId(Long walletId, Long storeId);
```

### 2.2 Lot

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@Query("""
    select l from WalletStoreLot l
     where l.wallet.walletId = :walletId
       and l.store.storeId   = :storeId
     order by l.acquiredAt asc
""")
List<WalletStoreLot> lockAllByWalletIdAndStoreIdOrderByAcquiredAt(
        Long walletId, Long storeId);
```

### 2.3 타임아웃 규칙

락 대상별로 타임아웃 설정이 다름에 주의:

| 대상 | 타임아웃 힌트 | 실제 동작 |
|---|---|---|
| `WalletStoreBalance` | `@QueryHint("jakarta.persistence.lock.timeout"="3000")` | 3초 후 `PessimisticLockException` |
| `WalletStoreLot` | **힌트 없음** | DB 기본값 사용 (MySQL `innodb_lock_wait_timeout` 기본 50초) |

- Balance 락 타임아웃 초과 시 `PessimisticLockException` → `CustomException(ErrorCode.PAYMENT_IN_PROGRESS)` → HTTP **409**
- 클라이언트는 `Retry-After: 2s` 프로토콜을 따라 재시도한다.
- Lot 쪽은 타임아웃 힌트가 없는 것이 **의도된 것인지 누락인지 확인 필요** — 현재는 Balance만 빠르게 실패하고 Lot 락은 오래 대기할 수 있다.

## 3. 원자적 UPDATE

행을 잠그지 않고도 안전하게 차감하기 위해 **WHERE balance >= amount** 형태의 조건부 UPDATE를 사용한다. 영향 행 수가 0이면 "잔액 부족" 또는 "이미 소진/만료"로 판정한다.

```java
@Modifying(clearAutomatically = true, flushAutomatically = true)
@Query(value = """
        UPDATE wallet_store_balances
           SET balance = balance - :amount
         WHERE wallet_id = :walletId
           AND store_id  = :storeId
           AND balance  >= :amount
        """, nativeQuery = true)
int decrementIfEnough(Long walletId, Long storeId, Long amount);

@Modifying(clearAutomatically = true, flushAutomatically = true)
@Query(value = """
        UPDATE wallet_store_lot
           SET amount_remaining = amount_remaining - :use
         WHERE lot_id          = :lotId
           AND lot_status      = 'ACTIVE'
           AND expired_at      >  :now
           AND amount_remaining >= :use
        """, nativeQuery = true)
int decrementLotIfEnough(Long lotId, Long use, LocalDateTime now);
```

두 방식을 혼용한다: 행 잠금이 필요한 직렬 구간은 비관락으로, 고빈도 조건부 차감은 원자적 UPDATE로.

## 4. 멱등성 구조

### 4.1 IdempotencyKey 엔티티

```java
@Table(uniqueConstraints = @UniqueConstraint(
    name = "uk_idem_scope",
    columnNames = {"actor_type", "actor_id", "path", "key_uuid"}))
public class IdempotencyKey {
    private UUID keyUuid;              // 클라이언트가 보낸 UUID
    private IdemActorType actorType;   // MERCHANT / CUSTOMER / SYSTEM
    private Long actorId;              // 요청자 ID
    private String method;             // HTTP 메서드 (POST/PUT)
    private String path;               // 정규화된 경로
    private byte[] bodyHash;           // SHA-256 (정규화된 본문)
    private IdemStatus status;         // IN_PROGRESS / DONE
    private LocalDateTime createdAt;   // 생성 시각
    private Integer httpStatus;        // 최초 응답 코드
    private JsonNode responseJson;     // 스냅샷 (replay용)
    private String intentPublicId;     // 리소스 공개 ID
}
```

유니크 제약의 키 순서 `(actor_type, actor_id, path, key_uuid)` 는 DB 인덱스 최적화 목적이다.

### 4.2 상태 전이

```
클라이언트 요청 (헤더: Idempotency-Key)
      ↓
beginOrLoad()
      ├─ 기존 레코드 없음 → IN_PROGRESS 생성 (created=true)
      └─ 기존 레코드 존재 → 그대로 반환
      ↓
  ┌──────────────────────────────────────┐
  │ A) 기존 DONE + 응답 스냅샷 존재       │ → okReplay() → HTTP 200
  │ B) 기존 IN_PROGRESS (다른 요청 처리중) │ → accepted() → HTTP 202 + Retry-After: 2s
  │ C) 방금 만든 IN_PROGRESS               │ → 실제 비즈니스 처리
  │                                      │ → complete() (스냅샷 저장, DONE 전이)
  │                                      │ → created()/ok() → HTTP 201/200
  └──────────────────────────────────────┘
```

### 4.3 본문 정규화 (필수)

동일 요청이 JSON 키 순서·공백 차이로 다른 해시를 내지 않도록 **`canonicalObjectMapper`**로 직렬화 후 SHA-256을 계산한다.

```java
@Bean("canonicalObjectMapper")
public ObjectMapper canonicalObjectMapper() {
    ObjectMapper om = new ObjectMapper();
    om.registerModule(new JavaTimeModule());
    om.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    om.setSerializationInclusion(JsonInclude.Include.NON_NULL);
    om.enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    om.disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);
    return om;
}
```

빈 바디(POST 환불 등)에는 `sha256("")`을 정적 상수로 사용한다.

### 4.4 예시: 포인트 공유

```java
@Transactional
public IdempotentResult<PointShareResponseDto> sharePoints(
        Long groupId, Long userId, Long storeId,
        String idemKey, PointShareRequestDto req) {

    if (idemKey == null || idemKey.isBlank())
        throw new CustomException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED);

    byte[] bodyHash = IdempotencyService.sha256(canonicalize(req));
    UUID keyUuid    = UUID.fromString(idemKey); // 실패 시 IDEMPOTENCY_KEY_INVALID

    IdemBegin begin = idempotencyService.beginOrLoad(
            IdemActorType.CUSTOMER, userId, "POST",
            "/groups/"+groupId+"/stores/"+storeId, keyUuid, bodyHash);

    IdempotencyKey slot = begin.getRow();

    if (idempotencyService.isBodyConflict(slot, bodyHash))
        throw new CustomException(ErrorCode.IDEMPOTENCY_BODY_CONFLICT);

    if (slot.getStatus() == IdemStatus.DONE)
        return IdempotentResult.okReplay(parseSnapshot(slot.getResponseJson()));

    if (!begin.isCreated() && slot.getStatus() == IdemStatus.IN_PROGRESS)
        return IdempotentResult.acceptedWithRetryAfterSeconds(2);

    PointShareResponseDto created = doSharePoints(groupId, userId, storeId, req);
    idempotencyService.complete(slot, HttpStatus.CREATED.value(), created);
    return IdempotentResult.created(created);
}
```

## 5. 낙관락: `PaymentIntent @Version`

qr-service의 `PaymentIntent`는 상태머신(PENDING → APPROVED/DECLINED/…)의 동시 전이를 막기 위해 Hibernate `@Version`으로 낙관락을 쓴다. 충돌 시 409 응답과 함께 재시도하면 멱등성 경로에서 replay로 처리된다.

## 6. Lot FIFO + 누적

- **FIFO**: `lockAllByWalletIdAndStoreIdOrderByAcquiredAt`으로 `acquiredAt` 오름차순 소진. 만료되거나 사용 완료된 Lot은 건너뛴다.
- **누적**: 개인→모임 이체에서 동일 `originChargeTransaction`에 대해 **기존 TRANSFER_IN Lot 하나에 금액을 더한다**. 매번 새 Lot을 만들면 추적이 폭발한다.

```java
WalletStoreLot dst = lotRepository
    .findByWalletIdAndStoreIdAndOriginChargeTxIdAndSourceType(
        groupWalletId, storeId, originTxId, LotSourceType.TRANSFER_IN)
    .orElseGet(() -> lotRepository.save(newLot));
dst.sharePoints(movable);
```

## 7. 에러 매트릭스

| ErrorCode | HTTP | 상황 | 클라이언트 동작 |
|---|---|---|---|
| `IDEMPOTENCY_KEY_REQUIRED` | 400 | 헤더 없음/공백 | UUID 넣고 재시도 |
| `IDEMPOTENCY_KEY_INVALID` | 400 | UUID 포맷 오류 | UUID 재생성 |
| `IDEMPOTENCY_BODY_CONFLICT` | 409 | 동일 키·다른 본문 | 본문 일관성 재확인 |
| `IDEMPOTENCY_REPLAY_UNAVAILABLE` | 409 | 스냅샷 직렬화 실패 | 리소스 재조회로 복원 |
| `PAYMENT_IN_PROGRESS` | 409 | 비관락 타임아웃 또는 IN_PROGRESS 경합 | `Retry-After` 준수 후 재시도 |
| `FUNDS_INSUFFICIENT` | 402 | `decrementIfEnough` 영향 행 0 | 충전 후 재시도 |
| `FUNDS_INVARIANT_VIOLATION` | 500 | Lot 합계와 Balance 불일치 | 운영자 개입 |

## 8. 양쪽 서비스 구현 위치

- monolith: `monolith/src/main/java/com/ssafy/keeping/domain/idempotency/`
- qr-service: `qr-service/src/main/java/com/ssafy/keeping/qr/domain/idempotency/`
- 핵심 서비스: `WalletService.sharePoints/reclaimPoints`, `PaymentRefundService.fullCancel`, `PrepaymentService.confirmPayment`, qr-service `PaymentIntentService.initiate/approve`

## 9. 관련 문서

- [[resilience]] — 서킷브레이커와 UNCERTAIN 복구(멱등성과 결합)
- [[caching]] — PUSH 캐시 webhook도 멱등성 원칙 적용
- [[service-communication]]
- [[ledger-invariant]] — 비관적 락·멱등성이 원장 불변식을 보호하는 관계
- [[decisions]] — 동시성·멱등성 관련 기술 결정 이력
- [[data_erd]] — ERD의 멱등성 키 테이블이 동시성 제어의 물리적 구현
- [[payment-safety-design]] — 동시성 제어 패턴의 결제 안전성 적용 사례
- [[RISK_AUDIT_결제정합성]] — 결제 정합성 감사가 동시성·멱등성 패턴을 검증
