-- 双向持仓状态扩展：旧策略统一保留 SINGLE 语义，不改变旧持仓周期和收益字段。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_dual_hedge_position_state$
CREATE PROCEDURE migrate_dual_hedge_position_state()
BEGIN
    DECLARE v_index_columns varchar(512);
    DECLARE v_index_non_unique int;
    DECLARE v_index_prefix_count int;
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_position_state'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Dual hedge state migration blocked: quant_strategy_position_state does not exist';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state' AND column_name='leg_key') THEN
        ALTER TABLE quant_strategy_position_state
            ADD COLUMN leg_key varchar(10) NOT NULL DEFAULT 'SINGLE' COMMENT '持仓腿：SINGLE/LONG/SHORT' AFTER instance_id;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state' AND column_name='strategy_cycle_key') THEN
        ALTER TABLE quant_strategy_position_state
            ADD COLUMN strategy_cycle_key varchar(36) NULL DEFAULT NULL COMMENT '策略级交易周期关联标识' AFTER leg_key;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state' AND column_name='position_cycle_key') THEN
        ALTER TABLE quant_strategy_position_state
            ADD COLUMN position_cycle_key varchar(36) NULL DEFAULT NULL COMMENT '不可变持仓周期标识' AFTER strategy_cycle_key;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state' AND column_name='entry_equity_snapshot') THEN
        ALTER TABLE quant_strategy_position_state
            ADD COLUMN entry_equity_snapshot decimal(32,16) NULL DEFAULT NULL COMMENT '开仓前账户总权益快照' AFTER initial_margin;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state' AND column_name='realized_pnl') THEN
        ALTER TABLE quant_strategy_position_state
            ADD COLUMN realized_pnl decimal(32,16) NOT NULL DEFAULT 0 COMMENT '当前持仓腿已实现盈亏累计' AFTER entry_equity_snapshot;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state' AND column_name='trailing_armed') THEN
        ALTER TABLE quant_strategy_position_state
            ADD COLUMN trailing_armed char(1) NOT NULL DEFAULT '0' COMMENT '移动止盈是否已武装' AFTER first_take_profit_triggered;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state' AND column_name='trailing_stop_roi') THEN
        ALTER TABLE quant_strategy_position_state
            ADD COLUMN trailing_stop_roi decimal(32,16) NULL DEFAULT NULL COMMENT '当前移动止盈线ROI' AFTER trailing_armed;
    END IF;

    UPDATE quant_strategy_position_state SET leg_key='SINGLE' WHERE leg_key IS NULL OR leg_key='';

    IF EXISTS (
        SELECT 1 FROM quant_strategy_position_state
        GROUP BY instance_id, leg_key HAVING COUNT(*) > 1
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Dual hedge state migration blocked: duplicate (instance_id, leg_key) rows exist';
    END IF;

    IF EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
          AND index_name='uk_quant_strategy_position_state_instance'
    ) THEN
        SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ','), MIN(non_unique), SUM(sub_part IS NOT NULL)
          INTO v_index_columns, v_index_non_unique, v_index_prefix_count
        FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
          AND index_name='uk_quant_strategy_position_state_instance';
        IF v_index_columns <> 'instance_id' OR v_index_non_unique <> 0 OR v_index_prefix_count <> 0 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'Dual hedge state migration blocked: unexpected definition for uk_quant_strategy_position_state_instance';
        END IF;
        ALTER TABLE quant_strategy_position_state DROP INDEX uk_quant_strategy_position_state_instance;
    END IF;

    IF EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
          AND index_name='uk_quant_strategy_position_state_instance_leg'
    ) THEN
        SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ','), MIN(non_unique)
          INTO v_index_columns, v_index_non_unique
        FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
          AND index_name='uk_quant_strategy_position_state_instance_leg';
        IF v_index_columns <> 'instance_id,leg_key' OR v_index_non_unique <> 0 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'Dual hedge state migration blocked: unexpected definition for uk_quant_strategy_position_state_instance_leg';
        END IF;
    ELSE
        ALTER TABLE quant_strategy_position_state
            ADD UNIQUE INDEX uk_quant_strategy_position_state_instance_leg (instance_id, leg_key);
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state'
          AND index_name='idx_quant_strategy_position_state_cycle'
    ) THEN
        ALTER TABLE quant_strategy_position_state
            ADD INDEX idx_quant_strategy_position_state_cycle (strategy_cycle_key);
    END IF;
END$
CALL migrate_dual_hedge_position_state()$
DROP PROCEDURE migrate_dual_hedge_position_state$
DELIMITER ;
