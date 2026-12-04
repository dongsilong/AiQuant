-- 旧策略实例创建时间回填。
-- MybatisPlusConfig 使用 MyBatis-Plus DefaultIdentifierGenerator，实例主键由 Snowflake ID 在插入时生成。
-- DefaultIdentifierGenerator 的 Snowflake epoch 为 1288834974657 (2010-11-04 UTC)；
-- 由主键时间位恢复的是实例行实际生成时间，不使用首次信号/首次成交/当前时间推测历史起点。
-- 只填充 NULL，不覆盖已有可信 created_at。
-- 对尚未推进任何成交游标/验证水位的 BLOCKED 旧实例恢复为 PENDING；后续仍须完整回放成功才会进入 READY。
DELIMITER $
DROP PROCEDURE IF EXISTS backfill_strategy_instance_created_at$
CREATE PROCEDURE backfill_strategy_instance_created_at()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
    ) OR NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'created_at'
    ) OR NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'fill_projection_status'
    ) OR NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'fill_projection_trade_time'
    ) OR NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'fill_projection_trade_id'
    ) OR NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'quant_strategy_instance'
          AND column_name = 'fill_projection_verified_through'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Strategy instance compatibility backfill blocked: required projection columns are missing';
    END IF;

    UPDATE quant_strategy_instance
    SET created_at = COALESCE(created_at, TIMESTAMPADD(
            MICROSECOND,
            (((id >> 22) + 1288834974657) * 1000),
            '1970-01-01 00:00:00.000'
        )),
        fill_projection_status = CASE
            WHEN fill_projection_status = 'BLOCKED'
             AND fill_projection_trade_time IS NULL
             AND fill_projection_trade_id IS NULL
             AND fill_projection_verified_through IS NULL THEN 'PENDING'
            ELSE fill_projection_status
        END
    WHERE id > 0
      AND ((id >> 22) + 1288834974657) BETWEEN 1288834974657
          AND UNIX_TIMESTAMP(UTC_TIMESTAMP(3)) * 1000 + 60000
      AND (
          created_at IS NULL
          OR (
              fill_projection_status = 'BLOCKED'
              AND fill_projection_trade_time IS NULL
              AND fill_projection_trade_id IS NULL
              AND fill_projection_verified_through IS NULL
          )
      );
END$
CALL backfill_strategy_instance_created_at()$
DROP PROCEDURE backfill_strategy_instance_created_at$
DELIMITER ;
