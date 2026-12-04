-- 持久化双开实时斜率的原始参考开盘价，供派发延迟后的行情复核使用。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_dual_hedge_reference_open_price$
CREATE PROCEDURE migrate_dual_hedge_reference_open_price()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_hedge_round'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Dual hedge reference open price migration blocked: quant_strategy_hedge_round does not exist';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_hedge_round'
          AND column_name = 'reference_open_price'
    ) THEN
        ALTER TABLE quant_strategy_hedge_round
            ADD COLUMN reference_open_price decimal(32,16) DEFAULT NULL
                COMMENT '入场斜率计算使用的上一根已收盘15m K线开盘参考价';
    END IF;
END$
CALL migrate_dual_hedge_reference_open_price()$
DROP PROCEDURE migrate_dual_hedge_reference_open_price$
DELIMITER ;
