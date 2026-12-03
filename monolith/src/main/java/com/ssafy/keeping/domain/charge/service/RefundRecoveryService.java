package com.ssafy.keeping.domain.charge.service;

import com.ssafy.keeping.domain.charge.constant.RefundStatus;
import com.ssafy.keeping.domain.charge.dto.RefundRecoveryReport;
import com.ssafy.keeping.domain.payment.toss.dto.TossCancelRequest;
import com.ssafy.keeping.domain.payment.transactions.constant.TransactionType;
import com.ssafy.keeping.domain.payment.transactions.model.Transaction;
import com.ssafy.keeping.domain.payment.transactions.repository.TransactionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 충전(선결제) 취소 Saga 의 <b>forward recovery</b> — REFUND_PENDING 건 자동 재환불.
 *
 * <p>결함 배경: {@link CancelService#cancelPayment}는 Phase A(로컬 포인트 회수)를 커밋한 뒤 Phase B(토스 취소)를 3회 인라인
 * 재시도한다. 3회가 모두 일시 실패로 소진되면 <b>포인트는 회수됐는데 PG 환불은 안 된</b> 상태로 refundStatus=REFUND_PENDING 인 채 남는다.
 * 이 서비스가 그 건을 주기적으로 다시 집어 토스 취소를 재호출한다.
 *
 * <p><b>Phase A 는 절대 재실행하지 않는다.</b> 로컬 회수는 이미 커밋된 상태이므로, 여기서는 PG 취소 호출과 refundStatus 반영만 한다.
 *
 * <p><b>멱등성</b>: {@code RealTossPaymentClient.cancelPayment()} 가 {@code Idempotency-Key: "cancel:" +
 * paymentKey} 를 붙인다. 멱등키가 paymentKey 하나로 결정되므로, 인라인 재시도든 몇 시간 뒤 이 스케줄러의 재시도든 같은 paymentKey 로 호출하는 한
 * 토스 쪽에서 취소 1건으로 합쳐진다 → 이중환불이 구조적으로 불가능하다. 그래서 여기서는 별도의 멱등키 저장/생성이 필요 없다.
 *
 * <p><b>중복 실행 방지</b>: 스케줄러 진입은 ShedLock({@code RefundRecoveryScheduler})이 막고, 건 단위로는 {@code
 * claimRefundRetry} 조건부 UPDATE(CAS)가 한 번 더 막는다. 락이 만료되어 두 인스턴스가 동시에 들어와도 한 건을 두 번 PG 호출하지 않는다.
 *
 * <p><b>stub 모드</b>: {@code payment.toss.mode=stub}(기본값)에서 StubTossPaymentClient 는 cancelReason 에
 * FORCE_FAIL/FORCE_TIMEOUT 마커가 없으면 항상 성공을 돌려준다. 이 서비스가 만드는 cancelReason 에는 그 마커가 없으므로 stub 환경에서 집힌
 * 건은 첫 회차에 REFUND_DONE 으로 확정되고 다시는 조회되지 않는다 — 무한 성공/실패 루프가 생기지 않는다.
 */
@Slf4j
@Service
public class RefundRecoveryService {

  /** 재시도 결과 카운터. tag: result = refund_done | permanent_failed | still_pending | retry_exhausted */
  static final String RECOVERY_COUNTER = "charge_refund_recovery_total";

  /** 종단 실패 구조화 로그 태그. [LEDGER_MISMATCH] 와 의도적으로 구분한다(원장 불일치가 아니라 PG 미환불이다). */
  private static final String TAG_RETRY_EXHAUSTED = "[REFUND_RECOVERY_EXHAUSTED]";

  private static final String RECOVERY_CANCEL_REASON = "충전 취소 자동 복구 재환불(forward recovery)";

  private final TransactionRepository transactionRepository;
  private final CancelService cancelService;
  private final TransactionTemplate transactionTemplate;
  private final MeterRegistry meterRegistry;

  private final int maxRetryCount;
  private final int batchSize;
  private final int lookbackDays;

  public RefundRecoveryService(
      TransactionRepository transactionRepository,
      CancelService cancelService,
      TransactionTemplate transactionTemplate,
      MeterRegistry meterRegistry,
      @Value("${charge.refund-recovery.max-retry-count:10}") int maxRetryCount,
      @Value("${charge.refund-recovery.batch-size:50}") int batchSize,
      @Value("${charge.refund-recovery.lookback-days:7}") int lookbackDays) {
    this.transactionRepository = transactionRepository;
    this.cancelService = cancelService;
    this.transactionTemplate = transactionTemplate;
    this.meterRegistry = meterRegistry;
    this.maxRetryCount = maxRetryCount;
    this.batchSize = batchSize;
    this.lookbackDays = lookbackDays;
  }

  /**
   * 1회 스윕. 스케줄러(ShedLock 하)에서 호출한다.
   *
   * <p>트랜잭션을 걸지 않는다 — 외부 PG 호출이 포함되므로 DB 커넥션을 잡은 채 네트워크를 기다리면 안 된다. DB 접근은 건별로 짧은 트랜잭션(선점 CAS, 상태
   * 전이)으로 쪼갠다.
   */
  public RefundRecoveryReport runOnce(LocalDateTime now) {
    List<Transaction> targets =
        transactionRepository.findRefundRecoveryTargets(
            TransactionType.CANCEL_CHARGE,
            RefundStatus.REFUND_PENDING,
            maxRetryCount,
            now.minusDays(lookbackDays),
            PageRequest.of(0, batchSize));

    if (targets.isEmpty()) {
      return new RefundRecoveryReport(0, 0, 0, 0, 0, 0, 0);
    }

    log.info("[REFUND_RECOVERY] REFUND_PENDING 후보 {}건 발견", targets.size());

    int claimed = 0;
    int skipped = 0;
    int refundDone = 0;
    int permanentFailed = 0;
    int retryExhausted = 0;
    int stillPending = 0;

    for (Transaction target : targets) {
      Long txId = target.getTransactionId();
      int attemptNo = target.getRefundRetryCount() + 1;

      // 1) 선점 (조건부 UPDATE). 실패 = 다른 인스턴스가 집었거나 그 사이 확정됨 → PG 호출 없이 스킵.
      if (!claim(txId, target.getRefundRetryCount())) {
        skipped++;
        log.debug("[REFUND_RECOVERY] 선점 실패 - 이미 처리 중이거나 확정됨. txId: {}", txId);
        continue;
      }
      claimed++;

      // 2) PG 취소 재호출 + 결과 반영 (Phase A 재실행 없음)
      RefundStatus result = retryTossCancel(target, attemptNo);

      switch (result) {
        case REFUND_DONE -> {
          refundDone++;
          count("refund_done");
          log.info(
              "[REFUND_RECOVERY] 복구 성공 - txId: {}, paymentKey: {}, attempt: {}",
              txId,
              target.getTransactionUniqueNo(),
              attemptNo);
        }
        case REFUND_PERMANENT_FAILED -> {
          permanentFailed++;
          count("permanent_failed");
          log.warn(
              "[REFUND_RECOVERY] PG 영구 실패 - txId: {}, paymentKey: {}, 수동 확인 필요",
              txId,
              target.getTransactionUniqueNo());
        }
        default -> {
          // 3) 이번 시도가 한도의 마지막이었다면 종단 상태(REFUND_FAILED)로 전이한다 — 무한 재시도 금지.
          //    조회 조건이 refundRetryCount < maxRetryCount 이므로 attemptNo 는 최대 maxRetryCount 다.
          if (attemptNo >= maxRetryCount) {
            if (markRetryExhausted(txId, target.getTransactionUniqueNo(), attemptNo)) {
              retryExhausted++;
            }
          } else {
            stillPending++;
            count("still_pending");
            log.warn(
                "[REFUND_RECOVERY] 미확정 - txId: {}, paymentKey: {}, attempt: {}/{} — 다음 주기에 재시도",
                txId,
                target.getTransactionUniqueNo(),
                attemptNo,
                maxRetryCount);
          }
        }
      }
    }

    return new RefundRecoveryReport(
        targets.size(), claimed, skipped, refundDone, permanentFailed, retryExhausted, stillPending);
  }

  /**
   * 토스 취소 1회 재호출. {@link CancelService#runTossRefundWithRetry}를 maxAttempts=1 로 재사용한다 — PG 호출, 에러
   * 분류(ALREADY_CANCELED = 성공 / 영구실패 / 일시실패), refundStatus 반영이 인라인 경로와 완전히 동일한 코드다. 재시도 간격은 이 스케줄러의 실행
   * 주기가 담당하므로 내부 루프는 1회로 둔다.
   */
  private RefundStatus retryTossCancel(Transaction target, int attemptNo) {
    TossCancelRequest request =
        TossCancelRequest.builder()
            .cancelReason(RECOVERY_CANCEL_REASON)
            .cancelAmount(target.getAmount())
            .build();

    try {
      return cancelService.runTossRefundWithRetry(
          target.getTransactionId(), target.getTransactionUniqueNo(), request, 1);
    } catch (Exception e) {
      log.warn(
          "[REFUND_RECOVERY] 재환불 시도 중 예외 - txId: {}, attempt: {}, error: {}",
          target.getTransactionId(),
          attemptNo,
          e.getMessage());
      return RefundStatus.REFUND_PENDING;
    }
  }

  /** 건 선점 — refundStatus 가 아직 REFUND_PENDING 이고 retryCount 가 기대값일 때만 +1. */
  private boolean claim(Long txId, int expectedRetryCount) {
    Integer updated =
        transactionTemplate.execute(
            status ->
                transactionRepository.claimRefundRetry(
                    txId, RefundStatus.REFUND_PENDING, expectedRetryCount));
    return updated != null && updated > 0;
  }

  /** 재시도 한도 초과 → 종단 상태(REFUND_FAILED) 전이. 이후 스캔 대상에서 빠진다. */
  private boolean markRetryExhausted(Long txId, String paymentKey, int attemptNo) {
    Integer updated =
        transactionTemplate.execute(
            status ->
                transactionRepository.updateRefundStatusIfMatches(
                    txId, RefundStatus.REFUND_PENDING, RefundStatus.REFUND_FAILED));

    if (updated == null || updated == 0) {
      log.debug("[REFUND_RECOVERY] 한도 초과 전이 스킵 - 이미 확정됨. txId: {}", txId);
      return false;
    }

    count("retry_exhausted");
    // 종단 실패 — 원장 불일치([LEDGER_MISMATCH])가 아니라 "PG 미환불" 이므로 별도 태그로 남긴다.
    log.error(
        "{} 재환불 한도 초과로 종단 실패 - txId: {}, paymentKey: {}, attempts: {}, "
            + "포인트는 회수됐으나 PG 환불 미확정. 운영자 수동 환불 필요",
        TAG_RETRY_EXHAUSTED,
        txId,
        paymentKey,
        attemptNo);
    return true;
  }

  private void count(String result) {
    meterRegistry
        .counter(RECOVERY_COUNTER, "result", result)
        .increment();
  }
}
