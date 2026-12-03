package com.ssafy.keeping.domain.internal.controller;

import com.ssafy.keeping.domain.internal.dto.PaymentCheckResponse;
import com.ssafy.keeping.domain.internal.dto.PreemptRequest;
import com.ssafy.keeping.domain.internal.dto.PreemptResponse;
import com.ssafy.keeping.domain.internal.service.InternalAuthValidator;
import com.ssafy.keeping.domain.internal.service.InternalPaymentService;
import com.ssafy.keeping.global.constants.HttpHeaderConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Internal API - 결제 상태 확인용 QR Service의 복구 로직에서 사용 */
@Slf4j
@RestController
@RequestMapping("/internal/payments")
@RequiredArgsConstructor
public class InternalPaymentController {

  private final InternalPaymentService internalPaymentService;
  private final InternalAuthValidator internalAuthValidator;

  /** 결제 상태 확인 - 멱등성 키로 기존 결제 존재 여부 확인 */
  @GetMapping("/check")
  public ResponseEntity<PaymentCheckResponse> checkPayment(
      @RequestParam String idempotencyKey,
      @RequestHeader(value = HttpHeaderConstants.X_INTERNAL_AUTH, required = false)
          String authToken) {
    internalAuthValidator.validate(authToken);

    PaymentCheckResponse response = internalPaymentService.checkPayment(idempotencyKey);
    return ResponseEntity.ok(response);
  }

  /**
   * 복구 선점 — 캡처와 동일한 멱등키로 CANCELLED 톰스톤을 INSERT IGNORE.
   * 선점 성공 시 이후 도착하는 캡처 요청을 차단한다.
   */
  @PostMapping("/preempt")
  public ResponseEntity<PreemptResponse> preemptCapture(
      @RequestBody PreemptRequest request,
      @RequestHeader(value = HttpHeaderConstants.X_INTERNAL_AUTH, required = false)
          String authToken) {
    internalAuthValidator.validate(authToken);

    PreemptResponse response = internalPaymentService.preemptCapture(request);
    return ResponseEntity.ok(response);
  }
}
