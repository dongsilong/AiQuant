-- Read-only audit of Binance financial-event links to exact exchange fills.
-- A missing tradeId is reported only in coverage totals; it is not fabricated from symbol/time/amount.
SET TRANSACTION ISOLATION LEVEL REPEATABLE READ;
START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;

SELECT
    'A:TRADE_LINK_OR_STRATEGY_ATTRIBUTION_MISMATCH' AS audit_group,
    e.id AS financial_event_id,
    e.credential_id,
    e.symbol,
    e.exchange_trade_id,
    e.strategy_id AS financial_strategy_id,
    t.strategy_id AS fill_strategy_id,
    e.strategy_instance_id AS financial_instance_id,
    t.strategy_instance_id AS fill_instance_id,
    CASE
        WHEN t.id IS NULL THEN 'EXACT_FILL_NOT_FOUND'
        ELSE 'STRATEGY_ATTRIBUTION_MISMATCH'
    END AS finding
FROM quant_financial_event e
LEFT JOIN quant_trade t
    ON t.credential_id = e.credential_id
   AND t.symbol = e.symbol
   AND t.exchange_trade_id = e.exchange_trade_id
WHERE e.exchange_trade_id IS NOT NULL
  AND (
      t.id IS NULL
      OR NOT (e.strategy_id <=> t.strategy_id)
      OR NOT (e.strategy_instance_id <=> t.strategy_instance_id)
  )
ORDER BY e.credential_id, e.symbol, e.exchange_trade_id, e.id;

SELECT
    'B:LINKAGE_COVERAGE' AS audit_group,
    event_type,
    COUNT(*) AS event_count,
    SUM(exchange_trade_id IS NOT NULL) AS events_with_exact_trade_id,
    SUM(exchange_trade_id IS NULL) AS events_without_trade_id
FROM quant_financial_event
GROUP BY event_type
ORDER BY event_type;

SELECT
    'C:NON_POSITIVE_EXCHANGE_TRADE_ID' AS audit_group,
    id AS financial_event_id,
    credential_id,
    symbol,
    exchange_trade_id,
    event_type,
    'TRADE_ID_MUST_BE_POSITIVE' AS finding
FROM quant_financial_event
WHERE exchange_trade_id IS NOT NULL
  AND exchange_trade_id <= 0
ORDER BY credential_id, id;

COMMIT;
