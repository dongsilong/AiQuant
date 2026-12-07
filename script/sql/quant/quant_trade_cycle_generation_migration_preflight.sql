-- 交易周期 generation 迁移前只读预检。
-- 在目标 MySQL 8.4 上执行；本脚本仅 SELECT，不锁业务表、不修改数据或结构。
-- 先确认 INSTANT row-version 余量、表规模、metadata lock / 长事务和现有索引。
-- 预检结果为 BLOCK 或 CHECK 时，不要直接执行 V20261207_02。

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
    DATA_FREE AS FREE_BYTES,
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

-- 执行门禁：
-- 1) 第一组 PREFLIGHT_STATUS 不得出现 BLOCK 或 CHECK_TABLE_ENGINE_OR_PRIVILEGE。
-- 2) 确认三张表均为 InnoDB，并记录估算行数、数据/索引体量及可用磁盘空间。
-- 3) 排查目标表 PENDING metadata locks 和持有目标表锁的长事务。
-- 4) 确认现有旧唯一索引/新 generation 索引状态与当前 migration 执行阶段一致。
-- 5) 维护窗口、备份和旧版 projection worker 停止确认后，再运行 V20261207_02。
