-- Keep the order-scoped fill lookup narrow when position binding uses a locking read.
-- Existing equivalent left-prefix indexes are reused; conflicting named indexes fail closed.
DELIMITER $$
DROP PROCEDURE IF EXISTS migrate_strategy_fill_order_lookup_index_v1$$
CREATE PROCEDURE migrate_strategy_fill_order_lookup_index_v1()
BEGIN
    DECLARE v_engine VARCHAR(32);
    DECLARE v_columns_valid INT DEFAULT 0;
    DECLARE v_named_index_count INT DEFAULT 0;
    DECLARE v_named_index_valid INT DEFAULT 0;
    DECLARE v_equivalent_index_count INT DEFAULT 0;

    SELECT ENGINE INTO v_engine
    FROM information_schema.TABLES
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_strategy_fill_allocation';

    IF v_engine IS NULL OR v_engine <> 'InnoDB' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'quant_strategy_fill_allocation must exist and use InnoDB';
    END IF;

    SELECT COUNT(*) INTO v_columns_valid
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_strategy_fill_allocation'
      AND (
          (COLUMN_NAME = 'credential_id' AND COLUMN_TYPE = 'bigint' AND IS_NULLABLE = 'NO')
          OR (COLUMN_NAME = 'symbol' AND COLUMN_TYPE = 'varchar(32)' AND IS_NULLABLE = 'NO')
          OR (COLUMN_NAME = 'exchange_order_id' AND COLUMN_TYPE = 'bigint' AND IS_NULLABLE = 'NO')
      );

    IF v_columns_valid <> 3 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'quant_strategy_fill_allocation order identity columns do not match the expected contract';
    END IF;

    SELECT COUNT(*) INTO v_named_index_count
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_strategy_fill_allocation'
      AND INDEX_NAME = 'ix_strategy_fill_order';

    IF v_named_index_count > 0 THEN
        SELECT COUNT(*) INTO v_named_index_valid
        FROM (
            SELECT MAX(NON_UNIQUE) AS NON_UNIQUE,
                   GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
                   MAX(INDEX_TYPE) AS INDEX_TYPE,
                   MAX(IS_VISIBLE) AS IS_VISIBLE,
                   SUM(SUB_PART IS NOT NULL) AS PREFIX_COLUMNS
            FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'quant_strategy_fill_allocation'
              AND INDEX_NAME = 'ix_strategy_fill_order'
        ) current_index
        WHERE NON_UNIQUE = 1
          AND INDEX_COLUMNS = 'credential_id,symbol,exchange_order_id'
          AND INDEX_TYPE = 'BTREE'
          AND IS_VISIBLE = 'YES'
          AND PREFIX_COLUMNS = 0;

        IF v_named_index_valid <> 1 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'ix_strategy_fill_order exists but does not match the exact lookup index contract';
        END IF;
    ELSE
        SELECT COUNT(*) INTO v_equivalent_index_count
        FROM (
            SELECT INDEX_NAME,
                   GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
                   MAX(INDEX_TYPE) AS INDEX_TYPE,
                   MAX(IS_VISIBLE) AS IS_VISIBLE,
                   SUM(SUB_PART IS NOT NULL) AS PREFIX_COLUMNS
            FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'quant_strategy_fill_allocation'
              AND NON_UNIQUE = 1
            GROUP BY INDEX_NAME
        ) existing_indexes
        WHERE (INDEX_COLUMNS = 'credential_id,symbol,exchange_order_id'
               OR INDEX_COLUMNS LIKE 'credential_id,symbol,exchange_order_id,%')
          AND INDEX_TYPE = 'BTREE'
          AND IS_VISIBLE = 'YES'
          AND PREFIX_COLUMNS = 0;

        IF v_equivalent_index_count = 0 THEN
            ALTER TABLE quant_strategy_fill_allocation
                ADD INDEX ix_strategy_fill_order (credential_id, symbol, exchange_order_id);
        END IF;
    END IF;
END$$
CALL migrate_strategy_fill_order_lookup_index_v1()$$
DROP PROCEDURE migrate_strategy_fill_order_lookup_index_v1$$
DELIMITER ;
