package org.dromara.quant.execution;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.reconcile.TradingReconciliationService;
import org.dromara.quant.risk.domain.QuantRiskConfig;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;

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
    void openRecoveryUsesCommittedAccountReconciliationRatherThanRawPositionQuery() throws Exception {
        var constructor = TradeExecutionApplicationService.class.getConstructors()[0];
        Object[] arguments = Arrays.stream(constructor.getParameterTypes())
            .map(type -> type == QuantProperties.class ? new QuantProperties() : mock(type))
            .toArray();
        var service = (TradeExecutionApplicationService) constructor.newInstance(arguments);
        var credentials = (QuantCredentialMapper) ReflectionTestUtils.getField(service, "credentialMapper");
        var reconciliation = mock(TradingReconciliationService.class);
        ReflectionTestUtils.setField(service, "tradingReconciliation", reconciliation);
        var credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        credential.setStatus("0");
        when(credentials.selectById(3L)).thenReturn(credential);
        when(reconciliation.refreshPositionsForOpenRecovery(credential)).thenReturn(List.of());

        assertEquals(List.of(), service.reconcilePositionsForOpenRecovery(3L));

        verify(reconciliation).refreshPositionsForOpenRecovery(credential);
        verifyNoInteractions(ReflectionTestUtils.getField(service, "accountPositionSnapshotQuery"));
    }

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
        symbol.setStatus("1");
        assertThrows(org.dromara.common.core.exception.ServiceException.class,
            () -> service.openReservedByRuntime(reservation, "LONG", "claim-token", new BigDecimal("100"), 10, "ISOLATED", 7L, 5L, null,
                new OpenPositionCommand.ExecutionRuleSnapshot(new BigDecimal("0.001"), BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("5"))));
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
    @CsvSource({"LONG,SELL,true,0", "SHORT,BUY,true,0", "LONG,SELL,false,0", "SHORT,BUY,false,0",
        "LONG,SELL,true,1", "SHORT,BUY,true,1", "LONG,SELL,false,1", "SHORT,BUY,false,1"})
    void hedgeCloseMapsDirectionWithoutReadingEntryRisk(String direction, String expectedSide, boolean reserved, String symbolStatus) throws Exception {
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
        credential.setRunMode("LIVE");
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
        symbol.setStatus(symbolStatus);
        when(symbolMapper.selectOne(any())).thenReturn(symbol);
        when(riskMapper.selectOne(any())).thenThrow(new org.springframework.dao.DataRetrievalFailureException("risk table unavailable"));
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

        if (reserved) {
            service.closeReservedByRuntime(reservation, direction, "claim-token", 7L);
        } else {
            service.closeByRuntime(3L, 2L, 1L, "BTCUSDT", expectedSide, direction, reservation.getTargetQuantity(),
                reservation.getIdempotencyKey(), 7L, null, null, reservation.getPositionId(), reservation.getPositionCycleKey());
        }

        var captor = org.mockito.ArgumentCaptor.forClass(ClosePositionCommand.class);
        verify(executionPort).close(captor.capture());
        ClosePositionCommand command = captor.getValue();
        assertEquals(expectedSide, command.side());
        assertEquals(direction, command.positionSide());
        assertEquals(new BigDecimal("0.25"), command.quantity());
        assertEquals("hedge-manual-close", command.idempotencyKey());
        assertEquals(reserved ? 91L : null, command.reservedExecutionRecordId());
        assertEquals(reserved ? "claim-token" : null, command.reservationClaimToken());
        assertEquals(7L, command.credentialRuntimeVersion());
        assertEquals(44L, command.positionId());
        assertEquals("hedge-cycle", command.positionCycleKey());
        verify(gateway).queryPositionMode(any());
        verifyNoInteractions(riskMapper);
    }

    @Test
    void accountOwnerCanReduceExistingPositionOnDisabledLocalSymbol() throws Exception {
        var constructor = TradeExecutionApplicationService.class.getConstructors()[0];
        Object[] arguments = Arrays.stream(constructor.getParameterTypes())
            .map(type -> type == QuantProperties.class ? new QuantProperties() : mock(type)).toArray();
        var service = (TradeExecutionApplicationService) constructor.newInstance(arguments);
        var credentials = (QuantCredentialMapper) ReflectionTestUtils.getField(service, "credentialMapper");
        var symbols = (QuantSymbolMapper) ReflectionTestUtils.getField(service, "symbolMapper");
        var gateway = (ExchangeGateway) ReflectionTestUtils.getField(service, "gateway");
        var execution = (TradeExecutionPort) ReflectionTestUtils.getField(service, "executionPort");
        var credential = new QuantCredential();
        credential.setId(3L);
        credential.setUserId(99L);
        credential.setRunMode("TESTNET");
        credential.setStatus("0");
        when(credentials.selectById(3L)).thenReturn(credential);
        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        symbol.setStatus("1");
        symbol.setPricePrecision(2);
        symbol.setQuantityPrecision(3);
        when(symbols.selectOne(any())).thenReturn(symbol);
        when(gateway.queryPositions(any(), org.mockito.ArgumentMatchers.eq("BTCUSDT"))).thenReturn(java.util.List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.TEN, BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 10, null, null)));
        when(gateway.queryPositionMode(any())).thenReturn(new ExchangeGateway.PositionMode(true));
        when(execution.close(any())).thenReturn(new ExecutionResult(true, "NEW", 55L, "manual-close"));
        var request = new ClosePositionRequest();
        request.setCredentialId(3L);
        request.setSymbol("BTCUSDT");
        request.setPositionSide("LONG");
        request.setQuantity(new BigDecimal("0.5"));
        request.setIdempotencyKey("manual-close");

        try (var login = org.mockito.Mockito.mockStatic(org.dromara.common.satoken.utils.LoginHelper.class)) {
            login.when(org.dromara.common.satoken.utils.LoginHelper::getUserId).thenReturn(99L);
            assertEquals(55L, service.closeByUser(request).orderId());
            request.setQuantity(new BigDecimal("2"));
            assertThrows(org.dromara.common.core.exception.ServiceException.class, () -> service.closeByUser(request));
        }
        var command = org.mockito.ArgumentCaptor.forClass(ClosePositionCommand.class);
        verify(execution).close(command.capture());
        assertEquals("SELL", command.getValue().side());
        assertEquals(new BigDecimal("0.5"), command.getValue().quantity());
        assertThrows(org.dromara.common.core.exception.ServiceException.class, () -> service.requireSymbol("BTCUSDT"));
    }

    @Test
    void runtimeCompatibilityOverloadsKeepOriginalDefaults() throws Exception {
        var constructor = TradeExecutionApplicationService.class.getConstructors()[0];
        Object[] arguments = Arrays.stream(constructor.getParameterTypes())
            .map(type -> type == QuantProperties.class ? new QuantProperties() : mock(type))
            .toArray();
        var service = (TradeExecutionApplicationService) constructor.newInstance(arguments);
        var credentials = (QuantCredentialMapper) ReflectionTestUtils.getField(service, "credentialMapper");
        var symbols = (QuantSymbolMapper) ReflectionTestUtils.getField(service, "symbolMapper");
        var risks = (QuantRiskConfigMapper) ReflectionTestUtils.getField(service, "riskMapper");
        var gateway = (ExchangeGateway) ReflectionTestUtils.getField(service, "gateway");
        var execution = (TradeExecutionPort) ReflectionTestUtils.getField(service, "executionPort");
        var credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("TESTNET");
        credential.setStatus("0");
        when(credentials.selectById(3L)).thenReturn(credential);
        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        symbol.setStatus("0");
        symbol.setPricePrecision(2);
        symbol.setQuantityPrecision(3);
        when(symbols.selectOne(any())).thenReturn(symbol);
        when(risks.selectOne(any())).thenReturn(new QuantRiskConfig());
        when(gateway.queryPositionMode(any())).thenReturn(new ExchangeGateway.PositionMode(true));

        BigDecimal quantity = new BigDecimal("0.25");
        BigDecimal price = new BigDecimal("100");
        java.time.Instant eventTime = java.time.Instant.parse("2026-01-01T00:00:00Z");
        service.openByRuntime(3L, 2L, 1L, "BTCUSDT", "BUY", "LONG", quantity, price, 10, "ISOLATED", "open");
        service.openByRuntime(3L, 2L, 1L, "BTCUSDT", "BUY", "LONG", quantity, price, 10, "ISOLATED", "open", eventTime);
        service.openByRuntime(3L, 2L, 1L, "BTCUSDT", "BUY", "LONG", quantity, price, 10, "ISOLATED", "open", eventTime, 7L);
        var opens = org.mockito.ArgumentCaptor.forClass(OpenPositionCommand.class);
        verify(execution, org.mockito.Mockito.times(3)).open(opens.capture());
        assertEquals(Arrays.asList(null, eventTime, eventTime), opens.getAllValues().stream().map(OpenPositionCommand::signalEventTime).toList());
        assertEquals(Arrays.asList(null, null, 7L), opens.getAllValues().stream().map(OpenPositionCommand::credentialRuntimeVersion).toList());
        opens.getAllValues().forEach(command -> {
            assertEquals(null, command.computeEpoch());
            assertEquals("open", command.idempotencyKey());
            assertEquals(quantity, command.quantity());
        });

        service.closeByRuntime(3L, 2L, 1L, "BTCUSDT", "SELL", "LONG", quantity, "close");
        service.closeByRuntime(3L, 2L, 1L, "BTCUSDT", "SELL", "LONG", quantity, "close", 7L);
        service.closeByRuntime(3L, 2L, 1L, "BTCUSDT", "SELL", "LONG", quantity, "close", 7L, price);
        service.closeByRuntime(3L, 2L, 1L, "BTCUSDT", "SELL", "LONG", quantity, "close", 7L, price, 44L);
        var closes = org.mockito.ArgumentCaptor.forClass(ClosePositionCommand.class);
        verify(execution, org.mockito.Mockito.times(4)).close(closes.capture());
        assertEquals(Arrays.asList(null, 7L, 7L, 7L), closes.getAllValues().stream().map(ClosePositionCommand::credentialRuntimeVersion).toList());
        assertEquals(Arrays.asList(null, null, price, price), closes.getAllValues().stream().map(ClosePositionCommand::paperClosePrice).toList());
        assertEquals(Arrays.asList(null, null, null, 44L), closes.getAllValues().stream().map(ClosePositionCommand::paperPositionId).toList());
        closes.getAllValues().forEach(command -> {
            assertEquals(null, command.positionId());
            assertEquals(null, command.positionCycleKey());
            assertEquals("close", command.idempotencyKey());
            assertEquals(quantity, command.quantity());
        });
    }
}
