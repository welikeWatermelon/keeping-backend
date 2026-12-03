package com.ssafy.keeping.qr.acl.cache;

import com.ssafy.keeping.qr.acl.dto.MenuResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

/**
 * Menu 캐시 저장소. Push 기반 캐싱: 지갑 서버(모놀리스)가 커밋 후 웹훅으로 갱신한다.
 *
 * <p>버전은 지갑 서버 엔티티의 @Version(DB 반영 순서)이다. 저장된 버전보다 클 때만 저장하고, 비교와 저장은 Lua 스크립트로 한 번에
 * 한다. 삭제 후에는 버전 키(tombstone)를 남겨 늦게 온 옛 수정이 되살아나지 못하게 한다.
 *
 * <p>점주 결제 요청 화면이 이 캐시에서 메뉴 목록을 읽도록, 매장별 메뉴 ID 목록(Set)도 함께 둔다. 점주가 보는 가격과 결제 금액이 같은
 * 캐시에서 나오게 하려는 것이다.
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class MenuCacheRepository {

  // v2: 버전 기준을 updatedAt(epoch ms)에서 @Version 으로 바꾸면서 키 이름을 바꿨다.
  //     옛 키에는 ms 값(약 1.7조)이 남아 있어서, 그대로 두면 새 버전(0, 1, 2…)이 전부 옛 것으로 판정돼 버려진다.
  private static final String PREFIX = "qr:v2:menus:";
  private static final String VERSION_PREFIX = "qr:v2:menus:ver:";
  private static final String STORE_MENUS_PREFIX = "qr:v2:store-menus:";
  private static final Duration TTL = Duration.ofHours(24);
  private static final Duration TOMBSTONE_TTL = Duration.ofHours(24);

  /**
   * 매장 메뉴 목록을 통째로 바꾼다. KEYS[1]=Set, ARGV[1]=TTL(초), ARGV[2..]=메뉴 ID. 반환: 바꾸기 전 목록.
   *
   * <p>지우기와 다시 채우기 사이에 다른 요청이 빈 목록을 보지 않도록 한 번에 실행한다.
   */
  private static final RedisScript<List> REPLACE_STORE_MENUS =
      new DefaultRedisScript<>(
          """
          local old = redis.call('SMEMBERS', KEYS[1])
          redis.call('DEL', KEYS[1])
          if #ARGV > 1 then
            redis.call('SADD', KEYS[1], unpack(ARGV, 2))
            redis.call('EXPIRE', KEYS[1], ARGV[1])
          end
          return old
          """,
          List.class);

  private final RedisTemplate<String, Object> redisTemplate;
  private final StringRedisTemplate stringRedisTemplate;

  /** Menu 캐시 저장 (워밍·캐시 미스 보충·새로고침). 응답에 담긴 버전으로 비교한다. */
  public boolean save(Long menuId, MenuResponse menu) {
    return saveIfNewer(menuId, menu, menu.getVersion());
  }

  /** version 이 저장된 version 보다 클 때만 저장. 매장 메뉴 목록이 이미 있으면 거기에도 추가한다. 저장했으면 true. */
  public boolean saveIfNewer(Long menuId, MenuResponse menu, long version) {
    List<String> keys = new ArrayList<>(List.of(PREFIX + menuId, VERSION_PREFIX + menuId));
    if (menu.getStoreId() != null) {
      keys.add(STORE_MENUS_PREFIX + menu.getStoreId());
    }

    boolean saved =
        VersionedCacheScripts.run(
            redisTemplate,
            VersionedCacheScripts.SAVE_IF_NEWER,
            keys,
            version,
            VersionedCacheScripts.serializeValue(redisTemplate, menu),
            TTL.toSeconds(),
            menuId);

    if (saved) {
      log.debug("Menu 캐시 저장: menuId={}, version={}", menuId, version);
    } else {
      log.debug("Menu 캐시 업데이트 무시 (stale): menuId={}, incoming={}", menuId, version);
    }
    return saved;
  }

  /**
   * version 이 저장된 version 보다 클 때만 삭제하고 tombstone(버전 키)을 남긴다. storeId 가 있으면 매장 메뉴 목록에서도 뺀다.
   * 삭제했으면 true.
   */
  public boolean evictIfNewer(Long menuId, Long storeId, long version) {
    List<String> keys = new ArrayList<>(List.of(PREFIX + menuId, VERSION_PREFIX + menuId));
    if (storeId != null) {
      keys.add(STORE_MENUS_PREFIX + storeId);
    }

    boolean evicted =
        VersionedCacheScripts.run(
            redisTemplate,
            VersionedCacheScripts.EVICT_IF_NEWER,
            keys,
            version,
            TOMBSTONE_TTL.toSeconds(),
            menuId);

    if (evicted) {
      log.debug("Menu 캐시 삭제 + tombstone: menuId={}, version={}", menuId, version);
    } else {
      log.debug("Menu 캐시 삭제 무시 (stale): menuId={}, incoming={}", menuId, version);
    }
    return evicted;
  }

  /** Menu 캐시 조회 */
  public Optional<MenuResponse> findById(Long menuId) {
    String key = PREFIX + menuId;
    Object cached = redisTemplate.opsForValue().get(key);
    if (cached instanceof MenuResponse menu) {
      log.debug("Menu 캐시 HIT: menuId={}", menuId);
      return Optional.of(menu);
    }
    log.debug("Menu 캐시 MISS: menuId={}", menuId);
    return Optional.empty();
  }

  /** Menu 캐시 삭제 (version 무관 — 관리용) */
  public void evict(Long menuId) {
    redisTemplate.delete(List.of(PREFIX + menuId, VERSION_PREFIX + menuId));
    log.debug("Menu 캐시 삭제: menuId={}", menuId);
  }

  /**
   * 원본에서 사라진 메뉴의 데이터만 지운다. 버전 키는 남겨서, 그보다 옛 수정 웹훅이 늦게 와도 되살아나지 못하게 한다. (삭제 웹훅이
   * 유실돼 새로고침으로 정리하는 경우 — 정확한 삭제 버전을 모르므로 tombstone 을 새로 쓰지는 않는다.)
   */
  public void evictDataOnly(Long menuId) {
    redisTemplate.delete(PREFIX + menuId);
    log.debug("Menu 캐시 데이터 삭제 (원본에 없음): menuId={}", menuId);
  }

  /** 전체 Menu 캐시 저장 (Cache Warming용) */
  public void saveAll(List<MenuResponse> menus) {
    menus.forEach(menu -> save(menu.getMenuId(), menu));
    log.info("Menu 캐시 일괄 저장 완료: count={}", menus.size());
  }

  /** 매장 메뉴 ID 목록. 목록이 없으면 empty — 호출하는 쪽이 원본에서 다시 읽어 채운다. */
  public Optional<Set<Long>> findMenuIdsByStore(Long storeId) {
    Set<String> members = stringRedisTemplate.opsForSet().members(STORE_MENUS_PREFIX + storeId);
    if (members == null || members.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(members.stream().map(Long::valueOf).collect(Collectors.toSet()));
  }

  /** 매장 메뉴 목록을 원본 기준으로 통째로 바꾸고, 원본에 없어서 빠진 메뉴 ID 를 돌려준다. */
  @SuppressWarnings("unchecked")
  public Set<Long> replaceStoreMenus(Long storeId, Collection<Long> menuIds) {
    List<String> args = new ArrayList<>();
    args.add(String.valueOf(TTL.toSeconds()));
    menuIds.forEach(id -> args.add(String.valueOf(id)));

    List<Object> old =
        stringRedisTemplate.execute(
            REPLACE_STORE_MENUS, List.of(STORE_MENUS_PREFIX + storeId), args.toArray());

    Set<Long> removed = new HashSet<>();
    if (old != null) {
      for (Object id : old) {
        Long menuId = Long.valueOf(String.valueOf(id));
        if (!menuIds.contains(menuId)) {
          removed.add(menuId);
        }
      }
    }
    log.debug(
        "매장 메뉴 목록 교체: storeId={}, count={}, removed={}", storeId, menuIds.size(), removed);
    return removed;
  }
}
