-- Align legacy financial-event amount and identity-key definitions with the authoritative schema.
-- Guard every narrowing conversion inside the migration itself; preflight results are not a write-time guarantee.
-- Existing financial facts and identity values are never rounded, truncated, or rewritten.

DELIMITER $$

DROP PROCEDURE IF EXISTS migrate_quant_financial_event_precision_identity_v1$$
CREATE PROCEDURE migrate_quant_financial_event_precision_identity_v1()
BEGIN
    DECLARE v_table_count INT DEFAULT 0;
    DECLARE v_engine VARCHAR(64);
    DECLARE v_amount_type VARCHAR(64);
    DECLARE v_amount_nullable VARCHAR(3);
    DECLARE v_amount_default VARCHAR(255);
    DECLARE v_identity_type VARCHAR(64);
    DECLARE v_identity_nullable VARCHAR(3);
    DECLARE v_identity_charset VARCHAR(64);
    DECLARE v_identity_collation VARCHAR(64);
    DECLARE v_identity_length INT DEFAULT 0;
    DECLARE v_amount_needs_change BOOLEAN DEFAULT FALSE;
    DECLARE v_identity_needs_change BOOLEAN DEFAULT FALSE;
    DECLARE v_lossy_amount_rows BIGINT DEFAULT 0;
    DECLARE v_long_identity_rows BIGINT DEFAULT 0;
    DECLARE v_colliding_identity_groups BIGINT DEFAULT 0;
    DECLARE v_identity_index_rows INT DEFAULT 0;
    DECLARE v_identity_index_valid_rows INT DEFAULT 0;

    SELECT COUNT(*), MAX(engine)
      INTO v_table_count, v_engine
    FROM information_schema.tables
    WHERE table_schema = DATABASE()
      AND table_name = 'quant_financial_event'
      AND table_type = 'BASE TABLE';

    IF v_table_count <> 1 OR v_engine <> 'InnoDB' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'quant_financial_event must exist as an InnoDB base table';
    END IF;

    SELECT column_type, is_nullable, column_default
      INTO v_amount_type, v_amount_nullable, v_amount_default
    FROM information_schema.columns
    WHERE table_schema = DATABASE()
      AND table_name = 'quant_financial_event'
      AND column_name = 'amount';

    IF v_amount_nullable <> 'NO'
       OR v_amount_default IS NULL
       OR CAST(v_amount_default AS DECIMAL(65,30)) <> 0 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'quant_financial_event.amount has incompatible nullability or default';
    END IF;

    IF v_amount_type = 'decimal(20,8)' THEN
        SET v_amount_needs_change = FALSE;
    ELSEIF v_amount_type = 'decimal(32,16)' THEN
        SET v_amount_needs_change = TRUE;
        SELECT COUNT(*) INTO v_lossy_amount_rows
        FROM quant_financial_event
        WHERE ABS(amount) >= 1000000000000
           OR amount <> TRUNCATE(amount, 8);

        IF v_lossy_amount_rows <> 0 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'quant_financial_event.amount contains values that cannot be converted losslessly to DECIMAL(20,8)';
        END IF;
    ELSE
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'quant_financial_event.amount has an unsupported definition';
    END IF;

    SELECT COUNT(*),
           COALESCE(SUM(
               non_unique = 0
               AND index_type = 'BTREE'
               AND ((seq_in_index = 1 AND column_name = 'credential_id')
                 OR (seq_in_index = 2 AND column_name = 'event_identity_key'))
               AND sub_part IS NULL
               AND collation = 'A'
           ), 0)
      INTO v_identity_index_rows, v_identity_index_valid_rows
    FROM information_schema.statistics
    WHERE table_schema = DATABASE()
      AND table_name = 'quant_financial_event'
      AND index_name = 'uk_quant_financial_event_identity';

    IF v_identity_index_rows <> 2 OR v_identity_index_valid_rows <> 2 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'quant_financial_event.uk_quant_financial_event_identity has an unsupported definition';
    END IF;

    SELECT column_type, is_nullable, character_set_name, collation_name
      INTO v_identity_type, v_identity_nullable, v_identity_charset, v_identity_collation
    FROM information_schema.columns
    WHERE table_schema = DATABASE()
      AND table_name = 'quant_financial_event'
      AND column_name = 'event_identity_key';

    IF v_identity_nullable <> 'NO'
       OR v_identity_charset <> 'utf8mb4'
       OR v_identity_collation NOT IN ('utf8mb4_general_ci', 'utf8mb4_0900_ai_ci')
       OR v_identity_type NOT LIKE 'varchar(%)' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'quant_financial_event.event_identity_key has an unsupported definition';
    END IF;

    SET v_identity_length = CAST(SUBSTRING(v_identity_type, 9, CHAR_LENGTH(v_identity_type) - 9) AS UNSIGNED);

    IF v_identity_length = 160 AND v_identity_collation = 'utf8mb4_0900_ai_ci' THEN
        SET v_identity_needs_change = FALSE;
    ELSE
        SET v_identity_needs_change = TRUE;
        SELECT COUNT(*) INTO v_long_identity_rows
        FROM quant_financial_event
        WHERE CHAR_LENGTH(event_identity_key) > 160;

        IF v_long_identity_rows <> 0 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'quant_financial_event.event_identity_key contains values longer than 160 characters';
        END IF;

        SELECT COUNT(*) INTO v_colliding_identity_groups
        FROM (
            SELECT credential_id, event_identity_key COLLATE utf8mb4_0900_ai_ci AS target_identity
            FROM quant_financial_event
            GROUP BY credential_id, event_identity_key COLLATE utf8mb4_0900_ai_ci
            HAVING COUNT(*) > 1
        ) AS target_collisions;

        IF v_colliding_identity_groups <> 0 THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'quant_financial_event.event_identity_key contains collisions under the target collation';
        END IF;
    END IF;

    IF v_amount_needs_change OR v_identity_needs_change THEN
        ALTER TABLE quant_financial_event
            MODIFY COLUMN amount DECIMAL(20,8) NOT NULL DEFAULT 0.00000000
                COMMENT '金额，收入为正、支出为负',
            MODIFY COLUMN event_identity_key VARCHAR(160)
                CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL;
    END IF;
END$$

CALL migrate_quant_financial_event_precision_identity_v1()$$
DROP PROCEDURE migrate_quant_financial_event_precision_identity_v1$$

DELIMITER ;
