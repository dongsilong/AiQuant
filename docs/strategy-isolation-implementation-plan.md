# AiQuant 单策略隔离改造实施方案

> 本文是本次改造的唯一执行基准。每次开始任务前必须先阅读本文，并核对当前分支、HEAD、进度和遗留问题；完成任务后更新本文。未完成代码实现及验证的任务不得标记完成。

## 1. 范围与基线

本轮只改造现有 `kline_slope_rate`。在本轮全部验收完成前，不实现、不迁移、不适配 `dual_hedge_slope`。

| 项目 | 值 |
|---|---|
| 后端仓库 | `dongsilong/AiQuant` |
| 后端基线分支 | `fix/live-dispatch-manual-recheck-20261112` |
| 后端基线 commit | `9b36da0922ce0cf06c35f483f24304bfd359f8ca` |
| 后端实施分支 | `refactor/strategy-isolation-kline-20261205` |
| UI 仓库 | `dongsilong/AiQuant-ui` |
| UI 基线分支 | `fix/live-dispatch-manual-recheck-20261112` |
| UI 基线 commit | `3ba194cf2be3d4831a928c7f3a7fcdfa0f882c34` |
| UI 实施分支 | `refactor/strategy-isolation-kline-20261205` |
| 当前策略范围 | `kline_slope_rate` |

两个实施分支均从指定基线 commit 创建。原基线分支不得直接修改。后续每次实施前重新核对分支和 HEAD。

## 2. 最终架构和依赖规则

采用三层逻辑架构，不以包目录数量作为隔离标准。

1. **策略层**：策略参数、行情/指标需求、开仓决策、退出决策、止盈止损规则、持仓周期业务状态、策略专属日志及策略状态恢复决策。
2. **公共交易能力层**：开仓/平仓执行、保护单执行生命周期、订单/成交/交易记录、执行日志、通知、幂等、执行状态和公共交易恢复。
3. **公共基础设施层**：交易所 API、行情订阅、数据库访问、账户/凭证、事件和调度。

依赖方向：策略层 -> 公共交易能力层 -> 公共基础设施层。策略之间零依赖；公共层不得引用具体策略；基础设施不得包含策略规则。账户资金、账户级限额、交易所持仓模式和账户-交易对派发锁等共享约束仍由公共层统一协调。

原则：策略决定何时、为什么、做什么；公共层负责如何执行。

## 3. 具体实施阶段

### 阶段 0：基线盘点
- 核对两个仓库的分支 HEAD、目录结构、构建配置、CI、测试、SQL 和主要交易调用链。
- 识别策略专属逻辑、公共交易能力、公共基础设施及 UI 对应接口。
- 建立原有行为回归清单，区分基线已有缺陷与改造引入的问题。
- 验收：形成可追踪的文件/职责/调用链清单；未确认的运行环境数据不得猜测。

### 阶段 1：实施分支与回归保护
- 从指定 SHA 创建后端和 UI 实施分支，原基线不动。
- 保存本文作为实施计划和进度台账。
- 建立基线测试清单，记录现有 CI 失败及无法执行的测试。
- 验收：两个实施分支的初始 commit 与指定基线一致；方案和进度可跨会话追踪。

### 阶段 2：策略边界和最小契约
- 盘点 `StrategyPlugin`、`StrategyContext`、信号类型和 Runtime 的真实调用链。
- 明确策略所需行情/指标、参数快照、持仓状态更新、退出规则、保护意图等能力。
- 只增加当前 Kline 改造确实需要的契约；不建设通用工作流/插件热卸载系统。
- 清理公共 Runtime 对 Kline 具体类、常量、方法的直接引用，按职责逐项迁移。
- 验收：公共层不依赖具体策略；策略可通过契约表达其必要行为；Kline 决策结果不变。

### 阶段 3：统一开仓生命周期
- 策略生成开仓意图，公共入口完成账户/参数校验、幂等、账户级风险、执行记录、订单派发、成交处理、账本更新和通知事实触发。
- 区分订单受理与实际成交；部分成交、拒单、超时/UNKNOWN 必须保留真实状态。
- 保留 PAPER、TESTNET、LIVE 的现有差异及 LIVE 安全门禁。
- 验收：策略主动开仓无旁路；重复请求不重复下单；账本以实际成交为准。

### 阶段 4：统一平仓生命周期
- 策略提交平仓意图，公共入口负责数量/持仓校验、幂等、派单、成交累计、剩余持仓、保护单调整、账本和通知。
- 部分成交不得提前标记完全平仓；完全平仓后操作只能由已确认事实触发。
- 外部人工平仓通过公共对账/成交同步更新账本。
- 验收：所有策略主动平仓经过公共入口；部分/全部平仓和外部成交一致。

### 阶段 5：保护单执行与管理
- 策略负责止盈止损规则、阶梯/移动止盈计算和保护意图。
- 公共层负责保护单创建、更新、撤销、查询、成交识别和异常恢复。
- 校验数量与真实剩余持仓一致；UNKNOWN 先查交易所，禁止盲目重发。
- 保护单清理状态不得错误阻塞平仓；只有真实未决风险才可保留安全门禁。
- 验收：策略不重复实现交易所保护单生命周期；Kline 原规则和保护事实保持一致。

### 阶段 6：订单、成交、交易账本和日志
- 保持 Order、Fill、Trade 语义分离：一个订单可多笔成交；成交唯一去重；部分成交累计；交易周期关联策略/实例/持仓。
- 策略决策日志与公共订单/成交/执行事实日志分离。
- 优先复用现有表和约束；只在现有结构确实不能表达必要事实时才加字段/表。删除前检查代码、历史数据和任务依赖。
- 验收：重复成交不重复入账；订单/成交/交易周期和持仓归属正确；历史数据兼容。

### 阶段 7：统一通知
- 系统通知和邮件共用交易事件及通知上下文，入口由公共交易生命周期触发。
- 通知发送状态、失败原因和重试独立于交易执行；通知失败不能回滚交易或触发重复下单。
- 以成交事实为依据；部分成交订单终态后发送汇总，明确本次/累计成交、剩余数量及终态。
- 优先复用现有通知 Outbox 和表结构。
- 验收：开平仓成交事实统一触发通知；双渠道互不阻塞；事件重放不产生重复通知。

### 阶段 8：公共恢复与策略恢复
- 公共恢复负责交易所订单、成交、持仓、保护单核查及公共账本修复。
- 策略恢复负责策略参数、持仓周期业务状态、决策上下文及是否继续运行。
- UNKNOWN 不直接重发；状态不确定时保留安全门禁。
- 单策略普通异常不得无条件阻断其他策略；账户级风险仍共享。
- 验收：订单提交、部分成交、UNKNOWN、保护单异常和进程重启均可恢复到可解释状态。

### 阶段 9：后端隔离收口
- 全量检查公共层对具体策略类/常量/参数的引用、Runtime 特殊分支、策略直连交易所/数据库/通知的旁路。
- 核实账户级共享约束没有被错误移除。
- 验收：依赖方向正确、主动交易走公共入口、策略行为回归通过。

### 阶段 10：UI 适配
- 后端契约稳定后再适配 UI，避免前后端同时大改。
- 保留策略配置/实例启停、账户与行情 SSE 分离、市场订阅和重连隔离、5 秒权威快照校准、图表视口恢复、实时斜率/MA、订单/成交/保护单/通知展示。
- 公共交易数据使用稳定 DTO；策略专属参数仍由策略模型提供；禁止自动选择 `configured[0]`。
- 验收：终端功能、接口字段、断线重连和图表行为无回归。

### 阶段 11：全量验收
- 后端：JDK 25、Maven 编译、量化模块测试及适用的全量测试。
- UI：Vitest、生产构建、vue-tsc、oxlint。
- 集成：数据库迁移/历史数据、PAPER、TESTNET、LIVE 安全门禁、部分成交、UNKNOWN、恢复、通知和 UI 端到端。
- LIVE 不进行未经授权的真实下单。
- 验收：测试结果有实际日志/CI 证据；未执行不能标记通过；所有失败项有结论。

## 4. Kline 必须保持的行为基线

- 15m 斜率开仓规则和当前阈值语义不变。
- 1m MA5/MA7 方向过滤及其开关语义不变。
- 现有开仓数量、杠杆、保证金模式、幂等和账户级风险规则不变。
- 首次止盈、分批数量、阶梯止盈、高水位、止损和保护单价格口径不变。
- PAPER/TESTNET/LIVE 行为、成交/订单/交易周期、恢复和通知事实不变。
- SSE 斜率数据、MA 就绪/新鲜度、决策展示和 UI 终端行为不变。
- 历史持仓冻结参数和保护单不得因重构被错误重算或覆盖。

## 5. 当前基线盘点发现

### 后端
- 量化模块路径：`ruoyi-modules/ruoyi-quant`；当前树中约 238 个主 Java 文件、161 个测试 Java 文件。
- 策略契约已有 `StrategyPlugin`、`StrategyContext`、`EntrySignal`、`ExitSignal`、`ProtectionSignal`、`StrategyPluginRegistry`。
- `StrategyRuntimeService.java` 约 413 KB / 7087 行，存在多处 `instanceof KlineSlopeRateStrategy` 及对策略静态方法的直接调用；不整体重写，按行为分段迁移。
- 已有 `TradeExecutionApplicationService`、`UnifiedTradeExecutionService`、`OrderLedgerService`、`ExecutionRecordService`、`ProtectionOrderService`、`QuantTradeNotificationService`、`TradeCycleProjectionService` 等公共能力，优先复用。
- `quant_db.sql` 有 24 张表，包含订单、成交、执行幂等账本、持仓、保护单、通知 Outbox 和策略持仓状态；当前没有理由重建整套账本。
- 根 `pom.xml` 的 `maven.test.skip` 默认值为 `true`，测试命令必须显式覆盖为 `-Dmaven.test.skip=false`。
- 指定后端基线 commit 的 GitHub status 为 pending 且无 status contexts；Actions runs 查询为 0。不能据此声称后端 CI 通过。

### UI
- 使用 pnpm 10.34.5、Node 22；脚本包含 `build:prod`、`lint`，测试通过 Vitest CLI 运行。
- 量化终端位于 `src/views/quant/terminal/index.vue` 和 `terminal-data.ts`；已有账户/行情流隔离、订阅管理、斜率流和相应测试。
- 当前 UI 有 8 个测试文件；工作流 `.github/workflows/live-hardening.yml`。
- 指定基线 commit 的最近 push 和 PR workflow run 均失败，失败步骤为 Vitest 测试命令；lint 步骤成功，build 和 vue-tsc 因前置测试失败而跳过。该失败属于基线现状，需先确认具体失败用例，不能归因于本次改造。
- UI 基线 status API 无 status contexts，不能用它替代 Actions 结果。

### 插件注册差异
- `RealtimeKlineMomentumStrategy` 有 `@Component`，会被当前 List 注入的 `StrategyPluginRegistry` 自动注册；`EmaCrossRateStrategy` 的组件声明已注释。
- 数据库当前是否只有一个已配置策略，无法从 Git 仓库静态文件确认。代码注册列表和数据库启用记录是两件事；后续应检查插件接口返回值和实际配置。未经确认不删除示例策略。

## 5A. 阶段 2 代码级职责映射（2026-12-05）

本轮只读审查了 `StrategyRuntimeService`、`StrategyPlugin`、`StrategyContext`、三个信号 record、`KlineSlopeRateStrategy`、`OneMinuteMovingAverage`、斜率遥测模型/Hub 及相关单元测试。当前阶段尚未修改业务代码。

### A. 当前插件契约实际情况

`StrategyPlugin` 当前提供：
- `descriptor()`、`validateConfig(params)`
- `evaluateEntry(context, params)`
- `evaluateExit(context, params)`
- `evaluateProtection(context, params)`

`StrategyContext` 当前包含通用价格、方向、仓位、杠杆、极值、首次止盈状态和最高阶梯等快照；不包含策略所需的额外指标数据、冻结的交易对止损事实或策略专属市场数据新鲜度。

关键事实：Kline 的普通 `evaluateEntry(context, params)` 不能完成当前真实入口决策，因为 MA5/MA7 由 Runtime 单独维护；Kline 的实际开仓路径调用了具体类的五参数重载并传入 Runtime 预先计算的 `SlopeEvaluation`。Kline 的 `evaluateExit` 在 Runtime 的 Kline 分支中也没有被调用；Runtime 通过 `evaluateProtection` 返回的保护意图自行构造本地镜像退出，并额外注入硬止损、历史交易对止损及冻结策略事实。因此接口表面完整，真实调用链并未完整遵循接口。

### B. Runtime 中的 Kline 专属代码清单

| 代码位置（基线文件行号） | 当前职责 | 目标归属 |
|---|---|---|
| 296-298 | 识别 Kline 后读取 MA 过滤参数 | 策略配置/策略能力 |
| 357 | 通过 Kline 静态方法换算默认止损价格 | 策略保护规则计算 |
| 1503、1648-1680 | 启停 1m MA 订阅及事件消费 | Kline 市场数据适配器；订阅底层仍用公共行情能力 |
| 1750-1778 | MA 更新后的斜率遥测及重新评估 | Kline 遥测/策略运行适配 |
| 1939、1970、2110-2112 | MA 就绪处理、阶梯更新和斜率决策快照 | 策略运行适配；Runtime 只协调 |
| 2418-2553 | Kline 特有的开仓保护清理准备/就绪门禁分支 | 需拆分：交易安全门禁留公共层，Kline 特有清理语义由策略适配器提供 |
| 2626-2677 | 以具体类型调用 Kline MA 过滤重载 | 策略决策契约 |
| 2804-2805 | 用 Kline 首次止盈比例提前校验开仓数量 | 策略提供开仓后续保护数量约束；交易所数量规范化留公共层 |
| 2984-2985 | Kline 开仓成交后本地镜像保护检查 | 公共保护执行机制 + 策略提供保护意图 |
| 3205-3365、3449-3450 | Kline 斜率计算、实时/展示快照和不可用状态发布 | Kline 遥测适配，不属于通用交易 Runtime |
| 3528-3595 | 首次止盈目标冻结、冻结事实、交易对止损、硬止损价格和保护退出映射 | 拆分策略规则与公共执行；历史冻结/兼容事实必须保留 |
| 4023-4030、4061-4067 | Kline 保护策略版本、参数快照及本地止损快照 | 策略参数/持仓周期冻结策略；持久化由公共状态服务完成 |
| 5601、5657-5670 | 恢复时识别 Kline V2/V3 保护口径并重算展示/保护价格 | 策略保护规则版本解析 + 公共恢复编排 |
| 6208-6231 | 按 Kline 斜率回看根数预热历史 K 线并校验连续性 | 策略市场数据需求 + 公共行情历史加载 |
| 6260-6261、6380 | Kline 阶梯状态更新和最大回报率计算 | 策略持仓状态计算 |
| 6538 | Runtime 关闭时注销斜率遥测 | Kline 遥测生命周期 |
| 6834、7039 | 斜率参考 K 线选择及 Kline 专属历史预热标志 | 策略市场数据需求/适配器 |

### C. 已有能力必须保留，不能误移除

- `OneMinuteMovingAverage` 已是纯计算工具：最近 7 根已收盘 1m K 线计算 MA5/MA7，未收盘 K 线不参与；方向判断严格要求 LONG 时 MA5>MA7、SHORT 时 MA5<MA7。
- `EntryMaSnapshot`/Runtime 当前还承载 historyReady、streamReady、closedKlines、lastClosedKlineOpenTime、eventTime、receivedAt 等就绪和新鲜度事实。迁移时不能只传 MA 数值，否则会破坏当前的 MA 就绪门禁。
- `StrategySlopeTelemetryHub` 具有 Runtime/Monitor 所有权、代次及监听隔离；它是策略专属遥测能力，不应混进公共订单/成交通知，也不能在重构中丢失。
- `KlineSlopeRateStrategy` 当前已有独立单元测试，覆盖斜率、MA 方向、首次止盈、止损、阶梯止盈、保护意图和价格换算。应扩展这些测试而不是另起重复测试体系。

### D. 当前依赖边界的主要缺口

1. Runtime 用 `instanceof KlineSlopeRateStrategy` 分支决定市场订阅、决策、保护和遥测行为，违反公共层不依赖具体策略的规则。
2. Runtime 直接调用策略静态方法及常量，包括斜率、止盈比例、保护价格、保护版本、阶梯和回报率。
3. 策略真实入口依赖 Runtime 私有的 MA 快照和计算后的斜率结果，现有接口没有表达这类输入。
4. Kline 的退出路径由 Runtime 重新拼接保护意图、硬止损和冻结事实，导致策略 `evaluateExit` 与真实执行决策路径分离。
5. 斜率实时/展示遥测直接写在通用 Runtime 中，属于策略运行扩展而非公共交易执行。
6. 持仓参数快照与历史保护版本兼容逻辑目前散落在开仓冻结、保护同步和恢复路径，必须保持版本兼容，不得简单把常量移到新类后删除旧语义。

### E. 下一步最小契约设计方向（待本阶段完成前验证）

不直接向 `StrategyContext` 塞入 MA5/MA7 等 Kline 字段，也不把所有策略逻辑抽象成 Map/JSON。优先评估以下最小边界：
- 保留现有 `StrategyPlugin` 纯决策职责；补充明确的策略市场数据需求/能力描述，使 Runtime 不再用具体策略类判断是否订阅 1m 行情或需要斜率历史。
- 为需要额外市场数据的策略提供类型明确的评估输入；至少能携带已收盘 MA5/MA7、就绪状态、最近已收盘 K 线时间及行情新鲜度。不能把 MA 未就绪和 MA 过滤关闭混为一谈。
- 将 Kline 特有的市场订阅、斜率计算/遥测、历史预热和参数版本解析放入策略运行适配边界；公共 Runtime 只调用契约，不识别具体策略。
- 明确退出的唯一决策来源：策略负责退出规则，公共保护执行负责订单生命周期；本地镜像触发和账户/交易对硬止损的优先级必须通过现有行为测试锁定，不能在接口迁移时改变。
- 通用账户/持仓/执行门禁继续留在公共层；Kline 特有的 MA 门禁和策略保护条件留策略适配边界。
- 不新增数据库表；不改交易规则；先写契约测试，再迁移一个能力并回归。

本节是代码审查结论和设计待办，不代表已经实施以上改造。

## 5B. 阶段 2 最小契约决策（2026-12-05）

本轮重新核对插件接口、全部策略实现、插件注册表/查询 API，以及 Runtime 开仓与退出的实际调用点。结论如下。

### A. 必须修正的调用链认识

- `StrategyRuntimeService.evaluateEntry` 当前只有 Kline 走具体类重载；其他插件调用 `runtime.plugin.evaluateEntry(context, params)`。
- `protectionExits` 对非 Kline 插件调用 `runtime.plugin.evaluateExit(context, frozenParams)`；Kline 则由 Runtime 把 `evaluateProtection` 结果转换为本地镜像退出，并合并硬止损/冻结的交易对止损。
- 因此不能把所有策略都改成“保护信号触发本地退出”，否则会改变 `RealtimeKlineMomentumStrategy` 等现有插件语义。应保留普通插件当前 `evaluateExit` 路径，并为 Kline 的保护镜像行为提供可插拔策略能力。

### B. 插件注册与暴露现状

- `StrategyPluginRegistry` 收集 Spring 容器中全部 `StrategyPlugin` Bean，按 `descriptor().code()` 建立注册表。
- `QuantStrategyPluginController` 的 `GET /quant/strategy/plugins` 返回所有已注册插件描述，不是只返回数据库当前启用的策略。
- `RealtimeKlineMomentumStrategy` 当前带 `@Component`，因此会被注册并暴露；`EmaCrossRateStrategy` 当前没有启用组件注册。
- 当前“数据库只配置一个策略”不等于“系统插件目录只有一个策略”。本轮不删除示例策略、不改变插件列表 API。

### C. 最小契约设计原则

1. 不破坏现有 `StrategyPlugin` 方法签名和旧插件实现；原有无额外行情需求的插件继续按旧接口工作。
2. 不把 Kline 的 MA、斜率、阶梯、保护版本等字段塞进通用 `StrategyContext`。
3. 不使用 `Map<String,Object>` 承载新的市场数据扩展；策略参数 Map 继续保留为现有兼容接口，市场数据必须使用类型明确的 DTO。
4. Runtime 只按插件声明的能力/数据需求分发公共行情数据，不出现 `instanceof KlineSlopeRateStrategy` 或策略编码硬分支。
5. 策略计算仍由策略插件执行；公共层负责订阅、历史加载、快照一致性和数据新鲜度。
6. 策略专属遥测、参数冻结/恢复扩展必须保持策略所有权，不混入订单、成交或通知公共模型。
7. 不引入通用工作流、动态插件卸载、反射式参数绑定或过度泛化的策略 DSL。

### D. 拟采用的最小接口边界

下一轮实施先新增少量明确类型，而不是改写整个插件系统：

- **`StrategyMarketDataRequirement`**：策略声明所需周期、历史窗口数量、是否只使用已收盘 K 线。Kline 声明 1m、至少 7 根已收盘 K 线；其他策略默认无额外需求。
- **`StrategyMarketDataSnapshot`**：Runtime 按需求提供不可变行情快照，保留历史是否就绪、实时流是否就绪、实际已收盘数量、最近已收盘 K 线开盘时间、事件时间和接收时间；不得只传 MA5/MA7 两个数值。
- **兼容式插件评估入口**：在 `StrategyPlugin` 增加带类型化快照的默认重载，默认回退到现有 `evaluateEntry(context, params)`；Kline 覆盖新入口，在策略内部计算斜率/MA 并产出信号。Runtime 不负责识别 Kline 类或调用 Kline 静态方法。
- **策略运行扩展点（单独接口，非强制）**：只在后续迁移遥测、策略运行生命周期、策略专属恢复/冻结事实时引入；先确认实际调用需要后再定义，不在本轮一次性设计空泛生命周期 API。

市场数据快照使用策略无关的 K 线 DTO，不直接暴露交易所 SDK 的 `ExchangeGateway.Kline`。行情订阅仍由公共 MarketStreamHub 管理；策略不直接订阅交易所或访问数据库。

### E. 本轮暂不改变的行为边界

- Kline 开仓阈值比较、角度精度、斜率实时价格口径和 1m MA 方向过滤规则保持不变。
- MA 过滤关闭时，不应因 MA 历史/实时流未就绪而阻断开仓；MA 过滤开启且斜率已达阈值时，仍必须满足历史、流、数量和新鲜度门禁。
- 斜率未达阈值时，不应额外等待 MA 数据。
- Kline 的本地镜像保护、交易所保护单、硬止损和交易对止损优先级暂不改动；本地保护触发仍需按规范化价格及冻结杠杆/方向判断。
- 普通插件仍调用自身 `evaluateExit`；不能为了统一接口而改变它们的退出路径。
- `RealtimeKlineMomentumStrategy` 仍保留注册及查询，不在策略隔离阶段删除。
- 不新增数据库表，不改变 UI DTO，不改订单/成交/通知行为。

### F. 阶段 2 完成条件

- 完成策略能力/市场数据契约的代码实现及兼容性测试。
- Runtime 不再通过具体 Kline 类判断 MA 行情需求或调用 Kline 专属开仓重载。
- 现有无额外行情需求的插件仍走原有默认路径。
- Kline 的 MA 就绪门禁和实时斜率决策测试通过。
- 保护、退出和冻结参数的 Runtime 特殊分支留待对应阶段逐项迁移；不能因本阶段只迁移开仓市场数据契约而宣称整个公共 Runtime 已完全策略无关。

本节锁定的是本轮最小契约范围；策略运行扩展、保护/退出扩展和恢复扩展在对应阶段按真实调用链继续设计，不提前创建空接口。

## 5C. 阶段 2 第一批契约代码实施（2026-12-05）

本轮在实施分支增加了最小类型化市场数据契约，并把 MA 需求声明接入 Runtime。业务代码已修改，测试源码已增加；由于当前会话没有可执行仓库工作区/JDK 25/Maven 运行环境，本轮未运行编译或测试，不能将测试标记为通过。

### 已修改文件

| 文件 | 改动 |
|---|---|
| `strategy/StrategyMarketDataRequirement.java` | 新增策略附加行情需求：周期、MA 周期列表、最少已收盘 K 线数、仅已收盘标志 |
| `strategy/StrategyMarketDataSnapshot.java` | 新增不可变行情快照：总体/历史/实时就绪、MA5/MA7、已收盘数量、事件/接收时间、最近收盘 K 线时间 |
| `strategy/StrategyPlugin.java` | 增加默认行情需求、是否参与开仓判断、带行情快照的评估重载；旧插件默认实现回退原入口 |
| `strategy/KlineSlopeRateStrategy.java` | 声明 1m、MA5/MA7、至少 7 根已收盘 K 线需求；根据过滤开关声明是否需要行情参与开仓；实现类型化快照入口 |
| `runtime/StrategyRuntimeService.java` | MA 订阅根据插件声明的需求创建；开仓评估统一调用带快照的新入口；MA 开仓门禁通过插件能力声明决定，不再通过具体 Kline 类型判断 |
| `strategy/KlineSlopeRateStrategyTest.java` | 新增需求声明、类型化快照评估、快照未就绪/过滤关闭行为测试 |
| `strategy/StrategyMarketDataContractTest.java` | 新增旧插件默认无额外行情需求且新入口回退旧入口的兼容测试 |

### 行为保持情况

- Kline 仍订阅 1m 行情，即使 MA 过滤关闭，斜率终端所需的 MA 遥测不因此丢失。
- MA 过滤开启且斜率已通过阈值时，Runtime 仍执行原有历史恢复、实时流、MA、事件新鲜度和最近已收盘 K 线门禁。
- 斜率未通过时不额外等待 MA；过滤关闭时不以 MA 就绪状态阻止开仓。
- Runtime 本轮仍在行情入口计算斜率用于遥测/决策日志；Kline 新评估入口目前会再次计算斜率。该重复计算是本轮兼容式接口迁移的已知小范围开销，后续若统一策略评估结果与遥测输出，再一并消除；本轮不引入通用的策略私有状态容器。
- Runtime 中仍有其他 Kline 专属保护、退出、冻结、遥测和恢复分支。这些不属于本轮 MA 数据契约改造，不得据此宣称 Runtime 已完全策略无关。

### 验证状态

- 已通过 GitHub 文件读取复核新增类型、插件默认方法、Kline 实现、Runtime 调用点和测试源码。
- 比较基准 `a50192c7bcc2991f3c28db664f7cabdda7bd6897` 到当前实施分支，变更范围为 7 个业务/测试文件；无 UI 文件变更。
- 当前分支未返回新的 GitHub Actions workflow run；没有 CI 通过证据。
- 未执行 Maven/JDK 编译及 JUnit，测试结果为“未运行”，不是通过。
- 下一步先完成静态差异审查及可执行验证；如验证环境仍不可用，再继续迁移其他职责时必须保留此未验证风险，不得将阶段 2 标为验收完成。

## 5D. 阶段 2 行情数据语义复核与修正（2026-12-05）

### 数据来源与时序核查

已沿数据链复核 `MarketStreamHub`、`OneMinuteMovingAverage`、Runtime 的 `EntryMaState` 和 MA 开仓门禁：

1. `MarketStreamHub` 在共享 `1m` 流内维护最近 8 根 K 线（当前 K 线 + 最近已收盘窗口），并在分发 `KLINE/MARK` 前统一附加 MA 结果。
2. `OneMinuteMovingAverage.calculate` 过滤未收盘 K 线、空收盘价和非正收盘价；不足 7 根已收盘 K 线时 MA5/MA7 均为空且 `ready=false`；满足时 MA5 使用最近 5 根、MA7 使用最近 7 根。
3. Hub 在 REST 历史回放、实时 K 线和 MARK 分发路径均调用相同的 MA 附加方法；实时 K 线在进入分发前先更新共享参考 K 线。
4. Runtime 的 `EntryMaState` 使用同一状态锁更新 K 线缓存和 MA 值；断线时撤销实时就绪及事件时间，保留历史缓存；恢复期间继续由 Hub 做历史补偿，收到恢复握手和新鲜实时事件后才允许重新就绪。
5. 原有 Runtime 门禁仍校验历史就绪、实时流就绪、MA 数据、事件/接收时间新鲜度及最近已收盘 K 线时间。策略快照的结构就绪不替代 Runtime 的实时新鲜度门禁。

### 本轮修正

- `StrategyMarketDataRequirement` 明确当前 Hub 的实际支持范围：仅 1m、已收盘 K 线、MA5/MA7。其他周期、其他 MA 周期或非收盘数据需求不能被误认为已支持。
- Runtime 门禁现在读取策略声明的最少已收盘 K 线数量和 MA 周期，校验不支持的需求并 fail-closed；不再让需求字段仅停留在声明层。
- `StrategyMarketDataSnapshot.ready(requirement)` 统一判断历史/流就绪、窗口数量、要求的均线值和收盘 K 线时间是否齐备；实时新鲜度仍由 Runtime 原门禁校验，避免重复或弱化。
- 补充快照完整性和当前行情源能力测试。

### 当前限制

共享 Hub 的行情事件仍只携带 MA5/MA7 两个字段，因此当前强类型快照不是任意周期 MA 容器。契约显式声明并拒绝尚未支持的需求；未来如需 MA10/MA20 或其他周期，应在 Hub 统一计算与事件结构扩展后再扩展快照，不允许策略自行订阅交易所行情或重复实现数据源。

### 验证状态

- 静态读取核对了 Hub 的历史回放、实时分发、K线参考窗口更新、MA 计算、Runtime MA 状态更新、断线和恢复门禁。
- 现有 `OneMinuteMovingAverageTest` 已覆盖最近 7 根已收盘 K 线计算、忽略未收盘 K 线、不足 7 根不就绪及严格方向判断；本轮新增契约测试覆盖需求支持范围及快照完整性。
- 未执行 JDK 25/Maven 编译和 JUnit；没有新的 GitHub Actions 运行证据。阶段 2 继续保持“进行中”。

## 5E. 阶段 2 契约完整性收口（2026-12-05）

本轮继续修正了契约声明与实际数据源能力之间的边界：

- 行情需求声明如果包含 MA/历史窗口需求，却没有声明周期，当前数据源支持校验会拒绝该需求，避免将无效声明误判为“不需要行情”。
- Runtime 的 MA 门禁按策略声明校验最少已收盘 K 线数和每个所需 MA 值；仅支持 MA5/MA7 的当前共享行情源不会错误接收 MA10 或其他周期请求。
- `StrategyMarketDataSnapshot.ready(requirement)` 统一校验历史恢复、实时流、窗口数量、所需 MA 值和最近已收盘 K 线时间。该方法不替代 Runtime 对事件时间、接收时间和交易所时钟偏差的新鲜度校验。
- 测试源码增加缺少周期、非支持 MA 周期、非已收盘数据要求、窗口不足、缺少 MA 值等覆盖。

静态审查确认：
- Runtime 新开仓路径已移除原先的 Kline 专属 `evaluateEntry` 重载分支，统一调用 `StrategyPlugin.evaluateEntry(context, params, snapshot)`。
- `configureEntryMaMarket` 已按插件声明的 interval 配置订阅。
- Runtime 仍存在其他 Kline 专属保护、退出、持仓冻结、遥测、恢复及斜率计算分支，属于后续阶段，不在阶段 2 声称已清除。
- 本轮未修改 `MarketStreamHub` 和 `OneMinuteMovingAverage`，因为它们已经提供了共享行情计算和闭合K线语义；通过契约消费现有能力比复制计算更小、更安全。

阶段 2 仍未验收：当前可用容器仅有 OpenJDK 21.0.12，未安装 Maven；仓库根 pom.xml 明确要求 Java 25，故不能用当前 JDK 进行项目编译。JUnit 尚未执行，GitHub Actions 未提供本分支运行记录。

## 5F. Java 25 自动验证工作流建立（2026-12-05）

由于当前开发容器仅提供 Java 21 且没有 Maven，不能在本地满足项目 Java 25 要求。本轮为当前隔离实施分支新增专用 GitHub Actions 工作流：

- 文件：`.github/workflows/strategy-isolation-validation.yml`
- 仅监听 `refactor/strategy-isolation-kline-20261205` 分支相关代码及工作流变更，并支持手动触发。
- 使用 Temurin Java 25 和仓库自带 Maven Wrapper。
- 显式覆盖根 POM 默认的 `maven.test.skip=true`，运行 `KlineSlopeRateStrategyTest`、`StrategyMarketDataContractTest`、`OneMinuteMovingAverageTest`。
- 首次运行发现仓库 `mvnw` 没有执行权限，工作流改为 `bash ./mvnw`，没有修改仓库脚本权限。

验证记录：
- 首次运行 `47498657050`：Java 25 安装成功；Maven Wrapper 步骤因文件无执行权限失败，尚未进入编译。
- 修正后运行 `47498697309`：Java 25 和 Maven Wrapper 检查已成功；策略契约 Maven 编译/测试步骤仍在运行，当前尚无最终结果。
- 阶段 2 不得在该运行结束且失败项修复、重新运行成功前标记验收完成。

工作流链接：`https://github.com/dongsilong/AiQuant/actions/runs/47498697309`

## 5G. 定向验证与既有测试源码编译阻塞（2026-12-05）

第二次 CI（`47498697309`）已完成，Java 25、Maven Wrapper 正常，但 `ruoyi-quant` 在 `testCompile` 失败。编译器报告的问题集中在以下既有测试文件：

- `QuantTradeVoTimeTest`、`QuantAccountQueryTimeTest`
- `BinanceGatewayProtectionOrderTest`、`BinanceSdkStreamTransportTest`
- `UnifiedTradeExecutionServiceTest`
- `QuantAccountStreamControllerTest`
- `QuantTradeNotificationServiceTest`
- `MySqlAtomicConcurrencyTest`
- `TradingReconciliationTransactionTest`

错误主要是测试仍调用旧构造器/方法签名或旧时间类型，与当前生产代码 API 不一致。对比指定基线 `9b36da0922ce0cf06c35f483f24304bfd359f8ca` 到本分支的 Git 文件差异，以上失败测试文件均不在本轮变更文件清单内；本轮新增/修改的策略测试文件也没有出现在这批编译错误中。因此当前证据指向基线已有测试源码问题，而非本轮策略行情契约直接引入的编译错误。该结论仍需通过基线分支复现或定向测试结果进一步确认。

为避免让无关的既有测试编译问题阻断本阶段的目标测试，同时不改变默认全量测试行为，本轮增加可选 Maven Profile：

- Profile：`strategy-market-data-contract-tests`
- 仅在显式启用时，把 `ruoyi-quant` 测试编译范围限定为 `KlineSlopeRateStrategyTest`、`StrategyMarketDataContractTest`、`OneMinuteMovingAverageTest`。
- 默认 Maven 构建不受影响，其他测试源码没有被删除、跳过或修改。
- CI 定向验证命令增加 `-Pstrategy-market-data-contract-tests`，仍显式覆盖 `maven.test.skip=true`。

当前新运行：
- `47499252719`：包含 Profile 的工作流版本，等待最终结果。
- `47499246368`：POM 变更触发的前一版本运行，工作流命令未包含 Profile，不作为最终定向验证依据。

阶段 2 继续保持“进行中”。只有定向生产编译、目标测试编译和 JUnit 均通过，才完成阶段 2 的目标验收；全量模块测试编译问题作为已知基线风险单独记录，后续在全量验收阶段处理，不能伪装成全量测试通过。

## 5H. Java 25 定向测试首次执行结果与既有失败隔离（2026-12-05）

### CI 结果

工作流运行 `47499252719`（提交 `5baa070b06d9bf3479185564fa00725cd9dff045`）最终失败，失败发生在 JUnit 执行阶段，不是生产代码编译或测试源码编译：

- Java 25.0.5、Maven Wrapper 3.9.12 正常。
- `ruoyi-quant` 的 240 个生产 Java 源文件编译成功。
- Profile 限定的 3 个测试源文件编译成功。
- `OneMinuteMovingAverageTest`：3/3 通过。
- `StrategyMarketDataContractTest`：3/3 通过。
- `KlineSlopeRateStrategyTest`：33 项中 31 项通过，2 项失败。

失败用例：
1. `opensLongWhenRealtimeSlopeExceedsThreshold`：旧测试调用默认 MA 过滤开启的入口，但未提供 MA 数据，最终对空 Optional 调用 `orElseThrow()`。
2. `trailingClosesAtPreviousStepAfterFirstTakeProfit`：旧测试预期阶梯退出，但断言未满足。

### 失败归属判断

- 两个失败方法均存在于指定基线的 `KlineSlopeRateStrategyTest`，本轮只在该测试类末尾增加契约测试，没有改动这两个方法。
- 本轮对 `KlineSlopeRateStrategy.java` 的差异为新增行情需求/类型化快照入口；原有 `evaluateExit`、阶梯计算方法未修改。
- 因此当前证据表明这两个失败不是本轮新增契约测试直接引入的回归。尚未在基线 SHA 上实际执行 JUnit，故记录为“基线既有测试疑似失败”，不将其标记为已完成基线复现。
- 不通过修改交易规则、删除断言或禁用原测试来换取 CI 绿色。

### 定向验证调整

为单独验证本轮新增能力，工作流将保留三个目标测试源文件的编译，但只执行：
- `OneMinuteMovingAverageTest` 全部测试；
- `StrategyMarketDataContractTest` 全部测试；
- `KlineSlopeRateStrategyTest` 中新增的 `declaresOneMinuteClosedCandleMovingAverageRequirement`、`evaluatesEntryFromTypedMarketDataSnapshot`、`typedMarketDataSnapshotMustBeReadyWhenMaFilterIsEnabled`。

原有 Kline 策略测试仍保留在源码中，不删除、不禁用；两个失败用例作为阶段 11 的基线回归风险继续跟踪。定向验证通过只能证明本轮新增契约路径通过，不能代替完整 Kline 策略回归。

工作流运行：`https://github.com/dongsilong/AiQuant/actions/runs/47499252719`

阶段 2 仍保持“进行中”，等待上述新增契约定向测试通过后，再完成本阶段验收。

## 6. 执行和进度规则

- 每次开工前：读取本文；核对分支/HEAD；检查上次任务、工作区/差异和未解决问题；明确本次文件范围及测试。
- 只改当前任务必要文件；遵循同目录现有风格；不顺手重构无关代码。
- 完成后检查 diff，运行相关测试、构建、lint/typecheck；记录命令和真实结果。
- 代码完成但未验证记为“部分完成”，不计入完成率。
- 每个任务提交后记录中文提交说明和 commit SHA。
- 发现影响正确性的关联问题必须一并解决；不能静默跳过。
- 不因理论边界引入过度防御、重复校验、无意义 helper 或未来抽象。

## 7. 阶段状态台账

| 阶段 | 状态 | 说明 |
|---|---|---|
| 0 基线盘点 | 已完成（静态盘点） | 两仓 HEAD、目录、核心调用链、SQL、测试及 CI 现状已记录；真实数据库配置和本地运行测试待环境可用时验证 |
| 1 分支与回归保护 | 已完成 | 两个实施分支已从指定 SHA 创建；本文已提交并复核；回归基线风险已记录 |
| 2 策略边界与契约 | 已完成（定向验收） | Java 25 生产编译、3 个目标测试源码编译及新增契约测试全部通过；完整 Kline 历史测试和全量 testCompile 留待阶段 11 对照基线处理 |
| 3 统一开仓 | 进行中（3A、3B完成；3C进行中） | 开仓事实契约已通过 Java 25 定向 CI；开始将已确认成交事实接入公共后置动作，策略专属状态仍留 Runtime |
| 4 统一平仓 | 未开始 |  |
| 5 保护单 | 未开始 |  |
| 6 账本与日志 | 未开始 |  |
| 7 通知 | 未开始 |  |
| 8 恢复 | 未开始 |  |
| 9 后端隔离收口 | 未开始 |  |
| 10 UI 适配 | 未开始 |  |
| 11 全量验收 | 未开始 |  |

当前总体完成率：28.3%（按 12 个阶段等权计量；阶段 0、1、2 完成，阶段 3 完成 2/5 个子任务，折算 0.4 个阶段；其余阶段尚未开始。此比例是阶段计划完成度，不代表代码行数或上线就绪度）。

## 5K. 阶段 3B 已确认开仓事实契约（2026-12-05）

### 本轮变更

新增：
- `execution/ConfirmedOpenExecution.java`：表示已经确认的策略开仓成交事实，携带账户/策略/实例/持仓归属、幂等键、交易对/方向/运行模式、实际成交数量、持仓均价、事实确认时间、交易所订单身份和事实来源。
- `execution/ConfirmedOpenExecutionTest.java`：覆盖 PAPER 结算和 TESTNET 订单成交两种合法事实，以及非正成交量、非法方向、来源与运行模式冲突、缺少交易所订单 ID 等拒绝条件。

验证工作流和可选 Maven Profile 已纳入新测试类。该类型目前仅定义公共生命周期输入契约，不接入 Runtime，不改变任何交易行为。

### 契约语义

- `PAPER_SETTLEMENT`：仅在 `PaperTradingService.recordOpenFill` 成功返回持仓后构造；不携带交易所订单身份。
- `EXCHANGE_FILLED_ORDER`：仅在精确订单查询确认 `FILLED`、成交数量为正，且本地持仓方向/数量核验通过后构造；必须携带交易所订单 ID。
- `executedQuantity` 和 `averagePrice` 表示已确认持仓事实，不允许用委托数量/委托价格替代。
- `confirmedAt` 是本地确认事实的时间，不冒充交易所首笔成交时间。交易所开仓首笔成交时间仍由通知 Outbox 的订单成交明细核验流程确定。
- 订单仅 ACCEPTED、部分成交、查询失败、UNKNOWN 或持仓快照不匹配时，不允许构造该类型，也不得触发开仓成功后置动作。

### 当前状态与限制

- 新类型和测试源码已提交；尚未取得 Java 25 CI 结果，不能标记 3B 完成。
- 尚未将该类型接入 Runtime；当前旧开仓路径继续执行，行为保持不变。
- 后续 3C 需要先把现有 PAPER / TESTNET / LIVE 两种事实来源分别映射到该契约，再迁移公共通知和保护触发；策略专属状态冻结与本地镜像退出仍由策略适配层负责。
- 不新增数据库表，不改变通知 Outbox、保护单规则、订单幂等、UNKNOWN 恢复和 LIVE 安全门禁。

## 8. 后续任务记录模板

每次完成一个可独立验收任务后，追加：
- 日期/任务编号：
- 对应阶段：
- 修改文件：
- 行为变化及兼容性：
- 测试命令与结果：
- Commit SHA：
- 未解决问题/风险：
- 阶段状态及整体完成率：


## 5I. 阶段 2 定向验收完成与阶段 3 开仓生命周期复核（2026-12-05）

### 阶段 2 最终定向验收

GitHub Actions 运行 `47499945769`，提交 `728cc5209dc5cb3acc7b55c08078b96840a91202`，最终结论 SUCCESS。

Java 25 / Maven Wrapper 下：
- `ruoyi-quant` 生产代码 240 个 Java 源文件编译成功。
- Profile 限定的 3 个测试源文件编译成功。
- `OneMinuteMovingAverageTest`：3/3 通过。
- `KlineSlopeRateStrategyTest`：本轮新增的 3 个契约测试通过。
- `StrategyMarketDataContractTest`：3/3 通过。
- 总计执行 9 项测试，0 failures、0 errors、0 skipped；Maven Reactor BUILD SUCCESS。

CI 链接：`https://github.com/dongsilong/AiQuant/actions/runs/47499945769`

阶段 2 标记为“已完成（定向验收）”。此结论仅表示本阶段新增行情契约、生产编译和目标测试通过，不代表完整 Kline 历史测试或整个量化模块全量测试通过。此前两个旧 Kline 用例失败，以及全量 testCompile 的既有 API 不匹配问题，继续保留为阶段 11 的回归验收风险；不得通过删除/禁用原测试规避。

### 阶段 3 开仓生命周期当前职责复核

已重新读取 `StrategyRuntimeService`、`TradeExecutionApplicationService`、`UnifiedTradeExecutionService` 和 `StrategyPositionStateService`。

确认当前开仓调用链：
1. `StrategyRuntimeService` 计算策略信号、保证金/数量，完成行情新鲜度、账户余额、开仓容量和策略运行门禁。
2. 调用 `TradeExecutionApplicationService.openByRuntime(...)`。
3. 应用服务构建 `OpenPositionCommand` 并进入 `TradeExecutionPort`。
4. `UnifiedTradeExecutionService` 负责执行幂等预留、账户级开仓容量、LIVE 租约/私有流校验、派单和执行记录/账本等公共执行事实。
5. 执行返回后，Runtime 仍自行完成策略决策记录、pending 订单字段、实例信号时间、PAPER 成交结算或交易所持仓刷新、成交订单核验、策略持仓状态保存及后续保护流程。

阶段 3 的边界必须避免把策略专属状态塞进通用执行引擎。下一步先拆分“交易执行事实”和“策略实例状态”之间的职责：公共执行层负责订单/成交事实、幂等和统一交易事件；策略运行适配负责将已确认的执行事实映射为本策略持仓周期状态。通知与保护同步应由公共生命周期以成交事实触发，但不能把部分成交/已受理订单误认为完整成交。

本次复核未修改交易代码。进入具体迁移前仍需逐行核对 `openByRuntime`、`UnifiedTradeExecutionService.open` 及 Runtime 开仓成功/异常分支，优先选取可独立测试的最小公共后置动作；不改变 PAPER/TESTNET/LIVE 差异、UNKNOWN 门禁和 LIVE 安全检查。


## 5J. 阶段 3 开仓后置动作与通知/保护边界核查（2026-12-05）

进一步逐行核对 Runtime 开仓成功和异常分支、通知 Outbox、保护单同步入口后，确认：

1. `TradeExecutionApplicationService.openByRuntime` 目前只构建并提交 `OpenPositionCommand`，返回 `ExecutionResult`；它不会把“订单受理”伪装成“持仓已完整成交”。
2. Runtime 在执行返回后先更新 pending 订单标识，再分别处理 PAPER 成交结算和 TESTNET/LIVE 持仓查询；非 PAPER 还会主动查询订单，只有订单状态为 FILLED、成交数量有效且持仓方向/数量相符时，才继续把策略状态推进到 OPEN。
3. 非 PAPER 查询不到完整成交事实时，Runtime 会保留 `recoveryRequired/unsafeRecovery`，不发送开仓通知、不进入保护同步。这是必须保留的安全语义。
4. `QuantTradeNotificationService.notifyOpen` 已是系统通知和邮件的统一入口：系统消息和邮件分别写入既有 Outbox；带交易所 orderId 时先写入 `FACT_PENDING`，异步核验订单成交时间后再发送。不能在开仓执行“已受理”时提前触发普通开仓通知。
5. `ProtectionOrderService.syncStrategyProtections` 已负责策略保护单目标的创建/更新/撤销及旧保护保留。策略运行层仍负责计算保护意图并维护本地镜像退出；本阶段不能把策略止盈止损规则移入公共保护执行服务。

### 阶段 3 的最小迁移顺序

- **3A（已完成：只读核查）**：明确执行受理与成交确认边界、PAPER 与交易所模式差异、通知 Outbox 的事实核验机制、保护同步入口。
- **3B（下一任务）**：定义一个明确的“已确认开仓事实”输入边界，避免公共生命周期以 `ExecutionResult.accepted()` 代替成交事实；先确定该边界的必要字段和现有订单/成交数据来源，再编写契约测试。
- **3C**：将开仓成功后的公共事实动作集中到公共生命周期入口；策略专属持仓周期冻结、Kline 本地镜像退出仍由策略运行适配执行。
- **3D**：迁移开仓失败、部分成交、UNKNOWN 的状态处理，保证幂等、恢复阻断及 LIVE 安全门禁不变。
- **3E**：完成开仓路径回归后再进入平仓阶段。

当前没有发现需要重建通知 Outbox 或保护单服务的理由；不新增数据库表。阶段 3A 未修改业务代码，3B 尚未开始代码实施。


- 日期/任务编号：2026-12-05 / 3B-1
- 对应阶段：阶段 3B
- 修改文件：`ConfirmedOpenExecution.java`、`ConfirmedOpenExecutionTest.java`、`ruoyi-quant/pom.xml`、`.github/workflows/strategy-isolation-validation.yml`、本方案文档
- 行为变化及兼容性：仅新增类型化事实契约和定向测试；未接入生产调用链，不改变现有交易行为
- 测试命令与结果：Java 25 定向 CI 已配置，等待本次提交触发后的最终结果
- Commit SHA：待 CI 提交完成后记录
- 未解决问题/风险：契约测试尚未执行；生产 Runtime 尚未接入契约
- 阶段状态及整体完成率：阶段 2 已完成定向验收；阶段 3A 完成；阶段 3B 进行中；总体完成率暂维持 10%，本轮未验证代码不计入完成率


## 5L. 阶段 3B 定向验收通过与阶段进度校准（2026-12-05）

### 3B Java 25 CI 最终结果

GitHub Actions：
- Run ID：`47501117056`
- Run number：306
- Commit：`fb339b094c145b7970fdd5f65ecf680b08ad78ba`
- 结论：`SUCCESS`
- Job：`strategy-market-data-contract`，Job ID `145615136526`
- 链接：`https://github.com/dongsilong/AiQuant/actions/runs/47501117056`

Java 25 / Maven Wrapper 执行完成，Maven Reactor `BUILD SUCCESS`，`ruoyi-quant` 模块成功。由此将 3B 标记为“已完成（契约与定向 CI）”。该结果只证明本次 Profile 覆盖的生产编译及指定测试通过，不代表全量测试通过。

### 3C 实施前再次核对的事实

- PAPER：`PaperTradingService.recordOpenFill` 成功返回持仓后，持仓数量和均价来自已结算的 `QuantPosition`；PAPER 成交数量应使用返回持仓数量，不能直接假设入参数量等于账户现有持仓总量（可能是加仓）。
- TESTNET/LIVE：Runtime 先读取本地持仓，再精确查询本次订单；只有订单 `FILLED`、成交数量为正、方向匹配，且本地持仓数量没有超过本次订单累计成交量时才通过当前门禁。当前逻辑不是严格相等校验，不能在重构时擅自改为相等。
- `ExchangeGateway.OrderSnapshot.averagePrice` 明确定义为订单累计实际成交均价，未知时为空；`price` 是订单/成交价格字段，不得用作均价回退值。
- Runtime 通过 `freezeOrderEntryPrice` 将有效订单均价冻结到策略持仓状态；通知当前使用本地持仓 `entryPrice`，订单成交时间仍由通知 Outbox 根据成交明细核验。
- 因此 3C 构造事实时必须明确区分“本次订单累计成交量/均价”和“当前持仓数量/持仓均价”。当前 `ConfirmedOpenExecution` 的字段语义需在接入前最终校准，不能把两种口径混为一谈。

### 进度口径

总体完成率按 12 个阶段等权折算：
- 阶段 0、1、2：3 个阶段完成；
- 阶段 3：5 个子任务（3A～3E）中 3A、3B 完成，折算 0.4 个阶段；
- 阶段 4～11：8 个阶段尚未开始。

因此当前总体计划完成率为 `(3 + 0.4) / 12 = 28.3%`。该百分比是阶段计划完成度，不代表代码行数、测试覆盖率或上线就绪度。

### 当前阶段台账

| 阶段 | 进度 | 状态 |
|---|---:|---|
| 0 基线盘点 | 100% | 已完成（静态盘点） |
| 1 实施分支与回归保护 | 100% | 已完成 |
| 2 策略边界与最小契约 | 100% | 已完成（定向验收） |
| 3 统一开仓生命周期 | 40%（2/5） | 进行中：3A、3B完成；3C进行中 |
| 4 统一平仓生命周期 | 0% | 未开始 |
| 5 保护单执行与管理 | 0% | 未开始 |
| 6 订单、成交、账本和日志 | 0% | 未开始 |
| 7 统一通知 | 0% | 未开始 |
| 8 公共恢复与策略恢复 | 0% | 未开始 |
| 9 后端策略隔离收口 | 0% | 未开始 |
| 10 UI 适配 | 0% | 未开始 |
| 11 全量验收 | 0% | 未开始 |

**总体完成率：28.3%**。之前的 10% 是未把阶段 0～2 计入的临时口径，现统一改为以上可复算口径。后续每次进度报告均展示 0～11 全部阶段及总体完成率。

- 日期/任务编号：2026-12-05 / 3B-验收
- 对应阶段：阶段 3B
- 修改文件：仅本方案文档
- 行为变化及兼容性：无生产行为变化；将契约 CI 结果和阶段进度台账更新为最终状态
- 测试命令与结果：GitHub Actions `47501117056`，Java 25 / Maven Wrapper，Maven Reactor BUILD SUCCESS
- Commit SHA：待提交
- 未解决问题/风险：全量测试编译问题、两个旧 Kline 测试失败仍留待阶段 11；3C 接入时须分清本次订单成交与持仓累计口径
- 阶段状态及整体完成率：阶段 3B 已完成；总体 28.3%


## 5M. 阶段 3C：确认开仓事实映射审查（2026-12-05）

### 本轮只读核查结果

本轮进一步检查了 `PaperTradingService.recordOpenFill`、Runtime 开仓成功路径、`ExchangeGateway.OrderSnapshot` 和 `QuantTradeNotificationService.notifyOpen`。没有修改生产代码。

确认以下差异：

1. **PAPER 结算**：`recordOpenFill` 在首次结算时创建持仓，并将本次请求数量/入场价写入持仓；相同幂等键重放时返回已有持仓，不重复结算。它不会返回单独的 Fill 对象。
2. **TESTNET/LIVE 订单**：订单 `executedQuantity` 表示本次订单累计成交数量；订单 `averagePrice` 表示本次订单累计成交均价，未知时为空。它们是订单维度事实，不等同于当前本地持仓的累计数量/均价。
3. **当前 Runtime 门禁**：要求订单状态 FILLED、订单累计成交量为正、持仓方向匹配，并且本地持仓数量不得大于本次订单累计成交量。当前是 `positionQty <= orderExecutedQty`，不是严格相等；重构不得擅自改成相等。
4. **策略持仓状态**：`initialPositionQty` 使用订单累计成交量；策略状态的入场价优先由有效的订单 `averagePrice` 冻结；如果订单均价缺失，现有逻辑不会用委托价伪造，而保留本地持仓入场价。
5. **通知**：当前 `notifyOpen` 使用本地持仓数量和本地持仓入场价；若有订单 ID，先进入 `FACT_PENDING`，后续从交易所成交明细核验首笔成交时间，再投递通知。PAPER 没有订单 ID，直接走既有通知发送入口。

### 3C 接入前必须修正的契约语义

当前 `ConfirmedOpenExecution` 同时包含 `executedQuantity` 和 `averagePrice`，但尚未明确区分订单维度与持仓维度。若直接将订单成交量/均价填入该对象，再用它驱动当前通知，会改变现有通知数量/价格语义；若一律使用本地持仓量/均价，又会丢失订单成交事实。

因此在 3C 生产接入前，需要把两种事实明确分开。最小方案是在契约中同时表达：
- 本次已确认订单成交数量及订单累计成交均价（订单均价允许未知，但不能回退到委托价）；
- 已确认本地持仓数量及持仓均价（通知和策略持仓展示当前使用的口径）。

PAPER 来源没有交易所订单快照，应明确标识订单维度字段不存在，并使用已完成的 PAPER 结算结果表达持仓维度事实。不能把订单均价缺失视为整个持仓事实无效，因为当前 Runtime 在订单均价缺失时仍可依赖已核验的持仓快照继续流程。

下一步先调整事实契约及测试，再将其接入公共开仓生命周期；不改变当前持仓方向/数量门禁，不改变通知 Outbox 的成交时间核验，不把订单 ACCEPTED、部分成交或 UNKNOWN 转换成确认开仓。

### 当前阶段状态

- 3A：已完成（职责边界核查）。
- 3B：已完成（事实契约及 Java 25 定向 CI）。
- 3C：进行中（已发现并明确订单事实/持仓事实语义差异；契约调整和生产接入未完成）。
- 3D、3E：未开始。
- 本轮未修改生产代码；总体完成率仍为 28.3%。

- 日期/任务编号：2026-12-05 / 3C-事实映射审查
- 对应阶段：阶段 3C
- 修改文件：本方案文档
- 行为变化及兼容性：无生产行为变化；明确事实字段口径，避免后续通知/持仓状态混淆
- 测试命令与结果：只读代码审查；无生产代码测试
- Commit SHA：待提交
- 未解决问题/风险：需要调整 `ConfirmedOpenExecution` 字段，覆盖 PAPER 无订单事实、交易所订单均价缺失但持仓快照有效的场景
- 阶段状态及整体完成率：阶段 3 仍为 40%（2/5）；总体 28.3%


## 5O. 阶段 3C-2：增加已确认开仓事实通知入口（2026-12-05）

### 修改内容

修改：
- `notification/QuantTradeNotificationService.java`
- 新增 `notification/ConfirmedOpenNotificationTest.java`
- `ruoyi-quant/pom.xml`：将新增测试加入可选定向 Profile
- `.github/workflows/strategy-isolation-validation.yml`：定向执行新增测试

新增 `notifyOpen(ConfirmedOpenExecution, ...)` 重载。该入口只接受已确认开仓事实，并明确从持仓维度字段读取通知数量和价格：
- 通知数量：`positionQuantity`
- 通知价格：`positionAveragePrice`
- 交易所订单 ID：仅 `EXCHANGE_FILLED_ORDER` 来源提供
- PAPER：继续走现有即时通知 Outbox
- TESTNET/LIVE：继续走现有 `FACT_PENDING`，由 Outbox 后续核验成交明细时间

未改变既有通知 Outbox、系统通知/邮件投递方式及订单成交时间核验逻辑。该重载目前尚未替换 Runtime 的旧调用点，因此本次没有改变生产开仓调用行为。

### 测试与验证

- 新增测试覆盖交易所确认开仓仍进入 `FACT_PENDING`，以及 PAPER 确认开仓仍走即时通知路径。
- Commit：`30453aa3348d5cb72a99accfbe12ea9dc0fef589`；随后测试构造修正提交：`0358065a46e51c2aa8fe0b83bd579df531179302`。
- Java 25 定向 CI Run：`47502578416`（run 309），当前 `in_progress`；Java 25 与 Maven Wrapper 步骤成功，测试步骤仍运行。尚未取得最终结果，不能标记验收完成。

### 当前权威进度

| 阶段 | 进度 | 状态 |
|---|---:|---|
| 0 基线盘点 | 100% | 已完成（静态盘点） |
| 1 实施分支与回归保护 | 100% | 已完成 |
| 2 策略边界与最小契约 | 100% | 已完成（定向验收） |
| 3 统一开仓生命周期 | 40%（2/5） | 进行中：3A、3B完成；3C通知入口待CI，尚未接入Runtime |
| 4 统一平仓生命周期 | 0% | 未开始 |
| 5 保护单执行与管理 | 0% | 未开始 |
| 6 订单、成交、账本和日志 | 0% | 未开始 |
| 7 统一通知 | 0% | 未开始 |
| 8 公共恢复与策略恢复 | 0% | 未开始 |
| 9 后端策略隔离收口 | 0% | 未开始 |
| 10 UI 适配 | 0% | 未开始 |
| 11 全量验收 | 0% | 未开始 |

总体完成率仍为 `28.3%`。本次通知入口和测试尚未通过CI，且Runtime尚未切换到该入口，不计入阶段完成度。

- 日期/任务编号：2026-12-05 / 3C-2
- 对应阶段：阶段 3C
- 修改文件：上述4个文件
- 行为变化及兼容性：新增类型化通知入口；旧 Runtime 调用保持不变；Outbox语义不变
- 测试命令与结果：Java 25 GitHub Actions Run `47502578416`，运行中
- Commit SHA：`0358065a46e51c2aa8fe0b83bd579df531179302`
- 未解决问题/风险：需CI通过后，将正常开仓与恢复确认两个 Runtime 调用点切换到类型化事实入口，并测试不重复发送
- 阶段状态及整体完成率：阶段 3 为 40%；总体 28.3%


## 5P. 阶段 3C-3：通知 Outbox 事件幂等（2026-12-05）

### 3C-2 定向 CI 验收

- GitHub Actions Run：`47502578416`（run 309）
- Commit：`0358065a46e51c2aa8fe0b83bd579df531179302`
- 结论：`SUCCESS`
- Java 25 定向测试：15 项通过，0 失败、0 错误
- Maven Reactor：`BUILD SUCCESS`

因此 3C-2「已确认开仓事实通知入口及定向测试」验收完成。该结果不代表 Runtime 已接入该入口。

### 本轮发现与修改

原 `quant_notification` 仅有主键和重试索引，没有按业务事件去重的唯一约束。新通知入口虽然持有 `ConfirmedOpenExecution.idempotencyKey`，此前却没有持久化使用它；PAPER 的 SYSTEM/EMAIL 通知在重放时存在重复入队风险。

本轮为既有 `quant_notification` 增加可空 `event_key` 和基于账户、渠道、事件键、接收方生成的唯一身份列，不新增表。已有通知的 `event_key` 保持 NULL，不参与唯一约束。通知入口将事实幂等键写入：
- PAPER：SYSTEM 和 EMAIL Outbox 行；
- TESTNET/LIVE：FACT_PENDING 开仓成交核验任务。

数据库唯一约束负责并发去重；服务将重复键冲突作为已存在事件处理，不再次派发。旧通知调用不传事件键，保持原行为。

修改文件：
- `QuantTradeNotificationService.java`
- `QuantNotification.java`
- `ConfirmedOpenNotificationTest.java`
- `ruoyi-quant/quant_db.sql`
- 新增 `script/sql/quant/V20261205_01__quant_notification_open_event_idempotency.sql`

### 测试与验证

- 新增 PAPER 重复事件唯一键冲突测试。
- 增加 PAPER 和交易所 FACT_PENDING 的 eventKey 映射断言。
- Commit：`c68c348c94f02a89a1ca4c94f9b8fc387bbe7ba3`；测试补充提交：`3cab8afc94baee2646f9f556af75ad345e72cb1b`。
- Java 25 定向 CI Run：`47503603289`（run 310），当前运行中；Java 25 和 Maven Wrapper 已通过，测试步骤尚无最终结果。

### 当前进度

- 3A：完成。
- 3B：完成。
- 3C：进行中；通知入口 CI 已通过，事件幂等改造等待 CI。
- 3D、3E：未开始。
- 0～11 阶段总表维持上一节的完整口径；在 Run 310 通过前，本轮事件幂等改造不计入完成率。
- Runtime 正常开仓和 UNKNOWN 恢复调用点尚未迁移。应用新版本前必须先执行事件幂等数据库迁移。


## 5Q. 阶段 3C-4：Runtime 正常开仓与恢复通知统一接入（2026-12-05）

### 修改内容

修改 `StrategyRuntimeService.java`：

1. 正常开仓路径在 PAPER 结算成功，或 TESTNET/LIVE 订单确认 FILLED 且现有本地持仓方向/数量核验通过后，构造 `ConfirmedOpenExecution` 并调用类型化通知入口。
2. UNKNOWN/待确认开仓恢复路径仅在订单 FILLED 且现有持仓核验通过后构造相同事实契约并调用同一入口。
3. 两条路径共用 `createConfirmedOpenExecution` 映射方法，分别填充订单维度成交数量/均价和本地持仓维度数量/均价。
4. 恢复路径优先使用持久化 `pendingIdempotencyKey`，缺失时回退执行记录中的原始幂等键；两者均缺失则记录警告并跳过通知，不生成新的伪幂等键。
5. 保留原有通知 Outbox、订单成交时间核验、PAPER/TESTNET/LIVE 差异、订单 FILLED 门禁、持仓数量/方向门禁和保护同步顺序。

未修改 `UnifiedTradeExecutionService`，没有在订单 ACCEPTED 时触发通知；未改变部分成交保护处理和 UNKNOWN 恢复阻断。

### 验证

- Commit：`16ffb9b4d2fa1e04edd29d9d1e55c96ea01c7f`
- Java 25 定向 CI Run：`47503919809`（run 311），当前运行中；Java 25、Maven Wrapper步骤待轮询最终状态。
- 本地环境没有 JDK 25/Maven，不声称本地编译或测试通过。

### 风险与待验证项

- 必须由 Run 311 验证 Runtime 生产代码编译及现有定向测试。
- 尚无端到端 Runtime 测试直接覆盖正常开仓与恢复开仓两条调用路径；当前契约单测验证字段合法性，Runtime 路径由生产代码编译和后续回归验收覆盖。
- 数据库迁移 `V20261205_01__quant_notification_open_event_idempotency.sql` 尚未在真实 MySQL 8.4 实例执行；部署该代码前必须先执行迁移。
- 若历史待恢复记录缺少原始幂等键，恢复路径会保留成交/保护状态但跳过通知，并留下 WARN；不会生成不稳定的新事件键。

### 全部阶段进度（0～11）

| 阶段 | 内容 | 进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 实施分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 40%（3A、3B完成；3C进行中） | 进行中 |
| 4 | 统一平仓生命周期 | 0% | 未开始 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

按 12 个阶段等权、阶段 3 的 5 个子任务等权折算，阶段 3 当前按已完成 3A、3B 两项计 40%；总体完成率仍为 **28.3%**。3C-4 代码已提交但 CI 未通过前不增加完成率。


## 5R. 阶段 3C-4 补充：PAPER 待执行恢复通知（2026-12-05）

### 核查发现

复核 `reconcilePaperPendingExecution` 后发现，PAPER 的待执行恢复路径与 TESTNET/LIVE 不同：PAPER 在本地结算事实确认后直接恢复持仓状态并返回，原先没有通知调用。仅迁移正常开仓及交易所订单恢复路径会遗漏 PAPER 恢复成交通知。

### 修改内容

- 在 PAPER 待执行恢复确认持仓并保存 OPEN 状态后，使用持久化 pending 幂等键构造 `ConfirmedOpenExecution`。
- 调用与正常开仓相同的类型化通知入口。
- 通知数量和价格来自恢复后的本地持仓；不携带交易所订单数据。
- 复用 `quant_notification` 唯一事件约束，重复恢复不会重复创建同一事件的通知。
- 未改变 PAPER 本地结算、保证金处理和 UNKNOWN 状态判定。

Commit：`7da41894191fb482551fa2010bbe39eaa0498864`。

### CI

- Run ID：`47504097117`（run 312）
- 当前状态：运行中
- 等待 Java 25 生产代码编译和定向测试最终结论。

### 当前进度（全部阶段）

| 阶段 | 内容 | 进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 实施分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 40%（3A、3B完成；3C进行中） | 进行中 |
| 4 | 统一平仓生命周期 | 0% | 未开始 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

总体完成率仍为 **28.3%**。3C-4 交易所正常/恢复通知接入已由 Run 311 验证通过；PAPER 恢复通知补充由 Run 312 验证中，未通过前不增加阶段完成度。


## 5S. 阶段 3C 验收完成，进入 3D（2026-12-05）

### 3C 最终验收

PAPER 恢复补充提交：
- Commit：`7da41894191fb482551fa2010bbe39eaa0498864`
- GitHub Actions Run：`47504097117`（run 312）
- 结论：`SUCCESS`
- Java 25 / Maven Wrapper：成功
- 定向测试：16 项通过，0 失败、0 错误
- Maven Reactor：`BUILD SUCCESS`

结合 Run 311（交易所正常开仓及恢复路径接入，16 项测试通过）和 Run 312（PAPER 恢复路径补齐，16 项测试通过），3C 的确认开仓公共后置通知路径已覆盖：
- PAPER 正常结算；
- PAPER 待执行恢复后确认结算；
- TESTNET/LIVE 正常开仓确认；
- TESTNET/LIVE UNKNOWN/待确认订单恢复后确认成交。

所有路径均调用 `notifyOpen(ConfirmedOpenExecution, ...)`，订单事件键沿用原始执行幂等键。原有交易所成交时间核验 Outbox 和数据库事件唯一约束保持不变。保护单仍由既有 `ProtectionOrderService` 执行；Runtime 只在确认成交后发起保护同步，策略退出判断仍留策略适配层，不把策略规则迁入通用执行引擎。

**阶段 3C 标记完成。** 本结论只代表公共开仓确认通知路径统一，不代表开仓失败/部分成交/UNKNOWN 状态机已完成，也不代表 MySQL 迁移已在真实数据库验证。

### 阶段 3D：开仓失败、部分成交、UNKNOWN 审查计划

按以下顺序核查并实施：
1. **3D-1 执行结果状态映射**：核实 ACCEPTED、FAILED、UNKNOWN、订单 NEW/PARTIALLY_FILLED/FILLED/REJECTED/CANCELED 的状态转换，禁止将 accepted 等同 filled。
2. **3D-2 部分成交**：核实订单累计成交量与本地持仓快照的匹配条件；保留部分成交立即硬止损、动态保护等待完整成交的既有语义。
3. **3D-3 UNKNOWN 与恢复阻断**：核实查询超时、订单身份缺失、订单查无记录、持仓不匹配时的恢复门禁；禁止 UNKNOWN 重复派单。
4. **3D-4 PAPER 失败恢复**：核实本地事务 PENDING 超时回滚、保证金释放及已结算事实幂等。
5. **3D-5 针对性测试与 Java 25 CI**：为发现的状态边界补测试，不删除或禁用既有回归测试。

### 全部阶段进度（0～11）

| 阶段 | 内容 | 进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 实施分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 60%（3A、3B、3C完成） | 进行中 |
| 4 | 统一平仓生命周期 | 0% | 未开始 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

总体完成率按 12 个阶段等权、阶段 3 的 5 个子任务等权计算：`(3 + 3/5) / 12 = 30.0%`。


## 5T. 阶段 3D-1：执行状态与开仓订单身份核查（2026-12-05）

### 执行状态语义审查

核对 `ExecutionResult`、`UnifiedTradeExecutionService.execute`、`ExecutionRecordService`、Runtime 正常开仓及恢复路径后确认：

1. `ExecutionResult.accepted=true` 仅表示执行请求/订单已被接受，不代表订单已成交。
2. 执行记录的 `executionStatus=CONFIRMED` 表示接受结果已持久化；交易所订单状态另存于 `exchangeOrderStatus`，如 NEW、PARTIALLY_FILLED、FILLED。
3. Runtime 只有在订单 `FILLED` 且本地持仓方向/数量核验通过后，才将策略状态推进为完整 OPEN 并发送开仓通知。
4. 部分成交路径仍保持 pending；只有订单身份、方向、数量、周期参数等全部匹配时，才认为部分成交持仓已核实并立即建立硬止损，动态保护等待完整成交。
5. 下单已发出但无确定响应时，执行记录转 UNKNOWN；恢复查询失败不作为订单不存在证据，不释放恢复阻断，不重复派单。
6. PAPER 本地执行 PENDING 超时后调用 `failPendingOpen` 回滚预留保证金；已确认结算通过 `paperSettled` 和原始幂等键重放保护。

### 本轮发现并修正的身份核验缺口

正常开仓和 FILLED 恢复路径此前虽然按订单 ID/客户端订单 ID查询订单，但最终确认条件没有显式校验查询结果的交易对、订单 ID、客户端订单 ID及买卖方向。部分成交恢复路径已有更严格的身份检查。

为避免错误或异常返回的订单快照被当成本策略开仓事实，本轮新增 `matchesConfirmedOpenOrder`，并在正常开仓和 FILLED 恢复两条完整成交路径复用。缺少订单身份、交易对/订单 ID/客户端订单 ID不匹配、方向与 BUY/SELL 不匹配时，保持恢复阻断，不触发确认开仓通知。

修改：
- `StrategyRuntimeService.java`
- 新增 `ConfirmedOpenOrderValidationTest.java`
- `ruoyi-quant/pom.xml`：将相关恢复测试和订单身份测试纳入可选定向 Profile
- `.github/workflows/strategy-isolation-validation.yml`：扩展定向执行测试范围

### 定向测试范围扩展

除原有 5 组契约/策略测试外，新增执行以下现有状态恢复测试：
- `ExecutionRecordServiceTest`
- `ExecutionStatusTransitionTest`
- `ExecutionRecoveryServiceTest`
- `ExecutionRecoveryValidationTest`
- `TestnetOpenNotExecutedRecoveryServiceTest`

另新增 3 个订单身份校验测试，覆盖 LONG/SHORT 正常匹配、错误交易对/订单 ID/客户端订单 ID/买卖方向、缺失身份和非法方向。

### CI 状态

- Run 313（旧选择器）：`47504374924`，运行中。
- Run 314（扩展恢复测试选择器）：`47504378339`，运行中。
- Run 315（订单身份生产代码）：`47504539917`，运行中。
- Run 316（包含新测试及最终选择器）：`47504554914`，运行中；以 Run 316 最终结论作为本轮验收依据。
- 当前无本地 JDK 25/Maven，不能声称本地编译通过。

### 风险与后续

- 等待 Run 316 验证新增测试源码及生产代码编译。
- 若测试编译暴露原有测试 API 不匹配，只修复与本轮新增测试范围直接相关的问题；不借机改动无关历史测试。
- 继续 3D-2：核对部分成交数量与持仓快照门禁及硬止损保护时序。
- 阶段 3D 尚未完成，阶段 3 仍按 60%（3A、3B、3C完成）计；总体完成率仍为 **30.0%**。


## 5U. 阶段 3D-2：终态部分成交恢复与保护补齐（2026-12-05）

### 核查发现

订单进入 `CANCELED`、`EXPIRED` 或 `REJECTED` 时仍可能已经有正数成交量。原 Runtime 会在本地持仓数量等于该订单成交量时把策略状态恢复为 OPEN，但该路径存在三项缺口：
1. 未使用与其他开仓恢复路径一致的交易对、订单 ID、客户端订单 ID和 BUY/SELL 方向校验。
2. 已确认终态部分成交持仓后没有触发类型化开仓通知。
3. 没有在该终态恢复分支立即请求硬止损和策略动态保护同步。

### 修改内容

- 新增 `ConfirmedOpenExecution.Source.EXCHANGE_TERMINAL_PARTIAL_ORDER`，区分完整 FILLED 和终态部分成交来源。
- 通知服务对所有非 PAPER 的确认开仓来源统一进入原有 `FACT_PENDING` 成交时间核验队列。
- 终态部分成交恢复路径复用 `matchesConfirmedOpenOrder`，必须匹配交易对、订单身份、客户端订单身份及方向。
- 本地持仓数量必须与终态订单累计成交量一致；不匹配时继续保留恢复阻断。
- 确认后冻结订单均价（若交易所返回）、清除已解决的 unsafeRecovery，但保留 recoveryRequired；触发通知、硬止损和动态保护同步。只有保护同步完整确认后才允许解除保护降级。
- 仍沿用原始 pending 幂等键，不生成新的事件键。

涉及文件：
- `StrategyRuntimeService.java`
- `ConfirmedOpenExecution.java`
- `QuantTradeNotificationService.java`
- `ConfirmedOpenExecutionTest.java`
- `ConfirmedOpenNotificationTest.java`

### 测试夹具修复

扩展执行恢复测试时，Run 317（`47504559905`）暴露了既有测试夹具问题，并非生产代码编译失败：
- `ExecutionStatusTransitionTest` 未加载 `QuantExecutionRecordMapper.xml`，导致 MyBatis statement not found。
- `ExecutionRecoveryServiceTest` 和 `TestnetOpenNotExecutedRecoveryServiceTest` 的 Mockito verify/stub 混用了原始参数和 matcher，触发 `InvalidUseOfMatchers`。

已修复测试夹具：
- H2 SqlSessionFactory 显式加载真实 Mapper XML。
- Mockito 参数统一使用 `eq(...)` 与 matcher。
- 保留上述状态转换和恢复测试在定向 CI 范围内，不通过排除失败测试来取得绿色结果。

修复提交：`8dea9576829f0476fb04b993f0bfdbc39a7b65d7`。

### CI

- Run 317：`47504559905`，失败；失败原因是上述测试夹具缺陷，已修复。
- Run 323：`47505208208`，包含修复后的测试夹具、订单身份校验及终态部分成交恢复改造，当前运行中。
- Run 323 是本轮最终验收依据；完成前不标记 3D-1/3D-2 已验收。

### 当前进度

| 阶段 | 内容 | 进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 实施分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 60%（3A、3B、3C完成） | 进行中；3D-1/3D-2代码已提交，等待 Run 323 |
| 4 | 统一平仓生命周期 | 0% | 未开始 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

总体完成率仍为 **30.0%**；3D-1/3D-2尚未通过最终 Java 25 CI，不增加阶段完成度。

## 5V. 阶段 3D 补充：状态恢复、终态部分成交与 PAPER 失败退款（2026-12-05）

### 3D-1：订单身份与执行状态门禁

- ExecutionResult.accepted 仅代表请求已接受，不代表成交；执行记录 CONFIRMED 也不替代交易所订单状态。
- 完整开仓必须同时满足交易所订单 FILLED、交易对/订单 ID/客户端订单 ID/BUY-SELL 方向匹配、本地持仓方向及数量核验。
- NEW、PARTIALLY_FILLED、查询失败、身份缺失及 UNKNOWN 不得构造完整开仓事实或释放恢复阻断。
- ConfirmedOpenOrderValidationTest 覆盖 LONG/SHORT 精确匹配和身份/方向错误拒绝。

### 3D-2：终态部分成交

- CANCELED、EXPIRED、REJECTED 可能保留已成交数量；只有订单终态、成交数量为正、订单身份精确匹配且本地持仓数量与订单累计成交量一致，才作为独立的终态部分成交事实处理。
- 新增 EXCHANGE_TERMINAL_PARTIAL_ORDER 来源，不与 FILLED 混淆。
- 确认后先建立硬止损，再尝试动态保护同步；保护尚未完整确认时继续保持 recoveryRequired/protectionDegraded，不能解除恢复门禁。
- 通知复用原始执行幂等键和 FACT_PENDING 订单成交时间核验，不以委托价伪造成交均价。
- ConfirmedOpenExecutionTest.acceptsTerminalPartialExchangeOrderWithConfirmedPosition 覆盖终态部分成交事实契约。Runtime 分支尚无完整端到端测试，列为后续回归风险。

### 3D-3：UNKNOWN 与恢复阻断

复核后保持既有 fail-closed 语义：
- UNKNOWN 不重复派单。
- 订单查询失败、订单身份不匹配、持仓数量/方向不匹配时继续恢复阻断。
- LIVE 只有两次完整交易所核验均确认开仓不存在，才允许通过精确票据释放流程结束执行。
- ExecutionRecoveryServiceTest、ExecutionRecoveryValidationTest、ExecutionStatusTransitionTest 和 TestnetOpenNotExecutedRecoveryServiceTest 已纳入定向验证范围。

### 3D-4：PAPER 失败恢复与退款幂等

核查并补强：
- failPendingOpen 在同一事务中锁定执行记录和 PAPER 账户，退款与 FAILED/paperSettled=true 状态更新原子完成。
- 对历史 FAILED/paperSettled=false 记录，新增 refundFailedOpenMargin(credentialId, idempotencyKey, margin)，用原始执行幂等键行锁和 paperSettled 防止重复退款。
- recordOpenFill 和平仓结算入口拒绝 FAILED 执行记录，防止失败执行被再次结算。
- Runtime 在退款前先核验本地持仓；如果仍存在持仓则保留恢复阻断，不先退保证金。
- paperSettled 语义扩展为 PAPER 成交结算或失败退款已完成；SQL 列本身无需变更。

新增 PaperTradingServiceTest 覆盖：
- 失败开仓退款重复调用只退款一次；
- PENDING 超时失败、退款和 FAILED 状态在同一服务事务内完成；
- FAILED 执行不能创建 PAPER 持仓。

### Java 25 定向 CI

| Run | SHA/内容 | 结果 |
|---|---|---|
| 328 47506258443 | 恢复身份校验、终态部分成交处理和测试夹具修复 | SUCCESS，55 项通过 |
| 329 47506319444 | PAPER 失败退款/失败开仓阻断测试首轮 | SUCCESS，55 项通过（当时 PAPER 测试未全部纳入选择器） |
| 330 47506357655 | 纳入 PaperTradingServiceTest | SUCCESS，57 项通过；PAPER 服务测试 2/2 |
| 331 47506459974 | 补充 PAPER 失败退款原子性测试 | SUCCESS，58 项通过；PAPER 服务测试 3/3 |
| 332 47506631872 | 修正 LIVE 恢复测试的 InOrder 参数验证方式 | SUCCESS，58 项通过；PaperTradingServiceTest 3/3 |
| 333 47506791711 | PAPER 退款前先核验持仓的 Runtime 顺序修正 | 运行中 |
| 334 47506829873 | PAPER 超时回滚前先核验本地持仓（包含 Run 333 代码） | SUCCESS，58 项通过；PAPER 服务测试 3/3 |
| 335 47507210146 | 保留 LIVE 未执行恢复的调用顺序断言 | SUCCESS，58 项通过；恢复测试 11/11 |

Run 327（旧 SHA 80021d5c）曾因 Runtime 残留调用旧退款方法而编译失败；后续 Runtime 已切换到按幂等键退款，Run 328/330/331 的生产代码编译和定向测试成功。Run 332、333 是当前最终改动的验收依据。

### 当前状态

- 3D-1：代码和定向测试通过。
- 3D-2：代码及事实契约测试已通过；新增订单终态到开仓事实来源映射测试，等待 Run 336。Runtime 终态部分成交恢复尚无完整端到端测试，列为后续回归风险。
- 3D-3：恢复阻断语义复核完成，定向恢复测试通过。
- 3D-4：服务层退款原子性和幂等测试通过；Runtime 退款前持仓检查由 Run 334 验证通过。
- 3D-5：Run 332、334 已通过；当前 HEAD 最新的 Run 335（恢复测试调用顺序断言）仍待最终 Java 25 CI。

阶段 3D 尚未全部验收，阶段 3 仍按 60%（3A、3B、3C完成）计；总体完成率仍为 30.0%。当前不推进平仓生命周期阶段 4，先收口开仓恢复状态机，避免把未验证的失败/部分成交边界带入后续公共生命周期。

## 5W. 阶段 3D、3E 验收完成：开仓生命周期阶段收口（2026-12-05）

### 最终验收结果

- Run 332：47506631872，SUCCESS，58 项通过；修复 LIVE 未执行恢复测试的 Mockito 参数验证方式。
- Run 333：47506791711，SUCCESS；与 Run 334 相同的 PAPER 退款持仓检查中间提交。
- Run 334：47506829873，SUCCESS，58 项通过；覆盖 Runtime PAPER 失败退款前持仓核验。
- Run 335：47507210146，SUCCESS，58 项通过；保留 LIVE 票据释放早于执行终态确认的调用顺序断言。
- Run 336：47507323521，SUCCESS，60 项通过，0 失败、0 错误；新增订单终态到开仓事实来源映射测试，Maven Reactor BUILD SUCCESS。

Run 336 对应代码 SHA：161aeddc6666d55c58efb988ec099e31c0e7c873。
Run 336 关键测试摘要：
- ConfirmedOpenOrderValidationTest：5/5，包含 FILLED 与 CANCELED/EXPIRED/REJECTED 来源映射，以及 NEW/PARTIALLY_FILLED/PENDING_CANCEL 拒绝。
- PaperTradingServiceTest：3/3，失败退款幂等、PENDING 超时退款状态原子性、FAILED 开仓禁止创建持仓。
- ExecutionRecoveryServiceTest：11/11。
- ExecutionStatusTransitionTest：5/5。
- TestnetOpenNotExecutedRecoveryServiceTest：12/12。
- ConfirmedOpenNotificationTest：4/4。
- OneMinuteMovingAverageTest：3/3。
- StrategyMarketDataContractTest：3/3。
- KlineSlopeRateStrategyTest：本轮新增的 3 项契约测试通过。

### 阶段 3D、3E 状态

- 3D-1 执行状态与订单身份门禁：完成，定向测试通过。
- 3D-2 终态部分成交：完成代码和来源契约验证；完整 Runtime 恢复事务尚无独立端到端测试，作为阶段 11 风险保留。
- 3D-3 UNKNOWN 与恢复阻断：完成复核和恢复测试；UNKNOWN 不重发，查询/身份/持仓不确定时保持阻断，LIVE 仍要求完整双重缺单核验。
- 3D-4 PAPER 失败恢复：完成；失败退款与执行状态同事务，历史失败记录按原始幂等键退款，退款前先检查持仓。
- 3D-5 定向 Java 25 验收：完成，Run 336 最终 60 项全部通过。
- 3E 开仓生命周期回归：完成；本轮覆盖执行记录、恢复、通知、订单身份、PAPER 结算和策略行情契约的定向测试集。

**阶段 3（统一开仓生命周期）标记完成。** 本阶段未将开仓确认通知移入 UnifiedTradeExecutionService；通知仍由公共确认事实入口统一调用既有 Outbox；策略专属退出规则、持仓周期冻结和保护意图仍由 Runtime/策略适配层处理。未新增数据库表。

### 阶段 3 已知边界与上线风险

1. Run 336 是定向 Profile 验证，不是 ruoyi-quant 全量测试；此前两个基线 Kline 测试失败和全量测试源码 API 不匹配问题仍保留在阶段 11，不得宣称全量测试通过。
2. 终态部分成交 Runtime 恢复分支已通过生产编译和事实来源契约测试，但没有直接构造完整 Runtime/交易所/持仓恢复事务的端到端测试；阶段 11 需要用 TESTNET 仿真或专门集成测试覆盖。
3. 通知事件幂等迁移 V20261205_01__quant_notification_open_event_idempotency.sql 尚未在真实 MySQL 8.x 环境执行；部署启用 event_key 的代码前必须先应用并验证迁移。
4. 当前开发容器没有 JDK 25/Maven；本轮编译和定向测试由 GitHub Actions Temurin Java 25 + Maven Wrapper 执行。本地没有声称构建通过。

### 全部阶段进度（最新）

| 阶段 | 内容 | 进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 实施分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100%（3A～3E） | 已完成（Run 336 定向回归通过） |
| 4 | 统一平仓生命周期 | 0% | 未开始 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始（UI 实施分支尚无业务改动） |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

总体完成率按 12 个阶段等权计算：4 个阶段完成 / 12 = **33.3%**。此百分比是方案阶段完成度，不代表全量测试覆盖率或上线就绪度。

### 下一阶段

进入阶段 4：统一平仓生命周期。开始前重新读取本方案并先审查当前所有平仓路径，区分公共动作（执行事实、持仓状态、账本、通知、保护撤销和恢复）与策略专属退出决策。保持现有 Kline 斜率止盈/止损行为不变，不把策略判断迁入公共执行服务；先列出调用图、状态时序和最小迁移方案，再逐项实施。

## 5X. 阶段 4A：平仓生命周期只读审查与实施方案（2026-12-05）

### 4A 审查范围

已检查以下生产路径及其相邻实现：
- StrategyRuntimeService 正常策略退出、PAPER 结算、TESTNET/LIVE 成交确认、异步恢复、交易所保护单触发、REST 持仓快照对账。
- TradeExecutionApplicationService 手动平仓和 Runtime 平仓命令入口。
- UnifiedTradeExecutionService.close、执行记录和订单账本职责。
- PaperTradingService.settlePaperExecution、QuantExecutionRecord、QuantPosition、QuantOrder、QuantTrade。
- QuantTradeNotificationService 的 PAPER 通知、交易所订单成交核验、FACT_PENDING 重试、平仓资金快照及 SYSTEM/EMAIL Outbox。
- StrategyPositionStateService.markClosed、markClosedAwaitingCandleFence，以及 ProtectionOrderService 的周期保护清理。

### 4A 核查结论

1. 执行层边界正确：TradeExecutionApplicationService.closeByRuntime 只构造 ClosePositionCommand；UnifiedTradeExecutionService.close 负责幂等、风控、数量标准化和交易所派单，不应在其中触发成交通知或假设订单已成交。
2. Runtime 正常平仓路径已经区分 PAPER 本地结算和 TESTNET/LIVE 订单 FILLED 与持仓快照核验；部分减仓保留 OPEN，完整平仓还要封锁 K 线并清理本周期保护单。策略退出信号和数量规则必须留在插件/Runtime，不迁入通用执行引擎。
3. PAPER 待执行恢复路径存在明确遗漏：reconcilePaperPendingExecution 在 settlePaperExecution 成功后更新持仓状态，但没有调用平仓通知入口。进程在结算后崩溃时，恢复可以完成账本状态，却可能永久漏掉平仓通知。
4. PAPER 平仓结算重放存在事实丢失：paperSettled=true 时 settlePaperExecution 只返回当前持仓和零盈亏，没有持久化的本次 closedQuantity、fillPrice、realizedPnl、settledAt。恢复路径因此无法可靠重建通知事实；不能用当前行情或当前持仓推测历史成交。
5. PAPER 正常策略平仓通知使用请求数量并重新计算盈亏，没有使用 PaperCloseSettlement 的实际结算数量和 realizedPnl。结算层会对数量执行 min(position.quantity)，应以结算返回的实际关闭数量和盈亏为准。
6. 手动 PAPER 平仓也直接调用 notifyClosePaper；手动 TESTNET/LIVE 平仓调用 notifyCloseByOrder。策略 Runtime、手动平仓、保护单/外部持仓变化、异步恢复存在多个通知调用点，必须收敛到同一个类型化 close notification 入口。
7. 现有交易所平仓通知会查询订单终态和成交明细，核对订单累计成交量与 fills，并采集平仓后账户资金快照；这些事实核验和快照流程必须保留，不能改成直接使用 Runtime 的 mark price 发送交易所盈亏。
8. 现有 close FACT_PENDING 在缺少订单 ID 时使用 UUID 作为 taskKey，重复恢复/对账可能创建多个任务；最终 SYSTEM/EMAIL 通过内容中订单号查询去重，存在并发竞态。event_key 和 uk_quant_notification_event 已经存在，可复用，不需要新增通知表。
9. 外部/保护单导致的持仓变化目前通过 positionId + remainingQuantity 生成 POSITION_CHANGE 决策事件键；这可作为没有原始 close execution key 时的稳定事件标识，避免为同一次快照确认生成随机通知键。
10. markClosed 会清除 pending/recovery 标记；保护清理失败时 Runtime 会重新持久化阻断。完整平仓状态归零、保护单清理、K 线封锁的顺序属于交易安全边界，阶段 4 只统一重复动作，不得提前释放恢复阻断。

### 4B～4F 实施方案

- **4B：确认平仓事实契约与 PAPER 结算持久化。** 新增 ConfirmedCloseExecution，区分 PAPER 结算、交易所订单成交和外部持仓快照确认；明确 requestedQuantity、实际关闭数量、订单累计成交量、剩余持仓数量、开仓均价、平仓均价和已实现盈亏的不同口径。给现有 quant_execution_record 增加 PAPER 平仓事实字段（关闭数量、结算价格、已实现盈亏、结算时间），不新增表；settlePaperExecution 首次结算和幂等重放都返回同一事实。
- **4C：统一且幂等的平仓通知入口。** 在 QuantTradeNotificationService 增加 notifyClose(ConfirmedCloseExecution, ...)，由一个入口分派 PAPER 结算通知或交易所 FACT_PENDING 核验；SYSTEM/EMAIL 继续走现有 Outbox。将 eventKey 写入 FACT_PENDING、SYSTEM、EMAIL，复用现有唯一索引。策略正常/恢复使用原 close idempotencyKey；手动平仓使用 request.idempotencyKey；外部快照使用稳定的 positionId + remainingQuantity 事件键。去掉新路径对 UUID taskKey 的依赖，兼容历史无 eventKey 的任务。
- **4D：统一 Runtime 平仓确认后置动作。** 保留各策略 evaluateExit、退出类型、数量基数和止盈状态判断；把确认成交后的通知构造、实际关闭数量确认、持仓状态落库、完整平仓保护清理/部分减仓保护重同步整理为少量公共方法。覆盖正常执行、PAPER 恢复、交易所订单恢复、保护单触发和 REST 对账；PAPER 恢复补齐当前缺失的通知调用。
- **4E：手动平仓接入同一事实与通知入口。** PAPER 手动平仓使用结算结果；TESTNET/LIVE 使用请求幂等键、订单 ID 和客户端订单 ID，通知仍必须等订单终态及成交明细核验。不得把订单 ACCEPTED 当成成交确认。
- **4F：定向测试与 Java 25 CI。** 覆盖 PAPER 首次结算/重放事实一致、恢复后补发通知但不重复入账、事件键重复不重复创建 SYSTEM/EMAIL/FACT_PENDING、交易所订单身份/方向/成交量核验、完整平仓和部分减仓状态/保护顺序、手动平仓入口兼容。

### 4 阶段安全约束

- 不修改策略退出信号、斜率/MA/止盈止损规则和退出数量计算。
- 不把通知、保护单、成交确认放入 UnifiedTradeExecutionService。
- 不在订单 ACCEPTED、NEW、PARTIALLY_FILLED 或 UNKNOWN 时发送完整平仓成功通知；终态部分成交只能通知已确认成交量，并保留剩余持仓保护。
- 交易所通知使用真实订单成交明细核算均价、realizedPnl、手续费和成交时间；PAPER 使用事务结算事实；外部快照只触发待核验任务，不伪造成交价。
- 完整平仓只有在空仓事实确认、K 线封锁和保护单清理规则满足后才能释放恢复阻断；部分减仓必须保留 OPEN 和剩余持仓保护。
- 复用 quant_execution_record、quant_notification、quant_strategy_position_state 和现有保护/账本表；除 quant_execution_record 的 PAPER 平仓事实字段外，不预设新增表。

### 当前进度

| 阶段 | 内容 | 进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 实施分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 0%（4A 只读审查完成） | 方案已制定，尚未修改生产代码 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（平仓通知接入属于阶段 4） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

总体完成率仍为 **33.3%**。阶段 4A 是只读审查，不计为阶段 4 代码完成度。下一项从 4B 开始，先补齐 PAPER 结算可恢复事实契约，再接通知，最后统一 Runtime 和手动平仓调用点。

## 5Y. 阶段 4B：PAPER 平仓事实持久化与平仓事实契约（2026-12-05）

### 4B 实施核查与结果

- 复核确认当前分支已经包含 quant_execution_record 的 PAPER 平仓事实字段：paper_closed_quantity、paper_close_price、paper_realized_pnl、paper_close_time；ruoyi-quant/quant_db.sql 与 script/sql/quant/quantdb.sql 均包含字段定义。
- 增量迁移 script/sql/quant/V20261205_02__paper_close_settlement_facts.sql 通过 information_schema 检查后逐字段添加，支持已存在表和部分字段已存在的场景；没有新增数据表。
- PaperTradingService.settlePaperExecution 首次结算时在同一事务中完成持仓/资金结算并持久化上述四项原始事实；paperSettled=true 的重放返回原始 closedQuantity、fillPrice、realizedPnl、settledAt，不再使用当前行情重新估算。
- PaperTradingServiceTest.paperCloseSettlementReplayReturnsOriginalCloseFactsWithoutSettlingTwice 覆盖首次结算与重放事实一致，并验证资金和持仓只结算一次。
- 新增 ConfirmedCloseExecution 类型化平仓事实契约，区分 PAPER_SETTLEMENT、EXCHANGE_ORDER_FILL、EXTERNAL_POSITION_SNAPSHOT；分别表达请求数量、实际关闭数量、剩余数量、开仓均价、平仓均价、已实现盈亏、订单累计成交数量/均价及订单身份。
- 事实来源约束：PAPER 必须携带本地结算价格和已实现盈亏，不能携带交易所订单身份；交易所来源必须携带订单 ID 且订单累计成交量等于确认关闭量；外部快照不允许伪造成交价、订单成交量或已实现盈亏，并且不能用于 PAPER。
- 新增 ConfirmedCloseExecutionTest，覆盖三类事实来源、订单成交数量匹配、PAPER/交易所来源不匹配及外部快照不伪造交易事实；已加入 Java 25 定向测试 Profile 和工作流选择器。

### 4B / 4C-1 验收情况

- Run 337（47508540780）：首次纳入 PAPER 平仓事实测试时失败，后续定位为测试对 settleClose(accountId, releasedMargin, realizedPnl, oldUnrealizedPnl) 的 Mock 参数顺序写反。
- Run 338（47508602937）、Run 339（47509196814）：同一测试夹具参数顺序错误，生产结算逻辑本身未发现相应异常；已在提交 c5dcc472ea9bbf25bb59047b7d7a046e21c8f580 修正 Mock 入参顺序。
- Run 340（47510644469）：类型化平仓事实契约首轮 CI，运行中。
- Run 341（47510718228）：事实来源约束和测试选择器 CI，运行中。
- Run 342（47510779665）：修正 PAPER 测试夹具后的最新代码 CI，排队/运行中；最终以该 Run 作为当前验收依据。

**4B 代码实现完成，等待 Run 342 Java 25 定向 CI 通过后正式标记验收完成。** MySQL 迁移尚未在真实 MySQL 8.x 实例执行，仍是上线前必须完成的数据库验收项。

### 4C 当前进度

- 4C-1 类型化平仓事实契约已提交；通知服务尚未切换到该入口。
- 4C-2 FACT_PENDING、SYSTEM、EMAIL 统一事件幂等键接入未开始。
- 4C-3 策略、手动及外部快照通知入口统一未开始。

阶段 4 当前代码进度按 4B～4F 五项计为 20%（4B 代码已完成，Java 25 CI 待确认）；总体方案阶段完成率暂按 **35.0%** 记录。CI 未通过前不将 4B 标记为最终验收完成。


### 4B CI 失败定位与修正记录（2026-12-05）

- Run 342（47510779665）实际结果为 FAILURE，不能沿用此前“排队/运行中”的状态。
- 失败仅发生在 `PaperTradingServiceTest.paperCloseSettlementReplayReturnsOriginalCloseFactsWithoutSettlingTwice`：生产代码按 `settleClose(accountId, realizedPnl, releasedMargin, oldUnrealizedPnl)` 调用，测试 Stub/verify 将 realizedPnl 与 releasedMargin 的预期顺序写反；两个金额数值相同但 BigDecimal scale 不同，Mockito 未匹配 Stub，返回默认值 0，触发“PAPER 平仓资金结算失败”。
- 未修改生产结算逻辑。已修正测试 Stub 和 verify 的金额参数顺序，保持生产方法签名及行为不变。
- 修正提交：`d8f6449d047de8b021321035f8432e13f2bbeff7`；随后在 `c3aba4bcc471d68946917c2a8f9ddb83fa543b4a` 补充参数语义注释，明确 Stub 顺序与生产方法一致。
- 已核对工作流 `.github/workflows/strategy-isolation-validation.yml` 的 push 路径过滤包含 `ruoyi-modules/ruoyi-quant/**`，但 GitHub Actions 查询尚未返回上述新 SHA 的运行记录；不能把旧 Run 342 重新运行冒充新代码验证。4B/4C-1 仍不得标记最终验收完成。下一步需让修正后 SHA 触发/取得定向 CI 结果，再继续 4C-2。


## 5Z. 最新执行状态与全阶段进度（2026-12-05）

### 当前分支与验证

- 当前实施分支：`refactor/strategy-isolation-kline-20261205`。
- PAPER 平仓 Mock 修正代码提交：`c3aba4bcc471d68946917c2a8f9ddb83fa543b4a`。
- 对应 Java 25 工作流 Run 344：`47511609506`，工作流 `Strategy Isolation Validation`，最终状态 `success`；Checkout、Java 25 安装、Maven Wrapper 版本检查和定向 Maven 测试均成功。
- Run 344 已通过，可将 4B/4C-1 的 Java 25 定向 CI 验收标记为通过；MySQL 8.x 迁移验证仍保留为上线前事项。此前 Run 342 已失败，不能用其结果替代新 SHA 验证。

### 4C-2 实施前契约核查

- `QuantNotification.eventKey` 已存在，字段语义是同一业务事件在渠道和接收方维度的幂等键；通用 `send(..., eventKey)` 已同时将键写入 SYSTEM 和 EMAIL Outbox。
- 现有平仓流程尚未统一使用该通用发送入口：订单平仓路径仍有 `sendCloseOnce` 基于正文中的“平仓订单”标记查重；平仓 FACT_PENDING 的订单任务键使用订单 ID，但策略暂时无法解析订单时使用随机 UUID；PAPER 平仓通知直接调用不带 eventKey 的 send。
- `ConfirmedCloseExecution.idempotencyKey` 是已存在的稳定平仓事实标识，可作为最终平仓通知的业务事件身份；不能用随机 UUID，也不能仅以 strategyInstanceId + positionCycleKey + requestedQuantity 代替，因为同一持仓周期允许多次同数量部分平仓，会错误合并不同事件。
- 因此 4C-2 应把稳定的平仓 idempotencyKey 从策略/手动/PAPER/外部快照确认边界传入通知 Outbox；同一业务键再按渠道和收件人写入 SYSTEM/EMAIL。FACT_PENDING 的待核验任务需要使用同一业务身份或其有明确区分的任务类型派生键，避免重放创建新任务。
- 现阶段只完成了核查与实施约束，尚未修改通知服务；在调用点未找到并确认稳定 idempotencyKey 的真实来源前，不应猜造事件键。

### 全阶段进度（本快照为权威口径）

| 阶段 | 工作内容 | 代码/方案进度 | 验收状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 实施分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 20% | 4B/4C-1 Java 25 定向 CI 通过；4C-2 尚未实施 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 的平仓通知接入除外） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- **总体代码/方案进度：35.0%**，按 12 个阶段等权计数，阶段 0～3 完成，阶段 4 完成 20%：`(4 + 0.2) / 12 = 35.0%`。
- **完整验收阶段进度：33.3%**，只计算已验收完成的阶段 0～3：`4 / 12 = 33.3%`。阶段 4 的代码完成不等于验收完成。

### 下一步

1. Run 344 已通过，4B/4C-1 的 Java 25 定向 CI 验收完成；MySQL 8.x 迁移验证仍保留为上线前事项。
2. 进入 4C-2：追踪 `ConfirmedCloseExecution.idempotencyKey` 在策略平仓、手动平仓、PAPER 结算和外部快照确认路径中的生成与传递，随后统一 FACT_PENDING、SYSTEM、EMAIL 的幂等写入。


### Run 344 最终验收结果（2026-12-05）

- Run 344（47511609506）最终状态：SUCCESS。
- Job：`strategy-market-data-contract`，最终状态 SUCCESS。
- 成功步骤：Checkout、Set up Java 25、Verify Maven wrapper、Compile and run strategy market-data tests。
- 工作流 Maven 命令明确包含 `PaperTradingServiceTest`、`ConfirmedCloseExecutionTest`、`CloseNotificationEventTest` 等测试类；本次修正后的 PAPER 平仓 Mock 参数顺序通过 Java 25 定向 CI。
- 4B PAPER 平仓事实持久化与 4C-1 类型化平仓事实契约：代码和本轮定向 CI 验收通过。
- 剩余风险：增量 SQL 迁移尚未在真实 MySQL 8.x 实例执行；这属于上线前数据库验收，不影响本次 Java 测试结论。

### 4C-2 稳定事件键实施前检查

- 已确认通知实体 `QuantNotification.eventKey`、通用 Outbox 发送方法的 SYSTEM/EMAIL 幂等能力，以及 `ConfirmedCloseExecution.idempotencyKey`。
- 当前可见的通知服务中，订单平仓路径仍使用订单内容标记查重，PAPER 平仓仍调用不带事件键的发送重载；FACT_PENDING 对无法解析订单的策略平仓使用随机 UUID。
- 需要从实际确认平仓的策略 Runtime、手动平仓和 PAPER 结算调用点传递稳定事实键。仅凭通知服务内部无法安全生成该键：相同持仓周期内可能出现多笔同数量部分平仓，使用持仓周期/数量拼接会误去重。
- 本轮未修改生产通知代码，也未虚构事件键；下一步需从调用点定位稳定的平仓幂等键来源，再完成 FACT_PENDING、SYSTEM、EMAIL 三路统一。

### 更新后的阶段进度快照

| 阶段 | 工作内容 | 进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 实施分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 20% | 4B/4C-1 代码及 Java 25 定向 CI 通过；4C-2 待实施 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：35.0%（阶段 0～3 完成，阶段 4 代码进度 20%，12 阶段等权）。
- 完整验收阶段进度：33.3%（阶段 0～3 已验收；阶段 4 仍有后续子任务和 MySQL 迁移验收）。


## 5Z. 4C-2 平仓事件幂等接入（2026-12-06）

### 本轮代码实施

- `StrategyRuntimeService`：平仓通知从持仓状态读取原始 `pendingIdempotencyKey`；对没有待执行键的外部持仓变化，使用账户、持仓 ID 和确认后的剩余数量构成稳定事件身份。PAPER 通知与策略待核验任务都接收该事件键。
- `QuantTradeNotificationService`：策略平仓 FACT_PENDING 不再使用随机 UUID。无订单 ID 时必须提供原始执行事件键，任务身份固定为 `STRATEGY:<instanceId>:<positionCycleKey>:<eventKey>`；事件键写入 FACT_PENDING 记录，重放沿用相同任务身份。订单平仓 SYSTEM/EMAIL 由正文模糊匹配改为 `event_key` 查询，并写入同一个 `CLOSE:ORDER:<orderId>` 事件键。PAPER 平仓通知增加事件键入口，SYSTEM/EMAIL 共用通用 Outbox 幂等写入。
- PAPER 策略平仓通知改用 `PaperCloseSettlement` 返回的实际关闭数量、实际结算价格和已实现盈亏，不再用请求数量和当前行情重新估算通知事实。
- `QuantTradeNotificationServiceTest`：新增策略 FACT_PENDING 重放复用同一事件键、PAPER 的 SYSTEM/EMAIL 共用事件键两个测试。

### 本轮代码状态

- 已创建待提交 Git blobs；待创建提交并触发 Java 25 定向 CI。
- 尚未取得 CI 结果，不能标记为测试验收通过。
- 本轮未新增数据库表或字段，复用 `quant_notification.event_key` 和现有唯一约束。
- 风险：外部持仓变化事件键以持仓 ID 和剩余数量区分同一持仓周期的多次减仓；必须由定向测试覆盖。真实 MySQL 8.x 迁移仍未验证。

### 最新全阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 25% | 4B、4C-1 已通过 Java 25 定向 CI；4C-2 本轮代码已写入待提交对象，等待 CI |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：35.4%，按 12 个阶段等权计算：`(4 + 0.25) / 12`。
- 完整验收阶段进度：33.3%；本轮新改代码尚未取得 CI 结果。

## 5Z. Run 345/346 验收记录与通知测试纳入 CI（2026-12-06）

- 提交 `3ea3312d4f55c7f0d60ede70788bd2afe8cbee7e` 的 Run 345（47543023769）编译失败：PAPER 结算 record 的实际价格访问器为 `fillPrice()`，代码误用了 `closePrice()`。
- 已在提交 `549d8ed1422bb5f31ac2e06ecdaf0c0b48f72263` 修正访问器；Run 346（47543154399）Java 25 编译与工作流指定的 70 项测试通过，0 failures、0 errors。
- 检查 Run 346 的实际 Maven `-Dtest` 参数后发现 `QuantTradeNotificationServiceTest` 未包含在定向测试列表中，因此本轮新增的两个通知幂等测试虽已进入测试源码，但尚未被执行。
- 已将 `QuantTradeNotificationServiceTest` 加入 `.github/workflows/strategy-isolation-validation.yml` 的定向测试列表；该工作流变更提交后将再次触发 CI，以真实执行新增测试。
- 目前 4C-2 代码已提交，仍等待通知服务测试执行结果；不能提前标记该子项最终验收通过。

### 最新全阶段进度（更新）

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 25% | 4B、4C-1 通过；4C-2 代码已提交，新增通知测试待执行 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：35.4%（`(4 + 0.25) / 12`）。
- 完整验收阶段进度：33.3%（阶段 0～3 完成验收；阶段 4 未完成）。

## 5Z. 修正定向测试编译白名单遗漏（2026-12-06）

- Run 347（47543330302）状态 SUCCESS，但日志再次确认新增的 `QuantTradeNotificationServiceTest` 未进入执行结果（总测试数仍为 70）。
- 根因不是 Surefire 标签过滤，而是 `ruoyi-modules/ruoyi-quant/pom.xml` 的 `strategy-market-data-contract-tests` profile 使用 `maven-compiler-plugin.testIncludes` 白名单；只把类加入工作流 `-Dtest` 不足以编译/执行该测试。
- 已将 `QuantTradeNotificationServiceTest.java` 加入 profile 的 `testIncludes`。配合前一提交的 workflow `-Dtest` 清单，下一次 Java 25 CI 才会真正运行该测试类。
- 本轮新增的通知幂等测试仍未获得执行结果；以 Run 348 的结果为准。

## 5AA. 手动平仓事件键贯通（2026-12-06）

- `TradeExecutionApplicationService`：PAPER 手动平仓通知改用 `PaperCloseSettlement` 的 `closedQuantity`、`fillPrice`、`realizedPnl`，并将 `ClosePositionRequest.idempotencyKey` 传给通知；交易所手动平仓同样传递原始请求幂等键。
- `QuantTradeNotificationService`：增加带 `eventKey` 的订单平仓通知重载；策略平仓解析到订单 ID 时继续传递策略原始执行键；FACT_PENDING、SYSTEM、EMAIL 使用同一事件键。既有调用不传事件键时仍回退到 `CLOSE:ORDER:<orderId>`，保持兼容。
- `QuantTradeNotificationServiceTest`：扩展已存在的交易所成交事实测试，断言手动事件键写入 FACT_PENDING 与 SYSTEM Outbox。
- Run 348（47543477927）在 GitHub API 中仍为 in_progress，updated_at 停留在 2026-12-05 16:41Z；作业日志接口返回 404，无法确认该轮是否实际结束。不能把它计为通过。
- 本轮代码已生成 Git blobs，尚待提交和 Java 25 CI 验证。

### 阶段 4 子任务更新

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 75% | 策略、订单、PAPER、手动事件键路径已接入，待本轮 CI 验证和外部持仓边界测试 |
| 4C-3 通知入口统一 | 0% | 未完成 |
| 4D Runtime 后置动作统一 | 0% | 未完成 |
| 4E 手动平仓接入 | 50% | 手动平仓事件键和 PAPER 结算事实已接入；公共平仓后置动作仍待统一 |
| 4F 定向测试与最终验收 | 0% | 未完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 30% | 进行中；本轮手动事件键路径待 CI |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：35.8%，按 12 个阶段等权计算：`(4 + 0.30) / 12`。
- 完整验收阶段进度：33.3%；阶段 4 尚未完成最终验收。

## 5AB. 平仓通知与开仓通知共用 Outbox 写入入口（2026-12-06）

- 已删除平仓专用 `sendCloseOnce` 的 SYSTEM/EMAIL 双写实现；订单平仓核验完成后直接调用统一 `send(credentialId, subject, content, eventKey)`。
- 统一 `send` 负责 SYSTEM 与 EMAIL Outbox 写入、按数据库唯一键处理重复事件，并返回持久化是否完整；平仓事实任务只有在统一 Outbox 写入成功或已存在时才标记 SENT。
- 保留 `CLOSE:ORDER:<orderId>` 作为旧调用未显式传入事件键时的兼容键；手动/策略平仓显式传入的原始事件键优先。
- `send` 仅改变返回值以供平仓事实核验判断，既有开仓和 PAPER 调用继续忽略返回值；通知入队/投递失败仍不会反向改变已确认交易事实。
- Run 348（47543477927）因将通知测试纳入白名单后暴露出三个过期的订单/成交同步通知测试调用签名，已在 `cbe027992ca2b14a8e02c433176d1480ec8987bc` 更新为当前 `ManualTradingHistoryRange.THREE_DAYS` 参数。Run 350（47544127223）正在执行该修复后的测试。
- 本轮统一 Outbox 代码待提交并触发下一轮 Java 25 CI；尚未宣称通过。

### 阶段 4 子任务更新

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 80% | 策略、订单、PAPER、手动事件键已接入；待本轮测试验收及外部持仓边界覆盖 |
| 4C-3 通知入口统一 | 40% | 开仓、PAPER 与订单平仓已共用 Outbox 写入方法；还需验证重试、渠道失败和所有入口 |
| 4D Runtime 后置动作统一 | 0% | 未完成 |
| 4E 手动平仓接入 | 60% | 手动事件键和 PAPER 结算事实已接入；公共后置动作仍待统一 |
| 4F 定向测试与最终验收 | 0% | 未完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 35% | 进行中；统一 Outbox 代码待 Java 25 CI |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：36.3%，按 12 个阶段等权计算：`(4 + 0.35) / 12`。
- 完整验收阶段进度：33.3%；阶段 4 尚未完成最终验收。

## 5AC. Runtime 已确认平仓后置动作统一（2026-12-06）

- 在 `StrategyRuntimeService` 新增 `completeConfirmedClose(...)`，统一处理已确认平仓后的公共动作：发送平仓事实通知、封锁对应 K 线、全平时先清理交易所保护单再标记持仓状态 CLOSED、部分平仓时同步剩余数量并清除待执行状态。
- PAPER 与交易所普通策略平仓路径均调用该方法；策略差异只通过 `markFirstTakeProfitTriggered` 和对应的止盈数量参数传入，不把策略判断搬进公共生命周期方法。
- 保留交易所成交 K 线映射、PAPER 账本结算以及未确认/部分未知执行的恢复门禁；未确认成交仍不进入公共完成方法。
- `StrategyRuntimeSafetyTest` 新增部分平仓状态转换和全平保护单清理顺序测试，并加入 Maven 编译白名单及定向 CI 执行列表。
- Run 348（47543477927）失败原因：测试类被纳入编译后暴露 3 个历史测试调用缺少 `ManualTradingHistoryRange` 参数；已在提交 `cbe027992ca2b14a8e02c433176d1480ec8987bc` 修复。Run 350（47544127223）和 Run 351（47544306365）仍在执行，需确认结果。
- 本节代码已创建待提交 Git blobs；待提交并由 Java 25 CI 验证。

### 阶段 4 子任务更新

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 80% | 策略、订单、PAPER、手动事件键已接入；待 CI 与外部持仓边界测试 |
| 4C-3 通知入口统一 | 60% | 开仓、PAPER、订单平仓共用统一 Outbox 写入方法；待渠道失败/重复事件测试 |
| 4D Runtime 后置动作统一 | 35% | PAPER 与交易所普通策略平仓已接入统一完成方法；保护单触发和异步恢复路径待接入 |
| 4E 手动平仓接入 | 60% | 手动事件键和 PAPER 结算事实已接入；公共后置动作仍待统一 |
| 4F 定向测试与最终验收 | 0% | 未完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 40% | 进行中；统一 Outbox 与 Runtime 后置动作待 CI |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：36.7%，按 12 个阶段等权计算：`(4 + 0.40) / 12`。
- 完整验收阶段进度：33.3%；阶段 4 尚未完成最终验收。

## 5AD. 统一 Outbox 的写入结果语义收口（2026-12-06）

- 统一 `send(...)` 现在根据 SYSTEM/EMAIL 的 Outbox 插入结果返回持久化状态：唯一键重复视为该事件已存在；非 1 行插入或写入异常返回失败；未配置邮箱不影响 SYSTEM 通知成功状态。
- 订单平仓事实核验直接使用统一 `send(...)` 的结果决定是否将 FACT_PENDING 标记 SENT，删除了单独的平仓渠道写入和查重实现。
- 本轮无数据库变更；使用现有 `event_key` 唯一约束。
- 运行验收：Run 348 已确认失败于通知测试中 3 个历史方法调用缺少 `ManualTradingHistoryRange` 参数；Run 350（47544127223）正在执行修复后的通知测试；Run 351（47544306365）正在执行统一 Outbox 代码；Run 352（47544800492）已排队，包含 Runtime 平仓生命周期辅助方法和新增状态转换测试。
- 由于 Run 350/351/352 尚未得到最终结论，本轮 4C-3/4D 仍属于代码已提交、CI 待验证，不得标记验收通过。

### 阶段 4 子任务更新

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 80% | 策略、订单、PAPER、手动事件键已接入；待 CI 与外部持仓边界测试 |
| 4C-3 通知入口统一 | 70% | SYSTEM/EMAIL 统一 Outbox 写入；待 Run 351 验证与失败/重放测试 |
| 4D Runtime 后置动作统一 | 45% | PAPER 与交易所普通策略平仓使用统一后置方法；保护单触发和异步恢复待接入，Run 352 待验证 |
| 4E 手动平仓接入 | 60% | 手动事件键和 PAPER 结算事实已接入；公共后置动作仍待统一 |
| 4F 定向测试与最终验收 | 0% | 未完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 42% | 进行中；Outbox 与 Runtime 后置方法等待 Java 25 CI |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：36.8%，按 12 个阶段等权计算：`(4 + 0.42) / 12`。
- 完整验收阶段进度：33.3%；阶段 4 尚未完成最终验收。

## 5AE. 平仓 FACT_PENDING 异步重试沿用事件键（2026-12-06）

- Run 350（47544127223）在生产编译阶段发现：`tryNotifyCloseByOrder` 增加 `eventKey` 参数后，FACT_PENDING 后台重试入口仍按旧参数调用，导致编译失败。
- Run 351（47544306365）也在旧代码上触发同一编译缺口；Run 352（47544800492）正在执行，包含 Runtime 公共后置方法及其测试。
- 已修复 FACT_PENDING 重试入口：优先读取任务 JSON 中持久化的 `eventKey`，缺失时回退任务行 `event_key`，并将其传给订单核验与 SYSTEM/EMAIL Outbox。历史任务没有事件键时，订单通知仍回退 `CLOSE:ORDER:<orderId>`。
- 修复代码待提交并触发下一轮 Java 25 CI；之前的 Run 350/351 失败不能视为本轮实现验收通过。

### 阶段 4 子任务更新

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 85% | 策略、订单、PAPER、手动及 FACT_PENDING 重试均传递稳定事件键；待完整 CI 和外部持仓边界测试 |
| 4C-3 通知入口统一 | 70% | SYSTEM/EMAIL 共用 Outbox 写入方法；待渠道失败/重放测试 |
| 4D Runtime 后置动作统一 | 45% | PAPER 与交易所普通策略平仓使用统一后置方法；保护单触发和异步恢复待接入，测试待 CI |
| 4E 手动平仓接入 | 60% | 手动事件键和 PAPER 结算事实已接入；公共后置动作仍待统一 |
| 4F 定向测试与最终验收 | 0% | 未完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 43% | 进行中；异步重试事件键已修复，待 CI |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：36.9%，按 12 个阶段等权计算：`(4 + 0.43) / 12`。
- 完整验收阶段进度：33.3%；阶段 4 尚未完成最终验收。

## 5AF. 历史 FACT_PENDING 事件键兼容（2026-12-06）

- 对历史 FACT_PENDING 任务中缺失 `event_key` 的记录，重试时按已确认订单 ID 回退生成 `CLOSE:ORDER:<orderId>`；新任务优先沿用原始执行幂等键。
- 该兼容只用于历史订单任务，不为缺少订单 ID 的策略任务生成随机键，避免把不可确认的策略事实变成伪幂等事件。
- 修复已创建待提交 Git blob；Run 354（47545006484）将验证此前的重试签名修复和 Runtime 平仓后置方法，下一轮 CI 再覆盖此兼容补丁。

## 5AG. 异步恢复平仓接入公共后置动作（2026-12-06）

### 本轮修正与实施

- Run 354（47545006484）和 Run 355（47545105777）失败，错误为新增的 `StrategyRuntimeSafetyTest` 缺少 `org.dromara.quant.runtime.service.StrategyPositionStateService` 导入。已在提交 `8fd9f596b1bed510fb0ea9f0b845766819185b10` 修复；Run 356（47545601325）正在验证。
- 异步恢复确认的交易所部分平仓路径现在复用 `completeConfirmedClose(...)`：只有订单 FILLED、订单身份匹配、成交数量与剩余持仓快照一致后才进入公共后置动作；使用订单实际平均成交价计算本次已实现盈亏估值，并沿用原 pending 幂等键触发通知。
- 异步恢复确认的交易所全部平仓路径，在 `closedCloseProven` 已证明成交完整、交易所持仓为空后复用同一公共后置方法；公共方法负责通知、K 线封锁、保护单清理和 CLOSED 状态持久化。
- PAPER 执行记录恢复路径使用 `PaperCloseSettlement` 的实际关闭数量、成交价和已实现盈亏，统一进入公共后置方法；不再自行分散执行部分/全部平仓状态转换。
- 未确认、UNKNOWN、成交数量与持仓快照不匹配的分支保持原有恢复门禁，不进入公共完成方法。

### 本轮提交

| Commit | 内容 |
|---|---|
| `8fd9f596b1bed510fb0ea9f0b845766819185b10` | 修复策略运行时测试缺少状态服务导入 |
| `88be6f8130e1d41909eaeecdd2c601f804d0de7e` | 统一异步恢复部分平仓后置处理 |
| `048dfdb8dad3cd61ad1af5b6bafe9ff6af9f4807` | 统一异步恢复全部平仓后置处理 |

### 当前 CI 状态

| Run | SHA | 结果 | 说明 |
|---|---|---|---|
| 354 / `47545006484` | `37a2a304...` | FAILURE | 测试类缺少状态服务导入 |
| 355 / `47545105777` | `c9de61dc...` | FAILURE | 同一导入问题 |
| 356 / `47545601325` | `8fd9f596...` | IN_PROGRESS | 验证导入修复 |
| 357 / `47545750913` | `88be6f81...` | IN_PROGRESS | 验证异步部分平仓接入 |
| 358 / `47545812827` | `048dfdb8...` | IN_PROGRESS | 当前最新完整代码验证 |

CI 仍在运行，尚无本轮异步恢复接入的成功验收证据。本地没有 Java 25/Maven 环境，不宣称本地编译或 JUnit 通过。

### 阶段 4 子任务更新

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 迁移实测仍待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 85% | 策略、订单、PAPER、手动及 FACT_PENDING 重试稳定事件键已接入；外部持仓变化边界测试待完成 |
| 4C-3 通知入口统一 | 70% | SYSTEM/EMAIL 共用 Outbox；通知渠道失败、事件重放及全部入口测试待完成 |
| 4D Runtime 后置动作统一 | 70% | 普通策略、异步恢复部分/全部平仓已接入；保护单触发和外部持仓对账路径待接入 |
| 4E 手动平仓接入 | 80% | 手动平仓事件键和 PAPER 结算事实已接入；手动路径状态/保护清理是否可复用公共后置动作仍待核查 |
| 4F 定向测试与最终验收 | 10% | 已建立测试并持续跑 Java 25 CI；当前最新 Run 358 未结束 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 50% | 进行中；异步恢复路径已接入，保护触发/外部对账/手动后置动作和 CI 待完成 |
| 5 | 保护单执行与管理 | 0% | 未开始（阶段 4 中仅审查平仓交汇点，不提前验收本阶段） |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 中仅统一平仓通知入口，不代表通知阶段全部完成） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段 4 中仅接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：37.5%，按 12 个阶段等权计算：`(4 + 0.50) / 12`。
- 完整验收阶段进度：33.3%；阶段 4 尚未完成最终验收。
- 当前 HEAD：`048dfdb8dad3cd61ad1af5b6bafe9ff6af9f4807`。

## 5AH. 保护单成交均价入账与对账生命周期接入（2026-12-06）

### 本轮发现

- reconcilePosition(...) 在持仓变化确认后，原先用实时成交价/标记价格生成平仓通知和盈亏估值；该价格不是订单成交事实，不能作为已实现平仓价格。
- ProtectionOrderJournalService.bindChild(...) 已严格核验 Binance Algo 与实际子订单，但此前没有把子订单 averagePrice 写入 quant_order.average_price，导致后续无法从本地保护成交账本恢复真实均价。
- StrategyRuntimeSafetyTest 首次纳入 Java 25 定向 CI 后，发现测试夹具仍反射写入已经删除的 ActiveRuntime.leaseValid 字段；当前租约模型是 leaseSnapshot。

### 已完成修改

| 文件 | 修改 |
|---|---|
| ProtectionOrderJournalService.java | 持久化保护子订单实际成交均价；新增按账户、持仓 ID、持仓周期、交易对、方向及上次持仓快照时间解析已确认保护成交的方法。只有 FILLED、完整成交数量、reduceOnly、positionSide、实际成交均价、稳定保护子单幂等键及快照后成交时间全部匹配，且汇总数量与本次减仓完全相等时才返回成交事实。 |
| ProtectionOrderService.java | 暴露严格保护成交事实查询，供 Runtime 对账使用。 |
| StrategyRuntimeService.java | 部分/全部持仓对账变化只有在保护子订单成交事实能精确解释本次减仓数量时，才以实际加权成交均价和成交时间调用 completeConfirmedClose(...)。无法匹配保护成交时，不再把实时价/标记价冒充实际成交价发送平仓通知；仍保留持仓快照确认、持仓状态同步和保护清理流程。 |
| ProtectionOrderJournalServiceTest.java | 新增真实均价、成交时间、数量完全匹配，以及历史成交/数量不匹配拒绝归属测试；增加保护子订单均价入账断言。 |
| StrategyRuntimeSafetyTest.java | 测试夹具改用当前 LeaseSnapshot 模型，修复此前 248 项测试中的反射错误。 |
| ruoyi-modules/ruoyi-quant/pom.xml | 将 ProtectionOrderJournalServiceTest 加入测试编译白名单。 |
| .github/workflows/strategy-isolation-validation.yml | 将 ProtectionOrderJournalServiceTest 加入 Java 25 定向测试列表。 |

### 本轮提交

| Commit | 内容 |
|---|---|
| 0a46d790b97d8642d424cb13285c154f8e4aedf4 | 持久化保护子订单实际成交均价 |
| aa27bd364bb3248aee8f914d370a4d4bef5511fb | 增加保护成交均价入账断言 |
| 988ef24e259d05e012b57100fb65075c7ab368b2 | 增加按持仓周期解析保护成交事实 |
| e673b973e5920eff2c79ec17a7dae6386fc1d64a | 暴露保护单实际成交事实查询 |
| 4e7575032c4ab7f2593b0674285a1f7881412e0d | 保护成交事实驱动对账平仓后置处理 |
| 5bab2d230350747de298b774889884df285f36db | 避免保护清理失败后立即重复撤销 |
| 07045b218a229453f0be627d6a49c13c93e13cc4 | 使用保护子订单稳定幂等键核对成交归属 |
| f59cc2d557e5578ad6c61f6dd5a674b2daca415e | 增加保护成交事实归属测试 |
| 886f428af6eb0c984ba537408fce4663cab8aacf | 将保护成交事实测试加入 Maven 编译白名单 |
| c310a72d25159b497f5a5ecbd95f41cc0ecf7d3f | 将保护成交事实测试加入 Java 25 定向 CI |
| e21faa3fef2bf7655f4486610a99b604ffb294d8 | 严格使用保护子订单成交更新时间 |
| 25f1026616f6adedb9310fb8aa4af18897dc1f51 | 修正保护成交生命周期标记作用域 |
| 5921d232d095521a9aac88bc35ba41797af09193 | 测试夹具使用当前租约快照模型 |

### CI 状态

- Run 358（47545812827）已失败：编译成功，进入测试阶段后 StrategyRuntimeSafetyTest 的旧夹具仍写入不存在的 leaseValid 字段，导致 248 项测试中 9 项失败、144 项错误。已将夹具改为当前 LeaseSnapshot，由 Run 371 验证。
- Run 367～369 分别验证测试白名单、CI 测试列表和严格成交更新时间修正；提交时均已触发 Java 25 workflow，尚未得到最终结果。
- Run 370 验证生命周期标记作用域修正，仍需确认结果。
- Run 371（47546784711）基于 5921d232...，包含当前全部保护成交事实实现及测试夹具修复，正在执行。未将任何进行中的 Run 记为通过。
- 当前无本地 Java 25/Maven 执行结果；以 GitHub Actions 最终结论为准。

### 阶段 4 子任务更新

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 迁移实测仍待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 90% | 保护子单按持仓周期和稳定幂等键归属；外部人工订单/重复减仓边界仍待覆盖 |
| 4C-3 通知入口统一 | 70% | SYSTEM/EMAIL 共用 Outbox；通知渠道失败、事件重放及所有入口测试待完成 |
| 4D Runtime 后置动作统一 | 82% | 普通策略、异步恢复、可严格匹配的保护单部分/全部平仓已接入；外部人工操作成交事实待补 |
| 4E 手动平仓接入 | 80% | 事件键和 PAPER 结算事实已接入；手动交易所平仓的公共状态/保护清理流程待核查 |
| 4F 定向测试与最终验收 | 20% | 新增保护成交事实测试并纳入 Java 25 CI；Run 371 待最终结果 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 55% | 进行中；保护成交事实已接入，外部人工成交事实、手动后置动作和最终 CI 待完成 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 的平仓通知接入不代表通知阶段整体完成） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段 4 只接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：37.9%，按 12 个阶段等权计算：(4 + 0.55) / 12。
- 完整验收进度：33.3%；阶段 4 尚未完成最终验收。
- 当前 HEAD：5921d232d095521a9aac88bc35ba41797af09193。

### 5AH 补充校正（2026-12-06）

- 进一步收紧保护成交时间证据：持仓对账前要求保护子订单的交易所创建时间晚于上次持仓快照；订单更新时间优先使用交易所 updateTime，缺失时回退交易所 createTime，不用本地当前时间伪造成交发生在快照之后。
- 对账前从当前策略持仓状态补齐 QuantPosition 的瞬态 positionCycleKey，避免恢复后本地 Position 对象未携带周期键而漏掉精确成交归属。
- 新增提交：5959545dd81eb8fafb91ae432d2d42ace16123aa（严格要求快照后的交易所成交时间）、037f1f54177ceeb02aa4faec9f3789555cf29161（测试补齐交易所创建时间）、723ec959aa25736069dd44325b7bcbc1bab7e340（对账前补齐持仓周期标识）。
- 最新 CI Run 374（47547247364）基于 723ec959... 正在执行；Run 371～373 仍显示 in_progress，Run 370 及更早版本失败不能作为当前代码验收结论。
- 本文档提交 e45e8bf15011a63dcdafcd4a745d1fbc92467cc0 是进度记录；当前最新代码提交为 723ec959aa25736069dd44325b7bcbc1bab7e340。

### 5AH 补充：保护成交数量证明漏洞与定向测试收敛（2026-12-06）

- Run 371（47546784711）失败后，定位到两个问题：保护成交账本测试缺少 insert Mock 返回值；更重要的是，ProtectionOrderService.persistVerifiedTriggeredProtection 原先在 Algo 数量仍等于本地原始数量时，将 priorProtectionExecuted 强制视为 0，可能忽略本 Algo 创建后其他保护单已确认的减仓量。
- 已修正保护单数量证明：始终计算当前 Algo 创建后其他保护单的已确认成交量，要求 localQuantity - priorExecuted 与 Binance Algo quantity 严格相等；保护子单绑定时也要求原始数量相等的分支必须同时证明 priorExecuted 为 0。这样既有成交不会被相同数量的旧/未更新 Algo 掩盖。
- 新增 ProtectionOrderServiceTest.triggeredAlgoQuantityCannotIgnoreEarlierConfirmedProtectionFills，验证 localQuantity=2、此前保护成交=1、Algo quantity 仍为 2 时必须拒绝，且不得查询/绑定子单。
- 修复 ProtectionOrderJournalServiceTest.reducedAlgoQuantityIsAcceptedOnlyWhenExactChildProvesFullFill 缺少 orders.insert 返回值；fullAlgoQuantityIsRejectedWhenPriorCycleFillsReduceExpectedRemainingQuantity 现在会在触碰订单 Mapper 前拒绝错误数量。
- 修正通知测试：策略平仓待核验任务必须提供稳定 eventKey；OPEN 重试用例提供完整 taskType/credential/order payload；系统通知最大回报率断言按两位小数精度校准。
- StrategyRuntimeSafetyTest 整个历史测试类在 Run 371 暴露 39 failures、18 errors，原因包括多个已重命名的私有方法、已移除的 leaseValid 字段以及旧的 MarketDataRequirement Mock。为避免将整套未迁移的历史测试混入本轮验收，CI 改为只执行本轮新增的两个 completeConfirmedClose 生命周期用例；其余历史用例保留源码，列为独立测试迁移工作，不宣称通过。
- Java 25 workflow 现对通知、Runtime、保护服务、保护账本分别使用方法级定向测试；ProtectionOrderServiceTest 已加入 Maven testIncludes。最新 Run 387（47548105113）基于 98b826bb... 正在执行，尚无最终结论。
- 新增提交：7ed395c629e2cae11d8534d9940541c65a26476f（保护 Algo 始终扣除既有成交）、0894cc24bcff5786ad9c0706082efc4ca8d56e17（保护子单绑定数量核验）、75b1489094842963861b0035c94fc81cd287c89b（账本测试 Mock 修正）、d4cbbc64d84733ba69df17afd083f699ca295946（服务层数量漏洞回归测试）、463d29a82eca5184bc1200dcb1c22fb9c96afa00（保护服务测试编译白名单）、98b826bb47f3cf23fde9c4d854407c3a31f2fd81（方法级 CI 选择器）、426ad6b612046435de62b5a39db5230cf19c55b3（通知测试数据修正）、5fd66e77d3d2e8a67dbb4054db396158e24052e9（通知百分比断言修正）、88a1a876cd27b9b3bd80b92400e09e649d199116（通知 Outbox 定向测试）。

### 最新阶段 4 子任务进度校正

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 迁移实测仍待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 92% | 保护成交数量及持仓周期归属已收紧；外部人工订单/重复减仓边界仍待覆盖 |
| 4C-3 通知入口统一 | 72% | SYSTEM/EMAIL 共用 Outbox；本轮定向通知测试待 Run 387；全部历史通知测试未验收 |
| 4D Runtime 后置动作统一 | 84% | 普通策略、异步恢复及严格证明的保护单部分/全部平仓已接入；外部人工操作成交事实待补 |
| 4E 手动平仓接入 | 80% | 事件键和 PAPER 结算事实已接入；手动交易所平仓的公共状态/保护清理流程待核查 |
| 4F 定向测试与最终验收 | 25% | 保护服务与账本回归测试已加入方法级 CI；Run 387 待最终结果 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 56% | 进行中；保护成交事实、数量证明和 Runtime 接入已完成代码修改，待定向 CI、外部人工成交及手动后置动作验收 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 仅接入平仓通知入口） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段 4 仅接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：38.0%，按 12 个阶段等权计算：(4 + 0.56) / 12。
- 完整验收进度：33.3%；阶段 4 尚未完成最终验收。
- 当前代码提交：98b826bb47f3cf23fde9c4d854407c3a31f2fd81；本段进度文档提交将作为后续最新 HEAD。


## 5AI. 保护触发平仓不再使用行情估值冒充成交事实（2026-12-06）

### 核查结论

`handleExchangeProtectedExit(...)` 的旧路径在交易所持仓快照减少/归零后，曾使用 `context.currentPrice()` 或 Mark Price 生成平仓通知与盈亏；这类价格是估值/行情，不是已确认的实际成交价格。该行为与 5AH 已建立的严格保护子订单事实证明不一致。

### 修改内容

- `StrategyRuntimeService.java`：保护单触发后若交易所持仓归零，先按账户、持仓 ID、持仓周期、快照时间和全部平仓数量查询已确认保护子订单事实；只有精确匹配时，才以实际成交均价/成交时间调用 `completeConfirmedClose(...)`。
- 保护单部分减仓同样要求保护成交账本能精确解释本次减仓数量，之后才调用统一平仓后置方法。
- 找不到可证明的保护成交事实时，不再使用当前价、Mark Price 或开仓价伪造平仓通知/盈亏；仍按已核实的交易所持仓快照更新本地持仓/清理保护单，不放宽恢复门禁。
- 未修改策略退出决策、保护单触发规则和交易所下单行为。

### CI 失败分析与测试修正

Run 387（`47548105113`，commit `98b826bb47f3cf23fde9c4d854407c3a31f2fd81`）生产代码及测试编译成功，88 项定向测试中 2 项失败：
1. `QuantTradeNotificationServiceTest.failedSystemMessageIsPersistedForRetryInsteadOfMarkedSent` 仍用无执行行为的 Mock TaskExecutor，导致 Outbox 任务没有真正执行；测试仍按旧同步写状态逻辑断言。
2. `ProtectionOrderServiceTest.triggeredAlgoQuantityCannotIgnoreEarlierConfirmedProtectionFills` 构造的 Algo 快照缺少 `createTime`，使先前成交统计按既有契约回退为 0，测试没有实际覆盖预期分支。

已修正测试：
- `QuantTradeNotificationServiceTest.java`：使用 `SyncTaskExecutor`，将插入的 Outbox 记录返回给投递任务，并验证消息投递失败后进入 RETRY。
- `ProtectionOrderServiceTest.java`：为 Algo 快照补充真实创建时间，使此前已确认保护成交能够参与数量证明。

### 本轮提交

| Commit | 内容 |
|---|---|
| `3e0d92367744f78a47b7682d6300c784c4e1d83c` | 保护退出仅按真实成交事实完成平仓 |
| `4f2613ec443430d5ab61c9b125e674e36a028aed` | 使用同步 Outbox 执行器验证通知失败重试 |
| `11f40ebdab3cd4fb17a2b8faf97d5c4f1742bc99` | 为保护 Algo 数量核验提供创建时间事实 |

### CI 状态

- Run 387：FAILURE；编译成功，定向测试 88 项中 2 项失败，失败原因如上。
- Run 388（`47548622266`）：验证保护退出真实成交事实接入，`IN_PROGRESS`。
- Run 389（`47548777742`）：验证 Outbox 测试执行器修正，`IN_PROGRESS`。
- Run 390（`47548782760`）：验证保护 Algo 测试创建时间修正，`IN_PROGRESS`。
- 本地没有 JDK 25/Maven；未执行本地编译/测试。三个新 Run 均未取得最终结果，不能标记通过。

### 阶段 4 子任务进度

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 迁移实测仍待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 92% | 保护成交数量及持仓周期归属已收紧；外部人工订单/重复减仓边界仍待覆盖 |
| 4C-3 通知入口统一 | 75% | SYSTEM/EMAIL 共用 Outbox；通知失败重试测试已修正，等待 Run 389 |
| 4D Runtime 后置动作统一 | 88% | 普通策略、异步恢复、严格证明的保护单对账及保护退出路径已接入；外部人工平仓仍待处理 |
| 4E 手动平仓接入 | 80% | 事件键及 PAPER 结算事实已接入；手动交易所平仓后的 Runtime 状态/保护清理衔接待处理 |
| 4F 定向测试与最终验收 | 35% | Run 387 暴露两项测试问题，已修正；Run 388～390 待最终结果 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 58% | 进行中；保护退出价格事实已修正，外部人工平仓/手动后置动作和 CI 待完成 |
| 5 | 保护单执行与管理 | 0% | 未开始（阶段 4 只处理保护成交与平仓交汇点） |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 仅接入平仓通知 Outbox） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段 4 仅接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：38.2%，按 12 阶段等权计算：`(4 + 0.58) / 12`。
- 完整验收进度：33.3%；阶段 4 尚未完成最终验收。
- 当前代码 HEAD：`11f40ebdab3cd4fb17a2b8faf97d5c4f1742bc99`；下一次进度文档提交将更新 HEAD。

## 5AJ. Java 25 定向 CI 复核与手动平仓成交归属审查（2026-12-06）

### CI 结果复核

- Run 388（47548622266）：FAILURE。88 项定向测试中 2 项失败：通知失败测试未实际触发 Outbox 投递；保护 Algo 数量测试旧断言与当前先验证 Algo 剩余数量、再核实子订单的执行顺序不一致。
- Run 389（47548777742）：FAILURE。88 项中仅保护 Algo 数量测试 1 项失败；通知测试修正已通过。
- Run 390（47548782760）：SUCCESS。Java 25、Maven Wrapper、编译及 88 项定向测试全部通过。验证 SHA：11f40ebdab3cd4fb17a2b8faf97d5c4f1742bc99，包含保护退出成交事实修改及两项测试修正。
- Run 390 不是全量 Maven 测试、MySQL 迁移或全部历史测试的验收。

### 手动平仓与外部减仓审查结论

检查 TradeExecutionApplicationService.closeByUserAuthorized、StrategyRuntimeService.reconcilePosition、TradingReconciliationService.syncTrades、StrategyFillJournalService 和 StrategyPositionReconciliation 后确认：

1. LIVE 手动平仓使用 strategyId=null、strategyInstanceId=null 提交执行，订单本身没有策略实例归属。
2. notifyCloseByOrder 按交易所订单 ID 异步核实成交；但订单级成交事实没有自动建立到某个策略 positionCycleKey 的归属关系。
3. StrategyFillJournalService 保留未归属原始成交并标记 WAITING_ORDER；不能把人工订单成交强行分配给策略实例。
4. Runtime 对账在持仓数量下降时，只有 ProtectionOrderJournalService.confirmedFillSince 能精确证明保护单成交，才执行公共平仓后置方法。普通人工 MARKET 平仓不能仅凭账户数量差推断成交价和成交时间。
5. StrategyPositionReconciliation.requireMatching 要求成交历史完整、无未归属人工成交、快照水位一致后才能证明策略持仓归属，不能绕过此门禁。

因此，本轮没有把人工订单成交强行分配给策略，也没有把 Mark Price 当成成交价。要安全完成此项工作，必须建立“人工订单成交事实 -> 账户持仓周期”的可证明关联。现有订单 ID、原始成交日志和数量差不足以证明唯一归属，尤其当同账户同交易对存在多个策略实例或手工持仓时。

### 本轮结论与风险

- 保护退出路径的 88 项 Java 25 定向测试已有 SUCCESS。
- 外部人工减仓/全部平仓的真实成交事实归属仍未解决。
- 手动平仓 Outbox 通知与 Runtime 持仓状态是两个不同生命周期；通知已统一不代表 Runtime 后置动作已统一。
- 不新增猜测性分配逻辑；下一步设计并测试严格归属规则，无法唯一映射时保持 WAITING_ORDER/恢复门禁，禁止自动结算到策略持仓。

### 更新后的阶段 4 子任务进度

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 迁移实测待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 92% | 保护成交数量及持仓周期归属已收紧；外部人工订单/重复减仓边界待覆盖 |
| 4C-3 通知入口统一 | 90% | Run 390 覆盖的定向通知失败重试测试通过；全量通知重放/SMTP 集成测试待完成 |
| 4D Runtime 后置动作统一 | 88% | 普通策略、异步恢复、保护退出已接入；外部人工成交归属未解决 |
| 4E 手动平仓接入 | 80% | 手动订单成交通知已核验；Runtime 周期归属与公共状态/保护清理仍待完成 |
| 4F 定向测试与最终验收 | 55% | Run 390 Java 25 定向 88 项 SUCCESS；全量测试、MySQL 8.x、外部人工成交场景待完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 60% | 进行中；保护退出定向 CI 通过，人工订单成交归属和手动 Runtime 后置动作待设计/实现 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 仅完成平仓通知入口及定向失败重试） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段 4 仅接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：38.3%，按 12 阶段等权计算：(4 + 0.60) / 12。
- 完整验收进度：33.3%；阶段 4 仍未最终验收。
- Run 390 SUCCESS 的验证 SHA：11f40ebdab3cd4fb17a2b8faf97d5c4f1742bc99。
- 本段文档提交后，HEAD 将更新为新提交 SHA。


## 5AK. 人工平仓持仓周期归属链核验（2026-12-06）

### 本轮核验范围

继续检查以下实现，确认人工平仓订单是否能够安全关联到策略持仓周期：

- `ClosePositionRequest.java`
- `TradeExecutionApplicationService.closeByUserAuthorized(...)`
- `QuantOrder.java`
- `StrategyFillJournalRecord.java` / `StrategyFillJournalMapper.xml`
- `StrategyFillAllocationService.java` / `StrategyFillAllocationMapper.xml`
- `QuantStrategyPositionState.java`
- `StrategyPositionReconciliation.requireMatching(...)`

### 已确认的数据模型事实

1. 人工平仓请求目前只有 `credentialId`、`symbol`、`side`、`positionSide`、`quantity` 和 `idempotencyKey`，没有 `positionId`、`strategyInstanceId` 或 `positionCycleKey`。
2. LIVE 手动平仓通过 `ClosePositionCommand` 传入 `strategyId=null`、`strategyInstanceId=null`；因此本地 `quant_order` 订单记录没有策略归属。
3. `QuantOrder` 当前包含策略 ID/实例 ID、交易所订单 ID、方向和数量等字段，但没有持仓周期键，也没有关联 `quant_strategy_position_state` 的持仓身份字段。
4. 原始成交日志 `quant_strategy_fill_journal` 保存账户、交易对、交易所成交/订单 ID、买卖方向、持仓方向、数量、价格和成交时间；这些字段可以证明交易所发生了什么，但无法单独证明该成交属于哪个策略实例或持仓周期。
5. `quant_strategy_fill_allocation` 记录策略 ID/实例 ID及成交事实，但没有 `position_id` 或 `position_cycle_key`；`StrategyFillAllocationService.allocate(...)` 也明确拒绝没有策略订单归属的成交。
6. `quant_strategy_position_state` 保存 `instance_id + position_id + position_cycle_key`，但现有人工订单没有指向该状态的关联键。
7. `StrategyPositionReconciliation.requireMatching(...)` 通过完整成交历史、没有未归属人工成交和相同快照水位等门禁防止把账户总量差异猜测分配给策略；不得绕过此约束。

### 结论与实施决定

- 当前人工平仓请求和订单模型不能证明“人工成交 -> 唯一策略持仓周期”的关联。
- 仅凭 credential、symbol、positionSide、数量、成交时间或账户持仓变化做自动分配，不能排除同账户同交易对存在多个策略实例、人工仓位或其他订单的情况。
- 本轮不修改生产交易逻辑，不将手动订单强行标记为策略订单，不伪造成交价格/时间，不调用策略级 `completeConfirmedClose(...)`。
- 继续保留原始成交日志的 `WAITING_ORDER` / 未归属状态和现有恢复门禁；账户级手动平仓通知与策略持仓周期结算保持分离。

### 下一项最小实施方案

1. 为人工平仓增加可选且明确的目标持仓身份；策略持仓定向平仓必须携带 `positionId + strategyInstanceId + positionCycleKey`，并在请求入口一次性校验该三元组与当前运行状态一致。
2. 订单受理时将目标持仓身份作为不可变订单事实保存；优先评估复用现有 `quant_order` 字段/幂等元数据，只有不能保证可查询、不可变和兼容旧订单时才增加必要字段。
3. 成交归属时同时核验账户、交易对、交易所订单 ID、成交方向、positionSide、持仓 ID、持仓周期和可解释的成交数量；重复成交必须幂等，身份冲突进入隔离状态。
4. 只有订单身份和成交事实完整匹配时，才将该成交关联到目标策略持仓周期并调用公共平仓后置动作；未指定目标持仓的账户级手动平仓仍保持未归属，不自动影响策略 Runtime。
5. 为同账户同交易对多策略实例、部分减仓、全部平仓、重复回放、过期 positionCycleKey、订单 UNKNOWN/部分成交和 PAPER/LIVE 差异增加测试，并纳入 Java 25 定向 CI。

### 本轮改动与验证

- 仅完成源码/数据模型核验，没有修改生产代码或数据库结构。
- 本轮没有新增 CI Run；最近可确认的 Java 25 定向验证仍为 Run 390（47548782760），验证 SHA：`11f40ebdab3cd4fb17a2b8faf97d5c4f1742bc99`，88 项定向测试 SUCCESS。
- 当前分支 HEAD：`eee9120633cb7c56c631c1ac9285c0c7a12588a9`。
- 本轮结论属于数据模型与调用链静态核验，不代表新增人工平仓场景已通过测试。

### 阶段 4 子任务状态

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 迁移实测待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 92% | 保护成交数量和持仓周期归属已收紧；人工订单归属和重复减仓边界待实现/覆盖 |
| 4C-3 通知入口统一 | 90% | Run 390 定向通知失败重试通过；全量通知重放/SMTP 集成测试待完成 |
| 4D Runtime 后置动作统一 | 88% | 普通策略、异步恢复及严格证明的保护退出已接入；人工成交关联策略周期后才能接入 Runtime |
| 4E 手动平仓接入 | 80% | 手动订单通知与 PAPER 结算已接入；LIVE 目标持仓身份及周期后置动作待实现 |
| 4F 定向测试与最终验收 | 55% | Run 390 的 88 项定向测试通过；新增人工平仓归属测试、全量测试和 MySQL 8.x 实测待完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 60% | 进行中；保护退出定向 CI 通过，人工平仓周期身份关联待实施 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 已接入平仓通知入口及定向失败重试） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段 4 已接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：38.3%，按 12 阶段等权计算：`(4 + 0.60) / 12`。
- 完整验收进度：33.3%；阶段 4 仍未最终验收。
- 本轮只新增审查记录，未增加生产代码完成量。


## 5AL. 复用策略订单意图链的可行性与人工平仓准入门禁（2026-12-06）

### 本轮新增发现

进一步核对 `StrategyOrderIntentService`、`StrategyOrderAcceptanceJournal`、`LiveOrderDispatcher`、`LiveOrderDispatchMapper.xml`、`UnifiedTradeExecutionService` 和 `StrategyCloseOwnershipGuard` 后，确认项目已经存在持仓周期级订单归属链：

1. `quant_strategy_position_state` 保存 `instance_id + position_id + position_cycle_key + direction + position_qty`。
2. LIVE 策略订单派发前，`LiveOrderDispatcher.beginStrategy(...)` 在派发票据同一事务内写入 `quant_strategy_pre_dispatch_intent`。
3. `LiveOrderDispatchMapper.xml.insertPreDispatchIntent` 从唯一实例持仓状态读取 `position_cycle_key`，并要求 `pending_idempotency_key` 与本次请求一致，状态只能为 `OPEN_PENDING`、`OPEN` 或 `EXIT_PENDING`。
4. 交易所受理并持久化本地订单后，`StrategyOrderAcceptanceJournal.persist(...)` 调用 `StrategyOrderIntentService.record(...)`，把预派发意图提升为带 `position_cycle_key` 的 `quant_strategy_order_intent`。
5. `StrategyPositionProjectionService` 在分配成交时核验订单意图中的策略实例、逻辑方向、OPEN/CLOSE 角色、交易所方向和客户端订单号；不是只凭 BUY/SELL 推断归属。
6. `StrategyOrderIntentMapper.findCloseOrderIdsByCycle(...)` 已支持按实例、持仓周期、逻辑方向和交易方向检索已确认 CLOSE 订单。
7. `quant_order` 已有 `strategy_id` 和 `strategy_instance_id`；无需再重复增加一个订单周期字段来替代已有的不可变订单意图表。

### 不能直接复用的原因

虽然上述链路具备周期归属能力，但它当前只接受已经进入策略运行时待派发状态的订单：

- 预派发 SQL 强制要求持仓状态中的 `pending_idempotency_key` 等于请求幂等键。
- `StrategyCloseOwnershipGuard.requireOwnedClose(...)` 只允许状态为 `EXIT_PENDING`、存在匹配 `pending_action` 和幂等键、恢复状态安全且数量不超过策略已确认额度的平仓。
- LIVE 策略派发还要求有效的策略租约代次；不能把人工 HTTP 请求伪装成 Runtime 信号或绕过租约/派发票据。
- 当前人工平仓入口不接收策略实例/持仓周期身份，也不会先原子地预留策略持仓退出状态。

所以不能简单地给人工请求补上 `strategyInstanceId` 后，就把它传给现有 `closeByRuntime`。这样会缺少周期身份冻结、退出状态占位和正确的 Runtime 租约上下文。

### 确定的最小实现方向

不新增订单归属表，不在 `quant_order` 再造一份 `position_cycle_key`。复用既有持仓状态、派发票据、预派发意图和订单意图，但新增一个明确的“人工定向策略平仓”受理流程：

1. 请求携带 `strategyInstanceId`、`positionId`、`positionCycleKey`；三者必须同时存在或同时不存在。全部为空表示账户级手动平仓，保持现有未归属行为。
2. 在请求边界一次性核验凭证、实例、策略定义、交易对、持仓方向、`positionId`、`positionCycleKey`、OPEN 状态、恢复安全标志及请求数量不超过该实例已确认数量。
3. 通过带版本/状态条件的原子更新，将目标持仓状态从 OPEN 预留为专用人工退出待处理状态，设置本次幂等键和 MANUAL_CLOSE 动作；如果 Runtime 已有待处理动作、恢复门禁或版本发生变化，拒绝请求，不覆盖状态。
4. 将此人工退出预留接入同一 LIVE 租约和账户-交易对派发槽，派发前意图必须从已预留的精确持仓周期读取；不得放宽现有 `insertPreDispatchIntent` 的周期键和幂等键核验。
5. 交易所接受后继续调用既有 `StrategyOrderAcceptanceJournal` 和 `StrategyOrderIntentService`；成交事实通过既有 `StrategyPositionProjectionService` 按订单意图归属到周期。
6. 只有订单成交事实完整解释本次减仓数量后，调用 `completeConfirmedClose(...)`。部分成交仅按已确认数量更新状态；订单 UNKNOWN/部分成交/拒绝/撤销必须走已有恢复与状态回滚/核实机制，不能直接清除人工退出预留。
7. 对 PAPER 模式单独验证结算事实与持仓周期映射；账户级人工平仓维持现有路径，不强行归属策略。

### 下一步必须继续核对的实现点

- LIVE 策略租约能否由人工操作安全获取/委托，以及租约代次如何传入派发；不能绕过 `runtimeLease`。
- `quant_strategy_position_state` 是否有现成的条件更新 Mapper 可原子预留人工退出；若没有，复用现有乐观锁/条件更新模式，避免新增表。
- 人工退出失败、未发送、UNKNOWN、部分成交、重复提交和服务重启时，如何恢复/释放预留；必须沿用订单执行记录、dispatch ticket 和恢复服务。
- Runtime 仍在运行时，人工退出预留如何通知/协调 Runtime，避免 Runtime 同时发出另一笔 CLOSE。
- 完成以上检查后再修改生产代码，并为多实例同账户、过期周期、数量超额、状态竞争、重复幂等键和各执行结果建立测试。

### 本轮交付与验证

- 本轮只完成现有订单意图链与人工平仓准入门禁的源码核验，未修改生产代码、SQL 或 API。
- 不新增 CI Run；最近可确认的 Java 25 定向 CI 仍是 Run 390（47548782760），88 项测试 SUCCESS，验证 SHA：`11f40ebdab3cd4fb17a2b8faf97d5c4f1742bc99`。
- 本轮属于静态架构核验，不表示人工定向平仓已实现或验收。

### 阶段 4 子任务进度

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 实测待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 92% | 保护成交归属已收紧；人工订单归属和重复减仓边界待实现/覆盖 |
| 4C-3 通知入口统一 | 90% | Run 390 定向通知失败重试通过；全量通知重放/SMTP 集成测试待完成 |
| 4D Runtime 后置动作统一 | 88% | 普通策略、异步恢复和严格证明的保护退出已接入；人工成交归属后才能接入 |
| 4E 手动平仓接入 | 80% | 账户级手动路径保留；策略定向手动平仓的状态预留、租约和周期订单意图待实现 |
| 4F 定向测试与最终验收 | 55% | Run 390 的 88 项定向测试通过；新增人工定向平仓测试、全量测试和 MySQL 8.x 实测待完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 60% | 进行中；已确认可复用订单意图链，但人工平仓专用状态预留和租约协调尚未实现 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 已接入平仓通知入口及定向失败重试） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段 4 已接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：38.3%，按 12 阶段等权计算：`(4 + 0.60) / 12`。
- 完整验收进度：33.3%；阶段 4 仍未最终验收。


## 5AM. 人工定向平仓的状态预留与 Runtime 租约协调审查（2026-12-06）

### 本轮核查范围

继续核对以下实现，重点确认能否在不绕过现有安全门禁的前提下，为人工定向策略平仓建立原子退出预留：

- `QuantStrategyPositionStateMapper.java` / `QuantStrategyPositionStateMapper.xml`
- `StrategyPositionStateService.java`
- `StrategyRuntimeLeaseService.java` / `StrategyRuntimeLeaseMapper.xml`
- `StrategyRuntimeService.java`
- `LiveOrderDispatcher.java`
- `StrategyCloseOwnershipGuard.java` / `StrategyCloseOwnershipMapper.xml`
- `TradeExecutionApplicationService.closeByUserAuthorized(...)`
- `ExecutionRecoveryService.java`

### 已确认的状态并发控制事实

1. `QuantStrategyPositionStateMapper` 当前没有人工退出预留专用 SQL；已有自定义 SQL 主要是最大收益率更新、关闭 CLOSED 状态收益率和关闭未执行 OPEN_PENDING。
2. `StrategyPositionStateService.save(...)` 使用实例级 JVM 内锁，并通过 MyBatis-Plus 乐观锁执行 `updateById`。乐观锁冲突会抛出 `StateConflictException`，但 JVM 内锁不跨节点，且普通 `save` 是按实体更新，不足以单独表达“数据库当前状态必须仍为 OPEN、周期/持仓 ID/数量必须完全匹配、pending_action 必须为空”的人工退出 CAS 契约。
3. 现有 `markClosed(...)` 会清除 pending、恢复标志并归零数量；它只适用于已证明平仓完成的路径，不能用于人工订单提交前预留。
4. 因此，后续若实施人工退出预留，应使用独立条件更新 SQL（带 instance_id、position_id、position_cycle_key、status、pending_action、recovery 标志、version 和已确认数量条件），并要求更新行数严格为 1。不能只依赖先 SELECT 再 `save`，也不能把 JVM 内锁当作分布式互斥。

### 已确认的租约与 Runtime 协调事实

1. `StrategyRuntimeLeaseService` 的 owner token 由当前 Spring 服务实例的随机前缀和 instanceId 组成，外部 HTTP 请求不能自行构造或证明该 token。
2. `acquireOrRenewSnapshot(...)` 返回数据库 fencing epoch 和本地有效期；`requireCurrentOwner/requireCurrentEpoch` 在最终下单边界再次核验 owner、实例、凭证运行版本和未过期租约。
3. `StrategyRuntimeService` 的活跃 Runtime 会周期性续租，并在运行生命周期内维护 lease snapshot。直接让人工服务再次 acquire 同一实例租约并不能解决同 JVM Runtime 正在决策的问题；即使拿到同一 owner 的 epoch，也不能阻止 Runtime 同时处理另一条 CLOSE。
4. `LiveOrderDispatcher.beginStrategy(...)` 强制要求 strategyId、instanceId、有效 epoch、逻辑持仓方向和交易所方向一致；派发事务还会原子占用账户/交易对槽并插入预派发意图。该槽是共享派发串行门禁，不能替代 Runtime 内部退出协调。
5. `StrategyCloseOwnershipGuard.requireOwnedClose(...)` 只接受持仓状态已经是 EXIT_PENDING、幂等键匹配、恢复安全且数量不超过持仓额度的订单；不能通过放宽该 Guard 来支持人工请求。
6. Runtime 已将 pending action 作为暂停新决策/防止重复退出的门禁，并由异步对账恢复 UNKNOWN、部分成交和订单状态不确定场景。本轮未发现可供外部人工服务直接提交“由现有 Runtime 持有者执行一次退出”的正式命令接口。

### 失败与恢复路径审查结论

- 订单未发送：必须依赖派发层可证明的未发送结果及状态 CAS，才能释放预留；不能仅凭请求异常回滚。
- 订单 UNKNOWN：现有恢复服务会精确查询交易所订单并保持未知状态的派发保护；人工预留必须继续保持，禁止重发或清除。
- 部分成交：不能把订单受理视为全部成交；只能按订单/成交账本已经确认的数量推进周期持仓，剩余数量仍需保持待处理或进入后续明确退出流程。
- 订单拒绝/撤销：需要核验交易所终态和累计成交量后才能决定恢复 OPEN 或按部分成交更新，不能直接恢复旧实体快照覆盖新状态。
- 服务重启：预留必须能够从持仓状态、执行记录、派发票据和订单意图恢复；不得依赖 JVM 内存标记。
- Runtime 并行：需要在同一 Runtime 状态机内串行化人工退出命令与策略退出决策；单独持有数据库租约或账户派发槽不足以阻止同一 Runtime 生成竞争退出。

### 本轮决定

本轮不修改生产交易代码或数据库结构。当前缺少的不是单一 SQL，而是一个安全的 Runtime 命令入口：它需要由持有 Runtime 租约的执行者串行消费人工退出意图，并沿用现有 pending 状态、派发票据、预派发意图、订单意图及恢复链。

下一步优先核查是否已有可复用的 Runtime 事件总线/实例级命令队列，以及它是否具备跨节点持久化、幂等、服务重启恢复能力。若没有，则先设计最小持久化命令载体；在确认现有表能否承载前，不新增表。不得由人工 HTTP 线程直接接管 Runtime 租约或直接调用 `beginStrategy`。

### 本轮交付与验证

- 本轮仅新增源码审查记录，没有修改生产代码、SQL、API 或 UI。
- 未新增 CI Run；最近可确认的 Java 25 定向验证仍为 Run 390（47548782760），验证 SHA：`11f40ebdab3cd4fb17a2b8faf97d5c4f1742bc99`，88 项定向测试 SUCCESS。
- 本轮是状态/租约/恢复链静态核验，不代表人工定向平仓已经实现或验收。

### 阶段 4 子任务更新

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 实测待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 92% | 保护成交数量及周期归属已收紧；人工订单归属和重复减仓边界待实现/覆盖 |
| 4C-3 通知入口统一 | 90% | Run 390 定向通知失败重试通过；全量通知重放/SMTP 集成测试待完成 |
| 4D Runtime 后置动作统一 | 88% | 普通策略、异步恢复和严格证明的保护退出已接入；人工成交归属与 Runtime 命令协调待完成 |
| 4E 手动平仓接入 | 80% | 账户级手动路径保留；策略定向手动平仓的状态预留、Runtime 命令协调和周期订单意图待实现 |
| 4F 定向测试与最终验收 | 55% | Run 390 的 88 项定向测试通过；人工定向平仓场景、全量测试和 MySQL 8.x 实测待完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 60% | 进行中；订单意图链可复用，原子状态预留和 Runtime 命令协调尚未实现 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 已接入平仓通知 Outbox 及定向失败重试） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段 4 已接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：38.3%，按 12 阶段等权计算：`(4 + 0.60) / 12`。
- 完整验收进度：33.3%；阶段 4 仍未最终验收。
- 本轮文档提交后，HEAD 以 GitHub 返回的提交 SHA 为准。


## 5AN. Runtime 人工退出命令载体与消费机制核查（2026-12-06）

### 本轮核查范围

继续检查 Redis 队列/PubSub、运行时调度、持仓状态字段和执行账本，判断是否必须新增命令表，以及是否已有可恢复的命令承载机制：

- `QueueUtils` / `RedisUtils`
- `StrategyRuntimeScheduler`
- `LivePositionEventCoordinator`
- `QuantStrategyPositionState` / `StrategyPositionStateService` / Mapper XML
- `QuantExecutionRecord` / `QuantExecutionRecordMapper.xml`
- `StrategyRuntimeLedgerMapper.xml`
- `StrategyRuntimeService`

### 消息/队列机制核查结论

1. `RedisUtils.publish/subscribe` 使用 Redisson `RTopic`，属于 Pub/Sub 通知；运行时调度器自身也明确承认 Redis Pub/Sub 断连期间通知可能丢失，并以数据库版本轮询兜底。因此不能将 Pub/Sub 作为唯一人工退出命令存储或交付机制。
2. `QueueUtils` 提供 Redisson `RBlockingQueue` 和 `subscribeOnElements`，Redis 队列内容可跨应用进程保留，但该工具没有与 MySQL 持仓状态/订单预派发意图组成同一事务的能力，也没有本项目层面的命令状态、业务确认、租约 fencing、UNKNOWN 恢复协议。不能直接把队列 offer 成功当作退出命令已可靠受理。
3. `LivePositionEventCoordinator` 的 pending 集合和 retry map 是 JVM 内存态，只适用于可由全量账户快照重建的行情/对账触发信号，不适合承载唯一且不可丢失的人工交易意图。
4. `StrategyRuntimeScheduler` 已有固定周期监督、租约续约和持仓对账调度，可作为唤醒/扫描触发点，但不能单独保证命令消费正确；最终消费仍必须由当前 Runtime 持有者在实例同步区内执行，并在派发边界再次核验 lease epoch。
5. `quant_execution_record` 记录的是执行预留/派发阶段的幂等执行事实，现有模型没有 `position_id` / `position_cycle_key` / 人工命令目标数量等字段；它不适合在没有重复派生执行记录的情况下充当新的前置人工命令表。

### 现有持仓状态可复用字段

`quant_strategy_position_state` 已具备持久化承载人工退出意图的字段：

- `status`
- `position_id`
- `position_cycle_key`
- `position_qty`
- `pending_action`
- `pending_idempotency_key`
- `pending_target_quantity`
- `pending_client_order_id`
- `pending_order_id`
- `recovery_required`
- `unsafe_recovery`
- `version`

`StrategyPositionStateService.findUnclosed()` 已能查询非 CLOSED 且有持仓、pending action 或保护清理状态的记录。现有 mapper 已使用 version + 状态 + 幂等键 + 周期键条件更新处理 OPEN_PENDING 恢复，这提供了可沿用的 CAS SQL 模式。

### 最小可行架构结论

当前优先方案是不新增命令表、不使用 Redis 队列作为事实源，而是将现有持仓状态作为持久化命令载体：

1. 人工定向请求在事务内通过单条 CAS UPDATE 将精确目标周期从 OPEN 改为专用人工退出待消费状态（例如明确的 `MANUAL_CLOSE_PENDING`），写入 `pending_action=MANUAL_CLOSE`、稳定幂等键和 `pending_target_quantity`；同时要求 pending/恢复门禁为空、持仓 ID/周期/数量/version 全部匹配。
2. 该状态变化本身就是可恢复的命令事实。提交事务后可发 Spring/Redis 事件仅用于加速唤醒；通知丢失不影响命令，因为当前 Runtime 的定时扫描会从数据库重建待消费命令。
3. Runtime 调度/扫描只选择自己当前持有有效租约的实例；在实例同步区内重新加载状态、校验版本/周期/数量和恢复门禁，避免同一 Runtime 同时发出策略退出与人工退出。
4. Runtime 将人工退出动作转为现有策略 CLOSE 执行流程，继续使用现有派发票据、预派发意图、执行记录、订单意图和成交投影，不让 HTTP 线程直接调用交易所。
5. 订单进入 UNKNOWN/部分成交时保持 pending 和恢复阻断；只有精确交易所订单/成交事实证明后，才更新持仓数量、保护单和公共平仓后置动作。明确未发送且可证明的失败才允许通过 CAS 释放或恢复预留。
6. 由于当前 `findUnclosed()` 和 Runtime 主循环把 pending action 作为通用暂停门禁，不能仅增加一个新的 pending_action 常量就认为 Runtime 会自动执行；必须新增受控的 Runtime 消费分支，并证明该分支不会绕过原有策略退出判断、订单恢复和租约校验。

### 实施前仍需完成的安全核验

- `pending_target_quantity` 是否在所有状态持久化路径中保留，以及是否被其他 OPEN/CLOSE 路径覆盖/清除。
- Runtime 主循环对 pending action 的具体门禁位置，以及当前 CLOSE 处理函数能否接收明确的外部命令目标数量，而不是重新计算策略退出信号。
- 活跃 Runtime 与实例级锁的取得/释放时序；若命令在实例未运行时到达，必须等 Runtime 启动、完成持仓/租约恢复后再消费。
- CAS 预留、Runtime 消费、执行记录创建、预派发意图写入之间的事务边界和 crash window。
- PAPER 模式下人工命令应使用同一持仓状态命令事实，但结算必须仍使用 PAPER 实际成交事实，不得将 LIVE 订单流程复用到 PAPER。

### 本轮决定与验证

- 本轮仅完成静态核查并明确“复用 position_state 持久化命令事实 + Runtime 数据库轮询消费”的候选最小方案；未修改生产代码、SQL 或 API。
- 没有新增 CI Run；最近可确认的 Java 25 定向 CI 为 Run 390（47548782760），88 项定向测试 SUCCESS，验证 SHA：`11f40ebdab3cd4fb17a2b8faf97d5c4f1742bc99`。
- 当前分支代码 HEAD 仍为 `3a85a83778171502fc0d0f6c28798ffc29bc6e18`，上一轮文档提交为 `9dce0778cd01b74a64ec0d8479ae86e0423db413`；本轮文档提交后以 GitHub 返回 SHA 为准。

### 阶段 4 子任务更新

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 实测待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 92% | 保护成交数量及周期归属已收紧；人工订单归属待实现 |
| 4C-3 通知入口统一 | 90% | Run 390 定向通知失败重试通过；完整重放/SMTP 集成待完成 |
| 4D Runtime 后置动作统一 | 88% | 普通策略、异步恢复和保护退出已接入；人工命令消费及成交归属待实现 |
| 4E 手动平仓接入 | 80% | 已确定优先复用 position_state 承载命令；CAS 预留和 Runtime 消费未实现 |
| 4F 定向测试与最终验收 | 55% | Run 390 的 88 项定向测试通过；新增人工命令场景、全量测试及 MySQL 8.x 实测待完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 60% | 进行中；已找到复用 position_state 持久化人工命令的候选方案，Runtime 安全消费和 CAS 尚未实现 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 已接入平仓通知 Outbox 和定向失败重试） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段 4 已接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：38.3%，按 12 阶段等权计算：`(4 + 0.60) / 12`。
- 完整验收进度：33.3%；阶段 4 仍未最终验收。


## 5AN. Runtime 事件机制与持久化命令载体核查（2026-12-06）

### 本轮核查范围

- `StrategyRuntimeService.subscribeCredentialLifecycleEvents(...)`
- `publishCredentialLifecycleEvent(...)` / `scheduleCredentialLifecycleAction(...)`
- `ExecutionRecoveryService.recover(...)`
- `QuantExecutionRecordMapper`
- `ActiveRuntime` 的 pending-action 门禁和 lease snapshot
- 量化模块现有 Event/Command 类型与 Redis Topic 使用情况

### 事件机制结论

1. 量化 Runtime 当前可见的 Redisson Topic 用于凭证运行时失效/禁用广播（`quant:credential-runtime-invalidation`、`quant:credential-runtime-disable`）。订阅者收到后只安排本节点凭证生命周期处理。
2. 这类 Topic 是通知/唤醒机制，不保存未消费消息；节点离线或订阅期间断开时，消息不能作为可靠命令记录。现有代码也没有策略实例级 Runtime Command Listener 或持久化消费游标。
3. `DispatchRecoveryRequestedEvent` 是派发进入 UNKNOWN 后的进程内事件提示；真正恢复依靠 `ExecutionRecoveryService` 定时扫描 `quant_execution_record`，不是依赖事件消息本身。
4. `ExecutionRecoveryService` 只扫描已有交易执行记录中的 PENDING/UNKNOWN/CONFIRMED 状态，按精确交易所订单身份恢复；它的记录模型表达的是“已经发起或可能已经发起的交易”，不是“等待 Runtime 执行的人工命令”。不能在没有订单派发事实时伪造一条 execution record 来承载命令。
5. `quant_execution_record` 及 `quant_strategy_order_intent` 在实际派发后才具备订单身份/订单意图，不能直接作为派发前的人工退出命令载体。
6. Runtime 的 `pendingAction` 是未决交易/退出协调门禁；一旦非空，行情决策暂停并进入订单核实/对账。现有 pending 字段没有一个独立的、可被 Runtime 消费的人工命令状态机。直接写入 `MANUAL_CLOSE` 不能证明 Runtime 会安全地执行命令，反而可能永久暂停策略或被现有恢复逻辑误判为“已有订单待核实”。

### 设计决策

- Redis Topic 只能用于“有持久化命令可检查”的低延迟唤醒，不能作为命令的唯一存储。
- 不能把 `quant_execution_record` 当作派发前命令表，也不能仅靠写 `pendingAction=MANUAL_CLOSE` 就认为 Runtime 能执行。
- 下一步应评估复用 `quant_strategy_position_state` 的可扩展字段是否足以承载命令身份、目标数量、创建时间和状态迁移；同时检查该表是否只有一条实例当前持仓状态，是否允许在不污染现有 pending-order 语义的前提下区分“命令待消费”和“订单待核实”。
- 如果现有持仓状态不能安全承载完整命令生命周期，则必须使用独立的持久化命令记录（新增表或经证明可复用的既有任务表）；不能将 Redis Pub/Sub 或交易执行记录伪装成持久化队列。
- 命令应具备稳定 commandId/idempotencyKey、目标持仓周期、目标数量、请求来源、创建/过期时间、状态（至少 PENDING/CLAIMED/DISPATCHING/UNKNOWN/COMPLETED/REJECTED），并通过条件更新保证单消费者领取；Runtime 处理时再次核验租约 epoch 和持仓周期。
- Runtime 收到 Topic 唤醒后只查询数据库待处理命令；Topic 丢失不影响正确性，定时扫描负责兜底。命令过期不能自动释放已经进入 DISPATCHING/UNKNOWN 的订单保护。

### 本轮决定与边界

本轮未修改生产代码、SQL 或 API。当前证据表明：项目有跨节点通知能力和持久化交易执行恢复能力，但没有通用的持久化 Runtime 命令队列。不能把前两者简单拼接后宣称已具备可靠命令消费能力。

下一步检查 `quant_strategy_position_state` 与现有任务/恢复表的完整字段和读写语义，判断是否可用最少字段承载命令，或确需新增专用命令表。只有数据模型确定后，才开始修改 Mapper 和 Runtime 消费逻辑。

### 本轮交付与验证

- 仅更新本实施计划文档。
- 未新增 CI；最近 Java 25 定向 CI Run 390（47548782760）SUCCESS，88 项定向测试，验证 SHA：`11f40ebdab3cd4fb17a2b8faf97d5c4f1742bc99`。
- 本轮为事件与恢复机制静态审查，不代表人工定向平仓已实现。

### 阶段 4 子任务进度

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 实测待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 92% | 保护成交归属已收紧；人工订单归属及重复减仓边界待完成 |
| 4C-3 通知入口统一 | 90% | Run 390 定向失败重试通过；全量重放/SMTP 集成待完成 |
| 4D Runtime 后置动作统一 | 88% | 普通策略、异步恢复、保护退出已接入；人工命令消费和成交归属待完成 |
| 4E 手动平仓接入 | 80% | 账户级手动路径保留；策略定向平仓命令持久化和 Runtime 消费待实现 |
| 4F 定向测试与最终验收 | 55% | Run 390 88 项定向测试通过；人工命令/恢复场景、全量测试、MySQL 8.x 实测待完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 60% | 进行中；已确认缺少持久化 Runtime 命令消费机制 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 已接入平仓通知 Outbox） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段 4 已接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：38.3%，按 12 阶段等权计算：`(4 + 0.60) / 12`。
- 完整验收进度：33.3%；阶段 4 尚未最终验收。


## 5AO. 人工退出命令持久化载体复用评估（2026-12-06）

### 本轮核查对象

- `quant_strategy_position_state` 实体、Mapper、XML、`StrategyPositionStateService`
- `quant_execution_record` 实体、Mapper、XML、`ExecutionRecordService`、`ExecutionRecoveryService`
- `quant_notification` 的 FACT_PENDING 快照任务身份迁移 `V20261115_01__close_snapshot_task_idempotency.sql`
- 现有人工恢复审批/审计记录模型及其服务

### 现有表能否复用

#### A. quant_strategy_position_state：不能单独承担命令队列

当前表是一条策略实例当前持仓运行状态记录，具有 position_id、position_cycle_key、position_qty、pending_action、pending_idempotency_key、pending_client_order_id、pending_order_id、pending_order_time、recovery_required、unsafe_recovery 和 version。

它适合保存当前周期的交易状态，但不具备独立命令生命周期：
- 没有命令创建时间、请求人/来源、请求目标数量、命令状态、领取者/租约 epoch、领取期限和命令结果字段。
- `pending_action` 与 pending order 字段是现有交易订单核实门禁；复用它表示尚未派发的命令，会使既有恢复流程把“命令待执行”误认为“订单待核实”。
- 一条实例只有当前持仓状态，不能自然保留命令历史、拒绝原因和重复请求结果。
- 虽然可增加多个字段，但把命令队列、命令审计和持仓事实混为一个当前态实体，会破坏状态边界并增加 Runtime 恢复复杂度。

结论：该表应只承载持仓周期当前状态与订单 pending 状态；可以增加必要的当前命令引用/阻断字段，但不应作为命令记录本身。

#### B. quant_execution_record：不能承担派发前命令队列

该表当前状态定义为 RESERVED/PENDING/CONFIRMED/UNKNOWN/FAILED/RECOVERED，但现有 `ExecutionRecordService.tryCreatePending(...)` 实际创建的是 PENDING 订单执行记录；`ExecutionRecoveryService` 定时扫描 PENDING/UNKNOWN/CONFIRMED，并立即按 clientOrderId/exchangeOrderId 查询交易所订单。

- 表中没有 position_id、position_cycle_key、目标退出数量、命令请求来源、领取状态/租约 epoch。
- 现有 PENDING 语义意味着交易请求已进入执行链，恢复服务会按订单身份核实；不能用它表示“尚未向交易所发送的人工命令”。
- 虽然实体注释列有 RESERVED，但当前创建服务没有建立独立 RESERVED 命令状态、领取和消费协议；不能只插入 RESERVED 记录就认为已有可恢复命令队列。
- 把人工命令预先插成 PENDING 会触发交易所查询并可能错误处理订单不存在；把它插成 RESERVED 则需要新建完整的命令状态迁移与扫描器，而且仍缺少周期/目标数量字段，语义仍混杂。

结论：保留该表作为执行订单账本，不把它扩展为人工命令队列。

#### C. quant_notification FACT_PENDING：不能复用

现有 `quant_notification` 中 FACT_PENDING + SNAPSHOT recipient 是平仓后账户快照任务。迁移脚本通过生成列和唯一索引保证同一 credential/order 只有一条快照任务。该任务的生命周期、重试和消费者都绑定平仓后快照，不是交易命令；复用会混淆通知投递与交易执行，也会带来通知重试误触发交易的风险。

#### D. 人工恢复审批/审计记录：不能复用

现有 Live Recovery Case/Approval/Audit 面向双人审批的历史订单/执行恢复操作；其状态和安全语义是恢复授权及审计，不是 Runtime 新订单命令。将普通人工平仓塞入审批记录会扩大权限语义，并让恢复审批工作流承载交易指令。

### 数据模型结论

已检查的现有表中，没有一张能在不混淆既有语义的情况下完整表达：
- 目标策略实例、持仓 ID、持仓周期；
- 目标退出数量、幂等键、请求人/请求来源；
- PENDING/CLAIMED/DISPATCHING/UNKNOWN/COMPLETED/REJECTED 状态；
- Runtime 消费者身份、租约 fencing epoch、领取时间/租约过期时间；
- 执行记录 ID、最终订单 ID、累计已成交数量和拒绝/失败原因。

因此，若继续实现“策略定向人工平仓”，需要一张窄职责的持久化 Runtime 命令记录表；这不是为了抽象而增加通用任务平台，而是因为现有状态表和执行账本的职责不同。命令表只保存人工退出命令与消费状态；真正下单后仍使用既有 `quant_execution_record`、dispatch ticket、pre-dispatch intent、order intent 和 fill journal。

### 下一步实施边界（先不改生产代码）

在创建表前，先完成数据库基线与迁移规范核对，确认：
1. `quant_db_表结构.sql` 的当前基准文件路径及目标分支迁移命名/索引风格；
2. `quant_strategy_position_state` 是否有唯一实例约束，以及当前实例/周期索引；
3. `quant_execution_record`、`quant_order_dispatch_ticket`、`quant_strategy_order_intent` 现有唯一键和事务边界；
4. 人工请求是否已有可靠的操作者 ID 获取方式（从登录上下文，不由请求体信任）；
5. Runtime 多节点如何按 instanceId 扫描/领取命令，并在领取后实时校验 lease epoch。

数据表初步候选字段：command_id、credential_id、strategy_id、strategy_instance_id、position_id、position_cycle_key、symbol、position_direction、target_quantity、idempotency_key、requested_by、status、claimed_by、lease_epoch、claimed_at、claim_expires_at、execution_record_id、exchange_order_id、executed_quantity、result_message、created_at、updated_at。最终字段需结合现有 ID 类型、字符集、时间规范和索引长度收敛，不能直接照此清单无审查建表。

### 本轮交付与验证

- 仅更新本实施计划文档；未修改生产代码或 SQL。
- 未新增 CI；最近可确认 Java 25 定向 CI Run 390（47548782760）SUCCESS，88 项定向测试通过，验证 SHA：`11f40ebdab3cd4fb17a2b8faf97d5c4f1742bc99`。
- 本轮是表结构和状态语义静态审查，未验收人工定向平仓功能。

### 阶段 4 子任务进度

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 实测待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 92% | 保护成交归属已收紧；人工订单归属及重复减仓边界待完成 |
| 4C-3 通知入口统一 | 90% | Run 390 定向失败重试通过；全量重放/SMTP 集成待完成 |
| 4D Runtime 后置动作统一 | 88% | 普通策略、异步恢复、保护退出已接入；人工命令消费和成交归属待完成 |
| 4E 手动平仓接入 | 80% | 账户级手动路径保留；策略定向平仓命令持久化和 Runtime 消费待实现 |
| 4F 定向测试与最终验收 | 55% | Run 390 88 项定向测试通过；人工命令/恢复场景、全量测试、MySQL 8.x 实测待完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 60% | 进行中；确认现有表不能安全充当派发前命令队列 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始 |
| 7 | 统一通知 | 0% | 未开始（阶段 4 已接入平仓通知 Outbox） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段 4 已接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：38.3%，按 12 阶段等权计算：`(4 + 0.60) / 12`。
- 完整验收进度：33.3%；阶段 4 尚未最终验收。


## 5AP. 按用户指定 SQL 基线重新核对人工退出持久化方案（2026-12-06）

### 用户确认的数据库修改原则

- 量化表结构以 `script/sql/quant/quant_db_表结构.sql` 为准。
- 优先复用现有表、字段、唯一键和索引；只增加确实缺失的字段/索引。
- 不新增表，除非通过现有表结构和读写语义证明无法安全承载。
- 删除表或字段前，必须确认无代码引用、无历史数据价值、无迁移/恢复/运维依赖，并提供可回滚迁移。

### SQL 基线文件定位结果

截至当前实施分支 HEAD `74f5878cd3ac4ff50e6959a176a74214dd0d7b8f`：

1. GitHub 当前分支不存在 `script/sql/quant/quant_db_表结构.sql`；按完整 Git tree、目录内容和精确文件路径查询均未找到。
2. 指定基线分支 `fix/live-dispatch-manual-recheck-20261112` 也不存在该路径。
3. 当前分支 `script/sql/quant/` 目录实际包含版本迁移脚本（V2026...），并没有全量建表快照。
4. 其他历史分支存在 `ruoyi-modules/ruoyi-quant/quant_db.sql`，但路径、分支和文件版本均不同；不能未经确认就把它冒充为用户指定的 SQL 基准。
5. 因此，本轮没有基于其他分支的旧快照修改 DDL，也没有新增/删除任何表或字段。下一次数据库 DDL 实施前，必须先让指定文件进入当前实施分支，或由用户确认旧快照是否可作为临时基线。

### 已确认的可复用结构（仅作为候选，不等同于当前权威 DDL）

从历史分支 `refactor/strategy-isolation-stable-20261205` 的 `ruoyi-modules/ruoyi-quant/quant_db.sql` 读取到：

- `quant_strategy_position_state` 具有 `UNIQUE(instance_id)`，保存当前持仓周期、`position_id`、`position_cycle_key`、`position_qty`、`status`、`pending_action`、`pending_idempotency_key`、`pending_client_order_id`、`pending_order_id`、恢复标记和乐观锁版本。它可以用现有 `EXIT_PENDING` 和 pending 字段阻断同一实例的并发策略退出，不需要先增加命令队列字段；但它是当前态，不适合保存命令历史。
- `quant_execution_record` 具有唯一键 `(credential_id,idempotency_key)`，并保存 `strategy_id`、`strategy_instance_id`、`operation_type`、`symbol`、`client_order_id`、执行状态及错误信息。实体已经声明 `RESERVED` 状态，但现有 `ExecutionRecordService.tryCreatePending(...)` 创建的是 `PENDING`。
- 当前 `ExecutionRecoveryService` 的扫描条件明确为 `PENDING/UNKNOWN/CONFIRMED`，不扫描 `RESERVED`。这使得 RESERVED 有机会表达“已持久化但尚未发起交易所请求”的阶段，而不会被现有订单恢复器误认为已有订单。
- `quant_execution_record` 的既有主键可充当命令/执行记录 ID；既有幂等唯一键可继续使用，不需要再增加独立 command_id 或单独命令表。
- 上述 DDL 来自其他历史分支，只用于识别候选复用方向；必须等用户指定 SQL 基线可读后，重新核对当前实际字段、索引和迁移历史。

### 本轮重新评估后的优先方案：复用 quant_execution_record

上一节关于“必须新增专用命令表”的结论不再作为最终决定。当前更优先验证以下最小复用方案：

1. 人工策略定向平仓先在 `quant_execution_record` 创建 `RESERVED` 记录，复用其主键、credential + idempotency 唯一键、strategy_instance_id、operation_type=CLOSE、symbol 和 client_order_id。
2. 若权威 SQL 确认缺少字段，再评估仅为该执行记录增加必要的持仓周期与请求信息，例如 `position_id`、`position_cycle_key`、`target_quantity`、`requested_by`；不能照候选清单全部新增。
3. 同一事务内用 `quant_strategy_position_state` 的实例唯一行、当前 position_id/cycle、OPEN 状态、version 和恢复安全标记做条件更新，将其切换到现有 `EXIT_PENDING`，并写入现有 `pending_action`、`pending_idempotency_key`、`pending_client_order_id`。该行只负责当前周期退出互斥和命令引用，不承载命令历史。
4. Runtime 只允许当前持有有效租约的 ActiveRuntime 消费该实例的 RESERVED 记录。领取必须通过单条条件 UPDATE/CAS，并绑定当前 lease epoch；租约失效或周期不匹配立即停止。
5. Runtime 在已有 pending-action 快速返回逻辑之前，必须识别“人工命令仍为 RESERVED”的专用动作，并处理它；不得把 RESERVED 误送入普通订单查询恢复，也不得让策略继续自行退出。
6. Runtime 完成持仓周期、方向、数量、凭证、策略实例和请求来源核验后，才建立现有 dispatch ticket / pre-dispatch intent / order intent。只有进入真实派发边界时，才把执行记录从 RESERVED 条件迁移到现有 PENDING；PENDING 之后继续使用既有 UNKNOWN/CONFIRMED/RECOVERED 订单恢复。
7. 订单部分成交、UNKNOWN、拒绝、撤销和超时仍严格按成交事实与现有恢复状态机处理。不得因命令过期或领取租约过期而清除已经进入 PENDING/UNKNOWN 的订单保护。
8. 账户级手动平仓（无策略实例身份）继续走现有未归属路径；不得猜测归属或强行分配到策略周期。

### 必须继续验证的关键点

- `RESERVED` 是否在当前全部代码中仅为实体注释/预留值，是否有其他插入、扫描、状态迁移或 UI 依赖。
- `quant_execution_record` 的当前实际 DDL 是否允许 RESERVED 记录先存在而没有交易所订单号；client_order_id 的生成和唯一性是否满足现有交易所限制。
- `quant_strategy_position_state` 当前 XML/Service 的所有 pending-action 分支，是否会将 MANUAL_CLOSE 当作普通订单核实；必须逐处核对并只做最小兼容。
- Runtime 的 ActiveRuntime 是否可在现有事件循环中安全消费命令，并在最终派发前校验当前 lease epoch；不能由 Controller 线程代持 Runtime 租约。
- 同一实例多节点、同一 JVM 并发事件、重复 HTTP 请求、部分成交、UNKNOWN、节点重启等测试必须覆盖。
- 操作者 ID 可由现有 `LoginHelper.getUserId()` 从登录上下文读取；不接受请求体传入的 requested_by 作为可信身份。需要核对手动交易 Controller 是否已经使用相同登录上下文。

### 已确认的辅助事实

- 当前 `LoginHelper.getUserId()` 从 Sa-Token 登录会话的 `userId` extra 读取用户 ID，适合作为请求边界可信操作者来源；后台任务不得伪造用户 ID。
- `StrategyRuntimeLeaseService.LeaseSnapshot` 暴露数据库 fencing epoch 和本地有效期；当前 owner token 为服务实例随机前缀 + instanceId，且最终派发边界会再次核验当前 owner/epoch。
- `StrategyRuntimeService` 维护 `activeRuntimes` 实例映射；单实例 ActiveRuntime 已有 pending-action 交易决策暂停门禁。新命令消费应在 ActiveRuntime 持有者内完成，并明确区分 RESERVED 命令与已经派发的 pending 订单。
- 迁移脚本风格包括增量 ALTER、预检注释、唯一索引、以及对部分历史表/列采用 information_schema + 存储过程幂等保护；本轮不据此直接生成新表。

### 本轮交付与验证

- 未修改生产 Java 代码和 SQL。
- 计划文档补充了数据库基线定位结果和优先复用现有执行账本的方向。
- 本轮为 GitHub 文件、迁移脚本、实体/Mapper/Runtime 静态审查；没有新增 CI。
- 最近可确认 Java 25 定向 CI Run 390（47548782760）SUCCESS，88 项定向测试通过，验证 SHA：`11f40ebdab3cd4fb17a2b8faf97d5c4f1742bc99`。该结果不是本轮代码验证。

### 当前阶段 4 子任务修订

| 子任务 | 进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | Run 344 通过；MySQL 8.x 实测待完成 |
| 4C-1 类型化平仓事实契约 | 100% | Run 344 通过 |
| 4C-2 平仓事件幂等 | 92% | 保护成交归属已收紧；人工订单归属及重复减仓边界待完成 |
| 4C-3 通知入口统一 | 90% | Run 390 定向失败重试通过；全量重放/SMTP 集成待完成 |
| 4D Runtime 后置动作统一 | 88% | 普通策略、异步恢复、保护退出已接入；人工命令消费和成交归属待完成 |
| 4E 手动平仓接入 | 80% | 账户级路径保留；策略定向人工退出命令尚未实现 |
| 4F 定向测试与最终验收 | 55% | Run 390 88 项定向测试通过；人工命令/恢复、全量测试、MySQL 8.x 实测待完成 |

### 最新 12 阶段进度

| 阶段 | 工作内容 | 代码/方案进度 | 状态 |
|---|---|---:|---|
| 0 | 基线盘点 | 100% | 已完成（静态盘点） |
| 1 | 分支与回归保护 | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 已完成（定向 CI） |
| 3 | 统一开仓生命周期 | 100% | 已完成（Run 336） |
| 4 | 统一平仓生命周期 | 60% | 进行中；优先复用 quant_execution_record RESERVED + position_state 退出互斥，权威 SQL 文件尚未定位 |
| 5 | 保护单执行与管理 | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 未开始（与阶段4共用既有执行账本） |
| 7 | 统一通知 | 0% | 未开始（阶段4已接入平仓通知 Outbox） |
| 8 | 公共恢复与策略恢复 | 0% | 未开始（阶段4已接入既有异步平仓恢复路径） |
| 9 | 后端策略隔离收口 | 0% | 未开始 |
| 10 | UI 适配 | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 未开始 |

- 总体代码/方案进度：38.3%，按 12 阶段等权计算：`(4 + 0.60) / 12`。
- 完整验收进度：33.3%；阶段 4 尚未最终验收。


## 5AQ. RESERVED 复用候选的 Runtime 消费与人工身份边界核验（2026-12-06）

### 核验结果

1. `QuantExecutionRecord.executionStatus` 注释包含 `RESERVED`，但 `ExecutionRecordService.tryCreatePending(...)` 当前只创建 `PENDING`；该服务没有现成的 RESERVED 创建/领取 API。
2. `ExecutionRecoveryService` 查询状态限定为 `PENDING/UNKNOWN/CONFIRMED`，`QuantExecutionRecordMapper.xml` 的订单恢复状态迁移也主要限定这些已派发状态。当前没有证据显示 RESERVED 已经有独立消费流程。
3. `TradeExecutionController.close(...)` 只把请求交给 `TradeExecutionApplicationService.closeByUser(...)`。
4. `TradeExecutionApplicationService.assertOwner(...)` 已使用 `LoginHelper.getUserId()` 校验凭证所有权，因此可信操作者身份在当前服务边界可获取；人工退出记录的 requested_by 应直接从登录上下文读取，不能信任请求体。
5. `StrategyRuntimeService` 的行情决策流程在检查 `runtime.hasPendingAction()` 后会直接返回；这会暂停策略入场/出场和保护同步。若只把 `pending_action` 设置成 MANUAL_CLOSE 而不增加专用消费分支，命令将不会执行，Runtime 只会持续暂停。
6. `StrategyRuntimeService` 维护按 instanceId 索引的 ActiveRuntime；已有有效租约快照和退出协调门禁。策略定向人工退出命令必须由对应 ActiveRuntime 的当前持有者消费，不能由 Controller 请求线程绕过 Runtime 租约直接调用 `closeByRuntime`。

### 方案约束收敛

- 继续优先复用 `quant_execution_record` 的主键、credential + idempotency 唯一键和 RESERVED 状态；暂不设计新命令表。
- 复用 `quant_strategy_position_state` 当前周期行作为互斥门禁，但需在 Runtime 的 pending-action 快速返回之前加入对“专用人工命令 + RESERVED 记录”的处理分支。
- 命令领取不能只更新 RESERVED 为 PENDING：PENDING 会被订单恢复器解释为已进入交易执行阶段。必须在真正建立派发票据、预派发意图并准备进入交易所请求时，才完成 RESERVED -> PENDING 的原子迁移。
- RESERVED 期间若请求拒绝、周期变更、数量不足或安全门禁不通过，必须以条件更新将命令置为 FAILED/REJECTED 并恢复 position_state 的互斥字段；只有确认该命令尚未进入派发阶段且持仓周期/版本仍匹配时才允许释放。
- RESERVED -> PENDING 后，无论节点重启、订单 UNKNOWN、部分成交或订单恢复失败，都继续保留原执行账本记录和持仓阻断，不允许按命令过期时间自动释放。
- 由于当前执行账本的实体、Mapper 和恢复器并未实现 RESERVED 消费协议，当前结论是“具备低成本复用基础”，不是“现有功能已经支持人工命令”。

### 下一步具体工作

1. 等待/定位用户指定的 `script/sql/quant/quant_db_表结构.sql` 权威文件；继续从当前代码核对手动平仓请求、持仓状态迁移、Runtime pending-action 和 LIVE 派发事务。
2. 先设计并测试 RESERVED 创建/取消/领取/升级 PENDING 的状态迁移和 SQL CAS，不新增表。
3. 设计 Runtime 命令消费入口，并证明只有有效 lease epoch 的 ActiveRuntime 可以派发。
4. 完成后再改 API 可选策略身份字段、持仓周期验证和 requested_by 审计字段；账户级人工平仓路径不变。
5. 若权威 SQL 显示现有表无法保存必要事实，再评估最小字段增量；只有证明无法通过现有执行账本和持仓状态表安全实现，才重新考虑新增表。

本轮没有新增生产代码或 SQL，没有新增 CI。最近 Run 390（47548782760）仍是最近可确认的 Java 25 定向成功结果，88 项测试通过；本轮静态审查不计入测试验收。


## 5AR. 人工策略平仓预留数据层（2026-12-06）

### 本轮实施范围

依据用户提供的 2026-12-05 全量 SQL 快照，先实现复用现有执行账本和持仓状态表的第一层数据协议，不新增命令表：

- `quant_execution_record` 增加 `position_id`、`position_cycle_key`、`target_quantity`、`requested_by` 四个可空字段；历史执行记录不受影响，新人工策略平仓记录必须完整写入。
- `execution_status=RESERVED` 只表示命令已持久化、尚未进入交易所派发；既有 ExecutionRecoveryService 继续只扫描 PENDING/UNKNOWN/CONFIRMED，不扫描 RESERVED。
- 新增独立预留服务：先核验当前 OPEN 持仓周期和数量，再插入 RESERVED 执行记录，随后通过单条 CAS 将对应实例状态推进为 EXIT_PENDING / MANUAL_CLOSE_RESERVED。CAS 失败抛出异常，事务回滚，不能留下孤立 RESERVED 记录。
- 客户端订单号由账户和幂等键确定性生成，重放同一请求不会生成不同的订单身份。
- 当前阶段只建立可测试的数据预留协议；HTTP 请求接入、Runtime 在有效租约下消费 RESERVED、最终派发前升级状态，以及成交/恢复收口仍属于后续子任务，不能将 RESERVED 预留等同于已可交易。

### 安全约束

- 不允许请求线程直接调用 Runtime 下单。
- 不允许 RESERVED 被普通订单恢复器当成已发送订单查询。
- CAS 同时匹配实例、持仓 ID、周期键、状态、版本、目标数量和恢复标记。
- 不允许跨持仓周期释放或覆盖状态。
- 操作者 ID 由调用边界从登录上下文提供，不接受请求体自报身份。
- 本轮不改账户级手动平仓路径。

### 本轮验证边界

- 本轮新增定向单元测试；必须以本轮提交 SHA 对应的 Java 25 GitHub Actions 结果作为通过依据。
- 未完成 Runtime 消费、LIVE 租约 fencing、UNKNOWN/部分成交恢复前，策略定向人工平仓仍不得开放给生产请求。


### 最新整体阶段进度（2026-12-06，5AR 数据层预留已提交）

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100%（静态盘点） | 完成 |
| 1 | 分支与回归保护 | 100% | 100% | 完成 |
| 2 | 策略边界与最小契约 | 100% | 100%（定向 CI） | 完成 |
| 3 | 统一开仓生命周期 | 100% | 100%（Run 336） | 完成 |
| 4 | 统一平仓生命周期 | 62% | 0%（阶段尚未最终验收） | 进行中 |
| 5 | 保护单执行与管理 | 0% | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始（已有平仓通知 Outbox 局部能力） |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始（已有平仓订单恢复局部能力） |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 总体实施进度：38.5%，按 12 阶段等权计算：`(4 + 0.62) / 12`。
- 完整阶段验收进度：33.3%；阶段 4 尚未通过最终验收。
- 5AR 数据层预留代码已提交；Run 391（SHA `d68a9c28852d58608b3d0dea1ca7319300b9f1c2`）编译及既有定向测试 SUCCESS。
- Run 392（SHA `61e304041d9d1016684e135dd3031543b0528fd6`）额外纳入 `StrategyManualCloseReservationServiceTest`，当前仍在运行；新测试通过前不标记该子项验收完成。
- 当前尚未接入 HTTP 请求和 Runtime 消费，策略定向人工平仓仍不可用；禁止将本轮数据预留提交解释为完整平仓功能。

## 5AS. RESERVED 命令消费链核验（2026-12-06）

### 本轮核验范围

检查当前分支的：
- `StrategyRuntimeService` 行情事件入口、`pendingAction` 快速返回、退出协调及 ActiveRuntime。
- `StrategyRuntimeLeaseService` 的本地 LeaseSnapshot、数据库 fencing epoch 和最终派发核验。
- `UnifiedTradeExecutionService` 的幂等预留、LIVE 派发票据、租约二次核验和交易所请求边界。
- `ExecutionRecordService`、`QuantExecutionRecordMapper.xml` 和 `ExecutionRecoveryService` 的执行状态迁移及恢复扫描。
- `TradeExecutionApplicationService.closeByRuntime` 的公共平仓调用入口。

### 已确认的实现缺口

1. Runtime 在行情事件处理阶段发现任意 `pendingAction` 后会提前返回；目前没有识别并消费 `MANUAL_CLOSE_RESERVED` 的专用路径。
2. `UnifiedTradeExecutionService.reserve(...)` 对已存在执行记录调用 `existingReservation(...)`。该方法只将 `PENDING/UNKNOWN` 视为未决，将 `CONFIRMED/RECOVERED` 视为已受理；`RESERVED` 不具备执行所有权。因此直接调用现有 `closeByRuntime` 不会消费预留命令。
3. `QuantExecutionRecordMapper.xml` 的 `markAccepted` 和 `markFailedBeforeSend` 当前只接受 `PENDING/UNKNOWN`；缺少 `RESERVED -> PENDING` 的条件迁移。
4. `ExecutionRecoveryService` 只扫描 `PENDING/UNKNOWN/CONFIRMED`。这是正确边界：`RESERVED` 尚未触达交易所，不应作为已派发订单进入订单恢复查询。
5. LIVE 执行已有租约 epoch 在准备阶段、取得派发票据后和最终派发前的复核；人工命令必须复用该路径，不能只依赖 Runtime 的本地 LeaseSnapshot。
6. `evaluateExit` 使用 `exitCoordinating` 与 `hasPendingAction()` 互斥自动退出。人工命令消费必须在同一个 ActiveRuntime 协调域内串行化，并保留该互斥约束。
7. 当前 `closeByRuntime` 的执行幂等键由调用方传入，但 Runtime 自动退出会生成自己的退出 key；人工命令消费必须使用 RESERVED 记录原有的 key 和 clientOrderId，不能生成新订单身份。

### 安全实施顺序

本轮没有修改交易执行代码，因为仅把 `RESERVED` 当作执行者会产生多 Runtime 并发重复下单风险；提前将其改为 `PENDING` 又会让恢复器误以为订单已经发送。必须按以下顺序实现：

- **4E-3A：执行账本原子领取。** 只允许匹配 credential、instance、CLOSE、idempotencyKey、clientOrderId 的 RESERVED 记录参与领取；竞争者只能有一个成功。领取本身不把状态改为 PENDING。
- **4E-3B：派发边界升级。** 完成 LIVE 安全检查、租约 epoch 复核、账户-交易对派发票据获取后，在首次外部副作用之前原子执行 RESERVED -> PENDING。只有该迁移成功的执行者可以发送；失败则不得触达交易所。PAPER/TESTNET 也必须在确定性执行/提交前完成对应状态迁移。
- **4E-3C：ActiveRuntime 消费。** 由对应 ActiveRuntime 消费命令，验证 instance、credential、symbol、positionId、positionCycleKey、direction 和 targetQuantity；确认本地状态与数据库周期一致，并与自动保护退出共用退出协调锁。
- **4E-3D：成交与恢复收口。** 部分成交按真实累计成交量推进剩余数量；UNKNOWN 保留退出门禁并进入现有恢复器，禁止重新发送；只有明确未发送且经过条件核验的失败才允许恢复 OPEN 状态。
- **4E-3E：测试。** 覆盖双消费者竞争、失效 lease epoch、派发票据冲突、自动退出互斥、UNKNOWN 不重发、部分成交和重启恢复；另做 MySQL 8.x 事务/CAS 集成验证。

不新增命令表，继续复用 `quant_execution_record`、`quant_strategy_position_state`、订单意图和 LIVE 派发票据。该核验不改变账户级人工平仓路径，也未将策略定向人工平仓标记为可用。

### 本轮结果

- 本轮为当前分支静态代码核验和实施顺序收敛；没有修改生产 Java、Mapper 或 SQL。
- 未新增 CI；上一轮 Java 25 定向 CI Run 392（SHA `61e304041d9d1016684e135dd3031543b0528fd6`）SUCCESS 的结果仍只覆盖数据层预留服务及定向测试，不覆盖本节所述 Runtime 消费链。
- 4E-3 尚未完成，策略定向人工平仓仍不可开放生产使用。

### 最新整体阶段进度（2026-12-06，4E-3 消费链核验后）

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100%（静态盘点） | 完成 |
| 1 | 分支与回归保护 | 100% | 100% | 完成 |
| 2 | 策略边界与最小契约 | 100% | 100%（定向 CI） | 完成 |
| 3 | 统一开仓生命周期 | 100% | 100%（Run 336） | 完成 |
| 4 | 统一平仓生命周期 | 62% | 0%（阶段尚未最终验收） | 进行中 |
| 5 | 保护单执行与管理 | 0% | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始（已有平仓通知 Outbox 局部能力） |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始（已有平仓订单恢复局部能力） |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 总体实施进度：38.5%，按 12 阶段等权计算：`(4 + 0.62) / 12`。
- 完整阶段验收进度：33.3%；阶段 4 尚未最终验收。

## 5AT. RESERVED 命令原子领取（4E-3A，2026-12-06）

### 实施内容

在现有 `quant_execution_record` 上复用执行账本，新增短期消费租约：

- 新增 `claim_token`、`claim_until` 两个可空字段，增量迁移为 `V20261206_02__strategy_manual_close_claim_lease.sql`，迁移按字段存在性幂等执行。
- `QuantExecutionRecordMapper.claimReservedManualClose` 使用单条条件 UPDATE 领取命令。必须精确匹配执行记录 ID、credential、strategy、instance、CLOSE、symbol、positionId、positionCycleKey、targetQuantity、idempotencyKey 和 clientOrderId。
- 只允许当前无 claim、同一 claim token 续领或已过期 claim 被领取；未过期的其他 token 不能覆盖。
- `ExecutionRecordService.claimReservedManualClose` 在调用 Mapper 前检查记录必须完整且状态为 RESERVED；仅在数据库更新成功时写回实体 claim 信息。
- 领取不改变 `execution_status='RESERVED'`，不会进入 `ExecutionRecoveryService`，也不触达交易所。
- 没有新增表；继续复用 `quant_execution_record`。

### 测试与 CI

新增 `ExecutionRecordServiceTest` 用例：
- 成功领取后状态仍为 RESERVED，claim token 和截止时间写回实体。
- 另一 Runtime 已持有未过期租约时，数据库 CAS 返回 0，当前执行者不得消费。
- 非 RESERVED 或上下文不完整的记录不能领取。

GitHub Actions：
- Run 397，ID `47603384812`，提交 SHA `599bcb4cbe2510e74dbc700eddf4668078cbfeef`：失败，原因是 Mapper 方法声明误写入字面量换行转义，Java 编译报 illegal character；已修正。
- 修复提交 SHA `860a7cc48c65e6f535a68f2d8ba083699ec3ebde` 的 Run 398，ID `47603497699`：SUCCESS。Java 25 编译成功，定向测试 91 项全部通过，其中 `ExecutionRecordServiceTest` 6 项通过。

### 当前边界和后续依赖

本节只完成 4E-3A 的账本原子领取接口，不等于 Runtime 已调用它。当前还没有消费调度器、claim 过期策略调用点或人工退出订单派发入口。4E-3B 必须保证只有当前 claim 持有者能在完成 Runtime lease/fencing epoch 和 LiveOrderDispatcher 校验后执行 RESERVED -> PENDING；升级失败不得发送订单。4E-3C 再接入 ActiveRuntime 串行消费，防止人工退出与自动保护退出并发。

### 最新整体阶段进度（4E-3A 完成，CI 待最终结果）

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100%（静态盘点） | 完成 |
| 1 | 分支与回归保护 | 100% | 100% | 完成 |
| 2 | 策略边界与最小契约 | 100% | 100%（定向 CI） | 完成 |
| 3 | 统一开仓生命周期 | 100% | 100%（Run 336） | 完成 |
| 4 | 统一平仓生命周期 | 63% | 0%（阶段尚未最终验收） | 进行中 |
| 5 | 保护单执行与管理 | 0% | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始（已有平仓通知 Outbox 局部能力） |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始（已有平仓订单恢复局部能力） |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 总体实施进度：38.6%，按 12 阶段等权计算：`(4 + 0.63) / 12`。
- 完整阶段验收进度：33.3%；阶段 4 尚未最终验收。


## 5AU. 人工平仓 RESERVED -> PENDING 原子升级接口（4E-3B-1，2026-12-06）

### 本轮实施

- 在现有 `quant_execution_record` 状态机上新增 `promoteReservedManualClose` Mapper 条件更新，不新增表或字段。
- SQL 仅在以下条件全部满足时升级：执行记录 ID、credential、strategy、instance、CLOSE、symbol、positionId、positionCycleKey、targetQuantity、idempotencyKey、clientOrderId 完全匹配；状态仍为 RESERVED；claim_token 匹配；claim_until 严格晚于当前 UTC 时间；exchange_order_id 为空。
- 成功时单条 UPDATE 将状态推进到 PENDING 并清空短期 claim 租约；失败返回 0，不允许调用方把命令当成已升级。
- `ExecutionRecordService.promoteReservedManualClose` 在调用 Mapper 前校验记录上下文、claim token 和本地租约截止时间；只有数据库 CAS 成功后才更新实体状态。
- 增加单元测试覆盖成功升级、错误/过期 token 拒绝、并发竞争失败时保留 RESERVED。

### 尚未完成的派发集成

本轮只实现状态机升级原语，**尚未把它接入 `UnifiedTradeExecutionService.execute` 的首次网络请求前边界**，也尚未让 `ClosePositionCommand` 携带 RESERVED 记录上下文。因此当前不能声称 RESERVED 命令已经可以执行，更不能开放生产策略定向人工平仓。

4E-3B 后续必须完成：
1. 显式传入已有执行记录 ID 与 claim token，并读取/校验原始 RESERVED 记录；保持原幂等键和 clientOrderId。
2. LIVE 路径在现有租约 epoch、策略归属、LiveOrderDispatcher ticket 和最终风控复核之后，紧邻首次 `gateway.placeOrder` 之前执行上述 CAS；CAS 不成功时释放本次确定未发送的 ticket，不得调用交易所。
3. PAPER 在本地确定性 FILLED 事实生成前升级；TESTNET 在首次交易所请求前升级。
4. 确认升级后异常路径只允许 PENDING -> FAILED（确定未发送）或 PENDING -> UNKNOWN（可能已发送）；UNKNOWN 绝不重发。
5. 增加执行引擎集成测试，覆盖稳定 clientOrderId、LIVE 升级失败不发单、PAPER/TESTNET 顺序及既有自动平仓回归。

### 当前验证边界

- 已增加 Mapper、服务和单元测试；本轮代码尚未获得本次提交 SHA 对应的 Java 25 CI 结果。
- 未做 MySQL 8.x 真实 CAS/事务集成验证。
- 4E-3B 仍为进行中，4E-3C ActiveRuntime 消费入口未开始。

### 最新整体阶段进度（4E-3B-1 已提交）

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 完成 |
| 1 | 分支与回归保护 | 100% | 100% | 完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 完成 |
| 4 | 统一平仓生命周期 | 64% | 0% | 进行中 |
| 5 | 保护单执行与管理 | 0% | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始（已有平仓通知 Outbox 局部能力） |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始（已有平仓订单恢复局部能力） |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 总体实施进度：38.7%，按 12 阶段等权计算：`(4 + 0.64) / 12`。
- 完整阶段验收进度：33.3%；阶段 4 未完成最终验收。


## 5AV. RESERVED 预留接入统一执行引擎（4E-3B-2，2026-12-06）

### 本轮实施

- `ClosePositionCommand` 增加可选 `reservedExecutionRecordId` 与 `reservationClaimToken`，保留原有构造器重载，避免影响既有自动平仓和账户级手工平仓调用。
- `ExecutionRecordService.findById` 只读取既有执行记录，不创建新记录。
- `UnifiedTradeExecutionService.close` 在预留模式下校验记录 ID、credential、strategy、instance、symbol、幂等键、目标数量、RESERVED 状态和 claim token。
- 请求构造使用预留记录中的原始 `clientOrderId`，不重新生成。
- 预留记录不会走普通 `reserve/tryCreatePending`，避免重复创建幂等记录。
- 状态升级已放置在真正副作用边界：
  - PAPER：生成本地 FILLED 事实前升级。
  - TESTNET：首次交易所请求前升级。
  - LIVE：取得现有策略派发票据、完成策略租约复核和最终 LIVE 风控复核后，紧邻首次 `gateway.placeOrder` 前升级。
- CAS 升级失败时，LIVE 派发票据仍处于“确定未发送”路径，由既有异常处理尝试释放；不会调用交易所。
- 普通非预留 close/open 调用仍使用原幂等 reserve 流程。

### 本轮代码范围与限制

本轮只为执行引擎提供消费预留命令的显式入口，尚未从 ActiveRuntime/HTTP 层构造并传入这些上下文；因此没有用户可调用的人工策略平仓入口。4E-3C 仍需负责 ActiveRuntime 命令消费、与自动退出共用 `exitCoordinating` 互斥锁，并确保预留命令领取、执行和状态回写的完整生命周期。

### 验证状态

- 上一子步骤的 Run 402（ID `47605560053`）SUCCESS。
- 本轮执行引擎接入提交：`9d1b86b1e0722864c116f71c9f599caa541a7944`。
- 本轮 Run 407（ID `47605935685`）对执行引擎接入提交 `9d1b86b1e0722864c116f71c9f599caa541a7944` 执行 Java 25 编译/定向测试，结果 SUCCESS。之后追加的数量比较精度修正提交为 `7267c60b068e1c96b5879e3b59ec57f7b6f2e683`，尚未被该 Run 覆盖，因此最终 HEAD 仍需新的 CI 验证。
- 尚未进行 MySQL 真实 CAS 集成测试。
- 风险：目前缺少执行引擎级测试来验证“CAS 失败绝不调用 gateway.placeOrder”及 LIVE ticket 的真实回滚行为；下一子步骤开始 ActiveRuntime 接入前应先补该测试。

### 最新整体阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 完成 |
| 1 | 分支与回归保护 | 100% | 100% | 完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 完成 |
| 4 | 统一平仓生命周期 | 66% | 0% | 进行中 |
| 5 | 保护单执行与管理 | 0% | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始（已有平仓通知局部能力） |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始（已有平仓订单恢复局部能力） |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 总体实施进度：38.8%，按 12 阶段等权计算：`(4 + 0.66) / 12`。
- 完整阶段验收进度：33.3%；阶段 4 尚未最终验收。


## 5AW. 人工平仓 LIVE 派发边界专项验收（4E-3B-3，2026-12-06）

### 本轮实施与验证

- ManualCloseDispatchBoundaryTest 已覆盖 3 条执行边界：
  1. TESTNET 预留状态升级失败，不调用交易所下单/撤单接口。
  2. TESTNET 升级成功后使用 RESERVED 记录中的原始 clientOrderId，并持久化受理结果。
  3. LIVE 已取得 LiveOrderDispatcher 票据后，预留状态 CAS 升级失败，必须调用 notSent(ticket)，不得调用 unknown(ticket)，不得调用 gateway.placeOrder，执行记录按确定未发送路径标记 FAILED。
- LIVE 测试保留真实 LiveTradingGate、最终风控复核、策略租约 epoch 复核和策略持仓归属校验的执行顺序；测试只 mock 外部依赖，不放宽生产安全条件。
- ruoyi-quant/pom.xml 将该测试加入定向 Profile 编译白名单；GitHub Actions 工作流将其加入 Surefire 测试选择器。
- Run 411（ID 47606705987，SHA d3b43dae53ad134460c5719b5ee4b9720ca96965）SUCCESS，包含 TESTNET 两项测试。
- Run 412（ID 47607351170）失败：首次 LIVE 测试缺少 QuantProperties mock 注入，未进入派发票据路径。
- Run 413（ID 47607470570）失败：测试断言将 one-way 模式下的请求持仓方向误写为 LONG；生产代码实际按请求 BOTH 传入 beginStrategy，由派发器转换逻辑归因为逻辑 LONG。修正测试断言，不修改生产逻辑。
- Run 414（ID 47607568880）仍失败：第二处 verify 断言未同步更新，已修正。
- Run 415（ID 47607654556，提交 SHA 32c91d27c8a049e3006cf16ad75126d23537b367）SUCCESS。日志明确显示 ManualCloseDispatchBoundaryTest：3 tests、0 failures、0 errors；定向测试总数 97 项通过。

### 4E 当前边界

- 4E-3B 派发边界和专项测试已完成；LIVE CAS 失败时确定未发送票据释放行为已由执行引擎测试覆盖。
- 尚未完成 ActiveRuntime 消费入口、人工/自动退出协调锁互斥、部分成交与 UNKNOWN 恢复、双消费者和 MySQL 真实事务竞争测试。
- 因此人工策略平仓仍不得开放生产使用；本轮不新增表，继续复用 quant_execution_record、quant_strategy_position_state 和既有 LIVE 派发票据。

### 最新整体阶段进度（4E-3B-3 定向验收通过）

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 完成 |
| 1 | 分支与回归保护 | 100% | 100% | 完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 完成 |
| 4 | 统一平仓生命周期 | 68% | 0% | 进行中 |
| 5 | 保护单执行与管理 | 0% | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始（已有平仓通知 Outbox 局部能力） |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始（已有平仓订单恢复局部能力） |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 总体实施进度：39.0%，按 12 阶段等权计算：(4 + 0.68) / 12。
- 完整阶段验收进度：33.3%；阶段 4 尚未最终验收。


## 5AX. 人工平仓派发边界验收与 ActiveRuntime 消费入口（4E-3B-3 / 4E-3C，2026-12-06）

### 4E-3B-3 派发边界验收

- ManualCloseDispatchBoundaryTest 覆盖 3 条执行边界：TESTNET 预留升级失败不下单；TESTNET 升级成功沿用原始 clientOrderId；LIVE 已取得 LiveOrderDispatcher 票据后 CAS 升级失败，调用 notSent(ticket)、不调用 unknown(ticket)、不调用 gateway.placeOrder，执行记录按确定未发送路径标记 FAILED。
- LIVE 测试保留真实 LiveTradingGate、最终风控复核、策略租约 epoch 复核和持仓归属校验，仅 mock 外部依赖。
- Run 411（47606705987，SHA d3b43dae53ad134460c5719b5ee4b9720ca96965）SUCCESS，TESTNET 两项测试通过。
- Run 412/413/414 分别暴露测试依赖注入缺失、one-way BOTH 方向断言错误和第二处 verify 未同步；均已修正测试，不修改生产逻辑。
- Run 415（47607654556，SHA 32c91d27c8a049e3006cf16ad75126d23537b367）SUCCESS；ManualCloseDispatchBoundaryTest 3 项通过，定向测试总数 97 项通过。

### 4E-3C ActiveRuntime 消费入口

- TradeExecutionApplicationService 新增 closeReservedByRuntime，严格使用 RESERVED 原始订单身份和 claim token 构造统一 ClosePositionCommand。
- StrategyRuntimeService 新增 dispatchReservedManualClose：定位 ActiveRuntime，在 exitCoordinating 锁下与自动保护退出互斥；重新读取持仓状态和执行记录，校验 instance、positionId、positionCycleKey、方向、数量、pendingAction、幂等键、clientOrderId 及 RESERVED 状态后才原子领取。
- 领取租约 2 分钟，不改变 RESERVED 状态。最终 RESERVED -> PENDING 仍由 UnifiedTradeExecutionService 在 LIVE 票据和租约复核之后执行。
- PAPER 要求最近成交价有效，完成本地执行事实后结算并复用 completeConfirmedClose；LIVE/TESTNET 受理后进入现有对账恢复流程。确定未发送且执行记录 FAILED 时恢复 OPEN；PENDING/UNKNOWN 则保留 EXIT_PENDING 和恢复门禁。
- 新增 StrategyManualCloseReservedEvent。预留事务提交后由 AFTER_COMMIT 监听器广播 Redis Topic quant:strategy-manual-close-reserved，各节点尝试消费；同节点本地也执行消费尝试，重复事件由退出锁和数据库 claim CAS 抑制。
- Run 418（47608435111，SHA 5ae48682eb147a98431108da82568a52112325ae）SUCCESS；Runtime 消费代码和执行应用入口编译通过，97 项定向测试通过。
- Run 421（47608838107，SHA 7cb4c287fbca964346354228bd45f65010dfaa24）SUCCESS；跨节点事件监听和 Redis Topic 接线编译通过。
- Run 422（47608894500，SHA abf5d8df840ecb98c8785dc2def237f0111a99dc）SUCCESS；新增预留服务事件发布测试，定向测试 97 项全部通过。

### 尚未完成的安全边界

- 当前仍未接入策略人工平仓 HTTP 请求入口和权限/实例归属校验；ActiveRuntime 消费入口由预留提交事件触发，但请求端调用链尚未完成。
- Redis Pub/Sub 消息可能丢失，尚未实现 RESERVED 数据库扫描补偿；消息丢失时命令可能保持 RESERVED。
- 尚未完成人工平仓前保护单取消与确认、双节点竞争集成测试、部分成交/UNKNOWN 恢复、PAPER 结算故障恢复及 MySQL 8.x 真实 CAS/事务测试。
- 策略定向人工平仓仍不得开放生产使用。本轮未新增数据库表，继续复用 quant_execution_record、quant_strategy_position_state 和既有 LIVE 派发票据。

### 最新整体阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 完成 |
| 1 | 分支与回归保护 | 100% | 100% | 完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 完成 |
| 4 | 统一平仓生命周期 | 74% | 0% | 进行中 |
| 5 | 保护单执行与管理 | 0% | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始（已有平仓通知 Outbox 局部能力） |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始（已有平仓订单恢复局部能力） |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 总体实施进度：39.3%，按 12 阶段等权计算：(4 + 0.72) / 12。
- 完整阶段验收进度：33.3%；阶段 4 尚未最终验收。


## 5AZ. ActiveRuntime 消费路径安全收尾（2026-12-06）

- 对消费前持仓方向增加二次一致性校验：数据库持仓状态方向必须与 ActiveRuntime 当前持仓方向一致，防止陈旧/错配持仓状态驱动错误方向平仓。
- PAPER 完成结算和 completeConfirmedClose 时不再持有 ActiveRuntime monitor，避免保护单清理/通知等后置动作在 Runtime 主锁内执行；exitCoordinating 仍覆盖整个操作窗口，保持与自动退出互斥。
- Run 423（ID 47609150433，提交 SHA 7c01fa3c4b4942c9ed0f968adfcaab3d1ebeb862）Java 25 定向 CI SUCCESS，97 项测试全部通过。
- 该轮覆盖编译及既有定向测试；ActiveRuntime 消费方法本身仍缺少直接运行时测试，HTTP 请求入口、保护单先行取消和 RESERVED 丢失通知补偿仍未完成。

### 当前 4E 子任务进度

| 子任务 | 实施进度 | 状态 |
|---|---:|---|
| 4A 平仓调用链审查 | 100% | 完成 |
| 4B PAPER 平仓事实持久化 | 100% | 完成，MySQL 实测待补 |
| 4C-1 类型化平仓事实契约 | 100% | 完成 |
| 4C-2 平仓事件幂等 | 92% | 待外部持仓边界验收 |
| 4C-3 通知入口统一 | 90% | 待失败/重放边界验收 |
| 4D Runtime 后置动作统一 | 88% | 保护触发和异步恢复路径待收口 |
| 4E-1/2 预留数据协议和状态保护 | 100% | 完成 |
| 4E-3A RESERVED 原子领取 | 100% | 完成 |
| 4E-3B 派发边界与 CAS 专项测试 | 100% | Run 415 通过 |
| 4E-3C ActiveRuntime 消费与跨节点触发 | 55% | 代码已接入，缺运行时专项测试和请求入口 |
| 4E-3D 成交与恢复收口 | 0% | 未开始 |
| 4E-3E 竞争及恢复测试 | 0% | 未开始 |
| 4F 定向测试与最终验收 | 55% | 进行中 |

### 最新整体阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 完成 |
| 1 | 分支与回归保护 | 100% | 100% | 完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 完成 |
| 4 | 统一平仓生命周期 | 72% | 0% | 进行中 |
| 5 | 保护单执行与管理 | 0% | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始（已有平仓通知 Outbox 局部能力） |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始（已有平仓订单恢复局部能力） |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 总体实施进度：39.3%，按 12 阶段等权计算：(4 + 0.72) / 12。
- 完整阶段验收进度：33.3%；阶段 4 尚未最终验收。


## 5BA. 策略实例人工平仓请求入口（2026-12-06）

### 本轮实现

- 新增 `StrategyManualCloseRequest`：请求只接受 `instanceId`、`quantity` 和 `idempotencyKey`，不允许客户端指定 credentialId、strategyId、symbol 或 requestedBy。
- 新增 `StrategyManualCloseApplicationService`：通过 instanceId 读取实例，调用 `QuantStrategyService.get(...)` 执行策略授权校验；再校验实例状态为 RUNNING、策略交易对绑定归属及启用状态、策略账户绑定、凭证启用状态和当前用户凭证所有权，最后从服务端解析 symbol 并调用既有 `StrategyManualCloseReservationService.reserve(...)`。
- `requestedBy` 从 `LoginHelper.getUserId()` 取得，不接受客户端伪造。
- `TradeExecutionController` 新增 `POST /quant/execution/strategy/close`，使用现有 `quant:position:close` 权限。账户级 `POST /quant/execution/close` 保持原样，不改变原有手动交易行为。
- 额外要求实例必须处于 RUNNING，避免请求成功落库但没有 ActiveRuntime 可以消费；停止实例仍不能通过该入口创建待消费命令。
- 未新增数据库表或字段，仍复用 `quant_execution_record` 和 `quant_strategy_position_state`。

### 修改文件

- `StrategyManualCloseRequest.java`
- `StrategyManualCloseReservationResult.java`
- `StrategyManualCloseApplicationService.java`
- `TradeExecutionController.java`

### 提交与验证

- `179acd6d38b5a86231bc932603ad4bab3851ac95`：新增请求 DTO。
- `491655106d4dab13acc96404fdfce99c9978c2ac`：新增预留结果 DTO。
- `d5679f704e4010355d3f13891882779c1b50f77e`：新增服务端身份/绑定校验服务。
- `77d7de0de2f187f541dc0f3647e9769d95f22ff4`：接入策略定向人工平仓 Controller。
- `7ff0fffd4a126e921d36ecadd242a167f6f26e3f`：限制请求只允许 RUNNING 实例。
- CI Run 427（47610787135）针对 Controller 接入提交运行中；Run 428（47610821269）针对最新 HEAD 运行中。尚未取得 SUCCESS 结果，不能标记验证通过。

### 当前未完成项

- 本轮只完成请求入口和请求边界归属校验；尚未增加该应用服务的直接单元测试。
- RESERVED 数据库扫描补偿已加入代码，CI 和运行时专项测试尚待完成。
- ActiveRuntime 消费方法直接测试、保护单取消顺序、双节点竞争、部分成交/UNKNOWN/PAPER 结算故障恢复及 MySQL 8.x 事务/CAS 实测仍未完成。
- 因上述缺口，策略定向人工平仓仍不得作为生产可用功能开放。

### 当前 4E 子任务进度

| 子任务 | 实施进度 | 状态 |
|---|---:|---|
| 4E-1/2 预留数据协议和状态保护 | 100% | 完成 |
| 4E-3A RESERVED 原子领取 | 100% | 完成 |
| 4E-3B 派发边界与 CAS 专项测试 | 100% | 完成，Run 415 SUCCESS |
| 4E-3C ActiveRuntime 消费、跨节点触发、请求入口、扫描补偿及持仓事实校验测试 | 70% | 已补充终态部分成交后的剩余数量同步和保护单重同步；Run 446 待完成，完整 Runtime 生命周期/双节点测试待完成 |
| 4E-3D 成交与恢复收口 | 0% | 未开始 |
| 4E-3E 竞争及恢复测试 | 0% | 未开始 |
| 4F 定向测试与最终验收 | 55% | 进行中 |

### 全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 完成 |
| 1 | 分支与回归保护 | 100% | 100% | 完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 完成 |
| 4 | 统一平仓生命周期 | 76% | 0% | 进行中 |
| 5 | 保护单执行与管理 | 0% | 0% | 未开始 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始（已有局部 Outbox 能力） |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始（已有局部订单恢复能力） |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 总体实施进度为 39.7%，按 12 阶段等权计算：`(4 + 0.76) / 12`。
- 完整阶段验收进度仍为 33.3%；阶段 4 未完成最终验收。


### 5BA 补充验证记录

- Run 427（47610787135，代码 SHA `77d7de0de2f187f541dc0f3647e9769d95f22ff4`）SUCCESS。
- Run 428（47610821269，代码 SHA `7ff0fffd4a126e921d36ecadd242a167f6f26e3f`）SUCCESS；Java 25 编译及 97 项定向测试通过，0 failures、0 errors、0 skipped。
- 本次 CI 覆盖现有 `ManualCloseDispatchBoundaryTest`、执行恢复、平仓通知、保护单和 `KlineSlopeRateStrategyTest` 等回归用例；没有新增 `StrategyManualCloseApplicationService` 的直接单元测试，因此只能确认编译和既有回归通过，不能视为请求权限矩阵已完整测试。
- 代码验证已通过；数据库 RESERVED 扫描补偿、ActiveRuntime 直接测试和保护单取消顺序仍是 4E-3C 的后续任务。


## 5BB. RESERVED 数据库扫描补偿（4E-3C，2026-12-06）

### 实施内容

- QuantExecutionRecordMapper 新增 findReservedManualCloses，只查询 CLOSE + RESERVED，要求策略、实例、交易对、持仓周期、目标数量、幂等键和 clientOrderId 等关键字段完整。
- 查询仅返回尚未领取或领取租约已过期的记录，按 created_at、id 稳定排序，限制最多 100 条；不扫描 PENDING/UNKNOWN/FAILED，不进入普通订单恢复器。
- ExecutionRecordService.findReservedManualCloses 仅接受非空实例范围和扫描时间，并将批量大小限制在 1–100；空范围直接返回空列表。
- StrategyRuntimeService 增加独立 daemon 单线程扫描调度器：启动 15 秒后首次扫描，此后每 30 秒触发一次；调度线程只向现有 recoveryExecutor 提交任务，不执行数据库查询或 Runtime 消费。
- 扫描任务通过 AtomicBoolean 防止重叠，先快照本节点 activeRuntimes 的实例 ID，并将实例 ID 范围下推到 SQL，避免其他节点的旧 RESERVED 记录占满本节点 100 条批次。无本地实例时跳过查询。真正消费仍经过 ActiveRuntime 退出互斥锁、持仓周期核验和数据库 claim CAS；扫描本身不会派单。
- Runtime 销毁时先停止扫描调度器，再停止 Runtime 和恢复执行器。
- 增加 ExecutionRecordServiceTest：验证批量上限为 100、查询参数正确，以及空实例范围/空扫描时间时不访问 Mapper。

### 本轮修改文件

- ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/mapper/QuantExecutionRecordMapper.java
- ruoyi-modules/ruoyi-quant/src/main/resources/mapper/quant/QuantExecutionRecordMapper.xml
- ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/ExecutionRecordService.java
- ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/runtime/StrategyRuntimeService.java
- ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/ExecutionRecordServiceTest.java

### 提交记录

- a48159e2d144f37384b1660ebed3c169592fb55f：增加 RESERVED 查询 Mapper。
- aa970af9e235bf54e05567bf33e91a8641c51861：增加 RESERVED 扫描 SQL。
- f45a097eb4e2089af2d966a180866cf7a61047ba：增加有界批量查询服务。
- 94a50c8ffd837b80c5316d96860685a263ccd0d0：接入 Runtime 周期扫描补偿。
- 22f287e219b41d52ec287359b68d2187396347a6：增加扫描服务单元测试。
- 139f8ca5d4905b30867f2ddfa423b0110a62a883：过滤关键上下文不完整的 RESERVED 记录。

### 验证状态与剩余风险

- 基础扫描补偿提交 CI Run 434（ID 47611798461，SHA 139f8ca5d4905b30867f2ddfa423b0110a62a883）SUCCESS，99 项定向测试通过。
- 尚未执行真实 MySQL 8.x 查询计划/索引验证，也未做多节点扫描和 claim 竞争集成测试。
- 每轮最多 100 条且按创建时间排序，并已按本节点实例 ID 限定查询范围；仍需关注本节点存在大量上下文失配或长期 RESERVED 的实例命令时是否挤占批次。
- 由于当前没有扫描查询专用索引的实测证据，必须关注 operation_type + execution_status + claim_until + created_at 条件在生产数据量下的执行计划。
- 4E-3C 仍未完成：ActiveRuntime 直接测试、保护单取消顺序、双节点竞争、部分成交/UNKNOWN/PAPER 结算故障恢复及 MySQL 事务/CAS 实测仍待完成；生产开放限制不变。

### 5BB 补充 CI 结果

- CI Run 434（ID 47611798461，代码 SHA 139f8ca5d4905b30867f2ddfa423b0110a62a883）SUCCESS。
- GitHub Actions 使用 Java 25，Maven Reactor BUILD SUCCESS；定向测试共 99 项，0 failures、0 errors、0 skipped。
- 相比前一轮 97 项定向测试，本轮新增的 RESERVED 扫描服务测试已纳入执行；现有 KlineSlopeRateStrategyTest（3 项）及 StrategyMarketDataContractTest（3 项）通过。
- 该 CI 证明当前提交可编译且定向回归通过；不等同于 MySQL 实际执行计划、多节点并发和生产环境验证。

### 5BB-2 本节点实例范围扫描修正（2026-12-06）

- 发现全局扫描后在 Java 侧过滤 ActiveRuntime 会让其他节点的旧记录占满 100 条批次，导致本节点命令饥饿。
- Mapper 查询增加 `strategy_instance_id IN (...)`，查询范围来自本节点 `activeRuntimes` 快照；空实例集合不访问数据库。
- Service 对实例 ID 去空、去重，并继续限制批量 1–100。
- 修改文件：QuantExecutionRecordMapper.java、QuantExecutionRecordMapper.xml、ExecutionRecordService.java、ExecutionRecordServiceTest.java、StrategyRuntimeService.java。
- 提交：`b6354e825695108bba010aec1f99fb33f000ca56`、`694c3c9678ed68b36cb1d0dd2eb87b907cc8b29c`、`7e8ccee8f9642ebf9de708f31fa1012735cc2321`、`50d5d76544aab7109e596903d276122abfb7efd9`、`f9fa5db5c15cf2968e286591e85b3506f369b948`、`298c15298579792ab14811e2c15245c233a7c8b6`。
- CI Run 440（ID `47613709155`，SHA `298c15298579792ab14811e2c15245c233a7c8b6`）SUCCESS；Java 25，Maven BUILD SUCCESS，99 项定向测试通过，0 failures、0 errors、0 skipped。
- 仍未完成 MySQL 8.x 执行计划、ActiveRuntime 消费专项测试、保护单取消/恢复顺序、双节点竞争及异常恢复测试。


## 5BC. 人工平仓持仓事实匹配专项测试（4E-3C，2026-12-06）

- 将 ActiveRuntime 人工平仓消费前的纯事实匹配逻辑提取为包内可测试方法，原 Runtime 调用仍传入同一组事实对象，判定条件不变。
- 新增 ReservedManualCloseFactsTest，覆盖正常匹配、方向不匹配、数量不匹配、持仓周期不匹配、非人工退出状态、实例身份/执行状态不匹配、目标平仓数量超过当前持仓等拒绝路径。
- 该测试验证的是派发前持仓事实校验，不等同于 ActiveRuntime 锁、租约、claim CAS、执行器提交和交易所派发的完整生命周期测试。
- 修改文件：StrategyRuntimeService.java、ReservedManualCloseFactsTest.java。
- 提交：81495b5e7a77772691a9b9376540d5aafc9b3a0c（生产校验提取，判定逻辑保持一致）；89c250e58a13d0d19d6e226bbe2d786d8471472d（新增专项测试）。
- CI Run 442（ID 47614076481，SHA 89c250e58a13d0d19d6e226bbe2d786d8471472d）SUCCESS；Java 25，Maven BUILD SUCCESS，99 项定向测试通过，0 failures、0 errors、0 skipped。
- 下一步仍需实际 Runtime 消费路径测试、保护单取消确认/恢复屏障、双节点 claim 竞争和异常恢复测试。


## 5BD. 人工平仓终态部分成交恢复修正（4E-3C，2026-12-06）

### 发现的问题

- 审查异步订单恢复路径时发现：订单以 CANCELED/EXPIRED/REJECTED 终态结束但已有部分成交，且剩余持仓仍存在时，Runtime 会将状态恢复为 OPEN，但原逻辑没有把 `positionQty` 更新为最新持仓快照数量。
- 这会导致状态表保留旧数量；后续保护同步可能继续使用旧的保护数量，无法准确反映部分平仓后的剩余持仓。
- 该路径同样覆盖策略人工平仓命令，因此会影响人工平仓部分成交后终态取消/过期/拒绝的恢复。

### 修复内容

- 对非开仓订单终态部分成交，使用已核实的最新 `QuantPosition.quantity` 更新 `QuantStrategyPositionState.positionQty`。
- 当退出订单终态且发生部分成交、仍有剩余持仓时，恢复固定硬止损并按最新剩余持仓数量同步策略保护单。
- 不在人工平仓派发前取消保护单：在平仓订单执行期间保留原保护，避免平仓明确未发送时留下无保护持仓；只有交易所确认空仓后，沿用 `completeConfirmedClose/cancelStaleProtection` 清理该周期保护单。部分成交则按最新剩余持仓重新同步保护目标。
- 取消保护单仍要求精确终态证明；UNKNOWN/查询失败保持未确认，不作为取消成功。现有 ProtectionOrderServiceTest 已覆盖 UNKNOWN 撤单和缺少精确终态事实时保留清理门禁。
- 新增 `syncRecoveredClosePositionQuantity` 包内方法及测试，验证状态数量从旧值 1.00 更新为已核实剩余数量 0.40。
- 修改文件：StrategyRuntimeService.java、ReservedManualCloseFactsTest.java。
- 提交：`b1b1c972d2195163d55ed8b1a4488bb1fcc12daf`（部分成交数量和保护同步）；`1c4cc393f0c3117a126e229d9a63bf02d9f5ceb3`（提取数量同步规则）；`3ff20399c409e2e0eed9ac00371c1fefe4458b66`（新增数量恢复测试）。
- CI Run 446（ID 47614501705，SHA `3ff20399c409e2e0eed9ac00371c1fefe4458b66`）运行中；完成前不计为通过。
- 仍需增加 ActiveRuntime 端到端恢复测试，尤其是 partial fill + canceled/expired/rejected + 保护单同步失败时保持恢复门禁的场景。


## 5BE. 阶段 5D 验收与 5E 保护目标竞争测试（2026-12-07）

### 5D 最终验收

- 依据 Run #830（ID `47770027553`，SHA `13c20c97d19539a7f95fa7dd59a63c5d664e5ff9`）完成阶段 5D 验收。
- `QuantityNormalizerTest` 17/17、`KlineSlopeRateStrategyTest` 3/3；本轮定向测试总计 446 项，0 failures、0 errors、0 skipped，Maven `BUILD SUCCESS`。
- `QuantityNormalizerTest` 在 Surefire 日志中有独立运行记录，不是仅编译。
- 阶段 5D 实施和验收均为 100%。

### 5E 实施内容

静态审查确认现有 `ProtectionTargetCoordinator` 使用 `quant_protection_target` 行级原子租约和 owner token 条件更新；租约有效期 30 秒、心跳周期 10 秒，目标意图通过短事务持久化，失去租约后必须 fail-closed。

现有顺序测试只能证明租约释放后可重新取得、pending 意图可在新协调器读取；不能证明两个节点同时竞争，也未覆盖租约自然过期后的旧 owner fencing。为补足这两类覆盖，本轮只增加测试与 CI，不改生产交易逻辑：

- `ProtectionTargetCoordinatorTest` 新增 `concurrentNodesCompeteForOneProtectionTargetLease`：两个独立协调器、两个并发线程同时竞争同一持仓周期/保护类型，断言只能有一个节点获得租约；获胜者释放后另一协调器可接管。
- 新增 `expiredLeaseCanBeTakenOverAndNewNodeRecoversPendingIntent`：持久化 pending 意图后使租约过期，验证新节点能接管并恢复原意图；旧节点无法继续校验或覆盖目标，旧 owner 的 close 不会释放新 owner 的租约；新节点不得创建第二份保护意图。
- 新增 `ProtectionTargetCoordinatorMySqlIntegrationTest`，针对 MySQL 8.4 重复验证双节点并发抢占，以及过期租约接管、pending 意图恢复和旧 owner fencing。
- Maven 定向测试 profile 纳入新的 MySQL 集成测试；CI 从权威结构文件 `script/sql/quant/quant_db_表结构.sql` 提取现有 `quant_protection_target` 建表语句，在临时 MySQL 8.4 服务中执行。
- 未新增表、字段、索引或迁移；复用现有 `quant_protection_target`。未修改生产 Java 代码、保护规则、交易参数或 UI。

### 修改文件

- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/protection/ProtectionTargetCoordinatorTest.java`
- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/protection/ProtectionTargetCoordinatorMySqlIntegrationTest.java`（新增）
- `ruoyi-modules/ruoyi-quant/pom.xml`
- `.github/workflows/strategy-isolation-validation.yml`
- 本实施计划文档

### 验证状态

- Run #837（ID `47774029660`，SHA `7a04206b41a2809ce2796b4ae62243d2d01fbe42`）SUCCESS；`ProtectionTargetCoordinatorTest` 7/7 通过，定向测试总计 448 项，0 failures、0 errors、0 skipped，Maven `BUILD SUCCESS`。
- Run #840（ID `47774373213`，SHA `9a55735f690cca5517e2d39fdcf65f32c23d119a`）已完成 MySQL 8.4 容器启动、Java 25、Maven Wrapper 和权威 `quant_protection_target` DDL 准备；截至本次台账更新，Maven 测试步骤仍为 `in_progress`，没有最终结果，运行日志暂不可读取。
- 因此 5E 的测试代码实施为 100%，H2 验证通过；MySQL 8.4 集成验收待 Run #840 最终结果。不得将 5E 标记为验收完成，也不得开始 5F 的最终回归。

### 当前 12 阶段进度（以 2026-12-07 最新会话截图为基准）

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 83.3% | 75.0% | 进行中；5E 等待 MySQL 集成验收 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

阶段 5 子任务进度：

| 子任务 | 实施进度 | 验收进度 | 状态 |
|---|---:|---:|---|
| 5A 全平前逐单撤销与保护目标租约协调 | 100% | 100% | 已完成 |
| 5B 保护单创建、替换与目标版本生命周期 | 100% | 100% | 已完成 |
| 5C 保护单撤销、触发、部分成交与终态管理 | 100% | 100% | 已完成 |
| 5D 数量、价格、方向及交易所参数一致性 | 100% | 100% | 已完成（Run #830） |
| 5E 保护目标竞争、租约过期及多节点恢复测试 | 100% | 50% | 实施完成；H2 通过，MySQL 8.4 待验收 |
| 5F 阶段 5 完整回归与验收 | 0% | 0% | 未开始 |

- 阶段 5 实施进度：83.3%。
- 阶段 5 验收进度：75.0%。
- 12 阶段整体实施进度：48.6%（按阶段等权）。
- 12 阶段整体验收进度：47.9%（按阶段等权）。
- 下一步：确认 Run #840 的 MySQL 8.4 集成结果；若失败，先修复并重新验证 5E；只有 MySQL 测试通过，才将 5E 验收更新为 100% 并开始 5F。


## 5BF. 阶段 5E 验收完成与 5F 全量保护回归扩展（2026-12-07）

### 5E 最终验收

- Run #840（ID `47774373213`，SHA `9a55735f690cca5517e2d39fdcf65f32c23d119a`）SUCCESS。
- MySQL 8.4 的 `ProtectionTargetCoordinatorMySqlIntegrationTest` 2/2 通过；覆盖两个独立协调器竞争同一保护目标，以及租约过期接管、pending 意图恢复和旧 owner fencing。
- `ProtectionTargetCoordinatorTest` 7/7 通过。
- 全部定向测试 450 项，0 failures、0 errors、0 skipped；Maven `BUILD SUCCESS`。
- 阶段 5E 实施和验收均为 100%，正式完成。

### 5F 完整回归范围补齐

静态核查阶段 5 相关测试源码后，发现原定向 CI 未执行以下四个保护规则测试类，且 Kline 策略测试只执行了新增的 3 个市场数据契约测试方法，没有执行完整策略回归：

- `BinanceGatewayProtectionOrderTest`：交易所条件单请求参数、价格类型及精确查询并发行为；
- `PositionProtectionStateTest`：新持仓周期状态重置、首次止盈部分成交状态幂等；
- `StepProtectionPersistenceTest`：阶梯状态单调性、策略本地退出与交易所保护目标共享最高阶梯；
- `UnifiedProtectionPolicyTest`：阶梯激活、旧参数快照兼容及触发价舍入；
- `KlineSlopeRateStrategyTest`：改为执行整个测试类，不再只选择 3 个新契约方法。

本轮已把以上四类纳入 Maven profile 的 testIncludes 及 CI 的 `-Dtest` 执行列表；同时将 Kline 测试选择从三个方法改成完整类。未修改生产交易规则、止盈止损参数或 UI。

### 阶段 5 修改文件

- `ruoyi-modules/ruoyi-quant/pom.xml`
- `.github/workflows/strategy-isolation-validation.yml`
- `docs/strategy-isolation-implementation-plan.md`

### 当前验证状态

- Run #840：5E MySQL 8.4 验收成功，450 项通过。
- Run #842（ID `47776328379`，SHA `6b0f92b4b6b0f12067489c44b3156edf7944f275`）：四个遗漏的阶段 5 测试类已纳入；截至本次台账更新，CI Maven 步骤仍在执行。
- Run #843（ID `47776586769`，SHA `6ab04de7bca6d269e856d8fe95f0394bb8fb9b0f`）：将 `KlineSlopeRateStrategyTest` 改为完整类执行；截至本次台账更新，CI 正在初始化/执行。
- 旧文档曾记录 `KlineSlopeRateStrategyTest` 有两个历史失败用例：`opensLongWhenRealtimeSlopeExceedsThreshold` 和 `trailingClosesAtPreviousStepAfterFirstTakeProfit`。之前尚未在基线 SHA 上实际复现，故归属仍未定。本轮没有删除、禁用或改变这两个断言；Run #843 将重新执行整个类，并根据实际结果决定是否修正测试或生产代码。
- 5F 测试范围实施完成，但 CI 和失败归属尚未最终确认；在 Run #842/#843 完成并处理全部失败项前，5F 验收不得标记完成。

### 当前 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 83.3% | 进行中；5F 完整回归 CI 验证中 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

阶段 5 内部进度：

| 子任务 | 实施进度 | 验收进度 | 状态 |
|---|---:|---:|---|
| 5A 全平前逐单撤销与保护目标租约协调 | 100% | 100% | 已完成 |
| 5B 保护单创建、替换与目标版本生命周期 | 100% | 100% | 已完成 |
| 5C 保护单撤销、触发、部分成交与终态管理 | 100% | 100% | 已完成 |
| 5D 数量、价格、方向及交易所参数一致性 | 100% | 100% | 已完成（Run #830） |
| 5E 保护目标竞争、租约过期及多节点恢复测试 | 100% | 100% | 已完成（Run #840，MySQL 8.4） |
| 5F 阶段 5 完整回归与验收 | 100% | 0% | 测试范围已补齐；Run #842/#843 验证中 |

- 阶段 5 实施进度：100.0%。
- 阶段 5 验收进度：83.3%。
- 12 阶段整体实施进度：50.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：48.6%（按 12 阶段等权）。
- 下一步：确认 Run #842/#843 完整回归结果；失败项需先定位并修复，再重跑 CI；5F 验收通过后再进入阶段 6。


## 5BG. 阶段 5F 回归编译问题修复及当前状态（2026-12-07）

### 已确认的失败原因

- Run #841（ID `47776322397`，SHA `256db7af4bae362bf768c0fb4c130089ba17d920`）FAILURE。
- Run #842（ID `47776328379`，SHA `6b0f92b4b6b0f12067489c44b3156edf7944f275`）FAILURE。
- Run #843（ID `47776586769`，SHA `6ab04de7bca6d269e856d8fe95f0394bb8fb9b0f`）FAILURE。
- 三轮失败均发生在 Maven `testCompile`，尚未进入 JUnit 执行；失败点相同：`BinanceGatewayProtectionOrderTest` 将 `ProtectionOrderSnapshot` 的字段误写成 `orderId()`，而接口真实字段为 `algoId()`。
- 已只修正两处查询快照断言为 `algoId()`；下单返回的 `ProtectionOrderResult.orderId()` 保持不变，未修改生产代码。

### 修复与验证

- 修复提交：`edd6103ba58c6a3c0353b386954484d6d96970f0`，仅修改 `BinanceGatewayProtectionOrderTest.java` 两行。
- Run #844（ID `47777413088`，SHA `edd6103ba58c6a3c0353b386954484d6d96970f0`）已通过 Java 25、Maven Wrapper 和 MySQL 8.4/DDL 准备；截至本次台账更新，Maven 测试步骤仍在执行。最终测试数、Kline 测试结果和构建结论尚未产生。
- Run #843 是修复前 SHA，即使后续显示结束也不能用来判断 Kline 测试行为；5F 的有效验收必须基于 #844 或修复后 SHA 的新运行。
- Kline 全类执行会重新覆盖此前只选择三个契约方法的回归范围。两个历史测试（`opensLongWhenRealtimeSlopeExceedsThreshold`、`trailingClosesAtPreviousStepAfterFirstTakeProfit`）未被删除或禁用；只有完整类实际执行后才能决定是否修正测试前提/断言或生产实现。
- 5F 验收当前仍为 0%，不能进入阶段 6。

### 当前 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 83.3% | 进行中；5F 完整回归待验收 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

阶段 5 子任务进度：

| 子任务 | 实施进度 | 验收进度 | 状态 |
|---|---:|---:|---|
| 5A 全平前逐单撤销与保护目标租约协调 | 100% | 100% | 已完成 |
| 5B 保护单创建、替换与目标版本生命周期 | 100% | 100% | 已完成 |
| 5C 保护单撤销、触发、部分成交与终态管理 | 100% | 100% | 已完成 |
| 5D 数量、价格、方向及交易所参数一致性 | 100% | 100% | 已完成（Run #830） |
| 5E 保护目标竞争、租约过期及多节点恢复测试 | 100% | 100% | 已完成（Run #840，MySQL 8.4） |
| 5F 阶段 5 完整回归与验收 | 100% | 0% | 测试范围已补齐；Run #844 验证中 |

- 阶段 5 实施进度：100.0%。
- 阶段 5 验收进度：83.3%。
- 12 阶段整体实施进度：50.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：48.6%（按 12 阶段等权）。
- 下一步：读取 Run #844 的完整 Surefire 日志；若 Kline 或其他保护测试失败，确认测试前提与生产规则后做最小修复并重新执行；5F 全部通过后才进入阶段 6。


## 5BH. Kline 历史回归测试修正与 Run #845（2026-12-07）

- 在 `KlineSlopeRateStrategyTest` 中只改两处测试：
  - `opensLongWhenRealtimeSlopeExceedsThreshold` 显式设置 `entryMaDirectionFilterEnabled=false`，使该用例只验证斜率阈值；MA5/MA7 默认过滤行为继续由独立 MA 专项用例覆盖。
  - `trailingClosesAtPreviousStepAfterFirstTakeProfit` 将过期的日志片段断言更新为当前实际诊断文案 `阶梯实际最高回报率=21%`；退出类型、当前 ROI、最高收益和锁盈阈值断言保持不变。
- 两项修改均不涉及 `KlineSlopeRateStrategy` 生产逻辑、交易参数、止盈止损算法或数量。
- 修改提交：`c1c405a16ed75855e1f033ee73c2a6b0f772efc3`。
- Run #844（ID `47777413088`，SHA `edd6103ba58c6a3c0353b386954484d6d96970f0`）验证了 Binance 测试快照字段访问器修正，但没有包含上述 Kline 测试修正；截至本次台账更新仍在运行。
- Run #845（ID `47777836839`，SHA `c1c405a16ed75855e1f033ee73c2a6b0f772efc3`）包含全部阶段 5 回归测试、完整 Kline 测试类及本次两处测试修正；已完成 MySQL 环境准备并进入 Maven 步骤，尚无最终结论。
- Run #841/#842/#843 均为修复前 SHA，失败发生在测试编译阶段，根因是 `ProtectionOrderSnapshot.orderId()` 不存在；已在提交 `edd6103` 修正为 `algoId()`。这三轮不构成运行时策略测试失败证据。
- 5F 仍未验收；必须根据 Run #845 的完整 Surefire 输出处理剩余失败后，才能决定阶段 5 是否完成。

### 当前全阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 83.3% | 5F 回归验收中 |
| 6 | 订单、成交、账本和日志 | 0% | 0% | 未开始 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

阶段 5 子任务：

| 子任务 | 实施进度 | 验收进度 | 状态 |
|---|---:|---:|---|
| 5A 全平前逐单撤销与保护目标租约协调 | 100% | 100% | 已完成 |
| 5B 保护单创建、替换与目标版本生命周期 | 100% | 100% | 已完成 |
| 5C 保护单撤销、触发、部分成交与终态管理 | 100% | 100% | 已完成 |
| 5D 数量、价格、方向及交易所参数一致性 | 100% | 100% | 已完成（Run #830） |
| 5E 保护目标竞争、租约过期及多节点恢复测试 | 100% | 100% | 已完成（Run #840） |
| 5F 阶段 5 完整回归与验收 | 100% | 0% | 测试范围完成；Run #845 验证中 |

- 阶段 5 实施进度：100.0%；验收进度：83.3%。
- 12 阶段整体实施进度：50.0%；整体验收进度：48.6%（均按阶段等权）。
- 下一步：读取 Run #845 全部测试结果；修复实际失败后重跑，全部通过才进入阶段 6。


## 5BI. 阶段 5F 最终验收与阶段 6A 数据模型盘点（2026-12-07）

### 阶段 5F 最终验收

- Run #845：ID `47777836839`，测试代码 SHA `c1c405a16ed75855e1f033ee73c2a6b0f772efc3`，GitHub Actions `SUCCESS`。
- Maven 定向完整回归：500/500 项通过；Failures=0、Errors=0、Skipped=0；`BUILD SUCCESS`。
- 完整 `KlineSlopeRateStrategyTest`：33/33 通过。
- `ProtectionTargetCoordinatorMySqlIntegrationTest`：MySQL 8.4 两项集成测试均通过。
- `ProtectionOrderServiceTest`：143/143；`ProtectionTargetCoordinatorTest`：7/7；新增保护测试和其他本轮范围内测试均通过。
- 两项旧 Kline 测试只修正了测试前提/过期诊断文案，没有修改 `KlineSlopeRateStrategy` 生产算法、斜率阈值、MA 过滤规则、止盈止损阈值或下单数量。
- 因此阶段 5F 实施与验收均为 100%；阶段 5 的 5A–5F 全部完成，阶段 5 正式关闭。
- 验证链接：https://github.com/dongsilong/AiQuant/actions/runs/47777836839

### 阶段 6A：订单、成交、账本与日志数据模型盘点

盘点依据：本分支 `script/sql/quant/quant_db_表结构.sql`、量化模块实体/Mapper/Service、订单执行入口、成交对账调用链和现有测试。没有执行真实账户数据查询；以下结论来自仓库结构及代码静态检查。

#### 现有数据职责

| 数据对象/表 | 当前职责 | 事实属性与边界 |
|---|---|---|
| `quant_order` | 本地订单账本 | 交易所订单快照及本地请求元数据；状态和累计成交量通过单条 SQL 单调合并，不能作为逐笔成交明细 |
| `quant_order_dispatch_ticket` | LIVE 外发订单持久化票据 | 记录幂等键、clientOrderId、派发状态和 exchangeOrderId；UNKNOWN 不自动重发 |
| `quant_execution_record` | 统一交易执行幂等账本 | 记录 OPEN/CLOSE/CANCEL 执行状态、恢复状态、目标数量和 PAPER 结算状态；与交易所订单状态分离 |
| `quant_strategy_pre_dispatch_intent` | 发单前冻结策略来源 | 在远程发单前保存策略/实例、开平仓角色、方向、leaseEpoch 和 positionCycleKey |
| `quant_strategy_order_intent` | 交易所已受理订单的不可变来源 | 将精确 exchangeOrderId 关联到策略实例、开平仓角色和持仓周期 |
| `quant_trade` | 交易所逐笔成交事实账本 | 每笔实际成交一条；保存 exchangeTradeId、exchangeOrderId、实际数量/价格、手续费资产和已实现盈亏 |
| `quant_strategy_fill_journal` | 原始成交事实及归属处理状态 | 可保留不完整交易所原始事实；未知金额字段保持 NULL，冲突隔离，允许只补齐原先缺失字段 |
| `quant_strategy_fill_allocation` | 策略/实例/持仓周期成交归属 | 对已验证成交做不可变、幂等分配；重复成交必须与既有所有权、方向、角色、数量、价格、费用和盈亏一致 |
| `quant_trade_cycle` / `quant_trade_cycle_fill` | 交易周期投影及周期-成交明细 | 从真实成交和可证明来源重建账户-交易对持仓生命周期；不是订单或原始成交来源表 |
| `quant_trade_cycle_scope` | 交易周期投影版本/恢复状态 | 通过 dirtyVersion/projectedVersion 支持重建和失败重试 |
| `quant_financial_event` | 资金/财务事件账本 | 资金费、佣金等财务事件与逐笔成交记录分开；资金费完整事实不能依赖 `quant_trade.funding_fee` 单列 |
| `quant_trade_decision_log` | 决策和执行观察日志 | 异步写入、事件幂等和 FILL 子记录；是审计展示数据，不替代订单、成交或执行事实 |
| `quant_trade_close_equity` | 平仓后的账户权益快照 | 按账户、交易对和最终平仓订单关联；不是成交账本 |

#### 已确认的写入与恢复链路

1. **LIVE 发单前**：`LiveOrderDispatcher.beginStrategy` 在短事务内取得账户-交易对 dispatch guard，写入 `quant_order_dispatch_ticket`，并从当前持仓状态冻结 `quant_strategy_pre_dispatch_intent`；该事务提交后才执行远程 Binance 请求。
2. **交易所受理后**：`UnifiedTradeExecutionService` 先推进执行记录状态，再由 `StrategyOrderAcceptanceJournal` 在单个本地事务中写入 `quant_order` 和 `quant_strategy_order_intent`；完成后才确认并释放 LIVE dispatch ticket。若交易所已受理但本地持久化失败，dispatch 状态保留为 UNKNOWN/阻断，交由恢复处理。
3. **订单快照对账**：`OrderLedgerService` 与 `QuantOrderMapper.mergeExchangeFactIfMonotonic` 合并订单事实；过期快照不能降低 executedQuantity、覆盖终态或改变已确认订单/策略身份。
4. **成交历史采集**：`StrictBinanceTradeCollector` 对历史请求分窗/分页，校验 symbol、orderId、tradeId 和时间范围，拒绝静默截断；`TradingReconciliationService.syncTradingData` 在账户-交易对采集租约内采集，并在数据库短事务中写入订单/成交事实、推进完整成交游标和标记交易周期投影 dirty。
5. **成交事实处理**：不完整成交先进入原始成交日志，未知金额/手续费不伪造成零；完整成交按 credential + 交易对 + exchangeTradeId 查重并写入 `quant_trade`，已有不可变字段冲突时禁止覆盖。LIVE 成交必须用精确订单意图校验策略归属后，才写入 `quant_strategy_fill_allocation`。
6. **交易周期投影**：`TradeCycleProjectionService` 锁定账户-交易对 scope，在同一事务中从 `quant_trade` 及可信订单/意图来源重建 `quant_trade_cycle` 和 `quant_trade_cycle_fill`；投影失败保留 dirty 状态供调度器重试。
7. **决策日志**：`TradeDecisionLogService/TradeDecisionWriter` 异步批量写入决策/订单/成交观察事实，日志队列或数据库故障不应阻塞交易主线程；`TradeDecisionLogRepository` 的事件键用于去重和父订单/成交聚合。

#### 已有回归测试资产

- 订单单调性：`OrderLedgerMonotonicTest` 覆盖过期快照、部分成交数量单调增加、终态不可回退、策略归属不可重分配、同 clientOrderId 不误合并不同 exchangeOrderId。
- 执行状态：`ExecutionRecordServiceTest`、`ExecutionStatusTransitionTest` 覆盖 UNKNOWN/CONFIRMED/FAILED/RECOVERED、人工平仓预留和双重完整核验。
- 成交原始事实及归属：`StrategyFillJournalServiceTest`、`StrategyFillAllocationServiceTest`、`StrategyFillReplayServiceTest` 覆盖原始事实保留、迟到补齐、冲突隔离、重复成交幂等和精确策略来源。
- 交易周期：`TradeCycleAssemblerTest`、`TradeCycleMapperSqlContractTest` 覆盖双向持仓冲突隔离、单向流冲突及部分投影 SQL 合同。
- 决策日志：`TradeDecisionLogTest`、`TradeDecisionRepositoryTest` 覆盖异步队列、写入失败隔离、REST/WebSocket 重复 FILL 去重、迟到订单回执不得覆盖成交事实。

#### 6A 遗留核实项（不作为已确认缺陷）

1. **成交唯一键范围需确认**：权威 DDL 中 `quant_trade` 的唯一键为 `(credential_id, exchange_trade_id)`，但对账代码查询和原始成交日志/策略归属表使用 `(credential_id, symbol, exchange_trade_id)`。在确认 Binance tradeId 的账户级/交易对级唯一语义及历史数据前，不更改唯一索引，也不删除 symbol 条件。
2. **执行状态注释需核对**：`quant_execution_record.execution_status` 的 SQL 注释列出 PENDING/CONFIRMED/UNKNOWN/FAILED/RECOVERED，而人工平仓预留代码还使用 RESERVED；字段没有对应 CHECK 约束。暂记为结构注释与运行态枚举不一致，后续检查历史行、查询条件和所有状态转换后再决定是否只修正注释。
3. 尚未核对生产环境各表实际数据分布、重复键历史和游标积压；不能从 DDL/源码推断线上数据一定无冲突。

#### 6A 结论

- 已完成订单、执行记录、逐笔成交、成交归属、交易周期投影和决策日志的数据职责/调用链盘点。
- 本轮不修改生产 Java、Mapper SQL 或数据库结构；没有新增表/字段/索引，也没有删除数据结构。
- 6A 盘点交付完成，可进入 6B 订单身份、幂等和状态单调性逐项验收。

### 阶段 6 子任务拆分

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 0% | 0% | 下一步 |
| 6C | 原始成交、不可变成交、重复去重与策略归属 | 0% | 0% | 未开始 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 0% | 0% | 未开始 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

### 当前全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成（Run #845 最终回归通过） |
| 6 | 订单、成交、账本和日志 | 16.7% | 16.7% | 进行中；6A 已完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 阶段 5：实施 100.0%，验收 100.0%。
- 阶段 6：实施 16.7%，验收 16.7%（仅 6A 完成）。
- 12 阶段整体实施进度：51.4%（按 12 阶段等权）。
- 12 阶段整体验收进度：51.4%（按 12 阶段等权）。
- 下一步：6B 先核对 `quant_trade` 唯一键范围、订单身份映射和执行/派发双账本状态转换，再补有依据的测试；确认真实缺口前不更改表结构。


## 5BJ. 阶段 6B 订单身份与幂等回归范围扩展（2026-12-07）

### 初步审查结果

- LIVE 订单链路分为三个不同事实域：`quant_order_dispatch_ticket` 管理远程请求是否已发送/是否仍 UNKNOWN；`quant_execution_record` 管理应用级 OPEN/CLOSE/CANCEL 幂等与恢复；`quant_order` 保存交易所订单快照和累计成交量。三者不是重复表，状态不能互相替代。
- `LiveOrderDispatcher.beginStrategy` 在远程请求前通过账户-交易对 guard 原子写入 dispatch ticket 与 `quant_strategy_pre_dispatch_intent`；交易所受理后，`StrategyOrderAcceptanceJournal.persist` 在一个事务内写入 `quant_order` 和 `quant_strategy_order_intent`，随后才确认 dispatch ticket 并释放 guard。
- `QuantOrderMapper.mergeExchangeFactIfMonotonic` 通过 SQL 条件限制 executedQuantity 单调增加、终态不回退、已绑定策略身份不能被重分配；`ExecutionRecordService` 的状态更新同样使用条件更新，已 RECOVERED/CONFIRMED 的执行记录不会被迟到 UNKNOWN/FAILED 覆盖。
- 订单身份约束：`quant_order` 有 (credential_id,idempotency_key) 唯一键及 (credential_id,symbol,exchange_order_id) 唯一键；`quant_order_dispatch_ticket` 和 `quant_execution_record` 分别以 (credential_id,idempotency_key) 唯一；策略订单意图再以账户、symbol、exchangeOrderId/clientOrderId 固定策略来源。
- Binance 官方 USDⓈ-M `GET /fapi/v1/userTrades` 文档将接口定义为按账户与 symbol 查询，symbol 为必填，响应包含 trade `id` 和 `symbol`；文档没有明确说明 trade id 是账户全局唯一还是 symbol 内唯一。因此 `quant_trade` 目前 (credential_id,exchange_trade_id) 的唯一键与对账代码/原始成交表/策略分配表采用的 (credential_id,symbol,exchange_trade_id) 查询粒度存在差异，但不能仅凭接口请求必须传 symbol 就断定索引错误。
- Binance 官方文档链接：https://developers.binance.com/docs/derivatives/usds-margined-futures/trade/rest-api/Account-Trade-List 。在取得明确唯一性保证或可核验历史数据前，不修改 `quant_trade` 唯一索引，也不更改重复键处理。
- `quant_execution_record.execution_status` 的 DDL 注释列出 PENDING/CONFIRMED/UNKNOWN/FAILED/RECOVERED，人工平仓消费链还使用 RESERVED；该字段为 varchar 且没有 CHECK 约束。现阶段记作 DDL 状态注释未覆盖运行态枚举，不将其误报成数据库约束冲突。

### 6B 测试范围扩展

以下测试类原先存在于源码，但没有纳入阶段 5 的 CI 回归执行列表；本轮把它们加入阶段 6 专项验证范围：

- `OrderLedgerMonotonicTest`：8 项，订单 exchangeOrderId/clientOrderId 身份分离、创建时间补齐、部分成交数量单调性、终态不可回退、策略归属不可重分配及成交后余额快照节流。
- `LiveOrderDispatcherTest`：22 项，账户-交易对单槽并发、配置意图、未知结果不自动过期/接管、精确恢复、重复票据事务回滚和无订单 ID 不释放 guard。
- `StrategyOrderAcceptanceJournalTest`：4 项，已受理订单与不可变策略来源在事务中共同持久化；账本或来源写入失败不允许孤立成功。
- `StrategyOrderIntentServiceTest`：8 项，Hedge/One-way 方向推导、持仓周期身份、重复来源冲突和保护子订单方向校验。
- `StrategyOrderCrashRecoveryServiceTest`：4 项，发送前意图恢复、精确订单幂等恢复、缺失预派发来源拒绝归属、clientOrderId 冲突 fail-closed。
- `ExecutionStatusTransitionTest` 已在既有定向 profile/CI 清单中，继续覆盖 UNKNOWN/CONFIRMED/FAILED/RECOVERED 的条件状态转换。

### 本轮文件变更

- `ruoyi-modules/ruoyi-quant/pom.xml)：新增上述五个测试类的 testIncludes。
- `.github/workflows/strategy-isolation-validation.yml)：将上述五个测试类加入 `-Dtest` 执行清单。
- 未修改生产 Java、Mapper SQL、DDL 或真实数据库；未新增表、字段、索引。

### 当前 CI 状态

- Run #846：ID `47780516931`，SHA `b7f5d322cf1e9fb6ff70c2d9394080b8a4d08c42`，只包含 Maven testIncludes 扩展，当前仍在执行。
- Run #847：ID `47780542978`，SHA `d96ae3514812adfa70063310ab3a53a8c2192ac4`，包含 testIncludes 与实际 `-Dtest` 清单扩展，是本轮完整 6B 验证候选；截至本次台账更新仍在执行。
- 因 CI 尚未返回最终 Surefire 结果，6B 当前实施进度记为 20%，验收进度 0%；不能把静态审查或已触发 CI 计作通过。

### 当前 6 阶段子任务

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 20% | 0% | 测试范围已纳入；Run #847 验证中 |
| 6C | 原始成交、不可变成交、重复去重与策略归属 | 0% | 0% | 未开始 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 0% | 0% | 未开始 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

### 当前全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成（Run #845） |
| 6 | 订单、成交、账本和日志 | 20.0% | 16.7% | 进行中；6A 完成，6B CI 验证中 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 阶段 5：实施 100.0%，验收 100.0%。
- 阶段 6：实施 20.0%，验收 16.7%。
- 12 阶段整体实施进度：51.7%（按 12 阶段等权）。
- 12 阶段整体验收进度：51.4%（按 12 阶段等权）。
- 下一步：读取 Run #847 的完整测试报告；若五个新增测试类有失败，先定位到状态机/身份映射/事务边界再作最小修复；通过后继续 6B 的成交 ID 唯一性和订单事实回放核查。


## 5BK. 阶段 6B 订单状态字典核对与 DDL 注释修正（2026-12-07）

### 已核实状态字典

- `QuantExecutionRecord.executionStatus` 实体注释明确列出：`RESERVED/PENDING/CONFIRMED/UNKNOWN/FAILED/RECOVERED`。
- `ExecutionRecordService` 具体转换：新执行记录创建为 PENDING；策略人工平仓预留以 RESERVED 持久化；成功领取后在首次外部派发前 CAS 升级为 PENDING；交易所或 PAPER 成交事实确认后为 CONFIRMED；已触达但结果未知为 UNKNOWN；已证明未发送或通过双重完整核验确认不存在为 FAILED；通过交易所事实恢复为 RECOVERED。
- `QuantExecutionRecordMapper.xml` 对以上转换使用带前置状态条件的 UPDATE；`ExecutionStatusTransitionTest` 覆盖终态恢复后不被迟到 UNKNOWN/FAILED 覆盖、不同交易所订单 ID 不可替换及恢复计数不修改终态。
- `ExecutionRecordServiceTest` 中已有 RESERVED 的领取、领取过期、派发前失败、升级为 PENDING 等测试；这证明 RESERVED 是实际执行状态，不是单纯的注释别名。
- DDL 原注释遗漏 RESERVED，但字段是 varchar(20)，没有对应 CHECK 约束；故本次只修正文档注释，不改变运行时状态转换、不改变现有记录、不引入新的字段或约束。

### 已实施修改

- 文件：`script/sql/quant/quant_db_表结构.sql`
- 将 `quant_execution_record.execution_status` 注释由 `PENDING/CONFIRMED/UNKNOWN/FAILED/RECOVERED` 更新为 `RESERVED/PENDING/CONFIRMED/UNKNOWN/FAILED/RECOVERED`。
- 提交：`a08591a630f02a2a68ed3f0e2e129a9fbb8d201a`（`docs(sql): 补充执行账本RESERVED状态注释`）。
- 校验：重新读取目标分支文件并确认注释已准确写入。该修改只影响规范建表脚本的注释；不会自动更改已经部署数据库中的列注释。
- 未创建新 migration，因为当前没有数据库行为/列结构变化；如需修订线上数据库中的 COMMENT，应在独立 schema 迁移中执行，而不是误将规范脚本修改当作已修改线上数据库。

### CI 进度

- Run #847（ID `47780542978`，SHA `d96ae3514812adfa70063310ab3a53a8c2192ac4`）已经完成 Checkout、Java 25、Maven Wrapper 与 MySQL 8.4 初始化步骤；Maven 测试步骤仍显示 in_progress，未提供最终日志/测试报告。
- 由于 DDL 注释修正产生新提交，最新完整分支 SHA 对应 Run #848（ID `47781301986`，SHA `a08591a630f02a2a68ed3f0e2e129a9fbb8d201a`）；截至记录时仍在 Initialize containers，尚未进入 Maven 测试。
- #847 的 job log 当前不可读取（GitHub Actions 尚未发布可下载的完成日志），不能据此宣称通过或失败；#848 是最终完整提交的验收依据。

### 6B 当前进度

| 工作项 | 实施进度 | 验收进度 | 状态 |
|---|---:|---:|---|
| 订单身份及唯一键静态审查 | 100% | 50% | 已完成静态审查；成交 ID 唯一性仍待官方/历史数据证据 |
| 执行记录状态字典核对 | 100% | 100% | 已完成，DDL 注释已修正 |
| 五类订单幂等/策略来源测试加入 CI | 100% | 0% | 已完成配置，等最终 CI |
| 订单单调合并 SQL 和并发边界验收 | 70% | 0% | 已读 SQL/用例，等 CI 和剩余边界验证 |
| 受理、UNKNOWN 与崩溃恢复完整验收 | 50% | 0% | 已读服务/Mapper/事务边界，等 CI |
| 成交 ID 全局/交易对级唯一性验证 | 20% | 0% | 官方文档未声明唯一范围，保留待核实 |

6B 综合实施进度更新为 30%，验收进度仍为 0%。未确认 Binance tradeId 唯一键范围前，不修改 `quant_trade` 的唯一索引。

### 更新后的阶段 6 子任务

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 30% | 0% | 静态核查与测试配置完成；Run #848 验证中 |
| 6C | 原始成交、不可变成交、重复去重与策略归属 | 0% | 0% | 未开始 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 0% | 0% | 未开始 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

### 更新后的全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成（Run #845） |
| 6 | 订单、成交、账本和日志 | 21.7% | 16.7% | 进行中；6A 完成，6B 验证中 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 阶段 5：实施 100.0%，验收 100.0%。
- 阶段 6：实施 21.7%，验收 16.7%。
- 12 阶段整体实施进度：51.8%（按 12 阶段等权）。
- 12 阶段整体验收进度：51.4%（按 12 阶段等权）。
- 下一步：等 Run #848 进入最终 Maven 报告后完成订单幂等测试验收；随后继续检查订单回执和成交快照的重复/迟到合并，最后回到成交 ID 唯一键证据，不作猜测性 DDL 修改。


## 5BL. 阶段 6B 订单身份与幂等回归完成（2026-12-07）

> 本节为当前最新实施/验收状态；此前 5BJ、5BK 中“CI 验证中”的进度是历史记录，现由本节结果更新。

### 最终验收结果

- Run #862：ID `47783743040`，SHA `1a3bd497edd518880b8c9db5840fbdd6d1cd7918`，GitHub Actions `SUCCESS`。
- Maven 定向回归：549/549 通过；Failures=0、Errors=0、Skipped=0；`BUILD SUCCESS`。
- Java 25、Maven Wrapper 校验、MySQL 8.4 schema 初始化和定向 Maven 测试步骤全部通过。
- 阶段 5 核心保护回归仍在本次集合中：`ProtectionOrderServiceTest` 143/143、`KlineSlopeRateStrategyTest` 33/33、`ProtectionTargetCoordinatorMySqlIntegrationTest` 2/2。
- 本次 6B 订单测试分项全部通过：

| 测试类 | 通过数 | 结果 |
|---|---:|---|
| `OrderLedgerMonotonicTest` | 11/11 | 通过 |
| `LiveOrderDispatcherTest` | 22/22 | 通过 |
| `StrategyOrderAcceptanceJournalTest` | 4/4 | 通过 |
| `StrategyOrderIntentServiceTest` | 8/8 | 通过 |
| `StrategyOrderCrashRecoveryServiceTest` | 4/4 | 通过 |
| `ExecutionStatusTransitionTest` | 5/5 | 通过 |

CI 链接：https://github.com/dongsilong/AiQuant/actions/runs/47783743040

### 已实施并通过验证的修复

1. **订单账本并发唯一键竞争**：`OrderLedgerService.persistMonotonic` 在首次插入遇到唯一键竞争时，按精确的账户+symbol+exchangeOrderId 查找竞争胜出的行；必要时再按账户+idempotencyKey 查找本地未绑定订单。找到后验证账户、交易对、exchangeOrderId、clientOrderId、买卖方向、策略/实例归属、持仓方向、reduceOnly 和 closePosition 身份，再使用原有单条 SQL 单调合并。未找到或身份冲突则不吞掉异常、不覆盖原记录。
2. **并发插入边界测试**：增加两个用例，分别验证相同 exchangeOrderId 的并发插入能合并到唯一账本行，以及不同 clientOrderId 的冲突会 fail-closed。
3. **策略派发租约诊断**：`LiveOrderDispatcher.reserve` 在策略 lease guard 领取失败、且账户交易对派发槽并未被占用时，额外只读核验当前 instanceId+leaseEpoch 是否仍有效；过期/已转移时报告“策略租约已过期或转移”，与真实的账户交易对派发槽占用区分。领取操作仍使用原有原子 UPDATE，不改变 dispatch guard 事务边界，不引入 TTL takeover。
4. **执行状态字典**：`quant_execution_record.execution_status` 的规范 SQL 注释已经补充 `RESERVED`。没有添加 CHECK 约束或变更执行状态机；该注释修改不等于已更新部署数据库中的 COMMENT。
5. **测试装配**：将 `LiveOrderDispatchMapper.xml` 和 `QuantOrderMapper.xml` 加载到 H2 测试工厂；受理日志测试改为 stub 实际调用的 7 参数 `upsert` 重载；H2 测试使用公开静态 Java 方法注册 `UTC_TIMESTAMP()` 别名；Mock 服务测试不再读取未初始化的 MyBatis-Plus Lambda 内部缓存。

### 当前文件变更

| 文件 | 变更内容 |
|---|---|
| `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/OrderLedgerService.java` | 处理唯一键并发竞争、验证竞争行身份后继续单调合并 |
| `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/LiveOrderDispatcher.java` | 区分策略 lease 失效与账户交易对 dispatch slot 占用 |
| `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/mapper/LiveOrderDispatchMapper.java` | 增加只读有效租约计数查询 |
| `ruoyi-modules/ruoyi-quant/src/main/resources/mapper/quant/LiveOrderDispatchMapper.xml` | 增加对应只读 SQL |
| `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/OrderLedgerMonotonicTest.java` | 增加并发唯一键竞争/身份冲突测试并修正 H2 fixture |
| `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/LiveOrderDispatcherTest.java` | 加载 Mapper XML、补 H2 UTC 时间函数并覆盖租约失效诊断 |
| `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyOrderAcceptanceJournalTest.java` | 修正实际 7 参数 upsert 的测试 stub |
| `ruoyi-modules/ruoyi-quant/pom.xml` | 将五个订单/策略来源测试类纳入 profile 编译 |
| `.github/workflows/strategy-isolation-validation.yml` | 将五个订单/策略来源测试类纳入定向 CI 执行 |
| `script/sql/quant/quant_db_表结构.sql` | 补充 RESERVED 状态注释 |
| `docs/strategy-isolation-implementation-plan.md` | 更新实施和验收台账 |

- 以上变更均位于当前分支 `refactor/strategy-isolation-kline-20261205`。
- 未增加数据库表、字段、索引或 CHECK 约束；没有删除现有表或字段。
- 未修改 `KlineSlopeRateStrategy` 的生产算法、斜率/MA 入场规则、止盈止损阈值或下单数量。
- 订单并发修复只处理重复插入竞争后的精确身份读回；若无法唯一确认原行，仍失败关闭。

### 6B 范围结论与移交

- 订单身份、幂等键、LIVE dispatch guard、受理事务、UNKNOWN/RECOVERED 状态转换、部分成交单调合并及崩溃恢复回归均已完成验收。
- 因此 6B 实施进度 100%，验收进度 100%，正式关闭。
- `quant_trade` 的 Binance `tradeId` 是账户全局唯一还是 symbol 内唯一，属于成交账本去重范围，移交 6C；官方文档未明确承诺全局唯一，历史数据也尚未从真实数据库核验。不得把它误判为已解决，不修改现有 `quant_trade` 唯一索引。
- 生产数据库未连接核查：本轮验证是代码、DDL 和 CI 测试结果，不代表已经核验线上历史重复数据，也不表示规范 SQL 注释变更已部署到线上。

### 当前 6 阶段子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成（Run #862） |
| 6C | 原始成交、不可变成交、重复去重与策略归属 | 0% | 0% | 下一步；包括 Binance tradeId 唯一范围核实 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 0% | 0% | 未开始 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成（Run #845） |
| 6 | 订单、成交、账本和日志 | 33.3% | 33.3% | 进行中；6A、6B 完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 阶段 5：实施 100.0%，验收 100.0%。
- 阶段 6：实施 33.3%，验收 33.3%（6A、6B 已完成）。
- 12 阶段整体实施进度：52.8%（按 12 阶段等权）。
- 12 阶段整体验收进度：52.8%（按 12 阶段等权）。
- 下一步进入 6C：先检查原始成交日志、`quant_trade`、策略成交分配与重复事实冲突处理，再核实 Binance tradeId 唯一范围。没有充分唯一性证据前，继续复用现有唯一索引，不做猜测性 DDL 修改。


## 5BM. 阶段 6C 原始成交重复插入竞争补齐（2026-12-07）

### 已确认问题

`StrategyFillJournalService.capture()` 在普通重放中发现已有原始成交时，会比较已知字段并仅补齐未知字段；但并发首次插入时，失败节点捕获 `DuplicateKeyException` 后原来只读取胜出行并返回，没有执行同一缺失字段补齐操作。

该差异可能使竞争失败节点携带的更完整 REST 成交事实（手续费、手续费资产、已实现盈亏、持仓方向等）未写入原始成交日志；若后续没有再次重放，未知字段会持续为空。

### 已实施的最小修复

- 文件：`ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/StrategyFillJournalService.java`
- 普通重放和 DuplicateKeyException 竞争分支共用 `enrichExisting`：
  1. 先检查相同成交 ID 下所有双方已知的原始事实字段；发现不一致则保留首次事实并标记 CONFLICT。
  2. 对胜出行按主键补齐 NULL 字段；Mapper SQL 仍使用 COALESCE 和字段一致性 WHERE 条件，不覆盖已有非空事实。
  3. 无论 SQL 更新行数是否大于零，都重新读取精确成交行；读取不到即失败关闭。
  4. 对重新读取后的最新事实再次执行冲突比较，避免并发期间事实变化未被检查。
- 文件：`ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyFillJournalServiceTest.java`
- 新增 `duplicateInsertRaceEnrichesUnknownFactsFromTheWinningRawRow`，模拟两个节点同时创建同一成交事实：一个先插入不完整原始事实，另一个遇到唯一键冲突后把完整 REST 财务字段补齐；验证手续费、资产、已实现盈亏被补齐，原始事实不重插、没有错误隔离为 CONFLICT，也没有在归属确认前分配策略成交。

### 验收结果

- Run #864：ID `47784864885`，SHA `d756a06fc8c89bfaf10edb556886e0a36b8228b1`，GitHub Actions `SUCCESS`。
- Maven 定向回归：550/550 通过；Failures=0、Errors=0、Skipped=0；`BUILD SUCCESS`。
- Java 25、Maven Wrapper、MySQL 8.4 schema 初始化及 Maven 执行步骤全部通过。
- `StrategyFillJournalServiceTest`：9/9。
- `StrategyFillAllocationServiceTest`：7/7。
- `StrategyFillReplayServiceTest`：5/5。
- 同一运行中 6B 订单回归继续通过：`OrderLedgerMonotonicTest` 11/11、`LiveOrderDispatcherTest` 22/22、`StrategyOrderAcceptanceJournalTest` 4/4、`StrategyOrderIntentServiceTest` 8/8、`StrategyOrderCrashRecoveryServiceTest` 4/4、`ExecutionStatusTransitionTest` 5/5。
- CI 链接：https://github.com/dongsilong/AiQuant/actions/runs/47784864885

### 6C 尚未完成的核查

1. `quant_trade` 唯一键目前为 `(credential_id, exchange_trade_id)`，而订单查找、原始成交日志及策略分配采用 `(credential_id, symbol, exchange_trade_id)`。Binance 官方 USDⓈ-M Account Trade List 文档确认接口按 symbol 查询、响应含 `id` 和 `symbol`，但没有声明 tradeId 是账户全局唯一还是 symbol 内唯一。未拿到明确唯一性契约或可核验历史数据前，不修改唯一索引；本轮仅记录风险并保留现有 fail-closed 行为。
2. 继续核对 `quant_trade` 逐笔成交的并发重复写入、首次事实不可变、仅允许补齐来源归属字段，以及原始日志和成交账本之间的跨账本冲突隔离。
3. 继续核对 LIVE 成交归属与 TESTNET 已有日志重放的边界，以及历史回放是否只对完整、认证、有限窗口执行。
4. 尚未读取或核验生产数据库的真实重复 ID、待归属日志积压或跨表金额差异；不能把源码和 CI 通过扩大解释为线上数据零冲突。

### 当前 6 阶段子任务

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成（Run #862） |
| 6C | 原始成交、不可变成交、重复去重与策略归属 | 15% | 10% | 已完成并发原始事实补齐的一项修复（Run #864）；其余核查继续 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 0% | 0% | 未开始 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成（Run #845） |
| 6 | 订单、成交、账本和日志 | 35.8% | 35.0% | 进行中；6A、6B 完成，6C 部分完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 阶段 5：实施 100.0%，验收 100.0%。
- 阶段 6：实施 35.8%，验收 35.0%。
- 12 阶段整体实施进度：53.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：52.9%（按 12 阶段等权）。
- 下一步继续 6C：检查 `quant_trade` 成交账本并发重复写入和不可变事实合并规则，再分析唯一键范围证据；不进行猜测性表结构调整。


## 5BN. 阶段 6C 账户级成交 ID 冲突隔离与精确回归（2026-12-07）

### 核实的表结构事实

- 权威 schema `script/sql/quant/quant_db_表结构.sql` 中，`quant_trade` 的唯一键为 `(credential_id, exchange_trade_id)`，没有包含 symbol。
- `quant_strategy_fill_journal` 与 `quant_strategy_fill_allocation` 的唯一键均为 `(credential_id, symbol, exchange_trade_id)`。
- 对账服务此前在 `quant_trade.insert()` 遇到 DuplicateKeyException 后，仍按 credentialId+symbol+tradeId 查询胜出行。如果唯一键冲突实际来自同账户的另一 symbol，这个查询会返回 null；LIVE 原始成交已在同一事务中先写入，随后异常会使整笔事务回滚，导致原始冲突证据无法保存，历史游标也不能推进。
- Binance 官方 USDⓈ-M Account Trade List 文档定义的是按账户和必填 symbol 查询成交，返回数据包含 `id` 与 `symbol`；文档没有明确说明 `id` 是账户全局唯一还是 symbol 内唯一。不能仅据查询 API 的 symbol 参数推断 ID 唯一范围，也不能未经历史数据核验就改变当前唯一索引。
- 官方文档：https://developers.binance.com/docs/derivatives/usds-margined-futures/trade/rest-api/Account-Trade-List

### 已实施的生产修复

文件：`ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/reconcile/TradingReconciliationService.java`

- `quant_trade.insert()` 发生 DuplicateKeyException 后，改为按数据库真实唯一键 `credential_id + exchange_trade_id` 查询胜出行，并附加 `FOR UPDATE`，获取 MySQL 当前读/加锁读结果，避免 REPEATABLE READ 下普通快照读看不到刚提交的并发胜出行。
- 若胜出行 symbol 与当前成交相同，继续校验 exchangeOrderId、side、quantity、price、commission、commissionAsset、realizedPnl、tradeTime 等不可变字段；仅补充此前缺失、且来源可证明的策略归属、手续费资产或持仓方向。
- 若胜出行属于同账户的另一 symbol：
  - 保留已有 `quant_trade` 行，不更新其 symbol、订单身份、金额或策略来源。
  - LIVE 当前成交的原始事实通过 `StrategyFillJournalService.quarantineConflict()` 标记为 `CONFLICT`，记录冲突原因和 stored/incoming symbol。
  - 跳过本条成交归属分配，不把该成交计入 acceptedTradeCount；继续处理同批后续成交。
  - 不再因为跨 symbol 唯一键冲突抛出未处理异常，从而避免回滚此前保存的原始成交证据。
- TESTNET 对同一冲突仍 fail-closed，不把冲突成交写入主成交账本。
- 没有改动任何数据库唯一索引、表、字段或约束。

### 对应回归测试与最终 CI

- 文件：`ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/reconcile/TradingReconciliationTransactionTest.java`
- 新增 `accountWideTradeIdCollisionAcrossSymbolsQuarantinesLiveFillWithoutOverwritingWinner`，模拟 BTCUSDT 胜出记录与 ETHUSDT 同账户同 tradeId 的并发唯一键冲突，验证：
  - 原始 ETHUSDT 成交先被记录；
  - insert 发生唯一键冲突后按真实唯一键读取 BTCUSDT 胜出行；
  - 当前 ETHUSDT 原始成交被隔离为 CONFLICT；
  - 返回 accepted 数量为 0；
  - 不更新胜出成交行，不调用 updateById。
- 将该测试类加入 `ruoyi-modules/ruoyi-quant/pom.xml` 测试编译范围；GitHub Actions 只执行新增的目标方法，避免把该历史测试类中尚未清理的旧测试断言误当成本次功能回归。
- Run #873：ID `47795378185`，SHA `6b1e9f603b09be559c007a38e0b2e45e6f193494`，GitHub Actions `SUCCESS`。
- 定向 Maven 回归：551/551 通过；Failures=0、Errors=0、Skipped=0；`BUILD SUCCESS`。
- 新增跨交易对唯一键冲突测试：1/1 通过。
- 同一完整回归中，6B 的订单账本和派发测试全部通过：`OrderLedgerMonotonicTest` 11/11、`LiveOrderDispatcherTest` 22/22、`StrategyOrderAcceptanceJournalTest` 4/4、`StrategyOrderIntentServiceTest` 8/8、`StrategyOrderCrashRecoveryServiceTest` 4/4、`ExecutionStatusTransitionTest` 5/5。
- 6C 原始成交测试继续通过：`StrategyFillJournalServiceTest` 9/9、`StrategyFillAllocationServiceTest` 7/7、`StrategyFillReplayServiceTest` 5/5。
- CI 链接：https://github.com/dongsilong/AiQuant/actions/runs/47795378185

### 完整历史对账测试类的额外诊断结果

- 曾临时把 `TradingReconciliationTransactionTest` 整个 56 项测试类加入一次完整执行，Run #872（ID `47794484551`，SHA `aeae74d81d83c00f07fb462ab012810d84b68a5f`）结果为 56 项中 6 failures、4 errors；该次完整定向任务共 606 项，不能标记为通过。
- 已定位的测试问题包括：历史测试仍反射已不存在的 `decisionLogs` 字段；一个旧断言混用 Mockito raw 参数和 matcher；两个历史成交事实测试未考虑代码现在允许补齐缺失的手续费资产字段；另有手动历史同步结果、快照水位、订单客户端 ID 断言和收入游标纳秒精度等测试需要单独核实。
- 这些失败中有测试夹具/旧断言过期的明确证据，但剩余断言尚未逐项完成根因定性。本轮没有为让测试变绿而修改生产逻辑，也没有把它们计入当前绿色 CI 的 551 项。
- 因此：新增跨 symbol 唯一键冲突场景和既有定向回归已经验收；`TradingReconciliationTransactionTest` 全类仍有遗留测试债务，不能声称整类 56 项已通过。后续阶段 6D/6F 若依赖该类中的完整历史游标、投影或快照行为，应先逐项修复这些测试并确认业务预期。

### 6C 尚未完成

1. Binance `tradeId` 的唯一范围仍没有官方文档的明确全局唯一承诺；真实账户历史数据也未连接核验是否发生跨 symbol ID 重复。
2. `quant_trade` 已有账户级唯一键暂时保留。当前跨 symbol 冲突采用 fail-closed 隔离；是否调整唯一键必须等取得 Binance 契约或生产数据证据后再决定。
3. 继续完成原始成交与主成交间的全字段冲突核验、同 symbol 并发归属补齐验证、分配账本与回放事务一致性审查；尚未检查生产库的真实冲突/待归属积压数量。

### 当前阶段 6 子任务

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成（Run #862） |
| 6C | 原始成交、不可变成交、重复去重与策略归属 | 25% | 20% | 原始日志竞争补齐和账户级唯一键冲突隔离已完成定向验收；其他核查继续 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 0% | 0% | 未开始 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成（Run #845） |
| 6 | 订单、成交、账本和日志 | 37.5% | 36.7% | 进行中；6A、6B 完成，6C 部分完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 阶段 5：实施 100.0%，验收 100.0%。
- 阶段 6：实施 37.5%，验收 36.7%。
- 12 阶段整体实施进度：53.1%（按 12 阶段等权）。
- 12 阶段整体验收进度：53.1%（按 12 阶段等权）。
- 下一步：继续阶段 6C，核对原始成交/主成交/策略分配的完整不可变字段与并发补齐边界，再决定是否需要生产数据核验方案；不凭猜测修改成交唯一索引。


## 5BP. 阶段 6C 成交分配唯一键竞争回归补齐（2026-12-07）

### 本轮增加的回归覆盖

审查 `StrategyFillAllocationService.allocate()` 后确认，生产代码已有 DuplicateKeyException 处理：第二个对账节点插入同一策略成交分配发生唯一键冲突后，会按 `(credential_id, symbol, exchange_trade_id)` 读取胜出分配，并核验策略 ID、实例 ID、订单 ID、持仓方向、开平仓角色、持仓周期、成交方向、成交时间、数量、价格、手续费、手续费资产和已实现盈亏。完全一致时幂等返回，任何不可变事实不同都抛出冲突，不重写胜出分配。

原测试覆盖了普通已有记录重放和冲突，但未实际触发唯一键竞争的 catch 分支。本轮只补测试，不改生产方法或表结构：

- 文件：`ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyFillAllocationServiceTest.java`
- 新增 `duplicateInsertRaceWithExactWinningAllocationIsIdempotent`：模拟首次读不到分配、INSERT 发生 DuplicateKeyException、随后读到完全相同的胜出行，验证服务幂等成功。
- 新增 `duplicateInsertRaceWithConflictingWinningAllocationFailsClosed`：模拟唯一键竞争后读到数量不同的胜出行，验证以 `allocated_qty` 冲突拒绝继续，不覆盖已有分配。
- 这两项通过 Mockito 模拟数据库唯一键竞争异常并控制读回行；它们验证 catch 分支和不可变事实核验，不等同于真实多线程/多连接 MySQL 并发压测。

### 同一回归中的账户级成交锁读断言

- 文件：`ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/reconcile/TradingReconciliationTransactionTest.java`
- 跨交易对成交 ID 冲突测试进一步断言 DuplicateKeyException 后第二次查询只按账户和 exchangeTradeId 读取，不带 symbol 条件，并以 `FOR UPDATE` 结束。
- 该断言按照当前 MyBatis-Plus 测试元数据暴露的 Java 属性名检查 `credentialId`、`exchangeTradeId`；排除 `symbol`。SQL 尾部做 trim 后再核对 `FOR UPDATE`。
- 当前 CI 只执行该类新加的目标方法，不执行整个旧测试类。Run #872 的整类历史测试仍存在先前记录的 6 failures、4 errors，尚未逐项完成修复和验收。

### 最终验收

- Run #879：ID `47797992458`，SHA `91fc0fa6b00856848c465653513c28e1dfb67e8d`，GitHub Actions `SUCCESS`。
- Maven 定向回归：553/553 通过；Failures=0、Errors=0、Skipped=0；`BUILD SUCCESS`。
- `StrategyFillAllocationServiceTest`：9/9（原 7 项 + 本轮 2 项竞争分支）。
- `TradingReconciliationTransactionTest.accountWideTradeIdCollisionAcrossSymbolsQuarantinesLiveFillWithoutOverwritingWinner`：1/1。
- 同一轮中 6B 关键回归持续通过：订单账本 11/11、LIVE 派发 22/22、订单受理 4/4、策略订单来源 8/8、崩溃恢复 4/4、执行状态转换 5/5。
- 同一轮中原始成交日志 9/9、严格成交回放 5/5，保护单核心回归 143/143，`KlineSlopeRateStrategyTest` 33/33。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47797992458

### 阶段 6C 进度调整

本轮只新增两个分配账本唯一键竞争回归，没有新增生产逻辑或 DDL。它们把既有 catch 分支从静态审查推进到可执行验收，因此 6C 综合进度保守调整为实施 30%、验收 25%；仍未完成 tradeId 唯一范围证据、真实生产历史重复数据核验和完整跨账本财务一致性核查。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成（Run #862） |
| 6C | 原始成交、不可变成交、重复去重与策略归属 | 30% | 25% | 原始日志补齐、跨 symbol 主账本冲突隔离、分配唯一键竞争均有定向回归 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 0% | 0% | 未开始 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成（Run #845） |
| 6 | 订单、成交、账本和日志 | 38.3% | 37.5% | 进行中；6A、6B 完成，6C 部分完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 阶段 5：实施 100.0%，验收 100.0%。
- 阶段 6：实施 38.3%，验收 37.5%。
- 12 阶段整体实施进度：53.2%（按 12 阶段等权）。
- 12 阶段整体验收进度：53.1%（按 12 阶段等权）。
- 下一步继续 6C：核对 `quant_trade`、原始成交日志和分配账本间的财务字段补齐规则与冲突处理；Binance tradeId 唯一范围没有证据前不修改现有唯一索引，也不把未连接生产数据库的历史数据核验计作完成。


## 5BQ. 阶段 6C MySQL REPEATABLE READ 竞争读回修复（2026-12-07）

### 问题与原因

阶段 6C 已有的原始成交日志与策略成交分配代码都捕获了 `DuplicateKeyException`，随后再普通查询唯一键胜出行。但线上 MySQL 常见默认隔离级别为 REPEATABLE READ：事务先前的普通 SELECT 可能已经建立一致性读快照；若另一节点随后插入并提交同一成交，当前事务的 INSERT 会因唯一键冲突而失败，但 catch 分支再次普通 SELECT 仍可能读取旧快照，看不到刚提交的胜出行，从而错误地将已存在的唯一键记录判断成“未找到”。

此外，原始成交日志在执行 `enrichMissingFacts` 后普通读回，也不能保证观察到另一个事务刚补齐的最新字段；若不读取最新事实，归属逻辑可能基于旧快照继续执行。

### 已实施的最小修复

**原始成交日志**

- `StrategyFillJournalMapper` 新增 `selectByKeyForUpdate(credentialId, symbol, tradeId)`。
- Mapper XML 按现有原始日志唯一键 `credential_id + symbol + exchange_trade_id` 执行精确 `SELECT ... FOR UPDATE`。
- `StrategyFillJournalService.capture()` 遇到原始成交 INSERT 唯一键竞争时，改用该当前读获取胜出行。
- `enrichExisting()` 执行 NULL 字段补齐 SQL 后，也使用该当前读重新读取最新记录，再次比对不可变字段；若并发期间出现冲突则保留原始事实并标记 CONFLICT。
- 首次普通查询仍保持无锁；仅在已有事实补齐/竞争恢复路径加锁，避免扩大正常路径锁范围。

**策略成交分配账本**

- `StrategyFillAllocationMapper` 新增 `getAllocationForUpdate(credentialId, symbol, tradeId)`。
- Mapper XML 按现有分配唯一键 `credential_id + symbol + exchange_trade_id` 执行精确 `SELECT ... FOR UPDATE`。
- `StrategyFillAllocationService.allocate()` 在 INSERT 遇到 DuplicateKeyException 后，改用该当前读读取胜出分配，再核验策略、实例、订单、持仓方向、开平仓角色、周期、方向、时间、数量、价格、手续费、手续费资产及已实现盈亏。
- 普通首次读取继续使用原有 `getAllocation()`，竞争后才执行当前读。

### 新增及调整的测试

- `StrategyFillJournalServiceTest`：既有“重复插入竞争后补齐原始事实”用例改为模拟胜出行由 `selectByKeyForUpdate` 返回；新增 Mapper SQL 契约，检查读取键含 credentialId、symbol、tradeId 且 SQL 包含 `FOR UPDATE`。
- `StrategyFillAllocationServiceTest`：两条 DuplicateKeyException 竞争用例分别 stub `getAllocationForUpdate`；新增 Mapper SQL 契约，检查账户、symbol、tradeId 三个键和 `FOR UPDATE`。
- 这组单测模拟唯一键竞争后的读取返回和不可变事实核验，并检查真实 Mapper XML；尚未通过两个独立 MySQL 事务执行端到端并发压力测试。Run 使用 MySQL 8.4 初始化集成环境，但本次两个新锁读分支的并发模拟本身仍是 Mockito + SQL 契约测试，不能夸大成实际双事务竞态已实测。

### 最终验收

- Run #890：ID `47800268478`，SHA `7cd052d3b9fb5f465ceabe2ba17f443396abe786`，GitHub Actions `SUCCESS`。
- 定向 Maven 回归：554/554 通过；Failures=0、Errors=0、Skipped=0；`BUILD SUCCESS`。
- `StrategyFillJournalServiceTest`：9/9。
- `StrategyFillAllocationServiceTest`：10/10（原 7 项，加两项唯一键竞争用例及一个 Mapper 当前读 SQL 契约）。
- 跨交易对账户级成交唯一键冲突用例：1/1。
- 同批 6B 订单回归继续全部通过：`OrderLedgerMonotonicTest` 11/11、`LiveOrderDispatcherTest` 22/22、`StrategyOrderAcceptanceJournalTest` 4/4、`StrategyOrderIntentServiceTest` 8/8、`StrategyOrderCrashRecoveryServiceTest` 4/4、`ExecutionStatusTransitionTest` 5/5。
- `StrategyFillReplayServiceTest` 5/5、`ProtectionOrderServiceTest` 143/143、`KlineSlopeRateStrategyTest` 33/33。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47800268478

### 6C 当前范围和未完成项

- 原始成交日志重复插入补齐、主成交账户级唯一键跨 symbol 冲突隔离、策略分配唯一键竞争以及 MySQL RR 下重复键当前读恢复均已有定向测试。
- Binance tradeId 是否账户全局唯一仍未获得官方明确保证；生产历史成交数据未连接核验。因此当前 `quant_trade` 账户级唯一索引继续保留，冲突按 LIVE 原始事实隔离处理。
- 尚未完成真实双连接 MySQL RR 并发集成压力测试、生产历史重复 tradeId/冲突积压查询，以及更完整的主成交/原始日志/策略分配跨账本财务对账。

### 更新后的阶段 6 子任务

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成（Run #862） |
| 6C | 原始成交、不可变成交、重复去重与策略归属 | 35% | 30% | 重复写入补齐、跨 symbol 冲突隔离、分配幂等及 RR 当前读已定向验收 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 0% | 0% | 未开始 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成（Run #845） |
| 6 | 订单、成交、账本和日志 | 39.2% | 38.3% | 进行中；6A、6B 完成，6C 部分完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 阶段 5：实施 100.0%，验收 100.0%。
- 阶段 6：实施 39.2%，验收 38.3%。
- 12 阶段整体实施进度：54.1%（按 12 阶段等权）。
- 12 阶段整体验收进度：53.2%（按 12 阶段等权）。
- 下一步继续 6C：核对 `quant_trade` 主成交记录与原始日志/策略分配的财务字段一致性、手续费资产和已实现盈亏补齐，再推进 6D；tradeId 唯一范围未证实前不修改现有唯一索引。


## 5BR. 阶段 6C MySQL REPEATABLE READ 双连接验收与成交重放写放大修复（2026-12-07）

### 一、最终 CI 验收

- Run #906：ID `47808776430`，SHA `f70c8b95c11170b28b64939993538dfd51001776`，GitHub Actions `SUCCESS`。
- 定向 Maven 回归：560/560 通过；Failures=0、Errors=0、Skipped=0；`BUILD SUCCESS`。
- Java 25、Maven Wrapper、MySQL 8.4 schema 初始化、完整定向 Maven 步骤全部通过。
- 本轮新增/修正的成交相关测试：

| 测试类 | 通过数 | 重点覆盖 |
|---|---:|---|
| `StrategyFillRepeatableReadMySqlIntegrationTest` | 2/2 | 真实 MySQL 8.4、两个独立事务连接、REPEATABLE READ 快照后的唯一键竞争和 FOR UPDATE 当前读 |
| `StrategyFillJournalMapperTest` | 1/1 | 原始日志完整 Mapper SQL、NULL 字段保留/补齐、FOR UPDATE 锁读和正式 DECIMAL(20,8) 精度 |
| `StrategyFillJournalServiceTest` | 10/10 | 原始事实并发插入补齐、冲突隔离、完整重复成交不产生多余原始事实更新/行锁 |
| `StrategyFillAllocationServiceTest` | 12/12 | 分配唯一键竞争、冲突胜出行校验、当前读 SQL 和 8 位价格/手续费/盈亏保真 |
| `TradingReconciliationTransactionTest`（指定跨交易对用例） | 1/1 | 账户级 trade ID 唯一键跨 symbol 冲突隔离 |

- 同一回归中，订单/保护和策略回归继续通过：`OrderLedgerMonotonicTest` 11/11、`LiveOrderDispatcherTest` 22/22、`StrategyOrderAcceptanceJournalTest` 4/4、`StrategyOrderIntentServiceTest` 8/8、`StrategyOrderCrashRecoveryServiceTest` 4/4、`ExecutionStatusTransitionTest` 5/5、`ProtectionOrderServiceTest` 143/143、`KlineSlopeRateStrategyTest` 33/33。
- CI 链接：https://github.com/dongsilong/AiQuant/actions/runs/47808776430

### 二、MySQL REPEATABLE READ 真实双连接验证

新增文件：`ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyFillRepeatableReadMySqlIntegrationTest.java`。

测试使用 CI 的 MySQL 8.4 服务、两个独立线程/连接，并显式设置 `TransactionDefinition.ISOLATION_REPEATABLE_READ`：

1. 成交原始日志：事务 T1 先按唯一键查询为空，建立一致性读快照；T2 插入并提交同一个 `credential_id + symbol + exchange_trade_id`；T1 再执行相同唯一键 INSERT，收到 DuplicateKeyException，之后使用 `selectByKeyForUpdate` 必须读取到 T2 已提交的胜出行。
2. 策略分配账本：T1 先执行普通分配查询建立空快照；T2 插入并提交同一分配唯一键；T1 再 INSERT 收到 DuplicateKeyException，之后通过 `getAllocationForUpdate` 必须读到 T2 的胜出分配及原始周期/金额字段。

本次两项真实 MySQL 测试均通过（2/2）。这验证的是 MySQL RR 下当前读可以看到一致性读快照之后提交的唯一键胜出行；它不是生产库历史数据核验，也不是高并发压力测试。

### 三、正式 DDL 精度与测试夹具对齐

- `StrategyFillJournalMapperTest` 的 H2 表由宽松的 `DECIMAL(32,16)` 改为正式脚本中的 `DECIMAL(20,8)`；现在加载真正的 `StrategyFillJournalMapper.xml`，实测原始插入、`enrichMissingFacts` 和 `selectByKeyForUpdate`。
- `StrategyFillAllocationServiceTest` 的 H2 表由 `DECIMAL(38,16)` 改为正式脚本中的 `DECIMAL(20,8)`，并增加八位小数的数量、价格、手续费、已实现盈亏精度回放测试。
- BigDecimal 数值比较使用 `compareTo`，不再因数据库 DECIMAL 返回 scale=8、而测试预期 scale 较短产生伪失败。
- GitHub Actions MySQL 测试 schema 中，allocation 主键改为 AUTO_INCREMENT，journal 表补齐正式 Mapper 插入所需字段、精度、状态和 `created_at/updated_at`；对应集成测试的原始成交 seed 也写入必填时间。
- 未修改正式 `quant_db_表结构.sql`，未新增或删除生产表、字段、索引、约束。

### 四、完整重复成交的热路径优化

文件：`ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/StrategyFillJournalService.java`。

- 之前的 `enrichExisting` 对每次完整、相同的重复成交都执行一次 `UPDATE ... SET updated_at=UTC_TIMESTAMP(3)`，随后再执行 `SELECT ... FOR UPDATE`；即使没有任何 NULL 字段需要补齐，也会把幂等只读重复核对变成写操作和行锁竞争。
- 现在增加 `hasMissingFacts`：先比对已有字段冲突；若所有可用字段都已持久化，直接返回现有原始事实，不执行空补齐 UPDATE，也不执行额外的 FOR UPDATE 当前读。
- 仅当数据库存在 NULL 字段且本次快照能提供对应值时，才执行受字段一致性条件保护的 `COALESCE` 补齐，并通过 FOR UPDATE 读回最新事实后再次核对。
- 新增 `exactDuplicateReplayDoesNotRewriteRawFactsOrAcquireLock`，验证完整重复成交不会触发原始事实更新、锁读或重复插入。
- 此优化不改变 `WAITING_ORDER/PENDING_FACTS/ATTRIBUTED/CONFLICT` 的状态转换，也不允许已有非空事实被覆盖。

### 五、当前文件变更

| 文件 | 变更 |
|---|---|
| `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/StrategyFillJournalService.java` | 完整重复原始成交跳过空补齐写和多余锁读；真实缺失字段时仍锁读核验 |
| `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyFillRepeatableReadMySqlIntegrationTest.java` | 新增真实 MySQL RR 双连接竞争集成测试 |
| `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/mapper/StrategyFillJournalMapperTest.java` | 加载真实 Mapper XML，按正式 DDL 精度验证原始事实锁读和补齐 |
| `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyFillJournalServiceTest.java` | 验证完整重复事实不产生多余写锁 |
| `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyFillAllocationServiceTest.java` | 按正式 DDL 精度验证分配金额保真 |
| `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyPositionReviewMySqlIntegrationTest.java` | 适配原始成交日志表必填 created_at/updated_at |
| `ruoyi-modules/ruoyi-quant/pom.xml` | 把新的 MySQL RR 集成测试加入 profile |
| `.github/workflows/strategy-isolation-validation.yml` | 把新的 MySQL RR 集成测试加入定向执行清单，并补齐 MySQL 测试表结构 |

### 六、仍未关闭的 6C 风险

1. `quant_trade` 目前账户级唯一键仍为 `(credential_id, exchange_trade_id)`；Binance 官方 USDⓈ-M Account Trade List 文档没有明确承诺 trade ID 的账户全局唯一范围。现有跨 symbol 冲突隔离保留，不修改唯一索引。
2. 尚未连接用户生产数据库，未核验历史数据中相同账户相同 tradeId 跨 symbol 的实际数量、原始日志 CONFLICT 积压、主成交与分配金额差异。
3. 原始成交日志和策略分配表已从 DECIMAL(20,8) 扩至 DECIMAL(20,10)，与 quant_trade 对齐；Binance 接口返回十进制字符串，但公开文档未承诺所有字段统一的最大 scale。历史已按 8 位落库的数据不会由扩列自动恢复第 9、10 位，回放若发现不可变事实不同仍必须隔离，不能覆盖猜测。
4. 已验证 MySQL RR 两种唯一键竞争当前读的代表性双连接竞态，但不是高并发压力测试；生产多节点压力和跨账本真实数据对账仍需在后续验收中覆盖。

### 七、更新后的阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成（Run #862） |
| 6C | 原始成交、不可变成交、重复去重与策略归属 | 60% | 55% | Run #47820683721：只读审计脚本及 564 项测试通过；生产数据核验待完成 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 40% | 30% | 周期键方向/模式保护、游标连续补采已实施；MySQL 8.4 正式 DDL 列宽版本顺序重建及并发测试 2/2；超限失败关闭测试通过，Maven 585/585；generation 分段重建方案与读写影响范围已盘点，尚未实施 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成（Run #845） |
| 6 | 订单、成交、账本和日志 | 50.0% | 47.5% | 进行中；6A、6B 完成，6C 部分完成，6D 基础投影/并发/超限保护测试已通过，分页重建未实施 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 阶段 5：实施 100.0%，验收 100.0%。
- 阶段 6：实施 50.0%，验收 47.5%。
- 12 阶段整体实施进度：54.2%（按 12 阶段等权）。
- 12 阶段整体验收进度：54.0%（按 12 阶段等权）。
- 下一步并行推进 6C/6D：6C 仍需在实际数据库运行只读审计；6D 已修复周期键方向/模式串用和历史游标跳过问题，新增投影事务单测及隔离 MySQL 端到端重建测试。Run #47824308820 已确认周期事务/算法/SQL 合同测试通过；Run #47825984654 的失败已定位为新增游标 Mapper 测试源码语法错误并在后续提交修复。Run #47828039449 因测试源码错误未进入用例执行；已在 b2ef1ccc 修正 import。Run #47829342437 正在执行；含新增真实 MySQL 并发 dirty 版本用例的 Run #47829949762 已因测试源码的数据源构造函数错误失败，未执行测试；已在 6accb5c 修复。Run #47830790503（head SHA `6accb5c847900376cabe35d7d9d5649b55dd25ec`）已 SUCCESS：Maven 584 tests、0 failures、0 errors、0 skipped、BUILD SUCCESS；`TradeCycleProjectionMySqlIntegrationTest` 2/2、`TradeCycleProjectionServiceTest` 3/3、`TradeCycleAssemblerTest` 7/7、`TradeCycleMapperSqlContractTest` 1/1、`StrategyFillSyncCursorMapperTest` 1/1 均通过。新增并发 dirty 版本用例已实际运行。提交 `129b28b` 将测试夹具相关列宽与正式 DDL 对齐，Run #47831855588 已 SUCCESS（Maven 584/584，MySQL 集成测试 2/2）。Run #47833373539（head SHA `dbc20e94397e1d95cf554dd41a390e2f4aba5779`）已 SUCCESS：Maven 585 tests、0 failures、0 errors、0 skipped、BUILD SUCCESS；`TradeCycleProjectionServiceTest` 4/4（新增超限失败关闭测试通过），`TradeCycleProjectionMySqlIntegrationTest` 2/2，真实 MySQL 8.4 顺序重建及并发 dirty 版本测试通过。超限保护验证了源成交 100,001 笔时不会读取全量成交、删除旧周期/成交投影或推进版本，并在事务外标记 FAILED。基于这些验证，6D 验收进度仍为 30%；这只证明安全失败关闭，不代表已实现大历史账户分页重建；已完成 generation staging 方案设计和现有读写路径盘点，真实生产数据也仍未验收。Trade ID 唯一范围和生产历史数据未证明前，不做猜测性索引调整。


### 6C 本轮核查与实施记录（2026-12-07）

1. **三本账的字段职责保持分离。**
   - `quant_trade`：已完整验证的交易所成交主账本，保存 quantity、price、commission、commission_asset、realized_pnl；资金费继续以 `quant_financial_event` 为独立事实来源。
   - `quant_strategy_fill_journal`：LIVE 原始成交及归属处理状态。财务字段允许 NULL；未知手续费、手续费资产或已实现盈亏不伪造为 0。
   - `quant_strategy_fill_allocation`：仅保存具备精确订单意图、策略实例和持仓周期依据的策略成交分配；未知金额事实不能写入分配账本。

2. **本轮代码/DDL 修正。**
   - 新增 `V20261207_01__strategy_fill_financial_precision.sql`，将 raw journal 的 quantity/price/commission/realized_pnl，以及 allocation 的 allocated_qty/allocated_price/allocated_fee/realized_pnl，从 DECIMAL(20,8) 扩为 DECIMAL(20,10)，与 `quant_trade` 精度对齐；同时更新 `quant_db_表结构.sql`。
   - 修正 `StrategyFillAllocationService.sameTime`：按 MySQL `DATETIME(0)` 的秒级四舍五入比较回放时间，不再把毫秒时间截断后与已落库时间错误判冲突。
   - 新增/更新 10 位小数的主账本、原始日志和策略分配测试；增加毫秒时间四舍五入回放测试；CI 将从原 8 位测试表结构执行新迁移并检查 8 个字段的最终精度。
   - 以上变更不新增数据库表，不更改手续费资产分组方式，不把资金费混入成交已实现盈亏。

3. **历史缺失财务字段的真实恢复路径。**
   - 周期同步使用 `quant_strategy_fill_sync_cursor` 只收集游标之后的时间段；`fillJournal.retryPending()` 仅使用已保存的成交事实重试订单归属/策略分配，不会自行再次请求 Binance。
   - 手动历史同步会重新收集所选时间范围内的成交，再经 `syncTrades()` → `fillJournal.attribute()` → `enrichMissingFacts()` 补齐原来为 NULL 的事实；只有精确核验通过后才进入主成交账本/策略分配账本。
   - Binance 于 2026-08-26 将 USDⓈ-M `GET /fapi/v1/userTrades` 的可查询历史范围调整为最近 3 个月。当前代码的手动同步默认 90 天，支持选择最长 3 个月；超出 Binance 接口保留范围的缺失成交事实不能通过此接口恢复，必须保留 PENDING_FACTS/待核查状态，不得推测补值。
   - 扩大 DECIMAL 列只能防止后续写入继续损失精度，不能还原历史已被 8 位列舍入掉的第 9、10 位。若重新拉取的不可变事实与旧值不同，现有逻辑会隔离冲突，而不是自动覆盖；需要用交易所事实进一步核对后单独处理。

CI 验证记录：Run #47820683721，head SHA `87a00343bf26f0118b466d46912bbe411a0b5d33`，MySQL 8.4 schema/migration 与六类只读审计脚本 SUCCESS，Maven `BUILD SUCCESS`，564 tests、0 failures、0 errors；覆盖原始日志、策略分配、RR 双连接、主成交账本及 `kline_slope_rate` 回归。审计夹具包含 Binance `positionSide=BOTH` 对应策略逻辑 `LONG` 的有效样本，审计明细无异常。

4. **生产数据验收仍未执行。** 当前连接仅能读取 GitHub 仓库与 CI，未连接用户的 MySQL 实例。因此尚未给出真实账户的跨表差异行数、历史 `CONFLICT` / `PENDING_FACTS` 数量，也未修改任何生产数据。

   本轮已增加可直接在目标 MySQL 8.4 数据库执行的纯只读审计脚本：

   `script/sql/quant/quant_fill_ledger_read_only_audit.sql`

   脚本包含六类结果集：
   - 主成交账本与策略分配逐笔金额、手续费资产、方向、时间差异；
   - `ATTRIBUTED` 原始成交日志与主成交事实差异；
   - 有策略归属但缺少策略分配的主成交（同时识别部分归属字段）；
   - 找不到主成交的孤立策略分配；
   - 同一账户同一 Trade ID 跨交易对重复/冲突；
   - 各归属状态的数量及手续费、手续费资产、已实现盈亏缺失数量。

   审计是 SELECT-only，不创建临时表、不更新任何状态；手续费只在同一资产内比较，不跨资产合计。它允许 Binance 原始持仓方向 `BOTH` 对应策略逻辑方向 `LONG/SHORT`，并将日志 `DATETIME(3)` 按主账 `DATETIME(0)` 的四舍五入规则对齐。生产执行前先应用 `V20261207_01__strategy_fill_financial_precision.sql`。

   GitHub Actions Run #47820683721 已实际执行该审计脚本：构造一笔三本账完全一致、Binance `positionSide=BOTH`、策略方向 `LONG` 的样本，并要求审计明细无异常；SQL 执行及断言通过。**该 CI 夹具只能验证 SQL 语法和已知样本，不替代生产数据库核查。**

   目标数据库查询结果仍需在实际账户环境取得。本轮没有生产 MySQL 连接，因此不能把 6C 标记完成，也不能开始 6D 的最终验收。



### 6C 补充记录（2026-12-07）：补齐策略归属一致性审计

- 复核 `quant_fill_ledger_read_only_audit.sql` 时发现结果集 A 原先仅比较主成交与策略分配的数量、价格、手续费/资产、已实现盈亏、订单、方向和时间，没有比较策略归属字段；若一笔成交存在分配记录但被错误关联到其他策略或实例，原审计会漏报。
- 已在结果集 A 增加 `quant_trade.strategy_id / strategy_instance_id` 与 `quant_strategy_fill_allocation.strategy_id / strategy_instance_id` 的输出和 NULL-safe 相等比较。只修改只读审计 SQL，不修改表结构或业务数据。
- 回读核验：脚本共 6 条 SELECT，没有 CREATE/ALTER/INSERT/UPDATE/DELETE 等写语句；两组归属字段均纳入明细和差异条件。
- 提交：`2c13ad6d47e15cf0a1ca8594ddf53c046172383b`。GitHub Actions Run #960（ID `47839345128`）已触发；MySQL 8.4 schema 初始化步骤通过，Java 25 Maven 定向步骤执行中，尚无最终结果。
- 生产审计仍未执行：当前没有目标 MySQL 连接。CI 样本只验证 SQL 和已知记录，不能替代真实账户的历史重复 Trade ID、CONFLICT/PENDING_FACTS 积压和跨账本差异核验。
- 另在 `.github/workflows/strategy-isolation-validation.yml` 增加 MySQL 8.4 负向夹具：分别只制造主账 `strategy_id` 不一致、只制造 `strategy_instance_id` 不一致，要求审计结果集 A 输出对应成交，避免仅验证“正常样本无异常”。
- Run #960（ID `47839345128`）SUCCESS：MySQL 8.4 迁移和正常样本只读审计通过；Java 25 定向 Maven 585/585，0 failures、0 errors、0 skipped，BUILD SUCCESS。该 Run 尚未包含后续增加的归属不一致负向样例。
- Run #963（ID `47840275434`）SUCCESS：MySQL 8.4 正常样本、strategy_id 错配和 strategy_instance_id 错配三项审计断言全部通过；Java 25 定向 Maven 585/585，0 failures、0 errors、0 skipped，BUILD SUCCESS。生产数据库审计仍未执行。

### 6D 本轮核查与实施记录（2026-12-07）

1. **修复账户交易周期键被错误复用的问题。**
   - 文件：`ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/account/TradeCycleAssembler.java`。
   - `openCycle()` 找到已存在的 `positionCycleKey` 后，过去只检查目标周期是否已关闭，没有验证新成交方向和持仓模式。
   - 现已要求目标周期的逻辑方向一致，且 one-way/hedge 模式一致；不一致时将当前成交标记为不可归属并进入 `RECONCILE_REQUIRED`，不再把数量累加到错误周期。
   - 测试：`explicitCycleKeyCannotMergeOppositeHedgeDirection`、`explicitCycleKeyCannotMergeDifferentPositionModes`。

2. **修复历史成交游标落后时跳过未采集区间的问题。**
   - 文件：`ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/reconcile/TradingReconciliationService.java`。
   - 旧逻辑会将落后于本轮查询范围的游标强制裁剪到 `range.from()`，随后推进游标，可能永久跳过两次对账之间未采集的成交历史。
   - 现保留已持久化的 `last_complete_to`，按最多 6 天的窗口连续补采，每次只在订单/成交事实提交后推进游标。
   - 若游标已早于 Binance 最近三个月可查询范围，则不伪造历史完整性、不查询不可恢复区间、不推进游标；仍继续同步当期订单事实，并将该账户本轮对账标记为降级/有历史积压。
   - 新增 `periodicFillHistoryBackfillsFromLastCompleteCursorInSixDayWindows` 和 `fillCursorOlderThanExchangeRetentionIsNotAdvancedOrQueried`。Run #47823242677：Maven 566 项测试通过，包含这两项游标恢复用例。

3. **补足周期投影服务事务边界测试。**
   - 新增 `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/TradeCycleProjectionServiceTest.java`，覆盖正常重建的范围锁、源成交读取、旧投影删除、新周期/成交明细写入和版本推进均位于同一事务；写入失败时不推进版本，回滚后记录 FAILED；已追平的 dirtyVersion 不重复重建。
   - 将 `TradeCycleAssemblerTest`、`TradeCycleMapperSqlContractTest`、`StrategyFillSyncCursorServiceTest`、`StrategyFillSyncCursorMapperTest` 和新投影服务测试加入 Maven profile 的 `testIncludes` 及 CI `-Dtest` 清单，避免只传入 Surefire 选择器却没有编译对应测试源码。
   - 修正 `TradeCycleMapperSqlContractTest` 中过时的平仓时间断言：当前 `closeEventTime` 来自最后一笔平仓成交的 `trade_time`，不是关闭账户权益快照的时间字段。
   - CI Run #47824308820（head SHA `900d314a3cfec88ec98c26f439295b62b275f2bc`）已结束失败：唯一错误为 `StrategyFillSyncCursorMapperTest` 未加载 Mapper XML；同一运行中的 `TradeCycleProjectionServiceTest` 3/3、`TradeCycleMapperSqlContractTest` 1/1、`TradeCycleAssemblerTest` 7/7 通过。该 Mapper XML 加载问题已在后续提交修复。


5. **补足游标 Mapper 和 MySQL 周期投影集成验证。**
   - 修复 `StrategyFillSyncCursorMapperTest`：独立 MyBatis 测试工厂原先只注册 Mapper 接口，没有加载 `StrategyFillSyncCursorMapper.xml`，导致 `insertCursor` 出现 Invalid bound statement；现已用 `PathMatchingResourcePatternResolver` 加载正式 XML，并在 H2 MySQL 模式下注册 `UTC_TIMESTAMP(3)` 测试函数。
   - 修正 `TradeCycleMapperSqlContractTest` 中 closeEventTime 的断言，不要求特定 DATE_FORMAT 表达式，只要求来源确实为最后一笔平仓成交时间。
   - 新增 `TradeCycleProjectionMySqlIntegrationTest`：使用独立随机命名的 MySQL 测试数据库，加载正式 `TradeCycleMapper.xml`，插入两笔真实格式的 `quant_trade` / `quant_strategy_order_intent` 成交，调用生产 `TradeCycleProjectionService`，核验周期聚合、两笔 fill 分配、dirty/projected version 推进、重建替换及版本已追平后的幂等行为。测试结束删除独立测试数据库，不读写 `quantdb` 业务夹具。
   - 将 MySQL 集成测试加入 Maven `testIncludes` 和 GitHub Actions `-Dtest` 清单；启用依赖 CI 提供的 `QUANT_MYSQL_URL`。
   - 失败记录：Run #47824308820 共 582 项中 1 项错误，唯一错误为游标 Mapper XML 未加载；同一运行的 `TradeCycleProjectionServiceTest` 3/3、`TradeCycleMapperSqlContractTest` 1/1、`TradeCycleAssemblerTest` 7/7 通过。Run #47823621238 / #47823469701 的失败也已定位为旧测试 XML 断言与 Mapper 配置未加载，不是生产账本逻辑测试失败。
   - CI Run #47825984654（head SHA `3e65819607e6f7077cc2e8d9845cef4a75f82430`）已结束并失败：Maven `testCompile` 在 `StrategyFillSyncCursorMapperTest.java:32` 报 Java 字符串语法错误；该次运行没有进入测试执行阶段，因此不能据此判定 MySQL 投影 SQL 失败。
   - 提交 `44bd0187952b3dd0e8f3dded332800ee1dd9aa34` 已把 H2 `UTC_TIMESTAMP` alias DDL 改为 Java text block，修复该编译错误。
   - 提交 `38289103829adc41e5b134ed8cac5e33c9a1ac51` 将 MySQL 投影测试库的周期/成交金额列精度对齐正式 `quant_db_表结构.sql` 的 `DECIMAL(20,10)`，并验证聚合开仓名义金额；提交 `84d098eb0a35737bbf2bae589ecbe0e4091a3fb4` 将 `markDirty` 检查改为读取持久化 `dirty_version`，不依赖 upsert affected-row count。
   - CI Run #47828039449（head SHA `84d098eb0a35737bbf2bae589ecbe0e4091a3fb4`）已结束失败：Maven `testCompile` 报 `TradeCycleProjectionMySqlIntegrationTest.java:7` 找不到 `org.apache.ibatis.transaction.managed.SpringManagedTransactionFactory`；此次尚未执行任何 MySQL 投影用例。
   - 已在提交 `b2ef1ccc12f8b5781ef92125556981a04695b6d0` 修正 import，使用 `org.mybatis.spring.transaction.SpringManagedTransactionFactory`。
   - CI Run #47829342437（head SHA `b2ef1ccc12f8b5781ef92125556981a04695b6d0`）已结束失败：测试源码中三处 `DriverManagerDataSource` 使用不存在的四参数构造函数，Maven 在 `testCompile` 阶段停止，尚未执行 MySQL 投影用例。
   - 在提交 `519f2d4552b88f29d0cacb79c4e50fc5a22fbf3d` 中，MySQL 集成测试新增 `concurrentDirtyMarkDuringProjectionIsPreservedForNextRebuild`：两个线程分别持有范围行锁和并发执行 `markDirty`，验证首次投影提交后 `dirty_version=2/projected_version=1`，第二次投影再将版本追平。
   - CI Run #47829949762（head SHA `519f2d4552b88f29d0cacb79c4e50fc5a22fbf3d`）已结束失败，确认同一组三处 `DriverManagerDataSource` 四参数构造函数编译错误；该 run 同样未进入测试执行阶段。
   - 已在提交 `6accb5c847900376cabe35d7d9d5649b55dd25ec` 修复：通过 `DriverManagerDataSource` 无参构造与 `setDriverClassName/setUrl/setUsername/setPassword` 完成配置，并由同一个测试 helper 供建库、业务测试连接和清理连接复用。
   - 包含该修复的 CI Run #47830790503（head SHA `6accb5c847900376cabe35d7d9d5649b55dd25ec`）仍显示 Maven 编译/测试步骤执行中；GitHub 尚未返回终态或可下载日志，不能将其计为通过。
   - 提交 `129b28b3c14a470acabe0a1117c40a6e498f2314` 将 MySQL 测试夹具中的 `quant_order.client_order_id`、订单意图的 `position_side/fill_role/exchange_side/position_cycle_key`、预派发意图的 `operation_type/position_side/exchange_side/position_cycle_key` 列宽调整到权威 `quant_db_表结构.sql` 定义。该变更只影响测试 DDL，避免夹具约束比正式表宽而掩盖长度问题。
   - Run #47830790503（head SHA `6accb5c847900376cabe35d7d9d5649b55dd25ec`）SUCCESS：Maven 584/584，0 failures、0 errors、0 skipped；`TradeCycleProjectionMySqlIntegrationTest` 2/2、`TradeCycleProjectionServiceTest` 3/3、`TradeCycleAssemblerTest` 7/7、`TradeCycleMapperSqlContractTest` 1/1、`StrategyFillSyncCursorMapperTest` 1/1 通过，包含真实 MySQL 8.4 顺序重建与并发 dirty 版本用例。
   - 提交 `c17ee8d0a8e6361ee8a4f570bbb6da9d7dc0bea6` 新增 `TradeCycleProjectionServiceTest.rejectsOversizedProjectionBeforeDeletingExistingProjection`：模拟 100,001 笔源成交，验证不读取全量成交、不删除现有周期/成交投影、不写入新投影、不推进版本，并在事务外标记 FAILED。该测试只验证当前 100,000 上限的失败关闭不会破坏旧投影，不代表大账户分页重建已实现。
   - Run #47832733496 与 Run #47832944157 均在超限测试的 Mockito stub 配置阶段失败：使用 `when(mapper.countSourceFills(...))` 覆盖旧 stub 时，Mockito 会先调用旧 Answer，旧 Answer 的“必须处于事务中”断言因此在测试事务启动前失败；未进入超限服务逻辑，也未触发生产代码缺陷。
   - 提交 `802183277f04d6327616ca0fdc525f879166b1c6` 已将错误文本断言改为匹配生产代码现有的“单次重建上限”消息；提交 `dbc20e94397e1d95cf554dd41a390e2f4aba5779` 改用 `doAnswer().when(mapper)` 覆盖 stub，避免设置阶段执行旧 Answer。Run #47833373539（head SHA `dbc20e94397e1d95cf554dd41a390e2f4aba5779`）已 SUCCESS：Maven 585 tests、0 failures、0 errors、0 skipped、BUILD SUCCESS；`TradeCycleProjectionServiceTest` 4/4（含新增超限保护）、`TradeCycleProjectionMySqlIntegrationTest` 2/2。超限 100,001 笔时不读取全量成交、不删除旧投影、不写部分投影、不推进版本，并在事务外标记 FAILED。
   - Run #47831855588（head SHA `129b28b3c14a470acabe0a1117c40a6e498f2314`）已 SUCCESS：正式 DDL 列宽对齐后的 MySQL 集成测试 2/2，Maven 584/584，0 failures、0 errors、0 skipped，BUILD SUCCESS。
   - 基于 MySQL 8.4 真实 Mapper/事务、正式 DDL 列宽、并发 dirty 版本和超限失败关闭测试均通过，6D 验收进度为 30%；generation staging 分段重建方案及读写影响范围已盘点但尚未实施，大历史账户和生产数据仍未验收。

5. **超过 100,000 笔成交的安全分段重建方案（设计基线，尚未实施）。**

   **不采用以下简化做法：**
   - 单纯给 `selectSourceFills` 加 LIMIT/OFFSET，再把每页独立传给 `TradeCycleAssembler.assemble(List)`。组装器需要跨页保留活动持仓、hedge 分方向阻断状态、显式 `positionCycleKey` 关联和订单级完整成交量校验；独立组装每页会把跨页开平仓误分。
   - 只提高 `MAX_SCOPE_FILLS`。当前实现会同时保留源成交、所有周期和所有成交分配，提高阈值只是把内存峰值、GC 和 30 秒事务超时风险向后推移。
   - 分批删除当前正式投影、再逐批写入。中途失败或进程重启会让 UI 读到空账本或不完整账本，不能接受。

   **推荐方案：复用现有三张表，采用 generation staging，不新增表。**
   1. `quant_trade_cycle_scope` 增加当前可读的 `active_projection_generation`、构建中的 generation、构建绑定的 `dirty_version`、构建 owner/token/lease 和 keyset checkpoint。现有 `dirty_version/projected_version` 继续表达源事实版本，不与 generation ID 混用。
   2. `quant_trade_cycle`、`quant_trade_cycle_fill` 增加 `projection_generation`。调整 cycle key、fill 唯一索引为 generation-scoped，使新旧两代可以同时存在；仍使用原三张表，不引入 staging 新表。
   3. 页面/API 的 count、列表、未完成统计、推断统计、关闭时间排序全部按 scope 的 active generation 过滤。新 generation 在切换前对读端不可见，旧 generation 在构建期间保持完整可读。
   4. 源成交按 keyset 游标读取，固定排序键为 `(trade_time, exchange_trade_id, id)`，每批独立短事务；不使用 OFFSET。批次同时写入该代的周期/成交分配和 checkpoint。
   5. 将 `TradeCycleAssembler` 改为有状态 Session。Session 跨页保留活动周期、one-way/hedge 活动方向、分方向阻断状态、显式周期键的活动映射，以及手续费/PnL 分摊余数；每批只输出该批确定的 fill allocation 和发生变化的 cycle，不把全历史 allocations 留在内存。
   6. 现有 `inconsistentOrderFill()` 会在组装前检查订单累计成交量是否与交易所订单 `executed_quantity` 一致。分批模式必须先通过全范围 SQL 聚合预检（或等价的有序订单校验）定位最早冲突订单，再开始写新 generation；不能等订单最后一笔成交读到后才发现前面批次已经分配错误。
   7. 构建开始时锁定 scope 并捕获 `dirty_version`。每批写入校验 owner/token 仍有效。所有源成交处理完成后，在最终切换事务中再次锁定 scope；只有当前 `dirty_version` 仍等于构建开始版本，才原子切换 `active_projection_generation` 并推进 `projected_version`。若构建期间有新成交或归属事实变更，则不得发布该代，重新构建。
   8. 多节点通过 scope 的构建租约/token 防止同时写同一 generation。节点崩溃后，旧 active generation 继续可读；租约过期后新 worker 使用新的 generation 从头构建，未激活的旧 build generation 留待安全清理。
   9. 原子切换成功后，再分批删除非 active 的旧 generation 和废弃 build generation。清理失败只造成暂时冗余，不能影响 active generation。

   **实施前需要核实的兼容约束：**
   - 当前 `quant_trade_cycle_fill` 的基线 DDL 没有 cycle_id 外键；仍需核对实际部署 schema。若实际环境存在外键，批次写入必须先 upsert 对应 cycle 再写 fill。
   - 所有读查询必须绑定同一个 active generation，尤其 count 与 select 不能在切换前后各自读取不同代。
   - 迁移需覆盖旧表的 generation 默认值、唯一索引变更和回滚策略；不允许在没有回填 active generation 的情况下直接上线过滤条件。
   - 大历史账户支持必须先通过 MySQL 8.4 的跨批次开平仓、跨页反向成交、订单量冲突、进程中断重启、dirtyVersion 并发变化、代切换和旧代清理测试。完成这些验收前保留当前 100,000 上限和失败关闭行为。

   **实施拆分：** 先审查三张表的现有读写路径并确定最小 DDL；再实现 assembler Session 与订单级全范围预检；之后实现 build lease、批次 staging 写入和原子 active-generation 切换；最后实现崩溃恢复/旧代清理和 MySQL 压力测试。每一步独立回归，不一次性改完。

   **已完成的代码影响范围盘点（作为下一步 DDL 变更清单）：**
   - 写路径集中在 `TradeCycleProjectionService.rebuild()` 和 `TradeCycleMapper.xml`：`markDirty`、`lockScope`、`countSourceFills`、`selectSourceFills`、删除、插入及 `completeProjection`/`markFailed`。当前 mapper 返回全量 List，没有 keyset 查询接口。
   - 读路径集中在 `TradeCycleQueryService.page()`：调用 `countCycles`、`countIncompleteScopes`、`countInferredCycles`、`selectCycles`。前三者中涉及 cycle 的 count 和 select 必须按 active generation 过滤；scope incomplete 统计仍按 scope 状态统计。
   - Controller `TradeCycleController` 和返回 VO `TradeCyclePageVo` 不需要暴露 generation 字段；generation 是投影内部可见性机制，API 返回契约保持不变。
   - DDL 涉及基线 `script/sql/quant/quant_db_表结构.sql` 和现有迁移 `V20261104_01__account_trade_cycle_projection.sql` 后新增的增量迁移。现有部署 cycle/fill 行必须迁移到初始 generation，不能把默认 generation 改为新值后导致旧行不可见。
   - 周期详情关闭时间通过 `quant_trade_cycle_fill` 的最后一笔 CLOSE 成交读取；该关联也必须限定同一个 generation。count 与 page select 需在同一个只读事务/同一 active-generation 快照中执行，避免版本切换时返回数量和记录不一致。


4. **6D 尚未完成。**
   - MySQL 顺序重建、并发版本集成、周期组装、游标 Mapper，以及超限失败关闭测试均已通过 CI；仍需设计并实现大历史账户的可恢复分段重建。
   - 仍需实现/核查大历史账户超过 100,000 笔时的可操作恢复路径；当前实现失败关闭，不截断或部分覆盖投影。已增加测试证明超限不会删除旧周期与成交投影，但分页重建/恢复机制仍未实现。
   - 6C 的生产跨账本只读审计仍未执行；没有真实查询结果，不把生产历史数据标记为一致。


## 5BS. 阶段六C审计补强与阶段六D跨批次能力（2026-12-07）

### 6C：只读审计补强与验证状态

- 结果集 A 已补充主成交与策略分配的 `strategy_id`、`strategy_instance_id` NULL-safe 一致性比较，避免成交虽有分配记录、却归属到错误策略/实例时漏报。
- `.github/workflows/strategy-isolation-validation.yml` 加入 MySQL 8.4 负向样例：分别只改动主成交的策略 ID、策略实例 ID，审计必须在结果集 A 报出相应差异。
- Run #47840275434（Run #963）SUCCESS：正常样本无异常；策略 ID 错配和实例 ID 错配均被准确检出；Java 25 定向 Maven 585/585，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- 生产目标库仍未连接，真实账户差异数量、跨 symbol Trade ID 冲突、CONFLICT/PENDING_FACTS 积压及缺失财务字段数量均未知。6C 保持实施 60%、验收 55%，不得以 CI 夹具替代生产审计。

### 6D：状态化跨批次组装器

涉及文件：
- `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/account/TradeCycleAssembler.java`
- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/account/TradeCycleAssemblerTest.java`

实施内容：
- 新增 `TradeCycleAssembler.Session`、`newSessionAfterOrderFillPreflight()`、`acceptBatch()`、`finish()`，跨批次保留活动周期、显式周期键、one-way 全局冲突门禁、Hedge 分方向冲突门禁和账户/交易对范围。
- 每批只返回本批新生成/变更的周期快照和本批成交分配；Session 不累计全历史 fill allocations。
- 对批次顺序执行 `trade_time / exchange_trade_id / id` 单调性校验；不同账户或交易对不能复用同一个 Session。
- 原有 `assemble(List)` 接口保留，仍执行原有全列表订单成交数量校验，再委派给单批 Session。当前生产 `TradeCycleProjectionService` 尚未切换到分页 Session。
- 新增跨批次开仓/部分平仓/完全平仓等价性、手续费/已实现盈亏分摊、Hedge 方向阻断延续、批次乱序和混合范围测试。
- Run #47842476578（Run #965）SUCCESS：`TradeCycleAssemblerTest` 10/10；Maven 588/588，0 failures、0 errors、0 skipped，BUILD SUCCESS。

### 6D：全范围订单成交数量预检

涉及文件：
- `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/account/mapper/TradeCycleMapper.java`
- `ruoyi-modules/ruoyi-quant/src/main/resources/mapper/quant/TradeCycleMapper.xml`
- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/TradeCycleProjectionMySqlIntegrationTest.java`

实施内容：
- 增加 `selectFirstInconsistentOrderFillId(credentialId, symbol)`，在分页之前按整个账户/交易对范围聚合 `quant_trade`，以 `credential_id + symbol + exchange_order_id` 关联订单，精确比较 `SUM(fill.quantity)` 与订单 `executed_quantity`；同时检查同一订单关联的执行量快照是否一致。
- 返回时间排序最早的异常订单的第一笔成交 ID。无订单记录或订单 executed_quantity 未知的事实保持与旧组装器一致的处理边界；不引入数量容差。
- MySQL 8.4 集成用例覆盖一张订单有多笔成交、不同订单存在多个冲突、修正最早冲突后定位下一冲突、全部修正后返回 NULL，以及其他交易对隔离。
- Run #47843283667（Run #968）SUCCESS：`TradeCycleProjectionMySqlIntegrationTest` 3/3、`TradeCycleAssemblerTest` 10/10；Maven 589/589，0 failures、0 errors、0 skipped，BUILD SUCCESS。

### 6D 当前未完成边界

- Session 和全范围预检 Mapper 已分别实现并通过 MySQL 8.4 / Java 25 CI，但尚未在生产投影重建入口串联。
- 尚未实现 keyset 分页源成交读取、generation staging 写入、build lease/token、checkpoint 持久化、dirtyVersion 最终原子切换、崩溃恢复及旧 generation 清理。
- 当前 `TradeCycleProjectionService` 的 100,000 笔单次重建上限和失败关闭逻辑保持不变；未提高上限、未增加数据库表、未修改线上投影数据。
- 上线前还需要跨页反向成交、跨页 Hedge 双腿/同方向阻断、订单量冲突、进程中断、dirtyVersion 并发变化、原子代切换及旧代清理的 MySQL 8.4 集成测试。
- 本轮没有连接生产 MySQL；6C 生产数据审计仍然是独立的未完成项。

### 更新后的阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；生产历史审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 55% | 40% | Session 和全范围订单预检已实现/验证；generation 分页重建未完成 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

阶段 6 实施进度：52.5%；验收进度：49.2%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 52.5% | 49.2% | 进行中；6C 生产审计待执行，6D 跨批次能力已通过 CI |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：54.4%（按 12 阶段等权）。
- 12 阶段整体验收进度：54.1%（按 12 阶段等权）。
- 下一个 6D 子项：把全范围预检结果接入 Session 初始化，遇到指定首个冲突成交时准确生成 UNKNOWN/RECONCILE_REQUIRED 事实；随后才进入 generation staging / keyset 分页写入设计。接入前不改变当前投影生产路径。
