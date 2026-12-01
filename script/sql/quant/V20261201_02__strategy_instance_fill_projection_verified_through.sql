-- READY 必须能证明完整成交历史覆盖到哪个固定 UTC 上界。
-- 该字段与投影状态、最后成交水位一起保存在策略实例表，不新增数据表。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_strategy_instance_fill_projection_verified_through$
CREATE PROCEDURE migrate_strategy_instance_fill_projection_verified_through()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Strategy fill projection boundary migration blocked: quant_strategy_instance does not exist';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'fill_projection_verified_through'
    ) THEN
        ALTER TABLE quant_strategy_instance
            ADD COLUMN fill_projection_verified_through DATETIME(3) NULL DEFAULT NULL
                COMMENT '策略成交完整历史已核验覆盖到的固定 UTC 上界';
    END IF;
END$
CALL migrate_strategy_instance_fill_projection_verified_through()$
DROP PROCEDURE migrate_strategy_instance_fill_projection_verified_through$
DELIMITER ;
