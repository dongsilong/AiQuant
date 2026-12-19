-- Preserve Binance Income tradeId so commission/realized-PnL events can be linked to an exact fill.
-- Existing historical rows remain NULL: do not infer a trade from symbol/time/amount.
ALTER TABLE quant_financial_event
    ADD COLUMN exchange_trade_id BIGINT NULL DEFAULT NULL
        COMMENT 'Binance Income 直接关联的交易所成交ID，未知时为空'
        AFTER exchange_transaction_id,
    ADD INDEX idx_quant_financial_event_trade (credential_id, exchange_trade_id, symbol);
