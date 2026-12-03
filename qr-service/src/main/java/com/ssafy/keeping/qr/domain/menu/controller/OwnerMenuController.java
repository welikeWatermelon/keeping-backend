package com.ssafy.keeping.qr.domain.menu.controller;

import com.ssafy.keeping.qr.acl.dto.MenuResponse;
import com.ssafy.keeping.qr.common.response.ApiResponse;
import com.ssafy.keeping.qr.domain.menu.service.OwnerMenuService;
import com.ssafy.keeping.qr.security.UserPrincipal;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 점주 결제 요청 화면용 메뉴 API. 결제 금액 계산과 같은 캐시를 읽는다. */
@RestController
@RequestMapping("/api/qr/stores/{storeId}/menus")
@RequiredArgsConstructor
public class OwnerMenuController {

  private final OwnerMenuService ownerMenuService;

  /** 매장 메뉴 목록 (결제 서버 캐시 기준) */
  @GetMapping
  public ResponseEntity<ApiResponse<List<MenuResponse>>> getMenus(
      @PathVariable Long storeId, @AuthenticationPrincipal UserPrincipal principal) {
    List<MenuResponse> menus = ownerMenuService.getMenus(principal.id(), storeId);
    return ResponseEntity.ok(ApiResponse.success("OK", HttpStatus.OK.value(), menus));
  }

  /** 새로고침: 원본(지갑 서버)에서 다시 읽어 캐시를 갱신하고 갱신된 목록을 돌려준다 */
  @PostMapping("/refresh")
  public ResponseEntity<ApiResponse<List<MenuResponse>>> refresh(
      @PathVariable Long storeId, @AuthenticationPrincipal UserPrincipal principal) {
    List<MenuResponse> menus = ownerMenuService.refresh(principal.id(), storeId);
    return ResponseEntity.ok(
        ApiResponse.success("메뉴를 최신 정보로 갱신했습니다.", HttpStatus.OK.value(), menus));
  }
}
