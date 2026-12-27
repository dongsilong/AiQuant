-- Preserve the exact contiguous UTC interval represented by each fill-history cursor.
-- Existing end-only cursors are backfilled to a zero-width proof; older history is not inferred.
DELIMITER $$
DROP PROCEDURE IF EXISTS migrate_strategy_fill_sync_cursor_interval_v1$$
CREATE PROCEDURE migrate_strategy_fill_sync_cursor_interval_v1()
BEGIN
    DECLARE v_engine VARCHAR(32);
    DECLARE v_table_count INT DEFAULT 0;
    DECLARE v_to_contract INT DEFAULT 0;
    DECLARE v_from_count INT DEFAULT 0;
    DECLARE v_from_contract INT DEFAULT 0;

    SELECT COUNT(*), MAX(ENGINE) INTO v_table_count, v_engine
    FROM information_schema.TABLES
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_strategy_fill_sync_cursor';

    IF v_table_count <> 1 OR v_engine <> 'InnoDB' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'quant_strategy_fill_sync_cursor must exist and use InnoDB';
    END IF;

    SELECT COUNT(*) INTO v_to_contract
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_strategy_fill_sync_cursor'
      AND COLUMN_NAME = 'last_complete_to'
      AND DATA_TYPE = 'datetime'
      AND DATETIME_PRECISION = 3
      AND IS_NULLABLE = 'NO';

    IF v_to_contract <> 1 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'last_complete_to must be NOT NULL DATETIME(3)';
    END IF;

    SELECT COUNT(*) INTO v_from_count
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_strategy_fill_sync_cursor'
      AND COLUMN_NAME = 'last_complete_from';

    IF v_from_count = 0 THEN
        ALTER TABLE quant_strategy_fill_sync_cursor
            ADD COLUMN last_complete_from DATETIME(3) NULL
                COMMENT '连续完整采集区间UTC起点（旧游标保守回填为原结束时间）'
                AFTER symbol;
    ELSE
        SELECT COUNT(*) INTO v_from_contract
        FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'quant_strategy_fill_sync_cursor'
          AND COLUMN_NAME = 'last_complete_from'
          AND DATA_TYPE = 'datetime'
          AND DATETIME_PRECISION = 3;

        IF v_from_contract <> 1 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'last_complete_from must be DATETIME(3)';
        END IF;
    END IF;

    UPDATE quant_strategy_fill_sync_cursor
    SET last_complete_from = last_complete_to
    WHERE last_complete_from IS NULL;

    ALTER TABLE quant_strategy_fill_sync_cursor
        MODIFY COLUMN last_complete_from DATETIME(3) NOT NULL
            COMMENT '连续完整采集区间UTC起点（旧游标保守回填为原结束时间）';
END$$
CALL migrate_strategy_fill_sync_cursor_interval_v1()$$
DROP PROCEDURE migrate_strategy_fill_sync_cursor_interval_v1$$
DELIMITER ;
