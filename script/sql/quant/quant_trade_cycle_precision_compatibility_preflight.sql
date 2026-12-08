-- Trade-cycle numeric precision compatibility preflight (SELECT only).
-- The authoritative quant_db_表结构.sql defines these projection fields as DECIMAL(20,10).
-- V20261104_01 initially created wider DECIMAL(28,10)/DECIMAL(38,16) columns.
-- Wider legacy columns are readable by the current application, but narrowing them
-- without checking stored values can round or overflow historical projection facts.
-- This script does not modify data or schema.

-- 1. Compare deployed column definitions with the authoritative target definitions.
SELECT
    expected.table_name AS TABLE_NAME,
    expected.column_name AS COLUMN_NAME,
    COALESCE(c.column_type, 'MISSING') AS CURRENT_COLUMN_TYPE,
    expected.target_type AS TARGET_COLUMN_TYPE,
    expected.expected_is_nullable AS EXPECTED_IS_NULLABLE,
    COALESCE(c.is_nullable, 'MISSING') AS CURRENT_IS_NULLABLE,
    expected.expected_column_default AS EXPECTED_COLUMN_DEFAULT,
    COALESCE(CAST(c.column_default AS CHAR), '<NULL>') AS CURRENT_COLUMN_DEFAULT,
    CASE
        WHEN c.column_name IS NULL THEN 'BLOCK_MISSING_COLUMN'
        WHEN LOWER(c.column_type) <> expected.target_type
             AND NOT (
                 LOWER(c.data_type) = 'decimal'
                 AND LOWER(c.column_type) NOT LIKE '%unsigned%'
                 AND c.numeric_precision - c.numeric_scale >= 10
                 AND c.numeric_scale >= 10
             ) THEN 'BLOCK_TYPE_MISMATCH'
        WHEN c.is_nullable <> expected.expected_is_nullable THEN 'BLOCK_NULLABILITY_MISMATCH'
        WHEN NOT (
            CASE WHEN c.column_default IS NULL THEN NULL
                 ELSE TRIM(TRAILING '.' FROM TRIM(TRAILING '0' FROM CAST(c.column_default AS CHAR)))
            END
            <=>
            CASE WHEN expected.expected_column_default IS NULL THEN NULL
                 ELSE TRIM(TRAILING '.' FROM TRIM(TRAILING '0' FROM expected.expected_column_default))
            END
        ) THEN 'BLOCK_DEFAULT_MISMATCH'
        WHEN LOWER(c.column_type) = expected.target_type THEN 'MATCH'
        ELSE 'WIDER_DECIMAL_REQUIRES_DATA_CHECK'
    END AS COMPATIBILITY_STATUS
FROM (
    SELECT 'quant_trade_cycle' AS table_name, 'opening_quantity' AS column_name, 'decimal(20,10)' AS target_type, 'NO' AS expected_is_nullable, '0.0000000000' AS expected_column_default
    UNION ALL SELECT 'quant_trade_cycle', 'opening_notional', 'decimal(20,10)', 'NO', '0.0000000000'
    UNION ALL SELECT 'quant_trade_cycle', 'entry_price', 'decimal(20,10)', 'YES', NULL
    UNION ALL SELECT 'quant_trade_cycle', 'closing_quantity', 'decimal(20,10)', 'NO', '0.0000000000'
    UNION ALL SELECT 'quant_trade_cycle', 'closing_notional', 'decimal(20,10)', 'NO', '0.0000000000'
    UNION ALL SELECT 'quant_trade_cycle', 'close_price', 'decimal(20,10)', 'YES', NULL
    UNION ALL SELECT 'quant_trade_cycle', 'remaining_quantity', 'decimal(20,10)', 'NO', '0.0000000000'
    UNION ALL SELECT 'quant_trade_cycle', 'realized_pnl', 'decimal(20,10)', 'YES', NULL
    UNION ALL SELECT 'quant_trade_cycle_fill', 'allocated_quantity', 'decimal(20,10)', 'NO', NULL
    UNION ALL SELECT 'quant_trade_cycle_fill', 'price', 'decimal(20,10)', 'NO', NULL
    UNION ALL SELECT 'quant_trade_cycle_fill', 'commission', 'decimal(20,10)', 'YES', NULL
    UNION ALL SELECT 'quant_trade_cycle_fill', 'realized_pnl', 'decimal(20,10)', 'YES', NULL
) expected
LEFT JOIN information_schema.columns c
    ON c.table_schema = DATABASE()
   AND c.table_name = expected.table_name
   AND c.column_name = expected.column_name
ORDER BY expected.table_name, expected.column_name;

-- Operator gate: review result set 1 before running section 2.
-- If any row reports BLOCK_MISSING_COLUMN or BLOCK_TYPE_MISMATCH, STOP and do not run section 2;
-- its static column references require all expected columns to exist with a supported DECIMAL type.
-- Correct the schema discrepancy and rerun this preflight from section 1.

-- 2. Count rows that cannot be represented losslessly as DECIMAL(20,10).
-- The absolute value must be below 10^10 and no non-zero fractional digits may exist after scale 10.
SELECT 'quant_trade_cycle' AS TABLE_NAME, 'opening_quantity' AS COLUMN_NAME,
       COUNT(*) AS ROWS_REQUIRING_LOSSY_CONVERSION, MAX(ABS(opening_quantity)) AS MAX_ABSOLUTE_VALUE
FROM quant_trade_cycle
WHERE opening_quantity IS NOT NULL
  AND (ABS(opening_quantity) >= 10000000000 OR opening_quantity <> TRUNCATE(opening_quantity, 10))
UNION ALL
SELECT 'quant_trade_cycle', 'opening_notional', COUNT(*), MAX(ABS(opening_notional))
FROM quant_trade_cycle
WHERE opening_notional IS NOT NULL
  AND (ABS(opening_notional) >= 10000000000 OR opening_notional <> TRUNCATE(opening_notional, 10))
UNION ALL
SELECT 'quant_trade_cycle', 'entry_price', COUNT(*), MAX(ABS(entry_price))
FROM quant_trade_cycle
WHERE entry_price IS NOT NULL
  AND (ABS(entry_price) >= 10000000000 OR entry_price <> TRUNCATE(entry_price, 10))
UNION ALL
SELECT 'quant_trade_cycle', 'closing_quantity', COUNT(*), MAX(ABS(closing_quantity))
FROM quant_trade_cycle
WHERE closing_quantity IS NOT NULL
  AND (ABS(closing_quantity) >= 10000000000 OR closing_quantity <> TRUNCATE(closing_quantity, 10))
UNION ALL
SELECT 'quant_trade_cycle', 'closing_notional', COUNT(*), MAX(ABS(closing_notional))
FROM quant_trade_cycle
WHERE closing_notional IS NOT NULL
  AND (ABS(closing_notional) >= 10000000000 OR closing_notional <> TRUNCATE(closing_notional, 10))
UNION ALL
SELECT 'quant_trade_cycle', 'close_price', COUNT(*), MAX(ABS(close_price))
FROM quant_trade_cycle
WHERE close_price IS NOT NULL
  AND (ABS(close_price) >= 10000000000 OR close_price <> TRUNCATE(close_price, 10))
UNION ALL
SELECT 'quant_trade_cycle', 'remaining_quantity', COUNT(*), MAX(ABS(remaining_quantity))
FROM quant_trade_cycle
WHERE remaining_quantity IS NOT NULL
  AND (ABS(remaining_quantity) >= 10000000000 OR remaining_quantity <> TRUNCATE(remaining_quantity, 10))
UNION ALL
SELECT 'quant_trade_cycle', 'realized_pnl', COUNT(*), MAX(ABS(realized_pnl))
FROM quant_trade_cycle
WHERE realized_pnl IS NOT NULL
  AND (ABS(realized_pnl) >= 10000000000 OR realized_pnl <> TRUNCATE(realized_pnl, 10))
UNION ALL
SELECT 'quant_trade_cycle_fill', 'allocated_quantity', COUNT(*), MAX(ABS(allocated_quantity))
FROM quant_trade_cycle_fill
WHERE allocated_quantity IS NOT NULL
  AND (ABS(allocated_quantity) >= 10000000000 OR allocated_quantity <> TRUNCATE(allocated_quantity, 10))
UNION ALL
SELECT 'quant_trade_cycle_fill', 'price', COUNT(*), MAX(ABS(price))
FROM quant_trade_cycle_fill
WHERE price IS NOT NULL
  AND (ABS(price) >= 10000000000 OR price <> TRUNCATE(price, 10))
UNION ALL
SELECT 'quant_trade_cycle_fill', 'commission', COUNT(*), MAX(ABS(commission))
FROM quant_trade_cycle_fill
WHERE commission IS NOT NULL
  AND (ABS(commission) >= 10000000000 OR commission <> TRUNCATE(commission, 10))
UNION ALL
SELECT 'quant_trade_cycle_fill', 'realized_pnl', COUNT(*), MAX(ABS(realized_pnl))
FROM quant_trade_cycle_fill
WHERE realized_pnl IS NOT NULL
  AND (ABS(realized_pnl) >= 10000000000 OR realized_pnl <> TRUNCATE(realized_pnl, 10))
ORDER BY TABLE_NAME, COLUMN_NAME;

-- Execution gate:
-- * MISSING/BLOCK_TYPE_MISMATCH/BLOCK_NULLABILITY_MISMATCH/BLOCK_DEFAULT_MISMATCH means the schema is not compatible with this DDL baseline.
-- * WIDER_DECIMAL_REQUIRES_DATA_CHECK is a legacy superset, not proof that narrowing is safe.
-- * All ROWS_REQUIRING_LOSSY_CONVERSION counts must be zero before considering a precision reduction.
-- * MySQL 8.4 requires table-copy DDL for changing a column data type; do not treat narrowing as online.
