package org.dromara.quant.strategy.service;

import lombok.RequiredArgsConstructor;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeCredentialFactory;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.AccountBalanceSnapshot;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.paper.PaperTradingService;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.spi.StrategyOpeningSizingPolicy;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 策略交易对保存前的账户/交易所准入校验。
 */
@Service
@RequiredArgsConstructor
public class StrategySymbolAdmissionService {
    private final ExchangeGateway gateway;
    private final OpenCapacityService openCapacityService;
    private final PaperTradingService paperTradingService;
    private final StrategyPluginRegistry pluginRegistry;
    private final List<StrategyOpeningSizingPolicy> sizingPolicies;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void validate(QuantStrategy strategy, List<QuantStrategySymbol> bindings,
                         List<QuantCredential> credentials, Map<Long, QuantSymbol> symbols) {
        List<QuantStrategySymbol> enabled = bindings.stream()
            .filter(item -> "0".equals(item.getStatus()) && !Boolean.FALSE.equals(item.getRuntimeEnabled()))
            .toList();
        if (enabled.isEmpty()) {
            return;
        }
        if (credentials.isEmpty()) {
            throw new ServiceException("请先绑定并启用策略账户，再添加启用状态的交易对");
        }
        if (strategy.getPluginCode() == null || strategy.getPluginCode().isBlank()) {
            throw new ServiceException("策略插件编码缺失，无法校验开仓数量");
        }
        Map<String, StrategyOpeningSizingPolicy> policies = sizingPolicies.stream()
            .collect(Collectors.toUnmodifiableMap(StrategyOpeningSizingPolicy::strategyCode, Function.identity()));
        StrategyOpeningSizingPolicy policy = policies.get(strategy.getPluginCode());
        if (policy == null) {
            throw new ServiceException("当前策略尚未声明开仓数量准入规则，拒绝启用交易对: " + strategy.getPluginCode());
        }

        for (QuantStrategySymbol binding : enabled) {
            QuantSymbol symbol = symbols.get(binding.getSymbolId());
            if (symbol == null || symbol.getSymbol() == null || symbol.getSymbol().isBlank()) {
                throw new ServiceException("交易对不存在或不可交易: " + binding.getSymbolId());
            }
            int leverage = binding.getLeverage() == null ? defaultLeverage(strategy) : binding.getLeverage();
            BigDecimal openRatio = binding.getOpenRatio() == null ? strategy.getDefaultOpenRatio() : binding.getOpenRatio();
            BigDecimal stopLossRatio = binding.getStopLossRatio() == null ? strategy.getDefaultStopLossRatio() : binding.getStopLossRatio();
            String marginMode = binding.getMarginMode() == null ? strategy.getDefaultMarginMode() : binding.getMarginMode();
            if (openRatio == null || openRatio.signum() <= 0 || openRatio.compareTo(BigDecimal.ONE) > 0
                || stopLossRatio == null || stopLossRatio.signum() <= 0 || stopLossRatio.compareTo(BigDecimal.ONE) >= 0) {
                throw new ServiceException(symbol.getSymbol() + " 开仓比例或止损比例无效");
            }
            if (leverage < 1 || marginMode == null
                || !("ISOLATED".equalsIgnoreCase(marginMode) || "CROSSED".equalsIgnoreCase(marginMode) || "CROSS".equalsIgnoreCase(marginMode))) {
                throw new ServiceException(symbol.getSymbol() + " 杠杆或保证金模式配置无效");
            }
            Map<String, Object> params = parseParams(binding.getParamsJson() == null || binding.getParamsJson().isBlank()
                ? strategy.getParamsJson() : binding.getParamsJson(), symbol.getSymbol());

            pluginRegistry.require(strategy.getPluginCode()).validateConfig(params);

            for (QuantCredential credential : credentials) {
                validateAccount(symbol, credential, policy, leverage, openRatio, params);
            }
        }
    }

    private void validateAccount(QuantSymbol symbol, QuantCredential credential, StrategyOpeningSizingPolicy policy,
                                 int leverage, BigDecimal openRatio, Map<String, Object> params) {
        String accountName = credential.getAccountName() == null ? String.valueOf(credential.getId()) : credential.getAccountName();
        String runMode = credential.getRunMode() == null ? "" : credential.getRunMode().trim().toUpperCase(java.util.Locale.ROOT);
        try {
            if (!"0".equals(credential.getStatus())) {
                throw new IllegalStateException("账户未启用");
            }
            String expectedConnection = "PAPER".equals(runMode) ? "PAPER" : "NORMAL";
            if (!expectedConnection.equalsIgnoreCase(credential.getConnectionStatus() == null ? "" : credential.getConnectionStatus())) {
                throw new IllegalStateException("账户连接状态不是可交易状态");
            }
            if (!Set.of("PAPER", "TESTNET", "LIVE").contains(runMode)) {
                throw new IllegalStateException("账户运行环境无效: " + runMode);
            }

            ExchangeGateway.Credential exchangeCredential = ExchangeCredentialFactory.from(credential);
            ExchangeGateway.SymbolRule rule = gateway.queryTradingRule("PAPER".equals(runMode) ? null : exchangeCredential, symbol.getSymbol());
            if (rule == null || rule.symbol() == null || !symbol.getSymbol().equalsIgnoreCase(rule.symbol())
                || !"TRADING".equalsIgnoreCase(rule.status())) {
                throw new IllegalStateException("当前账户环境没有有效的交易对规则");
            }
            if (!"PAPER".equals(runMode)) {
                Integer maximumLeverage = gateway.queryMaximumInitialLeverage(exchangeCredential, symbol.getSymbol());
                if (maximumLeverage == null || maximumLeverage < 1) {
                    throw new IllegalStateException("无法确认交易所最大杠杆");
                }
                if (leverage > maximumLeverage) {
                    throw new IllegalStateException("配置杠杆 " + leverage + " 倍超过该交易对最大杠杆 " + maximumLeverage + " 倍");
                }
            }

            ExchangeGateway.PriceSnapshot price = gateway.queryPrice(runMode, symbol.getSymbol());
            if (price == null) {
                throw new IllegalStateException("当前账户环境无法取得有效价格");
            }
            boolean dualHedge = policy.strategyCode().equals("dual_hedge_slope");
            BigDecimal sizingPrice = dualHedge ? price.markPrice() : price.lastTradePrice();
            if (sizingPrice == null || sizingPrice.signum() <= 0) {
                throw new IllegalStateException(dualHedge ? "缺少有效标记价格" : "缺少有效最新成交价格");
            }

            BigDecimal availableBalance;
            BigDecimal equityBalance;
            boolean hedgeMode;
            if ("PAPER".equals(runMode)) {
                var paperAccount = paperTradingService.find(credential.getId());
                if (paperAccount == null || paperAccount.getAvailableBalance() == null || paperAccount.getBalance() == null) {
                    throw new IllegalStateException("PAPER 账户资金快照缺失");
                }
                availableBalance = paperAccount.getAvailableBalance();
                equityBalance = paperAccount.getBalance();
                hedgeMode = true;
            } else {
                Set<String> coveredExecutions = openCapacityService.balanceCoverage(credential.getId());
                ExchangeGateway.AccountSnapshot account = gateway.queryAccountFresh(exchangeCredential);
                if (account == null || account.availableBalance() == null || account.availableBalance().signum() < 0) {
                    throw new IllegalStateException("交易所可用余额快照缺失或无效");
                }
                if (dualHedge && (account.marginBalance() == null || account.marginBalance().signum() <= 0)) {
                    throw new IllegalStateException("双向策略缺少有效账户总权益");
                }
                AccountBalanceSnapshot snapshot = new AccountBalanceSnapshot(credential.getId(), account.availableBalance(),
                    account.marginBalance(), coveredExecutions, System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
                availableBalance = openCapacityService.availableBalance(credential.getId(), snapshot);
                equityBalance = account.marginBalance();
                ExchangeGateway.PositionMode positionMode = dualHedge ? gateway.queryPositionMode(exchangeCredential) : null;
                hedgeMode = positionMode != null && positionMode.hedgeMode();
            }

            StrategyOpeningSizingPolicy.SizingResult sizing = policy.calculate(
                new StrategyOpeningSizingPolicy.SizingInput(availableBalance, equityBalance, sizingPrice,
                    rule, leverage, openRatio, params, hedgeMode));
            if (availableBalance == null || availableBalance.compareTo(sizing.requiredMargin()) < 0) {
                throw new IllegalStateException("可用余额扣除已有开仓预留后不足，计划保证金=" + sizing.requiredMargin().toPlainString()
                    + "，可用余额=" + (availableBalance == null ? "未知" : availableBalance.toPlainString()));
            }
        } catch (RuntimeException ex) {
            String reason = ex.getMessage() == null || ex.getMessage().isBlank() ? ex.getClass().getSimpleName() : ex.getMessage();
            throw new ServiceException("账户[" + accountName + "] 环境[" + runMode + "] 交易对[" + symbol.getSymbol() + "] 准入校验失败: " + reason);
        }
    }

    private static int defaultLeverage(QuantStrategy strategy) {
        return strategy.getDefaultLeverage() == null ? 0 : strategy.getDefaultLeverage();
    }

    private static Map<String, Object> parseParams(String json, String symbol) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return QuantJsonMapper.readMap(json);
        } catch (Exception ex) {
            throw new ServiceException(symbol + " 策略参数 JSON 无效");
        }
    }
}
