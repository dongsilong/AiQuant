# KlineSlopeRateStrategy（V1）

## 定位

`KlineSlopeRateStrategy` 是当前从 `ruoyi-quant-init` 迁移到新架构的唯一生产策略。策略插件只计算 Entry / Exit / ProtectionSignal，不直接调用 Binance、Mapper、邮件或线程池。

## 参数语义

新开仓冻结 V3 保护参数、杠杆与持仓周期。V3 的硬止损比例来自 `localStopLossRate`（默认 0.05）；旧周期继续使用已冻结的规则与价格。V2 的触发来源仍为成交价。

`params_json`：

```json
{
  "entryAngleDegrees": 60,
  "entryMaDirectionFilterEnabled": true,
  "firstClosePositionRate": 0.50,
  "firstProfitTakingRate": 0.10,
  "localStopLossRate": 0.05,
  "stepRatio": 0.10
}
```

旧配置键 `stopLossRatio` / `StopLossRatio` 是 `localStopLossRate` 的兼容别名，显式新键优先；它们不是策略表的 `stop_loss_ratio` 列。

## 开仓

用实时成交价（或实时 KLINE close）和上一根 K 线开盘价计算角度。阈值比较不使用两位小数展示值。默认还需要最近七根闭合 1 分钟 K 线就绪：多头要求 MA5 > MA7，空头反之，相等不进场。MARK 事件不参与开仓。

开仓仍需通过行情新鲜度、仓位核验、风险控制和租约校验。数据库以 `credential_id + symbol + kline_open_time` 保证同账户、同交易对、同一根 K 线最多开仓一次。

## 止损、首次止盈与阶梯

- 成交确认后，先核验整仓 `HARD_STOP`。V3 的触发价按标记价 ROI 反算：多头 `L × (P-E)/P`，空头符号相反（`E` 为开仓价、`P` 为标记价）。
- `FIRST_TP` 是 `TAKE_PROFIT_MARKET`，目标数量从初始仓位冻结。部分成交只扣已确认数量；小于最小步长时可跳过首次分批止盈，不阻断硬止损。
- 阶梯的高水位仍按成交价 ROI（价格差除以开仓价，再乘杠杆）和已持久化的最高阶梯确定。最高回报率达到第 `n` 阶后，通过 `STEP_TP` 锁定 `(n-1) × stepRatio`；V3 在交易所用标记价触发，可以在首次止盈成交前生效。
- 本地兜底使用与该周期条件单相同的触发来源。V3 在新鲜 MARK 事件上检查；行情中断时查询带交易所时间的标记价，不用成交价或旧持仓快照顶替。兜底平仓仍先核实交易所订单和持仓，未知结果不重发。

## 通知

开仓、主动平仓、Binance 条件单导致的部分/全部平仓都会生成邮件通知。通知先写 `quant_notification` Outbox，再尝试发送；失败进入 `RETRY`，调度器指数退避重试，不因 SMTP
短时故障丢失通知，也不会因为邮件故障回滚交易。

收件人优先级：

1. `quant_risk_config.notification_emails`
2. 外部配置 `quant.notification.default-emails`

## 数据库升级

已有 V5 数据库执行 `quant_db_v6_migration.sql`；新库直接使用 `quant_db.sql`。
