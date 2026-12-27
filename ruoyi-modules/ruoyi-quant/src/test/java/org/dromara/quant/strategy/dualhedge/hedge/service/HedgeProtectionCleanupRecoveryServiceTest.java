package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class HedgeProtectionCleanupRecoveryServiceTest {
    @Mock private StrategyPositionStateService stateService;
    @Mock private QuantStrategyInstanceMapper instanceMapper;
    @Mock private QuantStrategyMapper strategyMapper;
    @Mock private QuantStrategySymbolMapper strategySymbolMapper;
    @Mock private QuantSymbolMapper symbolMapper;
    @Mock private StrategyRuntimeExecutionCapability executionService;
    @Mock private StrategyProtectionCapability protectionOrderService;

    private HedgeProtectionCleanupRecoveryService service;
    private QuantStrategyPositionState closedLong;

    @BeforeEach
    void setUp() {
        service = new HedgeProtectionCleanupRecoveryService(stateService, instanceMapper, strategyMapper,
            strategySymbolMapper, symbolMapper, executionService, protectionOrderService);

        closedLong = new QuantStrategyPositionState();
        closedLong.setId(11L);
        closedLong.setInstanceId(21L);
        closedLong.setLegKey("LONG");
        closedLong.setStatus("CLOSED");
        closedLong.setPositionQty(BigDecimal.ZERO);
        closedLong.setPositionId(31L);
        closedLong.setPositionCycleKey("long-cycle");
        closedLong.setProtectionRecoveryRequired(true);

        when(stateService.findByInstance(21L, "LONG")).thenReturn(closedLong);
        when(stateService.findByInstance(21L, "LONG")).thenReturn(closedLong);
    }

    private void stubDualHedgeRuntimeIdentity() {
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(21L);
        instance.setStrategyId(71L);
        instance.setCredentialId(41L);
        instance.setStrategySymbolId(51L);
        when(instanceMapper.selectById(21L)).thenReturn(instance);
        QuantStrategy strategy = new QuantStrategy();
        strategy.setPluginCode("dual_hedge_slope");
        when(strategyMapper.selectById(71L)).thenReturn(strategy);
        QuantStrategySymbol binding = new QuantStrategySymbol();
        binding.setSymbolId(61L);
        when(strategySymbolMapper.selectById(51L)).thenReturn(binding);
        QuantSymbol symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        when(symbolMapper.selectById(61L)).thenReturn(symbol);
        when(executionService.requireRuntimeCredential(41L)).thenReturn(
            new RuntimeCredentialSnapshot(41L, "TESTNET", "1", 1L));
    }

    @Test
    void clearsClosedLongWhileShortPositionAndProtectionRemainOpen() {
        stubDualHedgeRuntimeIdentity();
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(executionService.queryPositionsForRuntime(41L)).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", BigDecimal.ONE, null, null, null,
                null, null, 10, null, null, null)));
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(true);
        when(protectionOrderService.hasActiveProtectionOrdersForPositionSide(41L, "BTCUSDT", "LONG"))
            .thenReturn(false);

        service.recoverPending();

        verify(protectionOrderService).cancelActiveProtectionOrders(41L, 31L, "long-cycle", true);
        verify(stateService).clearProtectionRecoveryStateIfUnchanged(closedLong);
    }

    @Test
    void leavesNewProtectionRecoveryMarkIntactWhenItArrivesDuringExchangeCheck() {
        stubDualHedgeRuntimeIdentity();
        closedLong.setProtectionRecoveryRevision(7L);
        var newer = new QuantStrategyPositionState();
        newer.setId(11L); newer.setInstanceId(21L); newer.setLegKey("LONG"); newer.setStatus("CLOSED");
        newer.setPositionQty(BigDecimal.ZERO); newer.setPositionId(31L); newer.setPositionCycleKey("long-cycle");
        newer.setProtectionRecoveryRequired(true); newer.setProtectionUnsafeRecovery(true); newer.setProtectionRecoveryRevision(8L);
        when(stateService.findByInstance(21L, "LONG")).thenReturn(closedLong, newer);
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(executionService.queryPositionsForRuntime(41L)).thenReturn(List.of());
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(true);
        when(protectionOrderService.hasActiveProtectionOrdersForPositionSide(41L, "BTCUSDT", "LONG")).thenReturn(false);
        service.recoverPending();
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenClosedPositionCycleIdentityIsMissing() {
        closedLong.setPositionCycleKey(null);
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());

        service.recoverPending();

        verify(protectionOrderService).recoverRetiredNativeWholeLegStops();
        verifyNoMoreInteractions(protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenTargetLongPositionStillExists() {
        stubDualHedgeRuntimeIdentity();
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(executionService.queryPositionsForRuntime(41L)).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, null, null, null,
                null, null, 10, null, null, null)));

        service.recoverPending();

        verify(protectionOrderService).recoverRetiredNativeWholeLegStops();
        verifyNoMoreInteractions(protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenLocalProtectionCancellationIsUnknown() {
        stubDualHedgeRuntimeIdentity();
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(executionService.queryPositionsForRuntime(41L)).thenReturn(List.of());
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(false);

        service.recoverPending();

        verify(protectionOrderService, never()).hasActiveProtectionOrdersForPositionSide(any(), any(), any());
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenExchangePositionQueryReturnsNull() {
        stubDualHedgeRuntimeIdentity();
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(executionService.queryPositionsForRuntime(41L)).thenReturn(null);

        service.recoverPending();

        verify(protectionOrderService).recoverRetiredNativeWholeLegStops();
        verifyNoMoreInteractions(protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenExchangePositionDirectionIsUnknown() {
        stubDualHedgeRuntimeIdentity();
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(executionService.queryPositionsForRuntime(41L)).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "BOTH", BigDecimal.ONE, null, null, null,
                null, null, 10, null, null, null)));

        service.recoverPending();

        verify(protectionOrderService).recoverRetiredNativeWholeLegStops();
        verifyNoMoreInteractions(protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenExchangePositionQueryThrows() {
        stubDualHedgeRuntimeIdentity();
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(executionService.queryPositionsForRuntime(41L)).thenThrow(new IllegalStateException("exchange unavailable"));

        service.recoverPending();

        verify(protectionOrderService).recoverRetiredNativeWholeLegStops();
        verifyNoMoreInteractions(protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenExchangeProtectionQueryReturnsNull() {
        stubDualHedgeRuntimeIdentity();
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(executionService.queryPositionsForRuntime(41L)).thenReturn(List.of());
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(true);
        when(protectionOrderService.hasActiveProtectionOrdersForPositionSide(41L, "BTCUSDT", "LONG"))
            .thenThrow(new IllegalStateException("protection query unavailable"));

        service.recoverPending();

        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenStrategyPluginIsNotDualHedgeSlope() {
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(21L);
        instance.setStrategyId(71L);
        instance.setCredentialId(41L);
        instance.setStrategySymbolId(51L);
        when(instanceMapper.selectById(21L)).thenReturn(instance);
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        QuantStrategy strategy = new QuantStrategy();
        strategy.setPluginCode("kline_slope_rate");
        when(strategyMapper.selectById(71L)).thenReturn(strategy);

        service.recoverPending();

        verifyNoInteractions(strategySymbolMapper, symbolMapper, executionService);
        verify(protectionOrderService).recoverRetiredNativeWholeLegStops();
        verifyNoMoreInteractions(protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenLegacyLongConditionalOrderRemains() {
        stubDualHedgeRuntimeIdentity();
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(executionService.queryPositionsForRuntime(41L)).thenReturn(List.of());
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(true);
        when(protectionOrderService.hasActiveProtectionOrdersForPositionSide(41L, "BTCUSDT", "LONG"))
            .thenReturn(true);

        service.recoverPending();

        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenLegacyOpenOrdersQueryReturnsNull() {
        stubDualHedgeRuntimeIdentity();
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(executionService.queryPositionsForRuntime(41L)).thenReturn(List.of());
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(true);
        when(protectionOrderService.hasActiveProtectionOrdersForPositionSide(41L, "BTCUSDT", "LONG"))
            .thenThrow(new IllegalStateException("legacy order query unavailable"));

        service.recoverPending();

        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenTargetSideExchangeProtectionRemains() {
        stubDualHedgeRuntimeIdentity();
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(executionService.queryPositionsForRuntime(41L)).thenReturn(List.of());
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(true);
        when(protectionOrderService.hasActiveProtectionOrdersForPositionSide(41L, "BTCUSDT", "LONG"))
            .thenReturn(true);

        service.recoverPending();

        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }
}
