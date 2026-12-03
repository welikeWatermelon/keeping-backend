package com.ssafy.keeping.domain.charge.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.ssafy.keeping.domain.charge.constant.RefundStatus;
import com.ssafy.keeping.domain.charge.dto.RefundRecoveryReport;
import com.ssafy.keeping.domain.payment.toss.dto.TossCancelRequest;
import com.ssafy.keeping.domain.payment.transactions.constant.TransactionType;
import com.ssafy.keeping.domain.payment.transactions.model.Transaction;
import com.ssafy.keeping.domain.payment.transactions.repository.TransactionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * REFUND_PENDING forward recovery 단위 테스트.
 *
 * <p>CancelServiceSagaTest 와 같은 결(Mockito + 순수 단위)로 작성했다. PG 호출/결과 반영은 CancelService 를 mock 해서 이
 * 서비스의 오케스트레이션(선점 CAS, 한도, 종단 전이, 카운터)만 검증한다.
 */
@ExtendWith(MockitoExtension.class)
class RefundRecoveryServiceTest {

  private static final int MAX_RETRY = 3;

  @Mock private TransactionRepository transactionRepository;
  @Mock private CancelService cancelService;

  private MeterRegistry meterRegistry;
  private RefundRecoveryService refundRecoveryService;

  private final LocalDateTime now = LocalDateTime.of(2026, 9, 3, 12, 0);

  @BeforeEach
  void setUp() {
    meterRegistry = new SimpleMeterRegistry();
    refundRecoveryService =
        new RefundRecoveryService(
            transactionRepository,
            cancelService,
            passThroughTransactionTemplate(),
            meterRegistry,
            MAX_RETRY,
            50,
            7);
  }

  /** TransactionTemplate 은 mock 하지 않고 콜백을 그대로 실행하는 스텁을 쓴다 (트랜잭션 경계는 단위 테스트 관심사가 아니다). */
  private TransactionTemplate passThroughTransactionTemplate() {
    return new TransactionTemplate() {
      @Override
      @SuppressWarnings("unchecked")
      public <T> T execute(TransactionCallback<T> action) {
        return action.doInTransaction(null);
      }
    };
  }

  private Transaction pendingTx(Long id, String paymentKey, int retryCount) {
    return Transaction.builder()
        .transactionId(id)
        .transactionType(TransactionType.CANCEL_CHARGE)
        .amount(50000L)
        .transactionUniqueNo(paymentKey)
        .refundStatus(RefundStatus.REFUND_PENDING)
        .refundRetryCount(retryCount)
        .build();
  }

  private void givenTargets(Transaction... targets) {
    when(transactionRepository.findRefundRecoveryTargets(
            eq(TransactionType.CANCEL_CHARGE),
            eq(RefundStatus.REFUND_PENDING),
            eq(MAX_RETRY),
            any(LocalDateTime.class),
            any(Pageable.class)))
        .thenReturn(List.of(targets));
  }

  private double counter(String result) {
    var c = meterRegistry.find(RefundRecoveryService.RECOVERY_COUNTER).tag("result", result).counter();
    return c == null ? 0d : c.count();
  }

  @Test
  @DisplayName("①PENDING 건을 집어 PG 재호출 → 성공 시 REFUND_DONE 확정 + 카운터 발화")
  void pendingTarget_retrySucceeds_transitionsToDone() {
    // given
    Transaction target = pendingTx(100L, "pk_test_123", 0);
    givenTargets(target);
    when(transactionRepository.claimRefundRetry(100L, RefundStatus.REFUND_PENDING, 0)).thenReturn(1);
    when(cancelService.runTossRefundWithRetry(
            eq(100L), eq("pk_test_123"), any(TossCancelRequest.class), eq(1)))
        .thenReturn(RefundStatus.REFUND_DONE);

    // when
    RefundRecoveryReport report = refundRecoveryService.runOnce(now);

    // then
    assertThat(report.scanned()).isEqualTo(1);
    assertThat(report.claimed()).isEqualTo(1);
    assertThat(report.refundDone()).isEqualTo(1);
    assertThat(report.retryExhausted()).isZero();
    assertThat(counter("refund_done")).isEqualTo(1d);

    // Phase A(로컬 회수)는 절대 재실행되지 않는다 — PG 재호출만 한다
    verify(cancelService, times(1))
        .runTossRefundWithRetry(anyLong(), anyString(), any(TossCancelRequest.class), eq(1));
    verifyNoMoreInteractions(cancelService);

    // 종단 전이(REFUND_FAILED)는 일어나지 않는다 — 상태 반영은 CancelService 쪽이 담당
    verify(transactionRepository, never()).updateRefundStatusIfMatches(anyLong(), any(), any());
  }

  @Test
  @DisplayName("①-2 재호출 시 원본 paymentKey 를 그대로 넘긴다 — Idempotency-Key(\"cancel:\"+paymentKey) 동일 보장")
  void retry_reusesSamePaymentKey_soTossIdempotencyKeyMatches() {
    // given
    givenTargets(pendingTx(100L, "pk_test_123", 1));
    when(transactionRepository.claimRefundRetry(100L, RefundStatus.REFUND_PENDING, 1)).thenReturn(1);
    when(cancelService.runTossRefundWithRetry(anyLong(), anyString(), any(), anyInt()))
        .thenReturn(RefundStatus.REFUND_DONE);

    // when
    refundRecoveryService.runOnce(now);

    // then
    ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<TossCancelRequest> reqCaptor =
        ArgumentCaptor.forClass(TossCancelRequest.class);
    verify(cancelService)
        .runTossRefundWithRetry(eq(100L), keyCaptor.capture(), reqCaptor.capture(), eq(1));

    // RealTossPaymentClient 가 "cancel:" + paymentKey 를 Idempotency-Key 로 쓰므로
    // 같은 paymentKey 로 재호출하는 한 토스 쪽에서 취소 1건으로 합쳐진다(이중환불 불가).
    assertThat(keyCaptor.getValue()).isEqualTo("pk_test_123");
    assertThat(reqCaptor.getValue().getCancelAmount()).isEqualTo(50000L);
    // stub 모드 안전장치: cancelReason 에 실패 주입 마커가 없어야 한다
    assertThat(reqCaptor.getValue().getCancelReason())
        .doesNotContain("FORCE_FAIL")
        .doesNotContain("FORCE_TIMEOUT");
  }

  @Test
  @DisplayName("②실패 시 재시도 카운트 증가 — 한도 전이면 REFUND_PENDING 유지, 종단 전이 없음")
  void transientFailure_incrementsRetryCount_staysPending() {
    // given: retryCount 0 → 이번이 1회차 (한도 3)
    givenTargets(pendingTx(100L, "pk_test_123", 0));
    when(transactionRepository.claimRefundRetry(100L, RefundStatus.REFUND_PENDING, 0)).thenReturn(1);
    when(cancelService.runTossRefundWithRetry(anyLong(), anyString(), any(), eq(1)))
        .thenReturn(RefundStatus.REFUND_PENDING);

    // when
    RefundRecoveryReport report = refundRecoveryService.runOnce(now);

    // then
    assertThat(report.claimed()).isEqualTo(1);
    assertThat(report.stillPending()).isEqualTo(1);
    assertThat(report.retryExhausted()).isZero();
    assertThat(counter("still_pending")).isEqualTo(1d);
    assertThat(counter("retry_exhausted")).isZero();

    // 선점 = retryCount 조건부 +1. 이게 재시도 카운트 증가 경로다.
    verify(transactionRepository).claimRefundRetry(100L, RefundStatus.REFUND_PENDING, 0);
    // 아직 한도 전이므로 종단 상태로 내리지 않는다
    verify(transactionRepository, never()).updateRefundStatusIfMatches(anyLong(), any(), any());
  }

  @Test
  @DisplayName("②-2 PG 호출이 예외를 던져도 스윕이 죽지 않고 REFUND_PENDING 으로 남는다")
  void exceptionDuringRetry_isSwallowed_staysPending() {
    // given
    givenTargets(pendingTx(100L, "pk_test_123", 0));
    when(transactionRepository.claimRefundRetry(100L, RefundStatus.REFUND_PENDING, 0)).thenReturn(1);
    when(cancelService.runTossRefundWithRetry(anyLong(), anyString(), any(), eq(1)))
        .thenThrow(new RuntimeException("네트워크 타임아웃"));

    // when
    RefundRecoveryReport report = refundRecoveryService.runOnce(now);

    // then
    assertThat(report.stillPending()).isEqualTo(1);
    assertThat(counter("still_pending")).isEqualTo(1d);
  }

  @Test
  @DisplayName("③한도 초과 시 종단 상태 REFUND_FAILED 전이 + retry_exhausted 카운터 발화")
  void lastAttemptFails_transitionsToTerminalRefundFailed() {
    // given: retryCount = MAX_RETRY - 1 → 이번이 마지막(3회차) 시도
    givenTargets(pendingTx(100L, "pk_test_123", MAX_RETRY - 1));
    when(transactionRepository.claimRefundRetry(
            100L, RefundStatus.REFUND_PENDING, MAX_RETRY - 1))
        .thenReturn(1);
    when(cancelService.runTossRefundWithRetry(anyLong(), anyString(), any(), eq(1)))
        .thenReturn(RefundStatus.REFUND_PENDING);
    when(transactionRepository.updateRefundStatusIfMatches(
            100L, RefundStatus.REFUND_PENDING, RefundStatus.REFUND_FAILED))
        .thenReturn(1);

    // when
    RefundRecoveryReport report = refundRecoveryService.runOnce(now);

    // then
    assertThat(report.retryExhausted()).isEqualTo(1);
    assertThat(report.stillPending()).isZero();
    assertThat(counter("retry_exhausted")).isEqualTo(1d);
    assertThat(counter("still_pending")).isZero();

    verify(transactionRepository)
        .updateRefundStatusIfMatches(
            100L, RefundStatus.REFUND_PENDING, RefundStatus.REFUND_FAILED);
  }

  @Test
  @DisplayName("③-2 종단 전이 후에는 다시 집히지 않는다 — 조회가 REFUND_PENDING + retryCount<한도 만 본다")
  void terminalRows_areNotScannedAgain() {
    // given: 종단 전이 후의 상태 — 조회 결과가 비어 있다
    givenTargets();

    // when
    RefundRecoveryReport report = refundRecoveryService.runOnce(now);

    // then
    assertThat(report.scanned()).isZero();
    verifyNoInteractions(cancelService);

    // 조회 조건 검증: 상태는 REFUND_PENDING, 한도는 maxRetryCount
    verify(transactionRepository)
        .findRefundRecoveryTargets(
            eq(TransactionType.CANCEL_CHARGE),
            eq(RefundStatus.REFUND_PENDING),
            eq(MAX_RETRY),
            eq(now.minusDays(7)),
            any(Pageable.class));
  }

  @Test
  @DisplayName("④이미 완료된 건은 집지 않는다 — 선점 CAS 실패 시 PG 호출 없이 스킵")
  void alreadyResolvedTarget_claimFails_noPgCall() {
    // given: 조회 직후 다른 인스턴스가 먼저 확정 → claim 이 0행 반환
    givenTargets(pendingTx(100L, "pk_test_123", 0));
    when(transactionRepository.claimRefundRetry(100L, RefundStatus.REFUND_PENDING, 0)).thenReturn(0);

    // when
    RefundRecoveryReport report = refundRecoveryService.runOnce(now);

    // then
    assertThat(report.scanned()).isEqualTo(1);
    assertThat(report.claimed()).isZero();
    assertThat(report.skipped()).isEqualTo(1);

    // PG 재호출이 일어나지 않아야 한다 (이중환불 시도 방지)
    verifyNoInteractions(cancelService);
    verify(transactionRepository, never()).updateRefundStatusIfMatches(anyLong(), any(), any());
  }

  @Test
  @DisplayName("PG 영구 실패는 REFUND_PERMANENT_FAILED 로 확정되고 재시도하지 않는다")
  void permanentFailure_isCountedAndNotRetried() {
    // given
    givenTargets(pendingTx(100L, "pk_test_123", 0));
    when(transactionRepository.claimRefundRetry(100L, RefundStatus.REFUND_PENDING, 0)).thenReturn(1);
    when(cancelService.runTossRefundWithRetry(anyLong(), anyString(), any(), eq(1)))
        .thenReturn(RefundStatus.REFUND_PERMANENT_FAILED);

    // when
    RefundRecoveryReport report = refundRecoveryService.runOnce(now);

    // then
    assertThat(report.permanentFailed()).isEqualTo(1);
    assertThat(report.stillPending()).isZero();
    assertThat(counter("permanent_failed")).isEqualTo(1d);
    verify(transactionRepository, never()).updateRefundStatusIfMatches(anyLong(), any(), any());
  }

  @Test
  @DisplayName("여러 건 혼재 — 각각 독립적으로 처리되고 한 건의 실패가 나머지를 막지 않는다")
  void multipleTargets_processedIndependently() {
    // given
    givenTargets(
        pendingTx(100L, "pk_a", 0), pendingTx(200L, "pk_b", 0), pendingTx(300L, "pk_c", 0));
    when(transactionRepository.claimRefundRetry(100L, RefundStatus.REFUND_PENDING, 0)).thenReturn(1);
    when(transactionRepository.claimRefundRetry(200L, RefundStatus.REFUND_PENDING, 0)).thenReturn(0);
    when(transactionRepository.claimRefundRetry(300L, RefundStatus.REFUND_PENDING, 0)).thenReturn(1);

    when(cancelService.runTossRefundWithRetry(eq(100L), eq("pk_a"), any(), eq(1)))
        .thenThrow(new RuntimeException("boom"));
    when(cancelService.runTossRefundWithRetry(eq(300L), eq("pk_c"), any(), eq(1)))
        .thenReturn(RefundStatus.REFUND_DONE);

    // when
    RefundRecoveryReport report = refundRecoveryService.runOnce(now);

    // then
    assertThat(report.scanned()).isEqualTo(3);
    assertThat(report.claimed()).isEqualTo(2);
    assertThat(report.skipped()).isEqualTo(1);
    assertThat(report.stillPending()).isEqualTo(1);
    assertThat(report.refundDone()).isEqualTo(1);

    // 선점 실패한 200L 은 PG 호출 자체가 없다
    verify(cancelService, never()).runTossRefundWithRetry(eq(200L), anyString(), any(), anyInt());
  }
}
