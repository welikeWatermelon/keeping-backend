package com.ssafy.keeping.qr.acl.cache;

import com.ssafy.keeping.qr.acl.dto.StoreResponse;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Repository;

/**
 * Store 캐시 저장소. Push 기반 캐싱: 지갑 서버(모놀리스)가 커밋 후 웹훅으로 갱신한다.
 *
 * <p>버전은 지갑 서버 엔티티의 @Version(DB 반영 순서)이다. 저장된 버전보다 클 때만 저장하고, 비교와 저장은 Lua 스크립트로 한 번에
 * 한다. 삭제 후에는 버전 키(tombstone)를 남겨 늦게 온 옛 수정이 되살아나지 못하게 한다.
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class StoreCacheRepository {

  // v2: 버전 기준을 updatedAt(epoch ms)에서 @Version 으로 바꾸면서 키 이름을 바꿨다.
  //     옛 키에는 ms 값(약 1.7조)이 남아 있어서, 그대로 두면 새 버전(0, 1, 2…)이 전부 옛 것으로 판정돼 버려진다.
  private static final String PREFIX = "qr:v2:stores:";
  private static final String VERSION_PREFIX = "qr:v2:stores:ver:";
  private static final Duration TTL = Duration.ofHours(24);
  private static final Duration TOMBSTONE_TTL = Duration.ofHours(24);

  private final RedisTemplate<String, Object> redisTemplate;

  /** Store 캐시 저장 (워밍·캐시 미스 보충·새로고침). 응답에 담긴 버전으로 비교한다. */
  public boolean save(Long storeId, StoreResponse store) {
    return saveIfNewer(storeId, store, store.getVersion());
  }

  /** version 이 저장된 version 보다 클 때만 저장. 저장했으면 true. */
  public boolean saveIfNewer(Long storeId, StoreResponse store, long version) {
    boolean saved =
        VersionedCacheScripts.run(
            redisTemplate,
            VersionedCacheScripts.SAVE_IF_NEWER,
            List.of(PREFIX + storeId, VERSION_PREFIX + storeId),
            version,
            VersionedCacheScripts.serializeValue(redisTemplate, store),
            TTL.toSeconds());

    if (saved) {
      log.debug("Store 캐시 저장: storeId={}, version={}", storeId, version);
    } else {
      log.debug("Store 캐시 업데이트 무시 (stale): storeId={}, incoming={}", storeId, version);
    }
    return saved;
  }

  /** version 이 저장된 version 보다 클 때만 삭제하고 tombstone(버전 키)을 남긴다. 삭제했으면 true. */
  public boolean evictIfNewer(Long storeId, long version) {
    boolean evicted =
        VersionedCacheScripts.run(
            redisTemplate,
            VersionedCacheScripts.EVICT_IF_NEWER,
            List.of(PREFIX + storeId, VERSION_PREFIX + storeId),
            version,
            TOMBSTONE_TTL.toSeconds());

    if (evicted) {
      log.debug("Store 캐시 삭제 + tombstone: storeId={}, version={}", storeId, version);
    } else {
      log.debug("Store 캐시 삭제 무시 (stale): storeId={}, incoming={}", storeId, version);
    }
    return evicted;
  }

  /** Store 캐시 조회 */
  public Optional<StoreResponse> findById(Long storeId) {
    String key = PREFIX + storeId;
    Object cached = redisTemplate.opsForValue().get(key);
    if (cached instanceof StoreResponse store) {
      log.debug("Store 캐시 HIT: storeId={}", storeId);
      return Optional.of(store);
    }
    log.debug("Store 캐시 MISS: storeId={}", storeId);
    return Optional.empty();
  }

  /** Store 캐시 삭제 (version 무관 — 관리용) */
  public void evict(Long storeId) {
    redisTemplate.delete(List.of(PREFIX + storeId, VERSION_PREFIX + storeId));
    log.debug("Store 캐시 삭제: storeId={}", storeId);
  }

  /** 전체 Store 캐시 저장 (Cache Warming용) */
  public void saveAll(List<StoreResponse> stores) {
    stores.forEach(store -> save(store.getStoreId(), store));
    log.info("Store 캐시 일괄 저장 완료: count={}", stores.size());
  }
}
