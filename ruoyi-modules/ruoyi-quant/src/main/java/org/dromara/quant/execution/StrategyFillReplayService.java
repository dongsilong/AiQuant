package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.exchange.TradingSymbolValidator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * Strict verified-fill replay boundary. All exchange queries happen upstream.
 * This never guesses an external/manual fill's strategy, fills a gap, or
 * reassigns trade ownership from aggregate positions.
 */
@Service
@RequiredArgsConstructor
public class StrategyFillReplayService {
    @NonNull private final QuantOrderMapper orders;
    @NonNull private final StrategyPositionProjectionMapper provenance;
    @NonNull private final StrategyPositionProjectionService projector;

    /**
     * Compatibility entry point. The replay batch must resolve to exactly one strategy instance.
     * Empty batches require replayInstance so the target instance is explicit. The completeness flag
     * is a caller attestation: incremental collection windows must never be marked complete history.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ReplayResult replay(long credentialId, String symbol, List<ExchangeGateway.TradeSnapshot> exchangeFills, boolean completeHistoryVerified) {
        return replayInternal(credentialId, symbol, null, exchangeFills, completeHistoryVerified);
    }

    /** Replay one instance, including a verified empty history for an instance with no fills. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ReplayResult replayInstance(long credentialId, String symbol, long instanceId,
                                       List<ExchangeGateway.TradeSnapshot> exchangeFills, boolean completeHistoryVerified) {
        if (instanceId <= 0) {
            throw new IllegalArgumentException("Invalid strategy instance ID");
        }
        return replayInternal(credentialId, symbol, instanceId, exchangeFills, completeHistoryVerified);
    }

    private ReplayResult replayInternal(long credentialId, String symbol, Long expectedInstanceId,
                                        List<ExchangeGateway.TradeSnapshot> exchangeFills, boolean completeHistoryVerified) {
        if (credentialId <= 0 || exchangeFills == null || !completeHistoryVerified) {
            throw new IllegalStateException("Complete, authenticated fill history required");
        }
        String normalizedSymbol = TradingSymbolValidator.normalize(symbol);
        if (exchangeFills.size() > 1000) {
            throw new IllegalArgumentException("Replay must be bounded and paged");
        }
        List<ExchangeGateway.TradeSnapshot> sorted = new ArrayList<>(exchangeFills);
        for (var trade : sorted) {
            if (trade == null || trade.time() == null || trade.tradeId() == null || trade.tradeId() <= 0 || trade.orderId() == null || trade.side() == null
                || !normalizedSymbol.equals(TradingSymbolValidator.normalize(trade.symbol()))
                || trade.commissionAsset() == null || !trade.commissionAsset().matches("[A-Z0-9]{2,20}")) {
                quarantined(expectedInstanceId, trade == null ? null : trade.tradeId());
                throw new IllegalStateException("Invalid Binance fill in replay window");
            }
        }
        Set<Long> tradeIds = new HashSet<>();
        for (var trade : sorted) {
            if (!tradeIds.add(trade.tradeId())) {
                quarantined(expectedInstanceId, trade.tradeId());
                throw new IllegalStateException("Duplicate Binance trade ID in replay window: " + trade.tradeId());
            }
        }
        sorted.sort(Comparator.comparing(ExchangeGateway.TradeSnapshot::time).thenComparing(ExchangeGateway.TradeSnapshot::tradeId));

        List<VerifiedFill> verified = new ArrayList<>(sorted.size());
        Long instanceId = expectedInstanceId;
        Long strategyId = null;
        for (var trade : sorted) {
            QuantOrder order = orders.selectOne(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, normalizedSymbol)
                .eq(QuantOrder::getExchangeOrderId, trade.orderId()));
            Map<String, Object> origin = provenance.verifiedIntent(credentialId, normalizedSymbol, trade.orderId());
            if (origin == null || !(origin.get("position_side") instanceof String) || !(origin.get("fill_role") instanceof String)
                || !(origin.get("strategy_instance_id") instanceof Number) || !(origin.get("strategy_id") instanceof Number)) {
                Long unresolvedInstanceId = instanceId != null ? instanceId : order == null ? null : order.getStrategyInstanceId();
                return quarantined(unresolvedInstanceId, trade.tradeId());
            }
            long originInstanceId = ((Number) origin.get("strategy_instance_id")).longValue();
            long originStrategyId = ((Number) origin.get("strategy_id")).longValue();
            if (originInstanceId <= 0 || originStrategyId <= 0 || instanceId != null && instanceId != originInstanceId
                || strategyId != null && strategyId != originStrategyId) {
                return quarantined(instanceId == null ? originInstanceId : instanceId, trade.tradeId());
            }
            instanceId = originInstanceId;
            strategyId = originStrategyId;
            if (order == null || order.getClientOrderId() == null
                || !order.getClientOrderId().equals(origin.get("client_order_id"))
                || !Objects.equals(order.getStrategyId(), originStrategyId)
                || !Objects.equals(order.getStrategyInstanceId(), originInstanceId)) {
                return quarantined(instanceId, trade.tradeId());
            }
            final StrategyPositionAccounting.PositionSide side;
            final StrategyPositionAccounting.Role role;
            try {
                side = StrategyPositionAccounting.PositionSide.valueOf((String) origin.get("position_side"));
                role = StrategyPositionAccounting.Role.valueOf((String) origin.get("fill_role"));
            } catch (IllegalArgumentException invalidOrigin) {
                return quarantined(instanceId, trade.tradeId());
            }
            String orderPositionSide = order.getPositionSide() == null ? null : order.getPositionSide().toUpperCase(Locale.ROOT);
            String fillPositionSide = trade.positionSide() == null ? null : trade.positionSide().toUpperCase(Locale.ROOT);
            if (order.getSide() == null || !order.getSide().equalsIgnoreCase(trade.side())
                || !trade.side().equalsIgnoreCase(String.valueOf(origin.get("exchange_side")))
                || orderPositionSide == null || !Set.of("BOTH", side.name()).contains(orderPositionSide)
                || fillPositionSide != null && !Set.of("BOTH", side.name()).contains(fillPositionSide)
                || fillPositionSide != null && orderPositionSide != null && !fillPositionSide.equals(orderPositionSide)) {
                return quarantined(instanceId, trade.tradeId());
            }
            verified.add(new VerifiedFill(order, trade, side, role));
        }

        if (instanceId == null) {
            // The legacy entry point cannot assign an empty batch to an instance.
            return new ReplayResult(0, 0, List.of());
        }
        projector.beginReplay(instanceId);
        for (VerifiedFill fill : verified) {
            try {
                projector.project(credentialId, fill.order(), fill.trade(), fill.side(), fill.role());
            } catch (IllegalStateException invariantFailure) {
                projector.blockReplay(instanceId);
                throw invariantFailure;
            }
        }
        LocalDateTime lastTime = verified.isEmpty() ? null
            : LocalDateTime.ofInstant(verified.getLast().trade().time(), ZoneOffset.UTC);
        Long lastTradeId = verified.isEmpty() ? null : verified.getLast().trade().tradeId();
        try {
            projector.completeReplay(instanceId, lastTime, lastTradeId);
        } catch (IllegalStateException incompleteProjection) {
            projector.blockReplay(instanceId);
            throw incompleteProjection;
        }
        return new ReplayResult(verified.size(), 0, List.of());
    }

    private ReplayResult quarantined(Long instanceId, Long tradeId) {
        if (instanceId != null && instanceId > 0) {
            projector.blockReplay(instanceId);
        }
        return new ReplayResult(0, 1, tradeId == null ? List.of() : List.of(tradeId));
    }

    private record VerifiedFill(QuantOrder order, ExchangeGateway.TradeSnapshot trade,
                                StrategyPositionAccounting.PositionSide side,
                                StrategyPositionAccounting.Role role) {
    }

    /** 成交回放的投影数量及隔离成交明细。 */
    public record ReplayResult(int projected, int quarantined, List<Long> quarantineTradeIds) {
    }
}
