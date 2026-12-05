# 策略隔离改造实施跟踪

基线分支：`refactor/strategy-isolation-20261129`

实施分支：`refactor/strategy-isolation-implementation-20261203`

## 总体进度

- 实施进度：82%（本轮完成双开终态部分平仓的实时与重启恢复、事务化状态落库及针对性测试源码；策略增删独立性、完整回归与少量边界收尾仍未完成）。
- 验证进度：58%（按完整验收项计；当前仍有测试未运行、MySQL集成验证和端到端回归，未将未验证项计为完成）。
- 进度口径：阶段一 20%，阶段二 20%，阶段三 15%，阶段四 15%，阶段五 15%，阶段六 15%；阶段内按实施与验证拆分记录。实施进度可计入已完成代码，验证进度只计入有实际测试/集成证据的项目。
- 规则：代码实施、测试源码、测试执行、集成验收分别记录；测试未实际执行不得标记验证完成。

## 六阶段清单

### 1. 架构边界与依赖测试（20%）

- [x] 1.1 移除公共运行时对 `KlineSlopeRateStrategy` 的直接类型判断，改用 `StrategyPlugin.supportsMarketTelemetry()` 能力契约。
- [x] 1.2 增强架构测试，明确禁止公共运行时引用具体策略实现类，并约束 MARK 遥测走通用插件能力。
- [ ] 1.3 全量扫描公共基础设施与两个策略包的依赖方向，修复发现的反向依赖。
- [x] 1.4 补齐策略编码、具体类名、包名三类边界检测，避免简单字符串断言漏检。
- [ ] 1.5 运行架构测试及 ruoyi-quant 编译/测试，确认 Kline 与 Dual 行为未被改变。

### 2. 公共开仓/平仓应用服务（20%）

- [x] 2.1 梳理现有执行服务、端口、幂等记录、容量预留及持仓投影职责。
- [x] 2.2 明确公共开仓应用服务边界，优先复用现有执行引擎。
- [x] 2.3 明确公共平仓/部分平仓应用服务边界，以成交与剩余持仓事实确认完成。
- [ ] 2.4 保留 Dual 双腿原子容量预留、独立幂等键、部分成交和 UNKNOWN 恢复语义。
- [ ] 2.5 完成针对性测试与回归验证。

### 3. 保护单执行与策略规则分离（15%）

- [x] 3.1 梳理保护意图、保护单创建/撤销、订单账本、恢复与对账链路。
- [x] 3.2 统一公共保护单执行能力，复用现有保护服务。
- [x] 3.3 保持各策略保护规则、阶梯、价格口径和数量语义独立。
- [ ] 3.4 验证 UNKNOWN、部分成交、撤单竞态及恢复路径（已补齐 PAPER OPEN/PENDING 恢复后重新冻结保护事实并触发硬止损/动态保护初始化；自动恢复验证仍待执行）。

### 4. 公共生命周期、日志与通知（15%）

- [x] 4.1 定义已确认开仓/平仓/部分平仓的公共生命周期事件边界。
- [x] 4.2 统一公共持仓投影、交易日志与策略扩展字段传递。
- [x] 4.3 统一通知触发与幂等机制；通知失败不得回滚交易事实。
- [ ] 4.4 验证恢复场景不重复通知，开仓和平仓通知均可达（本轮已实施 PAPER 开仓稳定执行键、持久化 FACT_PENDING、已结算执行账本扫描补建、通知/邮件子 Outbox 去重；测试源码已补，尚未执行及完成端到端验收）。

### 5. 渐进拆分 StrategyRuntimeService（15%）

- [x] 5.1 识别行情事件、信号评估、开平仓编排、保护协调、恢复等真实职责边界。
- [x] 5.2 按职责逐步委派/拆分，避免仅为减少行数而抽象。
- [x] 5.3 确认公共 Runtime 不包含具体策略业务规则或类型分支。
- [ ] 5.4 验证普通单持仓策略与独立扩展 Runtime 生命周期互不干扰（协调器/注册表/状态门禁测试已具备；执行待完成）。

### 6. 新增/移除策略独立性与完整回归（15%）

- [ ] 6.1 测试插件注册、启动、停止、移除和异常隔离（已有注册表、协调器和异常隔离测试；执行待完成）。
- [ ] 6.2 测试未完成订单、UNKNOWN、保护清理等状态对启动/移除的限制（已有删除门禁测试并补充保护清理测试；执行待完成）。
- [ ] 6.3 回归 `kline_slope_rate` 的开仓、平仓、止盈止损、MA过滤、实时斜率和通知。
- [ ] 6.4 回归 `dual_hedge_slope` 的双腿开仓、Round状态、成交恢复、保护与平仓。
- [ ] 6.5 最终构建、测试、依赖扫描和分支差异审查。

## 实施记录

### 2026-12-03

- 完成 1.1：公共运行时 MARK 遥测门禁由具体类判断改为插件能力判断。
- 完成 1.2：架构测试增加具体实现类名检测，并断言 MARK 遥测使用通用能力契约。
- 检查结果：完整读取当前分支 `StrategyRuntimeService` 后，未再发现 Kline/Dual 包名、类名或 Dual 标识引用；架构测试扫描范围扩展到全部公共源码包，并增加两种策略编码检测。
- 验证限制：当前连接只提供 GitHub 远程文件读写，没有本地 Maven/JDK 执行环境；该提交尚无 CI 状态，不能将构建/测试标记为通过。
- 最近提交：`90963292d31f4e83fc8e61f785e7d2ea05a3169d`。

### 2026-12-03 继续实施记录

- 完成 2.1：梳理 `TradeExecutionApplicationService`、`TradeExecutionPort`、`UnifiedTradeExecutionService`、`ExecutionRecordService`、`OpenCapacityService`、`StrategyPositionProjectionService` 与 Dual Round 执行链路。
- 完成 2.2：确认现有 `TradeExecutionApplicationService` 已承担公共交易应用层，`TradeExecutionPort` 是公共执行端口，`UnifiedTradeExecutionService` 是执行引擎。当前不新增仅做转发的 Open/Close 服务，避免重复门面和职责重叠。
- 完成 2.3：确认公共平仓入口 `TradeExecutionApplicationService.closeByRuntime` 只提交统一 CLOSE 命令；`UnifiedTradeExecutionService.close` 使用 reduce-only 执行并返回订单结果，不把 ACCEPTED 当作平仓完成。普通策略由 Runtime 的 pending/reconciliation 路径核实订单成交与剩余持仓后更新状态；Dual 由 `DualHedgeLocalProtectionService.reconcilePending` 核验精确订单、完整成交账本和交易所剩余持仓后，再调用 `DualHedgeLegClosePersistenceService` 推进腿/轮次状态。通知由 `StrategyCloseLifecycleService` 在已核实成交后触发。现有测试覆盖 reduce-only 关闭、方向校验、关闭通知分派和 Dual 整腿关闭状态原子性。无需新增重复的平仓门面。
- 发现 2.4 风险：Dual Round 原先按 LONG、SHORT 顺序分别调用单腿容量预留，无法保证两腿容量同时可用；若第二腿容量失败，第一腿可能已被交易所接受。
- 已实施但尚未验收的 2.4 改动：
  - `OpenCapacityService.reserveBatch` 提供通用多命令原子容量预留，在一个 REQUIRES_NEW 短事务内逐项校验并插入；任一命令失败则整组回滚，不包含 Dual/Kline 类型或策略编码。
  - 新增通用 `RuntimeOpenReservationRequest`，`TradeExecutionApplicationService.reserveRuntimeOpenCapacityBatch` 统一构建命令、读取可信持仓/余额快照并调用批量预留。
  - 将执行端口的策略结果分类入口统一为 `openWithOutcomeClassification`，普通策略原有 `open` 异常语义不变；移除公共执行/余额缓存中的 HedgeRound 专属方法名。
  - `StrategyHedgeRoundExecutionService` 在两腿派发前执行状态/租约检查并提交两个独立幂等键的批量预留；容量失败时终止未派发轮次，避免留下 OPENING 状态。
  - 任一腿未派发时，仅释放确定未派发/FAILED 的预留；UNKNOWN 或已派发订单仍保留。
  - `DualHedgeOrderFactRecoveryService` 在交易所订单/持仓事实确认某腿 NOT_DISPATCHED 后，释放该腿遗留的未派发容量；混合 UNKNOWN/NOT_DISPATCHED 状态只释放确定未派发的一腿。
  - `OpenCapacityMapper` 增加 `releaseNotDispatched`，SQL 使用 `NOT EXISTS quant_execution_record` 保护执行中和 UNKNOWN 状态。
  - 增加批量预留成功、容量不足整体回滚、未派发预留安全释放、UNKNOWN 保留、派发前预留顺序等测试。
- 同时补强 1.3 的扫描范围：架构测试动态遍历 `org/dromara/quant` 下所有公共顶层包，并扫描通用 `strategy` API/其他策略实现；排除两个策略自身目录后检查包名、实现类名、策略编码和 Dual 专属类型/命名。
- 验证限制：以上 Java 测试和模块编译尚未运行。当前 GitHub 连接没有本地 JDK/Maven 执行环境，也没有可用的 Actions 结果；因此 1.3、1.5、2.4、2.5 均未标记为完成。
- 当前代码变更覆盖：容量服务、交易应用服务、双开 Round 执行器、容量 Mapper 接口/XML、架构测试、容量服务测试、双开执行器测试。

### 2026-12-03 保护单边界审查与修复

- 完成 3.1：核对 `ProtectionOrderService`、`ProtectionOrderJournalService`、`ProtectionTargetCoordinator` 以及 Dual 本地保护、保护生命周期、平仓恢复链路。
- 完成 3.2：确认公共保护单创建/撤销/派发/恢复继续由现有 `ProtectionOrderService`、`ProtectionOrderJournalService`、`ProtectionTargetCoordinator` 承担，不新增重复执行服务。
- 完成 3.3：Kline 继续通过 `StrategyPlugin.evaluateProtection` 提供保护意图；Dual 的硬止损、首次止盈、阶梯与本地退出仍留在 Dual 自己的服务中，没有合并规则或修改阈值。
- 发现并修复公共层反向依赖：原 `ProtectionOrderService` 内含 `verifyDualHedgeProtectionCycleClose`、主动 CLOSE 成交核验及 `dual_hedge_slope` 特殊分支。
  - 将周期成交核验迁移到 `DualHedgeProtectionCycleCloseVerifier`。
  - 新增通用 `StrategyProtectionExecutionVerifier` 扩展契约；公共保护服务只遍历并调用策略扩展，不识别 Dual/Kline 类名或策略编码。
  - Dual 本地保护服务直接依赖自己的周期核验器；公共保护服务保留通用保护订单身份核验、订单账本绑定和生命周期职责。
  - 移除公共保护服务不再使用的执行记录 Mapper 和成交账本依赖。
- 静态扫描结果：当前公共 `protection` 包 6 个 Java 文件均未发现 Dual/Kline 包名、类名或策略编码引用；新扩展接口也不包含具体策略引用。
- 测试调整：将原周期核验测试迁入 Dual 策略测试包，新增扩展支持判断和保护子订单成交账本验证测试；公共保护恢复测试改为验证通用扩展调用。并修正原测试中两个与生产方法签名不匹配的 `stateUpdatedAt()` 多余实参。
- 验证限制：相关测试和模块编译仍未运行，3.4 未标记完成；整体测试执行阻塞原因与 1.5/2.5 相同。

### 2026-12-03 公共生命周期、日志与通知

- 完成 4.1：建立对称的公共开仓/平仓生命周期入口。
  - 新增 `StrategyOpenLifecycleService.notifyOpen`，普通 Runtime 与 Dual 开仓执行均调用该入口。
  - `StrategyCloseLifecycleService` 继续统一平仓通知，并增加订单事实记录入口。
  - 策略各自的 Round/腿状态、普通持仓状态、保护规则和清理动作仍由各自运行时维护。
- 完成 4.2：确认普通 Runtime 与 Dual 都通过公共 `TradingReconciliationService` 刷新交易所持仓事实；策略私有状态不混入公共持仓投影。
  - Dual 开仓/平仓订单恢复现在写入公共 `TradeDecisionLogService`，不再缺少 Dual 订单事实日志。
  - `DecisionLogEvent` 增加可选 `strategyContext`，通过插件默认扩展契约 `StrategyPlugin.decisionContext` 传递，不由公共 Runtime 识别具体策略。
  - Kline 扩展包含 MA5/MA7、过滤开关、MA新鲜度、最后闭合K线时间、阶梯与极值信息；Dual 扩展包含 hedgeRoundKey、leg、positionSide、Round/腿状态和退出动作。
  - 复用现有 `quant_trade_decision_log`，新增 nullable JSON 列 `strategy_context`，不新增表；新增迁移 `V20261203_02__decision_log_strategy_context.sql`，并更新规范版 `script/sql/quant/quantdb.sql`。
- 完成 4.3：普通策略和 Dual 的开仓通知统一经过 `StrategyOpenLifecycleService`；平仓通知继续经过 `StrategyCloseLifecycleService`。底层 `QuantTradeNotificationService` 已提供持久化 FACT_PENDING 队列、订单事实核验、重试和按订单标识去重；通知失败被隔离，不回滚交易状态。
- 新增/更新测试：`StrategyOpenLifecycleServiceTest`、`StrategyCloseLifecycleServiceTest`、`TradeDecisionLogTest`、`TradeDecisionLogRepositoryTest`、`KlineSlopeRateStrategyTest`、`DualHedgeOrderFactRecoveryServiceTest`。
- 阻塞/风险：测试尚未实际执行；部署前必须先执行 `V20261203_02__decision_log_strategy_context.sql`。较大的旧版聚合脚本 `script/sql/quantdb.sql` 通过当前 GitHub 文件更新接口多次遇到 HTTP/2 传输错误，未能同步该列；规范版 `script/sql/quant/quantdb.sql` 与迁移脚本已更新，旧版聚合脚本暂列未完成，不得误认为已同步。

- 继续补强 4.4：复查通知 Outbox 后发现，原“先 SELECT 再 INSERT”的去重仅能减少顺序重复，无法防止多实例并发同时插入；并且仅使用 orderId 作为 recipient，存在同一凭证不同交易对订单号碰撞风险。
  - 新增 `quant_notification.dedup_key`（SHA-256，普通通知保持 NULL）和唯一索引迁移 `V20261203_03__notification_outbox_dedup.sql`，由数据库原子约束兜底并发幂等。
  - 开仓、平仓、平仓资金快照 FACT_PENDING 均设置稳定去重键；任务身份加入 symbol，策略订单平仓任务不再使用随机 UUID，而是由 instance、cycle、symbol、closeType、数量和触发收益率确定。
  - 唯一键冲突时重新读取已存在任务，避免重复入队；增加并发开仓/平仓任务发生唯一键冲突时复用现有任务的测试。
  - 更新规范版 `script/sql/quant/quantdb.sql` 的表结构及样例数据列数；旧版聚合脚本 `script/sql/quantdb.sql` 已确认包含历史快照生成列和 56 条通知样例，但当前 GitHub 大文件更新接口两次发生 HTTP/2 传输错误，未能同步新增列。部署旧版聚合脚本后必须执行 `V20261203_03__notification_outbox_dedup.sql`，不能只依赖聚合脚本。
  - 4.4 仍保持未完成：新增测试未运行，尚不能宣称并发、恢复和开/平仓通知端到端验证通过。

### 2026-12-04 生命周期独立性与策略回归覆盖审查

- 对 5.4/6.1/6.2 进行代码和测试覆盖审查，暂不勾选完成，原因是当前没有可用的本地 Maven/JDK 执行环境，GitHub 分支也没有对应的 Actions 检查结果。
- 已确认现有覆盖：
  - `StrategyRuntimeExtensionCoordinatorTest`：扩展启动委派、只停止非 owner 扩展、停止异常隔离、后续扩展仍继续执行。
  - `StrategyPluginRegistryTest`：插件注册、精确历史版本解析、重复 code/version 拒绝、动态发现 Runtime Extension。
  - `StrategyRuntimePluginStateGuardTest`：插件专属未完成状态阻止删除、历史版本缺失 fail-closed、无未完成状态允许删除、无关插件不检查其他策略状态。
  - `QuantStrategyService.delete` / `StrategyInstanceService.assertNoUnresolvedPositions`：删除前统一检查插件专属未完成状态、未完成执行记录、未关闭持仓及保护清理状态；插件版本切换同样执行未完成状态门禁。
- 已审查 Kline 回归用例：`KlineSlopeRateStrategyTest` 覆盖斜率阈值、MA5/MA7过滤、七根闭合K线就绪、同一行情事件遥测复用、首次止盈、硬止损、本地保护、阶梯回撤、Mark/Contract价格语义。
- 已审查 Dual 回归用例：`DualHedgeRuntimeServiceTest` 覆盖15m闭合K线/实时价格决策与显示分离、事件新鲜度和租约；`StrategyHedgeRoundExecutionServiceTest` 覆盖双腿批量容量预留、独立幂等键、UNKNOWN阻断另一腿派发；`DualHedgeOrderFactRecoveryServiceTest` 覆盖UNKNOWN不重发、部分成交、双腿平仓闭环、未派发腿单独释放容量。
- 上述均为源码/测试断言审查，不代表测试已经通过。6.3、6.4、5.4仍待实际执行回归。
- 本轮静态构造器核对发现：保护周期核验迁移后，`DualHedgeLocalProtectionService` 构造器新增了策略专属核验器，但两个直接构造该服务的测试仍使用旧参数列表。已为测试补充 `DualHedgeProtectionCycleCloseVerifier` mock 并修正两处构造器调用；同时清理公共保护服务中迁移后遗留的过期方法注释。
- 继续补强 6.1/6.2 的测试源：
  - `StrategyRuntimeExtensionCoordinatorTest` 新增“其他扩展停止失败时，owner 不被停止、后续扩展仍被处理且返回失败”的断言。
  - `StrategyInstanceServiceTest` 新增“持仓已 CLOSED 但保护清理仍未完成时，策略删除仍被阻断”的断言。
- 这些测试只补充既有契约，不改变运行时业务路径；仍需执行测试确认。





### 2026-12-03 Runtime职责审查与第一项拆分

- 完成 5.1：按方法和状态字段梳理 `StrategyRuntimeService` 的行情接入、Entry-MA就绪状态、信号评估、开平仓编排、保护协调、仓位核对、执行恢复、通知与SSE遥测职责。
- 完成 5.3：再次扫描 `StrategyRuntimeService`，未发现 Kline/Dual 的具体类、包名或策略编码引用；Entry-MA逻辑通过插件能力契约驱动，不按具体策略类型分支。
- 5.2持续实施：将原内部 `MarketRuntime`、`EntryMaState`、`EntryMaSnapshot` 抽离到 `StrategyRuntimeMarketState.java`，成为包内独立行情状态组件；`StrategyRuntimeService` 从 7280 行缩减至 7105 行，行情更新/MA就绪算法保持原样。
- 新增 `StrategyRuntimeMarketStateTest`，覆盖最近7根闭合K线窗口、旧K线忽略、MA历史就绪与实时流新鲜度门禁。
- 本次为状态职责拆分，不改变Kline/Dual交易规则。测试仍未执行，不能标记测试通过。

- 继续完成 5.2：新增 `StrategyRuntimeMarketBootstrapService`，将启动历史K线读取、排序、参考价校验和连续性校验从 `StrategyRuntimeService` 移出；启动行情状态由独立 `StrategyRuntimeMarketState` 承载。
- 新增 `StrategyRuntimeMarketBootstrapServiceTest`，覆盖 TESTNET/LIVE 查询分流、历史不足和K线不连续。
- 当前 `StrategyRuntimeService` 为 7077 行。剩余部分保留为普通插件 Runtime 的生命周期编排器：Entry/Exit规则通过插件契约执行，订单执行、保护单、交易所持仓对账、日志和通知均委派给既有公共服务。本阶段不继续拆分共享可变上下文强耦合的代码块，避免为了行数引入大量参数包装或重复状态。

### 2026-12-04 继续实施记录

- 复核阶段二公共开仓/平仓生命周期：`StrategyOpenLifecycleService`、`StrategyCloseLifecycleService` 已分别承载公共开仓/平仓通知入口；普通 Runtime 与 DualHedge 共用入口，策略自己的持仓/Round/腿状态、保护和清理仍由各自运行时负责。`TradeExecutionApplicationService` 与 `UnifiedTradeExecutionService` 继续承担公共执行边界，不新增重复转发门面。
- 复核阶段三保护边界：Kline 通过 `StrategyPlugin.evaluateProtection` 生成通用 `ProtectionSignal`；DualHedge 的本地规则留在 `DualHedgeLocalProtectionEvaluator` 与 Dual 专属服务；实际条件单执行继续由公共 `ProtectionOrderService` 处理。未修改任何策略保护阈值、价格口径或数量规则。
- 复核阶段四通知事实门禁：Dual 开仓派发后调用 `StrategyOpenLifecycleService` 创建 `FACT_PENDING` 任务；`QuantTradeNotificationService` 后台要求订单为 FILLED 且成交明细完整，并核实最早成交时间后才发送用户通知。因此 ACCEPTED 阶段创建任务不等于提前发送，不应将其误改为直接发送或移除幂等任务。
- 增强阶段一架构回归测试：`StrategyDependencyBoundaryTest` 新增 `sharedLifecycleAndProtectionExecutionMustRemainStrategyAgnostic`，约束公共生命周期/保护执行不依赖具体策略，并固定 Kline 普通插件、DualHedge 独立扩展及公共生命周期调用契约。提交：`fa77810f7effd437d21e4ad39f6fe82ff099139f`。
- 阶段五复核：`StrategyRuntimeService` 当前 7077 行；已有 `StrategyRuntimeMarketState`、`StrategyRuntimeMarketBootstrapService` 和 `StrategyRuntimeScheduler` 等职责拆分。行情事件、Entry-MA 状态、执行恢复及保护协调仍共享可变 `ActiveRuntime` 状态；本轮不为减少行数而增加包装对象或转发层，后续拆分必须先明确状态所有权并保留 Kline MA 新鲜度/代次门禁。
- 未完成项保持不变：1.3 全量扫描结果执行确认、1.5 构建与测试、2.4/2.5 双腿容量及回归、3.4 保护 UNKNOWN/部分成交/撤单竞态验证、4.4 通知恢复与可达性验证、5.4 生命周期隔离执行验证、6.1–6.5 完整策略回归与最终构建。
- 验证限制：当前仅能通过 GitHub 远程读取/写入源码；本轮没有执行 Maven/JUnit，也没有可用的 Actions 检查结果。所有待执行验证继续保持未完成，不以源码审查代替测试通过。

### 2026-12-04 双腿容量状态关联修复

- 在复核 `OpenCapacityService.reserveBatch` 的后续容量释放路径时发现：`OpenCapacityMapper.xml` 的 `reservedSlots` 原先只按 `instance_id` 关联 `quant_strategy_position_state`。DualHedge 同一实例同时有 LONG/SHORT 两条腿时，每条容量预留可能匹配两条持仓状态，释放判断可能受结果行顺序影响。
- 已修复 `reservedSlots` 的 LEFT JOIN：增加 `s.direction=r.position_side`，确保 LONG 预留只读取 LONG 状态、SHORT 预留只读取 SHORT 状态；不改变容量阈值、保证金计算或策略交易逻辑。
- 新增 `OpenCapacityServiceTest.hedgeRoundReservationReleaseUsesMatchingLegState`：同一实例 LONG 保持 OPEN、SHORT 已 CLOSED 且两笔订单均已核实成交时，断言只释放 SHORT 容量预留，保留 LONG 预留，并允许后续独立交易对按容量规则开仓。
- 修改文件：`src/main/resources/mapper/quant/OpenCapacityMapper.xml`、`src/test/java/org/dromara/quant/risk/OpenCapacityServiceTest.java`。
- 验证状态：已远程复核 XML 和测试源码写入成功；尚未执行 JUnit/Maven，不能将回归测试标记为通过。该项代码修复完成，测试验收待执行。
- 补充执行环境核实：当前可用容器仅有 OpenJDK 21.0.12，未安装 Maven；项目根 `pom.xml` 明确要求 `java.version=25`，且默认 `maven.test.skip=true`。因此不能在该容器中诚实执行本项目编译/测试；具备 JDK 25 和 Maven Wrapper 后，必须显式传入 `-Dmaven.test.skip=false` 才会执行测试。

### 2026-12-04 双腿容量释放与公共开平仓回归边界补强

- 继续审查发现 `closedKeys` 仍按 `instance_id` 单字段关联持仓状态；即使 `reservedSlots` 已按方向关联，`releaseClosedForInstance` 仍可能跨 LONG/SHORT 释放容量。现已将 `closedKeys` JOIN 同样修正为 `s.instance_id=r.instance_id AND s.direction=r.position_side`。
- 扩展 `OpenCapacityServiceTest.hedgeRoundReservationReleaseUsesMatchingLegState`：在 LONG OPEN、SHORT CLOSED 的同一实例场景中，先执行 `releaseClosedForInstance`，再执行下一笔开仓预留；断言只释放 SHORT 历史预留，LONG 仍保留。
- 阶段 2.5 公共开平仓边界复核：DualHedge 开仓通过 `StrategyHedgeRoundExecutionService` 调用 `StrategyOpenLifecycleService.notifyOpen`；主动平仓通过 `DualHedgeLocalProtectionService` 在成交账本核验后调用 `StrategyCloseLifecycleService.notifyCloseByOrder`；交易所保护整仓/部分退出在 `protectionCycleCloseVerifier` 核验后调用 `notifyStrategyOrderClose`。公共生命周期服务不承载策略专属轮次或保护规则。
- 扩展 `StrategyDependencyBoundaryTest.sharedLifecycleAndProtectionExecutionMustRemainStrategyAgnostic`，增加上述开仓/平仓公共入口和“先核验、后通知”的源码边界断言。现有 `StrategyHedgeRoundExecutionServiceTest` 已包含双腿开仓通知调用断言，`StrategyCloseLifecycleServiceTest` 覆盖公共平仓通知分发。
- 修改文件：`src/main/resources/mapper/quant/OpenCapacityMapper.xml`、`src/test/java/org/dromara/quant/risk/OpenCapacityServiceTest.java`、`src/test/java/org/dromara/quant/architecture/StrategyDependencyBoundaryTest.java`。
- 验证状态：已远程回读确认两个 SQL JOIN 均按持仓方向关联，且测试与架构断言已写入；尚未执行 JUnit/Maven，阶段 2.4/2.5 的测试验收仍未完成。当前环境 JDK 21、无 Maven，而项目要求 JDK 25。


### 2026-12-04 开仓容量幂等键参数一致性修复

- 在继续审查阶段 2.4 双腿容量预留时发现：容量服务遇到已存在的 RESERVED 幂等键会直接视为重试成功，但未核对该键原先绑定的策略、实例、交易对、方向及保证金金额。若调用方错误复用幂等键并改变开仓参数，旧预留可能被错误复用，导致容量/保证金占位与实际待执行命令不一致。
- 已在公共 OpenCapacityService.checkCapacityInTransaction 中补充绑定一致性检查。已存在的 RESERVED 记录必须与当前请求的策略 ID、实例 ID、交易对、方向和计算保证金完全一致；不一致时 fail-closed 抛出 CapacityBlockedException，不覆盖旧预留、不插入新记录。
- 该校验位于公共容量边界，不识别 Kline/Dual 类型或策略编码；普通开仓和批量双腿预留共用同一规则。原有合法同参数幂等重试仍按原逻辑返回。
- 新增 OpenCapacityServiceTest.existingReservationRejectsChangedIdempotencyPayload，覆盖同一幂等键参数完全一致时可幂等复用，变更保证金、交易对、方向、策略 ID、实例 ID 时均拒绝，并断言原 RESERVED 记录和保证金金额不变。
- 修改文件：src/main/java/org/dromara/quant/risk/OpenCapacityService.java、src/test/java/org/dromara/quant/risk/OpenCapacityServiceTest.java。
- 验证状态：已通过 GitHub 远程回读确认生产实现和测试源码已写入；尚未执行 JUnit/Maven，不能标记测试通过。该项代码修复完成，阶段 2.4/2.5 验收仍待 JDK 25 + Maven 环境执行。
- 本次修复未改变任何策略信号、仓位数量、杠杆、保证金计算公式或订单派发顺序。

### 2026-12-04 双腿派发 UNKNOWN 容量释放修复

- 追踪到真实派发器与恢复服务后发现：`StrategyHedgeRoundExecutionService.releaseUnsubmittedReservations` 原先在任一腿未 ACCEPTED 时无条件释放 LONG/SHORT 两个幂等键。公共 SQL 虽会保留已有执行记录的预留，但 UNKNOWN 腿若因执行记录持久化/查询异常而暂时没有记录，`NOT EXISTS` 条件会错误释放其容量。
- 修复为按轮次腿状态筛选释放键：仅 `NOT_STARTED` 和明确 `FAILED` 的腿进入未派发释放路径；`ACCEPTED`、`UNKNOWN`、`PARTIALLY_FILLED`、`OPEN` 等状态一律保留预留。无可释放腿时不调用公共释放服务。
- 扩展 `StrategyHedgeRoundExecutionServiceTest`：LONG UNKNOWN 时只释放尚未派发的 SHORT；SHORT UNKNOWN 且 LONG ACCEPTED 时不调用释放；LONG 明确 NOT_SENT 时两腿可释放；SHORT 明确 NOT_SENT 时只释放 SHORT。
- `DualHedgeOrderFactRecoveryService` 已按恢复后的 `NOT_DISPATCHED` 状态逐腿释放，不作修改。
- 修改文件：`ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/strategy/dualhedge/runtime/service/StrategyHedgeRoundExecutionService.java`、`ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/strategy/dualhedge/runtime/service/StrategyHedgeRoundExecutionServiceTest.java`、`docs/strategy-isolation-implementation-20261203.md`。
- 验证状态：已通过 GitHub 远程回读确认生产代码、测试源码和本记录均已写入；尚未运行 JUnit/Maven。当前执行环境仍缺少 JDK 25 与 Maven，不能标记测试通过。

### 2026-12-04 容量释放与执行幂等记录锁边界审查

- 已确认 OpenCapacityService.reserve() / reserveBatch() 在 REQUIRES_NEW 短事务中先调用 OpenCapacityMapper.lockCredential()（quant_credential 行 FOR UPDATE），然后读取额度并写入容量预留。
- releaseClosedForInstance() 同样在短事务中获取账户行锁；但 releaseFailed() / releaseNotDispatched() 目前直接执行 Mapper 更新，没有获取同一账户行锁，未与容量准入路径统一串行化。
- 更重要的是，UnifiedTradeExecutionService.reserve() 通过 ExecutionRecordService.tryCreatePending() 插入 quant_execution_record；该方法当前只有 mapper.insert() 和唯一键冲突处理，没有账户行锁，也没有显式事务边界。因此，即使只给容量释放方法补账户锁，也不能证明 NOT EXISTS(execution_record) 检查与并发 PENDING 记录插入互斥。
- 结论：目前只能确认“容量预留/释放缺少统一锁协议”，不能把它简单修成只在释放方法加锁。完整修复必须让 tryCreatePending(OPEN) 的账户锁+插入，与 releaseNotDispatched 的账户锁+检查+释放，使用同一账户行锁和短事务；releaseFailed 也应在同一协议下执行。交易所网络请求必须继续留在事务之外。
- 本轮未修改生产代码，避免引入只有一半锁协议、仍留竞态窗口的伪修复。下一步将以最小范围实现 OPEN 执行记录创建与容量释放的共同锁协议，并补并发回归测试。
- 当前仍未运行 JUnit/Maven；本轮属于源码静态审查，不能视为并发测试通过。


### 2026-12-04 容量释放与 OPEN 执行记录统一账户锁协议实施

- 已将 OPEN 类型的 `ExecutionRecordService.tryCreatePending` 改为独立 `REQUIRES_NEW`、`READ_COMMITTED` 短事务：先对 `quant_credential` 对应账户行执行 `SELECT ... FOR UPDATE`，再插入 `quant_execution_record`。唯一键冲突仍返回空，其他操作类型（CLOSE）不额外获取开仓容量锁。
- `OpenCapacityService.releaseFailed` 与 `releaseNotDispatched` 现统一在同一账户行锁、同一事务中执行原有条件更新；`NOT EXISTS` / FAILED 条件仍由原子 SQL 保留。锁事务不包含任何交易所网络请求。
- 双向开仓派发器在进入统一执行服务前先持久化腿状态 `DISPATCHING`；只有明确未派发腿才进入 `releaseNotDispatched`。OPEN 记录插入与容量释放共享账户行锁，且 OPEN 插入事务在锁内再次确认同一幂等键仍有 `RESERVED` 容量记录。这样即使释放先获得锁并提交，后续派发也会因预留已不存在而 fail-closed，不会出现“预留已释放但继续发单”。交易所请求仍在执行记录事务提交后进行。
- 新增执行记录服务测试，验证 OPEN 先锁账户、再检查 RESERVED 预留、最后插入；预留缺失时拒绝插入；CLOSE 不获取开仓容量锁。新增容量释放集成测试，覆盖 FAILED 与未派发两种释放路径。
- 验证限制：源码写入后仍需在项目 JDK 25 + Maven 环境执行模块测试；当前运行环境仅有 JDK 21 且无 Maven，不能将测试标记为通过。该项代码实施完成，数据库级并发压测仍待后续验收。


### 2026-12-04 账户锁并发交错回归用例

- 新增 H2 MySQL 模式下的真实事务并发测试，使用独立线程、独立事务和同一 DataSource，覆盖账户行锁竞争的两种先后顺序。
- OPEN 事务先锁账户并写入 PENDING 后提交：并发 `releaseNotDispatched` 等待锁释放，随后因执行记录存在而保留 RESERVED。
- 容量释放事务先锁账户并提交 RELEASED：后续 OPEN 事务获得锁后重新检查 RESERVED，拒绝创建执行记录。
- 这两项测试验证数据库事务与条件 SQL 的交错结果，不等同于 MySQL 生产库压力测试；仍需在 JDK 25 + Maven 环境执行模块测试，并在目标 MySQL 版本进行最终并发验收。


### 2026-12-04 OPEN 容量预留调用顺序审查（阻断项）

- 追踪 UnifiedTradeExecutionService.open() / openWithOutcomeClassification() 后确认，两者均进入 open(command, classifyOutcome)，再进入统一 execute("OPEN", ...)。
- 当前 execute(...) 在方法前段先调用 reserve(...)；reserve(...) 对新 OPEN 调用 ExecutionRecordService.tryCreatePending(...)。
- 当前 tryCreatePending(OPEN) 在账户行锁事务内先执行 countReservedCapacity(credentialId, idempotencyKey)，不存在 RESERVED 时直接拒绝创建执行记录。
- 但同一个 execute(...) 的后续开仓准备阶段才调用 openCapacityService.reserve(openCommand, ...)。因此从已核实的 open() 主路径看，执行记录创建发生在容量预留之前，与新增的 RESERVED 前置条件顺序相反；若不存在更早的外部预留，此路径会在创建执行记录时被拒绝，无法进入后续容量预留与发单阶段。
- TradeExecutionApplicationService.openByRuntime(...) 只是构建命令并调用 executionPort.open(...)；其 reserveRuntimeOpenCapacityBatch(...) 是独立批量预留入口，不能证明所有普通单笔 OPEN 都先经过批量预留。手动开仓路径仍需继续核对是否存在独立容量预留。
- 该发现推翻了此前“统一账户锁协议已完成调用顺序闭环”的判断：账户行锁本身已加，但 OPEN 主路径的“先容量预留、后创建执行记录”顺序尚未成立。不能勾选 2.4/2.5，也不能宣称本轮开仓链路审查通过。
- 修复要求：保留幂等抢占、容量预留和账户锁的并发语义，调整 OPEN 的记录创建顺序或将两者合并为正确的短事务协议；CLOSE/CANCEL 原有顺序不得被改变；交易所网络请求不得进入事务。必须覆盖普通单笔 OPEN、策略 Runtime OPEN、双腿批量预留后逐腿 OPEN、PAPER/TESTNET/LIVE，以及同一幂等键并发重入。
- 本轮仅完成调用链审查并记录阻断项，尚未改生产代码。需要在下一项中先修正该顺序，再审查手动开仓和 Dual Round 的完整调用链。
- 进度仍为 58%；测试未运行（当前环境无 Maven 且仅 JDK 21，项目要求 JDK 25）。

### 2026-12-04 OPEN顺序阻断项修正

- 对照 UnifiedTradeExecutionService.open() 与 execute() 的真实顺序后，确认 OPEN 执行记录必须先创建，后续才会采集可信余额/持仓并调用 OpenCapacityService.reserve(...)；因此不能在 ExecutionRecordService.tryCreatePending(OPEN) 内强制要求 RESERVED 已存在，否则普通单笔 OPEN 会在到达容量准入前被拒绝。
- 保留 OPEN tryCreatePending 的 REQUIRES_NEW + READ_COMMITTED 账户行锁，但移除锁内 countReservedCapacity 前置检查及对应 Mapper/XML 查询。执行记录 PENDING 的创建与 releaseNotDispatched 仍使用同一账户行锁：若 OPEN 先获得锁，释放路径随后看到执行记录而不会释放；若释放先获得锁，OPEN 创建记录后仍必须经过 execute() 后续的 OpenCapacityService.reserve(...)，该步骤会重新执行完整容量/保证金准入并重新占位，失败则不会触达交易所。
- 该顺序不会把交易所网络请求放入事务，也不改变 CLOSE/CANCEL 的幂等记录路径。DualHedge 两腿先通过 reserveBatch 原子预留；逐腿 OPEN 再以相同幂等键通过容量服务的一致性校验，释放先行时也必须重新准入后才能派发。
- 更新 ExecutionRecordServiceTest：验证 OPEN 先锁账户再插入，不再错误断言“没有预留就不能创建 PENDING”；删除 countReservedCapacity 的 Mapper 方法及 XML 查询。更新 OpenCapacityServiceTest 的释放先行交错场景：允许 PENDING 在释放后创建，但必须成功重新 reserve 后才得到 RESERVED 状态，模拟实际 OPEN 的发单前置门禁。
- 本修正为根据源码调用顺序作出的必要最小调整；此前记录中“OPEN 插入事务在锁内再次确认 RESERVED”的表述不再适用，以本条为准。修改后仍未执行 JUnit/Maven，测试不能标记通过；需在 JDK 25 + Maven 环境运行模块测试，并在目标 MySQL 版本验证真实并发。
- 当前进度仍为 58%；本轮已修正生产源码与测试源码，但 2.4/2.5 仍未验收。

### 2026-12-04 释放先行后的同幂等键容量恢复修正

- 进一步核对 `quant_open_capacity` 表定义，确认主键为 `(credential_id, idempotency_key)`。`OpenCapacityMapper.xml` 的 `reservedSlots` 只读取 `status='RESERVED'`；原 `checkCapacityInTransaction` 对释放记录不可见，准入通过后直接 `INSERT`，因此当 `releaseNotDispatched` 先将同一幂等键改为 `RELEASED`、随后 OPEN 创建 PENDING 并重新准入时，会因主键冲突而失败。上一轮“释放先行后可重新 reserve”的测试原先只模拟了流程意图，未验证旧行重新激活，现已补齐。
- 新增 `OpenCapacityMapper.reactivateReservation(...)`：只允许在账户行锁事务内，将同一账户/幂等键、策略ID、实例ID、交易对、方向、保证金均完全一致的 `RELEASED` 行恢复为 `RESERVED`，并刷新占位创建/更新时间。
- 新增 `countReservation(...)`：如果条件恢复未命中但该幂等键历史行仍存在，则明确拒绝不同参数复用；只有确实不存在历史行才执行 INSERT。避免用重复键异常吞掉参数冲突。
- `OpenCapacityService.checkCapacityInTransaction` 在完整容量/保证金/风控准入通过后，先尝试精确恢复旧占位；恢复成功直接返回，历史键参数不匹配则 fail-closed，只有无历史行才插入新占位。只对 `reserve=true` 生效，`requireCanReserve` 只读检查不修改数据。
- `OpenCapacityServiceTest` 新增相同幂等键释放后成功恢复、不同交易对参数拒绝恢复两个测试；同时上一轮 `capacityReleaseWinsBeforeOpenCreationRequiresFreshCapacityReservationBeforeDispatch` 现在通过真实 `OpenCapacityService.reserve(...)` 验证释放先行后旧主键行被恢复为 RESERVED，而不是仅检查手工 SQL。
- 已确认 `TradeExecutionController` 只暴露手动 CLOSE/CANCEL；`TradeExecutionApplicationService` 当前提供 Runtime OPEN 入口及 DualHedge 批量预留入口，没有手动 OPEN Controller 路径。`TradeExecutionPort` 定义 OPEN 统一端口。由于 GitHub 代码搜索结果不完整，本轮不宣称已完成整个 Java 源码树的所有调用点扫描；还需继续按当前分支完整核对其他服务是否直接注入 `TradeExecutionPort`。
- 账户容量表主键及 Mapper/Service/Test 源码已远程回读。未运行 Maven/JUnit；H2/MySQL 语法与并发行为仍待 JDK25 + Maven 和目标 MySQL 验证。
- 总体进度仍为 58%；本轮新增修复不提前计入阶段验收，2.4/2.5 仍待测试。

### 2026-12-04 OPEN调用链复核与账户锁等待测试加固

- 从当前分支最新 Git tree（1306401e）确认仓库包含 1253 个 Java 源文件；本轮已读取 TradeExecutionPort、TradeExecutionApplicationService、UnifiedTradeExecutionService、StrategyRuntimeService、StrategyHedgeRoundExecutionService 及 OpenCapacityService 的关键实现。
- 已确认普通 Runtime OPEN 经 TradeExecutionApplicationService.openByRuntime(...) 进入 TradeExecutionPort；DualHedge 两腿先通过 reserveRuntimeOpenCapacityBatch(...) 原子预留，再逐腿进入带结果分类的统一 OPEN 入口。当前已核实的唯一生产实现为 UnifiedTradeExecutionService，统一执行层对 PAPER/TESTNET/LIVE 保留差异化路径；本轮没有发现应合并模式分支的必要。
- UnifiedTradeExecutionService.execute(...) 的顺序为：创建 OPEN 执行记录 → 重新检查信号/余额/持仓 → OpenCapacityService.reserve(...) → 安全门禁/准备校验 → 派发。确定未发送才释放容量；已尝试发单但结果未知时将执行记录标记 UNKNOWN 并保留容量。该顺序与前述释放先行后的容量恢复逻辑相容。
- 手动 TradeExecutionController 当前只暴露 CLOSE/CANCEL；没有发现手动 OPEN Controller 路径。DualHedge 的批量预留和普通 Runtime 单笔 OPEN 已分别确认。
- 限制：GitHub 代码搜索接口对该分支返回空结果，无法以搜索结果证明所有 1253 个 Java 文件都不存在其他 TradeExecutionPort 注入或直接调用。因此“全仓库 OPEN 调用点扫描”仍未完成，不能将此子项标记为通过；后续需继续按源文件目录/依赖注入路径分批核对。
- 并发测试发现原 concurrentOpenRecordCreationWinsBeforeCapacityReleaseAndKeepsReservation 在提交释放线程后立即放行 OPEN，释放线程可能尚未进入数据库锁等待，测试存在调度竞态。现已增加 releaseStarted 同步，并利用 H2 2.3.232 的 INFORMATION_SCHEMA.SESSIONS.BLOCKER_ID 等待状态，确认释放会话确实被 OPEN 持有的账户行锁阻塞后，才允许 OPEN 提交。
- 修改文件：ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/risk/OpenCapacityServiceTest.java。提交：ab7b05a43b517b346f29ad69d703c294ebb44d80；远程回读 SHA：2128a5868a1f80b25c274ef777b725243f072099。
- H2 INFORMATION_SCHEMA.SESSIONS 的 BLOCKER_ID 字段及锁等待语义以 H2 官方系统表/锁文档为依据；该测试仍只是 H2 并发验证，不替代目标 MySQL 版本的锁行为验收。
- 尚未运行 JUnit/Maven；当前环境仍缺 Maven 且只有 JDK 21，项目要求 JDK 25。没有 CI workflow 结果可供确认。总体进度仍为 58%，阶段二的 2.4/2.5 和阶段一全量依赖扫描均未验收。


### 2026-12-04 OPEN生产调用方分批扫描（第二轮）

- 基于分支头 ca274a6c 的完整 Git tree（非截断）枚举 ruoyi-quant 模块 280 个生产 Java 文件；本轮从执行、Runtime、策略、保护、风控及账户/交易所/行情/通知/对账等目录选取核心服务和调用方逐文件检查 TradeExecutionPort、openByRuntime、openByRuntimeWithOutcomeClassification 的注入与调用。未逐一读取全部 280 个文件。
- 当前已核实的生产 OPEN 调用点仍只有两处：StrategyRuntimeService 调用 TradeExecutionApplicationService.openByRuntime(...)；StrategyHedgeRoundExecutionService 调用 TradeExecutionApplicationService.openByRuntimeWithOutcomeClassification(...)。TradeExecutionPort 的生产实现为 UnifiedTradeExecutionService。未发现 Kline 策略直接调用交易所下单接口，也未发现 DualHedge 绕过应用服务直接调用统一执行端口。
- 生产执行顺序复核：普通单笔与 DualHedge 逐腿 OPEN 均进入 UnifiedTradeExecutionService.execute(...)；创建执行幂等记录后，重新检查信号、余额和持仓，再调用 OpenCapacityService.reserve(...)，随后执行安全门禁和最终派发前检查。DualHedge 先原子 reserveBatch 两腿，逐腿执行时再按同幂等键校验/恢复容量；PAPER 不向交易所派单，但仍经过容量准入并写入确定性 FILLED 事实；TESTNET/LIVE 走真实交易所派发及各自的准备/租约门禁。
- 当前扫描是对 ruoyi-quant 模块主要业务服务、Runtime、策略和相关控制器的分批源码检查；仓库共有 1253 个 Java 源文件，其中 970 个生产 Java 文件。本轮未逐一读取全部 970 个文件，因此不将全仓库逐文件扫描标记为完成。GitHub code search 当前分支结果不可靠，不能用其空结果替代静态源码检查。
- H2 并发测试所用 INFORMATION_SCHEMA.SESSIONS.BLOCKER_ID 已核对 H2 官方系统表文档（https://h2database.github.io/html/systemtables.html）；文档明确该列表示阻塞当前会话的会话标识。该测试仍待实际执行。
- 本轮未修改生产代码；未发现需要为开仓调用链新增绕行修复的证据。总体进度仍为 58%；JUnit/Maven 未运行，MySQL 生产锁并发验证、2.4/2.5 生命周期验收、阶段一完整依赖扫描及后续阶段仍未完成。


### 2026-12-04 PAPER与UNKNOWN异常路径回归补充

- 复核 UnifiedTradeExecutionService.execute(...) 的异常分支及 OpenCapacityMapper.xml：确定未发送时调用 releaseFailed，但 SQL 额外要求 quant_execution_record.execution_status='FAILED'；若失败状态未能持久化、仍为 PENDING 或已为 UNKNOWN，则数据库不会释放容量。releaseNotDispatched 仅在对应幂等键不存在执行记录时生效，因此不会释放已进入执行/恢复链路的容量。
- 已触达交易所且响应未知时，执行记录标记 UNKNOWN，代码不调用 releaseFailed/releaseNotDispatched；交易所已返回结果但本地账本写入失败时，执行记录已确认，容量保留，由恢复/对账补齐账本。没有发现需要修改生产代码的错误释放路径。
- 补充 UnifiedTradeExecutionServiceTest.paperOpenReservesCapacityAndPersistsFilledFactWithoutExchangeDispatch：验证 PAPER 仍调用容量 reserve、写入 FILLED 执行事实并写订单账本，但不调用交易所 placeOrder。补充 hedgeRoundTimeoutAfterExchangeAttemptRemainsUnknown 的容量断言：UNKNOWN 不调用 releaseFailed 或 releaseNotDispatched。
- 修改文件：ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/UnifiedTradeExecutionServiceTest.java。提交：cd3ea032be814e93bc777073205688fd79b1a934；远程回读 SHA：12aa5a9a868ac1087e7c590ee5078ac6bfb172f2。
- 现有 OpenCapacityServiceTest.filledCoveredByNewSnapshotIsNotDeductedTwiceButUnknownStillReserves 已验证：UNKNOWN 对应预留不能被 releaseFailed 释放；只有执行记录更新为 FAILED 后，releaseFailed 才能释放该预留。本轮未重复添加同类数据库测试。
- 未运行 Maven/JUnit，未取得 CI 运行结果。PAPER 单测和 UNKNOWN 容量断言仅完成源码写入与远程回读，尚未编译/执行；总体进度仍为 58%。


### 2026-12-04 执行恢复状态与容量门禁审查

- 通用执行状态转换已核对：OPEN 创建 PENDING 使用账户行锁 + REQUIRES_NEW；确定未发送仅允许 PENDING -> FAILED；已触达交易所但无确定响应转 UNKNOWN；OPEN UNKNOWN 只有两次间隔至少一分钟的完整交易所核验才允许转 FAILED；精确订单事实核实后转 RECOVERED。Mapper CAS 均限制源状态及订单身份，FAILED 容量释放 SQL 仅接受 execution_status='FAILED'，不会因释放调用本身覆盖 UNKNOWN/PENDING。
- TESTNET 人工未执行恢复在同一事务内 CAS 终结执行记录、关闭 OPEN_PENDING 状态、完成恢复工单、释放派发票据并调用 releaseFailed；容量释放后还检查目标幂等键不再存在 RESERVED 记录。任一 CAS 或释放核验失败会回滚事务。
- DualHedge 恢复逐腿独立检查 LONG/SHORT；仅解析为 NOT_DISPATCHED 的腿释放对应幂等键。UNKNOWN、PARTIALLY_FILLED、FILLED_POSITION_UNVERIFIED、CONFLICT 均不进入该释放方法。现有测试 recoveryKeepsUnknownLegReservationAndReleasesOnlyNotDispatchedLeg 覆盖一腿 UNKNOWN、另一腿 NOT_DISPATCHED 的组合；恢复服务没有发现跨腿释放问题。
- 发现 PAPER 崩溃恢复缺口：UnifiedTradeExecutionService 在 PAPER 分支先创建 PENDING 执行记录、预留容量，随后才将其标记 CONFIRMED/FILLED 并写本地订单账本；若进程在 PENDING 创建后、CONFIRMED 持久化前退出，ExecutionRecoveryService 对 PAPER 凭证直接 continue，PENDING 将不会被恢复，容量预留和幂等键可能长期占用。实体虽有 paperSettled 字段，当前生产代码仅在创建时设 false，未发现用于结算或恢复的 Mapper 状态转换；主表 schema 也未将运行模式固化到执行记录。当前凭证 runMode 可能发生变更，因此不能仅凭恢复时凭证当前为 PAPER 就安全地把历史 PENDING 标记 FAILED。
- 本轮未对该 PAPER 缺口直接做猜测性修复：安全修复需要先明确执行记录如何持久化本次执行的模式身份，再设计 PAPER 专属崩溃恢复及容量释放 CAS；否则 TESTNET/LIVE 历史记录在凭证模式变化后可能被误判为无外部副作用。该项列为待解决问题，不视为验收通过。
- 生产代码未修改。已核对文件包括 ExecutionRecordService、ExecutionRecoveryService、TestnetOpenNotExecutedRecoveryService、DualHedgeOrderFactRecoveryService、StrategyHedgeRoundExecutionService、QuantExecutionRecordMapper.xml、OpenCapacityMapper.xml 及相应测试。源码审查不等于测试执行；Maven/JUnit 与 CI 仍未验证。总体进度保持 58%。


### 2026-12-04 PAPER正常结算路径修复与运行模式固化

- 复核真实 Mapper 后确认 PAPER 正常开仓原先错误调用 markAccepted(record, null, 'FILLED')；该 SQL 明确要求 exchange_order_id 非空且大于 0，因此 PAPER（没有交易所订单 ID）无法完成 CONFIRMED 状态迁移。上一轮 mock-only 测试没有覆盖数据库约束，不能证明正常路径有效。
- 已新增执行记录 run_mode 字段；UnifiedTradeExecutionService 创建 PENDING 时写入本次 runMode。新增迁移 script/sql/quant/V20261204_01__execution_record_run_mode.sql（幂等添加 nullable 列），并同步 quant_db.sql。历史记录保持 NULL，不从凭证当前模式回填。
- PAPER 开仓不再调用依赖交易所订单 ID 的 accepted()；先写入本地 quant_order 账本，再调用专用 markPaperSettled 状态迁移：仅允许 run_mode='PAPER'、operation_type='OPEN'、execution_status='PENDING' 且 exchange_order_id IS NULL 的记录转为 CONFIRMED/FILLED，并将 paper_settled 置为 1。没有伪造交易所订单 ID。
- ExecutionRecoveryService 对新记录使用持久化 run_mode；记录模式与当前凭证模式不一致时拒绝跨环境查询；历史 run_mode 为空时拒绝根据当前凭证模式猜测。PAPER 记录仍不走 Binance 订单查询，PENDING PAPER 的本地崩溃恢复尚未完成，仍可能保留容量，列为下一项待办。
- LIVESchemaStartupGuard 新增 quant_execution_record.run_mode 列检查，缺失时提示执行上述迁移。补充 ExecutionRecordServiceTest 的运行模式持久化与 PAPER 专用状态迁移测试；UnifiedTradeExecutionServiceTest 验证本地订单账本先于 paperSettled；ExecutionRecoveryServiceTest 验证凭证模式变更及历史模式缺失时不跨环境查询；LiveSchemaStartupGuardTest 验证迁移门禁。
- 修改生产文件：QuantExecutionRecord.java、QuantExecutionRecordMapper.java、QuantExecutionRecordMapper.xml、ExecutionRecordService.java、UnifiedTradeExecutionService.java、ExecutionRecoveryService.java、LiveSchemaContractMapper.java、LiveSchemaContractMapper.xml、LiveSchemaStartupGuard.java、quant_db.sql、新增 V20261204_01__execution_record_run_mode.sql；测试文件：ExecutionRecordServiceTest.java、UnifiedTradeExecutionServiceTest.java、ExecutionRecoveryServiceTest.java、LiveSchemaStartupGuardTest.java。
- 尚未实现 PAPER PENDING 崩溃恢复中的原子账本核验/状态终结/容量释放；本轮先修复正常结算并固化执行模式身份，避免进一步把当前凭证模式当作历史事实。该项未验收，不提升总体进度。
- 未运行 Maven/JUnit，未取得 CI 结果。当前环境缺 Maven，且可用 JDK 21 与项目要求 JDK 25 不一致；所有新增测试仅完成源码提交与远程回读。总体进度保持 58%。

- 最终复核补充：UnifiedTradeExecutionServiceTest 进一步断言 PAPER 创建执行记录时传入的 runMode 确为 PAPER，并使用 Mockito InOrder 验证 quant_order 本地账本写入先于专用 PAPER 结算；执行恢复测试同时覆盖历史 run_mode 为空和当前凭证模式已变化两种拒绝跨环境恢复情况。相关测试源码已远程回读，仍未执行。


### 2026-12-04 PAPER PENDING 崩溃恢复与容量释放原子化

- 新增 `PaperExecutionRecoveryService`，由 `ExecutionRecoveryService` 对运行模式已持久化且与当前凭证一致的 PAPER OPEN/PENDING，以及 PAPER OPEN/CONFIRMED 且 `paper_settled=0` 的记录调用；PAPER CLOSE、已完成本地持仓结算的 CONFIRMED、UNKNOWN 不进入此专用恢复路径，不调用 Binance 查询。
- 恢复只处理创建时间至少 5 分钟以前的 PAPER OPEN/PENDING，给同步的本地准备/账本写入留出宽限期，降低恢复任务与仍在执行的本地结算流程竞争的可能。恢复前先锁 `quant_credential` 账户行，再 `SELECT ... FOR UPDATE` 锁定精确执行记录；与 OPEN 创建、容量预留及容量释放使用相同账户行锁顺序。
- 本地订单事实使用执行记录的确定性 `client_order_id` 精确匹配 `quant_order.client_order_id` 和 `quant_order.idempotency_key`。注意订单账本的 `idempotency_key` 实际存储的是客户端订单号（`OrderLedgerService.upsert`），不等于原始执行记录幂等键；已按真实写入语义修正匹配条件。还核验账户、策略、实例、交易对、FILLED 状态、无交易所订单 ID、原始数量大于零且累计成交数量等于原始数量，并要求可恢复的参考成交价与杠杆快照。订单事实确认只执行 PENDING→CONFIRMED/FILLED，保持 `paper_settled=0`；随后调用 `PaperTradingService.recordOpenFill` 创建持仓并将 `paper_settled` 置 1。
- 若宽限期后完全不存在该客户端订单号对应的本地订单，目前 fail-closed 保留 PENDING 与容量预留，不自动标记 FAILED 或释放容量：现有执行记录未持久化 PAPER 账户已预留保证金金额，且容量预留可能尚未创建，无法证明可安全退款。该情形需要后续补齐保证金预留事实及账户退款原子事务后再恢复；不能把“未发现订单”直接等同于“可释放容量/可退款”。
- 如果本地订单存在但身份、状态、成交数量、参考成交价或杠杆快照不完整，或者同一客户端订单号出现多条记录，则 fail-closed：不确认、不创建持仓、不标记失败、不释放容量，保留待恢复状态供后续核验。已存在完整订单账本的崩溃窗口会恢复执行记录并幂等创建本地持仓，不重复生成订单。
- 新增 Mapper SQL：`selectPaperPendingForSettlement`、`selectPaperOpenForRecovery`、`markPaperOrderConfirmed`；新增 `PaperExecutionRecoveryServiceTest`，覆盖订单确认与持仓结算分离、PENDING/CONFIRMED 恢复、缺失订单与账本冲突 fail-closed；扩展 `ExecutionRecoveryServiceTest` 验证 PAPER PENDING/CONFIRMED 未结算记录路由到本地恢复且不访问交易所。
- 本轮新增生产文件 `PaperExecutionRecoveryService.java`；修改 `ExecutionRecoveryService.java`、`UnifiedTradeExecutionService.java`、`OrderLedgerService.java`、`PaperTradingService.java`、`QuantExecutionRecordMapper.java/.xml`；新增测试 `PaperExecutionRecoveryServiceTest.java`、`PaperTradingServiceTest.java` 并扩展 `ExecutionRecoveryServiceTest.java`、`UnifiedTradeExecutionServiceTest.java`。未新增数据库表或列，无需额外迁移。
- 验证状态：新增测试源码已提交并远程回读；未运行 Maven/JUnit，未取得 CI 结果。当前可用 JDK 21 与项目要求 JDK 25 不一致，且缺 Maven。特别是账户锁与双 Mapper 同事务回滚行为仍需在目标 MySQL 环境集成验证。总体进度仍保持 58%。

- 进一步收紧正常 PAPER OPEN 路径：`UnifiedTradeExecutionService` 不再分别调用订单账本 upsert 和 `paperSettled()`；改由 `PaperExecutionRecoveryService.settle()` 在同一 `REQUIRES_NEW` 事务内先锁账户行、再 `SELECT ... FOR UPDATE` 锁定仍为 PENDING 的执行记录、写入本地订单账本、最后 CAS 为 CONFIRMED/FILLED，但刻意保持 `paper_settled=0`。该标志代表本地 PAPER 持仓/资金结算完成，不代表订单账本已写入。若最后状态迁移失败，订单账本写入随事务回滚。
- 该结算事务与崩溃恢复共用账户行锁及执行记录锁顺序。若恢复先获得账户锁并把记录终结 FAILED，迟到的正常执行路径随后无法再取得 PENDING 执行记录，因此会在写订单账本之前被拒绝；若正常结算先获得锁，则恢复随后看到的已是 CONFIRMED，不会误释放容量。新增测试覆盖正常结算调用顺序、CAS失败、恢复已终结后的迟到结算拒绝。
- 修正本地订单账本匹配键：`OrderLedgerService.upsert` 将 `request.clientOrderId()` 同时写入 `quant_order.client_order_id` 与 `quant_order.idempotency_key`，而执行记录保存原始内部幂等键及转换后的 `client_order_id`。恢复必须用执行记录的 `client_order_id` 匹配账本两列；已增加原始幂等键与客户端订单号不同的测试数据，避免长幂等键哈希后漏认订单并错误释放容量。


### 2026-12-04 PAPER订单事实与本地持仓结算状态拆分

- 复核 `PaperTradingService.recordOpenFill` 后发现 `paper_settled` 的语义是本地持仓结算完成：该方法看到 `paper_settled=true` 会直接返回既有持仓，不创建新持仓。上一版 `PaperExecutionRecoveryService.settle` 在写入订单账本后就置该标志为 1，导致后续正常 `recordOpenFill` 跳过创建持仓。这是必须修复的状态语义错误；之前只验证执行记录和订单账本，没有验证持仓落库。
- 现拆成两个状态边界：`markPaperOrderConfirmed` 只将 PAPER OPEN 从 PENDING 更新为 CONFIRMED/FILLED，并明确保持 `paper_settled=0`；`PaperTradingService.recordOpenFill` 在确认执行状态后创建本地持仓，最后才将 `paper_settled=1`。因此正常路径的 `recordOpenFill` 不会误判已完成。
- 为使进程在订单账本已写入、持仓尚未创建时可恢复，`OrderLedgerService.upsert` 增加仅供 PAPER 调用的参考成交价快照写入；价格由 `OpenPositionCommand.notional / quantity` 计算，杠杆继续使用现有 `leverage_snapshot`。恢复核验要求 FILLED、完整数量、正参考成交价、正杠杆及策略归属完整；持仓方向优先使用 LONG/SHORT position_side，PAPER 单向订单未提供该字段时依据 BUY/SELL 确定 LONG/SHORT。
- `ExecutionRecoveryService` 现在会路由 PAPER OPEN/CONFIRMED 且 `paper_settled=0` 的记录；恢复服务在账户锁和执行记录锁内核验本地订单，必要时先将 PENDING 转 CONFIRMED，再调用 `PaperTradingService.recordOpenFill`。该方法本身使用同一事务管理器的 REQUIRED 事务，恢复时订单事实确认与持仓写入共同提交；正常运行时则由原有 Runtime 后续调用完成持仓创建。
- 重新审查“没有本地订单”的恢复分支，发现旧实现只释放 `quant_open_capacity`，却没有退款 `quant_paper_account` 已预留保证金。当前执行记录也未固化该笔 PAPER 预留保证金，且容量预留可能尚未创建，因此不能安全退款。本轮改为保留 PENDING 和容量占位并 fail-closed，不再自动 FAILED/释放；保证金金额持久化及退款原子化列为明确未完成项。
- 新增 `PaperTradingServiceTest`，验证 CONFIRMED/FILLED 且 `paper_settled=0` 时创建持仓、PENDING 时拒绝创建；`PaperExecutionRecoveryServiceTest` 覆盖订单事实确认不提前置 `paper_settled`、PENDING 与 CONFIRMED 未结算恢复、缺失订单/账本冲突保留；`ExecutionRecoveryServiceTest` 增加 CONFIRMED 未结算路由；`UnifiedTradeExecutionServiceTest` 验证参考成交价随 PAPER 结算调用传递。
- 本轮未处理开仓通知的崩溃一致性：`StrategyRuntimeService` 在策略状态保存后才调用 `StrategyOpenLifecycleService.notifyOpen`；PAPER `notifyOpen` 走直接 Outbox 入队，当前调用未使用可由执行记录重放的稳定去重键。若进程在状态保存后、通知入队前退出，现有持仓恢复不会自动补发开仓通知。此项需要后续设计事务性、幂等的开仓生命周期 Outbox，不应简单在重启时重复调用现有 `notifyOpen`。
- 修改生产文件：`PaperExecutionRecoveryService.java`、`ExecutionRecoveryService.java`、`UnifiedTradeExecutionService.java`、`OrderLedgerService.java`、`PaperTradingService.java`、`QuantExecutionRecordMapper.java/.xml`；测试：`PaperExecutionRecoveryServiceTest.java`、`PaperTradingServiceTest.java`、`ExecutionRecoveryServiceTest.java`、`UnifiedTradeExecutionServiceTest.java`。无新增数据库表/列。
- 验证状态：源码已提交并远程回读；未运行 Maven/JUnit，未取得 CI 结果。当前环境缺 Maven，且只有 JDK 21，项目要求 JDK 25。MySQL 事务、正常 PAPER 开仓端到端（执行记录→订单账本→持仓→策略状态→保护）尚未实测。总体进度保持 58%。


### 2026-12-04 PAPER开仓通知持久化与崩溃补偿

- 查明当前普通 Runtime 的 PAPER 开仓通知调用传入 `orderId=null`，会绕过 `FACT_PENDING`，直接发送通知；若进程在策略状态保存后、通知入队前退出，执行恢复无法补建通知。LIVE/TESTNET 的开仓通知则已有订单号级 FACT_PENDING，不能把其 Binance 成交时间核验流程直接套到 PAPER。
- 新增 `StrategyOpenLifecycleService.notifyPaperOpen`，普通 Runtime 的 PAPER 分支改用执行记录原始 `idempotencyKey` 作为稳定身份；LIVE/TESTNET 仍沿用原订单号通知路径，不改变交易所成交时间核验。
- `QuantTradeNotificationService` 新增 PAPER_OPEN FACT_PENDING 任务：通知先持久化，使用 `quant_notification.dedup_key` 的 SHA-256 唯一键及 `PAPER_OPEN:<executionKey>` 任务身份；任务处理时不访问 Binance，直接使用已确认的 PAPER 成交事实构建开仓通知。
- 新增定时补偿扫描：从 `quant_execution_record` 读取 `run_mode=PAPER`、OPEN、CONFIRMED/FILLED、`paper_settled=1` 的执行记录，关联完整 `quant_order` 与策略定义；如果不存在对应 PAPER_OPEN Outbox 任务，则按同一个执行幂等键补建。查询要求订单 FILLED、成交量/均价/杠杆有效、方向可核验且非 reduce-only。恢复扫描无法可靠还原当时生效的策略交易对开仓比例和原始触发原因，因此不使用策略默认比例伪造，恢复通知中比例显示待核实、原因使用通用 PAPER 开仓成交描述。使用已有 `average_price` 迁移列和 `quant_notification.dedup_key` 唯一索引，无新增数据库表或列。
- PAPER_OPEN FACT_PENDING 处理后，系统消息和每个邮箱的子 Outbox 也使用执行幂等键派生的独立 dedup_key；只有所有子 Outbox 均已存在或成功入队，父任务才标记 SENT，避免“子通知已入队、父任务状态尚未更新”时重复创建通知记录或提前丢弃父任务。外部消息/邮件服务与本地数据库不共享事务，因此投递仍是 at-least-once：在外部已接收、Outbox 尚未标记 SENT 的极窄崩溃窗口，外部渠道仍可能重复投递；本轮保证的是任务/Outbox 记录创建幂等，不宣称外部投递 exactly-once。
- 新增 `QuantTradeNotificationServiceTest` 两个测试源码：PAPER 开仓通知重复调用只创建一个任务；执行记录已完成结算但通知任务缺失时可从订单事实补建。测试未实际运行。
- 修改文件：`QuantTradeNotificationQueryMapper.java`、`QuantTradeNotificationService.java`、`StrategyOpenLifecycleService.java`、`StrategyRuntimeService.java`、`QuantTradeNotificationServiceTest.java`。无新增迁移；依赖现有 `V20261107_03__quant_order_average_price.sql` 和 `V20261203_03__notification_outbox_dedup.sql`。
- 当前进度调整为实施 60%、验证 58%：本轮 4.4 已完成代码实施和测试源码补充，但 Maven/JUnit 未运行、MySQL SQL/唯一索引与多实例并发未验证，故 4.4 仍保持未验收状态。保护初始化与通知的端到端生命周期、外部投递极窄窗口仍待验证/处理。


### 2026-12-04 PAPER 开仓恢复后的保护初始化补偿

- 检查 `StrategyRuntimeService.reconcilePaperPendingExecution` 后发现：当 PAPER 执行记录已 CONFIRMED、持仓已由执行恢复服务创建，但策略 Runtime 仍停留在 OPEN_PENDING 时，原恢复分支只加载持仓、更新状态并清除 pending 字段；随后直接返回。
- 该路径未调用 `freezeFilledProtection`、`ensureHardStop` 或 `syncPluginProtections`。因此恢复后的持仓可能已被标记 OPEN 且清除恢复门禁，却没有重新进入保护初始化。
- 已修复该分支：恢复持仓后同步补齐 entryPrice、initialPositionQty、initialMargin，冻结保护事实；将 recoveryRequired 保持为 true、标记 protectionDegraded；保存状态后调用现有硬止损同步入口，并在有效价格可用时调用插件动态保护同步。
- 动态保护仍通过 StrategyPlugin 和现有 ProtectionOrderService 执行；未修改 Kline/Dual 的保护规则、阈值、价格口径或数量语义。保护确认成功后，沿用既有保护同步完成路径解除 recoveryRequired。
- PAPER 通知继续依赖已有的稳定 execution key Outbox 和恢复扫描，不在此处重复直接发送通知。
- 修改文件：`ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/runtime/StrategyRuntimeService.java`。
- 提交：`ee49a9f973d890b3d58f24b90a5f93fc7c2e153b`。
- 验证：已通过 GitHub 远程读取回看目标代码块并确认修改提交；未执行 Maven/JUnit，尚无 MySQL 或 PAPER 端到端运行证据，因此本项标记为“代码实施完成、验证待执行”。


### 2026-12-04 LIVE/TESTNET 开仓后保护恢复链审查

- 审查 `StrategyRuntimeService` 的 LIVE/TESTNET 开仓持久化顺序：发单前先保存 `OPEN_PENDING`、`pendingIdempotencyKey` 和冻结参数；成交确认后先保存 OPEN 状态及保护事实，并将 `recoveryRequired=true`，随后才入队通知和启动保护同步。因此在订单已成交但通知/保护尚未执行时退出，启动恢复仍有持久化门禁，不会把持仓当作已完成保护。
- Runtime 启动会先调用 `ProtectionOrderService.recoverDispatchBeforeStrategyStart`；存在活动保护派发时先按派发身份恢复，未能确认时阻止策略启动。UNKNOWN 保护创建不会直接重新提交；服务要求精确核验原 clientAlgoId/交易所订单身份及同周期保护账本，无法确认时保留派发阻断。
- `resumeRecoveryIfNeeded` 对持久化的 pending/recovery/unsafe 状态立即触发账户事实对账。`reconcilePendingExecution` 对 OPEN/CLOSE 先按原执行幂等键查询执行记录和交易所订单；查询异常保留 UNKNOWN，不创建新幂等键、不重发原订单。持仓事实恢复后，`reconcilePosition` 再核验账户快照、租约和策略状态版本，之后通过 `ensureHardStop` 与 `syncPluginProtections` 重建硬止损和插件动态保护。
- `requestProtectionSync` 在持仓周期冻结事实不完整、状态刷新中、退出协调中或运行时关闭时拒绝派发；保护同步成功后才沿现有路径解除恢复门禁。旧保护任务过期时通过交易所空仓核验后清理，不以本地 position=null 作为撤单依据。
- 本轮未发现需要修改 LIVE/TESTNET 生产代码的明确缺口，因此没有为了增加改动而新增恢复门面或重试逻辑。PAPER OPEN/PENDING 的恢复保护缺口已在上一项单独修复。
- 尚未通过运行测试证明上述跨进程恢复链：需要覆盖 (a) 交易所已成交、本地执行记录仍待恢复；(b) 执行记录已确认、策略状态仍 OPEN_PENDING；(c) OPEN 状态和保护事实已保存、保护创建请求为 DISPATCHING/UNKNOWN；(d) 保护已在交易所创建、本地终态未提交；(e) 原执行订单 UNKNOWN 时重启不得产生第二个订单。还需验证 Kline 与 Dual 插件动态保护各自保持原规则。
- 本轮修改文件仅为实施文档；无生产代码改动、无新增测试源码。Maven/JUnit、JDK 25 构建、MySQL 与 Binance TESTNET 验证均未执行。总体实施进度保持 61%，验证进度保持 58%。


### 2026-12-04 LIVE/TESTNET 保护派发精确身份恢复测试补充

- 检查现有 `ProtectionOrderServiceTest` 后确认，已有测试覆盖 UNKNOWN 精确订单恢复、订单查询超时保持阻断、已持久化交易所订单但本地事实写入失败保持阻断、无活动票据时 PREPARED 意图恢复，以及 UNKNOWN 不盲目重新派发等路径。
- 本轮补充两个此前缺少的启动恢复身份边界测试：
  1. 活动 `PROTECT_CREATE` 派发票据存在，但按账户/交易对/clientAlgoId 查不到本地保护意图时，启动必须阻断，且不得查询/创建交易所保护单或释放票据。
  2. 查询返回的本地保护记录 clientAlgoId 与活动派发票据不一致时，同样阻断，不得进行交易所查询、创建或票据恢复。
- 只修改 `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/protection/ProtectionOrderServiceTest.java`，未改生产代码；没有新增数据库字段或表。
- 以上是测试源码补充，未执行 Maven/JUnit；不能据此标记测试通过。MySQL 持久化与 Binance TESTNET 故障注入仍待执行。
- 总体代码实施进度：62%；验证进度：58%。


### 2026-12-04 保护目标协调器隔离与替换状态审查

- 审查 `ProtectionTargetCoordinator`、`ProtectionTargetMapper.xml`、`ProtectionTargetCoordinatorTest` 及 `ProtectionOrderService` 的调用链。保护目标 key 由 credentialId、positionCycleKey、positionSide、protectionType 共同计算；LONG/SHORT 两腿及 HARD_STOP/STEP_TP 等保护类型各自独立。Kline 与 Dual 的隔离依赖各自持仓周期身份，不把策略类型作为共享目标键的一部分。
- `prepare` 在 REQUIRES_NEW 短事务中锁定目标行，拒绝已有 pending/previous 的目标，先持久化保护意图和目标版本，再由调用方在事务外请求交易所；插入失败会回滚目标版本。`confirmed`、`terminal`、`cleaned` 和 `markOrderTerminal` 分别维护确认、待确认、旧单清理和终态引用。
- 替换链在创建新单前要求旧单精确确认终态；旧单撤销失败或执行量不为零时不创建替代单。目标行的 previous_order_id 保留旧单关联，清理完成后才清除。现有 `ProtectionOrderServiceTest` 已覆盖旧硬止损终态确认后才创建替代单、止盈旧单撤销/成交核对，以及保护触发与撤单竞态的一部分路径。
- 新增 `ProtectionTargetCoordinatorTest.protectionTargetsAreIsolatedByPositionSideAndProtectionType`：在相同账户和持仓周期下，同时持有 LONG/SHORT 与 HARD_STOP/STEP_TP 四个目标租约，分别写入 pending 意图，验证四个目标行及 pending_order_id 不互相覆盖。该测试验证对冲双腿和保护类型的目标键隔离。
- 本轮只修改 `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/protection/ProtectionTargetCoordinatorTest.java` 与本实施文档；未修改生产代码、未新增表/字段。
- 尚未完成运行时并发故障注入：包括两个协调器实例同时争抢同一目标租约、交易所撤销成功但本地旧单清理未提交、交易所创建成功但本地 confirm 事务回滚，以及进程重启后的完整恢复。当前新增测试仅为源码，Maven/JUnit 未执行。
- 总体代码实施进度：63%；验证进度：58%。


### 2026-12-04 保护目标租约竞争与确认回滚测试补充

- 新增 `ProtectionTargetCoordinatorTest.concurrentCoordinatorsCannotAcquireTheSameTargetLease`：两个独立协调器实例通过屏障同时争抢同一账户、持仓周期、方向和保护类型目标；持有者在竞争窗口内不释放租约，断言两个实例中恰好一个获得租约，另一个被拒绝。测试使用真实 H2/MyBatis Mapper 更新语句，而非 mock 租约结果。
- 新增 `ProtectionTargetCoordinatorTest.exchangeAcceptedOrderRemainsPendingWhenLocalConfirmationTransactionRollsBack`：先持久化本地保护意图，再模拟交易所已接受原订单；通过 H2 CHECK 约束令本地 `confirmTarget` 更新失败，断言确认事务回滚后原 `pending_order_id` 仍保留、`current_order_id` 未写入。移除故障约束后，仅对同一订单执行确认，验证原意图可完成恢复，不需要创建第二张订单。
- 这两项仅增加测试源码，没有修改生产代码、数据库迁移或业务状态语义。已有 `sameCycleIsExclusiveAndPendingIntentSurvivesRestart` 继续覆盖另一协调器接管后读取原 pending 意图并完成确认；本轮未重复添加相同的重启测试。
- 旧保护单撤销已成功但本地清理事务回滚的故障窗口仍需沿 `ProtectionOrderService` 实际撤单/替换调用链补测；不能仅用协调器字段写入测试代替交易所撤单核验。
- 测试源码尚未执行；当前环境缺 Maven 且仅有 JDK 21，项目要求 JDK 25。H2 并发与 CHECK 约束测试仍需在目标构建环境执行，并补充 MySQL 集成验证。没有测试运行结果，不标记为通过。
- 总体代码实施进度：64%；验证进度：58%。


### 2026-12-04 旧保护单撤销成功但本地状态未提交的恢复测试

- 新增 `ProtectionOrderServiceTest.hardStopReplacementWaitsForLocalPersistenceAfterExchangeCancellation`，沿真实服务编排入口 `ensureMarginHardStop` 覆盖硬止损数量变化的替换路径。
- 测试模拟旧 Algo 第一次查询为 NEW、撤销后精确查询为 CANCELED，但本地 `mapper.updateById` 在终态写入时失败。首次调用必须失败关闭：不创建替代单，并将撤单派发票据保持 UNKNOWN。
- 测试随后将 Mockito 中的实体恢复为数据库已提交的 WORKING 状态，再启动下一轮恢复；服务必须重新查询原 clientAlgoId/Algo ID，确认交易所 CANCELED 后才创建一张替代保护单。断言首次撤销失败窗口中不创建替代单；恢复轮次重新核验原 Algo 并沿现有撤销流程收敛，替代单只创建一次，且原单两次撤销调用均绑定同一订单身份。
- 该测试通过 mapper 故障注入和实体回滚模拟持久化失败窗口，验证服务层失败关闭及重试行为；它不是数据库事务集成测试，仍需在 MySQL 测试环境验证真实事务回滚与目标行 previous/current 引用原子性。
- 本轮仅修改 `ProtectionOrderServiceTest.java` 与本实施文档；无生产代码、表结构或业务状态变更。Maven/JUnit 仍未执行（当前环境缺 Maven、只有 JDK 21，项目要求 JDK 25）。
- 总体代码实施进度：65%；验证进度：58%。


### 2026-12-04 保护目标旧单引用清理失败回滚测试补充

- 新增 `ProtectionTargetCoordinatorTest.terminalReferenceCleanupRollsBackTogetherAndCanRecover`，使用现有 H2 + MyBatis 真实 Mapper/事务夹具，先创建并确认旧保护单，再持久化替换意图，使旧单同时关联 current/previous，新单保持 pending。
- 通过 H2 CHECK 约束模拟旧单终态清理时数据库拒绝同时清空旧单引用。断言 `markOrderTerminal` 失败后，数据库中的 `current_order_id`、`previous_order_id` 和替换 `pending_order_id` 均保持原值；不存在部分清理。
- 移除约束后，使用同一旧订单身份重试清理，再确认原替换订单，断言 current 指向替换单、pending 与 previous 均清空，且本地订单意图仅有两条，没有重新插入第三条订单。
- 本测试覆盖协调器 Mapper SQL 的真实数据库约束失败与单语句原子回滚；不模拟 Binance 网络，也不等价于 MySQL 生产版本集成验证。由于 `markOrderTerminal` 是单条 UPDATE，其 current/previous 两列更新由数据库语句原子提交；若 UPDATE 失败，目标行不应部分更新。
- 本轮仅修改 `ProtectionTargetCoordinatorTest.java` 与本实施文档；未修改生产代码、数据库迁移或业务状态语义。Maven/JUnit 未执行，不能标记测试通过；仍需 JDK 25 构建、MySQL 集成及 Binance TESTNET 故障恢复验证。
- 总体代码实施进度：66%；验证进度：58%。


### 2026-12-04 阻止保护替换流程提前清理未决 previous 引用

- 审查 `ProtectionOrderService.cancelSuperseded` 后发现：它只遍历 `ACTIVE_STATUSES` 中的旧单，随后无条件调用 `Lease.cleaned()`。但 `FINISHED`（Algo 已触发）和 `PARTIALLY_FILLED` 不在该活动状态集合中；如果目标行仍引用这类旧单为 `previous_order_id`，原流程会跳过旧单核验并直接清空引用，可能丢失待核验触发/成交事实。
- 最小修复：遍历活动旧单后，若目标仍有 `previous_order_id`，必须读取对应本地保护账本并核验账户、持仓、周期及保护类型身份；仅允许已持久化的 CANCELED/EXPIRED/REJECTED 且执行量明确为零，或 NOT_SENT，清除该引用。FINISHED、PARTIALLY_FILLED、UNKNOWN、身份缺失或执行量未知一律失败关闭，不调用 `cleaned()` 释放引用。
- 对已经持久化为未成交终态、但此前目标引用清理失败的旧单，重试时复用该终态事实清理引用，不再重复向交易所发送撤单请求。清理后再次读取目标状态，确认原 previous ID 已消失才允许继续。
- 修改生产文件：`ProtectionOrderService.java`；无数据库表/字段变更。此修复不改变 Kline/Dual 的保护价格、数量、触发或止盈止损规则，只收紧旧单状态尚未收敛时的清理门禁。
- 本轮尚未新增针对该服务分支的自动化测试，也未执行 Maven/JUnit；需要补充 FINISHED/PARTIALLY_FILLED 保留引用、CANCELED 零成交恢复清理的服务层测试，并在 JDK 25/MySQL 环境执行。故本项标记为代码修复待测试验收。
- 总体代码实施进度：67%；验证进度：58%。


### 2026-12-04 previous 保护引用服务层回归测试

- 新增 `ProtectionOrderServiceTest` 三个场景，使用 H2 + MyBatis 真实 `ProtectionTargetCoordinator` 状态表，并将协调器租约注入服务当前线程，直接验证 `cancelSuperseded` 的清理门禁：
  1. previous 保护单为 FINISHED 且有成交量，必须失败关闭并保留 `previous_order_id` 与替换 `pending_order_id`；
  2. previous 保护单为 PARTIALLY_FILLED，必须失败关闭并保留两个引用；
  3. previous 保护单已持久化为 CANCELED 且成交量为零时，允许恢复清理 previous 引用，保留替换 pending，且不向交易所重复发送撤单。
- 这些测试不模拟 Binance 查询/撤单回执，验证的是服务层对已持久化账本状态的门禁决策及真实目标表状态变化。测试通过反射调用私有协调方法并注入 ThreadLocal 租约，属于针对内部状态分支的单元/数据库混合测试；后续仍需端到端调用入口验证。
- 本轮仅新增 `ProtectionOrderServiceTest.java` 和实施文档，无生产代码及数据库结构修改。Maven/JUnit 尚未执行，不能标记测试通过。
- 总体代码实施进度：67%；验证进度：58%。


### 2026-12-04 previous 保护引用身份校验一致性修复

- 对比 `reconcileTerminalPreviousTarget()` 与 `cancelSuperseded()` 后发现身份校验不一致：前者校验订单的账户、持仓、周期、交易对、方向及保护类型；后者此前遗漏交易对和持仓方向。
- 这会导致一个异常账本引用在账户/持仓/周期/保护类型相同、但交易对或方向不匹配时，仍有机会被当作当前目标的旧单清理。已在 `cancelSuperseded()` 增加 symbol 与 positionSide 精确校验，并将调用方现有持仓身份透传；不改变撤单、交易所确认或策略定价逻辑。
- 新增服务测试：CANCELED 零成交旧单若持仓方向不匹配，或交易对不匹配，均必须保留 `previous_order_id` 并失败关闭；既有 FINISHED、PARTIALLY_FILLED 阻断与 CANCELED 零成交恢复清理测试继续保留。
- 本轮涉及生产文件 `ProtectionOrderService.java`、测试文件 `ProtectionOrderServiceTest.java` 与本实施文档。未修改数据库结构。
- 测试仍未执行；Maven/JDK25运行环境限制未解除，CI状态为空，不标记验收通过。
- 总体代码实施进度：68%；验证进度：58%。


### 2026-12-04 保护目标终态引用精确性测试

- 审查 `ProtectionTargetCoordinator.Lease` 与 `ProtectionTargetMapper.xml` 的终态转换：
  - `terminal(local)` 仅当 `pending_order_id` 精确等于该订单ID时清除pending；订单ID不匹配时不执行清理。
  - `markOrderTerminal(local)` 的SQL仅在 `current_order_id` 或 `previous_order_id` 精确匹配时清理对应引用，并受owner token及租约有效期约束；影响行数非1会将租约标记为失效并失败关闭。
  - `confirmed(local)` 对存在的pending意图校验订单ID；pending为空时允许启动恢复路径确认已核验的现有订单，这是既有恢复语义，不应改为强制pending匹配。
  - `cleaned()` 当前是租约有效时清除previous字段的最终清理动作；其调用方 `cancelSuperseded()` 在调用前已确认previous引用消失。没有发现需要修改生产SQL的证据。
- 新增两个H2/MyBatis真实SQL测试：
  1. 对错误订单ID调用 `terminal()` 不得清除其他订单的pending；随后对精确订单ID调用才清除。
  2. 对只存在于pending、而非current/previous的订单调用 `markOrderTerminal()` 必须失败关闭，且直接读取数据库确认current、previous、pending原值均未被改写。
- 第二个测试在预期租约失效后直接读取数据库，不再调用该租约的 `state()`，避免测试本身触发失效租约检查。
- 本轮仅新增 `ProtectionTargetCoordinatorTest.java` 与本实施文档，无生产代码/SQL/数据库结构变更。测试未执行，Maven/JDK25限制仍在。
- 总体代码实施进度：68%；验证进度：58%。

### 2026-12-04 阻止过期保护确认覆盖当前订单

- 审查发现 Lease.confirmed() 为支持启动恢复，允许在 pending_order_id 为空时确认一个已由交易所核验的本地订单；但原实现没有限制 current_order_id。若当前目标已经指向订单A，迟到的订单B确认回调在pending为空时仍可能把current覆盖为B，丢失A的目标关联。
- 最小修复：保留“pending为空时允许恢复确认”的既有语义，但仅当 current_order_id 为空或已等于待确认订单ID时允许；如果current指向另一订单且没有对应pending意图，则失败关闭。存在与订单B匹配的pending时，仍允许B完成替换并成为current，兼容“先持久化替换意图、后确认新单”的正常流程。
- 新增 ProtectionTargetCoordinatorTest.recoveryConfirmationCannotReplaceAnotherCurrentOrderWithoutPendingIntent：先确认订单A，再模拟订单B的迟到恢复确认，断言拒绝覆盖且A仍为current；同时验证对A自身重复确认仍可幂等恢复。已有 terminalReferenceCleanupRollsBackTogetherAndCanRecover 覆盖存在B的pending时，B确认替换A的正常流程。
- 修改生产文件 ProtectionTargetCoordinator.java、测试文件 ProtectionTargetCoordinatorTest.java 与本实施文档；无Mapper SQL、数据库结构或策略规则修改。
- 测试尚未运行；Maven/JDK25限制仍在。需在目标环境执行JUnit，并在MySQL集成环境验证事务锁与迟到确认并发场景。
- 总体代码实施进度：69%；验证进度：58%。

### 2026-12-04 保护意图插入与目标更新原子回滚测试

- 继续审查 Lease.prepare() 的事务边界。协调器使用 TransactionTemplate(REQUIRES_NEW)，在同一事务回调中先执行调用方提供的保护意图 insert/update，再执行 prepareTarget 更新目标版本、pending_order_id 和 previous_order_id；任一步抛异常都会回滚该短事务。外部 Binance 请求位于 prepare() 返回之后，不在该事务内。
- 已有 failedIntentInsertRollsBackVersionAndConfirmationCannotRegress 覆盖意图插入回调自身失败时目标版本与测试订单记录回滚，但没有覆盖“意图插入成功、随后目标行更新失败”的反向故障窗口。
- 新增 ProtectionTargetCoordinatorTest.targetUpdateFailureRollsBackInsertedProtectionIntent：通过 H2 CHECK 约束使 prepareTarget 在插入测试保护意图后失败，断言意图记录也被回滚、目标版本仍为0且pending为空。该测试补齐了同一事务内两个写入步骤的原子性证据。
- 未发现需要修改生产代码的事务边界缺陷：意图写入回调和目标行更新均由同一个 REQUIRES_NEW TransactionTemplate 包裹；现有调用在 prepare() 成功返回后才进入交易所派发。该结论仍以Mapper/测试使用同一Spring事务数据源为前提，生产MySQL事务引擎及实际Spring上下文尚待验证。
- 本轮仅修改 ProtectionTargetCoordinatorTest.java 与本实施文档；无生产代码、Mapper SQL、数据库结构或策略规则变更。
- 测试尚未运行；Maven/JDK25限制仍在。需要在JDK25环境运行JUnit，并在MySQL集成环境确认相关业务表为事务型引擎且使用同一数据源事务管理器。
- 总体代码实施进度：69%；验证进度：58%。

### 2026-12-04 保护单派发票据创建失败的未发送状态修正

- 审查 `placeProtection -> submitProtected` 状态链发现：LIVE/TESTNET 的 `dispatcher.begin()` 原先位于 `submitProtected` 内部 try/catch 之前。该方法只在本地事务中申请账户-交易对派发槽并写入派发票据，成功返回前不调用 Binance；但若票据插入或事务提交失败，异常会直接到达外层，并被 `protectionFailureStatus()` 默认分类为 UNKNOWN。
- 这会把确定未发出请求的本地持久化故障误记为未知提交结果，并让保护目标 pending 保持占用。虽然失败关闭不会导致重复发送，但状态语义不准确，且增加无必要的恢复阻塞。
- 最小修复：将 `dispatcher.begin()` 纳入明确的本地票据创建异常边界；`DispatchBlockedException` 与已有 `OrderNotSentException` 原样透传，其余 RuntimeException 转为 `ProtectionOrderNotSentException`。外层沿现有路径将保护意图记录为 NOT_SENT，并在有目标租约时清除对应 pending。只有 begin 成功、进入 `gateway.placeProtectionOrder()` 前后发生的异常，才继续按 attempted 状态区分 NOT_SENT/UNKNOWN。
- 新增 `ProtectionOrderServiceTest.dispatchTicketPersistenceFailureIsRecordedAsNotSent`：模拟 begin() 本地持久化失败，断言异常明确为 OrderNotSentException、保护意图状态为 NOT_SENT、不调用 Binance 下单且不标记 dispatcher UNKNOWN。既有 blocked dispatch 测试继续覆盖派发槽被占用的明确未发送路径。
- PAPER 不使用 LiveOrderDispatcher，仍走本地保护意图持久化后执行 PAPER gateway 路径；本次修正只影响 LIVE/TESTNET 派发票据创建失败，不改变 PAPER、策略保护规则或交易所请求后的 UNKNOWN 处理。
- 修改文件：`ProtectionOrderService.java`、`ProtectionOrderServiceTest.java` 与本实施文档；无数据库结构、Mapper SQL或策略规则变更。
- 测试尚未执行；Maven/JDK25限制仍在。仍需在目标环境执行JUnit，并验证真实数据库事务提交失败时 begin() 回滚后确实没有活动派发票据。
- 总体代码实施进度：70%；验证进度：58%。

### 2026-12-04 保护意图 DISPATCHING CAS 失败并发接管审查

- 审查 `submitProtected()` 中 PREPARED/当前状态到 DISPATCHING 的条件更新：SQL按保护意图ID、读取时状态、exchange_order_id IS NULL 做CAS；影响行数不是1时抛 `ProtectionIntentChangedException`，不会调用 Binance。
- 该异常在派发方法内部仍会执行 `dispatcher.notSent(ticket)`，只终结本次刚创建且尚未发出请求的账户-交易对派发票据；随后专用异常绕过外层通用失败处理，不用旧实体 `updateById` 覆盖数据库中的新状态，也不调用目标租约 `terminal()` 清除pending。
- 这种处理是必要的：CAS失败意味着本线程没有取得该保护意图的派发权。若另一线程已把意图推进到 DISPATCHING/其他状态，保留目标pending由实际持有者继续处理；本线程不能释放其他线程的保护目标或重写其账本。若CAS失败源于意外状态/记录缺失而非并发接管，也会失败关闭，保留pending等待恢复/人工核验，不会误发订单。
- 新增 `ProtectionOrderServiceTest.concurrentProtectionIntentChangeReleasesOnlyItsOwnDispatchTicket`：模拟条件更新返回0，断言本线程派发票据走 `notSent`、不走 `unknown`、不调用交易所下单，也不使用旧实体执行 `updateById`。
- 现有恢复路径 `recoverProtectionCreate()` 通过精确 clientAlgoId 查询本地意图并核验交易所事实；无法确认时保持账户交易对派发阻断。未发现应在CAS失败处自动清除目标pending或自动重试的安全依据，因此不修改生产代码。
- 测试尚未运行；Maven/JDK25限制仍在。当前测试验证服务分支行为，尚未通过真实多线程并发集成测试证明两个服务实例争抢同一保护意图的完整时序。
- 本轮修改仅测试文件和实施文档；总体代码实施进度维持70%，验证进度维持58%。

### 2026-12-04 保护创建恢复同步目标账本

- 审查确认：`recoverProtectionCreate()`此前调用 `confirmOnExchange(..., false)`，成功时会将本地保护单更新为 `WORKING` 并通过精确 `clientOrderId`/Algo ID 核验后释放创建派发票据，但该启动恢复路径没有取得 `ProtectionTargetCoordinator.Lease`，也没有将同一意图写入目标账本的 `current_order_id`、清空 `pending_order_id`。
- 风险：交易所保护单已生效、派发票据已释放，但目标账本仍保留pending。后续同一保护类型调用 `prepare()` 会因 pending 未清理而持续抛 `PendingTargetException`，形成保护目标账本与订单账本不一致。
- 最小修复：`recoverProtectionCreate()`基于本地意图的 positionId、symbol、positionSide、positionCycleKey 构造恢复作用域，通过现有 `coordinated()` 取得相同目标租约；完成原有交易所精确核验后，仅当本地意图已变为 `WORKING` 时调用该租约的 `confirmed(local, stepIndex)`，再判断创建派发票据是否已释放。未改变交易所请求、订单身份或UNKNOWN重试策略。
- 新增 `ProtectionOrderServiceTest.startupRecoveryConfirmsThePersistentProtectionTargetBeforeReturningSuccess`：使用真实H2/MyBatis `ProtectionTargetCoordinator`，先持久化pending目标，再模拟交易所返回与本地身份一致的活动保护单；断言启动恢复后current指向原订单ID、pending/previous清空、本地状态为WORKING，且不重新创建订单。
- 若目标账本确认事务失败，恢复方法返回失败并保持启动阻断；目标pending仍保留，后续同类保护目标无法生成第二份意图。派发票据的精确交易所核验仍遵循原逻辑。
- 测试尚未运行；Maven/JDK25限制仍在。H2测试覆盖目标账本恢复路径，不替代MySQL真实事务与Binance联调验证。
- 本轮生产代码、测试和文档均已提交；总体代码实施进度更新为71%，验证验收进度维持58%。

### 2026-12-04 保护创建恢复本地确认写入失败重试验证

- 追踪 `confirmOnExchange()`：交易所返回身份匹配的 NEW/WORKING 保护单后，先把本地意图更新为 WORKING；只有 `mapper.updateById()` 成功后才调用 `dispatcher.recoverVerifiedProtection()`。因此本地写入失败会抛异常，恢复入口捕获后返回 false，派发票据不会释放。
- 本轮增加 `startupRecoveryKeepsTicketAndPendingWhenLocalConfirmationWriteFailsThenConverges`：使用真实H2/MyBatis目标协调器，先持久化pending目标；第一次恢复模拟本地WORKING状态更新影响行数为0，断言恢复失败、目标current仍为空、pending仍指向原订单，且没有调用派发票据恢复；第二次恢复从数据库语义上重新读取UNKNOWN意图，模拟更新成功，断言current指向原订单、pending清空、派发票据精确恢复，且不重新创建保护单。
- 此测试验证本地确认写入失败后可通过下一轮启动恢复收敛；使用两个独立实体对象模拟数据库重新读取，避免第一次调用中实体内存状态变为WORKING污染第二轮。
- 生产代码无需修改：原流程的写入顺序已正确实现失败关闭。交易所事实确认但本地更新失败时，派发票据及目标pending均保留；下一轮仍按原clientAlgoId/algoId精确核验。
- 测试尚未运行；Maven/JDK25限制仍在。测试模拟Mapper更新失败，不替代MySQL事务故障注入及Binance联调。
- 本轮仅新增测试与实施文档；总体代码实施进度维持71%，验证验收进度维持58%。

### 2026-12-04 保护创建终态恢复与派发票据释放顺序

- 审查 `confirmOnExchange()` 终态分支：仅对 CANCELED/EXPIRED/REJECTED 且成交量明确为零、订单身份核验通过（或仅存在受限 POSITION_MODE 元数据差异）的情况，先持久化本地终态，再清理目标 pending/current/previous 引用，最后调用 `recoverVerifiedProtection()` 释放 PROTECT_CREATE 票据。任一账本写入失败会抛异常，启动恢复入口返回 false，票据保持占用。
- 新增 `startupRecoveryKeepsTerminalProtectionTicketAndPendingWhenLocalWriteFailsThenClearsBoth`：真实H2/MyBatis目标账本先建立pending；第一次恢复模拟本地终态更新影响行数为0，断言current为空、pending仍指向原订单且不释放票据；第二次恢复使用独立重新读取实体，交易所再次返回同一订单CANCELED且零成交，断言pending清空、无current/previous残留、票据恢复成功，且从未重新创建保护单。
- 终态身份夹具复用已有受限 POSITION_MODE 元数据差异验证形式；非该类身份差异、未知成交量和已触发/部分成交订单仍由既有逻辑保持阻断，不扩大终态放行条件。
- 未发现需要修改生产代码的顺序缺陷。本轮仅增加服务层恢复序列测试和文档。
- 测试尚未运行；Maven/JDK25限制仍在。H2测试不替代MySQL事务故障注入及Binance测试网联调。
- 总体代码实施进度维持71%，验证验收进度维持58%。

### 2026-12-04 保护目标已清理但创建派发票据释放失败的恢复

- 审查 `recoverProtectionCreate()` 与 `confirmOnExchange()`：终态事实核验后先写入本地终态，再通过目标租约清理匹配的 pending/current/previous 引用，最后调用 `recoverVerifiedProtection()`。票据释放事务失败时异常向上传递，启动恢复返回 false；目标账本虽已清理，但账户交易对派发票据仍保持占用，不允许策略启动。
- 下一轮恢复仍可由活动派发票据中的原始 clientAlgoId/algoId 定位同一本地意图，重新查询交易所终态；`terminal()` 和 `markOrderTerminal()` 对已清理引用可幂等跳过，再次尝试释放同一派发票据，不会创建新保护单。
- 新增 `startupRecoveryRetriesDispatchTicketReleaseAfterTerminalTargetWasAlreadyCleared`：真实H2/MyBatis目标账本预置pending；第一次精确核验CANCELED零成交后目标引用清理成功，模拟派发票据恢复事务抛异常，断言目标引用已清空但启动恢复失败；第二次重新核验同一原始订单，模拟票据恢复成功，断言启动恢复成功、目标账本保持干净、交易所查询两次且从未重新创建保护单。
- 生产代码无需修改：异常失败关闭，票据释放在自己的事务中，下一轮按原始票据身份幂等重试。`recoverVerifiedProtection()`返回false时，`recoverProtectionCreate()`随后检查账户交易对活动派发槽仍存在，因此仍返回false并保持启动阻断。
- 测试尚未运行；Maven/JDK25限制仍在。Mockito模拟票据释放事务失败，尚需MySQL事务集成测试与Binance测试网恢复验证。
- 总体代码实施进度维持71%，验证验收进度维持58%。


### 2026-12-04 保护创建/撤单派发票据交叉恢复隔离

- 审查启动恢复入口：recoverDispatchBeforeStrategyStart()按当前账户-交易对唯一活动票据的operationType分派到recoverProtectionCreate()或recoverProtectionCancel()；撤单恢复还会再次校验PROTECT_CANCEL身份，创建恢复通过recoverVerifiedProtection(..., PROTECT_CREATE, ...)查找票据。
- 审查Mapper SQL：activeProtectionTicket同时匹配账户、交易对、活动dispatch key、clientOrderId和operation_type；recoverVerified及release均要求同一个账户、交易对和dispatch key。账户-交易对guard一次只允许一个活动dispatch key，因此创建和撤单不能同时取得该槽。
- 新增LiveOrderDispatcherTest.protectionRecoveryCannotReleaseTheOtherOperationTypeTicket，使用真实H2/MyBatis Mapper和两个独立Dispatcher实例验证：创建票据不能通过撤单操作类型恢复；撤单票据不能通过创建操作类型恢复；错误类型恢复后原UNKNOWN票据及guard继续保留；只有精确操作类型恢复才将票据标记RECOVERED并释放对应guard。
- 本轮未修改生产代码或Mapper SQL；没有发现创建/撤单交叉释放缺陷。测试源码已补齐数据库层的操作类型隔离证据，但尚未执行JUnit；仍需在JDK25环境运行测试并完成MySQL集成验证。
- 总体代码实施进度：72%；验证验收进度：58%。


### 2026-12-04 并发恢复过期票据不得释放新派发槽

- 审查三个入口：策略启动前的recoverDispatchBeforeStrategyStart、私有流/派发事件调用的recoverUnresolvedProtectionDispatches，以及人工recheckProtectionDispatch。各入口先读取活动票据快照，再进入相同的精确身份恢复路径；恢复过程可能与其他恢复线程重叠。
- 恢复释放的关键保护由Mapper条件更新提供：recoverVerified必须匹配原credentialId、symbol、dispatchKey、clientOrderId、exchangeOrderId及活动guard；release再次要求guard.active_dispatch_key仍等于原dispatchKey。因此旧恢复快照即使在槽位已被新操作接管后才返回，也不能释放新票据。
- 新增LiveOrderDispatcherTest.staleRecoveryCannotReleaseANewerAccountSymbolDispatchTicket：先恢复并释放旧PROTECT_CREATE票据，再为同一账户交易对取得新的PROTECT_CANCEL票据；随后模拟旧恢复线程迟到，再次使用旧dispatchKey提交恢复。断言迟到恢复返回false，新票据仍为UNKNOWN且继续持有guard，旧票据保持RECOVERED。
- 该测试使用真实H2/MyBatis Mapper及两个Dispatcher实例；它验证过期恢复结果不能破坏新票据，但不模拟真实多线程调度时序。当前没有证据表明需要增加应用层锁；数据库CAS已承担最终并发保护，避免引入不必要的串行化。
- 本轮未修改生产代码或Mapper SQL。测试尚未运行；仍需JDK25/Maven执行、MySQL并发事务验证及连接恢复端到端测试。
- 总体代码实施进度：72%；验证验收进度：58%。


### 2026-12-04 账户级保护派发批量恢复完整性

- 审查发现账户级活动保护派发查询原先固定 LIMIT 100，没有分页或截断告警；账户存在超过100个活动保护派发交易对时，后续交易对会被静默遗漏。
- 查询按账户交易对活动guard关联当前dispatch ticket，每个账户交易对最多一条活动记录。移除固定100条限制，并以 updated_at、symbol 稳定排序，直接返回该账户全部活动保护派发票据；不改变单交易对唯一活动槽、票据状态过滤和精确恢复CAS。
- 账户批量恢复原先单条处理异常会中断循环。现在对单个交易对的普通运行时异常记录账户、交易对、派发键和操作类型后继续下一条，失败票据及其guard保持不变；Binance明确的REST冷却/限流异常仍向上抛出，避免全局限流期间继续发起后续核验请求。
- 新增H2/MyBatis测试覆盖105个活动交易对均能被查询，以及第一个交易对本地查询异常后仍会处理第二个交易对。
- 无数据库结构变更。测试源码已补齐，尚未运行；Maven/JDK25限制仍在。
- 总体代码实施进度：73%；验证验收进度：58%。


### 2026-12-04 独立保护撤单批量恢复完整性

- 复查发现独立的 activeProtectionCancels 查询仍有固定 LIMIT 100，且 recoverUnresolvedProtectionCancels 未对单交易对异常隔离；上一轮修复的合并恢复入口不能覆盖此独立调用入口。
- 移除独立撤单查询的100条上限，并按 updated_at、symbol 稳定排序；保留账户、交易对、PROTECT_CANCEL及活动状态过滤。
- 批量撤单恢复现在隔离单个交易对的普通运行时异常，保留失败票据和派发门禁后继续下一条。REST冷却/限流异常继续向上传播，防止全局限流时继续发起请求。
- 新增H2/MyBatis测试覆盖105条活动撤单票据，以及服务测试覆盖单条本地记录查询异常后仍继续处理下一交易对。
- 未修改数据库结构；测试源码未运行，Maven/JDK25环境限制仍存在。CI状态需查询提交状态确认。
- 总体代码实施进度：74%；验证验收进度：58%。

### 2026-12-04 unresolvedDispatches 运维查询边界审查

- 沿 Mapper 接口、XML 和 Controller 调用链检查 `unresolvedDispatches()`：当前唯一调用点是 `LiveDispatchInspectionController.unresolved()`，对应超级管理员只读接口 `GET /quant/infrastructure/dispatch/unresolved`。该方法不参与策略启动、保护单自动恢复、派发门禁判断或人工 recheck 的执行路径；人工 recheck 使用请求提交的精确票据身份调用 `ProtectionOrderService.recheckProtectionDispatch()`。
- 因此，该查询的 `LIMIT 100` 不会导致第101条及之后的活动票据被自动恢复流程遗漏，也不应通过删除限制来改变自动恢复行为。它是运维诊断列表的结果上限。
- 发现一个独立的运维可见性限制：接口目前直接返回列表，没有分页参数、总数或“结果可能截断”标记；当未决票据超过100条时，管理员页面无法从该响应判断是否还有未展示记录。当前 SQL 仅按 `updated_at ASC` 排序，同一时间戳下也没有稳定的第二排序键。
- 本轮只完成调用链审查，不修改生产代码或SQL，避免在未检查前端消费契约的情况下改变响应结构。后续应先核对 UI 调用和展示方式，再决定采用兼容的分页接口还是增加显式截断信息；不得将此诊断查询改造成自动恢复入口。
- 无新增测试；Maven/JDK25限制仍在，CI状态需以实际提交检查为准。代码实施进度维持74%，验证验收进度维持58%。

### 2026-12-04 前端未决派发接口消费端核查

- 检查 UI 仓库 `dongsilong/AiQuant-ui` 的策略隔离分支 `refactor/strategy-isolation-20261129`。已读取量化终端页面 `src/views/quant/terminal/index.vue`（blob `1c953d2899f53c3f55177d74724009211da6eceb`）；该页面没有调用 `/quant/infrastructure/dispatch/unresolved`，也没有未决派发列表或分页消费逻辑。
- 针对 `/quant/infrastructure/dispatch/unresolved`、`LiveDispatchInspection`、`quant:dispatch:view`、`dispatch` 等关键词检索 UI 仓库，未获得可确认的前端调用点。当前 GitHub 搜索索引不能保证覆盖指定非默认分支，因此结论限定为：终端页面没有消费该接口；尚不能据此断言整个 UI 仓库绝无其他调用点。
- 读取 UI 路由入口 `src/router/index.ts`：业务路由依赖权限动态生成，静态路由中没有该运维页面。没有找到可以安全修改的现有未决派发页面/API文件，故本轮不创建新页面、不改接口响应结构，也不引入未经验证的前端路由。
- 后续若要改善超过100条时的运维可见性，应先确认后端动态菜单配置是否已注册该权限页面，以及是否存在未被代码搜索索引覆盖的管理端调用。当前保留后端只读查询的 `LIMIT 100`，不影响自动恢复路径。
- 本轮只做只读审查，无生产代码、SQL或前端代码修改；没有新增测试。代码实施进度维持74%，验证验收进度维持58%。

### 2026-12-04 未决派发运维接口权限/菜单注册核查

- 读取 `LiveDispatchInspectionController`（blob `a3ca11b1b4405d0af18c39fdb8748f2b618ca3c5`）：控制器路由为 `/quant/infrastructure/dispatch`；GET `/unresolved` 同时要求超级管理员角色和 `quant:dispatch:view` 权限；POST `/recheck` 同时要求超级管理员角色和 `quant:dispatch:recover` 权限。接口返回安全摘要，ID使用字符串，未暴露凭证密钥。
- 项目采用动态权限路由；UI静态路由未注册该页面。权限注解只能证明接口有权限门禁，不能证明数据库菜单表中已存在对应菜单/按钮权限记录。
- 对后端仓库检索 `quant:dispatch:view`、`quant:dispatch:recover`、接口路径和日志标题未获得可核实的SQL初始化脚本/菜单注册记录。GitHub代码搜索索引对该分支此前也未返回已知Java文件，因此不能把“搜索无结果”当成菜单不存在的证据。
- 当前结论：后端API和权限注解存在；UI策略隔离分支没有确认到对应页面；数据库菜单/权限注册状态无法仅凭仓库代码检索确认。不得臆造菜单SQL，也不在本轮添加权限数据或新页面。
- 因为未确认菜单和页面入口，分页/截断提示仍没有明确消费端契约。本轮保留 `unresolvedDispatches()` 的只读100条限制，不改响应结构；自动恢复仍使用独立的活动保护派发查询。
- 本轮只做只读核查与文档记录，无生产代码/SQL/UI修改，无新增测试。代码实施进度维持74%，验证验收进度维持58%。

### 2026-12-04 CONFIG_SETTINGS 未决恢复路径审查

- 检查 `LiveOrderDispatcher`、`LiveOrderDispatchMapper`、`LiveOrderDispatchMapper.xml`、`ProtectionOrderService`、`TradingPreparationService` 及相关测试。
- CONFIG_SETTINGS 没有独立的账户级批量扫描入口，也没有复用保护单批量查询。当前恢复入口是按账户+交易对读取唯一活动guard（`activeDispatch`），由策略启动前门禁调用；人工 `/recheck` 也先比对当前活动票据身份再进入同一恢复逻辑。因此不存在 CONFIG_SETTINGS 的100条截断或批次内单项异常中断问题，不能为了“对称”而新增批量SQL。
- 精确身份约束已存在：票据客户端标识必须符合 `SETTINGS:<ISOLATED|CROSSED>:<leverage>`；先匹配持久化设置意图；交易所回读必须匹配symbol；最终 `recoverConfiguration` 更新同时匹配credential、symbol、dispatch key、clientOrderId、operation_type、允许状态、当前guard key及目标配置意图；释放guard也按原dispatch key CAS。
- 异常策略：普通运行时异常在配置恢复方法内记录并保持阻断；REST延迟/限流异常继续抛出，遵守Retry-After，不将其误判为配置失败或释放guard。
- 已有 `LiveOrderDispatcherTest` 覆盖目标配置不匹配拒绝恢复、DISPATCHING/UNKNOWN/CONFIG_APPLIED状态恢复、配置意图迁移及UNKNOWN不超时释放；本轮未重复增加同类测试。
- 发现一个需要单独验证的并发边界：`recoverConfigurationSettings(active)` 基于读取到的活动票据快照执行交易所查询/必要的配置写入，直到最后才通过数据库CAS确认原dispatch key仍占用guard。若另一个恢复入口先完成恢复并释放旧票据，随后新配置票据取得guard，旧恢复线程仍可能继续执行已经开始的配置写请求；最终CAS会阻止旧线程释放新guard，但不能撤销已经发往Binance的配置修改。这与“旧恢复线程不能释放新票据”是不同问题。当前测试只验证数据库终态CAS，没有覆盖交易所写入前的并发失效窗口。
- 本轮不直接添加应用锁或修改数据库状态：应用内锁无法覆盖多节点；仅增加写入前再次查询guard也无法消除查询与HTTP发送之间的竞态；新增恢复租约/状态则涉及崩溃恢复语义，需先设计可证明的所有权协议。下一步应先为该竞态补充可控并发测试，再决定最小安全修复。
- 本轮只做代码与测试审查及文档记录，无生产代码修改、无新增测试；代码实施进度维持74%，验证验收进度维持58%。


### 2026-12-04 CONFIG_SETTINGS 过期恢复不得继续写入交易所配置

- 为上一轮识别的竞态增加可控交错测试 `ProtectionOrderServiceTest.staleConfigurationRecoveryMustNotApplySettingsAfterNewDispatchOwnsAccountSymbolGuard`：第一次读取活动票据得到旧 CONFIG_SETTINGS/UNKNOWN；模拟另一恢复入口已完成旧票据恢复并由新配置票据取得同一账户-交易对 guard；旧恢复线程在准备写入交易所前再次读取活动票据时，得到新 dispatchKey。
- 测试断言旧恢复必须返回失败，不得调用 `setMarginType`、`setLeverage`，也不得尝试恢复旧票据；新票据不受旧恢复线程影响。测试使用确定的 Mockito 返回序列模拟并发交错，不声称它替代真实多线程/多节点集成测试。
- 修复 `recoverConfigurationSettings()`：在每个交易所配置写操作之前重新读取当前活动派发票据，并核对原账户、交易对、`dispatchKey`、`clientOrderId` 与 `CONFIG_SETTINGS` 操作类型；发现所有权已转移立即停止，不再继续发送配置写请求。保证金模式写入后若还需调整杠杆，则在杠杆写入前再次核验。
- 该复核能阻止“旧票据已被新票据接管、旧线程尚未发起写请求”的已观测交错，但它仍是检查与HTTP发送之间的短暂窗口，不能构成跨节点原子锁，也不能撤销已经在途的Binance请求。若要求严格排除该窗口，需要后续设计可崩溃恢复的数据库恢复租约/所有权协议；本轮不擅自引入新表或状态字段。
- 本轮修改：`ProtectionOrderService.java`、`ProtectionOrderServiceTest.java` 和本实施文档；未修改Mapper SQL、数据库结构、策略规则或其他策略执行路径。
- 测试源码已提交并需远程回读确认；当前环境缺 Maven，且 JDK 版本与项目要求的 JDK 25 不一致，未运行 JUnit/构建。CI状态需以实际检查结果为准。H2/MySQL、多节点并发与Binance TESTNET验证仍未完成。
- 总体代码实施进度维持74%；验证验收进度维持58%。新增测试源码和生产代码修复不计为测试执行或集成验收完成。


### 2026-12-04 正常 LIVE 配置派发防止恢复线程接管后的过期写入

- 扩展检查正常配置路径 `TradingPreparationService`：LIVE 准备流程通过 `beginConfigurationChange()` 取得账户-交易对持久化派发槽后，依次查询配置、可能修改保证金模式、可能修改杠杆、再次读回验证，最后迁移配置意图并确认/释放票据。此前该流程只检查本地 State/revision 与持仓事实，没有在交易所写入前确认数据库中的原派发票据仍由本流程持有。
- 竞态成立条件：另一节点的策略启动恢复入口可读取同一 `DISPATCHING` 配置票据；若其先通过交易所事实完成恢复并释放旧票据，正常准备线程可能仍继续执行下一项设置写入。特别是保证金模式已写入后、杠杆写入前，旧票据可能已经被恢复线程释放，新配置票据可能已取得同一 guard。
- 在 `LiveOrderDispatcher` 增加 `isCurrentConfigurationTicket(ConfigurationReservation)`，按数据库当前活动票据核对账户、交易对、dispatchKey、CONFIG_SETTINGS 操作类型及完整目标 clientOrderId。`TradingPreparationService` 在 LIVE 保证金模式和杠杆每次写入前均调用该检查；若票据不再属于当前准备流程，停止后续交易所写入，并按现有 UNKNOWN 失败关闭路径处理，不释放或覆盖新票据。
- 新增 `TradingPreparationServiceTest.liveConfigurationStopsBeforeLeverageWhenRecoveryHasReleasedItsTicket`：模拟保证金模式写入成功后，旧票据失去所有权；断言不再写杠杆、不标记配置成功，并将本次旧票据留在UNKNOWN处理路径。
- 新增 `LiveOrderDispatcherTest.staleConfigurationReservationCannotAuthorizeWritesAfterNewTicketTakesGuard`：使用真实H2/MyBatis及两个Dispatcher实例，恢复并释放旧配置票据，再让新配置票据取得guard；断言旧reservation校验失败、新reservation校验成功，且guard仍指向新dispatchKey。
- 对照确认配置意图迁移SQL `migrateSettingsIntent` 已同时要求当前guard的active_dispatch_key和原CONFIG_SETTINGS票据身份；`configurationApplied`的确认与释放也按原ticket key执行。因此本轮重点补齐的是外部写请求之前的所有权检查，不改变原有账本迁移和释放CAS。
- 当前检查仍是数据库读取与Binance HTTP请求之间的前置核验，不能形成跨节点原子临界区；如果恢复线程恰好在核验通过后、请求发出前接管票据，仍存在极短竞态。彻底消除此窗口需要数据库恢复租约/所有权协议或能覆盖外部请求发送过程的协调设计，本轮不引入新表或字段。
- 修改文件：`LiveOrderDispatcher.java`、`TradingPreparationService.java`、`TradingPreparationServiceTest.java`、`LiveOrderDispatcherTest.java` 和本实施文档。未修改 TESTNET/PAPER 路径、策略规则、Mapper SQL或数据库结构。
- 测试源码已提交并远程回读；Maven/JDK25限制仍在，JUnit和构建未运行，CI状态需以实际检查为准。真实多节点并发及Binance TESTNET验证仍未完成。
- 总体代码实施进度维持74%；验证验收进度维持58%。新增测试源码不计为测试执行或集成验收完成。


### 2026-12-04 CONFIG_SETTINGS 跨节点恢复租约方案评估：不引入无法提供外部 fencing 的伪安全租约

- 审查现有 `quant_strategy_runtime_lease`：已有 `owner_token`、单调 `lease_epoch`、数据库时钟 `lease_until`，策略订单派发通过 `claimWithLease` 在数据库原子校验租约代次。但该租约以策略运行实例为主体；`beginConfigurationChange()` 不携带 instanceId/ownerToken/epoch，配置准备也不应假设只属于某一个策略实例，因此不能直接复用 TRADE/COMPUTE 租约作为账户配置恢复所有权。
- 审查 `quant_trade_history_collection_lease`：已有独立 owner token、epoch、数据库时钟续租和释放CAS，但它只协调成交历史采集任务，不能为 Binance 配置写请求提供隔离；复制一张相似租约表也只能阻止两个恢复者同时执行，不能阻止原始配置发送线程继续执行。
- 关键结论：Binance 的保证金模式/杠杆设置API不接收 AiQuant 自己生成的 fencing token。数据库租约只能在发送前检查持有权，无法让 Binance 拒绝已经失去租约的旧节点请求。即使使用 ownerToken+epoch+TTL+续租，仍存在“旧节点检查通过后暂停，租约过期并由新节点恢复，旧节点恢复运行后继续发出HTTP请求”的窗口。单独新增 recovery lease、JVM锁或写入前再查一次数据库都不能严格消除此问题。
- 还存在请求超时不等于交易所请求终止的问题：旧配置请求可能已到达 Binance，但客户端超时/进程退出；恢复节点查询时仍看到旧配置并完成新目标配置，随后旧请求迟到生效，覆盖新目标。因而只在本地记录 UNKNOWN 或恢复租约到期也不能证明远端请求已经静止。
- 不采用“只给恢复线程加租约”的方案，也不复用策略运行租约伪装成配置发送者租约；这会增加字段/迁移/续租线程，却无法提供承诺的跨节点安全性。当前派发guard仍保持 fail-closed，不按TTL自动释放。
- 严格安全的边界：只有在能够证明旧发送进程/请求不再可能继续影响交易所后，才允许将旧配置票据交给新发送者。可行的运营级降级是：对进程崩溃遗留且无法证明请求终止的 CONFIG_SETTINGS 票据保持阻断，先确认原节点已停止并等待其在途请求最大时限，再由人工精确复核/恢复；不能自动仅凭租约过期接管。若未来需要自动高可用接管，必须有交易所侧 fencing/idempotency/version 条件，或由可强制终止旧执行者的单写者代理提供可证明的执行者隔离；普通数据库租约本身不够。
- 本轮为架构审查与决策记录，无生产代码、Mapper SQL、数据库结构或测试源码修改。避免引入没有安全收益的新表/字段。下一步应审查现有 CONFIG_SETTINGS 对 `DISPATCHING`、`UNKNOWN`、`CONFIG_APPLIED` 的自动恢复准入条件，重点判断哪些状态能证明原请求已经结束；对无法证明的状态应保持阻断，而不是以租约过期推断安全。
- 总体代码实施进度维持74%；验证验收进度维持58%。本轮不增加进度：仅完成设计边界审查，尚无构建、自动化测试或交易所验证。


### 2026-12-04 CONFIG_SETTINGS 恢复仅允许已完成请求的只读核验

- 发现现有 DISPATCHING、UNKNOWN 自动恢复路径存在关键安全缺陷：当 Binance 当前配置与持久化目标不一致时，恢复节点会再次调用 setMarginType/setLeverage，随后读回并释放 guard。原始 HTTP 请求可能仍在途，旧请求可在 guard 释放后迟到生效，覆盖后续不同配置。
- 核实 CONFIG_APPLIED 的写入时序：正常 LIVE 配置流程只有在原始设置请求均已返回、Binance 配置读回与目标一致、配置意图迁移完成后，才调用 configurationApplied() 将票据写为 CONFIG_APPLIED；随后才释放 guard。因此它是当前唯一能证明原始设置请求已经完成并读回成功的持久状态。
- 收紧 ProtectionOrderService：策略启动自动恢复和人工 recheck 对 CONFIG_SETTINGS 只接受 CONFIG_APPLIED；DISPATCHING、UNKNOWN 一律保持 guard 与启动阻断，不再尝试读回后重放配置请求。对 CONFIG_APPLIED 只执行两次只读交易所配置核验，必须与原目标一致且票据身份仍匹配，才恢复并释放；若实际配置不一致，不自动改写，保持阻断。
- 收紧 LiveOrderDispatchMapper.xml 的 recoverConfiguration SQL：状态条件从 DISPATCHING/UNKNOWN/CONFIG_APPLIED 改为仅 CONFIG_APPLIED，形成服务层与数据库层双重门禁。
- 更新 ProtectionOrderServiceTest：保留 CONFIG_APPLIED 精确读回恢复和查询调度延迟重试测试；将 UNKNOWN 自动收敛/重放测试改为验证 UNKNOWN 即使交易所配置不同也不查询、不写入、不释放；新增 DISPATCHING 保持阻断测试；UNKNOWN 人工 recheck 无交易所请求测试。
- 重要限制：DISPATCHING/UNKNOWN 可能因此长期占用账户-交易对 guard，直到有可证明原请求终止的人工处置机制；这是当前没有交易所 fencing 能力时的安全取舍，不能以 TTL 或单次读回自动解锁。本轮未新增数据库表/字段，也未改变保护订单恢复语义。
- 生产代码、Mapper、测试源码及本文档已修改；JUnit/Maven 尚未运行，CI 状态以提交后的实际查询为准。总体代码实施进度按本轮修复后更新，验证验收仍不得因新增测试源码而提升。


### 2026-12-04 CONFIG_SETTINGS 恢复数据库入口同步收紧

- 进一步检查发现，除 recoverConfiguration SQL 外，配置意图迁移 SQL recoverSettingsIntent 也曾允许 DISPATCHING/UNKNOWN/CONFIG_APPLIED。虽然服务层已限制入口，但 LiveOrderDispatcher.recoveredConfigurationFromExchange 是可被其他调用方使用的公共方法，数据库条件必须独立防护。
- 将 recoverSettingsIntent 的票据状态条件也收紧为 CONFIG_APPLIED，避免任何直接调用绕过服务层状态门禁，在 UNKNOWN/DISPATCHING 时迁移持久化配置意图。
- 更新 LiveOrderDispatcherTest：模拟旧配置票据只有在明确持久化为 CONFIG_APPLIED 后才可恢复；UNKNOWN 与 DISPATCHING 调用恢复方法均返回 false，票据和账户交易对 guard 保持不变；保留 CONFIG_APPLIED 迁移恢复成功用例。旧的 UNKNOWN 恢复竞态测试改为先将票据置为 CONFIG_APPLIED，以符合新的完成证据前提。
- 至此，ProtectionOrderService 启动/人工入口、recoverSettingsIntent SQL、recoverConfiguration SQL 三层均只允许 CONFIG_APPLIED。保护订单派发恢复不受本轮 SQL 条件影响。

- 另补充 CONFIG_APPLIED 但交易所读回已漂移的测试：恢复只能报告不一致并保持阻断，不得自动重新写入保证金模式或杠杆。人工 recheck 对 UNKNOWN 的现有异常契约保持为拒绝请求，测试断言异常发生在任何交易所调用之前。


### 2026-12-04 总体进度口径同步

- 将文档首页实施进度从历史遗留的61%同步为当前分支已报告的74%；验证进度仍为58%。本次只同步进度口径，不将本轮新增测试源码计入验证完成。
- 当前仍未完成：策略增删完整生命周期独立性验收、Kline/Dual 全量回归、JDK 25 + Maven 构建测试、MySQL及Binance TESTNET验证。


### 2026-12-04 CONFIG_SETTINGS 三种持久状态与人工 recheck 入口复核

- 逐段核对 `TradingPreparationService`、`LiveOrderDispatcher`、`ProtectionOrderService` 与 `LiveOrderDispatchMapper.xml`，确认配置票据状态转换顺序及人工核查是否绕过自动恢复门禁。
- `DISPATCHING`：票据已持久化，但原配置写请求可能尚未发送、正在执行，或在部分配置步骤后中断；不能证明请求已经结束。策略启动入口返回阻断，人工 recheck 在任何 Binance 请求前抛出异常；不得读回后重放或释放。
- `UNKNOWN`：原始配置请求结果不确定，超时/连接异常不能证明 Binance 未执行或请求已停止。策略启动入口阻断；人工 recheck 在任何 Binance 请求前拒绝；Mapper 的 `recoverSettingsIntent` 与 `recoverConfiguration` 均不允许该状态迁移/恢复。
- `CONFIG_APPLIED`：正常 LIVE 路径先完成所需保证金/杠杆HTTP写请求，随后查询并确认交易所实际配置与目标一致，再迁移配置意图，最后调用 `configurationApplied()` 持久化状态并按原dispatchKey释放guard。若进程在状态持久化后、释放前崩溃，恢复只执行两次只读交易所核验；要求实际配置、原始票据身份、活动guard和持久化意图均匹配，最终由SQL CAS恢复并释放。若交易所配置已漂移，不自动写回，继续阻断。
- 人工 `recheckProtectionDispatch()` 先按账户、交易对取得当前活动票据，再精确比较页面提交的 `dispatchKey` 与 `clientOrderId`；CONFIG_SETTINGS 仅放行 CONFIG_APPLIED，并调用与自动恢复相同的只读核验方法。旧页面请求不能误处理后来取得guard的新票据。限流/请求暂缓重试仍不改变票据身份，失败时保持阻断。
- 结论：三种状态的自动/人工恢复准入已经形成一致门禁；本轮没有发现 CONFIG_SETTINGS 状态绕过或自动重放缺口。此前“正常配置路径检查与HTTP发送间”的理论窗口仍然存在，但在本状态机内，恢复入口不会接管 DISPATCHING/UNKNOWN，因此不能由配置恢复线程通过租约过期制造新发送者；若原进程仍运行且仍持有guard，其他配置恢复者无法释放该票据。真正跨节点安全边界仍依赖不自动接管不确定状态。
- 本轮为代码路径审查与实施文档补记，无生产代码、Mapper SQL、数据库结构或测试源码修改。没有运行构建或JUnit；CI状态以文档提交实际查询为准。
- 总体代码实施进度维持74%；验证验收进度维持58%。本轮不提升进度。


### 2026-12-04 PROTECT_CREATE UNKNOWN 不再凭空闲快照自动释放派发门禁

- 审查 `recoverProtectionCreate()` 与 `supersedeInactiveProtectionCreate()`：对 UNKNOWN 创建票据，原逻辑在精确历史查询未找到/结果暂不确定时，若本地持仓周期已关闭、同周期无其他活动保护单，且交易所持仓/普通委托/保护委托查询均为空，就将本地保护记录改为 SUPERSEDED，再按原 dispatchKey 终结票据并释放账户-交易对guard。
- 该证明不充分：交易所空闲快照只描述各查询时刻的可见状态，不能证明先前超时的创建HTTP请求已经终止。旧请求可能在最后一次空快照之后才到达交易所；若此时释放guard，新保护创建操作可能与迟到的旧创建同时存在，造成重复保护单或保护目标错配。
- 修复 `ProtectionOrderService.supersedeInactiveProtectionCreate()`：UNKNOWN 创建票据不再通过持仓周期关闭和交易所空闲快照自动标记 SUPERSEDED，也不再释放派发门禁；明确记录“无法证明原始请求已终止”并保持阻断。精确查询确认已存在的保护单仍按原路径核实；触发单仍须核验真实子订单；撤单恢复逻辑不在本次改动范围。
- 更新三个原本允许空闲快照后SUPERSEDED的测试，改为验证即使本地周期已关闭、交易所持仓/普通委托/保护委托均为空，UNKNOWN票据仍保持UNKNOWN，且不会调用派发器的 `supersedeProtectionCreate()` 或释放门禁。覆盖历史查询缺失与触发单缺少子订单两种入口。
- 未修改 `LiveOrderDispatcher`、Mapper SQL、数据库结构、普通保护单创建/撤单派发行为或策略规则。保留派发器底层精确CAS终结方法，但本服务不再用无法证明请求终止的空闲快照调用它。
- 修改文件：`ProtectionOrderService.java`、`ProtectionOrderServiceTest.java` 与本实施文档。生产代码提交 `d1d88e4c28a1a422f7e10d7a285d229691475f5a`，测试提交 `f2464663ef7fe101d923d3d59c287f145d459ea5`；最终文件blob SHA分别为 `87abdd3181204d2eb11cd10bdaee090a51f4223c`、`efcffcfc6b3478fd3e7f307daeec3508181656f8`。
- 已远程回读生产代码和测试源码，确认UNKNOWN自动SUPERSEDED路径已关闭，三项原正向测试已改为保持阻断断言。JUnit/Maven未运行，当前环境仍缺Maven且JDK版本与项目要求的JDK25不匹配；CI状态需以本轮文档提交查询结果为准。
- 本轮修复属于派发安全缺陷，代码实施进度暂维持74%（仍有其他策略隔离工作未完成）；验证验收维持58%，新增测试源码不代表测试执行通过。UNKNOWN票据可能持续占用guard，需后续设计有明确原请求终止证据的人工处置流程，不能以空闲快照或TTL替代。


### 2026-12-04 PROTECT_CANCEL 未决撤单恢复链路审查

- 逐段审查 `recoverProtectionCancel()`、`persistVerifiedCancelledProtection()`、`persistVerifiedTriggeredProtection()`、`isExactUnfilledWorkingProtection()` 及人工 recheck/启动恢复入口，并核对现有撤单竞态测试。
- `DISPATCHING/UNKNOWN` 不会仅因本地状态或普通委托列表为空而释放。恢复必须读取与原始 `clientAlgoId`、symbol、创建时间/Algo ID 对应的精确 Algo 事实；本地缺少对应账本记录、查询异常、身份不匹配或返回空值均保持 guard。
- 若精确快照显示原 Algo 仍为 NEW/WORKING/ACCEPTED 且 executedQuantity 明确为0，恢复逻辑才会使用原始 `exchangeOrderId/clientOrderId` 重试同一撤单，不创建新票据、不更换客户端标识。撤单调用即使异常也不会直接释放，而是继续查询原 Algo 终态。
- 撤单后重新读取同一 Algo：CANCELED/EXPIRED/REJECTED 必须满足允许终态、成交量明确为0、无 actualOrderId、完整身份字段一致（终态历史中允许的仓位模式元数据差异除外），随后先更新本地账本，再按原 dispatchKey CAS恢复并释放 guard。若 Algo 为 FINISHED 或有 actualOrderId，则转入触发子订单核验；必须核实子订单身份、方向、数量、成交状态及保护成交账本，核验失败保持阻断。
- 撤单与触发成交并发时，代码以撤单后的新快照分流，不沿用撤单前的活动状态；已有测试覆盖触发成交、部分成交、子订单缺失、错误触发价、子订单非终态、取消超时和已终结保护单不重复撤单等情况。
- 结论：本轮没有发现 PROTECT_CANCEL 通过空列表、超时回执或普通撤单响应直接释放 guard 的路径；同一Algo重复撤单仅在交易所明确回报该原Algo仍活动且未成交时进行，后续仍要求精确终态核验。现有CAS释放仍绑定原dispatchKey，迟到恢复不能释放新票据。没有必要为该链路增加新字段或额外锁。
- 本轮为只读代码与测试覆盖审查，未修改生产代码、SQL、数据库结构或测试源码；未运行JUnit/Maven。现有测试源码包含对应竞态用例，但不能据此声称执行通过。
- 本轮不调整总体进度：代码实施74%，验证验收58%。下一步应继续审查保护单正常撤单路径（`cancelOne`/替换旧保护单）在交易所终态确认、本地账本持久化、目标引用更新和新保护单创建之间的时序，重点排查先创建后撤旧策略是否存在并发成交导致的保护空窗或重复保护。


### 2026-12-04 正常保护单替换顺序与成交竞态审查

- 审查 `ensureMarginHardStopTarget()`、`syncStrategyProtectionTarget()`、`placeProtection()`、`cancelOne()/cancelProtected()`、`cancelSuperseded()` 和保护目标租约更新顺序，并核对替换相关测试。
- LIVE 硬止损替换采用“先创建并精确确认新保护，再撤销旧保护”的顺序；新单创建或确认失败时不会先撤旧单。新单确认后、撤旧前会重新读取交易所持仓数量；撤旧完成后再次读取持仓数量，若数量变化则抛错并等待下一轮对账，不把旧数量的新保护当作已覆盖当前仓位。
- 若旧硬止损在撤销过程中触发/部分成交，撤单路径根据撤单后的Algo快照转入子订单核验；只有子订单终态及成交量核实后才落账/释放撤单票据。触发分支返回false，调用方停止继续推进；因此不会拿撤单前持仓快照继续完成替换流程。
- 新保护已确认但旧保护撤销失败时，调用方失败关闭并保留新保护及旧撤单的未知门禁；这可能暂时存在两张同方向保护单，但优先避免保护空窗。若旧单已部分成交，随后必须重新核对交易所持仓，不能直接认为新单数量正确。
- FIRST_TP/STEP_TP替换采取先撤旧、后建新，目的是避免两张减仓单同时有效；旧单撤销不确定或有成交时停止新单创建，等待成交/持仓对账。该路径不是整仓硬止损替换，不应与硬止损的“先新后旧”顺序混为一谈。
- 本轮确认现有测试覆盖：硬止损新单确认后旧单撤销、旧单撤销期间部分成交、替换后持仓再次变化、旧单本地持久化失败后恢复、未知旧Algo部分成交保持门禁、止盈替换期间旧单成交核验，以及保护目标引用清理失败时阻止继续推进。
- 审查发现并记录一项需要在后续专门处理的收敛边界：若硬止损新单已确认，旧单随后发生部分成交并成功撤销，第二次持仓核对发现新单数量已不匹配，当前实现会抛错并保留已确认的新Algo，不会在同一调用中自动再次替换。该行为避免使用过期仓位盲目改单，但会让保护数量暂时大于实际剩余仓位；必须依赖后续持仓对账周期收敛。不能仅凭当前单测断言下一周期必然及时完成修复，下一步应沿运行时异常处理/保护重试调度路径确认该错误是否会被持续重试且不会被标记为保护完成。
- 未发现旧保护单被提前撤销而新保护尚未确认的硬止损替换路径；本轮未修改生产代码、SQL、数据库结构或测试源码。JUnit/Maven未运行，CI查询状态为空，不能声称测试通过。
- 本轮不调整总体进度：代码实施74%，验证验收58%。下一步追踪硬止损数量不匹配异常从 `ensureMarginHardStopTarget()` 返回到策略运行时的异常捕获、下一轮重试与健康状态上报，确认是否存在吞异常、停止重试或误报保护完成。


### 2026-12-04 硬止损数量不匹配后的运行时重试与降级退出审查

- 沿 `ensureMarginHardStopTarget()` 的数量二次核验异常追踪到 `StrategyRuntimeService.requestProtectionSync()`、`reconcilePosition()`、`scheduleReconciliationRetry()`、`scheduleHardStopFailureExit()`。
- 数量二次核验不一致会作为硬止损同步失败返回运行时：本轮不设置 `hardStopConfirmed`，设置 `recoveryRequired=true` 并标记 `protectionDegraded=true`，保留已有保护，不会清除错误或把本轮记为同步成功；硬止损失败时跳过非紧急动态保护同步。
- 保护同步失败的工作线程结束时会触发账户事实对账。对账成功后，只要持仓仍在且无待执行动作，就再次调用 `ensureHardStop()`；若存在当前价格，还会重新生成动态保护目标。降级状态下动态目标去重窗口缩短到2秒（正常15秒），使失败目标能更快重试。
- 对账收尾若恢复/保护状态仍未解除，会安排实际延迟重试；普通恢复间隔为5秒。对账遇到保护执行中/成交未收敛也会退避重核。恢复成功后，必须由动态同步整轮成功才能清除本功能设置的降级状态；单独确认硬止损不会擅自清除其他策略保护目标的失败状态。
- 另外，非UNKNOWN/非触发待核验的硬止损确认失败会启动5秒未保护安全窗口；窗口到期仍未确认，且保护同步没有正在运行时，会启动紧急退出评估，而不是无限等待。若保护仍在同步或处于明确待核验状态，则重新安排核验。该机制是防止硬止损长期缺失的fail-safe，不应误解为普通同步失败后立即平仓。
- 结论：针对本轮“新保护数量0.8、旧单撤销期间仓位变为0.6”的边界，运行时存在自动对账和保护重试，并有5秒未保护紧急退出兜底；没有发现异常被静默吞掉、错误报告硬止损确认成功或无限期保留错误数量保护的路径。仍需注意：定时重试依赖Runtime存活及恢复执行器可用；执行器拒绝提交时保留阻断，不保证该节点内继续自动推进，需依赖运行时后续事件/监督恢复。
- 本轮为只读调用链审查，未修改生产代码、测试或数据库结构。未找到可准确对应此分支的运行时专项测试文件，因此不新增猜测性测试；JUnit/Maven未运行，CI状态为空。
- 本轮不调整总体进度：代码实施74%，验证验收58%。下一步转查保护同步任务的异常外层捕获与执行器拒绝提交路径，确认这些非业务异常是否也能触发可恢复重试，避免保护任务已失败但 `protectionRequested/protectionSyncing` 标志状态使后续恢复失联。


### 2026-12-04 保护同步异步任务提交失败与外层异常恢复修复

- 沿 `requestProtectionSync()` 发现两个真实缺陷：
  1. 方法先将 `protectionSyncing` CAS为true，再直接调用 `recoveryExecutor.submit()`；若执行器拒绝提交，原代码没有释放该标志，后续保护同步请求会一直被CAS挡住。
  2. 异步任务外层 `RuntimeException` catch只标记保护降级，没有设置 `protectionSyncFailed`；finally因此可能不触发账户事实对账，且本轮已清除的请求标志没有后续恢复入口。
- 最小修复：
  - 对 `submit()` 的 `RejectedExecutionException` 单独捕获，释放 `protectionSyncing`，保留 `protectionRequested` 和动态保护意图，并安排5秒延迟后重新请求保护同步；回调检查Runtime未关闭，仍由原入口执行状态/持仓/退出门禁。
  - 异步任务外层普通运行时异常现在先设置 `protectionSyncFailed=true`，保留原有降级处理；finally随后触发账户事实对账，沿既有持仓恢复与保护同步路径重试。
- 未修改保护单创建/撤单顺序、UNKNOWN语义、策略信号、数据库结构、Mapper SQL或策略隔离边界。
- 生产代码提交：`aa1b172709db254e8c8cc44f1a6d1477a373b510`；回读blob SHA：`fdcb509a93c75b08919467383884b952ce915c46`。远程回读确认提交拒绝处理和外层失败标志均存在。
- 本轮没有新增自动化测试：当前测试夹具没有直接控制该私有服务的 `recoveryExecutor` 提交拒绝场景；不为测试而扩大生产抽象。需要在具备JDK 25/Maven的环境完成模块编译和现有 `StrategyRuntimeSafetyTest` 回归。当前环境未运行JUnit/Maven，CI combined status尚未检查到有效状态。
- 代码实施进度仍为74%，验证验收仍为58%；该修复补齐一处运行时恢复缺陷，但尚未完成构建与回归，暂不调整总体百分比。


### 2026-12-04 保护任务过期持仓快照的派发前复核

- 审查 `requestProtectionSync()` 后确认：保护工作快照在锁内复制持仓与周期，但原代码取得租约后会直接调用硬止损同步；若快照捕获后、交易所操作开始前，持仓ID/周期/数量或Runtime状态对象已变化，旧快照仍可能启动一轮保护操作。
- 新增 `isCurrentProtectionWork()`，按Runtime锁内的当前状态对象身份、positionId、positionCycleKey和持仓数量校验工作快照。
- 在首次硬止损交易所操作前增加校验；快照已过期时不派发，保留 `protectionRequested` 并进入下一轮重新捕获快照。
- 在动态保护同步前再次校验，防止硬止损调用期间持仓/周期发生变化后，继续用旧快照派发动态止盈止损。
- 保留原有交易所操作后的二次校验和迟到保护清理/对账流程。该复核不能对Binance HTTP请求提供fencing：如果持仓恰好在最后一次复核之后、请求实际发出之前变化，仍存在不可完全消除的极短竞态；外部API不支持本系统的周期令牌。请求在途期间发生变化仍由原有完成后校验、持仓对账和保护重试收敛，不能将本地复核描述为跨系统原子保证。
- 本轮未修改数据库结构、Mapper、保护单身份格式、开平仓业务规则或策略实现。
- 生产代码提交：`06b5ca4c03048b1275b91cefe2badc0c9010f5d1`；回读blob SHA：`31533c1e554efcb72a33f76e371a48fe23f32a34`。
- 本轮未新增专门并发测试；现有 `StrategyRuntimeSafetyTest` 没有直接覆盖保护快照在派发前被替换的交错场景。JUnit/Maven未运行，CI状态待检查。
- 代码实施仍按74%统计，验证验收58%；新增派发前复核尚未编译和回归，不调整总体进度。

- 补充收敛：派发前发现快照过期时，同时保留普通保护请求并置位 `dynamicProtectionRequested`，确保下一轮针对新持仓重新计算动态保护目标，而不只是重试旧硬止损快照。
- 对应生产代码后续提交：`5bc1a069c5013a0a58dda6b4c2e2e6190dad2a96`。


### 2026-12-04 迟到保护清理不得修改新持仓周期状态

- 审查异步保护任务 `obsolete` 分支，发现旧持仓保护清理只按“Runtime当前无持仓、状态对象引用未变”决定是否对当前状态执行 `PROTECTION_CLEANUP` / `markClosed`，没有在写入前确认当前状态的 `positionId` 与 `positionCycleKey` 仍属于旧任务。
- 风险场景：旧保护任务对应周期A；周期A持仓消失后Runtime进入周期B状态，但周期B此时也暂时没有本地持仓对象；旧任务完成对周期A的交易所空仓/清理核验后，可能把周期B状态误标记为 `CLOSED`。
- 新增 `isSameProtectionCycleState`，在旧清理开始标记状态和清理完成后调用 `markClosed` 前，均要求当前状态的 `positionId`、`positionCycleKey` 与旧任务持仓快照完全一致。旧周期清理仍可核验和撤销其自身保护单，但不能改写新周期状态。
- 新增测试 `staleProtectionCleanupCannotMutateANewerPositionCycleState`，覆盖positionId不匹配、cycleKey不匹配及两者均匹配的判断。
- 生产代码提交：`7d22a97b1181f88c8bb3bfb21185deca06e150bc`；测试提交：`eed303902b89e8cf84f44220b7a36435ba8a9a5d`。
- 本轮测试源码未执行；JUnit/Maven未运行，CI状态待检查。新增测试只覆盖周期身份判定，不等同于异步全链路并发验收。
- 代码实施仍按74%统计，验证验收58%；待构建与回归后再调整。


### 2026-12-04 过期保护任务异常不得污染新持仓周期

- 继续审查 `requestProtectionSync()` 的异步完成路径，重点核对工作线程外层 `catch/finally`、共享保护标志及5秒硬止损失败退出回调。
- 正常保护结果写入 `hardStopConfirmed`、`hardStopConfirmationPending`、`protectionDegraded` 的分支已有当前工作快照身份检查；`scheduleHardStopFailureExit()` 和延迟回调 `checkHardStopFailureExit()` 均核对原 `state` 对象、positionId、positionCycleKey，延迟执行时不会直接对新周期构造退出上下文。
- 发现外层 `catch` 存在真实缺口：旧周期保护工作在交易所调用或清理期间抛出普通运行时异常时，原代码只检查 `!runtime.closed`，便调用 `markProtectionDegraded(runtime, ...)`。该方法会直接修改 `runtime.state.recoveryRequired`、保存当前状态并设置Runtime级 `protectionDegraded`。若此时Runtime已切换到新持仓周期，旧任务异常会把新周期错误标记为保护降级。
- 最小修复：在异步任务作用域保留最近一次 `ProtectionWork`；外层异常处理在Runtime锁内调用既有 `isCurrentProtectionWork()`，只有工作快照的状态对象、positionId、positionCycleKey、数量仍与当前持仓一致时才允许调用 `markProtectionDegraded()`。旧工作快照已过期时只记录旧/当前周期身份，不修改新周期状态。`protectionSyncFailed`仍置位，finally仍触发账户事实对账；不会静默丢失恢复信号。
- 未修改 `hardStopConfirmed` / `hardStopConfirmationPending` 的正常结果更新规则、5秒紧急退出策略、保护单创建/撤单顺序、数据库结构或Mapper。`finally` 的 `protectionSyncing`释放与 `requestReconciliation()` 属于Runtime级监督动作，不直接改写持仓周期字段；保留其对当前Runtime的对账作用。
- 延迟硬止损退出回调在执行前再次验证原状态对象与positionId/cycleKey；周期切换后回调直接返回。回调从锁内构建紧急上下文到调用 `evaluateExit()` 之间仍存在短暂并发窗口，后续应继续核对退出协调入口是否以最新持仓/周期再次校验；本轮不将上下文构建时校验描述为跨调用原子保证。
- 修改文件：`ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/runtime/StrategyRuntimeService.java`。生产代码提交：`c0d69397a709e9718085324476977c4681625c99`；blob SHA：`c90f36057e888868176fbde67768893d7d6928ae`。
- 本轮未新增测试源码：外层异步任务与私有执行器的交错测试需要对线程调度/任务入口进行可控注入；不为此扩大生产抽象。JUnit/Maven未运行，CI状态待检查。
- 总体进度维持代码实施74%、验证验收58%；该缺陷修复尚未编译和回归，不上调进度。


### 2026-12-04 保护紧急退出入口再次核对周期身份

- 沿上一项审查记录继续追踪 `checkHardStopFailureExit()` 与保护单触发后的 `evaluateExit()` 调用边界。发现两处在锁内核验旧周期并构建 `StrategyContext` 后，会在释放锁后调用通用 `evaluateExit(runtime, context, true)`；通用入口原先只读取调用时的当前Runtime持仓，没有核对该上下文来自哪个周期。
- 若旧周期回调完成上下文构建后、进入 `evaluateExit()` 前Runtime切换到新周期，通用入口可能将旧周期的紧急退出信号套用到新持仓。虽然异步退出任务随后会检查其捕获的周期键，但该键是在通用入口中捕获的；如果捕获时已经是新周期，仍无法识别上下文陈旧。
- 修复：保留原有通用调用签名和行为，增加带预期状态对象、positionId、positionCycleKey的内部重载。只有两个保护紧急退出入口传入预期身份；`evaluateExit()` 在同一把Runtime锁内、计算退出信号和设置 `exitCoordinating` 之前再次核对身份，不匹配则直接返回。异步退出任务仍保留原有周期键二次检查。
- 未改变普通行情/策略退出调用、退出信号计算、订单派发、数据库结构或保护单状态机。
- 生产代码提交：`ff151a7bf9d4693fc6947c70cbd937ead3f65de2`；blob SHA：`77d15e0db4c3c01105cfbd482a0ef2111c4e4804`。
- 本轮未增加自动化测试源码；新增重载属于私有Runtime调度路径，仍需JDK25环境下编译并运行现有保护/退出回归。JUnit/Maven未运行。
- 本轮进度仍为代码实施74%、验证验收58%；本轮两项周期隔离修复尚未编译和执行回归，不上调进度。


### 2026-12-04 过期退出任务异常恢复不得写入新持仓状态

- 对 `evaluateExit()` 提交的异步退出任务继续检查完成/异常路径。发现退出任务原先只捕获 `positionCycleKey`，但 `SnapshotSupersededException` 与普通 `RuntimeException` 的catch会在 `runtime.state != null` 时直接给当前状态设置 `recoveryRequired` 并保存，没有确认当前持仓仍属于该退出任务。旧退出任务若在等待/交易所核验期间跨越持仓切换，可能污染新周期状态。
- 最小修复：提交退出任务时同时捕获原 positionId；异步退出派发前检查 cycleKey 与 positionId；两类异常处理和finally中的价格极值回写均要求当前state的cycleKey及positionId仍与任务一致。旧任务异常仍保留日志，但不再修改新周期状态；finally的Runtime级对账与当前保护请求仍保留。
- 这与前两项形成完整的入口/执行/异常边界：保护紧急退出上下文在进入 `evaluateExit()` 时校验预期状态对象、positionId、cycleKey；异步退出任务派发前再校验positionId/cycleKey；异常恢复写入也按相同身份限定。
- 生产代码提交：`2dee33156e500c3bfce41eb817ea0776cd055958`；blob SHA：`d5c6b813fbd7042b438139ecc1c35ccbfaf99d0c`。
- 未新增测试源码；JUnit/Maven未运行，需在JDK25环境编译并运行现有保护与退出回归。此项属于静态审查发现并修复，不能以代码回读替代并发测试。
- 总体进度维持代码实施74%、验证验收58%。


### 2026-12-04 保护任务租约失效必须触发账户事实恢复

- 审查 `protectionRequested` / `dynamicProtectionRequested`、`hardStopConfirmed` / `hardStopConfirmationPending` 与 `requestReconciliation()` 的异步交错。
- `hardStopConfirmed`、`hardStopConfirmationPending`仅在保护工作仍属于当前Runtime状态对象、positionId/cycleKey一致且数量未变化的 `current` 分支内写入；保护降级清除也位于同一 `current` 分支。`protectionDegraded` 的恢复清除因此不会由旧周期保护任务执行。
- 保护请求标志在工作开始时清除，但动态请求单独保存在 `dynamicProtectionRequested`；捕获快照时在Runtime锁内消费该标志。新请求若在快照捕获后到达，会重新置位请求标志；旧工作发现周期/数量过期时也会重新置位两项请求。任务正常收尾先释放 `protectionSyncing` 再检查请求标志，避免请求仅因正在执行而丢失。
- 发现真实恢复缺口：保护任务在初始租约校验失败或工作执行后的最终租约校验失败时，会将 `protectionRequested` 清零并退出，但没有置位 `protectionSyncFailed`。因此 `finally` 不会触发 `requestReconciliation()`；若此时新周期的保护请求恰好在旧任务持有 `protectionSyncing` 期间到达，该请求可能被旧任务清零，且没有由本次失败保证的后续账户事实核验。独立租约续期只更新租约快照，不直接重新提交保护同步。
- 最小修复：两个保护任务租约失败分支均在清除本轮请求标志后设置 `protectionSyncFailed=true`。`finally` 因而沿既有路径触发账户事实对账；对账未能取得租约时会设置5秒退避并安排 `scheduleReconciliationRetry()`，租约恢复且事实核验成功后重新执行 `ensureHardStop()` / `syncPluginProtections()`。不保留请求标志造成无租约时的热循环，也不新增定时器/状态字段。
- `requestReconciliation()` 是账户/交易对事实核验，不携带旧持仓周期快照；`reconcilePosition()` 在REST前后校验原状态、pending身份、position对象及数量，完成后基于核实后的当前持仓重新同步保护。延迟重试仅重新请求当前Runtime核验，不把旧周期事实写回新周期。
- 生产代码提交：`d699596c091fe21d5a766dda9f67dd052cae4d56`；blob SHA：`fe7a99a77378634868cc815e5839a7167be22e66`。
- 本轮未新增测试源码；JUnit/Maven未运行，CI需以提交状态回读为准。当前进度维持代码实施74%、验证验收58%。


### 2026-12-04 持仓事实对账请求合并与延迟刷新回调审查

- 审查 `requestReconciliation()`、`reconcilePosition()`、`scheduleReconciliationRetry()`、`schedulePositionFactsRefresh()` 及开仓事实门禁。
- 请求合并：`reconcileRequested` 在Runtime锁内置位，`reconciling` CAS确保同一Runtime只有一个对账工作线程。工作线程在每轮开始时清除已消费请求；执行期间到达的新请求会重新置位并在本轮结束后触发下一轮。若请求在工作线程开始前到达，后续对账会在请求消费后才捕获 `positionFactsInvalidationGeneration` 并执行账户/交易所事实读取；私有事实更新同时调用 `invalidatePositionFacts()`，增加代次并将 `positionFactsReady=false`。对账期间代次发生变化时，finally拒绝将本轮标记为完成。未发现旧任务能以旧快照覆盖新代次的路径。
- 对账快照身份：REST前后均比较state对象、pending状态及其身份、position对象引用和数量；持久化状态版本变化会触发重新加载/退避。最终持仓/状态写入位于Runtime锁内，完成时再次检查事实失效代次。
- `positionFactsReady` / `stateRefreshRequired`：成功清除 `stateRefreshRequired` 并设置 `positionFactsReady=true` 仅发生在对账完成且失效代次未变化时。对账失败或快照过期不会走成功分支；已由新事实调用 `invalidatePositionFacts()` 的Runtime保持 `positionFactsReady=false`。行情决策入口对 `stateRefreshRequired`、`positionFactsReady` 和 `positionFactsVerifiedAt` 进行门禁，事实未核验或已过期不会开仓。
- 延迟刷新：`schedulePositionFactsRefresh()` 回调先比较 `positionFactsReady` 和 `positionFactsVerifiedAt == verifiedAt`。若新对账已完成并更新时间，旧定时回调失效；若旧回调在新对账完成前通过比较，它最多额外请求一次对账，不能直接设置事实就绪或覆盖新快照。`scheduleReconciliationRetry()` 的旧定时回调也只调用 `requestReconciliation()`；请求入口再次检查 `nextReconcileAt`，不会绕过新退避时间。额外核验可能增加一次REST读取，但不构成旧周期解除门禁。
- `finally` 会清除 `positionReconciling` 并在失败/保护恢复未完成时安排重试。该标志是Runtime级单工作线程占用标志；单个Runtime只有一个对账线程，且其释放发生在该工作线程退出时，不存在旧对账线程释放新对账线程占用的并发路径。
- 本轮结论：没有发现需要修改的生产代码缺陷；不为额外REST请求引入新代次/取消令牌。对账请求在提交前的普通并发合并由原子标志和事实失效代次覆盖；刷新/重试旧回调可能产生冗余核验，但不能将旧事实标记为新事实。
- 本轮只读审查，仅更新本实施文档；未修改生产代码、SQL、数据库结构或测试源码。
- JUnit/Maven未运行；CI状态待检查。总体进度维持代码实施74%、验证验收58%。


### 2026-12-04 残留保护清理任务必须绑定持仓周期

- 沿持仓事实对账审查继续检查 `retryProtectionCleanupIfNeeded()` 与异步 `obsolete` 保护工作清理分支。
- 发现真实缺陷：残留保护清理重试只捕获 `runtime.state` 对象引用和 `positionId`，完成交易所REST查询后仅比较对象引用；并发路径可能复用同一状态对象并更新 `positionId` / `positionCycleKey`。旧清理任务随后仍可能清除新周期的 `recoveryRequired`、`unsafeRecovery`，并将Runtime级 `protectionCleanupPending` 置为false。原StateConflict恢复分支也从可变状态对象重新读取cycleKey，未使用任务开始时的周期快照。
- 最小修复：任务开始时同时捕获 `positionId` 与 `positionCycleKey`；REST核验后只有当前状态对象、positionId、cycleKey仍匹配，Runtime仍无持仓且无pending action时，才允许更新 `protectionCleanupPending` 或清除恢复标志。StateConflict后核对最新持久化状态也使用捕获的cycleKey。
- 同时发现迟到保护清理异步分支在清理前后无条件写入Runtime级 `protectionCleanupPending`。将两处写入都收敛到“当前状态仍是旧任务状态对象、positionId/cycleKey仍匹配、Runtime无持仓且无pending action”的分支内；旧任务若遇到新周期，只完成针对旧positionId/cycleKey的交易所核验，不再覆盖新周期清理门禁。交易所清理仍要求先确认该symbol空仓，并按旧positionId/cycleKey定向撤销保护单。
- 新增 `StrategyRuntimeSafetyTest.staleProtectionCleanupRetryCannotClearRecoveryOnReusedStateObject`：在交易所持仓REST查询期间复用并修改同一个状态对象的positionId/cycleKey，验证旧清理重试不能清除恢复标志或解除清理门禁，并确认撤单仍限定在旧positionId/cycleKey。测试源码已提交，尚未执行。
- 未修改保护单业务规则、撤单顺序、数据库结构、Mapper SQL、策略信号或开平仓逻辑。
- 生产代码提交：`7bc322de9a4278dc00b56f829dfc7c013d698687`、`8b48321d2cf0370acedc97b8e148673e98008704`；最终生产代码blob SHA：`b53cdab53faedff9aacd7bfa9548c19f196cd15f`。
- 测试提交：`4cab43dcc412ae5e39f3cd1179bf099725def513`、`2094d2a783102947a7662a1e3e4095c4685abd2b`；最终测试blob SHA：`ba54c7e2e26ce0a52df69ebd7cde59dd663763d9`。
- JUnit/Maven未运行；CI状态需回读。总体进度维持代码实施74%、验证验收58%，测试源码增加不计为测试通过。

- 同轮继续发现 `cancelStaleProtection()` 也存在相同窗口：它在交易所撤单期间不持有Runtime锁，返回后无条件把当前状态对象标记为 `CLOSED` 并更新 `protectionCleanupPending`。若状态对象在撤单期间被复用为新周期，旧撤单结果会覆盖新状态。已将状态对象、positionId、positionCycleKey在操作开始时固定；撤单完成后仅在Runtime仍无持仓且三者仍匹配时更新状态/清理标志。缺少positionId的symbol级清理在发出撤单前增加本地状态复核；核验异常也只允许标记原周期。外部交易所请求与本地复核之间仍有API不支持fencing的极短竞态，不将其描述为跨系统原子保证。
- 新增 `StrategyRuntimeSafetyTest.staleCancelStaleProtectionCannotMarkANewerCycleClosed`，覆盖撤单调用期间复用同一状态对象切换positionId/cycleKey，验证旧撤单结果不会将新周期标记为CLOSED或改写清理门禁。测试源码已提交，尚未执行。
- 补充生产代码提交：`832ae7e52e3809fe54e9f1ef285611f50441c4de`、`8b903be859064f1db184883073861c8d22d3ab3b`；最终生产代码blob SHA：`9ed10356c86ade4a9ad5b0ca708b3388e3450fea`。
- 补充测试提交：`feda8a0aa686ebda96c8902d9919eb52eb3276c7`、`9ee3d3bde3472ac96a663667e41d7a76e865de93`；最终测试blob SHA：`ab9be5e27c65ba6fed91285fb690163fdf1f6b72`。


### 2026-12-04 开仓前保护清理证明的代次、租约与行情边界审查

- 沿上一轮清理周期隔离审查，核对 `warmEntryProtectionCleanupIfReady()`、`invalidateEntryProtectionCleanup()`、`entryProtectionReady()`、`entryProtectionReadyForEvent()` 及清理任务提交/完成路径。
- 清理证明建立前捕获 `entryProtectionCleanupGeneration` 与当前 `positionCycleKey`；清理完成后及最终租约续期后均重新检查Runtime未关闭、当前无持仓、无pending action、`positionFactsReady`仍为true、代次未变化且cycleKey未变化。任一条件变化均不能建立证明。
- 租约证明采用清理前后两次 `LeaseSnapshot` 的epoch比较；证明记录的 `entryProtectionCleanupEpoch` 必须与当前有效租约epoch一致。开仓准入再次校验证明代次、租约有效性和epoch，因此租约epoch变化后旧证明不能继续放行。
- 私有事件/新周期准备通过 `invalidateEntryProtectionCleanup()` 增加代次并清除ready；在途清理任务完成时会因代次或cycleKey不匹配而拒绝建立证明。清理任务单实例运行标志避免同一Runtime并发启动第二个清理任务；旧任务finally释放的是它自己持有的运行槽，不存在旧任务释放新任务运行槽的并发路径。
- `entryProtectionReadyForEvent()` 还要求行情事件时间严格晚于清理确认时间；清理前排队的行情不能作为清理后的首个有效信号。准入路径重新检查证明和行情时间，不重放旧信号。
- 本轮结论：未发现清理证明代次、租约epoch或清理后行情时间门禁的生产代码缺陷；不增加额外代次、取消令牌或状态字段。证明与交易所清理API之间仍存在外部请求无法携带本地fencing token的极短窗口，不宣称跨系统原子保证。
- 本轮只读审查，仅更新实施文档；未修改生产代码、SQL、数据库结构或测试源码。
- JUnit/Maven未运行；GitHub CI需按提交状态回读。总体进度维持代码实施74%、验证验收58%。


### 2026-12-04 开仓保护证明与PENDING状态创建之间的竞态审查

- 继续核对 `evaluateEntryLocked()` 从 `entryProtectionReadyForEvent()` 通过到 `preparePendingStateForOpen()`、`executionService.openByRuntime()` 的完整顺序。
- 发现一个需要修复的并发窗口：保护清理证明在开仓评估前段通过后，代码还会执行持久化交易对开关查询、开仓K线占用、执行记录查询等操作；期间私有订单/成交事件可调用 `invalidateEntryProtectionCleanup()` 和 `invalidatePositionFacts()`，使清理证明代次变化、持仓事实变为未就绪。但当前开仓路径没有在创建OPEN_PENDING状态前再次确认此前的清理证明仍有效，仍可能继续进入 `preparePendingStateForOpen()` 并派发订单。该方法自身会使清理证明失效，这是开仓周期开始后的正确行为，但不能替代对“此前准入证明在等待期间是否已失效”的复核。
- `entryDispatchLock` 与策略交易对分布式锁串行化本地策略开仓/暂停路径，但私有数据流回调并不依赖这两把锁；因此不能据此排除上述代次变化。
- 本轮只完成静态定位，尚未修改生产代码。下一步应以最小改动把开仓准入时的清理证明代次/租约epoch作为预期身份传递到PENDING状态创建边界，并在该边界与私有事件失效操作使用同一Runtime锁完成“身份复核+开始新开仓周期/失效旧证明”的原子状态转换；复核失败应释放本根K线entry guard并退出，不得派发订单。还需补充并发回归测试，覆盖私有事件在前置门禁通过后、PENDING创建前到达的场景。
- 订单派发后若收到私有事件，仍按现有PENDING/UNKNOWN事实对账与恢复流程处理；UNKNOWN不得盲目重试。本轮没有改变该状态机。
- JUnit/Maven未运行；GitHub CI需按提交状态回读。总体进度维持代码实施74%、验证验收58%。

### 2026-12-04 开仓保护证明与PENDING创建竞态修复

- 在 entryProtectionReadyForEvent() 放行后，立即在 synchronized(runtime) 内固定本次准入所依据的清理证明generation与lease epoch；捕获时再次核对Runtime未关闭、空仓、无pending action、持仓事实就绪、证明generation一致且租约快照有效。
- 将预期generation/epoch传入 preparePendingStateForOpen()。该方法在同一Runtime锁内再次核验预期身份；若私有订单/成交事件已使generation变化、租约epoch变化、持仓事实失效或出现持仓/pending action，则拒绝创建OPEN_PENDING。上层沿既有失败路径释放本根K线entry guard，不会调用 openByRuntime()。
- 将 invalidateEntryProtectionCleanup() 的generation递增与ready清除放入同一Runtime锁；私有事件回调在同一个临界区内完成 invalidatePositionFacts() 与保护证明失效。这样私有事件与PENDING周期转换有明确先后顺序：事件先取得锁则旧证明被拒绝；PENDING先取得锁则事件看到已建立的pending周期，后续按现有pending事实对账处理。
- PENDING状态的内存周期转换（新cycle、OPEN_PENDING、OPEN幂等键及Runtime.state绑定）在锁内完成；数据库状态重置/保存、参数冻结等I/O留在锁外，避免持锁执行数据库操作。该锁只定义本地Runtime内的线性化边界，不宣称与交易所私有流或REST请求跨系统原子。
- 新增 StrategyRuntimeSafetyTest.invalidatedEntryProtectionProofCannotCreatePendingOpenState，验证旧generation在PENDING创建边界被拒绝，且不保存OPEN_PENDING状态。测试源码已提交，尚未执行。
- 生产代码提交：5e8c75a80f00d531a196d2ad25dbd24e1ad43809、3f9afdbd61246dadadce5f37cc823e059a767192、003954c8a5d7739bd391fcb2fe352fcb30bf4bd4、7364d41588cdbccf0c52114058210d70c1b729d7；最新生产代码blob SHA：20b5f5bb2e207c78ad58967c3791711f8c6974d7。
- 测试源码提交：6e49f6e7f9dd968df0513ed6a477de5dfd9a9435、0e235f1846474bd5d70270a555869727bfbc076e、7a1f41278536c8d4ae0246c22565919bbd61b386、e4c4d2a2e23276ecaf690501b8e14e02e0d666f3、ea2ba295d4b280d655b1c10ef0f39cfa16ea1ac1；最新测试blob SHA：ecc842b6dc5bbfdcc28c6a812ae967fe693c593b。
- JUnit/Maven未运行；当前环境缺少项目要求的JDK 25与Maven。CI状态以GitHub提交状态查询为准，空状态不代表通过。
- 本项代码和测试源码已实施，但并发测试尚未执行，整体进度暂维持代码实施74%、验证验收58%。

### 2026-12-04 OPEN_PENDING创建后、统一派单前的并发对账隔离

- 沿上一轮PENDING创建边界继续追踪私有事件与恢复线程，确认真实竞态：OPEN_PENDING先于UnifiedTradeExecutionService的幂等执行记录创建；私有事件可在两者之间触发reconcilePendingExecution()。此时执行记录、交易所订单ID和Client Order ID均可能暂不存在，旧逻辑会将本地OPEN状态升级为recoveryRequired/unsafeRecovery，但原开仓线程仍继续调用openByRuntime()。
- 核对UnifiedTradeExecutionService.execute()确认执行记录reserve()发生在交易所请求之前；因此该窗口的执行记录暂缺并不代表UNKNOWN交易所请求。不能让恢复线程在派单线程尚未进入执行服务时抢先应用UNKNOWN状态。
- 最小修复：ActiveRuntime新增仅限本地内存的openDispatchInProgress标志；preparePendingStateForOpen()在Runtime锁内创建OPEN_PENDING时同步置位。reconcilePendingExecution()在同一Runtime锁内发现OPEN动作仍处于派单流程时直接返回待确认，不查询执行记录、不查询交易所、不写恢复标志。派单调用完整结束后在finally中清除标志；PENDING持久化准备失败的catch也清除标志。
- 将OPEN_PENDING创建后的REQUESTED决策日志和最近开仓事件信息更新纳入派单try/finally保护，确保这些操作异常也不会遗留本地派单标志。该标志不改变执行服务的幂等记录、LIVE/TESTNET派发票据、UNKNOWN状态和禁止盲目重试规则。
- 新增 StrategyRuntimeSafetyTest.pendingOpenDispatchInProgressDefersReconciliationBeforeExecutionRecordExists，验证派单进行中且执行记录/订单身份尚未建立时，对账直接延期，不查询ExecutionRecordService或交易所，也不将状态升级为恢复阻断。
- 该修复只覆盖当前Runtime仍存活、开仓派单调用尚未结束的并发窗口。若进程在OPEN_PENDING持久化后、进入统一执行服务前崩溃，重启后内存标志不存在；当前恢复仍会保守阻断，不会自动重发。此类遗留PENDING的自动安全终结需要基于执行服务“幂等记录先于任何交易所请求”的持久化契约另行设计与验证，本轮不擅自放宽UNKNOWN规则。
- 未修改执行记录状态机、交易所派单顺序、数据库结构、Mapper SQL、策略信号或保护规则。
- 生产代码提交：5d6b5a32354f7f3f16f5641953d8f1937ca1ed57、58ec3d1a2fac61d5906c31ab316c6e4bf3db47dc；最终生产代码blob SHA待回读确认。
- 测试源码提交：5782f5db0ae9328b5e841df9ece89c5f71673c3a；测试blob SHA待回读确认。
- JUnit/Maven未运行；JDK 25与Maven环境仍不可用。GitHub CI需查询实际提交状态，空状态不代表通过。总体进度暂维持代码实施74%、验证验收58%。

### 2026-12-04 崩溃后遗留且从未进入执行服务的 OPEN_PENDING 自动恢复

- 继续审查发现：上轮openDispatchInProgress只能覆盖进程存活期间的并发窗口；若进程在OPEN_PENDING持久化后、UnifiedTradeExecutionService.reserve()之前崩溃，重启后内存标志消失，执行记录不存在，旧逻辑会永久保留recoveryRequired/unsafeRecovery。
- 已核实执行契约：UnifiedTradeExecutionService.execute()首先reserve()；OPEN reserve通过ExecutionRecordService.tryCreatePending()在账户行锁事务内插入执行记录，事务提交后才继续安全校验、准备和交易所请求。LIVE派发票据和TESTNET派发票据均在该执行记录之后创建。故执行记录缺失只有在与创建路径使用同一账户行锁进行复核后，才能作为“尚未进入统一执行服务”的证据；普通find()返回null本身不够。
- ExecutionRecordService新增confirmOpenNotReserved(credentialId,idempotencyKey)：在REQUIRES_NEW/READ_COMMITTED事务中先lockCredential，再按账户+幂等键查询执行记录。该锁与tryCreatePending()相同；若另一执行线程已抢占，查询会等待其事务结束并看到已提交记录；只有锁内仍不存在记录才返回true。无事务管理器或账户行不存在均失败关闭。
- StrategyRuntimeService.applyPendingExecution()只在OPEN待确认、订单ID和Client Order ID均缺失、执行记录查询为空、交易所持仓快照已验证为空仓且本地持仓不存在时，调用上述账户锁证明。证明成立后释放该OPEN幂等键对应的K线entryGuard、关闭遗留PENDING并重新加载持仓状态；任一条件不满足或查询异常，继续保留恢复阻断。PAPER路径保持原有独立恢复逻辑。
- 这不是UNKNOWN自动重试：没有执行记录意味着该幂等键尚未通过统一执行服务的账户锁预留阶段，因而没有可能发出该笔交易所请求。若记录存在（包括PENDING/UNKNOWN/FAILED/已确认），此路径绝不释放。账户行锁还与并发reserve串行化；运行时恢复仍须先取得当前策略交易租约，旧租约持有者无法通过后续执行服务的租约校验发出请求。
- ExecutionRecordServiceTest新增：confirmOpenWasNotReservedUnderSameCredentialLockUsedByCreation、doesNotConfirmOpenAbsenceWhenExecutionRecordExists、refusesOpenAbsenceCheckWithoutTransactionalAccountLock；StrategyRuntimeSafetyTest新增restartRecoveryClosesOpenPendingOnlyWhenNoExecutionClaimAndVerifiedFlat，验证重启恢复只有在执行记录确实未预留、本地无持仓且交易所快照已验证空仓时才结束遗留PENDING。
- 未新增表/字段、Mapper SQL、执行状态或人工审批路径；仅复用现有账户锁SQL和执行账本。
- 生产代码提交：72eb01c41da5dbf887625f6e1609b4057b58ae9f（ExecutionRecordService）、ba709260af3c003ba2401e09f980dc556c7b312e（StrategyRuntimeService）。
- 测试源码提交：9d9ecb65af0e29494eaf96cd4901c9c8355eee2e、894c061659965a4f6e14ffc2681dad7fbf38d28a；StrategyRuntimeSafetyTest最新Blob SHA：7aa6ce242a9bd94333db148d81a4daf6f1ec5059。
- 最新Blob SHA将在本轮回读后补充。JUnit/Maven尚未运行；JDK 25与Maven环境不可用。总体代码实施暂更新为76%，验证验收仍为58%。

### 2026-12-04 OPEN_PENDING恢复后的容量、租约与状态收敛审查

- 追踪UnifiedTradeExecutionService.execute()顺序确认：执行记录reserve()在前，OpenCapacityService.reserve()在后；LIVE派发票据与TESTNET预派发意图更晚，均位于执行记录创建和租约/准备校验之后。因此，恢复分支在账户锁内证明幂等记录不存在时，不存在由该次请求创建的保证金预留、LIVE dispatch ticket或TESTNET预派发意图，无需调用这些资源的释放接口。
- 进一步核对reserve()的前置普通find()与tryCreatePending()：二者之间确有一个窄窗口，旧节点可能在恢复证明后才尝试插入执行记录。该窗口不能仅凭账户锁消除；但旧节点StrategyRuntimeLeaseService的ownerTokenPrefix是JVM启动时生成的UUID，租约接管后旧JVM的owner token不再匹配。统一执行服务在容量预留之后、创建LIVE/TESTNET派发票据及交易所请求之前重新校验当前租约；旧节点校验失败走exchangeAttempted=false路径，将迟到创建的执行记录标记FAILED，并尝试释放其容量预留，不会派单。若旧执行记录在恢复账户锁检查前已创建，恢复证明会看到该记录并拒绝关闭PENDING。
- 因此，可能出现的迟到副作用仅是旧节点创建一条最终FAILED的执行记录；其不具备交易所订单身份，不会成为UNKNOWN，也不会产生第二笔交易所请求。该失败记录由既有执行记录和容量恢复流程收敛。Binance请求边界仍存在既有的跨系统非原子窗口（交易所不接受本地租约fencing token），本轮没有扩大或声称消除该限制。
- entryGuard释放只针对pending幂等键解析出的实例、凭证、交易对和K线时间。恢复时本地持仓与交易所快照均为空；执行记录不存在也意味着统一执行流程尚未执行容量预留。markClosed后立即重新读取数据库状态赋给runtime.state，避免内存状态继续引用已清除pending字段的旧对象。保护清理门禁不在此处强制清除；此前开仓准入必须先通过保护清理证明，且本次没有创建新保护单。
- 发现一个真实状态清理遗漏：StrategyPositionStateService.markClosed()没有将pendingNotFoundConfirmations归零，而clearPendingOrderFacts()会归零。现已在markClosed()补充归零，保持其原有清除pendingTargetQuantity的语义（双开策略专属字段仍由关闭流程显式清除）。
- 新增StrategyPositionStateServiceTest.markClosedResetsPendingNotFoundCounterAndClearsStrategyTarget，覆盖关闭后公共待确认计数、待处理身份、策略专属目标和恢复标志全部归零。
- 未修改容量服务、租约服务、派发票据状态机、交易所请求流程或数据库结构。
- 生产代码提交：37cce9fadabdf96a2a54a382a9710c22a6a13516；生产代码Blob SHA：4f97fce818bddd1cf52d14ea30aea05e0349263c。
- 测试源码提交：5844a721cb2deeecd92c3ee38d935a54de773290；测试源码Blob SHA：d2fc00a5a8557a85daeb330bf64b1d6362a04c68。
- 本轮实施文档前一版提交：3c8dada858cedc48edbe46640ae3fb537fe4663b；文档Blob SHA：197205fd381a17f81f8b1374d7a98cd7e13fa7a6。JUnit/Maven仍未运行；本轮仅完成静态调用链核验与测试源码补充。

### 2026-12-04 Runtime关闭时同步开仓派单未纳入排空的问题

- 沿策略停止、实例失效、凭证失效和Spring @PreDestroy路径检查closeRuntime()。此前它先将runtime.closed置true并关闭订阅，然后只等待protectionTask、exitTask和entryProtectionCleanupTask；但行情回调中的开仓决策/派单是同步运行在回调线程，通过entryDispatchLock串行化，不属于上述Future。若关闭发生在openByRuntime()执行期间，closeRuntime()可能在开仓请求完成前释放运行租约，另一节点即可接管，形成同一实例旧派单与新Runtime并发的风险。
- 修复：evaluateEntryLocked()增加runtime.closed入口门禁；closeRuntime()先在Runtime锁内置closed并关闭订阅，随后通过同步获取/释放entryDispatchLock建立排空屏障。只有已进入的同步开仓临界区退出后，才释放preparation资源并继续等待异步保护/平仓/开仓前清理任务；这些任务完成后才释放租约。等待entryDispatchLock期间不持有Runtime锁，避免与开仓路径的Runtime锁形成死锁。
- 该屏障也处理已从行情订阅投递、但尚未进入entryDispatchLock的迟到回调：它们进入临界区后首先观察closed并返回，不会再创建OPEN_PENDING或派单。
- 新增StrategyRuntimeSafetyTest.shutdownWaitsForSynchronousEntryDispatchBeforeReleasingLease，验证Runtime先被fence、关闭线程等待开仓临界区、临界区退出前不释放租约；新增closedRuntimeCannotEvaluateAnotherEntry，验证关闭Runtime不能再执行策略开仓评估。
- 未取消可能已发送的交易所请求；等待超时/中断的既有保护与平仓任务处理规则保持不变。未修改执行账本、租约表、交易所派单或数据库结构。
- 生产代码提交：cb944d903d88271bee984a2c74285b30de785346；生产代码Blob SHA：c1ec9c8672157f09e4f676269c6ae4983e9fca31。
- 测试源码提交：a11fc0017e1ba417125e337827c29657528f1867（初版），db808fe53137db05dda6b61b7616edec97034615（测试清理修正）；最新测试Blob SHA：df79b5d944a03c3dc27713aa43cf951d5ca74e7c。
- JUnit/Maven尚未运行；JDK 25和Maven仍不可用。静态回读和并发测试源码已完成。本轮代码实施进度更新为78%，验证验收仍为58%。

- 后续复核补上了排空期间的租约续期：Runtime置closed后，常规renewActiveRuntimeLeases()会跳过它，因此单纯等待ReentrantLock可能让长时间开仓请求跨过租约TTL。entryDispatchLock已由Object改为ReentrantLock；关闭线程每等待最多3秒尝试获取锁，超时则通过leaseOperationLock串行续租，再继续等待。暂停开仓配置路径和开仓评估路径同步改用lock/finally unlock；没有改变锁的临界区范围。
- shutdownWaitsForSynchronousEntryDispatchBeforeReleasingLease测试延长持锁等待，验证等待超过3秒时关闭线程会续租、未退出派单临界区前不释放租约；测试源码最新提交：75efddbcd60a1cd361a12c2922d43728ec67c4db，Blob SHA：391e1d3a905c5f749e4741afa6cea8a7716b781c。
- 租约续期补充生产代码提交：263b3a4c1dfa7965c24d708a0bcdeffb0d3d0e7b；生产代码Blob SHA：ef740ce062e25d4d1b6d75ca47939a4ce91eb787。随后修正关闭线程中断状态变量初始化顺序：d3bf3e4fc99c1c9cc42ab654a5b4b86eb76c880d；生产代码最新Blob SHA：7d4b33146d0b4ae2a176eaac09fed05ebd7d7766。
- 本节初版提交cb944d903d88271bee984a2c74285b30de785346、测试修订提交db808fe53137db05dda6b61b7616edec97034615均已回读；以上续租修订为本轮最终实现。代码实施进度更新为79%，验证验收仍为58%。

### 2026-12-04 双开扩展 Runtime 行情回调排空

- 生命周期调用链核查：StrategyRuntimeExtensionCoordinator只通过StrategyRuntimeExtension广播stopInstance/stopAll/retainOnly/凭证失效/续租，不引用具体策略实现；DualHedgeRuntimeService拥有双开自己的Runtime map、计算租约和订阅。stopInstance、retainOnly、disableCredential、invalidateCredential、refreshCredentialVersions及@PreDestroy最终进入closeRuntime。
- 发现真实竞态：DualHedgeRuntimeService.closeRuntime()此前只设置closed、关闭订阅，然后最多等待leaseOperationLock两秒并释放计算租约；它没有等待已经进入onMarketEvent()的回调。回调在开始时通过closed检查后，可能继续执行行情计算、账户权益读取和persistPendingSignal()，在Runtime关闭及租约释放后才创建SIGNAL_READY轮次。
- 修复：为每个DualHedgeRuntime增加eventProcessingLock和stopRequested。行情回调在锁内执行，关闭先置closed、关闭订阅，再等待在途回调退出后释放计算租约。回调检测到租约失效时只设置停止意图，在释放事件锁后再调用stopInstance，避免关闭线程持有扩展服务生命周期监视器等待事件锁、事件线程反向等待同一监视器造成死锁。
- 排空超过3秒时，关闭线程通过leaseOperationLock调用acquireOrRenewComputeSnapshot续租计算租约，再继续等待；租约续期失败时记录错误，不假装租约仍有效。事件锁释放后才进入既有租约释放流程。
- 另核实双开信号派发由独立的@Scheduled扫描器处理，不由行情回调直接下单。dispatchSignal()会重新校验实例RUNNING状态、策略启用状态、插件编码、交易对运行开关、凭证状态/版本及计算租约；停止后的SIGNAL_READY信号不会绕过这些检查。策略删除路径先调用assertNoUnresolvedPluginState、执行记录未决检查及双腿持仓/保护清理检查；未完成轮次不会因Runtime停止而被删除。
- 新增DualHedgeRuntimeServiceTest.shutdownWaitsForInFlightMarketCallbackAndRenewsLeaseWhileWaiting，覆盖回调锁被占用超过3秒时关闭等待并续租。测试通过可见锁/回调屏障助手验证，不替代完整Spring/交易所集成测试。
- 生产代码提交：0a08bbdcbcc48b09a4b59ea484215effaa67dead（初版），fd1765d7434daedac5ae242d9a51393ad79bb6bd（等待逻辑测试化）；生产代码最新Blob SHA：1555af11b0a752f70222a02a63179d318f14bad1。
- 测试源码提交：cff95351356bd593c228804d47a8af55a9a01076；测试Blob SHA：d2c0de03c108fb442f73e29bea6347c9a3b409de。
- 未修改双腿执行器、轮次状态机、订单恢复、保护服务或数据库结构。JUnit/Maven与JDK 25构建尚未执行；本轮代码实施进度更新为80%，验证验收仍为58%。

- 后续代码复核修正了排空期间租约锁等待被中断时的中断状态处理：不在续租回调内部立即恢复线程中断标志，避免后续带超时的ReentrantLock.tryLock连续立即抛出InterruptedException形成忙循环；待排空结束后统一恢复中断标志。生产代码最新提交：6a44a36d741f3d2b9bc702d159b2a2cf471ecdd1；最新Blob SHA：f84b45d3f288148df7cb53594e56df8ec01fbb8c。

### 2026-12-04 双开确定未派单分支释放交易租约

- 检查DualHedgeSignalDispatchService.dispatchSignal()与StrategyHedgeRoundExecutionService.dispatchOpening()后确认：外层在tryBeginOpening成功后将openingClaimed置true，因此外层finally不再释放交易租约；但dispatchOpening()在凭证不可用、交易准备失败、HEDGE模式不满足、开仓数量无效、K线entryGuard失效、计算租约失效、双腿容量预留失败等确定尚未发送订单的分支会调用abortBeforeDispatch()。该方法此前只持久化ABORTED/FAILED状态，未释放已取得的交易租约，形成TTL期间的交易对占用。
- 最小修复：abortBeforeDispatch()先持久化ABORTED和双腿FAILED，再调用leaseService.release(instanceId, credentialId, symbol)。先保存终态再释放租约，避免终态事实未落库时提前让其他策略接管。该方法只覆盖双腿均确定未派发的前置分支；dispatchLeg()中的NOT_SENT/UNKNOWN/已接受分支未改，避免误释放已有一腿订单或结果不确定时的交易租约。
- 扩展既有StrategyHedgeRoundExecutionServiceTest：closeCandleOverridePreventsPreviouslyQueuedRoundFromDispatching与capacityBatchFailureAbortsBeforeEitherLegIsDispatched增加交易租约释放断言。已有deferOpeningForRecovery()继续保留其原有保存SIGNAL_READY后释放租约行为。
- 生产代码提交：e1d6e99a98dfd06481b6c1418ae05d702e53ec77；Blob SHA：70af888fcaacead1fa005f8f16d08c915e1ca673。
- 测试源码提交：7f9c6678c382d932536c108fb14b879b8ea25cf2；Blob SHA：33c43fff4455bb2e52a2e5014a6b2d23ab80b143。
- 代码实施进度更新为81%，验证验收仍为58%。Maven/JUnit及JDK 25完整构建未运行。

### 2026-12-04 双开 OPENING 崩溃恢复状态机审查

- 核实StrategyHedgeRoundService.findPendingRecoveryRounds()包含OPENING、DEGRADED、CLOSING；DualHedgeProtectionLifecycleService.reconcile()由独立Spring定时任务扫描未决轮次，重新取得交易租约并调用DualHedgeOrderFactRecoveryService.inspect()。该恢复不依赖DualHedgeRuntime仍存活或行情订阅仍存在。
- 核实恢复判定：轮次仍为OPENING且两腿持久化状态均为NOT_STARTED时，如果没有执行记录/订单/持仓事实，两腿解析为NOT_DISPATCHED，updateRoundStatus()将轮次收敛为ABORTED；若执行记录已创建但状态仍为PENDING（例如容量预留后、腿状态DISPATCHING持久化前崩溃），DualHedgeLegStateResolver仍返回UNKNOWN，不会误判为未派发或自动重发。
- 对DISPATCHING、UNKNOWN、ACCEPTED及PARTIALLY_FILLED路径，恢复器只读取精确订单/成交/持仓事实；DualHedgeOrderFactRecoveryService注释和实现均不执行下单或撤单。单腿风险会保持DEGRADED，不会因另一腿未派发而把整轮直接判为ABORTED。
- 新增回归测试：DualHedgeLegStateResolverTest覆盖dispatchStarted=false但执行记录=PENDING的崩溃窗口；DualHedgeOrderFactRecoveryServiceTest覆盖OPENING两腿均被证明NOT_DISPATCHED后收敛ABORTED。
- 另确认PAPER开仓记录有独立PaperExecutionRecoveryService，由ExecutionRecoveryService定时恢复本地订单账本/持仓；但DualHedgeProtectionLifecycleService的双开轮次恢复及保护同步明确跳过PAPER。PAPER双开轮次状态与本地双腿持仓投影是否由其他路径完成，尚需单独追踪，当前不擅自修改，避免把交易所恢复逻辑套用到PAPER模拟账本。
- 测试源码提交：1181537e3e197d34e92cad992e5e567043cd4239（DualHedgeLegStateResolverTest）；82ecfcfb07347554ed1386411da7e5f5f5c0d42b（DualHedgeOrderFactRecoveryServiceTest）。
- 本轮未修改生产代码。代码实施进度维持81%，验证验收维持58%；新增测试源码尚未运行，Maven/JUnit及JDK 25完整构建仍待执行。

### 2026-12-04 PAPER 双开支持边界复核（修正上一轮待确认项）

- 进一步检查DualHedgeRuntimeService启动校验，发现其明确拒绝runMode=PAPER并停止该实例（UNSUPPORTED_BINDING_OR_RUN_MODE）；DualHedgeSignalDispatchService也在账户校验阶段拒绝PAPER，并对SIGNAL_READY轮次调用abortSignalReady()，不会进入tryBeginOpening或dispatchOpening。
- 已有DualHedgeSignalDispatchServiceTest.rejectsPaperAccountBecauseDualHedgeProtectionIsNotSupportedForPaper测试，断言PAPER信号被取消、不会准备交易、不会派发双腿订单。故上一轮提出的“PAPER双开已开仓但没有双开腿状态/止盈止损恢复”不是当前可达运行路径，不应按生产缺陷修复；PAPER执行恢复服务只覆盖普通PAPER执行记录，不意味着dual_hedge_slope支持PAPER。
- PAPER账户不会进入DualHedgeRuntime的双开策略开仓和保护生命周期；因此本轮不修改PaperExecutionRecoveryService、PaperTradingService或双开保护服务，避免为明确不支持的运行模式引入额外分支。
- 代码实施进度维持81%，验证验收维持58%。本轮为代码路径复核和实施文档更正，无生产代码修改；现有PAPER拒绝测试源码已存在，但仍未在JDK25/Maven环境执行。

### 2026-12-04 双开本地保护的持仓/轮次归属门禁

- 审查发现DualHedgeLocalProtectionService.ensureRuntime()此前仅确认position与strategy instance基本字段存在，并通过strategyCycleKey查到任意轮次；没有核对轮次是否属于当前instance、strategy、credential、symbol，也没有核对对应LONG/SHORT腿是否处于OPEN/PARTIALLY_FILLED/CLOSING。
- 该缺口可能使异常或错误关联的QuantStrategyPositionState启动本地行情保护执行器。交易所保护安装器已有更严格的轮次归属检查，因此本地保护入口需要保持同等身份边界。
- 已在ensureRuntime()补齐：实例策略ID、持仓账户、持仓交易对等基础字段有效；轮次key/instanceId/strategyId/credentialId/symbol全部一致；对应腿状态仅允许OPEN、PARTIALLY_FILLED或CLOSING。失败时关闭已有cycle订阅、拒绝新订阅并记录身份差异。
- 新增DualHedgeLocalProtectionServiceTest.refusesLocalProtectionWhenRoundBelongsToAnotherInstance，验证轮次归属不一致时不会读取凭证、申请交易租约或创建行情订阅；既有测试fixture补全strategyId和轮次身份。
- 提交：生产代码7399288de161de084c680b6d8227689988ea3e96、后续空值边界补丁f61708775d2f0d8f39a6f5dfa221614a9223b6c4；测试d1b19e8a1d920e4a9685e8c090c38ad4fac7685a、fixture补丁52af8368c2b083e14ec2546d9874535d0969ca55。
- 已补齐不完整账户ID、策略ID、交易对和腿状态的拒绝条件，避免空值导致校验异常而不是安全拒绝。JDK25/Maven仍不可用，测试源码尚未执行；CI状态需以GitHub返回值为准。
- 代码实施进度维持81%，验证验收维持58%。本项完成的是一个本地保护入口的身份隔离修复，尚未完成完整双腿并发关闭及部分成交端到端验收。


## 本轮实施：双开终态部分平仓恢复（2026-12-04）

### 发现的问题

- 本地保护执行器和轮次定时恢复器都只接受 CLOSE 订单状态为 `FILLED` 且累计成交量等于目标数量。
- 对于交易所最终状态为 `CANCELED`、`EXPIRED`、`EXPIRED_IN_MATCH` 或 `REJECTED`，但已发生部分成交的订单，旧逻辑无法恢复已确定的剩余仓位。
- 该场景会将本可核实的剩余仓位长期留在 `EXIT_PENDING` / `CONFLICT`，阻断后续保护重建。
- `UNKNOWN`、订单仍在执行、订单身份冲突、成交明细不完整等场景继续保持阻断，不重发 CLOSE。

### 本轮修改

1. `DualHedgeLocalProtectionService`
   - 对终态订单区分零成交、部分成交和全部成交。
   - 部分成交只在原始数量等于持久化目标数量、成交量大于零且小于目标数量时进入恢复。
   - 使用实际累计成交量核验成交账本，并按“原持仓数量 - 本订单累计成交数量”校验交易所剩余持仓。
   - 本地持仓与策略腿状态改为调用事务化的 `persistRecoveredPartialClose`，避免先更新持仓、后清除 pending 状态造成重复累计首次止盈成交量。
2. `DualHedgeOrderFactRecoveryService`
   - 重启恢复路径增加相同的终态部分成交核验。
   - 必须存在唯一方向持仓快照，且剩余数量精确匹配；存在 BOTH 模式非零敞口或重复方向快照时拒绝恢复。
   - 恢复后腿状态回到 OPEN，清除本次 CLOSE pending 信息，保留原开仓订单 ID/客户端订单 ID，不将 CLOSE 订单覆盖到开仓订单字段。
   - 不对该腿再次执行开仓持仓投影，避免用平仓订单的成交时间/数量覆盖原开仓事实。
3. `DualHedgeLegClosePersistenceService`
   - 新增事务化部分平仓持久化：更新本地持仓数量、累计首次止盈本地成交量、更新策略腿剩余数量、清除 pending CLOSE 信息，并设置保护待重建标志。
   - 只有全部写入成功才提交；重复恢复因 pending 身份已清除而无法再次累计同一笔成交。

### 测试源码

- `DualHedgeOrderFactRecoveryServiceTest.restoresCanceledPartialCloseToVerifiedRemainingOpenQuantity`
- `DualHedgeLegClosePersistenceServiceTest.persistsVerifiedPartialFirstProfitOnceAndClearsPendingIntentAtomically`

测试源码已提交，但本轮执行环境仍未具备项目要求的 JDK 25 / Maven，不能将测试标记为通过。需要在具备 JDK 25 的 CI 或开发环境运行对应测试类及完整模块测试。

### 安全边界

- 不接受 `UNKNOWN` 或仍处于 `NEW/PARTIALLY_FILLED` 的订单作为终态。
- 不按订单状态单独推断已平仓；必须同时满足订单身份、完整成交明细、交易所剩余持仓和本地持仓身份校验。
- 不新增数据库表或字段。
- LONG/SHORT 两腿继续独立恢复，另一腿状态不因本腿部分成交而被覆盖。


### 本轮提交与回读记录

- 生产代码提交：
  - `2c7ee5e22da3edcde372d6b5b400b62289f6f053`：新增部分平仓事务化持久化入口。
  - `bb2cd730d057c35c912b334f1d19122fd285a175`、`801bd9ea2c08c17c709276ddc0b3fbdf2662c901`、`e09ccba8d8c04b2287aee494d8340d32959cc8d7`、`701e81eaaf8c20d92430b82a36e21730b8e8327a`：重启恢复核验、跳过重复开仓投影、完整终态数量判断及保留原开仓订单身份。
  - `66ce53e9e4b27b518a1f2b33e91fd7ef53842899`、`8a815de802b37d08cd09c63e1bfa79d9122f7bee`、`238d902fd5dd2dfb1e5f3504eb78dd618b1d4183`、`f7287626b463e29c9de62262eb1894362309fdae`、`276792e0290c2d6c1b4ba8cfe002a2aa79ba07d4`：本地恢复分支、事务化落库、清理重复状态写入及 EXPIRED_IN_MATCH 处理。
  - `4b9e341984bef6028bea607e59b0f6c51019f0aa`、`6ae503680cd213e67d260502e9794a30f8fd2993`、`053b0be1d5c432088f6927495194fde0453a2025`：关闭状态兼容、共享持仓保护状态工具调用及部分平仓持久化身份门禁。
- 测试源码提交：
  - `b5accc63b3a2a1bed21b5d7d9fa34b877ec5d981`、`083003232c008a13b3a949955c5d86f98696de52`：覆盖终态部分平仓恢复及开仓订单身份不被覆盖。
  - `c037102712e3118615edb4e79a93070240c0bb50`：覆盖首次止盈成交累计只持久化一次、pending 清除后重复调用被拒绝。
- 本节文档前一提交：`d932b4157c62f8839891511625c646d1a602b32e`。
- 已对本轮代码、测试和文档提交执行 GitHub 文件回读；对应 commit combined status 均返回空 statuses（0 项），这不是 CI 通过证据。
- 最新验证状态：测试源码已补齐，JUnit/Maven 未执行；完整模块编译、集成测试、两腿同时运行时验证仍待执行。验证验收进度维持 58%。

- 最终兼容修订：`276792e0290c2d6c1b4ba8cfe002a2aa79ba07d4`，本地 CLOSE 恢复将 `EXPIRED_IN_MATCH` 与其他明确终态统一处理；完整成交仍按累计成交量和交易所空仓事实判定。
- 最终文档更新提交：`0acaac76c31cec26cb5a6a41bbd9fb9cd95b629f`；本条补充后的文档版本以当前分支回读为准。

- 部分平仓持久化测试的 Mockito 清理行为已补充为真实状态变更模拟，避免 mock 空实现导致断言误报；测试提交：`e5a1c2115d853e1d10ee2b5123135944e62f37b9`。


## 本轮实施：单腿关闭后的另一腿保护恢复验收补充（2026-12-04）

### 审查结论

沿 `DualHedgeProtectionLifecycleService.reconcile()` 检查一腿 CLOSED、另一腿 OPEN 的重启路径：

1. 轮次恢复器将 CLOSED/OPEN 映射为 `STATUS_CLOSING`，不会把整轮误标 CLOSED。
2. 已关闭腿必须具备 CLOSED 策略状态、本地零数量持仓、交易所该方向零敞口及无 pending 平仓事实，才被识别为终态。
3. 已关闭腿的保护清理独立执行，并且只有交易所方向确认为空仓才撤销其保护委托、封锁平仓 K 线。
4. `findVerifiedOpenRound()` 明确允许轮次处于 `STATUS_CLOSING`，但要求待恢复腿自身状态为 OPEN/PARTIALLY_FILLED；因此另一腿仍可独立重建硬止损与策略保护。
5. 两腿各自按 positionCycleKey 与 positionId 校验，不会将已关闭腿的保护迁移到另一腿。

### 新增测试源码

- `DualHedgeProtectionLifecycleServiceTest.restoresProtectionForOpenShortLegWhileLongLegRemainsClosed`
  - 构造 LONG 已关闭、SHORT 仍有持仓的轮次。
  - 验证 LONG 只执行保护清理。
  - 验证轮次仍为 CLOSING 时，SHORT 仍能安装硬止损和策略保护。
  - 验证不会为 LONG 已关闭的 positionId 安装新保护。

本轮未发现需要修改生产逻辑的缺陷，因此仅增加针对性回归测试，不为理论边界扩张生产代码。

### 验证状态

- 测试源码提交后已回读确认。
- 当前执行环境仍无法运行项目要求的 JDK 25/Maven；该测试及完整双开模块测试尚未执行。
- 代码实施进度保持 82%；验证验收进度保持 58%。

- 测试夹具补充：明确 stub `TradeExecutionApplicationService.requireCredential(3L)`，使保护重建路径使用有效 TESTNET 凭证；提交：`3300d67031c56931532fb294c1543989763e2497`。


## 本轮实施：关闭腿保护清理失败隔离、重试与交易租约审查（2026-12-04）

### 审查结论

沿 `DualHedgeProtectionLifecycleService.reconcile()` 和 `reconcileClosedLegProtectionCleanup()` 核对清理失败后的控制流：

1. 已关闭腿保护清理失败时，清理方法只记录失败并保留 `recoveryRequired/unsafeRecovery`，不会将该腿标记为清理完成。
2. 每次 5 秒调度重新查询 `findClosedProtectionCleanupPendingAllLegs()`，因此失败项目会再次尝试；取消活动保护单失败时，不会继续取消孤儿保护单，也不会解除清理阻断。
3. 清理循环结束后仍会独立遍历 `findUnclosedDualLegs()`。单腿清理失败不会中断另一条 OPEN/PARTIALLY_FILLED 腿的交易所保护重建。
4. 交易租约由实例、凭证、交易对维度共享。清理与存活腿保护恢复均使用同一实例租约，不应在某一腿清理失败时释放；否则可能在孤儿保护单仍存在时让其他实例取得该交易对租约。
5. 当另一腿仍开放时租约持续续期是必要的交易所有权；当只剩关闭腿清理未完成时，清理任务继续续期会形成安全占用，直到清理成功。不能为了缩短占用而提前释放，否则会破坏未完成保护清理的互斥边界。该占用是待解决保护清理的安全门禁，不是无条件的资源泄漏。

### 新增测试源码

- `DualHedgeProtectionLifecycleServiceTest.closedLegProtectionCleanupFailureDoesNotBlockSurvivingLegAndRetries`
  - 模拟 LONG 保护单清理失败。
  - 连续执行两轮 reconcile，验证失败清理会被重试。
  - 验证不会继续取消孤儿保护单，也不会将关闭腿清理标记为完成。
  - 验证 SHORT 仍成功安装硬止损和策略保护。
  - 验证两轮调度中清理和存活腿均续租，且不会提前释放交易租约。

本轮未发现生产代码缺陷，因此不修改生产逻辑。交易租约在清理未完成期间保持占用属于安全策略；如果后续需要调整，必须先设计不允许其他实例抢占、且不破坏同实例存活腿交易权限的替代机制。

### 验证状态

- 测试源码已提交并回读确认。
- JDK 25/Maven仍不可用，测试源码尚未执行。
- 代码实施进度保持 82%；验证验收进度保持 58%。


## 本轮实施：双开轮次 CLOSED 与保护清理完成状态解耦审查（2026-12-04）

### 审查结论

确认双开轮次的 `CLOSED` 表示两腿敞口已由持仓/订单事实确认关闭，不等同于保护委托清理和恢复门禁均已完成：

1. `DualHedgeLegClosePersistenceService.persistRecoveredClosed()` 在事务内先将对应腿轮次状态推进为 `LEG_CLOSED`，`StrategyHedgeRoundService.markLegClosed()` 在两腿均关闭时将轮次标记为 `STATUS_CLOSED`，随后将策略持仓状态置为 `CLOSED` 且保留 `recoveryRequired/unsafeRecovery=true`，等待 K 线封锁及保护委托清理。
2. `DualHedgeOrderFactRecoveryService.hasPersistedClosedLeg()` 允许在轮次腿已确认 `LEG_CLOSED` 时识别仍带恢复标志的关闭腿；两腿均核实关闭后，`updateRoundStatus()` 可将轮次推进为 `CLOSED`。因此轮次 CLOSED 确实可能早于保护清理完成。
3. 该状态分离目前有独立恢复路径：`StrategyPositionStateService.findClosedProtectionCleanupPendingAllLegs()` 会继续扫描 CLOSED 且数量归零、恢复标志未清除的腿；`DualHedgeProtectionLifecycleService.reconcileClosedLegProtectionCleanup()` 接受轮次 `CLOSING/CLOSED`，清理成功后才清除恢复标志。
4. 新轮次派发不会因轮次 CLOSED 而绕过清理门禁：`DualHedgeSignalDispatchService.hasUnresolvedPositionState()` 和 `StrategyHedgeRoundExecutionService.hasUnresolvedPositionState()` 均把 CLOSED 但恢复标志仍为 true 的腿视为未解决状态；信号保留在 SIGNAL_READY，不会进入 tryBeginOpening 或容量预留/下单。
5. `persistOpenLegState()` 还会拒绝复用仍带恢复标志的上一持仓周期，形成订单派发前与持仓投影阶段的双重保护。

结论：轮次 CLOSED 是“敞口终态”，持仓状态的恢复标志是“保护清理终态”。两者不应强行合并为同一状态。本轮未发现生产逻辑缺陷，不修改生产代码，也不把轮次 CLOSED 改回 CLOSING；否则会混淆已平仓事实与尚未完成的清理任务。

### 新增测试覆盖

- `DualHedgeSignalDispatchServiceTest.keepsSignalReadyWhenClosedPositionStillRequiresRecovery`：扩展为 LONG、SHORT 两腿均 CLOSED、数量归零但恢复标志仍为 true；验证不会取得开仓执行权或派发订单。
- `StrategyHedgeRoundExecutionServiceTest.blocksOrderDispatchWhenClosedPositionStillRequiresRecovery`：扩展为两腿均待清理；验证不会进入双腿开仓下单路径。

### 验证状态

- 两个测试文件已提交，后续回读确认。
- JDK 25/Maven仍不可用，测试源码尚未执行。
- 代码实施进度保持 82%；验证验收进度保持 58%。


## 本轮实施：保护清理与新周期开仓竞态审查（2026-12-04）

### 审查结论

本轮沿 `DualHedgeProtectionLifecycleService.reconcileClosedLegProtectionCleanup()`、`ProtectionOrderService.cancelActiveProtectionOrders()`、`cancelOrphanProtectionOrders()`、`StrategyPositionStateService.updateClosedProtectionCleanup()` 及开仓入口复核。

未发现需要修改生产逻辑的竞态缺陷，依据如下：

1. 旧周期恢复阻断在保护清理完成前保持为 true。清理顺序是：核实交易所对应方向空仓 → 撤销当前 positionId/positionCycleKey 的活动保护单 → 清理指定方向的孤儿 QFTP → 持久化封锁平仓 K 线 → 重新读取持仓状态并校验 id/version/positionId/cycle/pending facts → 最后清除 recoveryRequired/unsafeRecovery。
2. 新周期开仓入口在 `DualHedgeSignalDispatchService` 和 `StrategyHedgeRoundExecutionService` 均检查持仓状态恢复标志。旧周期恢复标志未清除时，不会进入开仓执行权获取、容量预留或下单。
3. `StrategyEntryGuardService.blockClosedCandle()` 通过 Mapper 写入数据库，不是进程内存标记。封锁写入失败会抛出异常并进入清理失败分支，恢复标志不会被清除；进程重启后仍可由独立扫描任务重试。
4. 交易租约服务的契约为 TRADE 按账户+交易对互斥；清理流程持有该交易租约，跨实例/节点不能在同一账户交易对同时取得交易权限。清理完成后才解除持仓状态恢复阻断。
5. 清理前后使用持仓状态 `id/version/positionId/positionCycleKey` 再校验，最终 `save()` 使用 MyBatis 乐观锁更新。并发恢复任务若基于旧版本提交，不会覆盖较新的持仓周期事实；失败会保留阻断并等待下一轮扫描。
6. 当前周期保护委托按 positionId 和 positionCycleKey 精确选择；孤儿首止盈单额外要求交易所该方向空仓且无未决开仓订单，避免把仍可能生效的新开仓保护错误清理。

### 测试修正与补充

发现生命周期测试未跟上生产实现的状态持久化接口：旧测试仍验证 `save()`，而当前生产代码调用 `updateClosedProtectionCleanup()`。修正测试 Mock 行为并验证实际顺序：

- 单腿关闭清理：活动保护单撤销、孤儿保护单清理、平仓 K 线封锁、更新恢复标志，按顺序发生。
- 双腿均关闭：LONG 清理与恢复位更新完成后，再处理 SHORT；两腿各自按同样顺序完成。
- 新增 `keepsClosedLegRecoveryBlockedWhenCandleFencePersistenceFails`：平仓 K 线封锁持久化失败时，不调用 `updateClosedProtectionCleanup(..., true)`，恢复标志保持 true。

### 验证状态

- 未修改生产代码、数据库结构或策略行为。
- 测试源码已提交并从远程回读；JDK 25/Maven不可用，尚未实际运行测试。
- 代码实施进度保持 82%；验证验收进度保持 58%。


## 本轮实施：双开关闭腿交易所条件保护单全量核验（2026-12-04）

### 发现的问题

`prepareEntryProtectionCleanup()` 在开仓前会读取交易所当前交易对全部活动条件保护单，并将本地账本无法匹配的系统前缀委托视为未解决状态；但双开关闭腿使用的 `cancelActiveProtectionOrders(credentialId, positionId, cycleKey, live)` 之前只查询本地 positionId/cycleKey 关联记录。若交易所仍有系统保护单而本地账本缺失对应行，该关闭腿路径无法据此证明交易所保护委托已清空。

### 最小修复

在原本地保护单逐条撤销和精确终态核验完成后，LIVE 路径追加一次交易所活动条件保护单快照核验：

1. 从 positionId 读取本地持仓，校验 credentialId、symbol 和 LONG/SHORT 方向身份；缺少持仓身份时 fail-closed。
2. 调用现有 `gateway.queryProtectionOrders(credential, symbol)`；查询异常或返回 null 不视为清理完成。
3. 对交易所快照校验交易对身份。
4. 若快照仍匹配本周期本地保护记录，或属于本系统 `QHARD/QFTP/QSTEP/QSTOP/QSYM` 前缀且方向与关闭腿相同，则保持清理失败及恢复阻断。
5. 对方向明确为另一条腿的系统保护单不做处理，避免关闭 LONG 时误阻断/撤销仍开放的 SHORT；方向缺失或 BOTH 的系统保护单按归属不明处理并阻断。
6. 不撤销无法证明归属的委托，不改变人工条件单；只增加核验，不引入额外撤单动作。PAPER 路径不访问交易所。

### 测试

新增：
- `closedLegCleanupBlocksWhenUnownedSystemProtectionRemainsOnSameExchangeSide`：本地账本没有记录，但交易所仍有同方向 QHARD 系统委托时，关闭腿清理返回 false。
- `closedLegCleanupDoesNotBlockOnOtherHedgeLegSystemProtection`：关闭 LONG 时，交易所仍有明确属于 SHORT 的 QHARD 委托，不阻断 LONG 清理。

测试夹具默认返回空交易所保护列表，个别场景可覆盖精确快照。

### 影响范围与验证

- 生产仅修改 `ProtectionOrderService.cancelActiveProtectionOrders()`；复用现有网关查询端口及系统委托前缀识别，不新增接口、数据库表或字段。
- 不执行未知委托的自动撤销，避免误操作其他策略或人工订单。
- 测试源码已提交并待远程回读；当前环境 JDK 25/Maven 不可用，未执行编译和测试。
- 代码实施进度按本次新增生产门禁计入小幅增加；验证验收进度不变。


### 当前进度快照

- 代码实施：83%（本轮补齐关闭腿交易所条件单快照核验及针对性测试源码）。
- 验证验收：58%（尚未在 JDK 25/Maven 环境执行测试；GitHub 状态列表为空，不计作通过）。


## 本轮实施：交易对级旧状态清理及孤儿首止盈顺序核验（2026-12-04）

### 发现的问题

1. `cancelActiveProtectionOrdersForSymbol(credentialId, symbol, live)` 原先只读取本地 HARD_STOP/LOCAL_STOP/SYMBOL_STOP/FIRST_TP/STEP_TP 记录，不包含 `EXCHANGE_CONDITIONAL`，也不查询交易所活动 Algo 条件单。因此本地账本清空不代表交易所条件保护单清空。
2. 双开关闭腿恢复原先先调用 `cancelActiveProtectionOrders(positionId, cycleKey)`，再调用 `cancelOrphanProtectionOrders(symbol, side)`。前者新增交易所侧核验后，会将尚未清理的 QFTP 孤儿委托识别为同方向未归属系统委托并阻断；后面的孤儿清理根本无法执行，形成调用顺序冲突。

### 最小修复

- 交易对级清理将本地查询范围扩展至 `EXCHANGE_CONDITIONAL`。
- LIVE 路径先查询指定 symbol 的活动 Algo 列表：
  - 必须返回完整非 null 列表，快照交易对必须与请求一致。
  - 只对 clientAlgoId/algoId 能唯一匹配本地条件单账本的委托调用现有 `cancelProtected`。
  - 本地无匹配且属于 QHARD/QFTP/QSTEP/QSTOP/QSYM 系统前缀的委托，保持恢复阻断，不自动撤销。
  - 非系统/人工委托不撤销。
- 清理本地记录后再次查询交易所活动 Algo 列表；仍有系统前缀委托、查询不完整或快照身份异常均返回失败。
- 双开关闭腿恢复改为先执行 `cancelOrphanProtectionOrders(credentialId, symbol, leg)`，再执行本地持仓周期清理。这样只有已满足孤儿首止盈清理条件的 QFTP 会先被精确撤销；未满足条件、未知归属或其他系统类型的委托仍会被后续周期级交易所核验阻断。
- 不改变孤儿清理自身的安全条件：必须是 QFTP、TAKE_PROFIT_MARKET、方向和数量有效、交易所对应方向空仓，且没有未决开仓订单。

### 测试

`ProtectionOrderServiceTest` 新增：
- `symbolScopedCleanupBlocksWhenUnownedExchangeAlgoProtectionRemains`：未登记 QSTOP 仍活动时，交易对级清理失败且不撤单。
- `symbolScopedCleanupIgnoresUnrelatedManualAlgoProtection`：人工 Algo 委托不撤销，且不阻断系统清理。

`DualHedgeProtectionLifecycleServiceTest` 调整已有严格顺序断言：
- 孤儿首止盈清理必须先于当前 positionId/cycleKey 条件单全量核验。
- 孤儿清理失败时，不继续当前周期清理，也不解除恢复标志。
- 存活的另一条腿保护恢复仍独立执行。

### 影响范围与验证

- 生产修改：`ProtectionOrderService`、`DualHedgeProtectionLifecycleService`。
- 测试修改：`ProtectionOrderServiceTest`、`DualHedgeProtectionLifecycleServiceTest`。
- 未新增数据库结构、网关接口或自动撤销未知委托的逻辑。
- 代码实施进度：84%；验证验收：58%。
- 当前环境 JDK 25/Maven 不可用，未执行编译和测试；GitHub Combined Status 为空不代表CI通过。


## 本轮实施：孤儿首止盈未满足安全条件时保持恢复阻断（2026-12-04）

### 审查结论

Binance `queryPositions()` 适配器在 V3 返回空记录时会交叉查询 V2；V3/V2 查询错误、响应记录缺字段或交易对越界均抛出异常。因此当前 Binance 实现不会把传输失败直接转换成空仓。本轮不修改该查询适配器。

但 `cancelOrphanProtectionOrders()` 存在状态语义缺陷：对已识别的 QFTP 孤儿首止盈单，若方向、数量、交易所空仓或未决开仓订单检查未通过，原逻辑使用 `continue` 跳过，最终仍可能返回 true。调用方会把“该候选单尚未安全清理”误解为“孤儿清理阶段完成”。

### 最小修复

- 非 QFTP 的本地保护记录继续由其他保护清理流程负责，不在此方法中扩大清理范围。
- 已识别 QFTP 前缀的记录必须同时满足：
  - `EXCHANGE_CONDITIONAL`；
  - `TAKE_PROFIT_MARKET`；
  - LONG/SHORT 有效方向；
  - 数量为正；
  - 交易所该方向已确认空仓；
  - 不存在同方向未决开仓订单。
- 任一条件不满足，直接返回 false，保持恢复阻断，不再静默跳过。
- 对缺少 clientOrderId、但账本类型为 EXCHANGE_CONDITIONAL 且订单类型为 TAKE_PROFIT_MARKET 的记录，按归属不明处理并阻断。
- 持仓快照交易对匹配后，只接受 LONG/SHORT/BOTH 三种已知方向；未知方向不再被忽略。
- 不改变正常 QFTP 的撤单方式，不新增未知委托自动撤单逻辑。

### 测试

`ProtectionOrderServiceTest` 新增：
- `orphanFirstTakeProfitRemainsBlockedWhileExchangePositionIsOpen`：交易所仍有 LONG 敞口时，不查询开仓订单、不撤销 QFTP，并返回 false。
- `orphanFirstTakeProfitWithUnknownDirectionRemainsBlocked`：本地 QFTP 方向为 BOTH 时拒绝清理。

测试夹具注入 `QuantOrderMapper` mock，避免新增测试依赖 Spring 容器自动注入。

### 进度与验证

- 本轮生产修改：`ProtectionOrderService.cancelOrphanProtectionOrders()` 与交易所持仓快照方向校验。
- 测试源码新增两个未决安全条件场景。
- 代码实施：85%；验证验收：58%。
- JDK 25/Maven 当前不可用，未执行编译和JUnit；远程状态为空不视为CI通过。


### 方向范围补充

复核发现，按 LONG/SHORT 调用时，孤儿记录查询原先只精确筛选对应方向，可能漏掉 positionSide=BOTH 或 NULL 的 QFTP 本地记录。现已将这两类方向不明确记录一并纳入当前方向清理门禁；进入候选后会因方向无法证明而返回 false，不会自动撤销。对应测试改为从 LONG 方向调用并验证 BOTH 记录阻断。


## 本轮实施：发现交易所存在但本地账本缺失的孤儿 QFTP（2026-12-04）

### 问题与调用链

- `cancelOrphanProtectionOrders()` 原先只遍历本地 `position_id IS NULL` 的活动保护记录。
- 如果本地 QFTP 账本记录已经缺失、但 Binance 仍有活动 QFTP Algo 委托，该方法会因本地查询为空而返回 true。
- 双开关闭腿生命周期随后还会调用 `cancelActiveProtectionOrders(positionId, cycleKey)`，该后续步骤会发现同方向未登记系统委托并阻断；但孤儿清理方法自身并未形成完整的交易所事实屏障。

### 修复

- LIVE 模式下，本地孤儿记录处理后，追加调用现有 `gateway.queryProtectionOrders(credential, symbol)`；symbol 为空时使用网关支持的账户范围查询。
- 查询结果为 null、记录缺少交易对或交易对越界，均返回 false。
- 只检查 QFTP 前缀的活动 Algo 委托，不撤销本地无账本归属的交易所委托。
- 方向与请求范围相同或交易所方向为 BOTH/空值/未知值时，返回 false，保持恢复阻断。
- 明确属于另一条 LONG/SHORT 对冲腿的 QFTP 不阻断当前方向清理。
- 不依赖返回快照的状态字段过滤活动委托，因为 Binance 适配器调用的是 `currentAllAlgoOpenOrders`，其返回集合本身就是活动委托集合。
- 继续由现有持仓周期级清理处理已登记订单；本轮不扩大孤儿方法的撤单权限。

### 测试

`ProtectionOrderServiceTest` 新增：
- `orphanCleanupBlocksWhenExchangeQftpHasNoLocalLedgerRecord`：本地账本为空但交易所存在同方向 QFTP 时返回 false，不撤单。
- `orphanCleanupDoesNotBlockOnOtherHedgeLegExchangeQftp`：明确属于另一对冲腿的 QFTP 不阻断当前腿。
- `orphanCleanupBlocksExchangeQftpWithUnknownPositionSide`：BOTH 方向委托阻断当前腿。

### 进度与验证

- 代码实施：86%；验证验收：58%。
- 测试源码已补充，尚未执行 Maven/JUnit；当前环境仍缺 JDK 25 与 Maven。
- GitHub Combined Status 为空不代表CI通过。


## 本轮审查：本地 QFTP 记录存在但交易所活动列表缺失时的终态核验（2026-12-04）

### 核查路径

检查 `cancelOrphanProtectionOrders()` → `cancelProtected()` → `persistVerifiedCancelledProtection()` → `readProtectionSnapshot()` → Binance `queryProtectionOrderUnshared()` → `queryProtectionOrderHistory()`。

### 结论

当前路径采取失败关闭，不会把活动列表缺单直接当作撤单成功：

1. 撤单后必须按原 Algo ID/clientAlgoId 精确查询；Binance 精确查询返回订单不存在（-2013）时，转查 Algo 历史，而不是直接返回“已撤销”。
2. 精确历史命中时，仍按实际状态和身份核验：
   - CANCELED/EXPIRED/REJECTED 且执行量明确为零，才可能通过 `persistVerifiedCancelledProtection`。
   - FINISHED 或存在 actualOrderId 时转成交子订单核验；触发终态不会被当作撤单终态。
   - 子订单查询缺失、非终态、成交数量不完整或身份不一致，均保持阻断。
3. 历史查询分页通过递归切分饱和时间窗，直到每个窗口完整；单毫秒窗口仍达到分页上限时标记不完整，不能据此证明缺失。
4. 历史未命中只有在本地意图创建时间位于 Binance 三天可证明窗口内、且历史分页完整时，才抛出 `ProtectionOrderAbsentException`。超出窗口或创建时间未知时返回未知，不释放保护清理门禁。
5. 当前 `cancelProtected()` 对精确查询/历史核验异常采取保留 UNKNOWN 派发占用的方式；孤儿清理返回 false，不会静默把本地账本状态改成已撤销。
6. `markProvenMissingProtection()` 还要求无创建/撤单活动票据、无成交量、无保护子订单，并以本地状态和 Algo ID 做条件更新。它不允许绕过未决派发票据。

### 测试覆盖

Binance 适配器已有测试覆盖：
- 仅在三天历史窗口内证明 Algo 不存在；
- 历史分页饱和时递归切分；
- 单毫秒窗口仍饱和时拒绝判定完整；
- 订单历史查询的完整性边界。

本轮未发现需要修改生产代码的缺陷，因此不新增重复逻辑或改变未知状态处理。当前保护撤单路径的 fail-closed 行为保留。

### 进度

- 代码实施：86%（本轮审查未修改生产代码）。
- 验证验收：58%（已有测试源码尚未在本环境运行；JDK 25/Maven不可用）。


## 本轮审查：QFTP 触发、终态部分成交与双开周期归属（2026-12-04）

### 核查范围

- `ProtectionOrderService.persistVerifiedTriggeredProtection()`：Algo FINISHED 到实际子订单的身份和成交核验。
- `ProtectionOrderJournalService.bindChild()`：Algo→子订单的唯一绑定、持仓周期归属及不可变成交角色。
- `ProtectionOrderJournalService.priorProtectionExecutedAfter()`：旧保护单成交是否能解释新 Algo 数量减少。
- `DualHedgeProtectionCycleCloseVerifier.verifyProtectionChildExecution()` 和 `verifyProtectionCycleClose()`：双开策略对保护成交的独立交易账本核验。
- `ProtectionOrderServiceTest`、`ProtectionOrderJournalServiceTest`、`DualHedgeProtectionCycleCloseVerifierTest`：对应测试覆盖。

### 核查结论

1. Algo FINISHED 不会直接被当作撤单完成。必须存在精确 actualOrderId，并查询到对应 MARKET 子订单；Algo ID、clientAlgoId、symbol、方向、positionSide、订单类型、原始数量、成交数量均需匹配。
2. 子订单仍为 NEW/PARTIALLY_FILLED 时，不会把它当作可恢复终态。保护服务保留 UNKNOWN 派发门禁，调用方不能沿用撤单前持仓快照继续创建替代保护。
3. 子订单为 FILLED 且足额成交，或 CANCELED/EXPIRED/REJECTED 且有严格大于零、小于原始数量的终态部分成交，才会持久化 FINISHED/PARTIALLY_FILLED。终态部分成交保留真实 executedQuantity，不按原始委托量计成交。
4. `bindChild()` 在事务中将唯一子订单绑定到保护单，并冻结 credential、strategy、instance、positionId、positionCycleKey、symbol、positionSide 等来源。冲突会回滚，不允许仅凭交易所子订单存在就把成交归给当前持仓周期。
5. 新 Algo 数量小于本地原始保护数量时，`priorProtectionExecutedAfter()`只累计同 credential、positionId、positionCycleKey、symbol、positionSide 的其他保护单；子订单必须唯一、创建时间晚于当前 Algo 创建时间、成交量与父保护单记录一致，且订单状态为完整成交或终态部分成交。旧周期或人工平仓不会用于解释数量差。
6. 双开策略 verifier 会再按交易账本核验实际子订单成交方向、positionSide 和 executedQuantity；周期平仓核验同时校验策略实例归属、保护子订单唯一性、交易所订单事实及交易账本。
7. 交易所子订单已部分成交但仍活动时，保护成交日志可以记录已观察到的事实，但派发门禁不释放；待子订单达到终态并完成账本核验后才继续恢复。这避免持仓快照尚未同步时提前重建保护。

### 已有测试证据

- `cancelRaceWithTerminalPartialProtectionFillPersistsPartialFillBeforeReleasingTicket`：终态部分成交先持久化，再确认派发票据。
- `cancelRaceWithNonTerminalProtectionChildKeepsDispatchTicketUnknown`：子订单仍活动时保持 UNKNOWN。
- `priorHedgeTerminalProtectionFillContributesToReducedAlgoQuantity`：前一保护单的终态部分成交可以解释新 Algo 数量减少。
- `legacyHedgeProtectionChildWithSyntheticReduceOnlyStillCountsVerifiedFill`：兼容旧账本记录，但仍要求方向和成交事实吻合。
- `acceptsMixedActiveCloseAndProtectionFillsWhenCycleTotalMatches`：保护成交与策略平仓成交合计匹配时才通过周期核验。
- `rejectsMissingProtectionChildOrder`、`rejectsUnknownActiveCloseExecutionInsteadOfCountingItsFill`：缺少子订单或执行状态未知时拒绝周期完成。

### 结论与进度

本轮未发现需要修改的生产逻辑缺陷；现有链路对部分成交、持仓同步延迟和跨周期归属均采取失败关闭。本轮仅更新审查记录，不将已有测试源码计为已执行验证。

- 代码实施：86%（本轮未修改生产代码）。
- 验证验收：58%（测试源码仍未在本环境运行；JDK 25/Maven不可用）。


## 本轮审查：双开本地持仓同步的方向歧义防护（2026-12-04）

### 发现

DualHedgeLocalProtectionService.findPositionQuantity() 原先只筛选目标 LONG/SHORT 方向的非零快照。若账户意外切换为单向持仓模式，或交易所返回非零 BOTH 快照，该方法会忽略 BOTH 敞口并返回目标腿数量为零。该零值随后可能进入平仓/部分平仓恢复分支，属于不安全的持仓事实解释。

### 修复

- 目标交易对快照字段缺失（symbol、side、quantity）时拒绝继续。
- 只接受 LONG、SHORT、BOTH 三种方向；未知方向阻断。
- BOTH 方向存在非零敞口时阻断，不将其折算为 LONG/SHORT。
- 对目标腿统计快照记录时包含零数量行，重复方向记录仍然阻断。
- BOTH 零数量行不构成敞口，忽略；未返回目标腿行时仍按零数量处理，但后续关闭验证必须通过本周期成交账本与保护清理核验。

### 测试源码

- rejectsNonZeroOneWayPositionWhenReconcilingDualLegQuantity：非零 BOTH 敞口不能被解释为目标腿空仓。
- rejectsUnknownPositionSideWhenReconcilingDualLegQuantity：未知方向快照不能参与持仓数量收敛。
- returnsOnlyTheRequestedHedgeLegQuantity：LONG/SHORT 数量分别独立读取。

### 影响范围与验证

仅修改双开本地保护服务的持仓快照解释及其单元测试；不修改普通 kline_slope_rate、双开订单派发、交易所撤单、数据库结构或持仓投影结构。测试源码已增加，但尚未执行 Maven/JUnit；当前环境缺少 JDK 25 和 Maven。

- 代码实施：87%。
- 验证验收：58%。

测试夹具复核补充：依据 ExchangeGateway.PositionSnapshot 的实际 12 字段构造器修正新增快照测试参数，避免测试源码与记录类型签名不一致。该修正已提交，仍待 JDK 25/Maven 环境实际编译执行。


## 本轮审查：交易所外部部分减仓的本地双投影原子性（2026-12-04）

### 发现

DualHedgeLocalProtectionService.reconcileExchangePositionChange() 在确认外部部分减仓后，先调用 positionMapper.updateById(position)，再独立调用 stateService.save(state)。两次写入没有共同的事务边界，且原代码忽略持仓投影 updateById 的影响行数。进程若在两次写入之间退出，或持仓更新未命中，quant_position 与 quant_strategy_position_state 会分离。

### 修复

- 将已核验的外部部分减仓持久化集中到 DualHedgeLegClosePersistenceService.persistVerifiedExchangePartialPosition()。
- 在一个 Spring 事务中校验实例、轮次、持仓 ID、交易对、方向和快照剩余数量。
- 先更新 quant_position，并要求影响行数为 1；随后更新策略腿数量及恢复/保护标志。
- 任何持仓投影更新失败都会抛异常，事务回滚，不继续保存策略状态。
- 调用方仅在保护单撤销成功、成交账本核验通过后调用原子持久化方法。

### 测试源码

新增成功同步、方向不匹配拒绝、持仓投影更新失败不保存策略状态三个测试。

### 验证限制

测试源码尚未执行；JDK 25/Maven不可用。事务是否覆盖两个 Mapper 的实际数据库连接，仍需 MySQL 集成测试验证。本轮不增加数据库表或字段。

- 代码实施：88%。
- 验证验收：58%。


## 本轮审查：本地持仓投影并发覆盖防护（2026-12-04）

### 发现

QuantStrategyPositionState 使用 @Version 并由 StrategyPositionStateService.save() 检查 updateById 影响行数，乐观锁冲突会抛 StateConflictException；但 QuantPosition 没有版本字段。前一轮原子事务虽然解决两表之间的中断窗口，仍使用无条件 updateById，可能覆盖并发交易所对账/保护更新刚写入的持仓数量或快照。

### 修复

- QuantPositionMapper 新增 updateVerifiedPartialPosition 条件更新。
- WHERE 同时约束 id、credential_id、symbol、position_side、原 quantity 和原 updated_at。
- 只有影响行数为 1 才继续更新策略状态；0 行表示本地持仓已变化，抛异常并由事务回滚，等待下一轮重新对账。
- 保留 QuantStrategyPositionState 的 @Version 乐观锁；两个层次分别防止持仓投影覆盖与策略状态覆盖。
- 不新增数据库字段或表。

### 验证限制

Maven/JUnit 和数据库并发集成测试尚未执行；需在 JDK 25 + MySQL 环境验证注解 SQL、事务回滚及并发更新只允许一个写入者成功。

- 代码实施：89%。
- 验证验收：58%。


## 本轮续审：双开整腿及恢复平仓的持仓 CAS（2026-12-04）

继续沿双开持仓写入入口检查，发现 `persistClosed`、`persistRecoveredClosed`、`persistRecoveredPartialClose` 仍使用无条件 `QuantPositionMapper.updateById`。这些路径虽然核验了订单/成交和持仓身份，但并发对账期间仍可能覆盖较新的本地数量。

已在 `QuantPositionMapper` 增加 `updatePositionQuantityIfUnchanged`，以持仓主键、凭证、交易对、方向、原数量和原更新时间作为条件，只更新数量及更新时间。三条整腿/恢复路径均改用该条件更新；条件不匹配或更新时间缺失时抛异常，事务回滚，不推进轮次或策略状态。外部部分减仓路径继续使用包含交易所快照字段的 CAS 更新。

测试源码更新：整腿关闭、首次止盈部分平仓恢复、CAS失败门禁均改为验证条件更新；测试持仓fixture补充非空更新时间。修正此前外部部分减仓测试中引用未定义 `expectedUpdatedAt` 的源码问题，改为直接断言fixture原始更新时间。

未新增表或字段。Maven/JUnit与MySQL并发集成测试尚未执行，不能将其标记为通过。

- 代码实施：90%。
- 验证验收：58%。


## 本轮续审：交易所持仓对账写入统一 CAS（2026-12-04）

### 发现

`TradingReconciliationService.syncPositions()`仍通过 `positionMapper.updateById()`直接覆盖已有 `quant_position`，包括非零持仓快照和快照确认空仓两条路径。空仓路径还会在持仓更新后无条件调用 `markClosedByPositionId()`；若持仓写入失败或并发状态已变化，可能错误推进策略腿关闭状态。

### 修复

- `QuantPositionMapper` 新增 `updateExchangeSnapshotIfUnchanged`，按持仓身份、原数量、原更新时间 CAS 更新交易所完整持仓快照字段。
- 新增 `markExchangePositionFlatIfUnchanged`，按相同身份及旧值条件归零数量、未实现盈亏。
- CAS条件使用MySQL空值安全比较 `updated_at <=> expectedUpdatedAt`，兼容历史记录更新时间为空的情况。
- 非零快照新增记录时检查insert影响行数；已有记录CAS失败则抛异常，回滚当前快照事务。
- 空仓快照只有CAS成功后才调用 `markClosedByPositionId`；CAS失败直接中止，不会错误关闭策略状态。
- `TradingReconciliationService.syncPositions()`不再直接调用 `positionMapper.updateById()`。

### 测试源码

更新 `TradingReconciliationTransactionTest`：已有持仓快照验证CAS字段；确认空仓测试验证CAS更新；新增CAS失败不关闭策略状态的测试。

### 验证限制

Maven/JUnit和MySQL并发集成测试尚未执行。当前已有账户锁、快照代次与跨节点快照Fence；本次CAS补足与双开本地持久化写入之间的数据库行级并发边界。

- 代码实施：91%。
- 验证验收：58%。


## 本轮续审：双开本地首次止盈数量同步 CAS（2026-12-04）

### 发现

继续检查所有持仓写入入口时，发现 `DualHedgeLocalProtectionService.positionStateServiceSavePosition()` 在本地保护器确认首次止盈成交数量后，仍先调用 `stateService.save()`，再无条件执行 `positionMapper.updateById(position)`。这条路径绕过此前为双开持仓建立的 CAS，并且两张表不是同一事务，可能在并发对账时覆盖更新或出现投影分离。

### 修复

- 在 `DualHedgeLegClosePersistenceService` 增加事务化 `persistVerifiedExchangePositionQuantity`。
- 校验实例、轮次、凭证、交易对、腿方向、持仓周期、OPEN状态、无待处理订单事实及数量递减关系。
- 使用 `updatePositionQuantityIfUnchanged` 对本地持仓执行行级 CAS；更新时间允许为空时仍按空值安全条件匹配。
- CAS成功后，在同一事务中更新策略腿剩余数量、恢复标志和保护就绪状态，并清除已确认的pending事实。
- 本地保护器改为调用事务持久化服务，不再直接写 `quant_position`。

### 测试源码

新增首次止盈数量同步成功和CAS失败测试，验证持仓投影与策略状态同事务提交，CAS失败不触碰策略状态。

### 验证限制

JUnit/Maven仍未执行；MySQL事务与并发集成测试待环境验证。

- 代码实施：92%。
- 验证验收：58%。


## 本轮审查：开仓接受、成交分配与策略持仓投影恢复链路（2026-12-04）

### 审查范围

沿开仓订单派发继续检查 `ExecutionRecordService`、`UnifiedTradeExecutionService`、`StrategyOrderAcceptanceJournal`、`LiveOrderDispatcher`、`StrategyFillAllocationService`、`StrategyPositionProjectionService`、`StrategyFillReplayService` 和 `ExecutionRecoveryService`。

### 核验结论

1. **订单接受不是持仓创建。** 统一执行先持久化 PENDING 执行记录，再发出交易所请求。交易所接受后，`StrategyOrderAcceptanceJournal.persist()` 在一个 Spring 事务中写入订单账本和不可变策略订单意图；该事务失败时不会把订单接受事实伪装为本地成功。
2. **调度票据不会因本地落账失败而提前释放。** `LiveOrderDispatcher.acknowledged()` 只有在订单账本与订单来源记录已持久化后才执行；失败时事务回滚并保留派发阻断。执行流程异常路径将已尝试但结果不确定的请求标记 UNKNOWN，不允许按未发送释放。
3. **成交分配具备唯一键和不可变事实核验。** `StrategyFillAllocationService.allocate()` 按交易所 tradeId 写入分账；并发重复键只有在既有分账事实完全一致时才接受，否则隔离冲突。
4. **成交分配和策略库存投影采用可恢复的分阶段提交。** 分账先持久化；投影尚未READY时保留已分配事实并抛出 ProjectionPendingException，后续重放可再次进入投影。投影本身通过 TransactionTemplate 在单个事务中锁定实例库存、校验不可变订单意图、写入成交事件、更新库存CAS、同步Runtime持仓投影并推进游标。任何不变量失败均回滚该投影事务。
5. **重复成交重放不重复增加库存。** 投影按 credential+symbol+tradeId 检查已有不可变成交；完全一致的重复事实只验证游标并按需校准Runtime投影，不再次应用成交数量。
6. **历史恢复不猜测策略归属。** `StrategyFillReplayService` 要求订单、实例、策略和不可变来源意图一致；缺少来源或事实冲突的成交进入隔离，不从账户聚合持仓反推策略归属。
7. **执行结果恢复不把 ACCEPTED/UNKNOWN 当成交。** `ExecutionRecoveryService` 查询精确订单及历史事实，部分成交且订单仍未终结时保持阻断；缺少完整历史不能证明订单不存在。

### 生产改动判断

本轮未发现需要通过新增 `quant_position` INSERT 或把远程交易所调用纳入数据库事务来修复的生产缺陷。交易所订单与本地数据库无法组成分布式原子事务；当前采用“先持久化派发意图、远程派单、事务化记录接受事实、成交事实分配与投影、精确恢复”的补偿式一致性设计，方向正确。将 Binance HTTP 调用包进数据库事务反而会延长锁持有时间且不能消除远端成功/本地回滚窗口。

现有测试源码覆盖订单账本/来源意图事务边界、分账幂等、重复键竞态、投影失败和 UNKNOWN 恢复等关键场景；本轮未增加重复测试。

### 验证限制

本轮为源码与测试覆盖审查，没有修改生产代码。相关 JUnit/Maven 测试尚未执行；数据库事务和并发集成行为仍需 JDK 25 + Maven + MySQL 环境实际验证。

- 代码实施：92%（本轮未改变）。
- 验证验收：58%（本轮未改变）。


## 本轮续审：成交投影更新 Runtime 持仓状态的乐观锁（2026-12-04）

### 发现

`StrategyPositionProjectionService` 已在同一 `TransactionTemplate` 事务内更新策略库存、成交事件和 Runtime 持仓投影；投影失败会抛异常并回滚，因此不存在“库存事务先提交、Runtime投影随后失败”的正常分阶段提交窗口。

但 `RuntimeStrategyPositionProjectionAdapter` 原来调用 `QuantStrategyPositionStateMapper.updateFillProjection` 时只按实例、腿和周期键更新，并递增 version，没有在 WHERE 中匹配读取时的 version。与止损、平仓、恢复等其他 Runtime 状态写入并发时，可能在同一持仓周期内覆盖其刚刚写入的数量/入场价/已实现盈亏。

### 修复

- Adapter 先读取对应实例和腿的 Runtime 状态及 version。
- 更新 SQL 增加 `AND version=#{version}`，只允许基于读取版本执行投影更新。
- SQL 成功时仍递增 version；并发状态写入先提交后，本次 CAS 影响行数为 0。
- 上层投影服务已有失败回滚机制：活动持仓投影 CAS 失败会抛异常，回滚成交事件、库存和游标；成交事实仍保留在分配层，后续可重放。已经确认完全平仓且 Runtime 也为空仓的零数量同步仍允许安全收敛。

### 测试源码

- Adapter 成功路径验证传入读取到的 version。
- Adapter 并发版本冲突验证返回 false。
- Mapper SQL 测试验证 WHERE 包含 version CAS 条件。

### 验证限制

JUnit/Maven与MySQL并发集成测试仍未执行。

- 代码实施：93%。
- 验证验收：58%。


## 本轮续审：禁止无主键状态对象接管最新版本（2026-12-04）

### 发现

`StrategyPositionStateService.save()` 的旧逻辑允许传入 `id == null` 的状态对象；若按 instanceId+legKey 查询到已存在记录，就把数据库当前 id/version 填入传入对象，再执行 `updateById`。该操作没有调用方读取时的版本依据，可能将从旧快照构造的状态对象包装成“最新版本”，绕过乐观锁并覆盖并发更新。

普通 Runtime 启动时会先加载状态；历史持仓恢复仅在查询无状态时创建新对象。Dual Hedge恢复对新状态使用 `insertNew`，旧周期替换使用版本CAS。因而发现并发已有状态时应冲突退出，而不是自动接管。

### 修复

- `save()` 对 `id == null` 且数据库已存在同一实例/持仓腿状态的情况改为抛出 `StateConflictException`。
- 只有确实不存在时才执行 INSERT。
- 已有状态更新仍必须带调用方原有主键和版本，由 MyBatis-Plus 乐观锁插件检查。
- 不改变 `insertNew`、`replaceClosedForNewCycle` 的专用行为。

### 测试

新增 `saveDoesNotAdoptLatestVersionForStateWithoutPersistentIdentity`，验证并发已有状态时拒绝更新，不向调用方对象注入主键/版本，也不执行 INSERT/UPDATE。

### 验证限制与进度

- JUnit/Maven 尚未执行；需要 JDK 25 和 Maven。
- 本轮修改后代码实施：94%。
- 验证验收：58%。


## 本轮续审：交易所空仓快照关闭策略状态的并发与重试（2026-12-04）

### 调用链审查

`TradingReconciliationService.syncPositions()` 先通过 `markExchangePositionFlatIfUnchanged` 对 `quant_position` 执行旧数量/更新时间 CAS，只有本地持仓归零成功才调用 `markClosedByPositionId`。

`markClosedByPositionId` 只选取指定 positionId 下非 CLOSED 状态；随后仅允许 OPEN、无 pending action、无恢复阻断的状态进入 `markClosedAwaitingCandleFence`。该状态保存最终经 `StrategyPositionStateService.save()` 的 ID+version 乐观锁更新。并发状态转换先提交时，旧快照更新影响行数为 0 并抛出 `StateConflictException`，不会覆盖新状态。

若持仓数量 CAS 已成功、策略状态关闭遇到并发冲突，下一次对账仍会扫描该 position：查询条件包含数量非零或仍关联非 CLOSED 策略状态的持仓行；数量为零但策略状态未关闭时仍会再次进入 `markClosedByPositionId`。因此该窗口可重试，不会因为本地数量已归零而丢失关闭任务。

多个策略腿中某一腿更新冲突会中断本轮循环，但其他未处理腿仍保留非 CLOSED 状态，后续对账可再次扫描。此处是失败后延迟收敛，不是覆盖或永久丢失。

### 本轮测试

新增：
- `flatSnapshotDoesNotOverwriteConcurrentStrategyStateTransition`：模拟乐观锁冲突，确认原版本恢复且冲突抛出。
- `repeatedFlatSnapshotDoesNotRewriteAlreadyClosedStrategyState`：重复空仓快照不再更新已关闭状态。

### 生产改动判断

未发现需要修改生产代码的缺陷。现有 ID+version 乐观锁、positionId范围约束和对账重试查询已构成有效保护；不额外引入新 Mapper SQL 或状态字段。

### 验证限制与进度

JUnit/Maven与多节点数据库并发集成测试尚未执行。
- 代码实施：94%（本轮只增加测试与审查文档）。
- 验证验收：58%。


## 本轮续审：收益峰值专用更新与通用状态保存隔离（2026-12-04）

### updateMaximumReturnRate

该SQL以 instanceId、legKey、positionId、positionCycleKey 精确定位持仓周期，并要求 status 非 CLOSED；使用 GREATEST 防止并发采样把峰值写低。它不递增 version，避免高频收益率采样使普通策略状态写入持续发生乐观锁冲突。

不递增 version 的关键前提已在实体上落实：`maximumReturnRate` 使用 `@TableField(updateStrategy = FieldStrategy.NEVER)`。因此普通 MyBatis-Plus `updateById` 不会把内存实体中的旧峰值写回数据库，专用 SQL 成为该字段的唯一更新入口。该字段策略也隔离了关闭/成交投影等普通状态保存与峰值采样之间的覆盖风险。

### resetClosedMaximumReturnRate

该SQL只作用于指定 instanceId、SINGLE腿且状态为 CLOSED 的记录，不触碰 LONG/SHORT 双开腿，也不可能更新当前 OPEN 周期。实例/腿状态行由唯一实例+腿身份维护，旧周期替换前还要求 CLOSED、数量归零、恢复清理完成并通过ID+version删除。因此正常新周期替换不会被该重置SQL跨周期命中。

该方法不按 positionId/cycleKey 区分关闭历史；其语义是重置指定实例当前保留的已关闭 SINGLE 状态峰值。当前SQL范围与这一语义一致。若未来要求保留已关闭周期的峰值历史，应由独立历史记录承载，而不是扩大本状态行。

### 本轮测试

新增 `returnPeakFieldIsExcludedFromGenericEntityUpdates`，直接检查实体字段的 MyBatis-Plus 更新策略为 NEVER。已有Mapper测试继续验证峰值更新的周期/腿/持仓身份约束，以及重置仅限 SINGLE + CLOSED。

### 生产改动判断

未发现需要修改生产代码的缺陷。保留现有专用SQL和字段更新策略，不增加版本递增、不改变高频采样行为、不新增数据结构。

### 验证限制与进度

JUnit/Maven尚未执行；MyBatis XML测试源码已补充但未运行。
- 代码实施：94%（本轮仅增强回归测试与审查记录）。
- 验证验收：58%。


## 本轮续审：OPEN_PENDING 未执行恢复与订单接受竞态（2026-12-04）

### 生产调用链核验

`closeUnexecutedOpenPending()` 不是普通超时清理入口，只由 TESTNET 专用人工未执行恢复服务调用。执行前要求：
- 恢复工单已独立审批，执行人不同于申请人和审批人。
- 凭证必须为 TESTNET；执行记录必须是无交易所订单 ID 的 OPEN/UNKNOWN。
- 派发票据/账户交易对 guard、不可变预派发意图、实例、交易对、方向、客户端订单号和周期键一致。
- 交易所精确订单查询不存在目标订单；活动订单查询完整且无目标订单；三天保留窗口内完整历史订单不存在目标订单；成交历史完整且每笔成交可关联到已查历史订单；当前交易所持仓为空。
- 本地订单账本不存在目标订单，本地活动持仓数为零。

### 接受/部分成交竞态

最终提交在同一个 TransactionTemplate 事务内先执行 `markNotExecutedAfterVerifiedAbsence`，再执行 `closeUnexecutedOpenPending`，随后更新工单、派发票据/guard、容量预留和审计。

执行记录 CAS 只允许 UNKNOWN、OPEN、无 exchange_order_id 且具有至少一分钟成熟的完整核验标记转为 FAILED。订单接受路径 `markAccepted` 只允许 PENDING/UNKNOWN 转为 CONFIRMED，并要求有效 exchange_order_id。两者更新同一执行记录行：
- 若交易所接受事实先持久化，状态变为 CONFIRMED，未执行恢复 CAS 影响行数为 0，整个事务回滚，策略状态不会关闭。
- 若人工未执行恢复 CAS 先提交为 FAILED，后到的接受写入不再满足 PENDING/UNKNOWN 条件，不能反向覆盖失败终态。
- PARTIALLY_FILLED 订单已存在交易所订单事实，无法通过“精确订单不存在 + 完整历史无目标订单/成交”的核验；执行记录若已确认也不满足 UNKNOWN CAS。不会把部分成交开仓清零。

### 状态关闭 SQL 门禁

`closeUnexecutedOpenPending` 同时要求 id、instanceId、version、OPEN_PENDING、pending_action=OPEN、幂等键、clientOrderId、pending_order_id为空、position_id为空、position_cycle_key和正的预期数量一致。成功后才清除pending事实、将数量归零并推进version。它不会仅凭实例ID关闭新周期。

### 本轮测试

新增Mapper SQL结构测试 `closingUnexecutedOpenPendingRequiresExactCycleAndPendingOrderIdentity`，检查上述周期、订单身份、状态和版本门禁。

### 生产改动判断

未发现生产逻辑缺陷。不修改执行状态机或生产SQL，不放宽 UNKNOWN/ACCEPTED/PARTIALLY_FILLED 的恢复门禁。

### 验证限制与进度

JUnit/Maven及真实TESTNET/数据库事务并发测试尚未执行。
- 代码实施：94%（本轮仅增加SQL回归测试和审查记录）。
- 验证验收：58%。


## 本轮续审：OPEN_PENDING 到统一执行派单的崩溃窗口与租约交接（2026-12-04）

### 状态转换与线性化边界

1. Runtime 先持久化 `OPEN_PENDING`、方向、数量、周期键和幂等键；此时尚不能认为已进入交易所派单。
2. 同一 Runtime 在该阶段设置进程内 `openDispatchInProgress`。本地持仓核验看到该标记时继续保持 pending，不把执行记录暂时缺失解释为未派发。
3. 统一执行服务创建 OPEN 执行记录前，通过 `ExecutionRecordService.tryCreatePending` 在事务内锁定凭证行，然后插入 PENDING 记录。只有执行记录创建后，才会继续容量/交易准备和交易所派单。
4. LIVE 派单另通过 `LiveOrderDispatcher.begin` 原子创建持久化票据并占用账户交易对 guard。进程崩溃、超时或本地订单接受账本写入失败均不会自动释放未知票据。
5. 交易所接受后，`StrategyOrderAcceptanceJournal.persist` 在一个事务中写本地订单账本和不可变策略来源；成功后才允许 `acknowledged` 释放派发 guard。失败则保留 UNKNOWN/阻断。
6. Runtime 的 OPEN_PENDING 恢复在完整交易所/持仓读取后，最终仍需取得当前 TRADE 租约才能应用状态变化。租约 owner token 含 JVM 随机前缀，另一节点不能续用旧节点租约；旧节点存活且持有租约时，恢复节点不能提前关闭 pending。

### 最关键的“执行记录不存在”竞态

`confirmOpenNotReserved` 与 `tryCreatePending` 使用相同的凭证行锁：
- 若执行线程先取得锁并插入 PENDING，恢复线程随后读取到记录，不能确认未派发。
- 若恢复线程先取得锁并确认记录不存在，执行线程只能在该检查事务提交后插入记录。
- 但恢复线程只有在最终取得 TRADE 租约后才会关闭策略状态；旧节点仍持有租约时，另一个节点无法应用关闭结果。
- 凭证行不存在/无法锁定时，恢复检查返回 false，不执行记录查询或状态关闭。

因此，进程崩溃后的 OPEN_PENDING 无记录窗口可以安全收敛；活跃旧节点仍在派单临界区时不会被另一个节点提前清除。

### 派单结果分类

- 交易所请求前明确失败且 FAILED 状态持久化成功：可释放未绑定的 ENTRY guard，并结束待开仓状态。
- 请求可能已到达交易所、超时、接受账本失败或派发票据状态不确定：保持 UNKNOWN/恢复阻断，不释放 guard，不自动重发。
- 已存在 PENDING/UNKNOWN 幂等记录：统一执行服务拒绝作为新 owner 重发。
- CONFIRMED/RECOVERED：复用已确认结果，后续通过精确订单/成交事实推进持仓状态。

### 本轮测试

新增 `doesNotConfirmOpenAbsenceWhenCredentialRowCannotBeLocked`，确认凭证行锁无法取得时，不能把 OPEN 记录缺失解释为未派发。

现有测试已覆盖：
- 创建 OPEN PENDING 记录先锁凭证行。
- 未派发确认使用同一凭证行锁。
- 已存在执行记录时拒绝确认未派发。
- 缺少事务锁时拒绝执行未派发确认。
- 统一执行遇到已有 PENDING 记录时返回 UNKNOWN，且不调用交易所下单。
- LIVE 租约代次变化后拒绝下单。
- 超时保留 UNKNOWN，不释放容量或派发阻断。
- 执行记录创建后、交易所请求前失败但 FAILED 持久化失败时仍按 UNKNOWN 处理。

### 生产改动判断

未发现需要修改生产逻辑的缺陷。OPEN_PENDING 暂存、凭证行锁、运行租约 epoch、执行记录幂等键、LIVE 持久化派发票据和接受账本共同构成分层屏障。没有把单一进程内标记当成跨节点安全机制。

### 验证限制与进度

JUnit/Maven和真实 MySQL 多节点崩溃恢复测试尚未执行；H2/Mockito测试源码不能替代MySQL锁语义验收。
- 代码实施：94%（本轮仅增加回归测试与审查记录）。
- 验证验收：58%。


## 本轮续审：RECOVERED 后票据释放中断的恢复覆盖（2026-12-04）

### 代码路径复核

重新核对 `ExecutionRecoveryService.recover()` 的完整控制流后，确认普通未决记录处理循环结束后，无论本轮待恢复列表为空还是非空，都会调用 `recoverStrandedFinalizedDispatches()`。因此，不存在“其他 PENDING/UNKNOWN 记录持续存在就永远跳过 RECOVERED 票据恢复”的生产缺陷；上一轮审查中的疑点经完整方法尾部代码排除，不修改生产代码。

### 接受账本恢复与票据释放顺序

- `StrategyOrderAcceptanceJournal.persist()` 在单一事务内先写订单账本，再写 LIVE 策略订单不可变来源；任一失败整体回滚。
- 若进程在交易所已接受、接受账本事务提交前退出，执行记录仍保持 PENDING/UNKNOWN，后续恢复使用精确订单查询。
- `StrategyOrderCrashRecoveryService.restore()` 必须匹配已提交的发送前意图：credential、strategy、instance、symbol、clientOrderId、operation、exchange side、逻辑方向及positionCycleKey；随后在事务中恢复订单账本、提升发送前意图并绑定策略订单来源。
- 订单及来源恢复成功后，`ExecutionRecordService.markRecovered()` 使用条件更新持久化 RECOVERED；失败抛异常，不会继续释放票据。
- `LiveOrderDispatcher.recoveredFromExchange()` 再次按 credential、symbol、dispatch key、clientOrderId、exchangeOrderId核验票据，且在一个事务中先标记票据恢复、再释放账户交易对 guard。
- 若进程在 RECOVERED 持久化后、票据释放前退出，普通扫描不再选择该记录，但 `strandedRecoveredDispatches()` 会重新发现它。恢复器再次精确查询交易所、重复校验/幂等恢复订单来源，最后释放匹配票据。
- 如果订单来源缺失、身份不匹配、交易所查询失败、RECOVERED条件更新失败或票据条件不匹配，guard仍保留。

### 本轮新增测试

`ExecutionRecoveryServiceTest.recoversStrandedFinalizedLiveTicketEvenWhenOtherExecutionsRemainPending`

构造一个无凭证身份的无关 PENDING 记录，以及一个已 RECOVERED 但票据仍滞留的 LIVE 策略订单。验证同一轮恢复会：
1. 继续扫描滞留 RECOVERED 票据；
2. 对交易所精确订单执行策略崩溃恢复；
3. 仅在订单账本/策略来源恢复成功后调用精确票据释放；
4. 不走普通订单账本兜底路径。

### 生产改动判断

完整控制流确认现有实现已覆盖该崩溃窗口，本轮不修改生产代码。此前“仅待恢复列表为空时才扫描滞留票据”的判断是读取代码片段不完整造成的误判，已在本记录中更正。

### 验证限制与进度

本轮仅增加回归测试和审查文档。JUnit/Maven及真实数据库事务测试仍未执行。
- 代码实施：94%。
- 验证验收：58%。


## 本轮续审：LIVE 派发票据终态 SQL 条件与订单身份约束（2026-12-04）

### 审查结论与修正

逐项核对 `acknowledge`、`notSent`、`unknown`、`markNotExecuted`、`recoverVerified` 与 guard 释放 SQL，确认状态条件与 guard 更新均在同一事务内执行：状态迁移失败不会释放 guard，guard 释放失败会回滚状态迁移。

本轮收紧三项数据库不变量：
1. `acknowledge` 原来只要求票据为 DISPATCHING，可覆盖该票据中已存在且与本次不同的 exchange_order_id；现增加“订单 ID 为空或与传入 ID 相同”的条件。
2. `notSent` 与 `unknown` 原来只检查 DISPATCHING，未显式要求 exchange_order_id 为空；现增加空值条件，防止已记录交易所订单身份的票据被分类为未发送或未知。
3. `acknowledge` 与 `recoverVerified` 现显式排除 `CONFIG_SETTINGS`；配置票据必须走 `acknowledgeConfiguration` / `recoverConfiguration` 专用迁移，不得被订单接受/订单恢复接口终结。

没有调整 `release` 的 SQL：它必须在上述状态迁移成功后，在同一事务中按 credential、symbol、active_dispatch_key 精确释放；若释放不匹配，整个事务回滚。

### 新增 H2/MySQL 模式回归测试

`LiveOrderDispatcherTest` 新增：
- `acknowledgementCannotOverwriteAConflictingPreviouslyRecordedOrderId`：冲突订单 ID 被拒绝且 guard 保留；同一订单 ID 可完成 ACKED。
- `notSentAndUnknownCannotFinalizeATicketWithAnExchangeOrderId`：已有订单 ID 时，两种迁移均失败，票据状态与 guard 不变。
- `orderAcknowledgementAndRecoveryCannotFinalizeConfigurationTicket`：订单接口不能错误终结配置票据。

### 保持不变的安全边界

- ACKED/RECOVERED 与 guard 释放原子提交。
- UNKNOWN 不自动过期，不允许新的账户交易对派单接管。
- notSent 只允许 DISPATCHING 且未记录交易所订单 ID 的票据。
- verifiedNotExecuted 仍要求完整核验、精确 OPEN 身份与执行记录终结在同一事务。
- 配置、普通订单和保护委托采用各自的终态核验入口。

### 验证限制与进度

测试源码已补充，但当前未执行 JUnit。H2 测试不能代替生产 MySQL 并发事务验证。
- 代码实施：94%。
- 验证验收：58%。


## 本轮续审：LIVE 派发数据库 Schema 契约（2026-12-04）

### 基准 DDL 核验

从当前分支 `script/sql/quant/quantdb.sql` 提取并核对两张表的 CREATE TABLE 定义：
- `quant_live_dispatch_guard`：InnoDB；主键 `(credential_id, symbol)`；`active_dispatch_key` 为可空 VARCHAR(160)，`updated_at` 为非空 DATETIME。
- `quant_order_dispatch_ticket`：InnoDB；`id` 为 BIGINT 自增主键；`(credential_id, idempotency_key)` 有唯一索引；派单字段包含 symbol、operation_type、client_order_id、strategy_instance_id、lease_epoch、dispatch_status、exchange_order_id、created_at、updated_at。

### 发现的启动预检查缺口

此前 `LiveSchemaStartupGuard` 已检查两张表存在及两个唯一列组合，但没有检查：
- guard 的唯一列组合是否确实为 PRIMARY KEY；
- ticket 的 id 是否仍是自增主键；
- 派单 SQL 使用的关键列是否存在、类型/长度/可空性是否符合当前 DDL。

因此，表名和唯一索引看似齐全但列结构不完整或主键定义错误时，启动预检查可能仍通过。

### 修复

新增只读元数据查询：
- `primaryContracts()`：读取两张表的 PRIMARY 索引列组合。
- `dispatchColumns()`：读取派单两张表的列名、类型、可空性、VARCHAR 长度及自增属性。

`LiveSchemaStartupGuard` 现在同时强制校验：
- guard 复合 PRIMARY KEY；
- ticket 自增 id PRIMARY KEY；
- ticket 的 credential、symbol、幂等键、operation、client order、instance、lease epoch、status、exchange order id、创建/更新时间字段；
- guard 的 credential、symbol、active dispatch key、更新时间字段；
- ticket 的 `(credential_id,idempotency_key)` 唯一索引仍由现有 UNIQUE 合同检查。

任何元数据查询返回 null，或关键列/主键/唯一索引缺失，LIVE 启动均失败关闭；没有自动建表或修复数据库。

### 部署来源说明

当前分支完整 DDL 快照位于 `script/sql/quant/quantdb.sql`，其中包含上述两张表结构。旧派单说明文档提及的独立 `V20261014_01` / `V20261014_02` 脚本在当前分支文件树中不存在；`quantdb.sql` 是全库快照，不应直接当作生产增量迁移脚本执行。生产部署应由 DBA 将已审阅的表结构变更纳入受控迁移，再通过启动预检查核验结果。

### 回归测试与验证状态

`LiveSchemaStartupGuardTest` 新增：
- `refusesStartupWhenLiveDispatchColumnsDoNotMatchTheRequiredSchema`
- `refusesStartupWhenLiveDispatchGuardHasOnlyAUniqueIndexButNoCompositePrimaryKey`

现有预检查测试的 Mapper Mock 也补充了新增元数据接口返回值。未触及运行时派单逻辑或数据库数据。
- 代码实施：94%（本轮补全数据库部署契约检查）。
- 验证验收：58%；尚未执行 JUnit / Maven，也没有连接生产 MySQL 做元数据集成验证。


## 本轮实施：跨节点开仓前保护清理门禁（2026-12-04）

### 发现与目标

复核 `ProtectionOrderService.prepareEntryProtectionCleanup()` 的清理全过程后，确认此前对账/清理步骤只有短暂的账户交易对派发槽，没有覆盖整个清理窗口的独占门禁。另一个策略实例可能在清理期间取得 OPEN 派发槽，造成清理任务与新持仓生命周期交错。

本轮复用现有 `quant_live_dispatch_guard`，没有新增数据库表。

### 最小实现

1. 在现有 guard 增加 `cleanup_owner_token` 和 `cleanup_lease_until` 两列，由新增增量脚本 `script/sql/quant/V20261204_02__entry_protection_cleanup_gate.sql` 幂等添加；同步更新全库基准快照 `script/sql/quant/quantdb.sql`，包括两列 DDL 和原有 9 条初始化记录。
2. `LiveOrderDispatcher.tryAcquireEntryProtectionCleanup()` 以数据库条件更新原子取得清理租约；同时校验 `active_dispatch_key IS NULL`。租约有独立 owner token，使用心跳续期。
3. 普通 `claim/claimWithLease` 增加 `cleanup_owner_token IS NULL` 条件。清理门禁持有期间，OPEN、普通订单派发以及非当前清理线程的保护撤单无法取得派发槽。
4. 只有当前清理线程激活的 owner scope，才能以相同 owner token 派发 `PROTECT_CANCEL`；现有账户交易对派发槽仍负责逐笔串行化撤单。
5. `prepareEntryProtectionCleanup()` 在初始空仓/空订单核验和未决派发恢复后取得门禁，取得后再次核验交易所空仓及普通委托，然后才读取并清理保护单。最终复核空仓、普通委托、派发槽和系统保护单全部通过后，才条件释放门禁。
6. 清理失败、超时或进程退出时只停止本机心跳，不主动清空数据库 owner。明确过期后，新恢复线程才能接管并重新执行完整核验；owner token 与过期时间必须成对一致：两列均为空才允许首次获取，owner 存在且明确过期才允许接管；owner 存在但过期时间缺失，或 owner 为空但过期时间非空，均 fail-closed。
7. PAPER 不取得该 LIVE/TESTNET 交易所清理门禁；LIVE/TESTNET 均使用该门禁。LIVE Schema 启动契约同步要求两列存在。

### 回归测试

新增或调整：
- `LiveOrderDispatcherTest.entryProtectionCleanupGateFencesDispatchAndCanBeRecoveredAfterLeaseExpiry`：清理持有期间 OPEN 和外部撤单被阻断；当前 owner 可撤单；本机关闭不释放未完成门禁；过期后可接管；完成核验后才允许 OPEN。
- `LiveOrderDispatcherTest.malformedCleanupOwnerWithoutExpiryFailsClosed`：owner token 非空但过期时间缺失、以及 owner 为空但过期时间非空时，均不允许接管或 OPEN。
- `LiveOrderDispatcherTest.entryCleanupGateAndOpenDispatchRaceHasExactlyOneWinner`：用两个 Dispatcher 并发争抢同一账户交易对；胜出方持有门禁/派发槽直到双方均完成争抢，再释放资源，避免顺序执行导致的假阳性。
- `ProtectionOrderServiceTest.entryCleanupStopsBeforeReadingProtectionsWhenCrossNodeGateIsOccupied`：未取得门禁时不得查询/撤销保护单。
- `ProtectionOrderServiceTest.entryCleanupRechecksFlatnessAfterAcquiringCrossNodeGate`：取得门禁后再次读取发现持仓时立即失败，不进入保护单清理。
- 清理成功测试增加门禁完成断言，并验证门禁取得后的空仓复核次数。
- 修正 `StrategyParameterValidatorTest`、`UnifiedProtectionPolicyTest` 中已移动的 `KlineSlopeRateStrategy` package import，修复此前 GitHub Actions 的两处 testCompile 错误。

### CI 与验证状态

- 实施分支此前缺少 `.github/workflows/strategy-isolation-validation.yml`，导致最近的 push 没有对应的 Java 25 验证运行。本轮补入工作流，执行命令与原验证工作流一致：`bash ./mvnw -B -ntp -pl ruoyi-modules/ruoyi-quant -am test -Dmaven.test.skip=false`。
- 最新代码与测试对应的工作流运行编号：`47366028119`（运行提交 `ca76a73d1522d86bb7cb7e212af1d9969c412ae2`）。检查时已完成 Checkout、JDK 25 安装，Maven 测试步骤仍在执行；尚未把 queued/in_progress 视为通过。随后只同步了全库 DDL 快照和本进度记录，没有再改 Java 或 Mapper 逻辑。
- 本阶段复核发现并修正并发竞争测试的资源持有时序；修正后的最新提交 `48a21e8927f467669ca4c225b2dc2f71427bc799` 对应运行编号 `47367711867`，检查时已进入 Actions 执行队列，尚无 Maven 结果。
- 首轮 Java 25 CI（`47365725972`、`47366028119`）均在 `ruoyi-quant` 主源码编译阶段失败，原因是 `StrategyFillReplayService.LegacyCycleCursor` 引用了 `BigDecimal` 但缺少 import；已在 `01ca97b1d2e6ef37589acecee70f24c962275fd7` 以单行 import 修复。包含该修复的最新运行编号为 `47367963910`，检查时 Checkout、JDK 25 安装已通过，Maven 步骤仍在执行，尚未取得最终结果。
- 尚未执行真实 MySQL 多节点并发、租约过期接管及 Binance TESTNET 清理演练。H2/Mockito 测试不能替代这些验收。

### 进度

- 代码实施：95%（本轮完成跨节点清理门禁、增量迁移、schema 契约及针对性回归测试）。
- 验证验收：58%（等待本轮 Java 25 GitHub Actions 结果；真实 MySQL/TESTNET 验收仍未完成）。


## 2026-12-05 Java 25 CI 失败定位与复核

- 回读 GitHub Actions 运行日志：运行 `47367711867` 在 `ruoyi-quant` 编译阶段因 `StrategyFillReplayService.LegacyCycleCursor` 缺少 `BigDecimal` import 失败；该问题已有单行 import 修复提交。
- 继续检查运行 `47367920509` 的日志，发现它使用的代码仍包含五处编译错误：`ProtectionOrderService` 缺少 `ArrayList` import（两处）、`UnifiedTradeExecutionService` 的 CANCEL 路径调用 `reserve()` 参数数量/顺序不匹配、`DualHedgeLocalProtectionService` 缺少 `QuantStrategyHedgeRound` import。
- 对当前实施分支远程回读上述三个生产文件，确认当前分支内容已包含对应修正：`ProtectionOrderService` 已导入 `ArrayList`；CANCEL 路径按九参数调用 `reserve()`，与方法签名一致；DualHedge 本地保护服务已导入 `QuantStrategyHedgeRound`。当前分支相对上次记录提交 `cc7d69b7ca4e279c8cbd435a1af3c978e1238469` 已前进 27 个提交。
- 注意：运行 `47367920509` 是旧代码快照上的失败结果，不能用来判定当前分支仍有上述编译错误；当前修正尚未取得新的 CI 成功证据。本次只更新实施记录以触发当前分支 Java 25 验证，不将编译或测试标记为通过。
- 当前进度保持：代码实施 95%；验证验收 58%。下一项为取得本次提交对应的完整 Java 25 Maven 结果；若失败，按最新日志继续修复，直到编译和测试实际通过。真实 MySQL 多节点并发、租约恢复及 Binance TESTNET 演练仍未验收。


## 2026-12-05 启用 MySQL/InnoDB 集成测试

- 检查 `MySqlAtomicConcurrencyTest` 后确认：测试由环境变量 `AIQUANT_MYSQL_URL` 控制启用；此前工作流未配置 MySQL 服务及该变量，因此该类测试会被 JUnit 条件跳过。普通 Maven BUILD SUCCESS 不能代表真实 InnoDB 并发验收通过。
- 已仅修改 `.github/workflows/strategy-isolation-validation.yml`：增加 MySQL 8.4 disposable service、专用数据库 `aiquant_ci_test` 和 `AIQUANT_MYSQL_URL/USERNAME/PASSWORD` 环境变量。测试自身还会校验 JDBC URL 数据库名严格为 `aiquant_ci_test`，并且只在该专用数据库中执行 DROP/CREATE。
- 工作流更新提交：`61d20e97fcb2821743ee93e6044e2fdd45ddc21e`。新运行 `47377035356`（Run 50）已启动，当前正在初始化 MySQL 容器；Maven 尚未开始，不能认定集成测试已执行或通过。
- 旧运行 `47376321756`（Run 49）使用不含 MySQL service 的旧工作流快照，不作为 MySQL 集成测试验收证据。后续以 Run 50 的日志和测试报告为准。
- 代码实施仍记录 95%；验证验收仍记录 58%，待 Run 50 完成并审阅测试报告后再调整。真实多节点服务进程部署与 Binance TESTNET 清理演练仍是独立验收项。

## 2026-12-05 Java 25 CI 首轮失败后的测试装配修复

### Run 68 结果

- Run ID：`47384186179`，提交：`07afe05f75cb5bfb85372c43f7cb1c728d5baee4`。
- JDK 25 安装成功，主源码编译完成并进入 Surefire 测试阶段。
- 测试结果：1675 tests，150 failures，333 errors，0 skipped；最终 `BUILD FAILURE`。
- 主要失败簇：`StrategyRuntimeSafetyTest` 手工构造 Runtime 时未注入新增行情 bootstrap；两个 Mapper 测试只注册接口而未加载 XML；双开保护测试继续使用旧格式腿周期键；对冲派单测试存在整数参数 matcher 与周期键不匹配；斜率单测未关闭默认 MA 门禁且阈值/样本斜率不匹配；插件退役审计测试未初始化 MyBatis-Plus 实体元数据。
- 这些失败不能整体归类为生产逻辑缺陷；需逐类修复并重新执行完整测试。Run 68 不能作为任何测试通过的证据。

### 已实施的最小测试修复

- `a245c8e1a93aa63cacaafa02fa6ccc3fa6829192`：StrategyRuntimeSafetyTest Fixture 显式注入并 stub 行情 bootstrap。
- `e8246443004cb062fcaec679ee0b18da494a44cc`：斜率阈值单测显式关闭 MA 过滤，并使用与阈值一致的角度条件。
- `2fa217ed26e9a4b1fcfade0cfe48eba80ca8b306` / `9b7e9d091e0f2fc153f96124f6d6bc44f969efb9`：对冲轮测试使用正式腿周期键构造，并修正 Integer 参数 matcher。
- `054e08b940513672862fecb475c39b5e269eb91a`：双开保护测试 Fixture 使用正式腿周期键。
- `40927055497e4447f9a322f1025b8a9e5627136c` / `7b13814dc4f2a3aa1c97370ea0ab508ecb71f921`：平仓归属和开仓保护 Mapper 测试加载真实 XML 映射文件。
- `c51707a997511614a75e290cb3e9905998bb4964`：插件版本审计测试初始化 QuantStrategyInstance 的 MyBatis-Plus 元数据。

### 当前 CI 状态与下一步

- Run 73：`47386080845`，检查时仍在执行 Maven 测试；该运行由 `054e08b` 触发，**不包含其后提交的 Mapper XML 与实体元数据测试修复**。
- 上述后续提交尚未取得对应的完整 Java 25 CI 结果；不得将 Run 73 的结果当作最新 HEAD 的验收结果。
- 下一步：以当前最新分支 HEAD 重新触发完整 Java 25 + MySQL 8.4 工作流，按新日志继续修复；优先确认 Runtime Fixture、Mapper XML、双开保护事实、对冲派单、斜率策略和插件审计测试。
- 真实多节点服务进程并发、租约过期接管及 Binance TESTNET 清理演练仍未完成。

### 进度

- 代码实施：保持 95%；本轮只调整测试 Fixture/装配与断言前置条件，没有放宽生产交易门禁。
- 验证验收：仍为 58%；Run 68 失败，Run 73 尚未结束，后续提交未取得最新 CI 结果。

## 2026-12-05 数据库迁移审查：双开轮次 Schema Guard 补强

### 审查发现

- 原 `LiveSchemaStartupGuard` 只检查 `quant_strategy_hedge_round` 的 `instance_id/credential_id/symbol/status`，没有检查双开信号执行依赖字段：
  - `reference_price`、`signal_event_time`（`V20261125_03`）
  - `reference_open_price`（`V20261202_09`）
- 原启动检查没有验证 `long_leg_status` 和 `short_leg_status` 的 VARCHAR 长度。状态迁移 `V20261203_01` 将其扩展到 40，以容纳完整恢复状态；旧长度可能导致持久化失败。
- 因此原 LIVE 预检查存在“表存在、部分基础字段存在，但双开运行所需字段/长度不完整仍可放行”的契约缺口。

### 已修复

- `9daefd6461913cb75257935a26c382a094f9066b`：扩展 Schema Contract Mapper 接口。
- `99dba7ded1647ac45de4f8cb75d7880f60d0801d`、`9ec3888f82bdb5ebdf3bb8651aeac4086b4cd891`：增加双开轮次字段和腿状态长度元数据查询。
- `a2efee01158a0317a4db497848e2f550944270f9`、`9eeff0717cda561e86621a5b3d05804a6443fbe3`：LIVE 启动守卫检查新契约，并提示对应迁移脚本。
- `fd8d9a532caa854e9f297a7e5a97a64aa026c7cf`：增加缺失迁移提示的回归断言。

### 迁移审查初步结论

- `V20261204_01` 的历史 `run_mode` 保持 NULL，符合“不从当前凭证模式反推历史执行环境”的数据语义。
- `V20261203_03` 的去重键允许 NULL，符合普通通知不参与去重的设计；SHA-256 去重键由账户 ID 和任务身份共同计算。
- `V20261202_03` 对既有租约默认迁移到 TRADE/0，和旧的账户+交易对唯一约束兼容；但必须遵守停机迁移要求，禁止新旧租约 SQL 并行运行。
- `V20261125_01` 保留既有持仓为 SINGLE，不猜测历史 LONG/SHORT 腿归属。
- 尚未取得实际部署数据库的 DDL、索引和行数快照，因此以上属于源码级审查，不代表生产数据库迁移已验收。

### 验证状态

- 当前分支提交：`fd8d9a532caa854e9f297a7e5a97a64aa026c7cf`。
- 对应 Java 25 + MySQL 8.4 工作流 Run 84：`47387326951`，检查时为 `in_progress`。
- 本轮代码修复尚未取得 CI 最终结果。
- 实际 LIVE 数据库 staging clone、备份恢复和 DBA 验收仍未执行；按 runbook 禁止直接在 LIVE 主库试跑迁移。

### 阶段标记

- [x] 双开轮次关键字段与状态长度源码审查
- [x] LIVE Schema Guard 缺口修复
- [x] 增加迁移提示和回归断言
- [ ] Run 84 Java 25 + MySQL 8.4 完整验证
- [ ] 全量迁移依赖顺序与旧数据兼容审查
- [ ] 实际部署库 staging clone / restore 演练

## 2026-12-05 迁移脚本幂等性与前置条件审查

### 本轮审查范围

检查 `V20261125_01` 至 `V20261204_02` 的双开状态、轮次、成交水位、租约、订单成交核验、决策日志、通知去重、执行模式和开仓保护清理门禁迁移，并对照规范版 `script/sql/quant/quantdb.sql` 与 MySQL 迁移恢复 Runbook。

### 已确认的数据兼容语义

- `V20261125_01`：既有持仓腿默认 `SINGLE`，没有按方向猜测 LONG/SHORT；增加唯一键前先检查 `(instance_id, leg_key)` 重复数据，发现重复会阻断，不会静默删除/合并持仓状态。
- `V20261125_02`：轮次活动唯一作用域由生成列约束，同一实例+交易对最多一条未结束轮次；已结束/终止轮次生成 NULL，不参与活动唯一键冲突。
- `V20261130_01`：历史周期键保持 NULL，不按时间或方向猜测归属；投影表不存在时作为可选能力跳过。
- `V20261130_02`：历史采集水位迁移采用最大时间边界合并，不覆盖更靠后的目标水位；旧游标表保留以供核验/回滚。
- `V20261201_01/02`：旧实例的创建时间/完整覆盖边界保留可证明性；不可证明时不伪造 READY。
- `V20261202_01`：只回填 created_at 为 NULL 的实例；Snowflake ID 时间位超出合理范围的行不回填；只有尚无任何投影水位的 BLOCKED 行恢复为 PENDING。
- `V20261202_03`：旧租约迁移到 TRADE/0，保留账户+交易对交易租约语义；部署必须停掉所有旧版本节点，不能新旧租约 SQL 混跑。
- `V20261203_03`：普通通知 dedup_key 为 NULL；唯一索引允许多个 NULL，FACT_PENDING 任务才使用稳定 SHA-256 键。
- `V20261204_01`：历史执行记录 run_mode 保持 NULL，禁止从凭证当前模式反推历史 PAPER/TESTNET/LIVE。
- 规范版 `quantdb.sql` 中旧持仓唯一索引、租约旧唯一索引、成交游标源表结构与对应迁移前提相符。

### 本轮发现并修复

1. `V20261118_02__quant_live_recovery_mode.sql` 原来直接 `ADD COLUMN`，重复执行会因列已存在而失败。改为存储过程，先验证表存在，再检查列后添加；可安全重跑。
2. `V20261125_03__dual_hedge_signal_execution_snapshot.sql` 和 `V20261202_09__dual_hedge_reference_open_price.sql` 原来缺少轮次表存在性前置检查。已增加明确 SIGNAL 错误，避免在基础轮次表未部署时产生不清晰 DDL 错误。
3. `V20261203_01__dual_hedge_leg_status_length.sql` 原来无条件 MODIFY 两个字段，部分部署后若字段缺失/长度不足，无法安全重跑。改为检查表、字段存在性、VARCHAR 类型、长度和 NOT NULL；缺列时补建，长度不足/类型不符/可空时修正到 VARCHAR(40) NOT NULL DEFAULT 'NOT_STARTED'。

### 本轮提交

- `16eac6e464a75cfe716259276c16ed9afe716195`：恢复模式迁移幂等化。
- `549dee9e0d94fb9e5798ac26ecf9795fe19e0165`：双开信号快照迁移增加表前置检查。
- `3fea38ac0e55429e8f490e7e819f4d695c0d4d10`：参考开盘价迁移增加表前置检查。
- `8141f338f275700c73524c3506c5563c87e33926`：双开腿状态长度迁移改为可重复执行并处理部分部署状态。

### 尚未完成的迁移验收

- 当前 CI Run 89：`47387895272`，对应最新代码提交 `8141f338`；检查时 JDK 25 安装进行中，Maven 尚未开始。
- 当前工作流只执行 Maven 模块测试，没有实际执行全部历史迁移脚本，也没有在空库/部分升级库上做迁移重放。因此源码级幂等审查不能替代 MySQL 8.4 实际迁移演练。
- 未取得目标生产库的脱敏 SHOW CREATE TABLE、索引、数据量和重复键预检结果；不得直接在 LIVE 主库试跑 DDL。
- 仍需补充/执行空库建表、旧版快照升级、部分迁移后重跑、唯一索引冲突阻断、备份恢复演练。DDL 非事务性，任何失败都应按 Runbook 在独立 staging 恢复副本验证，不可假设自动回滚。

### 阶段标记

- [x] 主要策略隔离迁移源码审查
- [x] 历史 SINGLE 持仓和未知历史归属保持策略审查
- [x] 运行租约拆分迁移顺序及停机约束审查
- [x] 发现并修复 4 项迁移脚本可重跑/前置条件问题
- [ ] Run 89 最新 HEAD Java 25 + MySQL 8.4 完整测试
- [ ] MySQL 8.4 实际迁移重放与备份恢复演练
- [ ] 目标环境 schema drift 与历史数据唯一键预检

## 2026-12-05 迁移唯一索引定义与启动契约审查

### 新发现

此前迁移对唯一索引主要按索引名称判断存在性。MySQL 的 `information_schema.statistics` 同时提供索引列顺序、唯一属性和前缀长度；只核对名称会把同名但定义错误的索引误判为已迁移。

该问题涉及两条交易隔离约束：
- `quant_strategy_position_state`：`(instance_id, leg_key)` 唯一，确保同一实例的 SINGLE/LONG/SHORT 状态行不会互相覆盖。
- `quant_strategy_runtime_lease`：`(credential_id, symbol, lease_type, scope_strategy_id)` 唯一，确保 TRADE 与 COMPUTE 租约作用域不会冲突。

### 已实施修复

1. `V20261125_01__dual_hedge_position_state.sql`
   - 删除旧唯一索引前，先验证其定义确实为唯一的 `(instance_id)`。
   - 新索引已存在时，验证唯一属性、列顺序和非前缀列；同名错误索引触发 SIGNAL 阻断，不自动删除/重建未知约束。
   - 继续保留重复数据预检；历史行仍显式归入 `SINGLE`，不推断 LONG/SHORT。
2. `V20261202_03__strategy_runtime_lease_scope.sql`
   - 增加运行租约表存在性前置检查。
   - 删除旧索引前核验旧唯一索引结构。
   - 新作用域索引已存在时，验证唯一属性、列顺序和非前缀列；错误结构阻断迁移。
   - 仍保留旧版本节点必须全部停机的发布约束。
3. `ci-migration-idempotency.sh`
   - 加入 position state 和 runtime lease 的历史结构 fixture。
   - 验证两条迁移首次执行、二次执行、历史 SINGLE/TRADE/0 数据保留。
   - 主动构造同名错误唯一索引，确认迁移必须失败，不能误判通过。

### 相关提交

- `c632cd67a17a87d6e75b0c8471408e5a2aa9bdea`：持仓唯一索引定义检查。
- `0d80df1d8eba1c588b94ca7714ac181df90f5a0d`：运行租约唯一索引定义检查及表前置检查。
- `dc243022c1f4051b4aa1665ff28cab45a3fab131`：扩展 MySQL 迁移索引回归脚本。
- `483f0c51bdaecd2a7078e447de8c10b7db9a5b4c`：增加持仓索引前缀列阻断。
- `b9ee28754468c441d332f1d6942f8b9460363a91`：增加租约索引前缀列阻断。

### 自动化验证状态

- Run 97：`47389187704`，head SHA `b9ee28754468c441d332f1d6942f8b9460363a91`。
- MySQL 8.4 migration idempotency + index-contract step：已通过。
- Java 25 Maven 测试：执行中；日志尚未生成可读取的最终结果。
- Run 92（旧 head `61f9eb7`）仍在执行；其测试不包含本节新增索引契约修复，不能替代 Run 97。

### 阶段标记

- [x] 双开持仓唯一索引结构验证
- [x] 运行租约唯一索引结构验证
- [x] 错误同名索引必须阻断迁移的负向测试
- [x] MySQL 8.4 重复执行测试覆盖上述两项迁移
- [ ] Run 97 Java 25 Maven 完整测试结果
- [ ] LIVE 启动守卫对索引前缀/错误结构的运行时检测
- [ ] 全量历史迁移在空库、旧库、部分迁移库的矩阵演练
- [ ] 目标环境 schema drift、重复键与备份恢复验收

本节不调整整体代码实施和验证验收百分比：当前只证明新增迁移检查步骤通过，不代表全量 Java 测试或生产数据库迁移已验收。

### LIVE 启动守卫补充

- `LiveSchemaContractMapper.xml` 的 `uniqueContracts` 查询现在排除包含前缀列的唯一索引（`SUM(sub_part IS NOT NULL)=0`）。
- 这样即使某个唯一索引的列名和顺序看似匹配，只要它实际是前缀唯一索引，就不会被 LIVE 启动守卫认定为完整唯一性契约。
- 该改动由 Run 99（`47389430690`，head `b542bf0`）执行验证；截至记录时仍在运行，不能标记通过。

### 双开腿状态列约束进一步收紧

复核迁移与 LIVE 启动守卫时发现，腿状态列除了 VARCHAR(40) 外，还必须保证 NOT NULL，并保持默认值 `NOT_STARTED`。本轮补齐：
- LIVE 元数据查询同时要求 `is_nullable='NO'`。
- `V20261203_01` 在列长度、类型或可空性不符合要求时修正；即使长度和可空性正确，只要默认值不是 `NOT_STARTED` 也会修正。
- CI fixture 增加“正确长度但错误默认值”的部分 schema drift 场景，执行迁移后断言默认值恢复。
- 对应提交：`a53e3f779a08fc15ee19e386636a3a7f1c4283c0`、`ec2503dcb379b6955a3359f1c61ad8006d86c286`、`5663c385af68364f0c4f4db577b64f3495c0eddc`、`bfdae4bc8e4090a32fbe9794f85a2bae913a6014`。
- 最新 Run 103：`47389683126`，head `5663c385`；尚待 MySQL 迁移检查与 Maven 测试最终结果。

## 2026-12-05 双开轮次唯一约束与 LIVE 启动门禁

### 新发现

`V20261125_02__dual_hedge_round.sql` 的建表语句定义了三条唯一约束，但 LIVE 启动守卫此前没有逐条检查：
- `hedge_round_key`
- `(instance_id, symbol, entry_kline_open_time)`
- `active_scope_key`

同时，`CREATE TABLE IF NOT EXISTS` 不会给已存在的旧表补建缺失索引。若旧表已存在但索引不完整，原迁移重跑不会修复，LIVE 启动守卫也可能放行。

### 已实施修复

1. 双开轮次迁移新增结构校验与补齐过程：
   - 已存在的活动作用域列必须是正确的 STORED GENERATED VARCHAR(160+) 列，表达式必须引用 instance_id、symbol、status，并排除 CLOSED/ABORTED。
   - 缺失活动作用域列时按目标表达式补建。
   - 新增唯一索引前检查轮次 key、实例/交易对/K线身份、活动作用域是否存在重复数据；发现重复立即 SIGNAL 阻断，不删除或合并事实行。
   - 已存在同名索引时检查唯一性、列顺序和非前缀列；结构不符立即阻断。
   - 对已存在的表补齐三条缺失唯一索引。
2. LIVE 启动守卫新增三条双开轮次唯一索引契约，并检查关键身份列及生成列表达式。
3. 增加单元测试：缺少任一轮次唯一约束时 LIVE 启动必须失败，并提示 `V20261125_02`。
4. MySQL 8.4 CI fixture 改为“旧表存在但缺少活动作用域生成列和三条唯一索引”，验证迁移补齐、二次执行、活动/结束轮次的 NULL 作用域语义，以及同名错误索引阻断。

### 本节提交

- `1b3c23d065f77bd129af10c94ab8e718d71c6a82`：双开轮次迁移补齐唯一索引与生成列校验。
- `58b46a6040a68804cf8360412b53df44b605c8a2`：LIVE 启动守卫增加轮次索引契约。
- `7b439c776f7de3b695d715ebca0e02b39a541ed2`：检查轮次身份字段与生成列表达式。
- `ebcfa89b266a53ad687ac18248f3f43ff807263d`：新增轮次索引缺失时拒绝 LIVE 启动的测试。
- `b5b281ab8ac506cb44a7557adb3047839b851df0`：增加旧表升级、重放和错误同名索引负向测试。
- `16607cbd6c0463c7b115ab7d902cedb657b0f22f`：规避迁移 SQL 别名保留字歧义。

### 验证状态

- Run 110：`47390310618`，包含扩展后的 MySQL 迁移测试脚本；当时仍在初始化容器。
- Run 111：`16607cbd` 最新 SQL 别名修正对应工作流，待运行结果。
- Run 92/97 等旧提交 Maven 测试仍在运行，尚无可读取的最终结果。
- 尚未对真实目标库执行迁移；本轮只使用 CI 独立 MySQL 8.4 数据库。

### 阶段标记

- [x] 双开轮次三条唯一约束加入 LIVE 启动契约
- [x] 活动作用域生成列结构加入 LIVE 启动检查
- [x] 已存在轮次表缺失索引时可补齐
- [x] 唯一索引添加前检查重复数据并安全阻断
- [x] MySQL 8.4 旧表升级与重放测试已加入 CI
- [ ] Run 110/111 MySQL 迁移步骤通过
- [ ] 最新 Java 25 Maven 测试通过
- [ ] 全量迁移空库/旧库/部分迁移库矩阵演练
- [ ] 目标环境脱敏结构快照、重复键预检和备份恢复验收

## 2026-12-05 Maven 全量失败簇修复记录

### Run 92 基线结果

Run 92（head `61f9eb7`）完成后，Maven 汇总为 1675 tests、151 failures、320 errors、0 skipped。失败不是单一根因，主要包括测试夹具落后于当前结构、H2 未模拟 MySQL 函数、MyBatis XML 未加载、一个策略隔离依赖越界，以及若干断言未跟进现有投影语义。

### 已实施的修复

- `StrategyRuntimeSafetyTest`：将旧 `leaseValid` 反射字段改为 `LeaseSnapshot`，保留失租约立即 fencing 的断言。
- `StrategyEntryGuardServiceTest`、`StrategyFillSyncCursorMapperTest`、`LiveDispatchLeaseEpochSqlTest`、`LiveOrderDispatcherTest`：H2 测试显式提供 UTC 时间函数；需要真实 SQL 的 Mapper 测试加载对应 XML，而不是只注册 Mapper interface。
- `TradeDecisionRepositoryTest`：测试表补充生产 mapper 已使用的 `strategy_context` 字段。
- `TradingReconciliationService`：恢复历史订单快照提交后对决策日志的异步修复调用，保持日志失败隔离，不在数据库写事务内发送异步日志事件。
- `StrategySlopeTelemetryController`：改为依赖策略通用遥测订阅/监控端口；斜率 Hub/Monitor 实现端口，通用 runtime/controller 不再引用 `strategy.klineslope` 具体实现。
- `StrategyPositionProjectionAuditTest`：订单 fixture 使用显式列清单，避免表结构增加列后位置式 INSERT 失配。
- `StrategyPositionProjectionTransactionTest`、`StrategyPositionProjectionAuditTest`、`StrategyFillAuditServiceTest`：补充 H2 对 MySQL UTC_TIMESTAMP/DATE_FORMAT 的测试兼容；清除审计测试重复创建同一 lease 表的 fixture 错误。
- `TradeCycleMapperSqlContractTest`：断言改为实际输出的 `last_close_fill.trade_time`，不再检查不存在的 `ce.close_event_time` 字段。
- `TradeHistoryAssemblerTest`：更新冲突流的期望，要求首个冲突成交及同一账户/交易对/持仓方向后续成交全部保留为 UNKNOWN/RECONCILE_REQUIRED，不允许推断成有效周期。

### 最新自动化验证

- Run 132：`47392759083`，head `c00974e2`；MySQL 8.4 迁移步骤通过，Maven 仍执行中。
- Run 133：`47393397720`，head `aa91bf68`；包含成交周期 SQL 契约修正，执行中。
- Run 137：`47393560016`，head `c75a9c9c`；包含当前 H2 UTC 时间别名签名修正，刚触发，等待完整验证。
- Run 92 只作为失败基线，不作为当前代码的验收结果。

### 本阶段标记

- [x] 租约快照测试 fixture 更新
- [x] 策略遥测控制器依赖边界修复
- [x] 历史订单决策日志修复路径恢复
- [x] H2/MyBatis 测试夹具及 SQL mapper 加载修复（已提交，等待当前 CI 验证）
- [x] 成交周期投影审计测试 fixture/断言修正（已提交，等待当前 CI 验证）
- [ ] Run 137 Java 25 Maven 全量测试结果
- [ ] 根据新失败汇总继续逐簇修复，不删除测试、不降低交易安全断言
- [ ] 所有失败/错误归零并完成完整 Maven 构建


## 2026-12-05 后续未完成任务实施计划（按项验收）

### 基线

- 当前分支：`refactor/strategy-isolation-implementation-20261203`
- 基线 HEAD：`2d0ccd46a3ea438128aacb8333e68c0087076cc2`
- 最新 CI：Run 250（`47486574749`），Java 25 + MySQL 8.4。
- MySQL 8.4 migration idempotency：通过。
- Maven：失败，1,684 tests / 132 failures / 51 errors / 0 skipped。
- 当前失败分布不应直接解释为生产逻辑全部损坏；日志已显示多个独立簇，包括 H2 测试方言缺失、Mock 成交事实与订单执行量不一致、保护单快照夹具不符合严格身份校验、Runtime 并发测试超时，以及订单恢复/成交归属断言差异。

### 实施规则

1. 每个任务先记录根因和证据，再修改最小范围。
2. 生产交易安全约束不得为通过测试而放宽；尤其保护单身份匹配、成交完整性、UNKNOWN 不自动重放。
3. 测试夹具必须反映真实交易所事实；不得用不完整成交数据证明历史同步成功。
4. 每项修改完成后运行对应专项测试，再运行完整 Java 25 + MySQL 8.4 CI。
5. 只有对应验证通过后才将任务标记为完成；已提交但 CI 未验证的任务标记为“待验证”，不算完成。
6. 目标环境迁移、备份恢复、多节点和 Binance TESTNET 演练必须与 CI 结果分开记录。

### 分阶段任务清单

#### 阶段 1：基线与失败簇归因
- [x] 核对当前分支 HEAD 与最新 CI Run 250。
- [x] 确认 MySQL 8.4 迁移检查通过、Maven 测试失败。
- [x] 从 CI 日志识别保护单、成交对账、Runtime、H2 SQL、派发恢复等失败簇。
- [ ] 将全部失败按根因归类并确认每簇首要修复点。

#### 阶段 2：测试基础设施与事实夹具
- [ ] 修复 H2 测试数据库缺少 MySQL UTC 函数的问题，优先复用现有测试初始化方式，不增加生产兼容代码。
- [ ] 修复成交查询 Mock 与订单 executedQuantity 不一致的测试夹具。
- [ ] 修复 Mapper XML、测试表结构、MyBatis 元数据和 SQL 契约类错误。
- [ ] 修复测试中 Mockito matcher、派发租约和幂等记录初始化问题。
- [ ] 相关专项测试通过并取得 CI 证据。

#### 阶段 3：保护单服务与恢复安全
- [ ] 对照本地保护意图和交易所快照逐项核对字段，修正错误 Fixture 或真实映射缺陷。
- [ ] 修复 Algo 子订单身份、数量变化、部分成交、取消竞态的测试与实现问题。
- [ ] 验证 UNKNOWN 创建/取消状态不自动重放、不提前释放派发门禁。
- [ ] 保护单专项测试全通过；不得放宽 `protectionIdentityMismatchReason` 的身份检查。

#### 阶段 4：成交对账与持仓投影
- [ ] 修复历史订单/成交完整性测试，保持 `sum(fills.quantity) == executedQty` 的完整性约束。
- [ ] 修复 TESTNET/LIVE 成交归属补充与不可变事实冲突测试。
- [ ] 修复采集水位、历史区间、重复回放、持仓投影事务和审计测试。
- [ ] 对账、成交账本、投影专项测试全通过。

#### 阶段 5：Runtime 生命周期与租约安全
- [ ] 逐项定位 Runtime 安全测试失败，区分线程/异步等待 Fixture 问题与真实状态机问题。
- [ ] 修复关闭 Runtime、保护单清理、退出协调、异步清理证明和租约释放测试。
- [ ] 验证策略停止/删除不会释放仍有未决交易或保护操作的租约。
- [ ] Runtime 与租约专项测试全通过。

#### 阶段 6：通知、派发及其他公共能力回归
- [ ] 修复通知事实持久化、重试、账户快照和去重测试。
- [ ] 修复 LiveOrderDispatcher、ExecutionRecovery、UnifiedTradeExecution、取消恢复等测试。
- [ ] 验证开平仓日志、通知、幂等与恢复链路端到端一致。

#### 阶段 7：策略隔离与策略行为回归
- [ ] 完成新增/停止/删除策略独立性测试。
- [ ] 完成 `kline_slope_rate` 原有开仓、平仓、保护单、斜率/MA 与通知回归。
- [ ] 完成 `dual_hedge_slope` 双腿开平仓、容量预留、轮次状态、止盈止损和恢复回归。
- [ ] 完成依赖边界扫描，确认通用层不依赖具体策略实现。

#### 阶段 8：数据库、部署和最终验收
- [ ] Java 25 全量 Maven 测试归零并构建成功。
- [ ] MySQL 8.4 空库、旧库、部分迁移库和重复执行矩阵通过。
- [ ] 目标环境 staging clone、脱敏结构核对、备份恢复演练通过。
- [ ] 多节点租约并发/过期接管演练通过。
- [ ] Binance TESTNET 保护单清理、部分成交与 UNKNOWN 恢复演练通过。
- [ ] 最终代码差异、依赖方向、迁移、交易安全与两种策略回归全部验收。

### 本轮执行状态

- 阶段 1 的基线核对已完成。
- 已确认 Run 250 中 H2 的 `UTC_TIMESTAMP()` 缺失、部分 per-order fill Mock 为空但订单 executedQuantity 非零、保护单快照身份字段不一致等具体失败证据。
- 当前尚未完成任何新的生产代码修复；下一步先修测试环境/事实夹具中证据明确的问题，再处理生产行为失败簇。
- 整体完成率暂不重算：Run 250 仍有 183 个测试失败/错误，且旧文档的 95% 代码实施、58% 验收只是历史基准，不代表当前最新完成率。


### 2026-12-05 实施记录 1：测试夹具与成交投影 SQL

#### 已完成的代码修改

- [x] `70f4e78f834f7d6420be90cc2e7e2057db7be544`：`StrategyFillAllocationServiceTest` 的独立 H2 数据源补充 MySQL `UTC_TIMESTAMP()` / `DATE_FORMAT()` 测试函数。仅修改测试夹具，没有增加生产兼容代码。
- [x] `5e0653b32b4f0ec236b0d274bbc1a3c006c09ee4`：`TradingReconciliationTransactionTest` 两个历史订单同步用例补充与订单 `executedQuantity=1` 相匹配的逐订单成交事实；保留生产侧成交数量完整性校验。
- [x] `f71ddefac501e0abf6af53c6a5437bb7dc4e7965`：修复 `countUnprojectedStrategyFills` 子查询只投影成交身份字段、外层却读取 `f.trade_time` 的 SQL 缺陷；补齐订单账本和成交日志两路的 `trade_time`。
- [x] `1835981e4dc3318ad88d7046305a71249f0cbe59`：将成交账本审计 SQL 中 MySQL 专有的空值安全比较运算符改为等价的显式 NULL-safe 比较表达式，便于 H2 与 MySQL 使用同一查询语义；仅涉及 `reconcileLedgersPage` 查询。

#### 当前验证状态

- [ ] 上述 4 项修复的专项测试通过。
- [ ] 最新完整 Java 25 + MySQL 8.4 CI 通过。
- Run 253：`47487887167`，对应 H2 UTC 函数修复提交，检查时 Maven 运行中。
- Run 254：`47487917713`，对应历史订单成交 Fixture 修复提交，检查时 Maven 运行中。
- Run 255：`47488068735`，对应成交投影时间字段修复提交，检查时 Maven 运行中。
- Run 256：`47488127487`，对应审计 SQL 空值比较修复提交，检查时 Maven 运行中。
- 四个 CI 均已通过 JDK 25 初始化及 MySQL 8.4 migration idempotency 步骤；Maven 结果尚未完成，暂不把这些修复标记为验证通过。

#### 阶段进度

- 阶段 1：基线核对完成；全量失败逐条归因仍在进行。
- 阶段 2：已提交 4 项修复，均待 CI 验证；其余 H2 Mapper、MyBatis、Mockito、派发 Fixture 问题尚未处理完。
- 阶段 3 至阶段 8：尚未完成，按上方计划顺序继续。
- 本轮没有修改保护单生产身份校验、UNKNOWN 重放规则或成交完整性门禁。


### 2026-12-05 实施记录 2：修复历史订单 Fixture 编译与身份错误

#### CI 根因

- Run 258（`47488193634`）和 Run 259（`47488246149`）均未进入 Maven 测试执行阶段，失败原因是 `TradingReconciliationTransactionTest` 测试源码编译错误：`beforeSync` 在该测试方法中未声明。
- 该错误由上一轮新增逐订单成交 Fixture 时遗漏局部时间变量造成，属于本轮测试修改引入的编译回归，不是生产代码缺陷。
- 检查同一测试方法的订单事实后，发现订单快照 ID 为 `78`，Fixture 却 Stub 了 `404`，且方向为 BUY；这与快照的 SELL 订单不一致。即使修复编译，也会造成成交查询没有命中对应 Stub 或事实不匹配。

#### 修复

- [x] 在 `confirmedFlatAccountPositionIsNotRolledBackByLaterOrderFailure` 中声明 `beforeSync`，供逐订单成交时间使用（已由后续提交 `b2321f875ebb77400eb4b0a482132257dd6fdcb1` 修正）。
- [x] 将该测试成交 Stub 的订单 ID 从 404 改为 78，成交方向改为 SELL，并使成交事实与订单快照 ID/方向一致；提交 `4661ad743864533213ac2c01414765ea43002274`。
- [ ] Run 261（`47488595020`，head `b2321f875ebb77400eb4b0a482132257dd6fdcb1`）仍在执行，尚无最终验证结论。
- [ ] Run 262（`47488909777`，head `4661ad743864533213ac2c01414765ea43002274`）已触发，等待完整 CI。

#### 本项状态

- 测试源码编译错误已修复并提交。
- 订单成交 Fixture 的订单身份/方向不一致已修复并提交。
- 两项均待最新 Java 25 CI 验证，暂不标记为验收完成。
- 此次暴露出此前实施记录将“补齐逐订单成交事实”描述为完成过早；后续记录将严格区分“代码已提交”和“CI 已验证”。


### 2026-12-05 实施记录 3：保护单身份校验失败定位

#### 失败证据

Run 250 的保护单失败日志显示，部分测试在 `ProtectionOrderService.confirmOnExchange` 中因保护单身份字段不匹配而失败。生产身份规则包括 clientAlgoId、symbol、algoId、orderType、quantity、triggerPrice、side、position mode、closePosition 和 workingType。

检查测试 Fixture 后确认存在至少一类明确问题：`v3HardStopUsesMarkRoiAndPersistsMarkWorkingType` 复用的 `snapshot(...)` helper 将 triggerPrice 固定为 99，而该用例期望新保护单触发价为 99.01；`unifiedStopPriceRoundsLongUpAndKeepsLegacyFloor` 使用的 11 参数快照构造器没有提供 reduceOnly/closePosition，导致身份模式字段为 null。其他失败用例仍需按实际 mismatch reason 逐项核实，不预先推定全部都是 Fixture 错误。

#### 修改

- [x] `ProtectionOrderService.confirmOnExchange` 的严格身份检查保留原规则，只将异常信息补充为实际 mismatch 字段，避免仅返回笼统错误；提交 `8621951f4f6a24820321f33b7f604421380e7e5e`。
- [ ] 根据新 CI 输出的 mismatch 字段修复对应测试快照；不放宽身份校验。
- [ ] 逐项核实 Algo/子订单 ID、部分成交和取消竞态测试，保留 UNKNOWN 与触发中门禁。
- [ ] 保护单专项测试通过。

#### CI 状态

- Run 250：保护单错误簇已从原始日志确认，但该提交是旧基线，仅用于归因。
- Run 263：`47488957274`，head `7396c5ec85679afcff14a348c1661d1891d25afa`，执行中；包含历史订单 Fixture 纠正。
- 本次身份 mismatch 诊断改动提交 `8621951f4f6a24820321f33b7f604421380e7e5e`，等待对应 CI。

#### 阶段状态调整

- 阶段 2：H2 函数、成交时间字段和 NULL-safe SQL 修复已提交；历史订单 Fixture 编译/订单身份修复已提交；尚未获得这些修改在同一最新 HEAD 上的完整 Maven 通过证据，因此阶段 2 仍为进行中。
- 阶段 3：开始处理；当前仅完成可观测性诊断改进，保护单专项测试尚未通过。
- 不把 Run 258/259 的编译失败当作保护单生产逻辑失败；这两个 Run 的 Maven 在 testCompile 阶段即停止。



### 2026-12-05 实施记录 4：保护单测试事实修正与通知 Outbox 回归

#### 保护单测试修正（已提交，待 CI）

- [x] `c4b9ec452226e5a600714f828fc0071d7343513d`：修正 v3 Hard Stop 测试快照，触发价来自实际保护单请求；补齐 unified stop 快照的 `reduceOnly=true`、`closePosition=false`。
- [x] 同一提交：首止盈测试的新保护单快照数量从真实下单请求读取；断言改为验证交易所旧单/新单事实均被查询，并按 `firstRemaining=0.8` 验证剩余保护数量。
- [x] 同一提交：UNKNOWN 配置派发测试改为断言抛出阻断异常，确认不执行配置重放。
- [x] 同一提交：撤单与 FINISHED Algo 竞态测试改为验证子单已确认成交后本地状态为 `FINISHED`、派发票据确认，而不是仍期望 `WORKING`。
- [x] 同一提交：部分成交撤单测试的本地初始状态改为 `WORKING`，使其实际覆盖撤单期间成交的流程。
- [x] `29eb1dc99209e26825b09181b79aac8cc252e05e`：算法订单身份冲突异常补充本地/交易所 `clientAlgoId` 和 `algoId`，用于定位身份冲突；不改变身份校验规则。
- [x] `2b5262b3d416a434e2485ec23b9f923b16594f96`：修正 v3 测试请求捕获位置，从 `placeProtectionOrder` 捕获 stopPrice，再构造对应交易所快照。
- [ ] 上述保护单测试修改取得最新 Java 25 CI 通过证据。
- [ ] 根据增强后的身份字段诊断，继续修复 Hard Stop replacement 的 Algo 身份冲突。
- [ ] 继续核实启动恢复重试、部分成交、UNKNOWN 和取消竞态剩余测试。

#### 通知与邮件 Outbox（代码已提交，待 CI）

- [x] `abb293a4d3c26041c816171ea8414285f12b59be`：LIVE 平仓系统通知和邮件通知使用稳定订单幂等键入队。
- [x] `cf1163aa993ce95673eadf51f6f4f3f74f952773`：补充平仓通知幂等及无邮箱配置时保留待核验任务的测试。
- [x] `55896af34d135338ae2e7a0a1a060038514a8a16`、`37f1ff7cf218aca5133234d6983bdd9fa5caaf70`、`d84455edcc59319a0a0007bb96eeea7952e62238`、`28b11e3c317915de4a973e4e65b4f64cf8695b67`、`1c10ebcfaff42a3be40c2fcf2930bafedcfdb434`：补充 PAPER 平仓持久化通知任务、重试处理及对应测试；PAPER 平仓入口使用持久化执行幂等键。
- [ ] LIVE/PAPER 平仓系统通知、邮件 Outbox、事实待核验和重试专项测试通过。
- [ ] 核实通知去重记录与 PENDING/RETRY/SENDING/SENT 状态组合，确保事实任务不会在子 Outbox 未完整入队时提前完成。

#### 成交对账失败簇的下一步定位

Run 265（旧 HEAD）仍显示成交对账测试错误，不能据此断言当前 HEAD 仍有同样结果。已从失败测试源码确认后续需要核对的夹具：

- [ ] 历史订单手动同步测试必须提供与订单 `executedQuantity` 一致的逐订单成交事实，并模拟成交账本写入成功；同步结果的 tradeCount 断言应与实际接受的成交事实一致。
- [ ] LIVE 冲突成交测试应 Stub 实际调用的 `captureOnly`，不能只 Stub 未走到的 `attribute`。
- [ ] 已存在成交事实的重放测试需补齐一致的手续费资产字段，避免把可安全补充的字段误当作不可变事实冲突。
- [ ] TESTNET 成交归属补充、历史区间边界和采集水位问题，依据最新 CI 日志继续归因；不得放宽逐订单 `sum(fill.quantity) == executedQuantity` 门禁。

#### 当前阶段状态

- 阶段 1：基线与失败簇归因已建立；全量失败簇尚未全部完成归因。
- 阶段 2：H2 函数、成交投影 SQL、历史订单 Fixture 已提交；仍待最新 CI 验证和其他 Mapper/Mockito Fixture 清理。
- 阶段 3：保护单身份诊断及一批测试夹具修正已提交；保护单专项测试尚未通过。
- 阶段 4：已定位部分成交事实、历史区间、成交归属测试的夹具风险；未完成。
- 阶段 5：Runtime 生命周期、异步清理和租约测试未完成。
- 阶段 6：LIVE/PAPER 平仓通知 Outbox 改造及测试已提交，尚未获得 CI 通过证据。
- 阶段 7：两策略行为回归和隔离依赖扫描未完成。
- 阶段 8：数据库矩阵、目标环境恢复、多节点和 TESTNET 演练未完成。
- Run 265（`47489174839`）为旧 HEAD 失败；Run 269～282 多次因后续提交触发并发取消，不计作通过或测试失败。最新验证必须以当前分支最新 HEAD 对应的完整 CI 结果为准。
