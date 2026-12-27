package org.dromara.quant.protection;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.StrategyOrderIntentService;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 将已冻结的保护来源传递到 Binance 实际子订单；不按交易对或数量猜测成交归属。 */
@RequiredArgsConstructor
@Service
public class ProtectionOrderJournalService {
    private final QuantProtectionOrderMapper protections;
    private final QuantOrderMapper orders;
    private final StrategyOrderIntentService intents;

    public record ConfirmedProtectionFill(BigDecimal quantity, BigDecimal averagePrice, java.time.Instant eventTime,
                                          List<Long> orderIds, BigDecimal firstTakeProfitQuantity,
                                          Map<Long, BigDecimal> executedQuantitiesByOrder,
                                          Map<Long, BigDecimal> triggerMarkPricesByOrder) {
        public ConfirmedProtectionFill(BigDecimal quantity, BigDecimal averagePrice, java.time.Instant eventTime,
                                       List<Long> orderIds, BigDecimal firstTakeProfitQuantity,
                                       Map<Long, BigDecimal> executedQuantitiesByOrder) {
            this(quantity, averagePrice, eventTime, orderIds, firstTakeProfitQuantity, executedQuantitiesByOrder, Map.of());
        }
        public ConfirmedProtectionFill(BigDecimal quantity, BigDecimal averagePrice, java.time.Instant eventTime,
                                       List<Long> orderIds, BigDecimal firstTakeProfitQuantity) {
            this(quantity, averagePrice, eventTime, orderIds, firstTakeProfitQuantity, Map.of());
        }
        public ConfirmedProtectionFill(BigDecimal quantity, BigDecimal averagePrice, java.time.Instant eventTime, List<Long> orderIds) {
            this(quantity, averagePrice, eventTime, orderIds, BigDecimal.ZERO);
        }
    }

    /**
     * 仅返回本次持仓快照之后、同一持仓周期内由保护子订单严格证明的减仓成交事实。
     * 无法精确匹配本次减仓数量时返回 null，不使用行情价格补齐成交事实。
     */
    public ConfirmedProtectionFill confirmedFillSince(Long credentialId, Long positionId, String cycleKey,
                                                       String symbol, String positionSide,
                                                       LocalDateTime previousPositionUpdatedAt, BigDecimal expectedQuantity) {
        if (credentialId == null || positionId == null || cycleKey == null || cycleKey.isBlank()
            || symbol == null || symbol.isBlank() || positionSide == null || previousPositionUpdatedAt == null
            || expectedQuantity == null || expectedQuantity.signum() <= 0) {
            return null;
        }
        List<QuantProtectionOrder> finished = protections.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId)
            .eq(QuantProtectionOrder::getPositionId, positionId)
            .eq(QuantProtectionOrder::getPositionCycleKey, cycleKey)
            .eq(QuantProtectionOrder::getSymbol, symbol)
            .eq(QuantProtectionOrder::getPositionSide, positionSide)
            .eq(QuantProtectionOrder::getStatus, "FINISHED"));
        BigDecimal totalQuantity = BigDecimal.ZERO;
        BigDecimal totalNotional = BigDecimal.ZERO;
        BigDecimal firstTakeProfitQuantity = BigDecimal.ZERO;
        java.time.Instant latestFillTime = null;
        Set<Long> childOrderIds = new java.util.HashSet<>();
        Map<Long, BigDecimal> executedQuantities = new LinkedHashMap<>();
        Map<Long, BigDecimal> triggerMarkPrices = new LinkedHashMap<>();
        String expectedSide = "SHORT".equalsIgnoreCase(positionSide) ? "BUY" : "SELL";
        for (QuantProtectionOrder protection : finished) {
            if (protection == null || protection.getId() == null || protection.getExecutedQuantity() == null
                || protection.getExecutedQuantity().signum() <= 0 || protection.getClientOrderId() == null) {
                continue;
            }
            List<QuantOrder> children = orders.selectList(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, symbol)
                .likeRight(QuantOrder::getIdempotencyKey, "PROTECTION_CHILD:" + protection.getId() + ":"));
            if (children.size() != 1) {
                continue;
            }
            QuantOrder child = children.getFirst();
            java.time.Instant protectionTriggerTime = protection.getTriggerTimeEpochMillis() == null
                ? null : java.time.Instant.ofEpochMilli(protection.getTriggerTimeEpochMillis());
            if (child.getExchangeOrderId() == null || childOrderIds.contains(child.getExchangeOrderId())
                || child.getExchangeCreatedAt() == null || !child.getExchangeCreatedAt().isAfter(previousPositionUpdatedAt)
                || protectionTriggerTime == null
                || !protectionTriggerTime.isAfter(previousPositionUpdatedAt.toInstant(ZoneOffset.UTC))) {
                continue;
            }
            childOrderIds.add(child.getExchangeOrderId());
            String childStatus = Objects.toString(child.getStatus(), "").toUpperCase();
            BigDecimal originalQuantity = child.getOriginalQuantity();
            BigDecimal executedQuantity = child.getExecutedQuantity();
            boolean terminalFill = originalQuantity != null && originalQuantity.signum() > 0
                && executedQuantity != null && executedQuantity.signum() > 0 && executedQuantity.compareTo(originalQuantity) <= 0
                && ("FILLED".equals(childStatus) && executedQuantity.compareTo(originalQuantity) == 0
                    || Set.of("CANCELED", "EXPIRED").contains(childStatus));
            if (!Objects.equals(child.getIdempotencyKey(),
                    "PROTECTION_CHILD:" + protection.getId() + ":" + child.getExchangeOrderId())
                || !terminalFill
                || executedQuantity.compareTo(protection.getExecutedQuantity()) != 0
                || child.getAveragePrice() == null || child.getAveragePrice().signum() <= 0
                || !matchesReduceOnly(child.getPositionSide(), child.getReduceOnly()) || Boolean.TRUE.equals(child.getClosePosition())
                    && !Boolean.TRUE.equals(protection.getClosePosition())
                || child.getSide() == null || !expectedSide.equalsIgnoreCase(child.getSide())
                || child.getPositionSide() == null
                || !("BOTH".equalsIgnoreCase(child.getPositionSide()) || positionSide.equalsIgnoreCase(child.getPositionSide()))) {
                childOrderIds.remove(child.getExchangeOrderId());
                continue;
            }
            totalQuantity = totalQuantity.add(child.getExecutedQuantity());
            if ("FIRST_TP".equals(protection.getProtectionType()) && "TAKE_PROFIT_MARKET".equals(protection.getOrderType())) {
                firstTakeProfitQuantity = firstTakeProfitQuantity.add(child.getExecutedQuantity());
            }
            totalNotional = totalNotional.add(child.getExecutedQuantity().multiply(child.getAveragePrice()));
            executedQuantities.put(child.getExchangeOrderId(), executedQuantity);
            // Use only a positive, fresh, pre-trigger MARK sample from this exact protection child.
            Long sampledAt = protection.getTriggerMarkPriceAtEpochMillis();
            if ("MARK_PRICE".equals(protection.getWorkingType()) && protection.getTriggerMarkPrice() != null
                && protection.getTriggerMarkPrice().signum() > 0 && sampledAt != null
                && sampledAt <= protectionTriggerTime.toEpochMilli()
                && protectionTriggerTime.toEpochMilli() - sampledAt <= 5000L) {
                triggerMarkPrices.put(child.getExchangeOrderId(), protection.getTriggerMarkPrice());
            }
            if (latestFillTime == null || protectionTriggerTime.isAfter(latestFillTime)) {
                latestFillTime = protectionTriggerTime;
            }
        }
        if (totalQuantity.compareTo(expectedQuantity) != 0 || totalQuantity.signum() <= 0 || latestFillTime == null) {
            return null;
        }
        return new ConfirmedProtectionFill(totalQuantity,
            totalNotional.divide(totalQuantity, 16, java.math.RoundingMode.HALF_UP), latestFillTime,
            List.copyOf(executedQuantities.keySet()), firstTakeProfitQuantity, Map.copyOf(executedQuantities),
            Map.copyOf(triggerMarkPrices));
    }

    /**
     * 只累计当前 Algo 创建后、由其他已完成保护单的精确成交子订单证明的减仓量。
     * 使用 Binance 子订单创建时间，而非本地账本更新时间，避免延迟恢复或历史成交误归属。
     */
    public BigDecimal priorProtectionExecutedAfter(Long credentialId, QuantProtectionOrder current,
                                                   List<QuantProtectionOrder> candidates, java.time.Instant currentAlgoCreateTime) {

        if (credentialId == null || current == null || current.getPositionId() == null || current.getPositionCycleKey() == null
            || current.getSymbol() == null || current.getPositionSide() == null || currentAlgoCreateTime == null || candidates == null
            || candidates.isEmpty()) {
            return BigDecimal.ZERO;
        }
        LocalDateTime algoCreatedAt = LocalDateTime.ofInstant(currentAlgoCreateTime, ZoneOffset.UTC);
        BigDecimal total = BigDecimal.ZERO;
        String expectedChildSide = "SHORT".equalsIgnoreCase(current.getPositionSide()) ? "BUY" : "SELL";
        for (QuantProtectionOrder candidate : candidates) {
            if (candidate == null || candidate.getId() == null
                || !Objects.equals(candidate.getCredentialId(), credentialId)
                || !Objects.equals(candidate.getPositionId(), current.getPositionId())
                || !Objects.equals(candidate.getPositionCycleKey(), current.getPositionCycleKey())
                || candidate.getSymbol() == null || !candidate.getSymbol().equalsIgnoreCase(current.getSymbol())
                || candidate.getPositionSide() == null || !candidate.getPositionSide().equalsIgnoreCase(current.getPositionSide())
                || !"FINISHED".equalsIgnoreCase(candidate.getStatus())
                || candidate.getExecutedQuantity() == null || candidate.getExecutedQuantity().signum() <= 0) {
                continue;
            }
            List<QuantOrder> childOrders = orders.selectList(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, current.getSymbol())
                .likeRight(QuantOrder::getIdempotencyKey, "PROTECTION_CHILD:" + candidate.getId() + ":"));
            if (childOrders.size() != 1) {
                continue;
            }
            QuantOrder child = childOrders.getFirst();
            String childStatus = Objects.toString(child.getStatus(), "").toUpperCase();
            BigDecimal originalQuantity = child.getOriginalQuantity();
            BigDecimal executedQuantity = child.getExecutedQuantity();
            boolean terminalFill = originalQuantity != null && originalQuantity.signum() > 0
                && executedQuantity != null && executedQuantity.signum() > 0 && executedQuantity.compareTo(originalQuantity) <= 0
                && ("FILLED".equals(childStatus) && executedQuantity.compareTo(originalQuantity) == 0
                    || Set.of("CANCELED", "EXPIRED").contains(childStatus));
            if (child.getExchangeOrderId() == null || child.getExchangeOrderId() <= 0
                || !Objects.equals(child.getIdempotencyKey(), "PROTECTION_CHILD:" + candidate.getId() + ":" + child.getExchangeOrderId())
                || child.getExchangeCreatedAt() == null || !child.getExchangeCreatedAt().isAfter(algoCreatedAt)

                || !terminalFill
                || executedQuantity.compareTo(candidate.getExecutedQuantity()) != 0
                || candidate.getClientOrderId() == null || candidate.getClientOrderId().isBlank()
                || child.getClientOrderId() == null || child.getClientOrderId().isBlank()
                || !matchesReduceOnly(child.getPositionSide(), child.getReduceOnly()) || Boolean.TRUE.equals(child.getClosePosition())
                    && !Boolean.TRUE.equals(candidate.getClosePosition())
                || child.getSide() == null || !expectedChildSide.equalsIgnoreCase(child.getSide())
                || child.getPositionSide() == null
                || !("BOTH".equalsIgnoreCase(child.getPositionSide()) || current.getPositionSide().equalsIgnoreCase(child.getPositionSide()))) {
                continue;
            }
            total = total.add(candidate.getExecutedQuantity());
        }
        return total;
    }

    /** 不从 Algo 数量差推断成交；只使用严格位于创建和触发之间的同腿本地减仓。 */
    public BigDecimal confirmedLocalCloseBeforeTrigger(QuantProtectionOrder parent,
            java.time.Instant createdAt, java.time.Instant triggerAt,
            java.util.function.Supplier<ExchangeGateway.SymbolRule> environmentRule) {
        if (parent == null || parent.getCredentialId() == null || parent.getPositionId() == null
            || parent.getStrategyId() == null || parent.getStrategyInstanceId() == null
            || parent.getSymbol() == null || parent.getSymbol().isBlank()
            || parent.getPositionCycleKey() == null || parent.getPositionCycleKey().isBlank()
            || !("LONG".equals(parent.getPositionSide()) || "SHORT".equals(parent.getPositionSide()))
            || createdAt == null || triggerAt == null || !createdAt.isBefore(triggerAt)) {
            return BigDecimal.ZERO;
        }
        var candidates = orders.findVerifiedLocalClosesBetween(parent,
            "LONG".equals(parent.getPositionSide()) ? "SELL" : "BUY",
            LocalDateTime.ofInstant(createdAt, ZoneOffset.UTC), LocalDateTime.ofInstant(triggerAt, ZoneOffset.UTC));
        BigDecimal total = BigDecimal.ZERO;
        ExchangeGateway.SymbolRule closeRule = null;
        boolean ruleRead = false;
        if (candidates == null) {
            return total;
        }
        for (var candidate : candidates) {
            if (candidate == null || !(candidate.get("original_qty") instanceof BigDecimal original)
                || !(candidate.get("target_qty") instanceof BigDecimal target)
                || !(candidate.get("executed_qty") instanceof BigDecimal executed)
                || !(candidate.get("allocated_qty") instanceof BigDecimal allocated)
                || original.signum() <= 0 || allocated.signum() <= 0 || allocated.compareTo(executed) > 0
                || executed.compareTo(original) > 0 || original.compareTo(target) > 0) {
                return BigDecimal.ZERO;
            }
            if (original.compareTo(target) == 0) {
                total = total.add(allocated);
                continue;
            }
            if (!ruleRead) {
                closeRule = environmentRule == null ? null : environmentRule.get();
                ruleRead = true;
            }
            if (org.dromara.quant.exchange.QuantityNormalizer.matchesFilledMarketClose(parent.getSymbol(),
                Objects.toString(candidate.get("order_type"), ""),
                Objects.toString(candidate.get("order_status"), ""), target, original, executed, closeRule)) {
                total = total.add(allocated);
            } else {
                // A known but unproven local reduction prevents using a partial history as an exact quantity.
                return BigDecimal.ZERO;
            }
        }
        return total;
    }

    private static boolean matchesReduceOnly(String exchangePositionSide, Boolean reduceOnly) {
        return ProtectionOrderService.matchesReduceOnly(exchangePositionSide, reduceOnly);
    }

    /** 发送之前随保护意图保存来源；不能证明历史周期的记录保持未归属。 */
    public void captureOwner(QuantProtectionOrder local) {
        if (local.getStrategyId() != null || local.getStrategyInstanceId() != null) {
            if (local.getStrategyId() == null || local.getStrategyInstanceId() == null) {
                throw new IllegalStateException("保护单策略来源不完整");
            }
            return;
        }
        if (local.getPositionId() == null || local.getPositionCycleKey() == null) {
            return;
        }
        var owners = protections.cycleOwners(local.getCredentialId(), local.getPositionId(), local.getPositionCycleKey(), local.getSymbol(), local.getPositionSide());
        if (owners.size() != 1) {
            return;
        }
        Object strategy = owners.getFirst().get("strategy_id");
        Object instance = owners.getFirst().get("instance_id");
        if (strategy instanceof Number strategyId && strategyId.longValue() > 0 && instance instanceof Number instanceId && instanceId.longValue() > 0) {
            local.setStrategyId(strategyId.longValue());
            local.setStrategyInstanceId(instanceId.longValue());
        }
    }

    /** 精确算法单→实际子订单→冻结策略来源在同一事务入账，失败时保留原未知事实。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean bindChild(ExchangeGateway.Credential credential, QuantProtectionOrder parent,
                             ExchangeGateway.ProtectionOrderSnapshot actual, ExchangeGateway.OrderSnapshot child,
                             BigDecimal priorCycleExecuted) {
        // 事务回滚不能把失败的来源绑定留在调用方实体里，随后被状态更新意外写回。
        QuantProtectionOrder local = new QuantProtectionOrder();
        org.springframework.beans.BeanUtils.copyProperties(parent, local);
        java.util.StringJoiner conflicts = new java.util.StringJoiner(",");
        if (actual == null) {
            conflicts.add("actualMissing");
        } else if (child == null) {
            conflicts.add("childMissing");
        } else {
            if (actual.actualOrderId() == null || !actual.actualOrderId().equals(child.orderId())) conflicts.add("actualOrderId");
            if (actual.algoId() == null) conflicts.add("algoIdMissing");
            if (!Objects.equals(local.getClientOrderId(), actual.clientAlgoId())) conflicts.add("clientAlgoId");
            if (local.getExchangeOrderId() != null && !local.getExchangeOrderId().equals(actual.algoId())) conflicts.add("algoIdMismatch");
            if (!local.getSymbol().equalsIgnoreCase(actual.symbol())) conflicts.add("algoSymbol");
            if (!local.getSymbol().equalsIgnoreCase(child.symbol())) conflicts.add("childSymbol");
            if (child.clientOrderId() == null || child.clientOrderId().isBlank()) conflicts.add("childClientOrderIdMissing");
            BigDecimal priorExecuted = priorCycleExecuted;
            boolean quantityMatchesWithoutPriorFills = local.getQuantity() != null && actual.quantity() != null
                && local.getQuantity().compareTo(actual.quantity()) == 0
                && (priorExecuted == null || priorExecuted.signum() == 0);
            String childStatus = Objects.toString(child.status(), "").toUpperCase();
            BigDecimal childOriginalQuantity = child.originalQuantity();
            BigDecimal childExecutedQuantity = child.executedQuantity();
            boolean terminalChildFill = childOriginalQuantity != null && childOriginalQuantity.signum() > 0
                && childExecutedQuantity != null && childExecutedQuantity.signum() > 0
                && childExecutedQuantity.compareTo(childOriginalQuantity) <= 0
                && ("FILLED".equals(childStatus) && childExecutedQuantity.compareTo(childOriginalQuantity) == 0
                    || Set.of("CANCELED", "EXPIRED").contains(childStatus));
            boolean reducedQuantityProvenByTerminalChild = priorExecuted != null && priorExecuted.signum() > 0
                && actual.actualOrderId() != null && actual.actualOrderId().equals(child.orderId())
                && local.getQuantity() != null && actual.quantity() != null && actual.quantity().signum() > 0
                && local.getQuantity().subtract(priorExecuted).compareTo(actual.quantity()) == 0
                && childOriginalQuantity != null && childOriginalQuantity.compareTo(actual.quantity()) == 0
                && terminalChildFill
                && actual.executedQuantity() != null && actual.executedQuantity().compareTo(childExecutedQuantity) == 0
                && Set.of("TRIGGERED", "FINISHED").contains(actual.status())
                && priorExecuted.add(childExecutedQuantity).compareTo(local.getQuantity()) <= 0;
            boolean wholeLeg = Boolean.TRUE.equals(local.getClosePosition());
            boolean nativeTerminal = wholeLeg && WholeLegHardStopEvidence.terminalParent(local, actual, credential.runMode())
                && WholeLegHardStopEvidence.terminalChild(local, actual, child, priorExecuted);
            if (wholeLeg ? !nativeTerminal : !quantityMatchesWithoutPriorFills && !reducedQuantityProvenByTerminalChild) conflicts.add("quantity");
            if (local.getStopPrice() == null || actual.triggerPrice() == null || local.getStopPrice().compareTo(actual.triggerPrice()) != 0) conflicts.add("triggerPrice");
            if (local.getOrderType() == null || !local.getOrderType().equalsIgnoreCase(actual.type())) conflicts.add("orderType");
            if (!("SHORT".equalsIgnoreCase(local.getPositionSide()) ? "BUY" : "SELL").equalsIgnoreCase(child.side())) conflicts.add("childReduceSide");
            if (child.side() == null || actual.side() == null || !child.side().equalsIgnoreCase(actual.side())) conflicts.add("algoChildSide");
            if (!("BOTH".equalsIgnoreCase(actual.positionSide()) || local.getPositionSide().equalsIgnoreCase(actual.positionSide()))) conflicts.add("positionSide");
            if (!Objects.equals(actual.positionSide(), child.positionSide())) conflicts.add("childPositionSide");
            if (!matchesReduceOnly(actual.positionSide(), actual.reduceOnly())) conflicts.add("algoReduceOnly");
            if (wholeLeg != Boolean.TRUE.equals(actual.closePosition())) conflicts.add("algoClosePosition");
            if (!matchesReduceOnly(child.positionSide(), child.reduceOnly())) conflicts.add("childReduceOnly");
            if (Boolean.TRUE.equals(child.closePosition()) && !nativeTerminal) conflicts.add("childClosePosition");
        }
        if (conflicts.length() > 0) {
            throw new IllegalStateException("保护单实际子订单身份或减仓方向冲突，禁止分配成交；conflicts=" + conflicts
                + "; localSide=" + local.getPositionSide()
                + "; algoSide=" + (actual == null ? null : actual.side())
                + "; algoPositionSide=" + (actual == null ? null : actual.positionSide())
                + "; childSide=" + (child == null ? null : child.side())
                + "; localQty=" + local.getQuantity()
                + "; algoQty=" + (actual == null ? null : actual.quantity())
                + "; localTrigger=" + local.getStopPrice()
                + "; algoTrigger=" + (actual == null ? null : actual.triggerPrice()));
        }
        if (local.getStrategyId() == null && local.getStrategyInstanceId() == null) {
            captureOwner(local);
            if (local.getStrategyId() == null) {
                return false;
            }
            if (protections.bindCycleOwner(local.getId(), local.getCredentialId(), local.getPositionCycleKey(), local.getStrategyId(), local.getStrategyInstanceId()) != 1) {
                var persisted = protections.selectById(local.getId());
                if (persisted == null || !Objects.equals(persisted.getStrategyId(), local.getStrategyId())
                    || !Objects.equals(persisted.getStrategyInstanceId(), local.getStrategyInstanceId())) {
                    throw new IllegalStateException("保护单来源并发变更，禁止覆盖");
                }
            }
        }
        if (local.getStrategyId() == null || local.getStrategyId() <= 0 || local.getStrategyInstanceId() == null || local.getStrategyInstanceId() <= 0) {
            throw new IllegalStateException("保护单来源不完整，禁止分配成交");
        }
        String protectionChildKey = "PROTECTION_CHILD:" + local.getId() + ":" + child.orderId();
        String exchangePlaceholderKey = "EXCHANGE_ORDER:" + local.getSymbol() + ":" + child.orderId();
        QuantOrder order = orders.selectOne(new LambdaQueryWrapper<QuantOrder>().eq(QuantOrder::getCredentialId, local.getCredentialId())
            .eq(QuantOrder::getSymbol, local.getSymbol()).eq(QuantOrder::getExchangeOrderId, child.orderId()).last("FOR UPDATE"));
        if (order == null) {
            order = new QuantOrder();
            order.setCredentialId(local.getCredentialId());
            order.setSymbol(local.getSymbol());
            order.setExchangeOrderId(child.orderId());
            order.setClientOrderId(child.clientOrderId());
            order.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        } else if (!Objects.equals(order.getClientOrderId(), child.clientOrderId())
            || order.getStrategyId() != null && !order.getStrategyId().equals(local.getStrategyId())
            || order.getStrategyInstanceId() != null && !order.getStrategyInstanceId().equals(local.getStrategyInstanceId())
            || order.getPositionSide() != null && !order.getPositionSide().equalsIgnoreCase(actual.positionSide())
            || order.getIdempotencyKey() != null && !order.getIdempotencyKey().equals(protectionChildKey)
                && !order.getIdempotencyKey().equals(exchangePlaceholderKey)) {
            throw new IllegalStateException("保护子订单已有冲突的策略归属或订单来源，禁止覆盖");
        }
        // 交易所订单同步可能先创建 EXCHANGE_ORDER 占位键；精确 Algo/子单身份确认后升级为不可变保护子单来源。
        order.setIdempotencyKey(protectionChildKey);
        order.setStrategyId(local.getStrategyId());
        order.setStrategyInstanceId(local.getStrategyInstanceId());
        order.setPositionSide(actual.positionSide());
        order.setReduceOnly(Boolean.TRUE.equals(child.reduceOnly()));
        order.setClosePosition(Boolean.TRUE.equals(child.closePosition()));
        order.setSide(child.side());
        order.setOrderType(child.type());
        // 延迟的子订单查询不能把已落库的成交终态退回 NEW/PARTIALLY_FILLED。
        boolean terminalAlreadyKnown = Set.of("FILLED", "CANCELED", "EXPIRED", "REJECTED").contains(Objects.toString(order.getStatus(), ""));
        if (!terminalAlreadyKnown) {
            order.setStatus(child.status());
        }
        order.setPrice(child.price());
        order.setAveragePrice(child.averagePrice());
        order.setOriginalQuantity(child.originalQuantity());
        order.setExecutedQuantity(order.getExecutedQuantity() == null ? child.executedQuantity()
            : child.executedQuantity() == null ? order.getExecutedQuantity() : order.getExecutedQuantity().max(child.executedQuantity()));
        if (child.createTime() != null) {
            order.setExchangeCreatedAt(LocalDateTime.ofInstant(child.createTime(), ZoneOffset.UTC));
        }
        order.setUpdatedAt(child.updateTime() != null ? LocalDateTime.ofInstant(child.updateTime(), ZoneOffset.UTC)
            : child.createTime() == null ? LocalDateTime.now(ZoneOffset.UTC) : LocalDateTime.ofInstant(child.createTime(), ZoneOffset.UTC));
        if ((order.getId() == null ? orders.insert(order) : orders.updateById(order)) != 1) {
            throw new IllegalStateException("保护单子订单未可靠入账");
        }
        if ("LIVE".equalsIgnoreCase(credential.runMode()) || "TESTNET".equalsIgnoreCase(credential.runMode())) {
            intents.recordVerifiedProtectionChild(local.getCredentialId(), local.getStrategyId(), local.getStrategyInstanceId(),
                local.getSymbol(), local.getPositionCycleKey(), local.getPositionSide(), child.side(),
                child.orderId(), child.clientOrderId());
        }
        return true;
    }
}
