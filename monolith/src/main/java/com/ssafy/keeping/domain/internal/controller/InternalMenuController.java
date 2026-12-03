package com.ssafy.keeping.domain.internal.controller;

import com.ssafy.keeping.domain.internal.dto.BatchMenuRequest;
import com.ssafy.keeping.domain.internal.dto.MenuResponse;
import com.ssafy.keeping.domain.internal.service.InternalAuthValidator;
import com.ssafy.keeping.domain.menu.model.Menu;
import com.ssafy.keeping.domain.menu.repository.MenuRepository;
import com.ssafy.keeping.global.constants.HttpHeaderConstants;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Internal API - 마이크로서비스 간 통신용 */
@Slf4j
@RestController
@RequestMapping("/internal/menus")
@RequiredArgsConstructor
public class InternalMenuController {

  private final MenuRepository menuRepository;
  private final InternalAuthValidator internalAuthValidator;

  /** 메뉴 일괄 조회 */
  @PostMapping("/batch")
  public ResponseEntity<List<MenuResponse>> getMenusBatch(
      @RequestBody BatchMenuRequest request,
      @RequestHeader(value = HttpHeaderConstants.X_INTERNAL_AUTH, required = false)
          String authToken) {
    internalAuthValidator.validate(authToken);

    List<Menu> menus = menuRepository.findAllWithCategoryByMenuIdIn(request.getMenuIds());

    List<MenuResponse> response =
        menus.stream().map(MenuResponse::from).collect(Collectors.toList());

    return ResponseEntity.ok(response);
  }

  /** 단일 메뉴 조회 */
  @GetMapping("/{menuId}")
  public ResponseEntity<MenuResponse> getMenu(
      @PathVariable Long menuId,
      @RequestHeader(value = HttpHeaderConstants.X_INTERNAL_AUTH, required = false)
          String authToken) {
    internalAuthValidator.validate(authToken);

    Menu menu = menuRepository.findWithCategoryByMenuId(menuId).orElse(null);

    if (menu == null) {
      return ResponseEntity.notFound().build();
    }

    return ResponseEntity.ok(MenuResponse.from(menu));
  }

  /** 매장의 메뉴 전체 조회 (결제 서버가 매장별 메뉴 캐시를 처음 채우거나, 점주 새로고침 때 원본을 다시 읽을 때) */
  @GetMapping("/by-store/{storeId}")
  public ResponseEntity<List<MenuResponse>> getMenusByStore(
      @PathVariable Long storeId,
      @RequestHeader(value = HttpHeaderConstants.X_INTERNAL_AUTH, required = false)
          String authToken) {
    internalAuthValidator.validate(authToken);

    List<MenuResponse> response =
        menuRepository.findAllWithCategoryByStoreId(storeId).stream()
            .map(MenuResponse::from)
            .collect(Collectors.toList());

    log.info("매장 메뉴 조회 (결제 서버 캐시 적재): storeId={}, count={}", storeId, response.size());
    return ResponseEntity.ok(response);
  }

  /** 전체 활성 메뉴 조회 (Cache Warming용) */
  @GetMapping("/all")
  public ResponseEntity<List<MenuResponse>> getAllMenus(
      @RequestHeader(value = HttpHeaderConstants.X_INTERNAL_AUTH, required = false)
          String authToken) {
    internalAuthValidator.validate(authToken);

    List<Menu> menus = menuRepository.findAllActiveMenus();
    List<MenuResponse> response =
        menus.stream().map(MenuResponse::from).collect(Collectors.toList());

    log.info("전체 Menu 조회 (Cache Warming): count={}", response.size());
    return ResponseEntity.ok(response);
  }
}
