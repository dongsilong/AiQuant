package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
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
        Long strategyId = expectedStrategyId;
        for (var trade : sorted) {
            QuantOrder order = orders.selectOne(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, normalizedSymbol)
                .eq(QuantOrder::getExchangeOrderId, trade.orderId()));
            Map<String, Object> origin = provenance.verifiedIntent(credentialId, normalizedSymbol, trade.orderId());
            if (origin == null || !(origin.get("position_side") instanceof String) || !(origin.get("fill_role") instanceof String)
                || !(origin.get("strategy_instance_id") instanceof Number) || !(origin.get("strategy_id") instanceof Number)) {
                return quarantined(trade.tradeId());
            }
            long originInstanceId = ((Number) origin.get("strategy_instance_id")).longValue();
            long originStrategyId = ((Number) origin.get("strategy_id")).longValue();
            if (originInstanceId <= 0 || originStrategyId <= 0 || instanceId != originInstanceId
                || strategyId != null && strategyId != originStrategyId) {
                return quarantined(trade.tradeId());
            }
            strategyId = originStrategyId;
            String orderSymbol;
            try {
                orderSymbol = TradingSymbolValidator.normalize(order == null ? null : order.getSymbol());
            } catch (IllegalArgumentException invalidOrderSymbol) {
                return quarantined(trade.tradeId());
            }
            if (order == null || !Objects.equals(order.getCredentialId(), credentialId)
                || !normalizedSymbol.equals(orderSymbol) || !Objects.equals(order.getExchangeOrderId(), trade.orderId())
                || order.getClientOrderId() == null || !order.getClientOrderId().equals(origin.get("client_order_id"))
                || !Objects.equals(order.getStrategyId(), originStrategyId)
                || !Objects.equals(order.getStrategyInstanceId(), originInstanceId)) {
                return quarantined(trade.tradeId());
            }
            final StrategyPositionAccounting.PositionSide side;
            final StrategyPositionAccounting.Role role;
            try {
                side = StrategyPositionAccounting.PositionSide.valueOf((String) origin.get("position_side"));
                role = StrategyPositionAccounting.Role.valueOf((String) origin.get("fill_role"));
            } catch (IllegalArgumentException invalidOrigin) {
                return quarantined(trade.tradeId());
            }
            String orderPositionSide = order.getPositionSide() == null ? null : order.getPositionSide().toUpperCase(Locale.ROOT);
            String fillPositionSide = trade.positionSide() == null ? null : trade.positionSide().toUpperCase(Locale.ROOT);
            String expectedExchangeSide = (side == StrategyPositionAccounting.PositionSide.LONG) == (role == StrategyPositionAccounting.Role.OPEN)
                ? "BUY" : "SELL";
            if (order.getSide() == null || !order.getSide().equalsIgnoreCase(trade.side())
                || !expectedExchangeSide.equalsIgnoreCase(trade.side())
                || !trade.side().equalsIgnoreCase(String.valueOf(origin.get("exchange_side")))
                || orderPositionSide == null || !Set.of("BOTH", side.name()).contains(orderPositionSide)
                || fillPositionSide != null && !Set.of("BOTH", side.name()).contains(fillPositionSide)
                || fillPositionSide != null && orderPositionSide != null && !fillPositionSide.equals(orderPositionSide)) {
                return quarantined(trade.tradeId());
            }
            verified.add(new VerifiedFill(order, trade, side, role));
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

    private ReplayResult quarantined(Long tradeId) {
        return new ReplayResult(0, 1, tradeId == null ? List.of() : List.of(tradeId));
    }

    private record InstanceScope(String symbol, Instant createdAt, long strategyId) {
    }

    private record VerifiedFill(QuantOrder order, ExchangeGateway.TradeSnapshot trade,
                                StrategyPositionAccounting.PositionSide side,
                                StrategyPositionAccounting.Role role) {
    }

    /** 成交回放的投影数量及隔离成交明细。 */
    public record ReplayResult(int projected, int quarantined, List<Long> quarantineTradeIds) {
    }
}
