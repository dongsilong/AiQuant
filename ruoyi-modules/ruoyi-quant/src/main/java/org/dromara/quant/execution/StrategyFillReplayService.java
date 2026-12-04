package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.exchange.TradingSymbolValidator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * Strict verified-fill bootstrap and replay boundary.
 * This never guesses an external/manual fill's strategy, fills a gap, or
 * reassigns trade ownership from aggregate positions.
 */
@Service
@RequiredArgsConstructor
public class StrategyFillReplayService {
    @NonNull private final QuantOrderMapper orders;
    @NonNull private final ExchangeGateway gateway;
    @NonNull private final QuantStrategyInstanceMapper instances;
    @NonNull private final QuantStrategySymbolMapper strategySymbols;
    @NonNull private final QuantSymbolMapper symbols;
    @NonNull private final StrictBinanceTradeCollector collector;
    @NonNull private final StrategyPositionProjectionMapper provenance;
    @NonNull private final StrategyPositionProjectionService projector;
    @NonNull private final ExecutionRecordService executions;
    @NonNull private final StrategyOrderIntentService orderIntents;

    /**
     * Collect and replay the full supported Binance history for one persisted instance.
     * The upper bound is captured once before collection and never moves between pages.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ReplayResult bootstrapInstance(long credentialId, long instanceId, ExchangeGateway.Credential credential) {
        if (credentialId <= 0 || instanceId <= 0 || credential == null) {
            throw new IllegalArgumentException("Invalid strategy instance bootstrap identity");
        }
        InstanceScope scope = loadInstanceScope(credentialId, instanceId);
        Instant fixedUpperBound = Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(credential.runMode()));
        if (!scope.createdAt().isBefore(fixedUpperBound)) {
            projector.blockReplay(instanceId);
            throw new IllegalStateException("Strategy instance creation time is not before the fixed history upper bound");
        }
        if (java.time.Duration.between(scope.createdAt(), fixedUpperBound).compareTo(java.time.Duration.ofDays(180)) > 0) {
            projector.blockReplay(instanceId);
            throw new IllegalArgumentException("Strategy instance predates Binance's supported trade-history lookback; complete lifetime coverage cannot be proven");
        }
        StrictBinanceTradeCollector.VerifiedHistory history =
            collector.collectVerified(credential, scope.symbol(), scope.createdAt(), fixedUpperBound);
        return replayVerified(credentialId, instanceId, scope, fixedUpperBound, history);
    }

    private InstanceScope loadInstanceScope(long credentialId, long instanceId) {
        QuantStrategyInstance instance = instances.selectById(instanceId);
        if (instance == null || !Objects.equals(instance.getCredentialId(), credentialId)) {
            throw new IllegalArgumentException("Strategy instance does not belong to the requested credential");
        }
        if (instance.getStrategySymbolId() == null || instance.getStrategyId() == null || instance.getStrategyId() <= 0) {
            projector.blockReplay(instanceId);
            throw new IllegalStateException("Strategy instance has no valid strategy or symbol binding");
        }
        if (instance.getCreatedAt() == null) {
            projector.blockReplay(instanceId);
            throw new IllegalStateException("Legacy strategy instance has no trusted creation time; history coverage cannot be proven");
        }
        QuantStrategySymbol strategySymbol = strategySymbols.selectById(instance.getStrategySymbolId());
        QuantSymbol symbol = strategySymbol == null || strategySymbol.getSymbolId() == null
            ? null : symbols.selectById(strategySymbol.getSymbolId());
        if (symbol == null || symbol.getSymbol() == null || symbol.getSymbol().isBlank()) {
            projector.blockReplay(instanceId);
            throw new IllegalStateException("Strategy instance trading symbol cannot be resolved");
        }
        String normalizedSymbol;
        try {
            normalizedSymbol = TradingSymbolValidator.normalize(symbol.getSymbol());
        } catch (IllegalArgumentException invalidSymbol) {
            projector.blockReplay(instanceId);
            throw new IllegalStateException("Strategy instance trading symbol is invalid", invalidSymbol);
        }
        return new InstanceScope(normalizedSymbol, instance.getCreatedAt().toInstant(ZoneOffset.UTC), instance.getStrategyId());
    }

    private ReplayResult replayVerified(long credentialId, long instanceId, InstanceScope scope,
                                        Instant fixedUpperBound, StrictBinanceTradeCollector.VerifiedHistory history) {
        if (history == null || !scope.symbol().equals(history.symbol())
            || history.from().toEpochMilli() != scope.createdAt().toEpochMilli()
            || history.to().toEpochMilli() != fixedUpperBound.toEpochMilli()) {
            projector.blockReplay(instanceId);
            throw new IllegalStateException("Collector-verified history does not cover the persisted instance lifetime");
        }
        ReplayResult result = replayInternal(credentialId, scope.symbol(), instanceId, scope.strategyId(), history, fixedUpperBound);
        if (result.quarantined() > 0) {
            projector.blockReplay(instanceId);
        }
        return result;
    }

    private ReplayResult replayInternal(long credentialId, String normalizedSymbol, long instanceId, long expectedStrategyId,
                                        StrictBinanceTradeCollector.VerifiedHistory history, Instant fixedUpperBound) {
        if (credentialId <= 0 || history == null) {
            throw new IllegalStateException("Complete, authenticated fill history required");
        }
        List<ExchangeGateway.TradeSnapshot> exchangeFills = history.trades();
        List<ExchangeGateway.TradeSnapshot> sorted = new ArrayList<>(exchangeFills);
        for (var trade : sorted) {
            if (trade == null || trade.time() == null || trade.tradeId() == null || trade.tradeId() <= 0
                || trade.orderId() == null || trade.orderId() <= 0
                || trade.side() == null || !Set.of("BUY", "SELL").contains(trade.side().toUpperCase(Locale.ROOT))
                || trade.quantity() == null || trade.quantity().signum() <= 0
                || trade.price() == null || trade.price().signum() <= 0
                || trade.commission() == null || trade.commission().signum() < 0
                || trade.realizedPnl() == null) {
                projector.blockReplay(instanceId);
                throw new IllegalStateException("Invalid Binance fill in replay window");
            }
            String tradeSymbol;
            try {
                tradeSymbol = TradingSymbolValidator.normalize(trade.symbol());
            } catch (IllegalArgumentException invalidSymbol) {
                projector.blockReplay(instanceId);
                throw new IllegalStateException("Invalid Binance fill symbol in replay window", invalidSymbol);
            }
            if (!normalizedSymbol.equals(tradeSymbol) || trade.commissionAsset() == null
                || !trade.commissionAsset().matches("[A-Z0-9]{2,20}")
                || trade.positionSide() != null
                    && !Set.of("BOTH", "LONG", "SHORT").contains(trade.positionSide().toUpperCase(Locale.ROOT))) {
                projector.blockReplay(instanceId);
                throw new IllegalStateException("Invalid Binance fill in replay window");
            }
        }
        Set<Long> tradeIds = new HashSet<>();
        for (var trade : sorted) {
            if (!tradeIds.add(trade.tradeId())) {
                projector.blockReplay(instanceId);
                throw new IllegalStateException("Duplicate Binance trade ID in replay window: " + trade.tradeId());
            }
        }
        sorted.sort(Comparator.comparing(ExchangeGateway.TradeSnapshot::time).thenComparing(ExchangeGateway.TradeSnapshot::tradeId));

        List<VerifiedFill> verified = new ArrayList<>(sorted.size());
        Map<StrategyPositionAccounting.PositionSide, LegacyCycleCursor> activeCycles =
            new EnumMap<>(StrategyPositionAccounting.PositionSide.class);
        Map<StrategyPositionAccounting.PositionSide, String> latestCycleKeys =
            new EnumMap<>(StrategyPositionAccounting.PositionSide.class);
        Map<Long, LegacyIntentAssignment> legacyAssignments = new LinkedHashMap<>();
        for (var trade : sorted) {
            QuantOrder order = orders.selectOne(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, normalizedSymbol)
                .eq(QuantOrder::getExchangeOrderId, trade.orderId()));
            if (order == null || !Objects.equals(order.getCredentialId(), credentialId)
                || !Objects.equals(order.getExchangeOrderId(), trade.orderId())
                || !Objects.equals(order.getStrategyId(), expectedStrategyId)
                || !Objects.equals(order.getStrategyInstanceId(), instanceId)
                || order.getClientOrderId() == null || order.getClientOrderId().isBlank()) {
                return quarantined(trade.tradeId());
            }
            String orderSymbol;
            try {
                orderSymbol = TradingSymbolValidator.normalize(order.getSymbol());
            } catch (IllegalArgumentException invalidOrderSymbol) {
                return quarantined(trade.tradeId());
            }
            if (!normalizedSymbol.equals(orderSymbol)) {
                return quarantined(trade.tradeId());
            }

            Map<String, Object> origin = provenance.verifiedIntent(credentialId, normalizedSymbol, trade.orderId());
            QuantExecutionRecord legacyExecution = null;
            final StrategyPositionAccounting.PositionSide side;
            final StrategyPositionAccounting.Role role;
            String existingCycleKey = null;
            String expectedClientOrderId;
            if (origin != null) {
                if (!(origin.get("position_side") instanceof String originSide)
                    || !(origin.get("fill_role") instanceof String originRole)
                    || !(origin.get("strategy_instance_id") instanceof Number originInstance)
                    || !(origin.get("strategy_id") instanceof Number originStrategy)
                    || originInstance.longValue() != instanceId || originStrategy.longValue() != expectedStrategyId) {
                    return quarantined(trade.tradeId());
                }
                try {
                    side = StrategyPositionAccounting.PositionSide.valueOf(originSide);
                    role = StrategyPositionAccounting.Role.valueOf(originRole);
                } catch (IllegalArgumentException invalidOrigin) {
                    return quarantined(trade.tradeId());
                }
                if (origin.get("position_cycle_key") instanceof String cycleKey && !cycleKey.isBlank()) {
                    existingCycleKey = cycleKey;
                } else {
                    // 旧版本可能已有订单意图，但尚未保存持仓周期键；只有精确执行记录能证明时才回填。
                    legacyExecution = executions.findStrategyExecutionByExchangeOrderId(credentialId, normalizedSymbol, trade.orderId());
                    if (!isVerifiedLegacyExecution(legacyExecution, order, credentialId, instanceId, expectedStrategyId, normalizedSymbol)
                        || !role.name().equalsIgnoreCase(legacyExecution.getOperationType())
                        || !Objects.equals(order.getReduceOnly(), role == StrategyPositionAccounting.Role.CLOSE)) {
                        return quarantined(trade.tradeId());
                    }
                }
                expectedClientOrderId = String.valueOf(origin.get("client_order_id"));
                if (!trade.side().equalsIgnoreCase(String.valueOf(origin.get("exchange_side")))) {
                    return quarantined(trade.tradeId());
                }
            } else {
                legacyExecution = executions.findStrategyExecutionByExchangeOrderId(credentialId, normalizedSymbol, trade.orderId());
                if (!isVerifiedLegacyExecution(legacyExecution, order, credentialId, instanceId, expectedStrategyId, normalizedSymbol)) {
                    return quarantined(trade.tradeId());
                }
                try {
                    role = StrategyPositionAccounting.Role.valueOf(legacyExecution.getOperationType().toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException invalidRole) {
                    return quarantined(trade.tradeId());
                }
                boolean longSide = ("OPEN".equals(role.name())) == "BUY".equalsIgnoreCase(order.getSide());
                side = longSide ? StrategyPositionAccounting.PositionSide.LONG : StrategyPositionAccounting.PositionSide.SHORT;
                expectedClientOrderId = legacyExecution.getClientOrderId();
                if (!Objects.equals(order.getReduceOnly(), role == StrategyPositionAccounting.Role.CLOSE)) {
                    return quarantined(trade.tradeId());
                }
            }

            String orderPositionSide = order.getPositionSide() == null ? null : order.getPositionSide().toUpperCase(Locale.ROOT);
            String fillPositionSide = trade.positionSide() == null ? null : trade.positionSide().toUpperCase(Locale.ROOT);
            String expectedExchangeSide = (side == StrategyPositionAccounting.PositionSide.LONG) == (role == StrategyPositionAccounting.Role.OPEN)
                ? "BUY" : "SELL";
            if (order.getSide() == null || !order.getSide().equalsIgnoreCase(trade.side())
                || !expectedExchangeSide.equalsIgnoreCase(trade.side())
                || !order.getClientOrderId().equals(expectedClientOrderId)
                || orderPositionSide == null || !Set.of("BOTH", side.name()).contains(orderPositionSide)
                || fillPositionSide != null && !Set.of("BOTH", side.name()).contains(fillPositionSide)
                || fillPositionSide != null && orderPositionSide != null && !fillPositionSide.equals(orderPositionSide)) {
                return quarantined(trade.tradeId());
            }

            LegacyCycleCursor activeCycle = activeCycles.get(side);
            String positionCycleKey;
            if (role == StrategyPositionAccounting.Role.OPEN) {
                if (activeCycle == null) {
                    positionCycleKey = existingCycleKey == null ? "LEGACY-" + trade.orderId() : existingCycleKey;
                    activeCycle = new LegacyCycleCursor(positionCycleKey, BigDecimal.ZERO, null);
                    latestCycleKeys.put(side, positionCycleKey);
                } else {
                    if (existingCycleKey != null && !existingCycleKey.equals(activeCycle.positionCycleKey())) {
                        return quarantined(trade.tradeId());
                    }
                    positionCycleKey = activeCycle.positionCycleKey();
                }
                if (trade.price() == null || trade.price().signum() <= 0) {
                    return quarantined(trade.tradeId());
                }
                BigDecimal nextQuantity = activeCycle.openQuantity().add(trade.quantity());
                BigDecimal nextEntryPrice = activeCycle.openQuantity().signum() == 0 ? trade.price()
                    : activeCycle.entryPrice().multiply(activeCycle.openQuantity())
                        .add(trade.price().multiply(trade.quantity()))
                        .divide(nextQuantity, java.math.MathContext.DECIMAL128);
                activeCycles.put(side, new LegacyCycleCursor(positionCycleKey, nextQuantity, nextEntryPrice));
            } else {
                if (activeCycle == null || activeCycle.openQuantity().compareTo(trade.quantity()) < 0
                    || existingCycleKey != null && !existingCycleKey.equals(activeCycle.positionCycleKey())) {
                    return quarantined(trade.tradeId());
                }
                positionCycleKey = activeCycle.positionCycleKey();
                BigDecimal remaining = activeCycle.openQuantity().subtract(trade.quantity());
                if (remaining.signum() == 0) {
                    activeCycles.remove(side);
                } else {
                    activeCycles.put(side, new LegacyCycleCursor(positionCycleKey, remaining, activeCycle.entryPrice()));
                }
            }
            if (legacyExecution != null) {
                LegacyIntentAssignment assignment = new LegacyIntentAssignment(order, legacyExecution, side, role, positionCycleKey);
                LegacyIntentAssignment previous = legacyAssignments.putIfAbsent(trade.orderId(), assignment);
                if (previous != null && !previous.positionCycleKey().equals(positionCycleKey)) {
                    return quarantined(trade.tradeId());
                }
            }
            verified.add(new VerifiedFill(order, trade, side, role));
        }

        Map<StrategyPositionAccounting.PositionSide, String> runtimeCycleKeys =
            new EnumMap<>(StrategyPositionAccounting.PositionSide.class);
        for (LegacyIntentAssignment assignment : legacyAssignments.values()) {
            String positionCycleKey = assignment.positionCycleKey();
            if (positionCycleKey.equals(latestCycleKeys.get(assignment.side())) && positionCycleKey.startsWith("LEGACY-")) {
                String runtimeCycleKey;
                if (runtimeCycleKeys.containsKey(assignment.side())) {
                    runtimeCycleKey = runtimeCycleKeys.get(assignment.side());
                } else {
                    String legKey = "BOTH".equalsIgnoreCase(assignment.order().getPositionSide()) ? "SINGLE" : assignment.side().name();
                    LegacyCycleCursor currentCycle = activeCycles.get(assignment.side());
                    BigDecimal expectedQuantity = currentCycle == null ? BigDecimal.ZERO : currentCycle.openQuantity();
                    BigDecimal expectedEntryPrice = currentCycle == null ? null : currentCycle.entryPrice();
                    runtimeCycleKey = expectedQuantity.signum() == 0 ? null
                        : projector.currentRuntimeCycleKey(instanceId, legKey, expectedQuantity, expectedEntryPrice);
                    runtimeCycleKeys.put(assignment.side(), runtimeCycleKey);
                }
                if (runtimeCycleKey != null && !runtimeCycleKey.isBlank()) {
                    positionCycleKey = runtimeCycleKey;
                }
            }
            orderIntents.recordLegacyVerified(assignment.order(), assignment.execution(), assignment.side(),
                assignment.role(), positionCycleKey);
        }

        projector.beginReplay(instanceId);
        for (int index = 0; index < verified.size(); index++) {
            VerifiedFill fill = verified.get(index);
            try {
                // 历史成交按时间重建库存，但只允许最后一笔成交同步当前 Runtime 持仓；
                // 否则旧周期会尝试覆盖已属于新周期的 position_cycle_key。
                projector.projectHistorical(credentialId, fill.order(), fill.trade(), fill.side(), fill.role(),
                    index == verified.size() - 1);
            } catch (IllegalStateException invariantFailure) {
                projector.blockReplay(instanceId);
                throw invariantFailure;
            }
        }
        LocalDateTime lastTime = verified.isEmpty() ? null
            : LocalDateTime.ofInstant(verified.getLast().trade().time(), ZoneOffset.UTC);
        Long lastTradeId = verified.isEmpty() ? null : verified.getLast().trade().tradeId();
        try {
            projector.completeReplay(instanceId, lastTime, lastTradeId, LocalDateTime.ofInstant(fixedUpperBound, ZoneOffset.UTC));
        } catch (IllegalStateException boundaryFailure) {
            projector.blockReplay(instanceId);
            throw boundaryFailure;
        }
        return new ReplayResult(verified.size(), 0, List.of());
    }

    private static boolean isVerifiedLegacyExecution(QuantExecutionRecord execution, QuantOrder order,
                                                     long credentialId, long instanceId, long strategyId,
                                                     String normalizedSymbol) {
        if (execution == null || execution.getExecutionStatus() == null
            || !Set.of("CONFIRMED", "RECOVERED").contains(execution.getExecutionStatus())
            || !Objects.equals(execution.getCredentialId(), credentialId)
            || !Objects.equals(execution.getStrategyId(), strategyId)
            || !Objects.equals(execution.getStrategyInstanceId(), instanceId)
            || !Objects.equals(execution.getExchangeOrderId(), order.getExchangeOrderId())
            || !Objects.equals(execution.getClientOrderId(), order.getClientOrderId())
            || execution.getOperationType() == null || execution.getSymbol() == null
            || !Set.of("OPEN", "CLOSE").contains(execution.getOperationType().toUpperCase(Locale.ROOT))
            || order.getSide() == null || !Set.of("BUY", "SELL").contains(order.getSide().toUpperCase(Locale.ROOT))) {
            return false;
        }
        try {
            return normalizedSymbol.equals(TradingSymbolValidator.normalize(execution.getSymbol()));
        } catch (IllegalArgumentException invalidSymbol) {
            return false;
        }
    }

    private ReplayResult quarantined(Long tradeId) {
        return new ReplayResult(0, 1, tradeId == null ? List.of() : List.of(tradeId));
    }

    private record InstanceScope(String symbol, Instant createdAt, long strategyId) {
    }

    private record LegacyCycleCursor(String positionCycleKey, BigDecimal openQuantity, BigDecimal entryPrice) {
    }

    private record LegacyIntentAssignment(QuantOrder order, QuantExecutionRecord execution,
                                          StrategyPositionAccounting.PositionSide side,
                                          StrategyPositionAccounting.Role role, String positionCycleKey) {
    }

    private record VerifiedFill(QuantOrder order, ExchangeGateway.TradeSnapshot trade,
                                StrategyPositionAccounting.PositionSide side,
                                StrategyPositionAccounting.Role role) {
    }

    /** 成交回放的投影数量及隔离成交明细。 */
    public record ReplayResult(int projected, int quarantined, List<Long> quarantineTradeIds) {
    }
}
