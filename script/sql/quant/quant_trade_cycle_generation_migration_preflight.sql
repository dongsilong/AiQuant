-- 交易周期 generation 迁移前只读预检。
-- 在目标 MySQL 8.4 上执行；本脚本仅 SELECT，不锁业务表、不修改数据或结构。
-- 先确认 INSTANT row-version 余量、表规模、metadata lock / 长事务和现有索引。
-- 预检结果为 BLOCK 或 CHECK 时，不要直接执行 V20261207_02。

-- Metadata-lock queries are only trustworthy when Performance Schema and its MDL instrument are enabled.
SELECT
    'METADATA_LOCK_INSTRUMENTATION' AS check_name,
    CONCAT('performance_schema=', @@performance_schema,
           ';mdl=', COALESCE(MAX(enabled), 'MISSING')) AS current_value,
    CASE
        WHEN @@performance_schema = 1 AND COALESCE(MAX(enabled), 'NO') = 'YES' THEN 'READY'
        ELSE 'BLOCK_METADATA_LOCK_INSTRUMENTATION'
    END AS status
FROM performance_schema.setup_instruments
WHERE name = 'wait/lock/metadata/sql/mdl';

-- 1. INSTANT ADD COLUMN row-version 余量。
-- MySQL 8.4 每张 InnoDB 表最多 64 个 instant row versions。
-- 本迁移最多为 scope/cycle/fill 分别新增 6/1/1 列；已存在的列不重复计入。
SELECT
    required.TABLE_NAME,
    COALESCE(innodb_table.TOTAL_ROW_VERSIONS, 0) AS CURRENT_ROW_VERSIONS,
    required.EXPECTED_COLUMNS,
    required.EXISTING_COLUMNS,
    required.EXPECTED_COLUMNS - required.EXISTING_COLUMNS AS MISSING_COLUMNS,
    COALESCE(innodb_table.TOTAL_ROW_VERSIONS, 0)
        + required.EXPECTED_COLUMNS - required.EXISTING_COLUMNS AS PROJECTED_ROW_VERSIONS,
    CASE
        WHEN innodb_table.NAME IS NULL THEN 'CHECK_TABLE_ENGINE_OR_PRIVILEGE'
        WHEN COALESCE(innodb_table.TOTAL_ROW_VERSIONS, 0)
            + required.EXPECTED_COLUMNS - required.EXISTING_COLUMNS > 64 THEN 'BLOCK'
        ELSE 'OK'
    END AS PREFLIGHT_STATUS
FROM (
    SELECT
        'quant_trade_cycle_scope' AS TABLE_NAME,
        6 AS EXPECTED_COLUMNS,
        COUNT(*) AS EXISTING_COLUMNS
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_trade_cycle_scope'
      AND COLUMN_NAME IN (
          'active_projection_generation',
          'next_projection_generation',
          'build_generation',
          'build_dirty_version',
          'build_token',
          'build_lease_until'
      )
    UNION ALL
    SELECT
        'quant_trade_cycle',
        1,
        COUNT(*)
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_trade_cycle'
      AND COLUMN_NAME = 'projection_generation'
    UNION ALL
    SELECT
        'quant_trade_cycle_fill',
        1,
        COUNT(*)
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'quant_trade_cycle_fill'
      AND COLUMN_NAME = 'projection_generation'
) required
LEFT JOIN information_schema.INNODB_TABLES innodb_table
    ON innodb_table.NAME = CONCAT(DATABASE(), '/', required.TABLE_NAME)
ORDER BY required.TABLE_NAME;

-- 2. 目标表大小估算。TABLE_ROWS 是 InnoDB 统计估算值，不是精确行数。
SELECT
    TABLE_NAME,
    ENGINE,
    TABLE_ROWS AS ESTIMATED_ROWS,
    DATA_LENGTH AS DATA_BYTES,
    INDEX_LENGTH AS INDEX_BYTES,
    DATA_FREE AS TABLESPACE_FREE_BYTES,
    UPDATE_TIME
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME IN (
      'quant_trade_cycle_scope',
      'quant_trade_cycle',
      'quant_trade_cycle_fill'
  )
ORDER BY TABLE_NAME;

-- 3. 目标表当前 metadata locks。
-- PENDING 或长期 GRANTED 锁都需要先识别持有连接和事务，再安排迁移窗口。
SELECT
    locks.OBJECT_NAME AS TABLE_NAME,
    locks.LOCK_TYPE,
    locks.LOCK_DURATION,
    locks.LOCK_STATUS,
    threads.PROCESSLIST_ID AS CONNECTION_ID,
    threads.PROCESSLIST_USER AS USER_NAME,
    threads.PROCESSLIST_TIME AS STATE_SECONDS,
    threads.PROCESSLIST_STATE AS PROCESS_STATE,
    threads.PROCESSLIST_INFO AS CURRENT_SQL
FROM performance_schema.metadata_locks locks
LEFT JOIN performance_schema.threads threads
    ON threads.THREAD_ID = locks.OWNER_THREAD_ID
WHERE locks.OBJECT_TYPE = 'TABLE'
  AND locks.OBJECT_SCHEMA = DATABASE()
  AND locks.OBJECT_NAME IN (
      'quant_trade_cycle_scope',
      'quant_trade_cycle',
      'quant_trade_cycle_fill'
  )
ORDER BY locks.OBJECT_NAME, locks.LOCK_STATUS, threads.PROCESSLIST_TIME DESC;

-- 4. 已运行超过 30 秒的 InnoDB 事务，需排查是否持有目标表 metadata lock。
SELECT
    trx_id,
    trx_started,
    TIMESTAMPDIFF(SECOND, trx_started, CURRENT_TIMESTAMP) AS AGE_SECONDS,
    trx_state,
    trx_mysql_thread_id AS CONNECTION_ID,
    trx_rows_locked,
    trx_rows_modified,
    trx_query AS CURRENT_SQL
FROM information_schema.innodb_trx
WHERE trx_started < CURRENT_TIMESTAMP - INTERVAL 30 SECOND
ORDER BY trx_started;

-- 5. 当前索引清单，用于识别是否已部分执行过迁移，避免把半完成状态当成全新库。
SELECT
    TABLE_NAME,
    INDEX_NAME,
    NON_UNIQUE,
    GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
    INDEX_TYPE
FROM information_schema.STATISTICS
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME IN (
      'quant_trade_cycle_scope',
      'quant_trade_cycle',
      'quant_trade_cycle_fill'
  )
GROUP BY TABLE_NAME, INDEX_NAME, NON_UNIQUE, INDEX_TYPE
ORDER BY TABLE_NAME, INDEX_NAME;

-- 6. 已存在的 generation 字段必须符合 migration 契约。
-- 缺失字段允许由迁移新增；同名字段若类型、NULL 属性或默认值不符则必须阻断。
SELECT
    expected.TABLE_NAME,
    expected.COLUMN_NAME,
    expected.EXPECTED_COLUMN_TYPE,
    COALESCE(LOWER(actual.COLUMN_TYPE), 'MISSING') AS ACTUAL_COLUMN_TYPE,
    expected.EXPECTED_IS_NULLABLE,
    COALESCE(actual.IS_NULLABLE, 'MISSING') AS ACTUAL_IS_NULLABLE,
    COALESCE(expected.EXPECTED_COLUMN_DEFAULT, '<NULL>') AS EXPECTED_COLUMN_DEFAULT,
    COALESCE(actual.COLUMN_DEFAULT, '<NULL>') AS ACTUAL_COLUMN_DEFAULT,
    CASE
        WHEN actual.COLUMN_NAME IS NULL THEN 'MISSING_WILL_BE_ADDED'
        WHEN LOWER(actual.COLUMN_TYPE) <> expected.EXPECTED_COLUMN_TYPE
          OR actual.IS_NULLABLE <> expected.EXPECTED_IS_NULLABLE
          OR NOT (actual.COLUMN_DEFAULT <=> expected.EXPECTED_COLUMN_DEFAULT)
            THEN 'BLOCK_SCHEMA_MISMATCH'
        ELSE 'OK'
    END AS SCHEMA_COMPATIBILITY_STATUS
FROM (
    SELECT 'quant_trade_cycle_scope' AS TABLE_NAME, 'active_projection_generation' AS COLUMN_NAME,
           'bigint' AS EXPECTED_COLUMN_TYPE, 'NO' AS EXPECTED_IS_NULLABLE, '0' AS EXPECTED_COLUMN_DEFAULT
    UNION ALL
    SELECT 'quant_trade_cycle_scope', 'next_projection_generation', 'bigint', 'NO', '1'
    UNION ALL
    SELECT 'quant_trade_cycle_scope', 'build_generation', 'bigint', 'YES', NULL
    UNION ALL
    SELECT 'quant_trade_cycle_scope', 'build_dirty_version', 'bigint', 'YES', NULL
    UNION ALL
    SELECT 'quant_trade_cycle_scope', 'build_token', 'varchar(64)', 'YES', NULL
    UNION ALL
    SELECT 'quant_trade_cycle_scope', 'build_lease_until', 'datetime(3)', 'YES', NULL
    UNION ALL
    SELECT 'quant_trade_cycle', 'projection_generation', 'bigint', 'NO', '0'
    UNION ALL
    SELECT 'quant_trade_cycle_fill', 'projection_generation', 'bigint', 'NO', '0'
) expected
LEFT JOIN information_schema.COLUMNS actual
    ON actual.TABLE_SCHEMA = DATABASE()
   AND actual.TABLE_NAME = expected.TABLE_NAME
   AND actual.COLUMN_NAME = expected.COLUMN_NAME
ORDER BY expected.TABLE_NAME, expected.COLUMN_NAME;

-- 7. 已存在的 generation 索引必须符合 migration 契约。
-- 仅按索引名存在不足以证明安全；唯一性、列组成/顺序、索引类型、可见性和非前缀列都必须匹配。
SELECT
    expected.TABLE_NAME,
    expected.INDEX_NAME,
    expected.EXPECTED_NON_UNIQUE,
    COALESCE(actual.NON_UNIQUE, -1) AS ACTUAL_NON_UNIQUE,
    expected.EXPECTED_INDEX_COLUMNS,
    COALESCE(actual.INDEX_COLUMNS, 'MISSING') AS ACTUAL_INDEX_COLUMNS,
    expected.EXPECTED_INDEX_TYPE,
    COALESCE(actual.INDEX_TYPE, 'MISSING') AS ACTUAL_INDEX_TYPE,
    COALESCE(actual.PREFIX_COLUMNS, -1) AS ACTUAL_PREFIX_COLUMNS,
    CASE
        WHEN actual.INDEX_NAME IS NULL THEN 'MISSING_WILL_BE_ADDED'
        WHEN actual.NON_UNIQUE <> expected.EXPECTED_NON_UNIQUE
          OR actual.INDEX_COLUMNS <> expected.EXPECTED_INDEX_COLUMNS
          OR actual.INDEX_TYPE <> expected.EXPECTED_INDEX_TYPE
          OR actual.PREFIX_COLUMNS <> 0
          OR actual.IS_VISIBLE <> 'YES'
            THEN 'BLOCK_INDEX_MISMATCH'
        ELSE 'OK'
    END AS INDEX_COMPATIBILITY_STATUS
FROM (
    SELECT 'quant_trade_cycle' AS TABLE_NAME, 'uk_quant_trade_cycle_generation_key' AS INDEX_NAME,
           0 AS EXPECTED_NON_UNIQUE, 'credential_id,symbol,projection_generation,cycle_key' AS EXPECTED_INDEX_COLUMNS,
           'BTREE' AS EXPECTED_INDEX_TYPE
    UNION ALL
    SELECT 'quant_trade_cycle', 'idx_quant_trade_cycle_active_opened', 1,
           'credential_id,symbol,projection_generation,opened_at,id', 'BTREE'
    UNION ALL
    SELECT 'quant_trade_cycle', 'idx_quant_trade_cycle_active_status', 1,
           'credential_id,symbol,projection_generation,status,opened_at,id', 'BTREE'
    UNION ALL
    SELECT 'quant_trade_cycle_fill', 'uk_quant_trade_cycle_fill_generation', 0,
           'credential_id,symbol,projection_generation,exchange_trade_id,allocation_seq', 'BTREE'
    UNION ALL
    SELECT 'quant_trade_cycle_fill', 'idx_quant_trade_cycle_fill_generation_cycle', 1,
           'cycle_id,projection_generation,fill_role,trade_time,id', 'BTREE'
) expected
LEFT JOIN (
    SELECT
        TABLE_NAME,
        INDEX_NAME,
        NON_UNIQUE,
        GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
        MAX(INDEX_TYPE) AS INDEX_TYPE,
        SUM(SUB_PART IS NOT NULL) AS PREFIX_COLUMNS,
        MAX(IS_VISIBLE) AS IS_VISIBLE
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME IN ('quant_trade_cycle', 'quant_trade_cycle_fill')
    GROUP BY TABLE_NAME, INDEX_NAME, NON_UNIQUE
) actual
    ON actual.TABLE_NAME = expected.TABLE_NAME
   AND actual.INDEX_NAME = expected.INDEX_NAME
ORDER BY expected.TABLE_NAME, expected.INDEX_NAME;

-- 执行门禁：
-- 1) 第一组 PREFLIGHT_STATUS 不得出现 BLOCK 或 CHECK_TABLE_ENGINE_OR_PRIVILEGE。
-- 2) 第六组 SCHEMA_COMPATIBILITY_STATUS 不得出现 BLOCK_SCHEMA_MISMATCH；MISSING_WILL_BE_ADDED 合法。
-- 3) 第七组 INDEX_COMPATIBILITY_STATUS 不得出现 BLOCK_INDEX_MISMATCH；MISSING_WILL_BE_ADDED 合法。
-- 4) 确认三张表均为 InnoDB，并记录估算行数、数据/索引体量及可用磁盘空间。
-- 5) 排查目标表 PENDING metadata locks 和持有目标表锁的长事务。
-- 6) 确认现有旧唯一索引/新 generation 索引状态与当前 migration 执行阶段一致。
-- 7) 维护窗口、备份和旧版 projection worker 停止确认后，再运行 V20261207_02。
-- 8) 第九组 UNIQUE_INDEX_COMPATIBILITY_STATUS 不得出现 BLOCK_UNEXPECTED_UNIQUE_INDEX；
--    迁移存储过程入口也会执行相同的未知唯一索引阻断。


-- 8. 旧唯一索引到 generation 唯一索引的连续性保护。
-- 迁移先创建并验证 generation 唯一索引，再删除旧唯一索引。
-- 因而每张投影表至少必须保有一条定义正确、可见且不含前缀列的唯一索引作为去重保护。
-- 旧索引或新索引若同名但定义错误，均阻断；不能只按索引名推断安全。
SELECT
    expected.TABLE_NAME,
    expected.LEGACY_INDEX_NAME,
    COALESCE(legacy.INDEX_COLUMNS, 'MISSING') AS LEGACY_INDEX_COLUMNS,
    COALESCE(legacy.NON_UNIQUE, -1) AS LEGACY_NON_UNIQUE,
    COALESCE(legacy.INDEX_TYPE, 'MISSING') AS LEGACY_INDEX_TYPE,
    COALESCE(legacy.IS_VISIBLE, 'MISSING') AS LEGACY_IS_VISIBLE,
    COALESCE(legacy.PREFIX_COLUMNS, -1) AS LEGACY_PREFIX_COLUMNS,
    expected.GENERATION_INDEX_NAME,
    COALESCE(generation.INDEX_COLUMNS, 'MISSING') AS GENERATION_INDEX_COLUMNS,
    COALESCE(generation.NON_UNIQUE, -1) AS GENERATION_NON_UNIQUE,
    COALESCE(generation.INDEX_TYPE, 'MISSING') AS GENERATION_INDEX_TYPE,
    COALESCE(generation.IS_VISIBLE, 'MISSING') AS GENERATION_IS_VISIBLE,
    COALESCE(generation.PREFIX_COLUMNS, -1) AS GENERATION_PREFIX_COLUMNS,
    CASE
        WHEN legacy.INDEX_NAME IS NOT NULL
         AND (legacy.NON_UNIQUE <> 0
           OR legacy.INDEX_COLUMNS <> expected.LEGACY_INDEX_COLUMNS
           OR legacy.INDEX_TYPE <> 'BTREE'
           OR legacy.PREFIX_COLUMNS <> 0
           OR legacy.IS_VISIBLE <> 'YES')
            THEN 'BLOCK_UNIQUENESS_GUARD'
        WHEN generation.INDEX_NAME IS NOT NULL
         AND (generation.NON_UNIQUE <> 0
           OR generation.INDEX_COLUMNS <> expected.GENERATION_INDEX_COLUMNS
           OR generation.INDEX_TYPE <> 'BTREE'
           OR generation.PREFIX_COLUMNS <> 0
           OR generation.IS_VISIBLE <> 'YES')
            THEN 'BLOCK_UNIQUENESS_GUARD'
        WHEN legacy.INDEX_NAME IS NOT NULL THEN 'GUARDED_BY_LEGACY_UNIQUE'
        WHEN generation.INDEX_NAME IS NOT NULL THEN 'GUARDED_BY_GENERATION_UNIQUE'
        ELSE 'BLOCK_UNIQUENESS_GUARD'
    END AS UNIQUENESS_GUARD_STATUS
FROM (
    SELECT 'quant_trade_cycle' AS TABLE_NAME,
           'uk_quant_trade_cycle_key' AS LEGACY_INDEX_NAME,
           'cycle_key' AS LEGACY_INDEX_COLUMNS,
           'uk_quant_trade_cycle_generation_key' AS GENERATION_INDEX_NAME,
           'credential_id,symbol,projection_generation,cycle_key' AS GENERATION_INDEX_COLUMNS
    UNION ALL
    SELECT 'quant_trade_cycle_fill',
           'uk_quant_trade_cycle_fill',
           'credential_id,symbol,exchange_trade_id,allocation_seq',
           'uk_quant_trade_cycle_fill_generation',
           'credential_id,symbol,projection_generation,exchange_trade_id,allocation_seq'
) expected
LEFT JOIN (
    SELECT TABLE_NAME, INDEX_NAME, NON_UNIQUE,
           GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
           MAX(INDEX_TYPE) AS INDEX_TYPE,
           SUM(SUB_PART IS NOT NULL) AS PREFIX_COLUMNS,
           MAX(IS_VISIBLE) AS IS_VISIBLE
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME IN ('quant_trade_cycle', 'quant_trade_cycle_fill')
    GROUP BY TABLE_NAME, INDEX_NAME, NON_UNIQUE
) legacy
    ON legacy.TABLE_NAME = expected.TABLE_NAME
   AND legacy.INDEX_NAME = expected.LEGACY_INDEX_NAME
LEFT JOIN (
    SELECT TABLE_NAME, INDEX_NAME, NON_UNIQUE,
           GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
           MAX(INDEX_TYPE) AS INDEX_TYPE,
           SUM(SUB_PART IS NOT NULL) AS PREFIX_COLUMNS,
           MAX(IS_VISIBLE) AS IS_VISIBLE
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME IN ('quant_trade_cycle', 'quant_trade_cycle_fill')
    GROUP BY TABLE_NAME, INDEX_NAME, NON_UNIQUE
) generation
    ON generation.TABLE_NAME = expected.TABLE_NAME
   AND generation.INDEX_NAME = expected.GENERATION_INDEX_NAME
ORDER BY expected.TABLE_NAME;


-- 9. 检查所有非主键唯一索引，避免自定义名称的旧唯一约束残留。
-- 自定义的 generation-agnostic unique index 可能在新旧 generation 之外继续约束同一业务键，
-- 使后续重建 generation 插入相同 cycle_key / exchange_trade_id 时发生冲突。
-- 仅允许权威结构中定义的旧唯一索引（迁移中间态）和 generation 唯一索引；其他唯一索引必须人工核对。
SELECT
    indexes.TABLE_NAME,
    indexes.INDEX_NAME,
    indexes.INDEX_COLUMNS,
    indexes.NON_UNIQUE,
    indexes.INDEX_TYPE,
    indexes.PREFIX_COLUMNS,
    indexes.IS_VISIBLE,
    CASE
        WHEN indexes.TABLE_NAME = 'quant_trade_cycle'
         AND indexes.INDEX_NAME = 'uk_quant_trade_cycle_key'
         AND indexes.INDEX_COLUMNS = 'cycle_key'
         AND indexes.INDEX_TYPE = 'BTREE'
         AND indexes.PREFIX_COLUMNS = 0
         AND indexes.IS_VISIBLE = 'YES'
            THEN 'EXPECTED_LEGACY_UNIQUE'
        WHEN indexes.TABLE_NAME = 'quant_trade_cycle'
         AND indexes.INDEX_NAME = 'uk_quant_trade_cycle_generation_key'
         AND indexes.INDEX_COLUMNS = 'credential_id,symbol,projection_generation,cycle_key'
         AND indexes.INDEX_TYPE = 'BTREE'
         AND indexes.PREFIX_COLUMNS = 0
         AND indexes.IS_VISIBLE = 'YES'
            THEN 'EXPECTED_GENERATION_UNIQUE'
        WHEN indexes.TABLE_NAME = 'quant_trade_cycle_fill'
         AND indexes.INDEX_NAME = 'uk_quant_trade_cycle_fill'
         AND indexes.INDEX_COLUMNS = 'credential_id,symbol,exchange_trade_id,allocation_seq'
         AND indexes.INDEX_TYPE = 'BTREE'
         AND indexes.PREFIX_COLUMNS = 0
         AND indexes.IS_VISIBLE = 'YES'
            THEN 'EXPECTED_LEGACY_UNIQUE'
        WHEN indexes.TABLE_NAME = 'quant_trade_cycle_fill'
         AND indexes.INDEX_NAME = 'uk_quant_trade_cycle_fill_generation'
         AND indexes.INDEX_COLUMNS = 'credential_id,symbol,projection_generation,exchange_trade_id,allocation_seq'
         AND indexes.INDEX_TYPE = 'BTREE'
         AND indexes.PREFIX_COLUMNS = 0
         AND indexes.IS_VISIBLE = 'YES'
            THEN 'EXPECTED_GENERATION_UNIQUE'
        ELSE 'BLOCK_UNEXPECTED_UNIQUE_INDEX'
    END AS UNIQUE_INDEX_COMPATIBILITY_STATUS
FROM (
    SELECT
        TABLE_NAME,
        INDEX_NAME,
        NON_UNIQUE,
        GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS INDEX_COLUMNS,
        MAX(INDEX_TYPE) AS INDEX_TYPE,
        SUM(SUB_PART IS NOT NULL) AS PREFIX_COLUMNS,
        MAX(IS_VISIBLE) AS IS_VISIBLE
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME IN ('quant_trade_cycle', 'quant_trade_cycle_fill')
      AND NON_UNIQUE = 0
      AND INDEX_NAME <> 'PRIMARY'
    GROUP BY TABLE_NAME, INDEX_NAME, NON_UNIQUE
) indexes
ORDER BY indexes.TABLE_NAME, indexes.INDEX_NAME;

-- 存储空间说明：
-- TABLESPACE_FREE_BYTES 是 InnoDB 表空间内可复用空间，不是主机文件系统可用磁盘空间。
-- 执行 INPLACE/LOCK=NONE 索引构建仍可能需要临时空间、redo/undo 空间和短暂 MDL。
-- 主机/云盘剩余容量必须由运维侧监控或云盘指标确认，本 SQL 无法可靠读取操作系统可用空间。
-- 新旧唯一索引同时存在会增加索引构建期间的临时空间；不得用 DATA_FREE 代替磁盘容量门禁。
