package org.dromara.quant.reconcile;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 精确订单成交账本核验。仅在交易所订单事实已确认后补采，并要求本地逐笔成交完整覆盖订单成交量。
 */
@Service
@RequiredArgsConstructor
public class ExchangeOrderTradeLedgerVerifier {
    private final TradingReconciliationService reconciliationService;
    private final QuantTradeMapper tradeMapper;

    public void verify(Long credentialId, ExchangeGateway.Credential credential,
                       ExchangeGateway.OrderSnapshot order, String expectedSide,
                       String expectedPositionSide, BigDecimal expectedQuantity) {
        if (credentialId == null || credentialId <= 0 || credential == null || order == null
            || order.orderId() == null || order.orderId() <= 0 || order.symbol() == null || order.symbol().isBlank()
            || order.executedQuantity() == null || order.executedQuantity().signum() <= 0
            || expectedSide == null || expectedPositionSide == null || expectedQuantity == null
            || !expectedSide.equalsIgnoreCase(order.side())
            || !expectedPositionSide.equalsIgnoreCase(order.positionSide())
            || expectedQuantity.signum() <= 0 || order.executedQuantity().compareTo(expectedQuantity) != 0
            || order.createTime() == null || order.updateTime() == null) {
            throw new IllegalStateException("订单成交事实缺少完整身份、方向、数量或生命周期时间");
        }

        reconciliationService.recoverOrderTrades(credentialId, credential, order);
        List<QuantTrade> trades = tradeMapper.selectList(new LambdaQueryWrapper<QuantTrade>()
            .eq(QuantTrade::getCredentialId, credentialId)
            .eq(QuantTrade::getSymbol, order.symbol())
            .eq(QuantTrade::getExchangeOrderId, order.orderId()));
        if (trades == null || trades.isEmpty()) {
            throw new IllegalStateException("精确订单尚无可核验的本地逐笔成交记录");
        }

        Set<Long> tradeIds = new HashSet<>();
        BigDecimal totalQuantity = BigDecimal.ZERO;
        LocalDateTime start = LocalDateTime.ofInstant(order.createTime(), ZoneOffset.UTC);
        LocalDateTime end = LocalDateTime.ofInstant(order.updateTime(), ZoneOffset.UTC);
        for (QuantTrade trade : trades) {
            if (trade == null || !credentialId.equals(trade.getCredentialId())
                || !order.orderId().equals(trade.getExchangeOrderId())
                || trade.getSymbol() == null || !order.symbol().equalsIgnoreCase(trade.getSymbol())
                || trade.getExchangeTradeId() == null || trade.getExchangeTradeId() <= 0
                || !tradeIds.add(trade.getExchangeTradeId())
                || trade.getSide() == null || !expectedSide.equalsIgnoreCase(trade.getSide())
                || trade.getPositionSide() == null || !expectedPositionSide.equalsIgnoreCase(trade.getPositionSide())
                || trade.getQuantity() == null || trade.getQuantity().signum() <= 0
                || trade.getTradeTime() == null || trade.getTradeTime().isBefore(start) || trade.getTradeTime().isAfter(end)) {
                throw new IllegalStateException("本地逐笔成交与精确订单身份、方向、持仓方向或时间范围不一致");
            }
            totalQuantity = totalQuantity.add(trade.getQuantity());
        }
        if (totalQuantity.compareTo(order.executedQuantity()) != 0) {
            throw new IllegalStateException("本地逐笔成交数量合计与交易所订单成交数量不一致; orderId="
                + order.orderId() + "; ledgerQuantity=" + totalQuantity + "; exchangeQuantity=" + order.executedQuantity());
        }
    }
}
