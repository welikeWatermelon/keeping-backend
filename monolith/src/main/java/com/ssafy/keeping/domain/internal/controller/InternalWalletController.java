package com.ssafy.keeping.domain.internal.controller;

import com.ssafy.keeping.domain.idempotency.model.IdempotentResult;
import com.ssafy.keeping.domain.internal.dto.FundsCaptureRequest;
import com.ssafy.keeping.domain.internal.dto.FundsResponse;
import com.ssafy.keeping.domain.internal.dto.RefundRequest;
import com.ssafy.keeping.domain.internal.dto.RefundResponse;
import com.ssafy.keeping.domain.internal.dto.WalletBalanceResponse;
import com.ssafy.keeping.domain.internal.service.InternalAuthValidator;
import com.ssafy.keeping.domain.internal.service.InternalWalletService;
import com.ssafy.keeping.global.constants.HttpHeaderConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Internal API - 마이크로서비스 간 통신용 X-Internal-Auth 헤더로 보호 */
@Slf4j
@RestController
@RequestMapping("/internal/wallets")
@RequiredArgsConstructor
public class InternalWalletController {

  private final InternalWalletService internalWalletService;
  private final InternalAuthValidator internalAuthValidator;

  /** 지갑의 매장별 잔액 조회 */
  @GetMapping("/{walletId}/stores/{storeId}/balance")
  public ResponseEntity<WalletBalanceResponse> getBalance(
      @PathVariable Long walletId,
      @PathVariable Long storeId,
      @RequestHeader(value = HttpHeaderConstants.X_INTERNAL_AUTH, required = false)
          String authToken) {
    internalAuthValidator.validate(authToken);

    WalletBalanceResponse response = internalWalletService.getBalance(walletId, storeId);
    return ResponseEntity.ok(response);
  }

  /** 자금 캡처 (결제 시 잔액 차감 + 거래 내역 생성) Idempotency-Key 헤더를 통해 중복 결제 방지 */
  @PostMapping("/{walletId}/stores/{storeId}/capture")
  public ResponseEntity<?> capture(
      @PathVariable Long walletId,
      @PathVariable Long storeId,
      @RequestHeader(value = HttpHeaderConstants.X_INTERNAL_AUTH, required = false)
          String authToken,
      @RequestHeader(value = HttpHeaderConstants.IDEMPOTENCY_KEY) String idempotencyKey,
      @RequestBody FundsCaptureRequest request) {
    internalAuthValidator.validate(authToken);

    try {
      IdempotentResult<FundsResponse> result =
          internalWalletService.captureIdempotent(request, idempotencyKey);

      ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.getHttpStatus());
      if (result.getRetryAfterSeconds() != null) {
        builder.header(HttpHeaders.RETRY_AFTER, result.getRetryAfterSeconds().toString());
      }
      return builder.body(result.getBody());
    } catch (PessimisticLockingFailureException e) {
      log.warn("캡처 중 락 타임아웃: walletId={}, storeId={}", walletId, storeId);
      return ResponseEntity.ok(FundsResponse.paymentInProgress());
    }
  }

  /** 환불 처리 - 기존 결제에 대한 환불 Idempotency-Key 헤더를 통해 중복 환불 방지 */
  @PostMapping("/{walletId}/refund")
  public ResponseEntity<?> refund(
      @PathVariable Long walletId,
      @RequestHeader(value = HttpHeaderConstants.X_INTERNAL_AUTH, required = false)
          String authToken,
      @RequestHeader(value = HttpHeaderConstants.IDEMPOTENCY_KEY) String idempotencyKey,
      @RequestBody RefundRequest request) {
    internalAuthValidator.validate(authToken);

    try {
      IdempotentResult<RefundResponse> result =
          internalWalletService.processRefundIdempotent(walletId, request, idempotencyKey);

      ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.getHttpStatus());
      if (result.getRetryAfterSeconds() != null) {
        builder.header(HttpHeaders.RETRY_AFTER, result.getRetryAfterSeconds().toString());
      }
      return builder.body(result.getBody());
    } catch (PessimisticLockingFailureException e) {
      log.warn("환불 중 락 타임아웃: walletId={}", walletId);
      return ResponseEntity.ok(RefundResponse.failed("다른 결제가 진행 중입니다. 잠시 후 다시 시도해주세요."));
    }
  }
}
