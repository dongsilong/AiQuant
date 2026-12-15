package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.protection.ProtectionOrderService;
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
    @Mock private QuantCredentialMapper credentialMapper;
    @Mock private QuantStrategySymbolMapper strategySymbolMapper;
    @Mock private QuantSymbolMapper symbolMapper;
    @Mock private TradeExecutionApplicationService executionService;
    @Mock private ExchangeGateway gateway;
    @Mock private ProtectionOrderService protectionOrderService;

    private HedgeProtectionCleanupRecoveryService service;
    private QuantStrategyPositionState closedLong;
    private QuantCredential credential;

    @BeforeEach
    void setUp() {
        service = new HedgeProtectionCleanupRecoveryService(stateService, instanceMapper, strategyMapper, credentialMapper,
            strategySymbolMapper, symbolMapper, executionService, gateway, protectionOrderService);

        closedLong = new QuantStrategyPositionState();
        closedLong.setId(11L);
        closedLong.setInstanceId(21L);
        closedLong.setLegKey("LONG");
        closedLong.setStatus("CLOSED");
        closedLong.setPositionQty(BigDecimal.ZERO);
        closedLong.setPositionId(31L);
        closedLong.setPositionCycleKey("long-cycle");
        closedLong.setProtectionRecoveryRequired(true);

        credential = new QuantCredential();
        credential.setId(41L);
        credential.setRunMode("TESTNET");

        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(21L);
        instance.setStrategyId(71L);
        instance.setCredentialId(41L);
        instance.setStrategySymbolId(51L);
        when(instanceMapper.selectById(21L)).thenReturn(instance);
        QuantStrategy strategy = new QuantStrategy();
        strategy.setPluginCode("dual_hedge_slope");
        when(strategyMapper.selectById(71L)).thenReturn(strategy);
        when(credentialMapper.selectById(41L)).thenReturn(credential);
        QuantStrategySymbol binding = new QuantStrategySymbol();
        binding.setSymbolId(61L);
        when(strategySymbolMapper.selectById(51L)).thenReturn(binding);
        QuantSymbol symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        when(symbolMapper.selectById(61L)).thenReturn(symbol);
        when(executionService.toCredential(credential)).thenReturn(
            new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"));
        when(stateService.findByInstance(21L, "LONG")).thenReturn(closedLong);
    }

    @Test
    void clearsClosedLongWhileShortPositionAndProtectionRemainOpen() {
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", BigDecimal.ONE, null, null, null,
                null, null, 10, null, null, null)));
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(true);
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 71L, "short-stop", "NEW", "BUY",
                "SHORT", "STOP_MARKET", BigDecimal.ONE, BigDecimal.TEN, null)));
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());

        service.recoverPending();

        verify(protectionOrderService).cancelActiveProtectionOrders(41L, 31L, "long-cycle", true);
        verify(stateService).clearProtectionRecoveryStateIfUnchanged(closedLong);
    }

    @Test
    void keepsRecoveryGateWhenClosedPositionCycleIdentityIsMissing() {
        closedLong.setPositionCycleKey(null);
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());

        service.recoverPending();

        verifyNoInteractions(protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenTargetLongPositionStillExists() {
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, null, null, null,
                null, null, 10, null, null, null)));

        service.recoverPending();

        verifyNoInteractions(protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenLocalProtectionCancellationIsUnknown() {
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(false);

        service.recoverPending();

        verify(gateway, never()).queryProtectionOrders(any(), any());
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenExchangePositionQueryReturnsNull() {
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(null);

        service.recoverPending();

        verifyNoInteractions(protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenExchangePositionDirectionIsUnknown() {
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "BOTH", BigDecimal.ONE, null, null, null,
                null, null, 10, null, null, null)));

        service.recoverPending();

        verifyNoInteractions(protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenExchangePositionQueryThrows() {
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenThrow(new IllegalStateException("exchange unavailable"));

        service.recoverPending();

        verifyNoInteractions(protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenExchangeProtectionQueryReturnsNull() {
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(true);
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(null);

        service.recoverPending();

        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenStrategyPluginIsNotDualHedgeSlope() {
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        QuantStrategy strategy = new QuantStrategy();
        strategy.setPluginCode("kline_slope_rate");
        when(strategyMapper.selectById(71L)).thenReturn(strategy);

        service.recoverPending();

        verifyNoInteractions(credentialMapper, strategySymbolMapper, symbolMapper, executionService, gateway, protectionOrderService);
        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenLegacyLongConditionalOrderRemains() {
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(true);
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 73L, "legacy-long-stop", "SELL", "STOP_MARKET",
                "NEW", BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO, null, null, "LONG", true, null, true)));

        service.recoverPending();

        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenLegacyOpenOrdersQueryReturnsNull() {
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(true);
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(null);

        service.recoverPending();

        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }

    @Test
    void keepsRecoveryGateWhenTargetSideExchangeProtectionRemains() {
        when(stateService.findClosedProtectionCleanupPending("LONG")).thenReturn(List.of(closedLong));
        when(stateService.findClosedProtectionCleanupPending("SHORT")).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(protectionOrderService.cancelActiveProtectionOrders(41L, 31L, "long-cycle", true)).thenReturn(true);
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 72L, "long-stop", "NEW", "SELL",
                "LONG", "STOP_MARKET", BigDecimal.ONE, BigDecimal.TEN, null)));

        service.recoverPending();

        verify(stateService, never()).clearProtectionRecoveryStateIfUnchanged(any());
    }
}
