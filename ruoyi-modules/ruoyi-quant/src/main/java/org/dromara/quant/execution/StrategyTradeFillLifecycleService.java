package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.decision.DecisionLogEvent;
import org.dromara.quant.decision.spi.StrategyDecisionLogCapability;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Shared lifecycle for exchange-confirmed strategy fills. */
@Service
@RequiredArgsConstructor
@Slf4j
public class StrategyTradeFillLifecycleService {
    private final QuantOrderMapper orders;
    private final StrategyOrderIntentMapper orderIntents;
    private final QuantStrategyMapper strategies;
    private final StrategyDecisionLogCapability decisionLogs;
    private final StrategyTradeNotificationCapability notifications;

    /** Publish one actual private-stream fill after matching its immutable strategy order intent. */
    public void onPrivateFill(Long credentialId, String runMode, ExchangeGateway.OrderFill fill) {
        if (fill == null || credentialId == null || fill.orderId() == null || fill.tradeId() == null) {
            return;
        }
        QuantOrder order = orders.selectOne(new LambdaQueryWrapper<QuantOrder>()
            .eq(QuantOrder::getCredentialId, credentialId)
            .eq(QuantOrder::getSymbol, fill.symbol())
            .eq(QuantOrder::getExchangeOrderId, fill.orderId()));
        publish(credentialId, runMode, fill, order);
    }

    /** Publish a reconciled REST fill through the same identity and idempotency path as the private stream. */
    public void onReconciledFill(Long credentialId, String runMode, ExchangeGateway.TradeSnapshot fill,
                                 java.math.BigDecimal cumulativeQuantity, QuantOrder sourceOrder) {
        if (fill == null || fill.orderId() == null || fill.tradeId() == null || fill.time() == null) {
            return;
        }
        publish(credentialId, runMode, new ExchangeGateway.OrderFill(fill.symbol(), fill.orderId(), fill.tradeId(),
            fill.side(), fill.positionSide(), fill.quantity(), cumulativeQuantity, fill.price(), fill.time()), sourceOrder);
    }

    private void publish(Long credentialId, String runMode, ExchangeGateway.OrderFill fill, QuantOrder order) {
        if (order == null || order.getStrategyId() == null || order.getStrategyInstanceId() == null
            || !credentialId.equals(order.getCredentialId()) || !fill.symbol().equalsIgnoreCase(order.getSymbol())
            || !fill.orderId().equals(order.getExchangeOrderId())) {
            return;
        }
        Map<String, Object> intent = orderIntents.find(credentialId, fill.symbol(), fill.orderId());
        String positionSide = text(intent == null ? null : intent.get("position_side"));
        String role = text(intent == null ? null : intent.get("fill_role"));
        if (intent == null || !sameLong(intent.get("strategy_id"), order.getStrategyId())
            || !sameLong(intent.get("strategy_instance_id"), order.getStrategyInstanceId())
            || !("LONG".equals(positionSide) || "SHORT".equals(positionSide))
            || !("OPEN".equals(role) || "CLOSE".equals(role))
            || !sameText(intent.get("exchange_side"), fill.side())
            || !sameText(order.getClientOrderId(), intent.get("client_order_id") == null ? null : intent.get("client_order_id").toString())) {
            return;
        }
        String side = text(fill.side());
        String expectedSide = ("LONG".equals(positionSide) == "OPEN".equals(role)) ? "BUY" : "SELL";
        if (!expectedSide.equals(side) || fill.positionSide() != null
            && !Set.of(positionSide, "BOTH").contains(text(fill.positionSide()))) {
            log.error("策略成交与不可变订单意图冲突，跳过成交通知 credentialId={} symbol={} orderId={} tradeId={}",
                credentialId, fill.symbol(), fill.orderId(), fill.tradeId());
            return;
        }
        String strategyName = null;
        try {
            QuantStrategy strategy = strategies.selectById(order.getStrategyId());
            strategyName = strategy == null ? null : strategy.getStrategyName();
        } catch (RuntimeException lookupFailure) {
            log.warn("策略成交通知未能读取策略名称，将使用策略编号 credentialId={} strategyId={} tradeId={}",
                credentialId, order.getStrategyId(), fill.tradeId(), lookupFailure);
        }
        ConfirmedTradeFill confirmed;
        try {
            confirmed = new ConfirmedTradeFill(credentialId, order.getStrategyId(), order.getStrategyInstanceId(),
                strategyName, runMode, fill.symbol(), side, positionSide, role,
                fill.orderId(), fill.tradeId(), fill.quantity(), fill.cumulativeQuantity(), fill.price(), fill.time());
        } catch (RuntimeException invalidFact) {
            log.error("策略成交事实不完整，跳过生命周期记录 credentialId={} symbol={} orderId={} tradeId={}",
                credentialId, fill.symbol(), fill.orderId(), fill.tradeId(), invalidFact);
            return;
        }
        try {
            decisionLogs.record(DecisionLogEvent.builder().eventKey(confirmed.eventKey()).recordType("FILL")
                .credentialId(credentialId).strategyId(confirmed.strategyId())
                .strategyInstanceId(confirmed.strategyInstanceId()).strategyName(strategyName)
                .runMode(runMode).symbol(confirmed.symbol()).operation(role).direction(side)
                .status("FILLED").reasonCode("EXCHANGE_FILL").quantity(confirmed.quantity())
                .cumulativeQuantity(confirmed.cumulativeQuantity()).price(confirmed.price())
                .orderId(confirmed.orderId()).tradeId(confirmed.tradeId())
                .eventTime(confirmed.filledAt()).tradeTime(confirmed.filledAt()).build());
        } catch (RuntimeException loggingFailure) {
            log.warn("策略成交日志记录失败，不影响成交通知 credentialId={} symbol={} tradeId={}",
                credentialId, fill.symbol(), fill.tradeId(), loggingFailure);
        }
        try {
            notifications.notifyFill(confirmed);
        } catch (RuntimeException ex) {
            log.error("已确认策略成交通知入队失败 credentialId={} symbol={} orderId={} tradeId={}",
                credentialId, fill.symbol(), fill.orderId(), fill.tradeId(), ex);
        }
    }

    private static String text(Object value) {
        return value == null ? null : value.toString().trim().toUpperCase(Locale.ROOT);
    }

    private static boolean sameText(Object left, Object right) {
        return left == null ? right == null : right != null && left.toString().equalsIgnoreCase(right.toString());
    }

    private static boolean sameLong(Object value, Long expected) {
        if (value instanceof Number number) {
            return number.longValue() == expected;
        }
        return value != null && value.toString().equals(expected.toString());
    }
}
