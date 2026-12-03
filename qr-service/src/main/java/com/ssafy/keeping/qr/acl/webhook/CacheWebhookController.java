package com.ssafy.keeping.qr.acl.webhook;

import com.ssafy.keeping.qr.acl.InternalAuthValidator;
import com.ssafy.keeping.qr.acl.cache.MenuCacheRepository;
import com.ssafy.keeping.qr.acl.cache.StoreCacheRepository;
import com.ssafy.keeping.qr.acl.dto.MenuResponse;
import com.ssafy.keeping.qr.acl.dto.StoreResponse;
import com.ssafy.keeping.qr.common.constants.HttpHeaderConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * 캐시 Webhook 컨트롤러. 모놀리스에서 Store/Menu 변경이 커밋되면 Push 방식으로 캐시를 갱신한다. X-Cache-Version 은 엔티티
 * {@code @Version}(DB 반영 순서)이고, 저장된 버전보다 클 때만 반영해 순서 뒤바뀜·중복을 막는다(Lua 로 원자적 비교).
 */
@Slf4j
@RestController
@RequestMapping("/internal/cache")
@RequiredArgsConstructor
public class CacheWebhookController {

  private final StoreCacheRepository storeCacheRepository;
  private final MenuCacheRepository menuCacheRepository;
  private final InternalAuthValidator internalAuthValidator;

  /**
   * Store 캐시 갱신/삭제 - body가 있으면: version 비교 후 캐시 갱신 - body가 없으면: version 비교 후 캐시 삭제 (tombstone 유지)
   */
  @PostMapping("/stores/{storeId}")
  public ResponseEntity<Void> updateStoreCache(
      @PathVariable Long storeId,
      @RequestHeader(value = HttpHeaderConstants.X_INTERNAL_AUTH, required = false)
          String authToken,
      @RequestHeader(
              value = HttpHeaderConstants.X_CACHE_VERSION,
              required = false,
              defaultValue = "0")
          long version,
      @RequestBody(required = false) StoreResponse store) {
    internalAuthValidator.validate(authToken);

    if (store != null) {
      boolean saved = storeCacheRepository.saveIfNewer(storeId, store, version);
      log.info(
          "Store 캐시 갱신 via webhook: storeId={}, version={}, saved={}", storeId, version, saved);
    } else {
      boolean evicted = storeCacheRepository.evictIfNewer(storeId, version);
      log.info(
          "Store 캐시 삭제 via webhook: storeId={}, version={}, evicted={}",
          storeId,
          version,
          evicted);
    }

    return ResponseEntity.ok().build();
  }

  /**
   * Menu 캐시 갱신/삭제 - body가 있으면: version 비교 후 캐시 갱신 - body가 없으면: version 비교 후 캐시 삭제 (tombstone 유지)
   */
  @PostMapping("/menus/{menuId}")
  public ResponseEntity<Void> updateMenuCache(
      @PathVariable Long menuId,
      @RequestHeader(value = HttpHeaderConstants.X_INTERNAL_AUTH, required = false)
          String authToken,
      @RequestHeader(
              value = HttpHeaderConstants.X_CACHE_VERSION,
              required = false,
              defaultValue = "0")
          long version,
      // 삭제 웹훅에만 붙는다 — 매장별 메뉴 목록에서 이 메뉴를 빼는 데 쓴다.
      @RequestParam(value = "storeId", required = false) Long storeId,
      @RequestBody(required = false) MenuResponse menu) {
    internalAuthValidator.validate(authToken);

    if (menu != null) {
      boolean saved = menuCacheRepository.saveIfNewer(menuId, menu, version);
      log.info(
          "Menu 캐시 갱신 via webhook: menuId={}, version={}, saved={}", menuId, version, saved);
    } else {
      boolean evicted = menuCacheRepository.evictIfNewer(menuId, storeId, version);
      log.info(
          "Menu 캐시 삭제 via webhook: menuId={}, version={}, evicted={}", menuId, version, evicted);
    }

    return ResponseEntity.ok().build();
  }
}
