-- 本地策略持仓退出必须持久化预期数量，进程重启后才能核实成交是否与原动作完全一致。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_dual_hedge_pending_exit_quantity$
CREATE PROCEDURE migrate_dual_hedge_pending_exit_quantity()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_position_state'
          AND column_name = 'pending_target_quantity'
    ) THEN
        ALTER TABLE quant_strategy_position_state
            ADD COLUMN pending_target_quantity decimal(32,16) DEFAULT NULL
                COMMENT '待确认本地平仓动作的目标数量'
                AFTER pending_order_time;
    END IF;
END$
CALL migrate_dual_hedge_pending_exit_quantity()$
DROP PROCEDURE migrate_dual_hedge_pending_exit_quantity$
DELIMITER ;
