-- Persist exact PAPER open settlement facts for notification recovery.
DELIMITER $$
CREATE PROCEDURE migrate_paper_open_settlement_facts()
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema=DATABASE() AND table_name='quant_execution_record') THEN
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='paper_open_quantity') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN paper_open_quantity DECIMAL(32,16) NULL
                    COMMENT 'PAPER开仓实际成交数量' AFTER paper_settled;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='paper_open_price') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN paper_open_price DECIMAL(32,16) NULL
                    COMMENT 'PAPER开仓实际成交价格' AFTER paper_open_quantity;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='paper_open_direction') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN paper_open_direction VARCHAR(8) NULL
                    COMMENT 'PAPER开仓持仓方向' AFTER paper_open_price;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='paper_open_leverage') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN paper_open_leverage INT NULL
                    COMMENT 'PAPER开仓实际杠杆' AFTER paper_open_direction;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema=DATABASE() AND table_name='quant_execution_record'
                         AND column_name='paper_open_time') THEN
            ALTER TABLE quant_execution_record
                ADD COLUMN paper_open_time DATETIME NULL
                    COMMENT 'PAPER开仓结算时间（UTC）' AFTER paper_open_leverage;
        END IF;
    END IF;
END$$
CALL migrate_paper_open_settlement_facts()$$
DROP PROCEDURE migrate_paper_open_settlement_facts$$
DELIMITER ;
