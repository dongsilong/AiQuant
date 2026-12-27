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
    private static final List<String> TRADE_CYCLE_GENERATION_COLUMNS = List.of(
        "quant_trade_cycle_scope|active_projection_generation|bigint|NO|0",
        "quant_trade_cycle_scope|next_projection_generation|bigint|NO|1",
        "quant_trade_cycle_scope|build_generation|bigint|YES|<NULL>",
        "quant_trade_cycle_scope|build_dirty_version|bigint|YES|<NULL>",
        "quant_trade_cycle_scope|build_token|varchar(64)|YES|<NULL>",
        "quant_trade_cycle_scope|build_lease_until|datetime(3)|YES|<NULL>",
        "quant_trade_cycle|projection_generation|bigint|NO|0",
        "quant_trade_cycle_fill|projection_generation|bigint|NO|0");
    private static final List<String> TRADE_CYCLE_GENERATION_INDEXES = List.of(
        "quant_trade_cycle|uk_quant_trade_cycle_generation_key|0|credential_id,symbol,projection_generation,cycle_key|BTREE|YES|0",
        "quant_trade_cycle|idx_quant_trade_cycle_active_opened|1|credential_id,symbol,projection_generation,opened_at,id|BTREE|YES|0",
        "quant_trade_cycle|idx_quant_trade_cycle_active_status|1|credential_id,symbol,projection_generation,status,opened_at,id|BTREE|YES|0",
        "quant_trade_cycle_fill|uk_quant_trade_cycle_fill_generation|0|credential_id,symbol,projection_generation,exchange_trade_id,allocation_seq|BTREE|YES|0",
        "quant_trade_cycle_fill|idx_quant_trade_cycle_fill_generation_cycle|1|cycle_id,projection_generation,fill_role,trade_time,id|BTREE|YES|0");

    private static final List<String> CORE_DEPENDENCY_COLUMNS = List.of(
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
    private static final List<String> CORE_DEPENDENCY_INDEXES = List.of(
        "quant_risk_config|uk_quant_risk_credential|0|credential_id|BTREE|YES|0",
        "quant_strategy_symbol|uk_quant_strategy_symbol|0|strategy_id,symbol_id|BTREE|YES|0",
        "quant_symbol|uk_quant_symbol|0|symbol|BTREE|YES|0",
        "quant_trade_history_collection_lease|PRIMARY|0|credential_id,symbol|BTREE|YES|0",
        "quant_trade_history_collection_lease|idx_quant_trade_history_collection_lease_until|1|lease_until|BTREE|YES|0",
        "quant_trade_ledger_recovery|PRIMARY|0|credential_id|BTREE|YES|0",
        "quant_trade_ledger_recovery|idx_quant_trade_ledger_recovery_lease|1|status,lease_until|BTREE|YES|0",
        "quant_live_user_stream_lease|PRIMARY|0|credential_id|BTREE|YES|0");

    private static void stubBaselineMetadata(LiveSchemaContractMapper mapper) {
        when(mapper.innodbTables()).thenReturn(List.of());
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of());
        when(mapper.entryGuardColumns()).thenReturn(List.of());
        when(mapper.protectionOwnerColumns()).thenReturn(List.of());
        when(mapper.positionReturnRateColumns()).thenReturn(List.of());
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of());
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of());
        when(mapper.financialEventTradeIdColumns()).thenReturn(List.of());
        when(mapper.financialEventTradeIdIndexes()).thenReturn(List.of());
        when(mapper.tradeCycleGenerationColumns()).thenReturn(List.of());
        when(mapper.tradeCycleGenerationIndexes()).thenReturn(List.of());
        when(mapper.coreDependencyColumns()).thenReturn(CORE_DEPENDENCY_COLUMNS);
        when(mapper.coreDependencyIndexes()).thenReturn(CORE_DEPENDENCY_INDEXES);
    }

    @Test
    void refusesStartupWhenLiveUserStreamLeaseColumnContractDoesNotMatch() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.coreDependencyColumns()).thenReturn(CORE_DEPENDENCY_COLUMNS.stream()
            .filter(column -> !column.startsWith("quant_live_user_stream_lease|lease_until|")).toList());
        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(error.getMessage().contains("quant_live_user_stream_lease|lease_until|datetime(6)|NO|<NULL>"));
    }

    @Test
    void refusesStartupWhenLiveUserStreamLeasePrimaryKeyContractDoesNotMatch() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.coreDependencyIndexes()).thenReturn(CORE_DEPENDENCY_INDEXES.stream()
            .filter(index -> !index.startsWith("quant_live_user_stream_lease|")).toList());
        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(error.getMessage().contains("quant_live_user_stream_lease|PRIMARY|0|credential_id|BTREE|YES|0"));
    }

    @Test
    void refusesStartupWhenCoreTradingDependencyColumnContractDoesNotMatch() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.coreDependencyColumns()).thenReturn(List.of(
            "quant_risk_config|credential_id|bigint|NO|<NULL>",
            "quant_risk_config|max_open_positions|bigint|NO|1"));
        when(mapper.coreDependencyIndexes()).thenReturn(CORE_DEPENDENCY_INDEXES);
        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(error.getMessage().contains("coreDependencyColumnsMissing=true"));
        assertTrue(error.getMessage().contains("quant_risk_config|max_open_positions|int|NO|1"));
    }

    @Test
    void refusesStartupWhenCoreTradingDependencyIndexDefinitionDoesNotMatch() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.coreDependencyColumns()).thenReturn(CORE_DEPENDENCY_COLUMNS);
        when(mapper.coreDependencyIndexes()).thenReturn(List.of(
            "quant_trade_history_collection_lease|idx_quant_trade_history_collection_lease_until|1|lease_until|HASH|YES"));
        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(error.getMessage().contains("coreDependencyIndexesMissing=true"));
        assertTrue(error.getMessage().contains(
            "quant_trade_history_collection_lease|idx_quant_trade_history_collection_lease_until|1|lease_until|BTREE|YES|0"));
    }

    @Test
    void refusesStartupWhenARequiredTradingTableOrUniqueIndexIsMissing() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        var guard = new LiveSchemaStartupGuard(mapper);
        when(mapper.innodbTables()).thenReturn(List.of("quant_credential"));
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of());
        when(mapper.entryGuardColumns()).thenReturn(List.of("quant_strategy_entry_guard|guard_type|varchar(16)|NO|ENTRY"));
        when(mapper.positionReturnRateColumns()).thenReturn(List.of());
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of());
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of());
        when(mapper.financialEventTradeIdColumns()).thenReturn(List.of());
        when(mapper.financialEventTradeIdIndexes()).thenReturn(List.of());
        when(mapper.tradeCycleGenerationColumns()).thenReturn(List.of());
        when(mapper.tradeCycleGenerationIndexes()).thenReturn(List.of());
        var error = assertThrows(IllegalStateException.class, guard::verify);
        assertTrue(error.getMessage().contains("quant_strategy_runtime_lease"));
        assertTrue(error.getMessage().contains("quant_risk_config"));
        assertTrue(error.getMessage().contains("quant_strategy_symbol"));
        assertTrue(error.getMessage().contains("quant_symbol"));
        assertTrue(error.getMessage().contains("quant_trade_history_collection_lease"));
        assertTrue(error.getMessage().contains("quant_trade_ledger_recovery"));
        assertTrue(error.getMessage().contains("V20261118_01__quant_trade_history_collection_lease.sql"));
        assertTrue(error.getMessage().contains("V20261113_01__quant_trade_ledger_recovery.sql"));
        assertTrue(error.getMessage().contains("quant_execution_record|credential_id,idempotency_key"));
        assertTrue(error.getMessage().contains("quant_trade|credential_id,symbol,exchange_trade_id|0"));
        assertTrue(error.getMessage().contains("V20261208_02__quant_trade_symbol_scoped_identity.sql"));
        assertTrue(error.getMessage().contains("quant_risk_config|credential_id"));
        assertTrue(error.getMessage().contains("quant_strategy_symbol|strategy_id,symbol_id"));
        assertTrue(error.getMessage().contains("quant_symbol|symbol"));
        assertTrue(error.getMessage().contains("quant_trade_history_collection_lease|credential_id,symbol"));
        assertTrue(error.getMessage().contains("quant_trade_ledger_recovery|credential_id"));
        assertTrue(error.getMessage().contains("quant_strategy_fill_journal"));
        assertTrue(error.getMessage().contains("quant_strategy_fill_sync_cursor"));
        assertTrue(error.getMessage().contains("quant_financial_event|credential_id,event_identity_key"));
        assertTrue(error.getMessage().contains("financialEventTradeIdMissing=true"));
        assertTrue(error.getMessage().contains("V20261208_01__financial_event_exchange_trade_id.sql"));
        assertTrue(error.getMessage().contains("financialEventTradeIdIndexMissing=true"));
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
    void refusesStartupWhenFencingEpochColumnHasNotBeenMigrated() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        // Other metadata is non-null but may be incomplete; epoch is a mandatory release gate.
        when(mapper.innodbTables()).thenReturn(List.of("quant_strategy_runtime_lease"));
        when(mapper.uniqueContracts()).thenReturn(List.of("quant_strategy_runtime_lease|credential_id,symbol"));
        when(mapper.leaseEpochColumns()).thenReturn(List.of());
        when(mapper.entryGuardColumns()).thenReturn(List.of());
        when(mapper.positionReturnRateColumns()).thenReturn(List.of("maximum_return_rate|decimal(32,16)|YES|<NULL>"));
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of("leverage_snapshot|int|YES|<NULL>", "price_tick_size_snapshot|decimal(20,8)|YES|<NULL>",
            "post_fill_wallet_balance|decimal(20,8)|YES|<NULL>", "post_fill_balance_at|datetime|YES|<NULL>",
            "post_fill_balance_requested_at|datetime|YES|<NULL>"));
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of(
            "quant_strategy_pre_dispatch_intent|position_cycle_key|varchar(36)|YES|<NULL>",
            "quant_strategy_order_intent|position_cycle_key|varchar(36)|YES|<NULL>"));
        when(mapper.financialEventTradeIdColumns()).thenReturn(List.of("quant_financial_event|exchange_trade_id"));
        when(mapper.financialEventTradeIdIndexes()).thenReturn(List.of("quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|YES|0"));
        when(mapper.tradeCycleGenerationColumns()).thenReturn(TRADE_CYCLE_GENERATION_COLUMNS);
        when(mapper.tradeCycleGenerationIndexes()).thenReturn(TRADE_CYCLE_GENERATION_INDEXES);
        var ex = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(ex.getMessage().contains("leaseEpochMissing=true"));
    }

    @Test
    void refusesStartupWhenCloseCandleGuardMigrationHasNotBeenApplied() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.innodbTables()).thenReturn(List.of());
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of("quant_strategy_runtime_lease|lease_epoch|bigint|NO|1"));
        when(mapper.entryGuardColumns()).thenReturn(List.of());
        when(mapper.positionReturnRateColumns()).thenReturn(List.of("maximum_return_rate|decimal(32,16)|YES|<NULL>"));
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of("leverage_snapshot|int|YES|<NULL>", "price_tick_size_snapshot|decimal(20,8)|YES|<NULL>",
            "post_fill_wallet_balance|decimal(20,8)|YES|<NULL>", "post_fill_balance_at|datetime|YES|<NULL>",
            "post_fill_balance_requested_at|datetime|YES|<NULL>"));
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of(
            "quant_strategy_pre_dispatch_intent|position_cycle_key|varchar(36)|YES|<NULL>",
            "quant_strategy_order_intent|position_cycle_key|varchar(36)|YES|<NULL>"));
        when(mapper.financialEventTradeIdColumns()).thenReturn(List.of("quant_financial_event|exchange_trade_id"));
        when(mapper.financialEventTradeIdIndexes()).thenReturn(List.of("quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|YES|0"));
        when(mapper.tradeCycleGenerationColumns()).thenReturn(TRADE_CYCLE_GENERATION_COLUMNS);
        when(mapper.tradeCycleGenerationIndexes()).thenReturn(TRADE_CYCLE_GENERATION_INDEXES);
        var ex = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(ex.getMessage().contains("entryGuardTypeMissing=true"));
        assertTrue(ex.getMessage().contains("V20261016_01__close_candle_entry_guard.sql"));
    }

    @Test
    void refusesStartupWhenTradeCycleGenerationMigrationIsMissingOrIncomplete() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.innodbTables()).thenReturn(List.of("quant_trade_cycle_scope", "quant_trade_cycle", "quant_trade_cycle_fill"));
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of("quant_strategy_runtime_lease|lease_epoch|bigint|NO|1"));
        when(mapper.entryGuardColumns()).thenReturn(List.of("quant_strategy_entry_guard|guard_type|varchar(16)|NO|ENTRY"));
        when(mapper.protectionOwnerColumns()).thenReturn(List.of("strategy_id|bigint|YES|<NULL>", "strategy_instance_id|bigint|YES|<NULL>"));
        when(mapper.positionReturnRateColumns()).thenReturn(List.of("maximum_return_rate|decimal(32,16)|YES|<NULL>"));
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of(
            "leverage_snapshot|int|YES|<NULL>", "price_tick_size_snapshot|decimal(20,8)|YES|<NULL>",
            "post_fill_wallet_balance|decimal(20,8)|YES|<NULL>", "post_fill_balance_at|datetime|YES|<NULL>",
            "post_fill_balance_requested_at|datetime|YES|<NULL>"));
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of(
            "quant_strategy_pre_dispatch_intent|position_cycle_key|varchar(36)|YES|<NULL>",
            "quant_strategy_order_intent|position_cycle_key|varchar(36)|YES|<NULL>"));
        when(mapper.financialEventTradeIdColumns()).thenReturn(List.of("quant_financial_event|exchange_trade_id"));
        when(mapper.financialEventTradeIdIndexes()).thenReturn(List.of("quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|YES|0"));
        when(mapper.tradeCycleGenerationColumns()).thenReturn(List.of());
        when(mapper.tradeCycleGenerationIndexes()).thenReturn(List.of());

        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(error.getMessage().contains("tradeCycleGenerationColumnsMissing=true"));
        assertTrue(error.getMessage().contains("tradeCycleGenerationIndexesMissing=true"));
        assertTrue(error.getMessage().contains("V20261207_02__trade_cycle_projection_generation.sql"));
    }


    @Test
    void refusesStartupWhenFinancialEventTradeIndexIsInvisibleOrNotBtree() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.innodbTables()).thenReturn(List.of());
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of("quant_strategy_runtime_lease|lease_epoch|bigint|NO|1"));
        when(mapper.entryGuardColumns()).thenReturn(List.of("quant_strategy_entry_guard|guard_type|varchar(16)|NO|ENTRY"));
        when(mapper.protectionOwnerColumns()).thenReturn(List.of("strategy_id|bigint|YES|<NULL>", "strategy_instance_id|bigint|YES|<NULL>"));
        when(mapper.positionReturnRateColumns()).thenReturn(List.of("maximum_return_rate|decimal(32,16)|YES|<NULL>"));
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of(
            "leverage_snapshot|int|YES|<NULL>", "price_tick_size_snapshot|decimal(20,8)|YES|<NULL>",
            "post_fill_wallet_balance|decimal(20,8)|YES|<NULL>", "post_fill_balance_at|datetime|YES|<NULL>",
            "post_fill_balance_requested_at|datetime|YES|<NULL>"));
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of(
            "quant_strategy_pre_dispatch_intent|position_cycle_key|varchar(36)|YES|<NULL>",
            "quant_strategy_order_intent|position_cycle_key|varchar(36)|YES|<NULL>"));
        when(mapper.financialEventTradeIdColumns()).thenReturn(List.of("quant_financial_event|exchange_trade_id"));
        when(mapper.financialEventTradeIdIndexes()).thenReturn(List.of(
            "quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|NO|0"));
        when(mapper.tradeCycleGenerationColumns()).thenReturn(TRADE_CYCLE_GENERATION_COLUMNS);
        when(mapper.tradeCycleGenerationIndexes()).thenReturn(TRADE_CYCLE_GENERATION_INDEXES);

        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(error.getMessage().contains("financialEventTradeIdIndexMissing=true"));
        assertTrue(error.getMessage().contains("V20261208_01__financial_event_exchange_trade_id.sql"));
    }


    @Test
    void refusesStartupWhenFinancialEventTradeIdColumnDoesNotMatchNullableDefaultContract() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.innodbTables()).thenReturn(List.of());
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of("quant_strategy_runtime_lease|lease_epoch|bigint|NO|1"));
        when(mapper.entryGuardColumns()).thenReturn(List.of("quant_strategy_entry_guard|guard_type|varchar(16)|NO|ENTRY"));
        when(mapper.protectionOwnerColumns()).thenReturn(List.of("strategy_id|bigint|YES|<NULL>", "strategy_instance_id|bigint|YES|<NULL>"));
        when(mapper.positionReturnRateColumns()).thenReturn(List.of("maximum_return_rate|decimal(32,16)|YES|<NULL>"));
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of(
            "leverage_snapshot|int|YES|<NULL>", "price_tick_size_snapshot|decimal(20,8)|YES|<NULL>",
            "post_fill_wallet_balance|decimal(20,8)|YES|<NULL>", "post_fill_balance_at|datetime|YES|<NULL>",
            "post_fill_balance_requested_at|datetime|YES|<NULL>"));
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of(
            "quant_strategy_pre_dispatch_intent|position_cycle_key|varchar(36)|YES|<NULL>",
            "quant_strategy_order_intent|position_cycle_key|varchar(36)|YES|<NULL>"));
        // A BIGINT column with a non-NULL default is filtered out by the mapper contract query.
        when(mapper.financialEventTradeIdColumns()).thenReturn(List.of());
        when(mapper.financialEventTradeIdIndexes()).thenReturn(List.of(
            "quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|YES|0"));
        when(mapper.tradeCycleGenerationColumns()).thenReturn(TRADE_CYCLE_GENERATION_COLUMNS);
        when(mapper.tradeCycleGenerationIndexes()).thenReturn(TRADE_CYCLE_GENERATION_INDEXES);

        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(error.getMessage().contains("financialEventTradeIdMissing=true"));
        assertTrue(error.getMessage().contains("V20261208_01__financial_event_exchange_trade_id.sql"));
    }


    @Test
    void refusesStartupWhenLegacyFieldTypesOrDefaultsDifferFromSchemaContract() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.innodbTables()).thenReturn(List.of());
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of("quant_strategy_runtime_lease|lease_epoch|bigint|NO|2"));
        when(mapper.entryGuardColumns()).thenReturn(List.of("quant_strategy_entry_guard|guard_type|varchar(32)|NO|ENTRY"));
        when(mapper.protectionOwnerColumns()).thenReturn(List.of("strategy_id|bigint|YES|<NULL>", "strategy_instance_id|bigint|YES|<NULL>"));
        when(mapper.positionReturnRateColumns()).thenReturn(List.of("maximum_return_rate|decimal(20,8)|YES|<NULL>"));
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of(
            "leverage_snapshot|int|YES|<NULL>", "price_tick_size_snapshot|decimal(20,8)|YES|<NULL>",
            "post_fill_wallet_balance|decimal(20,8)|YES|<NULL>", "post_fill_balance_at|datetime|YES|<NULL>",
            "post_fill_balance_requested_at|datetime|YES|<NULL>"));
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of(
            "quant_strategy_pre_dispatch_intent|position_cycle_key|varchar(36)|YES|<NULL>",
            "quant_strategy_order_intent|position_cycle_key|varchar(36)|YES|<NULL>"));
        when(mapper.financialEventTradeIdColumns()).thenReturn(List.of("quant_financial_event|exchange_trade_id"));
        when(mapper.financialEventTradeIdIndexes()).thenReturn(List.of(
            "quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|YES|0"));
        when(mapper.tradeCycleGenerationColumns()).thenReturn(TRADE_CYCLE_GENERATION_COLUMNS);
        when(mapper.tradeCycleGenerationIndexes()).thenReturn(TRADE_CYCLE_GENERATION_INDEXES);

        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(error.getMessage().contains("leaseEpochMissing=true"));
        assertTrue(error.getMessage().contains("entryGuardTypeMissing=true"));
        assertTrue(error.getMessage().contains("V20261021_01__strategy_position_maximum_return_rate.sql"));
    }


    @Test
    void refusesStartupWhenProtectionOrderAndOrderSnapshotFieldContractsDiffer() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.innodbTables()).thenReturn(List.of("quant_trade_cycle_scope", "quant_trade_cycle", "quant_trade_cycle_fill"));
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of("quant_strategy_runtime_lease|lease_epoch|bigint|NO|1"));
        when(mapper.entryGuardColumns()).thenReturn(List.of("quant_strategy_entry_guard|guard_type|varchar(16)|NO|ENTRY"));
        when(mapper.protectionOwnerColumns()).thenReturn(List.of(
            "strategy_id|bigint|NO|0", "strategy_instance_id|bigint|YES|<NULL>"));
        when(mapper.positionReturnRateColumns()).thenReturn(List.of("maximum_return_rate|decimal(32,16)|YES|<NULL>"));
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of(
            "leverage_snapshot|int|YES|<NULL>", "price_tick_size_snapshot|decimal(20,8)|YES|<NULL>",
            "post_fill_wallet_balance|decimal(20,8)|YES|0.00000000", "post_fill_balance_at|datetime|YES|<NULL>",
            "post_fill_balance_requested_at|datetime|YES|<NULL>"));
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of(
            "quant_strategy_pre_dispatch_intent|position_cycle_key|varchar(36)|YES|<NULL>",
            "quant_strategy_order_intent|position_cycle_key|varchar(64)|YES|<NULL>"));
        when(mapper.financialEventTradeIdColumns()).thenReturn(List.of("quant_financial_event|exchange_trade_id"));
        when(mapper.financialEventTradeIdIndexes()).thenReturn(List.of(
            "quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|YES|0"));
        when(mapper.tradeCycleGenerationColumns()).thenReturn(TRADE_CYCLE_GENERATION_COLUMNS);
        when(mapper.tradeCycleGenerationIndexes()).thenReturn(TRADE_CYCLE_GENERATION_INDEXES);

        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(error.getMessage().contains("protectionOwnerMissing=true"));
        assertTrue(error.getMessage().contains("post_fill_wallet_balance"));
        assertTrue(error.getMessage().contains("V20261020_01__protection_strategy_owner.sql"));
        assertTrue(error.getMessage().contains("V20261027_02__quant_order_balance_snapshot.sql"));
        assertTrue(error.getMessage().contains("quant_strategy_order_intent|position_cycle_key"));
        assertTrue(error.getMessage().contains("V20261103_01__trade_history_position_cycle_key.sql"));
    }

    @Test
    void refusesStartupWhenProtectionOwnerMetadataCannotBeRead() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.innodbTables()).thenReturn(List.of());
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of());
        when(mapper.entryGuardColumns()).thenReturn(List.of());
        when(mapper.protectionOwnerColumns()).thenReturn(null);
        when(mapper.positionReturnRateColumns()).thenReturn(List.of());
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of());
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of());
        when(mapper.financialEventTradeIdColumns()).thenReturn(List.of());
        when(mapper.financialEventTradeIdIndexes()).thenReturn(List.of());
        when(mapper.tradeCycleGenerationColumns()).thenReturn(List.of());
        when(mapper.tradeCycleGenerationIndexes()).thenReturn(List.of());

        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(error.getMessage().contains("无法获取 LIVE 数据库元数据"));
    }

    @Test
    void refusesStartupWhenFinancialEventTradeIndexUsesPrefixColumn() {
        var mapper = mock(LiveSchemaContractMapper.class);
        stubBaselineMetadata(mapper);
        when(mapper.innodbTables()).thenReturn(List.of());
        when(mapper.uniqueContracts()).thenReturn(List.of());
        when(mapper.leaseEpochColumns()).thenReturn(List.of("quant_strategy_runtime_lease|lease_epoch|bigint|NO|1"));
        when(mapper.entryGuardColumns()).thenReturn(List.of("quant_strategy_entry_guard|guard_type|varchar(16)|NO|ENTRY"));
        when(mapper.protectionOwnerColumns()).thenReturn(List.of("strategy_id|bigint|YES|<NULL>", "strategy_instance_id|bigint|YES|<NULL>"));
        when(mapper.positionReturnRateColumns()).thenReturn(List.of("maximum_return_rate|decimal(32,16)|YES|<NULL>"));
        when(mapper.orderBalanceSnapshotColumns()).thenReturn(List.of(
            "leverage_snapshot|int|YES|<NULL>", "price_tick_size_snapshot|decimal(20,8)|YES|<NULL>",
            "post_fill_wallet_balance|decimal(20,8)|YES|<NULL>", "post_fill_balance_at|datetime|YES|<NULL>",
            "post_fill_balance_requested_at|datetime|YES|<NULL>"));
        when(mapper.positionCycleKeyColumns()).thenReturn(List.of(
            "quant_strategy_pre_dispatch_intent|position_cycle_key|varchar(36)|YES|<NULL>",
            "quant_strategy_order_intent|position_cycle_key|varchar(36)|YES|<NULL>"));
        when(mapper.financialEventTradeIdColumns()).thenReturn(List.of("quant_financial_event|exchange_trade_id"));
        when(mapper.financialEventTradeIdIndexes()).thenReturn(List.of(
            "quant_financial_event|1|credential_id,exchange_trade_id,symbol|BTREE|YES|1"));
        when(mapper.tradeCycleGenerationColumns()).thenReturn(TRADE_CYCLE_GENERATION_COLUMNS);
        when(mapper.tradeCycleGenerationIndexes()).thenReturn(TRADE_CYCLE_GENERATION_INDEXES);

        var error = assertThrows(IllegalStateException.class, new LiveSchemaStartupGuard(mapper)::verify);
        assertTrue(error.getMessage().contains("financialEventTradeIdIndexMissing=true"));
        assertTrue(error.getMessage().contains("V20261208_01__financial_event_exchange_trade_id.sql"));
    }

}
