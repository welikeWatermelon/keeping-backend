package com.ssafy.keeping.qr.domain.intent.service;

import com.ssafy.keeping.qr.acl.WalletClient;
import com.ssafy.keeping.qr.acl.dto.PreemptRequest;
import com.ssafy.keeping.qr.acl.dto.PreemptResponse;
import com.ssafy.keeping.qr.acl.dto.RefundRequest;
import com.ssafy.keeping.qr.acl.dto.RefundResponse;
import com.ssafy.keeping.qr.common.alert.AlertService;
import com.ssafy.keeping.qr.domain.intent.constant.PaymentStatus;
import com.ssafy.keeping.qr.domain.intent.model.PaymentIntent;
import com.ssafy.keeping.qr.domain.intent.repository.PaymentIntentRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 결제 에러 복구 서비스 - UNCERTAIN 상태의 결제에 대해 실제 결제 여부 확인 후 보상 트랜잭션 수행 - @Scheduled + DB 플래그 방식 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentRecoveryService {

  private final PaymentIntentRepository paymentIntentRepository;
  private final WalletClient walletClient;
  private final TransactionTemplate transactionTemplate;
  private final MeterRegistry meterRegistry;
  private final AlertService alertService;
  private final CircuitBreakerRegistry circuitBreakerRegistry;

  private static final String RECOVERY_COUNTER = "payment_recovery_attempts_total";

  /** 복구 대상 존재 플래그 */
  private final AtomicBoolean hasRecoveryTarget = new AtomicBoolean(false);

  /** 복구 대상 조회 범위 (최근 7일) */
  private static final int RECOVERY_DAYS = 7;

  /**
   * 서버 시작 시 복구 플래그 설정. 실제 복구는 다음 @Scheduled 주기에서 ShedLock 분산락 하에 실행된다.
   * (self-invocation은 @SchedulerLock 프록시를 우회하므로 직접 호출 금지)
   */
  @PostConstruct
  public void recoverOnStartup() {
    log.info("서버 시작 - 복구 대상 플래그 설정 (다음 @Scheduled 주기에서 실행)");
    hasRecoveryTarget.set(true);
  }

  /** 복구 필요 플래그 설정 - FundsService에서 호출 */
  public void markRecoveryNeeded() {
    hasRecoveryTarget.set(true);
    log.debug("복구 대상 플래그 설정됨");
  }

  /**
   * 주기적 복구 (10초 간격) ShedLock 분산락으로 다중 인스턴스 중복 실행 방지. hasRecoveryTarget 플래그가 true일 때만 실제 복구 수행 (로컬
   * 최적화).
   */
  @Scheduled(fixedRate = 10000)
  @SchedulerLock(name = "paymentRecovery", lockAtMostFor = "PT5M", lockAtLeastFor = "PT1S")
  public void recoverPeriodically() {
    if (!hasRecoveryTarget.get()) {
      return;
    }

    doRecover();
  }

  /** 복구 대상 조회 및 개별 복구 수행 */
  private void doRecover() {
    LocalDateTime now = LocalDateTime.now();
    LocalDateTime since = now.minusDays(RECOVERY_DAYS);

    List<PaymentIntent> targets =
        paymentIntentRepository.findRecoveryTargets(
            PaymentStatus.UNCERTAIN, PaymentStatus.PENDING, now, since);

    if (targets.isEmpty()) {
      hasRecoveryTarget.set(false);
      log.debug("복구 대상 없음 - 플래그 해제");
      return;
    }

    log.info("복구 대상 {}건 발견", targets.size());

    for (PaymentIntent intent : targets) {
      try {
        recoverSinglePayment(intent);
      } catch (Exception e) {
        log.error("결제 복구 실패: intentId={}, error={}", intent.getIntentId(), e.getMessage());
      }
    }
  }

  /**
   * 개별 결제 복구 로직 (트랜잭션 분리)
   *
   * <p>핵심 변경: @Transactional 제거 → 외부 API 호출과 DB 저장 분리 - Phase 1: 외부 API 호출 (트랜잭션 없음, DB 커넥션 미점유) -
   * Phase 2: DB 저장 (짧은 트랜잭션)
   *
   * <p>이점: - DB 커넥션 고갈 방지 (외부 API 대기 중 커넥션 점유 X) - 복구용 RestClient 사용 (10초 타임아웃, 재시도 3회)
   */
  private static final int MAX_RETRY_COUNT = 10;

  public void recoverSinglePayment(PaymentIntent intent) {
    Long intentId = intent.getIntentId();

    // CB OPEN 상태면 retryCount를 동결하여 예산 낭비 방지
    CircuitBreaker recoveryCb =
        circuitBreakerRegistry.circuitBreaker("walletClientRecovery");
    boolean cbOpen = recoveryCb.getState() == CircuitBreaker.State.OPEN;

    int currentRetryCount;
    if (cbOpen) {
      currentRetryCount = intent.getRetryCount();
      log.info(
          "Recovery CB OPEN — retryCount 동결: intentId={}, retryCount={}",
          intentId,
          currentRetryCount);
    } else {
      currentRetryCount = incrementRetryCount(intentId);
    }

    // 복구 재시도 5회 이상 경고
    if (currentRetryCount >= 5 && intent.getStatus() == PaymentStatus.UNCERTAIN) {
      alertService.notifyRecoveryWarning(intent, currentRetryCount);
    }

    // 최대 재시도 초과 시 RECOVERY_FAILED로 전이하고 종료
    if (currentRetryCount > MAX_RETRY_COUNT) {
      markMaxRetryExceeded(intentId, currentRetryCount);
      meterRegistry.counter(RECOVERY_COUNTER, "result", "max_retry_exceeded").increment();
      return;
    }

    String idempotencyKey = generateIdempotencyKey(intent);

    log.info(
        "결제 복구 시작: intentId={}, retryCount={}, idempotencyKey={}",
        intentId,
        currentRetryCount,
        idempotencyKey);

    // Phase 1: 외부 API 호출 (트랜잭션 없음)
    RecoveryResult result = performExternalRecovery(intent, idempotencyKey);

    try {
      // Phase 2: DB 저장 (짧은 트랜잭션)
      persistRecoveryResult(intentId, result);
      meterRegistry.counter(RECOVERY_COUNTER, "result", result.getKind()).increment();
    } catch (RuntimeException e) {
      // persistRecoveryResult 내부 재시도 throw 또는 Phase 2 자체 오류
      meterRegistry.counter(RECOVERY_COUNTER, "result", "persist_failure").increment();
      throw e;
    }
  }

  /**
   * 외부 API 호출 수행 (트랜잭션 없음)
   * 선점-후-행동(preempt-then-act) 패턴:
   * 1. INSERT IGNORE로 CANCELLED 톰스톤 선점 시도
   * 2. 선점 성공 → 캡처 미도착, 안전하게 취소 가능
   * 3. 선점 실패 → 기존 행 상태에 따라 분기 (DONE→환불, IN_PROGRESS→재시도 대기)
   */
  private RecoveryResult performExternalRecovery(PaymentIntent intent, String idempotencyKey) {
    // 1. 선점 시도: 캡처와 동일한 멱등키로 CANCELLED 톰스톤 INSERT IGNORE
    PreemptRequest preemptRequest =
        PreemptRequest.builder()
            .customerId(intent.getCustomerId())
            .walletId(intent.getWalletId())
            .storeId(intent.getStoreId())
            .captureKeyUuid(idempotencyKey)
            .build();

    PreemptResponse preemptResult = walletClient.preemptForRecovery(preemptRequest);

    if (preemptResult == null) {
      return RecoveryResult.refundFailed("선점 응답 없음");
    }

    // 2. 선점 성공 → 캡처가 아직 도착하지 않음, 톰스톤이 이후 캡처를 차단
    if (preemptResult.isPreempted()) {
      log.info("복구 선점 성공 (캡처 미도착): intentId={}", intent.getIntentId());
      return RecoveryResult.noPaymentFound("선점 성공 - 캡처 미도착 확인, 톰스톤으로 차단");
    }

    // 3. 선점 실패 → 기존 행 상태에 따라 분기
    String existingStatus = preemptResult.getExistingStatus();

    if ("IN_PROGRESS".equals(existingStatus)) {
      log.info("캡처 진행 중 - 다음 주기에 재시도: intentId={}", intent.getIntentId());
      return RecoveryResult.refundFailed("캡처 진행 중 - 재시도 필요");
    }

    if ("CANCELLED".equals(existingStatus)) {
      log.info("이미 선점됨: intentId={}", intent.getIntentId());
      return RecoveryResult.noPaymentFound("이미 선점 완료 - 캡처 미도착");
    }

    if ("DONE".equals(existingStatus)) {
      // 캡처가 완료됨 → 환불 필요
      Long transactionId = preemptResult.getTransactionId();
      if (transactionId == null) {
        log.info("캡처 DONE이나 txId 없음 (잔액 부족 등): intentId={}", intent.getIntentId());
        return RecoveryResult.noPaymentFound("캡처 DONE, 실제 차감 없음 (txId null)");
      }

      log.info("캡처 완료 확인 - 환불 진행: intentId={}, txId={}", intent.getIntentId(), transactionId);
      return performRefund(intent, transactionId);
    }

    log.warn("알 수 없는 선점 결과: intentId={}, status={}", intent.getIntentId(), existingStatus);
    return RecoveryResult.refundFailed("알 수 없는 상태: " + existingStatus);
  }

  /** 캡처 완료된 결제에 대한 환불 처리 */
  private RecoveryResult performRefund(PaymentIntent intent, Long transactionId) {
    String refundIdempotencyKey = generateRefundIdempotencyKey(intent);

    RefundRequest refundRequest =
        RefundRequest.builder()
            .walletId(intent.getWalletId())
            .storeId(intent.getStoreId())
            .amount(intent.getAmount())
            .originalTransactionId(transactionId)
            .reason("UNCERTAIN 상태 자동 복구")
            .build();

    RefundResponse refundResult =
        walletClient.refundForRecovery(refundRequest, refundIdempotencyKey);

    if (refundResult != null && refundResult.isSuccess()) {
      log.info(
          "결제 환불 완료: intentId={}, refundTxId={}",
          intent.getIntentId(),
          refundResult.getRefundTransactionId());
      return RecoveryResult.refundSuccess("환불 완료 - txId: " + refundResult.getRefundTransactionId());
    } else if (refundResult != null && refundResult.isPermanent()) {
      log.error(
          "환불 영구 실패 - 수동 확인 필요: intentId={}, message={}",
          intent.getIntentId(),
          refundResult.getMessage());
      String reason = "환불 영구 실패: " + refundResult.getMessage();
      alertService.notifyRecoveryFailed(intent, reason);
      return RecoveryResult.refundPermanentlyFailed("영구 실패(수동 확인): " + refundResult.getMessage());
    } else {
      log.error("환불 일시 실패: intentId={}, response={}", intent.getIntentId(), refundResult);
      return RecoveryResult.refundFailed("환불 실패");
    }
  }

  /** 복구 결과 DB 저장 (짧은 트랜잭션) - transactionTemplate 사용으로 명시적 트랜잭션 경계 - 동시성 보호: 이미 처리된 경우 스킵 */
  private void persistRecoveryResult(Long intentId, RecoveryResult result) {
    transactionTemplate.executeWithoutResult(
        status -> {
          PaymentIntent fresh =
              paymentIntentRepository
                  .findById(intentId)
                  .orElseThrow(() -> new RuntimeException("PaymentIntent not found: " + intentId));

          // 동시성 보호: UNCERTAIN 또는 만료된 PENDING만 처리, 그 외 스킵
          if (fresh.getStatus() != PaymentStatus.UNCERTAIN
              && fresh.getStatus() != PaymentStatus.PENDING) {
            log.info("이미 처리됨 - 스킵: intentId={}, status={}", intentId, fresh.getStatus());
            return;
          }

          if (result.isSuccess()) {
            if (fresh.getStatus() == PaymentStatus.UNCERTAIN) {
              fresh.markRolledBack(LocalDateTime.now(), result.getNote());
            } else {
              // 만료 PENDING → CANCELED (PENDING→CANCELED 전이는 허용됨)
              fresh.markCanceled(LocalDateTime.now());
              fresh.setRecoveryNote(result.getNote());
            }
            paymentIntentRepository.save(fresh);
            log.info("복구 결과 저장 완료: intentId={}, fromStatus={}", intentId, fresh.getStatus());
          } else if (result.isPermanentFailure()) {
            if (fresh.getStatus() == PaymentStatus.UNCERTAIN) {
              fresh.markRecoveryFailed(LocalDateTime.now(), result.getNote());
            } else {
              // 만료 PENDING 영구 실패 — CANCELED로 전이하고 실패 사유 기록
              fresh.markCanceled(LocalDateTime.now());
              fresh.setRecoveryNote("복구 영구 실패: " + result.getNote());
            }
            paymentIntentRepository.save(fresh);
            log.error("[RECOVERY_FAILED] intentId={} - 수동 확인 필요", intentId);
          } else {
            // 일시 실패 시 RuntimeException → 재시도 필요
            throw new RuntimeException("복구 실패 - 재시도 필요: " + result.getNote());
          }
        });
  }

  /** retryCount 증가 (별도 짧은 트랜잭션) */
  private int incrementRetryCount(Long intentId) {
    return transactionTemplate.execute(
        status -> {
          PaymentIntent fresh =
              paymentIntentRepository
                  .findById(intentId)
                  .orElseThrow(() -> new RuntimeException("PaymentIntent not found: " + intentId));
          int newCount = fresh.getRetryCount() + 1;
          fresh.setRetryCount(newCount);
          paymentIntentRepository.save(fresh);
          return newCount;
        });
  }

  /** 최대 재시도 초과 시 RECOVERY_FAILED 또는 CANCELED 전이 */
  private void markMaxRetryExceeded(Long intentId, int retryCount) {
    transactionTemplate.executeWithoutResult(
        status -> {
          PaymentIntent fresh =
              paymentIntentRepository
                  .findById(intentId)
                  .orElseThrow(() -> new RuntimeException("PaymentIntent not found: " + intentId));

          if (fresh.getStatus() != PaymentStatus.UNCERTAIN
              && fresh.getStatus() != PaymentStatus.PENDING) {
            log.info("이미 처리됨 - 스킵: intentId={}, status={}", intentId, fresh.getStatus());
            return;
          }

          String reason = "최대 재시도 횟수 초과 (" + retryCount + "회)";

          if (fresh.getStatus() == PaymentStatus.UNCERTAIN) {
            fresh.markRecoveryFailed(LocalDateTime.now(), reason);
          } else {
            // 만료 PENDING → CANCELED
            fresh.markCanceled(LocalDateTime.now());
            fresh.setRecoveryNote(reason);
          }
          paymentIntentRepository.save(fresh);
          log.error(
              "[MAX_RETRY_EXCEEDED] intentId={} retryCount={} - 수동 확인 필요", intentId, retryCount);
          alertService.notifyRecoveryFailed(fresh, reason);
        });
  }

  /** 복구 결과 DTO kind는 Prometheus Counter tag 용도 */
  private record RecoveryResult(boolean success, String note, String kind) {
    static RecoveryResult noPaymentFound(String note) {
      return new RecoveryResult(true, note, "no_payment");
    }

    static RecoveryResult refundSuccess(String note) {
      return new RecoveryResult(true, note, "refund_success");
    }

    static RecoveryResult refundFailed(String note) {
      return new RecoveryResult(false, note, "refund_transient_failure");
    }

    static RecoveryResult refundPermanentlyFailed(String note) {
      return new RecoveryResult(false, note, "refund_permanent_failure");
    }

    boolean isSuccess() {
      return success;
    }

    boolean isPermanentFailure() {
      return !success && "refund_permanent_failure".equals(kind);
    }

    String getNote() {
      return note;
    }

    String getKind() {
      return kind;
    }
  }

  /** PaymentIntent 기반 결정적 멱등성 키 생성 */
  private String generateIdempotencyKey(PaymentIntent intent) {
    return UUID.nameUUIDFromBytes(("capture:" + intent.getPublicId().toString()).getBytes())
        .toString();
  }

  /** 환불용 멱등성 키 생성 */
  private String generateRefundIdempotencyKey(PaymentIntent intent) {
    return UUID.nameUUIDFromBytes(("refund:" + intent.getPublicId().toString()).getBytes())
        .toString();
  }
}
