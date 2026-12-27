package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.AccountPositionSnapshotQuery;
import org.dromara.quant.exchange.ExchangeCredentialFactory;
import org.dromara.quant.exchange.ExchangeCredentialAccess;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.market.AccountPositionCache;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.paper.PaperTradingService;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.risk.domain.QuantRiskConfig;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.dromara.quant.execution.spi.RuntimeCredentialSnapshot;
import org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * 交易执行应用层。所有手工/策略交易统一经过这里进入 Execution Engine。
 */
@RequiredArgsConstructor
@Service
public class TradeExecutionApplicationService implements org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability, ExchangeCredentialAccess {
    /**
     * 交易凭证 Mapper。
     */
    private final QuantCredentialMapper credentialMapper;
    /**
     * 交易对 Mapper。
     */
    private final QuantSymbolMapper symbolMapper;
    /**
     * risk 数据访问 Mapper。
     */
    private final QuantRiskConfigMapper riskMapper;
    /**
     * 统一交易执行端口。
     */
    private final TradeExecutionPort executionPort;
    /**
     * 量化模块配置。
     */
    private final QuantProperties properties;
    /**
     * 交易所统一网关。
     */
    private final ExchangeGateway gateway;
    private final AccountPositionSnapshotQuery accountPositionSnapshotQuery;
    /**
     * 持仓 Mapper。
     */
    private final QuantPositionMapper positionMapper;
    /**
     * PAPER 模拟交易服务。
     */
    private final PaperTradingService paperTradingService;
    private final TradingPreparationService preparationService;
    @Autowired(required = false)
    private org.dromara.quant.reconcile.TradingReconciliationService tradingReconciliation;
    @Autowired
    private ExecutionRecoveryService executionRecoveryService;
    @Autowired
    private org.dromara.quant.decision.spi.StrategyDecisionLogCapability decisionLogs;
    @Autowired
    private AccountPositionCache positionCache;
    @Autowired
    private OpenCapacityService openCapacityService;
    @Autowired
    private org.dromara.quant.notification.spi.StrategyTradeNotificationCapability notificationService;

    /**
     * 由用户手工发起统一平仓执行。
     */
    public ExecutionResult closeByUser(ClosePositionRequest request) {
        QuantCredential credential = requireCredential(request.getCredentialId());
        assertOwner(credential);
        recordManualClose(request, credential, "REQUESTED", "手动平仓", null, null, false);
        try {
            return closeByUserAuthorized(request, credential);
        } catch (RuntimeException ex) {
            String logStatus =
                ex instanceof org.dromara.common.core.exception.ServiceException || ex instanceof IllegalArgumentException || ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException || ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException ? "FAILED" : "UNKNOWN";
            recordManualClose(request, credential, logStatus, org.dromara.quant.decision.TradeDecisionLogSupport.safeReason(ex), null, null, false);
            throw ex;
        }
    }

    private ExecutionResult closeByUserAuthorized(ClosePositionRequest request, QuantCredential credential) {
        QuantSymbol symbol = requireSymbol(request.getSymbol(), true);
        ExchangeGateway.Credential exchangeCredential = toCredential(credential);
        if ("PAPER".equalsIgnoreCase(credential.getRunMode())) {
            QuantPosition position =
                positionMapper.selectOne(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credential.getId()).eq(QuantPosition::getSymbol,
                    request.getSymbol()).eq(QuantPosition::getPositionSide, request.getPositionSide()));
            if (position == null || position.getQuantity() == null || position.getQuantity().signum() <= 0) {
                throw new ServiceException("当前 PAPER 持仓不存在");
            }
            if (request.getQuantity().compareTo(position.getQuantity()) > 0) {
                throw new ServiceException("平仓数量超过当前 PAPER 持仓");
            }
            String closeSide = "SHORT".equalsIgnoreCase(position.getPositionSide()) ? "BUY" : "SELL";
            BigDecimal closePrice = position.getMarkPrice();
            if (closePrice == null || closePrice.signum() <= 0) {
                throw new ServiceException("PAPER 持仓缺少有效标记价格，等待行情恢复后再平仓");
            }
            ExecutionResult result = executionPort.close(new ClosePositionCommand(credential.getId(), null, null, exchangeCredential, request.getSymbol(), closeSide, "MARKET",
                request.getQuantity(), null, position.getPositionSide(), request.getIdempotencyKey(), credential.getRunMode(), symbolRule(symbol), safety(credential, null, true),
                null, null, null, closePrice, position.getId()));
            PaperTradingService.PaperCloseSettlement settlement = paperTradingService.settlePaperExecution(
                credential.getId(), request.getIdempotencyKey(), position.getId(), request.getQuantity(), closePrice);
            var paperAccount = paperTradingService.find(credential.getId());
            String direction = position.getQuantity().signum() < 0 || "SHORT".equalsIgnoreCase(position.getPositionSide()) ? "SHORT" : "LONG";
            notificationService.notifyClosePaper(null, credential.getId(), request.getSymbol(), direction, settlement.closedQuantity(),
                position.getEntryPrice(), settlement.fillPrice(), settlement.realizedPnl(), symbol.getQuoteAsset(),
                paperAccount == null ? null : paperAccount.getBalance(), paperAccount == null ? null : paperAccount.getAvailableBalance(),
                paperAccount == null ? null : paperAccount.getUnrealizedPnl(), null, null, java.time.Instant.now(), null,
                "MANUAL", "手动平仓", request.getIdempotencyKey(), position.getLeverage());
            recordManualClose(request, credential, "FILLED", "手动平仓", position.getPositionSide(), closePrice, true);
            return result;
        }
        ExchangeGateway.PositionSnapshot position =
            gateway.queryPositions(exchangeCredential, request.getSymbol()).stream().filter(item -> request.getPositionSide() == null || request.getPositionSide().isBlank() || item.side().equalsIgnoreCase(request.getPositionSide())).findFirst().orElseThrow(() -> new ServiceException("当前持仓不存在"));
        BigDecimal available = position.quantity().abs();
        if (request.getQuantity().compareTo(available) > 0) {
            throw new ServiceException("平仓数量超过当前持仓");
        }
        String closeSide = position.quantity().signum() < 0 || "SHORT".equalsIgnoreCase(position.side()) ? "BUY" : "SELL";
        String positionSide = normalizePositionSide(exchangeCredential, closeSide, position.side());
        ExecutionResult result = executionPort.close(new ClosePositionCommand(credential.getId(), null, null, exchangeCredential, request.getSymbol(), closeSide, "MARKET", request.getQuantity(),
            null, positionSide, request.getIdempotencyKey(), credential.getRunMode(), symbolRule(symbol), safety(credential, null, true)));
        if (result.orderId() != null) {
            String direction = position.quantity().signum() < 0 || "SHORT".equalsIgnoreCase(position.side()) ? "SHORT" : "LONG";
            try {
                notificationService.notifyCloseByOrder(null, credential.getId(), request.getSymbol(), direction, request.getQuantity(),
                    position.entryPrice(), result.orderId(), symbol.getQuoteAsset(), null, null, null, "MANUAL", "手动平仓",
                    request.getIdempotencyKey(), position.leverage());
            } catch (RuntimeException ex) {
                // 平仓事实已提交，通知查询失败不得把成功的交易伪装成执行失败。
                org.slf4j.LoggerFactory.getLogger(TradeExecutionApplicationService.class)
                    .error("手动平仓已提交，但成交通知核算失败 credentialId={} symbol={} orderId={}",
                        credential.getId(), request.getSymbol(), result.orderId(), ex);
            }
        }
        return result;
    }

    private void recordManualClose(ClosePositionRequest request, QuantCredential credential, String status, String reason, String direction, BigDecimal price, boolean filled) {
        if (decisionLogs == null) {
            return;
        }
        decisionLogs.record(org.dromara.quant.decision.DecisionLogEvent.builder().eventKey(org.dromara.quant.decision.TradeDecisionLogRepository.executionKey(credential.getId(),
            request.getIdempotencyKey())).recordType("EXECUTION").credentialId(credential.getId()).accountName(credential.getAccountName()).strategyName("手动操作").runMode(credential.getRunMode()).symbol(request.getSymbol()).operation("CLOSE").direction(direction == null ? ("BOTH".equalsIgnoreCase(request.getPositionSide()) ? null : request.getPositionSide()) : direction).quantity(request.getQuantity()).price(price).status(status).reasonCode("REQUESTED".equals(status) || filled ? "MANUAL_CLOSE" : "EXECUTION_FAILURE").reason(reason).idempotencyKey(request.getIdempotencyKey()).eventTime(java.time.Instant.now()).tradeTime(filled ? java.time.Instant.now() : null).build());
    }

    /**
     * 由用户手工发起统一撤单执行。
     */
    public ExecutionResult cancelByUser(CancelOrderRequest request) {
        QuantCredential credential = requireCredential(request.getCredentialId());
        assertOwner(credential);
        return executionPort.cancel(new CancelOrderCommand(credential.getId(), toCredential(credential), request.getSymbol(), request.getOrderId(), request.getClientOrderId(),
            request.getIdempotencyKey(), credential.getRunMode()));
    }

    /**
     * 由策略 Runtime 撤销已经确认身份的待处理订单。
     */
    @Override
    public ExecutionResult cancelByRuntime(Long credentialId, String symbol, Long orderId, String clientOrderId, String idempotencyKey) {
        QuantCredential credential = requireCredential(credentialId);
        return executionPort.cancel(new CancelOrderCommand(credential.getId(), toCredential(credential), symbol, orderId, clientOrderId,
            idempotencyKey, credential.getRunMode()));
    }

    /** 双腿策略平仓必须显式携带本地持仓ID和持仓周期键，禁止按交易对或时间推断归属。 */
    @Override
    public ExecutionResult closeByRuntime(Long credentialId, Long strategyId, Long strategyInstanceId, String symbol, String side, String positionSide, BigDecimal quantity,
                                          String idempotencyKey, Long credentialRuntimeVersion, BigDecimal paperClosePrice, Long paperPositionId,
                                          Long positionId, String positionCycleKey) {
        if ((positionId == null) != (positionCycleKey == null)
            || positionId != null && (positionId <= 0 || positionCycleKey.isBlank() || positionCycleKey.length() > 36)) {
            throw new IllegalArgumentException("策略平仓持仓身份必须同时包含有效持仓ID和周期键");
        }
        QuantCredential credential = requireCredential(credentialId);
        QuantSymbol symbolEntity = requireSymbol(symbol, true);
        ExchangeGateway.Credential exchangeCredential = toCredential(credential);
        String resolvedPositionSide = normalizePositionSide(exchangeCredential, side, positionSide);
        return executionPort.close(new ClosePositionCommand(credentialId, strategyId, strategyInstanceId, exchangeCredential, symbol, side, "MARKET", quantity, null,
            resolvedPositionSide, idempotencyKey, credential.getRunMode(), symbolRule(symbolEntity), safety(credential, null, true),
            credentialRuntimeVersion, null, null, paperClosePrice, paperPositionId, positionId, positionCycleKey));
    }

    /**
     * 由 ActiveRuntime 消费已原子领取的策略人工平仓预留命令。
     */
    public ExecutionResult closeReservedByRuntime(QuantExecutionRecord reservation, String direction, String claimToken,
                                                  Long credentialRuntimeVersion) {
        return closeReservedByRuntime(reservation, direction, claimToken, credentialRuntimeVersion, null);
    }

    @Override
    public ExecutionResult closeReservedByRuntime(QuantExecutionRecord reservation, String direction, String claimToken,
                                                  Long credentialRuntimeVersion, BigDecimal paperClosePrice) {
        if (reservation == null || reservation.getId() == null || reservation.getCredentialId() == null
            || reservation.getStrategyId() == null || reservation.getStrategyInstanceId() == null
            || reservation.getSymbol() == null || reservation.getTargetQuantity() == null
            || reservation.getIdempotencyKey() == null || reservation.getClientOrderId() == null
            || !"CLOSE".equalsIgnoreCase(reservation.getOperationType())
            || !"RESERVED".equalsIgnoreCase(reservation.getExecutionStatus())
            || claimToken == null || !claimToken.equals(reservation.getClaimToken())
            || !("LONG".equalsIgnoreCase(direction) || "SHORT".equalsIgnoreCase(direction))) {
            throw new IllegalArgumentException("策略人工平仓预留上下文不完整或方向无效");
        }
        QuantCredential credential = requireCredential(reservation.getCredentialId());
        QuantSymbol symbolEntity = requireSymbol(reservation.getSymbol(), true);
        ExchangeGateway.Credential exchangeCredential = toCredential(credential);
        String side = "SHORT".equalsIgnoreCase(direction) ? "BUY" : "SELL";
        String resolvedPositionSide = normalizePositionSide(exchangeCredential, side, direction);
        return executionPort.close(new ClosePositionCommand(credential.getId(), reservation.getStrategyId(),
            reservation.getStrategyInstanceId(), exchangeCredential, reservation.getSymbol(), side, "MARKET",
            reservation.getTargetQuantity(), null, resolvedPositionSide, reservation.getIdempotencyKey(),
            credential.getRunMode(), symbolRule(symbolEntity), safety(credential, null, true),
            credentialRuntimeVersion, reservation.getId(), claimToken, paperClosePrice, null,
            reservation.getPositionId(), reservation.getPositionCycleKey()));
    }

    /**
     * 消费双向策略在轮次事务中领取的 OPEN RESERVED。price 使用轮次确认的共同参考价格。
     */
    public ExecutionResult openReservedByRuntime(QuantExecutionRecord reservation, String positionSide, String claimToken,
                                                 BigDecimal price, int leverage, String marginMode,
                                                 Long credentialRuntimeVersion, Long computeEpoch, java.time.Instant eventTime) {
        return openReservedByRuntime(reservation, positionSide, claimToken, price, leverage, marginMode,
            credentialRuntimeVersion, computeEpoch, eventTime, null);
    }

    @Override
    public ExecutionResult openReservedByRuntime(QuantExecutionRecord reservation, String positionSide, String claimToken,
                                                 BigDecimal price, int leverage, String marginMode,
                                                 Long credentialRuntimeVersion, Long computeEpoch, java.time.Instant eventTime,
                                                 OpenPositionCommand.ExecutionRuleSnapshot executionRuleSnapshot) {
        return openReservedByRuntime(reservation, positionSide, claimToken, null, price, leverage, marginMode,
            credentialRuntimeVersion, computeEpoch, eventTime, executionRuleSnapshot);
    }

    @Override
    public ExecutionResult openPreapprovedHedgeLegByRuntime(QuantExecutionRecord reservation, String positionSide,
                                                             String claimToken, String siblingIdempotencyKey,
                                                             BigDecimal price, int leverage, String marginMode,
                                                             Long credentialRuntimeVersion, Long computeEpoch,
                                                             java.time.Instant eventTime,
                                                             OpenPositionCommand.ExecutionRuleSnapshot executionRuleSnapshot) {
        if (siblingIdempotencyKey == null || siblingIdempotencyKey.isBlank()) {
            throw new IllegalArgumentException("双向开仓缺少另一条腿的幂等身份");
        }
        return openReservedByRuntime(reservation, positionSide, claimToken, siblingIdempotencyKey, price, leverage,
            marginMode, credentialRuntimeVersion, computeEpoch, eventTime, executionRuleSnapshot);
    }

    @Override
    public ExchangeGateway.SymbolRule queryCloseQuantityRuleForRuntime(Long credentialId, String symbol) {
        QuantCredential credential = requireCredential(credentialId);
        if (!"LIVE".equalsIgnoreCase(credential.getRunMode()) && !"TESTNET".equalsIgnoreCase(credential.getRunMode())) {
            throw new IllegalStateException("非交易所运行模式不能证明历史市价平仓数量");
        }
        return gateway.queryTradingRule(toCredential(credential), symbol);
    }

    @Override
    public java.time.Instant openSignalExpiryCutoffForRuntime(String runMode) {
        return java.time.Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(runMode))
            .minusMillis(Math.max(1L, properties.getMarket().getMaxEventAgeMillis()));
    }

    @Override
    public int reconcileOrderFillsForRuntime(Long credentialId, String symbol, Long exchangeOrderId) {
        if (tradingReconciliation == null) {
            throw new IllegalStateException("成交事实补偿服务尚未就绪");
        }
        return tradingReconciliation.reconcileOrderFills(requireCredential(credentialId), symbol, exchangeOrderId);
    }

    @Override
    public ExchangeGateway.OrderSnapshot recheckFilledHedgeOpenForRuntime(Long credentialId, Long instanceId, String symbol, String leg,
                                               String idempotencyKey, Long exchangeOrderId) {
        return executionRecoveryService.recheckFilledHedgeOpen(credentialId, instanceId, symbol, leg, idempotencyKey, exchangeOrderId);
    }

    private record PreparedHedgeOpenRead(Long credentialId, Long instanceId, String symbol, String leg,
                                         String key, Long orderId, ExecutionRecoveryService.PreparedHedgeOpenOrder order,
                                         org.dromara.quant.reconcile.TradingReconciliationService.PreparedOpeningFills trades,
                                         org.dromara.quant.reconcile.TradingReconciliationService.PreparedTestnetOpenPositions positions,
                                         java.util.concurrent.atomic.AtomicBoolean fillsCommitted) implements PreparedHedgeOpen { }

    @Override
    public PreparedHedgeOpen prepareHedgeOpenForRuntime(Long credentialId, Long instanceId, String symbol, String leg,
                                                        String idempotencyKey, Long exchangeOrderId) {
        if (tradingReconciliation == null) return null;
        var credential = requireCredential(credentialId);
        if (!tradingReconciliation.canPrepareOpeningFills(credential, symbol, exchangeOrderId)) return null;
        var exact = executionRecoveryService.prepareFilledHedgeOpen(credentialId, instanceId, symbol, leg, idempotencyKey, exchangeOrderId);
        if (exact == null) return null;
        if (!executionRecoveryService.matchesCredential(exact, credential)) return null;
        org.dromara.quant.reconcile.TradingReconciliationService.PreparedOpeningFills trades;
        org.dromara.quant.reconcile.TradingReconciliationService.PreparedTestnetOpenPositions positions = null;
        if ("TESTNET".equalsIgnoreCase(credential.getRunMode())
            && !org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            // The order is already authenticated FILLED; only independent read-only facts overlap.
            try (var reads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var positionRead = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> tradingReconciliation.prepareTestnetOpenPositions(credential), reads);
                trades = tradingReconciliation.prepareOpeningFills(credential, symbol, exchangeOrderId, exact.order());
                positions = positionRead.join();
            }
        } else {
            trades = tradingReconciliation.prepareOpeningFills(credential, symbol, exchangeOrderId, exact.order());
        }
        return trades == null ? null : new PreparedHedgeOpenRead(credentialId, instanceId, symbol, leg, idempotencyKey,
            exchangeOrderId, exact, trades, positions, new java.util.concurrent.atomic.AtomicBoolean());
    }

    @Override
    public int commitHedgeOpenForRuntime(PreparedHedgeOpen proof, Long credentialId, Long instanceId, String symbol,
                                        String leg, String idempotencyKey, Long exchangeOrderId) {
        if (!(proof instanceof PreparedHedgeOpenRead read)
            || !java.util.Objects.equals(read.credentialId(), credentialId) || !java.util.Objects.equals(read.instanceId(), instanceId)
            || !java.util.Objects.equals(read.symbol(), symbol) || !java.util.Objects.equals(read.leg(), leg)
            || !java.util.Objects.equals(read.key(), idempotencyKey) || !java.util.Objects.equals(read.orderId(), exchangeOrderId)) {
            throw new IllegalStateException("Prepared opening facts do not match the current hedge leg");
        }
        var credential = requireCredential(credentialId);
        var restored = new java.util.concurrent.atomic.AtomicReference<QuantExecutionRecord>();
        int count = tradingReconciliation.commitOpeningFills(credential, read.trades(),
            () -> restored.set(executionRecoveryService.applyPreparedHedgeOpen(read.order(), credential)));
        // Only after the fenced transaction commits may the existing LIVE exact-ticket waiter be released.
        executionRecoveryService.releasePreparedHedgeOpen(read.order(), requireCredential(credentialId), restored.get());
        read.fillsCommitted().set(true);
        return count;
    }

    @Override
    public java.util.List<ExchangeGateway.PositionSnapshot> tryCommitPreparedHedgeOpenPositions(
            PreparedHedgeOpen proof, Long credentialId, Long instanceId, String symbol, String leg,
            String idempotencyKey, Long exchangeOrderId, Integer leverage) {
        if (!(proof instanceof PreparedHedgeOpenRead read) || !read.fillsCommitted().get()
            || !java.util.Objects.equals(read.credentialId(), credentialId) || !java.util.Objects.equals(read.instanceId(), instanceId)
            || !java.util.Objects.equals(read.symbol(), symbol) || !java.util.Objects.equals(read.leg(), leg)
            || !java.util.Objects.equals(read.key(), idempotencyKey) || !java.util.Objects.equals(read.orderId(), exchangeOrderId)
            || read.positions() == null) return null;
        var credential = requireCredential(credentialId);
        if (!executionRecoveryService.matchesCredential(read.order(), credential)) return null;
        return tradingReconciliation.tryCommitTestnetOpenPositions(credential, read.positions(), read.order().order(), leg, leverage);
    }

    @Override
    public int reconcileOrderFillsForRuntime(Long credentialId, String symbol, Long exchangeOrderId, ExchangeGateway.OrderSnapshot verifiedOpeningOrder) {
        if (tradingReconciliation == null) throw new IllegalStateException("成交事实补偿服务尚未就绪");
        return tradingReconciliation.reconcileOrderFills(requireCredential(credentialId), symbol, exchangeOrderId, verifiedOpeningOrder);
    }

    private ExecutionResult openReservedByRuntime(QuantExecutionRecord reservation, String positionSide, String claimToken,
                                                  String siblingIdempotencyKey, BigDecimal price, int leverage, String marginMode,
                                                  Long credentialRuntimeVersion, Long computeEpoch, java.time.Instant eventTime,
                                                  OpenPositionCommand.ExecutionRuleSnapshot executionRuleSnapshot) {
        if (reservation == null || reservation.getId() == null || reservation.getCredentialId() == null
            || reservation.getStrategyId() == null || reservation.getStrategyInstanceId() == null
            || reservation.getSymbol() == null || reservation.getTargetQuantity() == null
            || reservation.getTargetQuantity().signum() <= 0 || reservation.getIdempotencyKey() == null
            || reservation.getClientOrderId() == null || reservation.getClientOrderId().isBlank()
            || !"OPEN".equalsIgnoreCase(reservation.getOperationType())
            || !"RESERVED".equalsIgnoreCase(reservation.getExecutionStatus())
            || claimToken == null || !claimToken.equals(reservation.getClaimToken())
            || !("LONG".equalsIgnoreCase(positionSide) || "SHORT".equalsIgnoreCase(positionSide))
            || price == null || price.signum() <= 0 || leverage <= 0 || marginMode == null || marginMode.isBlank()
            || computeEpoch == null || computeEpoch <= 0) {
            throw new IllegalArgumentException("双向 OPEN 预留上下文不完整或方向、价格、COMPUTE epoch 无效");
        }
        QuantCredential credential = requireCredential(reservation.getCredentialId());
        QuantSymbol symbolEntity = requireSymbol(reservation.getSymbol());
        ExchangeGateway.Credential exchangeCredential = toCredential(credential);
        String side = "LONG".equalsIgnoreCase(positionSide) ? "BUY" : "SELL";
        QuantRiskConfig risk = riskMapper.selectOne(new LambdaQueryWrapper<QuantRiskConfig>()
            .eq(QuantRiskConfig::getCredentialId, reservation.getCredentialId()));
        OpenPositionCommand command = new OpenPositionCommand(credential.getId(), reservation.getStrategyId(),
            reservation.getStrategyInstanceId(), exchangeCredential, reservation.getSymbol(), side, "MARKET",
            reservation.getTargetQuantity(), null, positionSide.toUpperCase(java.util.Locale.ROOT),
            reservation.getIdempotencyKey(), credential.getRunMode(), symbolRule(symbolEntity),
            leverage, marginMode, safety(credential, risk, true), reservation.getTargetQuantity().multiply(price),
            eventTime == null ? null : eventTime.plusMillis(Math.max(1, properties.getMarket().getMaxEventAgeMillis())),
            eventTime, credentialRuntimeVersion, computeEpoch, executionRuleSnapshot);
        return siblingIdempotencyKey == null
            ? executionPort.openReserved(command, reservation, claimToken)
            : executionPort.openPreapprovedHedgeLeg(command, reservation, claimToken, siblingIdempotencyKey);
    }

    /** 独立策略开仓必须携带实例持有的原始 COMPUTE epoch，不能在派发时重新获取代次。 */
    @Override
    public ExecutionResult openByRuntime(Long credentialId, Long strategyId, Long strategyInstanceId, String symbol, String side, String positionSide, BigDecimal quantity,
                                         BigDecimal price, int leverage, String marginMode, String idempotencyKey, java.time.Instant eventTime,
                                         Long credentialRuntimeVersion, Long computeEpoch) {
        return openRuntime(credentialId, strategyId, strategyInstanceId, symbol, side, positionSide, quantity,
            price, leverage, marginMode, idempotencyKey, eventTime, credentialRuntimeVersion, computeEpoch, null);
    }

    @Override
    public ExecutionResult openGuardedByRuntime(Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
                                                String side, String positionSide, BigDecimal quantity, BigDecimal price,
                                                int leverage, String marginMode, String idempotencyKey, java.time.Instant eventTime,
                                                Long credentialRuntimeVersion, java.util.function.BooleanSupplier dispatchApproval) {
        return openRuntime(credentialId, strategyId, strategyInstanceId, symbol, side, positionSide, quantity,
            price, leverage, marginMode, idempotencyKey, eventTime, credentialRuntimeVersion, null,
            java.util.Objects.requireNonNull(dispatchApproval));
    }

    private ExecutionResult openRuntime(Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
                                        String side, String positionSide, BigDecimal quantity, BigDecimal price,
                                        int leverage, String marginMode, String idempotencyKey, java.time.Instant eventTime,
                                        Long credentialRuntimeVersion, Long computeEpoch, java.util.function.BooleanSupplier dispatchApproval) {
        if (computeEpoch != null && (computeEpoch <= 0 || strategyId == null || strategyInstanceId == null)) {
            throw new IllegalArgumentException("独立策略开仓必须提供有效策略实例和 COMPUTE epoch");
        }
        QuantCredential credential = requireCredential(credentialId);
        QuantSymbol symbolEntity = requireSymbol(symbol);
        ExchangeGateway.Credential exchangeCredential = toCredential(credential);
        if (leverage <= 0) {
            throw new ServiceException("杠杆必须大于 0");
        }
        BigDecimal notional = quantity.multiply(price == null ? ("TESTNET".equalsIgnoreCase(credential.getRunMode()) ? gateway.queryPrice(credential.getRunMode(), symbol) :
            gateway.queryPrice(symbol)).markPrice() : price);
        // 最终风险审批在统一执行入口与容量占位的同一短事务中完成，避免重复查询和过期审批。
        QuantRiskConfig risk = riskMapper.selectOne(new LambdaQueryWrapper<QuantRiskConfig>().eq(QuantRiskConfig::getCredentialId, credentialId));
        String resolvedPositionSide = "PAPER".equalsIgnoreCase(credential.getRunMode()) ? normalizePositionSide(exchangeCredential, side, positionSide) : positionSide;
        return executionPort.open(new OpenPositionCommand(credentialId, strategyId, strategyInstanceId, exchangeCredential, symbol, side, "MARKET", quantity, null,
            resolvedPositionSide, idempotencyKey, credential.getRunMode(), symbolRule(symbolEntity), leverage, marginMode, safety(credential, risk, true), notional,
            eventTime == null ? null : eventTime.plusMillis(Math.max(1, properties.getMarket().getMaxEventAgeMillis())), eventTime, credentialRuntimeVersion, computeEpoch, null, dispatchApproval));
    }

    /**
     * 只读取可信缓存，在覆盖旧 CLOSED 状态之前清理已确认关闭的开仓预留。
     */
    @Override
    public void releaseClosedOpenReservationsForRuntime(Long credentialId, Long instanceId, String symbol, String runMode) {
        var positions = "PAPER".equalsIgnoreCase(runMode) ? java.util.List.<ExchangeGateway.PositionSnapshot>of() : positionCache.requirePositions(credentialId);
        openCapacityService.releaseClosedForInstance(credentialId, instanceId, symbol, positions);
    }

    /**
     * 只读重试准入校验，复用可信缓存及容量规则，不产生交易请求或账本记录。
     */
    @Override
    public void requireOpenCapacityForRuntime(Long credentialId, Long strategyId, Long instanceId, String symbol, String side, BigDecimal quantity, BigDecimal price,
                                              int leverage, String marginMode, String runMode, org.dromara.quant.market.AccountBalanceSnapshot balance) {
        var positions = "PAPER".equalsIgnoreCase(runMode) ? null : positionCache.requirePositions(credentialId);
        var command = new OpenPositionCommand(credentialId, strategyId, instanceId, null, symbol, side, "MARKET", quantity, null, null, "RETRY_CHECK:" + instanceId, runMode,
            null, leverage, null, null);
        boolean hedgeModeConfirmed = false;
        if ("LIVE".equalsIgnoreCase(runMode)) {
            var prepared = preparationService.requireReady(credentialId, symbol, leverage, marginMode);
            hedgeModeConfirmed = prepared.positionMode() != null && prepared.positionMode().hedgeMode();
        }
        openCapacityService.requireCanReserve(command, quantity.multiply(price), positions, balance, hedgeModeConfirmed);
    }

    /**
     * 由启动/配置刷新线程调用，交易所请求由准备服务异步执行。
     */
    public void prepareOpenForRuntime(Long credentialId, String symbol, int leverage, String marginMode) {
        QuantCredential credential = requireCredential(credentialId);
        if ("PAPER".equalsIgnoreCase(credential.getRunMode())) {
            return;
        }
        QuantRiskConfig risk = riskMapper.selectOne(new LambdaQueryWrapper<QuantRiskConfig>().eq(QuantRiskConfig::getCredentialId, credentialId));
        preparationService.request(credentialId, toCredential(credential), symbol, leverage, marginMode, safety(credential, risk, true));
    }

    @Override
    public RuntimeTradingPreparationSnapshot requireReadyForRuntime(
        Long credentialId, String symbol, int leverage, String marginMode) {
        TradingPreparationService.Prepared prepared =
            preparationService.requireReady(credentialId, symbol, leverage, marginMode);
        return new RuntimeTradingPreparationSnapshot(
            prepared.positionMode(), prepared.rule(), prepared.expiresAtNanos());
    }

    @Override
    public void requireCurrentPreparationForRuntime(
        Long credentialId, String symbol, RuntimeTradingPreparationSnapshot prepared) {
        if (prepared == null) {
            throw new IllegalArgumentException("交易准备快照不能为空");
        }
        preparationService.requireCurrent(credentialId, symbol,
            new TradingPreparationService.Prepared(
                prepared.positionMode(), prepared.rule(), prepared.expiresAtNanos()));
    }

    @Override
    public void retainPreparationForRuntime(Long credentialId, String symbol, Object runtimeOwner) {
        preparationService.retain(credentialId, symbol, runtimeOwner);
    }

    @Override
    public void releasePreparationForRuntime(Long credentialId, String symbol, Object runtimeOwner) {
        preparationService.release(credentialId, symbol, runtimeOwner);
    }

    @Override
    public OpenPositionCommand buildOpenReservedCommand(
        Long credentialId, Long strategyId, Long instanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, BigDecimal price,
        int leverage, String marginMode, String idempotencyKey,
        ExchangeGateway.SymbolRule symbolRule, Long credentialRuntimeVersion,
        Long computeEpoch, java.time.Instant eventTime,
        OpenPositionCommand.ExecutionRuleSnapshot executionRuleSnapshot) {
        if (credentialId == null || strategyId == null || instanceId == null
            || symbol == null || symbol.isBlank()
            || !("BUY".equalsIgnoreCase(side) || "SELL".equalsIgnoreCase(side))
            || !("LONG".equalsIgnoreCase(positionSide) || "SHORT".equalsIgnoreCase(positionSide))
            || quantity == null || quantity.signum() <= 0 || price == null || price.signum() <= 0
            || leverage <= 0 || marginMode == null || marginMode.isBlank()
            || idempotencyKey == null || idempotencyKey.isBlank()
            || symbolRule == null || computeEpoch == null || computeEpoch <= 0) {
            throw new IllegalArgumentException("策略开仓预留命令上下文不完整");
        }
        QuantCredential credential = requireCredential(credentialId);
        // 该命令仅用于双腿容量预留，不派发交易所请求，不向策略侧暴露凭证密钥。
        return new OpenPositionCommand(credential.getId(), strategyId, instanceId, null,
            symbol, side, "MARKET", quantity, price, positionSide, idempotencyKey, credential.getRunMode(),
            symbolRule, leverage, marginMode, null, quantity.multiply(price), null, eventTime,
            credentialRuntimeVersion, computeEpoch, executionRuleSnapshot);
    }

    @Override
    public java.util.List<ExchangeGateway.PositionSnapshot> queryPositionsForRuntime(Long credentialId) {
        QuantCredential credential = requireCredential(credentialId);
        return accountPositionSnapshotQuery.query(credential.getId(), toCredential(credential));
    }

    @Override
    public java.util.List<ExchangeGateway.PositionSnapshot> queryClosePositionsForRuntime(Long credentialId, String symbol) {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("平仓派发前必须指定交易对");
        }
        return java.util.List.copyOf(gateway.queryPositions(toCredential(requireCredential(credentialId)), symbol));
    }

    @Override
    public java.util.List<ExchangeGateway.PositionSnapshot> reconcilePositionsForOpenRecovery(Long credentialId) {
        if (tradingReconciliation == null) {
            throw new IllegalStateException("账户持仓对账服务尚未就绪");
        }
        return tradingReconciliation.refreshPositionsForOpenRecovery(requireCredential(credentialId));
    }

    @Override
    public RuntimeCredentialSnapshot requireRuntimeCredential(Long credentialId) {
        QuantCredential credential = requireCredential(credentialId);
        return new RuntimeCredentialSnapshot(credential.getId(), credential.getRunMode(),
            credential.getStatus(), credential.getCredentialRuntimeVersion());
    }

    /**
     * 构建当前交易请求的 ExecutionSafetyContext。
     */
    private ExecutionSafetyContext safety(QuantCredential credential, QuantRiskConfig risk, boolean approved) {
        boolean paper = "PAPER".equalsIgnoreCase(credential.getRunMode());
        return new ExecutionSafetyContext(properties.getLive().isEnabled(), "0".equals(credential.getStatus()), paper || Boolean.TRUE.equals(credential.getTradePermission()),
            paper || Boolean.TRUE.equals(credential.getWithdrawalDisabled()), paper || "NORMAL".equals(credential.getConnectionStatus()), true, paper || risk != null, approved);
    }

    /**
     * 读取必需数据，不满足条件时抛出异常。
     */
    @Override
    public ExchangeGateway.Credential requireExchangeCredential(Long credentialId) {
        return toCredential(requireCredential(credentialId));
    }

    public QuantCredential requireCredential(Long credentialId) {
        QuantCredential credential = credentialMapper.selectById(credentialId);
        if (credential == null) {
            throw new ServiceException("凭证不存在");
        }
        TradeTimingTelemetry.observeCredentialMode(credential.getId(), credential.getRunMode());
        return credential;
    }

    /**
     * 读取必需数据，不满足条件时抛出异常。
     */
    public QuantSymbol requireSymbol(String symbolCode) {
        return requireSymbol(symbolCode, false);
    }

    private QuantSymbol requireSymbol(String symbolCode, boolean closing) {
        QuantSymbol symbol = symbolMapper.selectOne(new LambdaQueryWrapper<QuantSymbol>().eq(QuantSymbol::getSymbol, symbolCode));
        // 本地停用用于禁止新开仓，已有持仓的减仓仍由执行层按数量及持仓方向校验。
        if (symbol == null || !closing && !"0".equals(symbol.getStatus())) {
            throw new ServiceException("交易对不存在或已停用");
        }
        return symbol;
    }

    /**
     * 把持仓方向标准化为 LONG/SHORT/BOTH。
     */
    private String normalizePositionSide(ExchangeGateway.Credential credential, String side, String currentSide) {
        if ("PAPER".equalsIgnoreCase(credential.runMode())) {
            return currentSide == null || currentSide.isBlank() ? null : currentSide.toUpperCase();
        }
        ExchangeGateway.PositionMode mode = gateway.queryPositionModeForProtection(credential);
        if (mode.hedgeMode()) {
            if (currentSide != null && !currentSide.isBlank() && !"BOTH".equalsIgnoreCase(currentSide)) {
                return currentSide.toUpperCase();
            }
            return "BUY".equalsIgnoreCase(side) ? "LONG" : "SHORT";
        }
        return "BOTH";
    }

    /**
     * 校验当前用户是否有权使用指定交易凭证。
     */
    private void assertOwner(QuantCredential credential) {
        Long userId = LoginHelper.getUserId();
        if (!LoginHelper.isSuperAdmin(userId) && !userId.equals(credential.getUserId())) {
            throw new ServiceException("无权操作该交易账户");
        }
    }

    /**
     * 把数据库凭证实体转换为 ExchangeGateway 内部凭证模型。
     */
    public ExchangeGateway.Credential toCredential(QuantCredential credential) {
        return ExchangeCredentialFactory.from(credential);
    }

    /**
     * 把本地交易对实体转换为统一 SymbolRule。
     */
    public ExchangeGateway.SymbolRule symbolRule(QuantSymbol s) {
        return new ExchangeGateway.SymbolRule(s.getSymbol(), s.getQuoteAsset(), s.getPricePrecision(), s.getQuantityPrecision(), s.getPriceTickSize(), s.getQuantityStep(),
            s.getMarketQuantityStep(), s.getMinNotional(), s.getExchangeStatus());
    }
}
