package org.dromara.quant.runtime;

import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for recovery after a CONNECTED event was ignored while the
 * strategy lease was temporarily fenced.
 */
class StrategyMarketHealthRecoveryTest {

    @Test
    void closedProtectionOnlyRecoveryIsDistinguishedFromUnresolvedLegacyState() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setStatus("CLOSED");
        state.setPositionQty(java.math.BigDecimal.ZERO);
        state.setRecoveryRequired(true);
        state.setProtectionRecoveryRequired(true);
        state.setOtherRecoveryRequired(false);
        state.setOtherUnsafeRecovery(false);

        assertEquals("PROTECTION_CLEANUP_RECOVERY_REQUIRED",
            StrategyRuntimeDecisionService.entryRecoveryBlockCode(state));
        assertTrue(StrategyRuntimeDecisionService.shouldRequestEntryRecoveryVerification(state, false));
        assertFalse(StrategyRuntimeDecisionService.shouldRequestEntryRecoveryVerification(state, true));

        state.setOtherRecoveryRequired(true);
        assertEquals("RECOVERY_REQUIRED", StrategyRuntimeDecisionService.entryRecoveryBlockCode(state));
    }

    @Test
    void onlyExpiredTradeAndKlineEventsInvalidateDecisionSlope() {
        assertTrue(StrategyRuntimeDecisionService.shouldInvalidateSlopeForExpiredEvent("TRADE"));
        assertTrue(StrategyRuntimeDecisionService.shouldInvalidateSlopeForExpiredEvent("KLINE"));
        assertFalse(StrategyRuntimeDecisionService.shouldInvalidateSlopeForExpiredEvent("MARK"));
        assertFalse(StrategyRuntimeDecisionService.shouldInvalidateSlopeForExpiredEvent("CONNECTED"));
    }

    @Test
    void staleLiveEventsAreRejectedWithoutTreatingThemAsReplay() {
        org.dromara.quant.exchange.ExchangeGateway.MarketEvent staleLive = new org.dromara.quant.exchange.ExchangeGateway.MarketEvent(
            "MARK", "BTCUSDT", "1m", null, null, java.time.Instant.parse("2026-11-28T06:55:00Z"),
            null, java.time.Instant.parse("2026-11-28T06:55:00Z"), false
        ).withStale(true);
        org.dromara.quant.exchange.ExchangeGateway.MarketEvent staleReplay = new org.dromara.quant.exchange.ExchangeGateway.MarketEvent(
            "MARK", "BTCUSDT", "1m", null, null, java.time.Instant.parse("2026-11-28T06:55:00Z"),
            null, java.time.Instant.parse("2026-11-28T06:55:00Z"), true
        ).withStale(true);

        assertTrue(StrategyMarketDataReadinessService.isStaleLiveMarketEvent(staleLive));
        assertFalse(StrategyMarketDataReadinessService.isStaleLiveMarketEvent(staleReplay));
    }

    @Test
    void mapsStreamStatusEventsToSlopeTelemetryReasons() {
        assertEquals("STREAM_CONNECTING_OR_RECOVERING", StrategyRuntimeDecisionService.slopeBlockReasonForStreamStatus("CONNECTING"));
        assertEquals("STREAM_DISCONNECTED", StrategyRuntimeDecisionService.slopeBlockReasonForStreamStatus("DISCONNECTED"));
        assertEquals("STREAM_TERMINAL_ERROR", StrategyRuntimeDecisionService.slopeBlockReasonForStreamStatus("ERROR"));
        assertEquals("WAITING_FOR_LIVE_MARKET_EVENT", StrategyRuntimeDecisionService.slopeBlockReasonForStreamStatus("CONNECTED"));
    }

    @Test
    void restoresHealthOnFreshTradeWhenSharedStreamIsReady() {
        assertTrue(StrategyRuntimeDecisionService.shouldRestoreMarketHealth(true, false, "TRADE"));
    }

    @Test
    void restoresHealthOnFreshKlineWhenSharedStreamIsReady() {
        assertTrue(StrategyRuntimeDecisionService.shouldRestoreMarketHealth(true, false, "KLINE"));
        assertTrue(StrategyRuntimeDecisionService.shouldRestoreMarketHealth(true, false, "kline"));
    }

    @Test
    void doesNotRestoreHealthWhenStreamIsNotReady() {
        assertFalse(StrategyRuntimeDecisionService.shouldRestoreMarketHealth(false, false, "TRADE"));
        assertFalse(StrategyRuntimeDecisionService.shouldRestoreMarketHealth(false, false, "KLINE"));
    }

    @Test
    void replayAndStatusEventsCannotReopenHealthGate() {
        assertFalse(StrategyRuntimeDecisionService.shouldRestoreMarketHealth(true, true, "TRADE"));
        assertFalse(StrategyRuntimeDecisionService.shouldRestoreMarketHealth(true, true, "KLINE"));
        assertFalse(StrategyRuntimeDecisionService.shouldRestoreMarketHealth(true, false, "CONNECTED"));
        assertFalse(StrategyRuntimeDecisionService.shouldRestoreMarketHealth(true, false, "MARK"));
        assertFalse(StrategyRuntimeDecisionService.shouldRestoreMarketHealth(true, false, "DISCONNECTED"));
        assertFalse(StrategyRuntimeDecisionService.shouldRestoreMarketHealth(true, false, null));
    }
}
