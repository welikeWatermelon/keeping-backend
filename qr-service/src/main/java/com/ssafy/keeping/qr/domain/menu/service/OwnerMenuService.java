package com.ssafy.keeping.qr.domain.menu.service;

import com.ssafy.keeping.qr.acl.MenuClient;
import com.ssafy.keeping.qr.acl.StoreClient;
import com.ssafy.keeping.qr.acl.cache.MenuCacheRepository;
import com.ssafy.keeping.qr.acl.dto.MenuResponse;
import com.ssafy.keeping.qr.acl.dto.StoreResponse;
import com.ssafy.keeping.qr.common.exception.CustomException;
import com.ssafy.keeping.qr.common.exception.ErrorCode;
import com.ssafy.keeping.qr.config.CacheModeConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 점주 결제 요청 화면의 메뉴 목록.
 *
 * <p>결제 금액은 결제 서버가 Redis 캐시 가격으로 계산한다. 점주 화면도 같은 캐시에서 메뉴를 읽어야 점주가 보는 가격과 결제 금액이 같아지고,
 * 캐시가 옛 값이면 점주가 화면에서 알아채 새로고침할 수 있다.
 *
 * <p>캐시 갱신 웹훅이 유실된 경우(커밋 직후 지갑 서버가 죽거나 재전송까지 실패)의 보완책이다. Outbox 대신 점주 새로고침과 TTL 로 맞춘다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OwnerMenuService {

  private static final String REFRESH_COOLDOWN_PREFIX = "qr:v2:menu-refresh-cooldown:";
  private static final Duration REFRESH_COOLDOWN = Duration.ofSeconds(3);

  private static final Comparator<MenuResponse> DISPLAY_ORDER =
      Comparator.comparing(
              MenuResponse::getCategoryId, Comparator.nullsLast(Comparator.naturalOrder()))
          .thenComparingInt(MenuResponse::getDisplayOrder)
          .thenComparing(MenuResponse::getMenuId);

  private final MenuClient menuClient;
  private final StoreClient storeClient;
  private final MenuCacheRepository menuCacheRepository;
  private final CacheModeConfig cacheConfig;
  private final StringRedisTemplate stringRedisTemplate;

  /** 매장 메뉴 목록 (캐시). 목록이 캐시에 없으면 원본에서 매장 메뉴 전체를 읽어 채운다. */
  public List<MenuResponse> getMenus(Long ownerId, Long storeId) {
    verifyOwner(ownerId, storeId);

    if (!cacheConfig.isCacheEnabled()) {
      return sorted(menuClient.fetchStoreMenusFromMonolith(storeId));
    }

    Optional<Set<Long>> menuIds = menuCacheRepository.findMenuIdsByStore(storeId);
    if (menuIds.isEmpty()) {
      log.info("매장 메뉴 목록 캐시 없음 → 원본에서 적재: storeId={}", storeId);
      return sorted(reloadFromOrigin(storeId));
    }
    return sorted(menuClient.getMenus(new ArrayList<>(menuIds.get())));
  }

  /**
   * 점주 새로고침. 원본(지갑 서버)에서 매장 정보와 메뉴를 다시 읽어 캐시에 저장한다.
   *
   * <p>저장은 웹훅과 같은 Lua 스크립트(저장된 버전보다 클 때만)를 거친다. 원본에서 방금 읽은 값은 DB 의 현재 @Version 이라 캐시 버전보다
   * 작을 수 없어서 거절되지 않는다.
   */
  public List<MenuResponse> refresh(Long ownerId, Long storeId) {
    verifyOwner(ownerId, storeId);

    Boolean acquired =
        stringRedisTemplate
            .opsForValue()
            .setIfAbsent(REFRESH_COOLDOWN_PREFIX + storeId, "1", REFRESH_COOLDOWN);
    if (!Boolean.TRUE.equals(acquired)) {
      throw new CustomException(ErrorCode.MENU_REFRESH_TOO_FREQUENT);
    }

    if (!cacheConfig.isCacheEnabled()) {
      return sorted(menuClient.fetchStoreMenusFromMonolith(storeId));
    }

    storeClient.fetchFromMonolithAndCache(storeId);
    List<MenuResponse> menus = reloadFromOrigin(storeId);
    log.info("점주 메뉴 새로고침 완료: storeId={}, count={}", storeId, menus.size());
    return sorted(menus);
  }

  /**
   * 원본의 매장 메뉴 전체를 캐시에 저장하고, 매장 메뉴 목록을 원본 기준으로 바꾼다. 원본에 없는(삭제된) 메뉴는 캐시에서도 지운다. 반환값은
   * 저장 후 캐시에 실제로 남은 값이다.
   */
  private List<MenuResponse> reloadFromOrigin(Long storeId) {
    List<MenuResponse> origin = menuClient.fetchStoreMenusFromMonolith(storeId);
    origin.forEach(menu -> menuCacheRepository.save(menu.getMenuId(), menu));

    Set<Long> menuIds =
        origin.stream()
            .map(MenuResponse::getMenuId)
            .collect(Collectors.toCollection(LinkedHashSet::new));
    Set<Long> removed = menuCacheRepository.replaceStoreMenus(storeId, menuIds);
    removed.forEach(menuCacheRepository::evictDataOnly);

    if (menuIds.isEmpty()) {
      return List.of();
    }
    return menuClient.getMenus(new ArrayList<>(menuIds));
  }

  private void verifyOwner(Long ownerId, Long storeId) {
    StoreResponse store =
        storeClient
            .getStore(storeId)
            .orElseThrow(() -> new CustomException(ErrorCode.STORE_NOT_FOUND));
    if (!Objects.equals(store.getOwnerId(), ownerId)) {
      throw new CustomException(ErrorCode.FORBIDDEN);
    }
  }

  private List<MenuResponse> sorted(List<MenuResponse> menus) {
    List<MenuResponse> copy = new ArrayList<>(menus);
    copy.sort(DISPLAY_ORDER);
    return copy;
  }
}
