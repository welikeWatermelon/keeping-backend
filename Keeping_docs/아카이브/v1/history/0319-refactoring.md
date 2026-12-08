---
title: QR 결제 시스템 리팩토링 (2026-03-19)
tags: [아카이브, history]
created: 2026-12-06
updated: 2026-12-06
---

# QR 결제 시스템 리팩토링 (2026-03-19)

## 개요

QR 결제 시스템의 두 가지 Critical 아키텍처 문제를 해결했습니다.

---

## 문제 1: 트랜잭션 경계 오류 (DB 커넥션 고갈)

### 수정 전

```java
// PaymentRecoveryService.java
@Transactional  // DB 커넥션 획득
public void recoverSinglePayment(PaymentIntent intent) {
    walletClient.checkPayment();  // 최대 61초 대기
    walletClient.refund();        // 최대 61초 대기
    paymentIntentRepository.save(intent);  // 마지막에 DB 저장
}
```

**문제점**: `@Transactional` 안에서 외부 API 호출 시 DB 커넥션을 장시간 점유하여 커넥션 풀 고갈 위험

### 수정 후

```java
// @Transactional 제거!
public void recoverSinglePayment(PaymentIntent intent) {
    // Phase 1: 외부 API 호출 (트랜잭션 없음)
    RecoveryResult result = performExternalRecovery(intent, idempotencyKey);

    // Phase 2: DB 저장 (짧은 트랜잭션)
    persistRecoveryResult(intentId, result);
}

private void persistRecoveryResult(Long intentId, RecoveryResult result) {
    transactionTemplate.executeWithoutResult(status -> {
        PaymentIntent fresh = paymentIntentRepository.findById(intentId).orElseThrow();

        // 동시성 보호: 이미 처리된 경우 스킵
        if (fresh.getStatus() != PaymentStatus.UNCERTAIN) {
            return;
        }

        fresh.markRolledBack(LocalDateTime.now(), result.getNote());
        paymentIntentRepository.save(fresh);
    });
}
```

**해결**: 외부 API 호출과 DB 저장을 분리하여 DB 커넥션 점유 시간 최소화

---

## 문제 2: 타임아웃 + 재시도 폭풍

### 수정 전

```yaml
rest-template:
  read-timeout: 30000     # 30초
resilience4j:
  retry:
    configs:
      strict:
        maxAttempts: 2    # 2회 시도
```

**문제점**: 30초 타임아웃 × 2회 재시도 = 최대 61초 블로킹

### 수정 후

```yaml
# 기본 (읽기)
rest-template:
  connect-timeout: 3000   # 3초
  read-timeout: 5000      # 5초

# 쓰기 작업용 (Fail-Fast)
rest-template-write:
  connect-timeout: 2000   # 2초
  read-timeout: 3000      # 3초

# 복구 작업용
rest-template-recovery:
  connect-timeout: 5000   # 5초
  read-timeout: 10000     # 10초

resilience4j:
  retry:
    configs:
      strict:             # 쓰기 작업용
        maxAttempts: 1    # 재시도 없음
        waitDuration: 0ms
      recovery:           # 복구 작업용
        maxAttempts: 3
        waitDuration: 2000ms
```

**해결**: 용도별 타임아웃 분리 및 Fail-Fast 전략 적용

---

## 수정된 파일

| 파일 | 수정 내용 |
|------|----------|
| `RestTemplateConfig.java` | 용도별 RestTemplate Bean 3개 추가 (기본/쓰기/복구) |
| `application.yml` | 타임아웃/재시도 설정 용도별 분리 |
| `WalletClient.java` | RestTemplate 분리 주입, 복구용 메서드 추가 |
| `PaymentRecoveryService.java` | 트랜잭션 분리 리팩토링 |

---

## RestTemplate 용도별 분리

### 1. restTemplate (기본, @Primary)

- **용도**: 읽기 작업 (잔액 조회 등)
- **타임아웃**: connect 3초 / read 5초

### 2. writeRestTemplate

- **용도**: 쓰기 작업 (결제 캡처, 환불 등)
- **타임아웃**: connect 2초 / read 3초 (Fail-Fast)
- **재시도**: 없음 (maxAttempts: 1)

### 3. recoveryRestTemplate

- **용도**: 백그라운드 복구 작업
- **타임아웃**: connect 5초 / read 10초 (여유있게)
- **재시도**: 3회 (waitDuration: 2초)
- **중요**: 반드시 트랜잭션 외부에서 호출

---

## Circuit Breaker 설정

| Instance | 용도 | waitDurationInOpenState |
|----------|------|-------------------------|
| walletClient | 일반 결제 작업 | 30초 |
| walletClientRecovery | 복구 작업 | 15초 |

---

## 타임아웃 비교표

| 작업 | 수정 전 | 수정 후 | 개선율 |
|-----|--------|--------|-------|
| 결제 캡처 (최악) | 61초 | 3초 | **95% 감소** |
| 복구 작업 (최악) | 122초 | 34초 | **72% 감소** |

### 계산 근거

- **수정 전**: (30초 타임아웃 × 2회 재시도) + 1초 대기 = 61초
- **수정 후 (결제)**: 3초 타임아웃 × 1회 = 3초
- **수정 후 (복구)**: (10초 × 3회) + (2초 × 2) = 34초

---

## 검증 방법

### 1. 단위 테스트

```java
// TransactionTemplate 모킹으로 트랜잭션 분리 검증
@Test
void recoverSinglePayment_shouldNotHoldTransactionDuringExternalCall() {
    // Given: UNCERTAIN 상태의 PaymentIntent
    // When: recoverSinglePayment 호출
    // Then: walletClient 호출 시 트랜잭션 없음 확인
}
```

### 2. 통합 테스트

```java
// WireMock으로 지연 응답 설정 후 타임아웃 검증
@Test
void capture_shouldFailFastWithin3Seconds() {
    // WireMock: 10초 지연 설정
    // 결과: 3초 내 타임아웃 발생 확인
}
```

### 3. 부하 테스트

```bash
# 동시 복구 20건 실행 시 DB 커넥션 고갈 없음 확인
# HikariCP 모니터링: 활성 커넥션 < 최대 풀 사이즈
```

---

## 주의사항

1. **복구 메서드 사용 시**: `checkPaymentForRecovery()`, `refundForRecovery()` 사용
2. **트랜잭션 경계**: 외부 API 호출은 반드시 트랜잭션 외부에서 수행
3. **멱등성 키**: 기존과 동일한 방식으로 생성 (변경 없음)
4. **동시성 보호**: `persistRecoveryResult()`에서 상태 재확인
