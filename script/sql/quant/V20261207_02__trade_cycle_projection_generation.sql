-- Keep the current trade-cycle projection readable while a replacement generation is built.
-- Existing rows are generation 0; the first staging attempt uses generation 1.
-- This migration only prepares schema. Readers/writers must not use non-active generations
-- until the generation-aware query and projection services have been deployed.
--
-- Deployment must be a coordinated stop-and-replace, not a rolling mixed-version rollout:
-- 1. Stop every old application instance, including trade-cycle readers and projection workers.
-- 2. Apply this migration while no old-version reader/writer can access these tables.
-- 3. Deploy the generation-aware application to every instance, then start the new version.
-- 4. Verify all instances run the new version before enabling normal traffic/schedulers.
-- Legacy writers delete whole account-symbol scopes without generation filters and insert
-- generation 0 by default; a legacy worker can therefore delete a newer active generation.

DELIMITER $$
DROP PROCEDURE IF EXISTS migrate_trade_cycle_projection_generation_v1$$
CREATE PROCEDURE migrate_trade_cycle_projection_generation_v1()
BEGIN
    -- The migration owns only the named legacy and generation unique keys.
    -- An additional custom-named unique key can still constrain rows across generations;
    -- refuse the migration rather than silently leaving that constraint in place.
    IF EXISTS (
        SELECT 1
        FROM information_schema.statistics
        WHERE table_schema = DATABASE()
          AND table_name IN ('quant_trade_cycle', 'quant_trade_cycle_fill')
          AND non_unique = 0
          AND index_name <> 'PRIMARY'
          AND index_name NOT IN (
              'uk_quant_trade_cycle_key',
              'uk_quant_trade_cycle_generation_key',
              'uk_quant_trade_cycle_fill',
              'uk_quant_trade_cycle_fill_generation'
          )
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT='Unexpected unique index prevents trade-cycle generation migration';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='active_projection_generation'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN active_projection_generation BIGINT NOT NULL DEFAULT 0
                COMMENT '当前对查询端可见的交易周期投影代', ALGORITHM=INSTANT;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='next_projection_generation'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN next_projection_generation BIGINT NOT NULL DEFAULT 1
                COMMENT '下一个可分配的投影代号，单调递增且不复用废弃代', ALGORITHM=INSTANT;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='build_generation'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN build_generation BIGINT NULL DEFAULT NULL
                COMMENT '当前正在构建的投影代', ALGORITHM=INSTANT;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='build_dirty_version'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN build_dirty_version BIGINT NULL DEFAULT NULL
                COMMENT '本次投影构建开始时绑定的 dirty_version', ALGORITHM=INSTANT;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='build_token'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN build_token VARCHAR(64) NULL DEFAULT NULL
                COMMENT '本次投影构建的 owner/token fencing 标识', ALGORITHM=INSTANT;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_scope'
          AND column_name='build_lease_until'
    ) THEN
        ALTER TABLE quant_trade_cycle_scope
            ADD COLUMN build_lease_until DATETIME(3) NULL DEFAULT NULL
                COMMENT '本次投影构建租约截止时间', ALGORITHM=INSTANT;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
          AND column_name='projection_generation'
    ) THEN
        ALTER TABLE quant_trade_cycle
            ADD COLUMN projection_generation BIGINT NOT NULL DEFAULT 0
                COMMENT '交易周期所属投影代；0 为历史当前投影', ALGORITHM=INSTANT;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_fill'
          AND column_name='projection_generation'
    ) THEN
        ALTER TABLE quant_trade_cycle_fill
            ADD COLUMN projection_generation BIGINT NOT NULL DEFAULT 0
                COMMENT '成交分配所属投影代；0 为历史当前投影', ALGORITHM=INSTANT;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
          AND index_name='uk_quant_trade_cycle_generation_key'
    ) THEN
        ALTER TABLE quant_trade_cycle
            ADD UNIQUE INDEX uk_quant_trade_cycle_generation_key
                (credential_id,symbol,projection_generation,cycle_key),
            ALGORITHM=INPLACE, LOCK=NONE;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
          AND index_name='idx_quant_trade_cycle_active_opened'
    ) THEN
        ALTER TABLE quant_trade_cycle
            ADD INDEX idx_quant_trade_cycle_active_opened
                (credential_id,symbol,projection_generation,opened_at,id),
            ALGORITHM=INPLACE, LOCK=NONE;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
          AND index_name='idx_quant_trade_cycle_active_status'
    ) THEN
        ALTER TABLE quant_trade_cycle
            ADD INDEX idx_quant_trade_cycle_active_status
                (credential_id,symbol,projection_generation,status,opened_at,id),
            ALGORITHM=INPLACE, LOCK=NONE;
    END IF;

    -- Never remove the legacy uniqueness guard unless the exact generation-scoped
    -- unique index is present, visible, and protecting the replacement key.
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
          AND index_name='uk_quant_trade_cycle_generation_key'
        GROUP BY table_schema, table_name, index_name, non_unique
        HAVING MAX(non_unique)=0
           AND SUM(sub_part IS NOT NULL)=0
           AND MAX(index_type)='BTREE'
           AND MAX(is_visible)='YES'
           AND GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',')
               ='credential_id,symbol,projection_generation,cycle_key'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT='Trade-cycle generation unique index is missing or incompatible';
    END IF;

    IF EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
          AND index_name='uk_quant_trade_cycle_key'
    ) THEN
        IF NOT EXISTS (
            SELECT 1 FROM information_schema.statistics
            WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle'
              AND index_name='uk_quant_trade_cycle_key'
            GROUP BY table_schema, table_name, index_name, non_unique
            HAVING MAX(non_unique)=0
           AND SUM(sub_part IS NOT NULL)=0
               AND MAX(index_type)='BTREE'
               AND MAX(is_visible)='YES'
               AND GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',')='cycle_key'
        ) THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT='Legacy trade-cycle unique index is incompatible';
        END IF;

        ALTER TABLE quant_trade_cycle DROP INDEX uk_quant_trade_cycle_key,
            ALGORITHM=INPLACE, LOCK=NONE;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_fill'
          AND index_name='uk_quant_trade_cycle_fill_generation'
    ) THEN
        ALTER TABLE quant_trade_cycle_fill
            ADD UNIQUE INDEX uk_quant_trade_cycle_fill_generation
                (credential_id,symbol,projection_generation,exchange_trade_id,allocation_seq),
            ALGORITHM=INPLACE, LOCK=NONE;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_fill'
          AND index_name='idx_quant_trade_cycle_fill_generation_cycle'
    ) THEN
        ALTER TABLE quant_trade_cycle_fill
            ADD INDEX idx_quant_trade_cycle_fill_generation_cycle
                (cycle_id,projection_generation,fill_role,trade_time,id),
            ALGORITHM=INPLACE, LOCK=NONE;
    END IF;

    -- Keep the legacy fill key until its exact generation-scoped replacement is ready.
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_fill'
          AND index_name='uk_quant_trade_cycle_fill_generation'
        GROUP BY table_schema, table_name, index_name, non_unique
        HAVING MAX(non_unique)=0
           AND SUM(sub_part IS NOT NULL)=0
           AND MAX(index_type)='BTREE'
           AND MAX(is_visible)='YES'
           AND GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',')
               ='credential_id,symbol,projection_generation,exchange_trade_id,allocation_seq'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT='Trade-cycle-fill generation unique index is missing or incompatible';
    END IF;

    IF EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_fill'
          AND index_name='uk_quant_trade_cycle_fill'
    ) THEN
        IF NOT EXISTS (
            SELECT 1 FROM information_schema.statistics
            WHERE table_schema=DATABASE() AND table_name='quant_trade_cycle_fill'
              AND index_name='uk_quant_trade_cycle_fill'
            GROUP BY table_schema, table_name, index_name, non_unique
            HAVING MAX(non_unique)=0
           AND SUM(sub_part IS NOT NULL)=0
               AND MAX(index_type)='BTREE'
               AND MAX(is_visible)='YES'
               AND GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',')
                   ='credential_id,symbol,exchange_trade_id,allocation_seq'
        ) THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT='Legacy trade-cycle-fill unique index is incompatible';
        END IF;

        ALTER TABLE quant_trade_cycle_fill DROP INDEX uk_quant_trade_cycle_fill,
            ALGORITHM=INPLACE, LOCK=NONE;
    END IF;
END$$
CALL migrate_trade_cycle_projection_generation_v1()$$
DROP PROCEDURE migrate_trade_cycle_projection_generation_v1$$
DELIMITER ;
