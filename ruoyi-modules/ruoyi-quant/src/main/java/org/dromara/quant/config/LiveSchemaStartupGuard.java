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
        "quant_strategy_fill_journal", "quant_trade_history_collection_lease", "quant_strategy_hedge_round", "quant_strategy_symbol", "quant_symbol", "quant_live_account_settings_intent", "quant_position_sync_fence", "quant_live_user_stream_lease",
        "quant_strategy_order_intent", "quant_strategy_pre_dispatch_intent", "quant_live_recovery_case", "quant_live_recovery_audit");

    private static final Set<String> DISPATCH_COLUMNS = Set.of(
        "quant_live_dispatch_guard|credential_id|bigint|NO||", "quant_live_dispatch_guard|symbol|varchar|NO|32|",
        "quant_live_dispatch_guard|active_dispatch_key|varchar|YES|160|",
        "quant_live_dispatch_guard|cleanup_owner_token|varchar|YES|36|",
        "quant_live_dispatch_guard|cleanup_lease_until|datetime|YES||",
 "quant_live_dispatch_guard|updated_at|datetime|NO||",
        "quant_order_dispatch_ticket|id|bigint|NO||auto_increment", "quant_order_dispatch_ticket|credential_id|bigint|NO||",
        "quant_order_dispatch_ticket|symbol|varchar|NO|32|", "quant_order_dispatch_ticket|idempotency_key|varchar|NO|160|",
        "quant_order_dispatch_ticket|operation_type|varchar|NO|16|", "quant_order_dispatch_ticket|client_order_id|varchar|NO|80|",
        "quant_order_dispatch_ticket|strategy_instance_id|bigint|YES||", "quant_order_dispatch_ticket|lease_epoch|bigint|YES||",
        "quant_order_dispatch_ticket|dispatch_status|varchar|NO|32|", "quant_order_dispatch_ticket|exchange_order_id|bigint|YES||",
        "quant_order_dispatch_ticket|created_at|datetime|NO||", "quant_order_dispatch_ticket|updated_at|datetime|NO||");
    private static final Set<String> DISPATCH_PRIMARY_KEYS = Set.of(
        "quant_live_dispatch_guard|credential_id,symbol", "quant_order_dispatch_ticket|id");

    private static final Set<String> ORDER_BALANCE_SNAPSHOT_COLUMNS = Set.of("leverage_snapshot", "price_tick_size_snapshot",
        "post_fill_wallet_balance", "post_fill_balance_at", "post_fill_balance_requested_at");
    private static final Set<String> POSITION_CYCLE_KEY_COLUMNS = Set.of(
        "quant_strategy_pre_dispatch_intent|position_cycle_key", "quant_strategy_order_intent|position_cycle_key");
    private static final Set<String> FILL_COLLECTION_WATERMARK_COLUMNS = Set.of("last_complete_to", "cursor_updated_at");
    private static final Set<String> STRATEGY_INSTANCE_CREATION_COLUMNS = Set.of("created_at", "fill_projection_verified_through");
    private static final Set<String> STRATEGY_FILL_PROJECTION_COLUMNS = Set.of(
        "fill_projection_trade_time|datetime|YES||3", "fill_projection_trade_id|bigint|YES||",
        "fill_projection_status|varchar|NO|16|");
    private static final Set<String> RUNTIME_LEASE_DEPENDENCY_COLUMNS = Set.of(
        "quant_strategy_position_state|position_id", "quant_strategy_position_state|status",
        "quant_strategy_position_state|position_qty", "quant_strategy_position_state|pending_action",
        "quant_strategy_position_state|recovery_required", "quant_strategy_position_state|unsafe_recovery",
        "quant_strategy_position_state|leg_key",
        "quant_order|strategy_instance_id", "quant_order|status", "quant_order|executed_quantity",
        "quant_order|exchange_created_at", "quant_order|fill_history_verified_at",
        "quant_order|fill_history_verified_quantity", "quant_order|fill_history_verified_trade_count",
        "quant_strategy_instance|strategy_id", "quant_strategy_instance|strategy_symbol_id",
        "quant_strategy_instance|fill_projection_status",
        "quant_strategy_symbol|id", "quant_strategy_symbol|symbol_id", "quant_symbol|id", "quant_symbol|symbol",
        "quant_credential|del_flag", "quant_credential|credential_runtime_version", "quant_credential|run_mode",
        "quant_execution_record|strategy_instance_id", "quant_execution_record|execution_status",
        "quant_execution_record|exchange_order_status", "quant_execution_record|exchange_order_id",
        "quant_strategy_fill_journal|exchange_order_id", "quant_strategy_fill_journal|attribution_status",
        "quant_strategy_fill_journal|exchange_trade_id", "quant_strategy_fill_journal|quantity",
        "quant_strategy_fill_allocation|exchange_order_id", "quant_strategy_fill_allocation|exchange_trade_id",
        "quant_strategy_fill_allocation|allocated_qty",
        "quant_strategy_hedge_round|instance_id", "quant_strategy_hedge_round|credential_id",
        "quant_strategy_hedge_round|symbol", "quant_strategy_hedge_round|status",
        "quant_strategy_hedge_round|reference_price", "quant_strategy_hedge_round|signal_event_time",
        "quant_strategy_hedge_round|reference_open_price", "quant_strategy_hedge_round|hedge_round_key",
        "quant_strategy_hedge_round|entry_kline_open_time", "quant_strategy_hedge_round|active_scope_key");
    private static final Set<String> EXECUTION_RUN_MODE_COLUMNS = Set.of("run_mode");

    private static final Set<String> UNIQUE = Set.of("quant_strategy_runtime_lease|credential_id,symbol,lease_type,scope_strategy_id", "quant_strategy_entry_guard|credential_id,symbol,kline_open_time",
        "quant_execution_record|credential_id,idempotency_key", "quant_open_capacity|credential_id,idempotency_key", "quant_strategy_position_state|instance_id,leg_key",
        "quant_protection_target|target_key", "quant_live_dispatch_guard|credential_id,symbol", "quant_order_dispatch_ticket|credential_id,idempotency_key",
        "quant_strategy_fill_allocation|credential_id,symbol,exchange_trade_id", "quant_strategy_fill_journal|credential_id,symbol,exchange_trade_id",
        "quant_trade_history_collection_lease|credential_id,symbol", "quant_financial_event|credential_id,event_identity_key", "quant_financial_event_sync_cursor|credential_id",
        "quant_live_recovery_case|credential_id,symbol,active_case_key",
        "quant_strategy_hedge_round|hedge_round_key",
        "quant_strategy_hedge_round|instance_id,symbol,entry_kline_open_time",
        "quant_strategy_hedge_round|active_scope_key",
        "quant_live_account_settings_intent|credential_id,symbol", "quant_strategy_order_intent|credential_id,symbol,client_order_id",
        "quant_strategy_pre_dispatch_intent|credential_id,idempotency_key", "quant_position_sync_fence|credential_id");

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
        List<String> actualPrimary = mapper.primaryContracts();
        List<String> dispatchColumns = mapper.dispatchColumns();
        List<String> leaseEpoch = mapper.leaseEpochColumns();
        List<String> entryGuardColumns = mapper.entryGuardColumns();
        List<String> protectionOwnerColumns = mapper.protectionOwnerColumns();
        List<String> positionReturnRateColumns = mapper.positionReturnRateColumns();
        List<String> orderBalanceSnapshotColumns = mapper.orderBalanceSnapshotColumns();
        List<String> positionCycleKeyColumns = mapper.positionCycleKeyColumns();
        List<String> fillCollectionWatermarkColumns = mapper.fillCollectionWatermarkColumns();
        List<String> strategyInstanceCreationColumns = mapper.strategyInstanceCreationColumns();
        List<String> strategyFillProjectionColumns = mapper.strategyFillProjectionColumns();
        List<String> runtimeLeaseDependencyColumns = mapper.runtimeLeaseDependencyColumns();
        List<String> executionRunModeColumns = mapper.executionRunModeColumns();
        List<String> hedgeRoundLegStatusColumns = mapper.hedgeRoundLegStatusColumns();
        if (actualTables == null || actualUnique == null || actualPrimary == null || dispatchColumns == null
            || leaseEpoch == null || entryGuardColumns == null
            || positionReturnRateColumns == null || orderBalanceSnapshotColumns == null || positionCycleKeyColumns == null
            || fillCollectionWatermarkColumns == null || strategyInstanceCreationColumns == null
            || strategyFillProjectionColumns == null || runtimeLeaseDependencyColumns == null
            || executionRunModeColumns == null || hedgeRoundLegStatusColumns == null) {
            throw new IllegalStateException("无法获取 LIVE 数据库元数据，拒绝启用实盘交易");
        }
        var missingTables = new java.util.TreeSet<>(TABLES);
        missingTables.removeAll(actualTables);
        var missingUnique = new java.util.TreeSet<>(UNIQUE);
        missingUnique.removeAll(actualUnique);
        var missingDispatchPrimaryKeys = new java.util.TreeSet<>(DISPATCH_PRIMARY_KEYS);
        missingDispatchPrimaryKeys.removeAll(actualPrimary);
        var missingDispatchColumns = new java.util.TreeSet<>(DISPATCH_COLUMNS);
        missingDispatchColumns.removeAll(dispatchColumns);
        boolean missingEpoch = !leaseEpoch.contains("quant_strategy_runtime_lease|lease_epoch");
        boolean missingEntryGuardType = !entryGuardColumns.contains("quant_strategy_entry_guard|guard_type");
        boolean missingProtectionOwner = protectionOwnerColumns == null || !protectionOwnerColumns.containsAll(List.of("strategy_id", "strategy_instance_id"));
        boolean missingPositionReturnRate = !positionReturnRateColumns.contains("maximum_return_rate");
        var missingOrderBalanceSnapshotColumns = new java.util.TreeSet<>(ORDER_BALANCE_SNAPSHOT_COLUMNS);
        missingOrderBalanceSnapshotColumns.removeAll(orderBalanceSnapshotColumns);
        var missingPositionCycleKeyColumns = new java.util.TreeSet<>(POSITION_CYCLE_KEY_COLUMNS);
        missingPositionCycleKeyColumns.removeAll(positionCycleKeyColumns);
        var missingFillCollectionWatermarkColumns = new java.util.TreeSet<>(FILL_COLLECTION_WATERMARK_COLUMNS);
        missingFillCollectionWatermarkColumns.removeAll(fillCollectionWatermarkColumns);
        var missingStrategyInstanceCreationColumns = new java.util.TreeSet<>(STRATEGY_INSTANCE_CREATION_COLUMNS);
        missingStrategyInstanceCreationColumns.removeAll(strategyInstanceCreationColumns);
        var missingStrategyFillProjectionColumns = new java.util.TreeSet<>(STRATEGY_FILL_PROJECTION_COLUMNS);
        missingStrategyFillProjectionColumns.removeAll(strategyFillProjectionColumns);
        var missingRuntimeLeaseDependencyColumns = new java.util.TreeSet<>(RUNTIME_LEASE_DEPENDENCY_COLUMNS);
        missingRuntimeLeaseDependencyColumns.removeAll(runtimeLeaseDependencyColumns);
        var missingExecutionRunModeColumns = new java.util.TreeSet<>(EXECUTION_RUN_MODE_COLUMNS);
        missingExecutionRunModeColumns.removeAll(executionRunModeColumns);
        var missingHedgeRoundLegStatusColumns = new java.util.TreeSet<>(Set.of("long_leg_status", "short_leg_status"));
        missingHedgeRoundLegStatusColumns.removeAll(hedgeRoundLegStatusColumns);
        if (!missingTables.isEmpty() || !missingUnique.isEmpty() || !missingDispatchPrimaryKeys.isEmpty()
            || !missingDispatchColumns.isEmpty() || missingEpoch || missingEntryGuardType || missingProtectionOwner
            || missingPositionReturnRate || !missingOrderBalanceSnapshotColumns.isEmpty() || !missingPositionCycleKeyColumns.isEmpty()
            || !missingFillCollectionWatermarkColumns.isEmpty() || !missingStrategyInstanceCreationColumns.isEmpty()
            || !missingStrategyFillProjectionColumns.isEmpty() || !missingRuntimeLeaseDependencyColumns.isEmpty()
            || !missingExecutionRunModeColumns.isEmpty() || !missingHedgeRoundLegStatusColumns.isEmpty()) {
            List<String> requiredMigrations = new java.util.ArrayList<>();
            if (missingUnique.contains("quant_strategy_runtime_lease|credential_id,symbol,lease_type,scope_strategy_id")) {
                requiredMigrations.add("script/sql/quant/V20261202_03__strategy_runtime_lease_scope.sql");
            }
            if (missingUnique.contains("quant_strategy_position_state|instance_id,leg_key")) {
                requiredMigrations.add("script/sql/quant/V20261125_01__dual_hedge_position_state.sql");
            }
            if (missingTables.contains("quant_strategy_hedge_round")
                || missingUnique.contains("quant_strategy_hedge_round|hedge_round_key")
                || missingUnique.contains("quant_strategy_hedge_round|instance_id,symbol,entry_kline_open_time")
                || missingUnique.contains("quant_strategy_hedge_round|active_scope_key")
                || missingRuntimeLeaseDependencyColumns.contains("quant_strategy_hedge_round|hedge_round_key")
                || missingRuntimeLeaseDependencyColumns.contains("quant_strategy_hedge_round|entry_kline_open_time")
                || missingRuntimeLeaseDependencyColumns.contains("quant_strategy_hedge_round|active_scope_key")) {
                requiredMigrations.add("script/sql/quant/V20261125_02__dual_hedge_round.sql");
            }
            if (missingTables.contains("quant_strategy_fill_journal")
                || missingUnique.contains("quant_strategy_fill_journal|credential_id,symbol,exchange_trade_id")) {
                requiredMigrations.add("script/sql/quant/V20261025_01__strategy_fill_journal.sql");
            }
            if (missingTables.contains("quant_trade_history_collection_lease")
                || missingUnique.contains("quant_trade_history_collection_lease|credential_id,symbol")) {
                requiredMigrations.add("script/sql/quant/V20261118_01__quant_trade_history_collection_lease.sql");
            }
            if (!missingFillCollectionWatermarkColumns.isEmpty()) {
                requiredMigrations.add("script/sql/quant/V20261130_02__trade_history_collection_watermark.sql");
            }
            if (!missingStrategyInstanceCreationColumns.isEmpty()) {
                requiredMigrations.add("script/sql/quant/V20261201_01__strategy_instance_created_at.sql");
                requiredMigrations.add("script/sql/quant/V20261201_02__strategy_instance_fill_projection_verified_through.sql");
            }
            if (!missingStrategyFillProjectionColumns.isEmpty()
                || missingRuntimeLeaseDependencyColumns.contains("quant_strategy_instance|fill_projection_status")) {
                requiredMigrations.add("script/sql/quant/V20261129_01__strategy_instance_fill_projection_cursor.sql");
            }
            if (missingRuntimeLeaseDependencyColumns.contains("quant_order|exchange_created_at")) {
                requiredMigrations.add("script/sql/quant/V20261116_01__credential_effective_time.sql");
            }
            if (missingRuntimeLeaseDependencyColumns.contains("quant_order|fill_history_verified_at")
                || missingRuntimeLeaseDependencyColumns.contains("quant_order|fill_history_verified_quantity")
                || missingRuntimeLeaseDependencyColumns.contains("quant_order|fill_history_verified_trade_count")) {
                requiredMigrations.add("script/sql/quant/V20261202_07__order_fill_history_verification.sql");
            }
            if (missingRuntimeLeaseDependencyColumns.contains("quant_credential|credential_runtime_version")) {
                requiredMigrations.add("script/sql/quant/V20261117_01__credential_runtime_version.sql");
            }
            if (missingRuntimeLeaseDependencyColumns.contains("quant_strategy_position_state|leg_key")) {
                requiredMigrations.add("script/sql/quant/V20261125_01__dual_hedge_position_state.sql");
            }
            if (!missingExecutionRunModeColumns.isEmpty()) {
                requiredMigrations.add("script/sql/quant/V20261204_01__execution_record_run_mode.sql");
            }
            if (missingRuntimeLeaseDependencyColumns.contains("quant_strategy_hedge_round|reference_price")
                || missingRuntimeLeaseDependencyColumns.contains("quant_strategy_hedge_round|signal_event_time")) {
                requiredMigrations.add("script/sql/quant/V20261125_03__dual_hedge_signal_execution_snapshot.sql");
            }
            if (missingRuntimeLeaseDependencyColumns.contains("quant_strategy_hedge_round|reference_open_price")) {
                requiredMigrations.add("script/sql/quant/V20261202_09__dual_hedge_reference_open_price.sql");
            }
            if (!missingHedgeRoundLegStatusColumns.isEmpty()) {
                requiredMigrations.add("script/sql/quant/V20261203_01__dual_hedge_leg_status_length.sql");
            }
            if (missingDispatchColumns.contains("quant_live_dispatch_guard|cleanup_owner_token|varchar|YES|36|")
                || missingDispatchColumns.contains("quant_live_dispatch_guard|cleanup_lease_until|datetime|YES||")) {
                requiredMigrations.add("script/sql/quant/V20261204_02__entry_protection_cleanup_gate.sql");
            }
            if (missingTables.contains("quant_strategy_order_intent") || missingUnique.contains("quant_strategy_order_intent|credential_id,symbol,client_order_id")) {
                requiredMigrations.add("script/sql/quant/V20261014_09__strategy_order_intent.sql");
            }
            if (missingTables.contains("quant_strategy_pre_dispatch_intent") || missingUnique.contains("quant_strategy_pre_dispatch_intent|credential_id,idempotency_key")) {
                requiredMigrations.add("script/sql/quant/V20261014_10__pre_dispatch_strategy_intent.sql");
            }
            if (missingTables.contains("quant_position_sync_fence") || missingUnique.contains("quant_position_sync_fence|credential_id")) {
                requiredMigrations.add("script/sql/quant/V20261014_12__position_sync_fence.sql");
            }
            if (missingTables.contains("quant_financial_event_sync_cursor") || missingUnique.contains("quant_financial_event_sync_cursor|credential_id")) {
                requiredMigrations.add("script/sql/quant/V20261025_02__financial_event_sync_cursor.sql");
            }
            if (missingTables.contains("quant_financial_event") || missingUnique.contains("quant_financial_event|credential_id,event_identity_key")) {
                requiredMigrations.add("script/sql/quant/V20261026_01__financial_event_identity_key.sql");
            }
            if (missingTables.contains("quant_live_recovery_case") || missingTables.contains("quant_live_recovery_audit")
                || missingUnique.contains("quant_live_recovery_case|credential_id,symbol,active_case_key")) {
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
            String migrationHint = requiredMigrations.isEmpty()
                ? "apply the migrations corresponding to the missing schema contracts"
                : "apply required migration(s): " + String.join(", ", requiredMigrations);
            throw new IllegalStateException("LIVE 数据库结构预检查未通过，缺少 InnoDB 表：" + missingTables + ", missing unique-index contracts=" + missingUnique
                + ", missingDispatchPrimaryKeys=" + missingDispatchPrimaryKeys
                + ", missingDispatchColumns=" + missingDispatchColumns
                + ", leaseEpochMissing=" + missingEpoch + ", entryGuardTypeMissing=" + missingEntryGuardType
                + ", missingOrderBalanceSnapshotColumns=" + missingOrderBalanceSnapshotColumns
                + ", missingPositionCycleKeyColumns=" + missingPositionCycleKeyColumns
                + ", missingFillCollectionWatermarkColumns=" + missingFillCollectionWatermarkColumns
                + ", missingStrategyInstanceCreationColumns=" + missingStrategyInstanceCreationColumns
                + ", missingStrategyFillProjectionColumns=" + missingStrategyFillProjectionColumns
                + ", missingRuntimeLeaseDependencyColumns=" + missingRuntimeLeaseDependencyColumns
                + ", missingExecutionRunModeColumns=" + missingExecutionRunModeColumns
                + ", missingHedgeRoundLegStatusColumns=" + missingHedgeRoundLegStatusColumns
                + ". On the application's configured MySQL database, " + migrationHint + ", then restart; LIVE schema preflight does not auto-create trading tables.");
        }
    }
}
