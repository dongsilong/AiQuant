-- V8 replacement: persist local protection-intent creation time.
-- Historical creation times cannot be reconstructed safely; existing rows remain NULL.
-- Re-runnable: add the column only when absent, and fail closed on an incompatible definition.

DELIMITER $$

DROP PROCEDURE IF EXISTS migrate_quant_protection_intent_created_at_v1$$
CREATE PROCEDURE migrate_quant_protection_intent_created_at_v1()
BEGIN
    DECLARE v_table_count INT DEFAULT 0;
    DECLARE v_column_count INT DEFAULT 0;
    DECLARE v_column_valid INT DEFAULT 0;

    SELECT COUNT(*) INTO v_table_count
    FROM information_schema.tables
    WHERE table_schema = DATABASE()
      AND table_name = 'quant_protection_order'
      AND table_type = 'BASE TABLE';

    IF v_table_count <> 1 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'quant_protection_order table is missing';
    END IF;

    SELECT COUNT(*) INTO v_column_count
    FROM information_schema.columns
    WHERE table_schema = DATABASE()
      AND table_name = 'quant_protection_order'
      AND column_name = 'created_at_epoch_ms';

    IF v_column_count = 0 THEN
        ALTER TABLE quant_protection_order
            ADD COLUMN created_at_epoch_ms BIGINT NULL DEFAULT NULL
                COMMENT '本地保护意图创建时间(epoch毫秒)，历史未知保持NULL'
                AFTER client_order_id;
    ELSE
        SELECT COUNT(*) INTO v_column_valid
        FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'quant_protection_order'
          AND column_name = 'created_at_epoch_ms'
          AND column_type = 'bigint'
          AND is_nullable = 'YES'
          AND column_default IS NULL;

        IF v_column_valid <> 1 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'quant_protection_order.created_at_epoch_ms has an incompatible definition';
        END IF;
    END IF;
END$$

CALL migrate_quant_protection_intent_created_at_v1()$$
DROP PROCEDURE migrate_quant_protection_intent_created_at_v1$$

DELIMITER ;
