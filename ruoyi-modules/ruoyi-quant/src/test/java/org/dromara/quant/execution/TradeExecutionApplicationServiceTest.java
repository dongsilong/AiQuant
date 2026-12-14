package org.dromara.quant.execution;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.risk.domain.QuantRiskConfig;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@Tag("dev")
class TradeExecutionApplicationServiceTest {

    @Test
    void reservedHedgeOpenBuildsCommandFromClaimedOpenReservation() throws Exception {
        var constructor = TradeExecutionApplicationService.class.getConstructors()[0];
        Object[] arguments = Arrays.stream(constructor.getParameterTypes())
            .map(type -> type == QuantProperties.class ? new QuantProperties() : mock(type))
            .toArray();
        var service = (TradeExecutionApplicationService) constructor.newInstance(arguments);
        var credentialMapper = (QuantCredentialMapper) ReflectionTestUtils.getField(service, "credentialMapper");
        var symbolMapper = (QuantSymbolMapper) ReflectionTestUtils.getField(service, "symbolMapper");
        var riskMapper = (QuantRiskConfigMapper) ReflectionTestUtils.getField(service, "riskMapper");
        var executionPort = (TradeExecutionPort) ReflectionTestUtils.getField(service, "executionPort");
        var credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        credential.setCredentialRuntimeVersion(7L);
        credential.setStatus("0");
        credential.setTradePermission(true);
        credential.setWithdrawalDisabled(true);
        credential.setConnectionStatus("NORMAL");
        when(credentialMapper.selectById(3L)).thenReturn(credential);
        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        symbol.setPricePrecision(2);
        symbol.setQuantityPrecision(3);
        symbol.setStatus("0");
        when(symbolMapper.selectOne(any())).thenReturn(symbol);
        when(riskMapper.selectOne(any())).thenReturn(new QuantRiskConfig());
        when(executionPort.openReserved(any(), any(), any())).thenReturn(new ExecutionResult(true, "NEW", 12L, "stored-open-client"));
        var reservation = new QuantExecutionRecord();
        reservation.setId(91L);
        reservation.setCredentialId(3L);
        reservation.setStrategyId(2L);
        reservation.setStrategyInstanceId(1L);
        reservation.setOperationType("OPEN");
        reservation.setSymbol("BTCUSDT");
        reservation.setTargetQuantity(new BigDecimal("0.25"));
        reservation.setIdempotencyKey("hedge-open-long");
        reservation.setClientOrderId("stored-open-client");
        reservation.setExecutionStatus("RESERVED");
        reservation.setClaimToken("claim-token");

        service.openReservedByRuntime(reservation, "LONG", "claim-token", new BigDecimal("100"), 10, "ISOLATED", 7L, 5L, null,
            new OpenPositionCommand.ExecutionRuleSnapshot(new BigDecimal("0.001"), BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("5")));

        var captor = org.mockito.ArgumentCaptor.forClass(OpenPositionCommand.class);
        verify(executionPort).openReserved(captor.capture(), org.mockito.ArgumentMatchers.same(reservation),
            org.mockito.ArgumentMatchers.eq("claim-token"));
        OpenPositionCommand command = captor.getValue();
        assertEquals("BUY", command.side());
        assertEquals("LONG", command.positionSide());
        assertEquals(new BigDecimal("0.25"), command.quantity());
        assertEquals(new BigDecimal("25.00"), command.notional());
        assertEquals("hedge-open-long", command.idempotencyKey());
        assertEquals(7L, command.credentialRuntimeVersion());
        assertEquals(10, command.leverage());
        assertEquals("ISOLATED", command.marginMode());
        assertEquals(5L, command.computeEpoch());
        assertEquals(new BigDecimal("0.001"), command.executionRuleSnapshot().marketQuantityStep());
    }

    @Test
    void dualHedgeCapacityPreparationUsesOneFreshEquityAndPositionSnapshotForBothLegs() throws Exception {
        var constructor = TradeExecutionApplicationService.class.getConstructors()[0];
        Object[] arguments = Arrays.stream(constructor.getParameterTypes())
            .map(type -> type == QuantProperties.class ? new QuantProperties() : mock(type))
            .toArray();
        var service = (TradeExecutionApplicationService) constructor.newInstance(arguments);
        var credentialMapper = (QuantCredentialMapper) ReflectionTestUtils.getField(service, "credentialMapper");
        var preparation = (TradingPreparationService) ReflectionTestUtils.getField(service, "preparationService");
        var positionCache = mock(org.dromara.quant.market.AccountPositionCache.class);
        var capacity = mock(org.dromara.quant.risk.OpenCapacityService.class);
        ReflectionTestUtils.setField(service, "positionCache", positionCache);
        ReflectionTestUtils.setField(service, "openCapacityService", capacity);

        var credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        credential.setCredentialRuntimeVersion(7L);
        when(credentialMapper.selectById(3L)).thenReturn(credential);
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
            new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING");
        var prepared = new TradingPreparationService.Prepared(new ExchangeGateway.PositionMode(true), rule,
            System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
        when(preparation.requireReady(3L, "BTCUSDT", 10, "ISOLATED")).thenReturn(prepared);
        var positions = java.util.List.<ExchangeGateway.PositionSnapshot>of();
        when(positionCache.requirePositions(3L)).thenReturn(positions);
        var balance = new org.dromara.quant.market.AccountBalanceSnapshot(3L, new BigDecimal("900"),
            new BigDecimal("1000"), java.util.Set.of(), System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30));

        service.reserveDualHedgeOpenCapacityForRuntime(3L, 10L, 100L, "BTCUSDT",
            new BigDecimal("0.5"), new BigDecimal("0.5"), new BigDecimal("100"), 10, "ISOLATED",
            "dual-long-key", "dual-short-key", balance);

        var captor = org.mockito.ArgumentCaptor.forClass(OpenPositionCommand.class);
        verify(capacity).reserveBoth(captor.capture(), org.mockito.ArgumentMatchers.eq(new BigDecimal("50.0")),
            captor.capture(), org.mockito.ArgumentMatchers.eq(new BigDecimal("50.0")),
            org.mockito.ArgumentMatchers.same(positions), org.mockito.ArgumentMatchers.same(balance),
            org.mockito.ArgumentMatchers.eq(new org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot(
                prepared.positionMode(), prepared.rule(), prepared.expiresAtNanos())));
        assertEquals("LONG", captor.getAllValues().get(0).positionSide());
        assertEquals("SHORT", captor.getAllValues().get(1).positionSide());
        assertEquals("dual-long-key", captor.getAllValues().get(0).idempotencyKey());
        assertEquals("dual-short-key", captor.getAllValues().get(1).idempotencyKey());
        assertEquals(7L, captor.getAllValues().get(0).credentialRuntimeVersion());
        verify(positionCache).requirePositions(3L);

        assertThrows(org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException.class, () ->
            service.reserveDualHedgeOpenCapacityForRuntime(3L, 10L, 100L, "BTCUSDT",
                new BigDecimal("11"), new BigDecimal("0.5"), new BigDecimal("100"), 10, "ISOLATED",
                "oversized-long", "oversized-short", balance));
    }

    @Test
    void dualHedgeCapacityPreparationRejectsInsufficientEquityBeforeReservation() throws Exception {
        var constructor = TradeExecutionApplicationService.class.getConstructors()[0];
        Object[] arguments = Arrays.stream(constructor.getParameterTypes())
            .map(type -> type == QuantProperties.class ? new QuantProperties() : mock(type))
            .toArray();
        var service = (TradeExecutionApplicationService) constructor.newInstance(arguments);
        var balance = new org.dromara.quant.market.AccountBalanceSnapshot(3L, new BigDecimal("900"),
            null, java.util.Set.of(), System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30));

        assertThrows(org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException.class, () ->
            service.reserveDualHedgeOpenCapacityForRuntime(3L, 10L, 100L, "BTCUSDT",
                BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("100"), 10, "ISOLATED",
                "dual-long-key", "dual-short-key", balance));
    }

    @Test
    void unknownHedgeCloseCannotBeDispatchedAgain() throws Exception {
        var constructor = TradeExecutionApplicationService.class.getConstructors()[0];
        Object[] arguments = Arrays.stream(constructor.getParameterTypes())
            .map(type -> type == QuantProperties.class ? new QuantProperties() : mock(type))
            .toArray();
        var service = (TradeExecutionApplicationService) constructor.newInstance(arguments);
        var credentialMapper = (QuantCredentialMapper) ReflectionTestUtils.getField(service, "credentialMapper");
        var symbolMapper = (QuantSymbolMapper) ReflectionTestUtils.getField(service, "symbolMapper");
        var riskMapper = (QuantRiskConfigMapper) ReflectionTestUtils.getField(service, "riskMapper");
        var executionPort = (TradeExecutionPort) ReflectionTestUtils.getField(service, "executionPort");
        var reservation = new QuantExecutionRecord();
        reservation.setId(91L);
        reservation.setCredentialId(3L);
        reservation.setStrategyId(2L);
        reservation.setStrategyInstanceId(1L);
        reservation.setPositionId(44L);
        reservation.setPositionCycleKey("hedge-cycle");
        reservation.setTargetQuantity(new BigDecimal("0.25"));
        reservation.setOperationType("CLOSE");
        reservation.setSymbol("BTCUSDT");
        reservation.setIdempotencyKey("hedge-manual-close");
        reservation.setClientOrderId("manual-close-client");
        reservation.setExecutionStatus("UNKNOWN");
        reservation.setClaimToken("claim-token");

        assertThrows(IllegalArgumentException.class,
            () -> service.closeReservedByRuntime(reservation, "LONG", "claim-token", 7L));

        verifyNoInteractions(credentialMapper, symbolMapper, riskMapper, executionPort);
    }

    @ParameterizedTest
    @CsvSource({"LONG,SELL", "SHORT,BUY"})
    void reservedHedgeCloseMapsDirectionToMatchingOrderSideAndPositionSide(String direction, String expectedSide) throws Exception {
        var constructor = TradeExecutionApplicationService.class.getConstructors()[0];
        Object[] arguments = Arrays.stream(constructor.getParameterTypes())
            .map(type -> type == QuantProperties.class ? new QuantProperties() : mock(type))
            .toArray();
        var service = (TradeExecutionApplicationService) constructor.newInstance(arguments);

        var credentialMapper = (QuantCredentialMapper) ReflectionTestUtils.getField(service, "credentialMapper");
        var symbolMapper = (QuantSymbolMapper) ReflectionTestUtils.getField(service, "symbolMapper");
        var riskMapper = (QuantRiskConfigMapper) ReflectionTestUtils.getField(service, "riskMapper");
        var gateway = (ExchangeGateway) ReflectionTestUtils.getField(service, "gateway");
        var executionPort = (TradeExecutionPort) ReflectionTestUtils.getField(service, "executionPort");

        var credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        credential.setCredentialRuntimeVersion(7L);
        credential.setStatus("0");
        credential.setTradePermission(true);
        credential.setWithdrawalDisabled(true);
        credential.setConnectionStatus("NORMAL");
        when(credentialMapper.selectById(3L)).thenReturn(credential);

        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        symbol.setPricePrecision(2);
        symbol.setQuantityPrecision(3);
        symbol.setStatus("0");
        when(symbolMapper.selectOne(any())).thenReturn(symbol);
        when(riskMapper.selectOne(any())).thenReturn(new QuantRiskConfig());
        when(gateway.queryPositionMode(any())).thenReturn(new ExchangeGateway.PositionMode(true));
        when(executionPort.close(any())).thenReturn(new ExecutionResult(true, "NEW", 123L, "manual-close-client"));

        var reservation = new QuantExecutionRecord();
        reservation.setId(91L);
        reservation.setCredentialId(3L);
        reservation.setStrategyId(2L);
        reservation.setStrategyInstanceId(1L);
        reservation.setPositionId(44L);
        reservation.setPositionCycleKey("hedge-cycle");
        reservation.setTargetQuantity(new BigDecimal("0.25"));
        reservation.setOperationType("CLOSE");
        reservation.setSymbol("BTCUSDT");
        reservation.setIdempotencyKey("hedge-manual-close");
        reservation.setClientOrderId("manual-close-client");
        reservation.setExecutionStatus("RESERVED");
        reservation.setClaimToken("claim-token");

        service.closeReservedByRuntime(reservation, direction, "claim-token", 7L);

        var captor = org.mockito.ArgumentCaptor.forClass(ClosePositionCommand.class);
        verify(executionPort).close(captor.capture());
        ClosePositionCommand command = captor.getValue();
        assertEquals(expectedSide, command.side());
        assertEquals(direction, command.positionSide());
        assertEquals(new BigDecimal("0.25"), command.quantity());
        assertEquals("hedge-manual-close", command.idempotencyKey());
        assertEquals(91L, command.reservedExecutionRecordId());
        assertEquals("claim-token", command.reservationClaimToken());
        assertEquals(7L, command.credentialRuntimeVersion());
        assertEquals(44L, command.positionId());
        assertEquals("hedge-cycle", command.positionCycleKey());
        verify(gateway).queryPositionMode(any());
    }
}
