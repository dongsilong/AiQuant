package org.dromara.quant.strategy.dualhedge.runtime.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.protection.ProtectionOrderService;
import org.dromara.quant.protection.ProtectionOrderJournalService;
import org.dromara.quant.protection.StrategyProtectionExecutionVerifier;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.dromara.quant.reconcile.ExchangeOrderTradeLedgerVerifier;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Slf4j
@RequiredArgsConstructor
@Service
public class DualHedgeProtectionCycleCloseVerifier implements StrategyProtectionExecutionVerifier {
    private final ExchangeGateway gateway;
    private final QuantProtectionOrderMapper mapper;
    private final QuantStrategyMapper strategyMapper;
    private final QuantOrderMapper orderMapper;
    private final QuantExecutionRecordMapper executionRecordMapper;
    @Autowired(required = false)
    private ExchangeOrderTradeLedgerVerifier tradeLedgerVerifier;
    @Autowired(required = false)
    private ProtectionOrderJournalService protectionJournal;

    @Override
    public boolean supports(QuantStrategy strategy) {
        return strategy != null && "dual_hedge_slope".equalsIgnoreCase(strategy.getPluginCode());
    }

    @Override
    public void verifyProtectionChildExecution(Long credentialId, ExchangeGateway.Credential credential,
                                               QuantStrategy strategy, QuantProtectionOrder protection,
                                               ExchangeGateway.OrderSnapshot child) {
        if (!supports(strategy) || credentialId == null || credential == null || protection == null || child == null
            || !Objects.equals(protection.getCredentialId(), credentialId)
            || !Objects.equals(protection.getStrategyId(), strategy.getId())
            || protection.getStrategyInstanceId() == null
            || protection.getPositionSide() == null || child.executedQuantity() == null
            || child.executedQuantity().signum() <= 0 || protectionJournal == null || tradeLedgerVerifier == null) {
            throw new IllegalStateException("双开保护子订单成交账本核验条件不完整");
        }
        String expectedSide = "SHORT".equalsIgnoreCase(protection.getPositionSide()) ? "BUY" : "SELL";
        tradeLedgerVerifier.verify(credentialId, credential, child, expectedSide,
            protection.getPositionSide(), child.executedQuantity());
    }

    public boolean verifyProtectionCycleClose(Long credentialId, ExchangeGateway.Credential credential,
            Long strategyId, Long instanceId, Long positionId, String positionCycleKey, String symbol,
            String positionSide, BigDecimal expectedTotalCloseQuantity) {
        if (credentialId == null || credential == null || strategyId == null || instanceId == null
            || positionId == null || positionCycleKey == null || positionCycleKey.isBlank()
            || symbol == null || symbol.isBlank() || positionSide == null
            || expectedTotalCloseQuantity == null || expectedTotalCloseQuantity.signum() <= 0
            || orderMapper == null || executionRecordMapper == null
            || tradeLedgerVerifier == null || strategyMapper == null) {
            return false;
        }
        try {
            QuantStrategy strategy = strategyMapper.selectById(strategyId);
            if (strategy == null || !"dual_hedge_slope".equalsIgnoreCase(strategy.getPluginCode())) {
                return false;
            }
            List<QuantProtectionOrder> cycleOrders = mapper.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, credentialId)
                .eq(QuantProtectionOrder::getPositionId, positionId)
                .eq(QuantProtectionOrder::getPositionCycleKey, positionCycleKey));
            if (cycleOrders == null || cycleOrders.isEmpty()) {
                return false;
            }
            BigDecimal verifiedQuantity = BigDecimal.ZERO;
            boolean hasVerifiedFill = false;
            for (QuantProtectionOrder protection : cycleOrders) {
                if (protection == null || protection.getId() == null
                    || !Objects.equals(protection.getCredentialId(), credentialId)
                    || !Objects.equals(protection.getPositionId(), positionId)
                    || !Objects.equals(protection.getPositionCycleKey(), positionCycleKey)
                    || protection.getSymbol() == null || !symbol.equalsIgnoreCase(protection.getSymbol())
                    || protection.getPositionSide() == null || !positionSide.equalsIgnoreCase(protection.getPositionSide())
                    || !Objects.equals(protection.getStrategyId(), strategyId)
                    || !Objects.equals(protection.getStrategyInstanceId(), instanceId)) {
                    return false;
                }
                String status = Objects.toString(protection.getStatus(), "").toUpperCase(java.util.Locale.ROOT);
                BigDecimal recordedExecuted = protection.getExecutedQuantity() == null ? BigDecimal.ZERO : protection.getExecutedQuantity();
                if (Set.of("CANCELED", "CANCELLED", "SUPERSEDED").contains(status)) {
                    if (recordedExecuted.signum() > 0) {
                        return false;
                    }
                    continue;
                }
                if (ProtectionOrderService.isActiveProtectionStatus(status)) {
                    ExchangeGateway.ProtectionOrderSnapshot active = gateway.queryProtectionOrder(
                        credential, protection.getExchangeOrderId(), protection.getClientOrderId(),
                        protection.getSymbol(), protection.getCreatedAtEpochMillis());
                    if (!Set.of("NEW", "WORKING", "ACCEPTED").contains(
                            Objects.toString(active == null ? null : active.status(), "").toUpperCase(java.util.Locale.ROOT))
                        || protection.getClientOrderId() == null || protection.getClientOrderId().isBlank()
                        || recordedExecuted.signum() != 0
                        || active.executedQuantity() == null || active.executedQuantity().signum() != 0
                        || active.actualOrderId() != null
                        || !ProtectionOrderService.protectionIdentityMismatchReason(protection, active).isEmpty()) {
                        return false;
                    }
                    continue;
                }
                if ("FINISHED".equals(status) || "PARTIALLY_FILLED".equals(status)) {
                    if (!Objects.equals(protection.getStrategyId(), strategyId)
                        || !Objects.equals(protection.getStrategyInstanceId(), instanceId)
                        || recordedExecuted.signum() <= 0) {
                        return false;
                    }
                    List<QuantOrder> children = orderMapper.selectList(new LambdaQueryWrapper<QuantOrder>()
                        .eq(QuantOrder::getCredentialId, credentialId)
                        .eq(QuantOrder::getSymbol, symbol)
                        .likeRight(QuantOrder::getIdempotencyKey, "PROTECTION_CHILD:" + protection.getId() + ":"));
                    if (children == null || children.size() != 1) {
                        return false;
                    }
                    QuantOrder child = children.getFirst();
                    if (child.getExchangeOrderId() == null || child.getExchangeOrderId() <= 0
                        || child.getOriginalQuantity() == null || child.getOriginalQuantity().signum() <= 0
                        || child.getExecutedQuantity() == null || child.getExecutedQuantity().signum() <= 0
                        || child.getExecutedQuantity().compareTo(child.getOriginalQuantity()) > 0
                        || child.getExecutedQuantity().compareTo(recordedExecuted) != 0
                        || !Objects.equals(child.getStrategyId(), strategyId)
                        || !Objects.equals(child.getStrategyInstanceId(), instanceId)
                        || child.getClientOrderId() == null || child.getClientOrderId().isBlank()
                        || !("SHORT".equalsIgnoreCase(positionSide) ? "BUY" : "SELL").equalsIgnoreCase(child.getSide())
                        || !positionSide.equalsIgnoreCase(child.getPositionSide())
                        || !"MARKET".equalsIgnoreCase(child.getOrderType())
                        || !Boolean.FALSE.equals(child.getReduceOnly())
                        || !Boolean.FALSE.equals(child.getClosePosition())
                        || !Set.of("FILLED", "CANCELED", "EXPIRED", "REJECTED")
                            .contains(Objects.toString(child.getStatus(), "").toUpperCase(java.util.Locale.ROOT))) {
                        return false;
                    }
                    ExchangeGateway.OrderSnapshot exchangeOrder = gateway.queryOrder(
                        credential, symbol, child.getExchangeOrderId(), child.getClientOrderId());
                    if (exchangeOrder == null || !Objects.equals(exchangeOrder.orderId(), child.getExchangeOrderId())
                        || !Objects.equals(exchangeOrder.clientOrderId(), child.getClientOrderId())
                        || !symbol.equalsIgnoreCase(exchangeOrder.symbol())
                        || !Objects.equals(exchangeOrder.status(), child.getStatus())
                        || !"MARKET".equalsIgnoreCase(exchangeOrder.type())
                        || exchangeOrder.originalQuantity() == null
                        || exchangeOrder.originalQuantity().compareTo(child.getOriginalQuantity()) != 0
                        || exchangeOrder.executedQuantity() == null
                        || exchangeOrder.executedQuantity().compareTo(child.getExecutedQuantity()) != 0
                        || !Boolean.FALSE.equals(exchangeOrder.reduceOnly())
                        || !Boolean.FALSE.equals(exchangeOrder.closePosition())) {
                        return false;
                    }
                    String expectedSide = "SHORT".equalsIgnoreCase(positionSide) ? "BUY" : "SELL";
                    tradeLedgerVerifier.verify(credentialId, credential, exchangeOrder,
                        expectedSide, positionSide, child.getExecutedQuantity());
                    verifiedQuantity = verifiedQuantity.add(child.getExecutedQuantity());
                    hasVerifiedFill = true;
                    continue;
                }
                // 未决、未知或不认识的保护状态不能被当成无成交订单跳过。
                if (ProtectionOrderService.isActiveProtectionStatus(status) || Set.of("UNKNOWN", "PENDING", "DISPATCHING").contains(status)
                    || recordedExecuted.signum() > 0) {
                    return false;
                }
                return false;
            }
            BigDecimal activeCloseQuantity = verifyActiveCloseOrders(credentialId, credential,
                strategyId, instanceId, positionCycleKey, symbol, positionSide);
            return (hasVerifiedFill || activeCloseQuantity.signum() > 0)
                && verifiedQuantity.add(activeCloseQuantity).compareTo(expectedTotalCloseQuantity) == 0;
        } catch (RuntimeException ex) {
            log.warn("双开保护退出周期成交证据核验未完成，保持恢复阻断 accountId={} symbol={} positionId={} cycleKey={} errorType={}",
                credentialId, symbol, positionId, positionCycleKey, ex.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 核验当前持仓周期通过策略主动 CLOSE 发出的全部订单。
     * 周期归属只接受幂等键中的完整 positionCycleKey，不按 symbol 或时间推断。
     */
    private BigDecimal verifyActiveCloseOrders(Long credentialId, ExchangeGateway.Credential credential,
            Long strategyId, Long instanceId, String positionCycleKey, String symbol, String positionSide) {
        String prefix = "DUAL_HEDGE:" + positionCycleKey + ":EXIT:";
        List<QuantExecutionRecord> executions = executionRecordMapper.selectList(
            new LambdaQueryWrapper<QuantExecutionRecord>()
                .eq(QuantExecutionRecord::getCredentialId, credentialId)
                .eq(QuantExecutionRecord::getStrategyId, strategyId)
                .eq(QuantExecutionRecord::getStrategyInstanceId, instanceId)
                .eq(QuantExecutionRecord::getSymbol, symbol)
                .eq(QuantExecutionRecord::getOperationType, "CLOSE")
                .likeRight(QuantExecutionRecord::getIdempotencyKey, prefix));
        BigDecimal total = BigDecimal.ZERO;
        Set<Long> orderIds = new HashSet<>();
        String expectedSide = "SHORT".equalsIgnoreCase(positionSide) ? "BUY" : "SELL";
        for (QuantExecutionRecord execution : executions) {
            if (execution == null || execution.getIdempotencyKey() == null
                || !execution.getIdempotencyKey().startsWith(prefix)
                || !Objects.equals(execution.getCredentialId(), credentialId)
                || !Objects.equals(execution.getStrategyId(), strategyId)
                || !Objects.equals(execution.getStrategyInstanceId(), instanceId)
                || !symbol.equalsIgnoreCase(execution.getSymbol())
                || !"CLOSE".equalsIgnoreCase(execution.getOperationType())) {
                continue;
            }
            String executionStatus = Objects.toString(execution.getExecutionStatus(), "").toUpperCase(java.util.Locale.ROOT);
            if ("FAILED".equals(executionStatus) && execution.getExchangeOrderId() == null
                && (execution.getExchangeOrderStatus() == null || execution.getExchangeOrderStatus().isBlank())) {
                continue;
            }
            if (!("CONFIRMED".equals(executionStatus) || "RECOVERED".equals(executionStatus))
                || execution.getExchangeOrderId() == null || execution.getExchangeOrderId() <= 0
                || !orderIds.add(execution.getExchangeOrderId())) {
                throw new IllegalStateException("双开主动 CLOSE 执行记录仍未确认或订单身份重复");
            }
            List<QuantOrder> localOrders = orderMapper.selectList(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, symbol)
                .eq(QuantOrder::getExchangeOrderId, execution.getExchangeOrderId())
                .eq(QuantOrder::getIdempotencyKey, execution.getIdempotencyKey()));
            if (localOrders == null || localOrders.size() != 1) {
                throw new IllegalStateException("双开主动 CLOSE 缺少唯一对应的本地订单账本");
            }
            QuantOrder localOrder = localOrders.getFirst();
            ExchangeGateway.OrderSnapshot exchangeOrder = gateway.queryOrder(credential, symbol,
                execution.getExchangeOrderId(), execution.getClientOrderId());
            if (exchangeOrder == null || !Objects.equals(exchangeOrder.orderId(), execution.getExchangeOrderId())
                || !Objects.equals(exchangeOrder.clientOrderId(), execution.getClientOrderId())
                || !symbol.equalsIgnoreCase(exchangeOrder.symbol())
                || !expectedSide.equalsIgnoreCase(exchangeOrder.side())
                || !positionSide.equalsIgnoreCase(exchangeOrder.positionSide())
                || !"MARKET".equalsIgnoreCase(exchangeOrder.type())
                || !Objects.equals(localOrder.getStrategyId(), strategyId)
                || !Objects.equals(localOrder.getStrategyInstanceId(), instanceId)
                || !Objects.equals(localOrder.getExchangeOrderId(), execution.getExchangeOrderId())
                || !Objects.equals(localOrder.getClientOrderId(), execution.getClientOrderId())
                || !Objects.equals(localOrder.getIdempotencyKey(), execution.getIdempotencyKey())
                || !expectedSide.equalsIgnoreCase(localOrder.getSide())
                || !positionSide.equalsIgnoreCase(localOrder.getPositionSide())
                || !"MARKET".equalsIgnoreCase(localOrder.getOrderType())
                || !Objects.equals(localOrder.getStatus(), exchangeOrder.status())
                || localOrder.getOriginalQuantity() == null || exchangeOrder.originalQuantity() == null
                || localOrder.getOriginalQuantity().compareTo(exchangeOrder.originalQuantity()) != 0
                || localOrder.getExecutedQuantity() == null || exchangeOrder.executedQuantity() == null
                || localOrder.getExecutedQuantity().compareTo(exchangeOrder.executedQuantity()) != 0
                || exchangeOrder.executedQuantity().signum() < 0
                || exchangeOrder.executedQuantity().compareTo(exchangeOrder.originalQuantity()) > 0
                || !Set.of("FILLED", "CANCELED", "EXPIRED", "REJECTED")
                    .contains(Objects.toString(exchangeOrder.status(), "").toUpperCase(java.util.Locale.ROOT))) {
                throw new IllegalStateException("双开主动 CLOSE 的本地订单与交易所订单事实不一致");
            }
            if (exchangeOrder.executedQuantity().signum() > 0) {
                tradeLedgerVerifier.verify(credentialId, credential, exchangeOrder,
                    expectedSide, positionSide, exchangeOrder.executedQuantity());
                total = total.add(exchangeOrder.executedQuantity());
            }
        }
        return total;
    }

}
