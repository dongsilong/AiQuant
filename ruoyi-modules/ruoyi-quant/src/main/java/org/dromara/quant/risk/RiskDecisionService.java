package org.dromara.quant.risk;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.finance.domain.QuantFinancialEvent;
import org.dromara.quant.finance.mapper.QuantFinancialEventMapper;
import org.dromara.quant.market.AccountPositionCache;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.reconcile.LivePositionFreshness;
import org.dromara.quant.risk.domain.QuantRiskConfig;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 交易前风险引擎。所有策略开仓都必须通过本服务，策略本身不实现风险限制。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class RiskDecisionService {
    /**
     * risk 数据访问 Mapper。
     */
    private final QuantRiskConfigMapper riskMapper;
    /**
     * 持仓 Mapper。
     */
    private final QuantPositionMapper positionMapper;
    /**
     * 执行记录 Mapper。
     */
    private final QuantExecutionRecordMapper executionRecordMapper;
    /**
     * 成交 Mapper。
     */
    private final QuantTradeMapper tradeMapper;
    /**
     * 财务事件 Mapper。
     */
    private final QuantFinancialEventMapper financialEventMapper;
    @Autowired(required = false)
    private LivePositionFreshness positionFreshness;
    @Autowired(required = false)
    private AccountPositionCache positionCache;
    /** 量化系统统一时区配置。 */
    @Autowired
    private QuantProperties quantProperties;

    /**
     * 检查开仓请求是否通过风险规则。
     */
    public boolean approveOpen(Long credentialId, String symbol, BigDecimal notional) {
        return approveOpen(credentialId, symbol, notional, "PAPER");
    }

    /**
     * 检查开仓请求是否通过风险规则。
     */
    public boolean approveOpen(Long credentialId, String symbol, BigDecimal notional, String runMode) {
        return approveOpen(credentialId, symbol, notional, runMode, null);
    }

    /**
     * 捕获通过核验的 LIVE 全账户持仓快照代次，供最终派发前再次确认。
     */
    public long captureLivePositionGeneration(Long credentialId) {
        if (positionFreshness == null) {
            throw new ServiceException("LIVE 账户持仓快照核验服务不可用");
        }
        try {
            return positionFreshness.requireFreshGeneration(credentialId);
        } catch (IllegalStateException ex) {
            throw new ServiceException(ex.getMessage());
        }
    }

    /**
     * 确认 LIVE 全账户持仓快照在开仓准备期间没有失效或被新事件替代。
     */
    public void requireLivePositionGeneration(Long credentialId, long expectedGeneration) {
        if (positionFreshness == null) {
            throw new ServiceException("LIVE 账户持仓快照核验服务不可用");
        }
        try {
            positionFreshness.requireFreshGeneration(credentialId, expectedGeneration);
        } catch (IllegalStateException ex) {
            throw new ServiceException(ex.getMessage());
        }
    }

    private boolean approveOpen(Long credentialId, String symbol, BigDecimal notional, String runMode, String currentKey) {
        return refusalReason(credentialId, symbol, notional, runMode, currentKey) == null;
    }

    private OpenRiskRefusal refusalReason(Long credentialId, String symbol, BigDecimal notional, String runMode, String currentKey) {
        return refusalReason(credentialId, symbol, notional, runMode, currentKey, null);
    }

    private OpenRiskRefusal refusalReason(Long credentialId, String symbol, BigDecimal notional, String runMode,
                                             String currentKey, String secondKey) {
        QuantRiskConfig risk = riskMapper.selectOne(new LambdaQueryWrapper<QuantRiskConfig>().eq(QuantRiskConfig::getCredentialId, credentialId));
        if (risk == null) {
            log.warn("交易前风控未通过[未配置风控] credentialId={} symbol={} runMode={} notional={}", credentialId, symbol, runMode, notional);
            return new OpenRiskRefusal("未配置账户风控", true);
        }
        if (!Boolean.TRUE.equals(risk.getWhitelist())) {
            log.warn("交易前风控未通过[白名单未开启] credentialId={} symbol={} runMode={} notional={} whitelist={}", credentialId, symbol, runMode, notional, risk.getWhitelist());
            return new OpenRiskRefusal("账户未启用交易白名单", true);
        }
        if ("LIVE".equalsIgnoreCase(runMode) && !Boolean.TRUE.equals(risk.getLiveEnabled())) {
            log.warn("交易前风控未通过[实盘交易未启用] credentialId={} symbol={} runMode={} notional={} liveEnabled={}", credentialId, symbol, runMode, notional, risk.getLiveEnabled());
            return new OpenRiskRefusal("账户未启用实盘交易", true);
        }
        if (risk.getMaxOrderNotional() != null && risk.getMaxOrderNotional().signum() > 0 && notional.compareTo(risk.getMaxOrderNotional()) > 0) {
            log.warn("交易前风控未通过[单笔名义价值超限] credentialId={} symbol={} runMode={} notional={} maxOrderNotional={}", credentialId, symbol, runMode, notional,
                risk.getMaxOrderNotional());
            return new OpenRiskRefusal("单笔订单名义金额超限", true);
        }
        // Stale or absent full Binance snapshot MUST NOT permit new LIVE exposure.
        // Closing/reducing exposure does not use requireOpenApproved.
        if ("LIVE".equalsIgnoreCase(runMode) && (positionFreshness == null || !positionFreshness.fresh(credentialId))) {
            log.warn("交易前风控未通过[交易所持仓快照缺失或过期] credentialId={} symbol={}", credentialId, symbol);
            return new OpenRiskRefusal("交易所持仓快照缺失或过期", false);
        }
        if (risk.getMaxOpenPositions() != null && risk.getMaxOpenPositions() > 0) {
            long count;
            if ("PAPER".equalsIgnoreCase(runMode)) {
                count = positionMapper.selectCount(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credentialId).ne(QuantPosition::getQuantity,
                    BigDecimal.ZERO));
            } else {
                if (positionCache == null) {
                    log.warn("交易前风控未通过[交易所持仓缓存不可用] credentialId={} symbol={} runMode={}", credentialId, symbol, runMode);
                    return new OpenRiskRefusal("交易所持仓缓存不可用", false);
                }
                try {
                    count = positionCache.requirePositions(credentialId).stream().filter(position -> position.quantity() != null && position.quantity().signum() != 0).count();
                } catch (OpenCapacityService.CapacityBlockedException ex) {
                    log.warn("交易前风控未通过[交易所持仓快照未知或过期] credentialId={} symbol={} runMode={}", credentialId, symbol, runMode);
                    return new OpenRiskRefusal("交易所持仓快照未知或过期", false);
                }
            }
            if (count >= risk.getMaxOpenPositions()) {
                log.warn("交易前风控未通过[最大持仓数达到上限] credentialId={} symbol={} runMode={} notional={} currentOpenPositions={} maxOpenPositions={}", credentialId, symbol, runMode,
                    notional, count, risk.getMaxOpenPositions());
                return new OpenRiskRefusal("账户持仓数量达到上限", false);
            }
        }
        if (risk.getMaxOrdersPerMinute() != null && risk.getMaxOrdersPerMinute() > 0) {
            LocalDateTime since = LocalDateTime.now().minusMinutes(1);
            long count = recentOpenCount(credentialId, since, currentKey);
            // Keep the independent self-exclusion of each leg. Never exclude both keys together.
            if (secondKey != null && count < risk.getMaxOrdersPerMinute()) {
                count = Math.max(count, recentOpenCount(credentialId, since, secondKey));
            }
            if (count >= risk.getMaxOrdersPerMinute()) {
                log.warn("交易前风控未通过[每分钟下单频率超限] credentialId={} symbol={} runMode={} notional={} ordersLastMinute={} maxOrdersPerMinute={}", credentialId, symbol, runMode,
                    notional, count, risk.getMaxOrdersPerMinute());
                return new OpenRiskRefusal("每分钟开仓次数达到上限", false);
            }
        }
        if (risk.getDailyLossLimit() != null && risk.getDailyLossLimit().signum() > 0) {
            ZoneId zoneId = ZoneId.of(quantProperties.getTimeZone());
            LocalDate today = LocalDate.now(zoneId);
            LocalDateTime startOfDay = today.atStartOfDay(zoneId).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
            LocalDateTime startOfNextDay = today.plusDays(1).atStartOfDay(zoneId).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
            List<QuantFinancialEvent> events = financialEventMapper.selectList(new LambdaQueryWrapper<QuantFinancialEvent>().select(QuantFinancialEvent::getAmount,
                QuantFinancialEvent::getEventType).eq(QuantFinancialEvent::getCredentialId, credentialId).ge(QuantFinancialEvent::getEventTime, startOfDay)
                .lt(QuantFinancialEvent::getEventTime, startOfNextDay).in(QuantFinancialEvent::getEventType, "REALIZED_PNL", "COMMISSION", "FUNDING_FEE"));
            BigDecimal realized = BigDecimal.ZERO;
            if (!events.isEmpty()) {
                for (QuantFinancialEvent event : events) {
                    realized = realized.add(event.getAmount() == null ? BigDecimal.ZERO : event.getAmount());
                }
            } else {
                // 兼容刚升级、Income History 尚未首次对账的数据库。
                List<QuantTrade> trades =
                    tradeMapper.selectList(new LambdaQueryWrapper<QuantTrade>().select(QuantTrade::getRealizedPnl, QuantTrade::getFundingFee).eq(QuantTrade::getCredentialId,
                        credentialId).ge(QuantTrade::getTradeTime, startOfDay).lt(QuantTrade::getTradeTime, startOfNextDay));
                for (QuantTrade trade : trades) {
                    realized = realized.add(trade.getRealizedPnl() == null ? BigDecimal.ZERO : trade.getRealizedPnl()).add(trade.getFundingFee() == null ? BigDecimal.ZERO :
                        trade.getFundingFee());
                }
            }
            boolean blocked = realized.compareTo(risk.getDailyLossLimit().negate()) <= 0;
            if (blocked) {
                log.warn("交易前风控未通过[当日亏损达到上限] credentialId={} symbol={} runMode={} notional={} realized={} dailyLossLimit={}", credentialId, symbol, runMode, notional, realized,
                    risk.getDailyLossLimit());
                return new OpenRiskRefusal("当日亏损达到上限", true);
            }
        }
        return null;
    }

    /**
     * 读取必需数据，不满足条件时抛出异常。
     */
    public void requireOpenApproved(Long credentialId, String symbol, BigDecimal notional, String runMode) {
        requireOpenApproved(credentialId, symbol, notional, runMode, null);
    }

    /**
     * 当前请求已创建 PENDING，但不能在频率检查中把自身作为历史订单。
     */
    public void requireOpenApproved(Long credentialId, String symbol, BigDecimal notional, String runMode, String currentKey) {
        OpenRiskRefusal refusal = refusalReason(credentialId, symbol, notional, runMode, currentKey);
        if (refusal != null) {
            throw new ServiceException("交易前风控未通过[" + refusal.message() + "]: " + symbol);
        }
    }

    /**
     * 供容量预留事务使用，保留风控拒绝对当前冻结信号的处置语义。
     */
    public void requireOpenApprovedForCapacity(Long credentialId, String symbol, BigDecimal notional,
                                                String runMode, String currentKey) {
        OpenRiskRefusal refusal = refusalReason(credentialId, symbol, notional, runMode, currentKey);
        if (refusal != null) {
            throw new OpenRiskRejectedException("交易前风控未通过[" + refusal.message() + "]: " + symbol,
                refusal.signalInvalid());
        }
    }

    /** Share account predicates in the pair's existing capacity transaction, but retain per-order limits. */
    public void requireOpenPairApprovedForCapacity(Long credentialId, String symbol, BigDecimal longNotional,
            BigDecimal shortNotional, String runMode, String longKey, String shortKey) {
        if (longNotional == null || shortNotional == null || longNotional.signum() <= 0 || shortNotional.signum() <= 0
            || longKey == null || shortKey == null || longKey.isBlank() || shortKey.isBlank() || longKey.equals(shortKey)) {
            throw new IllegalArgumentException("Invalid pair risk identities");
        }
        // Unequal orders retain their original independent evaluation and refusal order.
        if (longNotional.compareTo(shortNotional) != 0) {
            requireOpenApprovedForCapacity(credentialId, symbol, longNotional, runMode, longKey);
            requireOpenApprovedForCapacity(credentialId, symbol, shortNotional, runMode, shortKey);
            return;
        }
        OpenRiskRefusal refusal = refusalReason(credentialId, symbol, longNotional, runMode, longKey, shortKey);
        if (refusal != null) {
            throw new OpenRiskRejectedException("交易前风控未通过[" + refusal.message() + "]: " + symbol, refusal.signalInvalid());
        }
    }

    private long recentOpenCount(Long credentialId, LocalDateTime since, String key) {
        return executionRecordMapper.selectCount(new LambdaQueryWrapper<QuantExecutionRecord>()
            .eq(QuantExecutionRecord::getCredentialId, credentialId)
            .ge(QuantExecutionRecord::getCreatedAt, since).ne(QuantExecutionRecord::getExecutionStatus, "FAILED")
            .ne(key != null, QuantExecutionRecord::getIdempotencyKey, key));
    }

    private record OpenRiskRefusal(String message, boolean signalInvalid) {
    }

    /**
     * 开仓风控拒绝及其对当前冻结信号的处置语义。
     */
    public static final class OpenRiskRejectedException extends RuntimeException {
        private final boolean signalInvalid;

        public OpenRiskRejectedException(String message, boolean signalInvalid) {
            super(message);
            this.signalInvalid = signalInvalid;
        }

        public boolean signalInvalid() {
            return signalInvalid;
        }
    }
}
