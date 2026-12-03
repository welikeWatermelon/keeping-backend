package com.ssafy.keeping.domain.payment.transactions.model;

import com.ssafy.keeping.domain.charge.constant.RefundStatus;
import com.ssafy.keeping.domain.payment.transactions.constant.TransactionType;
import com.ssafy.keeping.domain.store.model.Store;
import com.ssafy.keeping.domain.user.customer.model.Customer;
import com.ssafy.keeping.domain.wallet.model.Wallet;
import jakarta.persistence.*;
import java.time.LocalDateTime;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

@Entity
@Table(name = "transactions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder(toBuilder = true)
public class Transaction {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "transaction_id")
  private Long transactionId;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "wallet_id", nullable = false)
  private Wallet wallet;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "related_wallet_id")
  private Wallet relatedWallet;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "customer_id", nullable = false)
  private Customer customer;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "store_id", nullable = false)
  private Store store;

  @Enumerated(EnumType.STRING)
  @Column(name = "transaction_type", nullable = false)
  private TransactionType transactionType;

  @Column(name = "amount", nullable = false)
  private Long amount;

  @Column(name = "transaction_unique_no", length = 200)
  private String transactionUniqueNo;

  @CreationTimestamp
  @Column(name = "created_at", nullable = false)
  private LocalDateTime createdAt;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "ref_tx_id", foreignKey = @ForeignKey(name = "fk_tx_ref_tx"))
  private Transaction refTransaction; // null: 일반거래, not null: CANCEL_*가 참조하는 부모

  @Enumerated(EnumType.STRING)
  @Column(name = "refund_status")
  @lombok.Setter
  private RefundStatus refundStatus;

  /**
   * REFUND_PENDING forward recovery 재시도 횟수.
   *
   * <p>RefundRecoveryService 가 건을 선점할 때 조건부 UPDATE(CAS)로 증가시킨다 — 다중 인스턴스에서 같은 건을 동시에 집는 것을 막는 선점
   * 토큰이자 무한 재시도를 막는 한도 카운터다.
   */
  @Column(name = "refund_retry_count", nullable = false)
  @lombok.Setter
  @Builder.Default
  private int refundRetryCount = 0;
}
