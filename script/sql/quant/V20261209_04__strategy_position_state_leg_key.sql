-- 为策略持仓运行状态增加明确的持仓腿身份。
-- 历史记录全部归入 SINGLE；不根据 direction 推断 LONG/SHORT。
DELIMITER $$

DROP PROCEDURE IF EXISTS migrate_quant_strategy_position_state_leg_key_v1$$
CREATE PROCEDURE migrate_quant_strategy_position_state_leg_key_v1()
BEGIN
    DECLARE v_table_count INT DEFAULT 0;
    DECLARE v_column_count INT DEFAULT 0;
    DECLARE v_column_type VARCHAR(64);
    DECLARE v_index_columns VARCHAR(512);
    DECLARE v_index_non_unique INT;
    DECLARE v_duplicate_groups BIGINT DEFAULT 0;

    SELECT COUNT(*) INTO v_table_count
    FROM information_schema.tables
    WHERE table_schema=DATABASE()
      AND table_name='quant_strategy_position_state'
      AND table_type='BASE TABLE';

    IF v_table_count <> 1 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT='quant_strategy_position_state table is missing';
    END IF;

    SELECT COUNT(*), MAX(column_type)
      INTO v_column_count, v_column_type
    FROM information_schema.columns
    WHERE table_schema=DATABASE()
      AND table_name='quant_strategy_position_state'
      AND column_name='leg_key';

    IF v_column_count = 0 THEN
        ALTER TABLE quant_strategy_position_state
            ADD COLUMN leg_key VARCHAR(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci
                NOT NULL DEFAULT 'SINGLE'
                COMMENT '持仓腿身份：SINGLE/LONG/SHORT'
                AFTER instance_id;
    ELSEIF v_column_type <> 'varchar(8)' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT='quant_strategy_position_state.leg_key has an incompatible type';
    END IF;

    UPDATE quant_strategy_position_state
    SET leg_key='SINGLE'
    WHERE leg_key IS NULL OR leg_key='';

    IF EXISTS (
        SELECT 1 FROM quant_strategy_position_state
        WHERE leg_key NOT IN ('SINGLE','LONG','SHORT')
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT='quant_strategy_position_state contains an unsupported leg_key';
    END IF;

    ALTER TABLE quant_strategy_position_state
        MODIFY COLUMN leg_key VARCHAR(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci
            NOT NULL DEFAULT 'SINGLE'
            COMMENT '持仓腿身份：SINGLE/LONG/SHORT';

    SELECT COUNT(*) INTO v_duplicate_groups
    FROM (
        SELECT instance_id, leg_key
        FROM quant_strategy_position_state
        GROUP BY instance_id, leg_key
        HAVING COUNT(*) > 1
    ) duplicate_rows;

    IF v_duplicate_groups <> 0 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT='quant_strategy_position_state has duplicate instance_id and leg_key rows';
    END IF;

    IF EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE()
          AND table_name='quant_strategy_position_state'
          AND index_name='uk_quant_strategy_position_state_instance'
    ) THEN
        SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ','),
               MIN(non_unique)
          INTO v_index_columns, v_index_non_unique
        FROM information_schema.statistics
        WHERE table_schema=DATABASE()
          AND table_name='quant_strategy_position_state'
          AND index_name='uk_quant_strategy_position_state_instance';

        IF v_index_columns <> 'instance_id' OR v_index_non_unique <> 0 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT='unexpected definition for uk_quant_strategy_position_state_instance';
        END IF;
        ALTER TABLE quant_strategy_position_state
            DROP INDEX uk_quant_strategy_position_state_instance;
    END IF;

    IF EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE()
          AND table_name='quant_strategy_position_state'
          AND index_name='uk_quant_strategy_position_state_instance_leg'
    ) THEN
        SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ','),
               MIN(non_unique)
          INTO v_index_columns, v_index_non_unique
        FROM information_schema.statistics
        WHERE table_schema=DATABASE()
          AND table_name='quant_strategy_position_state'
          AND index_name='uk_quant_strategy_position_state_instance_leg';

        IF v_index_columns <> 'instance_id,leg_key' OR v_index_non_unique <> 0 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT='unexpected definition for uk_quant_strategy_position_state_instance_leg';
        END IF;
    ELSE
        ALTER TABLE quant_strategy_position_state
            ADD UNIQUE INDEX uk_quant_strategy_position_state_instance_leg(instance_id, leg_key);
    END IF;
END$$

CALL migrate_quant_strategy_position_state_leg_key_v1()$$
DROP PROCEDURE migrate_quant_strategy_position_state_leg_key_v1$$

DELIMITER ;
