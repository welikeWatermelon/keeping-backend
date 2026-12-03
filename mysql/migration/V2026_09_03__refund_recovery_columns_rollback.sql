-- =============================================================
-- V2026_09_03__refund_recovery_columns_rollback.sql
-- V2026_09_03__refund_recovery_columns.sql 롤백
-- =============================================================
--
-- ⚠️ 순서 주의: 애플리케이션을 먼저 이전 버전으로 되돌린 뒤 실행하라.
--    RefundRecoveryService 가 살아 있는 상태에서 컬럼을 지우면 스케줄러가
--    1분마다 SQL 오류를 낸다.
--
-- ⚠️ refund_status 는 이 마이그레이션 이전부터 실DB 에 존재했을 수 있다
--    (Entity 에는 있었으나 keeping.sql DDL 에만 누락돼 있었음).
--    지우면 CancelService 의 취소 Saga 전체가 깨지므로 기본적으로 DROP 하지 않는다.
--    아래 3번 블록은 주석 처리해 두었고, 정말 필요할 때만 수동으로 푼다.
--
-- ⚠️ refund_retry_count 를 지우면 진행 중이던 forward recovery 의 재시도 횟수가
--    사라진다. REFUND_PENDING 잔여 건이 없는지 먼저 확인하라:
--      SELECT COUNT(*) FROM transactions WHERE refund_status = 'REFUND_PENDING';
-- =============================================================

-- 1. 인덱스 제거
SET @ddl := (
  SELECT IF(
    COUNT(*) > 0,
    'DROP INDEX `idx_tx_refund_recovery` ON `transactions`',
    'SELECT ''skip: idx_tx_refund_recovery not found'''
  )
  FROM INFORMATION_SCHEMA.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME   = 'transactions'
    AND INDEX_NAME   = 'idx_tx_refund_recovery'
);
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 2. refund_retry_count 제거
SET @ddl := (
  SELECT IF(
    COUNT(*) > 0,
    'ALTER TABLE `transactions` DROP COLUMN `refund_retry_count`',
    'SELECT ''skip: transactions.refund_retry_count not found'''
  )
  FROM INFORMATION_SCHEMA.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME   = 'transactions'
    AND COLUMN_NAME  = 'refund_retry_count'
);
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 3. refund_status 제거 — 기본적으로 실행하지 않는다 (위 주의사항 참고)
-- ALTER TABLE `transactions` DROP COLUMN `refund_status`;

-- 4. 확인
SELECT COLUMN_NAME
  FROM INFORMATION_SCHEMA.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE()
   AND TABLE_NAME   = 'transactions'
   AND COLUMN_NAME IN ('refund_status', 'refund_retry_count');
