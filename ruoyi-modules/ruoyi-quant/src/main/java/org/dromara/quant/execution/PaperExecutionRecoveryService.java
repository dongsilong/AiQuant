package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.risk.mapper.OpenCapacityMapper;
import org.dromara.quant.paper.PaperTradingService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/**
 * PAPER 开仓没有交易所订单事实；从本地订单账本恢复其崩溃前的结算步骤。
 */
@Slf4j
@Service
public class PaperExecutionRecoveryService {
    private static final long SETTLEMENT_GRACE_MINUTES = 5;

    private final QuantExecutionRecordMapper executionMapper;
    private final OpenCapacityMapper capacityMapper;
    private final QuantOrderMapper orderMapper;
    private final OrderLedgerService orderLedgerService;
    private final PaperTradingService paperTradingService;
    private final TransactionTemplate transaction;

    public PaperExecutionRecoveryService(QuantExecutionRecordMapper executionMapper, OpenCapacityMapper capacityMapper,
                                         QuantOrderMapper orderMapper, OrderLedgerService orderLedgerService,
                                         PaperTradingService paperTradingService, PlatformTransactionManager manager) {
        this.executionMapper = executionMapper;
        this.capacityMapper = capacityMapper;
        this.orderMapper = orderMapper;
        this.orderLedgerService = orderLedgerService;
        this.paperTradingService = paperTradingService;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setTimeout(5);
    }

    /**
     * 将 PAPER 本地订单账本与执行记录确认放在同一事务，避免两次写入之间崩溃。
     */
    public void settle(QuantExecutionRecord candidate, org.dromara.quant.exchange.ExchangeGateway.OrderRequest request,
                       org.dromara.quant.exchange.ExchangeGateway.OrderResult result,
                       Integer leverageSnapshot, BigDecimal priceTickSizeSnapshot, BigDecimal referencePrice) {
        if (candidate == null || candidate.getId() == null || candidate.getCredentialId() == null
            || !"PAPER".equalsIgnoreCase(candidate.getRunMode()) || !"OPEN".equalsIgnoreCase(candidate.getOperationType())
            || candidate.getClientOrderId() == null || candidate.getSymbol() == null
            || request == null || result == null || request.symbol() == null
            || !candidate.getClientOrderId().equals(request.clientOrderId())
            || !candidate.getClientOrderId().equals(result.clientOrderId())
            || !candidate.getSymbol().equalsIgnoreCase(request.symbol())
            || request.reduceOnly() || result.orderId() != null || !"FILLED".equalsIgnoreCase(result.status())
            || referencePrice == null || referencePrice.signum() <= 0) {
            throw new IllegalArgumentException("PAPER 开仓本地结算事实与执行记录不匹配");
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        transaction.executeWithoutResult(status -> {
            if (capacityMapper.lockCredential(candidate.getCredentialId()).isEmpty()) {
                throw new IllegalStateException("PAPER 结算账户不存在，拒绝写入本地订单账本");
            }
            QuantExecutionRecord record = executionMapper.selectPaperPendingForSettlement(candidate.getId());
            if (record == null || !Objects.equals(record.getCredentialId(), candidate.getCredentialId())
                || !Objects.equals(record.getStrategyId(), candidate.getStrategyId())
                || !Objects.equals(record.getStrategyInstanceId(), candidate.getStrategyInstanceId())
                || !Objects.equals(record.getSymbol(), candidate.getSymbol())
                || !Objects.equals(record.getClientOrderId(), candidate.getClientOrderId())
                || !Objects.equals(record.getIdempotencyKey(), candidate.getIdempotencyKey())) {
                throw new IllegalStateException("PAPER 执行记录已被恢复或状态不再允许结算，拒绝写入本地订单账本");
            }
            orderLedgerService.upsert(record.getCredentialId(), record.getStrategyId(), record.getStrategyInstanceId(),
                request, result, leverageSnapshot, priceTickSizeSnapshot, referencePrice);
            if (executionMapper.markPaperOrderConfirmed(record.getId(), now) != 1) {
                throw new IllegalStateException("PAPER 本地订单账本已写入，但执行订单事实未能原子确认");
            }
        });
        candidate.setExecutionStatus("CONFIRMED");
        candidate.setExchangeOrderStatus("FILLED");
        candidate.setPaperSettled(false);
        candidate.setUpdatedAt(now);
    }

    /**
     * 只恢复创建超过宽限期的 PAPER OPEN，避免与仍在执行的本地结算流程竞争。
     */
    public void recover(QuantExecutionRecord candidate) {
        if (candidate == null || candidate.getId() == null || candidate.getCredentialId() == null
            || !"PAPER".equalsIgnoreCase(candidate.getRunMode()) || !"OPEN".equalsIgnoreCase(candidate.getOperationType())
            || candidate.getSymbol() == null || candidate.getIdempotencyKey() == null || candidate.getIdempotencyKey().isBlank()
            || candidate.getClientOrderId() == null || candidate.getClientOrderId().isBlank()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime cutoff = now.minusMinutes(SETTLEMENT_GRACE_MINUTES);
        transaction.executeWithoutResult(status -> {
            if (capacityMapper.lockCredential(candidate.getCredentialId()).isEmpty()) {
                throw new IllegalStateException("PAPER 恢复账户不存在，保留执行记录和容量预留");
            }
            QuantExecutionRecord record = executionMapper.selectPaperOpenForRecovery(candidate.getId(), cutoff);
            if (record == null) {
                return;
            }
            if (record.getCredentialId() == null || record.getSymbol() == null
                || record.getIdempotencyKey() == null || record.getClientOrderId() == null) {
                throw new IllegalStateException("PAPER 执行记录缺少本地恢复身份，保留执行记录和容量预留");
            }
            List<QuantOrder> orders = orderMapper.selectList(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, record.getCredentialId())
                .eq(QuantOrder::getClientOrderId, record.getClientOrderId())
                .eq(QuantOrder::getIdempotencyKey, record.getClientOrderId()));
            if (orders.size() > 1) {
                throw new IllegalStateException("PAPER 执行幂等键对应多条本地订单，拒绝自动恢复");
            }
            if (!orders.isEmpty()) {
                QuantOrder order = orders.getFirst();
                if (!matchesCompletePaperOrder(record, order)) {
                    throw new IllegalStateException("PAPER 本地订单账本与执行记录不匹配或持仓恢复字段不完整，保留待恢复状态");
                }
                if ("PENDING".equalsIgnoreCase(record.getExecutionStatus())
                    && executionMapper.markPaperOrderConfirmed(record.getId(), now) != 1) {
                    throw new IllegalStateException("PAPER 本地订单事实已存在，但执行订单状态未能原子确认");
                }
                paperTradingService.recordOpenFill(record.getCredentialId(), record.getIdempotencyKey(), record.getSymbol(),
                    paperDirection(order), order.getExecutedQuantity(), order.getAveragePrice(), order.getLeverageSnapshot());
                log.info("PAPER 开仓根据本地完整订单账本恢复持仓 executionId={} credentialId={} symbol={} idempotencyKey={}",
                    record.getId(), record.getCredentialId(), record.getSymbol(), record.getIdempotencyKey());
                return;
            }
            throw new IllegalStateException("PAPER 开仓超过结算宽限期但未发现本地订单账本；尚不能证明预留保证金已退款，保留 PENDING 与容量预留等待安全恢复 executionId="
                + record.getId());
        });
    }

    private static String paperDirection(QuantOrder order) {
        if ("LONG".equalsIgnoreCase(order.getPositionSide()) || "SHORT".equalsIgnoreCase(order.getPositionSide())) {
            return order.getPositionSide().toUpperCase(java.util.Locale.ROOT);
        }
        if ("BUY".equalsIgnoreCase(order.getSide())) {
            return "LONG";
        }
        if ("SELL".equalsIgnoreCase(order.getSide())) {
            return "SHORT";
        }
        throw new IllegalStateException("PAPER 本地订单缺少可核验的持仓方向");
    }

    private static boolean matchesCompletePaperOrder(QuantExecutionRecord record, QuantOrder order) {
        BigDecimal original = order.getOriginalQuantity();
        BigDecimal executed = order.getExecutedQuantity();
        return Objects.equals(record.getCredentialId(), order.getCredentialId())
            && Objects.equals(record.getStrategyId(), order.getStrategyId())
            && Objects.equals(record.getStrategyInstanceId(), order.getStrategyInstanceId())
            && record.getSymbol() != null && record.getSymbol().equalsIgnoreCase(order.getSymbol())
            && record.getClientOrderId() != null && record.getClientOrderId().equals(order.getClientOrderId())
            && "FILLED".equalsIgnoreCase(order.getStatus())
            && order.getExchangeOrderId() == null
            && (("LONG".equalsIgnoreCase(order.getPositionSide()) || "SHORT".equalsIgnoreCase(order.getPositionSide()))
                || ("BUY".equalsIgnoreCase(order.getSide()) || "SELL".equalsIgnoreCase(order.getSide())))
            && order.getLeverageSnapshot() != null && order.getLeverageSnapshot() > 0
            && order.getAveragePrice() != null && order.getAveragePrice().signum() > 0
            && original != null && original.signum() > 0
            && executed != null && executed.compareTo(original) == 0;
    }
}
