function content(value) {
    const iterate =
      typeof value === "string" ? undefined : value?.[iteratorKey];
    if (typeof iterate !== "function") {
      return emitBlock(value);
    }

    // Reuse the method from a potentially stateful getter, with its original
    // receiver. The for-of loop closes the iterator if the host rejects a block.
    const blocks = { [iteratorKey]: () => apply(iterate, value, []) };
    for (const block of blocks) {
      emitBlock(block);
    }
  }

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
