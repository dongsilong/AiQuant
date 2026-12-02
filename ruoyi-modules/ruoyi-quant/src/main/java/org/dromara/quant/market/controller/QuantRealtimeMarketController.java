package org.dromara.quant.market.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.domain.R;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.quant.exchange.ExchangeGateway;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 实时交易终端的公共行情查询接口，行情数据统一来自 Binance SDK 适配器。
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/quant/market")
public class QuantRealtimeMarketController {
    /**
     * 交易所统一网关。
     */
    private final ExchangeGateway gateway;

    private static String requireMarketRunMode(String runMode) {
        String normalized = runMode == null ? "" : runMode.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("LIVE", "TESTNET", "PAPER").contains(normalized)) {
            throw new ServiceException("行情运行环境无效，必须为 LIVE、TESTNET 或 PAPER");
        }
        return normalized;
    }

    /**
     * 根据交易规则规范化价格。
     */
    @SaCheckPermission("quant:terminal:list")
    @GetMapping("/price")
    public R<ExchangeGateway.PriceSnapshot> price(@RequestParam String symbol, @RequestParam String runMode) {
        return R.ok(gateway.queryPrice(requireMarketRunMode(runMode), symbol));
    }

    /**
     * 查询指定环境、交易对和周期的历史 K 线，与终端实时订阅保持一致。
     */
    @SaCheckPermission("quant:terminal:list")
    @GetMapping("/klines")
    public R<List<ExchangeGateway.Kline>> klines(@RequestParam String symbol, @RequestParam(defaultValue = "15m") String interval, @RequestParam(defaultValue = "100") int limit,
                                               @RequestParam(defaultValue = "LIVE") String runMode) {
        return R.ok(gateway.queryKlines(requireMarketRunMode(runMode), symbol, interval, Math.min(Math.max(limit, 1), 1000)));
    }
}
