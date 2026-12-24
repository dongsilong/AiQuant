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

-- Read-only preflight for V20261208_01.
-- The migration adds one nullable BIGINT and one secondary index; it does not create a new table.
SELECT
    'TABLE_ENGINE' AS check_name,
    COALESCE(t.engine, 'MISSING') AS current_value,
    CASE WHEN t.engine = 'InnoDB' THEN 'OK' ELSE 'BLOCK_TABLE_ENGINE' END AS status
FROM (SELECT 'quant_financial_event' AS table_name) expected
LEFT JOIN information_schema.tables t
    ON t.table_schema = DATABASE()
   AND t.table_name = expected.table_name;

SELECT
    'EXCHANGE_TRADE_ID_COLUMN' AS check_name,
    CONCAT(
        COALESCE(c.column_type, 'MISSING'),
        ';nullable=', COALESCE(c.is_nullable, 'MISSING'),
        ';default=', COALESCE(CAST(c.column_default AS CHAR), 'NULL')
    ) AS current_value,
    CASE
        WHEN c.column_name IS NULL THEN 'WILL_BE_ADDED'
        WHEN c.data_type = 'bigint'
             AND c.is_nullable = 'YES'
             AND c.column_type NOT LIKE '%unsigned%'
             AND c.column_default IS NULL THEN 'OK'
        ELSE 'BLOCK_COLUMN_DEFINITION'
    END AS status
FROM (SELECT 'exchange_trade_id' AS column_name) expected
LEFT JOIN information_schema.columns c
    ON c.table_schema = DATABASE()
   AND c.table_name = 'quant_financial_event'
   AND c.column_name = expected.column_name;

SELECT
    'TRADE_ID_INDEX' AS check_name,
    COALESCE(
        CONCAT(i.columns_in_order, ';prefix_columns=', i.prefix_columns, ';type=', i.index_type, ';visible=', i.is_visible),
        'MISSING'
    ) AS current_value,
    CASE
        WHEN i.index_name IS NULL THEN 'WILL_BE_ADDED'
        WHEN i.columns_in_order = 'credential_id,exchange_trade_id,symbol'
             AND i.non_unique = 1
             AND i.prefix_columns = 0
             AND i.index_type = 'BTREE'
             AND i.is_visible = 'YES' THEN 'OK'
        ELSE 'BLOCK_INDEX_DEFINITION'
    END AS status
FROM (SELECT 'idx_quant_financial_event_trade' AS index_name) expected
LEFT JOIN (
    SELECT index_name, GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') AS columns_in_order,
           SUM(sub_part IS NOT NULL) AS prefix_columns,
           MAX(non_unique) AS non_unique,
           MAX(index_type) AS index_type,
           MAX(is_visible) AS is_visible
    FROM information_schema.statistics
    WHERE table_schema = DATABASE()
      AND table_name = 'quant_financial_event'
      AND index_name = 'idx_quant_financial_event_trade'
    GROUP BY index_name
) i ON i.index_name = expected.index_name;

SELECT
    'MIGRATION_STATE' AS check_name,
    CONCAT(
        'engine=', COALESCE(t.engine, 'MISSING'),
        ';column=', COALESCE(c.column_type, 'MISSING'),
        ';nullable=', COALESCE(c.is_nullable, 'MISSING'),
        ';column_default=', COALESCE(CAST(c.column_default AS CHAR), 'NULL'),
        ';index=', COALESCE(i.columns_in_order, 'MISSING'),
        ';index_prefix_columns=', COALESCE(CAST(i.prefix_columns AS CHAR), 'MISSING'),
        ';index_type=', COALESCE(i.index_type, 'MISSING'),
        ';index_visible=', COALESCE(i.is_visible, 'MISSING')
    ) AS current_value,
    CASE
        WHEN t.engine IS NULL OR t.engine <> 'InnoDB' THEN 'BLOCK_TABLE_ENGINE'
        WHEN c.column_name IS NULL AND i.index_name IS NULL THEN 'READY_TO_MIGRATE'
        WHEN c.data_type = 'bigint' AND c.is_nullable = 'YES' AND c.column_type NOT LIKE '%unsigned%'
             AND c.column_default IS NULL
             AND i.columns_in_order = 'credential_id,exchange_trade_id,symbol'
             AND i.non_unique = 1
             AND i.prefix_columns = 0
             AND i.index_type = 'BTREE'
             AND i.is_visible = 'YES' THEN 'ALREADY_MIGRATED'
        ELSE 'BLOCK_PARTIAL_OR_INVALID_STATE'
    END AS status
FROM (SELECT 'quant_financial_event' AS table_name) expected
LEFT JOIN information_schema.tables t
    ON t.table_schema = DATABASE()
   AND t.table_name = expected.table_name
LEFT JOIN information_schema.columns c
    ON c.table_schema = DATABASE()
   AND c.table_name = expected.table_name
   AND c.column_name = 'exchange_trade_id'
LEFT JOIN (
    SELECT index_name, GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') AS columns_in_order,
           SUM(sub_part IS NOT NULL) AS prefix_columns,
           MAX(non_unique) AS non_unique,
           MAX(index_type) AS index_type,
           MAX(is_visible) AS is_visible
    FROM information_schema.statistics
    WHERE table_schema = DATABASE()
      AND table_name = 'quant_financial_event'
      AND index_name = 'idx_quant_financial_event_trade'
    GROUP BY index_name
) i ON i.index_name = 'idx_quant_financial_event_trade';

SELECT
    'TABLE_SIZE' AS check_name,
    CONCAT(
        'estimated_rows=', COALESCE(t.table_rows, 0),
        ';data_mb=', ROUND(COALESCE(t.data_length, 0) / 1024 / 1024, 2),
        ';index_mb=', ROUND(COALESCE(t.index_length, 0) / 1024 / 1024, 2)
    ) AS current_value,
    'REVIEW' AS status
FROM (SELECT 'quant_financial_event' AS table_name) expected
LEFT JOIN information_schema.tables t
    ON t.table_schema = DATABASE()
   AND t.table_name = expected.table_name;

SELECT
    'PENDING_METADATA_LOCKS' AS check_name,
    CAST(COUNT(*) AS CHAR) AS current_value,
    CASE WHEN COUNT(*) = 0 THEN 'OK' ELSE 'BLOCK_PENDING_METADATA_LOCKS' END AS status
FROM performance_schema.metadata_locks
WHERE object_type = 'TABLE'
  AND object_schema = DATABASE()
  AND object_name = 'quant_financial_event'
  AND lock_status = 'PENDING';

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
