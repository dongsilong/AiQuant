-- 交易周期投影数值精度兼容预检（SELECT only）。
-- 对照权威建库文件 quant_db_表结构.sql 的 DECIMAL(20,10)。
-- V20261104_01 初始建表使用更宽的 DECIMAL(28,10)/DECIMAL(38,16)；
-- 更宽类型不影响当前读写，但在精度/范围未经核实前不能直接收窄。
-- 本脚本不修改数据或结构；只报告列类型和转换到 DECIMAL(20,10) 会损失精度/溢出的行数。
-- 如将来确需收敛，MySQL 8.4 需要 table-copy DDL，必须单独评估维护窗口、磁盘空间和锁影响。

-- 1. 列定义与权威 DDL 目标类型。
SELECT
    expected.table_name AS TABLE_NAME,
    expected.column_name AS COLUMN_NAME,
    COALESCE(columns_info.column_type, 'MISSING') AS CURRENT_COLUMN_TYPE,
    expected.target_type AS TARGET_COLUMN_TYPE,
    CASE
        WHEN columns_info.column_name IS NULL THEN 'BLOCK_MISSING_COLUMN'
        WHEN LOWER(columns_info.column_type) = expected.target_type THEN 'MATCH'
        WHEN LOWER(columns_info.data_type) = 'decimal'
             AND columns_info.numeric_precision >= 20
             AND columns_info.numeric_scale >= 10 THEN 'WIDER_DECIMAL_REQUIRES_DATA_CHECK'
        ELSE 'BLOCK_TYPE_MISMATCH'
    END AS COMPATIBILITY_STATUS
FROM (
    SELECT 'quant_trade_cycle' AS table_name, 'opening_quantity' AS column_name, 'decimal(20,10)' AS target_type
    UNION ALL SELECT 'quant_trade_cycle', 'opening_notional', 'decimal(20,10)'
    UNION ALL SELECT 'quant_trade_cycle', 'entry_price', 'decimal(20,10)'
    UNION ALL SELECT 'quant_trade_cycle', 'closing_quantity', 'decimal(20,10)'
    UNION ALL SELECT 'quant_trade_cycle', 'closing_notional', 'decimal(20,10)'
    UNION ALL SELECT 'quant_trade_cycle', 'close_price', 'decimal(20,10)'
    UNION ALL SELECT 'quant_trade_cycle', 'remaining_quantity', 'decimal(20,10)'
    UNION ALL SELECT 'quant_trade_cycle', 'realized_pnl', 'decimal(20,10)'
    UNION ALL SELECT 'quant_trade_cycle_fill', 'allocated_quantity', 'decimal(20,10)'
    UNION ALL SELECT 'quant_trade_cycle_fill', 'price', 'decimal(20,10)'
    UNION ALL SELECT 'quant_trade_cycle_fill', 'commission', 'decimal(20,10)'
    UNION ALL SELECT 'quant_trade_cycle_fill', 'realized_pnl', 'decimal(20,10)'
) expected
LEFT JOIN information_schema.columns columns_info
    ON columns_info.table_schema = DATABASE()
   AND columns_info.table_name = expected.table_name
   AND columns_info.column_name = expected.column_name
ORDER BY expected.table_name, expected.column_name;

-- 2. 每个数值列中无法无损表示为 DECIMAL(20,10) 的记录数。
-- DECIMAL(20,10) 的绝对值必须小于 10^10，且小数位不得超过 10 位。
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

-- 3. 执行门禁：
-- * 不得出现 MISSING / BLOCK_TYPE_MISMATCH。
-- * WIDER_DECIMAL_REQUIRES_DATA_CHECK 仅表示列定义可容纳目标值，不代表现存数据可无损收窄。
-- * ROWS_REQUIRING_LOSSY_CONVERSION 必须全部为 0 才能考虑收敛。
-- * 即使计数为 0，也不得把 MODIFY COLUMN 当作在线 DDL；需评估 table-copy 和维护窗口。
