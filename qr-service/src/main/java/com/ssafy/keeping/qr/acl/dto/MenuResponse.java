package com.ssafy.keeping.qr.acl.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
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

  /** 지갑 서버 엔티티의 @Version. 캐시 갱신 순서 판별에 쓴다. */
  private long version;
}
