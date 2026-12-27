package org.dromara.quant.exchange.binance;

import com.binance.connector.client.common.ApiClient;
import com.binance.connector.client.common.ApiResponse;
import com.binance.connector.client.common.Pair;
import com.binance.connector.client.common.auth.Authentication;
import com.binance.connector.client.common.auth.BinanceAuthenticationFactory;
import com.binance.connector.client.common.auth.BinanceBaseAuthentication;
import com.binance.connector.client.common.auth.SignatureGeneratorFactory;
import com.binance.connector.client.common.configuration.ClientConfiguration;
import com.binance.connector.client.common.configuration.SignatureConfiguration;
import com.binance.connector.client.common.sign.SignatureGenerator;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.api.DerivativesTradingUsdsFuturesRestApi;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.model.*;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.crypto.CryptoException;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeMarketPort;
import org.dromara.quant.exchange.ExchangeTradingPort;
import org.dromara.quant.exchange.TradingSymbolValidator;
import org.springframework.stereotype.Component;

/**
 * Binance USDⓈ-M Futures SDK 13.x 适配器。SDK 类型只允许出现在本类。
 */
@Component
@Slf4j
public class BinanceGatewayAdapter implements ExchangeGateway {
    /**
     * Binance 服务器时间偏移刷新周期，单位毫秒。
     */
    private static final long CLOCK_OFFSET_REFRESH_MILLIS = 30_000L;
    private static final long MAX_STALE_MARKET_CLOCK_OFFSET_MILLIS = 5 * 60_000L;
    /**
     * Binance 签名请求允许的时间窗口，覆盖代理和网络抖动。
     */
    private static final long RECV_WINDOW_MILLIS = 60_000L;
    private static final long MARKET_REST_CONNECT_TIMEOUT_SECONDS = 5L;
    private static final long MARKET_REST_READ_TIMEOUT_SECONDS = 15L;
    private static final long MARKET_REST_CALL_TIMEOUT_SECONDS = 20L;
    private static final long ACCOUNT_REST_CONNECT_TIMEOUT_SECONDS = 5L;
    private static final long ACCOUNT_REST_READ_TIMEOUT_SECONDS = 15L;
    private static final long ACCOUNT_REST_CALL_TIMEOUT_SECONDS = 20L;
    private static final int ALGO_HISTORY_PAGE_SIZE = 1000;
    private static final int ALGO_HISTORY_MAX_QUERIES = 4096;
    private static final int MAX_NETWORK_RETRIES = 3;
    private static final int MIN_VALID_SYMBOL_LEVERAGE = 1;
    private static final int MAX_VALID_SYMBOL_LEVERAGE = 125;
    private static final long NETWORK_RETRY_BASE_DELAY_MILLIS = 500L;
    private static final long NETWORK_RETRY_JITTER_MILLIS = 250L;
    /**
     * 量化模块配置。
     */
    private final QuantProperties properties;
    private final okhttp3.ConnectionPool restPool = new okhttp3.ConnectionPool();
    private final okhttp3.Dispatcher restDispatcher = new okhttp3.Dispatcher();
    /**
     * Binance 服务器时间偏移缓存。
     */
    private final Map<String, ClockOffset> clockOffsets = new ConcurrentHashMap<>();
    /**
     * 仅在当前线程执行服务端时间同步请求时记录真正进入 HTTP 链路的时间点。
     * 该时间点在 REST 调度器放行后记录，避免把本地排队耗时计入网络往返时间。
     */
    private final ThreadLocal<ClockSyncTiming> clockSyncTiming = new ThreadLocal<>();
    /**
     * 当前线程正在执行的精确条件单查询诊断上下文，仅统计该查询触发的 REST 请求。
     */
    private static final ThreadLocal<QueryProtectionTiming> protectionQueryTiming = new ThreadLocal<>();
    /**
     * 同一环境只允许一个服务器时间刷新，其他线程复用结果。
     */
    private final Map<String, Object> clockOffsetRefreshLocks = new ConcurrentHashMap<>();
    private final Map<String, Long> clockOffsetWarningTimes = new ConcurrentHashMap<>();
    private final Map<String, java.util.concurrent.atomic.AtomicBoolean> clockOffsetRefreshInFlight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ProtectionQueryKey, java.util.concurrent.CompletableFuture<ProtectionOrderSnapshot>> protectionQueries =
        new ConcurrentHashMap<>();
    private final Map<String, Long> clockOffsetRefreshAttempts = new ConcurrentHashMap<>();
    private final java.util.concurrent.ExecutorService clockOffsetRefreshExecutor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    private final TradingRuleCache liveTradingRules = new TradingRuleCache();
    private final TradingRuleCache testnetTradingRules = new TradingRuleCache();
    /**
     * 进程内共享的 REST 请求节流时间点，避免同一出口 IP 触发 Binance 权重限制。
     */
    private final java.util.concurrent.ConcurrentHashMap<AccountQueryKey, java.util.concurrent.CompletableFuture<AccountSnapshot>> accountQueries =
        new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * 同一凭证、同一交易对的活动订单查询只允许一个 REST 请求在途；完成后立即移除，不缓存订单快照。
     */
    private final java.util.concurrent.ConcurrentHashMap<OpenOrdersQueryKey, java.util.concurrent.CompletableFuture<List<OrderSnapshot>>> openOrdersQueries =
        new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * 同一凭证、同一交易对的持仓核验只允许一个 REST 请求在途；完成后立即移除，不缓存持仓快照。
     */
    private final java.util.concurrent.ConcurrentHashMap<PositionQueryKey, java.util.concurrent.CompletableFuture<List<PositionSnapshot>>> positionQueries =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final RestRequestScheduler restScheduler = new RestRequestScheduler(50);
    /**
     * Binance 事件解析使用的 JSON 工具。
     */
    private final Gson gson = new Gson();
    private final java.util.concurrent.atomic.AtomicReference<String> currentWebsocketTransport = new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.Set<StreamHandle> activeWebsocketStreams = ConcurrentHashMap.newKeySet();
    /**
     * 创建 BinanceGatewayAdapter 实例并初始化其依赖。
     */
    public BinanceGatewayAdapter(QuantProperties properties) {
        this.properties = properties;
        currentWebsocketTransport.set(validateWebsocketTransport(properties.getBinance().getWebsocketTransport()));
    }

    /**
     * 从 Binance 返回对象中安全读取字符串。
     */
    private static String string(Object bean, String getter) {
        try {
            Object value = bean.getClass().getMethod(getter).invoke(bean);
            return value == null ? null : String.valueOf(value);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static Boolean nullableBoolean(Object bean, String getter) {
        String value = string(bean, getter);
        return value == null || value.isBlank() ? null : Boolean.valueOf(value);
    }

    /**
     * Normalize status-token casing and whitespace at the Binance boundary.
     * Unknown values remain unknown to the protection lifecycle and fail closed.
     */
    static String normalizeAlgoStatus(String status) {
        return status == null || status.isBlank() ? status : status.trim().toUpperCase(Locale.ROOT);
    }

    static BigDecimal protectionExecutedQuantity(String status, BigDecimal actualQuantity) {
        if (actualQuantity != null) {
            return actualQuantity;
        }
        return status != null && Set.of("CANCELED", "EXPIRED", "REJECTED").contains(normalizeAlgoStatus(status)) ? BigDecimal.ZERO : null;
    }

    /**
     * 从 Binance 返回对象中安全读取数值。
     */
    private static Long number(Object bean, String getter) {
        String value = string(bean, getter);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Long tradeId(Object bean) {
        String value = string(bean, "getTradeId");
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            long tradeId = Long.parseLong(value);
            if (tradeId <= 0) {
                throw new IllegalStateException("Binance income response contains a non-positive tradeId");
            }
            return tradeId;
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("Binance income response contains an invalid tradeId", ex);
        }
    }

    /**
     * 按主参数名、兼容别名和默认值读取 BigDecimal 参数。
     */
    private static BigDecimal decimal(String value) {
        return value == null || value.isBlank() ? BigDecimal.ZERO : new BigDecimal(value);
    }

    private static BigDecimal decimalNullable(String value) {
        return value == null || value.isBlank() ? null : new BigDecimal(value);
    }

    /**
     * 把交易所时间戳转换为 Instant。
     */
    private static Instant instant(Long value) {
        return value == null ? Instant.EPOCH : Instant.ofEpochMilli(value);
    }

    static Instant instantNullable(Long value) {
        return value == null ? null : Instant.ofEpochMilli(value);
    }

    static Instant instantPositiveNullable(Long value) {
        return value == null || value <= 0 ? null : Instant.ofEpochMilli(value);
    }

    /**
     * 读取必需数据，不满足条件时抛出异常。
     */
    private static void requireCredential(Credential credential) {
        if (credential == null || credential.apiKey() == null || credential.secretKey() == null || credential.apiKey().isBlank() || credential.secretKey().isBlank()) {
            throw new IllegalArgumentException("认证交易请求缺少有效凭证");
        }
    }

    /**
     * 私有账户交易能力校验。canWithdraw 表示合约账户资金转出能力，不能用于判断 API Key 提现权限。
     * 兼容字段 withdrawalDisabled 只记录 canWithdraw 是否明确为 false，不作为凭证或交易准入条件。
     */
    static ConnectivityResult tradingPermissions(Boolean canTrade, Boolean canWithdraw) {
        boolean tradeAllowed = Boolean.TRUE.equals(canTrade);
        boolean withdrawalDisabled = Boolean.FALSE.equals(canWithdraw);
        if (!tradeAllowed) {
            return new ConnectivityResult(false, "账户没有 Futures Trade 权限，accountConfig.canTrade=" + (canTrade == null ? "未提供" : canTrade), false, withdrawalDisabled, Instant.now());
        }
        return new ConnectivityResult(true, "OK", true, withdrawalDisabled, Instant.now());
    }

    private static BigDecimal jsonDecimal(JsonObject data, String field) {
        if (!data.has(field) || data.get(field).isJsonNull()) {
            throw new IllegalStateException("Binance 公开行情缺少字段: " + field);
        }
        return decimal(data.get(field).getAsString());
    }

    private static String validateWebsocketTransport(String input) {
        String value = input == null ? "" : input.trim().toUpperCase(Locale.ROOT);
        if (!"RAW_OKHTTP".equals(value) && !"BINANCE_SDK".equals(value)) {
            throw new IllegalArgumentException("WebSocket 传输方式必须为 RAW_OKHTTP 或 BINANCE_SDK");
        }
        return value;
    }

    /**
     * 设置交易对保证金模式。
     */
    private static com.binance.connector.client.common.ApiException apiError(RuntimeException ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof com.binance.connector.client.common.ApiException error) {
                return error;
            }
            current = current.getCause();
        }
        return null;
    }

    private static Integer errorCode(com.binance.connector.client.common.ApiException error) {
        try {
            return com.google.gson.JsonParser.parseString(error.getResponseBody()).getAsJsonObject().get("code").getAsInt();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    static boolean isInvalidSymbolError(RuntimeException ex) {
        var error = apiError(ex);
        return error != null && Integer.valueOf(-1121).equals(errorCode(error));
    }

    /**
     * 将 SDK 异常映射为带阶段信息的安全错误，不输出认证数据。
     */
    private static String rootCauseType(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getClass().getName();
    }

    private RuntimeException requestFailure(String stage, RuntimeException ex) {
        if (ex instanceof org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException deferred) {
            return deferred;
        }
        if (ex instanceof ExchangeRequestException safe) {
            return safe;
        }
        var error = apiError(ex);
        String message = ex.getClass().getSimpleName();
        if (error != null) {
            try {
                message = com.google.gson.JsonParser.parseString(error.getResponseBody()).getAsJsonObject().get("msg").getAsString();
            } catch (RuntimeException ignored) {
            }
        }
        // 不附带原始异常，避免 SDK 的 URL、签名和请求头进入日志。
        if (error != null && (error.getCode() == 418 || error.getCode() == 429)) {
            long retryAfterMillis = retryAfterMillis(error);
            if (error.getCode() == 418 && retryAfterMillis < 0L) {
                // Binance did not provide a parseable ban expiry. Do not guess that the ban
                // expires after 60 seconds: require an operator-controlled process restart.
                restScheduler.blockUntilManualReset();
                log.error("Binance REST HTTP 418 响应缺少可信的过期时间；REST 将保持关闭，直到运维人员重启。stage={}", stage);
                return new ExchangeMarketPort.RateLimitException(stage, error.getCode(), errorCode(error), message, 86_400_000L);
            }
            restScheduler.deferFor(retryAfterMillis);
            return new ExchangeMarketPort.RateLimitException(stage, error.getCode(), errorCode(error), message, retryAfterMillis);
        }
        return new ExchangeRequestException(stage, error == null ? null : error.getCode(), error == null ? null : errorCode(error), message,
            ex.getClass().getName(), rootCauseType(ex));
    }

    private static long retryAfterMillis(com.binance.connector.client.common.ApiException error) {
        String retryAfter = null;
        if (error.getResponseHeaders() != null) {
            for (var header : error.getResponseHeaders().entrySet()) {
                if ("retry-after".equalsIgnoreCase(header.getKey()) && header.getValue() != null && !header.getValue().isEmpty()) {
                    retryAfter = header.getValue().getFirst();
                    break;
                }
            }
        }
        return retryAfterMillis(error.getCode(), retryAfter, error.getResponseBody());
    }

    private static long retryAfterMillis(int statusCode, String retryAfter, String body) {
        if (retryAfter != null && !retryAfter.isBlank()) {
            String value = retryAfter.trim();
            try {
                return Math.max(1L, Math.multiplyExact(Long.parseLong(value), 1_000L));
            } catch (RuntimeException ignored) {
                try {
                    return Math.max(1L, java.time.Duration.between(java.time.Instant.now(), java.time.ZonedDateTime.parse(value,
                        java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toMillis());
                } catch (RuntimeException ignoredDate) {
                    // Fall through to Binance's ban-until timestamp.
                }
            }
        }
        if (body != null) {
            java.util.regex.Matcher bannedUntil = java.util.regex.Pattern.compile("(?i)banned until\\s+(\\d+)").matcher(body);
            if (bannedUntil.find()) {
                try {
                    return Math.max(1L, Long.parseLong(bannedUntil.group(1)) - System.currentTimeMillis());
                } catch (NumberFormatException ignored) {
                    // An unparseable expiry is not safe to treat as a short ban.
                }
            }
        }
        // Do not guess an expiry for HTTP 418: Binance IP bans can outlast a short fallback
        // and may escalate. A negative sentinel triggers a process-local manual-reset latch.
        if (statusCode == 418) {
            return -1L;
        }
        // A 429 without a usable Retry-After header still represents a rate-limit response.
        return 60_000L;
    }

    /**
     * Package-private for SDK DTO/hedge-row contract tests.
     */
    static SymbolTradingSettings parseSymbolTradingSettings(String expectedSymbol, java.util.List<?> rows) {
        if (rows == null || rows.isEmpty()) {
            throw new SymbolTradingSettingsException("Binance 未返回有效交易对配置");
        }
        String actualMode = null;
        Integer actualLeverage = null;
        for (var row : rows) {
            String actualSymbol = string(row, "getSymbol");
            if (!expectedSymbol.equalsIgnoreCase(actualSymbol)) {
                throw new SymbolTradingSettingsException("Binance 配置回查返回了不匹配的交易对");
            }
            // /fapi/v1/symbolConfig 的正式字段是 marginType。优先读取该字段，
            // 仅在旧版/兼容 DTO 未暴露该字段时才回退到 isolated。
            String rawMarginType = string(row, "getMarginType");
            String mode;
            if (rawMarginType != null && !rawMarginType.isBlank()) {
                if ("ISOLATED".equalsIgnoreCase(rawMarginType)) {
                    mode = "ISOLATED";
                } else if ("CROSS".equalsIgnoreCase(rawMarginType) || "CROSSED".equalsIgnoreCase(rawMarginType)) {
                    mode = "CROSSED";
                } else {
                    throw new SymbolTradingSettingsException(
                        "Binance 返回了不支持的保证金模式: symbol=" + expectedSymbol + ", marginType=" + rawMarginType);
                }
            } else {
                String isolated = string(row, "getIsolated");
                if ("true".equalsIgnoreCase(isolated)) {
                    mode = "ISOLATED";
                } else if ("false".equalsIgnoreCase(isolated)) {
                    mode = "CROSSED";
                } else {
                    mode = null;
                }
            }
            String rawLeverage = string(row, "getLeverage");
            if (mode == null || rawLeverage == null) {
                throw new SymbolTradingSettingsException("Binance 配置回查缺少保证金模式或杠杆");
            }
            int leverage;
            try {
                leverage = Integer.parseInt(rawLeverage);
            } catch (NumberFormatException ex) {
                throw new SymbolTradingSettingsException("Binance 返回的杠杆值无效");
            }
            // 保留 0 作为未初始化事实；交易准备层只能在无持仓时按策略目标设置并回查。
            if (leverage != 0 && (leverage < MIN_VALID_SYMBOL_LEVERAGE || leverage > MAX_VALID_SYMBOL_LEVERAGE)) {
                throw new SymbolTradingSettingsException(
                    "Binance 返回的杠杆值超出有效范围: symbol=" + expectedSymbol
                        + ", validLeverageRange=[" + MIN_VALID_SYMBOL_LEVERAGE + "," + MAX_VALID_SYMBOL_LEVERAGE + "]"
                        + ", currentLeverage=" + leverage);
            }
            if (actualMode != null && (!actualMode.equals(mode) || actualLeverage != leverage)) {
                throw new SymbolTradingSettingsException(
                    "Binance 返回的交易对配置行不一致: symbol=" + expectedSymbol
                        + ", firstMarginMode=" + actualMode + ", firstLeverage=" + actualLeverage
                        + ", currentMarginMode=" + mode + ", currentLeverage=" + leverage);
            }
            actualMode = mode;
            actualLeverage = leverage;
        }
        return new SymbolTradingSettings(expectedSymbol, actualMode, actualLeverage);
    }

    private void requireOrderDeadline(OrderRequest request) {
        if (request.validUntil() == null) {
            return;
        }
        String runMode = request.credential() == null ? "UNKNOWN" : request.credential().runMode();
        long exchangeOffsetMillis = request.credential() == null ? 0L : exchangeTimeOffsetMillis(runMode);
        Instant localNow = Instant.now();
        Instant exchangeNow = localNow.plusMillis(exchangeOffsetMillis);
        if (isOrderDeadlineExpired(request.validUntil(), localNow, exchangeOffsetMillis)) {
            log.warn("开仓信号过期，拒绝发送订单 runMode={} symbol={} localNow={} exchangeNow={} exchangeOffsetMillis={} signalDeadline={} remainingSignalMillis={}", runMode,
                request.symbol(), localNow, exchangeNow, exchangeOffsetMillis, request.validUntil(), java.time.Duration.between(exchangeNow, request.validUntil()).toMillis());
            throw new OrderNotSentException("开仓信号在交易请求准备期间过期，订单未发送，等待新的行情");
        }
    }

    static boolean isOrderDeadlineExpired(Instant validUntil, Instant localNow, long exchangeOffsetMillis) {
        return validUntil != null && !localNow.plusMillis(exchangeOffsetMillis).isBefore(validUntil);
    }

    static boolean hedgePositionSide(String positionSide) {
        return "LONG".equalsIgnoreCase(positionSide) || "SHORT".equalsIgnoreCase(positionSide);
    }

    /**
     * Mirrors the request-body classification used by the official SDK's HTTP
     * transport without depending on OkHttp's non-public internal classes.
     * Keep this rule aligned with connector updates to prevent signature drift.
     */
    static boolean requiresRequestBody(String method) {
        if (method == null) {
            return false;
        }
        return switch (method.toUpperCase(java.util.Locale.ROOT)) {
            case "POST", "PUT", "PATCH", "PROPPATCH", "REPORT" -> true;
            default -> false;
        };
    }

    /**
     * 验证交易所连通性。
     */
    @Override
    public ConnectivityResult testConnectivity() {
        try {
            api(null).testConnectivity();
            return new ConnectivityResult(true, "Binance 网络连接正常");
        } catch (RuntimeException ex) {
            return new ConnectivityResult(false, "Binance 网络连接失败");
        }
    }

    /**
     * 校验交易凭证与权限。
     */
    @Override
    public ConnectivityResult validateCredential(Credential credential) {
        try {
            if (credential == null) {
                return new ConnectivityResult(false, "缺少账户凭证");
            }
            ApiResponse<AccountInformationV3Response> account = signedRead(credential, RestRequestScheduler.Kind.ACCOUNT,
                client -> client.accountInformationV3(RECV_WINDOW_MILLIS));
            ApiResponse<FuturesAccountConfigurationResponse> configuration = signedRead(credential, RestRequestScheduler.Kind.ACCOUNT,
                client -> client.futuresAccountConfiguration(RECV_WINDOW_MILLIS));
            if (account.getData() == null || configuration.getData() == null) {
                return new ConnectivityResult(false, "Binance 凭证校验无响应");
            }
            Boolean canTrade = configuration.getData().getCanTrade();
            Boolean canWithdraw = configuration.getData().getCanWithdraw();
            var result = tradingPermissions(canTrade, canWithdraw);
            if (!"TESTNET".equalsIgnoreCase(credential.runMode()) || result.success()) {
                return result;
            }
            String evidence;
            try {
                var legacy = signedRead(credential, RestRequestScheduler.Kind.ACCOUNT,
                    client -> client.accountInformationV2(RECV_WINDOW_MILLIS).getData());
                Boolean legacyTrade = legacy == null ? null : legacy.getCanTrade();
                if (canTrade == null && Boolean.TRUE.equals(legacyTrade)) {
                    return tradingPermissions(true, canWithdraw);
                }
                evidence = legacyTrade == null ? "未提供" : legacyTrade.toString();
                if (Boolean.TRUE.equals(legacyTrade)) {
                    evidence += "，两个接口结果不一致";
                }
            } catch (RuntimeException unavailable) {
                evidence = "未取得";
            }
            return new ConnectivityResult(false, result.message() + "，account V2.canTrade=" + evidence,
                false, result.withdrawalDisabled(), Instant.now());
        } catch (RuntimeException ex) {
            return new ConnectivityResult(false, "Binance 连接失败");
        }
    }

    /**
     * 查询交易所交易规则和交易对元数据。
     */
    @Override
    public ExchangeInfo queryExchangeInfo() {
        return queryExchangeInfo(null);
    }

    /**
     * 查询交易对的精度、过滤器和下单规则。
     */
    @Override
    public SymbolRule queryTradingRule(Credential credential, String symbol) {
        return queryTradingRule(credential, symbol, RestRequestScheduler.Kind.BACKGROUND);
    }

    @Override
    public SymbolRule queryTradingRuleForProtection(Credential credential, String symbol) {
        return queryTradingRule(credential, symbol, RestRequestScheduler.Kind.PROTECTION_VERIFY);
    }

    private SymbolRule queryTradingRule(Credential credential, String symbol, RestRequestScheduler.Kind requestKind) {
        String environment = credential != null && "TESTNET".equalsIgnoreCase(credential.runMode()) ? "TESTNET" : "LIVE";
        return tradingRuleCache(environment).get(environment, symbol, () -> queryExchangeInfo(credential, requestKind));
    }

    private TradingRuleCache tradingRuleCache(String environment) {
        return "TESTNET".equalsIgnoreCase(environment) ? testnetTradingRules : liveTradingRules;
    }

    private ExchangeInfo queryExchangeInfo(Credential credential) {
        return queryExchangeInfo(credential, RestRequestScheduler.Kind.BACKGROUND);
    }

    private ExchangeInfo queryExchangeInfo(Credential credential, RestRequestScheduler.Kind requestKind) {
        try {
            String runMode = credential == null ? "LIVE" : credential.runMode();
            ApiResponse<ExchangeInformationResponse> response = executeWithNetworkRetries(
                () -> api(credential, requestKind).exchangeInformation(), requestKind, runMode);
            List<SymbolRule> rules = new ArrayList<>();
            for (ExchangeInformationResponseSymbolsInner symbol : response.getData().getSymbols()) {
                if (!"TRADING".equals(symbol.getStatus())) {
                    continue;
                }
                BigDecimal priceTick = BigDecimal.ZERO;
                BigDecimal minPrice = BigDecimal.ZERO;
                BigDecimal maxPrice = BigDecimal.ZERO;
                boolean hasPriceFilter = false;
                BigDecimal step = BigDecimal.ZERO;
                boolean hasLotSizeFilter = false;
                BigDecimal minQuantity = BigDecimal.ZERO;
                BigDecimal marketStep = BigDecimal.ZERO;
                BigDecimal marketMinQuantity = BigDecimal.ZERO;
                BigDecimal maxQuantity = BigDecimal.ZERO;
                BigDecimal marketMaxQuantity = BigDecimal.ZERO;
                BigDecimal minNotional = BigDecimal.ZERO;
                if (symbol.getFilters() == null) {
                    continue;
                }
                for (var filter : symbol.getFilters()) {
                    if ("PRICE_FILTER".equals(filter.getFilterType())) {
                        hasPriceFilter = true;
                        priceTick = decimal(filter.getTickSize());
                        minPrice = decimal(filter.getMinPrice());
                        maxPrice = decimal(filter.getMaxPrice());
                    }
                    if ("LOT_SIZE".equals(filter.getFilterType())) {
                        hasLotSizeFilter = true;
                        step = decimal(filter.getStepSize());
                        minQuantity = decimal(filter.getMinQty());
                        maxQuantity = decimal(filter.getMaxQty());
                    }
                    if ("MARKET_LOT_SIZE".equals(filter.getFilterType())) {
                        marketStep = decimal(filter.getStepSize());
                        marketMinQuantity = decimal(filter.getMinQty());
                        marketMaxQuantity = decimal(filter.getMaxQty());
                    }
                    if ("MIN_NOTIONAL".equals(filter.getFilterType()) || "NOTIONAL".equals(filter.getFilterType())) {
                        minNotional = decimal(filter.getNotional());
                    }
                }
                if (!hasPriceFilter || !hasLotSizeFilter || priceTick.signum() < 0 || minPrice.signum() < 0
                    || maxPrice.signum() < 0 || step.signum() < 0 || minQuantity.signum() < 0
                    || maxQuantity.signum() < 0 || marketStep.signum() < 0 || marketMinQuantity.signum() < 0
                    || marketMaxQuantity.signum() < 0 || minNotional.signum() <= 0) {
                    continue;
                }
                rules.add(new SymbolRule(symbol.getSymbol(), symbol.getQuoteAsset(), symbol.getPricePrecision().intValue(), symbol.getQuantityPrecision().intValue(),
                    priceTick, step, marketStep, maxQuantity, marketMaxQuantity, minNotional, symbol.getStatus(),
                    minPrice, maxPrice, minQuantity, marketMinQuantity));
            }
            return new ExchangeInfo(rules);
        } catch (RuntimeException ex) {
            throw requestFailure("QUERY_TRADING_RULES", ex);
        }
    }

    /**
     * 查询历史 K 线。
     */
    @Override
    public List<Kline> queryKlines(String symbol, String interval, int limit) {
        return queryKlinesFrom(symbol, interval, null, limit);
    }

    /**
     * 从开盘时间补取 LIVE 环境的历史 K 线。
     */
    @Override
    public List<Kline> queryKlinesFrom(String symbol, String interval, Instant from, int limit) {
        return queryKlinesFrom("LIVE", symbol, interval, from, limit);
    }

    /**
     * 按指定交易环境补取历史 K 线，不跨环境回退。
     */
    @Override
    public List<Kline> queryKlinesFrom(String runMode, String symbol, String interval, Instant from, int limit) {
        try {
            var sdkInterval = Interval.fromValue(interval);
            // A response crossing a candle boundary cannot prove its last row was final when sampled.
            long exchangeFloorBeforeRead = marketClockFloorBeforeRead(runMode);
            ApiResponse<KlineCandlestickDataResponse> response = marketApi(runMode).klineCandlestickData(symbol.trim(), sdkInterval,
                from == null ? null : from.toEpochMilli(), null, (long) Math.min(1000, limit));
            var rows = response.getData();
            List<Kline> result = new ArrayList<>(rows.size());
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.get(i);
                Instant openTime = Instant.ofEpochMilli(Long.parseLong(row.get(0)));
                Instant closeTime = Instant.ofEpochMilli(Long.parseLong(row.get(6)));
                boolean successor = i + 1 < rows.size() && Long.parseLong(rows.get(i + 1).get(0)) > closeTime.toEpochMilli();
                result.add(new Kline(openTime, closeTime, decimal(row.get(1)), decimal(row.get(2)), decimal(row.get(3)), decimal(row.get(4)), decimal(row.get(5)),
                    successor || closeTime.toEpochMilli() < exchangeFloorBeforeRead));
            }
            return result;
        } catch (RuntimeException ex) {
            if (isInvalidSymbolError(ex)) {
                throw new ExchangeMarketPort.UnsupportedMarketSymbolException(runMode, symbol.trim().toUpperCase(Locale.ROOT));
            }
            throw requestFailure("QUERY_KLINES", ex);
        }
    }

    /**
     * 按聚合成交 ID 补取 LIVE 环境的行情事件。
     */
    @Override
    public List<MarketEvent> queryAggregateTradesFrom(String symbol, String interval, long fromId, int limit) {
        return queryAggregateTradesFrom("LIVE", symbol, interval, fromId, limit);
    }

    /** Validate proxy before switching any active LIVE streams. */

    /**
     * 在指定环境按成交 ID 补偿历史行情缺口。
     */
    @Override
    public List<MarketEvent> queryAggregateTradesFrom(String runMode, String symbol, String interval, long fromId, int limit) {
        try {
            var data = marketApi(runMode).compressedAggregateTradesList(symbol, fromId, null, null, (long) Math.min(1000, limit)).getData();
            if (data == null) {
                return List.of();
            }
            return data.stream().map(item -> new MarketEvent("TRADE", symbol, interval, decimal(item.getpLowerCase()), null, instant(item.getT()), item.getaLowerCase(),
                Instant.now(), true)).toList();
        } catch (RuntimeException ex) {
            if (isInvalidSymbolError(ex)) {
                throw new ExchangeMarketPort.UnsupportedMarketSymbolException(runMode, symbol.trim().toUpperCase(Locale.ROOT));
            }
            throw requestFailure("QUERY_AGGREGATE_TRADES", ex);
        }
    }

    /**
     * 查询交易对最新价格。
     */
    @Override
    public PriceSnapshot queryPrice(String symbol) {
        return queryPrice("LIVE", symbol);
    }

    /**
     * 查询指定环境的最新标记价格，并返回带来源时间的快照。
     */
    @Override
    public PriceSnapshot queryPrice(String runMode, String symbol) {
        try {
            String normalizedSymbol = symbol.trim();
            JsonObject trade = publicJson(runMode, "/fapi/v2/ticker/price", normalizedSymbol);
            JsonObject mark = publicJson(runMode, "/fapi/v1/premiumIndex", normalizedSymbol);
            return new PriceSnapshot(normalizedSymbol, jsonDecimal(trade, "price"), jsonDecimal(mark, "markPrice"), Instant.now());
        } catch (RuntimeException ex) {
            throw new IllegalStateException("查询 Binance 实时价格失败", ex);
        }
    }

    /**
     * 行情流断开时的本地保护兜底只使用成交价，避免为标记价增加第二次 REST 请求。
     */
    @Override
    public PriceSnapshot queryLastTradePrice(String runMode, String symbol) {
        try {
            String normalizedSymbol = symbol.trim();
            JsonObject trade = publicJson(runMode, "/fapi/v2/ticker/price", normalizedSymbol);
            Instant observedAt = trade.has("time") && !trade.get("time").isJsonNull()
                ? Instant.ofEpochMilli(trade.get("time").getAsLong())
                : Instant.now().plusMillis(exchangeTimeOffsetMillis(runMode));
            return new PriceSnapshot(normalizedSymbol, jsonDecimal(trade, "price"), null, observedAt);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("查询 Binance 最新成交价失败", ex);
        }
    }

    @Override
    public PriceSnapshot queryMarkPriceForProtection(String runMode, String symbol) {
        String expected = symbol.trim();
        JsonObject mark = publicJson(runMode, "/fapi/v1/premiumIndex", expected);
        if (!mark.has("symbol") || !expected.equalsIgnoreCase(mark.get("symbol").getAsString())
            || !mark.has("time") || mark.get("time").isJsonNull() || mark.get("time").getAsLong() <= 0) {
            throw new IllegalStateException("Binance 标记价格缺少匹配交易对或交易所时间");
        }
        return new PriceSnapshot(expected, null, jsonDecimal(mark, "markPrice"),
            Instant.ofEpochMilli(mark.get("time").getAsLong()));
    }

    /**
     * SDK 12.1.1 的 ticker/mark oneOf 解码会返回 actualInstance=null；保留 SDK 的请求、代理和超时配置，按原始 JSON 读取。
     */
    private JsonObject publicJson(String runMode, String path, String symbol) {
        ClientConfiguration config = restConfiguration(marketBaseUrl(runMode));
        ApiClient client = new ApiClient(config);
        List<Pair> query = new ArrayList<>(client.parameterToPair("symbol", symbol));
        okhttp3.Call call = client.buildCall(null, path, "GET", query, new ArrayList<>(), null, new HashMap<>(Map.of("Accept", "application/json")), new HashMap<>(),
            new HashMap<>(), new HashSet<>());
        ApiResponse<JsonObject> response = client.execute(call, JsonObject.class);
        JsonObject data = response.getData();
        if (data == null) {
            throw new IllegalStateException("Binance 公开行情响应为空: " + path);
        }
        return data;
    }

    /**
     * 订阅交易所公开行情流。
     */
    @Override
    public MarketStreamSession subscribeMarket(String symbol, String interval, Consumer<MarketEvent> listener) {
        return subscribeMarket("LIVE", symbol, interval, listener);
    }

    /**
     * 订阅指定环境的公开行情，并封装 SDK 流生命周期。
     */
    @Override
    public MarketStreamSession subscribeMarket(String runMode, String symbol, String interval, Consumer<MarketEvent> listener) {
        String normalized = symbol.trim().toUpperCase(Locale.ROOT);
        String streamSymbol = normalized.toLowerCase(Locale.ROOT);
        String base = "TESTNET".equalsIgnoreCase(runMode) ? properties.getBinance().getTestnetMarketStreamUrl() : properties.getBinance().getMarketStreamUrl();
        Consumer<String> events = text -> {
            MarketEvent event = parseMarketEvent(text, normalized, interval);
            if (event != null) {
                listener.accept(event);
            }
        };
        Runnable disconnected = () -> listener.accept(new MarketEvent("DISCONNECTED", normalized, interval, null, null, Instant.now()));
        if (sdkStreamsEnabled()) {
            requireSdkStreamsCanConnect();
            try {
                BinanceSdkStreamTransport sdk = BinanceSdkStreamTransport.market(base, streamSymbol, interval, events, disconnected,
                    properties.getBinance().getSdkStreamBacklogLimit(), properties.getProxy());
                StreamHandle managed = trackWebsocket(sdk::close, disconnected);
                return new MarketStreamSession(managed::close);
            } catch (RuntimeException sdkFailure) {
                // A broken SDK/Jetty listener must not trap every market stream in an endless retry loop.
                // Downgrade this node to the independently implemented OkHttp transport and let hubs replay.
                fallbackToRawWebsocketTransport(sdkFailure);
            }
        }
        String url = base + "?streams=" + streamSymbol + "@aggTrade/" + streamSymbol + "@markPrice@1s/" + streamSymbol + "@kline_" + interval;
        SocketConnection socket = new SocketConnection(url, events, disconnected);
        StreamHandle managed = trackWebsocket(socket::close, disconnected);
        return new MarketStreamSession(managed::close);
    }

    /**
     * New subscriptions use this transport; existing subscriptions change only after safe reconnect.
     */
    boolean sdkStreamsEnabled() {
        return "BINANCE_SDK".equals(currentWebsocketTransport.get());
    }

    /**
     * 启动 SDK WebSocket 前检查代理和网络配置是否满足连接条件。
     */
    private void requireSdkStreamsCanConnect() {
        QuantProperties.Proxy proxy = properties.getProxy();
        if (proxy == null) {
            return;
        }
        boolean hasHost = proxy.getHost() != null && !proxy.getHost().isBlank();
        if (hasHost && (proxy.getPort() == null || proxy.getPort() < 1 || proxy.getPort() > 65535)) {
            throw new IllegalArgumentException("Binance SDK Streams HTTP 代理端口无效");
        }
        if (!hasHost && proxy.getPort() != null) {
            throw new IllegalArgumentException("Binance SDK Streams HTTP 代理主机缺失");
        }
    }

    /**
     * Node-local current mode; cluster deployments must switch every trading node.
     */
    public String websocketTransport() {
        return currentWebsocketTransport.get();
    }

    /**
     * Atomically choose the transport for future subscriptions and force old sessions to reconnect.
     * The market and account stream hubs receive DISCONNECTED and perform existing recovery/replay.
     * This is NOT a zero-gap migration; operators must verify LIVE protections and user-data health.
     *
     * @return number of sessions instructed to reconnect
     */
    public synchronized int switchWebsocketTransport(String target) {
        String normalized = validateWebsocketTransport(target);
        // Reject an unsupported SDK/proxy combination BEFORE switching the node
        // transport or notifying existing sockets. Otherwise all LIVE market and
        // private streams disconnect and enter a permanent reconnect failure loop.
        if ("BINANCE_SDK".equals(normalized)) {
            requireSdkStreamsCanConnect();
        }
        if (normalized.equals(currentWebsocketTransport.get())) {
            return 0;
        }
        currentWebsocketTransport.set(normalized);
        int count = 0;
        for (StreamHandle stream : java.util.List.copyOf(activeWebsocketStreams)) {
            stream.reconnect();
            count++;
        }
        log.warn("本节点的 Binance WebSocket 传输方式已切换为 {}，正在重连 {} 条行情流", normalized, count);
        return count;
    }

    /**
     * Fail over new stream connections after an SDK connection/bootstrap failure.
     * Existing sessions keep running and migrate on their next natural reconnect; a single
     * failed subscription must not disconnect every healthy market and private stream.
     * MarketStreamHub still owns freshness checks and REST replay.
     */
    private synchronized void fallbackToRawWebsocketTransport(RuntimeException cause) {
        if (!"BINANCE_SDK".equals(currentWebsocketTransport.get())) {
            return;
        }
        currentWebsocketTransport.set("RAW_OKHTTP");
        var error = apiError(cause);
        log.error("Binance SDK WebSocket 初始化失败；新建连接已切换为 RAW_OKHTTP，现有 {} 条连接保持当前会话并在自然重连时迁移；errorType={} httpStatus={} binanceCode={}",
            activeWebsocketStreams.size(), cause.getClass().getSimpleName(), error == null ? null : error.getCode(),
            error == null ? null : errorCode(error));
    }

    private StreamHandle trackWebsocket(Runnable close, Runnable notifyDisconnected) {
        StreamHandle handle = new StreamHandle(close, notifyDisconnected);
        activeWebsocketStreams.add(handle);
        return handle;
    }

    /**
     * Original protocol transport: deterministic fail/replay path when SDK stream backlog is unsuitable.
     */
    private MarketEvent parseMarketEvent(String text, String symbol, String interval) {
        JsonObject root = gson.fromJson(text, JsonObject.class);
        JsonObject data = root.has("data") ? root.getAsJsonObject("data") : root;
        if (!data.has("e")) {
            return null;
        }
        if (!data.has("s") || !symbol.equalsIgnoreCase(data.get("s").getAsString())) {
            throw new IllegalStateException("Binance行情交易对与订阅不一致");
        }
        Instant time = Instant.ofEpochMilli(data.get("E").getAsLong());
        return switch (data.get("e").getAsString()) {
            case "aggTrade" -> new MarketEvent("TRADE", symbol, interval, data.get("p").getAsBigDecimal(), null, time, data.get("a").getAsLong(), Instant.now(), false);
            case "markPriceUpdate" -> new MarketEvent("MARK", symbol, interval, data.get("p").getAsBigDecimal(), null, time);
            case "kline" -> {
                JsonObject k = data.getAsJsonObject("k");
                if (!interval.equals(k.get("i").getAsString()) || !symbol.equalsIgnoreCase(k.get("s").getAsString())) {
                    throw new IllegalStateException("Binance K线交易对或周期与订阅不一致");
                }
                Kline candle = new Kline(Instant.ofEpochMilli(k.get("t").getAsLong()), Instant.ofEpochMilli(k.get("T").getAsLong()), k.get("o").getAsBigDecimal(),
                    k.get("h").getAsBigDecimal(), k.get("l").getAsBigDecimal(), k.get("c").getAsBigDecimal(), k.get("v").getAsBigDecimal(), k.get("x").getAsBoolean());
                yield new MarketEvent("KLINE", symbol, interval, null, candle, time);
            }
            default -> null;
        };
    }

    /**
     * 查询交易账户资产信息。
     */
    @Override
    public AccountSnapshot queryAccount(Credential credential) {
        return queryAccountShared(credential, RestRequestScheduler.Kind.ACCOUNT);
    }

    /**
     * 直接从交易所刷新账户余额与持仓事实，不使用本地缓存。
     */
    @Override
    public AccountSnapshot queryAccountFresh(Credential credential) {
        // 余额覆盖校准必须取得本次调用发起后的交易所响应，不能加入更早启动的共享查询。
        return queryAccountFromExchange(credential, RestRequestScheduler.Kind.ACCOUNT);
    }

    @Override
    public AccountSnapshot queryAccountForPosition(Credential credential) {
        return queryAccountShared(credential, RestRequestScheduler.Kind.POSITION_VERIFY);
    }

    @Override
    public AccountSnapshot queryAccountForOpeningProtection(Credential credential) {
        return queryAccountShared(credential, openingProtectionReadKind(credential));
    }

    private static RestRequestScheduler.Kind openingProtectionReadKind(Credential credential) {
        return credential != null && "TESTNET".equalsIgnoreCase(credential.runMode())
            ? RestRequestScheduler.Kind.PROTECTION_VERIFY : RestRequestScheduler.Kind.POSITION_VERIFY;
    }

    private AccountSnapshot queryAccountShared(Credential credential, RestRequestScheduler.Kind kind) {
        AccountQueryKey key = new AccountQueryKey(credential, kind);
        var result = new java.util.concurrent.CompletableFuture<AccountSnapshot>();
        var running = accountQueries.putIfAbsent(key, result);
        if (running != null) {
            try {
                return running.get(15, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException();
            } catch (java.util.concurrent.TimeoutException ex) {
                throw new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException();
            } catch (java.util.concurrent.ExecutionException ex) {
                if (ex.getCause() instanceof RuntimeException error) {
                    throw error;
                }
                if (ex.getCause() instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException("账户查询失败");
            }
        }
        try {
            AccountSnapshot snapshot = queryAccountFromExchange(credential, kind);
            result.complete(snapshot);
            return snapshot;
        } catch (RuntimeException | Error ex) {
            result.completeExceptionally(ex);
            throw ex;
        } finally {
            accountQueries.remove(key, result);
        }
    }

    private AccountSnapshot queryAccountFromExchange(Credential credential, RestRequestScheduler.Kind kind) {
        try {
            AccountInformationV3Response data = signedRead(credential, kind,
                client -> client.accountInformationV3(RECV_WINDOW_MILLIS).getData());
            return new AccountSnapshot(decimalNullable(data.getTotalWalletBalance()), decimalNullable(data.getAvailableBalance()),
                decimalNullable(data.getTotalMarginBalance()), decimalNullable(data.getTotalUnrealizedProfit()));
        } catch (RuntimeException ex) {
            throw requestFailure("QUERY_ACCOUNT", ex);
        }
    }

    /**
     * 查询交易所收入/财务流水。
     */
    @Override
    public List<IncomeSnapshot> queryIncomeHistory(Credential credential, String symbol, String incomeType, TimeRange range, Long limit) {
        requireCredential(credential);
        Long start = range == null || range.from() == null ? null : range.from().toEpochMilli();
        Long end = range == null || range.to() == null ? null : range.to().toEpochMilli();
        IncomeType type = incomeType == null || incomeType.isBlank() ? null : IncomeType.fromValue(incomeType);
        GetIncomeHistoryResponse data = signedRead(credential, RestRequestScheduler.Kind.BACKGROUND,
            client -> client.getIncomeHistory(symbol, type, start, end, limit == null ? 1000L : limit, RECV_WINDOW_MILLIS).getData());
        if (data == null) {
            throw new IllegalStateException("Binance 收入历史响应缺少数据载荷，无法确认数据完整性");
        }
        List<IncomeSnapshot> result = new ArrayList<>();
        for (GetIncomeHistoryResponseInner item : data) {
            if (item == null) {
                // Preserve a malformed/null row for the strict collector to reject with diagnostics.
                result.add(null);
                continue;
            }
            // Income history is financial evidence: do not turn absent fields into plausible defaults.
            // decimal() maps null to zero and instant() maps null to epoch for other API paths,
            // so this mapping must explicitly preserve nulls for strict reconciliation.
            BigDecimal amount = item.getIncome() == null ? null : decimal(item.getIncome());
            Instant eventTime = item.getTime() == null ? null : Instant.ofEpochMilli(item.getTime());
            result.add(new IncomeSnapshot(item.getSymbol(), string(item, "getIncomeType"), amount, item.getAsset(), item.getTranId(), item.getInfo(),
                eventTime, tradeId(item)));
        }
        return result;
    }

    /**
     * 查询账户持仓模式。
     */
    @Override
    public PositionMode queryPositionMode(Credential credential) {
        return queryPositionMode(credential, RestRequestScheduler.Kind.ACCOUNT);
    }

    @Override
    public PositionMode queryPositionModeForProtection(Credential credential) {
        return queryPositionMode(credential, RestRequestScheduler.Kind.PROTECTION_VERIFY);
    }

    private PositionMode queryPositionMode(Credential credential, RestRequestScheduler.Kind kind) {
        requireCredential(credential);
        var data = signedRead(credential, kind,
            client -> client.getCurrentPositionMode(RECV_WINDOW_MILLIS).getData());
        if (data == null || data.getDualSidePosition() == null) {
            throw new IllegalStateException("Binance 持仓模式响应不完整");
        }
        return new PositionMode(Boolean.TRUE.equals(data.getDualSidePosition()));
    }

    /**
     * 设置账户持仓模式。
     */
    @Override
    public void setPositionMode(Credential credential, boolean hedgeMode) {
        requireCredential(credential);
        ChangePositionModeRequest request = new ChangePositionModeRequest();
        request.setDualSidePosition(hedgeMode ? "TRUE" : "FALSE");
        try {
            api(credential, true).changePositionMode(request);
        } catch (RuntimeException ex) {
            String message = ex.getMessage();
            if (message != null && (message.contains("No need to change") || message.contains("-4059"))) {
                return;
            }
            throw requestFailure("SET_POSITION_MODE", ex);
        }
    }

    /**
     * 按请求设置合约保证金模式。
     */
    @Override
    public void setMarginType(Credential credential, String symbol, String marginType) {
        requireCredential(credential);
        ChangeMarginTypeRequest request = new ChangeMarginTypeRequest();
        request.setSymbol(symbol);
        request.setMarginType("ISOLATED".equalsIgnoreCase(marginType) ? MarginType.ISOLATED : MarginType.CROSSED);
        try {
            api(credential, true).changeMarginType(request);
        } catch (RuntimeException ex) {
            com.binance.connector.client.common.ApiException apiError = apiError(ex);
            if (apiError != null && apiError.getCode() == 400 && Integer.valueOf(-4046).equals(errorCode(apiError))) {
                return;
            }
            throw requestFailure("SET_MARGIN_TYPE", ex);
        }
    }

    /**
     * 设置交易对杠杆。
     */
    @Override
    public void setLeverage(Credential credential, String symbol, int leverage) {
        requireCredential(credential);
        ChangeInitialLeverageRequest request = new ChangeInitialLeverageRequest();
        request.setSymbol(symbol);
        request.setLeverage((long) leverage);
        try {
            api(credential, true).changeInitialLeverage(request);
        } catch (RuntimeException ex) {
            throw requestFailure("SET_LEVERAGE", ex);
        }
    }

    /**
     * Read the account's symbol-specific configuration from Binance symbolConfig.
     * Missing rows or incomplete margin/leverage facts fail closed.
     */
    @Override
    public SymbolTradingSettings querySymbolTradingSettings(Credential credential, String symbol) {
        requireCredential(credential);
        if (!TradingSymbolValidator.isValid(symbol)) {
            throw new IllegalArgumentException("Binance 交易设置回查缺少有效交易对");
        }
        String expectedSymbol = symbol.trim().toUpperCase(Locale.ROOT);
        var rows = signedRead(credential, RestRequestScheduler.Kind.ACCOUNT,
            client -> client.symbolConfiguration(expectedSymbol, RECV_WINDOW_MILLIS).getData());
        if (rows == null || rows.isEmpty()) {
            throw new SymbolTradingSettingsException(
                "Binance 配置回查未返回交易对配置行: symbol=" + expectedSymbol + ", responseRows=0");
        }
        return parseSymbolTradingSettings(expectedSymbol, rows);
    }
    /**
     * 查询交易所当前持仓。
     */
    @Override
    public List<PositionSnapshot> queryPositions(Credential credential, String symbol) {
        return queryPositionsShared(credential, symbol, RestRequestScheduler.Kind.POSITION_VERIFY);
    }

    @Override
    public List<PositionSnapshot> queryPositionsForOpeningProtection(Credential credential) {
        return queryPositionsShared(credential, null, openingProtectionReadKind(credential));
    }

    private List<PositionSnapshot> queryPositionsShared(Credential credential, String symbol, RestRequestScheduler.Kind kind) {
        String normalizedSymbol = symbol == null ? null : symbol.trim().toUpperCase(Locale.ROOT);
        PositionQueryKey key = new PositionQueryKey(credential, normalizedSymbol, kind);
        var result = new java.util.concurrent.CompletableFuture<List<PositionSnapshot>>();
        var running = positionQueries.putIfAbsent(key, result);
        if (running != null) {
            try {
                return running.get(15, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException();
            } catch (java.util.concurrent.TimeoutException ex) {
                throw new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException();
            } catch (java.util.concurrent.ExecutionException ex) {
                if (ex.getCause() instanceof RuntimeException error) {
                    throw error;
                }
                if (ex.getCause() instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException("持仓查询失败");
            }
        }
        try {
            List<PositionSnapshot> positions = signedRead(credential, kind,
                client -> queryPositions(client, normalizedSymbol));
            result.complete(positions);
            return positions;
        } catch (RuntimeException | Error ex) {
            result.completeExceptionally(ex);
            throw ex;
        } finally {
            positionQueries.remove(key, result);
        }
    }

    private List<PositionSnapshot> queryPositions(DerivativesTradingUsdsFuturesRestApi client, String symbol) {
        // A successful positionInformationV3 response is a complete exchange fact. This adapter
        // intentionally filters zero-quantity rows, so an empty list means the requested symbol
        // (or the whole account when symbol == null) was successfully verified flat. Transport,
        // rate-limit, decoding, and API errors must throw instead of being converted to empty.
        long v3StartedAt = System.nanoTime();
        var response = client.positionInformationV3(symbol == null ? null : symbol.trim(), RECV_WINDOW_MILLIS).getData();
        long v3ElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - v3StartedAt);
        var positions =
            response.stream().filter(item -> symbol == null || symbol.equalsIgnoreCase(item.getSymbol())).filter(item -> decimal(item.getPositionAmt()).signum() != 0).collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
        if (positions.isEmpty()) {
            log.info("Binance 持仓快照查询完成 symbol={} v3ElapsedMs={} v3RowCount={} openPositionCount=0 v2ElapsedMs=0 v2RowCount=0",
                symbol, v3ElapsedMs, response.size());
            return List.of();
        }
        long v2StartedAt = System.nanoTime();
        // The V3 account query remains complete and authoritative. Only V2 leverage enrichment
        // can be scoped when every nonzero V3 row belongs to one symbol, with no extra weight.
        String onlySymbol = positions.getFirst().getSymbol();
        boolean scopedAccountLeverage = symbol == null && onlySymbol != null && !onlySymbol.isBlank()
            && positions.stream().allMatch(item -> onlySymbol.equals(item.getSymbol()));
        String leverageSymbol = scopedAccountLeverage ? onlySymbol : symbol == null ? null : symbol.trim();
        var initialLeverageRows = client.positionInformationV2(leverageSymbol, RECV_WINDOW_MILLIS).getData();
        // A scoped response missing a real V3 side is not sufficient evidence. Reuse the original
        // whole-account query in this unusual case; never infer leverage or treat transport failure as flat.
        boolean leverageFallback = scopedAccountLeverage && (initialLeverageRows == null || positions.stream().anyMatch(item -> {
            var matching = initialLeverageRows.stream().filter(row -> item.getSymbol().equals(row.getSymbol())
                && java.util.Objects.equals(item.getPositionSide(), row.getPositionSide())).toList();
            if (matching.size() != 1 || matching.getFirst().getLeverage() == null) return true;
            try { return Integer.valueOf(matching.getFirst().getLeverage()) <= 0; }
            catch (NumberFormatException invalid) { return true; }
        }));
        var leverageRows = leverageFallback ? client.positionInformationV2(null, RECV_WINDOW_MILLIS).getData() : initialLeverageRows;
        long v2ElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - v2StartedAt);
        log.info("Binance 持仓快照查询完成 symbol={} v3ElapsedMs={} v3RowCount={} openPositionCount={} v2ElapsedMs={} v2RowCount={} v2Symbol={} v2Fallback={}",
            symbol, v3ElapsedMs, response.size(), positions.size(), v2ElapsedMs, leverageRows.size(), leverageSymbol, leverageFallback);
        var leverageByPosition =
            leverageRows.stream().collect(java.util.stream.Collectors.toMap(item -> item.getSymbol() + ":" + item.getPositionSide(), item -> Integer.valueOf(item.getLeverage()), (first, second) -> first));
        return positions.stream().map(item -> new PositionSnapshot(item.getSymbol(), item.getPositionSide(), decimal(item.getPositionAmt()), decimal(item.getEntryPrice()),
            decimal(item.getMarkPrice()), decimal(item.getUnRealizedProfit()), decimal(item.getLiquidationPrice()), decimal(item.getPositionInitialMargin()),
            leverageByPosition.get(item.getSymbol() + ":" + item.getPositionSide()), null, null,
            item.getUpdateTime() == null ? null : Instant.ofEpochMilli(item.getUpdateTime()))).toList();
    }

    /**
     * USDⓈ-M Futures 常用 REST 端点的 IP 权重。未明确列出的端点按 1 计，后续应以 Binance 文档及响应头持续校准。
     */
    static int restRequestWeight(okhttp3.Request request) {
        String path = request.url().encodedPath();
        boolean hasSymbol = request.url().queryParameter("symbol") != null;
        return switch (path) {
            case "/fapi/v1/openOrders", "/fapi/v1/openAlgoOrders" -> hasSymbol ? 1 : 40;
            case "/fapi/v1/allOrders", "/fapi/v1/allAlgoOrders",
                 "/fapi/v2/positionRisk", "/fapi/v3/positionRisk",
                 "/fapi/v2/account", "/fapi/v3/account", "/fapi/v3/balance",
                 "/fapi/v1/userTrades", "/fapi/v1/symbolConfig" -> 5;
            case "/fapi/v1/income" -> 30;
            case "/fapi/v1/aggTrades" -> 20;
            default -> 1;
        };
    }

    static RestRequestScheduler.Kind scheduledKind(okhttp3.Request request, RestRequestScheduler.Kind requested, int weight) {
        // Conditional-order creation protects existing exposure. Do not let aged account reads reserve its token.
        if (requested == RestRequestScheduler.Kind.TRADE && "POST".equals(request.method())
            && "/fapi/v1/algoOrder".equals(request.url().encodedPath())) {
            return RestRequestScheduler.Kind.PROTECTION_VERIFY;
        }
        return requested == RestRequestScheduler.Kind.PROTECTION_VERIFY && weight == 40
            && "GET".equals(request.method()) && "/fapi/v1/openAlgoOrders".equals(request.url().encodedPath())
            ? RestRequestScheduler.Kind.ACCOUNT : requested;
    }

    /**
     * 只读签名请求允许对明确的瞬时网络故障进行有限重试；写请求不经过此方法。
     * Binance 时间戳错误仍单独刷新服务器时间，最多重试一次。
     */
    private <T> T signedRead(Credential credential, RestRequestScheduler.Kind kind, Function<DerivativesTradingUsdsFuturesRestApi, T> request) {
        String runMode = credential == null ? "LIVE" : credential.runMode();
        String baseUrl = "TESTNET".equalsIgnoreCase(runMode) ? properties.getBinance().getTestnetUrl() : properties.getBinance().getBaseUrl();
        var usedOffsetUpdatedAt = new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
        boolean clockRetried = false;
        while (true) {
            try {
                return executeWithNetworkRetries(() -> {
                    if (credential == null) {
                        return request.apply(api(null, kind, 0L));
                    }
                    ClockOffset offset = clockOffsetSnapshot(baseUrl);
                    usedOffsetUpdatedAt.set(offset.updatedAt());
                    return request.apply(api(credential, kind, offset.value()));
                }, kind, runMode);
            } catch (RuntimeException ex) {
                var error = apiError(ex);
                if (clockRetried || error == null || !Integer.valueOf(-1021).equals(errorCode(error))) {
                    throw ex;
                }
                clockRetried = true;
                QueryProtectionTiming timing = protectionQueryTiming.get();
                if (timing != null) {
                    timing.clockRetryCount++;
                }
                refreshClockOffset(baseUrl, usedOffsetUpdatedAt.get());
                log.warn("Binance 只读请求因时间戳被拒绝，已刷新服务器时间并重试一次: kind={}, runMode={}, binanceCode=-1021", kind, runMode);
            }
        }
    }

    static <T> T executeWithNetworkRetries(java.util.function.Supplier<T> request,
                                            RestRequestScheduler.Kind kind, String runMode) {
        for (int attempt = 0; ; attempt++) {
            try {
                return request.get();
            } catch (RuntimeException ex) {
                if (attempt >= MAX_NETWORK_RETRIES || !isTransientNetworkFailure(ex)) {
                    throw ex;
                }
                QueryProtectionTiming timing = protectionQueryTiming.get();
                if (timing != null) {
                    timing.networkRetryCount++;
                }
                long delay = NETWORK_RETRY_BASE_DELAY_MILLIS * (1L << attempt)
                    + java.util.concurrent.ThreadLocalRandom.current().nextLong(NETWORK_RETRY_JITTER_MILLIS + 1L);
                log.debug("Binance REST 网络连接异常，准备重试: kind={}, runMode={}, retry={}/{}, delay={}ms, causeType={}",
                    kind, runMode, attempt + 1, MAX_NETWORK_RETRIES, delay, rootCauseType(ex));
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
    }

    static boolean isTransientNetworkFailure(Throwable failure) {
        if (Thread.currentThread().isInterrupted()) {
            return false;
        }
        boolean transportFailure = false;
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof ExchangeMarketPort.RequestDeferredException
                || current instanceof javax.net.ssl.SSLPeerUnverifiedException
                || current instanceof java.security.cert.CertificateException
                || current instanceof java.security.cert.CertPathValidatorException
                || current instanceof java.security.cert.CertPathBuilderException) {
                return false;
            }
            if (current instanceof java.io.IOException
                || current instanceof java.net.SocketException
                || current instanceof java.net.SocketTimeoutException
                || current instanceof java.net.ConnectException
                || current instanceof java.io.InterruptedIOException && !Thread.currentThread().isInterrupted()) {
                transportFailure = true;
            }
        }
        return transportFailure;
    }

    /**
     * 查询活动订单。同一凭证和交易对的并发查询复用同一个在途请求，不复用已完成快照。
     */
    @Override
    public List<OrderSnapshot> queryOrders(Credential credential, String symbol) {
        String normalizedSymbol = symbol == null ? null : symbol.trim().toUpperCase(Locale.ROOT);
        OpenOrdersQueryKey key = new OpenOrdersQueryKey(credential, normalizedSymbol);
        var result = new java.util.concurrent.CompletableFuture<List<OrderSnapshot>>();
        var running = openOrdersQueries.putIfAbsent(key, result);
        if (running != null) {
            try {
                return running.get(15, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException();
            } catch (java.util.concurrent.TimeoutException ex) {
                throw new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException();
            } catch (java.util.concurrent.ExecutionException ex) {
                if (ex.getCause() instanceof RuntimeException error) {
                    throw error;
                }
                if (ex.getCause() instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException("活动订单查询失败");
            }
        }
        try {
            List<OrderSnapshot> orders = signedRead(credential, RestRequestScheduler.Kind.ACCOUNT, client -> {
                ApiResponse<CurrentAllOpenOrdersResponse> response =
                    client.currentAllOpenOrders(normalizedSymbol, RECV_WINDOW_MILLIS);
                if (response == null || response.getData() == null) {
                    throw new IllegalStateException("Binance 活动订单响应缺少数据载荷，无法确认查询完整性");
                }
                long missingCreateTimeCount = response.getData().stream().filter(item -> item.getTime() == null).count();
                if (missingCreateTimeCount > 0) {
                    log.warn("Binance 活动订单响应缺少创建时间 symbol={} orderCount={} missingCreateTimeCount={}",
                        normalizedSymbol, response.getData().size(), missingCreateTimeCount);
                }
                return response.getData().stream().map(item -> new OrderSnapshot(item.getSymbol(), item.getOrderId(), item.getClientOrderId(), item.getSide(), item.getType(),
                    item.getStatus(), decimal(item.getPrice()), decimal(item.getOrigQty()), decimal(item.getExecutedQty()), instant(item.getUpdateTime()), decimal(string(item,
                    "getAvgPrice")), string(item, "getPositionSide"), nullableBoolean(item, "getReduceOnly"), instantNullable(item.getTime()),
                    nullableBoolean(item, "getClosePosition"))).toList();
            });
            result.complete(orders);
            return orders;
        } catch (RuntimeException | Error ex) {
            result.completeExceptionally(ex);
            throw ex;
        } finally {
            openOrdersQueries.remove(key, result);
        }
    }

    private record AccountQueryKey(Credential credential, RestRequestScheduler.Kind kind) {
    }

    private record OpenOrdersQueryKey(Credential credential, String symbol) {
    }
    
    private record PositionQueryKey(Credential credential, String symbol, RestRequestScheduler.Kind kind) {
    }

    /**
     * 查询指定订单。
     */
    @Override
    public OrderSnapshot queryOrder(Credential credential, String symbol, Long orderId, String clientOrderId) {
        return queryOrder(credential, symbol, orderId, clientOrderId, RestRequestScheduler.Kind.ACCOUNT);
    }

    @Override
    public OrderSnapshot queryOrderForProtection(Credential credential, String symbol, Long orderId, String clientOrderId) {
        return queryOrder(credential, symbol, orderId, clientOrderId, RestRequestScheduler.Kind.PROTECTION_VERIFY);
    }

    private OrderSnapshot queryOrder(Credential credential, String symbol, Long orderId, String clientOrderId, RestRequestScheduler.Kind kind) {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("查询订单必须指定交易对");
        }
        if (orderId == null && (clientOrderId == null || clientOrderId.isBlank())) {
            throw new IllegalArgumentException("查询订单必须指定 orderId 或 clientOrderId");
        }
        if ("PAPER".equalsIgnoreCase(credential.runMode())) {
            return null;
        }
        Object data;
        try {
            data = signedRead(credential, kind,
                client -> client.queryOrder(symbol.trim(), orderId, clientOrderId, RECV_WINDOW_MILLIS).getData());
        } catch (RuntimeException ex) {
            var error = apiError(ex);
            if (error != null && error.getCode() == 400 && Integer.valueOf(-2013).equals(errorCode(error))) {
                return null;
            }
            throw requestFailure("QUERY_ORDER", ex);
        }
        if (data == null) {
            return null;
        }
        // Do not synthesize exchange identity from query arguments. Recovery and
        // dispatch-guard release must be based on identity fields actually returned
        // by Binance, not on the fact that a query was issued with those identifiers.
        Long actualOrderId = number(data, "getOrderId");
        String actualClientOrderId = string(data, "getClientOrderId");
        String actualSymbol = string(data, "getSymbol");
        if (!hasExactOrderIdentity(symbol, orderId, clientOrderId, actualOrderId, actualClientOrderId, actualSymbol)) {
            throw new IllegalStateException("Binance 精确订单查询缺少或返回不匹配的订单身份，保持派发恢复阻断");
        }
        String status = string(data, "getStatus");
        if (status == null || status.isBlank()) {
            status = "UNKNOWN";
        }
        String type = string(data, "getType");
        if (type == null || type.isBlank()) {
            type = "UNKNOWN";
        }
        Long createTime = number(data, "getTime");
        if (createTime == null) {
            log.warn("Binance 精确订单响应缺少创建时间 symbol={} orderId={}", actualSymbol, actualOrderId);
        }
        return new OrderSnapshot(actualSymbol, actualOrderId, actualClientOrderId, string(data, "getSide"), type, status, decimal(string(data, "getPrice")), decimal(string(data,
            "getOrigQty")), decimal(string(data, "getExecutedQty")), instant(number(data, "getUpdateTime")), decimal(string(data, "getAvgPrice")), string(data, "getPositionSide"),
            nullableBoolean(data, "getReduceOnly"), instantNullable(createTime), nullableBoolean(data, "getClosePosition"));
    }

    /**
     * 分页查询账户成交。
     */
    @Override
    public List<TradeSnapshot> queryTrades(Credential credential, String symbol, TimeRange range) {
        requireCredential(credential);
        if (symbol == null || symbol.isBlank() || range == null || range.from() == null || range.to() == null
            || range.from().isAfter(range.to())) {
            throw new IllegalArgumentException("查询成交记录必须指定交易对和有效时间范围");
        }
        long from = range.from().toEpochMilli();
        long to = range.to().toEpochMilli();
        String normalizedSymbol = symbol.trim();
        TradeHistoryResult result = collectCompleteTradeHistory(from, to, (startTime, endTime) ->
            queryTradeHistorySegment(credential, normalizedSymbol, startTime, endTime));
        if (!result.complete()) {
            log.warn("Binance 账户成交历史查询不完整 symbol={} startTime={} endTime={} queryCount={}",
                symbol.trim(), from, to, result.queryCount());
            throw new IllegalStateException("Binance 历史成交查询无法证明完整：时间窗口分页达到查询上限或单毫秒窗口仍被截断");
        }
        if (!isTradeHistoryWithinQuery(result.trades(), symbol, from, to)) {
            throw new IllegalStateException("Binance 历史成交包含交易对、订单身份或时间范围不匹配的记录，无法证明查询完整");
        }
        log.debug("Binance 账户成交历史查询完成 symbol={} startTime={} endTime={} queryCount={} tradeCount={}",
            normalizedSymbol, from, to, result.queryCount(), result.trades().size());
        return result.trades();
    }

    private List<TradeSnapshot> queryTradeHistorySegment(Credential credential, String symbol, long startTime, long endTime) {
        final ApiResponse<AccountTradeListResponse> response;
        try {
            response = signedRead(credential, RestRequestScheduler.Kind.BACKGROUND, client -> client.accountTradeList(
                symbol, null, startTime, endTime, null, (long) ALGO_HISTORY_PAGE_SIZE, RECV_WINDOW_MILLIS));
        } catch (ExchangeMarketPort.RequestDeferredException deferred) {
            // The shared scheduler already records deferrals. Preserve its backoff for the caller.
            throw deferred;
        } catch (RuntimeException ex) {
            var error = apiError(ex);
            Integer status = error == null || error.getCode() <= 0 ? null : error.getCode();
            log.warn("Binance 账户成交历史分段请求最终失败 symbol={} runMode={} startTime={} endTime={} httpStatus={} binanceCode={} causeType={}",
                symbol, credential.runMode(), startTime, endTime, status, error == null ? null : errorCode(error), rootCauseType(ex));
            throw ex;
        }
        List<TradeSnapshot> page = response == null || response.getData() == null ? null
            : response.getData().stream().map(BinanceGatewayAdapter::tradeSnapshot).toList();
        log.debug("Binance 账户成交历史分段查询 symbol={} startTime={} endTime={} returnedCount={}",
            symbol, startTime, endTime, page == null ? -1 : page.size());
        return page;
    }

    static TradeHistoryResult collectCompleteTradeHistory(long startTime, long endTime,
                                                            java.util.function.BiFunction<Long, Long, List<TradeSnapshot>> query) {
        if (startTime < 0 || endTime < startTime || query == null) {
            return new TradeHistoryResult(List.of(), false, 0);
        }
        List<TradeSnapshot> trades = new ArrayList<>();
        int[] queryCount = {0};
        long chunkStart = startTime;
        long maxInterval = java.time.Duration.ofDays(7).toMillis() - 1L;
        while (chunkStart <= endTime) {
            long chunkEnd = Math.min(endTime, chunkStart + Math.min(maxInterval, Long.MAX_VALUE - chunkStart));
            if (!collectTradeHistoryRange(chunkStart, chunkEnd, query, trades, queryCount)) {
                return new TradeHistoryResult(List.of(), false, queryCount[0]);
            }
            if (chunkEnd == endTime) {
                break;
            }
            chunkStart = chunkEnd + 1L;
        }
        Map<Long, TradeSnapshot> unique = new LinkedHashMap<>();
        for (TradeSnapshot trade : trades) {
            if (trade == null || trade.tradeId() == null || unique.putIfAbsent(trade.tradeId(), trade) != null) {
                return new TradeHistoryResult(List.of(), false, queryCount[0]);
            }
        }
        return new TradeHistoryResult(List.copyOf(unique.values()), true, queryCount[0]);
    }

    private static boolean collectTradeHistoryRange(long startTime, long endTime,
                                                      java.util.function.BiFunction<Long, Long, List<TradeSnapshot>> query,
                                                      List<TradeSnapshot> trades, int[] queryCount) {
        if (++queryCount[0] > ALGO_HISTORY_MAX_QUERIES) {
            return false;
        }
        List<TradeSnapshot> page = query.apply(startTime, endTime);
        if (page == null) {
            return false;
        }
        if (page.size() < ALGO_HISTORY_PAGE_SIZE) {
            trades.addAll(page);
            return true;
        }
        if (startTime == endTime) {
            return false;
        }
        long middle = startTime + (endTime - startTime) / 2;
        return collectTradeHistoryRange(startTime, middle, query, trades, queryCount)
            && collectTradeHistoryRange(middle + 1, endTime, query, trades, queryCount);
    }

    static boolean isTradeHistoryWithinQuery(List<TradeSnapshot> trades, String symbol, long startTime, long endTime) {
        if (trades == null || symbol == null || symbol.isBlank() || startTime < 0 || endTime < startTime) {
            return false;
        }
        return trades.stream().allMatch(trade -> trade != null
            && symbol.trim().equalsIgnoreCase(trade.symbol())
            && trade.tradeId() != null && trade.tradeId() > 0
            && trade.orderId() != null && trade.orderId() > 0
            && trade.time() != null
            && trade.time().toEpochMilli() >= startTime
            && trade.time().toEpochMilli() <= endTime);
    }

    record TradeHistoryResult(List<TradeSnapshot> trades, boolean complete, int queryCount) {
    }
    /**
     * 按交易对、订单 ID 和订单生命周期时间范围查询成交。
     */
    @Override
    public List<TradeSnapshot> queryTradesByOrder(Credential credential, String symbol, Long orderId, TimeRange range, Long limit) {
        return queryTradesByOrder(credential, symbol, orderId, range, limit, RestRequestScheduler.Kind.BACKGROUND);
    }

    @Override
    public List<TradeSnapshot> queryTradesByOrderForProtection(Credential credential, String symbol, Long orderId, TimeRange range, Long limit) {
        return queryTradesByOrder(credential, symbol, orderId, range, limit, RestRequestScheduler.Kind.PROTECTION_VERIFY);
    }

    private List<TradeSnapshot> queryTradesByOrder(Credential credential, String symbol, Long orderId, TimeRange range, Long limit,
                                                    RestRequestScheduler.Kind kind) {
        requireCredential(credential);
        if (symbol == null || symbol.isBlank() || orderId == null || orderId <= 0
            || range == null || range.from() == null || range.to() == null || range.from().isAfter(range.to())) {
            throw new IllegalArgumentException("按订单查询成交必须指定交易对、订单 ID 和有效时间范围");
        }
        return signedRead(credential, kind, client -> {
            ApiResponse<AccountTradeListResponse> response = client.accountTradeList(
                symbol.trim(), orderId, range.from().toEpochMilli(), range.to().toEpochMilli(), null,
                limit == null ? 1000L : limit, RECV_WINDOW_MILLIS);
            if (response == null || response.getData() == null) {
                throw new IllegalStateException("Binance 指定订单成交响应缺少数据载荷，无法确认查询完整性");
            }
            return response.getData().stream().map(BinanceGatewayAdapter::tradeSnapshot).toList();
        });
    }

    /**
     * 按指定订单完整查询成交；达到分页上限时递归拆分时间窗口，无法证明完整则失败关闭。
     */
    @Override
    public List<TradeSnapshot> queryTradesByOrderComplete(Credential credential, String symbol, Long orderId, TimeRange range) {
        requireCredential(credential);
        if (symbol == null || symbol.isBlank() || orderId == null || orderId <= 0
            || range == null || range.from() == null || range.to() == null || range.from().isAfter(range.to())) {
            throw new IllegalArgumentException("完整查询订单成交必须指定交易对、订单 ID 和有效时间范围");
        }
        long from = range.from().toEpochMilli();
        long to = range.to().toEpochMilli();
        TradeHistoryResult result = collectCompleteOrderTradeHistory(from, to, orderId, (startTime, endTime) ->
            signedRead(credential, RestRequestScheduler.Kind.BACKGROUND, client -> {
                ApiResponse<AccountTradeListResponse> response = client.accountTradeList(
                    symbol.trim(), orderId, startTime, endTime, null, (long) ALGO_HISTORY_PAGE_SIZE, RECV_WINDOW_MILLIS);
                return response == null || response.getData() == null ? null
                    : response.getData().stream().map(BinanceGatewayAdapter::tradeSnapshot).toList();
            }));
        if (!result.complete()) {
            throw new IllegalStateException("Binance 指定订单成交历史无法证明完整，禁止执行人工成交核实");
        }
        if (result.trades().stream().anyMatch(fill -> !symbol.trim().equalsIgnoreCase(fill.symbol())
            || !orderId.equals(fill.orderId()) || fill.tradeId() == null || fill.tradeId() <= 0)) {
            throw new IllegalStateException("Binance 指定订单成交返回了不匹配的成交身份，禁止执行人工成交核实");
        }
        return result.trades();
    }

    static TradeHistoryResult collectCompleteOrderTradeHistory(long startTime, long endTime, long expectedOrderId,
                                                                 java.util.function.BiFunction<Long, Long, List<TradeSnapshot>> query) {
        if (startTime < 0 || endTime < startTime || expectedOrderId <= 0 || query == null) {
            return new TradeHistoryResult(List.of(), false, 0);
        }
        List<TradeSnapshot> trades = new ArrayList<>();
        int[] queryCount = {0};
        long chunkStart = startTime;
        long maxInterval = java.time.Duration.ofDays(7).toMillis() - 1L;
        while (chunkStart <= endTime) {
            long chunkEnd = Math.min(endTime, chunkStart + Math.min(maxInterval, Long.MAX_VALUE - chunkStart));
            long windowStart = chunkStart;
            long windowEnd = chunkEnd;
            List<TradeSnapshot> chunk = new ArrayList<>();
            if (!collectTradeHistoryRange(windowStart, windowEnd, query, chunk, queryCount)
                || chunk.stream().anyMatch(trade -> trade == null || trade.time() == null
                    || trade.time().toEpochMilli() < windowStart || trade.time().toEpochMilli() > windowEnd)) {
                return new TradeHistoryResult(List.of(), false, queryCount[0]);
            }
            trades.addAll(chunk);
            if (chunkEnd == endTime) {
                break;
            }
            chunkStart = chunkEnd + 1L;
        }
        Map<Long, TradeSnapshot> unique = new LinkedHashMap<>();
        for (TradeSnapshot trade : trades) {
            if (trade == null || trade.tradeId() == null || trade.orderId() == null || trade.orderId() != expectedOrderId
                || unique.putIfAbsent(trade.tradeId(), trade) != null) {
                return new TradeHistoryResult(List.of(), false, queryCount[0]);
            }
        }
        return new TradeHistoryResult(List.copyOf(unique.values()), true, queryCount[0]);
    }

    static TradeSnapshot tradeSnapshot(AccountTradeListResponseInner item) {
        return new TradeSnapshot(item.getSymbol(), item.getId(), item.getOrderId(), item.getSide(), decimal(item.getQty()),
            decimal(item.getPrice()), decimal(item.getCommission()), decimal(item.getRealizedPnl()), instant(item.getTime()),
            string(item, "getCommissionAsset"), string(item, "getPositionSide"));
    }

    /**
     * 查询历史订单，保留普通查询原有的单次分页行为。
     */
    @Override
    public List<OrderSnapshot> queryOrderHistory(Credential credential, String symbol, TimeRange range, Long limit) {
        requireCredential(credential);
        String querySymbol = symbol == null || symbol.isBlank() ? null : symbol.trim();
        Long start = range == null || range.from() == null ? null : range.from().toEpochMilli();
        Long end = range == null || range.to() == null ? null : range.to().toEpochMilli();
        var data = signedRead(credential, RestRequestScheduler.Kind.BACKGROUND,
            client -> client.allOrders(querySymbol, null, start, end, limit == null ? 1000L : limit, RECV_WINDOW_MILLIS).getData());
        if (data == null) {
            throw new IllegalStateException("Binance 历史订单响应缺少数据载荷，无法确认查询完整性");
        }
        long missingCreateTimeCount = data.stream().filter(item -> item.getTime() == null).count();
        if (missingCreateTimeCount > 0) {
            log.warn("Binance 历史订单响应缺少创建时间 symbol={} orderCount={} missingCreateTimeCount={} startTime={} endTime={}",
                querySymbol, data.size(), missingCreateTimeCount, start, end);
        }
        return data.stream().map(item -> new OrderSnapshot(item.getSymbol(), item.getOrderId(), item.getClientOrderId(), item.getSide(), item.getType(), item.getStatus(),
            decimal(item.getPrice()), decimal(item.getOrigQty()), decimal(item.getExecutedQty()), instant(item.getUpdateTime()), decimal(string(item, "getAvgPrice")),
            string(item, "getPositionSide"), nullableBoolean(item, "getReduceOnly"), instantNullable(item.getTime()),
            nullableBoolean(item, "getClosePosition"))).toList();
    }

    /**
     * 查询历史订单；分页触顶时递归缩小时间窗口，无法证明完整则失败关闭。
     */
    @Override
    public List<OrderSnapshot> queryOrderHistoryComplete(Credential credential, String symbol, TimeRange range, Long limit) {
        requireCredential(credential);
        String querySymbol = symbol == null || symbol.isBlank() ? null : symbol.trim();
        if (range == null || range.from() == null || range.to() == null || range.from().isAfter(range.to())) {
            throw new IllegalArgumentException("查询历史订单必须指定有效时间范围");
        }
        int pageSize = limit == null ? ALGO_HISTORY_PAGE_SIZE : Math.toIntExact(limit);
        if (pageSize <= 0 || pageSize > ALGO_HISTORY_PAGE_SIZE) {
            throw new IllegalArgumentException("历史订单分页大小必须在 1 到 1000 之间");
        }
        long start = range.from().toEpochMilli();
        long end = range.to().toEpochMilli();
        OrderHistoryResult result = collectCompleteOrderHistory(start, end, pageSize, (from, to) ->
            signedRead(credential, RestRequestScheduler.Kind.BACKGROUND, client -> {
                var response = client.allOrders(querySymbol, null, from, to, (long) pageSize, RECV_WINDOW_MILLIS);
                if (response == null || response.getData() == null) {
                    return null;
                }
                return response.getData().stream().map(item -> new OrderSnapshot(item.getSymbol(), item.getOrderId(), item.getClientOrderId(),
                    item.getSide(), item.getType(), item.getStatus(), decimal(item.getPrice()), decimal(item.getOrigQty()),
                    decimal(item.getExecutedQty()), instant(item.getUpdateTime()), decimal(string(item, "getAvgPrice")),
                    string(item, "getPositionSide"), nullableBoolean(item, "getReduceOnly"), instantNullable(item.getTime()),
                    nullableBoolean(item, "getClosePosition"))).toList();
            }));
        if (!result.complete()) {
            throw new IllegalStateException("Binance 历史订单查询无法证明完整：时间窗口分页达到查询上限或单毫秒窗口仍被截断");
        }
        return result.orders();
    }

    static OrderHistoryResult collectCompleteOrderHistory(long startTime, long endTime, int pageSize,
                                                            java.util.function.BiFunction<Long, Long, List<OrderSnapshot>> query) {
        if (startTime < 0 || endTime < startTime || pageSize <= 0 || pageSize > ALGO_HISTORY_PAGE_SIZE || query == null) {
            return new OrderHistoryResult(List.of(), false, 0);
        }
        List<OrderSnapshot> orders = new ArrayList<>();
        int[] queryCount = {0};
        boolean complete = collectOrderHistoryRange(startTime, endTime, pageSize, query, orders, queryCount);
        if (!complete) {
            return new OrderHistoryResult(List.of(), false, queryCount[0]);
        }
        Map<Long, OrderSnapshot> unique = new LinkedHashMap<>();
        for (OrderSnapshot order : orders) {
            if (order == null || order.orderId() == null || order.orderId() <= 0 || order.createTime() == null
                || order.createTime().toEpochMilli() < startTime || order.createTime().toEpochMilli() > endTime
                || unique.putIfAbsent(order.orderId(), order) != null) {
                return new OrderHistoryResult(List.of(), false, queryCount[0]);
            }
        }
        return new OrderHistoryResult(List.copyOf(unique.values()), true, queryCount[0]);
    }

    private static boolean collectOrderHistoryRange(long startTime, long endTime, int pageSize,
                                                      java.util.function.BiFunction<Long, Long, List<OrderSnapshot>> query,
                                                      List<OrderSnapshot> orders, int[] queryCount) {
        if (++queryCount[0] > ALGO_HISTORY_MAX_QUERIES) {
            return false;
        }
        // Binance allOrders requires a time interval shorter than seven days.
        long maxInterval = java.time.Duration.ofDays(7).toMillis() - 1L;
        if (endTime - startTime > maxInterval) {
            long middle = startTime + maxInterval;
            return collectOrderHistoryRange(startTime, middle, pageSize, query, orders, queryCount)
                && collectOrderHistoryRange(middle + 1L, endTime, pageSize, query, orders, queryCount);
        }
        List<OrderSnapshot> page = query.apply(startTime, endTime);
        if (page == null) {
            return false;
        }
        if (page.size() < pageSize) {
            orders.addAll(page);
            return true;
        }
        if (startTime == endTime) {
            return false;
        }
        long middle = startTime + (endTime - startTime) / 2L;
        return collectOrderHistoryRange(startTime, middle, pageSize, query, orders, queryCount)
            && collectOrderHistoryRange(middle + 1L, endTime, pageSize, query, orders, queryCount);
    }

    record OrderHistoryResult(List<OrderSnapshot> orders, boolean complete, int queryCount) {
    }

    /**
     * 查询交易所条件/保护订单。
     */
    @Override
    public List<ProtectionOrderSnapshot> queryProtectionOrders(Credential credential, String symbol) {
        return queryProtectionOrderSnapshots(credential, symbol).stream()
            .filter(item -> symbol == null || symbol.equalsIgnoreCase(item.symbol())).toList();
    }

    private List<ProtectionOrderSnapshot> queryProtectionOrderSnapshots(Credential credential, String symbol) {
        requireCredential(credential);
        var data = signedRead(credential, RestRequestScheduler.Kind.PROTECTION_VERIFY,
            client -> client.currentAllAlgoOpenOrders("CONDITIONAL", symbol, null, RECV_WINDOW_MILLIS).getData());
        if (data == null) {
            throw new IllegalStateException("Binance 条件单活动列表响应缺少数据载荷，无法确认保护单清理状态");
        }
        return data.stream().map(item -> new ProtectionOrderSnapshot(string(item, "getSymbol"), number(item, "getAlgoId"), string(item, "getClientAlgoId"), normalizeAlgoStatus(string(item,
            "getAlgoStatus")), string(item, "getSide"), string(item, "getPositionSide"), string(item, "getOrderType"), decimal(string(item, "getQuantity")), decimal(string(item,
            "getTriggerPrice")), instant(number(item, "getUpdateTime")), null, nullableBoolean(item, "getReduceOnly"), nullableBoolean(item, "getClosePosition"),
            null, null, instantNullable(number(item, "getCreateTime")), null, string(item, "getWorkingType"))).toList();
    }

    /**
     * Verify order identity using only fields returned by the exchange; never
     * fill missing response fields from the query arguments.
     */
    static boolean hasExactOrderIdentity(String requestedSymbol, Long requestedOrderId, String requestedClientOrderId,
                                         Long actualOrderId, String actualClientOrderId, String actualSymbol) {
        return requestedSymbol != null && !requestedSymbol.isBlank()
            && actualOrderId != null && actualOrderId > 0
            && actualClientOrderId != null && !actualClientOrderId.isBlank()
            && actualSymbol != null && !actualSymbol.isBlank()
            && requestedSymbol.trim().equalsIgnoreCase(actualSymbol)
            && (requestedOrderId == null || requestedOrderId.equals(actualOrderId))
            && (requestedClientOrderId == null || requestedClientOrderId.equals(actualClientOrderId));
    }

    /**
     * 按交易所订单 ID 或客户端 ID 精确查询保护单状态。
     */
    @Override
    public ProtectionOrderSnapshot queryProtectionOrder(Credential credential, Long orderId, String clientOrderId, String symbol) {
        return queryProtectionOrder(credential, orderId, clientOrderId, symbol, null);
    }

    @Override
    public ProtectionOrderSnapshot queryProtectionOrder(Credential credential, Long orderId, String clientOrderId, String symbol, Long intentCreatedAtEpochMillis) {
        requireCredential(credential);
        if ((orderId == null || orderId <= 0) && (clientOrderId == null || clientOrderId.isBlank())) {
            return queryProtectionOrderUnshared(credential, orderId, clientOrderId, symbol, intentCreatedAtEpochMillis);
        }
        ProtectionQueryKey key = new ProtectionQueryKey(credential, orderId, clientOrderId, symbol, intentCreatedAtEpochMillis);
        var created = new java.util.concurrent.CompletableFuture<ProtectionOrderSnapshot>();
        var existing = protectionQueries.putIfAbsent(key, created);
        if (existing != null) {
            return awaitProtectionQuery(existing);
        }
        try {
            ProtectionOrderSnapshot snapshot = queryProtectionOrderUnshared(credential, orderId, clientOrderId, symbol, intentCreatedAtEpochMillis);
            created.complete(snapshot);
            return snapshot;
        } catch (RuntimeException | Error failure) {
            created.completeExceptionally(failure);
            throw failure;
        } finally {
            protectionQueries.remove(key, created);
        }
    }

    private ProtectionOrderSnapshot queryProtectionOrderUnshared(Credential credential, Long orderId, String clientOrderId, String symbol,
                                                                   Long intentCreatedAtEpochMillis) {
        QueryProtectionTiming timing = new QueryProtectionTiming();
        QueryProtectionTiming previousTiming = protectionQueryTiming.get();
        protectionQueryTiming.set(timing);
        long totalStartedAt = System.nanoTime();
        try {
            com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAlgoOrderResponse data;
            long exactStartedAt = System.nanoTime();
            try {
                data = signedRead(credential, RestRequestScheduler.Kind.PROTECTION_VERIFY,
                    client -> client.queryAlgoOrder(orderId, clientOrderId, RECV_WINDOW_MILLIS).getData());
            } catch (com.binance.connector.client.common.ApiException ex) {
                timing.exactQueryNanos += System.nanoTime() - exactStartedAt;
                if (!isProtectionOrderAbsent(ex)) {
                    throw ex;
                }
                ActiveProtectionLookup active = queryActiveProtectionByIdentity(credential, orderId, clientOrderId, symbol);
                if (active.snapshot() != null) return active.snapshot();
                if (!active.historyAllowed()) return null;
                String responseMessage = null;
                try {
                    JsonObject error = com.google.gson.JsonParser.parseString(ex.getResponseBody()).getAsJsonObject();
                    responseMessage = error.has("msg") && !error.get("msg").isJsonNull() ? error.get("msg").getAsString() : null;
                } catch (RuntimeException ignored) {
                    // 错误码已确认是 -2013；消息解析失败不改变订单事实判断。
                }
                if (responseMessage != null) {
                    responseMessage = responseMessage.replace('\r', ' ').replace('\n', ' ');
                    responseMessage = responseMessage.substring(0, Math.min(responseMessage.length(), 300));
                }
                log.warn("Binance 条件单精确查询返回订单不存在，转查历史记录 runMode={} symbol={} clientAlgoId={} orderId={} httpStatus={} binanceCode={} message={}",
                    credential.runMode(), symbol, clientOrderId, orderId, ex.getCode(), errorCode(ex), responseMessage);
                // Binance 的精确查询可能已不再返回已结束的 Algo 单；历史记录必须按订单身份精确匹配。
                // 未命中只有在本地创建时间处于 3 天完整保留窗口且分页完整时才确认不存在，否则保持未知。
                return queryProtectionOrderHistoryTimed(credential, orderId, clientOrderId, symbol, intentCreatedAtEpochMillis, timing, active.absenceVerified());
            }
            timing.exactQueryNanos += System.nanoTime() - exactStartedAt;
            if (data == null) {
                ActiveProtectionLookup active = queryActiveProtectionByIdentity(credential, orderId, clientOrderId, symbol);
                if (active.snapshot() != null) return active.snapshot();
                return active.historyAllowed()
                    ? queryProtectionOrderHistoryTimed(credential, orderId, clientOrderId, symbol, intentCreatedAtEpochMillis, timing, active.absenceVerified()) : null;
            }
            String status = normalizeAlgoStatus(string(data, "getAlgoStatus"));
            return new ProtectionOrderSnapshot(string(data, "getSymbol"), number(data, "getAlgoId"), string(data, "getClientAlgoId"), status, string(data, "getSide"), string(data,
                "getPositionSide"), string(data, "getOrderType"), decimal(string(data, "getQuantity")), decimal(string(data, "getTriggerPrice")),
                instant(number(data, "getUpdateTime")), protectionExecutedQuantity(status, decimal(string(data, "getActualQty"))), nullableBoolean(data, "getReduceOnly"), nullableBoolean(data, "getClosePosition"), number(data, "getActualOrderId"),
                decimal(string(data, "getActualPrice")), instantNullable(number(data, "getCreateTime")), instantPositiveNullable(number(data, "getTriggerTime")), string(data, "getWorkingType"));
        } finally {
            long totalNanos = System.nanoTime() - totalStartedAt;
            long totalMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(totalNanos);
            if (totalMs >= 500L) {
                long schedulerQueueMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(timing.schedulerQueueNanos);
                long interceptorProceedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(timing.interceptorProceedNanos);
                long nonInterceptorMs = Math.max(0L, totalMs - schedulerQueueMs - interceptorProceedMs);
                log.warn("Binance 条件单精确查询耗时偏高 runMode={} symbol={} clientAlgoId={} orderId={} totalMs={} exactQueryMs={} historyQueryMs={} schedulerQueueMs={} interceptorProceedMs={} nonInterceptorMs={} requestCount={} networkRetryCount={} clockRetryCount={} transportFailureCount={} httpStatusCounts={} pathCounts={}",
                    credential.runMode(), symbol, clientOrderId, orderId, totalMs,
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(timing.exactQueryNanos),
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(timing.historyQueryNanos),
                    schedulerQueueMs, interceptorProceedMs, nonInterceptorMs, timing.requestCount,
                    timing.networkRetryCount, timing.clockRetryCount, timing.transportFailureCount, timing.httpStatusCounts, timing.pathCounts);
            }
            if (previousTiming == null) {
                protectionQueryTiming.remove();
            } else {
                protectionQueryTiming.set(previousTiming);
            }
        }
    }

    private record ActiveProtectionLookup(ProtectionOrderSnapshot snapshot, boolean absenceVerified, boolean historyAllowed) { }

    private ActiveProtectionLookup queryActiveProtectionByIdentity(Credential credential, Long orderId, String clientOrderId,
                                                                     String symbol) {
        if ((orderId == null || orderId <= 0) && (clientOrderId == null || clientOrderId.isBlank())
            || symbol == null || symbol.isBlank()) return new ActiveProtectionLookup(null, false, false);
        try {
            var rows = queryProtectionOrderSnapshots(credential, symbol.trim().toUpperCase(Locale.ROOT));
            // Do not turn an incomplete or contradictory symbol-scoped response into an empty result.
            if (rows.stream().anyMatch(row -> !hasExactOrderIdentity(symbol, null, null, row.algoId(), row.clientAlgoId(), row.symbol()))) {
                return new ActiveProtectionLookup(null, false, false);
            }
            var candidates = rows.stream().filter(row -> (orderId != null && orderId.equals(row.algoId()))
                || (clientOrderId != null && clientOrderId.equals(row.clientAlgoId()))).toList();
            if (candidates.isEmpty()) return new ActiveProtectionLookup(null, true, true);
            if (candidates.size() == 1) {
                var row = candidates.getFirst();
                if (hasExactOrderIdentity(symbol, orderId, clientOrderId, row.algoId(), row.clientAlgoId(), row.symbol())
                    && Set.of("NEW", "WORKING", "ACCEPTED").contains(row.status())) return new ActiveProtectionLookup(row, false, false);
            }
            log.warn("Binance 条件单活动列表存在定位冲突或待核实状态，保持未知 symbol={} orderId={} clientAlgoId={} candidates={}",
                symbol, orderId, clientOrderId, candidates.size());
        } catch (RuntimeException ex) {
            log.debug("Binance 条件单活动列表暂不可核验，仅允许已知交易所ID的历史正向核验 symbol={} orderId={} errorType={}",
                symbol, orderId, ex.getClass().getSimpleName());
            return new ActiveProtectionLookup(null, false, orderId != null && orderId > 0);
        }
        return new ActiveProtectionLookup(null, false, false);
    }

    private ProtectionOrderSnapshot awaitProtectionQuery(java.util.concurrent.CompletableFuture<ProtectionOrderSnapshot> future) {
        try {
            return future.join();
        } catch (java.util.concurrent.CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException runtimeFailure) {
                throw runtimeFailure;
            }
            if (failure.getCause() instanceof Error error) {
                throw error;
            }
            throw failure;
        }
    }

    private record ProtectionQueryKey(Credential credential, Long orderId, String clientOrderId, String symbol,
                                      Long intentCreatedAtEpochMillis) {
    }

    private ProtectionOrderSnapshot queryProtectionOrderHistoryTimed(Credential credential, Long orderId, String clientOrderId, String symbol,
                                                                        Long intentCreatedAtEpochMillis, QueryProtectionTiming timing, boolean activeAbsenceVerified) {
        long startedAt = System.nanoTime();
        try {
            return queryProtectionOrderHistory(credential, orderId, clientOrderId, symbol, intentCreatedAtEpochMillis, activeAbsenceVerified);
        } finally {
            timing.historyQueryNanos += System.nanoTime() - startedAt;
        }
    }

    private ProtectionOrderSnapshot queryProtectionOrderHistory(Credential credential, Long orderId, String clientOrderId, String symbol, Long intentCreatedAtEpochMillis, boolean activeAbsenceVerified) {
        if (symbol == null || symbol.isBlank()) {
            return null;
        }
        long exchangeOffsetMillis = exchangeTimeOffsetMillis(credential.runMode());
        long endTime = System.currentTimeMillis() + exchangeOffsetMillis;
        long recentStartTime = endTime - java.time.Duration.ofDays(7).toMillis() + 1;
        if (orderId != null && orderId > 0) {
            var response = signedRead(credential, RestRequestScheduler.Kind.PROTECTION_VERIFY,
                client -> client.queryAllAlgoOrders(symbol.trim().toUpperCase(Locale.ROOT), orderId, recentStartTime, endTime,
                    (long) ALGO_HISTORY_PAGE_SIZE, RECV_WINDOW_MILLIS));
            var data = response == null ? null : response.getData();
            ProtectionOrderSnapshot exact = findExactAlgoHistory(data, symbol, orderId, clientOrderId);
            if (exact != null) {
                return exact;
            }
            if (data != null && containsUnresolvedHistoryIdentity(data, symbol, orderId, clientOrderId)) return null;
        }
        // 仅在本地意图创建于最近 3 天内时，历史接口未命中才足以证明不存在。
        // 超出该窗口的已撤销/过期无成交 Algo 单可能已被 Binance 清理，必须保持 UNKNOWN。
        long intentStartTime = intentCreatedAtEpochMillis == null ? -1L : intentCreatedAtEpochMillis + exchangeOffsetMillis;
        // The offset measured now can differ from the offset at the original submission.
        // Search an additional signed-request window before the local intent, without adding a second REST call.
        long startTime = intentStartTime > recentStartTime && intentStartTime <= endTime
            ? Math.max(recentStartTime, intentStartTime - RECV_WINDOW_MILLIS) : recentStartTime;
        // Negative proof is valid only if the entire expanded range is still in the retention window.
        boolean absenceCanBeProven = activeAbsenceVerified && isProtectionHistoryAbsenceProvable(intentStartTime, endTime)
            && isProtectionHistoryAbsenceProvable(startTime, endTime);
        AlgoHistoryResult result = collectCompleteAlgoHistory(startTime, endTime, (from, to) -> {
            var response = signedRead(credential, RestRequestScheduler.Kind.PROTECTION_VERIFY,
                client -> client.queryAllAlgoOrders(symbol.trim().toUpperCase(Locale.ROOT), null, from, to,
                    (long) ALGO_HISTORY_PAGE_SIZE, RECV_WINDOW_MILLIS));
            return response == null ? null : response.getData();
        });
        // A full page at one millisecond resolution may still be truncated.
        // In that case absence and uniqueness are unknowable, so stay fail closed.
        if (!result.complete()) {
            log.warn("Binance 条件单历史查询未能完整覆盖，保持核验未知 runMode={} symbol={} clientAlgoId={} orderId={} historyComplete=false absenceProvable={}",
                credential.runMode(), symbol, clientOrderId, orderId, absenceCanBeProven);
            return null;
        }
        long clientAlgoIdMatches = result.orders().stream()
            .filter(item -> item != null && symbol.equalsIgnoreCase(item.getSymbol())
                && clientOrderId != null && clientOrderId.equals(item.getClientAlgoId()))
            .count();
        ProtectionOrderSnapshot exact = findExactAlgoHistory(result.orders(), symbol, orderId, clientOrderId);
        boolean identityUnresolved = exact == null && containsUnresolvedHistoryIdentity(result.orders(), symbol, orderId, clientOrderId);
        log.warn("Binance 条件单历史查询核验结果 runMode={} symbol={} clientAlgoId={} orderId={} historyComplete=true historyRecordCount={} clientAlgoIdMatches={} exactIdentityMatched={} absenceProvable={}",
            credential.runMode(), symbol, clientOrderId, orderId, result.orders().size(), clientAlgoIdMatches, exact != null,
            exact == null && absenceCanBeProven && !identityUnresolved);
        if (exact != null) {
            return exact;
        }
        if (identityUnresolved) {
            log.warn("Binance 条件单历史记录身份冲突或不完整，保持未知 symbol={} orderId={} clientAlgoId={}", symbol, orderId, clientOrderId);
            return null;
        }
        if (absenceCanBeProven) {
            throw new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException();
        }
        return null;
    }

    private static boolean containsUnresolvedHistoryIdentity(
        List<com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAllAlgoOrdersResponseInner> rows,
        String symbol, Long orderId, String clientOrderId) {
        // Called only when a unique exact match was not found. Any matching field or missing identity precludes absence.
        return rows.stream().anyMatch(row -> row == null
            || !hasExactOrderIdentity(symbol, null, null, row.getAlgoId(), row.getClientAlgoId(), row.getSymbol())
            || (orderId != null && orderId.equals(row.getAlgoId()))
            || (clientOrderId != null && clientOrderId.equals(row.getClientAlgoId())));
    }

    static boolean isProtectionHistoryAbsenceProvable(long intentCreatedAtEpochMillis, long nowEpochMillis) {
        return intentCreatedAtEpochMillis > 0 && intentCreatedAtEpochMillis <= nowEpochMillis
            && nowEpochMillis - intentCreatedAtEpochMillis < java.time.Duration.ofDays(3).toMillis();
    }

    static AlgoHistoryResult collectCompleteAlgoHistory(long startTime, long endTime,
                                                         java.util.function.BiFunction<Long, Long,
                                                             List<com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAllAlgoOrdersResponseInner>> query) {
        if (startTime < 0 || endTime < startTime || query == null) {
            return new AlgoHistoryResult(List.of(), false);
        }
        List<com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAllAlgoOrdersResponseInner> orders = new ArrayList<>();
        int[] queryCount = {0};
        boolean complete = collectAlgoHistoryRange(startTime, endTime, query, orders, queryCount);
        return new AlgoHistoryResult(complete ? List.copyOf(orders) : List.of(), complete);
    }

    private static boolean collectAlgoHistoryRange(long startTime, long endTime,
                                                    java.util.function.BiFunction<Long, Long,
                                                        List<com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAllAlgoOrdersResponseInner>> query,
                                                    List<com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAllAlgoOrdersResponseInner> orders,
                                                    int[] queryCount) {
        if (++queryCount[0] > ALGO_HISTORY_MAX_QUERIES) {
            return false;
        }
        List<com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAllAlgoOrdersResponseInner> page = query.apply(startTime, endTime);
        if (page == null) {
            return false;
        }
        if (page.size() < ALGO_HISTORY_PAGE_SIZE) {
            orders.addAll(page);
            return true;
        }
        if (startTime == endTime) {
            return false;
        }
        long middle = startTime + (endTime - startTime) / 2;
        return collectAlgoHistoryRange(startTime, middle, query, orders, queryCount)
            && collectAlgoHistoryRange(middle + 1, endTime, query, orders, queryCount);
    }

    record AlgoHistoryResult(List<com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAllAlgoOrdersResponseInner> orders, boolean complete) {
    }

    static ProtectionOrderSnapshot findExactAlgoHistory(
        List<com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAllAlgoOrdersResponseInner> data, String symbol, Long orderId, String clientOrderId) {
        if (data == null || symbol == null || symbol.isBlank() || orderId == null && (clientOrderId == null || clientOrderId.isBlank())) {
            return null;
        }
        var matches = data.stream().filter(item -> item != null && symbol.equalsIgnoreCase(item.getSymbol())
            && (orderId == null || orderId.equals(item.getAlgoId()))
            && (clientOrderId == null || clientOrderId.equals(item.getClientAlgoId()))).toList();
        if (matches.size() != 1) {
            return null;
        }
        var item = matches.getFirst();
        String status = normalizeAlgoStatus(item.getAlgoStatus());
        BigDecimal executedQuantity = status != null && Set.of("CANCELED", "EXPIRED", "REJECTED").contains(status) ? BigDecimal.ZERO : null;
        Long updateTime = item.getUpdateTime() == null ? item.getCreateTime() : item.getUpdateTime();
        return new ProtectionOrderSnapshot(item.getSymbol(), item.getAlgoId(), item.getClientAlgoId(), status, item.getSide(), item.getPositionSide(), item.getOrderType(),
            decimal(item.getQuantity()), decimal(item.getTriggerPrice()), instant(updateTime), executedQuantity, item.getReduceOnly(), item.getClosePosition(),
            number(item, "getActualOrderId"), decimal(item.getActualPrice()), instantNullable(item.getCreateTime()), instantPositiveNullable(number(item, "getTriggerTime")), item.getWorkingType());
    }

    private static boolean isProtectionOrderAbsent(com.binance.connector.client.common.ApiException exception) {
        try {
            JsonObject error = com.google.gson.JsonParser.parseString(exception.getResponseBody()).getAsJsonObject();
            return error.has("code") && error.get("code").getAsInt() == -2013;
        } catch (RuntimeException ignored) {
            // 无法解析的错误不能降级为“订单不存在”。
            return false;
        }
    }

    /**
     * 向交易所提交普通订单。
     */
    @Override
    public OrderResult placeOrder(OrderRequest request) {
        return placeOrder(request, null);
    }

    @Override
    public OrderResult placeGuardedOrder(OrderRequest request, java.util.function.BooleanSupplier dispatchApproval) {
        return placeOrder(request, java.util.Objects.requireNonNull(dispatchApproval));
    }

    private OrderResult placeOrder(OrderRequest request, java.util.function.BooleanSupplier dispatchApproval) {
        String timingMode = request.credential() == null ? null : request.credential().runMode();
        if (!request.live() || !org.dromara.quant.execution.TradeTimingTelemetry.enabled(timingMode)) {
            // Never let an unrelated nested LIVE/PAPER/unknown request inherit a TESTNET listener.
            try(var ignored = OrderWriteTiming.suppress()) { return placeOrderUnobserved(request, dispatchApproval); }
        }
        try (var timing = new OrderWriteTiming(timingMode,"/fapi/v1/order", request.clientOrderId())) {
            try {
                var result = placeOrderUnobserved(request, dispatchApproval);
                timing.returned();
                return result;
            } catch (RuntimeException failure) {
                timing.failed(failure instanceof OrderNotSentException ? "NOT_SENT"
                    : failure instanceof OrderRejectedException ? "REJECTED" : "UNKNOWN");
                throw failure;
            }
        }
    }

    private OrderResult placeOrderUnobserved(OrderRequest request, java.util.function.BooleanSupplier dispatchApproval) {
        if (!request.live()) {
            ExchangeTradingPort.requireDispatchApproval(dispatchApproval);
            return new OrderResult(null, request.clientOrderId(), "FILLED");
        }
        requireOrderDeadline(request);
        requireCredential(request.credential());
        Side side = Side.fromValue(request.side().toUpperCase());
        OrderType type = OrderType.fromValue(request.type().toUpperCase());
        NewOrderRequest order =
            new NewOrderRequest().symbol(request.symbol()).side(side).type(type).quantity(request.quantity().doubleValue()).newClientOrderId(request.clientOrderId()).newOrderRespType(NewOrderRespType.RESULT);
        if (request.positionSide() != null && !request.positionSide().isBlank()) {
            order.positionSide(request.positionSide().toUpperCase());
        }
        if (request.price() != null) {
            order.price(request.price().doubleValue());
        }
        if (request.reduceOnly() && !hedgePositionSide(request.positionSide())) {
            order.reduceOnly(ReduceOnly.TRUE);
        }
        // api() 内含限流排队和时间同步；准备结束后仍必须检查原始信号截止时间。
        DerivativesTradingUsdsFuturesRestApi client;
        // Captured only by this independent SDK client, never by a shared or thread-local request.
        var rejectedBeforeSend = new java.util.concurrent.atomic.AtomicReference<OrderNotSentException>();
        try {
            // Existing exposure must not wait behind ordinary bulk reads. Keep the
            // regular order HTTP client, timeout, no-replay and physical-send fence unchanged.
            boolean market = "MARKET".equalsIgnoreCase(request.type());
            boolean testnet = "TESTNET".equalsIgnoreCase(request.credential().runMode());
            boolean priorityClose = market && request.reduceOnly() && (testnet || "LIVE".equalsIgnoreCase(request.credential().runMode()));
            boolean priorityEntry = market && testnet && !request.reduceOnly() && request.validUntil() != null;
            client = dispatchApproval == null && !priorityClose && !priorityEntry ? api(request.credential()) :
                api(request.credential(), priorityClose ? RestRequestScheduler.Kind.PROTECTION_VERIFY
                    : priorityEntry ? RestRequestScheduler.Kind.TRADE : RestRequestScheduler.Kind.BACKGROUND, null, () -> {
                    try {
                        requireOrderDeadline(request);
                        ExchangeTradingPort.requireDispatchApproval(dispatchApproval);
                    } catch (OrderNotSentException ex) {
                        rejectedBeforeSend.set(ex);
                        throw ex;
                    }
                });
        } catch (RuntimeException ex) {
            throw new OrderNotSentException("交易请求准备失败，订单未发送");
        }
        requireOrderDeadline(request);
        ApiResponse<NewOrderResponse> response;
        try {
            response = client.newOrder(order);
        } catch (com.binance.connector.client.common.ApiException ex) {
            if (rejectedBeforeSend.get() != null) throw rejectedBeforeSend.get();
            Integer code = null;
            String message = null;
            try {
                JsonObject error = com.google.gson.JsonParser.parseString(ex.getResponseBody()).getAsJsonObject();
                code = error.get("code").getAsInt();
                message = error.get("msg").getAsString();
            } catch (RuntimeException ignored) {
            }
            if (request.reduceOnly() && ex.getCode() == 400 && Integer.valueOf(-2022).equals(code)) {
                throw new OrderRejectedException(code, message);
            }
            // A definitive USD-M margin rejection is not an ambiguous transport failure.
            // Scope the change to TESTNET opening requests; never release a close or LIVE ticket here.
            if ("TESTNET".equalsIgnoreCase(request.credential().runMode()) && !request.reduceOnly()
                && ex.getCode() == 400 && Integer.valueOf(-2019).equals(code)) {
                throw new OrderRejectedException(code, message);
            }
            // 只分类已知参数拒绝；503、网络超时及不明确响应仍交给UNKNOWN恢复。
            if (ex.getCode() == 400 && code != null && Set.of(-4023, -4004, -4005, -1111, -4164).contains(code)) {
                tradingRuleCache(request.credential().runMode()).invalidate();
                throw new OrderRejectedException(code, message);
            }
            throw requestFailure("PLACE_ORDER", ex);
        } catch (RuntimeException ex) {
            if (rejectedBeforeSend.get() != null) throw rejectedBeforeSend.get();
            // The shared interceptor throws RequestDeferredException before chain.proceed(),
            // so this order HTTP request was definitely not sent. All other runtime failures
            // remain ambiguous because the SDK may already have written the request.
            throw classifyOrderDispatchFailure(ex);
        }
        NewOrderResponse data = response.getData();
        return new OrderResult(data.getOrderId(), data.getClientOrderId(), data.getStatus());
    }

    static RuntimeException classifyOrderDispatchFailure(RuntimeException ex) {
        if (ex instanceof org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException deferred) {
            return new OrderNotSentException("REST 调度器在下单 HTTP 请求发送前拒绝派发，订单未发送；请退避 " + deferred.retryAfterMillis() + "ms");
        }
        return ex;
    }

    /**
     * 撤销交易所普通订单。
     */
    @Override
    public void cancelOrder(CancelOrderRequest request) {
        if (!request.live()) {
            return;
        }
        requireCredential(request.credential());
        api(request.credential(), true).cancelOrder(request.symbol(), request.orderId(), request.clientOrderId(), RECV_WINDOW_MILLIS);
    }

    /**
     * 提交交易所条件/保护订单。
     */
    @Override
    public ProtectionOrderResult placeProtectionOrder(ProtectionOrderRequest request) {
        String timingMode = request.credential() == null ? null : request.credential().runMode();
        if (!request.live() || !org.dromara.quant.execution.TradeTimingTelemetry.enabled(timingMode)) {
            // Never let an unrelated nested LIVE/PAPER/unknown request inherit a TESTNET listener.
            try(var ignored = OrderWriteTiming.suppress()) { return placeProtectionOrderUnobserved(request); }
        }
        try (var timing = new OrderWriteTiming(timingMode,"/fapi/v1/algoOrder", request.clientOrderId())) {
            try {
                var result = placeProtectionOrderUnobserved(request);
                timing.returned();
                return result;
            } catch (RuntimeException failure) {
                timing.failed(failure instanceof OrderNotSentException ? "NOT_SENT"
                    : failure instanceof OrderRejectedException ? "REJECTED" : "UNKNOWN");
                throw failure;
            }
        }
    }

    private ProtectionOrderResult placeProtectionOrderUnobserved(ProtectionOrderRequest request) {
        if (request.closePosition() && (!request.live() || request.credential() == null
            || !"TESTNET".equalsIgnoreCase(request.credential().runMode())
            || !"STOP_MARKET".equalsIgnoreCase(request.orderType()) || !"MARK_PRICE".equalsIgnoreCase(request.workingType())
            || request.quantity() != null || request.stopPrice() == null || request.stopPrice().signum() <= 0
            || !("LONG".equalsIgnoreCase(request.positionSide()) && "SELL".equalsIgnoreCase(request.side())
                || "SHORT".equalsIgnoreCase(request.positionSide()) && "BUY".equalsIgnoreCase(request.side())))) {
            throw new OrderNotSentException("仅允许显式启用的TESTNET整腿MARK硬止损，且不得包含固定数量");
        }
        if (!request.live()) {
            return new ProtectionOrderResult(null, request.clientOrderId(), "PAPER_ACCEPTED");
        }
        requireCredential(request.credential());
        WorkingType workingType = switch (request.workingType() == null ? "CONTRACT_PRICE" : request.workingType().toUpperCase()) {
            case "MARK_PRICE" -> WorkingType.MARK_PRICE;
            case "CONTRACT_PRICE" -> WorkingType.CONTRACT_PRICE;
            default -> throw new IllegalArgumentException("不支持的保护单触发价格类型: " + request.workingType());
        };
        NewAlgoOrderRequest algo =
            new NewAlgoOrderRequest().algoType(AlgoType.CONDITIONAL).symbol(request.symbol()).side(Side.fromValue(request.side().toUpperCase())).type(OrderType.fromValue((request.orderType() == null ? "STOP_MARKET" : request.orderType()).toUpperCase())).triggerPrice(request.stopPrice().doubleValue()).workingType(workingType).clientAlgoId(request.clientOrderId());
        if (request.positionSide() != null && !request.positionSide().isBlank()) {
            algo.positionSide(request.positionSide().toUpperCase());
        }
        if (request.closePosition()) {
            algo.closePosition(ClosePosition.TRUE);
        } else {
            algo.quantity(request.quantity().doubleValue());
            if (!hedgePositionSide(request.positionSide())) algo.reduceOnly(ReduceOnly.TRUE);
        }
        DerivativesTradingUsdsFuturesRestApi client;
        try {
            client = api(request.credential(), true);
        } catch (RuntimeException ex) {
            // Clock/client preparation cannot have sent this Algo order.
            throw new OrderNotSentException("保护单交易请求准备失败，订单未发送");
        }
        ApiResponse<NewAlgoOrderResponse> response;
        try {
            response = client.newAlgoOrder(algo);
        } catch (RuntimeException ex) {
            // 与普通订单保持一致：调度器在 HTTP 请求发送前延期时，明确标记为未发送，不能占用 UNKNOWN 派发锁。
            RuntimeException dispatchFailure = classifyOrderDispatchFailure(ex);
            if (dispatchFailure instanceof OrderNotSentException) {
                throw dispatchFailure;
            }
            var error = apiError(ex);
            Integer code = error == null ? null : errorCode(error);
            // A single explicit 400/-4130 for a TESTNET hedge STOP is a conflict rejection,
            // not a lost response; never classify 5xx or a transport error as rejected.
            if (error != null && error.getCode() == 400 && Integer.valueOf(-4130).equals(code)
                && "TESTNET".equalsIgnoreCase(request.credential().runMode())
                && "STOP_MARKET".equalsIgnoreCase(request.orderType())
                && hedgePositionSide(request.positionSide())) {
                throw new OrderRejectedException(code, "同一持仓方向已有冲突的整腿保护委托");
            }
            // A native whole-leg STOP rejected because no position exists has not created an Algo.
            if (error != null && error.getCode() == 400 && Integer.valueOf(-4509).equals(code)
                && "TESTNET".equalsIgnoreCase(request.credential().runMode()) && request.closePosition()
                && "STOP_MARKET".equalsIgnoreCase(request.orderType()) && hedgePositionSide(request.positionSide())) {
                throw new OrderRejectedException(code, "No open position for native whole-leg protection");
            }
            if (error != null && error.getCode() == 400 && code != null && Set.of(-4023, -4004, -4005, -1111, -4164, -4014, -2021).contains(code)) {
                if (code != -2021) {
                    tradingRuleCache(request.credential().runMode()).invalidate();
                }
                String rejectionMessage = code == -2021
                    ? "保护单触发条件已满足或越过，无法挂入"
                    : "保护单参数被交易所明确拒绝";
                throw new OrderRejectedException(code, rejectionMessage);
            }
            throw requestFailure("PLACE_PROTECTION_ORDER", ex);
        }
        NewAlgoOrderResponse data = response.getData();
        return new ProtectionOrderResult(data.getAlgoId(), data.getClientAlgoId(), normalizeAlgoStatus(data.getAlgoStatus()));
    }

    /**
     * 撤销交易所条件/保护订单。
     */
    @Override
    public void cancelProtectionOrder(CancelProtectionOrderRequest request) {
        if (!request.live()) {
            return;
        }
        if (request.orderId() == null && (request.clientOrderId() == null || request.clientOrderId().isBlank())) {
            throw new IllegalArgumentException("撤销保护单必须指定 orderId 或 clientOrderId");
        }
        requireCredential(request.credential());
        api(request.credential(), true).cancelAlgoOrder(request.orderId(), request.clientOrderId(), RECV_WINDOW_MILLIS);
    }

    /**
     * 订阅账户私有事件流。
     */
    @Override
    public UserDataStreamSession subscribeUserData(Credential credential, Consumer<UserDataEvent> listener) {
        requireCredential(credential);
        String listenKey;
        try {
            listenKey = api(credential, RestRequestScheduler.Kind.ACCOUNT).startUserDataStream().getData().getListenKey();
        } catch (RuntimeException ex) {
            throw requestFailure("START_USER_DATA_STREAM", ex);
        }
        if (listenKey == null || listenKey.isBlank()) {
            throw new IllegalStateException("Binance 用户数据流未返回 listenKey");
        }
        boolean testnet = "TESTNET".equalsIgnoreCase(credential.runMode());
        String base = testnet ? properties.getBinance().getTestnetUserDataStreamUrl() : "wss://fstream.binance.com/private/ws/";
        Consumer<String> events = text -> listener.accept(parseUserDataEvent(text));
        Runnable connected = () -> listener.accept(new UserDataEvent("CONNECTED", Instant.now(), null));
        Runnable disconnected = () -> listener.accept(new UserDataEvent("DISCONNECTED", Instant.now(), null));
        if (sdkStreamsEnabled()) {
            try {
                requireSdkStreamsCanConnect();
                // SDK userData(listenKey) subscribes via /private/stream (not the legacy /private/ws/{key} endpoint).
                String sdkBase = base.endsWith("/private/ws/") ? base.substring(0, base.length() - "/private/ws/".length()) + "/stream" : base;
                BinanceSdkStreamTransport sdk = BinanceSdkStreamTransport.user(sdkBase, listenKey, events, disconnected, properties.getBinance().getSdkStreamBacklogLimit(),
                    properties.getProxy());
                StreamHandle managed = trackWebsocket(() -> {
                    sdk.close();
                    try {
                        api(credential).closeUserDataStream();
                    } catch (RuntimeException ignored) {
                    }
                }, disconnected);
                return new UserDataStreamSession(listenKey, Instant.now(), () -> keepAliveUserDataStream(credential), managed::close, sdk::connected);
            } catch (RuntimeException ex) {
                // The listenKey is still valid: SDK bootstrap failed before a usable session was returned.
                // Keep it for the raw socket, and downgrade the node so market and private streams agree.
                fallbackToRawWebsocketTransport(ex);
                log.error("Binance SDK 用户数据流初始化失败；此凭证将回退到 RAW_OKHTTP；errorType={}",
                    ex.getClass().getSimpleName());
            }
        }
        SocketConnection socket = new SocketConnection(base + listenKey, events, connected, disconnected);
        StreamHandle managed = trackWebsocket(() -> {
            socket.close();
            try {
                api(credential).closeUserDataStream();
            } catch (RuntimeException ignored) {
            }
        }, disconnected);
        return new UserDataStreamSession(listenKey, Instant.now(), () -> keepAliveUserDataStream(credential), managed::close, socket.connected::get);
    }

    private void keepAliveUserDataStream(Credential credential) {
        try {
            api(credential, RestRequestScheduler.Kind.ACCOUNT).keepaliveUserDataStream();
        } catch (RuntimeException ex) {
            throw requestFailure("KEEPALIVE_USER_DATA_STREAM", ex);
        }
    }

    private UserDataEvent parseUserDataEvent(String text) {
        JsonObject json = gson.fromJson(text, JsonObject.class);
        String type = json.has("e") ? json.get("e").getAsString() : "UNKNOWN";
        Instant time = json.has("E") ? Instant.ofEpochMilli(json.get("E").getAsLong()) : Instant.now();
        return new UserDataEvent(type, time, text, Instant.now(), parseOrderFill(json));
    }

    private static ExchangeGateway.OrderFill parseOrderFill(JsonObject json) {
        if (!json.has("o") || !json.get("o").isJsonObject()) {
            return null;
        }
        JsonObject order = json.getAsJsonObject("o");
        if (!order.has("x") || !"TRADE".equalsIgnoreCase(order.get("x").getAsString())) {
            return null;
        }
        if (!order.has("s") || !order.has("i") || !order.has("t") || !order.has("S")
            || !order.has("l") || !order.has("z") || !order.has("L") || !order.has("T")) {
            return null;
        }
        try {
            String symbol = order.get("s").getAsString();
            long orderId = order.get("i").getAsLong();
            long tradeId = order.get("t").getAsLong();
            String side = order.get("S").getAsString();
            String positionSide = order.has("ps") ? order.get("ps").getAsString() : null;
            BigDecimal quantity = order.get("l").getAsBigDecimal();
            BigDecimal cumulativeQuantity = order.get("z").getAsBigDecimal();
            BigDecimal price = order.get("L").getAsBigDecimal();
            Instant time = Instant.ofEpochMilli(order.get("T").getAsLong());
            if (symbol.isBlank() || orderId <= 0 || tradeId <= 0
                || !("BUY".equalsIgnoreCase(side) || "SELL".equalsIgnoreCase(side))
                || quantity.signum() <= 0 || cumulativeQuantity.compareTo(quantity) < 0
                || price.signum() <= 0) {
                return null;
            }
            return new ExchangeGateway.OrderFill(symbol, orderId, tradeId, side, positionSide,
                quantity, cumulativeQuantity, price, time);
        } catch (RuntimeException invalidFill) {
            return null;
        }
    }

    /**
     * 公开行情仅选择环境，不携带账户签名或密钥。
     */
    private DerivativesTradingUsdsFuturesRestApi marketApi(String runMode) {
        return new DerivativesTradingUsdsFuturesRestApi(marketRestClient(new ApiClient(restConfiguration(marketBaseUrl(runMode)))));
    }

    ApiClient marketRestClient(ApiClient client) {
        client.setHttpClient(restHttpClient(client.getHttpClient(), MARKET_REST_CONNECT_TIMEOUT_SECONDS, MARKET_REST_READ_TIMEOUT_SECONDS,
            MARKET_REST_CALL_TIMEOUT_SECONDS, RestRequestScheduler.Kind.BACKGROUND));
        return client;
    }

    ApiClient accountRestClient(ApiClient client) {
        return accountRestClient(client, RestRequestScheduler.Kind.ACCOUNT);
    }

    private ApiClient accountRestClient(ApiClient client, RestRequestScheduler.Kind kind) {
        client.setHttpClient(restHttpClient(client.getHttpClient(), ACCOUNT_REST_CONNECT_TIMEOUT_SECONDS, ACCOUNT_REST_READ_TIMEOUT_SECONDS,
            ACCOUNT_REST_CALL_TIMEOUT_SECONDS, kind));
        return client;
    }

    private okhttp3.OkHttpClient restHttpClient(okhttp3.OkHttpClient client, long connectSeconds, long readSeconds, long callSeconds) {
        return restHttpClient(client, connectSeconds, readSeconds, callSeconds, RestRequestScheduler.Kind.BACKGROUND);
    }

    private okhttp3.OkHttpClient restHttpClient(okhttp3.OkHttpClient client, long connectSeconds, long readSeconds, long callSeconds,
                                                RestRequestScheduler.Kind kind) {
        var builder = client.newBuilder().connectionPool(restPool).dispatcher(restDispatcher);
        if (OrderWriteTiming.observing()) builder.eventListenerFactory(OrderWriteTiming.wrap(client.eventListenerFactory()));
        // A logical order may encounter a transport-level HTTP follow-up even with SDK retries disabled.
        // Tag it before SDK interceptors so no later physical write can reuse the same order request.
        builder.interceptors().add(0, chain -> {
            var request = chain.request();
            String path = request.url().encodedPath();
            if (!isOrderWrite(request)) return chain.proceed(request);
            var attempt = new OrderWriteAttempt();
            request = request.newBuilder().tag(OrderWriteAttempt.class, attempt).build();
            try {
                return chain.proceed(request);
            } catch (java.io.IOException failure) {
                // A network interceptor runs before any order bytes can be written. An already-entered
                // attempt (including response timeout) remains UNKNOWN even if no response was received.
                if ("/fapi/v1/algoOrder".equals(path) && !attempt.sent.get()) {
                    throw new OrderNotSentException("保护单在物理发送前连接失败，订单未发送");
                }
                throw failure;
            }
        });
        builder.addNetworkInterceptor(chain -> {
            var attempt = chain.request().tag(OrderWriteAttempt.class);
            if (attempt == null && isOrderWrite(chain.request())) {
                // Never write an order after a downstream interceptor discarded its attempt identity.
                throw new java.net.ProtocolException("Missing order HTTP attempt identity; write refused");
            }
            if (attempt != null && !attempt.sent.compareAndSet(false, true)) {
                throw ambiguousOrderReplay(chain.request());
            }
            return chain.proceed(chain.request());
        });
        return builder.connectTimeout(connectSeconds, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(readSeconds, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(callSeconds, java.util.concurrent.TimeUnit.SECONDS)
            // Acquire a slot for every actual HTTP request, not merely when an SDK client is constructed.
            // Some SDK API objects issue multiple requests, so client-construction throttling is insufficient.
            .addInterceptor(chain -> {
                okhttp3.Request request = chain.request();
                var attempt = request.tag(OrderWriteAttempt.class);
                if (attempt != null && attempt.sent.get()) throw ambiguousOrderReplay(request);
                int requestWeight = restRequestWeight(request);
                // Account-wide protection enumeration is for periodic reconciliation or display.
                // Keep the existing signed-read client, timeouts, request cost and retry policy; only
                // move this 40-weight bulk GET out of the same FIFO as exact protection verification.
                RestRequestScheduler.Kind schedulingKind = scheduledKind(request, kind, requestWeight);
                long queueStarted = System.nanoTime();
                var orderWriteTiming = OrderWriteTiming.forRequest(request);
                if (orderWriteTiming != null) orderWriteTiming.queueStarted();
                try {
                    if (kind == RestRequestScheduler.Kind.TRADE && schedulingKind != kind) {
                        restScheduler.acquire(request.url().host(), schedulingKind, requestWeight, true);
                    } else if (kind == RestRequestScheduler.Kind.TRADE && "POST".equals(request.method())
                        && "/fapi/v1/order".equals(request.url().encodedPath())) {
                        // Time-sensitive TESTNET entry uses the trade lane but keeps the prior queue
                        // timeout; its original signal deadline is checked immediately before send.
                        restScheduler.acquire(request.url().host(), schedulingKind, requestWeight, false);
                    } else {
                        restScheduler.acquire(request.url().host(), schedulingKind, requestWeight);
                    }
                } catch (ExchangeMarketPort.RequestDeferredException deferred) {
                    if (orderWriteTiming != null) orderWriteTiming.queueDeferred();
                    QueryProtectionTiming protectionTiming = protectionQueryTiming.get();
                    if (protectionTiming != null) {
                        protectionTiming.schedulerQueueNanos += java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(deferred.waitedMillis());
                    }
                    log.warn("Binance REST 请求延期 host={} method={} path={} kind={} requestWeight={} reason={} queueSize={} queueSizes={} waitedMs={} retryAfterMs={}",
                        request.url().host(), request.method(), request.url().encodedPath(), deferred.kind(), requestWeight, deferred.reason(), deferred.queueSize(), java.util.Arrays.toString(deferred.queueSizes()), deferred.waitedMillis(), deferred.retryAfterMillis());
                    throw deferred;
                }
                if (orderWriteTiming != null) orderWriteTiming.queueGranted();
                long queueNanos = System.nanoTime() - queueStarted;
                long queueMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(queueNanos);
                ClockSyncTiming syncTiming = clockSyncTiming.get();
                QueryProtectionTiming protectionTiming = protectionQueryTiming.get();
                if (protectionTiming != null) {
                    protectionTiming.schedulerQueueNanos += queueNanos;
                }
                log.debug("Binance REST 获准执行 method={} path={} kind={} requestWeight={} queueMillis={} clockSync={}", request.method(), request.url().encodedPath(), schedulingKind, requestWeight, queueMillis, syncTiming != null);
                // Keep diagnostics out of the measured HTTP round trip.
                long requestStartedAt = System.currentTimeMillis();
                if (syncTiming != null) {
                    syncTiming.markRequestStarted(requestStartedAt, queueMillis);
                }
                long proceedStartedAt = System.nanoTime();
                okhttp3.Response response;
                try {
                    response = chain.proceed(chain.request());
                } catch (java.io.IOException | RuntimeException ex) {
                    if (protectionTiming != null) {
                        protectionTiming.recordTransportFailure(chain.request().url().encodedPath(), System.nanoTime() - proceedStartedAt);
                    }
                    throw ex;
                }
                long proceedNanos = System.nanoTime() - proceedStartedAt;
                long requestElapsedMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(proceedNanos);
                boolean terminalSnapshotRequest = "/fapi/v3/account".equals(request.url().encodedPath())
                    || "/fapi/v3/positionRisk".equals(request.url().encodedPath())
                    || "/fapi/v2/positionRisk".equals(request.url().encodedPath());
                if (queueMillis >= 250L) {
                    log.warn("Binance REST 请求排队等待偏高 host={} method={} path={} kind={} requestWeight={} queueMillis={} requestElapsedMillis={} status={} usedWeight1m={} schedulerState={}",
                        request.url().host(), request.method(), request.url().encodedPath(), schedulingKind, requestWeight, queueMillis,
                        requestElapsedMillis, response.code(), response.header("X-MBX-USED-WEIGHT-1M"), restScheduler.diagnostics());
                } else if (terminalSnapshotRequest) {
                    log.info("交易终端账户快照 REST 耗时 path={} kind={} requestWeight={} queueMillis={} requestElapsedMillis={} status={} usedWeight1m={}",
                        request.url().encodedPath(), schedulingKind, requestWeight, queueMillis, requestElapsedMillis,
                        response.code(), response.header("X-MBX-USED-WEIGHT-1M"));
                } else {
                    log.debug("Binance REST 响应 host={} method={} path={} kind={} requestWeight={} queueMillis={} requestElapsedMillis={} status={} usedWeight1m={}",
                        request.url().host(), request.method(), request.url().encodedPath(), schedulingKind, requestWeight, queueMillis,
                        requestElapsedMillis, response.code(), response.header("X-MBX-USED-WEIGHT-1M"));
                }
                if (protectionTiming != null) {
                    protectionTiming.recordResponse(chain.request().url().encodedPath(), response.code(), proceedNanos);
                }
                if (syncTiming != null) {
                    syncTiming.markResponseReceived(System.currentTimeMillis());
                }
                // Apply HTTP 418 cooldown/latch centrally so even SDK methods without a local
                // ApiException wrapper cannot leave the shared REST scheduler open.
                if (response.code() == 418 || response.code() == 429) {
                    String body = null;
                    if (response.code() == 418) {
                        try {
                            body = response.peekBody(64L * 1024L).string();
                        } catch (java.io.IOException inspectionFailure) {
                            // If the expiry cannot be inspected, fail closed instead of guessing.
                            restScheduler.blockUntilManualReset();
                            log.error("无法检查 Binance REST HTTP 418 的过期时间；REST 将保持关闭，直到运维人员重启。");
                        }
                    }
                    if (!restScheduler.isManuallyBlocked()) {
                        long retryAfterMillis = retryAfterMillis(response.code(), response.header("Retry-After"), body);
                        if (retryAfterMillis < 0L) {
                            restScheduler.blockUntilManualReset();
                            log.error("Binance REST HTTP 418 响应缺少可信的过期时间；REST 将保持关闭，直到运维人员重启。");
                        } else {
                            restScheduler.deferFor(retryAfterMillis);
                            log.warn("Binance REST 触发限流，已延后后续请求 status={} method={} path={} kind={} usedWeight1m={} retryAfterMs={}",
                                response.code(), response.request().method(), response.request().url().encodedPath(), kind,
                                response.header("X-MBX-USED-WEIGHT-1M"), retryAfterMillis);
                        }
                    }
                }
                // Capture Binance's actual rolling weight when exposed by the endpoint. This is
                // diagnostic telemetry for validating budgets; never infer a universal limit from it.
                String usedWeight = response.header("X-MBX-USED-WEIGHT-1M");
                if (usedWeight != null || response.code() == 418 || response.code() == 429) {
                    log.debug("Binance REST 响应 status={} kind={} usedWeight1m={} retryAfter={}", response.code(), kind, usedWeight,
                        response.header("Retry-After"));
                }
                return response;
            })
            .retryOnConnectionFailure(false).build();
    }

    private static boolean isOrderWrite(okhttp3.Request request) {
        String path = request.url().encodedPath();
        return "POST".equals(request.method()) && ("/fapi/v1/order".equals(path) || "/fapi/v1/algoOrder".equals(path));
    }

    private static final class OrderWriteAttempt {
        private final AtomicBoolean sent = new AtomicBoolean();
    }

    private static java.net.ProtocolException ambiguousOrderReplay(okhttp3.Request request) {
        // The first attempt may already have executed. This is UNKNOWN, never OrderNotSent.
        log.warn("Binance 订单 HTTP 重复物理派发已阻断，首笔结果须对账: path={}", request.url().encodedPath());
        return new java.net.ProtocolException("Order HTTP replay blocked after first physical attempt; outcome unknown");
    }

    /**
     * 根据凭证运行模式创建 Binance API 客户端。
     */

    /**
     * 按运行环境选择行情 REST 主机，不允许跨环境回退。
     */
    private String marketBaseUrl(String runMode) {
        return "TESTNET".equalsIgnoreCase(runMode) ? properties.getBinance().getTestnetUrl() : properties.getBinance().getBaseUrl();
    }

    /**
     * 将 Binance 的服务端时钟偏移应用于公开行情时间判定。
     */
    @Override
    public Long cachedExchangeTimeOffsetMillis(String runMode) {
        ClockOffset cached = clockOffsets.get(marketBaseUrl(runMode));
        return cached != null && isMarketClockOffsetCacheUsable(cached.updatedAt(), System.currentTimeMillis())
            ? cached.value() : null;
    }

    @Override
    public long exchangeTimeOffsetMillis(String runMode) {
        String baseUrl = marketBaseUrl(runMode);
        long now = System.currentTimeMillis();
        ClockOffset cached = clockOffsets.get(baseUrl);
        if (cached != null && isMarketClockOffsetCacheUsable(cached.updatedAt(), now)) {
            if (isClockOffsetRefreshDue(cached.updatedAt(), now)) {
                scheduleClockOffsetRefresh(baseUrl, cached.updatedAt());
            }
            return cached.value();
        }
        try {
            return clockOffset(baseUrl);
        } catch (RuntimeException ex) {
            if (!(ex instanceof ExchangeMarketPort.RequestDeferredException ||
                ex instanceof ExchangeMarketPort.RateLimitException)) {
                throw ex;
            }
            cached = clockOffsets.get(baseUrl);
            now = System.currentTimeMillis();
            if (cached == null || !isMarketClockOffsetCacheUsable(cached.updatedAt(), now)) {
                throw ex;
            }
            warnClockOffsetCacheFallback(baseUrl, cached, now);
            scheduleClockOffsetRefresh(baseUrl, cached.updatedAt());
            return cached.value();
        }
    }

    static boolean isMarketClockOffsetCacheUsable(long updatedAtMillis, long nowMillis) {
        long ageMillis = nowMillis - updatedAtMillis;
        return ageMillis >= 0L && ageMillis <= MAX_STALE_MARKET_CLOCK_OFFSET_MILLIS;
    }

    static boolean isClockOffsetRefreshDue(long updatedAtMillis, long nowMillis) {
        return nowMillis - updatedAtMillis >= CLOCK_OFFSET_REFRESH_MILLIS;
    }

    private void scheduleClockOffsetRefresh(String baseUrl, long observedUpdatedAt) {
        java.util.concurrent.atomic.AtomicBoolean inFlight = clockOffsetRefreshInFlight.computeIfAbsent(baseUrl,
            ignored -> new java.util.concurrent.atomic.AtomicBoolean());
        if (!inFlight.compareAndSet(false, true)) {
            return;
        }
        long now = System.currentTimeMillis();
        Long lastAttempt = clockOffsetRefreshAttempts.get(baseUrl);
        if (lastAttempt != null && now - lastAttempt < CLOCK_OFFSET_REFRESH_MILLIS) {
            inFlight.set(false);
            return;
        }
        clockOffsetRefreshAttempts.put(baseUrl, now);
        try {
            clockOffsetRefreshExecutor.execute(() -> {
                try {
                    refreshClockOffsetInBackground(baseUrl, observedUpdatedAt);
                } catch (RuntimeException ex) {
                    long failedAt = System.currentTimeMillis();
                    java.util.concurrent.atomic.AtomicBoolean shouldWarn = new java.util.concurrent.atomic.AtomicBoolean();
                    clockOffsetWarningTimes.compute(baseUrl, (ignored, lastWarning) -> {
                        if (lastWarning == null || failedAt - lastWarning >= CLOCK_OFFSET_REFRESH_MILLIS) {
                            shouldWarn.set(true);
                            return failedAt;
                        }
                        return lastWarning;
                    });
                    if (shouldWarn.get()) {
                        log.warn("Binance服务器时间偏移异步刷新失败，继续使用有效缓存: baseUrl={}, errorType={}",
                            baseUrl, ex.getClass().getSimpleName());
                    }
                } finally {
                    inFlight.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            inFlight.set(false);
            log.warn("Binance服务器时间偏移异步刷新任务未能提交: baseUrl={}", baseUrl);
        }
    }

    private void warnClockOffsetCacheFallback(String baseUrl, ClockOffset cached, long now) {
        java.util.concurrent.atomic.AtomicBoolean shouldWarn = new java.util.concurrent.atomic.AtomicBoolean();
        clockOffsetWarningTimes.compute(baseUrl, (ignored, lastWarning) -> {
            if (lastWarning == null || now - lastWarning >= CLOCK_OFFSET_REFRESH_MILLIS) {
                shouldWarn.set(true);
                return now;
            }
            return lastWarning;
        });
        if (shouldWarn.get()) {
            log.warn("Binance时间同步受限，暂用最近一次有效偏移并等待恢复: baseUrl={}, cacheAgeMs={}",
                baseUrl, now - cached.updatedAt());
        }
    }

    @jakarta.annotation.PreDestroy
    public void shutdownClockOffsetRefreshExecutor() {
        clockOffsetRefreshExecutor.shutdownNow();
    }

    private DerivativesTradingUsdsFuturesRestApi api(Credential credential) {
        return api(credential, RestRequestScheduler.Kind.BACKGROUND);
    }

    private DerivativesTradingUsdsFuturesRestApi api(Credential credential, boolean urgent) {
        return api(credential, urgent ? RestRequestScheduler.Kind.TRADE : RestRequestScheduler.Kind.BACKGROUND);
    }

    private DerivativesTradingUsdsFuturesRestApi api(Credential credential, RestRequestScheduler.Kind kind) {
        return api(credential, kind, null);
    }

    private DerivativesTradingUsdsFuturesRestApi api(Credential credential, RestRequestScheduler.Kind kind, Long signedReadOffset) {
        return api(credential, kind, signedReadOffset, null);
    }

    private DerivativesTradingUsdsFuturesRestApi api(Credential credential, RestRequestScheduler.Kind kind, Long signedReadOffset, Runnable orderApproval) {
        boolean testnet = credential != null && "TESTNET".equalsIgnoreCase(credential.runMode());
        ClientConfiguration config = restConfiguration(testnet ? properties.getBinance().getTestnetUrl() : properties.getBinance().getBaseUrl(), kind);
        if (credential != null) {
            SignatureConfiguration signature = new SignatureConfiguration();
            signature.setApiKey(credential.apiKey());
            signature.setSecretKey(credential.secretKey());
            config.setSignatureConfiguration(signature);
            long offset = signedReadOffset == null ? clockOffset(config.getUrl()) : signedReadOffset;
            ApiClient client = new ApiClient(config, new OffsetAuthenticationFactory(offset));
            if (orderApproval != null) {
                // This application interceptor is appended after the shared REST scheduler.
                // A rejection here is provably before the physical order request.
                restClient(client, kind);
                client.setHttpClient(client.getHttpClient().newBuilder().addInterceptor(chain -> {
                    if ("POST".equals(chain.request().method())
                        && "/fapi/v1/order".equals(chain.request().url().encodedPath())) {
                        orderApproval.run();
                    }
                    return chain.proceed(chain.request());
                }).build());
                return new DerivativesTradingUsdsFuturesRestApi(client);
            }
            return new DerivativesTradingUsdsFuturesRestApi(kind == RestRequestScheduler.Kind.ACCOUNT || kind == RestRequestScheduler.Kind.POSITION_VERIFY || kind == RestRequestScheduler.Kind.PROTECTION_VERIFY
                ? accountRestClient(client, kind) : restClient(client, kind));
        }
        ApiClient client = new ApiClient(config);
        return new DerivativesTradingUsdsFuturesRestApi(kind == RestRequestScheduler.Kind.ACCOUNT || kind == RestRequestScheduler.Kind.POSITION_VERIFY
            ? accountRestClient(client, kind) : restClient(client, kind));
    }

    ApiClient restClient(ApiClient client) {
        return restClient(client, RestRequestScheduler.Kind.BACKGROUND);
    }

    private ApiClient restClient(ApiClient client, RestRequestScheduler.Kind kind) {
        // 共享连接池，仍保留 SDK 的每请求签名与代理配置；有限超时避免阻塞本地风控。
        client.setHttpClient(restHttpClient(client.getHttpClient(), 3L, 3L, 5L, kind));
        return client;
    }

    /**
     * REST、公开行情和服务器时间请求使用相同的可选 HTTP 代理；未配置时由 SDK 直连。
     */
    ClientConfiguration restConfiguration(String baseUrl) {
        return restConfiguration(baseUrl, RestRequestScheduler.Kind.BACKGROUND);
    }

    private ClientConfiguration restConfiguration(String baseUrl, RestRequestScheduler.Kind kind) {
        ClientConfiguration config = new ClientConfiguration();
        config.setUrl(baseUrl);
        // SDK 默认会自动重试 429，容易放大 IP 权重；由上层低频调度和退避处理。
        config.setRetries(0);
        QuantProperties.Proxy proxy = properties.getProxy();
        if (proxy == null || (proxy.getHost() == null || proxy.getHost().isBlank()) && proxy.getPort() == null) {
            log.debug("Binance REST 请求未配置代理，使用直连: baseUrl={}", baseUrl);
            return config;
        }
        if (proxy.getHost() == null || proxy.getHost().isBlank() || proxy.getPort() == null || proxy.getPort() < 1 || proxy.getPort() > 65535) {
            throw new IllegalStateException("量化代理配置需要有效的 host 和 port");
        }
        config.setProxy(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(proxy.getHost().trim(), proxy.getPort())));
        //        log.info("Binance REST 请求启用 HTTP 代理: baseUrl={}, proxyHost={}, proxyPort={}", baseUrl, proxy.getHost().trim(), proxy.getPort());
        return config;
    }

    /**
     * 获取 Binance 服务器时间偏移。
     *
     * 估算必须使用 REST 调度器放行后、真正进入 HTTP 调用链的起始时间；
     * 若使用 SDK 调用前的时间，本地队列等待会被错误地当作网络 RTT，
     * 使中点偏向过去，并可能导致签名时间戳仍然超前于 Binance 服务器。
     */
    private long clockOffset(String baseUrl) {
        return clockOffsetSnapshot(baseUrl).value();
    }

    private ClockOffset clockOffsetSnapshot(String baseUrl) {
        long now = System.currentTimeMillis();
        ClockOffset cached = clockOffsets.get(baseUrl);
        if (cached != null && now - cached.updatedAt() < CLOCK_OFFSET_REFRESH_MILLIS) {
            return cached;
        }
        synchronized (clockOffsetRefreshLocks.computeIfAbsent(baseUrl, ignored -> new Object())) {
            // 等待中的线程必须再次检查缓存，不能重复发起同一轮刷新。
            cached = clockOffsets.get(baseUrl);
            if (cached != null && System.currentTimeMillis() - cached.updatedAt() < CLOCK_OFFSET_REFRESH_MILLIS) {
                return cached;
            }
            long refreshStartedAt = System.currentTimeMillis();
            // This single-flight refresh gates signed protection/order requests even if an account reader owns the lock.
            ClockSyncResult sync = synchronizeClock(baseUrl, RestRequestScheduler.Kind.PROTECTION_VERIFY);
            ClockOffset refreshed = ClockOffset.from(sync);
            ClockOffset effective = clockOffsets.compute(baseUrl, (ignored, current) ->
                current == null || current.updatedAt() < refreshed.updatedAt() ? refreshed : current);
            log.info("Binance 服务端时间偏移已刷新: baseUrl={}, offsetMillis={}, recvWindowMillis={}, syncElapsedMillis={}, schedulerQueueMillis={}, requestElapsedMillis={}",
                baseUrl, effective.value(), RECV_WINDOW_MILLIS, sync.responseReceivedAtMillis() - refreshStartedAt,
                sync.schedulerQueueMillis(), sync.responseReceivedAtMillis() - sync.requestStartedAtMillis());
            return effective;
        }
    }

    /**
     * 行情偏移后台刷新不持有签名请求使用的同步刷新锁，避免后台网络等待阻塞交易请求。
     */
    private void refreshClockOffsetInBackground(String baseUrl, long observedUpdatedAt) {
        ClockOffset cached = clockOffsets.get(baseUrl);
        if (cached != null && cached.updatedAt() > observedUpdatedAt) {
            return;
        }
        long refreshStartedAt = System.currentTimeMillis();
        ClockSyncResult sync = synchronizeClock(baseUrl, RestRequestScheduler.Kind.BACKGROUND);
        ClockOffset refreshed = ClockOffset.from(sync);
        clockOffsets.compute(baseUrl, (ignored, current) ->
            current == null || current.updatedAt() < refreshed.updatedAt() ? refreshed : current);
        log.info("Binance服务端时间偏移异步刷新完成: baseUrl={}, offsetMillis={}, syncElapsedMillis={}, schedulerQueueMillis={}, requestElapsedMillis={}",
            baseUrl, sync.offsetMillis(), sync.responseReceivedAtMillis() - refreshStartedAt,
            sync.schedulerQueueMillis(), sync.responseReceivedAtMillis() - sync.requestStartedAtMillis());
    }

    /** 强制刷新偏移；若其他并发请求已在本次请求后完成刷新，则复用其结果。 */
    private void refreshClockOffset(String baseUrl, long observedUpdatedAt) {
        synchronized (clockOffsetRefreshLocks.computeIfAbsent(baseUrl, ignored -> new Object())) {
            ClockOffset cached = clockOffsets.get(baseUrl);
            if (cached != null && cached.updatedAt() > observedUpdatedAt) {
                return;
            }
            long refreshStartedAt = System.currentTimeMillis();
            ClockSyncResult sync = synchronizeClock(baseUrl, RestRequestScheduler.Kind.PROTECTION_VERIFY);
            ClockOffset refreshed = ClockOffset.from(sync);
            ClockOffset effective = clockOffsets.compute(baseUrl, (ignored, current) ->
                current == null || current.updatedAt() < refreshed.updatedAt() ? refreshed : current);
            log.info("Binance 服务端时间偏移已强制刷新: baseUrl={}, offsetMillis={}, syncElapsedMillis={}, schedulerQueueMillis={}, requestElapsedMillis={}",
                baseUrl, effective.value(), sync.responseReceivedAtMillis() - refreshStartedAt,
                sync.schedulerQueueMillis(), sync.responseReceivedAtMillis() - sync.requestStartedAtMillis());
        }
    }

    /**
     * 发起一次带调度的 Binance 公共服务器时间请求，并从 HTTP 拦截器取得实际往返时间。
     */
    private ClockSyncResult synchronizeClock(String baseUrl, RestRequestScheduler.Kind kind) {
        ClientConfiguration config = restConfiguration(baseUrl, kind);
        ClockSyncTiming timing = new ClockSyncTiming();
        clockSyncTiming.set(timing);
        ApiResponse<CheckServerTimeResponse> response;
        try {
            response = new DerivativesTradingUsdsFuturesRestApi(restClient(new ApiClient(config), kind)).checkServerTime();
        } catch (RuntimeException ex) {
            throw requestFailure("CHECK_SERVER_TIME", ex);
        } finally {
            // 不让时间同步上下文泄漏到同线程后续的其他 REST 请求。
            clockSyncTiming.remove();
        }
        CheckServerTimeResponse data = response.getData();
        if (data == null || data.getServerTime() == null) {
            throw new IllegalStateException("无法获取 Binance 服务端时间");
        }
        long requestStartedAt = timing.requestStartedAtMillis();
        long responseReceivedAt = timing.responseReceivedAtMillis();
        if (requestStartedAt <= 0L || responseReceivedAt < requestStartedAt) {
            // 测量缺失时不回退到 SDK 调用前的时间，否则会重新引入排队偏差。
            throw new IllegalStateException("无法准确测量 Binance 服务器时间请求的 HTTP 往返时间");
        }
        long offset = estimateClockOffset(data.getServerTime(), requestStartedAt, responseReceivedAt);
        return new ClockSyncResult(offset, requestStartedAt, responseReceivedAt, timing.schedulerQueueMillis());
    }

    /**
     * 使用 HTTP 请求真正开始到收到响应之间的中点估算时钟偏移。
     * 包含 SDK 调用前的本地排队时间会产生偏差，因此调用方不能传入排队前的时间戳。
     */
    static long estimateClockOffset(long serverTimeMillis, long requestStartedAtMillis, long responseReceivedAtMillis) {
        if (requestStartedAtMillis <= 0L || responseReceivedAtMillis < requestStartedAtMillis) {
            throw new IllegalArgumentException("服务器时间采样的 HTTP 时间区间无效");
        }
        long localMidpoint = requestStartedAtMillis + (responseReceivedAtMillis - requestStartedAtMillis) / 2L;
        return serverTimeMillis - localMidpoint;
    }

    /**
     * 在同一进程内限制 REST 请求启动速率。
     */

    /** Separate one-flight rule refresh per environment. Rejection invalidation never waits for REST. */
    static final class TradingRuleCache {
        private record Rules(long expiresAt, Map<String, SymbolRule> bySymbol) { }
        private record Revision(Rules rules) { }
        private final java.util.concurrent.atomic.AtomicReference<Revision> revision =
            new java.util.concurrent.atomic.AtomicReference<>(new Revision(null));

        SymbolRule get(String environment, String symbol, java.util.function.Supplier<ExchangeInfo> load) {
            Revision observed = revision.get();
            Rules rules = observed.rules();
            if (rules == null || rules.expiresAt() <= System.currentTimeMillis()) {
                synchronized (this) {
                    observed = revision.get();
                    rules = observed.rules();
                    if (rules == null || rules.expiresAt() <= System.currentTimeMillis()) {
                        long expiresAt = System.currentTimeMillis() + 60_000L;
                        // Preserve case-insensitive first-match semantics, including non-ASCII symbols.
                        var index = new java.util.TreeMap<String, SymbolRule>(String.CASE_INSENSITIVE_ORDER);
                        for (SymbolRule rule : load.get().symbols()) {
                            index.putIfAbsent(rule.symbol(), rule);
                        }
                        rules = new Rules(expiresAt, java.util.Collections.unmodifiableMap(index));
                        if (!revision.compareAndSet(observed, new Revision(rules))) {
                            throw new IllegalStateException("Trading rules invalidated during refresh; retry with current rules");
                        }
                    }
                }
            }
            SymbolRule rule = symbol == null ? null : rules.bySymbol().get(symbol);
            if (rule == null) throw new ExchangeMarketPort.UnsupportedTradingSymbolException(environment, symbol);
            return rule;
        }

        void invalidate() {
            revision.set(new Revision(null));
        }
    }

    /**
     * Binance 服务器时间偏移缓存。
     *
     * @param value     内部状态值
     * @param updatedAt 最后更新时间
     */
    private record ClockOffset(long value, long updatedAt, long serverTimeFloor, long observedAtNanos) {
        static ClockOffset from(ClockSyncResult sync) {
            long midpoint = sync.requestStartedAtMillis()
                + (sync.responseReceivedAtMillis() - sync.requestStartedAtMillis()) / 2L;
            // The server timestamp predates receipt; anchoring to later monotonic time is conservative.
            return new ClockOffset(sync.offsetMillis(), sync.responseReceivedAtMillis(),
                midpoint + sync.offsetMillis(), System.nanoTime());
        }

        long conservativeServerTime(long nowNanos) {
            long elapsed = nowNanos - observedAtNanos;
            if (elapsed < 0 || elapsed > java.util.concurrent.TimeUnit.MINUTES.toNanos(5)) return Long.MIN_VALUE;
            long millis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(elapsed);
            // Allow ordinary clock drift and rounding; never extrapolate from a wall-clock jump.
            return serverTimeFloor + millis - (millis + 999L) / 1000L - 1L;
        }
    }

    /** If the clock is unavailable, only a successor row establishes finality. */
    private long marketClockFloorBeforeRead(String runMode) {
        try {
            exchangeTimeOffsetMillis(runMode);
            ClockOffset clock = clockOffsets.get(marketBaseUrl(runMode));
            return clock == null ? Long.MIN_VALUE : clock.conservativeServerTime(System.nanoTime());
        } catch (RuntimeException unavailable) {
            log.debug("Kline clock not verified; last row remains unconfirmed runMode={} errorType={}", runMode,
                unavailable.getClass().getSimpleName());
            return Long.MIN_VALUE;
        }
    }

    /** 单次服务器时间同步的 HTTP 时序采样。 */
    private record ClockSyncResult(long offsetMillis, long requestStartedAtMillis, long responseReceivedAtMillis,
                                   long schedulerQueueMillis) {
    }

    /** 当前精确条件单查询的 REST 时序统计；仅在对应调用线程内累积。 */
    private static final class QueryProtectionTiming {
        private long exactQueryNanos;
        private long historyQueryNanos;
        private long schedulerQueueNanos;
        private long interceptorProceedNanos;
        private int requestCount;
        private int networkRetryCount;
        private int clockRetryCount;
        private int transportFailureCount;
        private final Map<Integer, Integer> httpStatusCounts = new LinkedHashMap<>();
        private final Map<String, Integer> pathCounts = new LinkedHashMap<>();

        private void recordResponse(String path, int status, long elapsedNanos) {
            requestCount++;
            interceptorProceedNanos += elapsedNanos;
            pathCounts.merge(path, 1, Integer::sum);
            httpStatusCounts.merge(status, 1, Integer::sum);
        }

        private void recordTransportFailure(String path, long elapsedNanos) {
            requestCount++;
            transportFailureCount++;
            interceptorProceedNanos += elapsedNanos;
            pathCounts.merge(path, 1, Integer::sum);
        }
    }

    /** 由 REST 拦截器在调度放行及响应到达时填充。 */
    private static final class ClockSyncTiming {
        private volatile long requestStartedAtMillis;
        private volatile long responseReceivedAtMillis;
        private volatile long schedulerQueueMillis;

        private void markRequestStarted(long timestampMillis, long queueMillis) {
            requestStartedAtMillis = timestampMillis;
            schedulerQueueMillis = queueMillis;
        }

        private void markResponseReceived(long timestampMillis) {
            responseReceivedAtMillis = timestampMillis;
        }

        private long requestStartedAtMillis() {
            return requestStartedAtMillis;
        }

        private long responseReceivedAtMillis() {
            return responseReceivedAtMillis;
        }

        private long schedulerQueueMillis() {
            return schedulerQueueMillis;
        }
    }

    /**
     * 支持服务器时间偏移的 Binance 鉴权工厂。
     */
    private static final class OffsetAuthenticationFactory extends BinanceAuthenticationFactory {
        /**
         * Binance 服务器时间偏移。
         */
        private final long offset;

        /**
         * 创建带服务器时间偏移支持的 Binance 鉴权工厂。
         */
        private OffsetAuthenticationFactory(long offset) {
            this.offset = offset;
        }

        /**
         * 创建带服务器时间偏移的 Binance 鉴权实现。
         */
        @Override
        public Authentication getAuthentication(SignatureConfiguration configuration) {
            SignatureGenerator generator = new SignatureGeneratorFactory().getSignatureGenerator(configuration);
            return generator == null ? null : new OffsetSignatureAuthentication(configuration.getApiKey(), generator, offset);
        }
    }

    /**
     * 在 Binance 签名参数中应用服务器时间偏移的鉴权实现。
     */
    private static final class OffsetSignatureAuthentication extends BinanceBaseAuthentication {
        /**
         * 交易所 API Key。
         */
        private final String apiKey;
        /**
         * Binance 请求签名生成器。
         */
        private final SignatureGenerator generator;
        /**
         * Binance 服务器时间偏移。
         */
        private final long offset;

        /**
         * 创建应用服务器时间偏移的 Binance 签名鉴权器。
         */
        private OffsetSignatureAuthentication(String apiKey, SignatureGenerator generator, long offset) {
            this.apiKey = apiKey;
            this.generator = generator;
            this.offset = offset;
        }

        /**
         * 在签名参数中应用服务器时间偏移。
         */
        @Override
        public void applyToParams(List<Pair> queryParams, Map<String, String> headerParams, Map<String, String> cookieParams, String payload, String method, URI uri) {
            headerParams.put("X-MBX-APIKEY", apiKey);
            queryParams.add(new Pair("timestamp", String.valueOf(System.currentTimeMillis() + offset)));
            String input = joinQueryParameters(queryParams);
            if (requiresRequestBody(method) && payload != null && !payload.isEmpty()) {
                input += payload;
            }
            try {
                queryParams.add(new Pair("signature", generator.signAsString(input)));
            } catch (CryptoException ex) {
                throw new IllegalStateException("Binance 请求签名失败", ex);
            }
        }
    }

    private final class StreamHandle {
        private final Runnable closeTransport;
        private final Runnable notifyDisconnected;
        private final AtomicBoolean stopped = new AtomicBoolean();

        StreamHandle(Runnable closeTransport, Runnable notifyDisconnected) {
            this.closeTransport = closeTransport;
            this.notifyDisconnected = notifyDisconnected;
        }

        void close() {
            if (stopped.compareAndSet(false, true)) {
                activeWebsocketStreams.remove(this);
                try {
                    closeTransport.run();
                } catch (RuntimeException ex) {
                    log.warn("Binance WebSocket 关闭失败：{}", ex.getClass().getSimpleName());
                }
            }
        }

        void reconnect() {
            if (stopped.get()) {
                return;
            }
            close();
            try {
                notifyDisconnected.run();
            } catch (RuntimeException ex) {
                log.warn("Binance WebSocket 重连通知发送失败");
            }
        }
    }

    /**
     * OkHttp 负责 ping/pong；重连、补偿及消费隔离统一由 Hub 管理。
     */
    private final class SocketConnection extends okhttp3.WebSocketListener implements AutoCloseable {
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean connected = new AtomicBoolean();
        private final Consumer<String> messages;
        private final Runnable connectedNotification;
        private final Runnable disconnected;
        private final okhttp3.WebSocket socket;

        private SocketConnection(String url, Consumer<String> messages, Runnable disconnected) {
            this(url, messages, () -> { }, disconnected);
        }

        private SocketConnection(String url, Consumer<String> messages, Runnable connectedNotification, Runnable disconnected) {
            this.messages = messages;
            this.connectedNotification = connectedNotification;
            this.disconnected = disconnected;
            var builder =
                new okhttp3.OkHttpClient.Builder().connectionPool(restPool).dispatcher(restDispatcher).connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS).readTimeout(0,
                    java.util.concurrent.TimeUnit.SECONDS).pingInterval(20, java.util.concurrent.TimeUnit.SECONDS).retryOnConnectionFailure(false);
            QuantProperties.Proxy proxy = properties.getProxy();
            if (proxy != null && proxy.getHost() != null && !proxy.getHost().isBlank() && proxy.getPort() != null) {
                builder.proxy(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(proxy.getHost(), proxy.getPort())));
            }
            socket = builder.build().newWebSocket(new okhttp3.Request.Builder().url(url).build(), this);
        }

        @Override
        public void onOpen(okhttp3.WebSocket socket, okhttp3.Response response) {
            if (closed.get()) {
                socket.close(1000, null);
                return;
            }
            connected.set(true);
            try {
                connectedNotification.run();
            } catch (RuntimeException ex) {
                fail();
                socket.cancel();
            }
        }

        @Override
        public void onMessage(okhttp3.WebSocket socket, String text) {
            if (closed.get()) {
                return;
            }
            try {
                messages.accept(text);
            } catch (RuntimeException ex) {
                // 不输出私有事件正文/URL，防止 listenKey 或账户信息进入错误日志。
                log.warn("Binance WebSocket 事件处理失败: {}", ex.getClass().getSimpleName());
                fail();
                socket.cancel();
            }
        }

        @Override
        public void onFailure(okhttp3.WebSocket socket, Throwable failure, okhttp3.Response response) {
            // socket.cancel() 会异步触发 onFailure；主动关闭的旧连接不应当产生误导性 WARN。
            // 非预期失败必须继续向 Hub 发送断线事件，以触发重连、REST 补偿和交易门控。
            if (closed.get()) {
                return;
            }
            log.warn("Binance WebSocket传输失败: errorType={}, httpStatus={}, wasConnected={}", failure.getClass().getSimpleName(), response == null ? null : response.code(),
                connected.get());
            fail();
        }

        @Override
        public void onClosing(okhttp3.WebSocket socket, int code, String reason) {
            socket.close(code, null);
            fail();
        }

        private void fail() {
            connected.set(false);
            if (closed.compareAndSet(false, true)) {
                disconnected.run();
            }
        }

        @Override
        public void close() {
            closed.set(true);
            connected.set(false);
            socket.cancel();
        }
    }
}

