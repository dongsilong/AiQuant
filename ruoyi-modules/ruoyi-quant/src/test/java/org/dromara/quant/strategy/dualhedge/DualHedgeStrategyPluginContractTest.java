package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyDescriptor;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.StrategyRuntimeExtension;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DualHedgeStrategyPluginContractTest {
    private static final Instant KLINE_OPEN_TIME = Instant.parse("2026-11-25T00:00:00Z");

    @Test
    void dualHedgePluginIsRegisteredAsIndependentRuntimeAndKeepsBothLegSignals() {
        DualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        StrategyPluginRegistry registry = new StrategyPluginRegistry(List.of(plugin));

        assertTrue(plugin instanceof StrategyRuntimeExtension);
        assertEquals(List.of(plugin), registry.runtimeExtensions());

        var evaluation = registry.require("dual_hedge_slope") instanceof DualHedgeStrategyPlugin dualPlugin
            ? dualPlugin.evaluateDualEntry("15m", KLINE_OPEN_TIME, new BigDecimal("102"),
                new BigDecimal("100"), Map.of()).orElseThrow()
            : null;

        assertTrue(evaluation != null);
        assertTrue(evaluation.entryApproved());
        assertTrue(evaluation.toSignal().openLong());
        assertTrue(evaluation.toSignal().openShort());
    }

    @Test
    void extensionFailsClosedWhenNewEntriesAreNotAllowedWithoutExplicitManagementMode() {
        DualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();

        assertThrows(IllegalStateException.class, () -> plugin.ensureRuntime(
            new QuantStrategyInstance(), new QuantStrategy(), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(false, true)));
        assertTrue(plugin.ensureRuntime(new QuantStrategyInstance(), new QuantStrategy(), Map.of(),
            new StrategyRuntimeExtension.RuntimeAdmission(true, true)));
    }

    @Test
    void dualHedgePluginRejectsPublicSingleDirectionEntryAndExitPaths() {
        DualHedgeStrategyPlugin plugin = new TestDualHedgeStrategyPlugin();
        StrategyContext context = new StrategyContext("BTCUSDT", "LONG", BigDecimal.ONE,
            BigDecimal.ONE, BigDecimal.ONE, KLINE_OPEN_TIME, false, KLINE_OPEN_TIME,
            BigDecimal.ONE, BigDecimal.ONE);

        assertThrows(UnsupportedOperationException.class, () -> plugin.evaluateEntry(context));
        assertThrows(UnsupportedOperationException.class, () -> plugin.evaluateEntry(context, Map.of()));
        assertThrows(UnsupportedOperationException.class, () -> plugin.evaluateExit(context));
        assertThrows(UnsupportedOperationException.class, () -> plugin.evaluateExit(context, Map.of()));
    }

    private static final class TestDualHedgeStrategyPlugin implements DualHedgeStrategyPlugin {
        @Override
        public StrategyDescriptor descriptor() {
            return new StrategyDescriptor("dual_hedge_slope", "1.0", "双向斜率策略");
        }

        @Override
        public void validateConfig(Map<String, Object> params) {
            DualHedgeSlopeSignalEvaluator.entryAngleDegrees(params);
            DualHedgeSlopeSignalEvaluator.marginRatio(params);
        }

        @Override
        public Optional<DualHedgeSlopeSignalEvaluator.LiveEvaluation> evaluateDualEntry(
            String interval, Instant klineOpenTime, BigDecimal currentPrice,
            BigDecimal referenceOpenPrice, Map<String, Object> params) {
            return DualHedgeSlopeSignalEvaluator.evaluateLive(interval, klineOpenTime,
                currentPrice, referenceOpenPrice, params);
        }

        @Override
        public boolean ensureRuntime(QuantStrategyInstance instance, QuantStrategy strategy,
                                     Map<String, Object> params) {
            return true;
        }
    }
}
