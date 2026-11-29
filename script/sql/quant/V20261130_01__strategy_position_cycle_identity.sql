-- 持仓投影必须保留发单前冻结的 position_cycle_key，不能仅依赖本地自增 cycle_id。
-- 现存历史周期保持 NULL；不根据时间、方向或实例信息猜测其周期归属。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_strategy_position_cycle_identity$
CREATE PROCEDURE migrate_strategy_position_cycle_identity()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_position_cycle'
    ) OR NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_position_fill_event'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Position-cycle identity migration blocked: opt-in strategy position projection tables do not exist';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_position_cycle'
          AND column_name = 'position_cycle_key'
    ) THEN
        ALTER TABLE quant_strategy_position_cycle
            ADD COLUMN position_cycle_key varchar(36) NULL DEFAULT NULL
                COMMENT '来自不可变订单意图的持仓周期UUID';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_position_fill_event'
          AND column_name = 'position_cycle_key'
    ) THEN
        ALTER TABLE quant_strategy_position_fill_event
            ADD COLUMN position_cycle_key varchar(36) NULL DEFAULT NULL
                COMMENT '来自不可变订单意图的持仓周期UUID';
    END IF;
END$
CALL migrate_strategy_position_cycle_identity()$
DROP PROCEDURE migrate_strategy_position_cycle_identity$
DELIMITER ;
