-- 新建策略实例必须保留可信创建时间，成交历史 Bootstrap 才能证明覆盖完整生命周期。
-- 旧实例不回填猜测时间；NULL 表示历史起点不可证明，投影必须保持阻断。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_strategy_instance_created_at$
CREATE PROCEDURE migrate_strategy_instance_created_at()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Strategy instance creation-time migration blocked: quant_strategy_instance does not exist';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'created_at'
    ) THEN
        ALTER TABLE quant_strategy_instance
            ADD COLUMN created_at DATETIME(3) NULL DEFAULT NULL
                COMMENT '策略实例创建时间（UTC）；NULL 表示旧实例创建边界不可证明';
    END IF;
END$
CALL migrate_strategy_instance_created_at()$
DROP PROCEDURE migrate_strategy_instance_created_at$
DELIMITER ;
