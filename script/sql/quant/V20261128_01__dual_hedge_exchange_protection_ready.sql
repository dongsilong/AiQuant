-- 持仓腿的交易所保护委托确认状态与持仓状态分开记录，避免未挂保护时误认为可以继续自动管理。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_dual_hedge_exchange_protection_ready$
CREATE PROCEDURE migrate_dual_hedge_exchange_protection_ready()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_position_state'
          AND column_name = 'exchange_protection_ready'
    ) THEN
        ALTER TABLE quant_strategy_position_state
            ADD COLUMN exchange_protection_ready tinyint(1) NOT NULL DEFAULT 0
                COMMENT '持仓腿 Binance 硬止损、首次止盈和回本保护是否已确认生效'
                AFTER unsafe_recovery;
    END IF;
END$
CALL migrate_dual_hedge_exchange_protection_ready()$
DROP PROCEDURE migrate_dual_hedge_exchange_protection_ready$
DELIMITER ;
