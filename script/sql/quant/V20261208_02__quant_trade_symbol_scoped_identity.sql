-- Binance Futures trade IDs are scoped by symbol. Keep the main ledger identity
-- consistent with the raw-fill journal and strategy allocation ledgers.
-- The migration is guarded and re-runnable: only the exact legacy global index may
-- be replaced; an exact target index is treated as already migrated.

DELIMITER $$
DROP PROCEDURE IF EXISTS migrate_quant_trade_symbol_scoped_identity_v1$$
CREATE PROCEDURE migrate_quant_trade_symbol_scoped_identity_v1()
BEGIN
    DECLARE v_engine VARCHAR(32);
    DECLARE v_identity_columns_valid INT DEFAULT 0;
    DECLARE v_named_index_count INT DEFAULT 0;
    DECLARE v_legacy_index_valid INT DEFAULT 0;
    DECLARE v_target_index_valid INT DEFAULT 0;
    DECLARE v_other_global_index_count INT DEFAULT 0;
    DECLARE v_other_symbol_index_count INT DEFAULT 0;
    DECLARE v_duplicate_count BIGINT DEFAULT 0;

    SELECT ENGINE INTO v_engine
    FROM information_schema.TABLES
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_trade';

    IF v_engine IS NULL OR v_engine <> 'InnoDB' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'quant_trade must exist and use InnoDB';
    END IF;

    SELECT COUNT(*) INTO v_identity_columns_valid
    FROM (
        SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
        FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'quant_trade'
          AND COLUMN_NAME IN ('credential_id', 'symbol', 'exchange_trade_id')
    ) identity_columns
    WHERE (COLUMN_NAME = 'credential_id'
           AND COLUMN_TYPE = 'bigint'
           AND IS_NULLABLE = 'NO'
           AND COLUMN_DEFAULT IS NULL)
       OR (COLUMN_NAME = 'symbol'
           AND COLUMN_TYPE = 'varchar(32)'
           AND IS_NULLABLE = 'NO'
           AND COLUMN_DEFAULT IS NULL)
       OR (COLUMN_NAME = 'exchange_trade_id'
           AND COLUMN_TYPE = 'bigint'
           AND IS_NULLABLE = 'NO'
           AND COLUMN_DEFAULT IS NULL);

    IF v_identity_columns_valid <> 3 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'quant_trade identity columns do not match the authoritative NOT NULL type/default contract';
    END IF;

    SELECT COUNT(*) INTO v_named_index_count
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_trade'
      AND INDEX_NAME = 'uk_quant_trade';

    IF v_named_index_count > 0 THEN
        SELECT COUNT(*) INTO v_legacy_index_valid
        FROM (
            SELECT INDEX_NAME,
                   MAX(NON_UNIQUE) AS NON_UNIQUE,
                   GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
                   MAX(INDEX_TYPE) AS INDEX_TYPE,
                   MAX(IS_VISIBLE) AS IS_VISIBLE,
                   SUM(SUB_PART IS NOT NULL) AS PREFIX_COLUMNS
            FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'quant_trade'
              AND INDEX_NAME = 'uk_quant_trade'
            GROUP BY INDEX_NAME
        ) current_index
        WHERE NON_UNIQUE = 0
          AND INDEX_COLUMNS = 'credential_id,exchange_trade_id'
          AND INDEX_TYPE = 'BTREE'
          AND IS_VISIBLE = 'YES'
          AND PREFIX_COLUMNS = 0;

        SELECT COUNT(*) INTO v_target_index_valid
        FROM (
            SELECT INDEX_NAME,
                   MAX(NON_UNIQUE) AS NON_UNIQUE,
                   GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
                   MAX(INDEX_TYPE) AS INDEX_TYPE,
                   MAX(IS_VISIBLE) AS IS_VISIBLE,
                   SUM(SUB_PART IS NOT NULL) AS PREFIX_COLUMNS
            FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'quant_trade'
              AND INDEX_NAME = 'uk_quant_trade'
            GROUP BY INDEX_NAME
        ) current_index
        WHERE NON_UNIQUE = 0
          AND INDEX_COLUMNS = 'credential_id,symbol,exchange_trade_id'
          AND INDEX_TYPE = 'BTREE'
          AND IS_VISIBLE = 'YES'
          AND PREFIX_COLUMNS = 0;

        IF v_legacy_index_valid = 0 AND v_target_index_valid = 0 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'uk_quant_trade exists but does not match the exact legacy or target index contract';
        END IF;
    END IF;

    SELECT COUNT(*) INTO v_other_global_index_count
    FROM (
        SELECT INDEX_NAME,
               GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS
        FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'quant_trade'
          AND NON_UNIQUE = 0
        GROUP BY INDEX_NAME
    ) current_indexes
    WHERE INDEX_NAME <> 'uk_quant_trade'
      AND INDEX_COLUMNS IN (
          'credential_id,exchange_trade_id',
          'exchange_trade_id,credential_id'
      );

    IF v_other_global_index_count > 0 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Additional credential-wide trade-ID unique index exists; manual review required';
    END IF;

    SELECT COUNT(*) INTO v_other_symbol_index_count
    FROM (
        SELECT INDEX_NAME,
               GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS
        FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'quant_trade'
          AND NON_UNIQUE = 0
        GROUP BY INDEX_NAME
    ) current_indexes
    WHERE INDEX_NAME <> 'uk_quant_trade'
      AND INDEX_COLUMNS IN (
          'credential_id,symbol,exchange_trade_id',
          'credential_id,exchange_trade_id,symbol',
          'symbol,credential_id,exchange_trade_id',
          'symbol,exchange_trade_id,credential_id',
          'exchange_trade_id,credential_id,symbol',
          'exchange_trade_id,symbol,credential_id'
      );

    IF v_other_symbol_index_count > 0 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Additional symbol-scoped trade identity index exists; manual review required';
    END IF;

    IF v_target_index_valid = 0 THEN
        IF v_legacy_index_valid = 0 THEN
            SELECT COUNT(*) INTO v_duplicate_count
            FROM (
                SELECT credential_id, symbol, exchange_trade_id
                FROM quant_trade
                GROUP BY credential_id, symbol, exchange_trade_id
                HAVING COUNT(*) > 1
                LIMIT 1
            ) duplicates_found;

            IF v_duplicate_count > 0 THEN
                SIGNAL SQLSTATE '45000'
                    SET MESSAGE_TEXT = 'Duplicate symbol-scoped trade identities exist; migration blocked';
            END IF;

            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'Exact legacy uk_quant_trade index is missing; migration blocked';
        END IF;

        ALTER TABLE quant_trade
            DROP INDEX uk_quant_trade,
            ADD UNIQUE INDEX uk_quant_trade (credential_id, symbol, exchange_trade_id);
    END IF;
END$$
CALL migrate_quant_trade_symbol_scoped_identity_v1()$$
DROP PROCEDURE migrate_quant_trade_symbol_scoped_identity_v1$$
DELIMITER ;
