-- =============================================================
-- V2026_08_25__perf_indexes.sql
-- 부하측정 성능 인덱스 — 코드 0줄, DDL 만
-- 대상 DB: ssafy_fintech_db (monolith)
-- 담당: 테스트/인프라AI
-- =============================================================
--
-- ⚠️ Hibernate `ddl-auto=validate` 는 테이블·컬럼·타입만 검사한다.
--    인덱스는 검사하지 않으므로 엔티티(@Index)를 안 고쳐도 기동은 정상이다.
--    (선례: idx_idem_key_uuid 도 같은 방식으로 적용했다)
--
-- ⚠️ 이 파일은 멱등이다. 이미 있으면 건너뛴다.
--    시드를 다시 부으면 인덱스가 사라지므로 시드 직후 반드시 다시 돌려라.
-- =============================================================

-- ─────────────────────────────────────────────────────────────
-- 1. wallet_store_balances (wallet_id, updated_at)
-- ─────────────────────────────────────────────────────────────
-- 근거 — DIAG-A1 digest 1위 (러닝 1회분 절대치, 262초 중 64.4초 = 20.8 %,
--        A3 기준으로는 DB 시간의 29.0 %):
--
--   SELECT wsb.*, s.*
--     FROM wallet_store_balances wsb
--     JOIN stores  s ON s.store_id  = wsb.store_id
--     JOIN wallets w ON w.wallet_id = wsb.wallet_id
--    WHERE w.customer_id = ? AND w.wallet_type = 'INDIVIDUAL'
--      AND wsb.balance > 0
--    ORDER BY wsb.updated_at DESC
--    LIMIT 11;                      -- k6 배경부하: page=0&size=10
--
--   현재 인덱스: idx_wsb_wallet (wallet_id) 하나뿐.
--   → 그 지갑의 잔액 행을 **전부** 읽고(시드: 고객당 100개 매장) filesort 한 뒤
--     상위 10개만 쓴다. 실측 rows_examined/exec = 120.1
--     (wsb 100행 + 상위 10~20건의 stores PK 조회)
--
--   (wallet_id, updated_at) 이면 wallet_id 로 ref 진입한 뒤 updated_at 순서대로
--   걸어나가므로 **filesort 가 사라지고 LIMIT 에서 조기 종료**한다.
--   기대: 120.1 행/회 → 약 22 행/회 (wsb 11 + stores 11)
--
-- ⚠️ 이건 가설이다. EXPLAIN 과 digest 의 rows_per_exec 로 확인하기 전에는
--    "줄었다"고 쓰지 않는다. 확인 쿼리는 이 파일 맨 아래에 있다.
--
-- ⚠️ 쓰기 비용: 결제가 balance 를 바꾸면 updated_at 도 바뀌므로 인덱스 엔트리가
--    이동한다. 결제 3건/초 규모에선 무시할 수준으로 보이지만,
--    멱등키 인덱스 때처럼 **처리량이 떨어져도 인덱스 탓으로 단정하지 말고**
--    반복 러닝으로 변동폭(결제 CV 20.6 %) 안인지 먼저 볼 것.

-- 테이블 존재 여부까지 확인한다. 이 파일은 ssafy_fintech_db 전용이지만
-- 실수로 payment_service 에 대고 돌려도 조용히 건너뛰게 만든다.
SET @tbl := (
  SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wallet_store_balances'
);
SET @exists := (
  SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE()
     AND TABLE_NAME   = 'wallet_store_balances'
     AND INDEX_NAME   = 'idx_wsb_wallet_updated'
);
SET @sql := IF(@tbl = 1 AND @exists = 0,
  'CREATE INDEX `idx_wsb_wallet_updated` ON `wallet_store_balances` (`wallet_id`, `updated_at`)',
  'SELECT ''idx_wsb_wallet_updated: 이미 있거나 대상 테이블 없음 - 건너뜀'' AS msg');
PREPARE s FROM @sql; EXECUTE s; DEALLOCATE PREPARE s;


-- ─────────────────────────────────────────────────────────────
-- 2. idempotency_keys (key_uuid) — 재적용 보장
-- ─────────────────────────────────────────────────────────────
-- DIAG-A2 → A3 에서 이미 효과가 확인된 인덱스인데(풀스캔 소멸, 504 −59.9 %)
-- 손으로 만든 것이라 **시드를 다시 부으면 사라진다.** 여기에 박아둔다.

-- ⚠️ idempotency_keys 는 ssafy_fintech_db 와 payment_service **양쪽에 있다.**
--    풀스캔이 났던 건 ssafy 쪽의 findByKeyUuid 다.
--    payment_service 쪽은 A3 digest 에서 UPDATE 1,774회 × **1.0행** 이라 이미 인덱스가 있다.
SET @tbl := (
  SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'idempotency_keys'
);
SET @exists := (
  SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE()
     AND TABLE_NAME   = 'idempotency_keys'
     AND INDEX_NAME   = 'idx_idem_key_uuid'
);
SET @sql := IF(@tbl = 1 AND @exists = 0,
  'CREATE INDEX `idx_idem_key_uuid` ON `idempotency_keys` (`key_uuid`)',
  'SELECT ''idx_idem_key_uuid: 이미 있거나 대상 테이블 없음 - 건너뜀'' AS msg');
PREPARE s FROM @sql; EXECUTE s; DEALLOCATE PREPARE s;


-- =============================================================
-- 적용 확인
-- =============================================================
SELECT '=== 인덱스 목록 ===' AS '';
SELECT TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME
  FROM INFORMATION_SCHEMA.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE()
   AND TABLE_NAME IN ('wallet_store_balances','idempotency_keys')
 ORDER BY TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX;

-- EXPLAIN — ⚠️ 비결정적 함수(UUID() 등)를 쓰지 마라. 상수로 바인딩한다.
--    (오귀속 선례: UUID_TO_BIN(UUID()) 는 상수로 안 접혀 인덱스를 후보로도 안 올린다)
SELECT '=== EXPLAIN: 개인 잔액 조회 ===' AS '';
SET @w := (SELECT wallet_id FROM wallet_store_balances LIMIT 1);
EXPLAIN
SELECT wsb.balance_id, wsb.balance, wsb.updated_at, wsb.store_id
  FROM wallet_store_balances wsb
 WHERE wsb.wallet_id = @w AND wsb.balance > 0
 ORDER BY wsb.updated_at DESC
 LIMIT 11;
-- 기대: key = idx_wsb_wallet_updated, Extra 에 "Using filesort" 가 **없어야** 한다.
--       rows 가 100 근처면 조기 종료가 안 된 것이다 - 그러면 이 인덱스는 실패다.
