# 策略隔离实施跟踪

## 基线与分支

- 后端基线：`fix/live-dispatch-manual-recheck-20261112`
- 后端实施分支：`refactor/strategy-isolation-stable-20261205`
- 管理端基线：`fix/live-dispatch-manual-recheck-20261112`
- 管理端实施分支：`refactor/strategy-isolation-stable-20261205`
- 本分支从上述稳定基线创建；基线分支不做修改。
- 数据库结构基准：用户提供的 `quant_db_表结构(2).sql`（MySQL 8.4，43 张量化表）。

## 架构验收原则

1. 策略自治：策略参数、信号决策、退出规则、止盈止损算法、策略状态及策略专属恢复规则归属策略自身。
2. 公共交易能力：统一执行开仓/平仓/撤单、保护单生命周期、订单/成交事实、幂等、执行状态、公共恢复和通知投递。
3. 公共基础设施：交易所适配、行情、账户/凭证、数据库、事件与调度。
4. 依赖方向：策略 -> 公共交易能力 -> 公共基础设施；策略之间无依赖；公共层不得引用具体策略。
5. 单向/双向/多腿由执行命令表达实际持仓腿，不在公共层强制单腿化。
6. 账户级资金、容量、交易所派发和风险门禁仍是共享协调资源。
7. 先复用现有数据库表和约束；新增/删除表字段必须有代码引用和数据迁移证据，禁止仅为架构整齐而改表。
8. 不改变 `kline_slope_rate` 已有交易行为；新增或删除策略不得改变其他策略行为。

## 实施阶段

- [x] 0. 创建后端和 UI 独立实施分支，保留稳定基线。
- [x] 1. 确认数据库结构基准及现有量化表清单。
- [~] 2. 正在建立稳定基线代码/测试清单；已定位主要执行、保护、账本、通知、恢复组件和策略测试入口，完整调用链核查未完成。
- [~] 3. 已完成第一项小范围隔离：MA5/MA7 过滤需求由 StrategyPlugin.requiresEntryMaDirectionFilter 声明，KlineSlopeRateStrategy 保持原默认启用/显式关闭语义，StrategyRuntimeService 不再通过 instanceof 判断该能力；其余 KlineSlopeRateStrategy 直接引用仍待逐类迁移。
- [ ] 4. 明确公共开平仓、订单/成交/交易账本和保护单生命周期边界，修正实际绕过统一入口的路径。
- [ ] 5. 统一成交事实驱动的通知入口，确保通知失败不影响交易状态；通知策略采用订单结束汇总。
- [ ] 6. 完成公共恢复与策略恢复职责划分，保留 UNKNOWN 安全门禁和人工恢复审计。
- [ ] 7. 检查数据库表/字段使用情况，基于现有结构做最小必要迁移；删除项必须先证明无读写引用并提供迁移方案。
- [ ] 8. 验证策略退役流程：禁新开仓、处理未完成订单、保留持仓管理/保护、完成后停用注册并保留历史账本。
- [ ] 9. 管理端核查策略配置、实例选择、运行状态、日志和交易账本展示，不引入具体策略之间的依赖。
- [ ] 10. 完成 JDK 25 / Maven、单元测试、集成测试、CI，以及 PAPER/TESTNET 和 LIVE 安全门禁回归。

## 首轮基线审查发现

- 当前 `StrategyPlugin` 已提供入场、退出、保护信号接口，但接口能力不足以承载 Runtime 中现有的策略特有行为。
- `StrategyRuntimeService` 仍有大量 `KlineSlopeRateStrategy` 直接引用和 `instanceof` 判断，涉及 MA 过滤、斜率评估/展示、首止盈、保护策略、冻结参数和恢复等；它是策略隔离的首要整改点。
- 公共执行链已有 `TradeExecutionApplicationService`、`UnifiedTradeExecutionService`、`ExecutionRecordService`、`OrderLedgerService` 等组件；实施前需核实所有策略/手工入口是否统一经过它们，避免重复建设。
- 公共保护链已有 `ProtectionOrderService` 和 `ProtectionTargetCoordinator`；需核实策略规则与保护单执行/恢复的边界，不以移动类文件代替职责隔离。
- 通知已有 `QuantTradeNotificationService`，但 Runtime 仍直接编排平仓通知调用；需核实部分成交、完全成交、人工平仓和恢复补录的事实触发路径。
- 上传的数据库基准包含 `quant_order`、`quant_trade`、`quant_execution_record`、`quant_trade_cycle`、`quant_trade_cycle_fill`、`quant_notification`、`quant_protection_order`、`quant_strategy_position_state`、`quant_strategy_hedge_round` 等现有表。当前不新增表；逐表核实代码读写后再决定字段或表的去留。
- 当前稳定基线未在本轮执行环境中完成本地构建/测试；不得将分支创建或静态审查表述为测试通过。

## 每阶段交付要求

每项完成后更新本文件：完成项、变更文件、关键行为变化、测试命令及真实结果、未完成风险。未执行的测试明确标注未执行；失败项修复后重新运行。


## 本轮增量记录

### 2026-12-05：MA 方向过滤能力归属策略

- 变更文件：
  - `StrategyPlugin.java`：新增默认关闭的 `requiresEntryMaDirectionFilter(params)` 能力声明。
  - `KlineSlopeRateStrategy.java`：覆盖该能力，沿用既有参数解析，未配置时仍默认启用。
  - `StrategyRuntimeService.java`：移除该 MA 过滤开关处的 `instanceof KlineSlopeRateStrategy` 和参数解析。
  - `KlineSlopeRateStrategyTest.java`：增加默认启用、显式启用、显式关闭测试。
- 行为约束：不改变 Kline 策略过滤默认值，不改变其他插件（默认不需要 MA 过滤）的行为。
- 验证：尚未在本执行环境运行 JDK 25 / Maven；GitHub 当前 HEAD 未返回 push workflow run 或 commit status，不能认定 CI 通过。
- 后续：继续按职责簇迁移 Runtime 中斜率诊断、首止盈、保护策略、冻结参数和恢复行为；每次迁移前核查调用上下文并补充针对性测试。
