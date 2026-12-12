package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.decision.TradeDecisionLogService;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * 统一写入本地订单账本。
 */
@RequiredArgsConstructor
@Service
public class OrderLedgerService {
    /**
     * 当前领域 Mapper。
     */
    private final QuantOrderMapper mapper;
    @Autowired
    private TradeDecisionLogService decisionLogs;

    /**
     * 同步对应业务事实。
     */
    public QuantOrder syncSnapshot(Long credentialId, ExchangeGateway.OrderSnapshot snapshot) {
        return syncSnapshot(credentialId, snapshot == null ? null : snapshot.symbol(), snapshot, true);
    }

    public QuantOrder syncSnapshot(Long credentialId, String expectedSymbol, ExchangeGateway.OrderSnapshot snapshot) {
        return syncSnapshot(credentialId, expectedSymbol, snapshot, true);
    }

    public QuantOrder syncHistoricalSnapshot(Long credentialId, String expectedSymbol, ExchangeGateway.OrderSnapshot snapshot) {
        return syncSnapshot(credentialId, expectedSymbol, snapshot, false);
    }

    private QuantOrder syncSnapshot(Long credentialId, String expectedSymbol, ExchangeGateway.OrderSnapshot snapshot, boolean publishDecisionLog) {
        if (snapshot == null) {
            return null;
        }
        if (expectedSymbol == null || snapshot.symbol() == null || !expectedSymbol.equalsIgnoreCase(snapshot.symbol())) {
            throw new IllegalStateException("交易所订单交易对与精确查询条件不匹配，拒绝补齐订单来源");
        }
        if (publishDecisionLog && decisionLogs != null) {
            decisionLogs.order(credentialId, snapshot);
        }
        String clientOrderId = snapshot.clientOrderId() == null ? "EXCHANGE:" + snapshot.orderId() : snapshot.clientOrderId();
        QuantOrder entity = snapshot.orderId() == null ? null :
            mapper.selectOne(new LambdaQueryWrapper<QuantOrder>().eq(QuantOrder::getCredentialId, credentialId).eq(QuantOrder::getSymbol, expectedSymbol).eq(QuantOrder::getExchangeOrderId,
                snapshot.orderId()));
        if (entity == null) {
            // 只允许用客户端订单号认领尚未绑定交易所订单 ID 的本地待确认订单。
            entity = mapper.selectOne(new LambdaQueryWrapper<QuantOrder>().eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, expectedSymbol).eq(QuantOrder::getClientOrderId, clientOrderId)
                .isNull(QuantOrder::getExchangeOrderId));
        }
        if (entity != null && snapshot.positionSide() != null && entity.getPositionSide() != null && !entity.getPositionSide().isBlank()
            && !entity.getPositionSide().equalsIgnoreCase(snapshot.positionSide())) {
            throw new IllegalStateException("订单持仓方向事实冲突，拒绝覆盖");
        }
        if (entity != null && snapshot.reduceOnly() != null && entity.getReduceOnly() != null && !entity.getReduceOnly().equals(snapshot.reduceOnly())) {
            throw new IllegalStateException("订单 reduceOnly 事实冲突，拒绝覆盖");
        }
        if (entity == null) {
            entity = new QuantOrder();
            entity.setCredentialId(credentialId);
            entity.setClientOrderId(clientOrderId);
            entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
            entity.setIdempotencyKey("EXCHANGE_ORDER:" + snapshot.symbol() + ":" + snapshot.orderId());
        }
        // Always carry the exchange-confirmed client ID into the merge statement.
        // Existing rows may have been found by exchangeOrderId and still contain an
        // EXCHANGE:<id> placeholder; leaving the old value on the entity prevents
        // mergeExchangeFactIfMonotonic from enriching that identity.
        entity.setClientOrderId(clientOrderId);
        if (snapshot.createTime() != null) {
            entity.setExchangeCreatedAt(LocalDateTime.ofInstant(snapshot.createTime(), ZoneOffset.UTC));
        }
        entity.setSymbol(snapshot.symbol());
        entity.setExchangeOrderId(snapshot.orderId());
        entity.setSide(snapshot.side());
        entity.setOrderType(snapshot.type());
        entity.setStatus(snapshot.status());
        entity.setPositionSide(snapshot.positionSide());
        entity.setPrice(snapshot.price());
        entity.setAveragePrice(snapshot.averagePrice() != null && snapshot.averagePrice().signum() > 0 ? snapshot.averagePrice() : null);
        entity.setOriginalQuantity(snapshot.originalQuantity());
        entity.setExecutedQuantity(snapshot.executedQuantity());
        if (snapshot.reduceOnly() != null) {
            entity.setReduceOnly(snapshot.reduceOnly());
            entity.setReduceOnlySource("BINANCE_REST");
        }
        entity.setClosePosition(snapshot.closePosition());
        entity.setUpdatedAt(snapshot.updateTime() == null ? LocalDateTime.now(ZoneOffset.UTC) : LocalDateTime.ofInstant(snapshot.updateTime(), java.time.ZoneOffset.UTC));
        return persistMonotonic(entity);
    }

    /**
     * 新增或更新本地订单账本。
     */
    public QuantOrder upsert(Long credentialId, Long strategyId, Long strategyInstanceId, ExchangeGateway.OrderRequest request, ExchangeGateway.OrderResult result) {
        return upsert(credentialId, strategyId, strategyInstanceId, request, result, null, null);
    }

    /** Persist optional immutable opening metadata without changing order execution semantics. */
    public QuantOrder upsert(Long credentialId, Long strategyId, Long strategyInstanceId, ExchangeGateway.OrderRequest request, ExchangeGateway.OrderResult result,
                             Integer leverageSnapshot, java.math.BigDecimal priceTickSizeSnapshot) {
        String clientOrderId = result.clientOrderId() == null ? "EXCHANGE:" + result.orderId() : result.clientOrderId();
        QuantOrder entity = result.orderId() == null ? null :
            mapper.selectOne(new LambdaQueryWrapper<QuantOrder>().eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, request.symbol()).eq(QuantOrder::getExchangeOrderId, result.orderId()));
        if (entity == null) {
            // 本地请求回执只能认领尚未绑定交易所订单 ID 的同交易对订单。
            entity = mapper.selectOne(new LambdaQueryWrapper<QuantOrder>().eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, request.symbol()).eq(QuantOrder::getClientOrderId, clientOrderId)
                .isNull(QuantOrder::getExchangeOrderId));
        }
        if (entity == null) {
            entity = new QuantOrder();
            entity.setCredentialId(credentialId);
            entity.setClientOrderId(clientOrderId);
            entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
            entity.setIdempotencyKey(request.clientOrderId());
        }
        entity.setStrategyId(strategyId);
        entity.setStrategyInstanceId(strategyInstanceId);
        entity.setSymbol(request.symbol());
        entity.setExchangeOrderId(result.orderId());
        entity.setSide(request.side());
        entity.setOrderType(request.type());
        entity.setStatus(result.status());
        entity.setPositionSide(request.positionSide());
        entity.setPrice(request.price());
        entity.setOriginalQuantity(request.quantity());
        entity.setExecutedQuantity("FILLED".equalsIgnoreCase(result.status()) ? request.quantity() : (entity.getExecutedQuantity() == null ? java.math.BigDecimal.ZERO :
            entity.getExecutedQuantity()));
        entity.setReduceOnly(request.reduceOnly());
        if (!request.reduceOnly()) {
            if (entity.getLeverageSnapshot() == null) {
                entity.setLeverageSnapshot(leverageSnapshot);
            }
            if (entity.getPriceTickSizeSnapshot() == null) {
                entity.setPriceTickSizeSnapshot(priceTickSizeSnapshot);
            }
        }
        entity.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        return persistMonotonic(entity);
    }

    /**
     * Never let a stale Binance event regress terminal order status, cumulative
     * executed quantity, confirmed order identity or strategy ownership.
     * The comparison/update is one database statement, not a stale read-then-write.
     */
    private QuantOrder persistMonotonic(QuantOrder entity) {
        if (entity.getId() == null) {
            try {
                if (mapper.insert(entity) != 1) {
                    throw new IllegalStateException("无法持久化新的交易所订单事实");
                }
                return entity;
            } catch (DuplicateKeyException race) {
                QuantOrder current = entity.getExchangeOrderId() == null ? null :
                    mapper.selectOne(new LambdaQueryWrapper<QuantOrder>()
                        .eq(QuantOrder::getCredentialId, entity.getCredentialId())
                        .eq(QuantOrder::getSymbol, entity.getSymbol())
                        .eq(QuantOrder::getExchangeOrderId, entity.getExchangeOrderId()));
                if (current == null && entity.getIdempotencyKey() != null) {
                    current = mapper.selectOne(new LambdaQueryWrapper<QuantOrder>()
                        .eq(QuantOrder::getCredentialId, entity.getCredentialId())
                        .eq(QuantOrder::getIdempotencyKey, entity.getIdempotencyKey()));
                }
                if (current == null) {
                    throw race;
                }
                assertSameOrderIdentity(entity, current);
                entity.setId(current.getId());
            }
        }
        if (mapper.mergeExchangeFactIfMonotonic(entity) == 1) {
            return entity;
        }
        QuantOrder current = mapper.selectById(entity.getId());
        if (current == null) {
            throw new IllegalStateException("订单对账期间本地订单消失，等待重试");
        }
        assertSameOrderIdentity(entity, current);
        // Returning the freshest DB state (rather than the stale in-memory entity)
        // ensures downstream reconciliation never assumes a rejected snapshot won.
        return current;
    }

    private static void assertSameOrderIdentity(QuantOrder incoming, QuantOrder current) {
        boolean conflictingClientOrderId = incoming.getClientOrderId() != null && current.getClientOrderId() != null
            && !incoming.getClientOrderId().startsWith("EXCHANGE:")
            && !current.getClientOrderId().startsWith("EXCHANGE:")
            && !incoming.getClientOrderId().equals(current.getClientOrderId());
        if (!java.util.Objects.equals(incoming.getCredentialId(), current.getCredentialId())
            || incoming.getSymbol() != null && current.getSymbol() != null && !incoming.getSymbol().equalsIgnoreCase(current.getSymbol())
            || incoming.getExchangeOrderId() != null && current.getExchangeOrderId() != null
                && !incoming.getExchangeOrderId().equals(current.getExchangeOrderId())
            || conflictingClientOrderId
            || incoming.getSide() != null && current.getSide() != null && !incoming.getSide().equalsIgnoreCase(current.getSide())
            || incoming.getStrategyId() != null && current.getStrategyId() != null
                && !incoming.getStrategyId().equals(current.getStrategyId())
            || incoming.getStrategyInstanceId() != null && current.getStrategyInstanceId() != null
                && !incoming.getStrategyInstanceId().equals(current.getStrategyInstanceId())
            || incoming.getPositionSide() != null && !incoming.getPositionSide().isBlank()
                && current.getPositionSide() != null && !current.getPositionSide().isBlank()
                && !incoming.getPositionSide().equalsIgnoreCase(current.getPositionSide())
            || incoming.getReduceOnly() != null && current.getReduceOnly() != null
                && !incoming.getReduceOnly().equals(current.getReduceOnly())
            || incoming.getClosePosition() != null && current.getClosePosition() != null
                && !incoming.getClosePosition().equals(current.getClosePosition())) {
            throw new IllegalStateException("交易所订单身份、客户端订单号或策略归属冲突，禁止覆盖");
        }
    }

}
