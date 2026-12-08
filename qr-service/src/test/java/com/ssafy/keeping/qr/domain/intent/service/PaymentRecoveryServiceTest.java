package com.ssafy.keeping.qr.domain.intent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ssafy.keeping.qr.acl.WalletClient;
import com.ssafy.keeping.qr.acl.dto.PreemptRequest;
import com.ssafy.keeping.qr.acl.dto.PreemptResponse;
import com.ssafy.keeping.qr.acl.dto.RefundRequest;
import com.ssafy.keeping.qr.acl.dto.RefundResponse;
import com.ssafy.keeping.qr.common.alert.AlertService;
import com.ssafy.keeping.qr.common.exception.CustomException;
import com.ssafy.keeping.qr.common.exception.ErrorCode;
import com.ssafy.keeping.qr.domain.intent.constant.PaymentStatus;
import com.ssafy.keeping.qr.domain.intent.model.PaymentIntent;
import com.ssafy.keeping.qr.domain.intent.repository.PaymentIntentRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class PaymentRecoveryServiceTest {

  private PaymentIntentRepository paymentIntentRepository;
  private WalletClient walletClient;
  private TransactionTemplate transactionTemplate;
  private MeterRegistry meterRegistry;
  private PaymentRecoveryService service;

  @BeforeEach
  void setUp() {
    paymentIntentRepository = mock(PaymentIntentRepository.class);
    walletClient = mock(WalletClient.class);
    transactionTemplate = mock(TransactionTemplate.class);
    meterRegistry = new SimpleMeterRegistry();
    CircuitBreakerRegistry cbRegistry = CircuitBreakerRegistry.ofDefaults();
    service =
        new PaymentRecoveryService(
            paymentIntentRepository,
            walletClient,
            transactionTemplate,
            meterRegistry,
            mock(AlertService.class),
            cbRegistry);

    // TransactionTemplate.executeWithoutResult: 인자 Consumer를 즉시 실행하도록 stub
    doAnswer(
            invocation -> {
              Consumer<TransactionStatus> callback = invocation.getArgument(0);
              callback.accept(null);
              return null;
            })
        .when(transactionTemplate)
        .executeWithoutResult(any());

    // TransactionTemplate.execute: 인자 TransactionCallback을 즉시 실행하도록 stub
    doAnswer(
            invocation -> {
              TransactionCallback<?> callback = invocation.getArgument(0);
              return callback.doInTransaction(null);
            })
        .when(transactionTemplate)
        .execute(any());
  }

  @Test
  void 선점_성공시_캡처_미도착으로_ROLLED_BACK() {
    // given
    PaymentIntent intent = buildUncertainIntent(300L);
    when(walletClient.preemptForRecovery(any(PreemptRequest.class)))
        .thenReturn(PreemptResponse.builder().preempted(true).build());
    when(paymentIntentRepository.findById(300L)).thenReturn(Optional.of(intent));

    // when
    service.recoverSinglePayment(intent);

    // then
    assertThat(intent.getStatus()).isEqualTo(PaymentStatus.ROLLED_BACK);
    verify(paymentIntentRepository, atLeast(1)).save(intent);

    double noPaymentCount =
        meterRegistry.counter("payment_recovery_attempts_total", "result", "no_payment").count();
    assertThat(noPaymentCount).isEqualTo(1.0);

    // refund는 호출되지 않음
    verify(walletClient, never()).refundForRecovery(any(RefundRequest.class), anyString());
  }

  @Test
  void 선점_실패_DONE_상태면_환불_후_ROLLED_BACK() {
    // given
    PaymentIntent intent = buildUncertainIntent(400L);
    when(walletClient.preemptForRecovery(any(PreemptRequest.class)))
        .thenReturn(
            PreemptResponse.builder()
                .preempted(false)
                .existingStatus("DONE")
                .transactionId(999L)
                .build());
    when(walletClient.refundForRecovery(any(RefundRequest.class), anyString()))
        .thenReturn(RefundResponse.builder().success(true).refundTransactionId(12345L).build());
    when(paymentIntentRepository.findById(400L)).thenReturn(Optional.of(intent));

    // when
    service.recoverSinglePayment(intent);

    // then
    assertThat(intent.getStatus()).isEqualTo(PaymentStatus.ROLLED_BACK);
    double successCount =
        meterRegistry
            .counter("payment_recovery_attempts_total", "result", "refund_success")
            .count();
    assertThat(successCount).isEqualTo(1.0);
  }

  @Test
  void 선점_실패_DONE_환불_영구실패시_RECOVERY_FAILED() {
    // given
    PaymentIntent intent = buildUncertainIntent(100L);
    when(walletClient.preemptForRecovery(any(PreemptRequest.class)))
        .thenReturn(
            PreemptResponse.builder()
                .preempted(false)
                .existingStatus("DONE")
                .transactionId(999L)
                .build());
    when(walletClient.refundForRecovery(any(RefundRequest.class), anyString()))
        .thenReturn(RefundResponse.permanentFailed(401, "Unauthorized"));
    when(paymentIntentRepository.findById(100L)).thenReturn(Optional.of(intent));

    // when
    service.recoverSinglePayment(intent);

    // then
    assertThat(intent.getStatus()).isEqualTo(PaymentStatus.RECOVERY_FAILED);
    assertThat(intent.getRecoveryNote()).contains("영구 실패");
    verify(paymentIntentRepository, atLeast(1)).save(intent);

    double permanentCount =
        meterRegistry
            .counter("payment_recovery_attempts_total", "result", "refund_permanent_failure")
            .count();
    assertThat(permanentCount).isEqualTo(1.0);
  }

  @Test
  void 선점_실패_IN_PROGRESS면_일시실패로_재시도() {
    // given
    PaymentIntent intent = buildUncertainIntent(500L);
    when(walletClient.preemptForRecovery(any(PreemptRequest.class)))
        .thenReturn(
            PreemptResponse.builder()
                .preempted(false)
                .existingStatus("IN_PROGRESS")
                .build());
    when(paymentIntentRepository.findById(500L)).thenReturn(Optional.of(intent));

    // when / then: 일시 실패 → RuntimeException 전파 (persist_failure 카운터)
    assertThatThrownBy(() -> service.recoverSinglePayment(intent))
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("재시도");
  }

  @Test
  void 선점_호출_실패시_예외_전파() {
    // given
    PaymentIntent intent = buildUncertainIntent(200L);
    when(paymentIntentRepository.findById(200L)).thenReturn(Optional.of(intent));
    when(walletClient.preemptForRecovery(any(PreemptRequest.class)))
        .thenThrow(new CustomException(ErrorCode.WALLET_SERVICE_UNAVAILABLE));

    // when / then
    assertThatThrownBy(() -> service.recoverSinglePayment(intent))
        .isInstanceOf(CustomException.class);

    // Intent 상태는 그대로 UNCERTAIN 유지
    assertThat(intent.getStatus()).isEqualTo(PaymentStatus.UNCERTAIN);
  }

  @Test
  void retryCount가_10_초과하면_복구시도_없이_RECOVERY_FAILED_전이() {
    // given
    PaymentIntent intent = buildUncertainIntent(600L);
    intent.setRetryCount(10); // 현재 10 → incrementRetryCount에서 11로 증가
    when(paymentIntentRepository.findById(600L)).thenReturn(Optional.of(intent));

    // when
    service.recoverSinglePayment(intent);

    // then
    assertThat(intent.getStatus()).isEqualTo(PaymentStatus.RECOVERY_FAILED);
    assertThat(intent.getRecoveryNote()).contains("최대 재시도 횟수 초과");
    verify(walletClient, never()).preemptForRecovery(any(PreemptRequest.class));

    double maxRetryCount =
        meterRegistry
            .counter("payment_recovery_attempts_total", "result", "max_retry_exceeded")
            .count();
    assertThat(maxRetryCount).isEqualTo(1.0);
  }

  @Test
  void 환불시_originalTransactionId를_포함한다() {
    // given
    Long expectedTxId = 7777L;
    PaymentIntent intent = buildUncertainIntent(700L);
    when(walletClient.preemptForRecovery(any(PreemptRequest.class)))
        .thenReturn(
            PreemptResponse.builder()
                .preempted(false)
                .existingStatus("DONE")
                .transactionId(expectedTxId)
                .build());
    when(walletClient.refundForRecovery(any(RefundRequest.class), anyString()))
        .thenReturn(RefundResponse.builder().success(true).refundTransactionId(8888L).build());
    when(paymentIntentRepository.findById(700L)).thenReturn(Optional.of(intent));

    // when
    service.recoverSinglePayment(intent);

    // then: RefundRequest에 originalTransactionId가 반드시 채워져야 한다
    ArgumentCaptor<RefundRequest> captor = ArgumentCaptor.forClass(RefundRequest.class);
    verify(walletClient).refundForRecovery(captor.capture(), anyString());

    RefundRequest captured = captor.getValue();
    assertThat(captured.getOriginalTransactionId())
        .as("originalTransactionId must be populated from preemptResult.transactionId")
        .isNotNull()
        .isEqualTo(expectedTxId);
    assertThat(captured.getWalletId()).isEqualTo(intent.getWalletId());
    assertThat(captured.getStoreId()).isEqualTo(intent.getStoreId());
    assertThat(captured.getAmount()).isEqualTo(intent.getAmount());
  }

  @Test
  void DONE이지만_txId가_null이면_캡처_미차감으로_처리() {
    // given: DONE이지만 실제 차감이 없었던 경우 (잔액 부족 등)
    PaymentIntent intent = buildUncertainIntent(800L);
    when(walletClient.preemptForRecovery(any(PreemptRequest.class)))
        .thenReturn(
            PreemptResponse.builder()
                .preempted(false)
                .existingStatus("DONE")
                .transactionId(null)
                .build());
    when(paymentIntentRepository.findById(800L)).thenReturn(Optional.of(intent));

    // when
    service.recoverSinglePayment(intent);

    // then: 환불 호출 없이 no_payment로 처리
    verify(walletClient, never()).refundForRecovery(any(RefundRequest.class), anyString());
    assertThat(intent.getStatus()).isEqualTo(PaymentStatus.ROLLED_BACK);

    double noPaymentCount =
        meterRegistry.counter("payment_recovery_attempts_total", "result", "no_payment").count();
    assertThat(noPaymentCount).isEqualTo(1.0);
  }

  @Test
  void 이미_선점된_CANCELLED_상태면_no_payment로_처리() {
    // given: 이전 주기에서 이미 선점됨
    PaymentIntent intent = buildUncertainIntent(900L);
    when(walletClient.preemptForRecovery(any(PreemptRequest.class)))
        .thenReturn(
            PreemptResponse.builder()
                .preempted(false)
                .existingStatus("CANCELLED")
                .build());
    when(paymentIntentRepository.findById(900L)).thenReturn(Optional.of(intent));

    // when
    service.recoverSinglePayment(intent);

    // then
    assertThat(intent.getStatus()).isEqualTo(PaymentStatus.ROLLED_BACK);
    verify(walletClient, never()).refundForRecovery(any(RefundRequest.class), anyString());
  }

  private PaymentIntent buildUncertainIntent(Long id) {
    LocalDateTime now = LocalDateTime.now();
    return PaymentIntent.builder()
        .intentId(id)
        .publicId(UUID.randomUUID())
        .qrTokenId("token-" + id)
        .customerId(1L)
        .walletId(10L)
        .storeId(100L)
        .amount(5000L)
        .status(PaymentStatus.UNCERTAIN)
        .createdAt(now.minusMinutes(5))
        .updatedAt(now)
        .expiresAt(now.minusMinutes(2))
        .build();
  }
}
