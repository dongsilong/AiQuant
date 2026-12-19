-- Persist the exact PAPER close settlement so a replay can reconstruct the original notification facts.
DELIMITER $$
CREATE PROCEDURE migrate_paper_close_settlement_facts()
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema=DATABASE() AND table_name='quant_execution_record') THEN
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='paper_closed_quantity') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN paper_closed_quantity DECIMAL(32,16) NULL
                    COMMENT 'PAPER平仓实际结算数量' AFTER paper_settled;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='paper_close_price') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN paper_close_price DECIMAL(32,16) NULL
                    COMMENT 'PAPER平仓实际结算价格' AFTER paper_closed_quantity;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='paper_realized_pnl') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN paper_realized_pnl DECIMAL(32,16) NULL
                    COMMENT 'PAPER平仓实际已实现盈亏' AFTER paper_close_price;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='paper_close_time') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN paper_close_time DATETIME NULL
                    COMMENT 'PAPER平仓结算时间（UTC）' AFTER paper_realized_pnl;
        END IF;
    END IF;
END$$
CALL migrate_paper_close_settlement_facts()$$
DROP PROCEDURE migrate_paper_close_settlement_facts$$
DELIMITER ;
