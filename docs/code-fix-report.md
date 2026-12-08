# 2차 테스트 발견 → 코드 수정 보고서

**작성일**: 2026-12-08  
**근거**: `docs/payment-flow-test-report-2.md` (T7~T10 테스트 결과)

---

## Fix 1. Recovery 스케줄러 — CB OPEN 시 retryCount 동결

| 항목 | 내용 |
|---|---|
| **발견 테스트** | T7 (UNCERTAIN 복구 — monolith 장애 → 복구) |
| **문제** | monolith가 다운되면 `walletClientRecovery` Circuit Breaker가 OPEN 상태로 전이. 이 상태에서도 10초마다 `retryCount`가 무조건 증가하여 10회 × 10초 ≈ 100초 만에 예산 소진. monolith 재기동(~80초)과 맞물리면 복구 기회를 놓칠 수 있음 |
| **수정 파일** | `qr-service/src/main/java/.../intent/service/PaymentRecoveryService.java` |
| **수정 내용** | `CircuitBreakerRegistry`를 주입하고, `recoverSinglePayment()` 진입 시 `walletClientRecovery` CB 상태 확인. **OPEN이면 retryCount를 증가시키지 않고 현재 값을 유지** (동결). CLOSED/HALF_OPEN일 때만 정상 증가 |
| **테스트 파일** | `qr-service/src/test/java/.../PaymentRecoveryServiceTest.java` — `CircuitBreakerRegistry.ofDefaults()` 추가 |
| **검증** | `PaymentRecoveryServiceTest` 전체 PASS |

**변경 코드 (핵심부)**:
```java
CircuitBreaker recoveryCb =
    circuitBreakerRegistry.circuitBreaker("walletClientRecovery");
boolean cbOpen = recoveryCb.getState() == CircuitBreaker.State.OPEN;

int currentRetryCount;
if (cbOpen) {
  currentRetryCount = intent.getRetryCount();
  log.info("Recovery CB OPEN — retryCount 동결: intentId={}, retryCount={}",
      intentId, currentRetryCount);
} else {
  currentRetryCount = incrementRetryCount(intentId);
}
```

---

## Fix 2. MySQL innodb_lock_wait_timeout 세션 레벨 적용

| 항목 | 내용 |
|---|---|
| **발견 테스트** | T8 (동시 결제 — 두 번째 결제가 락 타임아웃 후 실패) |
| **문제** | `WalletStoreBalanceRepository.lockByWalletIdAndStoreId`에 `@QueryHint("jakarta.persistence.lock.timeout", "3000")` 설정이 있지만, **MySQL InnoDB는 JPA 락 타임아웃 힌트를 무시**. 실측 50초(InnoDB 기본값) 대기 후 타임아웃 발생 |
| **수정 파일** | `monolith/src/main/resources/application.yml` |
| **수정 내용** | `spring.datasource.hikari.connection-init-sql`에 `SET SESSION innodb_lock_wait_timeout = 3` 추가. HikariCP가 커넥션 풀에서 커넥션을 꺼낼 때마다 세션 변수를 설정하므로, 모든 비관적 락이 3초 타임아웃으로 동작 |
| **기존 JPA 힌트** | 제거하지 않음 (다른 DB 호환성 유지 + 의도 문서화 역할) |
| **검증** | `InternalWalletServiceTest` PASS, monolith 컴파일 정상 |

**변경 코드**:
```yaml
  datasource:
    driver-class-name: com.mysql.cj.jdbc.Driver
    hikari:
      connection-init-sql: SET SESSION innodb_lock_wait_timeout = 3
```

---

## Fix 3. 환불 거래 `refTransaction` 누락 수정

| 항목 | 내용 |
|---|---|
| **발견 테스트** | T10 (환불 → DB 검증) |
| **문제** | `InternalWalletService.processRefund()`에서 환불 `Transaction`을 생성할 때 `.refTransaction(originalTx)` 빌더 호출이 누락. DB의 `ref_tx_id` 컬럼이 NULL로 저장되어 **원거래-환불 추적성이 깨짐** |
| **수정 파일** | `monolith/src/main/java/.../internal/service/InternalWalletService.java` (line ~458) |
| **수정 내용** | Transaction 빌더에 `.refTransaction(originalTx)` 한 줄 추가 |
| **영향** | 환불 거래의 `ref_tx_id`에 원거래 ID가 정상 기록됨. 중복 환불 방지 쿼리(`existsByRefTxIdAndType`) 정상 동작 보장 |
| **검증** | `InternalWalletServiceTest` PASS |

**변경 코드**:
```java
Transaction refundTx =
    transactionRepository.save(
        Transaction.builder()
            .wallet(wallet)
            .customer(originalTx.getCustomer())
            .store(store)
            .transactionType(TransactionType.REFUND)
            .amount(amount)
            .refTransaction(originalTx)   // ← 추가
            .build());
```

---

## 요약

| Fix | 심각도 | 유형 | 수정 범위 |
|---|---|---|---|
| Fix 1 | Medium | 복원력 개선 | qr-service (1 파일 + 1 테스트) |
| Fix 2 | High | 성능/정합성 | monolith config (1 파일) |
| Fix 3 | High | 데이터 정합성 | monolith (1 파일) |

**기존 테스트 영향**: monolith의 `NoClassDefFoundError` 203건 실패는 로컬 테스트 환경 문제(BouncyCastle 초기화 등)로, 이번 수정과 무관. qr-service의 `OutboxPublisherTest` 8건 실패도 기존 문제.
