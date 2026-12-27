-- Metadata-lock queries are only trustworthy when Performance Schema and its MDL instrument are enabled.
SELECT
    'METADATA_LOCK_INSTRUMENTATION' AS check_name,
    CONCAT('performance_schema=', @@performance_schema,
           ';mdl=', COALESCE(MAX(enabled), 'MISSING')) AS current_value,
    CASE
        WHEN @@performance_schema = 1 AND COALESCE(MAX(enabled), 'NO') = 'YES' THEN 'READY'
        ELSE 'BLOCK_METADATA_LOCK_INSTRUMENTATION'
    END AS status
FROM performance_schema.setup_instruments
WHERE name = 'wait/lock/metadata/sql/mdl';

-- Read-only preflight for V20261207_01__strategy_fill_financial_precision.sql.
-- The authoritative quant_db_表结构.sql expects DECIMAL(20,10) for all eight fields.
-- The migration changes legacy DECIMAL(20,8) to DECIMAL(20,10): scale increases,
-- but integer capacity shrinks from 12 to 10 digits. Values outside the target range
-- would overflow and must block deployment. NULL journal facts remain NULL; never coerce
-- unknown commissions or PnL to zero.
-- This script performs SELECT only.

-- 1. Compare the deployed source columns with the migration target contract.
SELECT
    expected.TABLE_NAME,
    expected.COLUMN_NAME,
    expected.EXPECTED_COLUMN_TYPE,
    COALESCE(LOWER(actual.COLUMN_TYPE), 'MISSING') AS ACTUAL_COLUMN_TYPE,
    expected.EXPECTED_IS_NULLABLE,
    COALESCE(actual.IS_NULLABLE, 'MISSING') AS ACTUAL_IS_NULLABLE,
    COALESCE(expected.EXPECTED_COLUMN_DEFAULT, '<NULL>') AS EXPECTED_COLUMN_DEFAULT,
    COALESCE(CAST(actual.COLUMN_DEFAULT AS CHAR), '<NULL>') AS ACTUAL_COLUMN_DEFAULT,
    CASE
        WHEN actual.COLUMN_NAME IS NULL THEN 'BLOCK_MISSING_COLUMN'
        WHEN LOWER(actual.DATA_TYPE) <> 'decimal'
          OR LOWER(actual.COLUMN_TYPE) LIKE '%unsigned%' THEN 'BLOCK_TYPE_MISMATCH'
        WHEN actual.IS_NULLABLE <> expected.EXPECTED_IS_NULLABLE THEN 'BLOCK_NULLABILITY_MISMATCH'
        WHEN NOT (actual.COLUMN_DEFAULT <=> expected.EXPECTED_COLUMN_DEFAULT) THEN 'BLOCK_DEFAULT_MISMATCH'
        WHEN LOWER(actual.COLUMN_TYPE) = expected.EXPECTED_COLUMN_TYPE THEN 'MATCH'
        ELSE 'DECIMAL_CONVERSION_REQUIRES_DATA_CHECK'
    END AS COMPATIBILITY_STATUS
FROM (
    SELECT 'quant_strategy_fill_journal' AS TABLE_NAME, 'quantity' AS COLUMN_NAME,
           'decimal(20,10)' AS EXPECTED_COLUMN_TYPE, 'YES' AS EXPECTED_IS_NULLABLE, NULL AS EXPECTED_COLUMN_DEFAULT
    UNION ALL SELECT 'quant_strategy_fill_journal', 'price', 'decimal(20,10)', 'YES', NULL
    UNION ALL SELECT 'quant_strategy_fill_journal', 'commission', 'decimal(20,10)', 'YES', NULL
    UNION ALL SELECT 'quant_strategy_fill_journal', 'realized_pnl', 'decimal(20,10)', 'YES', NULL
    UNION ALL SELECT 'quant_strategy_fill_allocation', 'allocated_qty', 'decimal(20,10)', 'NO', NULL
    UNION ALL SELECT 'quant_strategy_fill_allocation', 'allocated_price', 'decimal(20,10)', 'NO', NULL
    UNION ALL SELECT 'quant_strategy_fill_allocation', 'allocated_fee', 'decimal(20,10)', 'NO', NULL
    UNION ALL SELECT 'quant_strategy_fill_allocation', 'realized_pnl', 'decimal(20,10)', 'NO', NULL
) expected
LEFT JOIN information_schema.COLUMNS actual
    ON actual.TABLE_SCHEMA = DATABASE()
   AND actual.TABLE_NAME = expected.TABLE_NAME
   AND actual.COLUMN_NAME = expected.COLUMN_NAME
ORDER BY expected.TABLE_NAME, expected.COLUMN_NAME;

-- Operator gate: review result set 1 before running section 2.
-- If any row reports BLOCK_MISSING_COLUMN, BLOCK_TYPE_MISMATCH,
-- BLOCK_NULLABILITY_MISMATCH or BLOCK_DEFAULT_MISMATCH, STOP; do not run section 2.
-- Its static table/column references require all expected columns to exist with supported DECIMAL types.
-- Resolve the schema discrepancy and rerun this preflight from section 1.

-- 2. Count rows that cannot be represented losslessly as DECIMAL(20,10).
-- Signed target range is (-10^10, 10^10); journal NULLs are allowed and preserved.
-- Allocation targets are NOT NULL; a NULL in a nullable legacy column is a blocking fact.
SELECT 'quant_strategy_fill_journal' AS TABLE_NAME, 'quantity' AS COLUMN_NAME,
       COUNT(*) AS ROWS_REQUIRING_LOSSY_CONVERSION, MAX(ABS(quantity)) AS MAX_ABSOLUTE_VALUE
FROM quant_strategy_fill_journal
WHERE quantity IS NOT NULL
  AND (ABS(quantity) >= 10000000000 OR quantity <> TRUNCATE(quantity, 10))
UNION ALL
SELECT 'quant_strategy_fill_journal', 'price', COUNT(*), MAX(ABS(price))
FROM quant_strategy_fill_journal
WHERE price IS NOT NULL
  AND (ABS(price) >= 10000000000 OR price <> TRUNCATE(price, 10))
UNION ALL
SELECT 'quant_strategy_fill_journal', 'commission', COUNT(*), MAX(ABS(commission))
FROM quant_strategy_fill_journal
WHERE commission IS NOT NULL
  AND (ABS(commission) >= 10000000000 OR commission <> TRUNCATE(commission, 10))
UNION ALL
SELECT 'quant_strategy_fill_journal', 'realized_pnl', COUNT(*), MAX(ABS(realized_pnl))
FROM quant_strategy_fill_journal
WHERE realized_pnl IS NOT NULL
  AND (ABS(realized_pnl) >= 10000000000 OR realized_pnl <> TRUNCATE(realized_pnl, 10))
UNION ALL
SELECT 'quant_strategy_fill_allocation', 'allocated_qty', COUNT(*), MAX(ABS(allocated_qty))
FROM quant_strategy_fill_allocation
WHERE allocated_qty IS NULL
   OR ABS(allocated_qty) >= 10000000000
   OR allocated_qty <> TRUNCATE(allocated_qty, 10)
UNION ALL
SELECT 'quant_strategy_fill_allocation', 'allocated_price', COUNT(*), MAX(ABS(allocated_price))
FROM quant_strategy_fill_allocation
WHERE allocated_price IS NULL
   OR ABS(allocated_price) >= 10000000000
   OR allocated_price <> TRUNCATE(allocated_price, 10)
UNION ALL
SELECT 'quant_strategy_fill_allocation', 'allocated_fee', COUNT(*), MAX(ABS(allocated_fee))
FROM quant_strategy_fill_allocation
WHERE allocated_fee IS NULL
   OR ABS(allocated_fee) >= 10000000000
   OR allocated_fee <> TRUNCATE(allocated_fee, 10)
UNION ALL
SELECT 'quant_strategy_fill_allocation', 'realized_pnl', COUNT(*), MAX(ABS(realized_pnl))
FROM quant_strategy_fill_allocation
WHERE realized_pnl IS NULL
   OR ABS(realized_pnl) >= 10000000000
   OR realized_pnl <> TRUNCATE(realized_pnl, 10)
ORDER BY TABLE_NAME, COLUMN_NAME;

-- 3. Table size estimates. TABLE_ROWS is an InnoDB estimate, not an exact count.
-- MODIFY COLUMN type changes may require table-copy DDL; capture size before scheduling.
SELECT
    TABLE_NAME,
    ENGINE,
    TABLE_ROWS AS ESTIMATED_ROWS,
    DATA_LENGTH AS DATA_BYTES,
    INDEX_LENGTH AS INDEX_BYTES,
    DATA_FREE AS FREE_BYTES,
    UPDATE_TIME
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME IN ('quant_strategy_fill_journal', 'quant_strategy_fill_allocation')
ORDER BY TABLE_NAME;

-- 4. Metadata locks on the two tables modified by V20261207_01.
-- PENDING or unexpectedly long GRANTED locks must be resolved before table-copy DDL.
SELECT
    locks.OBJECT_NAME AS TABLE_NAME,
    locks.LOCK_TYPE,
    locks.LOCK_DURATION,
    locks.LOCK_STATUS,
    threads.PROCESSLIST_ID AS CONNECTION_ID,
    threads.PROCESSLIST_USER AS USER_NAME,
    threads.PROCESSLIST_TIME AS STATE_SECONDS,
    threads.PROCESSLIST_STATE AS PROCESS_STATE,
    threads.PROCESSLIST_INFO AS CURRENT_SQL
FROM performance_schema.metadata_locks locks
LEFT JOIN performance_schema.threads threads
    ON threads.THREAD_ID = locks.OWNER_THREAD_ID
WHERE locks.OBJECT_TYPE = 'TABLE'
  AND locks.OBJECT_SCHEMA = DATABASE()
  AND locks.OBJECT_NAME IN ('quant_strategy_fill_journal', 'quant_strategy_fill_allocation')
ORDER BY locks.OBJECT_NAME, locks.LOCK_STATUS, threads.PROCESSLIST_TIME DESC;

-- 5. InnoDB transactions older than 30 seconds; review whether they hold source-table locks.
SELECT
    trx_id,
    trx_started,
    TIMESTAMPDIFF(SECOND, trx_started, CURRENT_TIMESTAMP) AS AGE_SECONDS,
    trx_state,
    trx_mysql_thread_id AS CONNECTION_ID,
    trx_rows_locked,
    trx_rows_modified,
    trx_query AS CURRENT_SQL
FROM information_schema.innodb_trx
WHERE trx_started < CURRENT_TIMESTAMP - INTERVAL 30 SECOND
ORDER BY trx_started;

-- Execution gate:
-- * BLOCK_MISSING_COLUMN / BLOCK_TYPE_MISMATCH / BLOCK_NULLABILITY_MISMATCH / BLOCK_DEFAULT_MISMATCH blocks the migration.
-- * DECIMAL_CONVERSION_REQUIRES_DATA_CHECK is not approval; inspect every loss-count row.
-- * All ROWS_REQUIRING_LOSSY_CONVERSION counts must be zero before V20261207_01.
-- * Preserve journal NULLs; do not replace unknown financial facts with zero.
-- * Record table sizes, available disk, MDL/long transactions, backup and execution window.
-- * The subsequent cross-ledger audit quant_fill_ledger_read_only_audit.sql runs after V20261207_01.
