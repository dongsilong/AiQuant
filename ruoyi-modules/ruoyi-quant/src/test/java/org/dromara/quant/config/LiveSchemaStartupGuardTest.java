package org.dromara.quant.config;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Tag("dev")
class LiveSchemaStartupGuardTest {
    @Test
    void refusesStartupWhenARequiredTradingTableOrUniqueIndexIsMissing() {
        var mapper = mock(LiveSchemaContractMapper.class);
        var guard = new LiveSchemaStartupGuard(mapper);
        when(mapper.innodbTables()).thenReturn(List.of("quant_credential"));
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.primaryContracts()).thenReturn(List.of());
        when(mapper.dispatchColumns()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of());
        when(mapper.entryGuardColumns()).thenReturn(List.of("quant_strategy_entry_guard|guard_type"));
        when(mapper.protectionOwnerColumns()).thenReturn(List.of());
        when(mapper.positionReturnRateColumns()).thenReturn(List.of());
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of());
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of());
        when(mapper.fillCollectionWatermarkColumns()).thenReturn(List.of());
        when(mapper.strategyInstanceCreationColumns()).thenReturn(List.of());
        when(mapper.strategyFillProjectionColumns()).thenReturn(List.of());
        when(mapper.runtimeLeaseDependencyColumns()).thenReturn(List.of());
        when(mapper.executionRunModeColumns()).thenReturn(List.of());
        when(mapper.hedgeRoundLegStatusColumns()).thenReturn(List.of());
        var error = assertThrows(IllegalStateException.class, guard::verify);
        assertTrue(error.getMessage().contains("quant_strategy_runtime_lease"));
        assertTrue(error.getMessage().contains("quant_strategy_position_state|instance_id,leg_key"));
        assertTrue(error.getMessage().contains("V20261125_01__dual_hedge_position_state.sql"));
        assertTrue(error.getMessage().contains("quant_execution_record|credential_id,idempotency_key"));
        assertTrue(error.getMessage().contains("quant_order_dispatch_ticket|credential_id,idempotency_key"));
        assertTrue(error.getMessage().contains("quant_strategy_fill_journal"));
        assertTrue(error.getMessage().contains("quant_trade_history_collection_lease"));
        assertTrue(error.getMessage().contains("V20261118_01__quant_trade_history_collection_lease.sql"));
        assertTrue(error.getMessage().contains("missingFillCollectionWatermarkColumns"));
        assertTrue(error.getMessage().contains("V20261130_02__trade_history_collection_watermark.sql"));
        assertTrue(error.getMessage().contains("missingStrategyInstanceCreationColumns"));
        assertTrue(error.getMessage().contains("V20261129_01__strategy_instance_fill_projection_cursor.sql"));
        assertTrue(error.getMessage().contains("V20261125_02__dual_hedge_round.sql"));
        assertTrue(error.getMessage().contains("V20261116_01__credential_effective_time.sql"));
        assertTrue(error.getMessage().contains("V20261202_07__order_fill_history_verification.sql"));
        assertTrue(error.getMessage().contains("V20261117_01__credential_runtime_version.sql"));
        assertTrue(error.getMessage().contains("missingExecutionRunModeColumns"));
        assertTrue(error.getMessage().contains("V20261204_01__execution_record_run_mode.sql"));
        assertTrue(error.getMessage().contains("V20261125_03__dual_hedge_signal_execution_snapshot.sql"));
        assertTrue(error.getMessage().contains("V20261202_09__dual_hedge_reference_open_price.sql"));
        assertTrue(error.getMessage().contains("V20261203_01__dual_hedge_leg_status_length.sql"));
        assertTrue(error.getMessage().contains("missingHedgeRoundLegStatusColumns"));
        assertTrue(error.getMessage().contains("V20261201_01__strategy_instance_created_at.sql"));
        assertTrue(error.getMessage().contains("V20261201_02__strategy_instance_fill_projection_verified_through.sql"));
        assertTrue(error.getMessage().contains("V20261201_02__strategy_instance_fill_projection_verified_through.sql"));
        assertTrue(!error.getMessage().contains("quant_strategy_fill_sync_cursor"));
        assertTrue(error.getMessage().contains("quant_financial_event|credential_id,event_identity_key"));
        assertTrue(error.getMessage().contains("V20261026_01__financial_event_identity_key.sql"));
        assertTrue(error.getMessage().contains("quant_financial_event_sync_cursor"));
        assertTrue(error.getMessage().contains("V20261025_02__financial_event_sync_cursor.sql"));
        assertTrue(error.getMessage().contains("quant_live_recovery_audit"));
        assertTrue(error.getMessage().contains("quant_live_recovery_case|credential_id,symbol,active_case_key"));
        assertTrue(error.getMessage().contains("quant_strategy_order_intent"));
        assertTrue(error.getMessage().contains("quant_strategy_pre_dispatch_intent"));
        assertTrue(error.getMessage().contains("quant_position_sync_fence|credential_id"));
        assertTrue(error.getMessage().contains("V20261014_12__position_sync_fence.sql"));
        assertTrue(error.getMessage().contains("quant_live_recovery_case"));
        assertTrue(error.getMessage().contains("V20261025_01__strategy_fill_journal.sql"));
        assertTrue(error.getMessage().contains("V20261014_09__strategy_order_intent.sql"));
        assertTrue(error.getMessage().contains("V20261014_10__pre_dispatch_strategy_intent.sql"));
        assertTrue(error.getMessage().contains("V20261014_05__recovery_case_audit.sql"));
        assertTrue(error.getMessage().contains("V20261021_01__strategy_position_maximum_return_rate.sql"));
        assertTrue(error.getMessage().contains("post_fill_wallet_balance"));
        assertTrue(error.getMessage().contains("V20261027_02__quant_order_balance_snapshot.sql"));
        assertTrue(error.getMessage().contains("position_cycle_key"));
        assertTrue(error.getMessage().contains("V20261103_01__trade_history_position_cycle_key.sql"));
        assertTrue(!error.getMessage().contains("V20261016_01__close_candle_entry_guard.sql"));
    }

    @Test
    void legacyFillSyncCursorTableIsNotARequiredLiveDependency() {
        var mapper = mock(LiveSchemaContractMapper.class);
        when(mapper.innodbTables()).thenReturn(List.of("quant_strategy_fill_sync_cursor"));
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.primaryContracts()).thenReturn(List.of());
        when(mapper.dispatchColumns()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of());
        when(mapper.entryGuardColumns()).thenReturn(List.of());
        when(mapper.protectionOwnerColumns()).thenReturn(List.of());
        when(mapper.positionReturnRateColumns()).thenReturn(List.of());
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of());
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of());
        when(mapper.fillCollectionWatermarkColumns()).thenReturn(List.of());
        when(mapper.strategyInstanceCreationColumns()).thenReturn(List.of());
        when(mapper.executionRunModeColumns()).thenReturn(List.of());

        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);

        assertTrue(!error.getMessage().contains("quant_strategy_fill_sync_cursor"));
        assertTrue(error.getMessage().contains("quant_trade_history_collection_lease"));
        assertTrue(error.getMessage().contains("V20261130_02__trade_history_collection_watermark.sql"));
    }

    @Test
    void refusesStartupWhenFencingEpochColumnHasNotBeenMigrated() {
        var mapper = mock(LiveSchemaContractMapper.class);
        // Other metadata is non-null but may be incomplete; epoch is a mandatory release gate.
        when(mapper.innodbTables()).thenReturn(List.of("quant_strategy_runtime_lease"));
        when(mapper.uniqueContracts()).thenReturn(List.of("quant_strategy_runtime_lease|credential_id,symbol,lease_type,scope_strategy_id"));
        when(mapper.primaryContracts()).thenReturn(List.of());
        when(mapper.dispatchColumns()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of());
        when(mapper.entryGuardColumns()).thenReturn(List.of());
        when(mapper.positionReturnRateColumns()).thenReturn(List.of("maximum_return_rate"));
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of("leverage_snapshot", "price_tick_size_snapshot", "post_fill_wallet_balance",
            "post_fill_balance_at", "post_fill_balance_requested_at"));
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of(
            "quant_strategy_pre_dispatch_intent|position_cycle_key", "quant_strategy_order_intent|position_cycle_key"));
        when(mapper.fillCollectionWatermarkColumns()).thenReturn(List.of("last_complete_to", "cursor_updated_at"));
        when(mapper.strategyInstanceCreationColumns()).thenReturn(List.of("created_at", "fill_projection_verified_through"));
        when(mapper.executionRunModeColumns()).thenReturn(List.of("run_mode"));
        var ex = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(ex.getMessage().contains("leaseEpochMissing=true"));
    }

    @Test
    void refusesStartupWhenCloseCandleGuardMigrationHasNotBeenApplied() {
        var mapper = mock(LiveSchemaContractMapper.class);
        when(mapper.innodbTables()).thenReturn(List.of());
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.primaryContracts()).thenReturn(List.of());
        when(mapper.dispatchColumns()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of("quant_strategy_runtime_lease|lease_epoch"));
        when(mapper.entryGuardColumns()).thenReturn(List.of());
        when(mapper.positionReturnRateColumns()).thenReturn(List.of("maximum_return_rate"));
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of("leverage_snapshot", "price_tick_size_snapshot", "post_fill_wallet_balance",
            "post_fill_balance_at", "post_fill_balance_requested_at"));
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of(
            "quant_strategy_pre_dispatch_intent|position_cycle_key", "quant_strategy_order_intent|position_cycle_key"));
        when(mapper.fillCollectionWatermarkColumns()).thenReturn(List.of("last_complete_to", "cursor_updated_at"));
        when(mapper.strategyInstanceCreationColumns()).thenReturn(List.of("created_at", "fill_projection_verified_through"));
        when(mapper.executionRunModeColumns()).thenReturn(List.of("run_mode"));
        var ex = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(ex.getMessage().contains("entryGuardTypeMissing=true"));
        assertTrue(ex.getMessage().contains("V20261016_01__close_candle_entry_guard.sql"));
    }


    @Test
    void refusesStartupWhenHedgeRoundIdentityIndexesAreMissing() {
        var mapper = mock(LiveSchemaContractMapper.class);
        when(mapper.innodbTables()).thenReturn(List.of("quant_strategy_hedge_round"));
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.primaryContracts()).thenReturn(List.of());
        when(mapper.dispatchColumns()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of());
        when(mapper.entryGuardColumns()).thenReturn(List.of());
        when(mapper.protectionOwnerColumns()).thenReturn(List.of());
        when(mapper.positionReturnRateColumns()).thenReturn(List.of());
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of());
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of());
        when(mapper.fillCollectionWatermarkColumns()).thenReturn(List.of());
        when(mapper.strategyInstanceCreationColumns()).thenReturn(List.of());
        when(mapper.strategyFillProjectionColumns()).thenReturn(List.of());
        when(mapper.runtimeLeaseDependencyColumns()).thenReturn(List.of());
        when(mapper.executionRunModeColumns()).thenReturn(List.of());
        when(mapper.hedgeRoundLegStatusColumns()).thenReturn(List.of());

        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);

        assertTrue(error.getMessage().contains("quant_strategy_hedge_round|hedge_round_key"));
        assertTrue(error.getMessage().contains("quant_strategy_hedge_round|instance_id,symbol,entry_kline_open_time"));
        assertTrue(error.getMessage().contains("quant_strategy_hedge_round|active_scope_key"));
        assertTrue(error.getMessage().contains("V20261125_02__dual_hedge_round.sql"));
    }

    @Test
    void refusesStartupWhenMetadataCannotBeRead() {
        var mapper = mock(LiveSchemaContractMapper.class);
        assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
    }

    @Test
    void refusesStartupWhenLiveDispatchColumnsDoNotMatchTheRequiredSchema() {
        var mapper = mock(LiveSchemaContractMapper.class);
        when(mapper.innodbTables()).thenReturn(List.of());
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.primaryContracts()).thenReturn(List.of(
            "quant_live_dispatch_guard|credential_id,symbol", "quant_order_dispatch_ticket|id"));
        when(mapper.dispatchColumns()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of());
        when(mapper.entryGuardColumns()).thenReturn(List.of());
        when(mapper.protectionOwnerColumns()).thenReturn(List.of());
        when(mapper.positionReturnRateColumns()).thenReturn(List.of());
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of());
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of());
        when(mapper.fillCollectionWatermarkColumns()).thenReturn(List.of());
        when(mapper.strategyInstanceCreationColumns()).thenReturn(List.of());
        when(mapper.strategyFillProjectionColumns()).thenReturn(List.of());
        when(mapper.runtimeLeaseDependencyColumns()).thenReturn(List.of());
        when(mapper.executionRunModeColumns()).thenReturn(List.of());

        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);

        assertTrue(error.getMessage().contains("missingDispatchPrimaryKeys=[]"));
        assertTrue(error.getMessage().contains("missingDispatchColumns="));
        assertTrue(error.getMessage().contains("quant_order_dispatch_ticket|exchange_order_id|bigint|YES"));
        assertTrue(error.getMessage().contains("quant_live_dispatch_guard|active_dispatch_key|varchar|YES|160"));
        assertTrue(error.getMessage().contains("missingRuntimeLeaseDependencyColumns="));
        assertTrue(error.getMessage().contains("V20261125_02__dual_hedge_round.sql"));
        assertTrue(error.getMessage().contains("V20261116_01__credential_effective_time.sql"));
        assertTrue(error.getMessage().contains("V20261202_07__order_fill_history_verification.sql"));
        assertTrue(error.getMessage().contains("V20261117_01__credential_runtime_version.sql"));
    }

    @Test
    void refusesStartupWhenLiveDispatchGuardHasOnlyAUniqueIndexButNoCompositePrimaryKey() {
        var mapper = mock(LiveSchemaContractMapper.class);
        when(mapper.innodbTables()).thenReturn(List.of());
        when(mapper.uniqueContracts()).thenReturn(List.of(
            "quant_live_dispatch_guard|credential_id,symbol", "quant_order_dispatch_ticket|credential_id,idempotency_key"));
        when(mapper.primaryContracts()).thenReturn(List.of("quant_order_dispatch_ticket|id"));
        when(mapper.dispatchColumns()).thenReturn(List.of(
            "quant_live_dispatch_guard|credential_id|bigint|NO||",
            "quant_live_dispatch_guard|symbol|varchar|NO|32|",
            "quant_live_dispatch_guard|active_dispatch_key|varchar|YES|160|",
            "quant_live_dispatch_guard|cleanup_owner_token|varchar|YES|36|",
            "quant_live_dispatch_guard|cleanup_lease_until|datetime|YES||",
            "quant_live_dispatch_guard|updated_at|datetime|NO||",
            "quant_order_dispatch_ticket|id|bigint|NO||auto_increment",
            "quant_order_dispatch_ticket|credential_id|bigint|NO||",
            "quant_order_dispatch_ticket|symbol|varchar|NO|32|",
            "quant_order_dispatch_ticket|idempotency_key|varchar|NO|160|",
            "quant_order_dispatch_ticket|operation_type|varchar|NO|16|",
            "quant_order_dispatch_ticket|client_order_id|varchar|NO|80|",
            "quant_order_dispatch_ticket|strategy_instance_id|bigint|YES||",
            "quant_order_dispatch_ticket|lease_epoch|bigint|YES||",
            "quant_order_dispatch_ticket|dispatch_status|varchar|NO|32|",
            "quant_order_dispatch_ticket|exchange_order_id|bigint|YES||",
            "quant_order_dispatch_ticket|created_at|datetime|NO||",
            "quant_order_dispatch_ticket|updated_at|datetime|NO||"));
        when(mapper.leaseEpochColumns()).thenReturn(List.of());
        when(mapper.entryGuardColumns()).thenReturn(List.of());
        when(mapper.protectionOwnerColumns()).thenReturn(List.of());
        when(mapper.positionReturnRateColumns()).thenReturn(List.of());
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of());
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of());
        when(mapper.fillCollectionWatermarkColumns()).thenReturn(List.of());
        when(mapper.strategyInstanceCreationColumns()).thenReturn(List.of());
        when(mapper.executionRunModeColumns()).thenReturn(List.of());

        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);

        assertTrue(error.getMessage().contains("missingDispatchColumns=[]"));
        assertTrue(error.getMessage().contains("missingDispatchPrimaryKeys=[quant_live_dispatch_guard|credential_id,symbol]"));
    }


}
