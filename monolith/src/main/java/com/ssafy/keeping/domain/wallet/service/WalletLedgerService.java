package com.ssafy.keeping.domain.wallet.service;

import com.ssafy.keeping.domain.payment.transactions.model.Transaction;
import com.ssafy.keeping.domain.wallet.model.WalletLotMove;
import com.ssafy.keeping.domain.wallet.model.WalletStoreBalance;
import com.ssafy.keeping.domain.wallet.model.WalletStoreLot;
import com.ssafy.keeping.domain.wallet.repository.WalletLotMoveRepository;
import com.ssafy.keeping.domain.wallet.repository.WalletStoreLotRepository;
import com.ssafy.keeping.global.exception.CustomException;
import com.ssafy.keeping.global.exception.constants.ErrorCode;
import com.ssafy.keeping.global.metrics.LedgerMetrics;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 지갑 원장 핵심 로직: Lot 복원, 만료 정산, 대사용 합계 조회.
 *
 * <p>시그니처 변경 금지 — 3명의 에이전트가 이 인터페이스를 전제로 코드를 작성한다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WalletLedgerService {

  private final WalletStoreLotRepository lotRepository;
  private final WalletLotMoveRepository lotMoveRepository;
  private final LedgerMetrics ledgerMetrics;

  /**
   * 결제 취소 시 원거래(USE)의 Lot을 복원한다. (balance 보정 없는 호환용 오버로드)
   *
   * <p>PaymentRefundService 199~230행의 LOT 복원 로직과 동일하되, 합계 검증은 호출자가 수행한다.
   *
   * <p><b>주의</b>: 만료 Lot으로의 복원이 스킵되면 balance 보정이 필요하다. 이미 잠긴 balance 행을 가진
   * 호출자는 {@link #restoreLotsByOriginalTx(Transaction, Transaction, WalletStoreBalance)}를 사용하라.
   *
   * @param original 원 USE 거래
   * @param cancelTx 취소(CANCEL_USE) 거래
   * @return 회계 처리된 총 금액 (실제 복원액 + 만료로 스킵된 금액)
   */
  public long restoreLotsByOriginalTx(Transaction original, Transaction cancelTx) {
    return restoreLotsByOriginalTx(original, cancelTx, null);
  }

  /**
   * 결제 취소 시 원거래(USE)의 Lot을 복원한다.
   *
   * <p>H-8: 이미 만료 정산되었거나(expiredSettledAt != null) 만료 시각이 지난(expiredAt <= now) Lot에는
   * 복원하지 않는다. 그런 Lot에 amount_remaining을 되살리면
   *
   * <ul>
   *   <li>만료 스윕의 {@code expired_settled_at IS NULL} 조건에 걸려 다시는 정산되지 않고,
   *   <li>{@code findSpendableLots}의 {@code expired_at > :now} 조건에 걸려 결제에도 쓰이지 않아
   * </ul>
   *
   * 영구히 쓸 수 없는 유령 잔액이 balance에 남는다(다음 결제 때 lot_shortfall로 표면화).
   *
   * <p>따라서 만료된 몫은 복원하지 않고(= 만료 포인트는 환불해도 되살아나지 않는다), 호출자가 이미 더해 둔
   * balance에서 그만큼 되돌린다. 불변식 {@code SUM(ACTIVE lot.amount_remaining) == balance}는 lot 쪽을
   * 올리지 않은 만큼 balance도 올리지 않음으로써 유지된다.
   *
   * <p>락 순서 규약(balance -> lot)에 따라 {@code lockedBalance}는 이 메서드 호출 전에 이미 잠겨 있어야 한다.
   *
   * @param original 원 USE 거래
   * @param cancelTx 취소(CANCEL_USE) 거래
   * @param lockedBalance 이미 PESSIMISTIC_WRITE로 잠긴 balance 행 (null이면 보정 생략)
   * @return 회계 처리된 총 금액 (실제 복원액 + 만료로 스킵된 금액) — 호출자의 {@code == 결제금액} 검증과 짝을 이룬다
   */
  public long restoreLotsByOriginalTx(
      Transaction original, Transaction cancelTx, WalletStoreBalance lockedBalance) {
    List<WalletLotMove> usedMoves =
        lotMoveRepository.findAllByTransactionIdWithLotLock(original.getTransactionId());
    LocalDateTime now = LocalDateTime.now();
    long sumRestore = 0L;
    long skippedExpired = 0L;

    for (WalletLotMove m : usedMoves) {
      long delta = m.getDelta(); // USE는 음수
      if (delta >= 0) continue; // 방어
      long restore = -delta; // 복원량(+)

      WalletStoreLot lot = m.getLot();

      // H-8: 만료 정산 완료 또는 만료 시각 경과 Lot에는 복원하지 않는다.
      if (isExpiredForRestore(lot, now)) {
        skippedExpired += restore;
        log.warn(
            "[LEDGER_MISMATCH] cause={} originalTxId={} cancelTxId={} lotId={} skipped={} expiredAt={} expiredSettledAt={}",
            LedgerMetrics.CAUSE_RESTORE_TO_EXPIRED_LOT,
            original.getTransactionId(),
            cancelTx != null ? cancelTx.getTransactionId() : null,
            lot.getLotId(),
            restore,
            lot.getExpiredAt(),
            lot.getExpiredSettledAt());
        ledgerMetrics.mismatch(LedgerMetrics.CAUSE_RESTORE_TO_EXPIRED_LOT);
        continue;
      }

      // 상한 보호: (remaining + restore) <= total — C-4 계약: 초과 시 예외
      long newRemaining = lot.getAmountRemaining() + restore;
      if (newRemaining > lot.getAmountTotal()) {
        throw new CustomException(ErrorCode.FUNDS_INVARIANT_VIOLATION);
      }
      lot.setAmountRemaining(newRemaining);

      // 복원 move(+)
      WalletLotMove restoreMove = WalletLotMove.of(cancelTx, lot, restore);
      lotMoveRepository.save(restoreMove);

      sumRestore += restore;
    }

    // 만료로 복원하지 못한 몫만큼 balance를 되돌린다 (호출자가 전액을 이미 더해 둔 상태).
    if (skippedExpired > 0 && lockedBalance != null) {
      long current = lockedBalance.getBalance() == null ? 0L : lockedBalance.getBalance();
      if (current < skippedExpired) {
        // 방어적 클램프 — 여기까지 오면 이미 원장 불일치 상태이므로 로그로 남기고 0으로 내린다.
        log.warn(
            "[LEDGER_MISMATCH] cause={} clamp balance={} skippedExpired={}",
            LedgerMetrics.CAUSE_RESTORE_TO_EXPIRED_LOT,
            current,
            skippedExpired);
        lockedBalance.setBalance(0L);
      } else {
        lockedBalance.subtractBalance(skippedExpired);
      }
    }

    // 회계 총액 = 실제 복원 + 만료 스킵. 호출자의 "합계 == 결제금액" 검증이
    // 정상 환불(만료분 포함)을 실패로 처리하지 않도록 스킵분도 포함해 반환한다.
    return sumRestore + skippedExpired;
  }

  /** 복원 대상에서 제외해야 하는 Lot인지 판정 — 만료 정산 완료 or 만료 시각 경과. */
  private boolean isExpiredForRestore(WalletStoreLot lot, LocalDateTime now) {
    if (lot.getExpiredSettledAt() != null) return true;
    LocalDateTime expiredAt = lot.getExpiredAt();
    return expiredAt != null && !expiredAt.isAfter(now);
  }

  /**
   * 만료 정산: 특정 (walletId, storeId)의 미정산 만료 Lot을 정산하고 balance를 차감한다.
   *
   * <p>balance 차감은 클램프 방식 — balance가 소멸액보다 작으면 balance를 0으로 내리고
   * [LEDGER_MISMATCH] 로그 + 메트릭을 기록한다.
   *
   * @param walletId 지갑 ID
   * @param storeId 매장 ID
   * @param now 현재 시각
   * @param lockedBalance 이미 PESSIMISTIC_WRITE로 잠긴 balance 행
   * @return 정산된 총 소멸액
   */
  public long settleExpiredLots(
      Long walletId, Long storeId, LocalDateTime now, WalletStoreBalance lockedBalance) {

    List<WalletStoreLot> expiredLots =
        lotRepository.lockUnsettledExpiredLots(walletId, storeId, now);

    long totalExpiredAmount = 0L;
    for (WalletStoreLot lot : expiredLots) {
      totalExpiredAmount += lot.settleExpired(now);
    }

    if (totalExpiredAmount == 0L) {
      return 0L;
    }

    // balance 차감 (클램프)
    long currentBalance = lockedBalance.getBalance();
    if (currentBalance < totalExpiredAmount) {
      log.warn(
          "[LEDGER_MISMATCH] cause=expiry_clamp walletId={} storeId={} balance={} expiredAmount={}",
          walletId,
          storeId,
          currentBalance,
          totalExpiredAmount);
      ledgerMetrics.mismatch(LedgerMetrics.CAUSE_EXPIRY_CLAMP);
      lockedBalance.setBalance(0L);
    } else {
      lockedBalance.subtractBalance(totalExpiredAmount);
    }

    return totalExpiredAmount;
  }

  /**
   * 대사용: ACTIVE Lot의 amountRemaining 합계를 조회한다.
   *
   * @param walletId 지갑 ID
   * @param storeId 매장 ID
   * @return 합계
   */
  public long sumActiveLotRemaining(Long walletId, Long storeId) {
    return lotRepository.sumActiveLotRemaining(walletId, storeId);
  }
}
