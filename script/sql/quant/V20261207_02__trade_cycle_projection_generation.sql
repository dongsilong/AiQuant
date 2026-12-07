-- Keep the current trade-cycle projection readable while a replacement generation is built.
-- Existing rows are generation 0; the first staging attempt uses generation 1.
-- This migration only prepares schema. Readers/writers must not use non-active generations
-- until the generation-aware query and projection services have been deployed.

DELIMITER $$
DROP PROCEDURE IF EXISTS migrate_trade_cycle_projection_generation_v1$$
CREATE PROCEDURE migrate_trade_cycle_projection_generation_v1()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='active_projection_generation'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN active_projection_generation BIGINT NOT NULL DEFAULT 0
                COMMENT '当前对查询端可见的交易周期投影代';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='next_projection_generation'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN next_projection_generation BIGINT NOT NULL DEFAULT 1
                COMMENT '下一个可分配的投影代号，单调递增且不复用废弃代';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='build_generation'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN build_generation BIGINT NULL DEFAULT NULL
                COMMENT '当前正在构建的投影代';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='build_dirty_version'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN build_dirty_version BIGINT NULL DEFAULT NULL
                COMMENT '本次投影构建开始时绑定的 dirty_version';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='build_token'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN build_token VARCHAR(64) NULL DEFAULT NULL
                COMMENT '本次投影构建的 owner/token fencing 标识';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='build_lease_until'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN build_lease_until DATETIME(3) NULL DEFAULT NULL
                COMMENT '本次投影构建租约截止时间';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
          AND column_name='projection_generation'
    ) THEN
        ALTER TABLE quant_trade_cycle
            ADD COLUMN projection_generation BIGINT NOT NULL DEFAULT 0
                COMMENT '交易周期所属投影代；0 为历史当前投影';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_fill'
          AND column_name='projection_generation'
    ) THEN
        ALTER TABLE quant_trade_cycle_fill
            ADD COLUMN projection_generation BIGINT NOT NULL DEFAULT 0
                COMMENT '成交分配所属投影代；0 为历史当前投影';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
          AND index_name='uk_quant_trade_cycle_generation_key'
    ) THEN
        CREATE UNIQUE INDEX uk_quant_trade_cycle_generation_key
            ON quant_trade_cycle (credential_id,symbol,projection_generation,cycle_key);
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
          AND index_name='idx_quant_trade_cycle_active_opened'
    ) THEN
        CREATE INDEX idx_quant_trade_cycle_active_opened
            ON quant_trade_cycle (credential_id,symbol,projection_generation,opened_at,id);
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
          AND index_name='idx_quant_trade_cycle_active_status'
    ) THEN
        CREATE INDEX idx_quant_trade_cycle_active_status
            ON quant_trade_cycle (credential_id,symbol,projection_generation,status,opened_at,id);
    END IF;

    IF EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
          AND index_name='uk_quant_trade_cycle_key'
    ) THEN
        ALTER TABLE quant_trade_cycle DROP INDEX uk_quant_trade_cycle_key;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_fill'
          AND index_name='uk_quant_trade_cycle_fill_generation'
    ) THEN
        CREATE UNIQUE INDEX uk_quant_trade_cycle_fill_generation
            ON quant_trade_cycle_fill
                (credential_id,symbol,projection_generation,exchange_trade_id,allocation_seq);
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_fill'
          AND index_name='idx_quant_trade_cycle_fill_generation_cycle'
    ) THEN
        CREATE INDEX idx_quant_trade_cycle_fill_generation_cycle
            ON quant_trade_cycle_fill (cycle_id,projection_generation,fill_role,trade_time,id);
    END IF;

    IF EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_fill'
          AND index_name='uk_quant_trade_cycle_fill'
    ) THEN
        ALTER TABLE quant_trade_cycle_fill DROP INDEX uk_quant_trade_cycle_fill;
    END IF;
END$$
CALL migrate_trade_cycle_projection_generation_v1()$$
DROP PROCEDURE migrate_trade_cycle_projection_generation_v1$$
DELIMITER ;
