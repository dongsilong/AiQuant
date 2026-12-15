package org.dromara.quant.runtime;

import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.MarketStreamHub;
import org.springframework.stereotype.Service;

/**
 * 管理策略附加行情订阅、1分钟MA状态更新及对应诊断/遥测。
 */
@Slf4j
@Service
public class StrategyEntryMarketDataService {
    private final MarketStreamHub marketStreamHub;
    private final StrategyMarketDataReadinessService readinessService;
    private final StrategyRuntimeTelemetryService telemetryService;

    public StrategyEntryMarketDataService(MarketStreamHub marketStreamHub,
            StrategyMarketDataReadinessService readinessService,
            StrategyRuntimeTelemetryService telemetryService) {
        this.marketStreamHub = marketStreamHub;
        this.readinessService = readinessService;
        this.telemetryService = telemetryService;
    }

        public void configure(ActiveRuntime runtime, java.util.function.Consumer<ActiveRuntime> readinessRestored) {
            synchronized (runtime) {
                StrategyMarketDataRequirement requirement = marketDataRequirement(runtime.plugin, runtime.params);
                boolean required = requirement.requiresData();
                runtime.entryMaEnabled = required;
                if (!required) {
                    if (runtime.entryMaSubscription != null) {
                        try {
                            runtime.entryMaSubscription.close();
                        } catch (Exception ignored) {
                        }
                        runtime.entryMaSubscription = null;
                    }
                    runtime.entryMa.clear();
                    return;
                }
                if (runtime.entryMaSubscription == null) {
                    runtime.entryMaSubscription = marketStreamHub.subscribe(runtime.credential.getRunMode(), runtime.symbol.getSymbol(), requirement.interval(),
                        event -> onEntryMaMarketEvent(runtime, event, readinessRestored), ready -> {
                            // Hub 仅在历史恢复完成且当前K线与MARK通过新鲜度校验后才报告健康；
                            // 该握手也可补足订阅队列中被旧连接代次丢弃的KLINE_READY通知。
                            if (ready) {
                                runtime.entryMa.setHistoryReady(true);
                            }
                        }, event -> event != null && ("KLINE".equalsIgnoreCase(event.type()) || "MARK".equalsIgnoreCase(event.type())
                            || "KLINE_READY".equals(event.type()) || "CONNECTED".equals(event.type())
                            || "CONNECTING".equals(event.type()) || "DISCONNECTED".equals(event.type())
                            || "ERROR".equals(event.type())));
                }
            }
        }

        public void onEntryMaMarketEvent(ActiveRuntime runtime, ExchangeGateway.MarketEvent event,
                                        java.util.function.Consumer<ActiveRuntime> readinessRestored) {
            if (runtime == null || event == null || runtime.closed || !runtime.entryMaEnabled) return;
            if (readinessService.marketEventFreshnessFailure(runtime, event) != null) {
                return;
            }
            if ("CONNECTING".equals(event.type()) || "DISCONNECTED".equals(event.type()) || "ERROR".equals(event.type())) {
                EntryMaSnapshot previous = runtime.entryMa.snapshot();
                runtime.entryMa.markUnready();
                EntryMaSnapshot current = runtime.entryMa.snapshot();
                if (previous.ready()) {
                    log.warn("策略1分钟MA K线恢复状态关闭行情门禁 instanceId={} mode={} symbol={} eventType={} eventReplay={} closedKlines={}/7",
                        runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type(), event.replay(),
                        previous.closedKlines());
                }
                logEntryMaMarketEventDiagnostic(runtime, event, current);
                publishSlopeTelemetryForMaUpdate(runtime);
                // 保留已收盘K线缓存，恢复期间继续从当前游标补偿。
                return;
            }
            if ("KLINE_READY".equals(event.type())) {
                EntryMaSnapshot previous = runtime.entryMa.snapshot();
                String previousBlockReason = marketDataReadinessService.entryMaMarketBlockReason(runtime, previous);
                runtime.entryMa.setHistoryReady(true);
                EntryMaSnapshot current = runtime.entryMa.snapshot();
                log.info("策略1分钟MA K线历史恢复完成 instanceId={} mode={} symbol={} closedKlines={}/7 ma5={} ma7={} liveMarketEventSeen={}",
                    runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), current.closedKlines(),
                    current.ma5(), current.ma7(), current.eventTime() != null && current.receivedAt() != null);
                logEntryMaMarketEventDiagnostic(runtime, event, current);
                publishSlopeTelemetryForMaUpdate(runtime);
                if (previousBlockReason != null && marketDataReadinessService.entryMaMarketBlockReason(runtime, current) == null) {
                    readinessRestored.accept(runtime);
                }
                return;
            }
            if (event.kline() != null || "MARK".equalsIgnoreCase(event.type()) || "CONNECTED".equals(event.type())) {
                EntryMaSnapshot previous = runtime.entryMa.snapshot();
                String previousBlockReason = marketDataReadinessService.entryMaMarketBlockReason(runtime, previous);
                EntryMaSnapshot current = runtime.entryMa.update(event);
                logEntryMaMarketEventDiagnostic(runtime, event, current);
                if (!event.replay()) {
                    publishSlopeTelemetryForMaUpdate(runtime);
                }
                if (previousBlockReason != null && marketDataReadinessService.entryMaMarketBlockReason(runtime, current) == null) {
                    readinessRestored.accept(runtime);
                }
            }
        }

        private void logEntryMaMarketEventDiagnostic(ActiveRuntime runtime, ExchangeGateway.MarketEvent event, EntryMaSnapshot snapshot) {
            String reason = marketDataReadinessService.entryMaMarketBlockReason(runtime, snapshot);
            if (reason == null) {
                reason = "READY";
            }
            boolean readinessEventAccepted = !event.replay() && event.eventTime() != null && event.receivedAt() != null
                && ("KLINE".equalsIgnoreCase(event.type()) || "MARK".equalsIgnoreCase(event.type())
                    || "CONNECTED".equalsIgnoreCase(event.type()));
            long now = System.currentTimeMillis();
            if (reason.equals(runtime.lastEntryMaDiagnosticReason) && now < runtime.nextEntryMaDiagnosticLogAt) {
                return;
            }
            runtime.lastEntryMaDiagnosticReason = reason;
            runtime.nextEntryMaDiagnosticLogAt = now + 30_000L;
            log.info("策略Runtime一分钟MA事件消费诊断 instanceId={} mode={} symbol={} eventType={} eventReplay={} readinessEventAccepted={} eventTime={} receivedAt={} historyReady={} streamReady={} ready={} blockReason={} closedKlines={}/7 lastClosedKlineOpenTime={} klineOpenTime={} ma5={} ma7={}",
                runtime.instance.getId(), runtime.credential.getRunMode(), runtime.symbol.getSymbol(), event.type(), event.replay(), readinessEventAccepted,
                event.eventTime(), event.receivedAt(), snapshot.historyReady(), snapshot.streamReady(), snapshot.ready(), reason,
                snapshot.closedKlines(), snapshot.lastClosedKlineOpenTime(), event.kline() == null ? null : event.kline().openTime(),
                snapshot.ma5(), snapshot.ma7());
        }

        private void publishSlopeTelemetryForMaUpdate(ActiveRuntime runtime) {
            if (runtimeTelemetryService.supports(runtime.plugin)) {
                EntryMaSnapshot snapshot = runtime.entryMa.snapshot();
                // 新鲜 MA 只有在主策略下一次评估时才发布，避免终端提前显示策略尚未消费的 MA。
                if (snapshot.ready()) {
                    return;
                }
                synchronized (runtime.slopeTelemetryLock) {
                    runtimeTelemetryService.publishSlopeTelemetry(runtime, runtime.latestSlopeContext, snapshot);
                }
            }
        }
}
