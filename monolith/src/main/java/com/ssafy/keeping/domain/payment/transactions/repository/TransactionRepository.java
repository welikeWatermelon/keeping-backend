package com.ssafy.keeping.domain.payment.transactions.repository;

import com.ssafy.keeping.domain.charge.constant.RefundStatus;
import com.ssafy.keeping.domain.payment.transactions.constant.TransactionType;
import com.ssafy.keeping.domain.payment.transactions.model.Transaction;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface TransactionRepository extends JpaRepository<Transaction, Long> {

  /** transactionUniqueNo로 거래 조회 */
  Optional<Transaction> findByTransactionUniqueNo(String transactionUniqueNo);

  // ===== 개인지갑 관련 메서드들 (SettlementTask JOIN으로 취소되지 않은 거래만) =====

  /** 개인지갑 - 특정 가게의 유효한 거래내역 조회 (페이징) */
  @Query(
      """
        SELECT t FROM Transaction t
        LEFT JOIN SettlementTask st ON st.transaction = t
        WHERE t.wallet.customer.customerId = :customerId
        AND t.wallet.walletType = 'INDIVIDUAL'
        AND t.store.storeId = :storeId
        AND (st.status IS NULL OR st.status != 'CANCELED')
        ORDER BY t.createdAt DESC
        """)
  Page<Transaction> findValidTransactionsByCustomerAndStore(
      @Param("customerId") Long customerId, @Param("storeId") Long storeId, Pageable pageable);

  // ===== 모임지갑 관련 메서드들 (SettlementTask JOIN으로 취소되지 않은 거래만) =====

  /** 모임지갑 - 특정 가게의 유효한 거래내역 조회 (페이징) */
  @Query(
      """
        SELECT t FROM Transaction t
        LEFT JOIN SettlementTask st ON st.transaction = t
        WHERE t.wallet.group.groupId = :groupId
        AND t.wallet.walletType = 'GROUP'
        AND t.store.storeId = :storeId
        AND (st.status IS NULL OR st.status != 'CANCELED')
        ORDER BY t.createdAt DESC
        """)
  Page<Transaction> findValidTransactionsByGroupAndStore(
      @Param("groupId") Long groupId, @Param("storeId") Long storeId, Pageable pageable);

  // ============== 통계용 쿼리 메서드들 ==============

  /** 가게별 전체 누적 실제 결제금액 (SettlementTask 기준) */
  @Query(
      "SELECT COALESCE(SUM(st.actualPaymentAmount), 0) "
          + "FROM SettlementTask st "
          + "JOIN st.transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE'")
  Long getTotalPaymentAmountByStore(@Param("storeId") Long storeId);

  /** 가게별 전체 누적 총 충전 포인트 금액 (보너스 포함) */
  @Query(
      "SELECT COALESCE(SUM(t.amount), 0) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE'")
  Long getTotalChargePointsByStore(@Param("storeId") Long storeId);

  /** 가게별 전체 누적 포인트 사용량 */
  @Query(
      "SELECT COALESCE(SUM(t.amount), 0) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'USE'")
  Long getTotalPointsUsedByStore(@Param("storeId") Long storeId);

  /** 가게별 전체 거래 건수 */
  @Query("SELECT COUNT(t) " + "FROM Transaction t " + "WHERE t.store.storeId = :storeId")
  Long getTotalTransactionCountByStore(@Param("storeId") Long storeId);

  /** 가게별 전체 충전 건수 */
  @Query(
      "SELECT COUNT(t) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE'")
  Long getTotalChargeCountByStore(@Param("storeId") Long storeId);

  /** 가게별 전체 사용 건수 */
  @Query(
      "SELECT COUNT(t) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'USE'")
  Long getTotalUseCountByStore(@Param("storeId") Long storeId);

  /** 가게별 특정 날짜 실제 결제금액 */
  @Query(
      "SELECT COALESCE(SUM(st.actualPaymentAmount), 0) "
          + "FROM SettlementTask st "
          + "JOIN st.transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE' "
          + "AND DATE(t.createdAt) = :date")
  Long getDailyPaymentAmountByStore(@Param("storeId") Long storeId, @Param("date") LocalDate date);

  /** 가게별 특정 날짜 총 충전 포인트 금액 (보너스 포함) */
  @Query(
      "SELECT COALESCE(SUM(t.amount), 0) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE' "
          + "AND DATE(t.createdAt) = :date")
  Long getDailyTotalChargePointsByStore(
      @Param("storeId") Long storeId, @Param("date") LocalDate date);

  /** 가게별 특정 날짜 포인트 사용량 */
  @Query(
      "SELECT COALESCE(SUM(t.amount), 0) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'USE' "
          + "AND DATE(t.createdAt) = :date")
  Long getDailyPointsUsedByStore(@Param("storeId") Long storeId, @Param("date") LocalDate date);

  /** 가게별 특정 날짜 충전 건수 */
  @Query(
      "SELECT COUNT(t) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE' "
          + "AND DATE(t.createdAt) = :date")
  Long getDailyChargeCountByStore(@Param("storeId") Long storeId, @Param("date") LocalDate date);

  /** 가게별 특정 날짜 사용 건수 */
  @Query(
      "SELECT COUNT(t) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'USE' "
          + "AND DATE(t.createdAt) = :date")
  Long getDailyUseCountByStore(@Param("storeId") Long storeId, @Param("date") LocalDate date);

  /** 가게별 특정 날짜 전체 거래 건수 (충전, 취소, 사용, 회수 포함) */
  @Query(
      "SELECT COUNT(t) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND DATE(t.createdAt) = :date")
  Long getDailyTransactionCountByStore(
      @Param("storeId") Long storeId, @Param("date") LocalDate date);

  /** 가게별 기간별 실제 결제금액 */
  @Query(
      "SELECT COALESCE(SUM(st.actualPaymentAmount), 0) "
          + "FROM SettlementTask st "
          + "JOIN st.transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE' "
          + "AND DATE(t.createdAt) BETWEEN :startDate AND :endDate")
  Long getPeriodPaymentAmountByStore(
      @Param("storeId") Long storeId,
      @Param("startDate") LocalDate startDate,
      @Param("endDate") LocalDate endDate);

  /** 가게별 기간별 총 충전 포인트 금액 (보너스 포함) */
  @Query(
      "SELECT COALESCE(SUM(t.amount), 0) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE' "
          + "AND DATE(t.createdAt) BETWEEN :startDate AND :endDate")
  Long getPeriodTotalChargePointsByStore(
      @Param("storeId") Long storeId,
      @Param("startDate") LocalDate startDate,
      @Param("endDate") LocalDate endDate);

  /** 가게별 기간별 포인트 사용량 */
  @Query(
      "SELECT COALESCE(SUM(t.amount), 0) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'USE' "
          + "AND DATE(t.createdAt) BETWEEN :startDate AND :endDate")
  Long getPeriodPointsUsedByStore(
      @Param("storeId") Long storeId,
      @Param("startDate") LocalDate startDate,
      @Param("endDate") LocalDate endDate);

  /** 가게별 기간별 충전 건수 */
  @Query(
      "SELECT COUNT(t) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE' "
          + "AND DATE(t.createdAt) BETWEEN :startDate AND :endDate")
  Long getPeriodChargeCountByStore(
      @Param("storeId") Long storeId,
      @Param("startDate") LocalDate startDate,
      @Param("endDate") LocalDate endDate);

  /** 가게별 기간별 사용 건수 */
  @Query(
      "SELECT COUNT(t) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'USE' "
          + "AND DATE(t.createdAt) BETWEEN :startDate AND :endDate")
  Long getPeriodUseCountByStore(
      @Param("storeId") Long storeId,
      @Param("startDate") LocalDate startDate,
      @Param("endDate") LocalDate endDate);

  /** 가게별 기간별 전체 거래 건수 (충전, 취소, 사용, 회수 포함) */
  @Query(
      "SELECT COUNT(t) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND DATE(t.createdAt) BETWEEN :startDate AND :endDate")
  Long getPeriodTransactionCountByStore(
      @Param("storeId") Long storeId,
      @Param("startDate") LocalDate startDate,
      @Param("endDate") LocalDate endDate);

  // ============== 월별 통계용 쿼리 메서드들 ==============

  /** 가게별 특정 연월 실제 결제금액 */
  @Query(
      "SELECT COALESCE(SUM(st.actualPaymentAmount), 0) "
          + "FROM SettlementTask st "
          + "JOIN st.transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE' "
          + "AND YEAR(t.createdAt) = :year "
          + "AND MONTH(t.createdAt) = :month")
  Long getMonthlyPaymentAmountByStore(
      @Param("storeId") Long storeId, @Param("year") int year, @Param("month") int month);

  /** 가게별 특정 연월 총 충전 포인트 금액 (보너스 포함) */
  @Query(
      "SELECT COALESCE(SUM(t.amount), 0) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE' "
          + "AND YEAR(t.createdAt) = :year "
          + "AND MONTH(t.createdAt) = :month")
  Long getMonthlyTotalChargePointsByStore(
      @Param("storeId") Long storeId, @Param("year") int year, @Param("month") int month);

  /** 가게별 특정 연월 포인트 사용량 */
  @Query(
      "SELECT COALESCE(SUM(t.amount), 0) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'USE' "
          + "AND YEAR(t.createdAt) = :year "
          + "AND MONTH(t.createdAt) = :month")
  Long getMonthlyPointsUsedByStore(
      @Param("storeId") Long storeId, @Param("year") int year, @Param("month") int month);

  /** 가게별 특정 연월 충전 건수 */
  @Query(
      "SELECT COUNT(t) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'CHARGE' "
          + "AND YEAR(t.createdAt) = :year "
          + "AND MONTH(t.createdAt) = :month")
  Long getMonthlyChargeCountByStore(
      @Param("storeId") Long storeId, @Param("year") int year, @Param("month") int month);

  /** 가게별 특정 연월 사용 건수 */
  @Query(
      "SELECT COUNT(t) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND t.transactionType = 'USE' "
          + "AND YEAR(t.createdAt) = :year "
          + "AND MONTH(t.createdAt) = :month")
  Long getMonthlyUseCountByStore(
      @Param("storeId") Long storeId, @Param("year") int year, @Param("month") int month);

  /** 가게별 특정 연월 전체 거래 건수 (충전, 취소, 사용, 회수 포함) */
  @Query(
      "SELECT COUNT(t) "
          + "FROM Transaction t "
          + "WHERE t.store.storeId = :storeId "
          + "AND YEAR(t.createdAt) = :year "
          + "AND MONTH(t.createdAt) = :month")
  Long getMonthlyTransactionCountByStore(
      @Param("storeId") Long storeId, @Param("year") int year, @Param("month") int month);

  /**
   * PK로 조회 + 쓰기 락 (SELECT ... FOR UPDATE) - 동시성 하에서 동일 TX를 중복 취소/변경하지 않도록 보호!!! - 락 타임아웃은 상황에 맞게
   * 조절(아래 5초 예시)
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000")})
  @Query("select t from Transaction t where t.transactionId = :id")
  Optional<Transaction> findByIdWithLock(@Param("id") Long id);

  /** 이 원거래(refTxId)를 참조하는 특정 타입의 트랜잭션 존재 여부(빠른 존재 체크) */
  @Query(
      """
        select (count(t) > 0)
        from Transaction t
        where t.refTransaction.transactionId = :refTxId
          and t.transactionType = :type
    """)
  boolean existsByRefTxIdAndType(
      @Param("refTxId") Long refTxId, @Param("type") TransactionType type);

  // ============== REFUND_PENDING forward recovery 용 ==============

  /**
   * forward recovery 대상(취소 Saga Phase B 미확정 건) 조회.
   *
   * <p>refundStatus 가 REFUND_PENDING 인 건만 집는다 — 이미 REFUND_DONE / REFUND_PERMANENT_FAILED /
   * REFUND_FAILED 로 확정된 건은 애초에 결과에 들어오지 않는다. retryCount 상한과 조회 기간(since)으로 대상 폭발을 막는다.
   * transactionUniqueNo(= 토스 paymentKey) 가 없으면 재호출할 방법이 없으므로 제외한다.
   */
  @Query(
      """
        select t
        from Transaction t
        where t.transactionType = :type
          and t.refundStatus = :status
          and t.refundRetryCount < :maxRetry
          and t.transactionUniqueNo is not null
          and t.createdAt >= :since
        order by t.createdAt asc
    """)
  List<Transaction> findRefundRecoveryTargets(
      @Param("type") TransactionType type,
      @Param("status") RefundStatus status,
      @Param("maxRetry") int maxRetry,
      @Param("since") LocalDateTime since,
      Pageable pageable);

  /**
   * 재시도 건 선점(CAS) — refundRetryCount 를 조건부로 1 증가시킨다.
   *
   * <p>ShedLock 에 더해 두는 2차 방어선이다. (status, retryCount) 를 함께 검사하므로 두 인스턴스가 동시에 같은 건을 집어도 UPDATE 에
   * 성공하는 쪽은 하나뿐이고, 실패한 쪽(0 반환)은 PG 호출 없이 건너뛴다. 그 사이 다른 경로가 건을 확정(REFUND_DONE 등)했다면 status 조건에서
   * 걸러진다.
   *
   * @return 1 = 선점 성공, 0 = 이미 다른 인스턴스가 집었거나 상태가 변경됨
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      """
        update Transaction t
        set t.refundRetryCount = t.refundRetryCount + 1
        where t.transactionId = :id
          and t.refundStatus = :expectedStatus
          and t.refundRetryCount = :expectedRetryCount
    """)
  int claimRefundRetry(
      @Param("id") Long id,
      @Param("expectedStatus") RefundStatus expectedStatus,
      @Param("expectedRetryCount") int expectedRetryCount);

  /**
   * 아직 REFUND_PENDING 인 건에 한해 종단 상태로 전이한다.
   *
   * <p>이미 확정된 건을 되돌리지 않도록 status 를 조건에 둔다.
   *
   * @return 1 = 전이 성공, 0 = 이미 다른 경로가 확정함
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      """
        update Transaction t
        set t.refundStatus = :newStatus
        where t.transactionId = :id
          and t.refundStatus = :expectedStatus
    """)
  int updateRefundStatusIfMatches(
      @Param("id") Long id,
      @Param("expectedStatus") RefundStatus expectedStatus,
      @Param("newStatus") RefundStatus newStatus);

  /** 이 원거래(refTxId)를 참조하는 특정 타입의 트랜잭션 단건 조회(우호적 재생용) */
  @Query(
      """
        select t
        from Transaction t
        where t.refTransaction.transactionId = :refTxId
          and t.transactionType = :type
    """)
  Optional<Transaction> findCancelByRef(
      @Param("refTxId") Long refTxId, @Param("type") TransactionType type);
}
