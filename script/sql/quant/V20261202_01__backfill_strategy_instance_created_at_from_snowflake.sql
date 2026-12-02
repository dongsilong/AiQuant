-- 为旧策略实例恢复可验证的创建时间。
-- quant_strategy_instance.id 使用 MyBatis-Plus ASSIGN_ID，并由
-- DefaultIdentifierGenerator 生成标准 Snowflake ID。
-- Snowflake 时间戳 = (id >> 22) + 1288834974657（毫秒，UTC）。
-- 这里只恢复创建边界，不修改投影状态；历史成交仍必须完整采集并回放后才能 READY。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_strategy_instance_created_at_from_snowflake$
CREATE PROCEDURE migrate_strategy_instance_created_at_from_snowflake()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Strategy instance creation-time backfill blocked: quant_strategy_instance does not exist';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'id'
    ) OR NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'created_at'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Strategy instance creation-time backfill blocked: id or created_at column is missing';
    END IF;

    UPDATE quant_strategy_instance
    SET created_at = TIMESTAMPADD(
        MICROSECOND,
        (((id >> 22) + 1288834974657) * 1000),
        '1970-01-01 00:00:00'
    )
    WHERE created_at IS NULL
      AND id > 0
      AND TIMESTAMPADD(MICROSECOND, (((id >> 22) + 1288834974657) * 1000), '1970-01-01 00:00:00')
            BETWEEN '2020-01-01 00:00:00' AND UTC_TIMESTAMP(3);
END$
CALL migrate_strategy_instance_created_at_from_snowflake()$
DROP PROCEDURE migrate_strategy_instance_created_at_from_snowflake$
DELIMITER ;

-- 保留无法从 Snowflake 时间戳安全恢复的旧实例为 NULL，运行时继续 fail-closed。
-- 不将这些实例标记为 READY，也不使用当前时间伪造历史覆盖范围。
