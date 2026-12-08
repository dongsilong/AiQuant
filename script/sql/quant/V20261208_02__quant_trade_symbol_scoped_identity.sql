-- Binance Futures trade IDs are scoped by symbol. Keep the main ledger identity
-- consistent with the raw-fill journal and strategy allocation ledgers.
ALTER TABLE quant_trade
    DROP INDEX uk_quant_trade,
    ADD UNIQUE INDEX uk_quant_trade (credential_id, symbol, exchange_trade_id);
