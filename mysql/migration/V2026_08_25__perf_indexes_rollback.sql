-- =============================================================
-- V2026_08_25__perf_indexes_rollback.sql
-- 되돌리기.
-- idx_idem_key_uuid 는 효과가 실측된 인덱스라 남긴다 —
-- 이번 실험에서 새로 넣은 것만 지운다.
-- =============================================================
SET @exists := (
  SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE()
     AND TABLE_NAME   = 'wallet_store_balances'
     AND INDEX_NAME   = 'idx_wsb_wallet_updated'
);
SET @sql := IF(@exists > 0,
  'DROP INDEX `idx_wsb_wallet_updated` ON `wallet_store_balances`',
  'SELECT ''없음 - 건너뜀'' AS msg');
PREPARE s FROM @sql; EXECUTE s; DEALLOCATE PREPARE s;
