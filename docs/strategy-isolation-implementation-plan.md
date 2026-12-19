## 5BT. 阶段六D预检冲突接入跨批次 Session（2026-12-07）

### 本轮实施

- `TradeCycleAssembler` 新增 `newSessionAfterOrderFillPreflight(Long firstInconsistentOrderFillId)` 重载，接收全范围订单数量预检返回的首个冲突成交主键。
- Session 跨批次消费时，只有预检 ID 非 NULL 且与当前成交记录 ID 精确相等，才把该成交标记为 `sourceConflict`；后续按既有组装规则生成 `UNKNOWN` 分配和 `RECONCILE_REQUIRED` 周期事实。
- 预检指定的成交在完整分页结果中必须恰好出现一次：缺失时 `finish()` 失败关闭；重复出现时立即拒绝继续。未指定冲突 ID 时不会把空成交 ID 误判为冲突标记。
- `TradeCycleProjectionMySqlIntegrationTest` 现在先运行真实 Mapper 全范围订单预检，再通过 MySQL 查询读取的成交分成两批传给 Session，验证首个冲突成交进入 UNKNOWN，其余批次遵守全局阻断语义。
- `TradeCycleAssemblerTest` 增加标记缺失、标记重复、无标记+空成交 ID 及 `sourceConflict=NULL` 保真断言。

### 验证记录

- Run #47844552010（Run #969）暴露原实现对 NULL 与 NULL 使用 `Objects.equals` 会误命中预检标记；随后已增加非 NULL 前置条件。
- Run #47844568518（Run #971）检出的仍是修正前父提交 `4d777adc4d77c689fa3ce2af5da6a5331114439c`，未覆盖非 NULL 修复，不作为当前 HEAD 验收结论。
- Run #47845467719（Run #973）确认生产逻辑及 MySQL 集成用例通过，唯一错误是新增测试将 nullable `sourceConflict` 当作 primitive boolean 断言；已改为 `assertNull`，保留 UNKNOWN 语义。
- Run #47845978354（Run #974）SUCCESS：Java 25 + MySQL 8.4 定向 Maven 590/590，0 failures、0 errors、0 skipped，BUILD SUCCESS；`TradeCycleAssemblerTest` 11/11、`TradeCycleProjectionMySqlIntegrationTest` 3/3。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47845978354

### 当前实施边界

- 全范围预检 SQL、Session 分批状态保存、预检冲突消费和 MySQL 8.4 验证现已形成完整的可测试能力链。
- 该能力仍未接入 `TradeCycleProjectionService.rebuild()`；现有生产路径继续使用单次全量读取、原有订单完整性校验和 100,000 笔失败关闭门禁。
- generation staging、keyset 分页读取/写入、build lease/token、checkpoint、dirtyVersion 原子代切换、重启恢复和旧代清理仍未实施。未新增表、未调整正式 DDL、未修改生产投影数据。

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；生产历史跨账本审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 60% | 45% | 状态化 Session、全范围预检及冲突消费均已通过 CI；generation 分页投影未完成 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

阶段 6 实施进度：53.3%；验收进度：50.0%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 53.3% | 50.0% | 进行中；6C 生产审计待执行，6D 跨批次能力已通过 CI，分页投影未完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：54.4%（按 12 阶段等权）。
- 12 阶段整体验收进度：54.2%（按 12 阶段等权）。
- 下一步：进入 generation staging 的最小 DDL / 唯一索引兼容设计；先完成 scope / cycle / fill 的现有读写路径和历史数据迁移约束核对，再设计 MySQL 8.4 原子切换测试。实施分页写路径前，继续保留当前生产重建行为与 100,000 笔失败关闭门禁。



## 5BU. 阶段六D generation staging 基础结构与活动代读路径（2026-12-07）

### 本轮实施

- 新增 `script/sql/quant/V20261207_02__trade_cycle_projection_generation.sql`：
  - `quant_trade_cycle_scope` 增加 `active_projection_generation`、`next_projection_generation`、`build_generation`、`build_dirty_version`、`build_token`、`build_lease_until`。
  - `quant_trade_cycle`、`quant_trade_cycle_fill` 增加 `projection_generation`，历史记录默认代号 0。
  - 周期唯一约束改为 `credential_id + symbol + projection_generation + cycle_key`；成交分配唯一约束改为 `credential_id + symbol + projection_generation + exchange_trade_id + allocation_seq`。
  - 新增活动代查询所需索引；迁移先创建新唯一索引，再删除旧全局唯一索引，保留原始 ID 和历史数据。
  - 迁移按 information_schema 检查列/索引，可重复执行；不新增业务表。
- 同步更新权威 `script/sql/quant/quant_db_表结构.sql`，保证完整建库 DDL 与增量迁移一致。
- 更新 CI 的 MySQL 8.4 migration fixture：从旧版 scope/cycle/fill 表开始，连续执行两次迁移，验证旧记录 generation 0、版本和状态不丢失、旧唯一索引被替换、跨代同 key/同成交可共存、同一代重复 key/分配仍被唯一约束拒绝。
- `TradeCycleMapper.xml` 的 `countCycles`、`countInferredCycles`、`selectCycles` 均通过 scope 的 `active_projection_generation` 过滤；最后一次平仓成交子查询也限定与周期相同的 generation。
- `TradeCycleQueryService.page()` 使用只读 `REPEATABLE_READ` 事务，确保总数、推断数、未完成范围状态和分页数据读取同一个一致性快照。
- MySQL 8.4 集成用例建立 generation 0/2/3 三代并存的数据，实际调用历史统计、推断周期统计和分页查询，确认仅 generation 2 可见，最终平仓成交时间也只来自 generation 2。

### 验证

- Run #47849437122（Run #980）SUCCESS：generation 迁移准备及 MySQL 8.4 幂等/唯一约束验证通过；定向 Maven 590/590。
- Run #47849946020（Run #985）SUCCESS：活动代 SQL 契约通过；定向 Maven 590/590。
- Run #47850258363（Run #986）及 #47850562220（Run #987）先后暴露集成测试缺少 `LocalDateTime`、`List` import；均为测试编译错误，已修正。
- Run #47850948440（Run #989）SUCCESS：Java 25 + MySQL 8.4 定向 Maven 591/591，0 failures、0 errors、0 skipped，BUILD SUCCESS；`TradeCycleProjectionMySqlIntegrationTest` 4/4、`TradeCycleMapperSqlContractTest` 1/1、`TradeCycleAssemblerTest` 11/11。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47850948440

### 当前安全边界

- 当前生产投影重建服务仍使用原有单次全量读取、原有全量订单数量预检及 100,000 笔失败关闭门禁；旧写端默认写 generation 0。
- 活动代查询目前读取 scope 指定代，但尚无生产 writer 创建/填充新 generation，因此 active generation 仍为 0。
- 新增 build 字段目前仅完成 schema 兼容和读端准备；尚未启用 build lease、keyset 分页写入、周期 upsert、分代成交分配插入、dirtyVersion/token fencing 和原子活动代切换。
- 本轮没有连接生产 MySQL、没有运行生产迁移、没有改变生产交易历史可见性，也没有删除旧 generation。

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；生产历史跨账本审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 65% | 50% | Session、全范围预检、预检冲突消费、代隔离 schema 和活动代读路径已通过 CI；分代写入未完成 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

阶段 6 实施进度：54.2%；验收进度：50.8%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 54.2% | 50.8% | 进行中；6C 生产审计待执行；6D schema 与活动代只读路径已通过 CI，分代写入未完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：54.5%（按 12 阶段等权）。
- 12 阶段整体验收进度：54.2%（按 12 阶段等权）。
- 下一步：实现 scope build lease/token 的 claim、heartbeat、release 和 fencing 测试；随后实现 source fill keyset 分页读取和 generation-aware cycle upsert/fill insert。进程租约过期后将丢弃未完成 staging generation、使用更高的新 generation 从头重建，不复用旧代；避免在 Session 的活动周期状态尚未持久化前伪造“从游标继续”的恢复能力。


## 5BV. 阶段六D分代分页重建、原子切换与旧代回收（2026-12-07）

### 本轮实施

- `TradeCycleProjectionService.rebuild()` 已切换为 generation staging：
  - 先锁 scope 并 claim 单调递增的 `build_generation`，绑定 `dirty_version` 和随机 `build_token`，设置 180 秒构建租约。
  - 先运行账户/交易对全范围订单成交数量预检，再以 `trade_time + exchange_trade_id + id` keyset 游标按 200 笔/页读取原始成交。
  - 每页先通过 `renewProjectionBuild` 校验 generation、dirtyVersion、token 和租约仍有效，再在同一事务内 upsert 本页已变更的周期及成交分配。
  - 所有页处理完毕后，`Session.finish()` 再核对预检指定的冲突成交确已在完整分页流中出现，最终通过单条带 fencing 条件的 UPDATE 原子切换 `active_projection_generation` 和 `projected_version`。
  - 任一页写入失败、租约丢失、dirtyVersion 改变或预检标记缺失，均不会切换活动代；释放当前 token 后等待下一轮分配更高 generation，旧 staging 数据由回收任务清理。
- 历史查询 `countCycles / countInferredCycles / selectCycles` 均通过 scope 的 `active_projection_generation` 过滤；最后平仓成交也限定同代。查询服务使用只读 `REPEATABLE_READ`，确保总数、诊断计数和分页内容读取同一快照。
- 新增每 60 秒运行的旧代回收任务：每个 scope 先行锁保护，再按批次删除非活动且非当前构建代的 Fill，最后删除已无 Fill 的 Cycle；每条 SQL 都再次排除活动代和构建代。无需新增表或字段。
- 崩溃恢复采用“租约过期后分配更高代，从不可变原始成交头部完整重放”的策略；不把一个 keyset 游标伪装成完整 Session checkpoint。原因是活动周期、显式 cycle key 和 Hedge 方向阻断状态尚未持久化，单独恢复游标会丢失组装状态。
- 生产服务当前代码已使用分代重建；旧的全量投影删除/插入方法仅保留为兼容 Mapper 方法，重建入口不再调用它们。

### 关键测试

- MySQL 8.4 验证迁移可重复运行；旧三张投影表数据保留为 generation 0；活动代、下一代、build generation 和 fencing 字段初始化正确。
- Cycle / Fill 唯一键按账户、交易对和 generation 隔离：不同代允许同一 cycle key / exchange trade allocation 并存，同一代重复仍必须由 MySQL `ERROR 1062` 拒绝。
- MySQL 集成测试验证 generation 0/2/3 多代并存时，只统计和读取 scope 指定的活动代；关闭时间只取活动代最终平仓成交。
- MySQL 构建租约测试验证同一 scope 排他 claim、dirtyVersion 变化后续租失败、过期 token 不能完成、重新 claim 使用更高 generation。
- MySQL 201 笔分页测试验证前 200 笔开仓、后一页第 201 笔平仓仍归并到同一周期；最终状态 CLOSED，开仓量 200、平仓量 200、剩余量 0，分配角色分别为 OPEN 200 笔、CLOSE 1 笔。
- MySQL 旧代回收测试验证 generation 0/3 被清理，活动 generation 2 和 build generation 4 保留；build generation 释放后 generation 4 才可清理。
- Service 单测验证分页 staging 写入、租约失效停止写入、数据库写入异常不切换活动代、旧代回收在 scope 行锁事务内执行。

### CI 验收

- Run #47856063666（Run #1010）SUCCESS：Java 25 + MySQL 8.4 定向 Maven 593/593；分代迁移、活动代读和分页 staging 首轮验证通过。
- Run #47857203124（Run #1011）SUCCESS：修复成交分配重复键 SQL 后，定向 Maven 593/593；迁移 MySQL 负向插入真实触发唯一约束。
- Run #47858024792（Run #1016）SUCCESS：新增旧代回收后，Java 25 + MySQL 8.4 定向 Maven 595/595；`TradeCycleProjectionServiceTest` 5/5、`TradeCycleProjectionMySqlIntegrationTest` 7/7。
- Run #47858616328（Run #1017）SUCCESS：重复 Cycle / Fill 测试进一步要求错误码必须为 MySQL 1062，而非任意 SQL 失败；Maven 595/595。
- Run #47858825175（Run #1018）SUCCESS：跨页开仓/平仓集成用例通过；`TradeCycleProjectionMySqlIntegrationTest` 7/7，定向 Maven 595/595，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47858825175

### 部署与剩余风险

- 必须先在目标 MySQL 执行 `V20261207_02__trade_cycle_projection_generation.sql`，再部署使用新 Mapper / 查询 SQL 的应用版本；本轮没有连接或修改生产数据库。
- 不允许旧版应用节点与新版 generation writer 并行运行：旧版 writer 的全量 DELETE 不识别 generation，可能删除新版活动代或 staging 代。部署时应先停止/排空旧版投影 worker，再切换到新版本，不能按普通多节点滚动方式混跑。
- 当前没有持久化 Session checkpoint；进程中断后会等待租约过期，再从原始成交头部完整重建到一个更高 generation。该行为正确但对超大账户会重复读取和计算，尚未做大规模性能压测。
- 尚未在目标生产 MySQL 验证迁移耗时、索引创建锁影响、清理吞吐、查询计划及真实大账户数据；也没有执行生产跨账本审计。上线前需在备份和维护窗口下完成这些验收。
- 活动代切换和旧代回收依赖 scope 行锁及 InnoDB MVCC；保留活动代和构建代的过滤是硬性保护，不能改成不带 scope 条件的无界 DELETE。

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；生产历史跨账本审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 85% | 75% | 分代 keyset 写入、lease/token fencing、原子切换、旧代回收、跨页开平仓与 Hedge 方向门禁均通过 MySQL 8.4 CI；生产迁移/压测待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

阶段 6 实施进度：57.5%；验收进度：55.0%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 57.5% | 55.0% | 进行中；6C 生产审计待执行，6D 分代分页重建、旧代回收和跨页 Hedge 门禁已通过 CI，生产迁移/压测未完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：54.8%（按 12 阶段等权）。
- 12 阶段整体验收进度：54.6%（按 12 阶段等权）。
- 下一步：核对新版迁移对现有索引创建锁及线上数据量的影响，并补足跨页 Hedge 双腿/同方向门禁的 MySQL 集成覆盖；随后进入 6D 大账户压测与 6C 生产跨账本审计。部署顺序必须满足“先停旧投影 worker → 执行迁移 → 部署新 writer/reader → 验证活动代 → 开放定时投影”。



## 5BW. 阶段六D Hedge 方向冲突门禁跨页验证（2026-12-07）

### 实施与修正

- 新增 MySQL 8.4 集成用例 `generationProjectionKeepsHedgeDirectionGateAcrossKeysetPageBoundary`：
  - 第一页包含一笔 LONG 方向来源冲突成交，以及 199 笔 SHORT 开仓成交。
  - 第二页包含一笔 LONG 开仓成交和一笔 SHORT 平仓成交。
  - 断言 LONG 冲突门禁跨页持续生效，第二页 LONG 成交不产生分配；SHORT 不被错误阻断，能使用第一页累积的 199 单位持仓在第二页正常平仓。
- Run #1019 暴露 `hedgeFlowKey()` 对所有 `sourceConflict=true` 成交直接返回 NULL，导致 LONG 订单 side 冲突退化为全局门禁，误阻断 SHORT。原始成交、订单及策略意图的 position side 均一致为 LONG，冲突仅来自 side 不一致，因此应仍按 LONG 方向隔离。
- 修正 `TradeCycleAssembler.hedgeFlowKey()`：不再仅因 `sourceConflict=true` 放弃方向识别；仍要求账户、成交、交易对有效，且 `exchangePositionSide` 必须是 LONG/SHORT 并与逻辑 `positionSide` 一致。缺失或不一致时继续返回 NULL，保留全局失败关闭。
- 测试数据的 position_cycle_key 最初超过 schema 的 VARCHAR(36) 限制，已缩短为 31 字符；未改变正式 schema。

### CI 验收

- Run #47859805606（Run #1019）失败：新增 Hedge 样例的周期键长度超过 36，测试在插入 `quant_strategy_order_intent` 阶段失败，尚未进入分页组装逻辑。
- Run #47860336732（Run #1020）周期键修复后，分页集成测试进入状态断言；发现冲突成交将 Hedge 方向 gate 错误升级为全局 gate。
- Run #47860868838（Run #1021）SUCCESS：方向识别修正后，`TradeCycleProjectionMySqlIntegrationTest` 8/8，`TradeCycleAssemblerTest` 11/11，`TradeCycleProjectionServiceTest` 5/5；Java 25 + MySQL 8.4 定向 Maven 596/596，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47860868838

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；生产历史跨账本审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 85% | 75% | 跨批次 Session、全范围订单预检、分代 keyset 写入、原子切换、旧代回收、跨页开平仓和 Hedge 方向门禁已通过 CI；生产迁移/压测待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

阶段 6 实施进度：57.5%；验收进度：55.0%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 57.5% | 55.0% | 进行中；6C 生产审计待执行，6D 分代分页重建、旧代回收和跨页 Hedge 门禁已通过 CI，生产迁移/压测未完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：54.8%（按 12 阶段等权）。
- 12 阶段整体验收进度：54.6%（按 12 阶段等权）。
- 下一步：对大账户执行 MySQL 8.4 分代投影压力测试，并使用 EXPLAIN 核对 keyset 查询、旧代回收和唯一索引成本；同时保持 6C 生产跨账本审计为独立待办。生产部署仍须先停旧投影 worker，再执行迁移、部署新 writer/reader 并验证活动代，禁止新旧投影 worker 混跑。



## 5BX. 阶段六D多页大账户投影与 keyset 执行计划验证（2026-12-07）

### 本轮实施与验证

- `TradeCycleProjectionMySqlIntegrationTest` 新增 `generationProjectionStreamsLargeAccountAcrossManyKeysetPages`：
  - 通过 JDBC batch insert 写入同一账户/交易对、同一订单和同一显式周期键的 2,001 笔不可变成交。
  - 订单 `executed_quantity` 与全量成交数量严格相等，投影通过 200 笔/page 的 keyset 循环完整读取 11 页。
  - 验证最终仅有一个 Cycle、2,001 条 Fill allocation、`fill_count=2001`、开仓量和剩余量均为 2,001，`active_projection_generation=1` 且 `projected_version=1`。
- MySQL EXPLAIN 对带 `(trade_time, exchange_trade_id, id)` 游标条件的查询执行计划进行断言：使用 `idx_quant_trade_cycle_scope`，且 `Extra` 不包含 `Using filesort`。
- MySQL 测试 schema 补齐权威表结构中已有的 `idx_quant_trade_cycle_scope(credential_id,symbol,trade_time,exchange_trade_id)`，避免此前简化测试表缺失生产索引、无法证明真实访问路径。
- 本轮没有改生产 DDL 或新增索引：InnoDB 二级索引包含主键后缀，当前索引已通过 MySQL 8.4 的真实 EXPLAIN 验证满足排序路径。

### CI 验收

- Run #47862138325（Run #1022）SUCCESS：`TradeCycleProjectionMySqlIntegrationTest` 9/9；Java 25 + MySQL 8.4 定向 Maven 597/597，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- 2,001 笔跨 11 页投影和 EXPLAIN index/no-filesort 断言均通过。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47862138325

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；生产历史跨账本审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 89% | 79% | 分代分页重建、原子切换、旧代回收、跨页开平仓/Hedge 门禁、2,001 笔多页、EXPLAIN 和租约过期接管端到端恢复均通过 CI；生产迁移/全量压测待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

阶段 6 实施进度：58.1%；验收进度：55.6%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 58.1% | 55.6% | 进行中；6C 生产审计待执行，6D 分代分页重建、旧代回收、跨页 Hedge、多页执行计划及崩溃接管恢复均通过 CI，生产迁移/压力验收未完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：54.8%（按 12 阶段等权）。
- 12 阶段整体验收进度：54.6%（按 12 阶段等权）。
- 下一步：在目标生产 MySQL 备份和维护窗口下评估 generation migration 的 DDL 锁影响、真实大账户执行计划与回收吞吐；保持 6C 生产跨账本审计为独立待办。代码层面继续补充 interrupted build / lease expiry 后 staging 代回收与重新 claim 的端到端 MySQL 测试，再进入 6E。



## 5BY. 阶段六D构建进程中断、租约过期接管与旧代回收闭环（2026-12-07）

### 本轮实施

- 新增 MySQL 8.4 端到端集成测试 `crashedGenerationIsFencedReclaimedAndCleanedBeforeNewGenerationBecomesActive`。
- 测试从真实历史活动代 0 开始，先 claim generation 1 并写入部分 staging Cycle/Fill，随后模拟 worker 崩溃，将其 build lease 设置为过期。
- 第二个 worker 接管并获得 generation 2；验证 generation 1 的旧 token 无法 heartbeat、无法执行活动代切换。
- 在 generation 2 仍为 build generation 时运行旧代回收：generation 1 staging 被删除，generation 0 活动数据和 generation 2 构建代均保留。
- 模拟 generation 2 数据构建完成后，通过带 dirtyVersion/token fencing 的完成语句原子切换活动代。切换后再次运行回收，原活动代 0 才被删除；generation 2 Cycle/Fill 保留，scope 进入 READY，build lease 字段清空。
- 该场景使用现有三张投影表和 scope build 字段，无新增业务表或列。

### CI 验收

- Run #47863146252（Run #1023）失败：初版测试没有放入 generation 0 的旧活动代基线，后续已补齐基线事实并在最新 HEAD 重新验证。
- Run #47863221445（Run #1024）SUCCESS：`TradeCycleProjectionMySqlIntegrationTest` 10/10；Java 25 + MySQL 8.4 定向 Maven 598/598，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47863221445

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；生产历史跨账本审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 89% | 79% | 分代分页、fencing、原子切换、旧代回收、跨页开平仓/Hedge、多页 EXPLAIN 和 lease expiry 接管恢复均通过 MySQL 8.4 CI；生产迁移/全量压力验收待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 0% | 0% | 未开始 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

阶段 6 实施进度：58.1%；验收进度：55.6%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 58.1% | 55.6% | 进行中；6C 生产跨账本审计待执行；6D 分代分页、旧代回收、Hedge、多页和租约过期接管已通过 CI，生产迁移/压力验收未完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：54.8%（按 12 阶段等权）。
- 12 阶段整体验收进度：54.6%（按 12 阶段等权）。
- 下一步：进入 6E 前先完成 6D 部署前风险清单：检查迁移的旧唯一索引删除/新索引创建顺序、DDL 锁风险、回收器实际批次吞吐及大账户真实数据查询计划；生产数据库迁移仍需独立维护窗口和备份，不得以 CI 代替。6C 生产跨账本只读审计继续保留为独立验收门槛。



## 5BZ. 阶段六D实际 Mapper 执行计划与迁移前只读门禁（2026-12-07）

### 实际分页 SQL 与执行计划

- 先前 2,001 笔用例的首版 EXPLAIN 使用简化 SELECT，只能证明基础 keyset 条件能够命中 `idx_quant_trade_cycle_scope`，不能代表完整生产 Mapper。
- 将测试升级为从 MyBatis `MappedStatement` 获取 `selectSourceFillsPage` 的实际 BoundSql，并按 `getParameterMappings()` 顺序绑定参数，覆盖订单、策略订单意图、预派发意图、执行记录和成交财务 Journal 的完整关联。
- 完整 Mapper 的首轮 EXPLAIN 暴露主成交表 JOIN 后存在 `Using temporary; Using filesort`；仅把 OR 游标条件改成 tuple comparison 未能消除该排序。
- 随后将分页边界前移：分页 SQL 先从 `quant_trade` 按 `(trade_time,exchange_trade_id,id)` 游标和 `idx_quant_trade_cycle_scope` 选出至多 200 笔，再关联订单、归因、执行和 Journal 来源。完整历史查询 `selectSourceFills` 未改变。
- 2,001 笔 MySQL 8.4 用例现对真实 Mapper BoundSql 执行 EXPLAIN，确认有限页主表扫描使用 `idx_quant_trade_cycle_scope` 且没有 filesort；同一测试仍验证 11 页累计投影结果、数量守恒和活动代原子完成。
- 不新增 `quant_trade` 索引；现有权威表结构中的 `idx_quant_trade_cycle_scope(credential_id,symbol,trade_time,exchange_trade_id)` 已满足内层分页路径。

### generation 迁移 DDL 风险约束

- `V20261207_02__trade_cycle_projection_generation.sql` 对 8 个新增列明确指定 `ALGORITHM=INSTANT`。
- 普通索引创建和删除明确指定 `ALGORITHM=INPLACE, LOCK=NONE`，不接受静默回退到更重的 COPY/锁表算法；MySQL 不支持所要求算法/锁级别时应直接失败。
- 在线 DDL 不代表完全没有 metadata lock：开始/结束阶段仍可能等待已有事务释放 MDL。生产执行前必须排查长事务、目标表 pending metadata lock、可用磁盘空间和表/索引体量。
- INSTANT 列新增还受 InnoDB instant row-version 上限影响。本 migration 对 scope/cycle/fill 最多分别新增 6/1/1 列；目标库须先确认当前 `TOTAL_ROW_VERSIONS` 加本次缺失列数量不超过 MySQL 8.4 的上限 64。

### 迁移前只读预检脚本

新增 `script/sql/quant/quant_trade_cycle_generation_migration_preflight.sql`，只含 SELECT，包含五类检查：
1. 目标表 INSTANT row-version 当前值、待新增列数、预计新增后的值和 BLOCK/OK 状态；
2. 三张投影表的 InnoDB 估算行数、数据/索引占用和更新时间；
3. 三张目标表当前 metadata locks、连接和等待状态；
4. 已运行超过 30 秒的 InnoDB 事务；
5. 当前索引名称、唯一性及列顺序，帮助识别迁移是否已部分执行。

- 预检不自动终止或清理连接，不执行 DDL/DML；BLOCK、表引擎/权限 CHECK 或无法取得完整信息时，操作者必须暂停迁移并人工调查。
- CI 在旧版三张投影表 fixture 上、执行 generation migration 之前运行该预检，断言无 BLOCK/CHECK 且三张表各自返回 OK。随后执行迁移两次，继续校验历史 generation 0、字段和索引、跨代可并存、同代重复由 MySQL 1062 拒绝。

### CI 验收

- Run #47865980464（Run #1029）SUCCESS：真实 Mapper SQL 的 EXPLAIN 与 2,001 笔/11 页投影通过；`TradeCycleProjectionMySqlIntegrationTest` 10/10，Java 25 + MySQL 8.4 定向 Maven 598/598，0 failures、0 errors、0 skipped。
- Run #47867723868（Run #1035）SUCCESS：MySQL 8.4 迁移前 preflight 五组 SELECT 执行成功，三张投影表通过 OK 门禁；在线 DDL migration 连续执行两次成功；定向 Maven 598/598，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47867723868

### 部署边界与剩余工作

- CI 使用合成旧表 fixture，不代表已经检查或迁移生产数据库。生产 preflight 必须在目标 schema 上执行，并留存真实 row-version、表体量、MDL、长事务、索引和磁盘空间结果。
- 部署前必须备份并安排维护窗口；停止/排空旧版 projection worker 后运行 preflight 和 migration，再部署新版 writer/reader，验证活动代和查询数据后再开放定时 worker。禁止旧版全量 DELETE writer 与新版 generation writer 并行。
- MySQL 8.4 2,001 笔/11 页集成样例和 EXPLAIN 属于代码级回归与小规模执行计划验证，不等价于生产大账户持续压力测试、回收吞吐测试或 migration 锁耗时测量。
- 6C 的生产跨账本 SELECT-only audit 仍未执行；本会话没有目标生产 MySQL 连接，不能将 MySQL CI 夹具验收替代生产账本审计。

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；目标生产 MySQL 跨账本只读审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 90% | 80% | generation 分页、租约 fencing、原子切换、旧代清理、Hedge/开平跨页、2,001 笔多页、真实 Mapper EXPLAIN、迁移前只读门禁和在线 DDL 均通过 CI；生产迁移和真实规模压力测试待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 20% | 15% | 第一轮职责矩阵、写入点和恢复依赖审查完成；尚需增加边界回归测试并处理/记录兼容问题 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

阶段 6 实施进度：61.7%；验收进度：58.3%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 61.7% | 58.3% | 进行中；6C 生产跨账本审计待执行；6D 生产迁移/压力验收未完成；6E 已完成首轮职责盘点，边界回归测试待补 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：55.1%（按 12 阶段等权）。
- 12 阶段整体验收进度：54.9%（按 12 阶段等权）。
- 下一步：目标生产 MySQL 先执行并审阅只读 preflight，确认 row-version/MDL/长事务/磁盘空间，再在备份和维护窗口下执行 migration；生产历史跨账本审计和大账户压力/回收吞吐验收继续作为独立门槛。代码阶段 6E（财务事件、决策日志、执行事实日志职责边界）可进入设计盘点，但不能据此宣称阶段 6 完成。



## 5CA. 阶段六E财务事件、决策日志与执行事实职责边界盘点（2026-12-07）

### 本轮审查结论

本轮只做代码与表结构盘点，没有新增表、字段或修改交易行为。现有存储职责可以划分清楚，不应把不同生命周期合并成单一“交易日志”表。

| 业务事实/状态 | 当前权威存储 | 生命周期与语义 | 不得替代的职责 |
|---|---|---|---|
| 交易所逐笔成交事实 | quant_trade，并由 quant_strategy_fill_journal 保留原始观察与归属处理状态 | quant_trade 是本地逐笔成交账本；journal 的交易所原始字段未知时保留 NULL，归属状态可从 CAPTURED/WAITING_ORDER/PENDING_FACTS 迁移至 ATTRIBUTED/CONFLICT | 不得用决策日志 FILL 镜像补造或覆盖成交财务事实 |
| 成交策略归属 | quant_strategy_fill_allocation | 只有精确订单、预派发意图、策略实例、开平仓角色和持仓周期均可证明时才写入；重复成交必须逐字段一致 | 不得按交易对、时间、净持仓或成交数量猜测策略归属 |
| 订单状态 | quant_order | Binance 订单快照和本地订单身份的单调合并；状态、累计成交量、均价随新事实推进 | 不代表执行请求是否曾触达交易所，也不替代逐笔成交 |
| 执行请求与恢复 | quant_execution_record | 通过幂等键记录 RESERVED/PENDING/CONFIRMED/UNKNOWN/FAILED/RECOVERED；包含恢复尝试、双重完整未执行核验和 PAPER 结算状态 | 不得将 REQUESTED/CONFIRMED 的计划状态视为已成交；实际数量/价格必须回到成交事实核验 |
| LIVE 外发派发与互斥门禁 | quant_order_dispatch_ticket、quant_live_dispatch_guard | 记录单账户/交易对外发请求、owner/lease/epoch、ACK/UNKNOWN/VERIFIED_NOT_EXECUTED 等发送边界事实 | 不替代 execution record 或 exchange order snapshot；ticket ACK 只确认派发请求响应，不证明成交 |
| 账户级财务流水 | quant_financial_event，游标在 quant_financial_event_sync_cursor | 收入历史（资金费、手续费、已实现盈亏、返佣、划转等）按账户级事件 identity 持久化；游标仅在整段同步成功后单调推进 | 不得直接当作策略分账；没有精确来源关联时 strategy_id/strategy_instance_id 必须保留 NULL |
| 交易周期与持仓统计 | quant_trade_cycle_scope / quant_trade_cycle / quant_trade_cycle_fill | 从原始成交和策略归属重建的 generation projection | 是派生读模型，不是资金或成交事实源 |
| 决策/交易观察日志 | quant_trade_decision_log | EVALUATION 合并计数；EXECUTION/ORDER/FILL 用于管理员观察；FILL 是 parent-linked 镜像并可聚合/迁移/删除 | 不得用于开平仓恢复、成交去重、财务对账或持仓数量计算 |
| 通知投递 | quant_notification | 业务事件 outbox、event identity、重试、发送租约和 sent 状态 | 不得当作业务交易事实或执行状态 |

### 调用链与反向依赖检查

- 交易成交权威链：TradingReconciliationService 收集严格完整的 Binance 成交历史，先捕获/补齐 quant_strategy_fill_journal，再按精确订单与意图写 quant_strategy_fill_allocation，最后以账户成交唯一键写入 quant_trade。冲突隔离在 journal 中持久化，不会改写已有原始成交。
- 财务事件链：同一对账服务通过 StrictBinanceIncomeCollector 获取完整收入窗口，按 incomeType + tranId 或零 ID 的不可变事实指纹幂等写入 quant_financial_event；只有整段 syncFinancialEvents 完成后才推进 cursor。缺字段或已存在事实发生差异时，对账失败且不推进游标。
- 执行恢复链：ExecutionRecoveryService 直接读取 quant_execution_record，依赖 Binance 精确订单/历史订单/成交核验和 OrderLedgerService；StrategyOrderCrashRecoveryService 使用已提交的不可变预派发意图和精确 Binance 订单恢复策略归属。未发现从 quant_trade_decision_log 读取恢复状态的路径。
- 决策日志链：TradeDecisionWriter 使用有界队列异步批量写入，队列满、持久化重试耗尽或关闭中断时会丢弃并告警；这是明确的非阻塞/可丢失观察链。TradeDecisionLogRepository 的 enrich 方向是从 execution record、order、protection 读取事实后补充日志，不是反向驱动这些领域状态。
- 私有 WebSocket ORDER_TRADE_UPDATE 经 UserDataStreamHub 转成日志事件；保护单确认由 ProtectionOrderService 侧写观察事件；人工执行入口记录执行观察行。以上均未替代原始成交/执行记录写入。
- TradeDecisionLogController 是管理员日志查询入口；日志表只通过决策日志 repository 暴露查询，不作为执行恢复 API。
- quant_notification 仅由通知服务作为发送 outbox 使用，与财务账本和执行恢复分开。

### 已发现的语义边界与风险

1. quant_trade 的 commission/realized_pnl 是逐笔成交返回的财务事实；quant_financial_event 保存账户收入历史事件。两者可能出现相同财务类型，但其来源粒度不同。任何账户盈亏或手续费汇总不得在未经事件身份/业务规则去重前直接把两表金额相加，否则存在重复统计风险。当前阶段仅确认写入边界，不擅自修改统计公式。
2. quant_trade.funding_fee 的实体注释明确指出完整资金费以 quant_financial_event 为准；对账创建成交行时只初始化该兼容字段为零，不用它承载收入历史。暂无证据可安全删除该列或历史值，因此保留，不做 schema 清理。
3. quant_financial_event DDL 保留 strategy_id/strategy_instance_id，但当前 syncFinancialEvents 创建事件时不设置这两个字段。收入事件没有经过验证的订单/成交身份映射时保持 NULL 是安全行为；不能按 symbol/time/amount 推测归属。当前审查未发现独立财务事件查询/报表服务，数据已持久化，但策略级或账户级展示消费路径尚需确认需求。
4. quant_trade_decision_log 的 FILL 子记录由日志 repository 镜像并聚合，主行也会更新；源 ORDER 显示行在迁移关联后可删除。它并非不可变账本。数据库异常可通过异步队列丢弃并告警，因此任何账本恢复或审计都不能依赖它完整。
5. quant_execution_record 与 quant_order_dispatch_ticket 都有状态，但不存在职责重复：前者跟踪业务执行命令与恢复终态；后者跟踪 LIVE 发送边界、串行占位和派发 ACK/UNKNOWN。不能删掉其中一张表来“统一状态”。

### 本轮不做的改动

- 不新增 finance/ledger/log 表；现有 quant_financial_event、quant_trade、quant_strategy_fill_journal、quant_strategy_fill_allocation 已覆盖独立事实和归属。
- 不将决策日志 writer 改成交易线程同步写入；其有界异步与可丢失语义是防止数据库日志故障阻塞真实交易的保护。
- 不自动补填财务事件的策略归属；在没有 exchange order/trade 级身份之前保留 NULL。
- 不删除 quant_trade.funding_fee，不更改财务聚合口径；需要先核对 API/报表消费者和历史数据。
- 不把 execution record、order dispatch ticket、order snapshot 合并为一张状态表；三者提交边界不同。

### 后续验收项

- 增加回归断言：决策日志队列满或数据库写入失败时，交易执行/恢复结果不变，且丢弃计数/告警可观测。
- 增加财务事件账本回放测试：同一 identity 相同事实幂等；同 identity 不同 amount/asset/type/time 必须失败且 cursor 不推进；不同 incomeType 同 tranId 可并存；tranId=0 使用指纹并明确完全相同事件无法区分的边界。
- 核查所有财务汇总读路径，明确 quant_trade 逐笔财务字段与 quant_financial_event 账户级收入之间的去重/汇总口径后，才能调整任何盈亏或费用统计。
- 阶段 6E 当前进度只计入职责盘点和写入/恢复依赖追踪；以上回归测试和财务查询口径仍未完成。

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；目标生产 MySQL 跨账本只读审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 90% | 80% | generation 分页、租约 fencing、原子切换、旧代清理、Hedge/开平跨页、2,001 笔多页、真实 Mapper EXPLAIN、迁移前只读门禁和在线 DDL 均通过 CI；生产迁移和真实规模压力测试待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 20% | 15% | 第一轮职责矩阵、写入点和恢复依赖审查完成；尚需增加边界回归测试并处理/记录兼容问题 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

阶段 6 实施进度：61.7%；验收进度：58.3%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 61.7% | 58.3% | 进行中；6C 生产跨账本审计待执行；6D 生产迁移/压力验收未完成；6E 已完成首轮职责盘点，边界回归测试待补 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：55.1%（按 12 阶段等权）。
- 12 阶段整体验收进度：54.9%（按 12 阶段等权）。
- 下一步：增加 6E 边界回归测试，重点验证决策日志异步写入失败不改变执行/恢复结果，以及财务事件 identity 重放冲突阻止 cursor 推进；随后核对所有财务展示/汇总读路径是否对 quant_trade 与 quant_financial_event 重复计数。生产跨账本审计、generation migration 和真实规模压力验收继续作为阶段 6 的独立门槛。



## 5CC. 阶段六E收入事件回放一致性与决策日志故障隔离验收（2026-12-08）

### 本轮修正

- `StrictBinanceIncomeCollector.collectWindow()` 原先在 identity key 相同时使用 record 的 `equals()` 判断财务事实是否相同。该比较会把数值相等但 scale 不同的金额（例如 `-5.00` 与 `-5.0`）误判为冲突，而 `identityKey` 和财务事件持久化语义均按数值金额处理。
- 新增 `sameImmutableFacts()`，复用财务事件账本的事实精度规则：symbol、incomeType、asset、transactionId、info 必须相同；amount 使用 `BigDecimal.compareTo()`；eventTime 按数据库保存的秒级精度比较。完全相同的零 transactionId 回放正常去重；金额、资产、事件类型、补充信息或有效事件时间不同仍失败关闭。
- `StrictBinanceIncomeCollectorTest.splitsSaturatedIncomePagesAndSortsDistinctFinancialFacts` 的 Mockito `argThat` 增加 NULL guard，防止 stub 安装/匹配阶段的 null 占位参数触发测试自身 NPE；没有放宽分页行为断言。
- `TradeDecisionLogTest` 与 `StrictBinanceIncomeCollectorTest` 均已加入 `strategy-market-data-contract-tests` profile 的 compiler `testIncludes` 白名单，并加入 workflow 的 Surefire `-Dtest` 选择器。此前仅修改 `-Dtest` 而未加入 compiler whitelist 不会编译/执行这两个类，现已用类级 Surefire 结果确认覆盖实际生效。

### 6E 边界验收结果

- 决策日志仍是有界异步、允许丢失的观察链；数据库写入失败不回传至已确认交易执行结果。
- `UnifiedTradeExecutionServiceTest.decisionLogDatabaseFailureDoesNotChangeConfirmedExecutionResult` 使用 TESTNET 已确认开仓和真实 `TradeDecisionLogService`，模拟后台 repository 数据库故障；确认返回仍为 FILLED，执行记录 ACCEPTED 和订单账本写入完成，日志 writer 增加 dropped 计数。
- `TradeDecisionLogTest` 8 项全部通过，覆盖队列满不阻塞 producer、不在 producer 线程执行 DB 写入、后台写入线程隔离、数据库失败重试/丢弃/告警、关闭行为及事件快照语义。
- `StrictBinanceIncomeCollectorTest` 9 项全部通过，覆盖收入窗口饱和递归分段、排序、同 tranId 不同 incomeType 区分、零 tranId 不同事实指纹并存、完全相同回放去重、负 tranId 和财务字段缺失失败关闭。
- `TradingReconciliationTransactionTest` 7/7 通过；其中财务事件写入成功后才推进 income cursor、identity 冲突时记录降级且不推进 cursor 两条边界均纳入本次执行。
- `StrictBinanceIncomeCollector.identityKey()` 是采集端和 `TradingReconciliationService.syncFinancialEvents()` 共用的身份算法入口；未增加第二套身份算法或数据库字段。
- 对现有读路径复核：账户成交分页读取 `quant_trade`，交易周期页读取由原始成交重建的周期 projection；`QuantFinancialEventMapper` 当前仅为基础 Mapper，没有将账户收入事件再合并进成交手续费/已实现盈亏的聚合 SQL。现阶段未发现这两条既有读路径重复累计同一财务金额的实现；没有改写任何账户盈亏/手续费公式。
- 财务事件仍是账户级独立资金流水，未经精确身份关联不得自动写入策略/实例归属；未知归属保持 NULL。尚未实现独立财务报表/展示消费，本轮不新增 API 或表。

### CI 验收

- Run #47874559053（Run #1043）SUCCESS：执行服务端日志数据库故障隔离 e2e 2/2，Maven 601/601。
- Run #47875038161（Run #1044）SUCCESS：`TradeDecisionLogTest` 当时尚未加入 compiler whitelist，故该次 601/601 不包含该类；不能作为 Writer 8 项验收。
- Run #47875647325（Run #1045）SUCCESS：加入 compiler whitelist 后 `TradeDecisionLogTest` 8/8，`UnifiedTradeExecutionServiceTest` 2/2，Maven 609/609。
- Run #47877223776（Run #1046）失败并暴露两个原先未执行的 collector 测试问题：零 tranId 回放金额 scale 被误判冲突，以及 Mockito matcher 未处理 null。该失败不是忽略项，已在本轮按账本语义修正。
- Run #47878060296（Run #1048）SUCCESS：`StrictBinanceIncomeCollectorTest` 9/9、`TradeDecisionLogTest` 8/8、`TradingReconciliationTransactionTest` 7/7、`UnifiedTradeExecutionServiceTest` 2/2、`TradeCycleProjectionMySqlIntegrationTest` 10/10；Java 25 + MySQL 8.4 定向 Maven 618/618，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47878060296

### 尚未完成的 6E/阶段六门槛

- 尚未在目标生产数据库执行财务事件完整历史 identity 冲突审计；当前结果只证明代码和 MySQL 8.4 CI fixture。
- 当前没有独立财务事件展示/报表入口。若后续增加账户净收入/费用汇总，必须显式区分成交级 `quant_trade` 字段与账户级 `quant_financial_event`，不能直接相加；需要先定义 funding、commission、realized PnL 等 incomeType 与成交记录之间的去重口径。
- 6C 目标生产 MySQL 跨账本只读审计仍待执行；6D generation migration、真实数据索引/DDL 锁评估和大账户压力测试仍待执行。
- 阶段 6F 兼容和全量验收尚未开始；本轮不能据此将阶段 6 标记为完成。

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；目标生产 MySQL 跨账本只读审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 90% | 80% | generation 分页、租约 fencing、原子切换、旧代清理、Hedge/开平跨页、2,001 笔多页、EXPLAIN 和崩溃接管恢复均通过 CI；生产迁移/压力验收待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 45% | 40% | 职责隔离、收入 identity/cursor、日志故障隔离和对应 CI 回归已通过；生产财务审计及报表汇总口径待明确 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 0% | 0% | 未开始 |

阶段 6 实施进度：65.8%；验收进度：62.5%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 65.8% | 62.5% | 进行中；6C 生产审计待执行，6D 生产迁移/压力验收未完成，6E 代码级回归已通过但生产财务审计/汇总口径待完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：55.5%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.2%（按 12 阶段等权）。
- 下一步：完成目标生产 MySQL 的 6C 财务/成交跨账本只读审计与 6D generation migration/索引锁影响评估；随后完成阶段 6F 的兼容和全量回归。若需要新增财务展示，先定义账户收入与成交级财务字段的业务去重口径，不直接把两张账本金额相加。



## 5CD. 阶段六F周期投影 schema 精度漂移与 MySQL 8.4 只读兼容预检（2026-12-08）

### 兼容核对结果

- 对照权威 `script/sql/quant/quant_db_表结构.sql`、`V20261104_01__account_trade_cycle_projection.sql`、`V20261207_02__trade_cycle_projection_generation.sql`：
  - `quant_trade_cycle_scope` generation 字段由 V02 增加；列名、NULL 属性、默认值与权威 DDL 一致。
  - `quant_trade_cycle` / `quant_trade_cycle_fill` generation 字段及唯一索引由 V02 增加；活动代、staging 代唯一键与权威 DDL 一致。
  - `idx_quant_trade_cycle_recent_closed` 不在 V01 中，但由 `V20261114_01__recent_close_equity_recovery_index.sql` 创建；不是缺失迁移。
  - `idx_quant_trade_cycle_scope` 由 V01 创建；活动代查询索引由 V02 创建；本轮未发现其他缺失的生产索引迁移。
- 确认存在历史数值精度漂移：V01 新建周期 projection 时采用更宽的 DECIMAL：
  - Cycle：`opening_quantity/closing_quantity/remaining_quantity/realized_pnl DECIMAL(28,10)`，`opening_notional/closing_notional DECIMAL(38,16)`，`entry_price/close_price DECIMAL(28,16)`。
  - Fill：`allocated_quantity/commission/realized_pnl DECIMAL(28,10)`，`price DECIMAL(28,16)`。
  - 权威建库 DDL 对应列定义统一为 `DECIMAL(20,10)`。
- 后续 V02 只处理 generation 列和索引，没有收窄这些旧 DECIMAL 列。更宽列当前可以承载权威目标精度的数据，但不能据此假设现有历史值一定能够无损收窄。
- 没有直接追加 MODIFY COLUMN 迁移。MySQL 8.4 将改变列数据类型列为仅支持 `ALGORITHM=COPY` 的操作；这会重建表并不允许并发 DML，因此必须先检查真实数据及维护窗口，而不是将其误标为在线 DDL。官方依据：https://dev.mysql.com/doc/refman/8.4/en/innodb-online-ddl-operations.html

### 新增只读预检

- 新增 `script/sql/quant/quant_trade_cycle_precision_compatibility_preflight.sql`，仅两组 SELECT：
  - 逐列对比当前类型与权威目标 `DECIMAL(20,10)`，区分 MATCH、WIDER_DECIMAL_REQUIRES_DATA_CHECK、缺列和类型不兼容。
  - 对 12 个目标列计算无法无损表示为 `DECIMAL(20,10)` 的行数及最大绝对值；范围门槛为绝对值小于 10^10，小数精度不得超过 10 位。
- 脚本没有 CREATE / ALTER / INSERT / UPDATE / DELETE / DROP 等变更语句；执行不会修改历史数据或 schema。
- 保留 legacy wider DECIMAL 是当前兼容策略；只有在生产预检所有损失行数为 0、且维护窗口/磁盘空间/table-copy 代价已明确后，才考虑新增收敛迁移。否则保持宽列并同步记录 DDL 漂移。

### MySQL 8.4 CI 验收

- `.github/workflows/strategy-isolation-validation.yml` 的 MySQL preparation 增加独立精度兼容 fixture：
  - 安全样例：12 列均为 legacy wider DECIMAL，预检结果必须有 12 条 WIDER_DECIMAL_REQUIRES_DATA_CHECK，损失计数全部为 0。
  - 异常样例：将 Cycle `opening_notional` 注入 10^10，Fill `price` 注入超过 10 位小数；预检必须准确报告这两列各 1 条，其余列为 0。
  - 执行预检前静态确认脚本是 SELECT-only；执行后再次读取异常值，确认原值未被改变。
- Run #47880222049（Run #1050）SUCCESS：MySQL 8.4 初始化、cycle generation migration、精度兼容预检安全/异常样例、Java 25 定向 Maven 全部通过；618/618，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- 本次关键投影回归类仍通过：`TradeCycleProjectionMySqlIntegrationTest` 10/10、`TradeCycleProjectionServiceTest` 5/5、`TradeCycleAssemblerTest` 11/11；收入事实与日志覆盖亦包含在 618 项中。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47880222049

### 尚未完成的 6F/阶段六门槛

- 本次 CI 使用隔离 fixture，证明预检语句在 MySQL 8.4 上可执行且正确识别人为构造的安全/损失数据；并不代表目标生产库 12 列当前损失计数已为 0。
- 必须在目标生产 MySQL 先做备份/维护窗口评估，再运行只读 `quant_trade_cycle_precision_compatibility_preflight.sql`，保存列类型、损失行数及最大值结果；本轮没有连接或修改生产数据库。
- 若生产 loss count 为 0，也不意味着必须收窄：更宽列目前兼容应用；是否收敛应比较 DDL 一致性收益、表复制时间、磁盘双份空间、停写窗口和回滚方案。
- 6C 目标生产 MySQL 跨账本审计、6D generation migration / 大账户压力验收仍未完成；阶段 6F 还需要合并所有迁移链、做真实目标库审计和完整上线回归，当前不能标记阶段 6 完成。

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；目标生产 MySQL 跨账本只读审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 90% | 80% | generation 分页、租约 fencing、原子切换、旧代清理、Hedge/开平跨页、2,001 笔多页、EXPLAIN 和崩溃接管恢复均通过 CI；生产迁移/压力验收待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 45% | 40% | 职责隔离、收入 identity/cursor、日志故障隔离和对应 CI 回归已通过；生产财务审计及报表汇总口径待明确 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 15% | 10% | 索引迁移链核对、DECIMAL 漂移定位、只读兼容预检和 MySQL 8.4 正/负向样例已完成；目标生产库审计和全量验收待执行 |

阶段 6 实施进度：68.3%；验收进度：64.2%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 68.3% | 64.2% | 进行中；6C 生产跨账本审计待执行，6D generation 生产迁移/压力验收未完成，6E 代码回归已通过但生产审计/报表口径待完成，6F 生产 schema 审计和全量兼容验收待完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：55.7%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.3%（按 12 阶段等权）。
- 下一步：在目标生产 MySQL 备份/维护窗口评估下运行 DECIMAL 兼容预检和 6C 跨账本审计；根据真实损失计数决定是否保持宽列或另建 table-copy 收敛迁移。然后完成 6D generation migration 真实规模压力验收和阶段 6F 全量回归。不要将 CI fixture 结果冒充生产数据结论。


## 5CE. 阶段六D崩溃接管恢复闭环与阶段六F完整迁移链验收（2026-12-08）

### 6D：generation 崩溃恢复端到端 MySQL 验收

- 新增 `TradeCycleProjectionMySqlIntegrationTest.crashedGenerationIsFencedReclaimedAndCleanedBeforeNewGenerationBecomesActive`，在 MySQL 8.4 实际执行以下状态序列：
  1. scope 初始活动代为 generation 0，dirtyVersion=1。
  2. worker A claim generation 1，并写入该 staging 代的一条 Cycle 和 Fill；随后将 lease 设置为过期，模拟进程中断留下未完成 staging 数据。
  3. worker A 的旧 token 续租失败；worker B claim 到 generation 2，不能复用 generation 1。
  4. worker A 的旧 token 无法 renew 或 complete；旧 generation 1 的 Fill/Cycle 被 inactive-generation cleaner 按先 Fill 后 Cycle 顺序清理。
  5. worker B 写入 generation 2 后完成 fencing 条件更新，active generation 原子切到 2，projectedVersion 推进到 1，状态变为 READY。
  6. 回收器随后清理旧 active generation 0，保留新活动 generation 2；scope 不再存在非活动遗留代。
- 这验证了“租约过期后从不可变原始成交重新 claim 更高 generation、完整重建，再原子切换”的实际数据路径，而非只验证单独的 claim/cleanup Mapper。
- 保持不变的设计边界：没有伪造持久化 Session checkpoint；恢复 worker 从原始成交头部完整重放，避免只恢复 keyset cursor 却丢失活动 Cycle、显式 cycle key 和 Hedge 方向阻断状态。

### 6F：MySQL 8.4 完整迁移链与数值精度兼容预检

- 修正 CI 的完整迁移链索引断言：原先在 `information_schema.statistics` 中用 `COUNT(*)` 统计索引列记录数，把多列索引计成多行；改成按 `table_name + index_name` 去重计数。没有修改生产索引定义或 migration。
- 修正 generation 迁移预检的 shell 命令替换引号/括号顺序，保留独立诊断退出码；修复后迁移预检、InnoDB 字典可见性和后续精度预检均通过。
- CI MySQL 8.4 前置阶段验证：
  - 完整迁移链 `V20261104_01`、`V20261104_02`、`V20261114_01`、`V20261207_02` 顺序执行。
  - generation migration 幂等执行、旧代 generation 0 数据保留、索引替换与跨代唯一键隔离。
  - generation 预检在测试连接具备 PROCESS 权限时能读取三张 InnoDB 投影表的内部字典和 row-version 状态；仍保留 BLOCK/CHECK fail-closed 判断。
  - DECIMAL compatibility preflight safe fixture 的 12 个目标列均识别为 wider-decimal、lossy row count 为 0；unsafe fixture 精确识别 opening_notional 超范围与 fill.price 超 10 位精度两类各 1 行问题。
  - 数值预检 SQL 保持 SELECT-only，测试构造的异常值未由预检脚本修改。
- Workflow 诊断仍保留独立退出码，能区分迁移链列/索引检查、表引擎/字典可见性、precision 数据样例检查和 generation preflight 结果检查。

### CI 最终验收

- Run #47912239725（Run #1070）SUCCESS：MySQL 8.4 recovery-source schema / 完整迁移链 / generation 预检 / DECIMAL 安全与异常样例全部通过。
- Java 25 定向 Maven：618/618，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- 重点测试类：`TradeCycleProjectionMySqlIntegrationTest` 10/10、`TradeCycleProjectionServiceTest` 5/5、`TradeCycleAssemblerTest` 11/11、`TradeCycleMapperSqlContractTest` 1/1；原有 KlineSlopeRateStrategyTest 仍 33/33。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47912239725

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；目标生产 MySQL 跨账本只读审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 95% | 85% | generation 分页、批量 upsert、lease/token fencing、原子切换、旧代回收、Hedge/开平跨页、2,001 与 100,001 笔多页、真实 Mapper EXPLAIN 和崩溃接管恢复均通过 CI；生产迁移/压力验收待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 45% | 40% | 职责隔离、收入 identity/cursor、日志故障隔离和代码级回归已通过；生产财务审计及报表汇总口径待明确 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 18% | 13% | 完整 MySQL 迁移链、generation/DECIMAL 只读预检及正负向 CI 样例通过；目标生产 schema 审计和最终全量上线验收待执行 |

阶段 6 实施进度：69.7%；验收进度：65.5%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 69.7% | 65.5% | 进行中；6C 生产跨账本审计待执行，6D generation 生产迁移/真实大账户压力验收待执行，6E 生产财务审计/报表口径待完成，6F 目标生产 schema 审计和最终上线验收待完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：55.8%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.5%（按 12 阶段等权）。
- 下一步：执行目标生产 MySQL 的 6C 成交/分配跨账本只读审计、6D generation migration 前置评估与大账户压力测试、6F DECIMAL/schema 兼容只读预检；保存真实结果后再决定是否需要 table-copy 精度收敛迁移。生产部署仍须先停旧投影 worker，再迁移和部署新 writer/reader，禁止新旧投影 worker 并行混跑。CI fixture 结果不得替代生产数据验收。



## 5CF. 阶段六D批量 upsert 与超过十万笔成交分页投影验收（2026-12-08）

### 本轮实施

- 将分页 staging 写入从逐条 Mapper 调用改为批量 upsert：
  - `upsertGenerationCyclesBatch(cycles, generation)`
  - `upsertGenerationCycleFillsBatch(fills, generation)`
  - 每页最多 200 笔成交，单批 SQL 只处理本页发生变化的周期快照和分配记录；空集合跳过，不生成空 VALUES SQL。
  - `ON DUPLICATE KEY UPDATE` 只更新可变投影字段，保留账户、交易对、generation、逻辑 cycle key 和成交唯一 identity。
- 保持固定页大小 200，不因压测扩大单次事务或 JDBC batch 的行数。
- 新增 MySQL 8.4 集成测试 `generationProjectionStreamsMoreThanOneHundredThousandFillsAcrossKeysetPages`：
  - 通过 JDBC batch insert 分批写入 100,001 笔成交，避免测试自身一次性构造巨大 SQL。
  - 生产重建入口按 200 笔/page keyset 读取 501 页，并通过批量 Cycle / Fill upsert 写入 staging generation。
  - 验证一个 Cycle、100,001 条 Fill allocation、fill_count、opening_quantity、remaining_quantity、active_generation 和 projected_version 均正确。
- 2,001 笔多页用例通过 MyBatis `MappedStatement.getBoundSql()` 获取真实 `selectSourceFillsPage` SQL，再执行 MySQL `EXPLAIN`；断言源表使用 `idx_quant_trade_cycle_scope` 且成交主表访问没有退化为 filesort。

### CI 验收与失败修正记录

- Run #47913150375（Run #1073）失败：批量 upsert Mapper 已改，但当时旧版 Service 单测仍验证逐条 `upsertGenerationCycle / upsertGenerationCycleFill`，造成 2 个 mock interaction 断言失败；MySQL 投影集成测试 10/10 已通过，问题不在批量 SQL。
- Run #47913154644（Run #1074）SUCCESS：Service 单测改为验证批量 upsert、空页跳过及 staging 失败不切换活动代；定向 Maven 618/618，0 failures、0 errors、0 skipped。
- Run #47913165577（Run #1075）SUCCESS：`TradeCycleProjectionMySqlIntegrationTest` 11/11；新增 100,001 笔、501 页投影用例通过；Java 25 + MySQL 8.4 定向 Maven 619/619，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- CI：
  - https://github.com/dongsilong/AiQuant/actions/runs/47913154644
  - https://github.com/dongsilong/AiQuant/actions/runs/47913165577

### 当前 6D 生产边界

- 本轮证明 CI MySQL 8.4 环境中超过原有 100,000 笔失败关闭门槛的输入，可通过 generation staging 完整分页投影；这不等同于真实生产库的吞吐、DDL 锁时间或资源占用验收。
- 进程恢复仍采用租约过期后分配更高 generation，并从原始成交头部完整重放；未增加不完整的游标 checkpoint。
- 批量 upsert 每页受 200 条上限约束；未增加新表，也未放宽旧版 worker 与新版 generation worker 禁止混跑的部署约束。
- 当前仍需评估 `sourceFillProjectionJoins` 中 pre-dispatch / execution 子查询在多订单、高历史量 scope 下的重复聚合成本；本轮 100,001 笔样例主要验证分页与批写，订单基数较低，不能代表高订单基数场景。
- 目标生产数据库迁移、真实账户索引计划、并发 DML/DDL 锁影响、CPU/IO、buffer pool 与旧代回收吞吐仍待实际评估；6C、6E 生产账本审计也未完成。

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；目标生产 MySQL 跨账本只读审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 95% | 85% | 分代分页/批量写入、崩溃接管、旧代回收、跨页 Hedge/开平和 100,001 笔多页验证均通过；生产数据库验收待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 45% | 40% | 职责隔离、收入 identity/cursor、日志故障隔离和代码级回归已通过；生产财务审计及报表口径待明确 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 18% | 13% | 完整迁移链与 DECIMAL 只读兼容预检已通过 CI；目标生产 schema 审计和全量验收待执行 |

阶段 6 实施进度：69.7%；验收进度：65.5%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 69.7% | 65.5% | 进行中；6C/6E 生产账本审计待执行，6D generation 生产迁移/压力评估待执行，6F 真实生产 schema 兼容验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：55.8%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.5%（按 12 阶段等权）。
- 下一步：验证 source-fill page 查询在大量 `quant_strategy_pre_dispatch_intent` 与 `quant_execution_record` 数据下的 join / derived-table 聚合成本，构造多订单基数的 MySQL 8.4 集成样例，并仅依据 EXPLAIN 与实际测试决定是否调整 joins。随后再做目标生产 MySQL 的 6C/6E 只读账本审计和 6D/6F schema/性能评估；不得将 CI fixture 结果当成生产结论。



## 5CG. 阶段六D分页关联 LATERAL 优化与 MySQL EXPLAIN 验收（2026-12-08）

### 本轮实施

- 修正 `sourceFillProjectionJoins` 中两个每页重复执行的全范围聚合：
  - 原 `quant_strategy_pre_dispatch_intent` 按整个 credential/symbol 范围 GROUP BY client_order_id；现改为基于当前页成交关联到的 order.client_order_id 做 `LEFT JOIN LATERAL` 聚合。
  - 原 `quant_execution_record` 按整个 credential/symbol 范围 GROUP BY exchange_order_id；现改为按当前页成交的 exchange_order_id 做 `LEFT JOIN LATERAL` 聚合。
- LATERAL 仍保留原有来源事实语义：operation_type / position_side / position_cycle_key / exchange_side / strategy_instance_id 的 MIN 和 DISTINCT 冲突判断不变；无来源行仍表示无冲突，不会被聚合子查询制造一条虚假 UNKNOWN。
- 关联依赖权威表现有索引：pre-dispatch 的 `uq_pre_dispatch_client(credential_id,symbol,client_order_id)`，execution 的 `idx_quant_execution_cycle_lookup(credential_id,symbol,exchange_order_id,operation_type)`；没有新增生产索引或表。
- 新增 SQL contract：要求两个关联使用 LATERAL，禁止恢复为每个页面重新 GROUP BY 整个 credential/symbol 历史。
- 新增 MySQL 8.4 高订单基数集成测试：400 个完整 one-way 周期，每周期两笔不同订单（OPEN/CLOSE）、800 条 order/intent/pre-dispatch/execution 事实和 2,000 笔成交；每个周期严格先完成开仓再平仓，遵守账户范围 one-way 只有一个活动周期的既有规则；分页完成后断言 400 个 CLOSED/VERIFIED Cycle、800 条 OPEN allocation、1,200 条 CLOSE allocation、incomplete_count=0。
- 对 MyBatis 真实 `selectSourceFillsPage` BoundSql 运行 `EXPLAIN FORMAT=JSON`，明确断言 pre-dispatch LATERAL 使用 `uq_pre_dispatch_client`，execution LATERAL 使用 `idx_quant_execution_cycle_lookup`。不是只对简化 SELECT 做 explain。

### CI 验收与失败修正记录

- Run #47914698943（Run #1078）失败：第一版高订单样例错误地假设 one-way 模式能同时存在 400 个活动周期；实际组装器将同一账户/交易对同方向开仓归并到唯一活动 Cycle。其余 11 个周期集成测试及 SQL contract 2/2 通过。
- Run #47915807255（Run #1079）失败：改为 400 个完整周期后，测试夹具为不同 Fill 角色分配的主键段间隔不足，产生重复 quant_trade.id；不是 LATERAL SQL 或投影逻辑故障。
- Run #47916302219（Run #1080）SUCCESS：修正 one-way 样例语义和 Fill / tradeId 主键段后，MySQL 8.4 集成测试 11/11，定向 Maven 620/620，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- Run #47916832047（Run #1081）SUCCESS：新增真实 MyBatis BoundSql 的 EXPLAIN JSON，两个 LATERAL 均命中指定现有索引；MySQL 集成测试 11/11、SQL contract 2/2，定向 Maven 620/620，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- 前序大账户压力仍保持通过：Run #47913165577（Run #1075）100,001 笔成交、501 页、Maven 619/619；Run #1081 的周期集成类再次 11/11。
- CI：
  - https://github.com/dongsilong/AiQuant/actions/runs/47916302219
  - https://github.com/dongsilong/AiQuant/actions/runs/47916832047

### 本轮结论与生产边界

- 两类全范围衍生表聚合已改为当前页关联键的 LATERAL 读取；真实 EXPLAIN 证明对应索引实际命中。
- MySQL 8.4 CI 中 400 个完整周期 / 800 个订单关联事实 / 2,000 笔成交通过；既有 100,001 笔、501 页大账户用例也通过。
- 没有修改持仓周期 one-way / Hedge 归并语义，没有新增生产表或索引，没有改变分页页大小 200。
- 该证据仍是 CI fixture，不替代目标生产 MySQL 的 EXPLAIN、CPU/IO、buffer pool、锁等待、实际订单基数和回收吞吐评估；6C/6E 生产账本审计仍未连接目标数据库。

### 最新阶段 6 子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 60% | 55% | CI 通过；目标生产 MySQL 跨账本只读审计待执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 96% | 86% | 分代分页/批写、崩溃接管、旧代回收、跨页 Hedge/开平、100,001 笔压力、高订单基数 LATERAL 和真实索引 EXPLAIN 均通过 CI；生产迁移/实库压力验收待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 45% | 40% | 职责隔离、收入 identity/cursor、日志故障隔离和代码级回归已通过；生产财务审计及报表汇总口径待明确 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 18% | 13% | 完整 MySQL 迁移链、generation/DECIMAL 只读预检正负样例通过 CI；目标生产 schema 审计和最终上线验收待执行 |

阶段 6 实施进度：69.8%；验收进度：65.7%。

### 最新全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 69.8% | 65.7% | 进行中；6C/6E 生产账本审计待执行，6D generation 生产迁移/真实大账户压力评估待执行，6F 目标生产 schema 兼容验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：55.8%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.5%（按 12 阶段等权）。
- 下一步：对 6E 收入/手续费事件和财务报表查询路径进行最后一轮代码核对，明确 `income_event_key` 去重范围、cursor 推进原子性、unknown strategy attribution 和 reporting aggregation 是否复用同一权威账本；目标生产财务审计待连接目标 MySQL 后执行。6D/6F 真实库迁移、索引与压力验收仍保持独立待办，禁止用 CI fixture 替代生产事实。



## 5CH. 阶段六C成交账本只读审计扩展与CI契约保护（2026-12-08）

### 本轮实施

- 扩展 `script/sql/quant/quant_fill_ledger_read_only_audit.sql`，保留原 A-F 六组检查，新增：
  - G：将策略成交分配与对应 `quant_strategy_order_intent` 的 strategy/instance/exchange side/position side/fill role/cycle key 逐项比较；
  - H：检查原始成交状态为 `ATTRIBUTED` 但不存在精确分配记录的异常；
  - I：列出没有精确订单意图的历史分配，明确按人工复核结果处理，不将早期订单意图功能上线前的数据自动判错。
- 审计仍为九条独立 SELECT，不包含写操作；费用资产仍分别核对，不合并不同币种金额；未知费用和 PnL 保留 NULL 语义。
- 新增 `StrategyFillLedgerReadOnlyAuditSqlContractTest`，覆盖只读语句数量、A-I 结果集存在、跨账本身份键、one-way BOTH 语义、策略意图比对、ATTRIBUTED 状态完整性和历史兼容边界。
- 测试文件加入 `ruoyi-quant/pom.xml` 的 `testIncludes`，并加入 `.github/workflows/strategy-isolation-validation.yml` 的 Surefire `-Dtest` 选择器，避免测试只存在但没有编译/执行。
- 测试 SQL 文件路径改为从当前工作目录逐级定位仓库根目录，避免依赖 Maven 从根目录或模块目录启动。
- 当前 CI 工作流已在 MySQL 8.4 fixture 中执行审计 SQL，覆盖干净数据无异常以及主账本 strategyId / strategyInstanceId 不一致能够被检出的场景。

### 代码提交

- `07964f5f7b427ba8c98718c1c7bf3e4371ddc5be`：审计 SQL 补充 G/H/I。
- `627e2b26308d153b9a044b5499b90b587a3a2949`：新增 SQL 契约测试。
- `d74dd1d36cb1a697a93c25437f23f1168ec12d1f`：加入 Maven 编译白名单。
- `2b206a298d13ccee87a3656745eb7e34bfdd2ab6`：加入 CI 执行名单。
- `cddfc1de65997ea2a82f1b80fa33ed445ca845ab`：稳定定位仓库 SQL 文件。
- `55b334ae14717769fba3a22b742810e735853ac0`：为 G/H/I 增加 MySQL 8.4 负向审计夹具。
- `6348f3b81b710741251e8ec2d60321a5f7a988bc`：修正无订单意图历史分配结果集的列顺序断言。

### 验证状态与边界

- 静态检查：九条 SQL 均以 SELECT 开始，审计脚本引用的 quant_trade、quant_strategy_fill_journal、quant_strategy_fill_allocation、quant_strategy_order_intent 字段均可在当前权威 DDL 中找到。
- CI Run #47920675644 对原审计 SQL 提交成功，但发生在 G/H/I 测试加入之前，不能作为新契约测试的最终验收。
- CI Run #47921430516 成功，但该 SHA 早于 Maven 编译白名单和 workflow 执行名单提交，不能证明新测试已执行。
- CI Run #47921484765 SUCCESS：`StrategyFillLedgerReadOnlyAuditSqlContractTest` 实际执行 4/4；定向 Maven 626/626，0 failures、0 errors、0 skipped，BUILD SUCCESS。该轮已验证九组 SQL 契约、只读边界和基础 MySQL fixture；但尚未加入 G/H/I 三组 MySQL 负向夹具。
- CI Run #47922643517 FAILURE：九组审计 SQL 正确返回 I 组历史分配行；失败点仅为工作流 grep 断言将列顺序写成 strategy/instance 在 symbol 前。G/H 两项负向断言已通过。已根据真实 MySQL 输出顺序修正断言，不修改审计 SQL。
- CI Run #47922894984：修正 I 组字段顺序后，MySQL 8.4 的 `Prepare MySQL 8.4 recovery-source schema` 步骤 SUCCESS；九组审计 SQL、G/H/I 三组负向夹具均通过。Java 25 / Maven 定向回归仍在执行，故本轮尚不能标记整个 workflow 为 SUCCESS。
- 包含测试编译白名单和 CI 测试选择器的后续运行仍需取得最终完成状态；最新工作流初始化/测试状态未确认前，不将新测试计为通过。
- MySQL 8.4 CI fixture 只证明预设样例的查询行为，不替代目标生产 MySQL 的历史账本审计。生产环境仍须执行九组结果集，并按实际异常修复；不得把 CI fixture 输出解释为生产零异常。
- 本轮没有修改 Java 交易执行逻辑、财务金额逻辑、数据表结构或历史数据。

### 更新后的阶段六子任务进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 65% | 55% | 九组只读审计和自动化契约已补齐；CI 最终结果及目标生产 MySQL 审计待完成 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 96% | 86% | 分代分页/批写、崩溃接管、旧代回收、跨页 Hedge/开平、100,001 笔压力、高订单基数 LATERAL 和真实索引 EXPLAIN 均通过 CI；生产迁移/实库压力验收待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 45% | 40% | 收入 identity/cursor、日志故障隔离和代码级回归已通过；本轮最后一轮读路径核对完成，生产财务审计及报表口径待明确 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 18% | 13% | 完整 MySQL 迁移链、generation/DECIMAL 只读预检正负样例通过 CI；目标生产 schema 审计和最终上线验收待执行 |

阶段 6 实施进度：70.7%；验收进度：65.7%。

### 更新后的全部 12 阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 70.7% | 65.7% | 进行中；6C/6E 生产账本审计待执行，6D generation 生产迁移/真实大账户压力评估待执行，6F 目标生产 schema 兼容验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：55.9%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.5%（按 12 阶段等权）。
- 下一步：先取得包含新测试的 CI 最终结果；随后执行目标生产 MySQL 九组跨账本只读审计并按异常类别处理。生产库不可用时继续完成 6D/6F 的部署前只读预检和兼容检查，但不得将代码或 CI 工作替代真实数据库验收。


## 5CI. 阶段六C九组只读审计的 MySQL 8.4 负向验收完成（2026-12-08）

### 本轮完成

- 成交账本审计 SQL 保持九组 SELECT（A-I），静态检查确认无 DML/DDL，引用字段均存在于当前分支权威 `script/sql/quant/quant_db_表结构.sql`。
- MySQL 8.4 工作流执行正常基线审计，要求九组结果集中不出现样例 BTCUSDT 异常。
- 通过独立负向样例验证 G：修改精确订单意图的 position_cycle_key 后，审计必须检出策略分配与订单意图冲突。
- 通过独立负向样例验证 H：删除 ATTRIBUTED 成交的精确分配后，审计必须检出“原始事实已归属但缺少分配”。
- 通过独立负向样例验证 I：插入一条没有精确订单意图的历史分配后，审计必须将其列为 review-only 记录，不作为自动失败。
- I 组首轮 CI 失败是 grep 断言字段顺序错误；日志确认 MySQL 已返回正确记录。修正断言后，后续完整工作流通过。
- 新增测试 `StrategyFillLedgerReadOnlyAuditSqlContractTest` 已由 Maven 实际执行 4/4。
- 本轮进一步将 CI 的 `quant_strategy_order_intent` 测试表改为从权威 DDL 直接提取，覆盖真实字段长度、NOT NULL、唯一键和 CHECK 约束；其后续 CI 正在验证该精确 DDL 夹具。

### CI 验收结果

- Run #47921484765 SUCCESS：测试类实际执行 4/4；Maven 定向回归 626/626，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- Run #47922643517 FAILURE：仅 I 组 grep 结果字段顺序错误；G/H 已通过，审计 SQL 正确返回历史分配行。
- Run #47922894984 SUCCESS：MySQL 8.4 准备步骤、A-I 九组查询、G/H/I 三种负向用例全部通过；`StrategyFillLedgerReadOnlyAuditSqlContractTest` 4/4；Java 25/Maven 626/626，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47922894984

### 阶段六C最新进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 订单、成交、执行记录、周期和日志数据模型/调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等、受理/UNKNOWN、状态单调性及部分成交 | 100% | 100% | 已完成 |
| 6C | 原始成交、不可变事实、重复去重与策略归属 | 70% | 65% | 九组审计、只读契约、MySQL 8.4 正常/负向样例已通过；目标生产 MySQL 九组历史数据审计未执行 |
| 6D | 交易周期投影、重建、历史对账和游标恢复 | 96% | 86% | 分代分页、恢复和高基数查询 CI 已通过；生产迁移与真实大账户评估待执行 |
| 6E | 财务事件、决策日志、执行事实日志职责边界 | 45% | 40% | 代码级 identity/cursor 和日志故障隔离检查已通过；生产财务审计待执行 |
| 6F | 阶段 6 数据兼容、集成回归及最终验收 | 18% | 13% | MySQL 迁移链及 DECIMAL 预检 CI 通过；目标生产 schema 兼容验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

### 全部 12 阶段最新进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；6C/6E 生产历史审计、6D 生产迁移/压力验收、6F 生产 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：完成权威 `quant_strategy_order_intent` DDL 夹具验证；然后继续核对 6D/6F 生产迁移前置条件。目标生产数据库的九组审计结果、迁移耗时和实际数据风险仍必须在目标库只读核验，不能以 CI fixture 代替。


## 5CJ. 阶段六D/六F 生产迁移预检复核与订单意图权威 DDL 测试适配（2026-12-08）

### 6D/6F 预检脚本复核

- `quant_trade_cycle_generation_migration_preflight.sql` 共 5 条 SQL 语句，全部为 SELECT；覆盖 InnoDB instant row-version 余量、表规模、metadata locks、长事务和当前索引。
- `quant_trade_cycle_precision_compatibility_preflight.sql` 共 2 条 SQL 语句，全部为 SELECT；按当前权威 DDL 的 DECIMAL(20,10) 目标检查字段类型和历史值是否存在范围/小数位损失。
- 对照 `V20261207_02__trade_cycle_projection_generation.sql` 与权威 `quant_db_表结构.sql`：
  - scope 的 6 个 generation/build 字段均存在；
  - cycle/fill 的 generation 字段均存在；
  - cycle 的 generation 唯一键、活动代查询索引均与迁移目标一致；
  - fill 的 generation 唯一键和 generation/cycle 索引均存在；
  - cycle 8 个财务/数量字段的权威目标类型均为 DECIMAL(20,10)。
- 本次只读代码核对未发现需要修改 migration 或 preflight SQL 的结构差异。生产端的 row-version、MDL、长事务、磁盘余量、表规模和真实执行耗时仍必须在目标库实测。

### 订单意图权威 DDL 夹具

- MySQL 8.4 审计工作流不再手写宽松的 `quant_strategy_order_intent` 表定义，改为从权威 `quant_db_表结构.sql` 提取 CREATE TABLE 语句，确保字段宽度、NOT NULL、唯一键及 CHECK 约束真实参与测试。
- Run #47923651892 的 MySQL 准备步骤成功，但 Maven 暴露 `StrategyPositionReviewMySqlIntegrationTest` 的测试 seed 遗漏必填 `client_order_id`，导致 7 个 setUp errors；不是生产逻辑错误，也不是新审计 SQL 失败。
- 已在 `StrategyPositionReviewMySqlIntegrationTest` 为测试订单意图补齐唯一 client_order_id（提交 `fbe4514b29e261df40c735e0026320446023a7a9`），不放宽权威 DDL，也不修改业务代码。
- CI Run #47924209289 SUCCESS：权威订单意图 DDL 夹具、A-I 成交账本审计、G/H/I 负向样例、`StrategyFillLedgerReadOnlyAuditSqlContractTest` 4/4、`StrategyPositionReviewMySqlIntegrationTest` 7/7 全部通过；Java 25 定向 Maven 626/626，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47924209289
- 新增精度预检类型负向用例：将测试库 `quant_trade_cycle.entry_price` 临时改为 `VARCHAR(40)`，要求预检返回 `BLOCK_TYPE_MISMATCH`；已提交到 CI，等待结果。

### 当前阶段六和全部阶段进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计、MySQL 8.4 正常/负向夹具通过；目标生产数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、原子切换、旧代回收、跨页/大数据量用例通过 CI；生产迁移/压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor、日志故障隔离的代码级回归已通过；生产财务审计待执行 |
| 6F | 阶段六数据兼容和集成验收 | 18% | 13% | 迁移链与 DECIMAL 预检通过 CI；目标生产 schema 兼容验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；6C/6E 生产数据审计、6D 生产迁移和压力验收、6F 目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：完成 Run #47924209289；通过后继续执行目标生产 MySQL 九组成交审计及 6D/6F 生产迁移只读预检。目标数据库尚未连接，本计划不把 CI fixture 或历史导出数据视为生产验收证据。


## 5CK. 阶段六F 精度预检非 DECIMAL 类型负向验收完成（2026-12-08）

### 本轮 CI 验收

- CI Run #47924878890 SUCCESS，提交 SHA：`9cf6bb7c872c7c69f7f3b98f83ef63dac9b7e04a`。
- MySQL 8.4 精度预检夹具将 `quant_trade_cycle.entry_price` 临时改为 `VARCHAR(40)`，预检结果必须为 `BLOCK_TYPE_MISMATCH`；该负向断言通过。
- Java 25 / Maven 定向回归：626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- 本轮只增加预检覆盖，不执行目标生产 DDL，不修改生产表或历史财务事实。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47924878890

### 当前阶段六和全部阶段进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复、批量投影及高基数查询 CI 通过；生产迁移和真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | 完整迁移链、DECIMAL 范围/精度正负样例及非 DECIMAL 类型阻断已通过 CI；目标生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：修正 DECIMAL 兼容性判断的整数位容量条件，并在 MySQL 8.4 增加 `DECIMAL(20,16)` 负向夹具，防止小数位足够但整数位不足的列被错误归类为更宽兼容类型。随后继续执行可自动化的 6F 预检覆盖；目标生产库九组账本审计和迁移窗口检查仍须在目标库执行，CI fixture 不替代生产验收。


## 5CL. 阶段六F DECIMAL 整数位容量误判修正与 MySQL 8.4 负向验收（2026-12-08）

### 预检逻辑修正

- 复核 `quant_trade_cycle_precision_compatibility_preflight.sql` 时发现，原“更宽 DECIMAL”判断只比较 `numeric_precision >= 20` 和 `numeric_scale >= 10`，没有比较整数位容量。
- 反例 `DECIMAL(20,16)` 只有 4 位整数位，不能表示目标 `DECIMAL(20,10)` 的 10 位整数范围；原判断会将其错误标为 `WIDER_DECIMAL_REQUIRES_DATA_CHECK`。
- 已将超集判断修正为同时满足 `numeric_precision - numeric_scale >= 10` 和 `numeric_scale >= 10`。不满足任一容量条件的 DECIMAL 类型归入 `BLOCK_TYPE_MISMATCH`。
- 仅修改只读预检 SQL 和 CI 夹具，不改业务逻辑、不改迁移脚本、不触碰目标生产数据库。预检 SQL 继续保持 SELECT-only。

### MySQL 8.4 与 Maven 验收

- CI Run #47925770164 SUCCESS，SHA：`fbd8ddb6dc0c521d3358fa57b1362ac7e2b52892`。
- MySQL 8.4 负向夹具先将 `entry_price` 改为 `VARCHAR(40)`，断言 `BLOCK_TYPE_MISMATCH`；随后改为 `DECIMAL(20,16)`，再次断言 `BLOCK_TYPE_MISMATCH`，两种类型边界均通过。
- 原有 12 个更宽 DECIMAL 列兼容分类、零损失数据样例、DECIMAL(20,10) 整数范围溢出、小数位损失检测，以及完整迁移链夹具均继续通过。
- Java 25 / Maven 定向回归：626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47925770164

### 当前阶段六和全部阶段进度

本轮修正补齐了预检边界，但未执行目标生产库 schema 检查、账本审计或迁移窗口检查，因此不提高阶段 6F 的生产验收比例。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复、批量投影及高基数查询 CI 通过；生产迁移和真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | 完整迁移链、DECIMAL 类型/整数范围/小数精度预检正负样例通过 CI；目标生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：生产 MySQL 不可由当前连接访问，故继续完善 6C/6D/6F 的部署前可重复只读检查和兼容契约；生产九组账本结果、row-version/MDL/长事务/空间与迁移实测仍作为阶段六最终验收门槛，不以 CI 结果替代。


## 5CM. 阶段六F DECIMAL signedness 门禁补充（MySQL 8.4 夹具通过，整体验收进行中）（2026-12-08）

### 本轮修正

- 继续审查 signed DECIMAL(20,10) 目标字段时发现，`DECIMAL(30,10) UNSIGNED` 即使整数位和小数位均足够，也无法表示负数，不能视为 signed 目标列的兼容超集。
- 已在“更宽 DECIMAL”判断中增加 `column_type NOT LIKE '%unsigned%'` 条件。带 UNSIGNED 的 DECIMAL 对 signed 目标字段输出 `BLOCK_TYPE_MISMATCH`。
- CI 增加 MySQL 8.4 负向夹具：将 `quant_trade_cycle.entry_price` 改为 `DECIMAL(30,10) UNSIGNED`，核对精确列类型、目标类型及 `BLOCK_TYPE_MISMATCH` 状态。
- 首次运行 #47926308977 的 SQL 结果已正确输出 BLOCK，但 shell grep 正则过度转义，导致测试断言退出码 69。已改用 awk 按制表符分列精确比较，不调整 SQL 结果或放宽条件。

### 验证状态

- 最新完整工作流 Run #47926550521，SHA：`ab3b84995c45f33b3f239ab9a8b8089c7bbd7fe1`。
- MySQL 8.4 预检和 signedness 负向夹具步骤已 SUCCESS；日志中 `entry_price | decimal(30,10) unsigned | decimal(20,10) | BLOCK_TYPE_MISMATCH` 与预期一致。
- Java 25、Maven wrapper 已通过；Maven 626 项定向回归仍在执行，本次提交暂不标记完整 CI SUCCESS。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47926550521

### 当前阶段六和全部阶段进度

本轮属于预检代码及自动化覆盖完善；目标生产库 schema、数据账本和迁移窗口均未实测，进度百分比保持不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复、批量投影及高基数查询 CI 通过；生产迁移和真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | 精度范围、整数位、signedness、非 DECIMAL 类型及迁移链夹具已加入；本轮 Maven 回归待完成，目标生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 当前阻塞：本轮 Maven 回归尚未结束；目标生产 MySQL 仍不可由当前连接访问。最终阶段六验收必须包括生产九组成交账本审计、generation 迁移 row-version/MDL/长事务/空间及真实执行窗口检查。


## 5CN. 阶段六F signed DECIMAL 兼容性验收完成与 generation 引擎负向测试（2026-12-08）

### signed DECIMAL 兼容性验收结果

- CI Run #47926550521 SUCCESS，SHA：`ab3b84995c45f33b3f239ab9a8b8089c7bbd7fe1`。
- MySQL 8.4 验证了 `VARCHAR(40)`、整数位不足的 `DECIMAL(20,16)`、以及 `DECIMAL(30,10) UNSIGNED` 三种不兼容情形；结果均为 `BLOCK_TYPE_MISMATCH`。
- signed DECIMAL 的超集判断现在必须同时满足：非 UNSIGNED、整数位至少 10 位、小数位至少 10 位。
- 626/626 Maven 定向测试通过，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47926550521

### 本轮新增 generation 引擎负向夹具

- 为 `quant_trade_cycle_generation_migration_preflight.sql` 增加 MySQL 8.4 非 InnoDB 负向测试。
- CI 夹具先确认三个目标投影表均为 InnoDB 且预检返回三项 OK；再将 `quant_trade_cycle_fill` 临时改为 MyISAM，要求预检对该表返回 `CHECK_TABLE_ENGINE_OR_PRIVILEGE)；随后恢复 InnoDB，并再次要求三项 OK。
- 该测试覆盖 migration 的存储引擎硬门禁，并确保恢复后正向预检仍然可以通过。
- 新 CI Run #47927275258，SHA：`5fce3911f82aa153ad34d69634dade101aec559b`；目前正在执行，尚未取得最终结论。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47927275258

### 当前阶段六和全部阶段进度

本轮 signed DECIMAL 类型、整数位和 signedness 检查均已通过；新的非 InnoDB 负向测试仍在验证。阶段百分比保持不变，因为目标生产数据库仍未执行真实 schema、账本和迁移门禁检查。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复、批量投影及高基数查询 CI 通过；生产迁移和真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | signed DECIMAL 类型/范围/精度门禁通过；generation 非 InnoDB 负向夹具运行中；生产 schema 兼容验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：完成 Run #47927275258 的非 InnoDB 负向验收；通过后继续补齐 generation 迁移预检的其它可验证阻断条件。生产环境必须额外核对三张表的真实引擎、INSTANT row-version、metadata lock、长事务、表规模、磁盘余量和真实维护窗口，不能用 MySQL CI 夹具代替生产检查。


## 5CO. 阶段六F generation 存储引擎与 INSTANT row-version 门禁测试（2026-12-08）

### 非 InnoDB 负向夹具

- CI workflow 新增独立的 MySQL 8.4 负向夹具：先执行三张投影表均为 InnoDB 的正向预检，断言三项 `OK`；随后将 `quant_trade_cycle_fill` 临时切换为 MyISAM，要求 migration preflight 返回 `CHECK_TABLE_ENGINE_OR_PRIVILEGE`；最后恢复 InnoDB 并再次断言三项 `OK`。
- Run #47927275258 的 `Prepare MySQL 8.4 recovery-source schema` 步骤已 SUCCESS，意味着该正向/负向/恢复夹具已完整执行；Maven 626 项定向回归尚在运行，整轮结果暂未最终确认。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47927275258

### InnoDB INSTANT row-version 上限负向夹具

- 另新增独立 MySQL 8.4 数据库，创建三张 InnoDB 投影表，并通过 64 次 `ALGORITHM=INSTANT ADD COLUMN` 将 scope 表的 `TOTAL_ROW_VERSIONS` 推至 64。
- 对照迁移计划需要再添加 6 个 scope 字段，预检的预期结果为 `64 + 6 = 70`，状态必须为 `BLOCK`。该夹具验证超过 MySQL 8.4 的 64 个 INSTANT row-version 上限时，migration preflight 会拒绝迁移。
- CI Run #47927510735，SHA：`2f5ff869782cb2ac7daa24b6ffd99597be0f98ee`；目前正在执行环境初始化，尚未运行 MySQL 夹具。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47927510735

### 当前阶段六和全部阶段进度

两项新夹具尚未取得完整 workflow 结果，因此不计入最终验收完成；百分比继续维持。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复、批量投影及高基数查询 CI 通过；生产迁移和真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | signed DECIMAL 类型/范围/精度和非 InnoDB 夹具已执行；row-version 上限夹具运行中；生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：取得 #47927275258 和 #47927510735 的最终结果；row-version 夹具通过后，继续检查 generation preflight 对 INSTANT/INPLACE、索引现状及 DDL 执行前提的自动化覆盖。目标生产库仍须单独核对真实表引擎、row-version、MDL、长事务、表规模、磁盘余量和维护窗口。


## 5CP. 阶段六F generation 非 InnoDB 迁移门禁 MySQL 8.4 验收通过（2026-12-08）

### CI 验收

- Run #47927275258 SUCCESS，SHA：`5fce3911f82aa153ad34d69634dade101aec559b`。
- MySQL 8.4 初始正向预检：三张投影表均为 InnoDB，三项 `OK`。
- 负向预检：将 `quant_trade_cycle_fill` 临时切换为 MyISAM，预检识别并返回 `CHECK_TABLE_ENGINE_OR_PRIVILEGE`。
- 恢复测试：将该表切回 InnoDB，预检重新返回三项 `OK)。
- Java 25 / Maven 定向回归：626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47927275258

### INSTANT row-version 上限负向测试

- 新增独立 MySQL 8.4 夹具，执行 64 次 `ALGORITHM=INSTANT ADD COLUMN`，将 `quant_trade_cycle_scope` 的 row versions 推至上限。
- 计划需要为该 scope 增加 6 列，预检应计算 projected row versions = 70 并返回 `BLOCK`。
- Run #47927510735，SHA：`2f5ff869782cb2ac7daa24b6ffd99597be0f98ee`，MySQL 8.4 准备和预检步骤已通过，完整 Maven 回归正在执行，尚未取得最终结论。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47927510735

### 当前阶段六和全部阶段进度

本轮非 InnoDB 正/负向和恢复后正向预检均通过；row-version 上限用例已进入 MySQL 8.4 阶段并通过，完整 Maven 回归仍待完成。阶段百分比不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复、批量投影及高基数查询 CI 通过；生产迁移和真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | signed DECIMAL 和存储引擎门禁通过 CI；row-version 上限夹具已通过 MySQL 步骤，整体回归待完成；生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：取得 Run #47927510735 的完整回归结果；随后继续审查 generation migration 的 DDL 算法、索引变化、现有唯一键和部署窗口门禁。生产库仍需独立执行只读预检及历史账本审计。


## 5CQ. 阶段六F InnoDB row-version 上限 MySQL 8.4 验收通过（2026-12-08）

### CI 验收

- Run #47927510735 SUCCESS，SHA：`2f5ff869782cb2ac7daa24b6ffd99597be0f98ee`。
- 独立 MySQL 8.4 夹具通过 64 次 `ALGORITHM=INSTANT ADD COLUMN` 将 scope 的 `TOTAL_ROW_VERSIONS` 推至 64。
- generation migration 计划还需要为 scope 增加 6 列，预检精确断言 projected row versions 为 70 且状态为 `BLOCK`，负向门禁通过。
- Java 25 / Maven 定向回归：626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47927510735

### 部分迁移中断恢复测试

- 新增部分 schema 夹具，模拟进程在迁移过程中退出：scope 的 active generation、cycle/fill 的 projection generation 三个字段已存在，cycle 的 generation unique index 也已存在，其余列和索引尚未创建。
- 随后执行完整 migration，再立即重复执行一次，验证迁移能跳过已存在对象、补齐其余对象，并保持可重复执行。
- CI Run #47927898871，SHA：`52bfe033cb2d839e1cae289f58e2d506826952bd`，已启动，尚未取得最终结论。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47927898871

### 当前阶段六和全部阶段进度

row-version 上限负向用例已通过完整 CI；部分迁移恢复用例尚在验证，因此阶段六进度百分比不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复、批量投影及高基数查询 CI 通过；生产迁移和真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | DECIMAL、存储引擎、row-version 上限门禁已通过 CI；部分迁移恢复正在验证；生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：取得 Run #47927898871 的完整迁移恢复回归结果；通过后，检查 generation migration 在部分旧索引已删除、部分新索引已建立时的恢复状态，以及迁移完成后投影读写切换的部署顺序。生产数据库的真实锁、空间、历史数据和停机窗口仍需单独验收。


## 5CR. 阶段六D/六F 部分迁移续跑夹具修正（2026-12-08）

### 已完成的上限/引擎门禁

- Run #47927275258 SUCCESS：MySQL 8.4 在 MyISAM 引擎下正确阻断 generation migration；恢复 InnoDB 后预检回到三项 OK；Maven 626/626 通过。
- Run #47927510735 SUCCESS：MySQL 8.4 对 scope 执行 64 次 INSTANT ADD COLUMN，迁移还需增加 6 列时精确阻断 `64 + 6 = 70`；Maven 626/626 通过。

### 部分迁移恢复夹具首轮失败与修复

- Run #47927898871 FAILURE，失败在 CI MySQL 准备步骤的夹具检查，发生在调用 generation migration 之前，Maven 未启动。
- 根因是用 `COUNT(*)` 检查 `information_schema.statistics` 中的复合索引；该视图一列对应一行，四列索引返回四行，因此测试将真实存在的索引误判为不存在。
- 已将索引对象计数改为 `COUNT(DISTINCT index_name)`；该修复只改变测试夹具的断言，不修改 migration SQL 或业务逻辑。
- 修复提交 SHA：`89b869d709c60c8421870f03cd7a1d586e17b75e`；新 CI Run #47928180459 正在执行。
- CI 失败记录：https://github.com/dongsilong/AiQuant/actions/runs/47927898871
- 修复验证：https://github.com/dongsilong/AiQuant/actions/runs/47928180459

### 当前阶段六和全部阶段进度

row-version 上限、非 InnoDB 引擎负向门禁已通过完整 CI；部分迁移续跑夹具等待修复后验收。阶段百分比不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复、批量投影及高基数查询 CI 通过；生产迁移、真实大账户压力和部分迁移续跑验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | DECIMAL、存储引擎和 row-version 门禁已通过 CI；部分迁移续跑夹具修正后重新验证中；生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：完成 Run #47928180459；确认部分 generation 列与一个复合唯一索引已提前存在时，migration 能够补齐其它列/索引并重复执行。目标生产库仍需验证真实 schema、历史数据、DDL 锁和维护窗口。


## 5CS. 阶段六D/6F 部分迁移索引切换中断恢复覆盖（2026-12-08）

### 上一轮部分迁移恢复验收完成

- Run #47928180459 SUCCESS，SHA：`89b869d709c60c8421870f03cd7a1d586e17b75e`。
- MySQL 8.4 夹具证明部分 generation 字段和 cycle generation 复合唯一索引已存在时，migration 能补齐剩余字段与索引，并连续重复执行。
- Java 25 / Maven 定向回归：626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47928180459

### 新增更靠后的中断位置

- 将部分迁移夹具推进到更靠后的 schema 状态：generation 字段、cycle generation 唯一索引及 cycle 两个 active 查询索引已创建，旧 cycle 全局唯一索引已删除，但 fill generation 索引尚未创建；随后重新运行 migration，验证能继续补齐 fill 新索引并删除旧 fill 唯一索引。
- 完整迁移完成后，再模拟最后一段中断：旧 fill 唯一索引已删除，但 `idx_quant_trade_cycle_fill_generation_cycle` 尚缺失；重新运行 migration 后要求该索引恢复，并保持新唯一索引与旧索引状态正确。
- 此测试不改变 migration 生产脚本，只扩充 MySQL 8.4 CI 夹具。
- CI Run #47928854234，SHA：`938d8cd545fa7f4e69d3dc07a47e479cf2e50898`。MySQL 8.4 准备和 migration fixture 步骤已通过，Maven 626 项定向回归正在执行，完整 workflow 尚未最终结束。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47928854234

### 当前阶段六和全部阶段进度

本轮只扩展迁移中断恢复的自动化覆盖，未触及生产数据库；阶段六和总体百分比保持不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页和现有 CI 恢复验证通过；新的旧索引已删除后续跑场景待完整 workflow 验收；生产迁移和压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | DECIMAL、非 InnoDB、row-version 与部分迁移字段/索引续跑夹具已通过 MySQL 步骤；本轮 Maven 回归待结束，生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：完成 Run #47928854234；通过后检查 generation migration 的预检输出能否明确区分完整旧 schema、合法部分迁移状态和不合法的列定义/索引状态。目标生产库仍需独立确认真实 schema、历史账本、MDL、长事务、磁盘和维护窗口。


## 5CT. 阶段六F generation 列定义兼容性只读预检（2026-12-08）

### 上轮部分索引中断恢复验收完成

- Run #47928854234 SUCCESS，SHA：`938d8cd545fa7f4e69d3dc07a47e479cf2e50898`。
- MySQL 8.4 验证 cycle 旧唯一索引已删除、fill 新索引未建立时可续跑；并验证 fill 旧唯一索引已删除、generation 查询索引缺失时可补齐。
- migration 连续重复执行通过；Java 25 / Maven 定向回归 626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47928854234

### 新增 generation 列契约检查

- 发现 migration 对 generation 字段只按列名判断是否存在；若一个同名列已存在但类型、NULL 属性或默认值错误，migration 会跳过该列，可能留下不符合运行时契约的 schema。
- 已扩展 `quant_trade_cycle_generation_migration_preflight.sql` 的第六组只读 SELECT，对 8 个 generation 字段核对 `COLUMN_TYPE`、`IS_NULLABLE` 和 `COLUMN_DEFAULT`。
- 字段缺失时输出 `MISSING_WILL_BE_ADDED`，允许 migration 新增；字段已存在但定义不符时输出 `BLOCK_SCHEMA_MISMATCH`，必须阻断迁移。
- MySQL 8.4 新负向夹具分别验证 `active_projection_generation VARCHAR(64)` 类型错误，以及 `next_projection_generation BIGINT DEFAULT 0` 默认值错误；同时确认旧 schema 中全部 8 个字段缺失属于可新增状态。
- CI Run #47929356528（SQL 预检修正提交）和 #47929365907（随后文档整理提交）正在执行；MySQL / Maven 最终结论尚未取得。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47929356528

### 当前阶段六和全部阶段进度

本轮增加 generation 列定义的只读门禁，生产 schema 尚未实测，阶段百分比不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复及部分迁移/索引切换续跑 CI 通过；生产迁移、真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | DECIMAL、存储引擎、row-version、迁移恢复及 generation 列定义门禁已加入；本轮 schema 负向用例和完整回归待结束；生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：完成 #47929356528/#47929365907 的 MySQL 8.4 和 Maven 验收；随后继续检查 generation 新索引同名但列序/唯一性错误时的预检阻断能力。目标生产 schema、账本审计、MDL/长事务/磁盘和真实迁移窗口仍须独立验收。


## 5CU. 阶段六F generation 同名索引定义兼容性预检（2026-12-08）

### 本轮新增索引契约

- generation migration 对新索引同样按名称判断是否存在；如果同名索引的唯一性或列组成/顺序错误，migration 会跳过它。只读预检现增加 5 个 generation 索引的契约核对：`NON_UNIQUE`、有序列名、`INDEX_TYPE` 和 `IS_VISIBLE`。
- 缺失索引返回 `MISSING_WILL_BE_ADDED`；同名但定义不符返回 `BLOCK_INDEX_MISMATCH`；定义正确返回 `OK`。
- MySQL 8.4 负向 fixture 制造 4 个同名错误索引，覆盖 unique index 被建成 non-unique、non-unique index 被建成 unique、以及两个 fill/cycle 索引列组成/顺序不符。另一个 generation 查询索引刻意缺失，必须允许迁移补齐。
- 预检仍只执行 SELECT；无 DDL/DML，不修改目标表。

### CI 状态与首轮断言修正

- Run #47930013246 FAILURE，SHA：`1edd76bf6978f74cca018303602f1ce21aa65913`。失败是新索引契约上线后，旧 workflow 仍按“8 个缺失列”计数；正确结果已变为“8 个缺失列 + 5 个缺失索引 = 13 项”。该失败是跨提交验证顺序导致的旧测试断言，不是 SQL 结果错误。
- workflow 随后已更新正向断言为 13 项，并增加 4 个同名错误索引负向断言。
- Run #47930021873，SHA：`95a8842b205796701ad5d25442f336507a48e4ae`；MySQL 8.4 准备步骤及全部预检夹具已 SUCCESS，Maven 626 项定向回归仍在运行，尚未取得完整 workflow 最终结论。
- 失败运行：https://github.com/dongsilong/AiQuant/actions/runs/47930013246
- 最新验证：https://github.com/dongsilong/AiQuant/actions/runs/47930021873

### 当前阶段六和全部阶段进度

索引定义预检已加入，MySQL 负向夹具已通过；最新 Maven 回归仍待最终结束，生产 schema 尚未实测，阶段百分比保持不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复及部分迁移/索引切换续跑 CI 通过；生产迁移、真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | DECIMAL、字段和索引契约、存储引擎、row-version 与部分迁移恢复负向门禁已加入；完整 workflow 待结束；生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：完成 Run #47930021873；通过后核验完整正确索引结构在迁移前状态与迁移后状态均能正确分类，随后把目标生产预检结果纳入阶段六验收。生产数据库仍需独立确认真实表/列/索引定义、历史账本、MDL、长事务、磁盘和维护窗口。


## 5CV. 阶段六F generation 索引兼容性负向与完整 schema 正向闭环（2026-12-08）

### 同名错误索引门禁完成

- Run #47930021873 SUCCESS，SHA：`95a8842b205796701ad5d25442f336507a48e4ae`。
- MySQL 8.4 夹具对 4 个同名错误索引进行检查：cycle generation unique 索引被建成 non-unique、cycle active-opened 查询索引被错误建成 unique、fill generation unique 索引被建成 non-unique、fill-generation-cycle 查询索引列组成/顺序不正确；四项均被预检标记 `BLOCK_INDEX_MISMATCH`。
- 旧 schema 中缺失的 8 个 generation 列和 5 个 generation 索引均被标记为 `MISSING_WILL_BE_ADDED`，允许后续迁移补齐。
- Java 25 / Maven 定向回归：626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47930021873

### 迁移后完整 schema 正向闭环

- 新增 migration 完成后的只读预检：要求 3 项 row-version 状态、8 项 generation 列定义、5 项 generation 索引定义全部返回 `OK`，并且不得出现 BLOCK、CHECK 或 MISSING 状态。
- CI Run #47930452725，SHA：`7dce3f1185ed4a18c3d7cbe64e04b3201bdf906a`。MySQL 8.4 准备及 post-migration 预检夹具已通过，Maven 定向回归正在运行，尚未取得完整 workflow 结论。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47930452725

### 当前阶段六和全部阶段进度

本轮补齐同名索引的定义检查，并增加 migration 后 schema 正向校验。当前 MySQL 夹具已通过，Maven 尚在执行；目标生产库仍未连接，阶段百分比不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复及部分迁移/索引切换续跑 CI 通过；生产迁移、真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | DECIMAL、字段/索引契约、存储引擎、row-version、迁移恢复门禁已通过 MySQL 夹具；post-migration 16 项 OK 的 Maven 回归待结束；生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：完成 Run #47930452725 的 Maven 回归；通过后继续完成 generation migration 的目标生产 preflight 核对和阶段六余项。生产九组账本审计、row-version、MDL、长事务、磁盘与真实维护窗口必须在目标库执行，不能由 CI fixture 代替。


## 5CW. 阶段六F generation 迁移后完整 schema 预检闭环通过（2026-12-08）

### 本轮完整验收

- Run #47930021873 SUCCESS，SHA：`95a8842b205796701ad5d25442f336507a48e4ae`。
  - MySQL 8.4 同名错误索引负向测试：4 个 unique/非 unique 或列组成/顺序不匹配的索引均被 `BLOCK_INDEX_MISMATCH` 阻断。
  - 旧 schema 缺失的 8 个 generation 列及 5 个 generation 索引均被标记 `MISSING_WILL_BE_ADDED`。
  - Java 25 / Maven 定向回归：626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
  - CI：https://github.com/dongsilong/AiQuant/actions/runs/47930021873
- Run #47930452725 SUCCESS，SHA：`7dce3f1185ed4a18c3d7cbe64e04b3201bdf906a`。
  - 完成 generation migration 后重新运行只读 preflight。
  - 精确断言 16 项状态全部为 `OK`：3 项 row-version、8 项字段定义、5 项索引定义；无 BLOCK、CHECK 或 MISSING 状态。
  - Java 25 / Maven 定向回归：626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
  - CI：https://github.com/dongsilong/AiQuant/actions/runs/47930452725

### 阶段六F 当前代码覆盖

migration preflight 现可区分：
- 旧 schema：缺失字段/索引为 `MISSING_WILL_BE_ADDED`，允许新增。
- 错误 schema：同名字段定义不匹配返回 `BLOCK_SCHEMA_MISMATCH)；同名索引唯一性、列顺序/组成、类型或可见性不匹配返回 `BLOCK_INDEX_MISMATCH)。
- 合法部分迁移：已存在的正确字段/索引返回 OK，剩余对象允许续跑。
- 完整迁移后：row-version、8 个字段契约、5 个索引契约共 16 项均返回 OK。

所有 migration preflight 查询均保持 SELECT-only。CI fixture 不执行目标生产库 DDL，不改变历史交易数据。

### 当前阶段六和全部阶段进度

本轮自动化 schema 契约覆盖进一步完善，但目标生产 schema、历史账本、锁状态、空间和维护窗口仍未实测，因此阶段百分比不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复及部分迁移/索引切换续跑 CI 通过；生产迁移和真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | DECIMAL、字段/索引契约、引擎、row-version、部分迁移恢复及迁移后 16 项 OK 闭环通过 CI；目标生产 schema 验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：阶段六自动化迁移/schema 契约门禁已较完整，转向剩余 6C/6D/6E 目标生产只读验收准备：整理实际执行顺序、结果判读和部署阻断项；目标生产库一旦可访问，执行九组成交审计、row-version/MDL/长事务/空间/索引核查及实际迁移窗口验证。生产验收前不启动阶段七至十一。


## 5CX. 阶段六F 成交事实 DECIMAL 迁移预检与生产验收顺序（2026-12-08）

### 本轮实施与 CI 验收

- 新增 `script/sql/quant/quant_strategy_fill_financial_precision_preflight.sql`，专门覆盖 `V20261207_01__strategy_fill_financial_precision.sql` 实际修改的 8 个字段：
  - `quant_strategy_fill_journal`: quantity、price、commission、realized_pnl；
  - `quant_strategy_fill_allocation`: allocated_qty、allocated_price、allocated_fee、realized_pnl。
- 对照权威 `script/sql/quant/quant_db_表结构.sql`：journal 四列目标为 `DECIMAL(20,10) NULL`，allocation 四列目标为 `DECIMAL(20,10) NOT NULL`。迁移源 schema 为 `DECIMAL(20,8)` 时，目标小数位增加，但整数位容量从 12 位降到 10 位，不能仅凭“精度增加”判断无损。
- 新预检只读核对字段存在性、数据类型、可空性；对 8 列逐列统计不能无损映射到目标 `DECIMAL(20,10)` 的行数。journal 的 NULL 继续作为未知值保留，allocation 的 NULL 因目标约束为 NOT NULL 计入阻断行。
- 新增 table size、两张实际改表的 metadata locks、超过 30 秒的 InnoDB transactions 查询。预检脚本全程 SELECT-only，不写数据、不修改 schema。
- MySQL 8.4 CI 覆盖安全转换、`10^10` 整数范围溢出、错误的 VARCHAR 字段类型、allocation NOT NULL 字段被改成 NULL，以及恢复安全 schema 后执行真实 migration。
- Run #47932180656 SUCCESS，SHA：`9c5c11cc4ca6e09ffffd5cf0dcb6214b1e863fce`。
  - MySQL 8.4 migration/preflight 夹具通过；
  - Java 25 / Maven 定向回归：626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
  - CI：https://github.com/dongsilong/AiQuant/actions/runs/47932180656
- 成交表 MDL/长事务查询加入后，Run #47932964492 SUCCESS，SHA：`bee95e89b716db7a6aa107d750ea12649f453d21`。
  - MySQL 8.4 migration/preflight 夹具通过；
  - Java 25 / Maven 定向回归：626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
  - CI：https://github.com/dongsilong/AiQuant/actions/runs/47932964492

### 生产只读验收执行顺序与阻断规则

以下为目标生产库的人工执行顺序，当前尚未连接目标生产库，不能将 CI fixture 结果当成生产数据验收。

1. **确认数据库和备份/维护窗口。** 确认连接的 schema、MySQL 版本、备份可恢复性、可用磁盘、复制延迟和维护窗口。不得对错库执行任何迁移。
2. **先运行成交精度预检。** 执行 `quant_strategy_fill_financial_precision_preflight.sql`。第一组 8 个字段必须为目标类型 MATCH 或明确的 DECIMAL 转换待数据检查状态；任何 `BLOCK_MISSING_COLUMN`、`BLOCK_TYPE_MISMATCH`、`BLOCK_NULLABILITY_MISMATCH` 都必须停止。第二组 8 个 loss count 必须全部为 0；任何非零都禁止执行 `V20261207_01`，不能通过强制转换、舍入、填 0 或删除历史记录绕过。第三组记录两张表的估算行数、数据/索引尺寸；第四组检查两张表的 MDL；第五组排查长事务及其连接。
3. **单独评估 DDL 影响。** `V20261207_01` 含 MODIFY COLUMN，必须按目标 MySQL 实际版本、表尺寸和执行计划评估 DDL 算法、锁、磁盘临时空间和复制影响。预检通过不等于 DDL 可在线执行，也不等于已经批准维护窗口。
4. **满足前置条件后执行成交精度迁移。** 仅在备份、零损失行数、锁/长事务清理、磁盘和维护窗口全部确认后执行 `V20261207_01__strategy_fill_financial_precision.sql`。执行后重新核对 8 列类型、NULL 属性及原始值/记录数量。
5. **运行成交跨账本只读审计。** 执行 `quant_fill_ledger_read_only_audit.sql` 的 A-I 九组 SELECT。逐组归类并解决不一致；特别是 raw journal ATTRIBUTED 无 allocation、allocation 与 immutable order intent 不一致、main ledger ownership 部分缺失。I 组 legacy allocation without intent 是 review-only，不可仅凭缺少历史 intent 自动判错。手续费金额始终按 asset 分组，NULL 不代表 0。
6. **评估 generation migration。** 在停掉旧版 projection workers 后运行 `quant_trade_cycle_generation_migration_preflight.sql`，核对 row-version、表引擎/大小、MDL/长事务、8 个 generation 列定义和 5 个 generation 索引定义。只允许合法缺失对象和已匹配对象；`BLOCK_SCHEMA_MISMATCH`、`BLOCK_INDEX_MISMATCH`、`CHECK_TABLE_ENGINE_OR_PRIVILEGE`、row-version 超限、未处理的 MDL/长事务均阻断迁移。
7. **维护窗口内执行 generation migration。** 旧 writer/reader 与新 generation writer/reader 不得混跑。运行 `V20261207_02__trade_cycle_projection_generation.sql` 后再次执行 generation preflight，要求 3 项 row-version、8 项列、5 项索引合计 16 项全部 OK；随后按部署步骤启用新 writer/reader，验证 active generation 与投影重建结果。
8. **完成阶段六的真实规模验收。** 在生产只读/受控窗口收集成交账本审计结果、长事务和锁影响、表大小/磁盘、migration 耗时、projection 重建耗时与实际行数；以大账户/高成交基数验证分页、恢复和查询成本。全部结果归档后，阶段六方可进入完成评审。

### 明确的部署阻断条件

- 8 个金融字段存在类型/NULL 约束不兼容；或任一目标精度 loss count 非零。
- 生产备份不可恢复、可用磁盘不足、无维护窗口、DDL 锁影响不明确。
- 账本 A-I 出现未解决的事实冲突或策略归属错误；unknown attribution 不得猜测补齐。
- generation 表不是 InnoDB、row-version 余量不足、同名列/索引定义错误，或存在未处理 MDL/长事务。
- 不能保证旧 projection workers 全部停止，或迁移后 16 项 schema contract 未全部 OK。
- 实际 projection generation 构建/切换结果无法验证，或大账户运行成本/耗时未达到预先确认的上线标准。

### 当前阶段六与全部阶段进度

本轮完成成交精度迁移的自动化预检、负向夹具和生产执行门槛整理；CI 通过，但目标生产 SQL 尚未执行，故阶段百分比不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | 九组只读审计及 MySQL 8.4 正常/负向夹具通过；目标生产历史数据审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复和部分迁移续跑 CI 通过；生产迁移、真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | DECIMAL、字段/索引契约、迁移恢复、真实迁移前只读门禁与负向样例已覆盖 CI；生产 schema/账本/锁/磁盘/耗时验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：优先完成目标生产 MySQL 的只读预检和 A-I 账本审计，按本节顺序归档真实结果；随后评估并执行 generation migration 维护窗口与大账户压力验收。生产门槛完成前不启动阶段七至十一。


## 5CY. 阶段六C 成交账本 A-I 审计覆盖补强（2026-12-08）

### 本轮发现并修正

- F 组原先统计 raw journal 的 commission、commission_asset、realized_pnl 缺失量，但漏掉成交核心事实 quantity 和 price。现已增加 `missing_quantity`、`missing_price` 两列，仍然按 `attribution_status` 统计缺失数量，不做财务金额求和。
- 手续费比较继续按单笔成交进行，比较 commission 数值时同时比较 commission_asset；不把不同资产手续费相加或互相抵销。
- NULL 仍按未知值处理；journal 的 PENDING_FACTS 缺失字段不会被默认补 0。

### 新增 MySQL 8.4 负向夹具

- A：同一笔成交 commission 数值相同但 asset 从 USDT 改成 BNB，必须识别资产不一致。
- B：ATTRIBUTED raw journal 的成交价格与 quant_trade 不一致，必须输出 immutable fact mismatch。
- C：分别验证 partial strategy ownership（strategy_id 有值、strategy_instance_id 为 NULL）和完整策略归属但缺少 allocation 的成交。
- D：strategy allocation 找不到精确 quant_trade 主成交时必须输出 orphan allocation。
- E：同一 credential 的同一 TradeId 出现在两个 symbol 时必须报告跨 symbol collision。
- F：PENDING_FACTS 夹具同时缺失 quantity、price、commission、commission_asset、realized_pnl，必须逐项计数。
- G：已有 allocation 与 immutable order intent 的周期归属冲突，原测试继续覆盖。
- H：ATTRIBUTED journal 缺少 allocation，原测试继续覆盖。
- I：legacy allocation 缺少 order intent 只进入 review 输出，不能自动判错，原测试继续覆盖。
- 先前 #47935577488 的失败是 MySQL CLI 将 NULL 输出为字面量 `NULL)，测试错误期待空字符串；实际 C 组 SQL 输出的两类 ownership 分类均正确。已修正测试断言，未改变审计 SQL 归属逻辑。

### CI 验收

- Run #47935154512 SUCCESS，SHA：`dabaf36bc40d337cdf66771fafed8dd928aed14e`，审计 SQL 增加 quantity/price 缺失计数后 MySQL 8.4 与 Maven 626/626 通过。
- Run #47935203267 SUCCESS，SHA：`b746245e845ba7046d3608cc79e54b092a0d2d45`，手续费资产 mismatch 和 PENDING_FACTS 五类缺失事实夹具通过，Maven 626/626。
- Run #47935819936 SUCCESS，SHA：`096804dd3904bd3d419c546c8c9d25a058c48214`，B-E 新增负向夹具全部通过，Maven 626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS)。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47935819936

### 当前阶段六和全部阶段进度

本轮补强的是审计 SQL 的字段覆盖和 MySQL 自动化负向验证。生产 A-I 九组实际结果尚未采集，策略归属和财务账本真实数据仍未验收，因此 6C/6F 百分比及总体百分比均不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | A-I 审计 SQL 的 CI 负向覆盖已补齐；目标生产跨账本结果、归属冲突处置待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复和部分迁移续跑 CI 通过；生产迁移、真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | DECIMAL、字段/索引契约、迁移恢复、迁移前只读门禁与负向样例已覆盖 CI；生产 schema/账本/锁/磁盘/耗时验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：以目标生产只读执行结果为准，完成 A-I 九组真实数据审计和分类处置；CI 的 A-I 负向夹具通过不代表生产账本已一致。随后继续 generation migration 的生产锁/规模评估和大账户压力验收。


## 5CZ. 阶段六C 跨账本审计一致性快照与 A-I 结果集标记（2026-12-08）

### 审计执行一致性修正

- `quant_fill_ledger_read_only_audit.sql` 现在在同一 MySQL 连接内设置 `REPEATABLE READ)，并通过 `START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY` 启动一致性只读事务；九组查询共享同一个 InnoDB 快照，避免活跃成交期间每个 SELECT 自动提交、看到不同数据时间点而产生跨账本假冲突。
- 脚本结尾执行 COMMIT 结束只读事务。审计期间不得并行执行 DDL；生产执行前应先完成相关迁移。
- A-I 每个结果集前增加明确的 `audit_section` 标记，方便 DBA 直接从 CLI / SQL 客户端输出中识别 A-I；分组标记本身仍是 SELECT，不修改数据。
- CI 静态门禁检查脚本无 INSERT/UPDATE/DELETE/ALTER/CREATE/DROP/REPLACE/TRUNCATE/CALL，恰好包含 9 个 A-I 标签，且包含只读快照事务和 COMMIT。

### 契约测试调整

- 原 `StrategyFillLedgerReadOnlyAuditSqlContractTest` 将所有 SELECT 数量直接断言为 9。新增 9 条展示性标签 SELECT 后，Maven 在 #1127 报告实际总 SELECT 为 18（脚本中还有其它事务控制语句），该断言口径不再正确。
- 已改为只统计非 A-I 标签的主 SELECT，仍严格要求九组审计查询；同时明确允许的事务控制语句仅为 REPEATABLE READ、READ ONLY 一致性快照和 COMMIT，继续拒绝 DDL/DML。
- F 组契约测试同时覆盖 missing_quantity 和 missing_price，及已有手续费/盈亏 NULL 检查。

### 完整 CI 验收

- Run #47937003607 SUCCESS，SHA：`93a3caf4fe67b119e2c4def5cebd2186e1edd478)。
- MySQL 8.4 审计 SQL 执行、A-I 标签/只读事务静态门禁和所有 A-I 负向夹具通过。
- `StrategyFillLedgerReadOnlyAuditSqlContractTest`：4/4 通过。
- Java 25 / Maven 定向回归：626/626，0 failures、0 errors、0 skipped，`BUILD SUCCESS)。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47937003607

### 当前阶段六和全部阶段进度

本轮提升的是生产审计时的一致性和输出可判读性，并加强契约测试；并未执行目标生产库 SQL，故阶段六和整体百分比不变。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | A-I 审计负向覆盖、字段缺失计数、只读一致性快照和结果集标记的 CI 已通过；目标生产真实账本审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页、恢复和部分迁移续跑 CI 通过；生产迁移、真实大账户压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 45% | 40% | income identity/cursor 与日志故障隔离代码级回归已通过；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 18% | 13% | DECIMAL、字段/索引契约、迁移恢复及迁移前只读门禁 CI 已通过；生产 schema/账本/锁/磁盘/耗时验收待执行 |

阶段 6 实施进度：71.5%；验收进度：67.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 71.5% | 67.3% | 进行中；生产账本审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.6%（按 12 阶段等权）。
- 下一步：在目标生产 MySQL 维护窗口之外，先以单一连接执行成交精度 preflight 和 A-I 一致性快照审计，归档真实输出并逐项处置异常；之后再评估 generation migration 的实际维护窗口和大账户压力验收。CI 结果不能代替生产数据审计。


## 5DA. 阶段六E 财务事件 tradeId 精确归属与三个月回补窗口修正（2026-12-08）

### 发现与决策

- Binance USDⓈ-M Futures 的 Income History 响应提供可选 tradeId（字符串）；该接口仅保留最近三个月的收入历史。官方文档：[Get Income History](https://developers.binance.com/docs/derivatives/usds-margined-futures/account/rest-api/Get-Income-History)。
- 原适配层丢弃 tradeId，导致交易所给出精确成交关联时，财务事件仍无法关联到 quant_trade 的策略归属。
- 原始无 cursor 回补起点使用 180 天，与接口三个月可用窗口不一致；现改为 UTC 当前时间向前 3 个日历月。已有 cursor 不被回退或强行重置，仍按既有窗口顺序推进。

### 已实施修改

- ExchangeGateway.IncomeSnapshot 新增可选 tradeId，保留旧构造器兼容；Binance adapter 从 SDK 的 getTradeId() 读取。
- tradeId 空字符串仍表示无直接关联；非空值必须能解析为正 Long，否则本轮同步失败，不静默丢弃关联键。
- StrictBinanceIncomeCollector 将直接 trade ID 作为重复事实核验字段；相同 income identity 的重复项优先保留带 trade ID 的记录，两个非空 trade ID 不一致则 fail closed。
- quant_financial_event 增加 exchange_trade_id BIGINT NULL，并增加非唯一索引 idx_quant_financial_event_trade(credential_id, exchange_trade_id, symbol)。没有新增数据表。
- TradingReconciliationService 只通过 (credential_id, symbol, exchange_trade_id) 精确查找 quant_trade，复制其 strategy_id / strategy_instance_id；没有 trade ID、没有精确主成交或源成交没有策略归属时，仍保留 NULL，不按 symbol、时间、金额近似推断。
- 增加 backfillStrategyAttributionFromExactTrades，每轮收入对账在游标推进之前执行。它只填补空策略字段，且要求现有非空字段与源成交一致；冲突归属不会被覆盖。
- 当前窗口内发现既有财务事实与精确成交归属冲突时，继续 fail closed，收入 cursor 不推进。
- LIVE schema guard 同时要求成交 ID 列为有符号 BIGINT NULL，且非唯一复合索引列顺序准确。

### 新增 SQL 和验收

- 迁移：script/sql/quant/V20261208_01__financial_event_exchange_trade_id.sql
- 迁移只读预检：script/sql/quant/quant_financial_event_trade_id_migration_preflight.sql
  - 核对 InnoDB、字段类型/可空性/符号、索引列与唯一性、表大小、pending MDL 和长事务。
  - 只允许两种可执行状态：READY_TO_MIGRATE 或 ALREADY_MIGRATED；部分状态、错误索引、unsigned 字段会阻断。
- 精确归属只读审计：script/sql/quant/quant_financial_event_trade_attribution_audit.sql
  - 在同一 REPEATABLE READ / READ ONLY 快照中检查精确主成交缺失和策略归属不一致，并统计无 trade ID 的事件。
- 权威表结构：script/sql/quant/quant_db_表结构.sql 已同步增加字段和索引。
- 回归覆盖 SDK tradeId getter、空值和非法值、重复事实去重、相同流水号的 tradeId 冲突、精确策略归属、冲突不覆盖、cursor 顺序、三个月回补起点和 mapper SQL 契约。
- MySQL 8.4 夹具覆盖迁移前/后、部分迁移、同名错误唯一索引、unsigned 字段、精确回补以及策略归属冲突审计。
- CI Run #47940776767 SUCCESS，SHA：9b842dbdff2a79fd61e7fef1286fd9dc6c1e7ae4；MySQL 8.4 迁移/负向夹具通过；Maven 632/632，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47940776767

### 生产边界和未完成项

- 当前没有目标生产 MySQL 连接，本轮没有在生产库执行预检、DDL 或审计；CI 夹具成功不等于生产数据已验收。
- 生产执行顺序：先运行 quant_financial_event_trade_id_migration_preflight.sql；只有结果为 READY_TO_MIGRATE 且表大小/锁/长事务评估通过，才在维护窗口执行迁移；随后必须复跑并确认 ALREADY_MIGRATED。
- 迁移后执行 quant_financial_event_trade_attribution_audit.sql，逐条处理精确成交缺失和归属不一致。
- 迁移前历史财务事件的 exchange_trade_id 默认保持 NULL；不能凭 symbol/time/amount 补历史策略归属。只有重新取得 Binance 直接 trade ID 后，现有精确回补才能安全补齐。
- 阶段六C 的 A-I 生产账本审计、阶段六D 的 generation 生产迁移及真实规模压力验收、阶段六E 的生产财务审计、阶段六F 的目标 schema/锁/磁盘/耗时验收仍未完成。

### 阶段六子任务及全部 12 阶段进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | A-I 审计及 CI 负向覆盖完成；生产真实账本审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页/续跑 CI 通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 60% | 55% | tradeId 精确归属、迟到成交回补、cursor 顺序和 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 25% | 20% | 财务事件字段/索引迁移预检和 MySQL 负向测试完成；生产 DDL 与真实 schema 验收待执行 |

阶段 6 实施进度：75.2%；验收进度：71.0%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 75.2% | 71.0% | 进行中；生产账本审计、generation 迁移/压力验收、财务审计和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.3%（按 12 阶段等权）。
- 12 阶段整体验收进度：55.9%（按 12 阶段等权）。
- 下一步：执行目标生产只读预检和账本审计，确认真实数据及迁移条件；生产审计通过后继续阶段六D/六F 维护窗口评估和压力验收。阶段六未完成前不启动阶段七至十一。


## 5DB. 阶段六E 收入历史游标超出 Binance 保留期时 fail closed（2026-12-08）

### 发现的问题

- 成交历史同步已经检查 cursor 是否早于 Binance 最近三个月的保留边界；过期时不查询、不推进，并将对账标记为 DEGRADED。
- 财务事件同步此前缺少相同检查。账号停机超过三个月后，旧收入 cursor 仍会被用于收入历史查询；由于 Binance 不再提供窗口之外的数据，无法证明该区间完整。
- Binance 官方文档明确说明：Income History 仅包含最近三个月数据，startTime 为 inclusive start。文档：https://developers.binance.com/docs/derivatives/usds-margined-futures/account/rest-api/Get-Income-History

### 修正方案与结果

- 增加 incomeHistoryCursorOutOfRetention，按本轮交易所时间 range.to 与 cursor 比较，使用相同 UTC 时间基准。
- cursor 恰好等于三个月保留边界时允许查询；早于边界即标记 incomeHistoryUnavailable。
- incomeHistoryUnavailable 为 true 时：
  - 不调用 Binance Income History API；
  - 不写入收入历史 cursor；
  - 原 cursor 保持不变，不自动重置、不跳过历史缺口；
  - 对账记录标记 DEGRADED，并在 detailJson 写入 incomeHistoryUnavailable=true；
  - 仍执行已有财务事件基于精确 tradeId 的策略归属回补，因为该回补只依赖本地已持久化的精确成交事实。
- 正常可查询窗口的事务顺序固定为：同步财务事件 → 精确策略归属回补 → 推进收入 cursor。三项工作处于同一事务，确保所有财务事件和归属补齐完成之后才推进水位。
- 最初一轮 CI 暴露原有顺序测试未同步新回补步骤；根据实际业务要求修正服务执行顺序，而非放宽断言。最终 CI 全部通过。

### 回归与验收

- 增加边界测试：无 cursor 不视为过期；恰好位于三个月边界允许；早于边界 1ms 即判定过期。
- 增加端到端测试：四个月前的收入 cursor 不触发收入 API 请求，不推进 cursor；本地精确归属回补仍执行；对账记录为 DEGRADED 且标记 incomeHistoryUnavailable=true。
- 原有财务事件写入/归属回补/cursor 顺序测试恢复通过。
- 最新 CI Run #47962159109 SUCCESS，SHA：383c89c9858fcce1578c851293562c89677e8890。
- MySQL 8.4 预备阶段通过；Java 25 / Maven 633/633，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47962159109

### 生产处理边界

- 不会自动重置过期收入 cursor，因为重置将掩盖三个月之外无法取得的财务历史缺口。
- 生产账号如果出现 incomeHistoryUnavailable=true，需要先检查停机区间、已有财务事件和其他可用历史来源；人工确认如何处置历史缺口之后，才能决定是否调整 cursor。
- 本轮仅更新后端代码与测试，没有连接目标生产数据库，没有执行生产 SQL 或修改生产数据。
- Binance 官方保留期可能随交易所政策调整；后续以当前官方文档为准，不应将三个月硬编码视为永久保证。

### 阶段六子任务及全部 12 阶段进度

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | A-I 审计及 CI 负向覆盖完成；生产真实账本审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页/续跑 CI 通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 65% | 60% | tradeId 精确归属、迟到成交补齐、cursor 顺序、三个月过期保护和 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 25% | 20% | 财务事件字段/索引迁移预检和 MySQL 负向测试完成；生产 DDL 与真实 schema 验收待执行 |

阶段 6 实施进度：76.0%；验收进度：71.8%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 76.0% | 71.8% | 进行中；生产账本审计、generation 迁移/压力验收、财务审计和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.3%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.0%（按 12 阶段等权）。
- 下一步：目标生产 MySQL 只读预检与成交 A-I 账本审计；生产财务事件迁移预检和精确归属审计；随后完成 generation migration 的生产维护窗口评估与真实规模压力验收。生产验收完成前不启动阶段七至十一。


## 5DC. 阶段六F 财务事件成交索引可见性契约补强（2026-12-08）

### 发现与修正

- 复核 `quant_financial_event_trade_id_migration_preflight.sql` 时发现：原检查只验证索引名、列顺序及 `NON_UNIQUE`，没有验证 `INDEX_TYPE` 和 `IS_VISIBLE`。
- MySQL 允许普通索引设置为 `INVISIBLE`。此时索引仍存在且继续维护，但优化器不会使用它；仅检查索引名和列定义会把不完整迁移误判为成功。
- 预检现在在两个位置同时检查完整契约：
  - `TRADE_ID_INDEX`：必须是 `credential_id,exchange_trade_id,symbol` 顺序、非唯一、`BTREE`、`IS_VISIBLE='YES'`。
  - `MIGRATION_STATE`：只有字段定义正确且上述索引完整可见时，才返回 `ALREADY_MIGRATED`。
- 结果集 current_value 同时输出索引类型和可见状态，便于 DBA 定位；错误状态统一返回 `BLOCK_INDEX_DEFINITION` / `BLOCK_PARTIAL_OR_INVALID_STATE`。

### MySQL 8.4 负向验证

- 在现有迁移后 fixture 中，先保留之前的错误唯一索引测试，再将目标索引改为 `INVISIBLE`。
- 重新执行只读预检，必须同时出现 `TRADE_ID_INDEX=BLOCK_INDEX_DEFINITION` 和 `MIGRATION_STATE=BLOCK_PARTIAL_OR_INVALID_STATE`；然后恢复索引为 `VISIBLE`，继续执行 UNSIGNED BIGINT 负向测试及财务事件精确归属审计。
- 最新 CI Run #47963916013（#1173）SUCCESS，SHA：`0d8023b7c053d092528fb2811b518f488fff68f8`。
- MySQL 8.4 migration/preflight fixture 全部通过；Java 25 / Maven 633/633，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47963916013

### 本轮修改文件

- `script/sql/quant/quant_financial_event_trade_id_migration_preflight.sql`
- `.github/workflows/strategy-isolation-validation.yml`

未修改业务表、生产 schema 或交易数据；未连接目标生产 MySQL。

### 阶段六子任务及全部 12 阶段进度

本轮补齐了 6F 财务事件迁移的索引可用性检查及负向集成覆盖，故将 6F 实施/验收由 25%/20% 调整为 30%/25%。生产迁移和目标库审计仍不计入完成。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | A-I 审计及 CI 负向覆盖完成；生产真实账本审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页/续跑 CI 通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 65% | 60% | tradeId 精确归属、迟到成交补齐、cursor 顺序、三个月过期保护和 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 30% | 25% | DECIMAL、字段/索引定义、BTREE/可见性、迁移部分状态和负向 fixture 已覆盖 CI；生产 schema/DDL 验收待执行 |

阶段 6 实施进度：76.8%；验收进度：72.7%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 76.8% | 72.7% | 进行中；生产账本审计、generation 迁移/压力验收、财务审计和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.4%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.1%（按 12 阶段等权）。
- 下一步：执行目标生产 MySQL 的只读预检与成交 A-I 账本审计、财务事件迁移预检和精确归属审计；之后评估 generation migration 的真实维护窗口及大账户压力验收。目标生产数据验收完成前不启动阶段七至十一。


## 5DD. 阶段六F 财务事件成交 ID 默认值必须保持 NULL（2026-12-08）

### 发现与修正

- 对照权威 `quant_db_表结构.sql` 与 `V20261208_01__financial_event_exchange_trade_id.sql`，确认 `quant_financial_event.exchange_trade_id` 的目标契约为有符号 `BIGINT NULL DEFAULT NULL`。
- 原迁移预检只校验 BIGINT、有符号和可空性，没有校验默认值。若部署 schema 被错误配置为 `BIGINT NULL DEFAULT 0)，漏传该字段的旧写入路径可能生成 `0) 这个伪成交 ID，违反“没有交易所精确 tradeId 时保留 NULL”的数据语义。
- `EXCHANGE_TRADE_ID_COLUMN` 与 `MIGRATION_STATE` 现在都要求 `COLUMN_DEFAULT IS NULL)；结果同时输出 nullable/default 以便诊断。错误默认值返回 `BLOCK_COLUMN_DEFINITION` / `BLOCK_PARTIAL_OR_INVALID_STATE`。
- 不修改生产迁移 DDL；迁移本身已经使用 `BIGINT NULL DEFAULT NULL`。本轮只补足预检契约，避免错误 schema 被误判为迁移完成。

### MySQL 8.4 负向验证

- 迁移 fixture 在成功迁移后将 `exchange_trade_id` 暂时设置为 `DEFAULT 0)，重新执行只读预检。
- 必须同时观察到字段检查 `BLOCK_COLUMN_DEFINITION) 和整体状态 `BLOCK_PARTIAL_OR_INVALID_STATE)；随后恢复 `DEFAULT NULL)，继续执行财务事件精确归属审计。
- 最新 CI Run #47966862847（#1175）SUCCESS，SHA：`259baf84c19f91be2be117a887074567517f6e11`。
- MySQL 8.4 migration/preflight fixture 通过；Java 25 / Maven 633/633，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47966862847

### 本轮修改文件

- `script/sql/quant/quant_financial_event_trade_id_migration_preflight.sql`
- `.github/workflows/strategy-isolation-validation.yml`

未修改生产表结构、生产财务事件或任何交易数据。

### 阶段六子任务及全部 12 阶段进度

本轮补齐了财务事件成交 ID 的 NULL 默认值语义检查和 MySQL 负向验收，因此将 6F 实施/验收由 30%/25% 调整为 35%/30%。目标生产 schema 和历史财务事实尚未验收，不计入完成。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | A-I 审计及 CI 负向覆盖完成；生产真实账本审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页/续跑 CI 通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 65% | 60% | tradeId 精确归属、迟到成交补齐、cursor 顺序、三个月过期保护和 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 35% | 30% | DECIMAL、字段/索引定义、BTREE/可见性、NULL 默认值、迁移部分状态及 MySQL 负向 fixture 已覆盖 CI；生产 schema/DDL 验收待执行 |

阶段 6 实施进度：77.7%；验收进度：73.5%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 77.7% | 73.5% | 进行中；生产账本审计、generation 迁移/压力验收、财务审计和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.5%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.1%（按 12 阶段等权）。
- 下一步：目标生产 MySQL 的只读预检与成交 A-I 账本审计、财务事件迁移预检和精确归属审计；之后评估 generation migration 的真实维护窗口及大账户压力验收。目标生产数据验收完成前不启动阶段七至十一。


## 5DE. 阶段六E 财务事件审计增加非正成交 ID 检查（2026-12-08）

### 发现与修正

- 上一轮已把财务事件 `exchange_trade_id` 的 schema 默认值固定为 NULL，但有符号 BIGINT 本身仍允许存储 0 和负数。
- Binance Income 的直接 tradeId 在适配层按正 Long 解析；因此 `exchange_trade_id IS NOT NULL AND exchange_trade_id <= 0` 属于不符合来源契约的脏数据，不能把 0 当作一个可精确匹配的成交 ID。
- `quant_financial_event_trade_attribution_audit.sql` 新增 C 组 `NON_POSITIVE_EXCHANGE_TRADE_ID`，只输出非空且小于等于零的 ID；NULL 仍然表示交易所没有提供直接成交关联，不作为异常。
- A 组仍精确匹配 `credential_id + symbol + exchange_trade_id)，并核对策略归属；B 组仍按 event_type 统计有/无精确 ID 的覆盖率。C 组补充的是 ID 值域，不用近似条件生成或回填成交关联。
- 审计脚本继续使用同一 REPEATABLE READ / READ ONLY 一致性快照，所有查询均为 SELECT，结尾 COMMIT；没有新增表、字段或生产写入。

### MySQL 8.4 负向验证

- 在 MySQL 8.4 fixture 中插入两条异常财务事件：`exchange_trade_id=0` 与 `exchange_trade_id=-1`。
- 执行完整财务归属审计，断言 C 组精确返回两行且两行 ID 均非正；同时检查脚本保持只读。
- 最新 CI Run #47967821623（#1177）SUCCESS，SHA：`8e4426aa7d078cb8a532f823ceed61993c2963f0`。
- MySQL 8.4 audit/migration fixture 通过；Java 25 / Maven 633/633，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47967821623

### 本轮修改文件

- `script/sql/quant/quant_financial_event_trade_attribution_audit.sql`
- `.github/workflows/strategy-isolation-validation.yml`

未修改生产 schema、生产财务事件或交易数据。

### 阶段六子任务及全部 12 阶段进度

本轮补足财务事件审计对不合法成交 ID 值域的检查，并由 MySQL 8.4 负向 fixture 验证。因此将 6E 实施/验收由 65%/60% 调整为 70%/65%。真实生产财务事件记录仍待审计，不计入完成。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 70% | 65% | A-I 审计及 CI 负向覆盖完成；生产真实账本审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页/续跑 CI 通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 70% | 65% | tradeId 精确归属、三个月过期保护、NULL/正数语义及财务审计 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 35% | 30% | DECIMAL、字段/索引定义、BTREE/可见性、NULL 默认值、迁移部分状态及 MySQL 负向 fixture 已覆盖 CI；生产 schema/DDL 验收待执行 |

阶段 6 实施进度：78.5%；验收进度：74.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 78.5% | 74.3% | 进行中；生产成交账本审计、财务审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.5%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.2%（按 12 阶段等权）。
- 下一步：目标生产 MySQL 的成交精度预检与 A-I 账本审计；财务事件迁移预检及 A-C 精确归属/值域审计；随后完成 generation migration 的生产维护窗口评估和真实规模压力验收。生产数据验收完成前不启动阶段七至十一。


## 5DF. 阶段六C 原始成交并发事实补全冲突回归验证（2026-12-08）

### 验证目标

此前成交流水已具备以下保护逻辑：事实补全使用逐字段 NULL-only 更新，并在更新后受条件谓词保护；若更新因其他工作线程先提交了互斥事实而影响行数为 0，服务重新执行 `SELECT ... FOR UPDATE` 当前读并重新比较，出现不一致时将原始成交隔离为 `CONFLICT`，保留首次落库事实。

本轮为该并发路径补齐自动化回归覆盖，未改动生产业务逻辑：

- Mapper 测试在已经存在原始金额事实时，提交一组手续费、手续费资产和已实现盈亏均互相矛盾的补全输入；断言条件更新返回 0，数据库中的首次数量、价格、手续费、资产和盈亏事实保持不变。
- Service 测试模拟首读后另一个工作线程已提交不同手续费事实的交错时序；断言补全更新返回 0 后重新执行 `FOR UPDATE` 当前读，识别手续费冲突并将流水标记为 `CONFLICT`。
- 同时断言冲突路径不重新插入原始成交、不执行策略分配。

### CI 验证

- CI Run #47971813244（#1179）SUCCESS，提交 SHA：`c600d2c7d5b9b89d865b78236153f06da27c1eea`。
- Java 25 / MySQL 8.4 环境；Maven 共 634/634，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- `StrategyFillJournalServiceTest`：12/12 通过。
- `StrategyFillJournalMapperTest`：1/1 通过。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47971813244

### 本轮修改文件

- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyFillJournalServiceTest.java`
- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/mapper/StrategyFillJournalMapperTest.java`

未修改生产服务逻辑、Mapper SQL、生产 schema 或任何生产交易数据。

### 阶段六子任务及全部 12 阶段进度

本轮补齐并通过原始成交并发事实补全冲突路径的 Mapper 与 Service 回归测试，因此将 6C 实施/验收由 70%/65% 调整为 75%/70%。这一增量只代表代码级并发路径覆盖完成；真实生产成交账本 A-I 审计仍未执行，不计入生产验收。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 75% | 70% | 并发补全冲突和终态单调性 CI 通过；生产真实账本 A-I 审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页/续跑 CI 通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 70% | 65% | tradeId 精确归属、三个月过期保护、NULL/正数语义及财务审计 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 35% | 30% | DECIMAL、字段/索引定义、BTREE/可见性、NULL 默认值、迁移部分状态及 MySQL 负向 fixture 已覆盖 CI；生产 schema/DDL 验收待执行 |

阶段 6 实施进度：79.3%；验收进度：75.2%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 79.3% | 75.2% | 进行中；生产成交账本审计、财务审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.6%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.3%（按 12 阶段等权）。
- 下一步：继续核查成交分配异常的可判定分类，避免将已证明的事实/订单意图冲突误归为可重试的事实缺失；同时准备目标生产 MySQL 的只读 A-I 账本审计、财务事件 A-C 精确归属审计及迁移预检。生产数据验收完成前不启动阶段七至十一。


## 5DG. 阶段六C 成交归属冲突与待补事实使用明确异常类型（2026-12-08）

### 发现与修正

此前成交分配服务抛出普通 `IllegalStateException` 后，原始成交服务通过异常消息是否包含特定文本来决定 `CONFLICT` 或 `PENDING_FACTS`。该方式容易遗漏策略实例、账户/订单身份、开平仓意图等确定性冲突，并把它们误判为可重试的事实缺失。

本轮改为明确类型：

- 新增 `StrategyFillConflictException`，表示已证明的不可变事实或策略订单意图矛盾。
- `StrategyFillAllocationService` 中账户、交易对、交易所订单 ID、策略 ID/实例 ID、方向、开平仓意图及既有分配事实不一致时，抛出明确冲突类型。
- `StrategyFillJournalService` 优先捕获该类型并隔离到 `CONFLICT`；其余普通 `IllegalStateException` 仍按事实尚不完整处理为 `PENDING_FACTS`。
- 保留历史兼容语义：订单与意图两边的 `clientOrderId` 同时为空仍允许继续按精确交易所订单身份关联；仅一边缺失仍作为待补事实；双方均存在但不一致时视为明确冲突。

### 自动化验证

- 增加服务层测试，确认明确策略意图冲突写入 `CONFLICT`，不会进入 `PENDING_FACTS`。
- 更新分配服务测试，确认策略实例归属不一致抛出 `StrategyFillConflictException`。
- 增加旧数据兼容测试，确认两侧 `clientOrderId` 均为空仍可按现有精确订单身份完成分配。
- CI Run #47973770064（#1182）SUCCESS，提交 SHA：`aeb148077d727083d81e1681257f1e35a570fcae`。
- Java 25 / MySQL 8.4；Maven 636/636，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- `StrategyFillJournalServiceTest` 13/13；`StrategyFillAllocationServiceTest` 14/14。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47973770064

### 本轮修改文件

- `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/StrategyFillConflictException.java`
- `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/StrategyFillAllocationService.java`
- `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/StrategyFillJournalService.java`
- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyFillAllocationServiceTest.java`
- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyFillJournalServiceTest.java`

没有修改数据表结构，也没有修改生产交易记录。该修改只证明代码级冲突分类与测试覆盖已通过；生产真实账本 A-I 审计仍未执行。

### 阶段六子任务及全部 12 阶段进度

本轮明确区分“确定性冲突”与“事实尚不完整”，并通过兼容性及异常分类测试，因此将 6C 实施/验收由 75%/70% 调整为 80%/75%。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 80% | 75% | 并发补全冲突、终态单调性、冲突/缺失分类及兼容性 CI 已通过；生产真实账本 A-I 审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页/续跑 CI 通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 70% | 65% | tradeId 精确归属、三个月过期保护、NULL/正数语义及财务审计 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 35% | 30% | DECIMAL、字段/索引定义、BTREE/可见性、NULL 默认值、迁移部分状态及 MySQL 负向 fixture 已覆盖 CI；生产 schema/DDL 验收待执行 |

阶段 6 实施进度：80.2%；验收进度：76.0%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 80.2% | 76.0% | 进行中；生产成交账本审计、财务审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.7%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.3%（按 12 阶段等权）。
- 下一步：继续检查成交主账本与原始成交日志的状态联动、策略归属冲突的隔离边界，以及异常值与缺失值的区分；生产环境仍需执行 A-I 账本审计、A-C 财务事件审计、迁移预检和 generation 真实规模验收。生产数据验收完成前不启动阶段七至十一。


## 5DH. 阶段六C LIVE 主成交账本仅在策略分配确认后写入策略归属（2026-12-08）

### 发现与修正

原 `syncTrades` 在 LIVE 成交写入 `quant_trade` 时，先从本地订单合并 `strategy_id/strategy_instance_id`，随后才执行原始成交与不可变策略订单意图校验。若后续分配结果为 `CONFLICT`，可能出现原始成交已隔离、但主成交账本仍显示未确认策略归属的问题。

现在 LIVE 路径按以下顺序执行：

1. 先捕获并核验交易所原始成交事实。
2. 插入或核验 `quant_trade` 账户级成交事实，但不提前写入缺乏分配确认的策略归属。
3. 执行精确订单意图校验与策略成交分配。
4. 只有 `StrategyFillJournalService` 返回 `ATTRIBUTED` 后，才将本地订单的策略 ID 和实例 ID 回填到主成交账本。
5. `CONFLICT` 或 `PENDING_FACTS` 不回填策略归属；已有主账本非空所有权不清空、不覆盖，发生矛盾时保留原事实并隔离原始成交。

并发重复插入分支使用账户成交唯一键的 `FOR UPDATE` 当前读，并先校验已有策略归属兼容性；LIVE 不在分配确认前补写策略归属。TESTNET 路径维持原有行为。

### 自动化验证

增加两条 `TradingReconciliationTransactionTest`：

- `liveMainTradeKeepsStrategyAttributionNullWhenStrategyFillAllocationConflicts`：原始成交进入主账本，但策略分配冲突时策略 ID/实例 ID 保持 NULL，且不执行主账本归属更新。
- `liveMainTradeBackfillsStrategyAttributionOnlyAfterAllocationIsConfirmed`：策略分配返回 ATTRIBUTED 后才执行主账本策略归属更新。

两条测试已加入 CI Maven `-Dtest` 白名单，并在日志中确认实际执行。

- CI Run #47977027328（#1191）SUCCESS，提交 SHA：`fd24e841869497b1c9f3e0f976564c9a9d132598`。
- Java 25 / MySQL 8.4；Maven 638/638，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- `TradingReconciliationTransactionTest`：15/15 通过；两条新增测试已执行。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47977027328

### 本轮修改文件

- `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/reconcile/TradingReconciliationService.java`
- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/reconcile/TradingReconciliationTransactionTest.java`
- `.github/workflows/strategy-isolation-validation.yml`

未修改生产数据库表结构或交易数据；未清理历史主账本的非空策略归属，因为没有生产审计证据能证明这些旧归属全部错误。历史数据是否存在过早写入造成的错误归属，仍需通过生产账本审计识别，不能批量清空或猜测修复。

### 阶段六子任务及全部 12 阶段进度

本轮关闭 LIVE 主成交账本策略归属早于策略分配确认写入的问题，并由两条进入 CI 白名单且实际执行的测试验证，因此将 6C 实施/验收由 80%/75% 调整为 85%/80%。生产真实成交账本 A-I 审计尚未执行，不计入生产验收。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 85% | 80% | 原始事实并发保护、冲突分类、LIVE 主账本归属确认时序 CI 通过；生产 A-I 审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页/续跑 CI 通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 70% | 65% | tradeId 精确归属、三个月过期保护、NULL/正数语义及财务审计 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 35% | 30% | DECIMAL、字段/索引定义、BTREE/可见性、NULL 默认值、迁移部分状态及 MySQL 负向 fixture 已覆盖 CI；生产 schema/DDL 验收待执行 |

阶段 6 实施进度：81.0%；验收进度：76.8%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 81.0% | 76.8% | 进行中；生产成交账本审计、财务审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.8%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.4%（按 12 阶段等权）。
- 下一步：核查 LIVE 主成交账本已有非空策略归属与成交原始日志/分配账本不一致时的隔离行为，以及失败事务是否会同时回滚主成交归属和策略分配；历史已有非空归属不做推断式清理。生产数据验收完成前不启动阶段七至十一。


## 5DI. 阶段六C 增加 CONFLICT 原始成交与主账本/分配账本交叉审计（2026-12-08）

### 发现与补足

原有成交账本 A-I 审计能分别识别主账本缺少 allocation、ATTRIBUTED 原始流水缺少 allocation、以及 allocation 与主账本/订单意图事实不一致，但没有单独输出“原始成交日志已进入 CONFLICT，同时同一精确成交仍存在主账本策略归属或 allocation”的联合状态。

本轮增加 J 组只读审计：

- 按精确 `credential_id + symbol + exchange_trade_id` 关联 `quant_strategy_fill_journal`、`quant_trade` 和 `quant_strategy_fill_allocation`。
- 只检查 `attribution_status='CONFLICT'` 且主账本有策略 ID/实例 ID或 allocation 仍存在的记录。
- 输出主账本与 allocation 的策略 ID、实例 ID、冲突原因及原始状态原因。
- 结果仅用于人工复核，不推断原始事实或历史归属哪一侧正确；不清空主账本归属、不删除 allocation、不执行回填。
- 保持单次 REPEATABLE READ / READ ONLY 一致性快照，仍为纯 SELECT 审计。

### 历史主账本所有权保护

增加 `conflictingExistingMainTradeStrategyOwnershipIsQuarantinedWithoutClearingHistoricalOwner` 回归测试：当已存在的 `quant_trade` 非空策略归属与当前精确订单不一致时，保留原有 strategyId/strategyInstanceId、隔离当前成交、不继续执行策略分配、不更新主账本。

### 自动化验证

- MySQL 8.4 fixture 将一条具有主账本和 allocation 的已 ATTRIBUTED 成交临时置为 CONFLICT，断言 J 组输出其主账本/分配账本所有权和 `CONFLICT_WITH_EXISTING_STRATEGY_ALLOCATION)，随后恢复 fixture 状态。
- SQL 契约测试覆盖 A-J 十个结果集、只读语义和 J 组关联条件。
- CI Run #47980657431（#1199）SUCCESS，提交 SHA：`834e982f3a5dba7a43d23c738b85031184d05e00`。
- Java 25 / MySQL 8.4；Maven 640/640，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- `TradingReconciliationTransactionTest`：16/16；`StrategyFillLedgerReadOnlyAuditSqlContractTest`：5/5。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47980657431

### 本轮修改文件

- `script/sql/quant/quant_fill_ledger_read_only_audit.sql`
- `.github/workflows/strategy-isolation-validation.yml`
- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyFillLedgerReadOnlyAuditSqlContractTest.java`
- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/reconcile/TradingReconciliationTransactionTest.java`

没有执行任何生产数据清理或归属回填。J 组只读审计尚未在目标生产 MySQL 上执行，生产历史记录是否存在这类状态仍待真实数据确认。

### 阶段六子任务及全部 12 阶段进度

本轮补足冲突原始成交与主账本/分配账本的联合审计，并增加历史非空策略归属冲突的保留与隔离测试；MySQL 8.4 负向 fixture 和 Java CI 均通过。因此将 6C 实施/验收由 85%/80% 调整为 90%/85%。该进度仅代表审计逻辑和自动化测试覆盖完成，生产 A-J 真实数据审计仍未执行。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 90% | 85% | 并发补全、冲突分类、LIVE 归属时序、历史所有权保护及 A-J 审计 CI 通过；生产 A-J 审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页/续跑 CI 通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 70% | 65% | tradeId 精确归属、三个月过期保护、NULL/正数语义及财务审计 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 35% | 30% | DECIMAL、字段/索引定义、BTREE/可见性、NULL 默认值、迁移部分状态及 MySQL 负向 fixture 已覆盖 CI；生产 schema/DDL 验收待执行 |

阶段 6 实施进度：81.8%；验收进度：77.7%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 81.8% | 77.7% | 进行中；生产 A-J 成交账本审计、财务审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：56.8%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.5%（按 12 阶段等权）。
- 下一步：继续准备目标生产 MySQL 只读 A-J 成交审计、财务事件 A-C 审计和 schema/迁移预检；对 J 组命中的历史冲突只提交证据和分类，不自动修改已有非空策略归属或 allocation。生产数据验收完成前不启动阶段七至十一。


## 5DJ. 阶段六C 状态持久化失败不得降级为 PENDING_FACTS（2026-12-08）

### 发现与修正

`StrategyFillJournalService.attribute` 原先把策略成交分配和最终 `ATTRIBUTED` 状态写入放在同一个 `try` 中。若 allocation 已成功而 journal 状态更新返回 0，`updateStatus(ATTRIBUTED)` 抛出的 `IllegalStateException` 会被同一个 catch 当成“成交事实缺失”，随后再尝试写入 `PENDING_FACTS`。

这种异常边界混淆会掩盖状态持久化故障，且可能让调用方误以为这是普通可重试的数据缺失。

现在将 `allocations.allocate(...)` 单独放在分类 `try/catch` 内：

- `StrategyFillConflictException` 仍映射为 `CONFLICT`。
- allocation 内普通 `IllegalStateException` 仍映射为 `PENDING_FACTS`。
- allocation 正常返回后，`updateStatus(ATTRIBUTED)` 在 catch 块外单独执行；若状态写入失败，异常直接向外传播，不会再被错误改写为 `PENDING_FACTS`。

两个生产 `syncTrades` 调用点均处于 `TransactionTemplate` 回调内；状态持久化异常因此会使对应外层事务失败，而不是提交一笔 allocation 成功、journal 状态却被误标记为待补事实的部分结果。

### 自动化验证

新增 `attributedStatusPersistenceFailureIsNotReclassifiedAsMissingFacts`：

- 模拟策略分配成功。
- 模拟 `updateStatus(ATTRIBUTED)` 返回 0。
- 断言抛出“Binance 成交归属处理状态未能持久化”。
- 断言不会再尝试更新 `PENDING_FACTS` 或 `CONFLICT`。

CI Run #47981235791（#1200）SUCCESS，提交 SHA：`df6f8de1ecbb4dd53a61f6a9705ba8f9a5531951`。
- Java 25 / MySQL 8.4；Maven 641/641，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- `StrategyFillJournalServiceTest`：14/14 通过。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47981235791

### 本轮修改文件

- `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/execution/StrategyFillJournalService.java`
- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/execution/StrategyFillJournalServiceTest.java`

没有修改数据库 schema 或生产数据。

### 阶段六子任务及全部 12 阶段进度

本轮修复归属状态持久化失败被错误分类的问题，并通过状态写入失败回归测试和 Java 25 CI，因此将 6C 实施/验收由 90%/85% 调整为 95%/90%。生产真实成交账本 A-J 审计尚未执行，不计入生产验收。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 95% | 90% | 并发补全、冲突分类、LIVE 归属时序、A-J 审计、历史所有权保护及状态持久化失败路径 CI 通过；生产 A-J 审计待执行 |
| 6D | 周期投影、重建和恢复 | 96% | 86% | 分代分页/续跑 CI 通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 70% | 65% | tradeId 精确归属、三个月过期保护、NULL/正数语义及财务审计 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 40% | 35% | DECIMAL 数值精度只读预检及安全/溢出/小数精度/类型/整数位/UNSIGNED 负向 fixture 已通过 MySQL 8.4 CI；生产 schema/DDL 验收待执行 |

阶段 6 实施进度：83.5%；验收进度：79.3%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 83.5% | 79.3% | 进行中；生产 A-J 成交账本审计、财务审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：57.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.6%（按 12 阶段等权）。
- 下一步：完成阶段六目标生产 MySQL 只读 A-J 成交账本审计、A-C 财务事件审计与迁移/schema 预检；之后评估 generation migration 真实维护窗口及大账户压力测试。生产数据验收完成前不启动阶段七至十一。


## 5DK. 阶段六F 交易周期数值精度兼容预检及 MySQL 负向验证（2026-12-08）

### 本轮核查

- 核对权威建库文件 `script/sql/quant/quant_db_表结构.sql`：`quant_trade_cycle` 与 `quant_trade_cycle_fill` 的 12 个数值字段目标类型均为有符号 `DECIMAL(20,10)`。
- 确认只读预检脚本 `script/sql/quant/quant_trade_cycle_precision_compatibility_preflight.sql` 已在当前工作分支存在；脚本只读取 `information_schema.columns` 和两张周期投影表，不执行 DDL/DML。
- 预检对旧版更宽 DECIMAL 列区分定义兼容与数据无损性：列定义必须具有至少 10 位整数容量和 10 位小数容量，并拒绝 UNSIGNED；数据检查统计绝对值达到 (10^{10}) 或小数位超过 10 位的行。
- 不将更宽 DECIMAL 自动视为可收窄，也不在本轮执行任何生产字段收窄。

### MySQL 8.4 自动化验证

CI Run #47981235791（#1200）SUCCESS，提交 SHA：`df6f8de1ecbb4dd53a61f6a9705ba8f9a5531951`。

工作流在 Maven 前实际执行数值预检 SQL 的 MySQL 8.4 fixture，覆盖：
- 12 个更宽 DECIMAL 列的安全数据集，预检均报告 0 行精度/范围损失；
- 超出 DECIMAL(20,10) 整数范围的数据；
- 超过 10 位的小数精度；
- 非 DECIMAL 列类型；
- 整数位容量不足的 DECIMAL(20,16)；
- 与权威有符号类型不兼容的 UNSIGNED DECIMAL；
- 脚本保持 SELECT-only。

CI 日志确认上述 fixture 命令执行，整个工作流 SUCCESS；同一工作流 Maven 641/641，0 failures、0 errors、0 skipped，BUILD SUCCESS。
CI：https://github.com/dongsilong/AiQuant/actions/runs/47981235791

### 本轮边界

- 本轮只核对并记录当前分支已有的脚本与 CI 验证，不新增表、字段或迁移。
- 生产 MySQL 尚未连接；12 个字段的生产实际类型、数据损失计数、行数和扫描耗时仍未知。
- 不因预检通过而执行 DECIMAL 收窄。即使所有生产计数为 0，后续仍需独立评估 MySQL 8.4 table-copy DDL 的维护窗口、磁盘空间和锁影响。

### 阶段六子任务及全部 12 阶段进度

本轮将已存在但尚未计入阶段六F进度的交易周期数值精度预检及其 MySQL 8.4 正负向 fixture 纳入验收记录，6F 从 35%/30% 调整为 40%/35%。这仅代表预检逻辑和 CI fixture 验收，不代表生产 schema 或历史数据已经通过。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 95% | 90% | 并发补全、冲突分类、LIVE 归属时序、A-J 审计及状态持久化失败路径 CI 通过；生产 A-J 审计待执行 |
| 6D | 周期投影、重建和恢复 | 97% | 87% | 分代分页/续跑、generation 唯一索引连续保护及迁移脚本失败关闭 CI 通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 70% | 65% | tradeId 精确归属、三个月过期保护及 A-C 审计 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 40% | 35% | DECIMAL 精度预检及安全/负向 MySQL 8.4 fixture 已通过；生产 schema/DDL 验收待执行 |

阶段 6 实施进度：83.7%；验收进度：79.5%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 83.7% | 79.5% | 进行中；生产 A-J 成交账本审计、财务 A-C 审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：57.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.6%（按 12 阶段等权）。
- 下一步：继续核对阶段六D generation 迁移的生产前置条件及其只读预检覆盖；随后准备目标生产 MySQL 的 A-J 成交账本、A-C 财务事件和 schema 只读审计。生产数据验收完成前不启动阶段七至十一。


## 5DL. 阶段六D generation 唯一索引连续保护与迁移失败关闭（2026-12-08）

### 发现与修正

generation 迁移需要替换两张投影表的旧唯一索引。仅检查新索引“同名存在”不足以证明替换安全：如果同名新索引实际为非唯一、列顺序错误、非 BTREE 或不可见，旧唯一索引可能被错误删除，造成重复周期/成交分配失去约束。

本轮补足两层保护：

- `quant_trade_cycle_generation_migration_preflight.sql` 增加第 8 组查询，逐表输出旧唯一索引与 generation 唯一索引的实际定义，并报告 `GUARDED_BY_LEGACY_UNIQUE`、`GUARDED_BY_GENERATION_UNIQUE` 或 `BLOCK_UNIQUENESS_GUARD`。
- `V20261207_02__trade_cycle_projection_generation.sql` 在删除旧唯一索引前验证新 generation 唯一索引的唯一性、完整列顺序、BTREE 类型和可见性；同时核验旧索引原定义。任一不符合契约就 `SIGNAL SQLSTATE '45000'`，不继续删除旧约束。

旧表索引替换顺序不变：先添加新唯一索引并验证，再删除旧唯一索引；cycle 与 fill 两表分别保持至少一条有效唯一性保护。

### MySQL 8.4 验证

CI Run #47984309776（#1208）SUCCESS，提交 SHA：`aabdc2ad2ff3bfd0ff25fc8d9ada11799c0a66b6`。

- 旧 schema 两张表分别由旧唯一索引保护。
- 迁移中断状态下，cycle 表由 generation 唯一索引保护，fill 表仍由旧唯一索引保护。
- 新索引同名但非唯一/列定义不符时预检阻断。
- 旧、新唯一索引同时缺失时预检阻断。
- 绕过预检直接执行迁移，若 generation 唯一索引定义不合格，迁移脚本自行失败关闭，并保留旧唯一索引。
- 完整迁移及重复执行通过；同一 generation 的重复 cycle key 和 fill allocation 仍被唯一约束拒绝。
- Java 25 / MySQL 8.4；Maven 641/641，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47984309776

### 本轮边界

- 只增强只读预检与迁移脚本自身门禁，没有执行生产 DDL/DML。
- MySQL fixture 不代表生产行数、磁盘余量、MDL、长事务或实际迁移耗时已经验收。
- 生产迁移仍需在确认旧 projection worker 停止、备份及维护窗口后执行；生成代切换和真实规模压力验收仍未完成。

### 阶段六进度

本轮迁移唯一性连续保护和迁移脚本失败关闭均有 MySQL 8.4 负向/恢复测试验证，因此将 6D 实施/验收从 96%/86% 调整为 97%/87%。生产迁移与压力验收不计入本次完成度。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 95% | 90% | CI 已覆盖；生产 A-J 审计待执行 |
| 6D | 周期投影、重建和恢复 | 97% | 87% | 分代分页/续跑、唯一索引连续保护及迁移脚本失败关闭 CI 已通过；生产迁移和真实规模验收待执行 |
| 6E | 财务事件与日志职责边界 | 70% | 65% | 精确 tradeId 归属和 A-C 审计 CI 已覆盖；生产审计待执行 |
| 6F | 数据兼容和集成验收 | 40% | 35% | DECIMAL 预检及 MySQL 负向验证通过；生产 schema 验收待执行 |

阶段 6 实施进度：83.7%；验收进度：79.5%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 83.7% | 79.5% | 进行中；生产 A-J 成交账本审计、财务 A-C 审计、generation 迁移/压力验收和目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：57.0%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.6%（按 12 阶段等权）。
- 下一步：完成 LIVE generation schema 启动门禁测试的真实 CI 执行，再准备目标生产 MySQL 的 A-J 成交账本、A-C 财务事件及 generation/schema 只读审计。生产数据验收完成前不启动阶段七至十一。



## 5DM. 阶段六D/6F LIVE generation schema 启动门禁及实际 CI 验收（2026-12-08）

### 本轮实施

- 扩展现有 `LiveSchemaStartupGuard`，LIVE 启动时检查交易周期投影相关三张表均为 InnoDB。
- 对 generation 投影所需 8 个字段检查实际类型、NULL 属性及默认值。
- 对 5 个 generation 索引检查唯一性、完整列顺序、BTREE 类型和可见性。
- schema 缺失或契约不符时，LIVE 启动失败关闭，并提示执行迁移 `V20261207_02__trade_cycle_projection_generation.sql`。
- 将 `LiveSchemaStartupGuardTest` 加入 Maven profile `strategy-market-data-contract-tests` 的 testIncludes 白名单，修复此前 Maven 命令虽然指定测试类、但 profile 未编译/执行该测试的覆盖遗漏。
- 逐项对照 generation 迁移 DDL、Mapper SQL、启动门禁和测试，8 个字段及 5 个索引名称/契约一致。

### 自动化验收

- CI Run #47985204901（#1213）SUCCESS，目标代码提交 SHA：`4a415ac84d103f754435e544b5d3fad72c5b8d4c`。
- Java 25 + MySQL 8.4；Maven 汇总 **646/646**，0 failures、0 errors、0 skipped，`BUILD SUCCESS`。
- 日志明确显示 `Running org.dromara.quant.config.LiveSchemaStartupGuardTest`，随后 `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0`；确认测试真实执行。
- `KlineSlopeRateStrategyTest`：33/33 通过。
- CI：https://github.com/dongsilong/AiQuant/actions/runs/47985204901

### 本轮修改文件

- `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/config/LiveSchemaContractMapper.java`
- `ruoyi-modules/ruoyi-quant/src/main/resources/mapper/quant/LiveSchemaContractMapper.xml`
- `ruoyi-modules/ruoyi-quant/src/main/java/org/dromara/quant/config/LiveSchemaStartupGuard.java`
- `ruoyi-modules/ruoyi-quant/src/test/java/org/dromara/quant/config/LiveSchemaStartupGuardTest.java`
- `ruoyi-modules/ruoyi-quant/pom.xml`

相关代码提交：`76776b1b3b322f21ba570bf1cbb9e149112f3969`；测试白名单修复提交：`4a415ac84d103f754435e544b5d3fad72c5b8d4c`。当前分支 HEAD 为 `b9aec0d7bdfde7dac7bf416ee91c70906dfc343f`（包含后续阶段计划记录提交）。

### 本轮边界

- 仅完成代码级 LIVE schema 启动门禁和 CI MySQL 8.4 验证。
- 未连接目标生产 MySQL，未执行生产只读审计、DDL 或 DML。
- 启动门禁可在部署时阻止 schema 不兼容的 LIVE 节点启动，但不能替代生产迁移前预检、备份、停旧 worker、迁移耗时/MDL评估及迁移后数据核验。

### 阶段六子任务及全部 12 阶段进度

本轮 LIVE generation schema 启动契约检查已由 5 项实际执行的单测和完整定向 CI 验证，因此 6D 实施/验收从 97%/87% 调整为 98%/89%；启动门禁测试进入真实 Maven profile 白名单，补足 schema 兼容回归覆盖，因此 6F 从 40%/35% 调整为 45%/40%。这些进度仅代表代码与 CI 覆盖，不代表生产 schema 已验收。

| 子任务 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 6A | 数据模型和调用链盘点 | 100% | 100% | 已完成 |
| 6B | 订单身份、幂等和状态单调性 | 100% | 100% | 已完成 |
| 6C | 成交事实、去重和策略归属 | 95% | 90% | A-J 审计及冲突归属 CI 通过；生产 A-J 审计待执行 |
| 6D | 周期投影、重建和恢复 | 98% | 89% | 分代分页、唯一性连续保护、租约恢复及 LIVE schema 启动门禁通过 CI；生产迁移/压力验收待执行 |
| 6E | 财务事件与日志职责边界 | 70% | 65% | tradeId 精确归属、三个月过期保护及 A-C 审计 CI 完成；生产财务审计待执行 |
| 6F | 数据兼容和集成验收 | 45% | 40% | DECIMAL 预检、迁移负向 fixture、LIVE schema 启动契约测试已通过 CI；生产 schema/DDL 验收待执行 |

阶段 6 实施进度：84.7%；验收进度：80.7%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 84.7% | 80.7% | 进行中；生产 A-J 成交账本审计、财务 A-C 审计、generation 迁移/压力验收及目标 schema 验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段整体实施进度：57.1%（按 12 阶段等权）。
- 12 阶段整体验收进度：56.7%（按 12 阶段等权）。
- 下一步：准备并核对目标生产 MySQL 的 A-J 成交账本、A-C 财务事件、generation migration/schema 只读预检执行顺序和结果判读说明；生产审计及迁移验收完成前，不启动阶段七至十一。



## 5DN. 阶段六生产只读审计脚本安全复核与执行顺序准备（2026-12-08）

### 本轮复核范围

逐份检查以下 5 个生产预检/审计脚本的实际 SQL 内容：

1. `script/sql/quant/quant_fill_ledger_read_only_audit.sql`
2. `script/sql/quant/quant_financial_event_trade_attribution_audit.sql`
3. `script/sql/quant/quant_financial_event_trade_id_migration_preflight.sql`
4. `script/sql/quant/quant_trade_cycle_generation_migration_preflight.sql`
5. `script/sql/quant/quant_trade_cycle_precision_compatibility_preflight.sql`

### 复核结果

- 五份脚本均未发现 INSERT、UPDATE、DELETE、REPLACE、ALTER、CREATE、DROP、TRUNCATE、CALL 或 LOAD 等写入/DDL 语句。
- 成交账本 A-J 审计与财务事件 A-C 审计均显式设置 `REPEATABLE READ`，使用 `START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY`，最后 COMMIT；应在同一个 MySQL 连接中完整执行，避免分段换连接导致快照语义丢失。
- 财务事件 tradeId 迁移预检只查询 `information_schema`、`performance_schema` 和 `information_schema.innodb_trx`，检查表引擎、字段/索引契约、表规模、待处理 MDL 和长事务，不修改 schema/data。
- generation 迁移预检只读取表/列/索引元数据、InnoDB row-version、表规模、metadata locks 和事务信息，并检查旧/新唯一索引连续保护状态；它不会执行迁移。
- DECIMAL 精度兼容预检只读取两张投影表和 `information_schema.columns`，输出 12 个字段定义及无法无损转换的行数；脚本本身不收窄字段。
- 未发现上述脚本存在写入语句或通过动态 SQL 隐式执行 DDL/DML 的路径。

### 执行顺序与限制

生产环境实际执行仍需由具备目标库只读权限的连接完成，建议顺序：

1. 确认目标 schema、MySQL 版本和当前应用分支/版本；不要在错误数据库或测试库结果上签署生产验收。
2. 执行成交账本 A-J 审计，保存全部结果集和执行时间；任何冲突均先分类，禁止按 symbol/time/amount 猜测归属或自动清理。
3. 执行财务事件 A-C 审计；缺少 exchangeTradeId 的事件只计入覆盖率，不从时间/金额推造 tradeId。
4. 执行 financial-event tradeId migration preflight、generation migration preflight 和 DECIMAL precision preflight，保存所有结果集。
5. 对 BLOCK、CHECK、非零精度损失、唯一索引保护缺失、schema 不匹配、待处理 MDL 或长事务逐项调查；未解释前不执行任何 DDL。
6. 生产 generation 迁移另需备份、维护窗口、停止旧 projection worker、确认磁盘空间与 DDL 锁风险；迁移后部署新 writer/reader 并核验活动代。
7. 只读审计脚本虽然没有写入语句，仍会扫描业务表并消耗 IO/CPU；应避开交易高峰并记录扫描耗时。generation preflight 中的长事务统计可能包含目标表以外的事务，出现非零结果时需结合 MDL/连接信息判断，不应直接当作目标表锁冲突。

### 验收边界

- 本轮是静态 SQL 安全复核，不是生产 SQL 执行。
- 当前没有目标生产 MySQL 连接；没有取得真实 A-J/A-C 审计结果、schema 现状、表规模、MDL、长事务、精度损失计数或迁移耗时。
- 未运行任何生产 DDL/DML，未修改任何生产数据。
- 阶段六生产验收门槛保持未通过；阶段七至十一继续保持未开始。

### 阶段六及全部 12 阶段进度

本轮只复核既有只读 SQL 的安全性和执行顺序，没有新增生产验收证据，因此不调整 6A-6F 进度；整体仍为阶段六实施 84.7%、验收 80.7%，12 阶段整体实施 57.1%、验收 56.7%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 84.7% | 80.7% | 进行中；生产 A-J/A-C 审计、schema/迁移预检及真实规模验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 下一步：继续检查五份脚本的 schema 前置假设与当前权威 `quant_db_表结构.sql` 是否一致，并整理生产执行结果核对模板；仍不执行生产 DDL/DML。



## 5DO. 阶段六审计脚本与权威量化表结构逐项对照（2026-12-08）

### 对照基线

以分支当前 `script/sql/quant/quant_db_表结构.sql`（MySQL 8.4，2026-12-05 导出）作为用户指定的权威量化表结构基线。逐项核查成交账本审计、财务事件审计/预检、generation 预检及 DECIMAL 兼容预检引用的表、字段、类型和索引。

### 对照结果

1. **成交账本 A-J**
   - `quant_trade`：审计引用的 credential/strategy/instance/symbol/tradeId/orderId/side/positionSide/quantity/price/commission/commissionAsset/realizedPnl/tradeTime 均存在。
   - `quant_strategy_fill_allocation`：审计引用的策略归属、成交身份、订单身份、side/positionSide/fillRole/cycleKey、数量/价格/手续费资产/PnL/时间字段均存在。
   - `quant_strategy_fill_journal`：A-J 所用的原始成交事实、归属状态和状态原因字段均存在；审计脚本实际表名正确。
   - `quant_strategy_order_intent`：G/I 所用订单意图字段及主键范围匹配，包含 strategy、instance、exchange side、position side、fill role、cycle key。
   - 三张成交事实/分配表的成交唯一键和脚本的精确匹配键一致；审计不以时间/金额近似关联。

2. **财务事件 A-C 与 tradeId 预检**
   - `quant_financial_event` 存在 `exchange_trade_id BIGINT NULL DEFAULT NULL`。
   - `idx_quant_financial_event_trade` 为 `(credential_id, exchange_trade_id, symbol)` 普通 BTREE 索引。
   - 表为 InnoDB；预检脚本检查的字段 nullable/default、索引列顺序/唯一性/类型/可见性均与权威 DDL 一致。
   - 当前权威 DDL 已包含 tradeId 字段和索引，因此在与该快照完全一致的库上，预检应判定 `ALREADY_MIGRATED`，不应重复执行迁移。此结论仅针对该 DDL 快照，不代表生产库实际状态。

3. **generation migration 预检**
   - `quant_trade_cycle_scope` 的 6 个 generation/build 字段类型、NULL 属性、默认值与预检期望一致。
   - `quant_trade_cycle.projection_generation` 和 `quant_trade_cycle_fill.projection_generation` 均为 BIGINT NOT NULL DEFAULT 0。
   - 5 个 generation 索引的唯一性、BTREE 类型、可见性和完整列顺序均与预检及迁移定义一致。
   - 权威 DDL 中 generation 唯一索引已经存在，旧唯一索引未出现在目标表定义中；因此与该快照一致的库应由连续性检查识别为 `GUARDED_BY_GENERATION_UNIQUE`。不得仅按索引名称判断，仍需在目标库读取实际 metadata。

4. **DECIMAL 精度兼容预检**
   - 预检覆盖的 12 个周期/成交分配数值字段均为权威 DDL 的 `DECIMAL(20,10)`。
   - 精度边界 `ABS(value) < 10^10` 且小数位可无损表示至 10 位，与 DECIMAL(20,10) 的整数位/小数位容量相符。
   - 预检仅统计数据，不执行字段收窄；即使结果为零，也不能跳过维护窗口、备份及 DDL 方式评估。

5. **一致性快照与运行成本**
   - A-J、A-C 均在同一只读一致性快照事务中运行并最终 COMMIT。
   - 其余预检读取元数据及目标投影表的精度检查数据，不包含业务数据写入。
   - 长事务统计不是目标表关联过滤结果；非零时必须进一步核对 MDL/连接，不能直接认定目标表被锁。
   - 权威 DDL 是结构基线快照，不包含生产运行时行数、索引实际可见性、MDL、长事务、磁盘余量或历史数据精度分布。

### 发现与处理

- 本轮没有发现脚本引用不存在的权威表/字段，或目标字段类型、索引列顺序与权威 DDL 不一致。
- 没有修改 SQL 或业务代码，避免对已一致的脚本进行无必要改动。
- 发现的“权威 DDL 已包含 tradeId/generation 结构”作为预检预期状态记录：生产预检若报告 READY_TO_MIGRATE/MISSING_WILL_BE_ADDED，与该快照存在差异，必须先确认目标 schema/版本，而不能直接执行迁移。
- 本轮为静态结构对照，未执行生产 SQL、DDL 或 DML，也未连接生产 MySQL。

### 进度

本轮没有新增生产验收证据，不调整阶段六 6A-6F 数值。阶段六实施 84.7%、验收 80.7%；12 阶段整体实施 57.1%、验收 56.7%。

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 已完成 |
| 1 | 分支与回归保护 | 100% | 100% | 已完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 已完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 已完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 已完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 已完成 |
| 6 | 订单、成交、账本和日志 | 84.7% | 80.7% | 进行中；生产 A-J/A-C 审计及迁移/数据规模验收待执行 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

下一步：整理生产只读审计的结果记录模板和阻断项分类标准，明确每组查询的空结果/非空结果含义；在取得真实目标库输出前，阶段六生产验收不签字，阶段七至十一不启动。



## 5DP. 阶段六生产审计结果记录模板与放行门禁（2026-12-08）

- 新增 `script/sql/quant/阶段六生产审计结果记录模板.md`，统一记录目标环境、SQL/代码版本、执行时间、全部结果集、阻断项、复核证据及验收签署。
- 明确成交账本 A-J 各 section 的零行/非零解释；F 为状态汇总，I 为历史 intent 缺失复核项，不能误判为普通异常；A/B/C/D/G/H 的未解释结果阻断 6C，E/J 非零需逐笔查源。
- 明确财务事件 A-C 的精确 tradeId 关联、覆盖率与非正 ID 判读；无 tradeId 的历史事件只计入覆盖缺口，禁止按时间/金额推造关联。
- 明确 financial-event migration 状态、generation 8 组预检结果、唯一性连续保护、DECIMAL 12 字段无损计数、MDL/长事务/row-version/磁盘空间的放行条件。
- 特别区分 InnoDB 表空间 DATA_FREE 与主机/云盘可用磁盘；长事务统计非目标表专属，必须结合 MDL/连接进一步判断。
- 模板明确要求审计完整执行、保留所有结果集、不得把 CI/DDL 快照冒充生产证据，生产 DDL/DML 另行审批。

### 本轮交付和验证

- 新增文件：`script/sql/quant/阶段六生产审计结果记录模板.md`
- 提交：`6e929e0b0bcc1fa91d169bdc320331b69294e640`
- 本轮只新增审计记录模板和本计划文档记录，没有修改业务代码或 SQL，没有执行生产查询/DDL/DML。
- 文档通过 GitHub Contents API 写入后，已从目标分支读取验证文件存在；无代码改动，不触发 Maven/CI 测试。

### 进度

本轮完成生产审计结果模板和判读门禁，但没有取得任何生产执行结果，因此不调整 6A-6F 数值。阶段六实施 84.7%、验收 80.7%；12 阶段整体实施 57.1%、验收 56.7%。阶段七至十一保持未开始。



## 5DQ. 审计结果集结构复核与执行顺序补充（2026-12-08）

- 对照实际 `quant_fill_ledger_read_only_audit.sql` 逐项复核 A-J。发现每个 section 前有独立 marker SELECT，固定返回一行；该行只是结果集标签，不是审计明细。已在模板中明确 marker 行不得计入异常数。
- 明确成交账本 F 是按 `attribution_status` 分组的汇总结果，返回行数代表状态分组，不代表异常条数；必须逐状态解释数量和 NULL 财务事实。
- 对照 `quant_financial_event_trade_attribution_audit.sql` 明确 A/C 是异常明细，B 是按 event_type 汇总的覆盖率结果，不适用“结果集必须为空”判断。
- 补充五份只读 SQL 的推荐执行顺序及逐份保存完整结果集的要求；迁移 DDL 不得混入审计批次。
- 更新文件：`script/sql/quant/阶段六生产审计结果记录模板.md`。
- 提交：`75e720b700e861c8761966644d3fcc9a257e7066`。
- 本轮仅修改文档；未运行生产 SQL、DDL/DML 或 Maven/CI。生产验收证据仍缺失，不调整阶段进度。



## 5DR. 五份生产预检 SQL 状态矩阵复核（2026-12-08）

- 重新读取并逐项对照财务事件 A-C、financial-event tradeId migration preflight、trade-cycle generation preflight、DECIMAL precision preflight。
- 明确财务 A-C 是三个独立结果集，audit_group 是结果列而非额外 marker；B 是 event_type 覆盖率汇总。
- 明确 financial-event 迁移只有“列与索引均缺失”才允许进入 READY_TO_MIGRATE；两者均满足契约才是 ALREADY_MIGRATED；部分存在或定义不符属于 BLOCK_PARTIAL_OR_INVALID_STATE / BLOCK_*。TABLE_SIZE 的 REVIEW 仅表示需要评估规模。
- 明确 generation 迁移预检包含 8 项字段契约、5 项索引契约，以及两张投影表的新旧唯一索引连续保护结果；三张表还须确认 InnoDB。长事务计数是当前 schema 全局范围，不可直接归因目标表。
- 更新文件：`script/sql/quant/阶段六生产审计结果记录模板.md`。
- 提交：`fac2cc82b9d94499dba6c4c8815f5d13d5b4efae`。
- 本轮仅文档修改；未执行生产 SQL/DDL/DML，未运行 CI。无生产结果输入，不调整阶段进度。


## 5DS. Generation 生产迁移失败恢复流程复核（2026-12-08）

- 检查 `V20261207_02__trade_cycle_projection_generation.sql`：迁移通过存储过程依次执行多次 `ALTER TABLE`，并非单一事务；MySQL DDL 隐式提交，CALL 中途失败不能依赖事务回滚恢复此前 DDL。
- 迁移脚本对部分字段/索引按名称判断是否存在；生产执行前必须运行 generation preflight 验证定义，不能仅凭名称存在认定兼容。新旧唯一索引保护必须逐表核验。
- 生产失败时停止应用部署和 worker 启动，检查实际字段/索引定义、唯一性保护、存储过程残留及迁移执行日志；预检无 BLOCK 后再决定修复或重跑。禁止盲目重跑、手工删除唯一索引或将失败当作自动回滚。
- 补充生产记录模板中的迁移前冻结、旧 worker 停止、逐条 DDL 记录、失败恢复、迁移后校验、generation-aware 应用部署、worker 启动、投影一致性验收及回滚原则。
- 同时明确 tradeId 迁移是独立 ALTER 批次，不与 Generation 迁移混合执行。
- 更新文件：`script/sql/quant/阶段六生产审计结果记录模板.md`。
- 提交：`1821425ac8eac9f246ab5a66cc6546d646d0d7a2`。
- 本轮仅文档修改；未连接生产 MySQL、未执行生产 SQL/DDL/DML，未运行 CI。阶段六进度不变。


## 5DT. 阶段六 Generation / 账本链路 CI 复核（2026-12-08）

- 检查最新相关 GitHub Actions：Run `47988805283`，push commit `1821425ac8eac9f246ab5a66cc6546d646d0d7a2`，Java 25 + MySQL 8.4，job `strategy-market-data-contract` 成功。
- Maven 结果：646 tests，0 failures、0 errors、0 skipped，BUILD SUCCESS。
- 重点测试结果：
  - `TradeCycleProjectionMySqlIntegrationTest`：11/11；包含 MySQL 真实引擎 fixture 下的多页投影、generation lease 排他、dirtyVersion 变化 fencing、过期租约接管和 active generation 切换。
  - `TradeCycleProjectionServiceTest`：5/5。
  - `TradeCycleMapperSqlContractTest`：2/2；检查 cycle 查询/count 查询绑定 active generation。
  - `LiveSchemaStartupGuardTest`：5/5。
  - `StrictBinanceIncomeCollectorTest`：11/11。
  - `TradingReconciliationTransactionTest`：16/16。
  - `KlineSlopeRateStrategyTest`：33/33。
- 该 CI 使用临时 MySQL 8.4 测试 schema，不是生产数据库；不构成生产 A-J/A-C 审计、真实 schema 迁移或生产规模压力验收。
- 本轮进一步静态复核 `TradeCycleProjectionService` 与 `TradeCycleMapper.xml`：分页写入 staging generation；每页写入前 renew lease 并校验 dirtyVersion/token；完成时原子更新 active generation；查询和 count 通过 scope.active_projection_generation 过滤；清理旧代在 scope 行锁下分批执行，排除 active/build generation。
- 未发现足以支持修改业务代码的明确缺陷，本轮不扩大代码改动范围。
- 阶段六生产验收仍待真实生产结果，阶段进度不变。
- CI 链接：`https://github.com/dongsilong/AiQuant/actions/runs/47988805283`。


## 5DU. LIVE 财务成交 ID 默认值契约补强及 CI 验收（2026-12-08）

- 复核 LIVE schema startup guard 时发现，quant_financial_event.exchange_trade_id 原先仅校验 BIGINT、可 NULL、非 UNSIGNED，未校验迁移契约要求的 DEFAULT NULL。半迁移 schema 可能因此通过 LIVE 启动门禁。
- LiveSchemaContractMapper.xml 增加 column_default IS NULL 条件；LiveSchemaStartupGuardTest 增加字段默认值不符合契约时拒绝启动的负向测试。
- 提交：c70ffe30c463fdfd80f9ccc74e91c3ad5fe95c1b。
- CI Run 47994220124 SUCCESS；Java 25 + MySQL 8.4；Maven 648 tests，0 failures、0 errors、0 skipped，BUILD SUCCESS；KlineSlopeRateStrategyTest 33/33 通过。链接：https://github.com/dongsilong/AiQuant/actions/runs/47994220124
- 上一提交 2a4650009130701e3002142a852316bb503f674e 的 CI Run 47994182061 亦 SUCCESS；648 项测试。该提交是本次修复的中间状态，不替代最新提交验收。
- 本轮只修改 LIVE schema 元数据查询和负向测试；未修改业务交易逻辑、未执行生产 SQL/DDL/DML。CI 使用临时 MySQL 8.4，不代表生产验收。
- 阶段六 6F 实施/验收仍为 50%/45%；没有生产证据，不调整阶段六或 12 阶段总体进度。

### 本轮全部阶段进度

| 阶段 | 工作内容 | 实施进度 | 验收进度 | 状态 |
|---|---|---:|---:|---|
| 0 | 基线盘点 | 100% | 100% | 完成 |
| 1 | 分支与回归保护 | 100% | 100% | 完成 |
| 2 | 策略边界与最小契约 | 100% | 100% | 完成 |
| 3 | 统一开仓生命周期 | 100% | 100% | 完成 |
| 4 | 统一平仓生命周期 | 100% | 100% | 完成 |
| 5 | 保护单执行与管理 | 100% | 100% | 完成 |
| 6 | 订单、成交、账本和日志 | 85.5% | 81.5% | 生产审计、迁移和真实规模验收待完成 |
| 7 | 统一通知 | 0% | 0% | 未开始 |
| 8 | 公共恢复与策略恢复 | 0% | 0% | 未开始 |
| 9 | 后端策略隔离收口 | 0% | 0% | 未开始 |
| 10 | UI 适配 | 0% | 0% | 未开始 |
| 11 | 全量测试与上线验收 | 0% | 0% | 未开始 |

- 12 阶段等权整体实施：57.1%；整体验收：56.8%。
- 阶段六子阶段：6A 100/100，6B 100/100，6C 95/90，6D 98/89，6E 70/65，6F 50/45（实施/验收）。
- 下一步：继续对照 LIVE schema 启动门禁中其他迁移字段的精确类型、精度、NULL 和默认值约束；只修复能由迁移 DDL 证实的缺口。生产 A-J/A-C 审计和迁移验收前不启动阶段七至十一。
