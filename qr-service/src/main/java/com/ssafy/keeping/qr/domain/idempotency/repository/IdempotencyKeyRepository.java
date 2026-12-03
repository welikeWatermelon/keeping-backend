package com.ssafy.keeping.qr.domain.idempotency.repository;

import com.ssafy.keeping.qr.domain.idempotency.constant.IdemActorType;
import com.ssafy.keeping.qr.domain.idempotency.constant.IdemStatus;
import com.ssafy.keeping.qr.domain.idempotency.model.IdempotencyKey;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKey, Long> {

  Optional<IdempotencyKey> findByActorTypeAndActorIdAndPathAndKeyUuid(
      IdemActorType actorType, Long actorId, String path, UUID keyUuid);

  List<IdempotencyKey> findByStatusAndCreatedAtBefore(IdemStatus status, LocalDateTime threshold);

  /**
   * 멱등키 선점용 INSERT IGNORE (IN_PROGRESS).
   * SELECT→INSERT 순서의 경쟁 조건(D3)을 방지한다.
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
