-- Record Binance Algo trigger timing and the nearest pre-trigger market-price samples.
-- Safe to re-run: add only columns that are not already present.
DELIMITER $
DROP PROCEDURE IF EXISTS migrate_quant_protection_trigger_telemetry$
CREATE PROCEDURE migrate_quant_protection_trigger_telemetry()
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema=DATABASE() AND table_name='quant_protection_order'
    ) THEN
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_time_epoch_ms') THEN
            ALTER TABLE quant_protection_order ADD COLUMN trigger_time_epoch_ms BIGINT NULL COMMENT 'Binance Algo 实际触发时间，Unix epoch 毫秒';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_mark_price') THEN
            ALTER TABLE quant_protection_order ADD COLUMN trigger_mark_price DECIMAL(30, 12) NULL COMMENT '触发时间前最近有效 MARK_PRICE 样本';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_mark_price_at_epoch_ms') THEN
            ALTER TABLE quant_protection_order ADD COLUMN trigger_mark_price_at_epoch_ms BIGINT NULL COMMENT 'MARK_PRICE 样本时间，Unix epoch 毫秒';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_contract_trade_price') THEN
            ALTER TABLE quant_protection_order ADD COLUMN trigger_contract_trade_price DECIMAL(30, 12) NULL COMMENT '触发时间前最近有效 aggTrade 合约成交价样本';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_contract_trade_at_epoch_ms') THEN
            ALTER TABLE quant_protection_order ADD COLUMN trigger_contract_trade_at_epoch_ms BIGINT NULL COMMENT '合约成交价样本时间，Unix epoch 毫秒';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='child_created_at_epoch_ms') THEN
            ALTER TABLE quant_protection_order ADD COLUMN child_created_at_epoch_ms BIGINT NULL COMMENT 'Binance 实际子市价单创建时间，Unix epoch 毫秒';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_to_child_delay_ms') THEN
            ALTER TABLE quant_protection_order ADD COLUMN trigger_to_child_delay_ms BIGINT NULL COMMENT 'Algo 实际触发至子市价单创建的耗时';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='actual_fill_price') THEN
            ALTER TABLE quant_protection_order ADD COLUMN actual_fill_price DECIMAL(30, 12) NULL COMMENT '实际子市价单成交均价';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='adverse_slippage_pct') THEN
            ALTER TABLE quant_protection_order ADD COLUMN adverse_slippage_pct DECIMAL(20, 8) NULL COMMENT '相对保护触发价的方向性不利滑点百分比';
        END IF;
    END IF;
END$
CALL migrate_quant_protection_trigger_telemetry()$
DROP PROCEDURE migrate_quant_protection_trigger_telemetry$
DELIMITER ;
