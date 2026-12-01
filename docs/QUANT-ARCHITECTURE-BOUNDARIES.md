# 量化模块架构边界

本文定义量化模块的职责分类和依赖约束。当前代码按渐进式迁移执行；目标包结构不代表所有目录已完成迁移。

## 一、职责分类

### 1. 量化公共基础设施

为所有策略提供，不拥有任何具体策略的信号规则或参数语义：

- `account`、`credential`：账户事实、凭证生命周期和权限。
- `exchange`：交易所协议、网关、历史数据采集和适配器。
- `market`：行情订阅、行情缓存、市场数据和账户流。
- `execution`：订单执行、派发、执行事实和恢复流程。
- `protection`：交易所保护单、本地镜像保护和保护单恢复。
- `risk`：开仓容量、LIVE门禁和风险限制。
- `reconcile`：交易所事实采集与只读对账。
- `position`、`finance`、`notification`：通用持仓、财务事实和通知能力。
- `runtime` 中不依赖具体策略编码的监督、租约、运行协调能力。

公共基础设施不得根据策略编码判断策略业务规则，不得直接依赖某个策略实现类。

### 2. 策略公共框架

服务所有策略，但不包含具体策略的业务规则：

- 插件契约、策略描述和参数元数据。
- 插件注册、版本解析和生命周期扩展协议。
- 纯计算上下文、通用入场/退出信号协议。
- 通用行情指标输入和遥测协议。
- 策略运行与量化基础设施之间的端口契约。

策略公共框架不得依赖具体策略实现；策略公共协议只承载跨策略稳定语义。

### 3. 策略独立实现

每个策略在自己的命名空间内拥有：

- 参数定义、默认值、参数校验和参数快照语义。
- 信号计算、入场/出场条件和策略专属指标解释。
- 专属运行状态、策略生命周期扩展和专属恢复流程。
- 策略专属持仓周期语义、保护规则编排（底层保护单能力仍由公共基础设施提供）。

当前策略标识至少包括 `kline_slope_rate` 和 `dual_hedge_slope`。二者不得直接导入对方实现包，也不得通过共享运行时类互相调用。

## 二、目标包结构

```text
quant/
  account/ credential/ exchange/ market/
  execution/ protection/ risk/ reconcile/
  position/ finance/ notification/
  runtime/
    engine/ coordination/ state/ scheduler/
  strategy/
    api/ registry/
    StrategyRuntimeExtensionCoordinator.java
    klineslope/
      KlineSlopeRateStrategy.java
      StrategyMarketTelemetrySnapshot.java
      StrategyMarketTelemetryPublisher.java
      runtime/
        StrategySlopeMonitorService.java
        StrategySlopeTelemetryHub.java
    dualhedge/
      DualHedgeSlopeStrategy.java
      DualHedgeRuntimePort.java
      signal/
      runtime/
        DualHedgeRuntimeService.java
        service/
        domain/
        mapper/
```

该结构按职责表达边界，不要求为追求目录一致性而一次性搬迁所有现有类。数据库实体、Mapper和接口的归属应按实际数据所有权确定，不能只按调用方位置移动。

## 三、依赖规则

1. 具体策略只能依赖策略公共API和量化公共基础设施。
2. 具体策略之间禁止直接依赖。
3. 公共运行时不得依赖具体策略类、策略编码常量或具体策略参数键。
4. 策略规则由插件实现；公共运行时只消费通用协议和能力声明。
5. 订单、成交、保护单、对账等公共事实不得依赖策略运行时内存状态。
6. 对账保持只读；策略运行扩展不能绕过公共执行、风控和保护单门禁。
7. 策略专属状态与公共持仓/成交事实通过明确的身份和端口关联，不共享可变运行对象。

## 四、渐进式迁移顺序

1. 已建立策略运行端口，双开插件不再直接依赖双开运行服务实现。
2. 已将双开专属信号计算、保护规则计算、持仓周期键，以及双开运行服务、轮次服务、轮次实体和 Mapper 迁入 `strategy/dualhedge`；公共行情、执行、保护单和通用持仓状态仍由基础设施提供。
3. 已将斜率策略插件、只读监控服务及遥测 Hub 迁入 `strategy/klineslope`；公共运行时通过策略公共框架的 `StrategyMarketTelemetryPublisher` 发布 `StrategyMarketTelemetrySnapshot`，不再依赖具体遥测 Hub 实现。
4. 已将独立策略扩展的生命周期广播、实例接管、参数校验和未完成状态核查迁入 `StrategyRuntimeExtensionCoordinator`；公共交易 Runtime 只调用协调器，不再直接编排扩展插件。
5. 已将实时策略行情事件的新鲜度入口门禁提取为 `market/StrategyMarketEventGate`；回放事件和连接状态通知绕过实时决策新鲜度校验，上游过期标记优先拒绝，交易所时钟偏移与本地接收延迟仍由同一门禁核验。该组件只负责事件准入，不处理 Runtime 状态、行情重放恢复或策略计算。
5. 梳理 execution、trade cycle、ledger 的领域边界。
6. 增加架构约束测试，阻止策略间依赖和公共层反向依赖具体策略。

每一步必须保持现有接口和交易语义兼容，并通过对应单元测试、模块测试和编译验证后再进入下一步。
