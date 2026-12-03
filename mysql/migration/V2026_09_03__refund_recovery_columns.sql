-- =============================================================
-- V2026_09_03__refund_recovery_columns.sql
-- REFUND_PENDING forward recovery 스케줄러용 컬럼/인덱스
-- 대상 DB: ssafy_fintech_db (monolith)
-- =============================================================
--
-- 배경
--   충전(선결제) 취소는 2-phase saga 다.
--     Phase A  로컬 포인트 회수 + cancel TX 저장 (커밋)
--     Phase B  토스 PG 취소 호출 (트랜잭션 밖, 3회 인라인 재시도)
--   Phase B 가 일시 실패로 3회를 모두 소진하면 "포인트는 회수됐는데 PG 환불은 안 된"
--   상태로 refund_status='REFUND_PENDING' 인 채 남는다. 지금까지 이 건을 다시 집는
--   주체가 없어 고객 돈이 영구 미환불로 남을 수 있었다.
--   → RefundRecoveryScheduler / RefundRecoveryService 가 이 건을 주기적으로 재환불한다.
--
-- ⚠️ refund_status 는 JPA Entity(Transaction.refundStatus)에는 있었지만
--    keeping.sql DDL 에는 누락돼 있었다 (mysql/ops/v2_스키마조사.sql 2번 항목 참고).
--    실DB 에 이미 있을 수 있으므로 아래는 "있으면 건너뛴다" 형태로 멱등하게 적용한다.
--
-- ⚠️ 이 파일은 멱등이다. 두 번 돌려도 안전하다.
--    시드를 다시 부으면 사라지므로 시드 직후 다시 돌려라.
-- =============================================================

-- ─────────────────────────────────────────────────────────────
-- 1. transactions.refund_status  (없으면 추가)
-- ─────────────────────────────────────────────────────────────
--   값: REFUND_PENDING | REFUND_DONE | REFUND_PERMANENT_FAILED | REFUND_FAILED
--   NULL = 취소 거래가 아니거나 PG 환불 개념이 없는 거래
--   ENUM 이 아니라 VARCHAR(32) 를 쓴다 — 상태값 추가 때마다 ALTER TABLE 로 테이블을
--   재작성하지 않기 위해서다. Hibernate @Enumerated(STRING) 은 varchar 로 검증한다.
SET @ddl := (
  SELECT IF(
    COUNT(*) = 0,
    'ALTER TABLE `transactions` ADD COLUMN `refund_status` VARCHAR(32) NULL AFTER `ref_tx_id`',
    'SELECT ''skip: transactions.refund_status already exists'''
  )
  FROM INFORMATION_SCHEMA.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME   = 'transactions'
    AND COLUMN_NAME  = 'refund_status'
);
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ─────────────────────────────────────────────────────────────
-- 2. transactions.refund_retry_count  (없으면 추가)
-- ─────────────────────────────────────────────────────────────
--   forward recovery 재시도 횟수.
--   두 가지 역할을 겸한다:
--     (a) 무한 재시도 방지 한도 카운터
--         charge.refund-recovery.max-retry-count(기본 10) 회를 넘기면
--         refund_status='REFUND_FAILED' 종단 상태로 전이하고 스캔 대상에서 빠진다.
--     (b) 건 단위 선점(CAS) 토큰
--         UPDATE ... SET refund_retry_count = refund_retry_count + 1
--          WHERE transaction_id=? AND refund_status='REFUND_PENDING'
--            AND refund_retry_count = ?
--         ShedLock 이 만료돼 두 인스턴스가 동시에 들어와도 이 UPDATE 에
--         성공하는 쪽은 하나뿐이라 같은 건을 두 번 PG 호출하지 않는다.
--   NOT NULL DEFAULT 0 — 기존 행은 모두 0 으로 채워진다.
SET @ddl := (
  SELECT IF(
    COUNT(*) = 0,
    'ALTER TABLE `transactions` ADD COLUMN `refund_retry_count` INT NOT NULL DEFAULT 0 AFTER `refund_status`',
    'SELECT ''skip: transactions.refund_retry_count already exists'''
  )
  FROM INFORMATION_SCHEMA.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME   = 'transactions'
    AND COLUMN_NAME  = 'refund_retry_count'
);
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ─────────────────────────────────────────────────────────────
-- 3. 스캔용 인덱스 idx_tx_refund_recovery
-- ─────────────────────────────────────────────────────────────
--   스케줄러 쿼리:
--     SELECT ... FROM transactions
--      WHERE transaction_type='CANCEL_CHARGE' AND refund_status='REFUND_PENDING'
--        AND refund_retry_count < ? AND transaction_unique_no IS NOT NULL
--        AND created_at >= ?
--      ORDER BY created_at ASC LIMIT ?;
--
--   REFUND_PENDING 은 정상 운영에서 극소수(대부분 0건)다. 선두 컬럼을
--   refund_status 로 두면 그 극소수만 진입하고, created_at 이 인덱스 뒤쪽에
--   있으므로 ORDER BY 도 filesort 없이 끝난다.
--   1분마다 도는 쿼리이므로 인덱스 없이 transactions 풀스캔하게 두면 안 된다.
--
--   ⚠️ Hibernate ddl-auto=validate 는 인덱스를 검사하지 않는다.
--      엔티티에 @Index 를 달지 않아도 기동은 정상이다 (선례: idx_idem_key_uuid).
SET @ddl := (
  SELECT IF(
    COUNT(*) = 0,
    'CREATE INDEX `idx_tx_refund_recovery` ON `transactions` (`refund_status`, `transaction_type`, `created_at`)',
    'SELECT ''skip: idx_tx_refund_recovery already exists'''
  )
  FROM INFORMATION_SCHEMA.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME   = 'transactions'
    AND INDEX_NAME   = 'idx_tx_refund_recovery'
);
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ─────────────────────────────────────────────────────────────
-- 4. 확인
-- ─────────────────────────────────────────────────────────────
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
  FROM INFORMATION_SCHEMA.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE()
   AND TABLE_NAME   = 'transactions'
   AND COLUMN_NAME IN ('refund_status', 'refund_retry_count');

SHOW INDEX FROM `transactions` WHERE Key_name = 'idx_tx_refund_recovery';
