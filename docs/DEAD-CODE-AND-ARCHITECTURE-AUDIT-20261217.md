# 死代码与架构冗余静态审计记录（2026-12-17）

> 状态：审计发现归档（未执行删除、未修改业务代码）。
>
> 重要限制：原始扫描报告未记录扫描时的 Git HEAD、完整文件路径清单、逐项命令输出及数据库快照时间。因此本文件归档的是审计结论与待复核项，不将其冒充为可在当前 HEAD 上直接执行的删除清单。

## 1. 扫描范围与方法（原报告声明）

- 326 个 Java 文件全量交叉引用。
- XML Mapper 引用核查。
- 全仓库检索。
- DB 表/数据佐证。
- 配置核对。
- 只读静态引用分析；原报告声明未修改代码。

判定边界：单模块零 Java 引用不等于死代码。Spring 组件扫描、HTTP 路由、定时任务、条件装配组件、Mapper XML、反射和 SPI 均可能构成有效入口。

## 2. A 类：候选确认死代码（7 项，删除前仍需当前 HEAD 复核）

1. `credential/domain/QuantCredentialUser` 与 `credential/mapper/QuantCredentialUserMapper`：原报告称两者仅互相引用，数据库不存在 `quant_credential_user` 表。
2. `execution/ConfirmedCloseExecution`：原报告称 Java 与 XML 零引用。
3. `account/domain/vo/AccountPositionCycleFill`、`QuantAccountSnapshotVo`：原报告称零引用。
4. `execution/StrategyPositionReconciliation`：原报告称零引用，职责由 `TradingReconciliationService` 承担。
5. `runtime/IndicatorCalculator`：原报告称生产源码零引用，仅测试引用。
6. `RestRequestScheduler.acquire(Kind)`、`acquire(Kind,int)`：原报告称调用方仅使用三参数版本。
7. `StrategyRuntimeExtensionCoordinator.ensureRuntime(4参)`：原报告称 Deprecated、无调用方且方法体抛异常。

删除门槛：补齐完整路径；当前分支 Java/XML/配置/反射/SPI/测试/资源文件检索；确认无外部兼容契约；逐项删除并验证编译及相关测试。

## 3. B 类：生产不可达或未接线候选（4 项）

8. `execution/StrategyFillReplayService`：原报告称 `replay()` 无生产调用方，仅测试调用。需确认是否为运维恢复入口。
9. `execution/StrategyPositionReviewExecutionService`：原报告称 Controller 注入的是 `StrategyPositionReviewService`，执行服务未接线。优先判断是否应补齐审查执行流程，不得直接删除。
10. `strategy/realtimekline/RealtimeKlineMomentumStrategy`：原报告称 DB 中无对应 plugin_code 实例。需检查策略注册、管理端创建入口、配置及插件预置能力。
11. PAPER 模拟盘链路：原报告称相关配置关闭、`quant_paper_account` 无数据，部分代码为迁移兼容保留。不能仅凭当前关闭或零行数据判定废弃；须核查产品决策、历史数据兼容、枚举/状态转换、恢复与通知链路。

## 4. C 类：架构重复与资源竞争审计项（3 项，不属于直接删除清单）

12. DualHedge 与公共 Runtime 生命周期职责可能重叠。目标边界应为：策略保留自身信号、决策、参数与专属状态机；公共层统一执行下单、成交关联、保护单执行、通知、日志及通用恢复机制。不得将双腿状态机和策略决策抽入公共层，也不得让策略复制公共交易执行能力。原报告中“缺通知、缺止盈、缺阶梯、TESTNET 轮次卡死”属于待独立验证的缺陷，不能直接归因于重复 Runtime。
13. `QuantTradeNotificationService` 方法重载膨胀：原报告称 26 个 public notify 方法、其中 notifyClose 系 19 个。收敛前必须保持通知业务语义：一次开仓仅一次系统通知和邮件；一次平仓（可包含多次成交）仅一次系统通知和邮件。
14. 持仓刷新/心跳/事件/缓存审计/恢复循环并存。须按调用接口、交易对、刷新范围、调度频率及 REST 权重核算实际重复请求；不得仅凭任务数量合并不同职责。

## 5. D 类：仓库卫生与 DB 一致性

- `graphify-out/`：原报告称 758 个文件未被 `.gitignore` 覆盖；需确认是否为受版本控制文件及工具工作流产物后再处理。
- `llms-full.txt`、`A股横盘放量筛选结果.csv`、`行情获取失败股票.csv`：原报告认为与量化系统无关，删除前检查用途与跟踪状态。
- `ruoyi-admin/src/test` 下 6 个 `BinanceXxxCheckMain` 调试类：检查是否为未提交文件及是否仍用于诊断。
- DB 缺少 `quant_strategy_fill_event`：原报告认为前端 `ladderMaximumReturnRate` 数据源可能落空。该项是数据链路/Schema 一致性问题，不是直接删除代码的理由。优先追踪现有表写入与查询，遵循复用现有表的原则。

## 6. 后续处理顺序

1. 在当前目标分支记录准确 HEAD，并重跑 A 类逐项引用核查；满足门槛后再删除。
2. 对 B 类逐项作“删除 / 保留兼容 / 补齐接线”的产品与技术判定。
3. 对 C 类绘制职责矩阵和调用链，先消除重复执行能力，再考虑接口收敛和调度合并。
4. 对 D 类逐项确认用途；数据库问题单独追踪。
5. 每个变更批次执行编译、相关测试、架构检查；未执行的检查不得标记为通过。

## 7. 版本与证据完整性

- 归档日期：2026-12-17。
- 目标分支：`refactor/strategy-isolation-kline-20261205`。
- 归档时可见分支 HEAD：`f530b705c5b826138ddc03dfd3ee7f8987b7c360`。
- 原始静态扫描的准确 HEAD：未提供，待补。
- 原始 DB 快照时间及环境：未提供，待补。
- 原始逐项文件路径、检索命令和输出：未提供，待补。
- 本次归档：只新增本审计记录，不执行任何业务代码删除。

注意：归档时目标分支已有 2026-12-17 的后续提交，包括 PAPER 交易通知事件事实记录服务等变更。因此原报告关于 PAPER 链路的结论必须在当前 HEAD 重新核查，不能直接作为删除依据。


## 8. 当前分支首轮复核补充（归档提交后）

复核基线：归档提交 `1fde1b5a7e2120406f5c87941ce6a61746cd36f8`。已通过该提交对应 Git tree 确认下列源文件和测试文件路径，并抽查文件内容。

### 已发现的原报告遗漏

- `ConfirmedCloseExecution` 有 `ConfirmedCloseExecutionTest`，覆盖 PAPER_SETTLEMENT、EXCHANGE_ORDER_FILL、EXTERNAL_POSITION_SNAPSHOT 及非法事实组合。生产源码零引用不等于其不承载重要事实模型；删除前必须确认是否已有等价的平仓事实类型和校验。
- `StrategyPositionReconciliation` 有 `@Tag("dev")` 测试，验证成交历史完整性、无未归属手工成交、同一快照水位及 LONG/SHORT 数量一致性。该类是 fail-closed 安全门禁语义；即使最终由 `TradingReconciliationService` 替代，也必须先证明这些约束在替代实现中仍被执行并有测试覆盖。
- `RestRequestSchedulerTest` 不仅调用单参数 `acquire(Kind)`，也调用双参数 `acquire(Kind,int)`，并在多处覆盖这些入口。因此原报告“所有调用方只使用三参数版”的表述不适用于全仓（至少测试源码有调用）。若生产源码确实不使用，可以考虑删除兼容重载，但必须同步调整或保留等价测试，不能将测试引用漏算。
- `StrategyRuntimeExtensionCoordinator` 的 Deprecated 四参数入口方法体直接抛出异常；当前抽查到的测试主要使用其他参数数量的有效入口，尚未发现测试依赖该 Deprecated 方法。仍需全仓精确搜索方法签名，避免仅按方法名搜索造成重载误判。

### 当前处置状态

- 上述项目尚未删除。
- 已确认 A 类不能统一标记为“零风险直接删除”。
- 下一步必须完成当前分支的生产源码、测试、XML Mapper、配置、反射/SPI 全量引用核查，并核对替代实现；完成前不提交删除变更。


## 9. 第二轮复核：当前分支基线与安全语义（2026-12-17）

当前目标分支 HEAD：`40e239a1d765c97700c1974ca12f64da7834230a`（归档文档补充提交）。

### 9.1 当前树文件数量核对

从该 HEAD 对应 Git tree 统计：
- 仓库全部 Java 文件：1,346。
- `ruoyi-modules/ruoyi-quant/src/main`：331 个 Java 文件。
- `ruoyi-modules/ruoyi-quant/src/test`：249 个 Java 文件。
- `ruoyi-admin`：33 个 Java 文件（main 17、test 16）。

因此原扫描“326 个 Java 文件”与当前分支 quant 主源码 331 个文件接近但不相等；不能直接沿用原扫描数量作为当前 HEAD 的扫描覆盖证明。仓库总 Java 文件远多于 326，必须明确扫描口径（quant 主源码、全仓主源码或含测试）。

### 9.2 已核实的代码语义

- `RestRequestScheduler.java:40-46`：一参数和二参数重载均只是委托到三参数 `acquire(host, kind, weight)`。测试文件明确调用两个重载；所以“全仓零调用”错误。生产是否无调用仍需全量主源码引用结果证明。
- `StrategyRuntimeExtensionCoordinator.java:57-64`：四参数 `ensureRuntime` 被标记 Deprecated，方法体直接抛出异常，提示必须使用带 `RuntimeAdmission` 的入口。这是有意设置的 fail-closed 旧入口，不应仅以“方法无调用”作为删除理由；删除前需确认是否希望保留对旧调用的明确失败语义及外部扩展兼容策略。
- `ConfirmedCloseExecution.java:31-100`：该 record 不只是数据载体，还在构造器中验证账户/持仓标识、策略身份成对关系、幂等键、交易对、方向、模式、数量、价格，以及 PAPER_SETTLEMENT / EXCHANGE_ORDER_FILL / EXTERNAL_POSITION_SNAPSHOT 三种来源的互斥约束。对应测试覆盖有效与非法事实组合。若删除，必须确认这些平仓事实不变量已由生产链路的其他类型/边界校验完整承接。
- `StrategyPositionReconciliation.java:7-35`：显式实现 fail-closed 对账门禁，要求成交历史完整、无未归属手工成交、快照水位一致以及 LONG/SHORT 数量分别相等；对应测试覆盖这些条件。不能仅凭“职责被 TradingReconciliationService 取代”的描述删除，必须逐条件映射替代实现。
- `IndicatorCalculator`：当前树中仍有独立测试。生产零引用需当前 HEAD 全量检索确认；如果成立，删除类与测试前仍应检查是否作为外部 API/未来指标扩展的显式契约（当前没有此类证据）。

### 9.3 A 类处置调整

- #6：重载本身是薄委托，可作为“生产未使用的便利入口”候选，但测试应改为验证三参数实现或保留对兼容行为的覆盖；不得称为全仓零引用。
- #7：暂列“有意 fail-closed 兼容入口”，默认保留，除非确认要做破坏性 API 清理。
- #2、#4：暂缓删除，先完成替代事实模型/对账安全约束的逐条件映射。
- #1、#3、#5：仍是较高优先级删除候选，但必须有当前 HEAD 的全量引用结果。
  
### 9.4 本轮扫描限制

本轮已核对当前 HEAD、Git tree 文件计数、候选类源码和相关测试源码。GitHub 代码搜索接口未返回可用的仓库命中结果，因此本轮没有将不完整的搜索冒充为全仓引用证明，也没有执行任何删除。需要在可运行仓库工作区使用 ripgrep/IDE 索引完成剩余全量 Java/XML/配置/资源引用扫描后，才能对 #1/#3/#5 作最终删除判定。

本轮未修改业务代码；仅更新本审计文档。


## 10. 最新分支变更跟踪（2026-12-17）

本轮开始时发现目标分支已前进到：

- HEAD：`76d620d36cf423ebba0796d02e2234a82325d1f3`
- 提交：`删除策略前独立提交实例停止状态`
- 变更文件：`StrategyInstanceService.java`

### 与本次审计相关的检查

新增 `stopForDeletion(strategyId)`，采用 `Propagation.REQUIRES_NEW` 独立提交实例 STOPPED 状态，并在提交后调用 `runtimeService.invalidateInstance(instanceId)`。当前 `QuantStrategyService.delete()` 已按以下顺序调用：

1. 检查策略定义存在、访问权限和策略整体状态；
2. `instanceService.stopForDeletion(id)`；
3. `instanceService.assertNoOpenPositionFacts(...)`；
4. 删除策略定义。

该顺序与“删除策略前先停止实例；即使后续因持仓/恢复事实拒绝删除，实例仍保持 STOPPED”的安全目标一致。停止方法位于独立 Spring Service Bean，跨 Bean 调用可经过事务代理；其 REQUIRES_NEW 语义不会随外层删除事务回滚。

本轮只做代码只读审查，没有修改该业务实现。尚未执行编译、测试或并发验证，因此不将其标记为验收通过。

### 对死代码清理的影响

此变更说明当前分支仍在演进策略实例生命周期与删除安全流程。后续清理 #4 `StrategyPositionReconciliation` 或相关恢复/持仓门禁时，必须保留以下先后关系及失败语义：
- 删除前停止实例并独立提交；
- 使运行时缓存/实例失效；
- 检查未平仓持仓、未决执行与扩展恢复事实；
- 只有安全门禁通过才删除策略定义。

本次审计当前基线更新为 `76d620d36cf423ebba0796d02e2234a82325d1f3`。本轮没有删除代码，也没有声称完成全仓引用扫描。


## 11. A 类候选继续核查（2026-12-17）

### 11.1 最新删除流程回归测试

目标分支在本轮审查时的 HEAD 为 `1502f0c92f276166b6cbf371ff1d21ff63081e13`。其前序提交 `fbba89f8230136d34cff7a21a5e5cd7907cf3c77` 修改了 `QuantStrategyServiceDeleteTest`：

- 未决持仓事实存在时，验证调用顺序为 `stopForDeletion` → `assertNoOpenPositionFacts`；
- 验证不会执行策略定义删除；
- 策略整体仍为 RUNNING 时，验证不会提前停止实例。

这使“删除被拒绝时实例仍先停止”的行为有了服务层调用顺序测试。该测试源码已审查，但本轮未运行测试。

### 11.2 三组 A 类候选的进一步语义检查

**`QuantCredentialUser` / `QuantCredentialUserMapper`**
- 实体通过 `@TableName("quant_credential_user")` 显式绑定表名。
- Mapper 继承 `BaseMapper<QuantCredentialUser>`，本身没有自定义 SQL。
- “数据库不存在该表”仍依赖原报告未附带时间和环境信息的数据库快照；不能将其作为当前所有环境均不存在该表的证明。
- GitHub 代码搜索接口本轮未返回这些标识符的引用结果，且该搜索针对仓库默认分支，不能据此证明目标分支全量零引用。
- 结论：孤立候选，暂不删除。

**`AccountPositionCycleFill`**
- 是成交周期投影 DTO，包含交易所成交 ID、订单 ID、方向、数量、价格、手续费、已实现盈亏，以及成交后余额和杠杆/价格精度快照字段。
- 当前已读取的类型本身没有业务逻辑；但尚未完成 Java/XML 全量引用、反射映射和查询投影检查。
- 结论：零引用未证实，暂不删除。

**`QuantAccountSnapshotVo`**
- 除普通 VO 字段外，带有 `@AutoMapper(target = QuantAccountSnapshot.class)`。
- 这意味着它可能参与 MapStruct/自动映射代码生成；即使没有普通构造器调用，也不能仅凭文本引用少就判断无用。
- 需要进一步核查生成映射、VO 转换入口、Controller 返回结构及自动映射扫描机制。
- 结论：不能作为普通死 DTO 直接删除。

**`IndicatorCalculator`**
- 当前实现提供静态 ATR 计算，输入为交易所 K 线，使用 Wilder 风格递推平均。
- 尚未获得目标分支完整生产源码引用扫描结果；仅有旧审计的“主源码零引用、测试引用”陈述，缺少可复核命令和输出。
- 结论：保留候选，等待完整引用扫描；不能把“本轮 GitHub 搜索无结果”视为零引用证明。

### 11.3 `StrategyPositionReconciliation` 替代职责核查

已读取当前目标分支 `TradingReconciliationService` 全部 2171 行。其职责是交易所事实与本地账本的最终一致性、持仓/订单/成交/财务事件同步及快照刷新。该服务源码未出现 `StrategyPositionReconciliation` 的关键完整性门禁参数或调用：

- `completeFillHistory`
- `noUnattributedManualFills`
- `sameSnapshotWatermark`
- `requireMatching`

因此目前不能认定 `TradingReconciliationService` 完整替代了 `StrategyPositionReconciliation.requireMatching()`。后者显式拒绝成交历史不完整、存在未归属手工成交、快照水位不一致或 LONG/SHORT 数量不匹配的情况。除非能在其他调用链找到逐项等价门禁，否则删除会丢失可审计的 fail-closed 契约。

### 11.4 本轮工具与证据边界

- 当前分支 Git tree 可递归读取，确认 quant 模块 main/test/resources 文件规模分别为 331、249、36（Java/XML/YAML/Properties 统计口径）。
- GitHub 代码搜索未返回候选符号命中；该搜索不是目标分支全量搜索，不能作为零引用证明。
- 尝试批量抓取全部主源码 blob 时触发本轮工具调用上限，未取得完整扫描结果。
- 本轮未改业务代码，未运行编译或测试，也未删除任何候选。

**阶段结论：** A 类候选仍处于“语义审查/待全量引用证明”，不具备安全删除条件。下一步必须取得目标分支完整可搜索源码快照或可运行工作区，完成 Java/XML/资源文件引用扫描，并对自动映射与运行时反射入口单独核查。


## 12. A 类凭证授权关系与自动映射链路补充（2026-12-17）

### 12.1 `QuantCredentialUser` / `QuantCredentialUserMapper`：发现单用户归属已替代旧授权表模型

本轮读取了当前分支以下文件：

- `QuantCredentialServiceImpl.java`
- `QuantCredentialSingleUserTest.java`
- `QuantCredentialUser.java`
- `QuantCredentialUserMapper.java`
- `script/sql/quant/quant_db_表结构.sql`

得到更强的替代证据：

1. `QuantCredentialServiceImpl` 直接以 `QuantCredential.userId` 实现凭证单用户归属和权限隔离；创建时写入当前用户，更新时强制保留数据库中的 owner，普通用户不能通过请求转移 owner。
2. 同目录测试 `QuantCredentialSingleUserTest` 的 `credentialServiceMustNotQueryDeletedGrantsTable` 明确验证 Service 不注入 `QuantCredentialUserMapper`，且 BO/VO 不再有 `userIds` 字段。
3. 当前仓库基准 SQL 定义 `quant_credential` 的 `user_id` 单用户归属及唯一索引；文件中未定义 `quant_credential_user` 表。
4. `QuantCredentialUserMapper` 仅继承 `BaseMapper<QuantCredentialUser>`，未发现自定义 SQL（仅已读取 Mapper 接口）。

**判断更新：** 旧多用户授权关系模型已被当前单用户 owner 模型取代，`QuantCredentialUser` 与 Mapper 是 A 类中证据最强的清理候选，置信度提升为“高度疑似废弃”。但本轮仍未获得目标分支所有 Java/XML/配置文件对两个类型的全量引用结果，也未检查外部模块/反射注册。因此暂不执行删除。删除前最后一道条件是可复现的目标分支全仓符号引用扫描，并确认没有外部模块依赖。

### 12.2 `QuantAccountSnapshotVo`：确认不能按普通未引用 DTO 处理

- 当前 `QuantAccountSnapshot` 实体映射到 `quant_account_snapshot`，该表在基准 SQL 中真实存在。
- `QuantAccountSnapshotVo` 声明 `@AutoMapper(target = QuantAccountSnapshot.class)`。
- 项目 `MapstructUtils` 通过 MapStruct Plus 的 `Converter` 执行运行时类型转换，因此 AutoMapper 注解是映射注册/生成链路的一部分，不应只按普通 Java 构造引用判断。
- 本轮尚未证明该 VO 是否进入实际转换调用路径，也未确认映射生成器是否仅在存在调用时才生成转换器。

**判断：** 继续列为待验证项；删除前需扫描所有 `MapstructUtils.convert(..., QuantAccountSnapshotVo.class)`、`Converter.convert` 目标类型引用及 Controller/API 返回模型。

### 12.3 当前执行环境与验证边界

再次检查当前执行容器：没有 AiQuant 仓库工作区，也没有可用 Maven；仅发现无关工具目录中的 Git 仓库。容器 Java 为 21，而项目目标此前记录为 Java 25。故当前环境不适合编译或运行该项目测试。

本轮完成的是基于 GitHub 文件内容的定点语义审查，不是全量源码扫描；没有修改业务代码、没有删除候选、没有执行构建或测试。


## 13. A 类候选：成交周期投影与指标/账户快照 DTO 复核（2026-12-17）

### 13.1 `AccountPositionCycleFill`：发现新投影链路使用不同 DTO

本轮读取了：
- `AccountPositionCycleFill.java`
- `TradeCycleMapper.java` 与 `TradeCycleMapper.xml`
- `TradeCycleProjectionService.java`
- `TradeCycleAssembler.java`
- `TradeCycleSourceFill.java`
- `TradeCycleFillRecord.java`
- `TradeHistoryFill.java` 与 `TradeHistoryMapper.java` / `TradeHistoryMapper.xml`

观察结果：
1. 当前持久化交易周期投影的主链路是 `TradeCycleProjectionService` → `TradeCycleMapper.selectSourceFillsPage` → `TradeCycleSourceFill` → `TradeCycleAssembler`，XML 对应查询的 `resultType` 是 `TradeCycleSourceFill`，不是 `AccountPositionCycleFill`。
2. `AccountPositionCycleFill` 包含成交事实、手续费、成交后钱包余额、杠杆和价格精度快照字段；`TradeHistoryFill` 也包含其中多个成交后快照字段，但当前读取到的 `TradeHistoryMapper` 接口/XML 并没有将查询结果映射为 `TradeHistoryFill`。
3. 因此，不能把 `AccountPositionCycleFill` 简单说成已被 `TradeCycleSourceFill` 完整替代：两者字段职责并不完全一致，且目前只确认交易周期投影主链路没有使用前者。

**判断：** `AccountPositionCycleFill` 是较强的孤立候选，但尚未完成全量 Java/XML/注解映射引用扫描。尤其需要确认是否存在其他 Mapper XML 的 `resultType` / `resultMap`、构造器反射或测试夹具引用。暂不删除。

### 13.2 `IndicatorCalculator`：实现仅覆盖 ATR，生产零引用尚未证明

- 当前类只提供静态 `atr(List<ExchangeGateway.Kline>, int)`，没有 Spring Bean 或注册行为。
- 已读取的 `IndicatorCalculatorTest` 只验证 ATR 返回正数。
- 当前目标分支 Git tree 中同时存在实现类和测试类；本轮 GitHub 代码搜索未提供目标分支全量引用结果（其搜索能力面向默认分支），不能将搜索无结果作为生产零引用证据。
- 本轮没有找到任何可确认的生产调用链，但也没有取得全量生产源码的可复现检索输出。

**判断：** 暂列“低耦合、可能未使用”，不删除。需要在完整工作区执行精确符号搜索（包括静态导入、方法引用、反射字符串）并确认没有外部模块 API 依赖。

### 13.3 `QuantAccountSnapshotVo`：当前账户查询主路径直接使用实体

本轮读取了 `QuantAccountSnapshotVo`、`QuantAccountSnapshot`、`QuantAccountSnapshotMapper`、`QuantAccountQueryController` 和 `MapstructUtils`：
- Controller 查询历史账户权益基线时直接使用 `QuantAccountSnapshot` 实体与 `QuantAccountSnapshotMapper`，没有使用 `QuantAccountSnapshotVo`。
- Controller 当前账户接口返回 `ExchangeGateway.AccountSnapshot`，也不是该 VO。
- `QuantAccountSnapshotVo` 仍声明 `@AutoMapper(target = QuantAccountSnapshot.class)`；`MapstructUtils` 通过 MapStruct Plus `Converter` 提供通用运行时转换能力。
- 当前没有证据证明这个 VO 被实际转换调用，也没有证据证明注解本身会在无调用时造成运行时依赖或必须保留。

**判断：** 当前已知账户查询主路径不依赖该 VO，但自动映射调用入口仍未全仓排除。它比上一轮更接近清理候选，仍不能仅凭单个 Controller 无引用删除；需完成所有 `MapstructUtils.convert` 目标类型、`Converter.convert`、API 模型和生成代码的全量检索。

### 13.4 本轮执行边界

- 本轮检查基于目标分支文件定点读取；没有获得完整 Java/XML 源码快照，GitHub 搜索接口也不能证明目标分支零引用。
- 尝试批量读取 quant 模块全部 Mapper XML 时触发工具调用额度限制，故没有声称完成全部 XML 扫描。
- 未修改业务代码，未删除候选；未执行 Maven 编译或测试（当前执行容器无 AiQuant 工作区和 Maven，Java 版本也低于项目目标版本）。
- 当前建议优先级：先在可运行工作区完成 `AccountPositionCycleFill` / `QuantAccountSnapshotVo` 全量引用扫描，再处理 `IndicatorCalculator`。三者在证据齐备前均保持原样。


## 14. A 类候选：平仓事实与持仓对账门禁替代性复核（2026-12-17）

复核基线：目标分支 `refactor/strategy-isolation-kline-20261205`，本轮开始时 HEAD 为 `f670f9250d72189e457bd2e8486ed74c8b6a3645`。

### 14.1 `ConfirmedCloseExecution`：尚未发现等价的完整平仓事实对象

已读取该 record 及其测试，并对照当前 execution 包中的：
- `ConfirmedTradeFill`
- `ConfirmedOpenExecution`
- `StrategyPositionAccounting`
- `TradeExecutionApplicationService`
- `StrategyTradeFillLifecycleService`
- `StrategyPositionProjectionService`

`ConfirmedCloseExecution` 构造器承载的约束包括：
1. credential / position 标识有效，策略 ID 与实例 ID 必须同时存在或同时为空；
2. 幂等键、symbol、LONG/SHORT 方向、PAPER/TESTNET/LIVE 模式有效；
3. 请求数量、已关闭数量、剩余数量及开仓均价有效，已关闭数量不得超过请求数量；
4. 成交价格、订单累计成交数量为正数或为空；
5. PAPER_SETTLEMENT 必须是 PAPER，提供结算价格与 realized PnL，且不携带交易所订单字段；
6. EXCHANGE_ORDER_FILL 必须是非 PAPER，带有效交易所订单 ID，订单累计成交量必须等于确认关闭量；
7. EXTERNAL_POSITION_SNAPSHOT 仅适用于非 PAPER，且不得携带订单成交量、成交价格或 realized PnL，避免用持仓数量变化伪造交易事实。

当前 execution 包存在的近似对象并不等价：
- `ConfirmedTradeFill` 表示经过验证的策略成交通知事实，要求 strategy identity / order / trade / fill role 等字段，不表达完整平仓请求量、剩余量或 PAPER/外部快照三类来源的互斥约束。
- `StrategyPositionAccounting.Fill` 是策略持仓投影的单笔成交输入，包含 OPEN/CLOSE 角色、价格、数量、手续费和交易所 realized PnL；不承载手动平仓身份、幂等请求量及外部快照事实。
- `TradeExecutionApplicationService` 直接完成 PAPER 结算或发起交易所平仓，并调用通知/记录逻辑；本轮未发现其将结果统一封装为上述三来源的平仓事实对象。
- `StrategyPositionProjectionService` 仅投影经过订单归属验证的交易所成交，不是平仓确认事实的通用替代品。

对应 `ConfirmedCloseExecutionTest` 覆盖三种来源的合法事实，以及数量不匹配、来源/模式不匹配、外部快照伪造价格/PnL 等非法输入。

**判断：** 当前没有证据证明这些不变量已由其他生产类型完整承接。该 record 可能是无生产调用的孤立安全契约，也可能是尚未接入的设计残留；两者都不能直接推出“安全删除”。建议暂时保留，后续需由业务负责人决定：保留作为未来平仓事实边界，还是将其校验语义迁移到真正的公共平仓确认入口后再删除。不得在迁移前丢失来源隔离和幂等事实约束。

### 14.2 `StrategyPositionReconciliation`：替代实现未满足全部 fail-closed 条件

已对照：
- `StrategyPositionReconciliation.requireMatching()`
- `StrategyPositionReconciliationTest`
- `TradingReconciliationService` 当前源码
- `StrategyPositionProjectionService`

原门禁要求以下条件同时成立：
1. exchange 与 allocated 两侧数量快照均存在；
2. `completeFillHistory` 为 true；
3. `noUnattributedManualFills` 为 true；
4. `sameSnapshotWatermark` 为 true；
5. LONG 数量分别相等，SHORT 数量分别相等。

当前替代链路的差异：
- `TradingReconciliationService.reconcileCredential()` 在 LIVE 模式会读取 `fillJournal.countUnresolved(credentialId)`，未归属成交数量大于零时将对账标记为 DEGRADED；这覆盖了部分“未归属成交”风险信号，但不是原门禁中“无未归属手工成交”的同一强类型证明。
- 该服务会处理成交历史窗口、游标和 backlog，并将历史不完整等情况标记为降级；但本轮未发现一个在自动覆盖策略持仓归属前强制要求 `completeFillHistory` 的等价布尔证明。
- 本轮未发现同一快照水位（`sameSnapshotWatermark`）的原子证明，也未发现把交易所 LONG/SHORT 数量与策略分配 LONG/SHORT 数量分别比较并在不匹配时统一 fail-closed 的调用。
- `StrategyPositionProjectionService` 的类注释明确说明它是 opt-in strict projection，调用方必须证明成交 OPEN/CLOSE 角色，且“没有启用自动对账接线”；遇到缺口或乱序事实需要显式对账。它不是账户级完整性门禁的替代实现。

对应测试验证：数量相等只有在三项独立证明全部为 true 时才通过；任一证明缺失或 LONG/SHORT 任一方向数量不等均抛出异常。

**判断：** `TradingReconciliationService` 不能据现有证据认定为完整替代。直接删除 `StrategyPositionReconciliation` 会失去可独立测试的 fail-closed 契约。暂时保留；后续若要移除，必须先在真实的自动持仓归属/覆盖入口接入等价门禁，并增加调用层测试证明不完整历史、未归属手工成交、快照水位不一致及双向数量不匹配均拒绝继续。

### 14.3 本轮证据边界

- 已读取目标分支上述生产类型和对应单元测试，并读取 `TradingReconciliationService` 全文。
- GitHub 代码搜索未返回可用结果，且搜索覆盖默认分支而非指定目标分支；本轮没有声称完成目标分支全仓引用扫描。
- 本轮没有修改业务代码、没有删除候选、没有运行测试或编译。
- 对两项候选的结论是“安全语义尚无等价替代证据”，不是“已证明生产路径正在调用”。在全量引用扫描完成前，保持代码原状。



## 15. B 类候选：成交回放与持仓审核执行链路复核（2026-12-17）

复核基线：目标分支 `refactor/strategy-isolation-kline-20261205`，本轮读取时 HEAD 为 `7a039e219ebd1d113ced666b670988397961c113`。本节只记录静态源码证据，不执行交易操作或改变审核流程。

### 15.1 `StrategyFillReplayService`：显式成交回放能力，不等同于自动轮询器

已读取：
- `StrategyFillReplayService.java`
- `StrategyFillReplayServiceTest.java`
- `StrategyPositionProjectionService`（此前已读取）
- 当前分支 Git tree 中该服务及测试的路径信息

源码确认：
1. 类注册为 Spring `@Service`，对外提供显式 `replay(credentialId, symbol, exchangeFills, completeHistoryVerified)` 方法；类注释明确说明交易所查询发生在上游，它不是自动常驻 Binance poller。
2. 回放入口要求调用方声明完整成交历史已验证，限制单批最多 1000 条，并校验成交 ID、订单 ID、交易对、方向、数量、价格、手续费、手续费资产和成交时间等边界字段。
3. 每笔成交必须通过 `StrategyPositionProjectionMapper.verifiedIntent` 找到不可歧义的策略意图，并再次校验本地订单的 credential、symbol、exchange order、client order、strategy、instance、position side、exchange side 及 OPEN/CLOSE reduceOnly 关系。
4. 整个批次先完成来源预检，再开始投影；任一成交无法归属时返回隔离结果，不投影此前已验证成交，避免部分批次先行落账。
5. 投影阶段的数据库/不变量异常会向上抛出，不伪装成归属隔离；注释明确允许幂等重试此前已投影的部分进度。
6. 对应测试覆盖不完整历史、非法字段、重复 trade ID、缺少来源、后续成交来源无效时阻止前序投影、Hedge position side 不匹配、投影中断和幂等重试等安全条件。

**引用与可达性结论：** 本轮 GitHub 代码搜索对目标分支未提供可用的全量命中；当前可见 Git tree 只能证明类和测试存在，不能证明生产调用为零。没有发现可确认的 Controller、Scheduler 或自动轮询入口调用该服务，但这不是全仓零引用证明。它是 Spring Bean 且承载严格成交归属/回放语义，不应仅因“没有自动轮询”删除。

**判断：** 保留。后续应在可运行工作区完成全量 Java/XML/配置/反射调用扫描，并确认运维恢复流程是否通过内部调用、作业或外部工具使用它。即使生产暂未接线，也应先由业务负责人决定是否保留为受控恢复能力；不能把删除它当作普通死代码清理。

### 15.2 `StrategyPositionReviewExecutionService`：审核执行服务存在，但当前 Controller 未暴露执行入口

已读取：
- `StrategyPositionReviewExecutionService.java`
- `StrategyPositionReviewService.java`
- `StrategyPositionReviewController.java`
- `StrategyPositionReviewMapper.java`
- `StrategyPositionReviewMapper.xml`
- `StrategyPositionReviewExecutionServiceTest.java`
- `V20261206_05__strategy_position_review_cases.sql`
- `V20261206_07__strategy_position_review_execution.sql`

源码确认：
1. `StrategyPositionReviewController` 只注入 `StrategyPositionReviewService`，对外提供 request、approve、reject、findCase 和 audit 路由；当前 Controller 没有注入或调用 `StrategyPositionReviewExecutionService`，也没有执行路由。
2. `StrategyPositionReviewExecutionService` 本身注册为 Spring `@Service`，`execute(...)` 仅允许 `STRATEGY_FILL` 类型；先领取审核执行租约，再检查凭证、订单归属、完整交易所订单成交历史、工单指定成交唯一性、成交方向/数量、Journal 归属和 CLOSE allocation 精确匹配，最后通过审核服务完成执行状态。
3. 执行失败会在仍持有租约时记录失败；执行成功的 Mapper SQL 还会独立检查持仓快照未变化、恢复门禁仍处于预期状态、Journal 已 ATTRIBUTED、allocation 与原始成交字段完全一致且 CLOSE 数量未超过审核快照。
4. SQL 迁移 `V20261206_07` 为审核工单增加执行 claim token/期限、执行人/时间、结果 hash 和错误信息，并扩展状态机为 EXECUTING / EXECUTION_FAILED / EXECUTED；注释明确“执行状态不意味着恢复门禁已解除”。
5. 测试覆盖外部调整不能进入成交执行、凭证无效时不得查询交易所、完整成交事实与 CLOSE allocation 匹配后完成、重复成交拒绝、最终 CAS 失败后的重试，以及成交数量超过审核持仓快照时拒绝完成。

**判断：** 这不是可以直接删除的普通死代码。当前暴露的审核 API 能创建、批准/拒绝和查询工单，但执行服务没有通过该 Controller 暴露，也未在已读取文件中发现其他明确调用方。因此更准确的分类是“已实现但当前入口未接通/可达性待证”，同时也是一个潜在的持仓恢复工作流缺口。

不得为消除“未使用 Bean”而擅自将它接入 Controller：该操作会启用真实交易所成交查询、写入成交 Journal/Allocation 并改变审核工单状态，涉及凭证权限、双人分离、接口权限、证据摘要来源、审计与运维流程等关键业务决策。也不得删除服务及迁移字段，因为这会留下已批准工单无法执行、状态机/SQL 与代码职责不一致的问题。

**建议处置：** 保留现有实现，标记为“审核执行链路待接线/待全量调用扫描”。后续如需启用，应先明确专用执行权限和双人审批约束，再设计受控执行入口及端到端测试；在此之前不做自动接线、不开放普通审批接口直接触发执行。

### 15.3 本轮证据边界

- 已定点读取以上生产类、Mapper 接口/XML、测试和两份迁移 SQL。
- GitHub 代码搜索结果为不完整空结果，不能作为目标分支全量零引用证明；未完成全部 Java/XML/前端/外部调用的静态扫描。
- 本轮没有修改业务代码、没有删除 Bean、没有增加 Controller 路由或执行接口。
- 未运行 Maven 编译、单元测试或 MySQL 集成测试；当前执行环境没有 AiQuant 工作区与 Maven，且 Java 版本低于项目目标版本。
- 当前 B 类结论：`StrategyFillReplayService` 保留；`StrategyPositionReviewExecutionService` 保留并标记为潜在未接线工作流，不作为删除候选。下一步应审计同一恢复域的调用入口和状态机/前端权限映射，继续区分“无调用”与“业务能力尚未接通”。


## 16. 持仓审核执行入口与权限边界复核（2026-12-17）

复核基线：目标分支 `refactor/strategy-isolation-kline-20261205`，本轮基线 HEAD 为 `7579ea69a6682e35b7411a2c4bafdb6c9c786379`。

### 16.1 对照 LIVE 人工恢复 API：执行路由是独立授权动作

本轮对照读取：
- `LiveManualRecoveryController.java`
- `LiveManualRecoveryExecutionService.java`
- `LiveRecoveryCaseService.java`
- `StrategyPositionReviewController.java`
- `StrategyPositionReviewExecutionService.java`
- `StrategyPositionReviewService.java`
- `V20261206_06__strategy_position_review_permissions.sql`
- `StrategyPositionReviewExecutionServiceTest.java`
- `StrategyPositionReviewServiceTest.java`
- `StrategyPositionReviewMySqlIntegrationTest.java`

发现：
1. LIVE 人工恢复 Controller 注入 `LiveRecoveryCaseService` 与 `LiveManualRecoveryExecutionService`，将 `/request`、`/approve`、`/reject`、`/execute` 分成不同路由，并分别校验 `quant:dispatch:recovery:request`、`quant:dispatch:recovery:approve`、`quant:dispatch:recovery:execute` 权限；actor 从 `StpUtil` 获取，不接受请求体伪造操作者。
2. LIVE 恢复执行服务会重新核验申请人、审核人、执行人三方分离、LIVE 凭证、精确 Binance 订单事实和本地执行记录，之后才在事务中完成恢复标记、CAS 释放 dispatch guard 并写审计事件。
3. 持仓审核 Controller 只注入 `StrategyPositionReviewService`，只开放 `/request`、`/approve`、`/reject`、详情和审计路由，没有执行路由，也没有注入 `StrategyPositionReviewExecutionService`。
4. 持仓审核权限迁移只创建 `quant:position:review:request`、`quant:position:review:approve`、`quant:position:review:audit` 三个 function 权限；没有定义 `quant:position:review:execute`。迁移注释还明确普通角色不会被授予这些功能权限。
5. `StrategyPositionReviewService` 的 `claimExecution`、`completeExecution`、`failExecution` 与对应 Mapper SQL 为执行状态机提供租约、CAS、审计及失败重试；目前已读取的生产代码中，它们由 `StrategyPositionReviewExecutionService` 调用，而不是由 Controller 直接调用。
6. 执行服务测试覆盖外部调整类型拒绝执行、凭证/订单验证失败记录失败状态、完整交易所成交历史与 allocation 完全匹配后完成、重复成交拒绝、完成 CAS 失败后使用新租约重试。MySQL 集成测试覆盖 claim/lease、过期 token、完成状态与审计原子性及多个 CAS 失败条件。

### 16.2 结论修正与风险分类

第 15 节“当前入口未接通”的判断得到更强证据。更准确的表述是：

- 执行服务及持久化状态机已实现，并有单元测试与 MySQL 集成测试源码；
- 对外 Controller 和权限迁移没有开放执行动作；
- 当前没有证据证明有其他生产入口调用该执行服务；
- 审批权限与执行权限刻意分离，不能把审批通过解释为执行授权。

因此，这不是普通的死代码清理问题，而是**已实现但未对外授权的受控执行能力**。没有执行权限不代表应该删除；也不能推断用户已批准启用。擅自增加路由/权限会改变持仓成交归属和账本状态，属于需要明确业务授权的高风险变更。

**处置：**
- 保留 `StrategyPositionReviewExecutionService`、状态机 Mapper SQL 和迁移字段。
- 不新增 Controller 路由，不创建 `quant:position:review:execute` 权限，不自动授予任何角色。
- 若未来决定启用，需先单独确定执行人是否必须与申请人和审核人三方互斥、哪些管理员角色可获得执行权限、如何绑定执行证据摘要、是否需要前端人工确认与审计查询；再实施专用 API 和端到端测试。
- 若业务决定永久不启用，才进入删除服务、执行状态字段、SQL 与相关测试的整体退役设计；不能只删除 Java Bean。

### 16.3 验证边界

- 已读取 Controller、服务、权限迁移 SQL、执行单元测试及 MySQL 集成测试源码。
- 未取得前端仓库权限菜单/页面调用的完整扫描，也未取得目标分支所有 Java 调用点的全量检索结果；不能声称全仓零调用。
- 本轮没有修改业务代码或权限 SQL，仅追加审计报告。
- 未运行测试、编译或数据库迁移；源码测试存在不代表本轮测试通过。


## 17. 恢复域自动任务与 TESTNET 人工恢复链路复核（2026-12-17）

复核基线：目标分支 `refactor/strategy-isolation-kline-20261205`。本节继续检查第 16 节所涉恢复域中容易被误判为“没有外部入口”的服务。

### 17.1 `ExecutionRecoveryService`：由 Spring 定时任务驱动，不是未接线 Bean

已读取：
- `ExecutionRecoveryService.java`
- `ExecutionRecoveryServiceTest.java`
- `StrategyOrderCrashRecoveryService.java`

确认：
1. `ExecutionRecoveryService` 注册为 Spring `@Component`，`recover()` 有 `@Scheduled(fixedDelayString = "#{@quantProperties.runtime.recoverySeconds * 1000}", initialDelay = 20000)`，属于运行时自动恢复入口。
2. `recover()` 会检索待恢复执行记录并按状态/恢复时间分批处理；测试验证查询有 LIMIT 100，且旧的 unresolved execution 不会仅因创建时间过久而过期。
3. 测试覆盖 PAPER CLOSE 恢复租约、交易所订单精确查询、部分成交继续保持 UNKNOWN、历史订单/成交查询证明、订单不存在证明、关闭订单持仓腿数量核验，以及禁止在恢复过程中重新发起 `placeOrder`。
4. `StrategyOrderCrashRecoveryService.restore(record, exact)` 由 `ExecutionRecoveryService.syncExchangeWithProvenance(...)` 调用；测试也验证恢复路径调用 `crashRecovery.restore`，随后通知 dispatcher 完成恢复登记。

**判断：** `ExecutionRecoveryService` 与 `StrategyOrderCrashRecoveryService` 均是明确生产恢复链路，不是死代码。不能因为没有 Controller 调用而删除；前者由 Scheduler 触发，后者由自动恢复服务调用。

### 17.2 `TestnetOpenNotExecutedRecoveryService`：由受权限保护的人工恢复 API 调用

已读取：
- `TestnetOpenNotExecutedRecoveryService.java`
- `TestnetOpenNotExecutedRecoveryServiceTest.java`
- `LiveManualRecoveryController.java`
- `LiveRecoveryCaseService.java`

确认：
1. `LiveManualRecoveryController` 注入该服务，并通过独立 `/execute-testnet-open-not-executed` 路由及 `quant:dispatch:recovery:execute` 权限调用它。
2. 服务只接受 TESTNET 凭证、OPEN/UNKNOWN 且没有交易所订单 ID 的执行记录；申请人、审批人和执行人必须互不相同。
3. 服务检查本地订单不存在、72 小时历史窗口、派发 guard/ticket 与历史模式一致、预派发意图与实例持仓状态一致。
4. 交易所侧必须同时核验精确订单、活动订单、完整历史订单、成交历史和当前空仓；查询异常、结果不完整或发现目标订单均拒绝继续。
5. 最终在事务中通过 CAS 将执行记录标记为已验证未执行、关闭 OPEN_PENDING 状态、完成工单、按票据存在情况处理派发锁、释放开仓容量并追加审计；任一 CAS/审计失败均回滚。
6. 测试覆盖成功释放、订单存在/历史不完整/持仓不为空时拒绝，以及不允许提前释放 dispatch 或容量等路径。

**判断：** 该服务有明确 Controller 入口、独立权限和大量安全测试，属于在用的受控恢复能力，不能删除。

### 17.3 本轮结论

本轮检查的恢复域组件分类如下：

| 组件 | 生产接入方式 | 结论 |
|---|---|---|
| `ExecutionRecoveryService` | Spring `@Scheduled` | 在用，保留 |
| `StrategyOrderCrashRecoveryService` | 被 `ExecutionRecoveryService` 调用 | 在用，保留 |
| `TestnetOpenNotExecutedRecoveryService` | 人工恢复 Controller + execute 权限 | 在用，保留 |
| `StrategyPositionReviewExecutionService` | 有执行服务和状态机，但没有 Controller 执行路由/执行权限 | 未对外授权，保留待业务决策 |

### 17.4 证据边界

- 已读取上述服务、对应测试及相关 Controller 源码；确认的入口关系来自实际注解和调用实现，不依赖 GitHub 代码搜索。
- 未扫描整个仓库所有调度器、事件监听器、外部运维脚本或 UI 仓库，不能据此声称整个恢复域已完成全量可达性扫描。
- 本轮没有修改业务代码或 SQL，没有运行测试、编译或执行数据库操作。


## 18. 恢复域职责重叠复核：普通策略、双向策略与人工平仓（2026-12-17）

复核基线：目标分支 `refactor/strategy-isolation-kline-20261205`，读取时 HEAD 为 `8ba054678d916cbddf1a650d436b8f35508f60fb`。本节针对第 17 节后的 B 类候选，重点判断恢复服务是否重复实现同一状态迁移，或是否已被公共 Runtime 恢复机制完整取代。

### 18.1 已关闭持仓周期保护单清理：普通策略与双向策略不是同一恢复边界

读取文件：
- `runtime/StrategyClosedProtectionCleanupRecoveryService.java`
- `strategy/dualhedge/hedge/service/HedgeProtectionCleanupRecoveryService.java`
- `runtime/StrategyRuntimeScheduler.java`
- `strategy/StrategyRuntimeExtensionCoordinator.java`
- `strategy/dualhedge/DualHedgeStrategyRuntimePlugin.java`
- `runtime/StrategyRuntimeService.java`

调用链确认：
1. 公共 `StrategyRuntimeScheduler.recoverClosedProtectionCleanup()` 定时调用 `StrategyRuntimeExtensionCoordinator.recoverClosedProtectionCleanup()`；协调器将任务委托给每个 `StrategyRuntimeExtension`，并隔离单个扩展失败。
2. `DualHedgeStrategyRuntimePlugin.recoverClosedProtectionCleanup()` 明确调用 `HedgeProtectionCleanupRecoveryService.recoverPending()`，双向策略有自己的单腿清理恢复实现。
3. 普通 `StrategyClosedProtectionCleanupRecoveryService` 按 instance 读取关闭状态，排除运行中实例，要求状态仍是 CLOSED、数量为零、没有 pending action、存在保护恢复标记，并要求策略实例 STOPPED；非 PAPER 还需确认交易所该 symbol 的持仓快照完整且为空，再取消对应 position/cycle 的保护单，复核状态未变化后才清除恢复标记。
4. 双向 `HedgeProtectionCleanupRecoveryService` 分别扫描 LONG、SHORT；要求策略 pluginCode 为 `dual_hedge_slope`，按腿确认交易所该方向已空仓，取消对应 position/cycle 保护单，并额外确认该 position side 不再有活动保护单，最后以同一关闭周期状态 CAS 清除标记。
5. 两者虽然都调用公共 `StrategyProtectionCapability.cancelActiveProtectionOrders`，但其空仓证明粒度不同：普通策略按 symbol 的完整空仓快照处理；双向策略只允许清理已确认关闭的单腿，不能要求另一条仍开放的腿也为空。

**判断：** 两个服务共享保护单取消能力，但恢复对象、策略范围、空仓证明粒度及调度接入方式不同。尤其双向策略的另一腿可能仍有持仓和保护单，不能将其清理逻辑替换成普通策略的 symbol 全空仓流程。两者不是可直接合并的重复状态机，均保留。

### 18.2 人工平仓预留恢复：Pub/Sub 通知与数据库补偿扫描承担不同可靠性职责

读取文件：
- `runtime/StrategyManualCloseReservationRecoveryService.java`
- `runtime/StrategyRuntimeService.java`
- `strategy/dualhedge/hedge/service/DualHedgeRuntimeRecoveryCoordinator.java`

调用链确认：
1. 公共 Runtime 在 `@PostConstruct` 启动 `StrategyManualCloseReservationRecoveryService.start(...)`，订阅 Redisson Topic `quant:strategy-manual-close-reserved`，同时启动固定延迟补偿扫描。
2. `StrategyRuntimeService.publishManualCloseReservation()` 使用 `@TransactionalEventListener(phase = AFTER_COMMIT)`，只在预留事务提交后广播，并在当前节点尝试消费。
3. Pub/Sub 消费按 executionRecordId 读取记录，再调用 dispatcher；定时补偿扫描按当前节点 active instance IDs 查询数据库中预留的人工平仓记录，重新派发。
4. 双向策略的 `DualHedgeRuntimeRecoveryCoordinator.reconcileManagedPositions()` 另有双向轮次的 close reservation consumer，随后逐轮恢复成交事实、结算 CLOSING 腿并核验两腿保护。

**判断：** 公共预留服务处理通用 Runtime 人工平仓事件的跨节点通知与数据库补偿；双向策略消费者处理其轮次/腿身份约束。Pub/Sub 是低延迟通知，数据库扫描是通知丢失后的补偿，不是两个可互删的重复入口。双向轮次消费者也不能仅凭名字相似而由通用 dispatcher 替代。保留。

### 18.3 双向策略恢复协调器：消费公共执行账本事实，不重复执行交易所恢复

读取文件：
- `strategy/dualhedge/hedge/service/DualHedgeRuntimeRecoveryCoordinator.java`
- `strategy/dualhedge/hedge/service/QuantStrategyHedgeRecoveryService.java`
- `strategy/dualhedge/hedge/service/QuantStrategyHedgeExecutionLinkService.java`
- `strategy/dualhedge/DualHedgeStrategyRuntimePlugin.java`

源码确认：
1. `DualHedgeRuntimeRecoveryCoordinator.recoverBeforeAdmission()` 在策略 Runtime 准入前读取未完成轮次；只接受公共执行账本中状态为 RECOVERED、具有交易所订单 ID 且订单状态终结（FILLED/CANCELED/EXPIRED）的开仓事实。
2. `QuantStrategyHedgeRecoveryService.recoverConfirmedOpenLeg()` 在事务内锁定轮次、关联公共执行记录、校验订单身份及腿状态，再绑定真实持仓身份；它不发送交易请求。
3. `QuantStrategyHedgeExecutionLinkService` 将轮次的 credential、strategy、instance、symbol、idempotencyKey、clientOrderId 与公共执行账本记录逐项匹配后，才关联交易所订单 ID。
4. `recoverBeforeAdmission()` 之后还核验已有硬止损、处理精确 FAILED 且未发送的 OPEN_PENDING，再重新读取准入事实；`reconcileManagedPositions()` 则持续管理已确认持仓腿、消费平仓预留、结算关闭事实及核验两腿硬止损。
5. 公共 `ExecutionRecoveryService` 负责查询交易所并恢复执行记录；双向协调器消费已确认的公共执行事实并推进策略自己的轮次/腿状态。职责分层不同。

**判断：** 双向恢复协调器不是公共执行恢复服务的副本，而是策略侧的事实关联和业务状态恢复层。将它删除或把轮次状态迁移逻辑塞进公共执行服务，会重新造成策略业务规则侵入公共层。保留。

### 18.4 其他恢复辅助类型：不属于独立调度入口

- `StrategyPendingExecutionProofEvaluator` 是 package-private 纯计算器，只根据传入的交易所订单、成交、持仓快照计算待执行 CLOSE 是否有“未成交”证明；不读取外部数据、不修改 Runtime 状态。它是证明规则辅助类型，不是可被 Scheduler 取代的恢复服务。
- `StrategyPositionStateRecoveryService` 是 Spring Service，根据已核验的账户持仓事实创建策略持仓状态，并主动设置 other recovery / unsafe 标记，要求后续恢复核验；它不负责执行恢复或解除门禁。该职责与成交回放、订单恢复和保护清理均不等价。
- `StrategyRuntimeService` 内仍有大量运行期恢复和保护清理逻辑，同时存在独立的关闭周期保护恢复服务；本轮只证明上述入口之间的职责差异，尚未逐方法完成所有状态迁移的等价性审计，不能据此宣称 Runtime 内部不存在重复代码。

### 18.5 本轮结论与证据边界

| 候选 | 生产接入/职责 | 处置 |
|---|---|---|
| `StrategyClosedProtectionCleanupRecoveryService` | 普通策略关闭周期保护清理，由公共调度委托扩展 | 保留 |
| `HedgeProtectionCleanupRecoveryService` | 双向策略 LONG/SHORT 单腿保护清理，由插件接入 | 保留 |
| `StrategyManualCloseReservationRecoveryService` | AFTER_COMMIT + Redisson Pub/Sub + DB 补偿扫描 | 保留 |
| `DualHedgeRuntimeRecoveryCoordinator` | 双向轮次/腿状态恢复，消费公共执行恢复事实 | 保留 |
| `QuantStrategyHedgeRecoveryService` / `QuantStrategyHedgeExecutionLinkService` | 双向腿与公共执行账本的事务关联 | 保留 |
| `StrategyPendingExecutionProofEvaluator` | 纯计算的 CLOSE 未执行证明 | 保留 |
| `StrategyPositionStateRecoveryService` | 已核验账户持仓到策略状态的恢复标记初始化 | 保留 |

- 本轮读取目标分支对应生产源码及明确调用链；没有将 GitHub 默认分支代码搜索的空结果当作零引用证明。
- 未完成全仓 Java/XML/配置/反射/前端调用扫描；没有证明任何候选全仓零引用。
- 未发现可以安全删除或合并的恢复服务；本轮没有修改业务代码。
- 未运行 Maven 编译、单元测试、MySQL 集成测试或 CI；静态源码判断不代表运行验收通过。
- 下一步建议转向 B 类剩余恢复候选：核对公共执行取消恢复、交易账本恢复、成交/收入严格采集与游标租约之间是否存在重复查询或状态推进；特别区分“采集事实”“恢复订单状态”“投影账本”三个阶段，避免误合并。


## 19. 交易取消、历史账本恢复、成交采集与财务事件游标职责复核（2026-12-17）

复核基线：目标分支 `refactor/strategy-isolation-kline-20261205`，读取时 HEAD 为 `a8e56a7acffb08da462fc3bedd0d376b31819ed0`。本节区分交易取消确认、空账本重建、周期成交补采、收入流水采集及其租约/游标，避免按“恢复/同步”命名误判重复实现。

### 19.1 LIVE 撤单确认没有独立的 UnifiedCancelRecovery 生产服务

读取文件：
- `execution/UnifiedTradeExecutionService.java`（`cancel()`）
- `execution/OrderLedgerService.java`
- `test/execution/UnifiedCancelRecoveryTest.java`

源码确认：
1. 本轮 tree 中没有名为 `UnifiedCancelRecovery` 的生产 Java 类；`UnifiedCancelRecoveryTest` 实际测试 `UnifiedTradeExecutionService.cancel()`，并非某个独立恢复服务。
2. LIVE 撤单若缺少 clientOrderId，先按精确 symbol + exchangeOrderId 查询交易所，验证返回订单身份后再创建 CANCEL 执行记录和 dispatch ticket。
3. 交易所接受撤单请求不构成撤单终态证明；服务随后精确查询订单，只有订单身份匹配且状态/成交量满足 `verifiedTerminalCancel`，才同步订单账本、确认执行记录并释放 dispatch ticket。
4. 超时、部分成交、身份不匹配等情况将执行记录标记 UNKNOWN，并保持 dispatch guard 未确认；不会仅凭 cancel API ACK 释放调度占用。
5. `OrderLedgerService.syncSnapshot()` 负责订单事实的幂等、单调持久化；它不负责重新查询或决定撤单是否已终结。

**判断：** 撤单终态核验属于统一交易执行流程，不存在可独立删除的 `UnifiedCancelRecovery` 生产实现。测试类名称容易被误读，但不构成死代码证据。保留现有实现，不拆分、不删除。

### 19.2 空交易账本一次性恢复与周期成交采集不是重复流程

读取文件：
- `reconcile/TradingReconciliationService.java`（`recoverMissingTradeLedger`、`syncTradingData`、`syncHistoricalSymbolFacts`）
- `reconcile/mapper/TradeLedgerRecoveryMapper.java`
- `mapper/quant/TradeLedgerRecoveryMapper.xml`

源码确认：
1. `recoverMissingTradeLedger()` 是账户级一次性重建入口：仅当本地成交账本为空、存在历史订单 symbol 且恢复状态未 COMPLETED 时 claim 六小时恢复租约；随后使用 90 天范围调用历史订单/成交同步，成功才标记 COMPLETED，异常释放为 READY 以便重试。
2. `syncTradingData()` 是显式历史同步入口，可按用户指定范围或默认 90 天拉取历史订单；按 symbol 采集订单和成交事实，持有账户-symbol 历史采集租约，在同一事务中验证租约后写订单、成交和连续完整区间游标，随后重建交易周期投影。
3. `syncHistoricalSymbolFacts()` 是周期对账入口的一部分：按持仓、历史订单、活动订单、已登记游标和本地历史订单发现 symbol；每个 symbol 单独取得采集租约，按游标补采有限时间窗口，写入订单/成交后推进连续游标；超过交易所保留期或仍有积压时将本轮标记降级。
4. 一次性恢复状态表只避免每个调度周期都对空账本重复扫描 90 天；周期采集则持续维护增量历史完整性。手动同步既是用户触发路径，也复用同一个 symbol lease 和 fill cursor。

**判断：** `TradeLedgerRecoveryMapper` 的账户级完成标记与 `StrategyFillSyncCursorService` 的账户-symbol 连续区间水位语义不同。前者不能替代游标，后者也不能证明空账本已经完成一次性重建。两条入口共享订单/成交同步实现和 symbol lease，属于不同触发/恢复目标，保留。

### 19.3 严格收入采集器与财务事件游标：采集完整性和提交水位分层

读取文件：
- `execution/StrictBinanceIncomeCollector.java`
- `reconcile/FinancialEventSyncCursorService.java`
- `reconcile/mapper/FinancialEventSyncCursorMapper.xml`
- `reconcile/TradingReconciliationService.java`（收入采集与 `syncFinancialEvents`）

源码确认：
1. `StrictBinanceIncomeCollector.collect()` 负责读取有限时间区间内的 Binance income facts；按最多六天窗口查询，单页达到 1000 条则递归二分，毫秒精度仍饱和时失败关闭；拒绝缺少金额/资产/时间/类型或超出查询区间的事件，并按 incomeType + transactionId（零 ID 使用不可变事实指纹）去重。
2. 采集器不写数据库、不维护游标，也不决定何时认为账本已完成。
3. `TradingReconciliationService.reconcileCredential()` 读取收入游标，处理 Binance 最近三个月保留期和六天单轮积压窗口；采集后在数据库事务中写财务事件、补充精确成交归属，再调用 `FinancialEventSyncCursorService.advance()` 推进水位。财务账本冲突时保留原游标，不将冲突批次标记为完整。
4. `syncFinancialEvents()` 使用采集器的同一 canonical identity，按账户和事件身份幂等写入；只有 Binance 明确提供的 tradeId 才用于成交归属。已存在财务事实若发生金额、资产、事件类型、时间、交易对或直接成交身份冲突，则阻止游标推进。

**判断：** Collector 是交易所读取和完整性验证；`syncFinancialEvents` 是财务账本写入及归属；cursor 是已提交完整水位。三者是流水线不同阶段，不是重复采集实现。保留。

### 19.4 成交游标与采集租约：一个记录完整区间，一个防止并发写入

读取文件：
- `reconcile/StrategyFillSyncCursorService.java`
- `reconcile/TradeHistoryCollectionLeaseService.java`
- `mapper/quant/StrategyFillSyncCursorMapper.xml`
- `mapper/quant/TradeHistoryCollectionLeaseMapper.xml`

源码确认：
1. Fill cursor 按 credential + symbol 保存连续完整的 `last_complete_from/to`；只允许重叠或首尾连续区间推进，未来游标修复使用 expected watermark CAS，防止覆盖并发推进。
2. Collection lease 同样按 credential + symbol，但保存 owner token、递增 epoch 和过期时间；通过数据库时间续约，提交事实的事务内 `assertOwnedForCommit()` 对租约行加锁并验证 owner/epoch，避免租约过期后旧节点提交陈旧采集结果。
3. 手动历史同步和周期采集均使用该租约；cursor 推进与订单/成交写入处于同一事务，确保事实提交失败时水位不前移。
4. 租约只解决跨节点互斥与 fencing，不证明历史完整；游标只证明连续采集区间，不提供并发所有权。

**判断：** 两者维度相同但语义正交，不能合并成单一“采集状态”。保留。

### 19.5 本轮结论与证据边界

| 候选 | 真实职责 | 处置 |
|---|---|---|
| `UnifiedTradeExecutionService.cancel()` | LIVE 撤单终态确认及 dispatch guard 释放 | 保留 |
| `UnifiedCancelRecoveryTest` | 对统一撤单流程的测试，非独立生产服务 | 保留测试；不据名称清理 |
| `TradeLedgerRecoveryMapper` | 空账本账户级一次性重建 claim/completion | 保留 |
| `StrictBinanceIncomeCollector` | 完整收入历史采集、分页拆分与事实去重 | 保留 |
| `FinancialEventSyncCursorService` | 财务事件完整提交水位 | 保留 |
| `StrategyFillSyncCursorService` | 交易对成交历史连续区间水位 | 保留 |
| `TradeHistoryCollectionLeaseService` | 历史成交采集跨节点互斥与 fencing | 保留 |
| `OrderLedgerService` | 订单事实单调持久化 | 保留 |

- 已读取目标分支生产源码、Mapper XML 和关键测试；通过 `TradingReconciliationService` 的明确调用链确认上述关系。
- 本轮未完成全部 controller、前端、配置、反射注册和所有测试引用扫描；没有对任何类型作全仓零引用声明。
- 未发现可安全删除或合并的实现；本轮没有修改业务代码。
- 未运行 Maven 编译、单元测试、MySQL 集成测试或 CI。
- 下一步可继续核查财务事件、成交、订单与交易周期投影的重复持久化/归属逻辑，重点检查 `TradeCycleProjectionService`、`StrategyFillJournalService`、`QuantFinancialEventMapper` 的写入边界，避免把原始事实账本、策略归属账本和 UI 交易周期投影误合并。


## 20. 成交事实、策略归属账本、财务事件与交易周期投影边界复核（2026-12-17）

复核基线：目标分支 `refactor/strategy-isolation-kline-20261205`，本轮读取时 HEAD 为 `9f7d90c3eeb57155769759381b0624a3c6b5c5d2`。本节重点检查 `TradeCycleProjectionService`、`StrategyFillJournalService`、`QuantFinancialEventMapper` 及其 Mapper XML，判断字段重叠是否构成重复事实源。

### 20.1 `quant_trade`：完整成交主账本

读取文件：
- `account/domain/QuantTrade.java`
- `account/mapper/QuantTradeMapper.java`
- `reconcile/TradingReconciliationService.java`

源码确认：
1. `QuantTrade` 对应 `quant_trade`，以账户、交易对和交易所成交 ID 识别成交，保存完整成交的订单 ID、买卖方向、持仓方向、数量、价格、手续费、手续费资产、已实现盈亏和成交时间。
2. `TradingReconciliationService` 从严格成交采集结果创建该实体；完整成交事实先经字段校验，再插入主账本。LIVE 下会先由 `StrategyFillJournalService` 保存/核对原始观察事实，随后才写主成交账本；TESTNET 对完整成交仅尝试补充已有 Journal，不会无条件为每笔完整成交创建 Journal。
3. `quant_trade` 还承载策略 ID/实例 ID 的可空归属字段。归属缺失可由后续精确订单意图分配补齐，但已有冲突归属不会被覆盖。

**判断：** `quant_trade` 是完整成交的主查询账本和交易周期投影的基础事实源，不能由策略分配表或交易周期投影替代。

### 20.2 `quant_strategy_fill_journal` 与策略分配账本：字段重叠，但处理语义不同

读取文件：
- `execution/StrategyFillJournalService.java`
- `execution/StrategyFillJournalRecord.java`
- `execution/StrategyFillAllocationService.java`
- `execution/mapper/StrategyFillJournalMapper.java`
- `mapper/quant/StrategyFillJournalMapper.xml`

源码确认：
1. Journal 以 credential + symbol + exchangeTradeId 保存首次观察到的交易所成交事实及归属处理状态（CAPTURED、WAITING_ORDER、PENDING_FACTS、ATTRIBUTED、CONFLICT）；首次事实不被后续冲突观察覆盖，缺失字段只能通过带冲突条件的更新补齐。
2. LIVE 可以在本地完整成交记录形成前先捕获原始成交；订单或必要事实未到齐时保留待归属记录，后续只通过精确订单身份重试。Journal 的 unresolved 计数也参与 LIVE 对账降级门禁。
3. `StrategyFillAllocationService` 将完整成交绑定到精确策略订单意图、策略实例、LONG/SHORT、OPEN/CLOSE 和 position cycle key；已存在分配必须逐字段一致，否则抛出冲突，不覆盖旧归属。它记录不可变的策略分配事实，而非单纯的“是否处理过”状态。
4. `StrategyFillJournalService.attribute()` 协调 Journal、策略分配和 `quant_trade` 的策略归属回填；精确身份及事务边界保证三者一致。Journal 还保留无法安全进入主成交/分配账本的原始观察与冲突证据。

**判断：** Journal 与策略分配表均包含部分成交字段，`quant_trade` 也保存完整成交字段，但三者分别承担原始观察/隔离状态、不可变策略周期分配、完整成交主账本。它们不是可直接合并的重复表。删除 Journal 会失去 LIVE 早期捕获和未归属/冲突门禁；删除策略分配会失去严格的逐成交策略周期归属；删除 `quant_trade` 则破坏账户级成交主账本。均保留。

### 20.3 `TradeCycleProjectionService`：从主成交事实构建可重建读模型

读取文件：
- `execution/TradeCycleProjectionService.java`
- `account/mapper/TradeCycleMapper.java`
- `mapper/quant/TradeCycleMapper.xml`
- `account/TradeCycleAssembler.java`
- `account/controller/TradeCycleController.java`
- `account/service/TradeCycleQueryService.java)

调用与数据流确认：
1. `TradeCycleProjectionService` 由 `TradingReconciliationService` 在成交/订单事实提交后标记账户-symbol scope dirty，并在适当路径同步执行 `projectNow()`；调度器负责失败重试。LIVE Journal 重试若改变投影事实，也会在同一事务内标记 dirty。
2. `TradeCycleMapper.selectSourceFillsPage` 以 `quant_trade` 为主表分页读取完整成交，左连接 `quant_order`、策略订单意图、预派发意图、执行记录及 Journal，补齐持仓方向、开平仓角色、周期 key、手续费/盈亏和来源冲突证据。
3. `TradeCycleAssembler` 将源成交组装成交易周期及周期成交明细；结果写入带 projection generation 的 `quant_trade_cycle` 和 `quant_trade_cycle_fill`。scope 通过 dirty/projected version、build token 和 lease fencing 控制 staging 代构建，只有完整代成功后才切换 active generation；旧代由独立清理任务分批回收。
4. `TradeCycleController` 只提供受权限保护的只读分页 API；`TradeCycleQueryService` 只查询当前 active generation，并返回不完整/推断计数。没有证据表明交易周期投影反向成为成交事实写入源。

**判断：** `quant_trade_cycle` / `quant_trade_cycle_fill` 是 UI 交易历史的物化读模型，具备独立的查询形态、重建代际、完整性状态及切换机制。它们重复保存部分成交数值是为周期聚合与分页读取服务，不构成重复事实源。保留。

### 20.4 `quant_financial_event`：独立的交易所收入/资金流水

读取文件：
- `finance/domain/QuantFinancialEvent.java`
- `finance/mapper/QuantFinancialEventMapper.java`
- `mapper/quant/QuantFinancialEventMapper.xml`
- `reconcile/TradingReconciliationService.java`

源码确认：
1. `QuantFinancialEvent` 保存 Binance income 事件，包括资金费、手续费、已实现盈亏、返佣和划转等；以 event identity key 按交易所财务流水身份幂等写入，并保存交易所明确提供的 exchangeTradeId。
2. `TradingReconciliationService.syncFinancialEvents()` 从严格收入采集器写入财务事件；若存在精确匹配的 `quant_trade`，可补充策略归属。Mapper XML 中的 `backfillStrategyAttributionFromExactTrades` 仅按 credential + symbol + exchangeTradeId 精确补齐空归属，不覆盖已有非空归属冲突。
3. 财务事件有独立的完整性采集和提交游标；冲突时不推进收入游标。该 Mapper 的自定义 XML 方法不是死代码，且接口继承的 BaseMapperPlus 仍提供实体通用持久化能力。

**判断：** 财务事件与成交事实的手续费/已实现盈亏字段存在经济含义上的重叠，但数据来源、事件身份和用途不同：成交接口描述逐笔成交及其成交级费用/盈亏，income 接口描述交易所收入流水（还包括资金费、返佣、划转等）。两者不应合并删除。下游财务汇总若同时跨表累加 COMMISSION/REALIZED_PNL 与成交表相同口径字段，必须按明确的权威来源去重，避免双重计入；本轮没有审查所有财务报表/前端汇总公式，不能断言不存在此类展示层重复计算。

### 20.5 本轮结论与证据边界

| 组件/表 | 事实职责 | 处置 |
|---|---|---|
| `quant_trade` | 完整成交主账本 | 保留 |
| `quant_strategy_fill_journal` | LIVE 原始成交捕获、归属重试与冲突隔离 | 保留 |
| 策略成交分配账本 | 不可变的策略实例/持仓周期逐笔分配 | 保留 |
| `quant_trade_cycle` / `quant_trade_cycle_fill` | 可重建的交易周期 UI 物化读模型 | 保留 |
| `quant_financial_event` | 独立 Binance 收入/财务事件账本 | 保留 |
| `QuantFinancialEventMapper.backfillStrategyAttributionFromExactTrades` | 精确成交身份下的空归属补齐 | 保留 |

- 已读取目标分支对应生产源码、关键 Mapper 接口/XML，并沿 `TradingReconciliationService` → Journal/成交/收入写入 → 周期投影 → 只读查询路径核对职责。
- 未完成所有财务报表、前端组件、导出任务和外部消费者的跨表聚合扫描；手续费/已实现盈亏是否在某个具体页面重复累计仍需专项核查。
- 本轮未发现可安全删除或合并的生产实现；没有修改业务代码或 SQL。
- 未运行 Maven 编译、单元测试、MySQL 集成测试或 CI。
- 下一步建议专项检查财务事件与成交账本的查询/汇总消费者，确认同一 COMMISSION、REALIZED_PNL 是否被跨表重复计入；随后再转入其余 B 类候选和 C 类重复治理。


### 20.6 交易查询 API 与财务事件读侧的补充检查

继续读取：
- `account/controller/QuantAccountQueryController.java`
- `account/mapper/TradeHistoryMapper.java`
- `mapper/quant/TradeHistoryMapper.xml`
- `account/domain/vo/TradeHistoryFill.java`
- `finance/domain/vo/QuantFinancialEventVo.java`

补充确认：
1. `QuantAccountQueryController` 的 `/quant/trade/{credentialId}/page` 和 `/quant/trade/page` 直接分页查询 `quant_trade`，提供原始逐笔成交明细；`TradeCycleController` 的 `/quant/trade-history/page` 则查询活动 generation 的聚合交易周期。两者分别服务逐笔明细和持仓周期历史，不是相同粒度的重复 API。
2. `TradeHistoryMapper` 当前定义的两个查询分别用于发现账户历史交易对、定位成交存在但本地订单事实缺失/不完整的订单 ID；在 `TradingReconciliationService` 中用于历史恢复，不是旧版交易历史页面查询。
3. `TradeHistoryFill` 继承 `QuantTrade` 并增加订单来源、周期 key、杠杆/精度/成交后余额快照字段；本轮没有取得足够的完整生产引用证据来判断该 DTO 是否仍被使用，因此不将其列为可删除项。
4. 在本轮读取的后端 quant 模块文件树中未发现专门的财务事件 Controller/QueryService；`QuantFinancialEventVo` 存在，但当前已确认的显式写入/补归属路径位于 `TradingReconciliationService`。这只是当前模块路径和已读取调用链的观察，不等于证明其他模块、通用 Mapper 调用、前端或外部消费者均不存在。

**补充判断：** 原始成交分页与交易周期分页应继续并存；`TradeHistoryMapper` 的历史恢复查询不是可由交易周期投影替代的旧查询。财务事件的实际读侧仍是待补证项，不能仅凭未发现专用 Controller 就删除 VO、Mapper 或财务事件表。


### 20.7 财务事件读侧与跨表重复累计专项检查

本轮同步检查前端仓库 `dongsilong/AiQuant-ui` 的同名目标分支 `refactor/strategy-isolation-kline-20261205`，以及后端财务 Mapper/VO。

**前端实际查询路径：**
1. `src/api/quant/trade-history.ts` 只请求 `GET /quant/trade-history/page`，类型 `TradeHistoryRecord` 中的 `commission`、`realizedPnl` 来自交易周期投影字段。
2. `src/views/quant/trade-history/index.vue` 展示周期级手续费和盈亏，并明确手续费按资产分别汇总，不跨资产相加；该页面没有请求 `quant_financial_event`。
3. `src/views/quant/trades/index.vue` 通过 `listAccessibleTrades` 展示逐笔成交的 `commission` 和 `realizedPnl`，数据对应 `quant_trade`；没有与财务事件表做客户端合并。
4. `src/views/quant/account/index.vue` 中成交明细列的手续费/已实现盈亏同样是成交查询数据；账户未实现盈亏来自账户/持仓快照，不是财务事件汇总。
5. 当前目标分支的前端量化 API/页面文件树中没有独立财务事件 API 或财务流水页面文件。该结论限于此仓库目标分支已检索到的量化页面和 API 路径，不能排除未来动态路由、外部系统或其他仓库消费者。

**后端读取边界：**
1. `QuantFinancialEventMapper` 仅显式声明 `backfillStrategyAttributionFromExactTrades`；XML 仅定义该 UPDATE，按 credential + symbol + exchangeTradeId 精确补齐空策略归属，不覆盖已知归属。
2. `QuantFinancialEventVo` 通过 `BaseMapperPlus<QuantFinancialEvent, QuantFinancialEventVo>` 声明为通用 VO 类型，但本轮未找到专门的财务事件 Controller/QueryService 或前端 API 调用。通用 Mapper 继承能力本身不足以证明 VO 有业务消费者，也不足以证明可以安全删除。
3. `quant_financial_event` 当前已确认的生产用途是收入事实持久化、幂等身份维护、收入同步游标完整性和精确成交归属补齐；没有证据显示它被用于当前交易历史页面的金额累计。

**重复累计判断：**
- 当前两个可见历史页面分别读取 `quant_trade` 或 `quant_trade_cycle`，而周期投影的来源是 `quant_trade`；没有发现页面同时读取 `quant_financial_event` 再叠加相同的 COMMISSION/REALIZED_PNL。
- 因此，在已检查的后端 API 和前端量化页面范围内，未发现成交级手续费/已实现盈亏与财务事件重复计入同一页面总额的证据。
- 这不是对全系统财务报表的绝对证明：未扫描外部报表、导出任务、BI/SQL脚本、其他服务或动态消费者。后续若增加财务汇总，应明确同一经济事件的权威来源，不能简单把成交级 commission/realizedPnl 与 income 类型 COMMISSION/REALIZED_PNL 跨表相加。

**处置：** 不删除 `QuantFinancialEvent`、`QuantFinancialEventMapper` 或 `QuantFinancialEventVo`；不改业务代码。前两者承担仍在运行的财务事实采集/补归属，VO 暂无显式消费者但受通用 Mapper 类型绑定影响，需在完整泛型/反射调用扫描后再决定是否清理。当前未发现可安全合并的财务读写实现。


### 21. TradeHistoryFill 与 QuantAccountSnapshotVo 的引用/映射专项复核

本轮基于目标分支 `refactor/strategy-isolation-kline-20261205`，核查两个候选类型的定义、直接 Mapper 关系、XML 映射以及账户查询入口。

**21.1 TradeHistoryFill**

读取：
- `account/domain/vo/TradeHistoryFill.java`
- `account/mapper/TradeHistoryMapper.java`
- `resources/mapper/quant/TradeHistoryMapper.xml`

源码事实：
1. `TradeHistoryFill` 继承 `QuantTrade`，附加 reduceOnly、operationType、positionCycleKey、leverageSnapshot、priceTickSizeSnapshot、postFillWalletBalance、postFillBalanceAt 等字段。
2. `TradeHistoryMapper` 导入了 `TradeHistoryFill`，但接口的两个方法分别返回 `List<Long>` 与 `List<String>`，没有方法以该类型作为返回值或参数。
3. 对应 XML 仅有 `selectHistoricalSymbolsByCredential`（resultType 为 String）和 `selectOrderIdsMissingOrderFacts`（resultType 为 Long），没有 resultType/resultMap 指向 `TradeHistoryFill`。
4. 当前已读取的 `TradingReconciliationService` 历史恢复查询路径使用 Mapper 返回的交易对和订单 ID，不需要构造该 DTO。

**判断：** Mapper 中的 import 是目前可见的唯一关联，但并不构成运行时使用。该 DTO 是高疑似孤立类型；不过本轮没有完成 334 个量化生产 Java 文件及全仓 XML、反射、序列化、外部调用的完整符号扫描，不能将“当前已检查路径未使用”扩大为“全仓零引用”。

**处置：** 暂不删除 DTO，也不顺手删除 Mapper 中的 import；待完整符号扫描确认后再做最小清理。

**21.2 QuantAccountSnapshotVo**

读取：
- `account/domain/vo/QuantAccountSnapshotVo.java`
- `account/domain/QuantAccountSnapshot.java`
- `account/mapper/QuantAccountSnapshotMapper.java`
- `account/controller/QuantAccountQueryController.java`
- 公共 `MapstructUtils` 实现

源码事实：
1. `QuantAccountSnapshotVo` 标注 `@AutoMapper(target = QuantAccountSnapshot.class)`，具备 MapStruct Plus 生成实体/VO 转换映射的声明。
2. `QuantAccountSnapshotMapper` 继承 `BaseMapperPlus<QuantAccountSnapshot, QuantAccountSnapshot>`，泛型第二参数是实体本身，并未绑定 `QuantAccountSnapshotVo`。
3. 已检查的账户查询 Controller 直接使用 `QuantAccountSnapshot` 实体进行查询及日基线读取，没有使用该 VO。
4. 公共 `MapstructUtils.convert(source, desc)` 是运行时通用转换入口；仅凭 VO 上存在 `@AutoMapper`，不能推断它必然有业务消费者。反过来，未在已检查 Controller 中发现调用也不能证明其他模块没有通过通用转换器使用该类型。
5. 本轮没有取得全仓 `MapstructUtils.convert`、`Converter.convert`、生成映射类、反射类型注册和 API 返回模型的完整调用清单。

**判断：** `QuantAccountSnapshotVo` 没有被当前账户 Mapper 泛型或已检查 Controller 使用，是高疑似未使用 VO；但 `@AutoMapper` 声明使生成映射路径成为必须排除的检查项，当前证据不足以安全删除。

**处置：** 保留 VO 和注解，不修改账户查询或 Mapper 泛型。后续需完成所有 `MapstructUtils.convert` / `Converter.convert` 目标类型及生成映射注册检查。

**21.3 本轮范围与验收边界**
- 已核对上述两个类型定义、直接 Mapper、对应 XML、账户 Controller 的已检查调用路径及通用转换器实现。
- GitHub 目标分支递归树显示量化模块有 334 个生产 Java 文件；本轮没有逐个读取并扫描全部文件，也没有完成全仓 XML、测试、反射、序列化、外部系统消费者扫描。
- GitHub Code Search 对这两个符号返回 0 条且标记 `incomplete_results=true`，因此不能把该结果作为零引用证据。
- 未删除任何类型或业务代码；未修改 SQL、数据库结构或 API。
- 未运行 Maven 编译、单元测试、集成测试或 CI。

**结论：** 两者均进入“待全仓引用扫描确认”的高疑似候选清单，不进入可直接删除清单。下一步应继续审计其他 B 类候选，并在具备完整仓库检索能力后集中完成符号引用扫描，再决定是否清理。


### 22. AccountPositionCycleFill 与新交易周期投影模型的职责/映射复核

本轮继续核查 `AccountPositionCycleFill`，重点区分“字段相似”与“同一数据模型可替换”。

读取：
- `account/domain/vo/AccountPositionCycleFill.java`
- `account/domain/vo/TradeCycleSourceFill.java`
- `account/domain/vo/TradeCycleFillRecord.java`
- `account/TradeCycleAssembler.java`
- `account/mapper/TradeCycleMapper.java`
- `resources/mapper/quant/TradeCycleMapper.xml`
- `TradeCycleMapperSqlContractTest.java`
- `TradeCycleAssemblerTest.java`

**22.1 当前模型链路**

1. `TradeCycleMapper.selectSourceFillsPage` 的返回类型为 `List<TradeCycleSourceFill>`。
2. `TradeCycleMapper.xml` 对应查询的 resultType 明确为 `org.dromara.quant.account.domain.vo.TradeCycleSourceFill`，SQL 从 `quant_trade` 读取成交事实，并关联订单、策略订单意图、预派发意图、执行记录及成交 Journal，补充开平仓角色、持仓周期 key、冲突状态和策略实例归属。
3. `TradeCycleProjectionService` 将来源页交给 `TradeCycleAssembler`，后者生成 `TradeCycleRecord` 与 `TradeCycleFillRecord`，写入活动 generation 的周期投影。
4. `TradeCycleAssemblerTest` 使用 `TradeCycleSourceFill` 验证组装；`TradeCycleMapperSqlContractTest` 是 SQL 合同测试文件。本轮读取的两个测试中均没有 `AccountPositionCycleFill` 符号。
5. `TradeCycleFillRecord` 是投影后的周期分配记录，与来源 DTO 不同，也不承担账户成交后余额快照的读取职责。

**22.2 AccountPositionCycleFill 的字段与风险**

`AccountPositionCycleFill` 自身包含成交身份、账户/交易对、方向、数量、价格、手续费、已实现盈亏，以及杠杆、价格 tick size、成交后钱包余额和观测时间等快照字段。

这些字段与 `TradeCycleSourceFill` 有部分重叠，但并不等价：
- 新来源模型额外表达 exchangePositionSide、fillRole、positionCycleKey、reduceOnly、closePosition、订单累计成交量、sourceConflict、strategyInstanceId 等周期重建所需事实。
- 旧模型包含 leverageSnapshot、priceTickSizeSnapshot、postFillWalletBalance、postFillBalanceAt；这些字段未出现在当前 `TradeCycleSourceFill` 中。
- 因此不能仅因两个类型都含成交字段，就将其中一个替换为另一个；若快照字段仍有外部消费者，删除旧模型可能造成信息能力丢失。

**22.3 当前映射证据**

1. 当前周期 Mapper XML 的来源查询 resultType 指向 `TradeCycleSourceFill`，未映射为 `AccountPositionCycleFill`。
2. `TradeCycleMapper` 接口也未声明 `AccountPositionCycleFill` 参数或返回值。
3. 本轮读取的周期组装测试使用 `TradeCycleSourceFill`，没有使用 `AccountPositionCycleFill`。
4. 本轮没有完成 334 个量化生产 Java 文件、全部 Mapper XML、其他模块、反射/序列化及外部 API 的全符号扫描，因此不能宣称 `AccountPositionCycleFill` 全仓零引用。

**判断：** `AccountPositionCycleFill` 与现行周期投影链路没有直接 Mapper/XML 映射关系，属于高疑似遗留 DTO；但其独有的成交后账户余额、杠杆和价格精度快照字段意味着不能按字段重叠直接删除，也不能将其快照能力误认为已由新周期投影覆盖。

**处置：** 保留类型，不修改生产代码。下一步应专门追踪 `postFillWalletBalance`、`postFillBalanceAt`、`leverageSnapshot`、`priceTickSizeSnapshot` 的写入/读取链路，以及 DTO 的完整 Java/XML/JSON/反射引用；若字段确实无消费者，再将 DTO 与其历史快照能力作为一个整体评估退役，不能只删类而遗留无主字段。

**22.4 验收边界**
- 已确认现行周期投影使用 `TradeCycleSourceFill` → `TradeCycleAssembler` → `TradeCycleFillRecord` 的类型链路。
- 已确认当前 `TradeCycleMapper.xml` 不映射 `AccountPositionCycleFill`。
- 未完成全仓引用扫描；未删除代码；未修改 SQL/数据库。
- 未运行编译、测试或 CI。


**22.5 独有快照字段的实际持久化链路补查**

进一步检查 `QuantOrder`、`QuantOrderMapper`、`QuantOrderMapper.xml`、`OrderLedgerService` 与 `TradingReconciliationService`，并对照基准结构文件 `script/sql/quant/quant_db_表结构.sql`：

1. `leverageSnapshot`、`priceTickSizeSnapshot`、`postFillWalletBalance`、`postFillBalanceAt` 四个字段均在 `QuantOrder` 实体中有正式属性；基准表结构将其持久化在 `quant_order`，并非 `quant_trade`。
2. `OrderLedgerService.upsert(..., leverageSnapshot, priceTickSizeSnapshot)` 在开仓订单首次写入时冻结杠杆与价格 tick size；已有快照非空时不覆盖。
3. `QuantOrderMapper.mergeExchangeFactIfMonotonic` 的 XML 使用 `COALESCE(leverage_snapshot, #{fact.leverageSnapshot})` 和 `COALESCE(price_tick_size_snapshot, #{fact.priceTickSizeSnapshot})`，用于在单调合并交易所订单事实时补齐空快照，不覆盖已冻结值。
4. `TradingReconciliationService` 在成交后尝试核实钱包余额：先调用 `claimPostFillBalanceSnapshot` 进行限频/时间门禁，再读取账户快照，最后调用 `savePostFillBalanceSnapshot` 更新 `quant_order.post_fill_wallet_balance` 和 `post_fill_balance_at`。该余额是成交后账户钱包余额观测，不代表该笔交易单独造成的余额变化；失败不会影响订单或持仓处理。
5. `AccountPositionCycleFill` 包含上述四个字段，但当前 `TradeCycleSourceFill`、`TradeCycleFillRecord`、`TradeCycleRecord` 和周期投影 SQL 不包含这些快照字段。当前投影的来源查询虽连接 `quant_order`，但没有将上述四列映射到来源 DTO。
6. `quant_trade_close_equity` 另存平仓订单完成后的账户权益、钱包余额和未实现盈亏；这与订单级成交后钱包余额快照不是同一粒度，不能互相替代。

**更新后的判断：** 四个快照字段并非废弃数据能力，它们仍由 `quant_order` 实体、订单账本合并逻辑和成交后余额核实流程承载。现有证据表明 `AccountPositionCycleFill` 只是把这些订单快照字段复制到一个旧 DTO 的形态；当前交易周期投影没有使用该 DTO，也没有承接这些字段。不能据此删除 `QuantOrder` 中的快照字段或其写入链路。DTO 本身仍为高疑似孤立，但需以完整全仓引用扫描确认后才能删除。

**证据限制：** GitHub Code Search 对这些符号的查询均返回 `incomplete_results=true`，不能作为零引用证明。本轮逐项读取了核心生产写入链路和 Mapper XML，但没有逐个扫描全部 334 个量化生产 Java 文件、全部其他模块、测试、动态反射或外部消费者。


**23. QuantAccountSnapshotVo 与 MapStruct Plus 转换路径复核**

本轮检查 `QuantAccountSnapshotVo`、`QuantAccountSnapshot`、`QuantAccountSnapshotMapper`、`QuantAccountQueryController`、通用 `MapstructUtils` 以及根 POM 的注解处理器配置：

1. `QuantAccountSnapshotVo` 通过 `@AutoMapper(target = QuantAccountSnapshot.class)` 声明从 VO 到实体的映射关系；根 POM 明确配置 `mapstruct-plus-processor` 和 `lombok-mapstruct-binding` 注解处理器。因此该注解不是普通注释，编译期间会参与映射代码生成，不能仅凭没有 Mapper 接口引用就判定它无效。
2. `QuantAccountSnapshotMapper` 的泛型是 `BaseMapperPlus<QuantAccountSnapshot, QuantAccountSnapshot>`，持久化入口使用实体，不直接绑定 VO。
3. 已读取的 `QuantAccountQueryController` 账户快照查询路径直接使用 `QuantAccountSnapshot` 实体；当日基线查询也直接投影实体字段，没有使用 `QuantAccountSnapshotVo`。
4. `MapstructUtils` 持有 Spring 注入的 MapStruct Plus `Converter`，提供按源对象和目标 Class、目标实例、集合以及 Map 转换的通用入口。它使得转换调用可能不显式出现 VO 类名（例如目标类型通过泛型或运行时 Class 传入），因此简单文本引用扫描不足以排除动态转换路径。
5. 当前没有拿到可验证的完整生成源码（例如 `target/generated-sources/annotations`）或编译期映射注册清单；也没有完成所有模块中 `MapstructUtils.convert` 的调用点及反射/序列化/API消费者全量扫描。GitHub Code Search 对指定符号的结果不完整，不能作为零引用证据。

**当前判断：** `QuantAccountSnapshotVo` 是高疑似未使用 DTO，但尚不能认定死代码。注解处理器确实启用，映射声明会影响编译生成；在确认没有任何转换调用、API输出、反射注册和外部消费者前，不删除该 VO，也不移除 `@AutoMapper`。账户快照实体、Mapper 和 Controller 当前有明确生产用途，应保留。

**下一步证据要求：** 在可运行 Java 25/Maven 的仓库工作区执行编译，检查生成的 MapStruct Plus 实现与 Converter 注册；同时对全仓 `MapstructUtils.convert` 调用及目标类型进行静态扫描。当前远程 GitHub 读取环境无法提供生成目录，也不能运行该构建，因此本节结论保持“待全量确认”。


### 24. QuantFinancialEventVo 与 BaseMapperPlus 运行时泛型映射复核

本轮继续复核第20节保留的 `QuantFinancialEventVo`，重点检查它是否只是声明了泛型但没有实际框架能力，以及财务事件同步链路是否消费该 VO。

**读取范围：**
- `finance/domain/vo/QuantFinancialEventVo.java`
- `finance/domain/QuantFinancialEvent.java`
- `finance/mapper/QuantFinancialEventMapper.java`
- `resources/mapper/quant/QuantFinancialEventMapper.xml`
- 公共 `BaseMapperPlus.java`
- `StrictBinanceIncomeCollector.java`
- `TradingReconciliationService.java`（重点检查财务事件写入/补归属路径）
- `QuantFinancialEventMapperSqlContractTest.java`
- `StrictBinanceIncomeCollectorTest.java`

**24.1 Mapper 泛型不是无效声明**

1. `QuantFinancialEventMapper` 继承 `BaseMapperPlus<QuantFinancialEvent, QuantFinancialEventVo>`，第二泛型明确绑定该 VO。
2. `BaseMapperPlus.currentVoClass()` 通过 `GenericTypeUtils.resolveTypeArguments` 解析 Mapper 的实体/VO 泛型，并使用 `ClassValue` 缓存；这不是只供 IDE 使用的静态类型标注。
3. `BaseMapperPlus` 提供 `selectVoById`、`selectVoByIds`、`selectVoByMap`、`selectVoOne`、`selectVoList`、`selectVoPage` 等默认方法。未显式传入目标类型的重载会调用 `currentVoClass()`，再通过 `MapstructUtils.convert` 转换实体为 VO。
4. 因此，`QuantFinancialEventVo` 已经是财务事件 Mapper 的运行时泛型映射目标。此前“没有专门 Controller/QueryService”只能说明尚未发现显式业务查询入口，不能把它等同于 VO 与 Mapper 完全无关。

**24.2 当前可见的财务事件生产链路**

1. `StrictBinanceIncomeCollector` 负责取得完整、有限区间的 Binance income history；分页饱和时递归拆分，达到毫秒精度仍饱和则拒绝确认完整性；按 incomeType 与交易所流水身份去重，处理 tranId=0 的稳定事实指纹。
2. `TradingReconciliationService` 将采集到的 income facts 写入 `QuantFinancialEvent`，按幂等身份查找/插入或校验已有事实；若存在精确 tradeId 关联，则补充策略归属。已知财务事实冲突会阻止游标前进；兼容旧时区数据的修复仅在其他不可变字段一致时执行。
3. `FinancialEventSyncCursorService` 对完整收入历史水位执行单调推进，先尝试 CAS 更新，再处理并发首次插入；不能证明水位推进时抛出异常。
4. `QuantFinancialEventMapper.xml` 的自定义 SQL 只定义精确成交身份匹配下的策略归属补齐；SQL 合同测试验证 credential、symbol、exchangeTradeId 三重身份和不覆盖已有非空归属。
5. `StrictBinanceIncomeCollectorTest` 覆盖分页饱和拆分、同 tranId 不同 incomeType、毫秒级仍饱和、缺失/越界时间、零 tranId 指纹去重、可选 tradeId 保留、冲突 tradeId 和负 tranId 等场景。这里只读取了测试源码，没有执行测试。

**24.3 VO 消费者证据与边界**

- 已证明：VO 是 Mapper 的真实泛型参数，且框架默认查询转换方法会在调用时动态解析并使用它；不能把它归类为“没有任何运行时关联的孤立 DTO”。
- 尚未证明：生产代码是否实际调用了该 Mapper 的任一 `selectVo*` 方法。当前读取的财务事件同步路径主要通过实体执行 `insert`、`updateById` 等写操作；没有发现该路径调用 VO 查询方法。
- 当前目录树中没有发现专用财务事件 Controller，但这不能排除其他模块、内部服务、动态 Mapper 调用或外部 API 消费。
- 未完成全仓 Mapper 调用点、所有模块 `selectVo*` 调用、序列化/反射和外部消费者扫描；GitHub Code Search 的不完整结果不能作为零引用证明。

**判断与处置：**

`QuantFinancialEventVo` 不是可直接删除的死 DTO：它被明确绑定为 `BaseMapperPlus` 的运行时 VO 类型，并具备完整的通用实体转 VO 查询能力。现阶段尚未找到生产调用者，但“框架能力已绑定”与“业务调用者存在”是两个不同命题。保留 VO、`@AutoMapper` 和 Mapper 泛型，不改财务事件写入/同步链路；后续只有在全仓确认没有任何 `selectVo*` 使用、API 输出或外部消费者后，才评估是否将 Mapper 泛型改为实体或删除 VO。

**验收边界：**
- 已核实 Mapper 泛型解析与通用 VO 查询转换实现。
- 已核实财务事件事实采集、持久化、精确成交归属补齐及水位推进的关键职责。
- 未执行 Maven 编译、单元测试、集成测试或 CI；未修改业务代码、SQL 或数据库。


### 25. StrictBinanceTradeCollector 与成交完整性证明链路复核

本节核查账户级/逐订单成交收集是否重复，及其与成交原始事实、策略归属和持仓投影职责的边界。

**25.1 生产调用与调度入口**

1. `StrictBinanceTradeCollector` 由 `TradingReconciliationService` 构造注入；本轮目录树与目标文件检索中，未发现其他生产类直接注入该 Collector。
2. 手动历史同步先采集历史订单，按订单生命周期估算逐单查询成本，再与账户级时间窗口查询成本比较，选择 `collectByOrders` 或 `collect`。两者是同一手动同步流程的查询策略分支，不是两套并行落账服务。
3. 周期对账的 `syncHistoricalSymbolFacts` 按 credential + symbol 获取历史采集租约，读取成交游标，限制单轮成交回补窗口；在完整收集后同步订单/成交事实，再推进对应游标。超出 Binance 保留期、查询延期或收集失败时不应将缺失历史当作完整结果推进。
4. `TradingReconciliationService.syncTrades` 承担主成交账本写入：以 credential/symbol/exchangeTradeId 定位成交；校验不可变成交事实；LIVE 先写入/核验原始成交日志，再按精确订单来源归属；冲突隔离；成功归属后触发成交生命周期与周期投影标脏。该职责不属于 Collector。

**25.2 两种查询策略的差异**

- `collect(credential, symbol, from, to)`：按最多 6 天时间片调用账户级成交查询；单页达到 1000 条则递归二分时间范围；达到毫秒精度仍饱和、响应为空/不可用、超过 10,000 次查询或成交身份冲突时失败；按 tradeId 去重并按成交时间排序。它适合账户级时间区间回补，但自身不按订单累计成交量逐单核对。
- `collectByOrders(...)`：对输入订单校验 symbol/orderId/累计成交量，跳过明确无成交订单；按订单生命周期裁剪查询范围，再通过 `ExchangeHistoryCollector.collect` 分段查询订单成交；校验每笔成交的 tradeId、orderId、symbol、时间和正成交量；跨订单查询按 tradeId 去重并拒绝冲突；当订单创建/更新时间均完整落在请求区间时，额外要求收集成交量等于订单累计成交量。
- 逐订单模式的数量核对是账户级时间查询没有实现的额外校验；账户级查询则避免逐订单大量请求。手动同步按估算请求量择优使用，属于互补策略，不应合并成一个丢失各自约束的简单查询方法。
- 两个模式均拒绝静默接受达到分页上限但无法继续拆分的结果。逐订单模式还受全局查询预算限制；底层 `ExchangeHistoryCollector` 对每次区间收集有独立分页/拆分预算及请求延期短重试。

**25.3 与回放、账本及归属的职责边界**

1. `StrictBinanceTradeCollector` 只收集并验证交易所查询结果的范围/分页/订单关联完整性，不负责认定策略归属，也不直接写账本。
2. `TradingReconciliationService.syncTrades` 负责订单来源匹配、`quant_trade` 主账本持久化、LIVE 原始成交日志与策略归属协调，以及成交生命周期回调。
3. `StrategyFillReplayService` 是显式、有限批次的策略持仓投影回放边界：要求调用方提供 `completeHistoryVerified`，先对整批成交完成订单来源预检，再逐笔调用 `StrategyPositionProjectionService`。本轮未在上述对账服务中发现其调用；它不能替代 Collector，也不能替代 `syncTrades` 的主账本写入。
4. `ConfirmedTradeFill` 是已核验策略成交的通知事件值对象，构造器校验身份、方向、角色、数量和价格；它不是交易所历史采集器或账本实体。
5. 目前没有证据表明这些类实现了重复的同一职责；删除其中任一组件都会丢失独立边界。

**25.4 保留的待确认边界**

- `collectByOrders` 仅在订单 createTime 与 updateTime 均存在且完整落在请求区间时比较全生命周期累计成交量；订单时间缺失或请求区间只覆盖订单生命周期一部分时，不进行全生命周期数量比较。这避免把区间截断误判为缺失成交，但也意味着调用方不能把该数量核对误解为所有订单都已完成全生命周期核验。
- `collect` 的分页完整性证明基于交易所时间区间查询结果未饱和；它没有额外逐订单成交量核对。手动同步的账户级查询分支因此依赖完整区间查询与订单历史的共同边界，不能宣称具备逐单数量核验。
- `StrategyFillReplayService` 的 `completeHistoryVerified` 是调用方传入的布尔前置条件，不是 Collector 返回的不可伪造证明对象；其调用者必须承担证明来源责任。当前未发现它与主对账流程接线，不能假设主对账自动执行该回放。
- 未做完整外部调用方/跨模块扫描，以上“未发现其他生产调用”仅限本轮可见目标分支目录树及读取文件。

**判断与处置：**

`StrictBinanceTradeCollector` 是实际注入 `TradingReconciliationService` 的生产组件，账户级和逐订单两种模式职责互补。保留 Collector、`ExchangeHistoryCollector`、`TradingReconciliationService.syncTrades` 和 `StrategyFillReplayService`；不合并、不删除、不调整同步策略。本轮未发现足以证明重复实现或可安全清理的代码。

**验收边界：**
- 已静态核实 Collector 的两种查询策略、查询预算、分页饱和处理和逐单成交量校验。
- 已核实手动历史同步与周期对账中的生产调用位置，以及后续主账本/归属处理边界。
- 已核实回放服务与主对账写入不是同一职责；未证明回放服务存在生产调用者。
- 未执行 Maven 编译、单元测试、集成测试或 CI；未修改业务代码、SQL 或数据库。


### 26. LIVE 成交主账本、原始成交日志与策略分配账本职责复核

本节核查 `TradingReconciliationService.syncTrades`、`StrategyFillJournalService` 与 `StrategyFillAllocationService` 是否重复实现成交落账/策略归属，以及三者的事务一致性。

**26.1 三种账本的事实粒度不同**

1. `quant_trade`（`QuantTrade`）是账户级成交主账本。由 `TradingReconciliationService.syncTrades` 按 credential + symbol + exchangeTradeId 幂等写入，保存可用的交易所成交数值事实；同时保留可确认的 strategyId / strategyInstanceId 便于主账本查询和投影。
2. `quant_strategy_fill_journal`（`StrategyFillJournalRecord`）是 LIVE 原始成交观察与归属处理日志。它允许 commission、realizedPnl、commissionAsset 等事实暂缺，先保存首次观察值；只补齐原来为空的字段，不覆盖已知值；同一成交身份出现已知字段冲突时保留首次事实并转为 CONFLICT。其状态还区分 CAPTURED、WAITING_ORDER、PENDING_FACTS、ATTRIBUTED、CONFLICT，并提供 unresolved 查询和批量重试。
3. `quant_strategy_fill_allocation` 是策略级不可变分配事实。它不仅记录策略/实例，还记录精确订单、positionSide、fillRole、positionCycleKey、数量、价格、手续费资产、已实现盈亏和成交时间。重复分配只有在所有关键字段一致时才幂等通过；不同策略、订单、数量、价格、费用或持仓周期均拒绝覆盖。

因此，三个表中重复出现 tradeId、symbol、quantity、price 等字段是跨账本完整性核验所需的冗余，而不是同一职责重复实现。主账本保存账户成交，Journal 保存首次观察及归属处理状态，Allocation 保存经过精确策略意图证明的不可变分配。

**26.2 LIVE 与 TESTNET 的写入路径**

- 不完整成交事实：`syncTrades` 将其送入 `fillJournal.attribute` 保存或补齐 Journal；不写入数值型 `quant_trade`，也不写 Allocation。缺失费用或盈亏不会被伪装成零。
- 完整 TESTNET 成交：通过 `attributeIfPresent` 只检查是否已有早期 Journal 记录；从未观察过的完整成交不会额外创建 Journal 行。完整成交写入 `quant_trade`，策略归属按已确认订单信息合并。
- 完整 LIVE 成交：先执行 Journal capture-only，确保原始事实已记录且无冲突；再写入/核验 `quant_trade`；只有在本地成交身份与精确策略订单匹配后，才调用 Journal 的归属流程并写入 Allocation。没有明确策略订单归属的成交仍保留在账户成交主账本，但不制造策略份额。
- 周期对账在 LIVE 路径中调用 `retryPendingWithChanges`，只对已保存的待归属成交重试；重试成功或投影源字段变化时，将对应 symbol 标脏。对账降级判断还统计 unresolved Journal 数量。

**26.3 原子性、不可变性与冲突隔离**

1. `StrategyFillJournalService.attribute` 使用事务，先 capture 原始成交，再验证主账本事实和已有策略归属；随后调用 `StrategyFillAllocationService.allocate`，成功后通过带空值条件的 CAS 将 strategyId / strategyInstanceId 补入 `quant_trade`，最后将 Journal 状态置为 ATTRIBUTED。
2. Allocation 服务锁定精确本地订单（`FOR UPDATE`），核验 credential、symbol、exchangeOrderId、clientOrderId、策略实例以及不可变订单意图；要求明确 LONG/SHORT、OPEN/CLOSE、positionCycleKey 和手续费资产。Allocation 通过唯一成交身份防止重复插入；并发重复插入时进行 locking/current read，只有获胜记录全部字段一致才接受。
3. Journal XML 的 `enrichMissingFacts` 仅在现有字段为空且所有已知字段仍匹配时补值；`updateStatus` 不允许普通重试把 ATTRIBUTED 降级，也不允许从 CONFLICT 自动恢复。冲突状态可以显式覆盖其他状态，以便跨账本不一致被隔离。
4. Allocation 成功、主账本归属 CAS 回填和 Journal ATTRIBUTED 状态处于同一事务边界。MySQL 集成测试 `StrategyFillJournalTransactionMySqlIntegrationTest` 覆盖主账本归属 CAS 失败时 Allocation 与 Journal 状态回滚，以及 CAS 成功时三者共同提交；还覆盖账本审计发现缺失分配/跨账本不一致的场景。该集成测试受 `QUANT_MYSQL_URL` 环境变量控制，本轮只审查源码，未实际运行。
5. Allocation Mapper 的 `auditAccountFillLedger` 分别统计 Allocation 缺少主账本、Allocation 与主账本不匹配、LIVE 主账本缺少 Allocation、Journal 已归属但 Allocation 缺失、未归属 Journal 却已有 Allocation、Journal 与主账本事实不匹配、未决记录缺失关键事实及主账本策略身份不完整等情况。它是跨账本完整性审计，不是重复落账服务。

**26.4 发现的一处可收敛重复写入**

在 `TradingReconciliationService.syncTrades` 的 LIVE 成功归属分支中，`fillJournal.attribute(s, sourceOrder, credentialId)` 返回 ATTRIBUTED 前，`StrategyFillJournalService.attribute` 已在同一事务内通过 CAS 将主账本 `quant_trade` 的 strategyId / strategyInstanceId 写入数据库。随后 `syncTrades` 仍对先前读取的内存 `entity` 调用 `mergeStrategyAttribution(entity, sourceOrder)`，并在返回 changed 时再次 `tradeMapper.updateById(entity)`。这构成同一成功归属路径上的重复主账本 UPDATE，而不是重复 Allocation 插入。

该重复 UPDATE 当前没有证据表明会造成错误结果；事务内两次写入目标值相同，且 Allocation 唯一键和 CAS 仍提供主要安全约束。但第二次写入并不承担独立业务职责，且使用的是归属 CAS 之前读取的实体对象。建议后续在单独的小改动中删除这段二次归属合并/更新，保留 `strategyAttributionConfirmed = true` 与 `projectionDirty = true`，并增加针对 `syncTrades` LIVE 归属路径的验证，确认 Journal/Allocation/主账本三者仍原子提交。**本轮只记录该收敛点，不修改交易核心代码。**

**判断与处置：**

- 保留 `quant_trade`、`StrategyFillJournalService`、`StrategyFillAllocationService` 及两套 Mapper/XML；不合并、不删除。它们保存的事实粒度和失败语义不同。
- 保留不完整成交先入 Journal、完整 LIVE 成交先核验原始事实再进行精确策略归属的顺序。
- 将 `syncTrades` 成功归属分支中的第二次主账本归属 UPDATE 记录为一个可独立处理的最小冗余点；不在本次静态审计提交中改交易代码。
- 当前已检查目标分支目录树中对应 Java、Mapper、XML、服务测试及 MySQL 集成测试；没有完成所有外部调用者/跨模块全仓扫描，因此不将本节表述为全仓零引用证明。

**验收边界：**

- 已静态核实三种账本的职责粒度、LIVE/TESTNET 分流、唯一身份、冲突处理和主要事务边界。
- 已审查 Journal/Allocation 的 Mapper XML、服务单元测试及 MySQL 集成测试源码。
- 未运行 Maven 编译、单元测试、MySQL 集成测试或 CI；未修改业务代码、SQL 或数据库。


**26.5 重复 UPDATE 的最小修复与边界修正**

进一步结合 `StrategyFillJournalService.attribute` 的完整实现与 `TradingReconciliationTransactionTest`，确认 Journal 服务在 Allocation 成功后会自行通过 `QuantTradeMapper.update(... CAS ...)` 回填主账本归属。此前报告将同步服务中的第二次 `updateById` 判断为冗余写入，这一判断只对数据库写入层面成立；但同步服务仍需要将已确认归属刷新到当前内存 `QuantTrade entity`，供后续 `tradeFillLifecycle.onReconciledFill` 使用。

已在本轮做最小修复：
- 保留 `mergeStrategyAttribution(entity, sourceOrder)`，继续校验并刷新当前内存实体。
- 移除其后的第二次 `tradeMapper.updateById(entity)`。数据库归属仍由 `StrategyFillJournalService.attribute` 的事务内 CAS 负责。
- 保留 `projectionDirty = true`，不改变周期投影标脏行为。
- 将 `liveMainTradeBackfillsStrategyAttributionOnlyAfterAllocationIsConfirmed` 测试改为 `liveMainTradeRefreshesInMemoryAttributionAfterJournalConfirmsAtomicBackfill`，验证实体归属仍刷新，同时该分支不再调用第二次 `updateById`。

这项修复依赖既有调用契约：`fillJournal.attribute(...)` 返回 ATTRIBUTED，意味着 Allocation、主账本 CAS 和 Journal 状态已在该服务事务中完成；如果该契约未来改变，调用方必须重新评估。当前 MySQL 集成测试源码覆盖了 CAS 成功/失败的原子性，但本轮未实际运行。

**本轮代码变更：**
- `TradingReconciliationService.java`：删除 LIVE 成功归属分支中的第二次主账本 UPDATE，仅刷新内存实体。
- `TradingReconciliationTransactionTest.java`：更新对应测试名称与断言，确保内存实体归属正确且不再重复更新 Mapper。
- 未修改 SQL、Mapper XML、表结构或其他交易执行逻辑。

**验证状态：** 已通过 GitHub Contents API 回读代码与测试文件并检查修改片段；未运行 Maven 编译、单元测试、MySQL 集成测试或 CI。因此这属于源码级修复，尚未达到运行时验收。


**第27节：成交生命周期回调与交易周期投影标脏复核**

**27.1 成交生命周期回调不是投影标脏职责**

检查了 `TradingReconciliationService.syncTrades`、`StrategyTradeFillLifecycleService`、`TradeCycleProjectionService` 及其调用路径。

- `syncTrades` 仅在成交策略归属已确认后调用 `tradeFillLifecycle.onReconciledFill`。TESTNET 要求本地成交实体上的 strategyId / strategyInstanceId 与来源订单一致；LIVE 要求 `fillJournal.attribute` 返回 ATTRIBUTED，并先将已确认归属刷新到内存实体。
- `StrategyTradeFillLifecycleService.onReconciledFill` 将 REST 成交转换为统一的 `OrderFill`，再经过 `publish` 校验订单身份、策略实例、不可变订单意图、LONG/SHORT、OPEN/CLOSE 与交易方向，最终写入策略 FILL 决策日志。该服务没有依赖或调用 `TradeCycleProjectionService`，不负责标脏。
- 私有流 `onPrivateFill` 与 REST 对账 `onReconciledFill` 共用同一发布/校验路径。二者都可能观察到同一交易所成交，这是双数据源补偿而不是同一入口重复执行。
- `ConfirmedTradeFill.eventKey` 使用 credential、symbol、orderId、tradeId 形成稳定身份；日志仓储将成交明细转换为以 credential、symbol、tradeId 标识的 FILL 行，Mapper 的 `insertFill` 使用重复键更新父记录关联，之后重算成交明细聚合。因此私有流和 REST 重放可能重复触发日志处理，但其目标是同一成交身份的幂等补齐/聚合，不应通过跳过 REST 回放来消除。现有生命周期测试也明确验证私有流与 REST 回放得到相同 eventKey。
- 不能将生命周期回调移入“仅首次插入成交”分支：如果私有流事件丢失、异步日志队列写入失败，后续 REST 对账仍是补齐日志事实的路径。

**27.2 投影标脏有多处来源，但属于不同事实变更入口**

- `syncOrders` 对本轮成功持久化且源字段确实变化的订单，按 symbol 收集后标脏；它覆盖订单事实变化。
- `syncTrades` 在新成交插入，或已存在成交的策略归属、手续费资产、positionSide 补齐后标脏；它覆盖成交事实变化。
- LIVE 的 `retryPendingWithChanges` 返回待归属成交发生变化的 dirtySymbols，并在同一事务中标脏；这是 Journal 重试导致的成交归属/投影源变化。
- 手动历史同步在订单/成交事务中还会对当前 symbol 显式标脏，并在事务提交后执行 `projectNow`；随后 LIVE Journal 重试若再次改变同一 symbol，会再次标脏并再次投影。后一次投影发生在前一次投影之后，不能合并掉，否则会遗漏后续提交的归属事实。
- 周期对账中历史订单、活动订单、成交事实和 Journal 重试分别处于明确的事务/阶段边界；Journal 重试的投影在其事务提交后触发。周期投影调度器还负责失败重试。

**27.3 同一事务内多次 markDirty 的判断**

`TradeCycleMapper.xml` 的 `markDirty` 通过 `ON DUPLICATE KEY UPDATE dirty_version=dirty_version+1` 单调增加版本，并清除当前构建租约字段。手动同步和周期对账的单个 symbol 事务中，`syncOrders` 与 `syncTrades` 可能都标脏同一 symbol；手动同步还会执行一次显式标脏。这会产生多次 dirty_version 增量，但这些调用发生在同一事务内，事务提交前调度器看不到中间状态；提交后投影按最终 dirty_version 构建一次，并通过 dirty-version/token fencing 防止旧构建覆盖新事实。因此它是可观察到的 SQL/版本计数冗余，不是重复生成多份投影，也不是重复生命周期事件。

当前不做跨方法收敛：若把 `syncOrders` / `syncTrades` 的标脏责任移至调用者，需要改动返回契约或增加跨层变更收集状态，并覆盖单独的订单补录事务（`backfillMissingOrderFacts`）等调用路径。相对于少量同事务版本递增，这会扩大改动面并增加漏标脏风险，收益不足。

**27.4 保留结论与边界**

- 保留 `onPrivateFill` 与 `onReconciledFill` 两个数据源入口，以及共同的意图验证/日志幂等处理。
- 保留 `syncOrders` 与 `syncTrades` 各自标脏：它们负责不同源事实，且存在独立事务调用路径。
- 保留 Journal 重试后的独立标脏与投影；它可能在主同步投影之后提交新的归属事实。
- 本轮未修改业务代码、SQL、Mapper 或测试。没有发现值得承担更大改动面的安全收敛点。
- 静态审查覆盖指定分支的相关服务、Mapper XML、生命周期测试及对账调用路径；不等于所有模块/外部系统的全仓零引用证明。

**验收状态：** 已完成源码级调用链和事务边界审查；未运行 Maven 编译、单元测试、MySQL 集成测试或 CI。


**第28节：交易决策日志成交聚合重复执行复核与收敛**

**28.1 问题定位**

检查 `TradeDecisionLogRepository.writeFill`、`migrateOrderFacts`、`aggregateFills` 及 Mapper XML：

- `writeFill` 先持久化以 credential/symbol/tradeId 为身份的 FILL 明细，再写入/更新执行主行。
- 随后调用 `migrateOrderFacts`。当事件具有 `idempotencyKey` 和 `orderId`，且旧订单展示键与执行键不相同时，该方法会迁移旧订单成交关联、删除旧展示行，并在末尾执行 `aggregateFills`。
- 原 `writeFill` 在 `migrateOrderFacts` 返回后又无条件执行一次 `aggregateFills`。因此具有执行身份且发生订单键迁移的每笔成交，会在同一写入批次重复执行 `selectFillTotals` / 必要时 `selectFillRows`，并重复执行 `updateAggregatedFill`。
- 当事件缺少执行幂等键/订单ID，或源键与目标键相同时，`migrateOrderFacts` 提前返回，不执行聚合；此时 `writeFill` 原有的聚合调用仍不可缺少。

**28.2 最小修复**

将 `migrateOrderFacts` 改为返回 boolean：完成订单事实迁移并执行聚合时返回 true；因缺少迁移身份或源/目标键相同而提前返回时返回 false。调用方 `writeFill` 仅在返回 false 时自行执行聚合。普通 ORDER/EXECUTION 写入路径仍调用该方法，忽略返回值，原有迁移及聚合行为不变。

新增 `fillWithExecutionIdentityAggregatesOnlyAfterOrderFactsAreMigrated` 单元测试，构造存在本地执行身份的成交，验证 `selectFillTotals` 与 `updateAggregatedFill` 各执行一次。已有无执行身份测试继续覆盖提前返回后的聚合兜底；已有 REST/私有流重复成交、早到成交后归属迁移等集成式 H2 测试继续覆盖成交幂等和迁移语义。

**28.3 变更范围与验证**

- 修改 `TradeDecisionLogRepository.java`：只收敛成交聚合重复调用，不改变成交明细唯一身份、执行主行状态、订单事实迁移顺序、聚合算法或 SQL。
- 修改 `TradeDecisionRepositoryTest.java`：新增一次聚合调用断言。
- 未修改 Mapper XML、数据库结构、交易策略规则或交易执行状态机。
- 已通过 GitHub Contents API 回读确认代码和测试修改均在目标分支。
- 未运行 Maven 编译、JUnit、H2 集成测试或 CI；当前属于源码修复，运行时验收待执行。

**第29节：决策日志策略元数据补齐与主记录更新顺序复核**

**29.1 更新字段没有相互覆盖**

复核 TradeDecisionLogRepository.enrich、write、migrateOrderFacts、TradeDecisionLogMapper.xml 及 TradeDecisionRepositoryTest：

- write 对已存在主记录的更新顺序是：先按旧记录 reason_code=EXTERNAL_UNKNOWN 且新事件原因已确认的条件调用 updateStrategyMetadata，再调用 updateDecisionLog。
- updateStrategyMetadata 只更新 strategy_id、strategy_instance_id、strategy_name、operation。
- updateDecisionLog 更新状态、原因、订单 ID、客户订单 ID、成交数量/价格/时间、方向、保证金和 last_time，不更新上述四个策略元数据字段。因此不存在“主记录 UPDATE 紧接着把策略元数据覆盖回旧值”的字段重叠。
- 两条 SQL 在 writeBatch 的 REQUIRES_NEW 事务内执行，策略元数据更新不会在主记录更新提交后形成独立的中间状态。

**29.2 订单事实迁移中的二次 write 不会重复补齐元数据**

- writeBatch 对非 FILL 事件先执行 write(event)，再执行 migrateOrderFacts(event)。
- 迁移发现旧订单展示行存在成交事实时，会再次 write 到目标执行事件键，然后迁移 FILL 父键、删除旧展示行并聚合。
- 若第一次 write 更新了既有目标行的策略元数据，它随后也通过 updateDecisionLog 将已确认的 reason_code 写入主记录；迁移中的第二次 write 再读取该目标行时，EXTERNAL_UNKNOWN 条件已不成立，不会重复调用 updateStrategyMetadata。
- 若第一次 write 是 INSERT，则它直接返回；迁移中的第二次 write 才可能更新目标行。此时 INSERT 已写入本次事件携带的元数据，不存在前一次元数据补齐被第二次主记录更新覆盖的情况。
- 若迁移事件没有旧成交事实，则不会触发迁移内部的第二次 write。

**29.3 一个独立的待确认边界**

updateStrategyMetadata 的 SQL 对四个字段采用无条件赋值，而不是 COALESCE。因此，如果某条 EXTERNAL_UNKNOWN 旧记录已经包含部分策略元数据，而后续事件虽然能确认原因类型，却只解析出部分策略身份，理论上可能将旧的非空字段更新为 null。本轮读取的现有测试验证了外部成交在精确保护单关联出现后补齐策略名称、实例和操作类型，但没有覆盖“旧记录部分元数据非空、后续确认事件元数据不完整”的组合。

该边界不同于主记录 UPDATE 覆盖策略元数据；当前也没有证据证明生产链路会生成该输入组合。为避免在缺少业务语义证据时改变“补齐”与“清空”契约，本轮不修改 SQL。后续若确认元数据只能补齐、不得清空，应单独增加回归测试并将赋值改为保留旧非空值。

**判断与处置：**

- 本轮未发现 updateDecisionLog 覆盖策略元数据，也未发现订单事实迁移中的二次 write 导致重复补齐或顺序回退。
- 不合并 updateStrategyMetadata 与 updateDecisionLog：字段职责不同，合并反而扩大 SQL 和状态保护逻辑的耦合。
- 不修改业务代码、Mapper XML 或测试；记录上述部分元数据可能被 null 覆盖的待确认边界，后续以真实数据契约决定是否收敛。

**验证边界：**

- 已读取目标分支 TradeDecisionLogRepository.java、TradeDecisionLogMapper.java、TradeDecisionLogMapper.xml 和 TradeDecisionRepositoryTest.java 的相关实现。
- 已静态核对写入顺序、迁移分支、SQL 字段集合及现有外部成交归属补齐测试。
- 未运行 Maven、JUnit/H2 测试或 CI；本节是源码级审查结论，不代表运行时验收。

**第30节：决策日志主记录重复 SELECT 的收敛**

**30.1 重复查询定位**

检查 TradeDecisionLogRepository.enrich、write、writeFill 与 TradeDecisionLogMapper.xml：

- 对 FILL/ORDER 事件，enrich 在解析出最终事件键后调用 selectByEventKey，读取主记录以保留账户、策略、方向和原因快照。
- 随后 write 再以同一个最终事件键调用 selectByEventKey，读取同一行以保护终态、成交数量、实际价格和原因字段，避免晚到 ACK 覆盖已确认成交。
- 两次查询的字段用途不同，但 SQL 都是 SELECT *，且都按同一唯一 event_key 查询；两处读取的是同一主记录。write 并不需要重新查询才能完成更新判定，enrich 已取得的完整行可直接复用。
- 普通 PROTECTION/EXECUTION 等事件也存在相同模式：enrich 起始阶段按事件键读取旧行，write 再查询一次。
- FILL 的订单事实迁移可能另外按旧展示键读取来源行。这次查询键与目标执行事件键不同，承担迁移来源判断，不能与目标主记录读取合并。

**30.2 最小收敛**

- enrich 现在返回 EnrichedDecisionLog，包含完成补齐的 DecisionLogEvent 和最终目标事件键对应的 existingRows。
- 当 FILL/ORDER 的原始事件键与解析后的目标事件键相同，复用起始阶段已读取的行；事件键变化时，仍按解析后的目标键查询一次。
- writeBatch 将该行集合传给 write；write 不再重复查询目标主记录。writeFill 也将目标主记录查询结果传给其创建/更新执行主行的 write 调用。
- 订单事实迁移内部针对目标行的再次 write 保留独立查询：该调用发生在前一次 write 之后，必须读取前一次写入后的数据库状态；旧展示行来源查询也保留，因为其身份键不同。
- 没有改变状态优先级、成交保护、元数据补齐、订单事实迁移、聚合算法、事务边界或 SQL。

**30.3 回归验证**

在 fillWithExecutionIdentityAggregatesOnlyAfterOrderFactsAreMigrated 中增加精确查询次数断言：目标执行事件键 X:1:open-1 只查询一次；旧订单展示键 O:1:BTCUSDT:99 仍查询一次；成交聚合仍只执行一次。该测试同时保留原有聚合次数断言。

**变更文件：**

- ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/decision/TradeDecisionLogRepository.java
- ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/decision/TradeDecisionRepositoryTest.java

**验证边界：**

- 已通过 GitHub Contents API 回读生产代码和测试修改，核对事件键相同/变化两种分支及迁移内部查询仍被保留。
- 已提交 Push CI，当前查询时状态为 in_progress；本节归档时尚无最终 CI 结论。
- 本轮没有本地 Java 25/Maven 工作区，未执行 Maven、JUnit 或 H2 测试；新增测试源码断言尚未实际运行。


**第31节：决策日志批次内主记录查询与成交聚合查询复核**

**31.1 批次内主记录读取不能简单缓存**

复核 `TradeDecisionLogRepository.writeBatch`、`enrich`、`write`、`writeFill`、`migrateOrderFacts` 和 `TradeDecisionLogMapper.xml`：

- `writeBatch` 对每个事件按顺序执行 enrich 和持久化；同一批次可能包含同一订单的 ORDER、FILL 或重复事实事件。
- `enrich` 的起始查询用于读取输入事件键对应的旧主记录；若 FILL/ORDER 解析后的最终事件键变化，会再按最终键查询。事件键变化时这两次查询目标不同，不能合并。
- 对最终键相同的情况，第30节已复用起始查询结果，避免同一事件在 enrich 与 write 之间重复读取。
- 不能把最终主记录行跨事件直接放入批次缓存：前一事件可能已经更新状态、成交数量、价格、原因或策略元数据；后续事件必须依据前一事件提交到当前事务的最新状态，执行终态保护与成交数量单调性判断。若缓存不随写入正确更新，会让晚到事件使用过期状态并可能覆盖成交事实。
- `migrateOrderFacts` 内部针对目标键的二次 `write` 发生在第一次写入之后，必须读取第一次写入后的最新主记录；旧订单展示键的查询又是不同身份键，均保留。

**31.2 成交聚合查询是有条件的回退链**

- `selectFillTotals` 通过 SQL 聚合成交明细数量、成交额和最后成交时间，是正常快速路径。
- 当聚合结果为空值、数量无效或金额无效时，`selectFillRows` 逐行读取已持久化成交明细并重算，是数据异常/聚合结果不可用时的恢复路径。两者不是每次都重复执行。
- `selectOrderStatus` 仅在事件没有携带订单终态时读取本地订单状态，避免把单笔成交误判为整笔订单已 FILLED；有终态时不执行该查询。
- `updateAggregatedFill` 的 WHERE 条件限制只在当前主记录未记录成交时间、数量为空或现有数量不大于本次聚合数量时更新；状态 CASE 保护已确认终态。不能为了减少查询而跳过上述来源完整性和状态保护。

**31.3 处置结论**

- 本轮未发现可在不改变事件顺序、状态保护或恢复语义的前提下安全删除的批次内主记录查询。
- 不增加跨事件主记录缓存；当前每个事件读取其处理时点的最新主记录是必要行为。
- 保留 `selectFillTotals` → 必要时 `selectFillRows` 的回退关系，以及缺少订单终态时的 `selectOrderStatus` 查询。
- 不修改业务代码、Mapper、XML、SQL 或测试；本节仅归档查询职责与不可合并边界。

**验证边界：**

- 已静态读取目标分支 `TradeDecisionLogRepository.java` 的批次处理、主记录写入、成交迁移和聚合实现，以及 `TradeDecisionLogMapper.xml` 对应 SQL。
- 对应 HEAD 的 PR 工作流 `Strategy Isolation Validation` 查询时仍为 `in_progress`；Push 事件查询未返回记录。
- 未运行 Maven、JUnit/H2 测试；本节没有代码变更，不构成运行时验收。


**第32节：执行账本 RESERVED 命令生命周期重复逻辑复核**

本节检查 `ExecutionRecordService` 中双向 OPEN 预留与策略人工 CLOSE 预留的创建、领取、升级、失败终止流程，并对照 `QuantExecutionRecordMapper.java`、`QuantExecutionRecordMapper.xml` 及 `StrategyManualCloseReservationService`。

**32.1 表面重复**

- `tryCreateReservedOpen` 与 `tryCreateReservedHedgeClose` 都创建 `QuantExecutionRecord` 并置为 `RESERVED`。
- `claimReservedOpen` / `promoteReservedOpen` / `failReservedOpen` 与人工 CLOSE 对应方法均包含记录身份校验、claim token、claimUntil、CAS UPDATE 和实体内存状态同步。
- 两组方法的控制流程高度相似，但不是相同业务操作的两份实现。

**32.2 不能合并的业务契约**

1. OPEN 预留绑定双向轮次，由双腿共同事务创建；不绑定单腿 positionId/positionCycleKey。人工 CLOSE 必须绑定精确 positionId 和 positionCycleKey，且创建时还要验证请求人、策略持仓状态和可平数量。
2. Mapper XML 的 OPEN CAS 条件校验 `operation_type='OPEN'`、目标数量、订单身份，并额外约束 `exchange_order_id IS NULL` 与 `exchange_order_status` 为空；人工 CLOSE 条件校验 `operation_type='CLOSE'`、positionId、positionCycleKey 和目标数量，条件并不完全相同。
3. 领取语义不同：OPEN 仅允许无领取者或领取租约过期后接管；人工 CLOSE 还允许同一 claim token 重入。不能将两者合并成一套宽松条件。
4. 人工 CLOSE 的预留还要与策略持仓状态的 `reserveManualClose` CAS 同事务完成，并发布 AFTER_COMMIT/事件驱动消费链；OPEN 由双腿轮次流程负责共同预留。两者失败回滚与后续消费边界不同。
5. 人工 CLOSE 的创建服务 `StrategyManualCloseReservationService` 还负责幂等请求一致性、请求人身份、持仓周期和状态校验；`ExecutionRecordService.tryCreateReservedHedgeClose` 是双向策略腿执行账本接口，不能用前者替代。

**32.3 处置结论**

- 不抽取统一 RESERVED 生命周期模板，不合并 Mapper SQL，也不将两种预留改为通用 operation 参数。
- 这些重复代码处于交易副作用前的安全门禁，抽象会把不同的身份字段、领取规则和 CAS 条件隐藏在可选参数/分支中，降低审计可读性并增加误放行风险。
- 保留当前显式 OPEN/CLOSE 方法及各自 XML SQL。
- 未发现可安全删除的重复业务逻辑；本节不修改生产代码、Mapper、XML 或测试。

**验证边界：**

- 已静态核对目标分支 `ExecutionRecordService.java`、`StrategyManualCloseReservationService.java`、`QuantExecutionRecordMapper.java` 与 XML 中六条领取/升级/失败 CAS SQL。
- 上一轮决策日志主记录查询修复对应 Push CI 仍为 `in_progress`；本轮没有业务代码变更，不产生新的构建验收证据。
- 未运行 Maven/JUnit；本节为源码与 SQL 条件审计，不代表运行时验收。


**第33节：硬止损协调与公共保护执行重复核查**

核对 `DualHedgeProtectionCoordinator`、`DualHedgeProtectionPositionResolver`、`StrategyProtectionCapability` 和 `ProtectionOrderService` 的单腿恢复、单腿保护及双腿保护流程。

**33.1 表面重复与边界**

- `ensureHardStop`、`ensureBothHardStops` 会调用公共 `ensureMarginHardStop`，随后再调用 `isHardStopWorking`；公共保护服务在创建/替换前后也会核验订单。
- `reconcileExistingHardStop(s)` 只读取并确认已有订单，明确不创建或重发订单；`ensureHardStop` 管理一条已确认持仓腿的阻断标志；`ensureBothHardStops` 按 LONG、SHORT 顺序协调完整轮次。
- 双腿服务只读取策略腿身份和冻结的保证金止损比例，委托公共保护能力执行订单；未发现策略侧存在第二套交易所创建、撤销或身份核验实现。

**33.2 处置结论**

- 保留 `ensureMarginHardStop` 后的 `isHardStopWorking`。前者返回本地保护记录，后者在协调器释放恢复阻断前重新核实交易所工作状态；两次核对可能增加 REST 查询，但删除后会削弱最终事实门禁，并会改变 UNKNOWN/异常状态下的阻断语义。
- 不合并单腿恢复、单腿保护与双腿轮次保护入口。它们对状态恢复来源、调用顺序及失败时可继续管理的持仓范围不同。
- 未发现可安全移除的重复保护单派发链；本节不改变保护单行为。

**验证边界：**静态核对当前 HEAD 的生产实现和 SPI；没有查询交易所，也没有声称 REST 调用次数经运行时采样验证。


**第34节：A/B 类死代码与生产可达候选当前源码复核（2026-12-17）**

按候选符号在整个工作树搜索 Java、资源及测试引用，并检查当前基准 SQL。该搜索不能证明不存在反射、外部二进制调用或数据库外部契约，因此只有具备额外负面证据的项目才清理。

**34.1 本轮确认并清理**

- `QuantCredentialUser` 与 `QuantCredentialUserMapper` 在量化生产源码中仅彼此引用；凭证服务测试确认服务未注入该 Mapper，当前基准 Schema 没有 `quant_credential_user` 表。旧数据库导出还留有该表不存在导致凭证新增报错的历史日志，说明该映射没有可工作的持久化契约。
- 删除上述未接线实体与 Mapper，并将凭证单用户测试改为确认该已删除 Mapper 不再存在。没有数据库变更或业务可用路径被移除。

**34.2 证据不足或承担安全/兼容职责，保留**

- `ConfirmedCloseExecution` 有契约测试，且属于已确认平仓事实类型；即使当前调用点少，也不能仅据此删除。
- `StrategyPositionReconciliation` 与 `IndicatorCalculator` 当前有专属单元测试。前者名称指向持仓安全事实核对，但当前生产零引用；删除前仍需复核外部兼容契约。后者可能由未来或外部算法调用；本轮不把测试引用少等同于安全删除证明。
- `AccountPositionCycleFill`、`QuantAccountSnapshotVo` 是公开 VO/DTO。当前生产 Java 引用扫描不足以排除 JSON 序列化、反射映射和前端兼容契约，保留。
- `StrategyFillReplayService` 是上游成交事实重放恢复能力；`StrategyPositionReviewExecutionService` 是可供审核工作流调用的持仓修正能力。未接 Controller 不代表没有受控运维入口，禁止按普通死代码删除。
- `RealtimeKlineMomentumStrategy` 是 Spring 策略插件实现且有策略契约测试；数据库暂时没有实例不能证明实现不可达。
- `RestRequestScheduler` 的其他参数重载和 `StrategyRuntimeExtensionCoordinator` 的弃用 fail-closed 入口可能被外部调用或被兼容测试依赖；保留。

**34.3 仓库卫生与 Schema**

- `graphify-out` 当前已被 Git 跟踪；`ruoyi-admin/src/test` 中的 Binance 诊断类属于本轮开始前已暂存文件。均未清理。
- 当前 CSV、`.workbuddy`、`docs/superpowers`、`ruoyi-ui` 等未跟踪内容用途未确认，保持原样；没有清理其他人的工作区文件。
- 当前代码及基准 SQL 未检出 `quant_strategy_fill_event` 表定义/写入链。未访问数据库，无法据此判断部署库是否存在该表或该展示字段是否仍被使用；没有增加表结构或写入路径。

**34.4 处置结论**

- 本轮只删除有“仅自引用 + 不注入 + 基准表缺失 + 已有真实失败记录”四重证据的凭证授权实体/Mapper。
- 其他候选均保留并记录理由；全仓反射和部署外部消费者仍未得到证明，故不宣称全仓死代码审计完成。
