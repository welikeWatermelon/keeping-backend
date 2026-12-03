package com.ssafy.keeping.domain.charge.constant;

/** 충전(선결제) 취소 Saga 의 PG 환불 상태. */
public enum RefundStatus {
  /** 로컬 포인트 회수(Phase A)는 커밋됐으나 PG 환불(Phase B)이 아직 확정되지 않음 — forward recovery 대상. */
  REFUND_PENDING,
  /** PG 환불 확정(또는 ALREADY_CANCELED 확인) — 종단 상태. */
  REFUND_DONE,
  /** PG 가 취소 불가를 응답한 영구 실패 — 재시도 무의미, 수동 확인 필요. 종단 상태. */
  REFUND_PERMANENT_FAILED,
  /**
   * 일시 실패가 계속돼 forward recovery 재시도 한도를 소진한 종단 상태.
   *
   * <p>REFUND_PERMANENT_FAILED 와 달리 "PG 가 거부했다"가 아니라 "정해진 횟수 안에 확정하지 못했다"는 뜻이다. 스캔 대상에서 빠지므로 무한
   * 재시도가 발생하지 않으며, 운영자가 수동으로 확인해야 한다.
   */
  REFUND_FAILED
}
