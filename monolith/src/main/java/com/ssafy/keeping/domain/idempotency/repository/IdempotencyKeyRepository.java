package com.ssafy.keeping.domain.idempotency.repository;

import com.ssafy.keeping.domain.idempotency.constant.IdemActorType;
import com.ssafy.keeping.domain.idempotency.model.IdempotencyKey;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKey, Long> {
  // 특정 사용자/주체가 특정 경로에 대해 특정 멱등키로 요청을 한 적 있는지 찾는 쿼리
  Optional<IdempotencyKey> findByActorTypeAndActorIdAndPathAndKeyUuid(
      IdemActorType actorType, Long actorId, String path, UUID keyUuid);

  // 멱등성 키 UUID로만 조회 (롤백 이벤트 처리용)
  Optional<IdempotencyKey> findByKeyUuid(UUID keyUuid);

  /**
   * 복구 선점용 INSERT IGNORE.
   * 캡처와 동일한 복합 유니크 키(actor_type, actor_id, path, key_uuid)로
   * CANCELLED 상태의 톰스톤 행을 삽입한다.
   * - 반환값 1: 삽입 성공 (선점 완료 — 캡처가 아직 도착하지 않음)
   * - 반환값 0: 이미 행이 존재 (캡처가 이미 시작됨 또는 완료됨)
   */
  @Modifying(clearAutomatically = true)
  @Query(
      value =
          "INSERT IGNORE INTO idempotency_keys "
              + "(key_uuid, actor_type, actor_id, method, path, body_hash, status, created_at) "
              + "VALUES (:keyUuid, :actorType, :actorId, 'POST', :path, :bodyHash, 'CANCELLED', NOW(3))",
      nativeQuery = true)
  int insertIgnorePreempt(
      @Param("keyUuid") byte[] keyUuid,
      @Param("actorType") String actorType,
      @Param("actorId") Long actorId,
      @Param("path") String path,
      @Param("bodyHash") byte[] bodyHash);

  /**
   * 멱등키 선점용 INSERT IGNORE (IN_PROGRESS).
   * SELECT→INSERT 순서의 경쟁 조건(D3)을 방지한다.
   * - 반환값 1: 삽입 성공 (새 슬롯 확보)
   * - 반환값 0: 이미 행이 존재 (다른 요청이 먼저 삽입)
   */
  @Modifying(clearAutomatically = true)
  @Query(
      value =
          "INSERT IGNORE INTO idempotency_keys "
              + "(key_uuid, actor_type, actor_id, method, path, body_hash, status, created_at) "
              + "VALUES (:keyUuid, :actorType, :actorId, :method, :path, :bodyHash, 'IN_PROGRESS', NOW(3))",
      nativeQuery = true)
  int insertIgnoreInProgress(
      @Param("keyUuid") byte[] keyUuid,
      @Param("actorType") String actorType,
      @Param("actorId") Long actorId,
      @Param("method") String method,
      @Param("path") String path,
      @Param("bodyHash") byte[] bodyHash);
}
