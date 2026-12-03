package com.ssafy.keeping.domain.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ssafy.keeping.domain.idempotency.constant.IdemActorType;
import com.ssafy.keeping.domain.idempotency.constant.IdemStatus;
import com.ssafy.keeping.domain.idempotency.model.IdempotencyKey;
import com.ssafy.keeping.domain.idempotency.repository.IdempotencyKeyRepository;
import com.ssafy.keeping.domain.idempotency.service.IdempotencyService;
import com.ssafy.keeping.domain.internal.dto.FundsResponse;
import com.ssafy.keeping.domain.internal.dto.PaymentCheckResponse;
import com.ssafy.keeping.domain.internal.dto.PreemptRequest;
import com.ssafy.keeping.domain.internal.dto.PreemptResponse;
import java.nio.ByteBuffer;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 결제 상태 확인 서비스 - 멱등성 키를 통해 결제 존재 여부 확인 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InternalPaymentService {

  private final IdempotencyKeyRepository idempotencyKeyRepository;

  @Qualifier("canonicalObjectMapper")
  private final ObjectMapper canonicalObjectMapper;

  /** 멱등성 키로 결제 존재 여부 확인 - 완료된 결제가 있으면 트랜잭션 정보 반환 - 없으면 exists=false 반환 */
  @Transactional(readOnly = true)
  public PaymentCheckResponse checkPayment(String idempotencyKeyStr) {
    UUID keyUuid;
    try {
      keyUuid = UUID.fromString(idempotencyKeyStr);
    } catch (IllegalArgumentException e) {
      log.warn("잘못된 멱등성 키 형식: {}", idempotencyKeyStr);
      return PaymentCheckResponse.builder().exists(false).build();
    }

    return idempotencyKeyRepository
        .findByKeyUuid(keyUuid)
        .filter(key -> key.getStatus() == IdemStatus.DONE)
        .map(this::buildResponseFromIdempotencyKey)
        .orElse(PaymentCheckResponse.builder().exists(false).build());
  }

  /**
   * 복구 선점: 캡처와 동일한 복합 유니크 키로 CANCELLED 톰스톤을 INSERT IGNORE.
   * - 삽입 성공 → 캡처 미도착, 선점 완료
   * - 삽입 실패 → 기존 행 조회하여 상태 반환
   */
  @Transactional
  public PreemptResponse preemptCapture(PreemptRequest request) {
    UUID keyUuid = UUID.fromString(request.getCaptureKeyUuid());
    String path =
        "/internal/wallets/"
            + request.getWalletId()
            + "/stores/"
            + request.getStoreId()
            + "/capture";
    byte[] emptyBodyHash = IdempotencyService.sha256("");

    byte[] keyUuidBytes = uuidToBytes(keyUuid);

    int affected =
        idempotencyKeyRepository.insertIgnorePreempt(
            keyUuidBytes, IdemActorType.SYSTEM.name(), request.getCustomerId(), path, emptyBodyHash);

    if (affected > 0) {
      log.info("복구 선점 성공: captureKey={}, customerId={}", request.getCaptureKeyUuid(), request.getCustomerId());
      return PreemptResponse.preempted();
    }

    // 기존 행 조회
    return idempotencyKeyRepository
        .findByActorTypeAndActorIdAndPathAndKeyUuid(
            IdemActorType.SYSTEM, request.getCustomerId(), path, keyUuid)
        .map(
            existing -> {
              Long txId = null;
              if (existing.getStatus() == IdemStatus.DONE) {
                txId = extractTransactionId(existing);
              }
              log.info(
                  "복구 선점 실패 (기존 행): captureKey={}, status={}",
                  request.getCaptureKeyUuid(),
                  existing.getStatus());
              return PreemptResponse.alreadyExists(existing.getStatus().name(), txId);
            })
        .orElseGet(
            () -> {
              log.warn("복구 선점: INSERT IGNORE 0 but row not found — 동시 삭제? captureKey={}", request.getCaptureKeyUuid());
              return PreemptResponse.alreadyExists("UNKNOWN", null);
            });
  }

  private Long extractTransactionId(IdempotencyKey key) {
    try {
      if (key.getResponseJson() == null) return null;
      FundsResponse snapshot =
          canonicalObjectMapper.treeToValue(key.getResponseJson(), FundsResponse.class);
      if (snapshot.isSufficient() && snapshot.isPolicyOk()) {
        return snapshot.getTransactionId();
      }
      return null;
    } catch (Exception e) {
      log.warn("선점 조회 중 스냅샷 파싱 실패: keyUuid={}", key.getKeyUuid(), e);
      return null;
    }
  }

  private static byte[] uuidToBytes(UUID uuid) {
    ByteBuffer bb = ByteBuffer.wrap(new byte[16]);
    bb.putLong(uuid.getMostSignificantBits());
    bb.putLong(uuid.getLeastSignificantBits());
    return bb.array();
  }

  private PaymentCheckResponse buildResponseFromIdempotencyKey(IdempotencyKey key) {
    try {
      if (key.getResponseJson() == null) {
        return PaymentCheckResponse.builder().exists(false).build();
      }

      FundsResponse snapshot =
          canonicalObjectMapper.treeToValue(key.getResponseJson(), FundsResponse.class);

      // 결제 성공인 경우만 exists=true
      if (snapshot.isSufficient() && snapshot.isPolicyOk() && snapshot.getTransactionId() != null) {
        return PaymentCheckResponse.builder()
            .exists(true)
            .transactionId(snapshot.getTransactionId())
            .build();
      }

      return PaymentCheckResponse.builder().exists(false).build();

    } catch (Exception e) {
      log.error("멱등성 키 응답 파싱 실패: keyUuid={}, error={}", key.getKeyUuid(), e.getMessage());
      return PaymentCheckResponse.builder().exists(false).build();
    }
  }
}
