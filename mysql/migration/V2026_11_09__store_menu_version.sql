-- =============================================================
-- V2026_11_09__store_menu_version.sql
-- stores / menus 에 낙관 락 버전 컬럼 추가
-- 대상 DB: ssafy_fintech_db (monolith)
-- =============================================================
--
-- 배경
--   결제 서버(qr-service) Redis 캐시 갱신 웹훅의 버전(X-Cache-Version)을
--   updated_at(서버 시계, UPDATE 전에 찍힘)에서 엔티티 @Version 으로 바꾼다.
--   - updated_at 은 UPDATE 를 보내기 전에 앱 서버 시계로 찍혀서,
--     시각 순서와 DB 반영 순서가 어긋날 수 있었다 (서버가 여러 대면 시계 차이까지).
--   - @Version 은 UPDATE ... WHERE version = ? 로 DB 반영 순서대로 1씩 올라가고,
--     동시 수정은 한쪽만 성공한다 (lost update 방지).
--
-- ⚠️ 애플리케이션 배포보다 먼저 실행하라. prod 는 ddl-auto=validate 라
--    컬럼이 없으면 monolith 가 기동하지 않는다.
-- ⚠️ 이 파일은 멱등이다. 기존 행은 모두 0 으로 채워진다.
-- =============================================================

SET @ddl := (
  SELECT IF(
    COUNT(*) = 0,
    'ALTER TABLE `stores` ADD COLUMN `version` BIGINT NOT NULL DEFAULT 0 AFTER `deleted_at`',
    'SELECT ''skip: stores.version already exists'''
  )
  FROM INFORMATION_SCHEMA.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME   = 'stores'
    AND COLUMN_NAME  = 'version'
);
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl := (
  SELECT IF(
    COUNT(*) = 0,
    'ALTER TABLE `menus` ADD COLUMN `version` BIGINT NOT NULL DEFAULT 0 AFTER `deleted_at`',
    'SELECT ''skip: menus.version already exists'''
  )
  FROM INFORMATION_SCHEMA.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME   = 'menus'
    AND COLUMN_NAME  = 'version'
);
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
