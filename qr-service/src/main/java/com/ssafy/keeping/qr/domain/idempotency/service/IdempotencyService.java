package com.ssafy.keeping.qr.domain.idempotency.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ssafy.keeping.qr.domain.idempotency.constant.IdemActorType;
import com.ssafy.keeping.qr.domain.idempotency.constant.IdemStatus;
import com.ssafy.keeping.qr.domain.idempotency.dto.IdemBegin;
import com.ssafy.keeping.qr.domain.idempotency.model.IdempotencyKey;
import com.ssafy.keeping.qr.domain.idempotency.repository.IdempotencyKeyRepository;
import jakarta.transaction.Transactional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class IdempotencyService {

  private final IdempotencyKeyRepository idempotencyKeyRepository;
  private final Clock clock;

  @Qualifier("canonicalObjectMapper")
  private final ObjectMapper canonicalObjectMapper;

  /**
   * 멱등키 '선점 또는 로드' — INSERT IGNORE 패턴.
   * INSERT IGNORE로 삽입을 시도하고, 중복 시(affected=0) SELECT로 기존 행을 로드한다.
   * DataIntegrityViolationException이 발생하지 않아 트랜잭션 오염 없음.
   */
  @Transactional
  public IdemBegin beginOrLoad(
      IdemActorType actorType,
      Long actorId,
      String method,
      String path,
      UUID keyUuid,
      byte[] bodyHash) {

    byte[] keyUuidBytes = uuidToBytes(keyUuid);
    int affected =
        idempotencyKeyRepository.insertIgnoreInProgress(
            keyUuidBytes, actorType.name(), actorId, method, path, bodyHash);

    IdempotencyKey row =
        idempotencyKeyRepository
            .findByActorTypeAndActorIdAndPathAndKeyUuid(actorType, actorId, path, keyUuid)
            .orElseThrow(
                () -> new RuntimeException("INSERT IGNORE 후 행 조회 실패: keyUuid=" + keyUuid));

    return new IdemBegin(row, affected > 0);
  }

  private static byte[] uuidToBytes(UUID uuid) {
    java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(new byte[16]);
    bb.putLong(uuid.getMostSignificantBits());
    bb.putLong(uuid.getLeastSignificantBits());
    return bb.array();
  }

  /** 요청 본문(bodyHash) 충돌 여부 확인 */
  public boolean isBodyConflict(IdempotencyKey row, byte[] bodyHash) {
    if (row == null) return false;
    return !java.util.Arrays.equals(row.getBodyHash(), bodyHash);
  }

  /** 처리 완료 기록(DONE) + 응답 스냅샷 저장 */
  @Transactional
  public void complete(
      IdempotencyKey row, int httpStatus, Object responseBody, UUID resourcePublicId) {
    row.setStatus(IdemStatus.DONE);
    row.setHttpStatus(httpStatus);
    row.setIntentPublicId(resourcePublicId);
    try {
      row.setResponseJson(canonicalObjectMapper.valueToTree(responseBody));
    } catch (Exception e) {
      log.warn("Response 직렬화 실패", e);
    }

    idempotencyKeyRepository.save(row);
  }

  @Transactional
  public void completeStrict(
      IdempotencyKey row, int httpStatus, Object responseBody, UUID resourcePublicId)
      throws JsonProcessingException {
    row.setStatus(IdemStatus.DONE);
    row.setHttpStatus(httpStatus);
    row.setIntentPublicId(resourcePublicId);
    row.setResponseJson(canonicalObjectMapper.valueToTree(responseBody));
    idempotencyKeyRepository.save(row);
  }

  @Transactional
  public void completeWithoutSnapshot(IdempotencyKey row, int httpStatus, UUID intentPublicId) {
    row.setStatus(IdemStatus.DONE);
    row.setHttpStatus(httpStatus);
    row.setResponseJson(null);
    row.setIntentPublicId(intentPublicId);
    idempotencyKeyRepository.save(row);
  }

  /** IN_PROGRESS 상태로 5분 초과된 레코드 정리 (5분마다 실행) 비정상 종료 등으로 DONE 전이 못한 고아 레코드 삭제 */
  @Scheduled(fixedRate = 300_000)
  @Transactional
  public void cleanupStalledInProgress() {
    LocalDateTime threshold = LocalDateTime.now(clock).minusMinutes(5);
    List<IdempotencyKey> stalled =
        idempotencyKeyRepository.findByStatusAndCreatedAtBefore(IdemStatus.IN_PROGRESS, threshold);

    if (!stalled.isEmpty()) {
      idempotencyKeyRepository.deleteAll(stalled);
      log.info("IN_PROGRESS 만료 레코드 {}건 정리", stalled.size());
    }
  }

  /** SHA-256 유틸 */
  public static byte[] sha256(String bodyCanonical) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      return md.digest(bodyCanonical.getBytes(StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }
}
