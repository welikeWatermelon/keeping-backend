package com.ssafy.keeping.domain.menu.repository;

import com.ssafy.keeping.domain.menu.dto.MenuResponseDto;
import com.ssafy.keeping.domain.menu.model.Menu;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface MenuRepository extends JpaRepository<Menu, Long> {
  @Query(
      value =
          """
        select COALESCE(MAX(m.display_order), -1) + 1
        from menus m
        where m.store_id = :storeId
          and m.category_id = :categoryId
        """,
      nativeQuery = true)
  int nextOrderIncludingDeleted(
      @Param("storeId") Long storeId, @Param("categoryId") Long categoryId);

  Optional<Menu> findByMenuIdAndStore_StoreId(Long menuId, Long storeId);

  // 1. 손님용 (공개된 메뉴만 조회)
  @Query(
      """
        select new com.ssafy.keeping.domain.menu.dto.MenuResponseDto(
            m.menuId, m.store.storeId, m.menuName, m.category.categoryId,
            m.category.categoryName, m.displayOrder, m.soldOut,
            m.imgUrl, m.description, m.price
        )
        from Menu m
        where m.store.storeId = :storeId
          and m.active = true
          and m.deletedAt is null
    """)
  List<MenuResponseDto> findActiveMenusByStoreId(@Param("storeId") Long storeId);

  // 2. 사장님용 (비공개 포함 전체 조회)
  @Query(
      """
        select new com.ssafy.keeping.domain.menu.dto.MenuResponseDto(
            m.menuId, m.store.storeId, m.menuName, m.category.categoryId,
            m.category.categoryName, m.displayOrder, m.soldOut,
            m.imgUrl, m.description, m.price
        )
        from Menu m
        where m.store.storeId = :storeId
          and m.deletedAt is null
    """)
  List<MenuResponseDto> findAllMenusByStoreId(@Param("storeId") Long storeId);

  @Query(
      """
    select new com.ssafy.keeping.domain.menu.dto.MenuResponseDto(
    m.menuId, m.store.storeId, m.menuName, m.category.categoryId,
    m.category.categoryName, m.displayOrder, m.soldOut,
    m.imgUrl, m.description, m.price
    )
    from Menu m
    where m.category.categoryId = :categoryId
    and m.active = true
    and m.deletedAt is null
    """)
  List<MenuResponseDto> findAllMenusByCategoryId(@Param("categoryId") Long categoryId);

  @Query(
      """
    select (count(m) > 0) from Menu m
    where m.store.storeId = :storeId
    and lower(m.menuName) = lower(:name)
    """)
  boolean existsDuplicationName(@Param("storeId") Long storeId, @Param("name") String name);

  int deleteAllByStore_StoreId(Long storeId);

  List<Menu> findAllByStore_StoreId(Long storeId);

  /** 전체 활성 메뉴 조회 (Cache Warming용). 캐시 DTO 에 카테고리 이름이 들어가서 함께 읽는다. */
  @Query(
      """
    select m from Menu m
    join fetch m.category
    where m.active = true
      and m.deletedAt is null
    """)
  List<Menu> findAllActiveMenus();

  /** 매장의 삭제되지 않은 메뉴 전체 (결제 서버 매장별 메뉴 캐시 재적재용, 비활성 포함) */
  @Query(
      """
    select m from Menu m
    join fetch m.category
    where m.store.storeId = :storeId
      and m.deletedAt is null
    """)
  List<Menu> findAllWithCategoryByStoreId(@Param("storeId") Long storeId);

  /** 메뉴 일괄 조회 (결제 서버 캐시 미스 보충용) */
  @Query(
      """
    select m from Menu m
    join fetch m.category
    where m.menuId in :menuIds
    """)
  List<Menu> findAllWithCategoryByMenuIdIn(@Param("menuIds") List<Long> menuIds);

  /** 단일 메뉴 조회 (결제 서버 캐시 미스 보충용) */
  @Query(
      """
    select m from Menu m
    join fetch m.category
    where m.menuId = :menuId
    """)
  Optional<Menu> findWithCategoryByMenuId(@Param("menuId") Long menuId);
}
