-- 策略成交投影水位复用策略实例表，不新增独立游标表。
-- 水位仅表示该实例所属交易对的成交事实已连续核算到的位置；
-- 只有成交归属、库存更新均成功后，业务事务才能推进水位。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_strategy_instance_fill_projection_cursor$
CREATE PROCEDURE migrate_strategy_instance_fill_projection_cursor()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Strategy fill projection migration blocked: quant_strategy_instance does not exist';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'fill_projection_trade_time'
    ) THEN
        ALTER TABLE quant_strategy_instance
            ADD COLUMN fill_projection_trade_time datetime(3) NULL DEFAULT NULL
                COMMENT '策略成交投影连续水位时间（UTC）';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'fill_projection_trade_id'
    ) THEN
        ALTER TABLE quant_strategy_instance
            ADD COLUMN fill_projection_trade_id bigint NULL DEFAULT NULL
                COMMENT '策略成交投影同时间边界最后成交ID';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'fill_projection_status'
    ) THEN
        ALTER TABLE quant_strategy_instance
            ADD COLUMN fill_projection_status varchar(16) NOT NULL DEFAULT 'PENDING'
                COMMENT '策略成交投影状态：PENDING/READY/BLOCKED/REBUILDING';
    END IF;
END$
CALL migrate_strategy_instance_fill_projection_cursor()$
DROP PROCEDURE migrate_strategy_instance_fill_projection_cursor$
DELIMITER ;
