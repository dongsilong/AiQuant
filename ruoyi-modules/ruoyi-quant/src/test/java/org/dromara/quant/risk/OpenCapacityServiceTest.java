package org.dromara.quant.risk;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.OpenPositionCommand;
import org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@Tag("dev")
class OpenCapacityServiceTest {
    private static org.dromara.quant.market.AccountBalanceSnapshot balance(Long id, String amount, Set<String> covered) {
        return new org.dromara.quant.market.AccountBalanceSnapshot(id, new BigDecimal(amount), covered, System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
    }

    private static void reserve(OpenCapacityService service, OpenPositionCommand command, BigDecimal notional, List<ExchangeGateway.PositionSnapshot> positions) {
        service.reserve(command, notional, positions, balance(command.credentialId(), "1000", Set.of()));
    }

    private static OpenPositionCommand command(Long credential, Long strategy, Long instance, String symbol, String id) {
        return command(credential, strategy, instance, symbol, id, "TESTNET");
    }

    private static OpenPositionCommand command(Long credential, Long strategy, Long instance, String symbol, String id, String mode) {
        return new OpenPositionCommand(credential, strategy, instance, null, symbol, "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, null, id, mode, null, 1, "ISOLATED",
            null);
    }

    private static OpenPositionCommand shortCommand(Long credential, Long strategy, Long instance, String symbol, String id, String mode) {
        return new OpenPositionCommand(credential, strategy, instance, null, symbol, "SELL", "MARKET", BigDecimal.ONE, BigDecimal.TEN, "SHORT", id, mode, null, 1,
            "ISOLATED", null);
    }

    private static RuntimeTradingPreparationSnapshot prepared(boolean hedgeMode) {
        return new RuntimeTradingPreparationSnapshot(new ExchangeGateway.PositionMode(hedgeMode),
            new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("0.001"),
                BigDecimal.ONE, "TRADING"), System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
    }

    private static OpenPositionCommand longCommand(Long credential, Long strategy, Long instance, String symbol, String id, String mode) {
        return new OpenPositionCommand(credential, strategy, instance, null, symbol, "BUY", "MARKET", BigDecimal.ONE, BigDecimal.TEN, "LONG", id, mode, null, 1,
            "ISOLATED", null);
    }

    @Test
    void exposedRecoveryLegBlocksNewAdmissionsButNeverOtherAccountsOrFlatHistory() {
        Fixture f=fixture(8,8);
        f.jdbc.update("UPDATE quant_strategy SET plugin_code='dual_hedge_slope' WHERE id=10");
        f.jdbc.update("INSERT INTO quant_strategy_instance(id,strategy_id,credential_id,strategy_symbol_id) VALUES(101,10,1,1)");
        f.jdbc.update("INSERT INTO quant_position(credential_id,symbol,position_side,quantity,id) VALUES(1,'RIVERUSDT','SHORT',2,501)");
        f.jdbc.update("INSERT INTO quant_strategy_position_state(instance_id,status,position_qty,direction,updated_at,pending_action,recovery_required,unsafe_recovery,leg_key,position_id,position_cycle_key) VALUES(101,'OPEN',2,'SHORT',CURRENT_TIMESTAMP,NULL,'1','0','SHORT',501,'new-cycle')");
        assertThrows(OpenCapacityService.CapacityBlockedException.class,()->reserve(f.first,command(1L,20L,2L,"ETHUSDT","naked"),BigDecimal.TEN,List.of()));
        reserve(f.first,command(2L,20L,3L,"ETHUSDT","other-account-safe"),BigDecimal.TEN,List.of());
        f.jdbc.update("INSERT INTO quant_protection_order(id,credential_id,symbol,close_position,status,exchange_order_id,executed_quantity,position_cycle_key,client_order_id,position_id,position_side,protection_type,order_type,working_type,quantity) VALUES(7,1,'RIVERUSDT',TRUE,'WORKING',9,0,'old-cycle','old',501,'SHORT','HARD_STOP','STOP_MARKET','MARK_PRICE',2)");
        assertThrows(OpenCapacityService.CapacityBlockedException.class,()->reserve(f.first,command(1L,20L,2L,"ETHUSDT","wrong-cycle"),BigDecimal.TEN,List.of()));
        f.jdbc.update("UPDATE quant_protection_order SET position_cycle_key='new-cycle',status='UNKNOWN'");
        assertThrows(OpenCapacityService.CapacityBlockedException.class,()->reserve(f.first,command(1L,20L,2L,"ETHUSDT","unknown-stop"),BigDecimal.TEN,List.of()));
        f.jdbc.update("UPDATE quant_protection_order SET status='WORKING'");
        reserve(f.first,command(1L,20L,2L,"ETHUSDT","protected"),BigDecimal.TEN,List.of());
        f.jdbc.update("UPDATE quant_protection_order SET status='NOT_SENT'");
        f.jdbc.update("UPDATE quant_position SET quantity=0 WHERE id=501");
        reserve(f.first,command(1L,20L,4L,"SOLUSDT","flat-history"),BigDecimal.TEN,List.of());
    }

    @Test
    void oldNativeStopBlocksNewCycleEvenWhenFlatUntilExactTerminalStatus() {
        Fixture f = fixture(8, 8);
        f.jdbc.update("INSERT INTO quant_protection_order(credential_id,symbol,close_position,status) VALUES(1,'BTCUSDT',TRUE,'UNKNOWN')");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () ->
            reserve(f.first, command(1L, 10L, 1L, "BTCUSDT", "blocked"), BigDecimal.TEN, List.of()));
        reserve(f.first, command(2L, 10L, 2L, "BTCUSDT", "other-account"), BigDecimal.TEN, List.of());
        reserve(f.first, command(1L, 10L, 3L, "ETHUSDT", "other-symbol"), BigDecimal.TEN, List.of());
        f.jdbc.update("UPDATE quant_protection_order SET status='CANCELED'");
        reserve(f.first, command(1L, 10L, 1L, "BTCUSDT", "new-cycle"), BigDecimal.TEN, List.of());
    }

    @Test
    void nativeSupersededStopsRemainBlockedUntilExactAbsenceAndOriginalTicketAgree() {
        Fixture f=fixture(8,8);
        f.jdbc.update("INSERT INTO quant_protection_order(id,credential_id,symbol,close_position,status,executed_quantity,position_cycle_key,client_order_id) VALUES(9,1,'BTCUSDT',TRUE,'SUPERSEDED',0,'cycle','retired')");
        f.jdbc.update("INSERT INTO quant_order_dispatch_ticket VALUES(1,'BTCUSDT','retired','PROTECT_CREATE','PROT_CREATE:9:exact','SUPERSEDED',NULL)");
        assertThrows(OpenCapacityService.CapacityBlockedException.class,()->reserve(f.first,command(1L,10L,1L,"BTCUSDT","old"),BigDecimal.TEN,List.of()));
        f.jdbc.update("UPDATE quant_protection_order SET status='ABSENT_CONFIRMED'");
        f.jdbc.update("UPDATE quant_order_dispatch_ticket SET idempotency_key='PROT_CREATE:8:wrong'");
        assertThrows(OpenCapacityService.CapacityBlockedException.class,()->reserve(f.first,command(1L,10L,1L,"BTCUSDT","wrong"),BigDecimal.TEN,List.of()));
        f.jdbc.update("UPDATE quant_order_dispatch_ticket SET idempotency_key='PROT_CREATE:9:exact'");
        f.jdbc.update("UPDATE quant_protection_order SET executed_quantity=1");
        assertThrows(OpenCapacityService.CapacityBlockedException.class,()->reserve(f.first,command(1L,10L,1L,"BTCUSDT","filled"),BigDecimal.TEN,List.of()));
        f.jdbc.update("UPDATE quant_protection_order SET executed_quantity=0");
        reserve(f.first,command(1L,10L,1L,"BTCUSDT","verified"),BigDecimal.TEN,List.of());
    }

    @Test
    void exclusiveSymbolBlocksOppositeReservationsInEitherOrderAndIsScopedToAccountAndSymbol() {
        Fixture f = fixture(8, 8);
        f.jdbc.update("UPDATE quant_strategy SET plugin_code='ma_cross_step' WHERE id=10");
        reserve(f.first, command(1L, 10L, 1L, "BTCUSDT", "ma"), BigDecimal.TEN, List.of());
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () ->
            reserve(f.second, shortCommand(1L, 20L, 2L, "BTCUSDT", "opposite", "TESTNET"), BigDecimal.TEN, List.of()));
        reserve(f.second, shortCommand(2L, 20L, 3L, "BTCUSDT", "other-account", "TESTNET"), BigDecimal.TEN, List.of());
        reserve(f.second, shortCommand(1L, 20L, 4L, "ETHUSDT", "other-symbol", "TESTNET"), BigDecimal.TEN, List.of());
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () ->
            reserve(f.first, command(1L, 10L, 5L, "ETHUSDT", "blocked"), BigDecimal.TEN, List.of()));
        f.jdbc.update("INSERT INTO quant_position(credential_id,symbol,position_side,quantity) VALUES (1,'SOLUSDT','SHORT',1)");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () ->
            reserve(f.first, command(1L, 10L, 6L, "SOLUSDT", "external"), BigDecimal.TEN, List.of()));
    }

    @Test
    void dualHedgeReservesBothLegsAndTheirCombinedMarginInOneTransaction() {
        Fixture f = fixture(2, 2);

        f.first.reserveBoth(longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), new BigDecimal("400"),
            shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), new BigDecimal("400"),
            List.of(), balance(1L, "1000", Set.of()), prepared(true));
        f.first.reserveBoth(longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), new BigDecimal("400"),
            shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), new BigDecimal("400"),
            List.of(), balance(1L, "1000", Set.of()), prepared(true));

        assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity WHERE status='RESERVED'", Integer.class));
        assertEquals(new BigDecimal("800.0000000000000000"),
            f.jdbc.queryForObject("SELECT SUM(reserved_margin) FROM quant_open_capacity WHERE status='RESERVED'", BigDecimal.class));
        assertEquals("LONG", f.jdbc.queryForObject("SELECT position_side FROM quant_open_capacity WHERE idempotency_key='dual-long'", String.class));
        assertEquals("SHORT", f.jdbc.queryForObject("SELECT position_side FROM quant_open_capacity WHERE idempotency_key='dual-short'", String.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"LONG", "SHORT"})
    void dualHedgeRejectsAnyExistingPositionOnSymbolBeforeAccountSlotLimit(String side) {
        Fixture f = fixture(1, 2);
        f.jdbc.update("INSERT INTO quant_position(credential_id,symbol,position_side,quantity) VALUES (1,'BTCUSDT',?,1)", side);

        var blocked = assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.reserveBoth(
            longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), BigDecimal.TEN,
            shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), BigDecimal.TEN,
            List.of(), balance(1L, "1000", Set.of()), prepared(true)));

        assertTrue(blocked.signalInvalid());
        assertFalse(blocked.waitForCapacityChange());
        assertTrue(blocked.getMessage().contains("必须全部平仓"));
        assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity WHERE status='RESERVED'", Integer.class));
    }

    @Test
    void dualHedgeRejectsOtherUnresolvedReservationOnSameSymbolAsExpiredSignal() {
        Fixture f = fixture(10, 10);
        f.jdbc.update("INSERT INTO quant_open_capacity VALUES (1,'other-instance',20,200,'BTCUSDT','SHORT',10,'RESERVED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");

        var blocked = assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.reserveBoth(
            longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), BigDecimal.TEN,
            shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), BigDecimal.TEN,
            List.of(), balance(1L, "1000", Set.of()), prepared(true)));

        assertTrue(blocked.signalInvalid());
        assertFalse(blocked.waitForCapacityChange());
        assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity WHERE status='RESERVED'", Integer.class));
    }

    @Test
    void preapprovedHedgeLegConsumesExactPairSlotsWithoutReadingBalanceSnapshot() {
        Fixture f = fixture(2, 2);
        var longLeg = longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET");
        var shortLeg = shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET");
        f.first.reserveBoth(longLeg, new BigDecimal("10"), shortLeg, new BigDecimal("10"),
            List.of(), balance(1L, "1000", Set.of()), prepared(true));
        f.jdbc.update("INSERT INTO quant_execution_record VALUES (1,'dual-long','RESERVED',NULL)");
        f.jdbc.update("INSERT INTO quant_execution_record VALUES (1,'dual-short','RESERVED',NULL)");

        assertDoesNotThrow(() -> f.first.requireReservedHedgePairLeg(shortLeg, "dual-long"));
        assertThrows(OpenCapacityService.CapacityBlockedException.class,
            () -> f.first.requireReservedHedgePairLeg(shortLeg, "wrong-sibling"));
    }

    @Test
    void dualHedgeReservationJoinsCallingTransactionAndRollsBackWithIt() {
        Fixture f = fixture(2, 2);
        var outer = new org.springframework.transaction.support.TransactionTemplate(
            new DataSourceTransactionManager(Objects.requireNonNull(f.jdbc.getDataSource())));

        outer.executeWithoutResult(status -> {
            f.first.reserveBoth(longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), BigDecimal.TEN,
                shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), BigDecimal.TEN,
                List.of(), balance(1L, "1000", Set.of()), prepared(true));
            status.setRollbackOnly();
        });

        assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity", Integer.class));
    }

    @Test
    void openingCoordinatorRollsBackBothReservationsWhenRoundCasFails() {
        Fixture f = fixture(2, 2);
        var round = new org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound();
        round.setId(9L);
        round.setCredentialId(1L);
        round.setStrategyId(10L);
        round.setInstanceId(100L);
        round.setSymbol("BTCUSDT");
        round.setStatus("SIGNAL_READY");
        round.setLongLegStatus("NOT_STARTED");
        round.setShortLegStatus("NOT_STARTED");
        round.setLongIdempotencyKey("dual-long");
        round.setShortIdempotencyKey("dual-short");
        round.setLongClientOrderId("dual-long");
        round.setShortClientOrderId("dual-short");
        round.setVersion(4);
        round.setReferencePrice(BigDecimal.TEN);
        round.setLeverage(1);
        round.setTargetMarginPerLeg(BigDecimal.TEN);
        round.setStrategyParamsSnapshot("{}");

        var roundService = mock(org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService.class);
        org.mockito.Mockito.when(roundService.findByIdForUpdate(9L)).thenReturn(round);
        org.mockito.Mockito.doThrow(new org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService.RoundConflictException(9L))
            .when(roundService).beginOpeningDispatch(9L, 4);
        var positionStates = mock(org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgePositionStateService.class);
        var coordinator = new org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeOpeningCoordinator(f.first, mock(org.dromara.quant.execution.ExecutionRecordService.class), roundService, positionStates);
        var outer = new org.springframework.transaction.support.TransactionTemplate(
            new DataSourceTransactionManager(Objects.requireNonNull(f.jdbc.getDataSource())));

        assertThrows(org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService.RoundConflictException.class,
            () -> outer.executeWithoutResult(status -> coordinator.reserveAndBeginDispatch(9L, 4,
                longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), BigDecimal.TEN,
                shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), BigDecimal.TEN,
                List.of(), balance(1L, "1000", Set.of()), prepared(true))));

        assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity", Integer.class));
    }

    @Test
    void openingCoordinatorRollsBackCapacityWhenRealRoundCasRejectsDispatch() throws Exception {
        Fixture f = fixture(2, 2);
        var source = Objects.requireNonNull(f.jdbc.getDataSource());
        f.jdbc.execute("DROP TABLE quant_strategy_hedge_round");
        f.jdbc.execute("""
            CREATE TABLE quant_strategy_hedge_round (
                id BIGINT PRIMARY KEY,
                credential_id BIGINT NOT NULL,
                strategy_id BIGINT NOT NULL,
                instance_id BIGINT NOT NULL,
                symbol VARCHAR(32) NOT NULL,
                status VARCHAR(32) NOT NULL,
                long_leg_status VARCHAR(32) NOT NULL,
                short_leg_status VARCHAR(32) NOT NULL,
                long_idempotency_key VARCHAR(160) NOT NULL,
                short_idempotency_key VARCHAR(160) NOT NULL,
                long_client_order_id VARCHAR(160) NOT NULL,
                short_client_order_id VARCHAR(160) NOT NULL,
                reference_price DECIMAL(20,8) NULL,
                leverage INT NULL,
                target_margin_per_leg DECIMAL(20,8) NULL,
                strategy_params_snapshot JSON NULL,
                long_order_id BIGINT NULL,
                short_order_id BIGINT NULL,
                long_position_id BIGINT NULL,
                short_position_id BIGINT NULL,
                version INT NOT NULL,
                updated_at TIMESTAMP NULL
            )
            """);
        f.jdbc.update("""
            INSERT INTO quant_strategy_hedge_round
                (id, credential_id, strategy_id, instance_id, symbol, status,
                 long_leg_status, short_leg_status, long_idempotency_key, short_idempotency_key,
                 long_client_order_id, short_client_order_id, reference_price, leverage,
                 target_margin_per_leg, strategy_params_snapshot, long_order_id, version)
            VALUES (9, 1, 10, 100, 'BTCUSDT', 'SIGNAL_READY',
                    'NOT_STARTED', 'NOT_STARTED', 'dual-long', 'dual-short',
                    'dual-long', 'dual-short', 10, 1, 10, JSON_OBJECT(), 999, 4)
            """);

        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper.class);
        var factoryBean = new org.mybatis.spring.SqlSessionFactoryBean();
        factoryBean.setDataSource(source);
        factoryBean.setConfiguration(configuration);
        factoryBean.setMapperLocations(new org.springframework.core.io.ClassPathResource("mapper/quant/strategy/dualhedge/QuantStrategyHedgeRoundMapper.xml"));
        var session = new org.mybatis.spring.SqlSessionTemplate(Objects.requireNonNull(factoryBean.getObject()));
        var roundService = new org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService(
            session.getMapper(org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper.class));
        var positionStates = mock(org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgePositionStateService.class);
        var coordinator = new org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeOpeningCoordinator(f.first, mock(org.dromara.quant.execution.ExecutionRecordService.class), roundService, positionStates);
        var outer = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(source));

        assertThrows(org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService.RoundConflictException.class,
            () -> outer.executeWithoutResult(status -> coordinator.reserveAndBeginDispatch(9L, 4,
                longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), BigDecimal.TEN,
                shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), BigDecimal.TEN,
                List.of(), balance(1L, "1000", Set.of()), prepared(true))));

        assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity", Integer.class));
        assertEquals("SIGNAL_READY", f.jdbc.queryForObject(
            "SELECT status FROM quant_strategy_hedge_round WHERE id=9", String.class));
        assertEquals(999L, f.jdbc.queryForObject(
            "SELECT long_order_id FROM quant_strategy_hedge_round WHERE id=9", Long.class));
    }

    @Test
    void dualHedgeRejectsInsufficientCombinedAccountSlotsWithoutPartialReservation() {
        Fixture f = fixture(1, 2);

        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.reserveBoth(
            longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), BigDecimal.TEN,
            shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), BigDecimal.TEN,
            List.of(), balance(1L, "1000", Set.of()), prepared(true)));

        assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity", Integer.class));
    }

    @Test
    void dualHedgeRejectsInsufficientCombinedMarginWithoutPartialReservation() {
        Fixture f = fixture(2, 2);

        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.reserveBoth(
            longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), new BigDecimal("400"),
            shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), new BigDecimal("400"),
            List.of(), balance(1L, "700", Set.of()), prepared(true)));

        assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity", Integer.class));
    }

    @Test
    void dualHedgeRepeatedReservationMustMatchPersistedIdentityAndMargin() {
        Fixture f = fixture(2, 2);
        f.first.reserveBoth(longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), new BigDecimal("400"),
            shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), new BigDecimal("400"),
            List.of(), balance(1L, "1000", Set.of()), prepared(true));

        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.second.reserveBoth(
            longCommand(1L, 10L, 100L, "ETHUSDT", "dual-long", "TESTNET"), new BigDecimal("400"),
            shortCommand(1L, 10L, 100L, "ETHUSDT", "dual-short", "TESTNET"), new BigDecimal("400"),
            List.of(), balance(1L, "1000", Set.of()), prepared(true)));
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.second.reserveBoth(
            longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), new BigDecimal("500"),
            shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), new BigDecimal("400"),
            List.of(), balance(1L, "1000", Set.of()), prepared(true)));

        assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity WHERE status='RESERVED'", Integer.class));
    }

    @Test
    void dualHedgeRejectsPartialExistingReservationAndUnconfirmedHedgeMode() {
        Fixture f = fixture(2, 2);
        reserve(f.first, longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), BigDecimal.TEN, List.of());

        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.second.reserveBoth(
            longCommand(1L, 10L, 100L, "BTCUSDT", "dual-long", "TESTNET"), BigDecimal.TEN,
            shortCommand(1L, 10L, 100L, "BTCUSDT", "dual-short", "TESTNET"), BigDecimal.TEN,
            List.of(), balance(1L, "1000", Set.of()), prepared(true)));
        assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity WHERE status='RESERVED'", Integer.class));

        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.second.reserveBoth(
            longCommand(1L, 10L, 100L, "BTCUSDT", "other-long", "TESTNET"), BigDecimal.TEN,
            shortCommand(1L, 10L, 100L, "BTCUSDT", "other-short", "TESTNET"), BigDecimal.TEN,
            List.of(), balance(1L, "1000", Set.of()), prepared(false)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"LIVE", "TESTNET"})
    void fiveConcurrentSymbolsAcrossTwoNodesOnlyAdmitOneForStrategy(String mode) throws Exception {
        Fixture f = fixture(2, 1);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                int number = i;
                results.add(executor.submit(() -> {
                    start.await();
                    try {
                        reserve(number % 2 == 0 ? f.first : f.second, command(1L, 10L, 100L + number, "S" + number, "entry" + number, mode), BigDecimal.TEN, List.of());
                        return true;
                    } catch (OpenCapacityService.CapacityBlockedException blocked) {
                        return false;
                    }
                }));
            }
            start.countDown();
            int admitted = 0;
            for (Future<Boolean> result : results) {
                if (result.get(5, TimeUnit.SECONDS)) {
                    admitted++;
                }
            }
            assertEquals(1, admitted);
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity WHERE status='RESERVED'", Integer.class));
        }
    }

    @Test
    void independentStrategiesShareAccountLimitAndAccountsRemainIndependent() {
        Fixture f = fixture(2, 1);
        reserve(f.first, command(1L, 10L, 100L, "BTCUSDT", "one"), BigDecimal.TEN, List.of());
        reserve(f.second, command(1L, 20L, 200L, "ETHUSDT", "two"), BigDecimal.TEN, List.of());
        var error = assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> reserve(f.first, command(1L, 30L, 300L, "PUMPUSDT", "three"), BigDecimal.TEN,
            List.of()));
        assertTrue(error.getMessage().contains("账户最大持仓数"));
        reserve(f.first, command(2L, 10L, 400L, "BTCUSDT", "other-account"), BigDecimal.TEN, List.of());
    }

    @Test
    void pendingUnknownAndAcceptedOrdersNeverExpireOnEmptyPositionSnapshot() {
        for (String status : List.of("PENDING", "UNKNOWN", "CONFIRMED")) {
            Fixture f = fixture(2, 1);
            reserve(f.first, command(1L, 10L, 100L, "BTCUSDT", "first"), BigDecimal.TEN, List.of());
            f.jdbc.update("INSERT INTO quant_execution_record VALUES (1,'first',?, 'FILLED')", status);
            f.jdbc.update("UPDATE quant_open_capacity SET created_at=TIMESTAMP '2020-01-01 00:00:00'");
            f.first.releaseFailed(1L, "first");
            assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> reserve(f.second, command(1L, 10L, 101L, "ETHUSDT", "next"), BigDecimal.TEN, List.of()));
        }
    }

    @Test
    void failedExecutionReleasesButUnknownDoesNot() {
        Fixture f = fixture(2, 1);
        reserve(f.first, command(1L, 10L, 100L, "BTCUSDT", "first"), BigDecimal.TEN, List.of());
        f.jdbc.update("INSERT INTO quant_execution_record VALUES (1,'first','FAILED',NULL)");
        f.first.releaseFailed(1L, "first");
        reserve(f.second, command(1L, 10L, 101L, "ETHUSDT", "next"), BigDecimal.TEN, List.of());
    }

    @Test
    void onlyConfirmedFullCloseReleasesSlotAndPartialCloseKeepsIt() {
        Fixture f = fixture(2, 1);
        reserve(f.first, command(1L, 10L, 100L, "BTCUSDT", "first"), BigDecimal.TEN, List.of());
        f.jdbc.update("INSERT INTO quant_execution_record VALUES (1,'first','CONFIRMED','FILLED')");
        f.jdbc.update("INSERT INTO quant_strategy_instance VALUES (100,10,1,1000)");
        f.jdbc.update("INSERT INTO quant_strategy_symbol VALUES (1000,10000)");
        f.jdbc.update("INSERT INTO quant_symbol VALUES (10000,'BTCUSDT')");
        f.jdbc.update("INSERT INTO quant_strategy_position_state (instance_id,status,position_qty,direction,updated_at) VALUES (100,'OPEN',1,'LONG',CURRENT_TIMESTAMP)");
        f.jdbc.update("INSERT INTO quant_position(credential_id,symbol,position_side,quantity) VALUES (1,'BTCUSDT','LONG',1)");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> reserve(f.second, command(1L, 10L, 101L, "ETHUSDT", "next"), BigDecimal.TEN, List.of()));
        f.jdbc.update("UPDATE quant_position SET quantity=0");
        f.jdbc.update("UPDATE quant_strategy_position_state SET status='CLOSED',position_qty=0,updated_at=TIMESTAMP '2099-01-01 00:00:00'");
        reserve(f.second, command(1L, 10L, 101L, "ETHUSDT", "next"), BigDecimal.TEN, List.of());
        assertEquals("RELEASED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity WHERE idempotency_key='first'", String.class));
    }

    @Test
    void exchangePositionsMissingLocallyStillConsumeAccountCapacity() {
        Fixture f = fixture(1, 1);
        var existing = new ExchangeGateway.PositionSnapshot("BTCUSDT", "BOTH", BigDecimal.ONE.negate(), BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
            BigDecimal.ONE, 1, null, null);
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> reserve(f.first, command(1L, 10L, 101L, "ETHUSDT", "next"), BigDecimal.TEN, List.of(existing)));
    }

    @Test
    void signedOneWayShortPositionIsCountedAndCannotBypassAccountLimit() {
        Fixture f = fixture(1, 1);
        // One-way Binance BOTH position amount is signed; a negative local quantity is a live SHORT.
        f.jdbc.update("INSERT INTO quant_position(credential_id,symbol,position_side,quantity) VALUES (1,'BTCUSDT','BOTH',-1)");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> reserve(f.first, command(1L, 10L, 100L, "ETHUSDT", "blocked-short"), BigDecimal.TEN, List.of()));
    }

    @Test
    void liveDoesNotAllowTwoStrategiesOrOppositeDirectionsOnSameExchangeSymbol() {
        Fixture f = fixture(10, 10);
        f.jdbc.update("INSERT INTO quant_position(credential_id,symbol,position_side,quantity) VALUES (1,'BTCUSDT','LONG',1)");
        var newShort = new OpenPositionCommand(1L, 20L, 200L, null, "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, BigDecimal.TEN, "SHORT", "live-conflict", "LIVE", null, 1,
            "ISOLATED", null);
        var blocked = assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.reserve(newShort, BigDecimal.TEN, List.of(), balance(1L, "100", Set.of())));
        assertTrue(blocked.getMessage().contains("单向持仓模式"));
        assertEquals(0L, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity", Long.class));
    }

    @Test
    void liveRejectsNewStrategyEvenWhenOnlyUnknownReservationExistsOnSameSymbol() {
        Fixture f = fixture(10, 10);
        f.jdbc.update("INSERT INTO quant_open_capacity VALUES (1,'pending',10,100,'BTCUSDT','LONG',10,'RESERVED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        var candidate = new OpenPositionCommand(1L, 20L, 200L, null, "BTCUSDT", "SELL", "MARKET", BigDecimal.ONE, BigDecimal.TEN, "SHORT", "live-retry", "LIVE", null, 1,
            "ISOLATED", null);
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.reserve(candidate, BigDecimal.TEN, List.of(), balance(1L, "100", Set.of())));
        assertEquals(1L, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity", Long.class));
    }

    @Test
    void unknownLocalPositionQuantityFailsClosedInsteadOfUsingOneAvailableSlot() {
        Fixture f = fixture(10, 10);
        f.jdbc.update("INSERT INTO quant_position(credential_id,symbol,position_side,quantity) VALUES (1,'BTCUSDT','BOTH',NULL)");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> reserve(f.first, command(1L, 10L, 100L, "ETHUSDT", "unknown-position"), BigDecimal.TEN, List.of()));
    }

    @Test
    void absentMigrationOrUnknownAccountFactsFailClosed() {
        Fixture f = fixture(2, 1);
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> reserve(f.first, command(1L, 10L, 100L, "BTCUSDT", "missing"), BigDecimal.TEN, null));
        f.jdbc.execute("DROP TABLE quant_open_capacity");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> reserve(f.first, command(1L, 10L, 100L, "BTCUSDT", "schema-missing"), BigDecimal.TEN, List.of()));
    }

    @Test
    void nonPaperEntryWithoutTrustedBalanceFailsClosed() {
        Fixture f = fixture(3, 3);
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.reserve(command(1L, 10L, 100L, "BTCUSDT", "no-balance"), BigDecimal.TEN, List.of()));
        assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity", Integer.class));
    }

    @Test
    void closedSlotsAreReleasedBeforePendingStateOverwriteAndStayReleasedAfterNextRejection() {
        Fixture f = fixture(4, 4);
        closedSlot(f, "old-long", "LONG", "RECOVERED", "FILLED");
        f.jdbc.update("INSERT INTO quant_open_capacity VALUES(1,'old-short',10,100,'BTCUSDT','SHORT',10,'RESERVED',TIMESTAMP '2020-01-01 00:00:00',CURRENT_TIMESTAMP)");
        f.jdbc.update("INSERT INTO quant_execution_record VALUES(1,'old-short','RECOVERED','FILLED')");
        var outer = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(f.jdbc.getDataSource())));
        outer.executeWithoutResult(status -> {
            cleanup(f, List.of());
            status.setRollbackOnly();
        });
        f.jdbc.update("UPDATE quant_strategy_position_state SET status='OPEN_PENDING',position_qty=23594,updated_at=CURRENT_TIMESTAMP");
        var tooLarge = command(1L, 10L, 100L, "BTCUSDT", "new");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> reserve(f.first, tooLarge, new BigDecimal("2000"), List.of()));
        assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity WHERE status='RELEASED'", Integer.class));
        reserve(f.first, command(1L, 10L, 100L, "BTCUSDT", "next"), BigDecimal.TEN, List.of());
        assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity WHERE status='RESERVED'", Integer.class));
    }

    @Test
    void cleanupNeverReleasesUnknownPartialOrUnclosedSlots() {
        for (String execution : List.of("PENDING", "UNKNOWN", "RECOVERED")) {
            for (String order : List.of("FILLED", "PARTIALLY_FILLED")) {
                if ("RECOVERED".equals(execution) && "FILLED".equals(order)) {
                    continue;
                }
                Fixture f = fixture(4, 4);
                closedSlot(f, "old", "LONG", execution, order);
                cleanup(f, List.of());
                assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity", String.class));
            }
        }
        Fixture f = fixture(4, 4);
        closedSlot(f, "old", "LONG", "RECOVERED", "FILLED");
        f.jdbc.update("UPDATE quant_strategy_position_state SET status='OPEN_PENDING'");
        cleanup(f, List.of());
        assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity", String.class));
    }

    @Test
    void cleanupRequiresEmptyExchangeAndLocalPositionsAndNewerClose() {
        Fixture f = fixture(4, 4);
        closedSlot(f, "old", "LONG", "RECOVERED", "FILLED");
        var live = new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE, 1,
            null, null);
        cleanup(f, List.of(live));
        assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity", String.class));
        f.jdbc.update("INSERT INTO quant_position(credential_id,symbol,position_side,quantity) VALUES(1,'BTCUSDT','LONG',1)");
        cleanup(f, List.of());
        assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity", String.class));
        f.jdbc.update("UPDATE quant_position SET quantity=0");
        f.jdbc.update("UPDATE quant_strategy_position_state SET updated_at=TIMESTAMP '2019-01-01 00:00:00'");
        cleanup(f, List.of());
        assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity", String.class));
        assertThrows(RuntimeException.class, () -> cleanup(f, null));
    }

    @Test
    void closedStateWithPendingActionOrUnknownLocalQuantityCannotReleaseCapacity() {
        Fixture f = fixture(4, 4);
        closedSlot(f, "old", "LONG", "RECOVERED", "FILLED");
        f.jdbc.update("UPDATE quant_strategy_position_state SET pending_action='OPEN'");
        cleanup(f, List.of());
        assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity", String.class));
        f.jdbc.update("UPDATE quant_strategy_position_state SET pending_action=NULL");
        f.jdbc.update("INSERT INTO quant_position(credential_id,symbol,position_side,quantity) VALUES(1,'BTCUSDT','LONG',NULL)");
        cleanup(f, List.of());
        assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity", String.class));
    }

    private void closedSlot(Fixture f, String id, String direction, String execution, String order) {
        f.jdbc.update("INSERT INTO quant_strategy_instance VALUES(100,10,1,1000)");
        f.jdbc.update("INSERT INTO quant_strategy_symbol VALUES(1000,10000)");
        f.jdbc.update("INSERT INTO quant_symbol VALUES(10000,'BTCUSDT')");
        f.jdbc.update("INSERT INTO quant_strategy_position_state (instance_id,status,position_qty,direction,updated_at) VALUES(100,'CLOSED',23594,?,CURRENT_TIMESTAMP)", direction);
        f.jdbc.update("INSERT INTO quant_open_capacity VALUES(1,?,10,100,'BTCUSDT',?,10,'RESERVED',TIMESTAMP '2020-01-01 00:00:00',CURRENT_TIMESTAMP)", id, direction);
        f.jdbc.update("INSERT INTO quant_execution_record VALUES(1,?,?,?)", id, execution, order);
    }

    private void cleanup(Fixture f, List<ExchangeGateway.PositionSnapshot> positions) {
        f.first.releaseClosedForInstance(1L, 100L, "BTCUSDT", positions);
    }

    @Test
    void concurrentSymbolsAcrossTwoNodesCannotReuseSameFunds() throws Exception {
        Fixture f = fixture(10, 10);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                int number = i;
                results.add(executor.submit(() -> {
                    start.await();
                    try {
                        (number % 2 == 0 ? f.first : f.second).reserve(command(1L, 10L, 100L + number, "S" + number, "money" + number), new BigDecimal("6"), List.of(),
                            balance(1L, "10", Set.of()));
                        return true;
                    } catch (OpenCapacityService.CapacityBlockedException blocked) {
                        return false;
                    }
                }));
            }
            start.countDown();
            int admitted = 0;
            for (Future<Boolean> result : results) {
                if (result.get(5, TimeUnit.SECONDS)) {
                    admitted++;
                }
            }
            assertEquals(1, admitted);
            assertEquals(new BigDecimal("6.0000000000000000"), f.jdbc.queryForObject("SELECT SUM(reserved_margin) FROM quant_open_capacity WHERE status='RESERVED'",
                BigDecimal.class));
        }
    }

    @Test
    void filledCoveredByNewSnapshotIsNotDeductedTwiceButUnknownStillReserves() {
        Fixture f = fixture(10, 10);
        f.first.reserve(command(1L, 10L, 100L, "BTCUSDT", "filled"), new BigDecimal("40"), List.of(), balance(1L, "100", Set.of()));
        assertEquals(0, new BigDecimal("60").compareTo(f.first.availableBalance(1L, balance(1L, "100", Set.of()))));
        f.jdbc.update("INSERT INTO quant_execution_record VALUES (1,'filled','CONFIRMED','FILLED')");
        var covered = f.first.balanceCoverage(1L);
        assertEquals(Set.of("filled"), covered);
        var newBalance = balance(1L, "60", covered);
        assertEquals(0, new BigDecimal("60").compareTo(f.first.availableBalance(1L, newBalance)));
        f.second.reserve(command(1L, 10L, 101L, "ETHUSDT", "unknown"), new BigDecimal("30"), List.of(), newBalance);
        f.jdbc.update("INSERT INTO quant_execution_record VALUES (1,'unknown','UNKNOWN','FILLED')");
        assertEquals(Set.of("filled"), f.first.balanceCoverage(1L));
        assertEquals(0, new BigDecimal("30").compareTo(f.first.availableBalance(1L, newBalance)));
        f.first.releaseFailed(1L, "unknown");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.reserve(command(1L, 10L, 102L, "PUMPUSDT", "third"), new BigDecimal("31"), List.of(),
            newBalance));
        f.jdbc.update("UPDATE quant_execution_record SET execution_status='FAILED' WHERE idempotency_key='unknown'");
        f.first.releaseFailed(1L, "unknown");
        assertEquals(0, new BigDecimal("60").compareTo(f.first.availableBalance(1L, newBalance)));
    }

    @Test
    void legacyUnknownMarginAndExpiredOrOtherAccountSnapshotsFailClosed() {
        Fixture f = fixture(10, 10);
        reserve(f.first, command(1L, 10L, 100L, "BTCUSDT", "legacy"), BigDecimal.TEN, List.of());
        f.jdbc.update("UPDATE quant_open_capacity SET reserved_margin=NULL");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.availableBalance(1L, balance(1L, "100", Set.of())));
        var command = command(1L, 10L, 101L, "ETHUSDT", "new");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.reserve(command, BigDecimal.TEN, List.of(), balance(2L, "100", Set.of())));
        var expired = new org.dromara.quant.market.AccountBalanceSnapshot(1L, BigDecimal.TEN, Set.of(), System.nanoTime() - 1);
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.reserve(command, BigDecimal.ONE, List.of(), expired));
    }

    @Test
    void absentMarginMigrationCannotCreateTrustedBalanceCoverage() {
        Fixture f = fixture(3, 3);
        f.jdbc.execute("ALTER TABLE quant_open_capacity DROP COLUMN reserved_margin");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> f.first.availableBalance(1L, balance(1L, "100", Set.of())));
    }

    @Test
    void readOnlyRetryCheckDoesNotCreateRecordsAndRecognizesLateFailedExecution() {
        Fixture f = fixture(1, 1);
        reserve(f.first, command(1L, 10L, 100L, "BTCUSDT", "old"), BigDecimal.TEN, List.of());
        f.jdbc.update("INSERT INTO quant_execution_record VALUES (1,'old','UNKNOWN','NEW')");
        var candidate = command(1L, 10L, 101L, "ETHUSDT", "retry");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.second.requireCanReserve(candidate, BigDecimal.TEN, List.of(), balance(1L, "10", Set.of())));
        f.jdbc.update("UPDATE quant_execution_record SET execution_status='FAILED' WHERE idempotency_key='old'");
        assertDoesNotThrow(() -> f.second.requireCanReserve(candidate, BigDecimal.TEN, List.of(), balance(1L, "10", Set.of())));
        assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity WHERE idempotency_key='old'", String.class));
        assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity", Integer.class));
        assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_execution_record", Integer.class));
        f.second.reserve(candidate, BigDecimal.TEN, List.of(), balance(1L, "10", Set.of()));
        assertEquals("RELEASED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity WHERE idempotency_key='old'", String.class));
    }

    @Test
    void readOnlyRetryRecognizesConfirmedClosedSlotWithoutDeductingItsMargin() {
        Fixture f = fixture(1, 1);
        reserve(f.first, command(1L, 10L, 100L, "BTCUSDT", "old"), BigDecimal.TEN, List.of());
        f.jdbc.update("INSERT INTO quant_execution_record VALUES (1,'old','RECOVERED','FILLED')");
        f.jdbc.update("INSERT INTO quant_strategy_instance VALUES (100,10,1,1000)");
        f.jdbc.update("INSERT INTO quant_strategy_position_state (instance_id,status,position_qty,direction,updated_at,pending_action,recovery_required,unsafe_recovery) VALUES (100,'CLOSED',0,'LONG',TIMESTAMPADD(SECOND,1,CURRENT_TIMESTAMP),NULL,'0','0')");
        var candidate = command(1L, 10L, 101L, "ETHUSDT", "retry");
        assertDoesNotThrow(() -> f.second.requireCanReserve(candidate, BigDecimal.TEN, List.of(), balance(1L, "10", Set.of())));
        assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity WHERE idempotency_key='old'", String.class));
        f.second.reserve(candidate, BigDecimal.TEN, List.of(), balance(1L, "10", Set.of()));
        assertEquals("RELEASED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity WHERE idempotency_key='old'", String.class));
    }

    @Test
    void readOnlyRetryRejectsUnknownAndInsufficientFundsButAcceptsRefreshedBalance() {
        Fixture f = fixture(10, 10);
        var candidate = command(1L, 10L, 100L, "BTCUSDT", "retry");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.requireCanReserve(candidate, new BigDecimal("20"), List.of(), balance(1L, "10", Set.of())));
        assertDoesNotThrow(() -> f.first.requireCanReserve(candidate, new BigDecimal("20"), List.of(), balance(1L, "30", Set.of())));
        assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity", Integer.class));
        reserve(f.first, candidate, BigDecimal.TEN, List.of());
        f.jdbc.update("INSERT INTO quant_execution_record VALUES (1,'retry','UNKNOWN','FILLED')");
        assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.second.requireCanReserve(command(1L, 10L, 101L, "BTCUSDT", "new"), BigDecimal.ONE, List.of(),
            balance(1L, "100", Set.of())));
        assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity WHERE idempotency_key='retry'", String.class));
    }

    @Test
    void newHedgeSignalReusesCapacityOnlyAfterBothPreviousLegsAreProvenClosed() {
        Fixture f = fixture(2, 2);
        reserveOldHedgeRound(f, "0", "CLOSED");

        f.first.reserveBoth(longCommand(1L, 10L, 100L, "BTCUSDT", "fresh-long", "TESTNET"), BigDecimal.TEN,
            shortCommand(1L, 10L, 100L, "BTCUSDT", "fresh-short", "TESTNET"), BigDecimal.TEN,
            List.of(), balance(1L, "1000", Set.of()), prepared(true));

        assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity WHERE status='RELEASED'", Integer.class));
        assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity WHERE status='RESERVED'", Integer.class));
    }

    @Test
    void closedLongCannotReleaseTheShortReservationWhileShortRecoveryIsPending() {
        Fixture f = fixture(2, 2);
        reserveOldHedgeRound(f, "1", "CLOSED");
        f.first.releaseClosedForInstance(1L, 100L, "BTCUSDT", List.of());

        assertEquals("RELEASED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity WHERE idempotency_key='old-long'", String.class));
        assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity WHERE idempotency_key='old-short'", String.class));
        var blocked = assertThrows(OpenCapacityService.CapacityBlockedException.class, () -> f.first.reserveBoth(
            longCommand(1L, 10L, 100L, "BTCUSDT", "fresh-long", "TESTNET"), BigDecimal.TEN,
            shortCommand(1L, 10L, 100L, "BTCUSDT", "fresh-short", "TESTNET"), BigDecimal.TEN,
            List.of(), balance(1L, "1000", Set.of()), prepared(true)));
        assertTrue(blocked.signalInvalid());
    }

    @Test
    void terminalShortExecutionCannotBorrowClosedFactsFromAnotherRound() {
        Fixture f = fixture(2, 2);
        reserveOldHedgeRound(f, "0", "CLOSED");
        f.jdbc.update("UPDATE quant_strategy_hedge_round SET short_idempotency_key='another-short' WHERE id=20");
        f.first.releaseClosedForInstance(1L, 100L, "BTCUSDT", List.of());

        assertEquals("RESERVED", f.jdbc.queryForObject("SELECT status FROM quant_open_capacity WHERE idempotency_key='old-short'", String.class));
    }

    private void reserveOldHedgeRound(Fixture f, String shortRecovery, String shortLegStatus) {
        f.jdbc.update("UPDATE quant_strategy SET plugin_code='dual_hedge_slope' WHERE id=10");
        f.first.reserveBoth(longCommand(1L, 10L, 100L, "BTCUSDT", "old-long", "TESTNET"), BigDecimal.TEN,
            shortCommand(1L, 10L, 100L, "BTCUSDT", "old-short", "TESTNET"), BigDecimal.TEN,
            List.of(), balance(1L, "1000", Set.of()), prepared(true));
        f.jdbc.update("INSERT INTO quant_execution_record VALUES (1,'old-long','CONFIRMED','FILLED'),(1,'old-short','RECOVERED','FILLED')");
        f.jdbc.update("INSERT INTO quant_strategy_instance VALUES(100,10,1,1000)");
        f.jdbc.update("INSERT INTO quant_strategy_hedge_round VALUES(20,1,10,100,'BTCUSDT','old-long','old-short','CLOSED',?,501,502)", shortLegStatus);
        f.jdbc.update("""
            INSERT INTO quant_strategy_position_state
                (instance_id,status,position_qty,direction,updated_at,recovery_required,unsafe_recovery,leg_key,position_id,position_cycle_key)
            VALUES (100,'CLOSED',0,'LONG',TIMESTAMPADD(SECOND,1,CURRENT_TIMESTAMP),'0','0','LONG',501,'previous-long'),
                   (100,'CLOSED',0,'SHORT',TIMESTAMPADD(SECOND,1,CURRENT_TIMESTAMP),?,'0','SHORT',502,'previous-short')
            """, shortRecovery);
    }

    @Test
    void hedgeCoordinatorReleasesPreviousSlotsBeforeReplacingClosedStates() {
        Fixture f = fixture(2, 2);
        reserveOldHedgeRound(f, "0", "CLOSED");
        var round = new org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound();
        round.setId(21L);
        round.setCredentialId(1L);
        round.setStrategyId(10L);
        round.setInstanceId(100L);
        round.setSymbol("BTCUSDT");
        round.setStatus("SIGNAL_READY");
        round.setLongLegStatus("NOT_STARTED");
        round.setShortLegStatus("NOT_STARTED");
        round.setLongIdempotencyKey("fresh-long");
        round.setShortIdempotencyKey("fresh-short");
        round.setLongClientOrderId("fresh-long");
        round.setShortClientOrderId("fresh-short");
        round.setVersion(4);
        round.setReferencePrice(BigDecimal.TEN);
        round.setLeverage(1);
        round.setTargetMarginPerLeg(BigDecimal.TEN);
        round.setStrategyParamsSnapshot("{}");

        var rounds = mock(org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService.class);
        var positions = mock(org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgePositionStateService.class);
        var executions = mock(org.dromara.quant.execution.ExecutionRecordService.class);
        org.mockito.Mockito.when(rounds.findByIdForUpdate(21L)).thenReturn(round);
        org.mockito.Mockito.when(executions.tryCreateReservedOpen(
            org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(10L), org.mockito.ArgumentMatchers.eq(100L),
            org.mockito.ArgumentMatchers.eq("BTCUSDT"), org.mockito.ArgumentMatchers.any(BigDecimal.class),
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
            .thenAnswer(call -> new org.dromara.quant.execution.domain.QuantExecutionRecord());

        org.mockito.Mockito.doAnswer(call -> {
            String leg = call.getArgument(1);
            f.jdbc.update("UPDATE quant_strategy_position_state SET status='OPEN_PENDING' WHERE instance_id=100 AND leg_key=?", leg);
            return null;
        }).when(positions).prepareHedgeLegOpen(
            org.mockito.ArgumentMatchers.eq(100L), org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any(BigDecimal.class), org.mockito.ArgumentMatchers.eq(BigDecimal.TEN),
            org.mockito.ArgumentMatchers.eq(1), org.mockito.ArgumentMatchers.eq(BigDecimal.TEN),
            org.mockito.ArgumentMatchers.eq("{}"));
        var coordinator = new org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeOpeningCoordinator(f.first, executions, rounds, positions);
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
            new DataSourceTransactionManager(Objects.requireNonNull(f.jdbc.getDataSource())));
        var preparation = prepared(true);
        transaction.executeWithoutResult(status -> coordinator.reserveAndBeginDispatch(21L, 4,
            frozenHedgeCommand("BUY", "LONG", "fresh-long", preparation.rule()), BigDecimal.TEN,
            frozenHedgeCommand("SELL", "SHORT", "fresh-short", preparation.rule()), BigDecimal.TEN,
            List.of(), balance(1L, "1000", Set.of()), preparation));

        assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_open_capacity WHERE status='RELEASED'", Integer.class));
        assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_strategy_position_state WHERE status='OPEN_PENDING'", Integer.class));
        org.mockito.Mockito.verify(rounds).beginOpeningDispatch(21L, 4);
    }

    private static OpenPositionCommand frozenHedgeCommand(String side, String direction, String id, ExchangeGateway.SymbolRule rule) {
        return new OpenPositionCommand(1L, 10L, 100L, null, "BTCUSDT", side, "MARKET", BigDecimal.ONE,
            BigDecimal.TEN, direction, id, "TESTNET", rule, 1, "ISOLATED", null, BigDecimal.TEN,
            Instant.now().plusSeconds(60), Instant.now(), null, null,
            new OpenPositionCommand.ExecutionRuleSnapshot(rule.marketStepSize(), rule.marketMinQuantity(),
                rule.marketMaxQuantity(), rule.minNotional()));
    }

    private Fixture fixture(int accountLimit, int strategyLimit) {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE quant_credential (id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE quant_risk_config (credential_id BIGINT, max_open_positions INT)");
        jdbc.execute("CREATE TABLE quant_strategy (id BIGINT PRIMARY KEY, max_open_count INT, plugin_code VARCHAR(64))");
        jdbc.execute("CREATE TABLE quant_position (credential_id BIGINT, symbol VARCHAR(32), position_side VARCHAR(8), quantity DECIMAL(30,16), id BIGINT)");
        jdbc.execute("CREATE TABLE quant_strategy_instance (id BIGINT, strategy_id BIGINT, credential_id BIGINT, strategy_symbol_id BIGINT)");
        jdbc.execute("CREATE TABLE quant_strategy_symbol (id BIGINT, symbol_id BIGINT)");
        jdbc.execute("CREATE TABLE quant_symbol (id BIGINT, symbol VARCHAR(32))");
        jdbc.execute("CREATE TABLE quant_strategy_position_state (instance_id BIGINT, status VARCHAR(32), position_qty DECIMAL(30,16), direction VARCHAR(8), updated_at " +
            "TIMESTAMP, pending_action VARCHAR(32), recovery_required VARCHAR(1), unsafe_recovery VARCHAR(1), " +
            "leg_key VARCHAR(8) DEFAULT 'SINGLE', position_id BIGINT, position_cycle_key VARCHAR(36))");
        jdbc.execute("CREATE TABLE quant_strategy_hedge_round (id BIGINT PRIMARY KEY, credential_id BIGINT, strategy_id BIGINT, instance_id BIGINT, symbol VARCHAR(32), long_idempotency_key VARCHAR(160), short_idempotency_key VARCHAR(160), long_leg_status VARCHAR(32), short_leg_status VARCHAR(32), long_position_id BIGINT, short_position_id BIGINT)");
        jdbc.execute("CREATE TABLE quant_execution_record (credential_id BIGINT, idempotency_key VARCHAR(160), execution_status VARCHAR(16), exchange_order_status VARCHAR(32))");
        jdbc.execute("CREATE TABLE quant_open_capacity (credential_id BIGINT, idempotency_key VARCHAR(160), strategy_id BIGINT, instance_id BIGINT, symbol VARCHAR(32), " +
            "position_side VARCHAR(8), reserved_margin DECIMAL(38,16), status VARCHAR(16), created_at TIMESTAMP, updated_at TIMESTAMP, PRIMARY KEY(credential_id,idempotency_key)" +
            ")");
        jdbc.execute("CREATE TABLE quant_protection_order (id BIGINT, credential_id BIGINT, symbol VARCHAR(32), close_position BOOLEAN, status VARCHAR(20), exchange_order_id BIGINT, executed_quantity DECIMAL(20,8), position_cycle_key VARCHAR(36), client_order_id VARCHAR(128), position_id BIGINT, position_side VARCHAR(8), protection_type VARCHAR(32), order_type VARCHAR(32), working_type VARCHAR(16), quantity DECIMAL(20,8))");
        jdbc.execute("CREATE TABLE quant_order_dispatch_ticket (credential_id BIGINT, symbol VARCHAR(32), client_order_id VARCHAR(80), operation_type VARCHAR(16), idempotency_key VARCHAR(160), dispatch_status VARCHAR(32), exchange_order_id BIGINT)");
        jdbc.update("INSERT INTO quant_credential VALUES (1),(2)");
        jdbc.update("INSERT INTO quant_risk_config VALUES (1,?),(2,?)", accountLimit, accountLimit);
        jdbc.update("INSERT INTO quant_strategy (id,max_open_count) VALUES (10,?),(20,?),(30,?)", strategyLimit, strategyLimit, strategyLimit);
        var risk = mock(RiskDecisionService.class);
        // 使用 MyBatis-Spring 的 SqlSessionTemplate 验证 Mapper 与 DataSourceTransactionManager 共享事务。
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(false);
        configuration.addMapper(org.dromara.quant.risk.mapper.OpenCapacityMapper.class);
        var factoryBean = new org.mybatis.spring.SqlSessionFactoryBean();
        factoryBean.setDataSource(source);
        factoryBean.setConfiguration(configuration);
        factoryBean.setMapperLocations(new org.springframework.core.io.ClassPathResource("mapper/quant/OpenCapacityMapper.xml"));
        try {
            var factory = Objects.requireNonNull(factoryBean.getObject());
            var session = new org.mybatis.spring.SqlSessionTemplate(factory);
            var mapper = session.getMapper(org.dromara.quant.risk.mapper.OpenCapacityMapper.class);
            var plugin = new org.dromara.quant.strategy.macross.MaCrossStepStrategy();
            return new Fixture(jdbc, new OpenCapacityService(mapper, new DataSourceTransactionManager(source), risk, List.of(plugin)),
                new OpenCapacityService(mapper, new DataSourceTransactionManager(source), risk, List.of(plugin)));
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot initialize transactional MyBatis capacity fixture", ex);
        }
    }

    private record Fixture(JdbcTemplate jdbc, OpenCapacityService first, OpenCapacityService second) {
    }
}
