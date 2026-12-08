-- Read-only preflight for V20261208_02__quant_trade_symbol_scoped_identity.sql.
-- Do not run the migration unless every blocking status is resolved.
-- This script performs SELECT only.

-- 1. Target table engine. A missing table is reported explicitly.
SELECT
    'QUANT_TRADE_ENGINE' AS CHECK_NAME,
    COALESCE(actual.ENGINE, 'MISSING') AS CURRENT_VALUE,
    CASE WHEN actual.ENGINE = 'InnoDB' THEN 'OK' ELSE 'BLOCK_TABLE_ENGINE' END AS STATUS
FROM (SELECT 1 AS singleton) expected
LEFT JOIN information_schema.TABLES actual
    ON actual.TABLE_SCHEMA = DATABASE()
   AND actual.TABLE_NAME = 'quant_trade';

-- 2. Identity columns must match the authoritative schema contract exactly.
SELECT
    expected.COLUMN_NAME,
    expected.EXPECTED_COLUMN_TYPE,
    COALESCE(actual.COLUMN_TYPE, 'MISSING') AS ACTUAL_COLUMN_TYPE,
    expected.EXPECTED_IS_NULLABLE,
    COALESCE(actual.IS_NULLABLE, 'MISSING') AS ACTUAL_IS_NULLABLE,
    CASE WHEN actual.COLUMN_NAME IS NULL THEN '<MISSING>'
         ELSE COALESCE(CAST(actual.COLUMN_DEFAULT AS CHAR), '<NULL>')
    END AS ACTUAL_COLUMN_DEFAULT,
    CASE
        WHEN actual.COLUMN_NAME IS NULL THEN 'BLOCK_MISSING_COLUMN'
        WHEN actual.COLUMN_TYPE <> expected.EXPECTED_COLUMN_TYPE
          OR actual.IS_NULLABLE <> expected.EXPECTED_IS_NULLABLE
          OR actual.COLUMN_DEFAULT IS NOT NULL THEN 'BLOCK_IDENTITY_COLUMN_CONTRACT'
        ELSE 'OK'
    END AS STATUS
FROM (
    SELECT 'credential_id' AS COLUMN_NAME, 'bigint' AS EXPECTED_COLUMN_TYPE, 'NO' AS EXPECTED_IS_NULLABLE
    UNION ALL SELECT 'symbol', 'varchar(32)', 'NO'
    UNION ALL SELECT 'exchange_trade_id', 'bigint', 'NO'
) expected
LEFT JOIN information_schema.COLUMNS actual
    ON actual.TABLE_SCHEMA = DATABASE()
   AND actual.TABLE_NAME = 'quant_trade'
   AND actual.COLUMN_NAME = expected.COLUMN_NAME
ORDER BY expected.COLUMN_NAME;

-- 3. All unique index definitions, including prefix-column count.
SELECT
    INDEX_NAME,
    NON_UNIQUE,
    GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
    INDEX_TYPE,
    MAX(IS_VISIBLE) AS IS_VISIBLE,
    SUM(SUB_PART IS NOT NULL) AS PREFIX_COLUMNS
FROM information_schema.STATISTICS
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME = 'quant_trade'
  AND NON_UNIQUE = 0
GROUP BY INDEX_NAME, NON_UNIQUE, INDEX_TYPE
ORDER BY INDEX_NAME;

-- 4. Exact migration state. The migration accepts only the exact legacy index
-- or the exact target index under the canonical name. Alternate global unique
-- indexes and alternate symbol-scoped indexes require manual review.
SELECT
    CASE
        WHEN legacy.INDEX_NAME IS NOT NULL
         AND legacy.NON_UNIQUE = 0
         AND legacy.INDEX_COLUMNS = 'credential_id,exchange_trade_id'
         AND legacy.INDEX_TYPE = 'BTREE'
         AND legacy.IS_VISIBLE = 'YES'
         AND legacy.PREFIX_COLUMNS = 0
         AND COALESCE(other_global.COUNT_VALUE, 0) = 0
         AND COALESCE(other_symbol.COUNT_VALUE, 0) = 0
         AND COALESCE(duplicates.COUNT_VALUE, 0) = 0
            THEN 'READY_TO_MIGRATE'
        WHEN target.INDEX_NAME IS NOT NULL
         AND target.NON_UNIQUE = 0
         AND target.INDEX_COLUMNS = 'credential_id,symbol,exchange_trade_id'
         AND target.INDEX_TYPE = 'BTREE'
         AND target.IS_VISIBLE = 'YES'
         AND target.PREFIX_COLUMNS = 0
         AND COALESCE(other_global.COUNT_VALUE, 0) = 0
         AND COALESCE(other_symbol.COUNT_VALUE, 0) = 0
            THEN 'ALREADY_MIGRATED'
        ELSE 'BLOCK_INDEX_OR_DATA_STATE'
    END AS MIGRATION_STATUS,
    COALESCE(legacy.INDEX_COLUMNS, 'MISSING') AS LEGACY_INDEX_COLUMNS,
    COALESCE(legacy.PREFIX_COLUMNS, -1) AS LEGACY_PREFIX_COLUMNS,
    COALESCE(target.INDEX_COLUMNS, 'MISSING') AS TARGET_INDEX_COLUMNS,
    COALESCE(target.PREFIX_COLUMNS, -1) AS TARGET_PREFIX_COLUMNS,
    COALESCE(other_global.COUNT_VALUE, 0) AS OTHER_GLOBAL_UNIQUE_INDEXES,
    COALESCE(other_symbol.COUNT_VALUE, 0) AS OTHER_SYMBOL_SCOPED_UNIQUE_INDEXES,
    COALESCE(duplicates.COUNT_VALUE, 0) AS DUPLICATE_TARGET_IDENTITIES
FROM (SELECT 1 AS singleton) seed
LEFT JOIN (
    SELECT INDEX_NAME, MAX(NON_UNIQUE) AS NON_UNIQUE,
           GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
           MAX(INDEX_TYPE) AS INDEX_TYPE, MAX(IS_VISIBLE) AS IS_VISIBLE,
           SUM(SUB_PART IS NOT NULL) AS PREFIX_COLUMNS
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_trade'
      AND INDEX_NAME = 'uk_quant_trade'
    GROUP BY INDEX_NAME
) legacy ON TRUE
LEFT JOIN (
    SELECT INDEX_NAME, MAX(NON_UNIQUE) AS NON_UNIQUE,
           GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
           MAX(INDEX_TYPE) AS INDEX_TYPE, MAX(IS_VISIBLE) AS IS_VISIBLE,
           SUM(SUB_PART IS NOT NULL) AS PREFIX_COLUMNS
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_trade'
      AND INDEX_NAME = 'uk_quant_trade'
    GROUP BY INDEX_NAME
) target ON TRUE
LEFT JOIN (
    SELECT COUNT(*) AS COUNT_VALUE
    FROM (
        SELECT INDEX_NAME,
               GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS
        FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'quant_trade'
          AND NON_UNIQUE = 0
        GROUP BY INDEX_NAME
    ) indexes_found
    WHERE INDEX_NAME <> 'uk_quant_trade'
      AND INDEX_COLUMNS IN ('credential_id,exchange_trade_id', 'exchange_trade_id,credential_id')
) other_global ON TRUE
LEFT JOIN (
    SELECT COUNT(*) AS COUNT_VALUE
    FROM (
        SELECT INDEX_NAME,
               GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS
        FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'quant_trade'
          AND NON_UNIQUE = 0
        GROUP BY INDEX_NAME
    ) indexes_found
    WHERE INDEX_NAME <> 'uk_quant_trade'
      AND INDEX_COLUMNS = 'credential_id,symbol,exchange_trade_id'
) other_symbol ON TRUE
LEFT JOIN (
    SELECT COUNT(*) AS COUNT_VALUE
    FROM (
        SELECT credential_id, symbol, exchange_trade_id
        FROM quant_trade
        GROUP BY credential_id, symbol, exchange_trade_id
        HAVING COUNT(*) > 1
        LIMIT 1
    ) duplicates_found
) duplicates ON TRUE;

-- 5. Metadata-lock instrumentation must be enabled for reliable lock inspection.
SELECT
    'METADATA_LOCK_INSTRUMENTATION' AS CHECK_NAME,
    CONCAT('performance_schema=', @@performance_schema,
           ';mdl=', COALESCE(MAX(ENABLED), 'MISSING')) AS CURRENT_VALUE,
    CASE
        WHEN @@performance_schema = 1 AND COALESCE(MAX(ENABLED), 'NO') = 'YES' THEN 'READY'
        ELSE 'BLOCK_METADATA_LOCK_INSTRUMENTATION'
    END AS STATUS
FROM performance_schema.setup_instruments
WHERE NAME = 'wait/lock/metadata/sql/mdl';

-- 6. Pending metadata locks on quant_trade.
SELECT
    'PENDING_METADATA_LOCKS' AS CHECK_NAME,
    CAST(COUNT(*) AS CHAR) AS CURRENT_VALUE,
    CASE WHEN COUNT(*) = 0 THEN 'OK' ELSE 'BLOCK_PENDING_METADATA_LOCKS' END AS STATUS
FROM performance_schema.metadata_locks
WHERE OBJECT_TYPE = 'TABLE'
  AND OBJECT_SCHEMA = DATABASE()
  AND OBJECT_NAME = 'quant_trade'
  AND LOCK_STATUS = 'PENDING';

-- 7. Long-running transactions holding granted metadata locks on quant_trade.
SELECT
    'LONG_RUNNING_TABLE_TRANSACTIONS' AS CHECK_NAME,
    CAST(COUNT(DISTINCT trx.TRX_ID) AS CHAR) AS CURRENT_VALUE,
    CASE
        WHEN COUNT(DISTINCT trx.TRX_ID) = 0 THEN 'OK'
        ELSE 'BLOCK_LONG_RUNNING_TABLE_TRANSACTIONS'
    END AS STATUS
FROM performance_schema.metadata_locks lock_info
JOIN performance_schema.threads thread_info
    ON thread_info.THREAD_ID = lock_info.OWNER_THREAD_ID
JOIN information_schema.innodb_trx trx
    ON trx.TRX_MYSQL_THREAD_ID = thread_info.PROCESSLIST_ID
WHERE lock_info.OBJECT_TYPE = 'TABLE'
  AND lock_info.OBJECT_SCHEMA = DATABASE()
  AND lock_info.OBJECT_NAME = 'quant_trade'
  AND lock_info.LOCK_STATUS = 'GRANTED'
  AND trx.TRX_STARTED < NOW() - INTERVAL 30 SECOND
  AND trx.TRX_MYSQL_THREAD_ID <> CONNECTION_ID();

-- Execution gate:
-- * MIGRATION_STATUS must be READY_TO_MIGRATE or ALREADY_MIGRATED.
-- * Engine must be InnoDB; all identity column STATUS values must be OK; metadata instrumentation must be READY.
-- * Pending metadata locks and target-table long transactions must both be zero.
-- * Capture table size, backup status and actual host/cloud-disk free space separately.
-- * The migration itself repeats the exact index-definition guards; do not bypass them.
