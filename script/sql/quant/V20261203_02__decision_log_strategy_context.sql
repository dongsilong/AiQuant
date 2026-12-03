-- 为统一决策日志保留策略专属的结构化上下文，不新增数据表。
DELIMITER $
DROP PROCEDURE IF EXISTS add_trade_decision_log_strategy_context$
CREATE PROCEDURE add_trade_decision_log_strategy_context()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'quant_trade_decision_log'
          AND column_name = 'strategy_context'
    ) THEN
        ALTER TABLE quant_trade_decision_log
            ADD COLUMN strategy_context JSON NULL
                COMMENT '策略扩展上下文JSON，不包含凭证敏感信息'
                AFTER reason;
    END IF;
END$
CALL add_trade_decision_log_strategy_context()$
DROP PROCEDURE add_trade_decision_log_strategy_context$
DELIMITER ;
