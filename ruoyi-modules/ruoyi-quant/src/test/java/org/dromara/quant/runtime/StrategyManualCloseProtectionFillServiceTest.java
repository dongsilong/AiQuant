package org.dromara.quant.runtime;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.decision.spi.StrategyDecisionLogCapability;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.ProtectionOrderJournalService;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.runtime.coordination.StrategyEntryGuardService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.execution.StrategyManualCloseProtectionFillService;
import org.dromara.quant.runtime.execution.StrategyRuntimeNotificationService;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.MarketRuntime;
import org.dromara.quant.runtime.position.StrategyRuntimePositionSettlementService;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionCleanupService;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StrategyManualCloseProtectionFillServiceTest {

    @Test
    void resolvesProtectionFillUsingTheExactManualClosePositionCycle() {
        StrategyProtectionCapability protection = mock(StrategyProtectionCapability.class);
        StrategyManualCloseProtectionFillService service = new StrategyManualCloseProtectionFillService(
            protection, mock(StrategyRuntimePositionSettlementService.class), mock(StrategyRuntimeNotificationService.class));
        ActiveRuntime runtime = runtime();
        LocalDateTime createdAt = LocalDateTime.of(2026, 12, 18, 10, 5);
        QuantExecutionRecord execution = new QuantExecutionRecord();
        execution.setCreatedAt(createdAt);
        BigDecimal expectedQuantity = new BigDecimal("0.25");
        var fill = new ProtectionOrderJournalService.ConfirmedProtectionFill(
            expectedQuantity, new BigDecimal("110"), createdAt.toInstant(ZoneOffset.UTC), List.of(12L));
        when(protection.confirmedFillSince(eq(3L), any(QuantPosition.class), eq(createdAt), eq(expectedQuantity)))
            .thenReturn(fill);

        assertSame(fill, service.confirmedManualCloseProtectionFill(runtime, execution, expectedQuantity));

        ArgumentCaptor<QuantPosition> positionCaptor = ArgumentCaptor.forClass(QuantPosition.class);
        verify(protection).confirmedFillSince(eq(3L), positionCaptor.capture(), eq(createdAt), eq(expectedQuantity));
        QuantPosition identity = positionCaptor.getValue();
        assertEquals(4L, identity.getId());
        assertEquals("cycle-1", identity.getProtectionCycleKey());
        assertEquals("BTCUSDT", identity.getSymbol());
        assertEquals("LONG", identity.getPositionSide());
    }

    @Test
    void confirmedConcurrentProtectionFillBlocksItsKlineAndEmitsOneCloseNotification() {
        StrategyEntryGuardService entryGuard = mock(StrategyEntryGuardService.class);
        StrategyRuntimeNotificationService notifications = mock(StrategyRuntimeNotificationService.class);
        var settlement = new StrategyRuntimePositionSettlementService(notifications,
            mock(StrategyRuntimeProtectionCleanupService.class), mock(StrategyPositionStateService.class),
            entryGuard, mock(ExchangeGateway.class), mock(StrategyDecisionLogCapability.class));
        StrategyManualCloseProtectionFillService service = new StrategyManualCloseProtectionFillService(
            mock(StrategyProtectionCapability.class), settlement, notifications);
        ActiveRuntime runtime = runtime();
        BigDecimal quantity = new BigDecimal("0.5");
        BigDecimal entryPrice = new BigDecimal("100");
        BigDecimal closePrice = new BigDecimal("110");
        Instant eventTime = Instant.parse("2026-12-18T10:07:45Z");
        var fill = new ProtectionOrderJournalService.ConfirmedProtectionFill(
            quantity, closePrice, eventTime, List.of(12L, 13L));

        service.notifyConcurrentProtectionFillSafely(runtime, fill);

        verify(entryGuard).blockClosedCandle(1L, 3L, "BTCUSDT", Instant.parse("2026-12-18T10:00:00Z"));
        ArgumentCaptor<BigDecimal> profitAmount = ArgumentCaptor.forClass(BigDecimal.class);
        ArgumentCaptor<BigDecimal> profitRate = ArgumentCaptor.forClass(BigDecimal.class);
        verify(notifications).notifyClose(eq(runtime), eq("LONG"), eq(quantity), eq(entryPrice), eq(closePrice),
            profitAmount.capture(), profitRate.capture(), eq("EXCHANGE_PROTECTION"),
            eq("人工平仓执行期间同一持仓周期的保护子订单独立成交"), eq(List.of(12L, 13L)));
        assertEquals(0, new BigDecimal("5.0").compareTo(profitAmount.getValue()));
        assertEquals(0, new BigDecimal("1.000000000000").compareTo(profitRate.getValue()));
    }

    private ActiveRuntime runtime() {
        var instance = new QuantStrategyInstance();
        instance.setId(1L);
        var strategy = new QuantStrategy();
        strategy.setId(2L);
        var strategySymbol = new QuantStrategySymbol();
        strategySymbol.setIntervalCode("15m");
        strategySymbol.setLeverage(10);
        var credential = new QuantCredential();
        credential.setId(3L);
        credential.setRunMode("LIVE");
        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        ActiveRuntime runtime = new ActiveRuntime(instance, strategy, strategySymbol, credential, symbol,
            mock(StrategyPlugin.class), Map.of(), new MarketRuntime());
        var state = new QuantStrategyPositionState();
        state.setPositionId(4L);
        state.setPositionCycleKey("cycle-1");
        state.setDirection("LONG");
        state.setEntryPrice(new BigDecimal("100"));
        state.setFrozenLeverage(10);
        runtime.state = state;
        return runtime;
    }
}
