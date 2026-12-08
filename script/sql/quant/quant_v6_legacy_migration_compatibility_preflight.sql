-- V6 legacy migration compatibility preflight (READ ONLY)
-- Compare an existing V5-era database with the structural effects of
-- quant_db_v6_migration.sql. This script performs no DDL or DML.
-- Run against the target database and review every BLOCK/REVIEW row before
-- designing or executing any compatibility migration.

SELECT 'quant_notification.idx_quant_notification_retry' AS check_item,
       CASE WHEN EXISTS (
           SELECT 1 FROM information_schema.statistics
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_notification'
             AND index_name = 'idx_quant_notification_retry'
             AND non_unique = 1
             AND index_type = 'BTREE'
             AND is_visible = 'YES'
           GROUP BY index_name
           HAVING SUM(sub_part IS NOT NULL) = 0
              AND GROUP_CONCAT(column_name ORDER BY seq_in_index) = 'channel,status,next_retry_at'
       ) THEN 'PASS' ELSE 'BLOCK_MISSING_OR_INCOMPATIBLE' END AS result,
       'Expected non-unique BTREE index (channel,status,next_retry_at)' AS expected
UNION ALL
SELECT 'quant_credential.api_key/secret_key/signature_type nullable',
       CASE WHEN (
           SELECT COUNT(*) FROM information_schema.columns
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_credential'
             AND ((column_name = 'api_key' AND data_type = 'varchar' AND character_maximum_length = 128 AND is_nullable = 'YES' AND column_default IS NULL)
               OR (column_name = 'secret_key' AND data_type = 'varchar' AND character_maximum_length = 512 AND is_nullable = 'YES' AND column_default IS NULL)
               OR (column_name = 'signature_type' AND data_type = 'varchar' AND character_maximum_length = 20 AND is_nullable = 'YES' AND column_default IS NULL))
       ) = 3 THEN 'PASS' ELSE 'BLOCK_MISSING_OR_NOT_NULLABLE' END,
       'All three credential columns must exist and be nullable'
UNION ALL
SELECT 'quant_strategy.stop_loss_ratio',
       CASE WHEN EXISTS (
           SELECT 1 FROM information_schema.columns
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_strategy'
             AND column_name = 'stop_loss_ratio'
             AND data_type = 'decimal'
             AND numeric_precision = 12
             AND numeric_scale = 6
             AND is_nullable = 'NO'
             AND CAST(column_default AS DECIMAL(12,6)) = 0.100000
       ) THEN 'PASS' ELSE 'BLOCK_MISSING_OR_INCOMPATIBLE' END,
       'DECIMAL(12,6) NOT NULL DEFAULT 0.100000'
UNION ALL
SELECT 'quant_strategy_entry_guard.uk_quant_strategy_entry',
       CASE WHEN EXISTS (
           SELECT 1 FROM information_schema.statistics
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_strategy_entry_guard'
             AND index_name = 'uk_quant_strategy_entry'
             AND non_unique = 0
             AND index_type = 'BTREE'
             AND is_visible = 'YES'
           GROUP BY index_name
           HAVING SUM(sub_part IS NOT NULL) = 0
              AND GROUP_CONCAT(column_name ORDER BY seq_in_index) = 'credential_id,symbol,kline_open_time'
       ) THEN 'PASS' ELSE 'BLOCK_MISSING_OR_INCOMPATIBLE' END,
       'Unique index (credential_id,symbol,kline_open_time)'
UNION ALL
SELECT 'quant_strategy_entry_guard.id auto_increment',
       CASE WHEN EXISTS (
           SELECT 1 FROM information_schema.columns
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_strategy_entry_guard'
             AND column_name = 'id'
             AND data_type = 'bigint'
             AND is_nullable = 'NO'
             AND extra LIKE '%auto_increment%'
       ) THEN 'PASS' ELSE 'BLOCK_MISSING_OR_INCOMPATIBLE' END,
       'BIGINT NOT NULL AUTO_INCREMENT'
UNION ALL
SELECT 'quant_order.strategy attribution',
       CASE WHEN (
           SELECT COUNT(*) FROM information_schema.columns
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_order'
             AND column_name IN ('strategy_id','strategy_instance_id')
             AND data_type = 'bigint'
             AND is_nullable = 'YES'
             AND column_default IS NULL
       ) = 2 AND EXISTS (
           SELECT 1 FROM information_schema.statistics
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_order'
             AND index_name = 'idx_quant_order_strategy_instance'
             AND non_unique = 1
             AND index_type = 'BTREE'
             AND is_visible = 'YES'
           GROUP BY index_name
           HAVING SUM(sub_part IS NOT NULL) = 0
              AND GROUP_CONCAT(column_name ORDER BY seq_in_index) = 'strategy_instance_id,created_at'
       ) THEN 'PASS' ELSE 'BLOCK_MISSING_OR_INCOMPATIBLE' END,
       'Nullable strategy_id/strategy_instance_id and index (strategy_instance_id,created_at)'
UNION ALL
SELECT 'quant_trade.strategy attribution',
       CASE WHEN (
           SELECT COUNT(*) FROM information_schema.columns
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_trade'
             AND column_name IN ('strategy_id','strategy_instance_id')
             AND data_type = 'bigint'
             AND is_nullable = 'YES'
             AND column_default IS NULL
       ) = 2 AND EXISTS (
           SELECT 1 FROM information_schema.statistics
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_trade'
             AND index_name = 'idx_quant_trade_strategy_instance'
             AND non_unique = 1
             AND index_type = 'BTREE'
             AND is_visible = 'YES'
           GROUP BY index_name
           HAVING SUM(sub_part IS NOT NULL) = 0
              AND GROUP_CONCAT(column_name ORDER BY seq_in_index) = 'strategy_instance_id,trade_time'
       ) THEN 'PASS' ELSE 'BLOCK_MISSING_OR_INCOMPATIBLE' END,
       'Nullable strategy_id/strategy_instance_id and index (strategy_instance_id,trade_time)'
UNION ALL
SELECT 'quant_execution_record.strategy attribution and status split',
       CASE WHEN (
           SELECT COUNT(*) FROM information_schema.columns
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_execution_record'
             AND ((column_name = 'strategy_id' AND data_type = 'bigint' AND is_nullable = 'YES' AND column_default IS NULL)
               OR (column_name = 'strategy_instance_id' AND data_type = 'bigint' AND is_nullable = 'YES' AND column_default IS NULL)
               OR (column_name = 'execution_status' AND data_type = 'varchar' AND character_maximum_length = 20 AND is_nullable = 'NO')
               OR (column_name = 'exchange_order_status' AND data_type = 'varchar' AND character_maximum_length = 30 AND is_nullable = 'YES' AND column_default IS NULL))
       ) = 4 AND NOT EXISTS (
           SELECT 1 FROM information_schema.columns
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_execution_record'
             AND column_name = 'status'
       ) AND EXISTS (
           SELECT 1 FROM information_schema.statistics
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_execution_record'
             AND index_name = 'idx_quant_execution_strategy_instance'
             AND non_unique = 1
             AND index_type = 'BTREE'
             AND is_visible = 'YES'
           GROUP BY index_name
           HAVING SUM(sub_part IS NOT NULL) = 0
              AND GROUP_CONCAT(column_name ORDER BY seq_in_index) = 'strategy_instance_id,created_at'
       ) THEN 'PASS' ELSE 'BLOCK_MISSING_OR_INCOMPATIBLE' END,
       'Strategy attribution, execution_status, exchange_order_status, no legacy status column, strategy index'
UNION ALL
SELECT 'quant_execution_record.idx_quant_execution_status',
       CASE WHEN EXISTS (
           SELECT 1 FROM information_schema.statistics
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_execution_record'
             AND index_name = 'idx_quant_execution_status'
             AND non_unique = 1
             AND index_type = 'BTREE'
             AND is_visible = 'YES'
           GROUP BY index_name
           HAVING SUM(sub_part IS NOT NULL) = 0
              AND GROUP_CONCAT(column_name ORDER BY seq_in_index) = 'execution_status,updated_at'
       ) THEN 'PASS' ELSE 'REVIEW_MISSING_OR_INCOMPATIBLE' END,
       'Non-unique visible BTREE index (execution_status,updated_at)'
UNION ALL
SELECT 'quant_execution_record.idx_quant_execution_pending',
       CASE WHEN EXISTS (
           SELECT 1 FROM information_schema.statistics
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_execution_record'
             AND index_name = 'idx_quant_execution_pending'
             AND non_unique = 1
             AND index_type = 'BTREE'
             AND is_visible = 'YES'
           GROUP BY index_name
           HAVING SUM(sub_part IS NOT NULL) = 0
              AND GROUP_CONCAT(column_name ORDER BY seq_in_index) = 'execution_status,created_at'
       ) THEN 'PASS' ELSE 'REVIEW_MISSING_OR_INCOMPATIBLE' END,
       'Non-unique visible BTREE index (execution_status,created_at)'
UNION ALL
SELECT 'quant_financial_event core structure',
       CASE WHEN (
           SELECT COUNT(*) FROM information_schema.columns
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_financial_event'
             AND column_name IN ('credential_id','strategy_id','strategy_instance_id','symbol','event_type','amount','asset','exchange_transaction_id','event_time','created_at')
       ) = 10 THEN 'PASS' ELSE 'BLOCK_TABLE_OR_COLUMNS_MISSING' END,
       'Core financial event table and V6-era attribution/fact columns must exist'
UNION ALL
SELECT 'quant_financial_event uniqueness contract',
       CASE WHEN EXISTS (
           SELECT 1 FROM information_schema.statistics
           WHERE table_schema = DATABASE()
             AND table_name = 'quant_financial_event'
             AND non_unique = 0
             AND index_name <> 'PRIMARY'
       ) THEN 'REVIEW_PRESENT' ELSE 'REVIEW_MISSING' END,
       'Inspect the actual unique identity; do not recreate the historical V6 unique key blindly'
UNION ALL
SELECT
    'quant_financial_event schema classification',
    CASE
        WHEN NOT EXISTS (
            SELECT 1 FROM information_schema.tables
            WHERE table_schema = DATABASE()
              AND table_name = 'quant_financial_event'
        ) THEN 'TABLE_ABSENT'
        WHEN (
            SELECT COUNT(*) FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND table_name = 'quant_financial_event'
              AND (
                  (column_name = 'id' AND data_type = 'bigint' AND is_nullable = 'NO')
               OR (column_name = 'credential_id' AND data_type = 'bigint' AND is_nullable = 'NO')
               OR (column_name = 'strategy_id' AND data_type = 'bigint' AND is_nullable = 'YES')
               OR (column_name = 'strategy_instance_id' AND data_type = 'bigint' AND is_nullable = 'YES')
               OR (column_name = 'symbol' AND data_type = 'varchar' AND character_maximum_length = 32 AND is_nullable = 'YES')
               OR (column_name = 'event_type' AND data_type = 'varchar' AND character_maximum_length = 40 AND is_nullable = 'NO')
               OR (column_name = 'amount' AND data_type = 'decimal' AND numeric_precision = 32 AND numeric_scale = 16 AND is_nullable = 'NO')
               OR (column_name = 'asset' AND data_type = 'varchar' AND character_maximum_length = 20 AND is_nullable = 'YES')
               OR (column_name = 'exchange_transaction_id' AND data_type = 'bigint' AND is_nullable = 'NO')
               OR (column_name = 'info' AND data_type = 'varchar' AND character_maximum_length = 500 AND is_nullable = 'YES')
               OR (column_name = 'event_time' AND data_type = 'datetime' AND is_nullable = 'NO')
               OR (column_name = 'created_at' AND data_type = 'datetime' AND is_nullable = 'NO')
              )
        ) = 12
        AND EXISTS (
            SELECT 1 FROM information_schema.statistics
            WHERE table_schema = DATABASE()
              AND table_name = 'quant_financial_event'
              AND non_unique = 0
            GROUP BY index_name
            HAVING GROUP_CONCAT(column_name ORDER BY seq_in_index) =
                   'credential_id,exchange_transaction_id,event_type'
               AND MAX(index_type) = 'BTREE'
               AND MAX(is_visible) = 'YES'
               AND SUM(sub_part IS NOT NULL) = 0
        ) THEN 'LEGACY_V6'
        WHEN (
            SELECT COUNT(*) FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND table_name = 'quant_financial_event'
              AND (
                  (column_name = 'id' AND data_type = 'bigint' AND is_nullable = 'NO')
               OR (column_name = 'credential_id' AND data_type = 'bigint' AND is_nullable = 'NO')
               OR (column_name = 'strategy_id' AND data_type = 'bigint' AND is_nullable = 'YES')
               OR (column_name = 'strategy_instance_id' AND data_type = 'bigint' AND is_nullable = 'YES')
               OR (column_name = 'symbol' AND data_type = 'varchar' AND character_maximum_length = 32 AND is_nullable = 'YES')
               OR (column_name = 'event_type' AND data_type = 'varchar' AND character_maximum_length = 40 AND is_nullable = 'NO')
               OR (column_name = 'amount' AND data_type = 'decimal' AND numeric_precision = 20 AND numeric_scale = 8 AND is_nullable = 'NO')
               OR (column_name = 'asset' AND data_type = 'varchar' AND character_maximum_length = 20 AND is_nullable = 'YES')
               OR (column_name = 'exchange_transaction_id' AND data_type = 'bigint' AND is_nullable = 'NO')
               OR (column_name = 'exchange_trade_id' AND data_type = 'bigint' AND is_nullable = 'YES' AND column_default IS NULL)
               OR (column_name = 'info' AND data_type = 'varchar' AND character_maximum_length = 500 AND is_nullable = 'YES')
               OR (column_name = 'event_time' AND data_type = 'datetime' AND is_nullable = 'NO')
               OR (column_name = 'created_at' AND data_type = 'datetime' AND is_nullable = 'NO')
               OR (column_name = 'event_identity_key' AND data_type = 'varchar' AND character_maximum_length = 160 AND is_nullable = 'NO')
              )
        ) = 14
        AND EXISTS (
            SELECT 1 FROM information_schema.statistics
            WHERE table_schema = DATABASE()
              AND table_name = 'quant_financial_event'
              AND non_unique = 0
            GROUP BY index_name
            HAVING GROUP_CONCAT(column_name ORDER BY seq_in_index) =
                   'credential_id,event_identity_key'
               AND MAX(index_type) = 'BTREE'
               AND MAX(is_visible) = 'YES'
               AND SUM(sub_part IS NOT NULL) = 0
        ) THEN 'CURRENT_SCHEMA'
        ELSE 'INTERMEDIATE_OR_INCOMPATIBLE'
    END,
    'Classifies exact V6 legacy/current structures; absence and all mixed or incompatible states require separate handling'
ORDER BY check_item;
