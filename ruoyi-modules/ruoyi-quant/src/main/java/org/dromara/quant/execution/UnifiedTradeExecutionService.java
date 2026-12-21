package org.dromara.quant.execution;

import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.QuantityNormalizer;
import org.dromara.quant.risk.LiveTradingGate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.Supplier;

/**
 * 统一交易执行引擎。顺序固定为：幂等抢占 -> 风控闸门 -> 参数标准化 -> 交易所执行 -> 本地订单账本。
 */
@RequiredArgsConstructor
@Service
@Slf4j
public class UnifiedTradeExecutionService implements TradeExecutionPort {
    private static final class PreapprovedHedgeSnapshotDeferredException
        extends org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException {
        private PreapprovedHedgeSnapshotDeferredException(String reason, RuntimeException cause) {
            super(reason == null || reason.isBlank() ? "双向策略账户持仓快照暂不可用，保留预留等待恢复" : reason, true);
            initCause(cause);
        }
    }

    /**
     * 交易所统一网关。
     */
    private final ExchangeGateway gateway;
    /**
     * LIVE 实盘安全闸门。
     */
    private final LiveTradingGate liveTradingGate;
    /**
     * 执行记录服务。
     */
    private final ExecutionRecordService executionRecordService;
    /**
     * 订单账本服务。
     */
    private final OrderLedgerService orderLedgerService;
    private final org.dromara.quant.risk.OpenCapacityService openCapacityService;
    private final org.dromara.quant.market.AccountPositionCache positionCache;
    private final org.dromara.quant.market.AccountBalanceCache balanceCache;
    private final TradingPreparationService preparationService;
    @Autowired
    private org.dromara.quant.decision.TradeDecisionLogService decisionLogs;
    @Autowired
    private org.dromara.quant.credential.mapper.QuantCredentialMapper credentialMapper;
    @Autowired
    private org.dromara.quant.risk.mapper.QuantRiskConfigMapper riskConfigMapper;
    @Autowired
    private org.dromara.quant.risk.RiskDecisionService riskDecisionService;
    @Autowired
    private org.dromara.quant.config.QuantProperties quantProperties;
    private volatile LiveOrderDispatcher liveDispatcher;
    private volatile TestnetOrderDispatcher testnetDispatcher;
    private volatile StrategyOrderAcceptanceJournal acceptanceJournal;
    private volatile org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService runtimeLease;
    private org.dromara.quant.reconcile.LiveUserStreamLeaseService liveUserStreamLease;
    private volatile org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard closeOwnershipGuard;

    /**
     * 判断当前运行模式是否会真实向交易所发送订单。
     */
    private static boolean sendsToExchange(String mode) {
        return "LIVE".equalsIgnoreCase(mode) || "TESTNET".equalsIgnoreCase(mode);
    }

    /**
     * 按交易对数量步进标准化保护单数量。
     */
    private static BigDecimal normalizeQuantity(BigDecimal value, ExchangeGateway.SymbolRule rule, String mode, String type) {
        return "PAPER".equalsIgnoreCase(mode) && rule == null ? value : QuantityNormalizer.quantity(value, rule, type);
    }

    /**
     * 按交易对规则标准化订单价格。
     */
    private static BigDecimal normalizePrice(BigDecimal value, ExchangeGateway.SymbolRule rule, String mode) {
        if (value == null) {
            return null;
        }
        return "PAPER".equalsIgnoreCase(mode) && rule == null ? value : QuantityNormalizer.price(value, rule);
    }

    /**
     * 校验执行幂等键不能为空。
     */
    private static void requireIdempotency(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("缺少幂等键");
        }
    }

    /**
     * 将内部幂等键转换为 Binance 允许的客户端订单号。
     * 内部幂等键保留完整值，交易所订单号使用确定性短哈希，确保恢复查询仍可匹配。
     */
    static String exchangeClientOrderId(String idempotencyKey) {
        if (idempotencyKey != null && idempotencyKey.length() < 36 && idempotencyKey.matches("[A-Za-z0-9._:/-]+")) {
            return idempotencyKey;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(idempotencyKey.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder("Q");
            for (int i = 0; i < 17; i++) {
                result.append(String.format("%02x", digest[i]));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法生成交易所客户端订单号", ex);
        }
    }

    /**
     * Only order TERMINAL states allow a LIVE cancel to release the account-symbol slot.
     */
    static boolean verifiedTerminalCancel(ExchangeGateway.OrderSnapshot actual, String symbol, Long orderId, String clientId) {
        return actual != null && actual.orderId() != null && (orderId == null || orderId.equals(actual.orderId())) && clientId != null && clientId.equals(actual.clientOrderId()) && symbol != null && symbol.equalsIgnoreCase(actual.symbol()) && java.util.Set.of("CANCELED", "EXPIRED", "FILLED", "REJECTED").contains(actual.status() == null ? "" : actual.status().toUpperCase(java.util.Locale.ROOT)) && actual.executedQuantity() != null && actual.executedQuantity().signum() >= 0;
    }

    private void requireFresh(OpenPositionCommand command) {
        if (command.validUntil() != null) {
            long offsetMillis = gateway.exchangeTimeOffsetMillis(command.runMode());
            if (!java.time.Instant.now().plusMillis(offsetMillis).isBefore(command.validUntil())) {
                throw new org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability.OpenSignalExpiredException();
            }
        }
    }

    /**
     * 注入订单接受日志，以便派发后通过持久意图恢复本地订单。
     */
    @Autowired
    public void setAcceptanceJournal(StrategyOrderAcceptanceJournal journal) {
        this.acceptanceJournal = java.util.Objects.requireNonNull(journal);
    }

    /**
     * 注入 LIVE 订单派发器，统一串行化真实下单操作。
     */
    @Autowired
    public void setLiveDispatcher(LiveOrderDispatcher dispatcher) {
        this.liveDispatcher = java.util.Objects.requireNonNull(dispatcher);
    }

    /** 注入 TESTNET 策略派发票据服务，不申请 LIVE 账户交易对门禁。 */
    @Autowired
    public void setTestnetDispatcher(TestnetOrderDispatcher dispatcher) {
        this.testnetDispatcher = java.util.Objects.requireNonNull(dispatcher);
    }

    /**
     * 注入策略平仓归属校验，阻止实例操作不属于自己的持仓。
     */
    @Autowired
    public void setCloseOwnershipGuard(org.dromara.quant.runtime.coordination.StrategyCloseOwnershipGuard guard) {
        this.closeOwnershipGuard = java.util.Objects.requireNonNull(guard);
    }

    /**
     * Injected by Spring; direct non-Spring constructions remain fail-closed for LIVE strategy orders.
     */
    @Autowired
    public void setRuntimeLease(org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService runtimeLease) {
        this.runtimeLease = java.util.Objects.requireNonNull(runtimeLease);
    }

    /** Inject account-level LIVE user-stream fencing for final strategy entry dispatch. */
    @Autowired
    public void setLiveUserStreamLease(org.dromara.quant.reconcile.LiveUserStreamLeaseService lease) {
        this.liveUserStreamLease = java.util.Objects.requireNonNull(lease);
    }

    /**
     * 执行统一开仓流程，并通过执行记录保证幂等。
     */
    @Override
    public ExecutionResult open(OpenPositionCommand command) {
        return open(command, null, null);
    }

    @Override
    public ExecutionResult openReserved(OpenPositionCommand command, org.dromara.quant.execution.domain.QuantExecutionRecord reservation,
                                        String claimToken) {
        return openReserved(command, reservation, claimToken, null);
    }

    @Override
    public ExecutionResult openPreapprovedHedgeLeg(OpenPositionCommand command,
                                                    org.dromara.quant.execution.domain.QuantExecutionRecord reservation,
                                                    String claimToken, String siblingIdempotencyKey) {
        if (siblingIdempotencyKey == null || siblingIdempotencyKey.isBlank()
            || reservation == null || siblingIdempotencyKey.equals(reservation.getIdempotencyKey())) {
            throw new IllegalArgumentException("双向预留开仓缺少有效的另一条腿幂等身份");
        }
        return openReserved(command, reservation, claimToken, siblingIdempotencyKey);
    }

    private ExecutionResult openReserved(OpenPositionCommand command,
                                         org.dromara.quant.execution.domain.QuantExecutionRecord reservation,
                                         String claimToken, String siblingIdempotencyKey) {
        if (command == null || reservation == null || reservation.getId() == null
            || !sendsToExchange(command.runMode()) || command.computeEpoch() == null || command.computeEpoch() <= 0 || command.executionRuleSnapshot() == null
            || !java.util.Objects.equals(command.credentialId(), reservation.getCredentialId())
            || !java.util.Objects.equals(command.strategyId(), reservation.getStrategyId())
            || !java.util.Objects.equals(command.strategyInstanceId(), reservation.getStrategyInstanceId())
            || !java.util.Objects.equals(command.symbol(), reservation.getSymbol())
            || !java.util.Objects.equals(command.idempotencyKey(), reservation.getIdempotencyKey())
            || command.quantity() == null || reservation.getTargetQuantity() == null
            || command.quantity().compareTo(reservation.getTargetQuantity()) != 0
            || !"OPEN".equalsIgnoreCase(reservation.getOperationType())
            || !"RESERVED".equalsIgnoreCase(reservation.getExecutionStatus())
            || claimToken == null || !claimToken.equals(reservation.getClaimToken())
            || reservation.getClientOrderId() == null || reservation.getClientOrderId().isBlank()
            || !(("LONG".equalsIgnoreCase(command.positionSide()) && "BUY".equalsIgnoreCase(command.side()))
                || ("SHORT".equalsIgnoreCase(command.positionSide()) && "SELL".equalsIgnoreCase(command.side())))) {
            throw new IllegalArgumentException("双向 OPEN RESERVED 记录与开仓命令身份不匹配，拒绝执行");
        }
        var persistedReservation = executionRecordService.findById(reservation.getId());
        if (persistedReservation == null || !java.util.Objects.equals(persistedReservation.getCredentialId(), reservation.getCredentialId())
            || !java.util.Objects.equals(persistedReservation.getStrategyId(), reservation.getStrategyId())
            || !java.util.Objects.equals(persistedReservation.getStrategyInstanceId(), reservation.getStrategyInstanceId())
            || !java.util.Objects.equals(persistedReservation.getSymbol(), reservation.getSymbol())
            || !java.util.Objects.equals(persistedReservation.getIdempotencyKey(), reservation.getIdempotencyKey())
            || !java.util.Objects.equals(persistedReservation.getClientOrderId(), reservation.getClientOrderId())
            || !java.util.Objects.equals(persistedReservation.getTargetQuantity(), reservation.getTargetQuantity())
            || !java.util.Objects.equals(persistedReservation.getClaimToken(), claimToken)
            || !"OPEN".equalsIgnoreCase(persistedReservation.getOperationType())
            || !"RESERVED".equalsIgnoreCase(persistedReservation.getExecutionStatus())) {
            throw new IllegalArgumentException("数据库中的 OPEN RESERVED 记录已变化，拒绝执行");
        }
        return open(command, persistedReservation, claimToken, siblingIdempotencyKey);
    }

    private ExecutionResult open(OpenPositionCommand command,
                                 org.dromara.quant.execution.domain.QuantExecutionRecord reservedRecord,
                                 String reservationClaimToken) {
        return open(command, reservedRecord, reservationClaimToken, null);
    }

    private ExecutionResult open(OpenPositionCommand command,
                                 org.dromara.quant.execution.domain.QuantExecutionRecord reservedRecord,
                                 String reservationClaimToken, String siblingIdempotencyKey) {
        if (command.computeEpoch() != null && (command.computeEpoch() <= 0 || command.strategyId() == null
            || command.strategyInstanceId() == null)) {
            throw new IllegalArgumentException("双租约开仓命令缺少有效策略身份或 COMPUTE epoch");
        }
        var prepared = new java.util.concurrent.atomic.AtomicReference<TradingPreparationService.Prepared>();
        int leverage = command.leverage() == null ? 1 : command.leverage();
        return execute("OPEN", command.credentialId(), command.strategyId(), command.strategyInstanceId(), command.credentialRuntimeVersion(), command.credential(), command.symbol(), command.idempotencyKey(),
            command.runMode(), command.safety(), command.symbolRule(), () -> {
            if (sendsToExchange(command.runMode())) {
                var current = preparationService.requireReady(command.credentialId(), command.symbol(), leverage, command.marginMode());
                if (current != prepared.get()) {
                    throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("交易设置在执行准备期间变化，等待新的行情");
                }
                if (reservedRecord != null) {
                    requireFrozenExecutionRules(command, current);
                }
            }
        }, () -> {
            ExchangeGateway.SymbolRule rule = command.symbolRule();
            if (sendsToExchange(command.runMode())) {
                var token = preparationService.requireReady(command.credentialId(), command.symbol(), leverage, command.marginMode());
                if (token == null) {
                    throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("交易设置未准备好");
                }
                if (reservedRecord != null) {
                    requireFrozenExecutionRules(command, token);
                }
                if ("LIVE".equalsIgnoreCase(command.runMode()) && prepared.get() != token) {
                    throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("交易设置在容量校验后发生变化，等待新的行情");
                }
                prepared.set(token);
                if (reservedRecord != null && (token.positionMode() == null || !token.positionMode().hedgeMode()
                    || !command.positionSide().equalsIgnoreCase("BUY".equalsIgnoreCase(command.side()) ? "LONG" : "SHORT"))) {
                    throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("双向 OPEN RESERVED 派发时账户必须保持匹配的 Hedge Mode 持仓方向");
                }
                if (token.rule() != null) {
                    rule = token.rule();
                }
            }
            BigDecimal quantity = normalizeQuantity(command.quantity(), rule, command.runMode(), command.type());
            if (reservedRecord != null && quantity.compareTo(command.quantity()) != 0) {
                throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException(
                    "双向策略开仓数量无法按轮次冻结规则精确执行，拒绝静默调整预留数量");
            }
            BigDecimal price = normalizePrice(command.price(), rule, command.runMode());
            if (price != null) {
                QuantityNormalizer.requireNotional(price, quantity, rule);
            }
            String positionSide = command.positionSide();
            if (sendsToExchange(command.runMode())) {
                positionSide = prepared.get().positionMode().hedgeMode() ? ("BUY".equalsIgnoreCase(command.side()) ? "LONG" : "SHORT") : "BOTH";
            }
            return new ExchangeGateway.OrderRequest(command.credential(), command.symbol(), command.side(), command.type(), quantity, price, false, positionSide,
                reservedRecord == null ? exchangeClientOrderId(command.idempotencyKey()) : reservedRecord.getClientOrderId(),
                sendsToExchange(command.runMode()), command.validUntil());
        }, command, () -> {
            if (!"LIVE".equalsIgnoreCase(command.runMode())) {
                return null;
            }
            var token = preparationService.requireReady(command.credentialId(), command.symbol(), leverage, command.marginMode());
            if (token == null || token.positionMode() == null) {
                throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("未确认账户持仓模式，暂停开仓");
            }
            prepared.set(token);
            return token;
        }, reservedRecord, reservationClaimToken, siblingIdempotencyKey);
    }

    private static void requireFrozenExecutionRules(OpenPositionCommand command, TradingPreparationService.Prepared prepared) {
        if (command == null || command.executionRuleSnapshot() == null || prepared == null
            || !command.executionRuleSnapshot().matches(prepared.rule())) {
            throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException(
                "双向策略轮次冻结的市价数量规则已变化，拒绝按不同规则派发开仓");
        }
    }

    /**
     * 执行减仓或全平流程。
     */
    @Override
    public ExecutionResult close(ClosePositionCommand command) {
        if ("PAPER".equalsIgnoreCase(command.runMode())
            && (command.paperClosePrice() == null || command.paperClosePrice().signum() <= 0)) {
            throw new IllegalArgumentException("PAPER 平仓缺少有效成交价格");
        }
        if (sendsToExchange(command.runMode()) && !("BOTH".equalsIgnoreCase(command.positionSide()) || "LONG".equalsIgnoreCase(command.positionSide()) && "SELL".equalsIgnoreCase(command.side()) || "SHORT".equalsIgnoreCase(command.positionSide()) && "BUY".equalsIgnoreCase(command.side()))) {
            throw new IllegalArgumentException("平仓方向不明确或与持仓方向不匹配，拒绝交易所请求");
        }
        org.dromara.quant.execution.domain.QuantExecutionRecord reservedRecord = null;
        if (command.reservedExecutionRecordId() != null || command.reservationClaimToken() != null) {
            if (command.reservedExecutionRecordId() == null || command.reservationClaimToken() == null
                || command.strategyId() == null || command.strategyInstanceId() == null) {
                throw new IllegalArgumentException("人工平仓预留执行上下文不完整");
            }
            reservedRecord = executionRecordService.findById(command.reservedExecutionRecordId());
            if (reservedRecord == null || !java.util.Objects.equals(reservedRecord.getCredentialId(), command.credentialId())
                || !java.util.Objects.equals(reservedRecord.getStrategyId(), command.strategyId())
                || !java.util.Objects.equals(reservedRecord.getStrategyInstanceId(), command.strategyInstanceId())
                || !java.util.Objects.equals(reservedRecord.getSymbol(), command.symbol())
                || !java.util.Objects.equals(reservedRecord.getIdempotencyKey(), command.idempotencyKey())
                || reservedRecord.getTargetQuantity() == null || command.quantity() == null
                || reservedRecord.getTargetQuantity().compareTo(command.quantity()) != 0
                || !"RESERVED".equalsIgnoreCase(reservedRecord.getExecutionStatus())
                || !command.reservationClaimToken().equals(reservedRecord.getClaimToken())) {
                throw new IllegalStateException("人工平仓预留记录与当前执行命令不匹配");
            }
        }
        final org.dromara.quant.execution.domain.QuantExecutionRecord manualReservation = reservedRecord;
        return execute("CLOSE", command.credentialId(), command.strategyId(), command.strategyInstanceId(), command.credentialRuntimeVersion(), command.credential(), command.symbol(), command.idempotencyKey(),
            command.runMode(), command.safety(), command.symbolRule(), () -> {
        }, () -> {
            ExchangeGateway.SymbolRule rule = command.symbolRule();
            if (sendsToExchange(command.runMode())) {
                ExchangeGateway.SymbolRule actual = gateway.queryTradingRule(command.credential(), command.symbol());
                if (actual != null) {
                    rule = actual;
                }
            }
            BigDecimal quantity = normalizeQuantity(command.quantity(), rule, command.runMode(), command.type());
            BigDecimal price = normalizePrice(command.price(), rule, command.runMode());
            return new ExchangeGateway.OrderRequest(command.credential(), command.symbol(), command.side(), command.type(), quantity, price, true, command.positionSide(),
                manualReservation == null ? exchangeClientOrderId(command.idempotencyKey()) : manualReservation.getClientOrderId(), sendsToExchange(command.runMode()));
        }, null, null, manualReservation, command.reservationClaimToken(), command.paperClosePrice(), command.paperPositionId(),
            command.positionId(), command.positionCycleKey());
    }

    /**
     * 执行撤单流程.
     */
    @Override
    public ExecutionResult cancel(CancelOrderCommand command) {
        requireIdempotency(command.idempotencyKey());
        boolean live = "LIVE".equalsIgnoreCase(command.runMode());
        String targetClientId = command.clientOrderId();
        Long targetOrderId = command.orderId();
        // The execution record and dispatch ticket MUST identify the actual order being
        // cancelled, not a synthetic ID unrelated to that order. A missing client ID
        // is first resolved by a precise exchange query, before any side-effect.
        if (live && (targetClientId == null || targetClientId.isBlank())) {
            if (targetOrderId == null) {
                throw new IllegalArgumentException("LIVE 撤单缺少交易所订单或客户端标识");
            }
            var identity = gateway.queryOrder(command.credential(), command.symbol(), targetOrderId, null);
            if (identity == null || !targetOrderId.equals(identity.orderId()) || identity.clientOrderId() == null || identity.clientOrderId().isBlank()) {
                throw new IllegalStateException("无法证明 LIVE 撤单的真实客户端订单标识");
            }
            targetClientId = identity.clientOrderId();
        }
        QuantExecutionRecordReservation reservation = reserve("CANCEL", command.credentialId(), null, null, command.symbol(), command.idempotencyKey(), targetClientId);
        if (!reservation.owner()) {
            if (reservation.result() == null || !reservation.result().accepted()) {
                throw new IllegalStateException("幂等取消请求仍处于未确认状态：" + command.idempotencyKey());
            }
            return reservation.result();
        }

        LiveOrderDispatcher.Ticket ticket = null;
        boolean attempted = false;
        String resolvedClientId = targetClientId;
        try {
            if (live) {
                ticket = requireLiveDispatcher().begin(command.credentialId(), command.symbol(), command.idempotencyKey(), "CANCEL", resolvedClientId, null, null);
            }
            attempted = true;
            gateway.cancelOrder(new ExchangeGateway.CancelOrderRequest(command.credential(), command.symbol(), targetOrderId, resolvedClientId,
                sendsToExchange(command.runMode())));
            if (!live) {
                executionRecordService.accepted(reservation.record(), targetOrderId, "CANCEL_ACCEPTED");
                return new ExecutionResult(true, "CANCEL_ACCEPTED", targetOrderId, resolvedClientId);
            }
            // Binance accepting a CANCEL request is NOT proof that the order ended
            // unfilled. The order may be FILLED or PARTIALLY_FILLED by the time
            // cancellation reaches the exchange. Do not release the dispatch slot
            // until a precise terminal snapshot and local ledger are both durable.
            ExchangeGateway.OrderSnapshot actual = gateway.queryOrder(command.credential(), command.symbol(), targetOrderId, resolvedClientId);
            if (!verifiedTerminalCancel(actual, command.symbol(), targetOrderId, resolvedClientId)) {
                throw new IllegalStateException("LIVE 撤单没有可信的交易所终态，保留调度占用");
            }
            orderLedgerService.syncSnapshot(command.credentialId(), actual);
            executionRecordService.accepted(reservation.record(), actual.orderId(), actual.status());
            requireLiveDispatcher().acknowledged(ticket, actual.orderId());
            ticket = null;
            return new ExecutionResult(true, actual.status(), actual.orderId(), actual.clientOrderId());
        } catch (RuntimeException ex) {
            if (ticket != null) {
                try {
                    if (attempted && (ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException || ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException)) {
                        requireLiveDispatcher().notSent(ticket);
                    } else {
                        requireLiveDispatcher().unknown(ticket);
                    }
                } catch (RuntimeException dispatchEx) {
                    ex.addSuppressed(dispatchEx);
                }
            }
            if (attempted) {
                executionRecordService.markUnknown(reservation.record(), ex.getMessage());
            } else {
                executionRecordService.failed(reservation.record(), ex.getMessage());
            }
            throw ex;
        }
    }

    /**
     * 执行统一交易流水：幂等、安全检查、标准化、交易所调用和账本落库。
     */
    private ExecutionResult execute(String operationType, Long credentialId, Long strategyId, Long strategyInstanceId, Long credentialRuntimeVersion, ExchangeGateway.Credential credential, String symbol,
                                    String idempotencyKey, String runMode, ExecutionSafetyContext safety, ExchangeGateway.SymbolRule rule, Runnable beforeExchangeAction,
                                    Supplier<ExchangeGateway.OrderRequest> requestSupplier, OpenPositionCommand openCommand) {
        return execute(operationType, credentialId, strategyId, strategyInstanceId, credentialRuntimeVersion, credential, symbol, idempotencyKey, runMode, safety, rule, beforeExchangeAction, requestSupplier,
            openCommand, null, null, null);
    }

    private ExecutionResult execute(String operationType, Long credentialId, Long strategyId, Long strategyInstanceId, Long credentialRuntimeVersion, ExchangeGateway.Credential credential, String symbol,
                                    String idempotencyKey, String runMode, ExecutionSafetyContext safety, ExchangeGateway.SymbolRule rule, Runnable beforeExchangeAction,
                                    Supplier<ExchangeGateway.OrderRequest> requestSupplier, OpenPositionCommand openCommand,
                                    Supplier<TradingPreparationService.Prepared> capacityPreparation) {
        return execute(operationType, credentialId, strategyId, strategyInstanceId, credentialRuntimeVersion, credential, symbol, idempotencyKey,
            runMode, safety, rule, beforeExchangeAction, requestSupplier, openCommand, capacityPreparation, null, null);
    }

    private ExecutionResult execute(String operationType, Long credentialId, Long strategyId, Long strategyInstanceId, Long credentialRuntimeVersion, ExchangeGateway.Credential credential, String symbol,
                                    String idempotencyKey, String runMode, ExecutionSafetyContext safety, ExchangeGateway.SymbolRule rule, Runnable beforeExchangeAction,
                                    Supplier<ExchangeGateway.OrderRequest> requestSupplier, OpenPositionCommand openCommand,
                                    Supplier<TradingPreparationService.Prepared> capacityPreparation,
                                    org.dromara.quant.execution.domain.QuantExecutionRecord reservedRecord, String reservationClaimToken) {
        return execute(operationType, credentialId, strategyId, strategyInstanceId, credentialRuntimeVersion, credential, symbol, idempotencyKey,
            runMode, safety, rule, beforeExchangeAction, requestSupplier, openCommand, capacityPreparation, reservedRecord, reservationClaimToken, null, null);
    }

    private ExecutionResult execute(String operationType, Long credentialId, Long strategyId, Long strategyInstanceId, Long credentialRuntimeVersion, ExchangeGateway.Credential credential, String symbol,
                                    String idempotencyKey, String runMode, ExecutionSafetyContext safety, ExchangeGateway.SymbolRule rule, Runnable beforeExchangeAction,
                                    Supplier<ExchangeGateway.OrderRequest> requestSupplier, OpenPositionCommand openCommand,
                                    Supplier<TradingPreparationService.Prepared> capacityPreparation,
                                    org.dromara.quant.execution.domain.QuantExecutionRecord reservedRecord, String reservationClaimToken,
                                    String siblingIdempotencyKey) {
        return execute(operationType, credentialId, strategyId, strategyInstanceId, credentialRuntimeVersion, credential, symbol,
            idempotencyKey, runMode, safety, rule, beforeExchangeAction, requestSupplier, openCommand, capacityPreparation,
            reservedRecord, reservationClaimToken, null, null, null, null, siblingIdempotencyKey, siblingIdempotencyKey != null);
    }

    private ExecutionResult execute(String operationType, Long credentialId, Long strategyId, Long strategyInstanceId, Long credentialRuntimeVersion, ExchangeGateway.Credential credential, String symbol,
                                    String idempotencyKey, String runMode, ExecutionSafetyContext safety, ExchangeGateway.SymbolRule rule, Runnable beforeExchangeAction,
                                    Supplier<ExchangeGateway.OrderRequest> requestSupplier, OpenPositionCommand openCommand,
                                    Supplier<TradingPreparationService.Prepared> capacityPreparation,
                                    org.dromara.quant.execution.domain.QuantExecutionRecord reservedRecord, String reservationClaimToken,
                                    BigDecimal paperClosePrice) {
        return execute(operationType, credentialId, strategyId, strategyInstanceId, credentialRuntimeVersion, credential, symbol, idempotencyKey,
            runMode, safety, rule, beforeExchangeAction, requestSupplier, openCommand, capacityPreparation, reservedRecord, reservationClaimToken,
            paperClosePrice, null);
    }

    private ExecutionResult execute(String operationType, Long credentialId, Long strategyId, Long strategyInstanceId, Long credentialRuntimeVersion, ExchangeGateway.Credential credential, String symbol,
                                    String idempotencyKey, String runMode, ExecutionSafetyContext safety, ExchangeGateway.SymbolRule rule, Runnable beforeExchangeAction,
                                    Supplier<ExchangeGateway.OrderRequest> requestSupplier, OpenPositionCommand openCommand,
                                    Supplier<TradingPreparationService.Prepared> capacityPreparation,
                                    org.dromara.quant.execution.domain.QuantExecutionRecord reservedRecord, String reservationClaimToken,
                                    BigDecimal paperClosePrice, Long paperPositionId) {
        return execute(operationType, credentialId, strategyId, strategyInstanceId, credentialRuntimeVersion, credential, symbol, idempotencyKey,
            runMode, safety, rule, beforeExchangeAction, requestSupplier, openCommand, capacityPreparation, reservedRecord, reservationClaimToken,
            paperClosePrice, paperPositionId, null, null);
    }

    private ExecutionResult execute(String operationType, Long credentialId, Long strategyId, Long strategyInstanceId, Long credentialRuntimeVersion, ExchangeGateway.Credential credential, String symbol,
                                    String idempotencyKey, String runMode, ExecutionSafetyContext safety, ExchangeGateway.SymbolRule rule, Runnable beforeExchangeAction,
                                    Supplier<ExchangeGateway.OrderRequest> requestSupplier, OpenPositionCommand openCommand,
                                    Supplier<TradingPreparationService.Prepared> capacityPreparation,
                                    org.dromara.quant.execution.domain.QuantExecutionRecord reservedRecord, String reservationClaimToken,
                                    BigDecimal paperClosePrice, Long paperPositionId, Long positionId, String positionCycleKey) {
        return execute(operationType, credentialId, strategyId, strategyInstanceId, credentialRuntimeVersion, credential, symbol,
            idempotencyKey, runMode, safety, rule, beforeExchangeAction, requestSupplier, openCommand, capacityPreparation,
            reservedRecord, reservationClaimToken, paperClosePrice, paperPositionId, positionId, positionCycleKey, null, false);
    }

    private ExecutionResult execute(String operationType, Long credentialId, Long strategyId, Long strategyInstanceId, Long credentialRuntimeVersion, ExchangeGateway.Credential credential, String symbol,
                                    String idempotencyKey, String runMode, ExecutionSafetyContext safety, ExchangeGateway.SymbolRule rule, Runnable beforeExchangeAction,
                                    Supplier<ExchangeGateway.OrderRequest> requestSupplier, OpenPositionCommand openCommand,
                                    Supplier<TradingPreparationService.Prepared> capacityPreparation,
                                    org.dromara.quant.execution.domain.QuantExecutionRecord reservedRecord, String reservationClaimToken,
                                    BigDecimal paperClosePrice, Long paperPositionId, Long positionId, String positionCycleKey,
                                    String siblingIdempotencyKey, boolean preapprovedHedgeLeg) {
        if ((positionId == null) != (positionCycleKey == null)
            || positionId != null && (positionId <= 0 || positionCycleKey.isBlank() || positionCycleKey.length() > 36)) {
            throw new IllegalArgumentException("执行命令持仓身份必须同时包含有效持仓ID和周期键");
        }
        requireIdempotency(idempotencyKey);
        QuantExecutionRecordReservation reservation;
        if (reservedRecord != null) {
            boolean closeReservationMatches = "CLOSE".equalsIgnoreCase(operationType)
                && java.util.Objects.equals(positionId, reservedRecord.getPositionId())
                && java.util.Objects.equals(positionCycleKey, reservedRecord.getPositionCycleKey());
            boolean openReservationMatches = "OPEN".equalsIgnoreCase(operationType) && openCommand != null
                && positionId == null && positionCycleKey == null && reservedRecord.getPositionId() == null
                && reservedRecord.getPositionCycleKey() == null && reservedRecord.getTargetQuantity() != null
                && openCommand.quantity() != null && reservedRecord.getTargetQuantity().compareTo(openCommand.quantity()) == 0
                && java.util.Objects.equals(symbol, reservedRecord.getSymbol())
                && reservedRecord.getClientOrderId() != null && !reservedRecord.getClientOrderId().isBlank();
            if ((!closeReservationMatches && !openReservationMatches)
                || !java.util.Objects.equals(idempotencyKey, reservedRecord.getIdempotencyKey())
                || !java.util.Objects.equals(credentialId, reservedRecord.getCredentialId())
                || !java.util.Objects.equals(strategyId, reservedRecord.getStrategyId())
                || !java.util.Objects.equals(strategyInstanceId, reservedRecord.getStrategyInstanceId())
                || !"RESERVED".equalsIgnoreCase(reservedRecord.getExecutionStatus())
                || reservationClaimToken == null || !reservationClaimToken.equals(reservedRecord.getClaimToken())) {
                throw new IllegalStateException("预留执行命令上下文不匹配，拒绝执行");
            }
            reservation = new QuantExecutionRecordReservation(reservedRecord, true, null);
        } else {
            reservation = reserve(operationType, credentialId, strategyId, strategyInstanceId, symbol, idempotencyKey,
                exchangeClientOrderId(idempotencyKey), positionId, positionCycleKey);
        }
        if (!reservation.owner()) {
            if (reservation.result() == null || !reservation.result().accepted()) {
                throw new IllegalStateException("幂等交易请求仍处于未确认状态：" + idempotencyKey);
            }
            return reservation.result();
        }
        recordDecision(operationType, credentialId, strategyId, strategyInstanceId, symbol, idempotencyKey, runMode, "REQUESTED", "执行请求", null, null, null, null);
        ExchangeGateway.OrderRequest logRequest = null;
        ExchangeGateway.OrderResult exchangeResult = null;
        boolean exchangeAttempted = false;
        LiveOrderDispatcher.Ticket dispatchTicket = null;
        boolean testnetDispatchTicket = false;
        long startedNanos = System.nanoTime();
        org.dromara.quant.market.AccountBalanceSnapshot balance = null;
        BigDecimal openNotional = null;
        Long livePositionGeneration = null;
        Long preparationEpoch = null;
        Long computePreparationEpoch = openCommand == null ? null : openCommand.computeEpoch();
        Long accountLeaseEpoch = null;
        try {
            if (openCommand != null) {
                requireFresh(openCommand);
                BigDecimal notional = openCommand.notional();
                if (notional == null) {
                    ExchangeGateway.PriceSnapshot snapshot = "TESTNET".equalsIgnoreCase(runMode) ? gateway.queryPrice(runMode, symbol) : gateway.queryPrice(symbol);
                    notional = snapshot == null || snapshot.markPrice() == null ? null : openCommand.quantity().multiply(snapshot.markPrice());
                }
                openNotional = notional;
                TradingPreparationService.Prepared preparedForCapacity = capacityPreparation == null ? null : capacityPreparation.get();
                boolean hedgeModeConfirmed = "LIVE".equalsIgnoreCase(runMode) && preparedForCapacity != null && preparedForCapacity.positionMode() != null
                    && preparedForCapacity.positionMode().hedgeMode();
                if (preapprovedHedgeLeg) {
                    if (!sendsToExchange(runMode) || reservedRecord == null) {
                        throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("双腿预留消费缺少可派发的 RESERVED 执行事实");
                    }
                    if ("LIVE".equalsIgnoreCase(runMode) && !hedgeModeConfirmed
                        || preparedForCapacity != null && (preparedForCapacity.positionMode() == null
                            || !preparedForCapacity.positionMode().hedgeMode())) {
                        throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("双腿预留消费未确认账户 Hedge Mode");
                    }
                    try {
                        positionCache.requirePositions(credentialId);
                        if ("LIVE".equalsIgnoreCase(runMode)) {
                            livePositionGeneration = openCapacityService.captureLivePositionGeneration(credentialId);
                        }
                    } catch (RuntimeException snapshotUnavailable) {
                        throw new PreapprovedHedgeSnapshotDeferredException(snapshotUnavailable.getMessage(), snapshotUnavailable);
                    }
                    openCapacityService.requireReservedHedgePairLeg(openCommand, siblingIdempotencyKey);
                } else {
                    var positions = "PAPER".equalsIgnoreCase(runMode) ? null : positionCache.requirePositions(credentialId);
                    requireFresh(openCommand);
                    balance = "PAPER".equalsIgnoreCase(runMode) ? null : balanceCache.requireSnapshot(credentialId);
                    if ("LIVE".equalsIgnoreCase(runMode)) {
                        livePositionGeneration = openCapacityService.captureLivePositionGeneration(credentialId);
                    }
                    openCapacityService.reserve(openCommand, notional, positions, balance, hedgeModeConfirmed);
                }
            }
            checkLive(operationType, runMode, safety, credential, rule);
            if (sendsToExchange(runMode) && strategyInstanceId != null) {
                var verifier = runtimeLease;
                if (verifier == null) {
                    throw new IllegalStateException("策略执行缺少运行租约验证器");
                }
                preparationEpoch = verifier.requireCurrentEpoch(strategyInstanceId, credentialId, symbol, credentialRuntimeVersion);
                if (computePreparationEpoch != null) {
                    long currentComputeEpoch = verifier.requireCurrentComputeEpoch(strategyInstanceId, strategyId, credentialId, symbol,
                        credentialRuntimeVersion);
                    if (currentComputeEpoch != computePreparationEpoch.longValue()) {
                        throw new IllegalStateException("策略 COMPUTE 租约代次与开仓信号不匹配，拒绝旧任务派发");
                    }
                }
            }
            if ("LIVE".equalsIgnoreCase(runMode) && strategyInstanceId != null && openCommand != null) {
                var verifier = liveUserStreamLease;
                if (verifier == null) {
                    throw new IllegalStateException("LIVE 策略开仓缺少账户级用户流租约验证器");
                }
                accountLeaseEpoch = verifier.requireCurrentEpoch(credentialId);
            }
            ExchangeGateway.OrderRequest request = requestSupplier.get();
            verifyLiveCloseOwnership(operationType, credentialId, strategyId, strategyInstanceId, symbol,
                idempotencyKey, runMode, request, positionId, positionCycleKey);
            logRequest = request;
            recordDecision(operationType, credentialId, strategyId, strategyInstanceId, symbol, idempotencyKey, runMode, "REQUESTED", "执行参数已准备", request, null, null, null);
            beforeExchangeAction.run();
            if (openCommand != null) {
                requireFresh(openCommand);
                if (sendsToExchange(runMode)) {
                    try {
                        positionCache.requirePositions(credentialId);
                    } catch (RuntimeException snapshotUnavailable) {
                        if (preapprovedHedgeLeg) {
                            throw new PreapprovedHedgeSnapshotDeferredException(snapshotUnavailable.getMessage(), snapshotUnavailable);
                        }
                        throw snapshotUnavailable;
                    }
                    if (!preapprovedHedgeLeg && balanceCache.requireSnapshot(credentialId) != balance) {
                        throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户余额在开仓准备期间变化，等待新的行情重新评估");
                    }
                }
            }
            if (openCommand != null && strategyInstanceId != null) {
                // 所有运行模式共用新开仓状态栅栏；STOPPED 仍保留平仓、保护单和恢复能力。
                runtimeLease.requireEntryEnabled(strategyInstanceId, strategyId, credentialId);
            }
            if ("PAPER".equalsIgnoreCase(runMode)) {
                if (reservedRecord != null) {
                    promoteReservedBeforeDispatch(operationType, reservedRecord, reservationClaimToken);
                }
                // PAPER 没有外部交易副作用；直接写入确定性的 FILLED 执行事实，避免“已保留保证金但进程崩溃”产生无法判定的本地订单。
                exchangeResult = new ExchangeGateway.OrderResult(null, request.clientOrderId(), "FILLED");
            } else {
                if (openCommand != null) {
                    // 最后检查准备令牌，断线/外部配置变更不能靠旧设置放行。
                    beforeExchangeAction.run();
                    requireFresh(openCommand);
                    java.time.Instant localNow = java.time.Instant.now();
                    long exchangeOffsetMillis = gateway.exchangeTimeOffsetMillis(runMode);
                    java.time.Instant exchangeNow = localNow.plusMillis(exchangeOffsetMillis);
                    log.debug("开仓执行时间诊断 credentialId={} symbol={} runMode={} preparationMillis={} signalEventTime={} localNow={} exchangeNow={} exchangeOffsetMillis={} eventAgeMillis={} remainingSignalMillis={}",
                        credentialId, symbol, runMode, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos), openCommand.signalEventTime(), localNow,
                        exchangeNow, exchangeOffsetMillis, openCommand.signalEventTime() == null ? null : java.time.Duration.between(openCommand.signalEventTime(), exchangeNow).toMillis(),
                        openCommand.validUntil() == null ? null : java.time.Duration.between(exchangeNow, openCommand.validUntil()).toMillis());
                }
                verifyLiveCloseOwnership(operationType, credentialId, strategyId, strategyInstanceId, symbol,
                idempotencyKey, runMode, request, positionId, positionCycleKey);
                if (preparationEpoch != null) {
                    // Reject requests prepared before lease expiry/takeover/reacquisition.
                    // This guards the entire preparation window, not only final token ownership.
                    long currentEpoch = runtimeLease.requireCurrentEpoch(strategyInstanceId, credentialId, symbol, credentialRuntimeVersion);
                    if (preparationEpoch.longValue() != currentEpoch) {
                        throw new IllegalStateException("策略运行租约代次在下单准备期间变化，拒绝旧交易信号");
                    }
                }
                if ("LIVE".equalsIgnoreCase(runMode)) {
                    if (strategyId != null && strategyInstanceId != null && java.util.Set.of("LONG", "SHORT", "BOTH").contains(request.positionSide() == null ? "" :
                        request.positionSide().toUpperCase(java.util.Locale.ROOT))) {
                        dispatchTicket = computePreparationEpoch == null
                            ? requireLiveDispatcher().beginStrategy(credentialId, symbol, idempotencyKey, operationType, request.clientOrderId(), strategyId,
                                strategyInstanceId, preparationEpoch, request.positionSide().toUpperCase(java.util.Locale.ROOT), request.side().toUpperCase(java.util.Locale.ROOT))
                            : requireLiveDispatcher().beginStrategyWithLeases(credentialId, symbol, idempotencyKey, operationType, request.clientOrderId(),
                                strategyId, strategyInstanceId, preparationEpoch, computePreparationEpoch,
                                request.positionSide().toUpperCase(java.util.Locale.ROOT), request.side().toUpperCase(java.util.Locale.ROOT));
                    } else {
                        dispatchTicket = requireLiveDispatcher().begin(credentialId, symbol, idempotencyKey, operationType, request.clientOrderId(), strategyInstanceId,
                            preparationEpoch);
                    }
                    // The durable guard transaction itself may block behind another
                    // node. Re-check the exact lease epoch AFTER acquiring the guard
                    // and BEFORE any network request. If ownership changed, the
                    // request is provably NOT SENT and we can free our own guard.
                    if (preparationEpoch != null) {
                        try {
                            if (runtimeLease.requireCurrentEpoch(strategyInstanceId, credentialId, symbol, credentialRuntimeVersion) != preparationEpoch.longValue()) {
                                throw new IllegalStateException("LIVE 订单调度等待期间租约代次变化，拒绝旧节点下单");
                            }
                            if (computePreparationEpoch != null
                                && runtimeLease.requireCurrentComputeEpoch(strategyInstanceId, strategyId, credentialId, symbol, credentialRuntimeVersion)
                                    != computePreparationEpoch.longValue()) {
                                throw new IllegalStateException("LIVE 订单调度等待期间 COMPUTE 租约代次变化，拒绝旧节点下单");
                            }
                        } catch (RuntimeException stale) {
                            try {
                                requireLiveDispatcher().notSent(dispatchTicket);
                                dispatchTicket = null;
                            } catch (RuntimeException releaseFailure) {
                                stale.addSuppressed(releaseFailure);
                                // Leave the ticket occupied; outcome of database release is unknown.
                                dispatchTicket = null;
                            }
                            throw stale;
                        }
                    }
                }
                if ("LIVE".equalsIgnoreCase(runMode) && openCommand != null) {
                    // Dispatch guard acquisition may wait; revalidate all account facts immediately before the first network side effect.
                    requireFresh(openCommand);
                    positionCache.requirePositions(credentialId);
                    if (balanceCache.requireSnapshot(credentialId) != balance) {
                        throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("账户余额在最终发单检查期间变化，等待新的行情重新评估");
                    }
                    if (livePositionGeneration == null) {
                        if (preapprovedHedgeLeg) {
                            throw new PreapprovedHedgeSnapshotDeferredException("LIVE 全账户持仓快照代次暂不可用", null);
                        }
                        throw new org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException("LIVE 全账户持仓快照代次缺失，拒绝发送开仓");
                    }
                    try {
                        openCapacityService.requireLivePositionGeneration(credentialId, livePositionGeneration);
                    } catch (org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException snapshotChanged) {
                        if (preapprovedHedgeLeg) {
                            throw new PreapprovedHedgeSnapshotDeferredException(snapshotChanged.getMessage(), snapshotChanged);
                        }
                        throw snapshotChanged;
                    }
                }
                if (openCommand != null && strategyInstanceId != null) {
                    runtimeLease.requireEntryEnabled(strategyInstanceId, strategyId, credentialId);
                }
                if (preparationEpoch != null
                    && runtimeLease.requireCurrentEpoch(strategyInstanceId, credentialId, symbol, credentialRuntimeVersion) != preparationEpoch.longValue()) {
                    throw new IllegalStateException("策略运行租约代次在最终派发前变化，拒绝旧节点下单");
                }
                if (computePreparationEpoch != null
                    && runtimeLease.requireCurrentComputeEpoch(strategyInstanceId, strategyId, credentialId, symbol, credentialRuntimeVersion)
                        != computePreparationEpoch.longValue()) {
                    throw new IllegalStateException("策略 COMPUTE 租约代次在最终派发前变化，拒绝旧节点下单");
                }
                if ("LIVE".equalsIgnoreCase(runMode)) {
                    recheckLiveBeforeDispatch(operationType, credentialId, symbol, idempotencyKey, safety, rule, openNotional);
                    if (accountLeaseEpoch != null) {
                        requireCurrentAccountLease(credentialId, accountLeaseEpoch);
                    }
                    if (preparationEpoch != null
                        && runtimeLease.requireCurrentEpoch(strategyInstanceId, credentialId, symbol, credentialRuntimeVersion) != preparationEpoch.longValue()) {
                        throw new IllegalStateException("策略运行租约代次在最终网络请求前变化，拒绝旧节点下单");
                    }
                    if (computePreparationEpoch != null
                        && runtimeLease.requireCurrentComputeEpoch(strategyInstanceId, strategyId, credentialId, symbol, credentialRuntimeVersion)
                            != computePreparationEpoch.longValue()) {
                        throw new IllegalStateException("策略 COMPUTE 租约代次在最终网络请求前变化，拒绝旧节点下单");
                    }
                }
                if (openCommand != null && strategyInstanceId != null) {
                    runtimeLease.requireEntryEnabled(strategyInstanceId, strategyId, credentialId);
                }
                if ("TESTNET".equalsIgnoreCase(runMode) && strategyId != null && strategyInstanceId != null
                    && java.util.Set.of("LONG", "SHORT", "BOTH").contains(request.positionSide() == null ? ""
                        : request.positionSide().toUpperCase(java.util.Locale.ROOT))) {
                    TestnetOrderDispatcher dispatcher = testnetDispatcher;
                    if (dispatcher == null || preparationEpoch == null) {
                        throw new IllegalStateException("TESTNET 策略派发缺少票据服务或运行租约代次，拒绝发送订单");
                    }
                    dispatchTicket = dispatcher.beginStrategy(credentialId, symbol, idempotencyKey, operationType,
                        request.clientOrderId(), strategyId, strategyInstanceId, preparationEpoch, computePreparationEpoch,
                        request.positionSide(), request.side());
                    testnetDispatchTicket = true;
                }
                if (reservedRecord != null) {
                    promoteReservedBeforeDispatch(operationType, reservedRecord, reservationClaimToken);
                }
                if (testnetDispatchTicket) {
                    if (runtimeLease.requireCurrentEpoch(strategyInstanceId, credentialId, symbol, credentialRuntimeVersion) != preparationEpoch.longValue()
                        || computePreparationEpoch != null && runtimeLease.requireCurrentComputeEpoch(strategyInstanceId, strategyId, credentialId,
                            symbol, credentialRuntimeVersion) != computePreparationEpoch.longValue()) {
                        throw new IllegalStateException("TESTNET 票据持久化或预留升级后租约代次已变化，拒绝旧节点下单");
                    }
                    if (openCommand != null) {
                        runtimeLease.requireEntryEnabled(strategyInstanceId, strategyId, credentialId);
                    }
                }
                exchangeAttempted = true;
                long orderStarted = System.nanoTime();
                var hedgeSendAt = preapprovedHedgeLeg ? java.time.Instant.now() : null;
                exchangeResult = gateway.placeOrder(request);
                long exchangeElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - orderStarted);
                if (preapprovedHedgeLeg) {
                    log.info("双向开仓交易所派发计时 instanceId={} symbol={} legKey={} runMode={} signalAt={} requestAt={} responseAt={} requestMs={} orderId={} status={}",
                        strategyInstanceId, symbol, request.positionSide(), runMode, openCommand.signalEventTime(), hedgeSendAt,
                        java.time.Instant.now(), exchangeElapsedMs, exchangeResult.orderId(), exchangeResult.status());
                } else {
                    log.debug("交易所下单耗时 credentialId={} symbol={} elapsedMillis={}", credentialId, symbol, exchangeElapsedMs);
                }
            }
            if ("PAPER".equalsIgnoreCase(runMode) && "CLOSE".equalsIgnoreCase(operationType)) {
                executionRecordService.acceptedPaperClose(reservation.record(), paperClosePrice, paperPositionId,
                    reservation.record().getTargetQuantity() == null ? request.quantity() : reservation.record().getTargetQuantity());
            } else {
                executionRecordService.accepted(reservation.record(), exchangeResult.orderId(), exchangeResult.status());
            }
            recordDecision(operationType, credentialId, strategyId, strategyInstanceId, symbol, idempotencyKey, runMode, "PARTIALLY_FILLED".equals(exchangeResult.status()) ?
                "PARTIALLY_FILLED" : "ACCEPTED", "交易所已受理，等待成交事实", request, exchangeResult, null, null);
            try {
                if (("LIVE".equalsIgnoreCase(runMode) || "TESTNET".equalsIgnoreCase(runMode))
                    && strategyId != null && strategyInstanceId != null) {
                    if (acceptanceJournal == null) {
                        throw new IllegalStateException("缺少事务性策略订单来源记录");
                    }
                    acceptanceJournal.persist(credentialId, strategyId, strategyInstanceId, runMode, operationType, request, exchangeResult,
                        openCommand == null ? null : openCommand.leverage() == null ? 1 : openCommand.leverage(),
                        openCommand == null || openCommand.symbolRule() == null ? null : openCommand.symbolRule().priceTickSize());
                } else {
                    orderLedgerService.upsert(credentialId, strategyId, strategyInstanceId, request, exchangeResult,
                        openCommand == null ? null : openCommand.leverage() == null ? 1 : openCommand.leverage(),
                        openCommand == null || openCommand.symbolRule() == null ? null : openCommand.symbolRule().priceTickSize());
                }
            } catch (RuntimeException ledgerEx) {
                // 交易所已经返回订单结果；本地账本失败不能把执行事实改写为 FAILED。由恢复/对账补齐账本。
                throw ledgerEx;
            }
            if (dispatchTicket != null) {
                if (testnetDispatchTicket) {
                    testnetDispatcher.acknowledged(dispatchTicket, exchangeResult.orderId());
                } else {
                    requireLiveDispatcher().acknowledged(dispatchTicket, exchangeResult.orderId());
                }
                dispatchTicket = null;
            }
            return new ExecutionResult(true, exchangeResult.status(), exchangeResult.orderId(), exchangeResult.clientOrderId());
        } catch (RuntimeException ex) {
            if (dispatchTicket != null) {
                try {
                    if (testnetDispatchTicket) {
                        if (exchangeResult == null && (!exchangeAttempted || isDefinitelyNotSent(ex))) {
                            testnetDispatcher.notSent(dispatchTicket);
                        } else {
                            testnetDispatcher.unknown(dispatchTicket);
                        }
                    } else if (exchangeResult == null && (!exchangeAttempted || isDefinitelyNotSent(ex))) {
                        requireLiveDispatcher().notSent(dispatchTicket);
                    } else {
                        requireLiveDispatcher().unknown(dispatchTicket);
                    }
                } catch (RuntimeException dispatchEx) {
                    ex.addSuppressed(dispatchEx); // Keep unresolved dispatch facts for verified recovery.
                }
            }
            boolean deferredHedgeSnapshot = preapprovedHedgeLeg && !exchangeAttempted && exchangeResult == null
                && ex instanceof PreapprovedHedgeSnapshotDeferredException;
            String logStatus = exchangeResult != null ? "ACCEPTED" :
                exchangeAttempted && !isDefinitelyNotSent(ex) ? "UNKNOWN" : deferredHedgeSnapshot ? "DEFERRED" : "FAILED";
            recordDecision(operationType, credentialId, strategyId, strategyInstanceId, symbol, idempotencyKey, runMode, logStatus,
                org.dromara.quant.decision.TradeDecisionLogService.safeReason(ex), logRequest, exchangeResult, ex == null ? null : "EXECUTION_FAILURE", null);
            if (deferredHedgeSnapshot && reservedRecord != null && "RESERVED".equalsIgnoreCase(reservedRecord.getExecutionStatus())) {
                if (!executionRecordService.releaseReservedOpenClaim(reservedRecord, reservationClaimToken)) {
                    log.error("双向预留腿快照暂不可用且领取令牌无法释放，执行状态仍保留核查 instanceId={} idempotencyKey={}",
                        strategyInstanceId, idempotencyKey);
                }
            } else if (exchangeResult == null && isDefinitelyNotSent(ex)) {
                if (reservedRecord != null && "OPEN".equalsIgnoreCase(operationType)
                    && "RESERVED".equalsIgnoreCase(reservedRecord.getExecutionStatus())) {
                    executionRecordService.failReservedOpen(reservedRecord, reservationClaimToken, ex.getMessage());
                } else {
                    boolean reduceOnlyConflict = reservedRecord != null && "CLOSE".equals(operationType)
                        && ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException rejection
                        && Integer.valueOf(-2022).equals(rejection.code());
                    executionRecordService.failed(reservation.record(), reduceOnlyConflict
                        ? ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX + ex.getMessage() : ex.getMessage());
                }
                if (openCommand != null) {
                    openCapacityService.releaseFailed(credentialId, idempotencyKey);
                }
            } else if (exchangeResult == null && exchangeAttempted) {
                // 下单请求已经发往交易所但没有拿到确定响应，禁止标记 FAILED，避免后续重复下单。
                executionRecordService.markUnknown(reservation.record(), ex.getMessage());
            } else if (exchangeResult == null) {
                if (reservedRecord != null && "OPEN".equalsIgnoreCase(operationType)
                    && "RESERVED".equalsIgnoreCase(reservedRecord.getExecutionStatus())) {
                    executionRecordService.failReservedOpen(reservedRecord, reservationClaimToken, ex.getMessage());
                } else {
                    executionRecordService.failed(reservation.record(), ex.getMessage());
                }
                if (openCommand != null) {
                    openCapacityService.releaseFailed(credentialId, idempotencyKey);
                }
            }
            throw ex;
        }
    }

    /** 在首次外部副作用前升级已领取的 OPEN/CLOSE RESERVED。 */
    private void promoteReservedBeforeDispatch(String operationType,
                                               org.dromara.quant.execution.domain.QuantExecutionRecord record,
                                               String claimToken) {
        boolean promoted = "OPEN".equalsIgnoreCase(operationType)
            ? executionRecordService.promoteReservedOpen(record, claimToken, java.time.LocalDateTime.now(java.time.ZoneOffset.UTC))
            : executionRecordService.promoteReservedManualClose(record, claimToken, java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
        if (!promoted) {
            throw new IllegalStateException("预留执行记录状态升级失败，禁止发送或结算订单");
        }
    }

    /**
     * 本地 REST 调度器明确表示请求尚未发出时，不能把它记为 UNKNOWN。
     * 仅在尚未收到交易所订单结果的执行阶段使用该判定。
     */
    private static boolean isDefinitelyNotSent(RuntimeException error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException
                || current instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException
                || current instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException) {
                return true;
            }
        }
        return false;
    }

    void requireCurrentAccountLease(Long credentialId, Long expectedEpoch) {
        if (expectedEpoch == null) {
            return;
        }
        var verifier = liveUserStreamLease;
        if (verifier == null) {
            throw new IllegalStateException("LIVE 策略开仓缺少账户级用户流租约验证器");
        }
        verifier.requireCurrentEpoch(credentialId, expectedEpoch);
    }

    private LiveOrderDispatcher requireLiveDispatcher() {
        LiveOrderDispatcher value = liveDispatcher;
        if (value == null) {
            throw new IllegalStateException("LIVE 订单调度器不可用，拒绝直接调用交易所");
        }
        return value;
    }

    /**
     * State is re-read directly before the exchange call; stale strategy shares fail closed.
     */
    private void verifyLiveCloseOwnership(String operation, Long credentialId, Long strategyId, Long instanceId,
                                          String symbol, String idempotencyKey, String runMode,
                                          ExchangeGateway.OrderRequest request, Long positionId, String positionCycleKey) {
        if (!"LIVE".equalsIgnoreCase(runMode) || !"CLOSE".equals(operation) || instanceId == null) {
            return;
        }
        var guard = closeOwnershipGuard;
        if (guard == null) {
            throw new IllegalStateException("LIVE 策略平仓缺少持仓归属验证器");
        }
        guard.requireOwnedClose(credentialId, strategyId, instanceId, symbol, positionId,
            positionCycleKey, request.side(), request.quantity(), idempotencyKey);
    }

    private void recordDecision(String operation, Long credentialId, Long strategyId, Long instanceId, String symbol, String executionKey, String runMode, String status,
                                String reason, ExchangeGateway.OrderRequest request, ExchangeGateway.OrderResult result, String reasonCode, java.time.Instant tradeTime) {
        if (decisionLogs == null) {
            return;
        }
        decisionLogs.record(org.dromara.quant.decision.DecisionLogEvent.builder().eventKey(org.dromara.quant.decision.TradeDecisionLogRepository.executionKey(credentialId,
            executionKey)).recordType("EXECUTION").credentialId(credentialId).strategyId(strategyId).strategyInstanceId(instanceId).symbol(symbol).runMode(runMode).operation(operation).status(status).direction(request == null ? null : ("OPEN".equals(operation) == "BUY".equals(request.side()) ? "LONG" : "SHORT")).quantity(request == null ? null : request.quantity()).price(request == null ? null : request.price()).reasonCode(reasonCode == null ? "EXECUTION_RESULT" : reasonCode).reason(reason).idempotencyKey(executionKey).orderId(result == null ? null : result.orderId()).clientOrderId(request == null ? (result == null ? null : result.clientOrderId()) : request.clientOrderId()).eventTime(java.time.Instant.now()).tradeTime(tradeTime).build());
    }

    /**
     * 抢占执行幂等记录并判断当前调用是否拥有执行权。
     */
    private QuantExecutionRecordReservation reserve(String operationType, Long credentialId, Long strategyId, Long strategyInstanceId, String symbol, String idempotencyKey,
                                                    String clientOrderId) {
        return reserve(operationType, credentialId, strategyId, strategyInstanceId, symbol, idempotencyKey, clientOrderId, null, null);
    }

    private QuantExecutionRecordReservation reserve(String operationType, Long credentialId, Long strategyId, Long strategyInstanceId, String symbol, String idempotencyKey,
                                                    String clientOrderId, Long positionId, String positionCycleKey) {
        if ((positionId == null) != (positionCycleKey == null)
            || positionId != null && (positionId <= 0 || positionCycleKey.isBlank())) {
            throw new IllegalArgumentException("执行幂等身份必须同时包含有效持仓ID和周期键");
        }
        if (credentialId == null) {
            throw new IllegalArgumentException("缺少凭证ID");
        }
        var existing = executionRecordService.find(credentialId, idempotencyKey);
        if (existing != null) {
            requireMatchingPositionIdentity(existing, positionId, positionCycleKey);
            return existingReservation(existing);
        }
        var record = positionId == null
            ? executionRecordService.tryCreatePending(credentialId, strategyId, strategyInstanceId, operationType, symbol, idempotencyKey, clientOrderId)
            : executionRecordService.tryCreatePending(credentialId, strategyId, strategyInstanceId, operationType, symbol, idempotencyKey,
                clientOrderId, positionId, positionCycleKey);
        if (record != null) {
            return new QuantExecutionRecordReservation(record, true, null);
        }
        existing = executionRecordService.find(credentialId, idempotencyKey);
        if (existing == null) {
            throw new IllegalStateException("无法创建执行幂等记录");
        }
        requireMatchingPositionIdentity(existing, positionId, positionCycleKey);
        return existingReservation(existing);
    }

    private static void requireMatchingPositionIdentity(org.dromara.quant.execution.domain.QuantExecutionRecord record,
                                                         Long positionId, String positionCycleKey) {
        if (positionId != null && (!java.util.Objects.equals(record.getPositionId(), positionId)
            || !java.util.Objects.equals(record.getPositionCycleKey(), positionCycleKey))) {
            throw new IllegalStateException("幂等执行记录与请求的持仓周期身份不匹配，拒绝复用");
        }
    }

    /**
     * 根据既有执行记录构造可复用的执行结果。
     */
    private QuantExecutionRecordReservation existingReservation(org.dromara.quant.execution.domain.QuantExecutionRecord existing) {
        if ("PENDING".equals(existing.getExecutionStatus()) || "UNKNOWN".equals(existing.getExecutionStatus())) {
            throw new IllegalStateException("幂等请求正在等待交易所/恢复流程确认：" + existing.getIdempotencyKey());
        }
        if ("FAILED".equals(existing.getExecutionStatus())) {
            throw new IllegalStateException("幂等请求已失败，请使用新的幂等键重试：" + existing.getIdempotencyKey());
        }
        boolean accepted = "CONFIRMED".equals(existing.getExecutionStatus()) || "RECOVERED".equals(existing.getExecutionStatus());
        String status = existing.getExchangeOrderStatus() == null ? existing.getExecutionStatus() : existing.getExchangeOrderStatus();
        return new QuantExecutionRecordReservation(existing, false, new ExecutionResult(accepted, status, existing.getExchangeOrderId(), existing.getClientOrderId()));
    }

    /**
     * 在 LIVE 模式下执行实盘安全闸门检查。
     */
    private void checkLive(String operationType, String runMode, ExecutionSafetyContext safety, ExchangeGateway.Credential credential, ExchangeGateway.SymbolRule rule) {
        if (!"LIVE".equalsIgnoreCase(runMode)) {
            return;
        }
        boolean closing = "CLOSE".equalsIgnoreCase(operationType);
        if (credential == null || safety == null || !closing && rule == null) {
            throw new LiveTradingGate.LiveTradingBlockedException();
        }
        // 减仓不依赖本地导入规则；close 会读取交易所规则并验证数量，账户权限与授权仍需通过。
        // 系统新开仓开关不能阻止既有仓位的明确减仓。
        liveTradingGate.check(new LiveTradingGate.Checkpoint(closing || safety.systemLiveEnabled(), safety.accountLiveEnabled(), safety.futuresTradePermission(),
            safety.withdrawalDisabled(), safety.connectivityVerified(), safety.accountAuthorized(), closing || safety.riskConfigured(),
            closing || rule.minNotional() != null && rule.minNotional().signum() > 0, closing || safety.approvedAndNotTripped()));
    }

    /**
     * 派发票据持久化后重新读取账户和风控状态，尽量缩小配置变化到 Binance 发单之间的窗口。
     */
    private void recheckLiveBeforeDispatch(String operationType, Long credentialId, String symbol, String idempotencyKey, ExecutionSafetyContext safety,
                                          ExchangeGateway.SymbolRule rule, BigDecimal notional) {
        boolean closing = "CLOSE".equalsIgnoreCase(operationType);
        var latestCredential = credentialMapper == null ? null : credentialMapper.selectById(credentialId);
        var latestRisk = closing || riskConfigMapper == null ? null : riskConfigMapper.selectOne(
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<org.dromara.quant.risk.domain.QuantRiskConfig>()
                .eq(org.dromara.quant.risk.domain.QuantRiskConfig::getCredentialId, credentialId));
        if (latestCredential == null || !"0".equals(latestCredential.getStatus()) || !"LIVE".equalsIgnoreCase(latestCredential.getRunMode())) {
            throw new LiveTradingGate.LiveTradingBlockedException(java.util.List.of("LIVE 账户状态已变化或凭证不可用"));
        }
        boolean approved = closing;
        if (!closing) {
            if (latestRisk == null || riskDecisionService == null || notional == null || notional.signum() <= 0) {
                throw new LiveTradingGate.LiveTradingBlockedException(java.util.List.of("最终派发缺少最新风控配置或有效订单金额"));
            }
            riskDecisionService.requireOpenApproved(credentialId, symbol, notional, "LIVE", idempotencyKey);
            approved = true;
        }
        if (safety == null || quantProperties == null) {
            throw new LiveTradingGate.LiveTradingBlockedException();
        }
        liveTradingGate.check(new LiveTradingGate.Checkpoint(closing || quantProperties.getLive().isEnabled(), true,
            Boolean.TRUE.equals(latestCredential.getTradePermission()), Boolean.TRUE.equals(latestCredential.getWithdrawalDisabled()),
            "NORMAL".equalsIgnoreCase(latestCredential.getConnectionStatus()), safety.accountAuthorized(), closing || latestRisk != null,
            closing || rule != null && rule.minNotional() != null && rule.minNotional().signum() > 0, approved));
    }

    /**
     * 统一执行幂等抢占结果。
     *
     * @param record 执行幂等记录
     * @param owner  当前调用是否拥有执行权
     * @param result 对账结果
     */
    private record QuantExecutionRecordReservation(org.dromara.quant.execution.domain.QuantExecutionRecord record, boolean owner, ExecutionResult result) {
    }
}

