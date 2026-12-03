-- =============================================================
-- V2026_11_09__store_menu_version_rollback.sql
-- V2026_11_09__store_menu_version.sql 롤백
-- =============================================================
-- ⚠️ 애플리케이션을 먼저 이전 버전(@Version 없는 엔티티)으로 되돌린 뒤 실행하라.
--    @Version 엔티티가 살아 있는 상태에서 지우면 validate 단계에서 기동이 실패한다.
-- =============================================================

SET @ddl := (
  SELECT IF(
    COUNT(*) > 0,
    'ALTER TABLE `stores` DROP COLUMN `version`',
    'SELECT ''skip: stores.version not found'''
  )
  FROM INFORMATION_SCHEMA.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME   = 'stores'
    AND COLUMN_NAME  = 'version'
);
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl := (
  SELECT IF(
    COUNT(*) > 0,
    'ALTER TABLE `menus` DROP COLUMN `version`',
    'SELECT ''skip: menus.version not found'''
  )
  FROM INFORMATION_SCHEMA.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME   = 'menus'
    AND COLUMN_NAME  = 'version'
);
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
