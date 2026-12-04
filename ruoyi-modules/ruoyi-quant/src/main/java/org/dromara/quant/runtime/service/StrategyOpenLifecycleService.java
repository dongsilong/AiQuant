package org.dromara.quant.runtime.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.notification.QuantTradeNotificationService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 已接受开仓后的公共生命周期动作。
 *
 * <p>策略负责确认自身状态和保护条件；本服务统一将开仓通知交给可靠通知队列。</p>
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class StrategyOpenLifecycleService {
    private final QuantTradeNotificationService notificationService;

    public void notifyPaperOpen(QuantStrategy strategy, QuantCredential credential, String symbol, String direction,
                               BigDecimal quantity, BigDecimal price, Integer leverage, BigDecimal openRatio,
                               Instant openTime, String executionKey, String reason) {
        try {
            notificationService.notifyPaperOpen(strategy, credential, symbol, direction, quantity, price,
                leverage == null ? 1 : leverage, openRatio, openTime, executionKey, reason);
        } catch (RuntimeException ex) {
            log.error("PAPER 开仓已提交，但开仓通知未能持久化 credentialId={} symbol={}",
                credential.getId(), symbol, ex);
        }
    }

    public void notifyOpen(QuantStrategy strategy, QuantCredential credential, String symbol, String direction,
                          BigDecimal quantity, BigDecimal price, Integer leverage, BigDecimal openRatio,
                          Instant openTime, Long orderId, String reason) {
        try {
            notificationService.notifyOpen(strategy, credential, symbol, direction, quantity, price, leverage,
                openRatio, openTime, orderId, reason);
        } catch (RuntimeException ex) {
            log.error("开仓已提交，但开仓通知未能入队 credentialId={} symbol={} orderId={}",
                credential.getId(), symbol, orderId, ex);
        }
    }

}
