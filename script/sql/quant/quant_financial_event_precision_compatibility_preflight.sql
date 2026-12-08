-- Read-only compatibility preflight for quant_financial_event.amount and event_identity_key.
-- The authoritative script/sql/quant/quant_db_表结构.sql expects:
--   amount DECIMAL(20,8) NOT NULL DEFAULT 0.00000000
--   event_identity_key VARCHAR(160) NOT NULL
-- Older V5 schema uses DECIMAL(32,16) and VARCHAR(128).
-- This script never alters data. Run only after confirming the table exists.
--
-- Metadata-lock queries are trustworthy only when Performance Schema and its MDL instrument are enabled.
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

-- DECIMAL(20,8) has 12 integer digits. Conversion is lossless only when
-- ABS(amount) < 10^12 and no non-zero fractional digits exist beyond scale 8.
-- VARCHAR(128) -> VARCHAR(160) is widening; reducing a wider column to 160
-- requires every stored identity to fit.

SELECT
    'TABLE_ENGINE' AS check_name,
    COALESCE(t.engine, 'MISSING') AS current_value,
    CASE WHEN t.engine = 'InnoDB' THEN 'OK' ELSE 'BLOCK_TABLE_ENGINE' END AS status
FROM (SELECT 'quant_financial_event' AS table_name) expected
LEFT JOIN information_schema.tables t
    ON t.table_schema = DATABASE()
   AND t.table_name = expected.table_name;

SELECT
    'AMOUNT_COLUMN' AS check_name,
    CONCAT(
        COALESCE(c.column_type, 'MISSING'),
        ';nullable=', COALESCE(c.is_nullable, 'MISSING'),
        ';default=', COALESCE(CAST(c.column_default AS CHAR), 'NULL')
    ) AS current_value,
    CASE
        WHEN c.column_name IS NULL THEN 'BLOCK_MISSING_COLUMN'
        WHEN c.data_type <> 'decimal' OR c.column_type LIKE '%unsigned%' THEN 'BLOCK_TYPE_MISMATCH'
        WHEN c.is_nullable <> 'NO' THEN 'BLOCK_NULLABILITY_MISMATCH'
        WHEN c.column_default IS NULL OR CAST(c.column_default AS DECIMAL(65,30)) <> 0 THEN 'BLOCK_DEFAULT_MISMATCH'
        WHEN c.column_type = 'decimal(20,8)' THEN 'MATCH'
        ELSE 'DECIMAL_CONVERSION_REQUIRES_DATA_CHECK'
    END AS status
FROM (SELECT 'amount' AS column_name) expected
LEFT JOIN information_schema.columns c
    ON c.table_schema = DATABASE()
   AND c.table_name = 'quant_financial_event'
   AND c.column_name = expected.column_name;

SELECT
    'EVENT_IDENTITY_KEY_COLUMN' AS check_name,
    CONCAT(
        COALESCE(c.column_type, 'MISSING'),
        ';nullable=', COALESCE(c.is_nullable, 'MISSING'),
        ';charset=', COALESCE(c.character_set_name, 'MISSING'),
        ';collation=', COALESCE(c.collation_name, 'MISSING')
    ) AS current_value,
    CASE
        WHEN c.column_name IS NULL THEN 'BLOCK_MISSING_COLUMN'
        WHEN c.data_type <> 'varchar' THEN 'BLOCK_TYPE_MISMATCH'
        WHEN c.is_nullable <> 'NO' THEN 'BLOCK_NULLABILITY_MISMATCH'
        WHEN c.character_set_name <> 'utf8mb4'
          OR c.collation_name NOT IN ('utf8mb4_general_ci', 'utf8mb4_0900_ai_ci')
            THEN 'BLOCK_CHARSET_OR_COLLATION_MISMATCH'
        WHEN c.character_maximum_length = 160
          AND c.collation_name = 'utf8mb4_0900_ai_ci' THEN 'MATCH'
        WHEN c.character_maximum_length < 160 THEN 'WIDENING_REQUIRED'
        WHEN c.character_maximum_length > 160
          AND c.collation_name = 'utf8mb4_0900_ai_ci'
            THEN 'LENGTH_REDUCTION_REQUIRES_DATA_CHECK'
        ELSE 'COLLATION_CHANGE_REQUIRES_DATA_CHECK'
    END AS status
FROM (SELECT 'event_identity_key' AS column_name) expected
LEFT JOIN information_schema.columns c
    ON c.table_schema = DATABASE()
   AND c.table_name = 'quant_financial_event'
   AND c.column_name = expected.column_name;

SELECT
    'AMOUNT_LOSSLESS_CONVERSION' AS check_name,
    COUNT(*) AS rows_requiring_lossy_conversion,
    MAX(ABS(amount)) AS max_absolute_value
FROM quant_financial_event
WHERE ABS(amount) >= 1000000000000
   OR amount <> TRUNCATE(amount, 8);

SELECT
    'EVENT_IDENTITY_KEY_LENGTH' AS check_name,
    COUNT(*) AS rows_exceeding_target_length,
    MAX(CHAR_LENGTH(event_identity_key)) AS max_character_length
FROM quant_financial_event
WHERE CHAR_LENGTH(event_identity_key) > 160;

SELECT
    'EVENT_IDENTITY_KEY_TARGET_COLLISIONS' AS check_name,
    COUNT(*) AS collision_groups,
    CASE WHEN COUNT(*) = 0 THEN 'OK' ELSE 'BLOCK_TARGET_COLLATION_COLLISIONS' END AS status
FROM (
    SELECT credential_id, event_identity_key COLLATE utf8mb4_0900_ai_ci AS target_identity
    FROM quant_financial_event
    GROUP BY credential_id, event_identity_key COLLATE utf8mb4_0900_ai_ci
    HAVING COUNT(*) > 1
) AS target_collisions;

SELECT
    'LONG_RUNNING_TABLE_TRANSACTIONS' AS check_name,
    CAST(COUNT(DISTINCT trx.trx_id) AS CHAR) AS current_value,
    CASE
        WHEN COUNT(DISTINCT trx.trx_id) = 0 THEN 'OK'
        ELSE 'BLOCK_LONG_RUNNING_TABLE_TRANSACTIONS'
    END AS status
FROM performance_schema.metadata_locks lock_info
JOIN performance_schema.threads thread_info
    ON thread_info.thread_id = lock_info.owner_thread_id
JOIN information_schema.innodb_trx trx
    ON trx.trx_mysql_thread_id = thread_info.processlist_id
WHERE lock_info.object_type = 'TABLE'
  AND lock_info.object_schema = DATABASE()
  AND lock_info.object_name = 'quant_financial_event'
  AND lock_info.lock_status = 'GRANTED'
  AND trx.trx_started < NOW() - INTERVAL 30 SECOND
  AND trx.trx_mysql_thread_id <> CONNECTION_ID();

SELECT
    'TABLE_SIZE' AS check_name,
    COALESCE(t.table_rows, 0) AS estimated_rows,
    ROUND(COALESCE(t.data_length, 0) / 1024 / 1024, 2) AS data_mb,
    ROUND(COALESCE(t.index_length, 0) / 1024 / 1024, 2) AS index_mb,
    'REVIEW' AS status
FROM (SELECT 'quant_financial_event' AS table_name) expected
LEFT JOIN information_schema.tables t
    ON t.table_schema = DATABASE()
   AND t.table_name = expected.table_name;

SELECT
    'PENDING_METADATA_LOCKS' AS check_name,
    COUNT(*) AS current_value,
    CASE WHEN COUNT(*) = 0 THEN 'OK' ELSE 'BLOCK_PENDING_METADATA_LOCKS' END AS status
FROM performance_schema.metadata_locks
WHERE object_type = 'TABLE'
  AND object_schema = DATABASE()
  AND object_name = 'quant_financial_event'
  AND lock_status = 'PENDING';

SELECT
    'FINANCIAL_EVENT_IDENTITY_UNIQUE_INDEX' AS check_name,
    CONCAT('rows=', COUNT(*), ';valid_rows=', COALESCE(SUM(
        non_unique = 0
        AND index_type = 'BTREE'
        AND ((seq_in_index = 1 AND column_name = 'credential_id')
          OR (seq_in_index = 2 AND column_name = 'event_identity_key'))
        AND sub_part IS NULL
        AND collation = 'A'
    ), 0)) AS current_value,
    CASE
        WHEN COUNT(*) = 2 AND COALESCE(SUM(
            non_unique = 0
            AND index_type = 'BTREE'
            AND ((seq_in_index = 1 AND column_name = 'credential_id')
              OR (seq_in_index = 2 AND column_name = 'event_identity_key'))
            AND sub_part IS NULL
            AND collation = 'A'
        ), 0) = 2 THEN 'MATCH'
        ELSE 'BLOCK_IDENTITY_UNIQUE_INDEX_MISMATCH'
    END AS status
FROM information_schema.statistics
WHERE table_schema = DATABASE()
  AND table_name = 'quant_financial_event'
  AND index_name = 'uk_quant_financial_event_identity';

-- Execution gate:
-- * METADATA_LOCK_INSTRUMENTATION must be READY; otherwise lock checks are not trustworthy.
-- * AMOUNT_COLUMN must be MATCH, or DECIMAL_CONVERSION_REQUIRES_DATA_CHECK with
--   zero rows in AMOUNT_LOSSLESS_CONVERSION.
-- * EVENT_IDENTITY_KEY_COLUMN must be MATCH or WIDENING_REQUIRED; unsupported charset/collation blocks.
-- * LENGTH_REDUCTION_REQUIRES_DATA_CHECK and COLLATION_CHANGE_REQUIRES_DATA_CHECK require zero incompatible rows.
--   LENGTH_REDUCTION_REQUIRES_DATA_CHECK requires zero rows in EVENT_IDENTITY_KEY_LENGTH.
-- * FINANCIAL_EVENT_IDENTITY_UNIQUE_INDEX must be MATCH; exact unique BTREE key order is required.
-- * EVENT_IDENTITY_KEY_TARGET_COLLISIONS must report zero groups before collation conversion.
-- * PENDING_METADATA_LOCKS must be zero and LONG_RUNNING_TABLE_TRANSACTIONS must be zero.
-- * BLOCK_* statuses stop deployment. No automatic rounding, truncation, or identity rewriting.
-- * Record table size, backup, disk capacity, and migration window before any DDL.
