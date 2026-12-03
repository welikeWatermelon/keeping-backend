package com.ssafy.keeping.domain.wallet.repository;

import com.ssafy.keeping.domain.wallet.model.WalletLotMove;
import io.lettuce.core.dynamic.annotation.Param;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;

public interface WalletLotMoveRepository extends JpaRepository<WalletLotMove, Long> {

  List<WalletLotMove> findByTransaction_TransactionId(Long transactionId);

  List<WalletLotMove> findByLot_LotId(Long lotId);

  // 락 순서 결정성: lot 을 항상 lot_id 오름차순으로 잠근다 (정렬이 없으면 잠금 순서가 비결정적).
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @QueryHints({
    @QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"),
    @QueryHint(name = "jakarta.persistence.lock.scope", value = "EXTENDED")
  })
  @Query(
      """
        select m
        from WalletLotMove m
        join fetch m.lot l
        where m.transaction.transactionId = :txId
        order by l.lotId asc
    """)
  List<WalletLotMove> findAllByTransactionIdWithLotLock(@Param("txId") Long txId);
}
