-- Read-only cross-ledger audit for quant_trade, raw exchange fill journal and strategy allocation.
-- Run after V20261207_01__strategy_fill_financial_precision.sql.
-- Every comparison is per fill and keeps commission assets separate. This script performs no writes.
-- All twelve sections share one REPEATABLE READ consistent snapshot to avoid cross-query drift.
-- Run through one MySQL connection and do not execute DDL concurrently with this audit.
SET TRANSACTION ISOLATION LEVEL REPEATABLE READ;
START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;


SELECT 'A: MAIN_LEDGER_ALLOCATION_MISMATCH' AS audit_section;

-- A. Matching main-ledger and strategy-allocation rows with immutable fact differences.
-- quant_trade.position_side is the raw Binance side (LONG/SHORT/BOTH); allocation.position_side
-- is the strategy's logical direction. BOTH is valid for one-way mode and is not compared to LONG/SHORT.
SELECT t.credential_id, t.symbol, t.exchange_trade_id,
       t.strategy_id AS trade_strategy_id, a.strategy_id AS allocated_strategy_id,
       t.strategy_instance_id AS trade_instance_id, a.strategy_instance_id AS allocated_instance_id,
       t.quantity AS trade_qty, a.allocated_qty,
       t.price AS trade_price, a.allocated_price,
       t.commission AS trade_fee, a.allocated_fee,
       t.commission_asset AS trade_fee_asset, a.allocated_fee_asset,
       t.realized_pnl AS trade_realized_pnl, a.realized_pnl AS allocated_realized_pnl,
       t.exchange_order_id AS trade_order_id, a.exchange_order_id AS allocated_order_id,
       t.side AS trade_side, a.side AS allocated_side,
       t.position_side AS trade_position_side, a.position_side AS allocated_position_side
FROM quant_trade t
INNER JOIN quant_strategy_fill_allocation a
   ON a.credential_id = t.credential_id
  AND a.symbol = t.symbol
  AND a.exchange_trade_id = t.exchange_trade_id
WHERE NOT (t.strategy_id <=> a.strategy_id)
   OR NOT (t.strategy_instance_id <=> a.strategy_instance_id)
   OR NOT (t.quantity <=> a.allocated_qty)
   OR NOT (t.price <=> a.allocated_price)
   OR NOT (t.commission <=> a.allocated_fee)
   OR NOT (UPPER(t.commission_asset) <=> UPPER(a.allocated_fee_asset))
   OR NOT (t.realized_pnl <=> a.realized_pnl)
   OR NOT (t.exchange_order_id <=> a.exchange_order_id)
   OR NOT (UPPER(t.side) <=> UPPER(a.side))
   OR (UPPER(t.position_side) IN ('LONG', 'SHORT')
       AND NOT (UPPER(t.position_side) <=> UPPER(a.position_side)))
   OR NOT (a.trade_time <=> t.trade_time)
ORDER BY t.credential_id, t.symbol, t.exchange_trade_id;

SELECT 'B: ATTRIBUTED_JOURNAL_MAIN_LEDGER_MISMATCH' AS audit_section;

-- B. ATTRIBUTED raw facts that differ from, or have no matching, main-ledger facts.
SELECT j.credential_id, j.symbol, j.exchange_trade_id,
       j.quantity AS journal_qty, t.quantity AS trade_qty,
       j.price AS journal_price, t.price AS trade_price,
       j.commission AS journal_fee, t.commission AS trade_fee,
       j.commission_asset AS journal_fee_asset, t.commission_asset AS trade_fee_asset,
       j.realized_pnl AS journal_realized_pnl, t.realized_pnl AS trade_realized_pnl
FROM quant_strategy_fill_journal j
LEFT JOIN quant_trade t
   ON t.credential_id = j.credential_id
  AND t.symbol = j.symbol
  AND t.exchange_trade_id = j.exchange_trade_id
WHERE j.attribution_status = 'ATTRIBUTED'
  AND (
       t.id IS NULL
       OR NOT (j.exchange_order_id <=> t.exchange_order_id)
       OR NOT (j.side <=> t.side)
       OR NOT (j.position_side <=> t.position_side)
       OR NOT (j.quantity <=> t.quantity)
       OR NOT (j.price <=> t.price)
       OR NOT (j.commission <=> t.commission)
       OR NOT (UPPER(j.commission_asset) <=> UPPER(t.commission_asset))
       OR NOT (j.realized_pnl <=> t.realized_pnl)
       OR NOT (
           DATE_ADD(
               CAST(DATE_FORMAT(j.trade_time, '%Y-%m-%d %H:%i:%s') AS DATETIME),
               INTERVAL IF(MICROSECOND(j.trade_time) >= 500000, 1, 0) SECOND
           ) <=> t.trade_time
       )
  )
ORDER BY j.credential_id, j.symbol, j.exchange_trade_id;

SELECT 'C: MAIN_LEDGER_WITHOUT_EXACT_ALLOCATION' AS audit_section;

-- C. Strategy-owned main-ledger fills without an exact strategy allocation.
-- Rows with only one ownership field populated are included for review, not silently ignored.
SELECT t.credential_id, t.strategy_id, t.strategy_instance_id,
       t.symbol, t.exchange_trade_id, t.exchange_order_id,
       t.side, t.position_side, t.quantity, t.price, t.trade_time,
       CASE
           WHEN t.strategy_id IS NULL OR t.strategy_instance_id IS NULL THEN 'PARTIAL_STRATEGY_OWNERSHIP'
           ELSE 'MISSING_STRATEGY_ALLOCATION'
       END AS audit_reason
FROM quant_trade t
LEFT JOIN quant_strategy_fill_allocation a
   ON a.credential_id = t.credential_id
  AND a.symbol = t.symbol
  AND a.exchange_trade_id = t.exchange_trade_id
WHERE (t.strategy_id IS NOT NULL OR t.strategy_instance_id IS NOT NULL)
  AND a.id IS NULL
ORDER BY t.credential_id, t.symbol, t.exchange_trade_id;

SELECT 'D: ALLOCATION_WITHOUT_MAIN_LEDGER_FILL' AS audit_section;

-- D. Strategy allocations without an exact main-ledger fill.
SELECT a.credential_id, a.strategy_id, a.strategy_instance_id,
       a.symbol, a.exchange_trade_id, a.exchange_order_id,
       a.side, a.position_side, a.fill_role, a.position_cycle_key,
       a.allocated_qty, a.allocated_price, a.allocated_fee, a.allocated_fee_asset,
       a.realized_pnl, a.trade_time
FROM quant_strategy_fill_allocation a
LEFT JOIN quant_trade t
   ON t.credential_id = a.credential_id
  AND t.symbol = a.symbol
  AND t.exchange_trade_id = a.exchange_trade_id
WHERE t.id IS NULL
ORDER BY a.credential_id, a.symbol, a.exchange_trade_id;

SELECT 'E: MAIN_LEDGER_FILL_IDENTITY_INDEX' AS audit_section;

-- E. The main ledger must use the same symbol-scoped exchange fill identity as
-- the raw journal and strategy allocation. Any credential-wide TradeId unique
-- key can reject valid fills when two symbols use the same numeric TradeId.
SELECT
    'E:MAIN_LEDGER_FILL_IDENTITY_INDEX' AS audit_section,
    COALESCE((
        SELECT GROUP_CONCAT(
            CONCAT(index_name, '=', index_columns, ',type=', index_type, ',visible=', is_visible, ',prefix_columns=', has_prefix_columns)
            ORDER BY index_name SEPARATOR '|'
        )
        FROM (
            SELECT index_name,
                   GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') AS index_columns,
                   MAX(index_type) AS index_type,
                   MAX(is_visible) AS is_visible,
                   MAX(sub_part IS NOT NULL) AS has_prefix_columns
            FROM information_schema.statistics
            WHERE table_schema = DATABASE()
              AND table_name = 'quant_trade'
              AND non_unique = 0
            GROUP BY index_name
        ) current_indexes
    ), 'MISSING') AS current_definition,
    CASE
        WHEN EXISTS (
            SELECT 1
            FROM (
                SELECT index_name,
                       GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') AS index_columns,
                       MAX(non_unique) AS non_unique,
                       MAX(index_type) AS index_type,
                       MAX(is_visible) AS is_visible,
                       MAX(sub_part IS NOT NULL) AS has_prefix_columns
                FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'quant_trade'
                  AND non_unique = 0
                GROUP BY index_name
            ) current_indexes
            WHERE index_name = 'uk_quant_trade'
              AND index_columns = 'credential_id,exchange_trade_id'
              AND non_unique = 0
              AND index_type = 'BTREE'
              AND is_visible = 'YES'
              AND has_prefix_columns = 0
              AND NOT EXISTS (
                  SELECT 1
                  FROM (
                      SELECT index_name,
                             GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') AS index_columns
                      FROM information_schema.statistics
                      WHERE table_schema = DATABASE()
                        AND table_name = 'quant_trade'
                        AND non_unique = 0
                      GROUP BY index_name
                  ) other_indexes
                  WHERE other_indexes.index_name <> 'uk_quant_trade'
                    AND other_indexes.index_columns IN (
                        'credential_id,exchange_trade_id',
                        'exchange_trade_id,credential_id'
                    )
              )
              AND NOT EXISTS (
                  SELECT 1
                  FROM (
                      SELECT index_name,
                             GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') AS index_columns
                      FROM information_schema.statistics
                      WHERE table_schema = DATABASE()
                        AND table_name = 'quant_trade'
                        AND non_unique = 0
                      GROUP BY index_name
                  ) symbol_scoped_indexes
                  WHERE symbol_scoped_indexes.index_columns IN (
                      'credential_id,symbol,exchange_trade_id',
                      'credential_id,exchange_trade_id,symbol',
                      'symbol,credential_id,exchange_trade_id',
                      'symbol,exchange_trade_id,credential_id',
                      'exchange_trade_id,credential_id,symbol',
                      'exchange_trade_id,symbol,credential_id'
                  )
              )
        ) THEN 'READY_TO_MIGRATE_EXPECTED_LEGACY_INDEX'
        WHEN EXISTS (
            SELECT 1
            FROM (
                SELECT index_name,
                       GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') AS index_columns,
                       MAX(non_unique) AS non_unique
                FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'quant_trade'
                  AND non_unique = 0
                GROUP BY index_name
            ) current_indexes
            WHERE index_columns IN (
                  'credential_id,exchange_trade_id',
                  'exchange_trade_id,credential_id'
              )
              AND non_unique = 0
        ) THEN 'BLOCK_GLOBAL_TRADE_ID_UNIQUENESS'
        WHEN EXISTS (
            SELECT 1
            FROM (
                SELECT index_name,
                       GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') AS index_columns,
                       MAX(non_unique) AS non_unique,
                       MAX(index_type) AS index_type,
                       MAX(is_visible) AS is_visible,
                       MAX(sub_part IS NOT NULL) AS has_prefix_columns
                FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'quant_trade'
                  AND non_unique = 0
                GROUP BY index_name
            ) current_indexes
            WHERE index_columns = 'credential_id,symbol,exchange_trade_id'
              AND non_unique = 0
              AND index_type = 'BTREE'
              AND is_visible = 'YES'
              AND has_prefix_columns = 0
        ) THEN 'OK_SYMBOL_SCOPED_UNIQUE_INDEX'
        ELSE 'BLOCK_MISSING_OR_INVALID_TRADE_ID_UNIQUENESS'
    END AS finding;

SELECT 'F: RAW_FILL_FACT_BACKLOG' AS audit_section;

-- F. Raw fill status backlog and missing financial-fact counts.
-- NULL is UNKNOWN, never an implicit zero; fee totals must remain grouped by asset.
SELECT attribution_status, COUNT(*) AS fill_count,
       SUM(quantity IS NULL) AS missing_quantity,
       SUM(price IS NULL) AS missing_price,
       SUM(commission IS NULL) AS missing_commission,
       SUM(commission_asset IS NULL) AS missing_commission_asset,
       SUM(realized_pnl IS NULL) AS missing_realized_pnl,
       MIN(trade_time) AS first_trade_time,
       MAX(trade_time) AS last_trade_time
FROM quant_strategy_fill_journal
GROUP BY attribution_status
ORDER BY attribution_status;


SELECT 'G: ALLOCATION_ORDER_INTENT_MISMATCH' AS audit_section;

-- G. Existing strategy allocations that disagree with their immutable exact-order intent.
-- Only rows WITH an intent are compared here. Legacy allocations without an order-intent
-- row are reported separately below because pre-intent history may legitimately lack it.
SELECT a.credential_id, a.symbol, a.exchange_trade_id, a.exchange_order_id,
       a.strategy_id AS allocated_strategy_id, i.strategy_id AS intent_strategy_id,
       a.strategy_instance_id AS allocated_instance_id, i.strategy_instance_id AS intent_instance_id,
       a.side AS allocated_exchange_side, i.exchange_side AS intent_exchange_side,
       a.position_side AS allocated_position_side, i.position_side AS intent_position_side,
       a.fill_role AS allocated_fill_role, i.fill_role AS intent_fill_role,
       a.position_cycle_key AS allocated_cycle_key, i.position_cycle_key AS intent_cycle_key
FROM quant_strategy_fill_allocation a
INNER JOIN quant_strategy_order_intent i
   ON i.credential_id = a.credential_id
  AND i.symbol = a.symbol
  AND i.exchange_order_id = a.exchange_order_id
WHERE NOT (a.strategy_id <=> i.strategy_id)
   OR NOT (a.strategy_instance_id <=> i.strategy_instance_id)
   OR NOT (UPPER(a.side) <=> UPPER(i.exchange_side))
   OR NOT (UPPER(a.position_side) <=> UPPER(i.position_side))
   OR NOT (UPPER(a.fill_role) <=> UPPER(i.fill_role))
   OR NOT (a.position_cycle_key <=> i.position_cycle_key)
ORDER BY a.credential_id, a.symbol, a.exchange_trade_id;

SELECT 'H: ATTRIBUTED_JOURNAL_WITHOUT_ALLOCATION' AS audit_section;

-- H. ATTRIBUTED raw exchange facts must have an exact immutable strategy allocation.
-- Allocation and journal status are committed in the same reconciliation transaction.
SELECT j.credential_id, j.symbol, j.exchange_trade_id, j.exchange_order_id,
       j.attribution_status, j.status_reason, j.trade_time,
       j.quantity, j.price, j.commission, j.commission_asset, j.realized_pnl
FROM quant_strategy_fill_journal j
LEFT JOIN quant_strategy_fill_allocation a
   ON a.credential_id = j.credential_id
  AND a.symbol = j.symbol
  AND a.exchange_trade_id = j.exchange_trade_id
WHERE j.attribution_status = 'ATTRIBUTED'
  AND a.id IS NULL
ORDER BY j.credential_id, j.symbol, j.exchange_trade_id;

SELECT 'I: LEGACY_ALLOCATION_WITHOUT_INTENT_REVIEW_ONLY' AS audit_section;

-- I. Legacy allocations without an exact order-intent row are review-only, not automatic failures.
-- Older fills can predate immutable order-intent persistence, so the absence alone is not
-- proof of incorrect attribution. Use source order/history facts to resolve these rows.
SELECT a.credential_id, a.symbol, a.exchange_trade_id, a.exchange_order_id,
       a.strategy_id, a.strategy_instance_id, a.side, a.position_side,
       a.fill_role, a.position_cycle_key, a.trade_time
FROM quant_strategy_fill_allocation a
LEFT JOIN quant_strategy_order_intent i
   ON i.credential_id = a.credential_id
  AND i.symbol = a.symbol
  AND i.exchange_order_id = a.exchange_order_id
WHERE i.exchange_order_id IS NULL
ORDER BY a.credential_id, a.symbol, a.exchange_trade_id;

SELECT 'J: CONFLICT_JOURNAL_WITH_EXISTING_STRATEGY_OWNERSHIP' AS audit_section;

-- J. A conflicted raw exchange fill must not silently coexist with a strategy-owned main
-- ledger row or an existing strategy allocation. This is review-only: keep both ledgers
-- untouched because the first immutable exchange fact may still be the correct allocation.
SELECT j.credential_id, j.symbol, j.exchange_trade_id, j.exchange_order_id,
       j.attribution_status, j.status_reason,
       t.strategy_id AS main_strategy_id, t.strategy_instance_id AS main_strategy_instance_id,
       a.strategy_id AS allocated_strategy_id, a.strategy_instance_id AS allocated_instance_id,
       CASE
           WHEN a.id IS NOT NULL THEN 'CONFLICT_WITH_EXISTING_STRATEGY_ALLOCATION'
           ELSE 'CONFLICT_WITH_MAIN_LEDGER_STRATEGY_OWNERSHIP'
       END AS audit_reason
FROM quant_strategy_fill_journal j
LEFT JOIN quant_trade t
   ON t.credential_id = j.credential_id
  AND t.symbol = j.symbol
  AND t.exchange_trade_id = j.exchange_trade_id
LEFT JOIN quant_strategy_fill_allocation a
   ON a.credential_id = j.credential_id
  AND a.symbol = j.symbol
  AND a.exchange_trade_id = j.exchange_trade_id
WHERE j.attribution_status = 'CONFLICT'
  AND (a.id IS NOT NULL OR t.strategy_id IS NOT NULL OR t.strategy_instance_id IS NOT NULL)
ORDER BY j.credential_id, j.symbol, j.exchange_trade_id;


SELECT 'K: STRATEGY_POSITION_QUANTITY_RECONCILIATION' AS audit_section;

-- K. Compare active strategy state, immutable cycle allocations and the latest stored
-- account position snapshot by exact credential/symbol/logical side.
-- Missing rows and NULL quantities remain UNKNOWN, never implicit zero.
-- A non-NULL snapshot_started_at means position synchronization is in progress.
-- This query does not certify snapshot freshness; inspect exchange_position_updated_at.
WITH state_scope AS (
    SELECT si.credential_id, UPPER(sym.symbol) AS symbol,
           CASE
               WHEN ps.leg_key IN ('LONG','SHORT') THEN ps.leg_key
               WHEN ps.leg_key='SINGLE' THEN UPPER(ps.direction)
               ELSE NULL
           END AS position_side,
           COUNT(*) AS state_row_count,
           SUM(ps.position_qty) AS state_position_qty,
           SUM(ps.position_qty IS NULL) AS null_state_quantity_count,
           SUM(ps.position_cycle_key IS NULL OR TRIM(ps.position_cycle_key)='') AS missing_state_cycle_count,
           SUM(ps.pending_action IS NOT NULL OR ps.status IN ('OPEN_PENDING','EXIT_PENDING')) AS pending_state_count,
           SUM(ps.recovery_required='1' OR ps.unsafe_recovery='1') AS recovery_blocker_count
    FROM quant_strategy_position_state ps
    LEFT JOIN quant_strategy_instance si ON si.id=ps.instance_id
    LEFT JOIN quant_strategy_symbol ss ON ss.id=si.strategy_symbol_id
    LEFT JOIN quant_symbol sym ON sym.id=ss.symbol_id
    WHERE ps.status <> 'CLOSED'
      AND si.id IS NOT NULL
      AND sym.symbol IS NOT NULL
    GROUP BY si.credential_id, UPPER(sym.symbol),
             CASE
                 WHEN ps.leg_key IN ('LONG','SHORT') THEN ps.leg_key
                 WHEN ps.leg_key='SINGLE' THEN UPPER(ps.direction)
                 ELSE NULL
             END
),
allocation_scope AS (
    SELECT credential_id, UPPER(symbol) AS symbol, UPPER(position_side) AS position_side,
           COUNT(*) AS allocation_row_count,
           SUM(CASE WHEN fill_role='OPEN' THEN allocated_qty
                    WHEN fill_role='CLOSE' THEN -allocated_qty END) AS allocated_net_qty,
           SUM(position_cycle_key IS NULL OR TRIM(position_cycle_key)=''
               OR fill_role IS NULL OR fill_role NOT IN ('OPEN','CLOSE')) AS invalid_allocation_count
    FROM quant_strategy_fill_allocation
    WHERE UPPER(position_side) IN ('LONG','SHORT')
    GROUP BY credential_id, UPPER(symbol), UPPER(position_side)
),
exchange_scope AS (
    SELECT credential_id, UPPER(symbol) AS symbol, UPPER(position_side) AS position_side,
           COUNT(*) AS exchange_position_row_count,
           SUM(quantity) AS exchange_position_qty,
           MAX(updated_at) AS exchange_position_updated_at
    FROM quant_position
    WHERE UPPER(position_side) IN ('LONG','SHORT')
    GROUP BY credential_id, UPPER(symbol), UPPER(position_side)
),
scope_blockers AS (
    SELECT credential_id, symbol, SUM(blocker_count) AS unresolved_source_count
    FROM (
        SELECT t.credential_id, UPPER(t.symbol) AS symbol, COUNT(*) AS blocker_count
        FROM quant_trade t
        LEFT JOIN quant_strategy_fill_allocation a
          ON a.credential_id=t.credential_id AND a.symbol=t.symbol
         AND a.exchange_trade_id=t.exchange_trade_id
        WHERE a.id IS NULL
        GROUP BY t.credential_id, UPPER(t.symbol)
        UNION ALL
        SELECT j.credential_id, UPPER(j.symbol) AS symbol, COUNT(*) AS blocker_count
        FROM quant_strategy_fill_journal j
        WHERE j.attribution_status <> 'ATTRIBUTED'
        GROUP BY j.credential_id, UPPER(j.symbol)
        UNION ALL
        SELECT a.credential_id, UPPER(a.symbol) AS symbol, COUNT(*) AS blocker_count
        FROM quant_strategy_fill_allocation a
        WHERE a.position_side NOT IN ('LONG','SHORT') OR a.position_side IS NULL
           OR a.fill_role NOT IN ('OPEN','CLOSE') OR a.fill_role IS NULL
           OR a.position_cycle_key IS NULL OR TRIM(a.position_cycle_key)=''
        GROUP BY a.credential_id, UPPER(a.symbol)
        UNION ALL
        -- An orphan allocation cannot be treated as a verified source of position quantity.
        SELECT a.credential_id, UPPER(a.symbol) AS symbol, COUNT(*) AS blocker_count
        FROM quant_strategy_fill_allocation a
        LEFT JOIN quant_trade t
          ON t.credential_id=a.credential_id AND t.symbol=a.symbol
         AND t.exchange_trade_id=a.exchange_trade_id
        WHERE t.id IS NULL
        GROUP BY a.credential_id, UPPER(a.symbol)
        UNION ALL
        -- Any immutable fill fact or ownership mismatch invalidates the quantity comparison.
        SELECT t.credential_id, UPPER(t.symbol) AS symbol, COUNT(*) AS blocker_count
        FROM quant_trade t
        JOIN quant_strategy_fill_allocation a
          ON a.credential_id=t.credential_id AND a.symbol=t.symbol
         AND a.exchange_trade_id=t.exchange_trade_id
        WHERE NOT (a.exchange_order_id <=> t.exchange_order_id)
           OR NOT (a.strategy_id <=> t.strategy_id)
           OR NOT (a.strategy_instance_id <=> t.strategy_instance_id)
           OR NOT (UPPER(a.side) <=> UPPER(t.side))
           OR (UPPER(t.position_side) IN ('LONG','SHORT')
               AND NOT (UPPER(t.position_side) <=> UPPER(a.position_side)))
           OR NOT (a.allocated_qty <=> t.quantity)
           OR NOT (a.allocated_price <=> t.price)
           OR NOT (a.allocated_fee <=> t.commission)
           OR NOT (UPPER(a.allocated_fee_asset) <=> UPPER(t.commission_asset))
           OR NOT (a.realized_pnl <=> t.realized_pnl)
           OR NOT (a.trade_time <=> t.trade_time)
        GROUP BY t.credential_id, UPPER(t.symbol)
        UNION ALL
        -- ATTRIBUTED journal facts must still have an exact allocation and matching main-ledger facts.
        SELECT j.credential_id, UPPER(j.symbol) AS symbol, COUNT(*) AS blocker_count
        FROM quant_strategy_fill_journal j
        LEFT JOIN quant_strategy_fill_allocation a
          ON a.credential_id=j.credential_id AND a.symbol=j.symbol
         AND a.exchange_trade_id=j.exchange_trade_id
        WHERE j.attribution_status='ATTRIBUTED' AND a.id IS NULL
        GROUP BY j.credential_id, UPPER(j.symbol)
        UNION ALL
        SELECT j.credential_id, UPPER(j.symbol) AS symbol, COUNT(*) AS blocker_count
        FROM quant_strategy_fill_journal j
        LEFT JOIN quant_trade t
          ON t.credential_id=j.credential_id AND t.symbol=j.symbol
         AND t.exchange_trade_id=j.exchange_trade_id
        WHERE j.attribution_status='ATTRIBUTED'
          AND (t.id IS NULL
            OR NOT (j.exchange_order_id <=> t.exchange_order_id)
            OR NOT (UPPER(j.side) <=> UPPER(t.side))
            OR NOT (UPPER(j.position_side) <=> UPPER(t.position_side))
            OR NOT (j.quantity <=> t.quantity)
            OR NOT (j.price <=> t.price)
            OR NOT (j.commission <=> t.commission)
            OR NOT (UPPER(j.commission_asset) <=> UPPER(t.commission_asset))
            OR NOT (j.realized_pnl <=> t.realized_pnl)
            OR NOT (
                DATE_ADD(
                    CAST(DATE_FORMAT(j.trade_time, '%Y-%m-%d %H:%i:%s') AS DATETIME),
                    INTERVAL IF(MICROSECOND(j.trade_time) >= 500000, 1, 0) SECOND
                ) <=> t.trade_time
            ))
        GROUP BY j.credential_id, UPPER(j.symbol)
        UNION ALL
        -- A present immutable order intent that disagrees with an allocation blocks attribution confidence.
        SELECT a.credential_id, UPPER(a.symbol) AS symbol, COUNT(*) AS blocker_count
        FROM quant_strategy_fill_allocation a
        JOIN quant_strategy_order_intent i
          ON i.credential_id=a.credential_id AND i.symbol=a.symbol
         AND i.exchange_order_id=a.exchange_order_id
        WHERE NOT (a.strategy_id <=> i.strategy_id)
           OR NOT (a.strategy_instance_id <=> i.strategy_instance_id)
           OR NOT (UPPER(a.side) <=> UPPER(i.exchange_side))
           OR NOT (UPPER(a.position_side) <=> UPPER(i.position_side))
           OR NOT (UPPER(a.fill_role) <=> UPPER(i.fill_role))
           OR NOT (a.position_cycle_key <=> i.position_cycle_key)
        GROUP BY a.credential_id, UPPER(a.symbol)
    ) blockers
    GROUP BY credential_id, symbol
),
scopes AS (
    SELECT credential_id, symbol, position_side FROM state_scope
    UNION
    SELECT credential_id, symbol, position_side FROM allocation_scope
    UNION
    SELECT credential_id, symbol, position_side FROM exchange_scope
)
SELECT scopes.credential_id, scopes.symbol, scopes.position_side,
       st.state_row_count, st.state_position_qty, st.null_state_quantity_count,
       st.missing_state_cycle_count, st.pending_state_count, st.recovery_blocker_count,
       al.allocation_row_count, al.allocated_net_qty, al.invalid_allocation_count,
       ex.exchange_position_row_count, ex.exchange_position_qty, ex.exchange_position_updated_at,
       fence.snapshot_started_at AS position_snapshot_started_at,
       COALESCE(sb.unresolved_source_count,0) AS unresolved_source_count,
       CASE
           WHEN st.state_row_count > 0 AND al.allocation_row_count > 0
            AND st.null_state_quantity_count=0 AND st.missing_state_cycle_count=0
            AND st.pending_state_count=0 AND st.recovery_blocker_count=0
            AND al.invalid_allocation_count=0
            AND COALESCE(sb.unresolved_source_count,0)=0
           THEN st.state_position_qty-al.allocated_net_qty
           ELSE NULL
       END AS state_vs_allocation_delta,
       CASE
           WHEN st.state_row_count > 0 AND ex.exchange_position_row_count > 0
            AND st.null_state_quantity_count=0 AND st.missing_state_cycle_count=0
            AND st.pending_state_count=0 AND st.recovery_blocker_count=0
            AND COALESCE(sb.unresolved_source_count,0)=0
            AND fence.snapshot_started_at IS NULL
           THEN st.state_position_qty-ex.exchange_position_qty
           ELSE NULL
       END AS state_vs_exchange_snapshot_delta
FROM scopes
LEFT JOIN state_scope st
  ON st.credential_id=scopes.credential_id AND st.symbol=scopes.symbol
 AND st.position_side=scopes.position_side
LEFT JOIN allocation_scope al
  ON al.credential_id=scopes.credential_id AND al.symbol=scopes.symbol
 AND al.position_side=scopes.position_side
LEFT JOIN exchange_scope ex
  ON ex.credential_id=scopes.credential_id AND ex.symbol=scopes.symbol
 AND ex.position_side=scopes.position_side
LEFT JOIN scope_blockers sb
  ON sb.credential_id=scopes.credential_id AND sb.symbol=scopes.symbol
LEFT JOIN quant_position_sync_fence fence
  ON fence.credential_id=scopes.credential_id
ORDER BY scopes.credential_id, scopes.symbol, scopes.position_side;

SELECT 'L: STRATEGY_POSITION_RECONCILIATION_BLOCKERS' AS audit_section;

-- L. Explicit blockers omitted from K's comparable LONG/SHORT groups.
-- BOTH account positions are shown separately and are never equated to LONG or SHORT.
SELECT 'ACTIVE_STATE_IDENTITY_OR_LIFECYCLE_BLOCKER' AS issue_type,
       si.credential_id, sym.symbol,
       CASE WHEN ps.leg_key IN ('LONG','SHORT') THEN ps.leg_key
            WHEN ps.leg_key='SINGLE' THEN UPPER(ps.direction) END AS position_side,
       ps.instance_id, ps.position_cycle_key, CAST(ps.id AS CHAR) AS reference_id,
       ps.position_qty AS quantity,
       CONCAT_WS(',',
           IF(si.id IS NULL,'INSTANCE_MISSING',NULL),
           IF(sym.symbol IS NULL,'SYMBOL_MAPPING_MISSING',NULL),
           IF(ps.leg_key NOT IN ('SINGLE','LONG','SHORT') OR ps.leg_key IS NULL,'INVALID_LEG_KEY',NULL),
           IF(ps.leg_key='SINGLE' AND (ps.direction IS NULL OR UPPER(ps.direction) NOT IN ('LONG','SHORT')),'INVALID_DIRECTION',NULL),
           IF(ps.position_qty IS NULL,'POSITION_QUANTITY_UNKNOWN',NULL),
           IF(ps.position_cycle_key IS NULL OR TRIM(ps.position_cycle_key)='','POSITION_CYCLE_UNKNOWN',NULL),
           IF(ps.pending_action IS NOT NULL OR ps.status IN ('OPEN_PENDING','EXIT_PENDING'),'PENDING_EXECUTION',NULL),
           IF(ps.recovery_required='1' OR ps.unsafe_recovery='1','RECOVERY_BLOCKED',NULL)
       ) AS detail
FROM quant_strategy_position_state ps
LEFT JOIN quant_strategy_instance si ON si.id=ps.instance_id
LEFT JOIN quant_strategy_symbol ss ON ss.id=si.strategy_symbol_id
LEFT JOIN quant_symbol sym ON sym.id=ss.symbol_id
WHERE ps.status <> 'CLOSED'
  AND (si.id IS NULL OR sym.symbol IS NULL
       OR ps.leg_key NOT IN ('SINGLE','LONG','SHORT') OR ps.leg_key IS NULL
       OR (ps.leg_key='SINGLE' AND (ps.direction IS NULL OR UPPER(ps.direction) NOT IN ('LONG','SHORT')))
       OR ps.position_qty IS NULL
       OR ps.position_cycle_key IS NULL OR TRIM(ps.position_cycle_key)=''
       OR ps.pending_action IS NOT NULL OR ps.status IN ('OPEN_PENDING','EXIT_PENDING')
       OR ps.recovery_required='1' OR ps.unsafe_recovery='1')
UNION ALL
SELECT 'ALLOCATION_IDENTITY_OR_ROLE_BLOCKER',
       a.credential_id, a.symbol, a.position_side,
       a.strategy_instance_id, a.position_cycle_key, CAST(a.exchange_trade_id AS CHAR),
       a.allocated_qty,
       CONCAT_WS(',',
           IF(a.position_side NOT IN ('LONG','SHORT') OR a.position_side IS NULL,'INVALID_POSITION_SIDE',NULL),
           IF(a.fill_role NOT IN ('OPEN','CLOSE') OR a.fill_role IS NULL,'INVALID_FILL_ROLE',NULL),
           IF(a.position_cycle_key IS NULL OR TRIM(a.position_cycle_key)='','POSITION_CYCLE_UNKNOWN',NULL)
       )
FROM quant_strategy_fill_allocation a
WHERE a.position_side NOT IN ('LONG','SHORT') OR a.position_side IS NULL
   OR a.fill_role NOT IN ('OPEN','CLOSE') OR a.fill_role IS NULL
   OR a.position_cycle_key IS NULL OR TRIM(a.position_cycle_key)=''
UNION ALL
SELECT 'TRADE_WITHOUT_VERIFIED_ALLOCATION',
       t.credential_id, t.symbol, t.position_side,
       t.strategy_instance_id, NULL, CAST(t.exchange_trade_id AS CHAR),
       t.quantity,
       CASE WHEN t.strategy_id IS NOT NULL OR t.strategy_instance_id IS NOT NULL
            THEN 'STRATEGY_OWNED_OR_PARTIAL_TRADE_WITHOUT_EXACT_ALLOCATION'
            ELSE 'TRADE_OWNERSHIP_UNRESOLVED_NO_EXACT_ALLOCATION' END
FROM quant_trade t
LEFT JOIN quant_strategy_fill_allocation a
  ON a.credential_id=t.credential_id AND a.symbol=t.symbol
 AND a.exchange_trade_id=t.exchange_trade_id
WHERE a.id IS NULL
UNION ALL
SELECT 'UNRESOLVED_RAW_FILL_JOURNAL',
       j.credential_id, j.symbol, j.position_side,
       NULL, NULL, CAST(j.exchange_trade_id AS CHAR),
       j.quantity, CONCAT(j.attribution_status,':',COALESCE(j.status_reason,''))
FROM quant_strategy_fill_journal j
WHERE j.attribution_status <> 'ATTRIBUTED'
UNION ALL
SELECT 'ONE_WAY_BOTH_POSITION_NOT_SIDE_COMPARABLE',
       p.credential_id, p.symbol, 'BOTH',
       NULL, NULL, CAST(p.id AS CHAR),
       p.quantity, 'BOTH is not compared with strategy LONG/SHORT, preserve signed account quantity for separate net-position review'
FROM quant_position p
WHERE UPPER(p.position_side)='BOTH'
ORDER BY issue_type, credential_id, symbol, reference_id;

COMMIT;

COMMIT;
