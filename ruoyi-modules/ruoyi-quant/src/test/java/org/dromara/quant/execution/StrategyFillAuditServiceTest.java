package org.dromara.quant.execution;

import cn.dev33.satoken.annotation.SaCheckPermission;
import org.apache.ibatis.session.Configuration;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.web.bind.annotation.GetMapping;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class StrategyFillAuditServiceTest {
    @Test
    void optionalProjectionSchemaControlsInstanceEntryReadiness() {
        var mapper = org.mockito.Mockito.mock(StrategyFillAllocationMapper.class);
        var audit = new StrategyFillAuditService(mapper);
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(8L);
        instance.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        instance.setFillProjectionVerifiedThrough(LocalDateTime.now(ZoneOffset.UTC));
        instance.setFillProjectionStatus("PENDING");

        org.mockito.Mockito.when(mapper.countPositionProjectionTables()).thenReturn(0, 1, 2, 3, 3, 3, 3);
        org.mockito.Mockito.when(mapper.selectFillProjectionStatus(8L)).thenReturn("PENDING", "READY", "READY", "BLOCKED");
        assertTrue(audit.isPositionProjectionReady(instance));
        assertFalse(audit.isPositionProjectionReady(instance));
        assertFalse(audit.isPositionProjectionReady(instance));
        assertFalse(audit.isPositionProjectionReady(instance));
        instance.setFillProjectionStatus("READY");
        org.mockito.Mockito.when(mapper.countUnprojectedStrategyFills(8L)).thenReturn(1);
        assertFalse(audit.isPositionProjectionReady(instance));
        org.mockito.Mockito.verify(mapper).markProjectionReplayPending(8L);
        org.mockito.Mockito.when(mapper.countUnprojectedStrategyFills(8L)).thenReturn(0);
        assertTrue(audit.isPositionProjectionReady(instance));
        instance.setFillProjectionStatus("BLOCKED");
        assertFalse(audit.isPositionProjectionReady(instance));
    }

    @Test
    void runtimeStatusGateDoesNotRunFullLedgerCoverageScan() {
        var mapper = org.mockito.Mockito.mock(StrategyFillAllocationMapper.class);
        var audit = new StrategyFillAuditService(mapper);
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(8L);
        instance.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        instance.setFillProjectionVerifiedThrough(LocalDateTime.now(ZoneOffset.UTC));
        org.mockito.Mockito.when(mapper.countPositionProjectionTables()).thenReturn(3);
        org.mockito.Mockito.when(mapper.selectFillProjectionStatus(8L)).thenReturn("READY");

        assertTrue(audit.isPositionProjectionStatusReady(instance));
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never()).countUnprojectedStrategyFills(8L);
    }

    @Test
    void readyStatusWithoutPersistedHistoryBoundaryCannotEnableEntries() {
        var mapper = org.mockito.Mockito.mock(StrategyFillAllocationMapper.class);
        var audit = new StrategyFillAuditService(mapper);
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(8L);
        instance.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        org.mockito.Mockito.when(mapper.countPositionProjectionTables()).thenReturn(3);
        org.mockito.Mockito.when(mapper.selectFillProjectionStatus(8L)).thenReturn("READY");

        assertFalse(audit.isPositionProjectionStatusReady(instance));
        assertFalse(audit.isPositionProjectionReady(instance));
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.times(2)).blockStaleProjection(8L);
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never()).countUnprojectedStrategyFills(8L);
    }

    @Test
    void legacyInstanceWithoutCreationTimeCannotRemainProjectionReady() {
        var mapper = org.mockito.Mockito.mock(StrategyFillAllocationMapper.class);
        var audit = new StrategyFillAuditService(mapper);
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(8L);
        org.mockito.Mockito.when(mapper.countPositionProjectionTables()).thenReturn(3);

        assertFalse(audit.isPositionProjectionStatusReady(instance));
        assertFalse(audit.isPositionProjectionReady(instance));
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.times(2)).blockStaleProjection(8L);
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never()).selectFillProjectionStatus(8L);
    }

    @Test
    void readyProjectionCannotClaimCoverageBeforeInstanceCreation() {
        var mapper = org.mockito.Mockito.mock(StrategyFillAllocationMapper.class);
        var audit = new StrategyFillAuditService(mapper);
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        LocalDateTime createdAt = LocalDateTime.now(ZoneOffset.UTC);
        instance.setId(8L);
        instance.setCreatedAt(createdAt);
        instance.setFillProjectionVerifiedThrough(createdAt.minusSeconds(1));
        org.mockito.Mockito.when(mapper.countPositionProjectionTables()).thenReturn(3);
        org.mockito.Mockito.when(mapper.selectFillProjectionStatus(8L)).thenReturn("READY");

        assertFalse(audit.isPositionProjectionStatusReady(instance));
        org.mockito.Mockito.verify(mapper).blockStaleProjection(8L);
    }

    @Test
    void bootstrapCanResumePendingOrInterruptedProjectionButNotBlockedInstances() {
        var mapper = org.mockito.Mockito.mock(StrategyFillAllocationMapper.class);
        var audit = new StrategyFillAuditService(mapper);
        var instance = new org.dromara.quant.strategy.domain.QuantStrategyInstance();
        instance.setId(8L);
        instance.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        org.mockito.Mockito.when(mapper.countPositionProjectionTables()).thenReturn(3);
        org.mockito.Mockito.when(mapper.selectFillProjectionStatus(8L))
            .thenReturn("PENDING", "REBUILDING", "BLOCKED");

        assertTrue(audit.isPositionProjectionBootstrapPending(instance));
        assertTrue(audit.isPositionProjectionBootstrapPending(instance));
        assertFalse(audit.isPositionProjectionBootstrapPending(instance));
    }

    @Test
    void readinessDetectsMissingProjectionEventsIncludingLateOutOfOrderFills() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:projection_readiness_" + UUID.randomUUID()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        installMysqlFunctions(jdbc);
        jdbc.execute("CREATE TABLE quant_strategy_instance (id BIGINT PRIMARY KEY, fill_projection_status VARCHAR(16), fill_projection_trade_time TIMESTAMP, fill_projection_trade_id BIGINT)");
        jdbc.update("INSERT INTO quant_strategy_instance VALUES (8,'READY',NULL,NULL)");
        jdbc.execute("CREATE TABLE quant_trade (credential_id BIGINT, symbol VARCHAR(32), exchange_order_id BIGINT, exchange_trade_id BIGINT, trade_time TIMESTAMP, strategy_instance_id BIGINT)");
        jdbc.execute("CREATE TABLE quant_strategy_fill_journal (credential_id BIGINT, symbol VARCHAR(32), exchange_order_id BIGINT, exchange_trade_id BIGINT, trade_time TIMESTAMP)");
        jdbc.execute("CREATE TABLE quant_order (credential_id BIGINT, symbol VARCHAR(32), exchange_order_id BIGINT, strategy_instance_id BIGINT)");
        jdbc.execute("CREATE TABLE quant_strategy_order_intent (credential_id BIGINT, symbol VARCHAR(32), exchange_order_id BIGINT, strategy_instance_id BIGINT)");
        jdbc.execute("CREATE TABLE quant_strategy_position_fill_event (credential_id BIGINT, symbol VARCHAR(32), exchange_trade_id BIGINT, trade_time TIMESTAMP, strategy_instance_id BIGINT)");
        jdbc.update("INSERT INTO quant_trade VALUES (1,'BTCUSDT',201,100,TIMESTAMP '2026-11-30 00:00:01',8)");

        var conf = new Configuration();
        conf.addMapper(StrategyFillAllocationMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(conf);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/quant/StrategyFillAllocationMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(StrategyFillAllocationMapper.class);

        assertEquals(1, mapper.countUnprojectedStrategyFills(8L));
        assertEquals(1, mapper.markProjectionReplayPending(8L));
        assertEquals("PENDING", jdbc.queryForObject(
            "SELECT fill_projection_status FROM quant_strategy_instance WHERE id=8", String.class));
        jdbc.update("INSERT INTO quant_strategy_position_fill_event VALUES (1,'BTCUSDT',100,TIMESTAMP '2026-11-30 00:00:01',8)");
        jdbc.update("UPDATE quant_strategy_instance SET fill_projection_trade_time=TIMESTAMP '2026-11-30 00:00:01', fill_projection_trade_id=100 WHERE id=8");
        assertEquals(0, mapper.countUnprojectedStrategyFills(8L));

        jdbc.update("INSERT INTO quant_trade VALUES (1,'BTCUSDT',202,99,TIMESTAMP '2026-11-29 23:59:59',8)");
        assertEquals(1, mapper.countUnprojectedStrategyFills(8L));

        jdbc.update("INSERT INTO quant_order VALUES (1,'BTCUSDT',203,8)");
        jdbc.update("INSERT INTO quant_strategy_fill_journal VALUES (1,'BTCUSDT',203,101,TIMESTAMP '2026-11-30 00:00:02')");
        assertEquals(2, mapper.countUnprojectedStrategyFills(8L));
    }

    @Test
    void auditedTotalsUseExactVerifiedFillsAndNeverClaimLivePositionSize() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:fill_audit_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        installMysqlFunctions(jdbc);
        jdbc.execute("""
            CREATE TABLE quant_trade_history_collection_lease (
              credential_id BIGINT, symbol VARCHAR(32), lease_until TIMESTAMP NOT NULL,
              last_complete_to TIMESTAMP, cursor_updated_at TIMESTAMP,
              PRIMARY KEY (credential_id, symbol))
            """);
        jdbc.update("INSERT INTO quant_trade_history_collection_lease VALUES (1,'BTCUSDT',TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2026-11-30 00:00:00')");
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_allocation(
              id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL,
              strategy_id BIGINT NOT NULL, strategy_instance_id BIGINT NOT NULL,
              symbol VARCHAR(32), side VARCHAR(8), allocated_qty DECIMAL(38,16),
              allocated_price DECIMAL(38,16), allocated_fee DECIMAL(38,16),
              allocated_fee_asset VARCHAR(20),
              realized_pnl DECIMAL(38,16))
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation VALUES
              (1,9007199254740993,10,20,'BTCUSDT','BUY',0.125,60000.12,0.50,'USDT',0.00),
              (2,9007199254740993,10,20,'BTCUSDT','SELL',0.050,61000.50,0.20,'USDT',47.50),
              (3,9007199254740993,10,21,'BTCUSDT','BUY',100,60000.12,50,'USDT',0),
              (4,9007199254740993,10,20,'ETHUSDT','BUY',5,100,1,'USDT',0),
              (5,9007199254740993,10,20,'牛来USDT','BUY',2,100,0.1,'USDT',0)
            """);
        var conf = new Configuration();
        conf.addMapper(StrategyFillAllocationMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(conf);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/quant/StrategyFillAllocationMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(StrategyFillAllocationMapper.class);
        var audit = new StrategyFillAuditService(mapper);
        var totals = audit.summarize(9007199254740993L, 10L, 20L, "btcusdt");
        assertEquals("9007199254740993", totals.credentialId());
        assertEquals("2", totals.fillCount());
        assertEquals("USDT", totals.feeAsset());
        assertEquals(0, new BigDecimal("0.125").compareTo(new BigDecimal(totals.boughtQty())));
        assertEquals(0, new BigDecimal("0.050").compareTo(new BigDecimal(totals.soldQty())));
        assertEquals(0, new BigDecimal("0.70").compareTo(new BigDecimal(totals.totalFees())));
        assertEquals(1, totals.feeBreakdown().size());
        assertEquals("USDT", totals.feeBreakdown().getFirst().asset());
        assertEquals(0, new BigDecimal("0.70").compareTo(new BigDecimal(totals.feeBreakdown().getFirst().amount())));
        assertEquals(0, new BigDecimal("47.50").compareTo(new BigDecimal(totals.realizedPnl())));
        assertEquals("LIFETIME_VERIFIED_FILLS_NOT_OPEN_POSITION", totals.allocationScope());
        jdbc.update("UPDATE quant_strategy_fill_allocation SET allocated_fee_asset='BNB' WHERE id=2");
        var mixedFees = audit.summarize(9007199254740993L, 10L, 20L, "BTCUSDT");
        assertNull(mixedFees.totalFees());
        assertNull(mixedFees.feeAsset());
        assertEquals(2, mixedFees.feeBreakdown().size());
        assertEquals("BNB", mixedFees.feeBreakdown().getFirst().asset());
        assertEquals(0, new BigDecimal("0.20").compareTo(new BigDecimal(mixedFees.feeBreakdown().getFirst().amount())));
        assertEquals("USDT", mixedFees.feeBreakdown().get(1).asset());
        jdbc.update("UPDATE quant_strategy_fill_allocation SET allocated_fee_asset='' WHERE id=2");
        var unknownFee = audit.summarize(9007199254740993L, 10L, 20L, "BTCUSDT");
        assertEquals("UNKNOWN", unknownFee.feeBreakdown().getFirst().asset());
        assertNull(unknownFee.totalFees());
        var unicodeSymbol = audit.summarize(9007199254740993L, 10L, 20L, "牛来USDT");
        assertEquals("牛来USDT", unicodeSymbol.symbol());
        assertEquals("1", unicodeSymbol.fillCount());
        assertThrows(IllegalArgumentException.class, () -> audit.summarize(1L, 10L, 20L, "BTCUSDT;DROP TABLE"));
    }

    @Test
    void reconcileReportsMissingRowsAndCrossLedgerFieldConflictsWithoutMutation() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:fill_reconcile_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        installMysqlFunctions(jdbc);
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
              strategy_instance_id BIGINT, position_side VARCHAR(20), fill_role VARCHAR(10), exchange_side VARCHAR(10))
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade (
              credential_id BIGINT, symbol VARCHAR(32), exchange_trade_id BIGINT, exchange_order_id BIGINT,
              strategy_id BIGINT, strategy_instance_id BIGINT, side VARCHAR(10), position_side VARCHAR(20),
              quantity DECIMAL(32,16), price DECIMAL(32,16), commission DECIMAL(32,16),
              realized_pnl DECIMAL(32,16), trade_time TIMESTAMP)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_journal VALUES
              (1,'BTCUSDT',101,201,'ATTRIBUTED','BUY','LONG',1,10,0.1,'USDT',0,TIMESTAMP '2026-11-30 00:00:01'),
              (1,'BTCUSDT',102,202,'WAITING_ORDER','SELL','LONG',1,11,NULL,NULL,NULL,TIMESTAMP '2026-11-30 00:00:02'),
              (1,'BTCUSDT',104,204,'ATTRIBUTED','SELL','LONG',1,12,0.2,'USDT',1,TIMESTAMP '2026-11-30 00:00:04')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_fill_allocation VALUES
              (1,'BTCUSDT',101,201,7,8,'BUY',1,10,0.1,'USDT',0,TIMESTAMP '2026-11-30 00:00:01'),
              (1,'BTCUSDT',103,203,7,8,'BUY',1,10,0.1,'USDT',0,TIMESTAMP '2026-11-30 00:00:03'),
              (1,'BTCUSDT',104,204,7,8,'SELL',1,12,0.3,'USDT',1,TIMESTAMP '2026-11-30 00:00:04')
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent VALUES
              (1,'BTCUSDT',201,7,8,'LONG','OPEN','BUY'),
              (1,'BTCUSDT',204,7,8,'LONG','CLOSE','SELL')
            """);
        jdbc.update("""
            INSERT INTO quant_trade VALUES
              (1,'BTCUSDT',101,201,7,8,'BUY','LONG',1,10,0,0,TIMESTAMP '2026-11-30 00:00:01'),
              (1,'BTCUSDT',104,204,7,8,'SELL','LONG',1,12,0,0,TIMESTAMP '2026-11-30 00:00:04')
            """);
        var conf = new Configuration();
        conf.addMapper(StrategyFillAllocationMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(conf);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/quant/StrategyFillAllocationMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(StrategyFillAllocationMapper.class);
        var audit = new StrategyFillAuditService(mapper);

        var result = audit.reconcile(1L, "btcusdt", 20);

        assertEquals("NOT_INSTALLED", result.projectionStatus());
        assertTrue(result.projectionRecords().isEmpty());
        assertTrue(result.projectionCoverage().isEmpty());
        assertEquals(4, result.sampledCount());
        assertEquals(1L, result.sampledStatusCounts().get("CONSISTENT"));
        assertEquals(1L, result.sampledStatusCounts().get("JOURNAL_WITHOUT_ALLOCATION"));
        assertEquals(1L, result.sampledStatusCounts().get("ALLOCATION_WITHOUT_JOURNAL"));
        assertEquals(1L, result.sampledStatusCounts().get("FEE_MISMATCH"));
        assertTrue(result.records().stream().allMatch(row ->
            "WITHIN_COMPLETE_COLLECTION_WATERMARK".equals(row.get("collection_coverage_status"))));
        assertEquals("SNAPSHOT_BOUNDED_LEDGER_IDENTITY_COUNTS", result.countScope());
        assertEquals("FIRST_PAGE_ONLY_BOUNDED_LEDGER", result.coverageScope());
        assertEquals("4", result.coverage().get("union_identity_count"));
        assertEquals("2", result.coverage().get("missing_order_intent_identity_count"));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM quant_strategy_fill_journal", Integer.class));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM quant_strategy_fill_allocation", Integer.class));
    }

    @Test
    void reconciliationComparesRawAllocationAndAccountTradeLedgers() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:fill_reconcile_" + UUID.randomUUID()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        installMysqlFunctions(jdbc);
        jdbc.execute("""
            CREATE TABLE quant_trade_history_collection_lease (
              credential_id BIGINT, symbol VARCHAR(32), lease_until TIMESTAMP NOT NULL,
              last_complete_to TIMESTAMP, cursor_updated_at TIMESTAMP,
              PRIMARY KEY (credential_id, symbol))
            """);
        jdbc.update("INSERT INTO quant_trade_history_collection_lease VALUES (1,'BTCUSDT',TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2026-11-30 00:00:00')");
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_journal(
              id BIGINT PRIMARY KEY, credential_id BIGINT, symbol VARCHAR(32), exchange_trade_id BIGINT,
              exchange_order_id BIGINT, attribution_status VARCHAR(20), side VARCHAR(8), position_side VARCHAR(8),
              quantity DECIMAL(38,16), price DECIMAL(38,16), commission DECIMAL(38,16),
              commission_asset VARCHAR(20), realized_pnl DECIMAL(38,16), trade_time TIMESTAMP)
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_allocation(
              credential_id BIGINT, symbol VARCHAR(32), exchange_trade_id BIGINT, exchange_order_id BIGINT,
              strategy_id BIGINT, strategy_instance_id BIGINT, side VARCHAR(8), allocated_qty DECIMAL(38,16),
              allocated_price DECIMAL(38,16), allocated_fee DECIMAL(38,16), allocated_fee_asset VARCHAR(20),
              realized_pnl DECIMAL(38,16), trade_time TIMESTAMP)
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_order_intent(
              credential_id BIGINT, symbol VARCHAR(32), exchange_order_id BIGINT, strategy_id BIGINT,
              strategy_instance_id BIGINT, position_side VARCHAR(8), fill_role VARCHAR(8),
              exchange_side VARCHAR(8), client_order_id VARCHAR(64))
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade(
              credential_id BIGINT, symbol VARCHAR(32), exchange_trade_id BIGINT, exchange_order_id BIGINT,
              strategy_id BIGINT, strategy_instance_id BIGINT, side VARCHAR(8), position_side VARCHAR(8),
              quantity DECIMAL(38,16), price DECIMAL(38,16), commission DECIMAL(38,16),
              realized_pnl DECIMAL(38,16), trade_time TIMESTAMP)
            """);
        var time = java.sql.Timestamp.valueOf("2026-11-30 10:00:00");
        jdbc.update("INSERT INTO quant_strategy_fill_journal VALUES (1,1,'BTCUSDT',101,501,'ATTRIBUTED','BUY','BOTH',1,100,0.1,'USDT',0,?)", time);
        jdbc.update("INSERT INTO quant_strategy_fill_allocation VALUES (1,'BTCUSDT',101,501,10,20,'BUY',1,100,0.1,'USDT',0,?)", time);
        jdbc.update("INSERT INTO quant_strategy_order_intent VALUES (1,'BTCUSDT',501,10,20,'LONG','OPEN','BUY','client-501')");
        jdbc.update("INSERT INTO quant_trade VALUES (1,'BTCUSDT',101,501,10,20,'BUY','BOTH',1,100,0,0,?)", time);
        jdbc.update("INSERT INTO quant_strategy_fill_journal VALUES (2,1,'BTCUSDT',102,502,'ATTRIBUTED','SELL','LONG',1,101,0.1,'USDT',1,?)", time);
        jdbc.update("INSERT INTO quant_strategy_fill_allocation VALUES (1,'BTCUSDT',102,502,10,20,'SELL',1,101,0.1,'USDT',1,?)", time);
        jdbc.update("INSERT INTO quant_strategy_order_intent VALUES (1,'BTCUSDT',502,10,20,'LONG','CLOSE','SELL','client-502')");
        jdbc.update("INSERT INTO quant_trade VALUES (1,'BTCUSDT',103,503,NULL,NULL,'BUY','BOTH',2,99,0,0,?)", time);
        jdbc.update("INSERT INTO quant_strategy_fill_journal VALUES (4,1,'BTCUSDT',104,504,'ATTRIBUTED','BUY','LONG',1,100,0.1,'USDT',0,?)", time);
        jdbc.update("INSERT INTO quant_strategy_fill_allocation VALUES (1,'BTCUSDT',104,504,10,20,'BUY',1,100,0.1,'USDT',0,?)", time);
        jdbc.update("INSERT INTO quant_strategy_order_intent VALUES (1,'BTCUSDT',504,10,20,'LONG','OPEN','BUY','client-504')");
        jdbc.update("INSERT INTO quant_trade VALUES (1,'BTCUSDT',104,504,10,20,'BUY','LONG',2,100,0,0,?)", time);
        jdbc.update("INSERT INTO quant_strategy_fill_journal VALUES (5,1,'BTCUSDT',105,505,'ATTRIBUTED','BUY','LONG',1,100,0.1,'USDT',0,?)", time);
        jdbc.update("INSERT INTO quant_strategy_fill_allocation VALUES (1,'BTCUSDT',105,505,10,20,'BUY',1,100,0.1,'USDT',0,?)", time);
        jdbc.update("INSERT INTO quant_strategy_order_intent VALUES (1,'BTCUSDT',505,10,20,'LONG','OPEN','BUY','client-505')");
        jdbc.update("INSERT INTO quant_trade VALUES (1,'BTCUSDT',105,505,10,20,'BUY','SHORT',1,100,0,0,?)", time);

        var conf = new Configuration();
        conf.addMapper(StrategyFillAllocationMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(conf);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/quant/StrategyFillAllocationMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(StrategyFillAllocationMapper.class);
        var result = new StrategyFillAuditService(mapper).reconcile(1L, "BTCUSDT", 100);

        assertEquals(5, result.sampledCount());
        assertEquals(1L, result.sampledStatusCounts().get("CONSISTENT"));
        assertEquals(1L, result.sampledStatusCounts().get("MISSING_ACCOUNT_TRADE"));
        assertEquals(1L, result.sampledStatusCounts().get("UNATTRIBUTED_NON_STRATEGY"));
        assertEquals(1L, result.sampledStatusCounts().get("ACCOUNT_QUANTITY_MISMATCH"));
        assertEquals(1L, result.sampledStatusCounts().get("ACCOUNT_POSITION_SIDE_MISMATCH"));
        assertTrue(result.records().stream().allMatch(row ->
            "WITHIN_COMPLETE_COLLECTION_WATERMARK".equals(row.get("collection_coverage_status"))));
        assertEquals("SNAPSHOT_BOUNDED_LEDGER_IDENTITY_COUNTS", result.countScope());
        assertEquals("1", result.coverage().get("unattributed_non_strategy_identity_count"));
        assertEquals("0", result.coverage().get("potential_strategy_missing_journal_identity_count"));
        assertTrue(result.financialComparisonScope().contains("默认 0"));
    }

    @Test
    void reconciliationUsesStableCursorAndCountsDuplicateIdentitiesAcrossAllPages() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:fill_reconcile_cursor_" + UUID.randomUUID()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        installMysqlFunctions(jdbc);
        jdbc.execute("""
            CREATE TABLE quant_trade_history_collection_lease (
              credential_id BIGINT, symbol VARCHAR(32), lease_until TIMESTAMP NOT NULL,
              last_complete_to TIMESTAMP, cursor_updated_at TIMESTAMP,
              PRIMARY KEY (credential_id, symbol))
            """);
        jdbc.update("INSERT INTO quant_trade_history_collection_lease VALUES (1,'BTCUSDT',TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2026-11-30 00:00:00')");
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_journal (
              id BIGINT PRIMARY KEY, credential_id BIGINT, symbol VARCHAR(32), exchange_trade_id BIGINT,
              exchange_order_id BIGINT, attribution_status VARCHAR(20), side VARCHAR(8), position_side VARCHAR(8),
              quantity DECIMAL(38,16), price DECIMAL(38,16), commission DECIMAL(38,16),
              commission_asset VARCHAR(20), realized_pnl DECIMAL(38,16), trade_time TIMESTAMP)
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_allocation (
              credential_id BIGINT, symbol VARCHAR(32), exchange_trade_id BIGINT, exchange_order_id BIGINT,
              strategy_id BIGINT, strategy_instance_id BIGINT, side VARCHAR(8), allocated_qty DECIMAL(38,16),
              allocated_price DECIMAL(38,16), allocated_fee DECIMAL(38,16), allocated_fee_asset VARCHAR(20),
              realized_pnl DECIMAL(38,16), trade_time TIMESTAMP)
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_order_intent (
              credential_id BIGINT, symbol VARCHAR(32), exchange_order_id BIGINT, strategy_id BIGINT,
              strategy_instance_id BIGINT, position_side VARCHAR(8), fill_role VARCHAR(8),
              exchange_side VARCHAR(8))
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade (
              credential_id BIGINT, symbol VARCHAR(32), exchange_trade_id BIGINT, exchange_order_id BIGINT,
              strategy_id BIGINT, strategy_instance_id BIGINT, side VARCHAR(8), position_side VARCHAR(8),
              quantity DECIMAL(38,16), price DECIMAL(38,16), commission DECIMAL(38,16),
              realized_pnl DECIMAL(38,16), trade_time TIMESTAMP)
            """);
        for (long tradeId = 101; tradeId <= 104; tradeId++) {
            long orderId = tradeId + 400;
            jdbc.update("INSERT INTO quant_strategy_fill_journal VALUES (?,?,?,?,?,'ATTRIBUTED','BUY','LONG',1,100,0.1,'USDT',0,TIMESTAMP '2026-11-30 10:00:00')",
                tradeId, 1, "BTCUSDT", tradeId, orderId);
            jdbc.update("INSERT INTO quant_strategy_fill_allocation VALUES (?,?,?,?,10,20,'BUY',1,100,0.1,'USDT',0,TIMESTAMP '2026-11-30 10:00:00')",
                1, "BTCUSDT", tradeId, orderId);
            jdbc.update("INSERT INTO quant_strategy_order_intent VALUES (1,'BTCUSDT',?,10,20,'LONG','OPEN','BUY')", orderId);
            jdbc.update("INSERT INTO quant_trade VALUES (1,'BTCUSDT',?,?,10,20,'BUY','LONG',1,100,0,0,TIMESTAMP '2026-11-30 10:00:00')",
                tradeId, orderId);
        }
        jdbc.update("INSERT INTO quant_strategy_fill_journal VALUES (999,1,'BTCUSDT',101,501,'ATTRIBUTED','BUY','LONG',1,100,0.1,'USDT',0,TIMESTAMP '2026-11-30 10:00:00')");
        jdbc.update("INSERT INTO quant_strategy_order_intent VALUES (1,'BTCUSDT',502,10,20,'LONG','OPEN','BUY')");
        jdbc.update("UPDATE quant_strategy_fill_journal SET commission=NULL, commission_asset=NULL, realized_pnl=NULL WHERE exchange_trade_id=104");
        var conf = new Configuration();
        conf.addMapper(StrategyFillAllocationMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(conf);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/quant/StrategyFillAllocationMapper.xml"));
        var mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(StrategyFillAllocationMapper.class);
        var audit = new StrategyFillAuditService(mapper);

        var first = audit.reconcile(1L, "BTCUSDT", 2);
        assertEquals(2, first.sampledCount());
        assertTrue(first.hasMore());
        assertEquals("BTCUSDT", first.nextCursorSymbol());
        assertEquals("102", first.nextCursorTradeId());
        assertEquals("BTCUSDT", first.snapshotSymbol());
        assertEquals("104", first.snapshotTradeId());
        assertEquals(1L, first.sampledStatusCounts().get("DUPLICATE_JOURNAL_IDENTITY"));
        assertEquals(1L, first.sampledStatusCounts().get("DUPLICATE_ORDER_INTENT_IDENTITY"));
        assertTrue(first.records().stream().allMatch(row ->
            "WITHIN_COMPLETE_COLLECTION_WATERMARK".equals(row.get("collection_coverage_status"))));
        assertEquals("2099-01-01 00:00:00.0", first.records().getFirst().get("collection_watermark").toString());
        jdbc.update("UPDATE quant_trade_history_collection_lease SET last_complete_to=TIMESTAMP '2026-11-30 09:59:59' WHERE credential_id=1 AND symbol='BTCUSDT'");
        var afterWatermark = audit.reconcile(1L, "BTCUSDT", 2);
        assertTrue(afterWatermark.records().stream().allMatch(row ->
            "AFTER_COLLECTION_WATERMARK".equals(row.get("collection_coverage_status"))));
        jdbc.update("UPDATE quant_trade_history_collection_lease SET last_complete_to=NULL WHERE credential_id=1 AND symbol='BTCUSDT'");
        jdbc.update("INSERT INTO quant_trade VALUES (1,'BTCUSDT',105,905,NULL,NULL,'BUY','BOTH',1,100,0,0,TIMESTAMP '2026-11-30 10:00:00')");
        var boundedRestart = audit.reconcile(1L, "BTCUSDT", 10, null, null,
            first.snapshotSymbol(), Long.valueOf(first.snapshotTradeId()));
        assertEquals(4, boundedRestart.sampledCount());
        assertEquals("4", boundedRestart.coverage().get("union_identity_count"));
        assertTrue(boundedRestart.records().stream().noneMatch(row -> "105".equals(row.get("exchange_trade_id").toString())));
        assertEquals("4", first.coverage().get("union_identity_count"));
        assertEquals("4", first.coverage().get("order_intent_identity_count"));
        assertEquals("CURRENT_PAGE_ONLY", first.statusCountScope());
        assertEquals("FIXED_IDENTITY_UPPER_BOUND_PER_REQUEST_REPEATABLE_READ_NOT_CROSS_PAGE_SNAPSHOT", first.scanConsistencyScope());
        assertEquals("PER_RECORD_COLLECTION_WATERMARK_STATUS", first.gapClassificationScope());
        assertEquals("5", first.coverage().get("journal_row_count"));
        assertEquals("1", first.coverage().get("journal_duplicate_rows"));
        assertEquals("5", first.coverage().get("order_intent_row_count"));
        assertEquals("1", first.coverage().get("order_intent_duplicate_rows"));
        assertEquals("0", first.coverage().get("missing_order_intent_identity_count"));

        var second = audit.reconcile(1L, "BTCUSDT", 2, first.nextCursorSymbol(), Long.valueOf(first.nextCursorTradeId()),
            first.snapshotSymbol(), Long.valueOf(first.snapshotTradeId()));
        assertEquals(2, second.sampledCount());
        assertTrue(second.records().stream().noneMatch(row -> "105".equals(row.get("exchange_trade_id").toString())));
        assertFalse(second.hasMore());
        assertNull(second.nextCursorSymbol());
        assertEquals("NOT_REPEATED_AFTER_FIRST_PAGE", second.coverageScope());
        assertTrue(second.coverage().isEmpty());
        assertEquals(1L, second.sampledStatusCounts().get("CONSISTENT"));
        assertEquals(1L, second.sampledStatusCounts().get("UNKNOWN_FINANCIAL_FACT"));
        assertTrue(second.records().stream().allMatch(row ->
            "COLLECTION_WATERMARK_UNKNOWN".equals(row.get("collection_coverage_status"))));
        jdbc.update("INSERT INTO quant_trade VALUES (1,'BTCUSDT',106,906,NULL,NULL,'BUY','BOTH',1,100,0,0,NULL)");
        jdbc.update("UPDATE quant_trade_history_collection_lease SET last_complete_to=TIMESTAMP '2026-11-30 10:00:00.500' WHERE credential_id=1 AND symbol='BTCUSDT'");
        var precision = audit.reconcile(1L, "BTCUSDT", 10);
        var sameSecond = precision.records().stream().filter(row -> "105".equals(row.get("exchange_trade_id").toString())).findFirst().orElseThrow();
        var missingTime = precision.records().stream().filter(row -> "106".equals(row.get("exchange_trade_id").toString())).findFirst().orElseThrow();
        assertEquals("COLLECTION_WATERMARK_TIME_PRECISION_UNKNOWN", sameSecond.get("collection_coverage_status"));
        assertEquals("COLLECTION_WATERMARK_UNKNOWN", missingTime.get("collection_coverage_status"));
        assertThrows(IllegalArgumentException.class, () -> audit.reconcile(1L, "BTCUSDT", 2, "ETHUSDT", 102L, "BTCUSDT", 104L));
        assertThrows(IllegalArgumentException.class, () -> audit.reconcile(1L, "BTCUSDT", 2, "BTCUSDT", null, "BTCUSDT", 104L));
        var empty = audit.reconcile(2L, "BTCUSDT", 2);
        assertEquals(0, empty.sampledCount());
        assertEquals("0", empty.coverage().get("union_identity_count"));
    }

    @Test
    void endpointRequiresAllocationViewPermission() throws Exception {
        var method = StrategyFillAuditController.class.getMethod("summary", String.class, String.class, String.class, String.class);
        assertArrayEquals(new String[]{"/summary"}, method.getAnnotation(GetMapping.class).value());
        var perm = method.getAnnotation(SaCheckPermission.class);
        assertNotNull(perm);
        assertEquals("quant:allocation:view", perm.value()[0]);
        var reconcile = StrategyFillAuditController.class.getMethod("reconcile", String.class, String.class, int.class, String.class, String.class,
            String.class, String.class);
        assertArrayEquals(new String[]{"/reconcile"}, reconcile.getAnnotation(GetMapping.class).value());
        assertEquals("quant:allocation:view", reconcile.getAnnotation(SaCheckPermission.class).value()[0]);
    }

    private static void installMysqlFunctions(JdbcTemplate jdbc) {
        jdbc.execute("CREATE ALIAS UTC_TIMESTAMP AS $$ java.time.LocalDateTime utcTimestamp(Integer... precision) { return java.time.LocalDateTime.ofInstant(java.time.Instant.now(), java.time.ZoneOffset.UTC); } $$");
        jdbc.execute("CREATE ALIAS DATE_FORMAT AS $$ String dateFormat(java.sql.Timestamp value, String format) { if (value == null) return null; String pattern = format.replace(\"%Y\", \"yyyy\").replace(\"%m\", \"MM\").replace(\"%d\", \"dd\").replace(\"%H\", \"HH\").replace(\"%i\", \"mm\").replace(\"%s\", \"ss\"); return value.toLocalDateTime().format(java.time.format.DateTimeFormatter.ofPattern(pattern)); } $$");
    }
}
