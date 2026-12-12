-- 将运行租约拆分为账户交易租约和策略级计算租约。
-- 迁移期间必须停止所有 AiQuant 应用节点；旧版本 SQL 不带租约类型条件，不能与新结构混合运行。
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_strategy_runtime_lease_scope$
CREATE PROCEDURE migrate_strategy_runtime_lease_scope()
BEGIN
    DECLARE v_index_columns varchar(512);
    DECLARE v_index_non_unique int;
    DECLARE v_index_prefix_count int;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_runtime_lease'
    ) THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Runtime lease migration blocked: quant_strategy_runtime_lease does not exist';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_runtime_lease'
          AND column_name='lease_type'
    ) THEN
        ALTER TABLE quant_strategy_runtime_lease
            ADD COLUMN lease_type varchar(16) NOT NULL DEFAULT 'TRADE'
                COMMENT '租约类型：TRADE/COMPUTE' AFTER symbol;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_runtime_lease'
          AND column_name='scope_strategy_id'
    ) THEN
        ALTER TABLE quant_strategy_runtime_lease
            ADD COLUMN scope_strategy_id bigint NOT NULL DEFAULT 0
                COMMENT '租约策略作用域；TRADE 固定为 0，COMPUTE 使用 strategy_id' AFTER lease_type;
    END IF;

    UPDATE quant_strategy_runtime_lease
    SET lease_type='TRADE', scope_strategy_id=0
    WHERE lease_type IS NULL OR lease_type='' OR scope_strategy_id IS NULL;

    IF EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_runtime_lease'
          AND index_name='uk_quant_runtime_lease'
    ) THEN
        SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ','),
               MIN(non_unique), SUM(sub_part IS NOT NULL)
          INTO v_index_columns, v_index_non_unique, v_index_prefix_count
        FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_runtime_lease'
          AND index_name='uk_quant_runtime_lease';
        IF v_index_columns<>'credential_id,symbol' OR v_index_non_unique<>0 OR v_index_prefix_count<>0 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'Runtime lease migration blocked: unexpected definition for uk_quant_runtime_lease';
        END IF;
        ALTER TABLE quant_strategy_runtime_lease DROP INDEX uk_quant_runtime_lease;
    END IF;

    IF EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_runtime_lease'
          AND index_name='uk_quant_runtime_lease_scope'
    ) THEN
        SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ','),
               MIN(non_unique), SUM(sub_part IS NOT NULL)
          INTO v_index_columns, v_index_non_unique, v_index_prefix_count
        FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='quant_strategy_runtime_lease'
          AND index_name='uk_quant_runtime_lease_scope';
        IF v_index_columns<>'credential_id,symbol,lease_type,scope_strategy_id'
           OR v_index_non_unique<>0 OR v_index_prefix_count<>0 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'Runtime lease migration blocked: unexpected definition for uk_quant_runtime_lease_scope';
        END IF;
    ELSE
        ALTER TABLE quant_strategy_runtime_lease
            ADD UNIQUE KEY uk_quant_runtime_lease_scope
                (credential_id, symbol, lease_type, scope_strategy_id);
    END IF;
END$
CALL migrate_strategy_runtime_lease_scope()$
DROP PROCEDURE migrate_strategy_runtime_lease_scope$
DELIMITER ;
