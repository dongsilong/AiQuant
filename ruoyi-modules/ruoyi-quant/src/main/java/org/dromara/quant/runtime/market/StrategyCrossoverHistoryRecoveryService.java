package org.dromara.quant.runtime.market;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.MarketRuntime;
import org.dromara.quant.runtime.internal.StrategyRuntimeCallbacks;
import org.dromara.quant.runtime.position.StrategyRuntimePositionService;
import org.dromara.quant.runtime.protection.StrategyRuntimeProtectionService;
import org.dromara.quant.strategy.spi.RealtimeCrossoverPolicy;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

/** Repairs a damaged MA window and scans older, owned-position close facts without replaying entries. */
@Slf4j
@Service
@RequiredArgsConstructor
public class StrategyCrossoverHistoryRecoveryService {
    private static final ZoneId POSITION_ZONE = ZoneId.of("Asia/Shanghai");
    private static final int PAGE_SIZE = 1000;
    private static final long RETRY_MILLIS = 5_000L;
    private final ExchangeGateway gateway;
    private final StrategyRuntimeContextService contextService;
    private final StrategyRuntimeProtectionService protectionService;
    // Runtime identity is a weak key: a stopped/replaced runtime cannot keep historical pages alive.
    private final Map<ActiveRuntime, Progress> progresses = Collections.synchronizedMap(new WeakHashMap<>());

    private static final class Progress {
        boolean busy;
        long nextAt;
        Scan scan;
    }

    record Scope(Long credentialId, Long credentialVersion, String mode, String symbol, String interval, long epoch) {
        static Scope capture(ActiveRuntime runtime) {
            var lease = runtime.leaseSnapshot();
            return new Scope(runtime.credential.getId(), runtime.credential.getCredentialRuntimeVersion(),
                runtime.credential.getRunMode(), runtime.symbol.getSymbol(), runtime.strategySymbol.getIntervalCode(),
                lease == null ? 0 : lease.epoch());
        }

        boolean matches(ActiveRuntime runtime) {
            return !runtime.isClosed() && runtime.ensureEventLease() && equals(capture(runtime));
        }

        long seconds() { return "15m".equals(interval) ? 900L : 3600L; }
    }

    record PositionProof(Long positionId, String cycle, String direction, Instant openedAt) {
        static PositionProof capture(ActiveRuntime runtime) {
            var state = runtime.state;
            if (runtime.position == null || state == null || state.getOpenedAt() == null
                || state.getPositionCycleKey() == null || "OPEN".equals(state.getPendingAction())
                || !runtime.isPositionFactsReady() || runtime.isPositionReconciling() || runtime.isStateRefreshRequired()
                || StrategyRuntimePositionService.isExternalPosition(runtime, runtime.position)) {
                return null;
            }
            return new PositionProof(state.getPositionId(), state.getPositionCycleKey(), state.getDirection(),
                state.getOpenedAt().atZone(POSITION_ZONE).toInstant());
        }
    }

    private record Warmup(RealtimeCrossoverPolicy.Window previous, Instant lastClosed) { }

    /** A cursor may advance only after each exact next closed candle was evaluated. */
    static final class Scan {
        final Scope scope;
        final PositionProof position;
        final RealtimeCrossoverPolicy.Window window;
        Instant cursor;
        Instant targetExclusive;
        boolean exitRecorded;

        Scan(Scope scope, PositionProof position, RealtimeCrossoverPolicy policy, Instant targetExclusive) {
            this.scope = scope;
            this.position = position;
            this.window = policy.newWindow(scope.interval());
            this.cursor = candleOpen(position.openedAt(), scope.seconds()).minusSeconds(policy.requiredCloses() * scope.seconds());
            this.targetExclusive = targetExclusive;
        }

        boolean finished() { return exitRecorded || !cursor.isBefore(targetExclusive); }

        void extendForTail(boolean windowReady, boolean marketReady, Instant lastClosed, Instant target) {
            // A later gap: resume the verified cursor rather than jumping to the newest page.
            if (!exitRecorded && target.isAfter(targetExclusive)
                && needsTailRecovery(windowReady, marketReady, lastClosed, target, scope.seconds())) {
                targetExclusive = target;
            }
        }
    }

    public void schedule(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime) {
        if (!(runtime.plugin instanceof RealtimeCrossoverPolicy policy)) return;
        final Scope scope;
        final Warmup warmup;
        final Scan scan;
        final Progress progress;
        synchronized (runtime) {
            if (runtime.isClosed() || !runtime.ensureEventLease() || runtime.market.crossover() == null) return;
            scope = Scope.capture(runtime);
            if (!("15m".equals(scope.interval()) || "1h".equals(scope.interval()))) return;
            progress = progresses.computeIfAbsent(runtime, ignored -> new Progress());
            if (progress.busy || System.currentTimeMillis() < progress.nextAt) return;
            var window = runtime.market.crossover();
            Instant lastClosed = runtime.market.lastClosedKlineOpenTime();
            warmup = !window.ready() && lastClosed != null ? new Warmup(window, lastClosed) : null;

            PositionProof owned = PositionProof.capture(runtime);
            if (owned == null) {
                // Reconciliation may temporarily invalidate the same owned position. Retain its
                // exact history cursor until identity actually changes; never advance it while unverified.
                if (progress.scan != null && (runtime.state == null || !Objects.equals(
                    runtime.state.getPositionCycleKey(), progress.scan.position.cycle()))) {
                    progress.scan = null;
                }
                scan = null;
            } else if (protectionService.confirmedFullExit(runtime, contextService.frozenParams(runtime)) != null) {
                // A durable full-exit fact already exists; no need for a second historical scan.
                progress.scan = null;
                scan = null;
            } else {
                Instant target = candleOpen(Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(scope.mode())), scope.seconds());
                if (progress.scan == null || !scope.equals(progress.scan.scope) || !owned.equals(progress.scan.position)) {
                    progress.scan = new Scan(scope, owned, policy, target);
                } else {
                    progress.scan.extendForTail(window.ready(), runtime.decision.isMarketReadyForDecision(), lastClosed, target);
                }
                scan = progress.scan.finished() ? null : progress.scan;
            }
            if (warmup == null && scan == null) return;
            progress.busy = true;
        }
        try {
            callbacks.executor().execute(() -> {
                try {
                    if (warmup != null) repairWindow(callbacks, runtime, policy, scope, warmup);
                    if (scan != null) recoverPage(callbacks, runtime, scan);
                } catch (RuntimeException ex) {
                    log.warn("MA history repair deferred instanceId={} errorType={}", runtime.instance.getId(), ex.getClass().getSimpleName());
                } finally {
                    synchronized (runtime) {
                        progress.busy = false;
                        progress.nextAt = System.currentTimeMillis() + RETRY_MILLIS;
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            synchronized (runtime) {
                progress.busy = false;
                progress.nextAt = System.currentTimeMillis() + RETRY_MILLIS;
            }
        }
    }

    private void repairWindow(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, RealtimeCrossoverPolicy policy,
                              Scope scope, Warmup warmup) {
        Instant from = warmup.lastClosed().minusSeconds((policy.requiredCloses() - 1L) * scope.seconds());
        Instant through = warmup.lastClosed().plusSeconds(scope.seconds());
        List<ExchangeGateway.Kline> verified = contiguousPrefix(read(scope, from, policy.requiredCloses()), from, through, scope.seconds());
        if (verified.size() != policy.requiredCloses()) return;
        MarketRuntime healed = MarketRuntime.fromHistory(verified, policy.newWindow(scope.interval()));
        synchronized (runtime) {
            if (!scope.matches(runtime) || runtime.market.crossover() != warmup.previous()
                || runtime.market.crossover().ready() || !Objects.equals(runtime.market.lastClosedKlineOpenTime(), warmup.lastClosed())) {
                return;
            }
            runtime.market.replaceCrossoverHistory(healed);
            // Do not mark the entry stream ready or supply a TRADE. Only closed facts were restored.
            PositionProof owned = PositionProof.capture(runtime);
            if (owned != null) {
                var exit = healed.crossoverExitAfter(owned.direction(), owned.openedAt());
                if (exit != null) recordExit(callbacks, runtime, exit.signal(), exit.closeTime());
            }
        }
    }

    private void recoverPage(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime, Scan scan) {
        synchronized (runtime) {
            if (!scan.scope.matches(runtime) || !scan.position.equals(PositionProof.capture(runtime))) return;
            if (protectionService.confirmedFullExit(runtime, contextService.frozenParams(runtime)) != null) {
                scan.exitRecorded = true;
                return;
            }
        }
        long remaining = java.time.Duration.between(scan.cursor, scan.targetExclusive).getSeconds() / scan.scope.seconds();
        if (remaining <= 0) return;
        int limit = (int) Math.min(PAGE_SIZE, remaining);
        List<ExchangeGateway.Kline> verified = contiguousPrefix(read(scan.scope, scan.cursor, limit),
            scan.cursor, scan.targetExclusive, scan.scope.seconds());
        // Only this single-flight worker mutates the private scan window; no expensive MA
        // calculation or REST request holds the market monitor.
        ScanExit found = evaluatePage(scan, verified);
        synchronized (runtime) {
            if (!scan.scope.matches(runtime) || !scan.position.equals(PositionProof.capture(runtime))) return;
            if (found != null) {
                scan.exitRecorded = recordExit(callbacks, runtime, found.signal(), found.closeTime());
            }
        }
    }

    record ScanExit(org.dromara.quant.strategy.ExitSignal signal, Instant closeTime) {}

    static ScanExit evaluatePage(Scan scan, List<ExchangeGateway.Kline> verified) {
        for (ExchangeGateway.Kline candle : verified) {
            // The input is already checked, but do not accept discontinuous calls into this scan.
            if (!scan.cursor.equals(candle.openTime())) break;
            scan.window.close(candle.openTime(), candle.close());
            if (candle.closeTime().isAfter(scan.position.openedAt())) {
                var exit = scan.window.closeExit(scan.position.direction());
                if (exit.isPresent()) return new ScanExit(exit.get(), candle.closeTime());
            }
            scan.cursor = candle.openTime().plusSeconds(scan.scope.seconds());
        }
        return null;
    }

    private boolean recordExit(StrategyRuntimeCallbacks callbacks, ActiveRuntime runtime,
                            org.dromara.quant.strategy.ExitSignal exit, Instant closeTime) {
        var state = runtime.state;
        String previous = state.getStrategyParamsSnapshot();
        try {
            protectionService.recordFullExit(runtime, exit, closeTime);
        } catch (RuntimeException ex) {
            // The existing writer changes the in-memory snapshot before persistence.
            // On failure do not treat this in-memory mutation as durable history coverage.
            if (runtime.state == state) state.setStrategyParamsSnapshot(previous);
            callbacks.reconcile(runtime);
            throw ex;
        }
        if (protectionService.confirmedFullExit(runtime, contextService.frozenParams(runtime)) != null) {
            if (runtime.hasPendingAction()) {
                callbacks.reconcile(runtime);
            } else {
                var context = contextService.recoveryContext(runtime);
                if (context != null) callbacks.exit(runtime, context);
            }
            return true;
        }
        return false;
    }

    private List<ExchangeGateway.Kline> read(Scope scope, Instant from, int limit) {
        // PAPER shares the production public market, just as the existing Kline history path.
        String mode = "TESTNET".equalsIgnoreCase(scope.mode()) ? "TESTNET" : "LIVE";
        return gateway.queryKlinesFrom(mode, scope.symbol(), scope.interval(), from, limit);
    }

    static boolean needsTailRecovery(boolean windowReady, boolean marketReady, Instant lastClosed,
                                     Instant targetExclusive, long seconds) {
        return !windowReady || !marketReady || lastClosed == null
            || lastClosed.isBefore(targetExclusive.minusSeconds(seconds));
    }

    static Instant candleOpen(Instant instant, long seconds) {
        return Instant.ofEpochSecond(Math.floorDiv(instant.getEpochSecond(), seconds) * seconds);
    }

    /** Strictly contiguous prefix; an omitted, duplicate, forming or invalid bar never advances the cursor. */
    static List<ExchangeGateway.Kline> contiguousPrefix(List<ExchangeGateway.Kline> response, Instant from, Instant through, long seconds) {
        if (response == null || response.isEmpty()) return List.of();
        List<ExchangeGateway.Kline> verified = new ArrayList<>();
        Instant expected = from;
        for (var candle : response) {
            if (!expected.isBefore(through)) break;
            if (candle == null || !expected.equals(candle.openTime()) || !candle.closed() || candle.close() == null
                || candle.close().signum() <= 0 || !expected.plusSeconds(seconds).minusMillis(1).equals(candle.closeTime())) {
                break;
            }
            verified.add(candle);
            expected = expected.plusSeconds(seconds);
        }
        return List.copyOf(verified);
    }
}
