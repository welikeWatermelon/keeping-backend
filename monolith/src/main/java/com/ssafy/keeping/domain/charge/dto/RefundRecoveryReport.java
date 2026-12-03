package com.ssafy.keeping.domain.charge.dto;

/**
 * REFUND_PENDING forward recovery 1회 실행 결과.
 *
 * @param scanned 이번 회차에 조회된 REFUND_PENDING 후보 수
 * @param claimed 조건부 UPDATE(CAS)로 실제 선점해 PG 재호출까지 간 건수
 * @param skipped 다른 인스턴스가 먼저 집었거나 그 사이 확정돼 건너뛴 건수
 * @param refundDone 이번 회차에 REFUND_DONE 으로 확정된 건수
 * @param permanentFailed 이번 회차에 REFUND_PERMANENT_FAILED 로 확정된 건수
 * @param retryExhausted 재시도 한도를 넘겨 REFUND_FAILED(종단)로 전이된 건수
 * @param stillPending 이번 회차에도 확정되지 못하고 REFUND_PENDING 으로 남은 건수
 */
public record RefundRecoveryReport(
    int scanned,
    int claimed,
    int skipped,
    int refundDone,
    int permanentFailed,
    int retryExhausted,
    int stillPending) {}
