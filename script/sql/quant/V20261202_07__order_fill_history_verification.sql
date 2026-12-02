-- 在现有订单账本记录订单级成交历史完整性；不新增业务表。
ALTER TABLE quant_order
    ADD COLUMN fill_history_verified_quantity DECIMAL(36, 18) NULL COMMENT '最近一次已完整采集并持久化的订单成交数量',
    ADD COLUMN fill_history_verified_trade_count INT NULL COMMENT '最近一次已完整采集并持久化的订单成交笔数',
    ADD COLUMN fill_history_verified_at DATETIME NULL COMMENT '订单成交历史完整性核验时间（UTC）';
