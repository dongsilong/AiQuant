package org.dromara.quant.exchange;

import java.util.List;

/**
 * 交易所订单/成交端口。
 */
public interface ExchangeTradingPort {
    List<ExchangeGateway.OrderSnapshot> queryOrders(ExchangeGateway.Credential credential, String symbol);

    ExchangeGateway.OrderSnapshot queryOrder(ExchangeGateway.Credential credential, String symbol, Long orderId, String clientOrderId);

    /** Exact, newly filled strategy order verification on the protection-critical path. */
    default ExchangeGateway.OrderSnapshot queryOrderForProtection(ExchangeGateway.Credential credential, String symbol, Long orderId, String clientOrderId) {
        return queryOrder(credential, symbol, orderId, clientOrderId);
    }

    List<ExchangeGateway.OrderSnapshot> queryOrderHistory(ExchangeGateway.Credential credential, String symbol, ExchangeGateway.TimeRange range, Long limit);

    /**
     * 完整历史订单核验；无法证明分页覆盖完整时必须抛出异常。
     */
    default List<ExchangeGateway.OrderSnapshot> queryOrderHistoryComplete(ExchangeGateway.Credential credential, String symbol, ExchangeGateway.TimeRange range, Long limit) {
        throw new UnsupportedOperationException("交易所网关未实现完整历史订单核验");
    }

    List<ExchangeGateway.TradeSnapshot> queryTrades(ExchangeGateway.Credential credential, String symbol, ExchangeGateway.TimeRange range);

    List<ExchangeGateway.TradeSnapshot> queryTradesByOrder(ExchangeGateway.Credential credential, String symbol, Long orderId, ExchangeGateway.TimeRange range, Long limit);

    /** Same exact trade query and completeness rules, prioritized only for a recent strategy entry. */
    default List<ExchangeGateway.TradeSnapshot> queryTradesByOrderForProtection(ExchangeGateway.Credential credential, String symbol, Long orderId,
                                                                                 ExchangeGateway.TimeRange range, Long limit) {
        return queryTradesByOrder(credential, symbol, orderId, range, limit);
    }

    /**
     * 按订单查询并证明成交历史窗口完整；无法证明完整时必须抛出异常。
     */
    default List<ExchangeGateway.TradeSnapshot> queryTradesByOrderComplete(ExchangeGateway.Credential credential, String symbol, Long orderId,
                                                                            ExchangeGateway.TimeRange range) {
        throw new UnsupportedOperationException("交易所网关未实现指定订单的完整成交核验");
    }

    ExchangeGateway.OrderResult placeOrder(ExchangeGateway.OrderRequest request);

    /** A process-local signal fence. Implementations must evaluate it before their first order HTTP send. */
    default ExchangeGateway.OrderResult placeGuardedOrder(ExchangeGateway.OrderRequest request,
                                                          java.util.function.BooleanSupplier dispatchApproval) {
        requireDispatchApproval(dispatchApproval);
        return placeOrder(request);
    }

    static void requireDispatchApproval(java.util.function.BooleanSupplier approval) {
        if (approval == null) return;
        boolean allowed;
        try {
            allowed = approval.getAsBoolean();
        } catch (RuntimeException ex) {
            var failure = new OrderNotSentException("开仓信号派发前无法核验，订单未发送");
            failure.addSuppressed(ex);
            throw failure;
        }
        if (!allowed) throw new OrderNotSentException("开仓信号在派发前已失效，订单未发送");
    }


    /**
     * 撤销交易所普通订单。
     */
    void cancelOrder(ExchangeGateway.CancelOrderRequest request);

    ExchangeGateway.ProtectionOrderResult placeProtectionOrder(ExchangeGateway.ProtectionOrderRequest request);

    /**
     * 撤销交易所条件/保护订单。
     */
    void cancelProtectionOrder(ExchangeGateway.CancelProtectionOrderRequest request);

    List<ExchangeGateway.ProtectionOrderSnapshot> queryProtectionOrders(ExchangeGateway.Credential credential, String symbol);

    /**
     * 按持久化标识精确确认条件单，默认兼容其他网关。
     */
    default ExchangeGateway.ProtectionOrderSnapshot queryProtectionOrder(ExchangeGateway.Credential credential, Long orderId, String clientOrderId, String symbol) {
        return queryProtectionOrders(credential, symbol).stream().filter(item -> orderId != null && orderId.equals(item.algoId()) || clientOrderId != null && clientOrderId.equals(item.clientAlgoId())).findFirst().orElse(null);
    }

    /** 带本地意图创建时间的精确查询；网关无法证明历史完整时必须返回未知。 */
    default ExchangeGateway.ProtectionOrderSnapshot queryProtectionOrder(ExchangeGateway.Credential credential, Long orderId, String clientOrderId, String symbol,
                                                                          Long intentCreatedAtEpochMillis) {
        return queryProtectionOrder(credential, orderId, clientOrderId, symbol);
    }

    /**
     * 可安全展示的执行诊断，不保留 SDK 原始请求和异常。
     */
    class ExchangeRequestException extends IllegalStateException {
        private final Integer httpStatus;
        private final Integer code;
        private final String exceptionType;
        private final String rootCauseType;

        public ExchangeRequestException(String stage, Integer httpStatus, Integer code, String message) {
            this(stage, httpStatus, code, message, null, null);
        }

        public ExchangeRequestException(String stage, Integer httpStatus, Integer code, String message, String exceptionType, String rootCauseType) {
            super("stage=" + stage + " httpStatus=" + httpStatus + " binanceCode=" + code
                + (exceptionType == null ? "" : " sdkException=" + safeType(exceptionType))
                + (rootCauseType == null ? "" : " rootCause=" + safeType(rootCauseType))
                + " msg=" + sanitize(message));
            this.httpStatus = httpStatus;
            this.code = code;
            this.exceptionType = exceptionType;
            this.rootCauseType = rootCauseType;
        }

        public Integer httpStatus() {
            return httpStatus;
        }

        public Integer code() {
            return code;
        }

        public String exceptionType() {
            return exceptionType;
        }

        public String rootCauseType() {
            return rootCauseType;
        }

        private static String safeType(String value) {
            String safe = value.replaceAll("[^A-Za-z0-9_.$]", "");
            return safe.substring(0, Math.min(safe.length(), 128));
        }

        private static String sanitize(String message) {
            if (message == null) {
                return "unknown";
            }
            String safe =
                message.replaceAll("[\\r\\n]", " ").replaceAll("(?i)https?://\\S+", "[REDACTED_URL]").replaceAll("(?i)bearer\\s+[^\\s,;]+", "Bearer [REDACTED]").replaceAll("(?i)" +
                    "(signature|token|secret|api[-_]?key|authorization)\\s*[:=]\\s*[^\\s,;]+", "$1=[REDACTED]");
            return safe.substring(0, Math.min(safe.length(), 256));
        }
    }

    /**
     * 仅用于交易所明确拒绝订单；超时、断网和未知响应不能使用。
     */
    class OrderRejectedException extends ExchangeRequestException {
        public OrderRejectedException(int code, String message) {
            super("PLACE_ORDER", 400, code, message);
        }
    }

    /**
     * 网关已确认尚未调用下单HTTP，允许按FAILED释放；请求发出后不得使用。
     */
    class OrderNotSentException extends ExchangeRequestException {
        public OrderNotSentException(String reason) {
            super("BEFORE_PLACE_ORDER", null, null, reason);
        }
    }

    /**
     * 仅交易所明确返回订单不存在时使用，网络异常不得转换成该结果。
     */
    class ProtectionOrderAbsentException extends IllegalStateException {
        public ProtectionOrderAbsentException() {
            super("Binance 明确确认保护单不存在");
        }
    }
}
