package org.dromara.quant.account;

import org.dromara.common.core.domain.R;
import org.dromara.common.json.config.JacksonConfig;
import org.dromara.quant.account.domain.vo.QuantAccountSnapshotVo;
import org.dromara.quant.account.domain.vo.QuantTradeVo;
import org.dromara.quant.finance.domain.vo.QuantFinancialEventVo;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.runtime.StrategyPositionPerformanceEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("量化金额 JSON 精度契约")
class QuantDecimalJsonContractTest {

    private static final JsonMapper MAPPER = JsonMapper.builder()
        .addModule(new JacksonConfig().registerJavaTimeModule())
        .build();

    @Test
    @DisplayName("账户、持仓和订单快照中的 BigDecimal 输出为十进制字符串")
    void shouldSerializeExchangeSnapshotsAsExactDecimalStrings() {
        String account = MAPPER.writeValueAsString(new ExchangeGateway.AccountSnapshot(
            new BigDecimal("9007199254740993.123400"),
            new BigDecimal("0.00000000000000000001"),
            new BigDecimal("1000.00000000"),
            new BigDecimal("-0.00000000000000000003")));

        String position = MAPPER.writeValueAsString(new ExchangeGateway.PositionSnapshot(
            "BTCUSDT", "LONG", new BigDecimal("0.00000000000000000001"),
            new BigDecimal("9007199254740993.123456789"), new BigDecimal("9007199254740994.123456789"),
            new BigDecimal("-0.00000000000000000003"), new BigDecimal("8000000.00000000"),
            new BigDecimal("12.34000000"), 10, null, null, Instant.parse("2026-12-12T00:00:00Z")));

        String order = MAPPER.writeValueAsString(new ExchangeGateway.OrderSnapshot(
            "BTCUSDT", 9007199254740993L, "client-order", "BUY", "LIMIT", "NEW",
            new BigDecimal("9007199254740993.123456789"), new BigDecimal("0.00000000000000000001"),
            new BigDecimal("0.00000000000000000002"), Instant.parse("2026-12-12T00:00:00Z"),
            new BigDecimal("9007199254740993.123456789"), "LONG", false, null, false));

        assertTrue(account.contains("\"walletBalance\":\"9007199254740993.1234\""));
        assertTrue(account.contains("\"availableBalance\":\"0.00000000000000000001\""));
        assertTrue(position.contains("\"quantity\":\"0.00000000000000000001\""));
        assertTrue(position.contains("\"entryPrice\":\"9007199254740993.123456789\""));
        assertTrue(order.contains("\"price\":\"9007199254740993.123456789\""));
        assertTrue(order.contains("\"originalQuantity\":\"0.00000000000000000001\""));
        assertTrue(order.contains("\"orderId\":\"9007199254740993\""));
    }

    @Test
    @DisplayName("行情 REST K 线数组和 SSE 事件中的 OHLC、成交量均以十进制字符串输出")
    void shouldSerializeRestKlineArrayAndMarketEventDecimalsAsStrings() {
        Instant openTime = Instant.parse("2026-12-12T00:00:00Z");
        ExchangeGateway.Kline kline = new ExchangeGateway.Kline(
            openTime,
            openTime.plusSeconds(900),
            new BigDecimal("9007199254740993.123456789"),
            new BigDecimal("9007199254740994.123456789"),
            new BigDecimal("9007199254740992.123456789"),
            new BigDecimal("9007199254740993.000000001"),
            new BigDecimal("0.00000000000000000001"),
            false);
        ExchangeGateway.MarketEvent event = new ExchangeGateway.MarketEvent(
            "KLINE", "BTCUSDT", "15m", null, kline, openTime);

        String restJson = MAPPER.writeValueAsString(R.ok(List.of(kline)));
        String sseJson = MAPPER.writeValueAsString(event);

        assertTrue(restJson.contains("\"data\":[{"));
        assertTrue(restJson.contains("\"open\":\"9007199254740993.123456789\""));
        assertTrue(restJson.contains("\"high\":\"9007199254740994.123456789\""));
        assertTrue(restJson.contains("\"low\":\"9007199254740992.123456789\""));
        assertTrue(restJson.contains("\"close\":\"9007199254740993.000000001\""));
        assertTrue(restJson.contains("\"volume\":\"0.00000000000000000001\""));
        assertTrue(sseJson.contains("\"open\":\"9007199254740993.123456789\""));
        assertTrue(sseJson.contains("\"volume\":\"0.00000000000000000001\""));
    }

    @Test
    @DisplayName("超出 long 范围且回绕后落入安全范围的 BigInteger 仍输出字符串")
    void shouldSerializeBigIntegerWithoutLongOverflow() {
        String json = MAPPER.writeValueAsString(Map.of(
            "value", new BigInteger("18446744073709551617"),
            "negativeValue", new BigInteger("-18446744073709551617"),
            "safeMaximum", new BigInteger("9007199254740991"),
            "safeMinimum", new BigInteger("-9007199254740991")));

        assertTrue(json.contains("\"value\":\"18446744073709551617\""));
        assertTrue(json.contains("\"negativeValue\":\"-18446744073709551617\""));
        assertTrue(json.contains("\"safeMaximum\":9007199254740991"));
        assertTrue(json.contains("\"safeMinimum\":-9007199254740991"));
    }

    @Test
    @DisplayName("成交 VO 和策略持仓 SSE 事件中的 BigDecimal 输出为字符串")
    void shouldSerializeTradeAndPerformanceEventsAsExactDecimalStrings() {
        QuantTradeVo trade = new QuantTradeVo();
        trade.setId(9007199254740993L);
        trade.setExchangeTradeId(9007199254740995L);
        trade.setExchangeOrderId(9007199254740997L);
        trade.setCommissionAsset("USDT");
        trade.setQuantity(new BigDecimal("0.00000000000000000001"));
        trade.setPrice(new BigDecimal("9007199254740993.123456789"));
        trade.setCommission(new BigDecimal("0.00000000000000000003"));
        trade.setRealizedPnl(new BigDecimal("-12345678901234567890.123456789"));

        StrategyPositionPerformanceEvent performance = StrategyPositionPerformanceEvent.builder()
            .credentialId(1L)
            .instanceId(2L)
            .positionId(3L)
            .positionCycleKey("cycle-1")
            .symbol("BTCUSDT")
            .pluginCode("kline_slope_rate")
            .direction("LONG")
            .entryPrice(new BigDecimal("9007199254740993.123456789"))
            .initialPositionQty(new BigDecimal("0.00000000000000000001"))
            .initialMargin(new BigDecimal("100.00000000"))
            .highestPriceSinceEntry(new BigDecimal("9007199254740994.123456789"))
            .lowestPriceSinceEntry(new BigDecimal("9007199254740992.123456789"))
            .maximumReturnRate(new BigDecimal("12345678901234567890.123456789"))
            .ladderMaximumReturnRate(new BigDecimal("0.00000000000000000001"))
            .updatedAt(LocalDateTime.of(2026, 12, 12, 0, 0))
            .build();

        String tradeJson = MAPPER.writeValueAsString(trade);
        String ssePayload = MAPPER.writeValueAsString(Map.of(
            "type", "POSITION_MAX_RETURN",
            "performance", performance));

        assertTrue(tradeJson.contains("\"id\":\"9007199254740993\""));
        assertTrue(tradeJson.contains("\"exchangeTradeId\":\"9007199254740995\""));
        assertTrue(tradeJson.contains("\"exchangeOrderId\":\"9007199254740997\""));
        assertTrue(tradeJson.contains("\"commissionAsset\":\"USDT\""));
        assertTrue(tradeJson.contains("\"quantity\":\"0.00000000000000000001\""));
        assertTrue(tradeJson.contains("\"price\":\"9007199254740993.123456789\""));
        assertTrue(tradeJson.contains("\"realizedPnl\":\"-12345678901234567890.123456789\""));
        assertTrue(ssePayload.contains("\"maximumReturnRate\":\"12345678901234567890.123456789\""));
        assertTrue(ssePayload.contains("\"ladderMaximumReturnRate\":\"0.00000000000000000001\""));
    }

    @Test
    @DisplayName("交易历史分页 Map 中的 DECIMAL 字段输出为十进制字符串")
    void shouldSerializeTradeCycleMapDecimalsAsExactStrings() {
        String json = MAPPER.writeValueAsString(Map.of(
            "id", "9007199254740993",
            "credentialId", "9007199254740995",
            "openingQuantity", new BigDecimal("0.00000000000000000001"),
            "openingNotional", new BigDecimal("9007199254740993.123456789"),
            "closingEquity", new BigDecimal("12345678901234567890.123456789"),
            "realizedPnl", new BigDecimal("-0.00000000000000000003")));

        assertTrue(json.contains("\"id\":\"9007199254740993\""));
        assertTrue(json.contains("\"credentialId\":\"9007199254740995\""));
        assertTrue(json.contains("\"openingQuantity\":\"0.00000000000000000001\""));
        assertTrue(json.contains("\"openingNotional\":\"9007199254740993.123456789\""));
        assertTrue(json.contains("\"closingEquity\":\"12345678901234567890.123456789\""));
        assertTrue(json.contains("\"realizedPnl\":\"-0.00000000000000000003\""));
    }

    @Test
    @DisplayName("数据库账户快照和财务事件 BigDecimal 输出为字符串")
    void shouldSerializePersistedAccountAndFinancialAmountsAsExactStrings() {
        QuantAccountSnapshotVo account = new QuantAccountSnapshotVo();
        account.setWalletBalance(new BigDecimal("9007199254740993.123456789"));
        account.setAvailableBalance(new BigDecimal("0.00000000000000000001"));
        account.setMarginBalance(new BigDecimal("1000.00000000"));
        account.setUnrealizedPnl(new BigDecimal("-0.00000000000000000003"));
        account.setRealizedPnl(new BigDecimal("12345678901234567890.123456789"));
        account.setFundingFee(new BigDecimal("-0.00000000000000000004"));

        QuantFinancialEventVo financial = new QuantFinancialEventVo();
        financial.setAmount(new BigDecimal("-12345678901234567890.123456789"));

        String accountJson = MAPPER.writeValueAsString(account);
        String financialJson = MAPPER.writeValueAsString(financial);

        assertTrue(accountJson.contains("\"walletBalance\":\"9007199254740993.123456789\""));
        assertTrue(accountJson.contains("\"availableBalance\":\"0.00000000000000000001\""));
        assertTrue(accountJson.contains("\"fundingFee\":\"-0.00000000000000000004\""));
        assertTrue(financialJson.contains("\"amount\":\"-12345678901234567890.123456789\""));
    }
}
