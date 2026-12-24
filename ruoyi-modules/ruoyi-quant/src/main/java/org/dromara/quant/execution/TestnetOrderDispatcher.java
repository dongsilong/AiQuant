package org.dromara.quant.execution;

import org.dromara.quant.execution.mapper.LiveOrderDispatchMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Locale;
import java.util.Objects;

/**
 * TESTNET strategy dispatch provenance. It persists the same durable ticket
 * and immutable pre-dispatch intent as LIVE, but never claims or releases a
 * LIVE account-symbol guard.
 */
@Service
public class TestnetOrderDispatcher {
    private final LiveOrderDispatchMapper mapper;
    private final TransactionTemplate transaction;

    public TestnetOrderDispatcher(LiveOrderDispatchMapper mapper, PlatformTransactionManager manager) {
        this.mapper = Objects.requireNonNull(mapper);
        this.transaction = new TransactionTemplate(Objects.requireNonNull(manager));
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setTimeout(5);
    }

    public LiveOrderDispatcher.Ticket beginStrategy(Long credentialId, String symbol, String key, String operation,
                                                     String clientOrderId, Long strategyId, Long instanceId,
                                                     Long tradeEpoch, Long computeEpoch,
                                                     String requestedPositionSide, String exchangeSide) {
        String normalizedSymbol = symbol == null ? null : symbol.toUpperCase(Locale.ROOT);
        String normalizedOperation = operation == null ? null : operation.toUpperCase(Locale.ROOT);
        String normalizedExchangeSide = exchangeSide == null ? null : exchangeSide.toUpperCase(Locale.ROOT);
        String normalizedRequestedSide = requestedPositionSide == null ? null : requestedPositionSide.toUpperCase(Locale.ROOT);
        String positionSide = "BOTH".equals(normalizedRequestedSide)
            ? logicalPositionSide(normalizedOperation, normalizedExchangeSide) : normalizedRequestedSide;
        boolean directionMatches = (("LONG".equals(positionSide)) == "OPEN".equals(normalizedOperation))
            ? "BUY".equals(normalizedExchangeSide) : "SELL".equals(normalizedExchangeSide);
        if (credentialId == null || credentialId <= 0 || normalizedSymbol == null || normalizedSymbol.isBlank()
            || key == null || key.isBlank() || clientOrderId == null || clientOrderId.isBlank()
            || strategyId == null || strategyId <= 0 || instanceId == null || instanceId <= 0
            || tradeEpoch == null || tradeEpoch <= 0 || computeEpoch != null && computeEpoch <= 0
            || !java.util.Set.of("OPEN", "CLOSE").contains(normalizedOperation == null ? "" : normalizedOperation)
            || !java.util.Set.of("LONG", "SHORT").contains(positionSide == null ? "" : positionSide)
            || !java.util.Set.of("BUY", "SELL").contains(normalizedExchangeSide == null ? "" : normalizedExchangeSide)
            || !directionMatches) {
            throw new IllegalArgumentException("TESTNET 策略派发缺少有效的订单身份或租约代次");
        }
        Long intentEpoch = computeEpoch == null ? tradeEpoch : computeEpoch;
        return transaction.execute(status -> {
            if (mapper.insertTicket(credentialId, normalizedSymbol, key, normalizedOperation, clientOrderId, instanceId, tradeEpoch) != 1) {
                throw new IllegalStateException("TESTNET 预派发票据落库失败，禁止发送订单");
            }
            if (mapper.insertPreDispatchIntent(credentialId, normalizedSymbol, key, clientOrderId, strategyId, instanceId,
                normalizedOperation, positionSide, normalizedExchangeSide, intentEpoch) != 1) {
                throw new IllegalStateException("TESTNET 策略周期预派发意图缺失或冲突，禁止发送订单");
            }
            return new LiveOrderDispatcher.Ticket(credentialId, normalizedSymbol, key);
        });
    }

    public void acknowledged(LiveOrderDispatcher.Ticket ticket, Long exchangeOrderId) {
        requireTicket(ticket);
        if (exchangeOrderId == null || exchangeOrderId <= 0
            || mapper.acknowledge(ticket.credentialId(), ticket.key(), exchangeOrderId) != 1) {
            throw new IllegalStateException("TESTNET 订单已受理，但派发票据无法确认，等待恢复核对");
        }
    }

    public void notSent(LiveOrderDispatcher.Ticket ticket) {
        requireTicket(ticket);
        if (mapper.notSent(ticket.credentialId(), ticket.key()) != 1) {
            throw new IllegalStateException("TESTNET 未发送票据状态无法持久化");
        }
    }

    public void unknown(LiveOrderDispatcher.Ticket ticket) {
        requireTicket(ticket);
        if (mapper.unknown(ticket.credentialId(), ticket.key()) != 1) {
            throw new IllegalStateException("TESTNET 未知结果票据状态无法持久化");
        }
    }

    private static void requireTicket(LiveOrderDispatcher.Ticket ticket) {
        if (ticket == null) {
            throw new IllegalArgumentException("缺少 TESTNET 派发票据");
        }
    }

    private static String logicalPositionSide(String operation, String side) {
        if ("OPEN".equals(operation)) {
            return "BUY".equals(side) ? "LONG" : "SHORT";
        }
        if ("CLOSE".equals(operation)) {
            return "SELL".equals(side) ? "LONG" : "SHORT";
        }
        return null;
    }
}
