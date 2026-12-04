-- 双开信号必须持久化触发时的价格和事件时间，供后续恢复流程核验。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_dual_hedge_signal_execution_snapshot$
CREATE PROCEDURE migrate_dual_hedge_signal_execution_snapshot()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Dual hedge signal snapshot migration blocked: quant_strategy_hedge_round does not exist';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_hedge_round'
          AND column_name = 'reference_price'
    ) THEN
        ALTER TABLE quant_strategy_hedge_round
            ADD COLUMN reference_price decimal(32,16) DEFAULT NULL
                COMMENT '触发信号时的15m收盘价，用于数量计算与执行参考';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_hedge_round'
          AND column_name = 'signal_event_time'
    ) THEN
        ALTER TABLE quant_strategy_hedge_round
            ADD COLUMN signal_event_time datetime(3) DEFAULT NULL
                COMMENT '触发信号的交易所事件时间，用于过期校验';
    END IF;

    ALTER TABLE quant_strategy_hedge_round
        MODIFY COLUMN status varchar(24) NOT NULL
            COMMENT '轮次状态：SIGNAL_READY/OPENING/DEGRADED/OPEN/CLOSING/CLOSED/ABORTED';
END$
CALL migrate_dual_hedge_signal_execution_snapshot()$
DROP PROCEDURE migrate_dual_hedge_signal_execution_snapshot$
DELIMITER ;
