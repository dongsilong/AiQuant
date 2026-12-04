package org.dromara.quant.execution;

import org.apache.ibatis.session.Configuration;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class StrategyPositionProjectionAuditTest {

    @Test
    void reconciliationDetectsProjectionCycleLinkMismatchWithoutMutation() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:projection_audit_" + UUID.randomUUID()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE ALIAS UTC_TIMESTAMP AS $$ java.time.LocalDateTime utcTimestamp(Integer... precision) { return java.time.LocalDateTime.ofInstant(java.time.Instant.now(), java.time.ZoneOffset.UTC); } $$");
        jdbc.execute("CREATE ALIAS DATE_FORMAT AS $$ String dateFormat(java.sql.Timestamp value, String format) { if (value == null) return null; String pattern = format.replace(\"%Y\", \"yyyy\").replace(\"%m\", \"MM\").replace(\"%d\", \"dd\").replace(\"%H\", \"HH\").replace(\"%i\", \"mm\").replace(\"%s\", \"ss\"); return value.toLocalDateTime().format(java.time.format.DateTimeFormatter.ofPattern(pattern)); } $$");
        jdbc.execute("""
            CREATE TABLE quant_trade_history_collection_lease (
              credential_id BIGINT, symbol VARCHAR(32), lease_until TIMESTAMP NOT NULL,
              last_complete_to TIMESTAMP, cursor_updated_at TIMESTAMP,
              PRIMARY KEY (credential_id, symbol))
            """);
        jdbc.update("INSERT INTO quant_trade_history_collection_lease VALUES (1,'BTCUSDT',TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2026-11-30 00:00:00')");
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_journal (
              credential_id BIGINT, symbol VARCHAR(32), exchange_trade_id BIGINT, exchange_order_id BIGINT,
              attribution_status VARCHAR(24), side VARCHAR(10), position_side VARCHAR(20),
              quantity DECIMAL(32,16), price DECIMAL(32,16), commission DECIMAL(32,16),
              commission_asset VARCHAR(20), realized_pnl DECIMAL(32,16), trade_time TIMESTAMP)
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_allocation (
              credential_id BIGINT, symbol VARCHAR(32), exchange_trade_id BIGINT, exchange_order_id BIGINT,
              strategy_id BIGINT, strategy_instance_id BIGINT, side VARCHAR(10),
              allocated_qty DECIMAL(32,16), allocated_price DECIMAL(32,16), allocated_fee DECIMAL(32,16),
              allocated_fee_asset VARCHAR(20), realized_pnl DECIMAL(32,16), trade_time TIMESTAMP)
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_order_intent (
              credential_id BIGINT, symbol VARCHAR(32), exchange_order_id BIGINT, strategy_id BIGINT,
              strategy_instance_id BIGINT, position_side VARCHAR(20), fill_role VARCHAR(10),
              exchange_side VARCHAR(10), position_cycle_key VARCHAR(64))
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade (
              credential_id BIGINT, symbol VARCHAR(32), exchange_trade_id BIGINT, exchange_order_id BIGINT,
              strategy_id BIGINT, strategy_instance_id BIGINT, side VARCHAR(10), position_side VARCHAR(20),
              quantity DECIMAL(32,16), price DECIMAL(32,16), commission DECIMAL(32,16),
              realized_pnl DECIMAL(32,16), trade_time TIMESTAMP)
            """);
        jdbc.execute("""
            CREATE TABLE quant_order (
              id BIGINT PRIMARY KEY, credential_id BIGINT, strategy_id BIGINT, strategy_instance_id BIGINT,
              symbol VARCHAR(32), exchange_order_id BIGINT, side VARCHAR(10), status VARCHAR(24),
              position_side VARCHAR(20), original_quantity DECIMAL(32,16), executed_quantity DECIMAL(32,16),
              average_price DECIMAL(32,16), price_tick_size_snapshot DECIMAL(32,16), updated_at TIMESTAMP)
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_position_inventory (
              credential_id BIGINT, symbol VARCHAR(32), strategy_instance_id BIGINT, position_side VARCHAR(10),
              strategy_id BIGINT, open_quantity DECIMAL(32,16), cost_basis DECIMAL(32,16),
              realized_pnl DECIMAL(32,16), commissions DECIMAL(32,16), commission_asset VARCHAR(20),
              cycle_number BIGINT, cycle_id BIGINT, last_trade_time TIMESTAMP, last_trade_id BIGINT)
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_position_state (
              instance_id BIGINT, position_cycle_key VARCHAR(64), position_qty DECIMAL(32,16),
              entry_price DECIMAL(32,16), realized_pnl DECIMAL(32,16))
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_position_cycle (
              id BIGINT PRIMARY KEY, credential_id BIGINT, symbol VARCHAR(32), strategy_instance_id BIGINT,
              position_side VARCHAR(10), cycle_number BIGINT, position_cycle_key VARCHAR(64),
              opened_at TIMESTAMP, closed_at TIMESTAMP)
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_position_fill_event (
              id BIGINT PRIMARY KEY, credential_id BIGINT, symbol VARCHAR(32), strategy_id BIGINT,
              strategy_instance_id BIGINT, cycle_id BIGINT, exchange_trade_id BIGINT, exchange_order_id BIGINT,
              position_side VARCHAR(10), fill_role VARCHAR(10), position_cycle_key VARCHAR(64),
              exchange_side VARCHAR(10), quantity DECIMAL(32,16), fill_price DECIMAL(32,16),
              commission DECIMAL(32,16), commission_asset VARCHAR(20), realized_pnl DECIMAL(32,16),
              trade_time TIMESTAMP, UNIQUE(credential_id,symbol,exchange_trade_id))
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_journal VALUES
              (1,'BTCUSDT',101,201,'ATTRIBUTED','BUY','LONG',1,10,0.1,'USDT',0,TIMESTAMP '2026-11-30 00:00:01')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation VALUES
              (1,'BTCUSDT',101,201,7,8,'BUY',1,10,0.1,'USDT',0,TIMESTAMP '2026-11-30 00:00:01')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent VALUES
              (1,'BTCUSDT',201,7,8,'LONG','OPEN','BUY','cycle-101')
            """);
        jdbc.update("""
            INSERT INTO quant_trade VALUES
              (1,'BTCUSDT',101,201,7,8,'BUY','LONG',1,10,0.1,0,TIMESTAMP '2026-11-30 00:00:01')
            """);
        jdbc.update("""
            INSERT INTO quant_order
  (id,credential_id,strategy_id,strategy_instance_id,symbol,exchange_order_id,side,status,position_side,original_quantity,executed_quantity,updated_at)
VALUES (501,1,7,8,'BTCUSDT',201,'BUY','FILLED','LONG',1,1,TIMESTAMP '2026-11-30 00:00:05')
            """);
        jdbc.update("UPDATE quant_order SET average_price=10,price_tick_size_snapshot=0.01 WHERE exchange_order_id=201");
        jdbc.update("""
            INSERT INTO quant_strategy_position_cycle VALUES
              (301,1,'BTCUSDT',8,'LONG',1,'wrong-cycle-key',TIMESTAMP '2026-11-30 00:00:01',NULL)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (401,1,'BTCUSDT',7,8,301,101,201,'LONG','OPEN','cycle-101','BUY',1,10,0.1,'USDT',0,TIMESTAMP '2026-11-30 00:00:01')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_inventory VALUES
              (1,'BTCUSDT',8,'LONG',7,1,10,0,0.1,'USDT',1,301,TIMESTAMP '2026-11-30 00:00:01',101)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_state VALUES
              (8,'wrong-cycle-key',1,10,0)
            """);

        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(new Configuration());
        factory.setMapperLocations(new PathMatchingResourcePatternResolver()
            .getResources("classpath*:mapper/quant/StrategyFillAllocationMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(StrategyFillAllocationMapper.class);
        var audit = new StrategyFillAuditService(mapper);

        var result = audit.reconcile(1L, "BTCUSDT", 20);

        assertEquals("INSTALLED", result.projectionStatus());
        assertEquals(1, result.projectionSampledCount());
        assertEquals(1L, result.projectionStatusCounts().get("PROJECTION_CYCLE_LINK_MISMATCH"));
        assertEquals("PROJECTION_CYCLE_LINK_MISMATCH", result.projectionRecords().getFirst().get("projection_reconciliation_status"));
        assertEquals("INVENTORY_CYCLE_KEY_MISMATCH", result.projectionRecords().getFirst().get("inventory_reconciliation_status"));
        assertEquals("RUNTIME_STATE_CONSISTENT", result.projectionRecords().getFirst().get("runtime_reconciliation_status"));
        assertEquals(1L, result.inventoryStatusCounts().get("INVENTORY_CYCLE_KEY_MISMATCH"));
        assertEquals(1L, result.runtimeStatusCounts().get("RUNTIME_STATE_CONSISTENT"));
        assertEquals("1", result.projectionCoverage().get("projection_event_count"));
        assertEquals("0", result.projectionCoverage().get("not_projected_source_identity_count"));
        assertEquals("1", result.projectionCoverage().get("inventory_record_count"));
        assertEquals("0", result.projectionCoverage().get("inventory_cycle_missing_count"));
        assertEquals("0", result.projectionCoverage().get("inventory_cycle_without_fill_events_count"));
        assertEquals("0", result.projectionCoverage().get("inventory_cycle_link_mismatch_count"));
        assertEquals("0", result.projectionCoverage().get("inventory_runtime_state_missing_count"));
        assertEquals("0", result.projectionCoverage().get("duplicate_fill_event_identity_group_count"));
        assertEquals("0", result.projectionCoverage().get("event_order_ambiguous_cycle_count"));
        assertEquals("0", result.projectionCoverage().get("duplicate_journal_identity_group_count"));
        assertEquals("0", result.projectionCoverage().get("duplicate_allocation_identity_group_count"));
        assertEquals("0", result.projectionCoverage().get("duplicate_account_trade_identity_group_count"));
        assertEquals("0", result.projectionCoverage().get("order_intent_duplicate_identity_group_count"));
        assertEquals("0", result.projectionCoverage().get("projection_order_scope_drift_group_count"));
        assertEquals("0", result.projectionCoverage().get("projection_order_missing_intent_group_count"));
        assertEquals("0", result.projectionCoverage().get("order_intent_projection_scope_mismatch_group_count"));
        assertEquals("0", result.projectionCoverage().get("allocation_order_scope_drift_group_count"));
        assertEquals("0", result.coverage().get("cross_ledger_order_id_mismatch_identity_count"));
        assertEquals("0", result.coverage().get("allocation_order_scope_drift_group_count"));
        assertEquals("0", result.coverage().get("account_order_scope_drift_group_count"));
        assertEquals("0", result.coverage().get("order_intent_scope_mismatch_group_count"));
        assertEquals("0", result.coverage().get("strategy_order_missing_local_order_count"));
        assertEquals("0", result.coverage().get("strategy_order_duplicate_local_order_count"));
        assertEquals("0", result.coverage().get("strategy_order_quantity_fact_unknown_count"));
        assertEquals("0", result.coverage().get("strategy_order_status_unknown_count"));
        assertEquals("0", result.coverage().get("strategy_order_average_price_unknown_count"));
        assertEquals("0", result.coverage().get("order_account_average_price_unknown_count"));
        assertEquals("0", result.coverage().get("order_allocation_average_price_unknown_count"));
        assertEquals("0", result.coverage().get("order_account_average_price_mismatch_count"));
        assertEquals("0", result.coverage().get("order_allocation_average_price_mismatch_count"));
        assertEquals("0", result.coverage().get("order_account_quote_notional_mismatch_count"));
        assertEquals("0", result.coverage().get("order_account_allocation_quote_notional_mismatch_count"));
        assertEquals("0", result.coverage().get("order_executed_quantity_exceeds_original_count"));
        assertEquals("0", result.coverage().get("order_filled_quantity_status_mismatch_count"));
        assertEquals("0", result.coverage().get("order_new_quantity_status_mismatch_count"));
        assertEquals("0", result.coverage().get("order_partial_quantity_status_mismatch_count"));
        assertEquals("0", result.coverage().get("order_account_fill_vs_executed_quantity_mismatch_count"));
        assertEquals("0", result.coverage().get("order_allocation_vs_account_fill_quantity_mismatch_count"));
        assertEquals("0", result.coverage().get("order_account_fill_exceeds_original_quantity_count"));
        assertEquals("0", result.coverage().get("order_rejected_quantity_status_mismatch_count"));
        assertEquals("0", result.coverage().get("order_fill_quantity_coverage_unknown_count"));
        assertEquals("CURRENT_INVENTORY_NOT_TRADE_SNAPSHOT", result.projectionCoverage().get("inventory_coverage_scope"));
        assertEquals(1L, result.sampledStatusCounts().get("CONSISTENT"));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM quant_strategy_position_fill_event", Long.class));
        assertEquals("wrong-cycle-key", jdbc.queryForObject(
            "SELECT position_cycle_key FROM quant_strategy_position_cycle WHERE id=301", String.class));

        jdbc.update("UPDATE quant_order SET original_quantity=0.5 WHERE exchange_order_id=201");
        var oversizedExecution = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", oversizedExecution.coverage().get("order_executed_quantity_exceeds_original_count"));
        assertEquals("1", oversizedExecution.coverage().get("order_filled_quantity_status_mismatch_count"));
        assertEquals("1", oversizedExecution.coverage().get("order_account_fill_exceeds_original_quantity_count"));

        jdbc.update("UPDATE quant_order SET original_quantity=1,executed_quantity=0.5,status='CANCELED' WHERE exchange_order_id=201");
        var canceledPartial = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("0", canceledPartial.coverage().get("order_executed_quantity_exceeds_original_count"));
        assertEquals("0", canceledPartial.coverage().get("order_filled_quantity_status_mismatch_count"));
        assertEquals("0", canceledPartial.coverage().get("order_partial_quantity_status_mismatch_count"));
        assertEquals("1", canceledPartial.coverage().get("order_account_fill_vs_executed_quantity_mismatch_count"));

        jdbc.update("UPDATE quant_order SET executed_quantity=0.1,status='REJECTED' WHERE exchange_order_id=201");
        var rejectedWithExecution = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", rejectedWithExecution.coverage().get("order_rejected_quantity_status_mismatch_count"));

        jdbc.update("UPDATE quant_order SET executed_quantity=1,status='FILLED' WHERE exchange_order_id=201");

        jdbc.update("UPDATE quant_order SET original_quantity=2,executed_quantity=1.25,status='PARTIALLY_FILLED' WHERE exchange_order_id=201");
        jdbc.update("""
            INSERT INTO quant_strategy_fill_journal VALUES
              (1,'BTCUSDT',117,201,'ATTRIBUTED','BUY','LONG',0.25,10,0.01,'USDT',0,TIMESTAMP '2026-11-30 00:00:06')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation VALUES
              (1,'BTCUSDT',117,201,7,8,'BUY',0.25,10,0.01,'USDT',0,TIMESTAMP '2026-11-30 00:00:06')
            """);
        jdbc.update("""
            INSERT INTO quant_trade VALUES
              (1,'BTCUSDT',117,201,7,8,'BUY','LONG',0.25,10,0.01,0,TIMESTAMP '2026-11-30 00:00:06')
            """);
        var multiplePartialFills = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("0", multiplePartialFills.coverage().get("order_partial_quantity_status_mismatch_count"));
        assertEquals("0", multiplePartialFills.coverage().get("order_account_fill_vs_executed_quantity_mismatch_count"));
        assertEquals("0", multiplePartialFills.coverage().get("order_allocation_vs_account_fill_quantity_mismatch_count"));
        assertEquals("0", multiplePartialFills.coverage().get("order_account_fill_exceeds_original_quantity_count"));
        jdbc.update("DELETE FROM quant_strategy_fill_journal WHERE exchange_trade_id=117");
        jdbc.update("DELETE FROM quant_strategy_fill_allocation WHERE exchange_trade_id=117");
        jdbc.update("DELETE FROM quant_trade WHERE exchange_trade_id=117");
        jdbc.update("UPDATE quant_order SET original_quantity=1,executed_quantity=1,status='FILLED' WHERE exchange_order_id=201");
        jdbc.update("UPDATE quant_trade SET quantity=0.75 WHERE exchange_trade_id=101");
        var ledgerQuantityDrift = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", ledgerQuantityDrift.coverage().get("order_allocation_vs_account_fill_quantity_mismatch_count"));
        jdbc.update("UPDATE quant_trade SET quantity=1 WHERE exchange_trade_id=101");

        jdbc.update("UPDATE quant_trade SET price=11 WHERE exchange_trade_id=101");
        var accountPriceDrift = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", accountPriceDrift.coverage().get("order_account_average_price_mismatch_count"));
        assertEquals("1", accountPriceDrift.coverage().get("order_account_quote_notional_mismatch_count"));
        assertEquals("1", accountPriceDrift.coverage().get("order_account_allocation_quote_notional_mismatch_count"));
        jdbc.update("UPDATE quant_trade SET price=10 WHERE exchange_trade_id=101");

        jdbc.update("UPDATE quant_trade SET price=NULL WHERE exchange_trade_id=101");
        var missingAccountFillPrice = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", missingAccountFillPrice.coverage().get("order_account_average_price_unknown_count"));
        assertEquals("0", missingAccountFillPrice.coverage().get("order_account_average_price_mismatch_count"));
        jdbc.update("UPDATE quant_trade SET price=10 WHERE exchange_trade_id=101");

        jdbc.update("UPDATE quant_strategy_fill_allocation SET allocated_price=NULL WHERE exchange_trade_id=101");
        var missingAllocationFillPrice = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", missingAllocationFillPrice.coverage().get("order_allocation_average_price_unknown_count"));
        assertEquals("0", missingAllocationFillPrice.coverage().get("order_allocation_average_price_mismatch_count"));
        jdbc.update("UPDATE quant_strategy_fill_allocation SET allocated_price=10 WHERE exchange_trade_id=101");

        jdbc.update("UPDATE quant_strategy_fill_allocation SET allocated_price=12 WHERE exchange_trade_id=101");
        var allocationPriceDrift = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", allocationPriceDrift.coverage().get("order_allocation_average_price_mismatch_count"));
        assertEquals("1", allocationPriceDrift.coverage().get("order_account_allocation_quote_notional_mismatch_count"));
        jdbc.update("UPDATE quant_strategy_fill_allocation SET allocated_price=10 WHERE exchange_trade_id=101");

        jdbc.update("UPDATE quant_order SET average_price=NULL,price_tick_size_snapshot=NULL WHERE exchange_order_id=201");
        var missingPriceFacts = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", missingPriceFacts.coverage().get("strategy_order_average_price_unknown_count"));
        assertEquals("0", missingPriceFacts.coverage().get("order_account_average_price_mismatch_count"));
        jdbc.update("UPDATE quant_order SET average_price=10,price_tick_size_snapshot=0.01 WHERE exchange_order_id=201");

        jdbc.update("UPDATE quant_strategy_position_cycle SET position_cycle_key='cycle-101' WHERE id=301");
        jdbc.update("UPDATE quant_strategy_position_state SET position_cycle_key='cycle-101' WHERE instance_id=8");
        var alignedInventory = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("INVENTORY_CONSISTENT", alignedInventory.projectionRecords().getFirst().get("inventory_reconciliation_status"));
        assertEquals("RUNTIME_STATE_CONSISTENT", alignedInventory.projectionRecords().getFirst().get("runtime_reconciliation_status"));
        assertEquals(1L, alignedInventory.inventoryStatusCounts().get("INVENTORY_CONSISTENT"));

        jdbc.update("UPDATE quant_strategy_position_inventory SET open_quantity=2 WHERE credential_id=1 AND symbol='BTCUSDT'");
        var inventoryDrift = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("INVENTORY_QUANTITY_MISMATCH", inventoryDrift.projectionRecords().getFirst().get("inventory_reconciliation_status"));
        assertEquals("RUNTIME_POSITION_QUANTITY_MISMATCH", inventoryDrift.projectionRecords().getFirst().get("runtime_reconciliation_status"));
        assertEquals(1L, inventoryDrift.inventoryStatusCounts().get("INVENTORY_QUANTITY_MISMATCH"));
        assertEquals(1L, inventoryDrift.runtimeStatusCounts().get("RUNTIME_POSITION_QUANTITY_MISMATCH"));

        jdbc.update("UPDATE quant_strategy_position_inventory SET open_quantity=1,cost_basis=9 WHERE credential_id=1 AND symbol='BTCUSDT'");
        assertEquals("INVENTORY_COST_BASIS_MISMATCH", audit.reconcile(1L, "BTCUSDT", 20).projectionRecords().getFirst().get("inventory_reconciliation_status"));
        jdbc.update("UPDATE quant_strategy_position_inventory SET cost_basis=10,realized_pnl=1 WHERE credential_id=1 AND symbol='BTCUSDT'");
        assertEquals("INVENTORY_REALIZED_PNL_MISMATCH", audit.reconcile(1L, "BTCUSDT", 20).projectionRecords().getFirst().get("inventory_reconciliation_status"));
        jdbc.update("UPDATE quant_strategy_position_inventory SET realized_pnl=0,commissions=0.2 WHERE credential_id=1 AND symbol='BTCUSDT'");
        assertEquals("INVENTORY_COMMISSION_TOTAL_MISMATCH", audit.reconcile(1L, "BTCUSDT", 20).projectionRecords().getFirst().get("inventory_reconciliation_status"));
        jdbc.update("UPDATE quant_strategy_position_inventory SET commissions=0.1,commission_asset='BNB' WHERE credential_id=1 AND symbol='BTCUSDT'");
        assertEquals("INVENTORY_COMMISSION_ASSET_MISMATCH", audit.reconcile(1L, "BTCUSDT", 20).projectionRecords().getFirst().get("inventory_reconciliation_status"));
        jdbc.update("UPDATE quant_strategy_position_inventory SET commission_asset='USDT',last_trade_id=102 WHERE credential_id=1 AND symbol='BTCUSDT'");
        assertEquals("INVENTORY_LAST_FILL_IDENTITY_MISMATCH", audit.reconcile(1L, "BTCUSDT", 20).projectionRecords().getFirst().get("inventory_reconciliation_status"));
        jdbc.update("UPDATE quant_strategy_position_inventory SET last_trade_id=101,strategy_id=9 WHERE credential_id=1 AND symbol='BTCUSDT'");
        assertEquals("INVENTORY_STRATEGY_MISMATCH", audit.reconcile(1L, "BTCUSDT", 20).projectionRecords().getFirst().get("inventory_reconciliation_status"));
        jdbc.update("UPDATE quant_strategy_position_inventory SET strategy_id=7 WHERE credential_id=1 AND symbol='BTCUSDT'");
        jdbc.update("""
            INSERT INTO quant_strategy_fill_journal VALUES
              (1,'BTCUSDT',102,202,'ATTRIBUTED','SELL','LONG',1,11,0.1,'USDT',1,TIMESTAMP '2026-11-30 00:00:02')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation VALUES
              (1,'BTCUSDT',102,202,7,8,'SELL',1,11,0.1,'USDT',1,TIMESTAMP '2026-11-30 00:00:02')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent VALUES
              (1,'BTCUSDT',202,7,8,'LONG','CLOSE','SELL','cycle-101')
            """);
        jdbc.update("""
            INSERT INTO quant_trade VALUES
              (1,'BTCUSDT',102,202,7,8,'SELL','LONG',1,11,0.1,1,TIMESTAMP '2026-11-30 00:00:02')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (402,1,'BTCUSDT',7,8,301,102,202,'LONG','CLOSE','cycle-101','SELL',1,11,0.1,'USDT',1,TIMESTAMP '2026-11-30 00:00:02')
            """);
        jdbc.update("UPDATE quant_strategy_position_cycle SET closed_at=TIMESTAMP '2026-11-30 00:00:02' WHERE id=301");
        jdbc.update("""
            UPDATE quant_strategy_position_inventory
            SET open_quantity=0,cost_basis=0,realized_pnl=1,commissions=0.2,cycle_id=NULL,
                last_trade_time=TIMESTAMP '2026-11-30 00:00:02',last_trade_id=102
            WHERE credential_id=1 AND symbol='BTCUSDT'
            """);
        jdbc.update("UPDATE quant_strategy_position_state SET position_qty=0,entry_price=NULL,realized_pnl=1 WHERE instance_id=8");
        var closedInventory = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals(2, closedInventory.projectionSampledCount());
        assertEquals(1L, closedInventory.inventoryStatusCounts().get("INVENTORY_CONSISTENT"));
        assertEquals(1L, closedInventory.runtimeStatusCounts().get("RUNTIME_STATE_CONSISTENT"));
        assertEquals(0, BigDecimal.ZERO.compareTo(jdbc.queryForObject(
            "SELECT open_quantity FROM quant_strategy_position_inventory WHERE credential_id=1", BigDecimal.class)));
        assertNull(jdbc.queryForObject("SELECT cycle_id FROM quant_strategy_position_inventory WHERE credential_id=1", Long.class));
        assertNotNull(jdbc.queryForObject("SELECT closed_at FROM quant_strategy_position_cycle WHERE id=301", java.sql.Timestamp.class));

        jdbc.update("""
            INSERT INTO quant_strategy_order_intent VALUES
              (1,'BTCUSDT',203,7,8,'LONG','OPEN','BUY','cycle-103')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_journal VALUES
              (1,'BTCUSDT',103,203,'ATTRIBUTED','BUY','LONG',1,20,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:03')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation VALUES
              (1,'BTCUSDT',103,203,7,8,'BUY',1,20,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:03')
            """);
        jdbc.update("""
            INSERT INTO quant_trade VALUES
              (1,'BTCUSDT',103,203,7,8,'BUY','LONG',1,20,0.01,0,TIMESTAMP '2026-11-30 00:00:03')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_cycle VALUES
              (302,1,'BTCUSDT',8,'LONG',2,'cycle-103',TIMESTAMP '2026-11-30 00:00:03',NULL)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (403,1,'BTCUSDT',7,8,302,103,203,'LONG','OPEN','cycle-103','BUY',1,20,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:03')
            """);
        jdbc.update("""
            UPDATE quant_strategy_position_inventory
            SET open_quantity=1,cost_basis=20,realized_pnl=0,commissions=0.01,commission_asset='BNB',
                cycle_number=2,cycle_id=302,last_trade_time=TIMESTAMP '2026-11-30 00:00:03',last_trade_id=103
            WHERE credential_id=1 AND symbol='BTCUSDT'
            """);
        jdbc.update("UPDATE quant_strategy_position_state SET position_cycle_key='cycle-103',position_qty=1,entry_price=20,realized_pnl=0 WHERE instance_id=8");
        var nextCycle = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals(3, nextCycle.projectionSampledCount());
        assertEquals("NOT_CURRENT_INVENTORY_CYCLE", nextCycle.projectionRecords().getFirst().get("inventory_reconciliation_status"));
        assertEquals("NOT_CURRENT_INVENTORY_CYCLE", nextCycle.projectionRecords().getFirst().get("runtime_reconciliation_status"));
        assertEquals("INVENTORY_CONSISTENT", nextCycle.projectionRecords().getLast().get("inventory_reconciliation_status"));
        assertEquals("RUNTIME_STATE_CONSISTENT", nextCycle.projectionRecords().getLast().get("runtime_reconciliation_status"));
        assertEquals(1L, nextCycle.inventoryStatusCounts().get("INVENTORY_CONSISTENT"));
        assertEquals("302", String.valueOf(nextCycle.projectionRecords().getLast().get("latest_cycle_id")));
        assertEquals("BNB", nextCycle.projectionRecords().getLast().get("inventory_event_fee_asset"));

        jdbc.update("""
            INSERT INTO quant_strategy_order_intent VALUES
              (1,'BTCUSDT',204,7,8,'LONG','OPEN','BUY','cycle-103')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_journal VALUES
              (1,'BTCUSDT',90,204,'ATTRIBUTED','BUY','LONG',0.1,20,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:04')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation VALUES
              (1,'BTCUSDT',90,204,7,8,'BUY',0.1,20,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:04')
            """);
        jdbc.update("""
            INSERT INTO quant_trade VALUES
              (1,'BTCUSDT',90,204,7,8,'BUY','LONG',0.1,20,0.01,0,TIMESTAMP '2026-11-30 00:00:04')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (404,1,'BTCUSDT',7,8,302,90,204,'LONG','OPEN','cycle-103','BUY',0.1,20,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:04')
            """);
        jdbc.update("""
            UPDATE quant_strategy_position_inventory
            SET open_quantity=1.1,cost_basis=22,commissions=0.02,
                last_trade_time=TIMESTAMP '2026-11-30 00:00:04',last_trade_id=90
            WHERE credential_id=1 AND symbol='BTCUSDT'
            """);
        jdbc.update("UPDATE quant_strategy_position_state SET position_qty=1.1,entry_price=20 WHERE instance_id=8");
        var nonMonotonicTradeId = audit.reconcile(1L, "BTCUSDT", 20);
        var latestIdentity = nonMonotonicTradeId.projectionRecords().stream()
            .filter(row -> "90".equals(String.valueOf(row.get("exchange_trade_id")))).findFirst().orElseThrow();
        assertEquals("90", String.valueOf(latestIdentity.get("inventory_event_latest_trade_id")));
        assertEquals(java.sql.Timestamp.valueOf("2026-11-30 00:00:04"), latestIdentity.get("inventory_event_latest_trade_time"));
        assertEquals("INVENTORY_CONSISTENT", latestIdentity.get("inventory_reconciliation_status"));

        jdbc.update("UPDATE quant_strategy_position_fill_event SET trade_time=TIMESTAMP '2026-11-30 00:00:03' WHERE exchange_trade_id=90");
        jdbc.update("UPDATE quant_strategy_position_inventory SET last_trade_time=TIMESTAMP '2026-11-30 00:00:03',last_trade_id=103 WHERE credential_id=1");
        var sameTimestamp = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("INVENTORY_EVENT_ORDER_UNVERIFIABLE",
            sameTimestamp.projectionRecords().stream()
                .filter(row -> "90".equals(String.valueOf(row.get("exchange_trade_id")))).findFirst().orElseThrow()
                .get("inventory_reconciliation_status"));
        assertEquals("1", sameTimestamp.projectionCoverage().get("event_order_ambiguous_cycle_count"));

        jdbc.update("""
            INSERT INTO quant_strategy_position_cycle VALUES
              (304,1,'BTCUSDT',8,'LONG',4,'cycle-104',TIMESTAMP '2026-11-30 00:00:05',NULL)
            """);
        var cycleNumberGap = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", cycleNumberGap.projectionCoverage().get("cycle_number_gap_group_count"));

        jdbc.update("DELETE FROM quant_strategy_position_fill_event WHERE exchange_trade_id IN (101,102,103,90)");
        var missingProjection = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("NOT_PROJECTED", missingProjection.projectionRecords().getFirst().get("projection_reconciliation_status"));
        assertEquals("NOT_APPLICABLE_NOT_PROJECTED", missingProjection.projectionRecords().getFirst().get("inventory_reconciliation_status"));
        assertEquals("NOT_APPLICABLE_NOT_PROJECTED", missingProjection.projectionRecords().getFirst().get("runtime_reconciliation_status"));
        assertEquals("3", missingProjection.projectionCoverage().get("not_projected_source_identity_count"));
        assertEquals("1", missingProjection.projectionCoverage().get("inventory_cycle_without_fill_events_count"));
        assertEquals("3", missingProjection.projectionCoverage().get("all_cycles_without_fill_events_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("duplicate_cycle_number_group_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("fill_event_missing_or_mismatched_cycle_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("fill_event_outside_cycle_time_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("cycle_event_terminal_quantity_mismatch_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("cycle_event_identity_key_mismatch_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("cycle_event_open_time_mismatch_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("cycle_event_close_time_mismatch_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("cycle_event_close_exceeds_open_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("cycle_event_reopened_after_flat_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("cycle_event_invalid_fill_role_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("cycle_event_fill_side_role_mismatch_count"));
        assertEquals("0", missingProjection.projectionCoverage().get("duplicate_runtime_state_group_count"));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM quant_strategy_position_fill_event", Long.class));

        jdbc.update("""
            INSERT INTO quant_strategy_position_cycle VALUES
              (999,1,'BTCUSDT',8,'LONG',2,'duplicate-cycle-2',TIMESTAMP '2026-11-30 00:00:04',NULL)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (499,1,'BTCUSDT',7,8,998,104,204,'LONG','OPEN','missing-cycle','BUY',1,21,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:05')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_cycle VALUES
              (997,1,'BTCUSDT',8,'LONG',5,'cycle-997',TIMESTAMP '2026-11-30 00:00:04',TIMESTAMP '2026-11-30 00:00:06')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (497,1,'BTCUSDT',7,8,997,105,205,'LONG','OPEN','wrong-cycle-key','BUY',1,21,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:05')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_cycle VALUES
              (996,1,'BTCUSDT',8,'LONG',6,'cycle-996',TIMESTAMP '2026-11-30 00:00:08',TIMESTAMP '2026-11-30 00:00:10')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (496,1,'BTCUSDT',7,8,996,106,206,'LONG','OPEN','cycle-996','BUY',1,21,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:08')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (495,1,'BTCUSDT',7,8,996,107,207,'LONG','CLOSE','cycle-996','BUY',1.5,22,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:09')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (494,1,'BTCUSDT',7,8,996,108,208,'LONG','OPEN','cycle-996','BUY',0.5,23,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:10')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_cycle VALUES
              (994,1,'BTCUSDT',8,'LONG',7,'cycle-994',TIMESTAMP '2026-11-30 00:00:11',TIMESTAMP '2026-11-30 00:00:14')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (493,1,'BTCUSDT',7,8,994,109,209,'LONG','OPEN','cycle-994','BUY',1,24,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:11')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (492,1,'BTCUSDT',7,8,994,110,210,'LONG','CLOSE','cycle-994','SELL',1,24,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:12')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (491,1,'BTCUSDT',7,8,994,111,211,'LONG','OPEN','cycle-994','BUY',1,25,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:13')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (490,1,'BTCUSDT',7,8,994,112,212,'LONG','CLOSE','cycle-994','SELL',1,25,0.01,'BNB',0,TIMESTAMP '2026-11-30 00:00:14')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_state VALUES
              (8,'cycle-103',1,20,0)
            """);
        var structuralDrift = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", structuralDrift.projectionCoverage().get("duplicate_cycle_number_group_count"));
        assertEquals("3", structuralDrift.projectionCoverage().get("all_cycles_without_fill_events_count"));
        assertEquals("1", structuralDrift.projectionCoverage().get("fill_event_missing_or_mismatched_cycle_count"));
        assertEquals("1", structuralDrift.projectionCoverage().get("cycle_event_terminal_quantity_mismatch_count"));
        assertEquals("1", structuralDrift.projectionCoverage().get("cycle_event_identity_key_mismatch_count"));
        assertEquals("1", structuralDrift.projectionCoverage().get("cycle_event_open_time_mismatch_count"));
        assertEquals("1", structuralDrift.projectionCoverage().get("cycle_event_close_time_mismatch_count"));
        assertEquals("1", structuralDrift.projectionCoverage().get("cycle_event_close_exceeds_open_count"));
        assertEquals("1", structuralDrift.projectionCoverage().get("cycle_event_reopened_after_flat_count"));
        assertEquals("0", structuralDrift.projectionCoverage().get("cycle_event_invalid_fill_role_count"));
        assertEquals("1", structuralDrift.projectionCoverage().get("cycle_event_fill_side_role_mismatch_count"));
        assertEquals("1", structuralDrift.projectionCoverage().get("duplicate_runtime_state_group_count"));

        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (489,1,'BTCUSDT',9,9,301,113,201,'SHORT','OPEN','cycle-other','SELL',1,11,0.01,'USDT',0,TIMESTAMP '2026-11-30 00:00:15')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_position_fill_event VALUES
              (488,1,'BTCUSDT',7,8,301,114,999,'LONG','OPEN','cycle-101','BUY',1,12,0.01,'USDT',0,TIMESTAMP '2026-11-30 00:00:16')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation VALUES
              (1,'BTCUSDT',113,201,9,9,'SELL',1,11,0.01,'USDT',0,TIMESTAMP '2026-11-30 00:00:15')
            """);
        jdbc.update("""
            INSERT INTO quant_trade VALUES
              (1,'BTCUSDT',113,201,9,9,'SELL','SHORT',1,11,0.01,0,TIMESTAMP '2026-11-30 00:00:15')
            """);
        var orderScopeDrift = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("0", orderScopeDrift.projectionCoverage().get("order_intent_duplicate_identity_group_count"));
        assertEquals("1", orderScopeDrift.projectionCoverage().get("projection_order_scope_drift_group_count"));
        assertEquals("1", orderScopeDrift.projectionCoverage().get("projection_order_missing_intent_group_count"));
        assertEquals("1", orderScopeDrift.projectionCoverage().get("order_intent_projection_scope_mismatch_group_count"));
        assertEquals("1", orderScopeDrift.projectionCoverage().get("allocation_order_scope_drift_group_count"));
        assertEquals("1", orderScopeDrift.coverage().get("allocation_order_scope_drift_group_count"));
        assertEquals("1", orderScopeDrift.coverage().get("account_order_scope_drift_group_count"));
        assertEquals("1", orderScopeDrift.coverage().get("order_intent_scope_mismatch_group_count"));

        jdbc.update("""
            INSERT INTO quant_strategy_order_intent VALUES
              (1,'BTCUSDT',208,7,8,'LONG','OPEN','BUY','cycle-208')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation VALUES
              (1,'BTCUSDT',116,208,7,8,'BUY',1,10,0.01,'USDT',0,TIMESTAMP '2026-11-30 00:00:18')
            """);
        jdbc.update("""
            INSERT INTO quant_trade VALUES
              (1,'BTCUSDT',116,208,7,8,'BUY','BOTH',1,10,0.01,0,TIMESTAMP '2026-11-30 00:00:18')
            """);
        var oneWayPosition = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", oneWayPosition.coverage().get("order_intent_scope_mismatch_group_count"));

        jdbc.update("""
            INSERT INTO quant_strategy_fill_journal VALUES
              (1,'BTCUSDT',115,205,'ATTRIBUTED','BUY','LONG',1,10,0.01,'USDT',0,TIMESTAMP '2026-11-30 00:00:17')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation VALUES
              (1,'BTCUSDT',115,206,7,8,'BUY',1,10,0.01,'USDT',0,TIMESTAMP '2026-11-30 00:00:17')
            """);
        jdbc.update("""
            INSERT INTO quant_trade VALUES
              (1,'BTCUSDT',115,207,7,8,'BUY','LONG',1,10,0.01,0,TIMESTAMP '2026-11-30 00:00:17')
            """);
        var crossLedgerOrderMismatch = audit.reconcile(1L, "BTCUSDT", 20);
        assertEquals("1", crossLedgerOrderMismatch.coverage().get("cross_ledger_order_id_mismatch_identity_count"));

        jdbc.update("""
            INSERT INTO quant_strategy_order_intent VALUES
              (1,'BTCUSDT',201,9,99,'SHORT','CLOSE','SELL','cycle-other')
            """);
        var duplicateIntent = audit.reconcile(1L, "BTCUSDT", 20);
        var duplicateIntentProjection = duplicateIntent.projectionRecords().stream()
            .filter(row -> "113".equals(String.valueOf(row.get("exchange_trade_id"))))
            .findFirst().orElseThrow();
        assertEquals("PROJECTION_DUPLICATE_ORDER_INTENT", duplicateIntentProjection.get("projection_reconciliation_status"));
        assertEquals("1", duplicateIntent.projectionCoverage().get("order_intent_duplicate_identity_group_count"));
        jdbc.update("DELETE FROM quant_strategy_order_intent WHERE exchange_order_id=201 AND strategy_instance_id=99");

        jdbc.update("""
            INSERT INTO quant_strategy_fill_journal VALUES
              (1,'BTCUSDT',113,201,'ATTRIBUTED','SELL','SHORT',1,11,0.01,'USDT',0,TIMESTAMP '2026-11-30 00:00:15')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_journal VALUES
              (1,'BTCUSDT',113,201,'ATTRIBUTED','SELL','SHORT',1,11,0.01,'USDT',0,TIMESTAMP '2026-11-30 00:00:15')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation VALUES
              (1,'BTCUSDT',113,201,9,9,'SELL',1,11,0.01,'USDT',0,TIMESTAMP '2026-11-30 00:00:15')
            """);
        jdbc.update("""
            INSERT INTO quant_trade VALUES
              (1,'BTCUSDT',113,201,9,9,'SELL','SHORT',1,11,0.01,0,TIMESTAMP '2026-11-30 00:00:15')
            """);
        jdbc.update("""
            INSERT INTO quant_trade VALUES
              (1,'BTCUSDT',113,201,9,9,'SELL','SHORT',1,11,0.01,0,TIMESTAMP '2026-11-30 00:00:15')
            """);
        var duplicateLedgerRows = audit.reconcile(1L, "BTCUSDT", 20);
        var duplicateProjection = duplicateLedgerRows.projectionRecords().stream()
            .filter(row -> "113".equals(String.valueOf(row.get("exchange_trade_id"))))
            .findFirst().orElseThrow();
        assertEquals("PROJECTION_DUPLICATE_JOURNAL_IDENTITY", duplicateProjection.get("projection_reconciliation_status"));
        assertEquals("1", duplicateLedgerRows.projectionCoverage().get("duplicate_journal_identity_group_count"));
        assertEquals("1", duplicateLedgerRows.projectionCoverage().get("duplicate_allocation_identity_group_count"));
        assertEquals("1", duplicateLedgerRows.projectionCoverage().get("duplicate_account_trade_identity_group_count"));
    }
}
