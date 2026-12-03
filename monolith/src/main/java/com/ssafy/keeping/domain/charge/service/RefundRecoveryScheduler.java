package com.ssafy.keeping.domain.charge.service;

import com.ssafy.keeping.domain.charge.dto.RefundRecoveryReport;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * REFUND_PENDING forward recovery 스케줄러. ShedLock으로 다중 인스턴스 중복 방지.
 *
 * <p>주기 근거: 고객 돈이 회수됐는데 PG 환불이 안 된 상태를 방치하는 시간이므로 일 배치(LotExpiry/Reconcile: 새벽 1회)로는 너무 늦고, 매 회차가
 * 외부 PG 호출이라 qr-service PaymentRecoveryService(10초)만큼 촘촘할 필요도 없다. PaymentReservationScheduler(5분)와 같은
 * 결이되 돈이 걸린 건이라 그보다 빠른 <b>1분</b>을 기본값으로 둔다.
 *
 * <p>fixedRate 가 아니라 fixedDelay 를 쓴다 — PG 호출이 느려도 이전 회차와 겹치지 않는다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(
    name = "charge.refund-recovery.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class RefundRecoveryScheduler {

  private final RefundRecoveryService refundRecoveryService;

  @Scheduled(
      fixedDelayString = "${charge.refund-recovery.fixed-delay-ms:60000}",
      initialDelayString = "${charge.refund-recovery.initial-delay-ms:30000}")
  @SchedulerLock(name = "refundPendingRecovery", lockAtMostFor = "PT10M", lockAtLeastFor = "PT5S")
  public void scheduledRecovery() {
    RefundRecoveryReport report = refundRecoveryService.runOnce(LocalDateTime.now());

    if (report.scanned() == 0) {
      log.debug("[REFUND_RECOVERY_SCHEDULER] REFUND_PENDING 건 없음");
      return;
    }

    log.info(
        "[REFUND_RECOVERY_SCHEDULER] completed: scanned={} claimed={} skipped={} refundDone={} permanentFailed={} retryExhausted={} stillPending={}",
        report.scanned(),
        report.claimed(),
        report.skipped(),
        report.refundDone(),
        report.permanentFailed(),
        report.retryExhausted(),
        report.stillPending());
  }
}
