package org.dromara.quant.config;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * LIVE must never start against a half-migrated quant database. The checks are read-only.
 * Schema presence is necessary, not sufficient: Binance integration drills remain mandatory.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 50)
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "quant.live", name = "enabled", havingValue = "true")
public class LiveSchemaStartupGuard implements ApplicationRunner {
    private static final Set<String> TABLES = Set.of("quant_credential", "quant_strategy", "quant_strategy_instance", "quant_strategy_position_state",
        "quant_strategy_runtime_lease", "quant_strategy_entry_guard", "quant_execution_record", "quant_open_capacity", "quant_order", "quant_position", "quant_protection_order",
        "quant_protection_target", "quant_trade", "quant_financial_event", "quant_financial_event_sync_cursor", "quant_trade_decision_log", "quant_live_dispatch_guard", "quant_order_dispatch_ticket", "quant_strategy_fill_allocation",
        "quant_strategy_fill_journal", "quant_strategy_fill_sync_cursor", "quant_live_account_settings_intent", "quant_position_sync_fence", "quant_live_user_stream_lease",
        "quant_strategy_order_intent", "quant_strategy_pre_dispatch_intent", "quant_live_recovery_case", "quant_live_recovery_audit",
        "quant_trade_cycle_scope", "quant_trade_cycle", "quant_trade_cycle_fill",
        "quant_risk_config", "quant_strategy_symbol", "quant_symbol", "quant_trade_history_collection_lease", "quant_trade_ledger_recovery");

    private static final Set<String> ORDER_BALANCE_SNAPSHOT_COLUMNS = Set.of(
        "leverage_snapshot|int|YES|<NULL>", "price_tick_size_snapshot|decimal(20,8)|YES|<NULL>",
        "post_fill_wallet_balance|decimal(20,8)|YES|<NULL>", "post_fill_balance_at|datetime|YES|<NULL>",
        "post_fill_balance_requested_at|datetime|YES|<NULL>");
    private static final Set<String> POSITION_CYCLE_KEY_COLUMNS = Set.of(
        "quant_strategy_pre_dispatch_intent|position_cycle_key|varchar(36)|YES|<NULL>",
        "quant_strategy_order_intent|position_cycle_key|varchar(36)|YES|<NULL>");

    private static final Set<String> CORE_DEPENDENCY_COLUMNS = Set.of(
        "quant_live_dispatch_guard|paired_dispatch_key|varchar(160)|YES|<NULL>",
        "quant_live_dispatch_guard|parallel_round_id|bigint|YES|<NULL>",
        "quant_live_dispatch_guard|active_hedge_leg|varchar(8)|YES|<NULL>",
        "quant_execution_record|close_trigger_mark_price|decimal(32,16)|YES|<NULL>",
        "quant_execution_record|close_trigger_at_epoch_ms|bigint|YES|<NULL>",
        "quant_execution_record|close_trigger_leverage|int|YES|<NULL>",
        "quant_execution_record|close_trigger_return_rate|decimal(38,16)|YES|<NULL>",
        "quant_execution_record|close_trigger_source|varchar(32)|YES|<NULL>",
        "quant_protection_order|close_position|tinyint(1)|YES|<NULL>",
        "quant_strategy_position_state|protection_recovery_revision|bigint|NO|0",
        "quant_risk_config|credential_id|bigint|NO|<NULL>",
        "quant_risk_config|max_open_positions|int|NO|1",
        "quant_strategy_symbol|strategy_id|bigint|NO|<NULL>",
        "quant_strategy_symbol|symbol_id|bigint|NO|<NULL>",
        "quant_symbol|symbol|varchar(32)|NO|<NULL>",
        "quant_symbol|price_tick_size|decimal(20,10)|NO|<NULL>",
        "quant_symbol|quantity_step|decimal(20,10)|NO|<NULL>",
        "quant_symbol|market_quantity_step|decimal(20,10)|NO|<NULL>",
        "quant_symbol|min_notional|decimal(20,10)|NO|<NULL>",
        "quant_trade_history_collection_lease|credential_id|bigint|NO|<NULL>",
        "quant_trade_history_collection_lease|symbol|varchar(32)|NO|<NULL>",
        "quant_trade_history_collection_lease|owner_token|varchar(36)|NO|",
        "quant_trade_history_collection_lease|lease_epoch|bigint|NO|0",
        "quant_trade_history_collection_lease|lease_until|datetime(6)|NO|<NULL>",
        "quant_trade_ledger_recovery|credential_id|bigint|NO|<NULL>",
        "quant_trade_ledger_recovery|status|varchar(16)|NO|READY",
        "quant_trade_ledger_recovery|lease_until|datetime(3)|NO|<NULL>",
        "quant_trade_ledger_recovery|updated_at|datetime(3)|NO|<NULL>",
        "quant_live_user_stream_lease|credential_id|bigint|NO|<NULL>",
        "quant_live_user_stream_lease|owner_token|varchar(96)|NO|<NULL>",
        "quant_live_user_stream_lease|lease_epoch|bigint|NO|1",
        "quant_live_user_stream_lease|lease_until|datetime(6)|NO|<NULL>");
    private static final Set<String> CORE_DEPENDENCY_INDEXES = Set.of(
        "quant_risk_config|uk_quant_risk_credential|0|credential_id|BTREE|YES|0",
        "quant_strategy_symbol|uk_quant_strategy_symbol|0|strategy_id,symbol_id|BTREE|YES|0",
        "quant_symbol|uk_quant_symbol|0|symbol|BTREE|YES|0",
        "quant_trade_history_collection_lease|PRIMARY|0|credential_id,symbol|BTREE|YES|0",
        "quant_trade_history_collection_lease|idx_quant_trade_history_collection_lease_until|1|lease_until|BTREE|YES|0",
        "quant_trade_ledger_recovery|PRIMARY|0|credential_id|BTREE|YES|0",
        "quant_trade_ledger_recovery|idx_quant_trade_ledger_recovery_lease|1|status,lease_until|BTREE|YES|0",
        "quant_live_user_stream_lease|PRIMARY|0|credential_id|BTREE|YES|0");

    private static final Set<String> UNIQUE = Set.of("quant_strategy_runtime_lease|credential_id,symbol,lease_type,scope_strategy_id|0", "quant_strategy_entry_guard|credential_id,symbol,kline_open_time|0",
        "quant_execution_record|credential_id,idempotency_key|0", "quant_open_capacity|credential_id,idempotency_key|0", "quant_strategy_position_state|instance_id,leg_key|0",
        "quant_protection_target|target_key|0", "quant_live_dispatch_guard|credential_id,symbol|0", "quant_order_dispatch_ticket|credential_id,idempotency_key|0",
        "quant_strategy_fill_allocation|credential_id,symbol,exchange_trade_id|0", "quant_strategy_fill_journal|credential_id,symbol,exchange_trade_id|0",
        "quant_strategy_fill_sync_cursor|credential_id,symbol|0", "quant_financial_event|credential_id,event_identity_key|0", "quant_financial_event_sync_cursor|credential_id|0",
        "quant_trade|credential_id,symbol,exchange_trade_id|0", "quant_live_recovery_case|credential_id,symbol,active_case_key|0",
        "quant_live_account_settings_intent|credential_id,symbol|0", "quant_strategy_order_intent|credential_id,symbol,client_order_id|0",
        "quant_strategy_pre_dispatch_intent|credential_id,idempotency_key|0", "quant_position_sync_fence|credential_id|0",
        "quant_risk_config|credential_id|0", "quant_strategy_symbol|strategy_id,symbol_id|0", "quant_symbol|symbol|0",
        "quant_trade_history_collection_lease|credential_id,symbol|0", "quant_trade_ledger_recovery|credential_id|0");

    private static final Set<String> TRADE_CYCLE_GENERATION_COLUMNS = Set.of(
        "quant_trade_cycle_scope|active_projection_generation|bigint|NO|0",
        "quant_trade_cycle_scope|next_projection_generation|bigint|NO|1",
        "quant_trade_cycle_scope|build_generation|bigint|YES|<NULL>",
        "quant_trade_cycle_scope|build_dirty_version|bigint|YES|<NULL>",
        "quant_trade_cycle_scope|build_token|varchar(64)|YES|<NULL>",
        "quant_trade_cycle_scope|build_lease_until|datetime(3)|YES|<NULL>",
        "quant_trade_cycle|projection_generation|bigint|NO|0",
        "quant_trade_cycle_fill|projection_generation|bigint|NO|0");

    private static final Set<String> TRADE_CYCLE_GENERATION_INDEXES = Set.of(
        "quant_trade_cycle|uk_quant_trade_cycle_generation_key|0|credential_id,symbol,projection_generation,cycle_key|BTREE|YES|0",
        "quant_trade_cycle|idx_quant_trade_cycle_active_opened|1|credential_id,symbol,projection_generation,opened_at,id|BTREE|YES|0",
        "quant_trade_cycle|idx_quant_trade_cycle_active_status|1|credential_id,symbol,projection_generation,status,opened_at,id|BTREE|YES|0",
        "quant_trade_cycle_fill|uk_quant_trade_cycle_fill_generation|0|credential_id,symbol,projection_generation,exchange_trade_id,allocation_seq|BTREE|YES|0",
        "quant_trade_cycle_fill|idx_quant_trade_cycle_fill_generation_cycle|1|cycle_id,projection_generation,fill_role,trade_time,id|BTREE|YES|0");

    private final LiveSchemaContractMapper mapper;

    /**
     * 应用启动时验证 LIVE 运行所需的数据库结构。
     */
    @Override
    public void run(ApplicationArguments args) {
        verify();
    }

    void verify() {
        List<String> actualTables = mapper.innodbTables();
        List<String> actualUnique = mapper.uniqueContracts();
        List<String> leaseEpoch = mapper.leaseEpochColumns();
        List<String> entryGuardColumns = mapper.entryGuardColumns();
        List<String> protectionOwnerColumns = mapper.protectionOwnerColumns();
        List<String> positionReturnRateColumns = mapper.positionReturnRateColumns();
        List<String> orderBalanceSnapshotColumns = mapper.orderBalanceSnapshotColumns();
        List<String> positionCycleKeyColumns = mapper.positionCycleKeyColumns();
        List<String> financialEventTradeIdColumns = mapper.financialEventTradeIdColumns();
        List<String> financialEventTradeIdIndexes = mapper.financialEventTradeIdIndexes();
        List<String> tradeCycleGenerationColumns = mapper.tradeCycleGenerationColumns();
        List<String> tradeCycleGenerationIndexes = mapper.tradeCycleGenerationIndexes();
        List<String> coreDependencyColumns = mapper.coreDependencyColumns();
        List<String> coreDependencyIndexes = mapper.coreDependencyIndexes();
        if (actualTables == null || actualUnique == null || leaseEpoch == null || entryGuardColumns == null
            || protectionOwnerColumns == null || positionReturnRateColumns == null || orderBalanceSnapshotColumns == null || positionCycleKeyColumns == null
            || financialEventTradeIdColumns == null || financialEventTradeIdIndexes == null
            || tradeCycleGenerationColumns == null || tradeCycleGenerationIndexes == null
            || coreDependencyColumns == null || coreDependencyIndexes == null) {
            throw new IllegalStateException("无法获取 LIVE 数据库元数据，拒绝启用实盘交易");
        }
        var missingTables = new java.util.TreeSet<>(TABLES);
        missingTables.removeAll(actualTables);
        var missingUnique = new java.util.TreeSet<>(UNIQUE);
        missingUnique.removeAll(actualUnique);
        boolean missingEpoch = !leaseEpoch.contains("quant_strategy_runtime_lease|lease_epoch|bigint|NO|1");
        boolean missingEntryGuardType = !entryGuardColumns.contains("quant_strategy_entry_guard|guard_type|varchar(16)|NO|ENTRY");
        boolean missingProtectionOwner = !protectionOwnerColumns.containsAll(List.of(
            "strategy_id|bigint|YES|<NULL>", "strategy_instance_id|bigint|YES|<NULL>"));
        boolean missingPositionReturnRate = !positionReturnRateColumns.contains("maximum_return_rate|decimal(32,16)|YES|<NULL>");
        var missingOrderBalanceSnapshotColumns = new java.util.TreeSet<>(ORDER_BALANCE_SNAPSHOT_COLUMNS);
        missingOrderBalanceSnapshotColumns.removeAll(orderBalanceSnapshotColumns);
        var missingPositionCycleKeyColumns = new java.util.TreeSet<>(POSITION_CYCLE_KEY_COLUMNS);
        missingPositionCycleKeyColumns.removeAll(positionCycleKeyColumns);
        boolean missingFinancialEventTradeId = !financialEventTradeIdColumns.contains("quant_financial_event|exchange_trade_id");
        boolean missingFinancialEventTradeIndex = !financialEventTradeIdIndexes.contains(
            "quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|YES|0");
        var missingTradeCycleGenerationColumns = new java.util.TreeSet<>(TRADE_CYCLE_GENERATION_COLUMNS);
        missingTradeCycleGenerationColumns.removeAll(tradeCycleGenerationColumns);
        var missingTradeCycleGenerationIndexes = new java.util.TreeSet<>(TRADE_CYCLE_GENERATION_INDEXES);
        missingTradeCycleGenerationIndexes.removeAll(tradeCycleGenerationIndexes);
        var missingCoreDependencyColumns = new java.util.TreeSet<>(CORE_DEPENDENCY_COLUMNS);
        missingCoreDependencyColumns.removeAll(coreDependencyColumns);
        var missingCoreDependencyIndexes = new java.util.TreeSet<>(CORE_DEPENDENCY_INDEXES);
        missingCoreDependencyIndexes.removeAll(coreDependencyIndexes);
        boolean missingTradeCycleGenerationColumnContract = !missingTradeCycleGenerationColumns.isEmpty();
        boolean missingTradeCycleGenerationIndexContract = !missingTradeCycleGenerationIndexes.isEmpty();
        if (!missingTables.isEmpty() || !missingUnique.isEmpty() || missingEpoch || missingEntryGuardType || missingProtectionOwner
            || missingPositionReturnRate || !missingOrderBalanceSnapshotColumns.isEmpty() || !missingPositionCycleKeyColumns.isEmpty()
            || missingFinancialEventTradeId || missingFinancialEventTradeIndex
            || missingTradeCycleGenerationColumnContract || missingTradeCycleGenerationIndexContract
            || !missingCoreDependencyColumns.isEmpty() || !missingCoreDependencyIndexes.isEmpty()) {
            List<String> requiredMigrations = new java.util.ArrayList<>();
            if (missingTables.contains("quant_strategy_fill_journal") || missingTables.contains("quant_strategy_fill_sync_cursor")
                || missingUnique.contains("quant_strategy_fill_journal|credential_id,symbol,exchange_trade_id|0")
                || missingUnique.contains("quant_strategy_fill_sync_cursor|credential_id,symbol|0")) {
                requiredMigrations.add("script/sql/quant/V20261025_01__strategy_fill_journal.sql");
            }
            if (missingTables.contains("quant_strategy_order_intent") || missingUnique.contains("quant_strategy_order_intent|credential_id,symbol,client_order_id|0")) {
                requiredMigrations.add("script/sql/quant/V20261014_09__strategy_order_intent.sql");
            }
            if (missingTables.contains("quant_strategy_pre_dispatch_intent") || missingUnique.contains("quant_strategy_pre_dispatch_intent|credential_id,idempotency_key|0")) {
                requiredMigrations.add("script/sql/quant/V20261014_10__pre_dispatch_strategy_intent.sql");
            }
            if (missingTables.contains("quant_position_sync_fence") || missingUnique.contains("quant_position_sync_fence|credential_id|0")) {
                requiredMigrations.add("script/sql/quant/V20261014_12__position_sync_fence.sql");
            }
            if (missingTables.contains("quant_financial_event_sync_cursor") || missingUnique.contains("quant_financial_event_sync_cursor|credential_id|0")) {
                requiredMigrations.add("script/sql/quant/V20261025_02__financial_event_sync_cursor.sql");
            }
            if (missingTables.contains("quant_financial_event") || missingUnique.contains("quant_financial_event|credential_id,event_identity_key|0")) {
                requiredMigrations.add("script/sql/quant/V20261026_01__financial_event_identity_key.sql");
            }
            if (missingFinancialEventTradeId || missingFinancialEventTradeIndex) {
                requiredMigrations.add("script/sql/quant/V20261208_01__financial_event_exchange_trade_id.sql");
            }
            if (missingTradeCycleGenerationColumnContract || missingTradeCycleGenerationIndexContract) {
                requiredMigrations.add("script/sql/quant/V20261207_02__trade_cycle_projection_generation.sql");
            }
            if (missingTables.contains("quant_trade_history_collection_lease")) {
                requiredMigrations.add("script/sql/quant/V20261118_01__quant_trade_history_collection_lease.sql");
            }
            if (missingTables.contains("quant_trade_ledger_recovery")) {
                requiredMigrations.add("script/sql/quant/V20261113_01__quant_trade_ledger_recovery.sql");
            }
            if (missingUnique.contains("quant_trade|credential_id,symbol,exchange_trade_id|0")) {
                requiredMigrations.add("script/sql/quant/V20261208_02__quant_trade_symbol_scoped_identity.sql");
            }
            if (missingCoreDependencyIndexes.contains(
                "quant_trade_history_collection_lease|idx_quant_trade_history_collection_lease_until|1|lease_until|BTREE|YES")) {
                requiredMigrations.add("script/sql/quant/V20261118_01__quant_trade_history_collection_lease.sql");
            }
            if (missingCoreDependencyIndexes.contains(
                "quant_trade_ledger_recovery|idx_quant_trade_ledger_recovery_lease|1|status,lease_until|BTREE|YES")) {
                requiredMigrations.add("script/sql/quant/V20261113_01__quant_trade_ledger_recovery.sql");
            }
            if (missingTables.contains("quant_live_recovery_case") || missingTables.contains("quant_live_recovery_audit")
                || missingUnique.contains("quant_live_recovery_case|credential_id,symbol,active_case_key|0")) {
                requiredMigrations.add("script/sql/quant/V20261014_05__recovery_case_audit.sql");
            }
            if (missingEntryGuardType) {
                requiredMigrations.add("script/sql/quant/V20261016_01__close_candle_entry_guard.sql");
            }
            if (missingProtectionOwner) {
                requiredMigrations.add("script/sql/quant/V20261020_01__protection_strategy_owner.sql");
            }
            if (missingPositionReturnRate) {
                requiredMigrations.add("script/sql/quant/V20261021_01__strategy_position_maximum_return_rate.sql");
            }
            if (!missingOrderBalanceSnapshotColumns.isEmpty()) {
                requiredMigrations.add("script/sql/quant/V20261027_02__quant_order_balance_snapshot.sql");
            }
            if (!missingPositionCycleKeyColumns.isEmpty()) {
                requiredMigrations.add("script/sql/quant/V20261103_01__trade_history_position_cycle_key.sql");
            }
            if (missingCoreDependencyColumns.contains("quant_strategy_position_state|protection_recovery_revision|bigint|NO|0")) {
                requiredMigrations.add("script/sql/quant/V20261225_01__protection_recovery_revision.sql");
            }
            String migrationHint = requiredMigrations.isEmpty()
                ? "apply the migrations corresponding to the missing schema contracts"
                : "apply required migration(s): " + String.join(", ", requiredMigrations);
            throw new IllegalStateException("LIVE 数据库结构预检查未通过，缺少 InnoDB 表：" + missingTables + ", missing unique-index contracts=" + missingUnique
                + ", leaseEpochMissing=" + missingEpoch + ", entryGuardTypeMissing=" + missingEntryGuardType
                + ", protectionOwnerMissing=" + missingProtectionOwner
                + ", missingOrderBalanceSnapshotColumns=" + missingOrderBalanceSnapshotColumns
                + ", missingPositionCycleKeyColumns=" + missingPositionCycleKeyColumns
                + ", financialEventTradeIdMissing=" + missingFinancialEventTradeId
                + ", financialEventTradeIdIndexMissing=" + missingFinancialEventTradeIndex
                + ", tradeCycleGenerationColumnsMissing=" + missingTradeCycleGenerationColumnContract
                + ", tradeCycleGenerationIndexesMissing=" + missingTradeCycleGenerationIndexContract
                + ", missingTradeCycleGenerationColumns=" + missingTradeCycleGenerationColumns
                + ", missingTradeCycleGenerationIndexes=" + missingTradeCycleGenerationIndexes
                + ", coreDependencyColumnsMissing=" + !missingCoreDependencyColumns.isEmpty()
                + ", coreDependencyIndexesMissing=" + !missingCoreDependencyIndexes.isEmpty()
                + ", missingCoreDependencyColumns=" + missingCoreDependencyColumns
                + ", missingCoreDependencyIndexes=" + missingCoreDependencyIndexes
                + ". On the application's configured MySQL database, " + migrationHint + ", then restart; LIVE schema preflight does not auto-create trading tables.");
        }
    }
}
