package com.ssafy.keeping.domain.internal.dto;

import com.ssafy.keeping.domain.menu.model.Menu;
import com.ssafy.keeping.domain.menucategory.model.MenuCategory;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.Hibernate;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MenuResponse {
  private Long menuId;
  private Long storeId;
  private String menuName;
  private Integer price;
  private boolean active;
  private boolean soldOut;
  private Long categoryId;
  private String categoryName;
  private int displayOrder;
  private String imgUrl;
  private String description;

  /** 엔티티 @Version 값. 캐시 갱신 순서 판별(X-Cache-Version)에 쓴다. */
  private long version;

  /**
   * 카테고리 이름은 지연 로딩이라, 호출하는 쪽이 카테고리를 함께 읽어 둬야 한다(JOIN FETCH 또는 트랜잭션 안에서 접근). 비동기 웹훅 스레드에서
   * LazyInitializationException 이 나지 않도록 초기화되지 않았으면 이름은 비워 둔다.
   */
  public static MenuResponse from(Menu menu) {
    MenuCategory category = menu.getCategory();
    boolean categoryLoaded = category != null && Hibernate.isInitialized(category);
    return MenuResponse.builder()
        .menuId(menu.getMenuId())
        .storeId(menu.getStore() != null ? menu.getStore().getStoreId() : null)
        .menuName(menu.getMenuName())
        .price(menu.getPrice())
        .active(menu.isActive())
        .soldOut(menu.isSoldOut())
        .categoryId(category != null ? category.getCategoryId() : null)
        .categoryName(categoryLoaded ? category.getCategoryName() : null)
        .displayOrder(menu.getDisplayOrder())
        .imgUrl(menu.getImgUrl())
        .description(menu.getDescription())
        .version(menu.getVersion() != null ? menu.getVersion() : 0L)
        .build();
  }
}
