package org.dromara.quant.risk;

import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.OpenPositionCommand;
import org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot;
import org.dromara.quant.market.AccountBalanceSnapshot;
import org.dromara.quant.risk.mapper.OpenCapacityMapper;
import org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.*;

/**
 * 账户级开仓容量：短事务检查并占位，交易所调用始终在事务外。
 * 占位没有 TTL，未知订单必须通过执行恢复确认，不能按时间释放。
 */
@Slf4j
@Service
public class OpenCapacityService {
    private final OpenCapacityMapper mapper;
    private final TransactionTemplate transaction;
    private final TransactionTemplate joinedTransaction;
    private final RiskDecisionService risk;

    private final Set<String> exclusivePlugins;

    public OpenCapacityService(OpenCapacityMapper mapper, PlatformTransactionManager manager, RiskDecisionService risk,
                               List<ExclusiveSymbolStrategy> exclusiveStrategies) {
        this.exclusivePlugins = exclusiveStrategies.stream().map(plugin -> plugin.descriptor().code()).collect(java.util.stream.Collectors.toUnmodifiableSet());
        this.mapper = Objects.requireNonNull(mapper);
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setTimeout(5);
        this.joinedTransaction = new TransactionTemplate(manager);
        this.joinedTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.joinedTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.joinedTransaction.setTimeout(5);
        this.risk = risk;
    }

    private static java.time.LocalDateTime localTime(Object value) {
        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime();
        }
        return value instanceof java.time.LocalDateTime time ? time : null;
    }

    private static int positiveLimit(Object value, String name) {
        if (!(value instanceof Number number) || number.intValue() <= 0) {
            throw new CapacityBlockedException(name + "必须配置为正整数");
        }
        return number.intValue();
    }

    private static boolean sameId(Object value, Long id) {
        return id != null && value instanceof Number n && n.longValue() == id;
    }

    private static boolean isTrue(Object value) {
        return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue() != 0
            || "1".equals(Objects.toString(value, "")) || "true".equalsIgnoreCase(Objects.toString(value, ""));
    }

    private static String key(Object symbol, Object side) {
        return Objects.toString(symbol, "").toUpperCase(Locale.ROOT) + ":" + Objects.toString(side, "").toUpperCase(Locale.ROOT);
    }

    /**
     * freshPositions 是经过完整初始化、私有流维护和定期校准的账户持仓事实；未知状态禁止开仓。
     * PAPER 的持仓事实由本地账本提供。已有占位和持仓按交易对、方向去重。
     */
    public void reserve(OpenPositionCommand command, BigDecimal notional, List<ExchangeGateway.PositionSnapshot> freshPositions) {
        reserve(command, notional, freshPositions, null);
    }

    /**
     * 原子预留开仓额度，避免并发决策同时超过持仓和保证金上限。
     */
    public void reserve(OpenPositionCommand command, BigDecimal notional, List<ExchangeGateway.PositionSnapshot> freshPositions, AccountBalanceSnapshot balance) {
        reserve(command, notional, freshPositions, balance, false);
    }

    /**
     * 原子预留开仓额度；只有交易准备流程已确认 Hedge Mode 时才允许异方向并存。
     */
    public void reserve(OpenPositionCommand command, BigDecimal notional, List<ExchangeGateway.PositionSnapshot> freshPositions, AccountBalanceSnapshot balance,
                        boolean hedgeModeConfirmed) {
        checkCapacity(command, notional, freshPositions, balance, true, hedgeModeConfirmed);
    }

    /**
     * 失败重试前复用同一套容量判据；不创建或释放占位，不创建执行记录，不请求交易所。
     */
    public void requireCanReserve(OpenPositionCommand command, BigDecimal notional, List<ExchangeGateway.PositionSnapshot> freshPositions, AccountBalanceSnapshot balance) {
        requireCanReserve(command, notional, freshPositions, balance, false);
    }

    /**
     * 只读重试准入校验；共享异方向持仓同样要求已确认 Hedge Mode。
     */
    public void requireCanReserve(OpenPositionCommand command, BigDecimal notional, List<ExchangeGateway.PositionSnapshot> freshPositions, AccountBalanceSnapshot balance,
                                  boolean hedgeModeConfirmed) {
        checkCapacity(command, notional, freshPositions, balance, false, hedgeModeConfirmed);
    }

    /**
     * 为 LIVE 开仓捕获已核验账户持仓快照的代次。
     */
    public long captureLivePositionGeneration(Long credentialId) {
        try {
            return risk.captureLivePositionGeneration(credentialId);
        } catch (org.dromara.common.core.exception.ServiceException ex) {
            throw new CapacityBlockedException(ex.getMessage());
        }
    }

    /**
     * 发单前复核 LIVE 账户持仓快照代次，拒绝使用开仓准备期间已失效的事实。
     */
    public void requireLivePositionGeneration(Long credentialId, long expectedGeneration) {
        try {
            risk.requireLivePositionGeneration(credentialId, expectedGeneration);
        } catch (org.dromara.common.core.exception.ServiceException ex) {
            throw new CapacityBlockedException(ex.getMessage());
        }
    }

    private void checkCapacity(OpenPositionCommand command, BigDecimal notional, List<ExchangeGateway.PositionSnapshot> freshPositions, AccountBalanceSnapshot balance,
                               boolean reserve, boolean hedgeModeConfirmed) {
        checkCapacity(List.of(new CapacityRequest(command, notional)), freshPositions, balance, reserve, hedgeModeConfirmed);
    }

    /**
     * 两腿共同容量校验与占位必须在同一账户行锁和同一事务内完成。
     */
    public void reserveBoth(OpenPositionCommand longCommand, BigDecimal longNotional,
                            OpenPositionCommand shortCommand, BigDecimal shortNotional,
                            List<ExchangeGateway.PositionSnapshot> freshPositions, AccountBalanceSnapshot balance,
                            RuntimeTradingPreparationSnapshot preparation) {
        if (longCommand == null || shortCommand == null
            || longCommand.credentialId() == null || !Objects.equals(longCommand.credentialId(), shortCommand.credentialId())
            || longCommand.strategyId() == null || longCommand.strategyInstanceId() == null
            || !Objects.equals(longCommand.strategyId(), shortCommand.strategyId())
            || !Objects.equals(longCommand.strategyInstanceId(), shortCommand.strategyInstanceId())
            || !Objects.equals(longCommand.symbol(), shortCommand.symbol())
            || !Objects.equals(longCommand.runMode(), shortCommand.runMode())
            || !Objects.equals(longCommand.leverage(), shortCommand.leverage())
            || !Objects.equals(longCommand.marginMode(), shortCommand.marginMode())
            || preparation == null || preparation.positionMode() == null || !preparation.positionMode().hedgeMode()
            || preparation.rule() == null || !longCommand.symbol().equalsIgnoreCase(preparation.rule().symbol())
            || System.nanoTime() >= preparation.expiresAtNanos()
            || !"LONG".equalsIgnoreCase(longCommand.positionSide()) || !"SHORT".equalsIgnoreCase(shortCommand.positionSide())
            || !"BUY".equalsIgnoreCase(longCommand.side()) || !"SELL".equalsIgnoreCase(shortCommand.side())
            || longCommand.idempotencyKey() == null || shortCommand.idempotencyKey() == null
            || longCommand.idempotencyKey().isBlank() || shortCommand.idempotencyKey().isBlank()
            || longCommand.idempotencyKey().equals(shortCommand.idempotencyKey())
            || longNotional == null || longNotional.signum() <= 0
            || shortNotional == null || shortNotional.signum() <= 0) {
            throw new CapacityBlockedException("双腿开仓共同容量准备参数无效或 Hedge Mode 未确认");
        }
        checkCapacity(List.of(new CapacityRequest(longCommand, longNotional), new CapacityRequest(shortCommand, shortNotional)),
            freshPositions, balance, true, true, true, true);
    }

    /**
     * 消费双腿共同预留中的一条腿。双腿在同一账户锁和可信快照下已完成准入，
     * 后续任一腿成交导致缓存失效时，不重复执行账户快照准入；仍核对两个占位身份。
     */
    public void requireReservedHedgePairLeg(OpenPositionCommand command, String siblingIdempotencyKey) {
        if (command == null || command.credentialId() == null || command.strategyId() == null
            || command.strategyInstanceId() == null || command.symbol() == null
            || command.idempotencyKey() == null || command.idempotencyKey().isBlank()
            || siblingIdempotencyKey == null || siblingIdempotencyKey.isBlank()
            || siblingIdempotencyKey.equals(command.idempotencyKey())
            || command.quantity() == null || command.quantity().signum() <= 0
            || command.notional() == null || command.notional().signum() <= 0
            || command.leverage() == null || command.leverage() <= 0
            || !("LONG".equalsIgnoreCase(command.positionSide()) || "SHORT".equalsIgnoreCase(command.positionSide()))) {
            throw new CapacityBlockedException("双腿预留消费上下文无效");
        }
        transaction.executeWithoutResult(status -> {
            if (mapper.lockCredential(command.credentialId()).isEmpty()) {
                throw new CapacityBlockedException("双腿预留账户不存在");
            }
            List<Map<String, Object>> slots = mapper.reservedSlots(command.credentialId());
            String currentSide = command.positionSide().toUpperCase(Locale.ROOT);
            String siblingSide = "LONG".equals(currentSide) ? "SHORT" : "LONG";
            Map<String, Object> current = null;
            Map<String, Object> sibling = null;
            for (Map<String, Object> slot : slots) {
                Object key = slot.get("idempotency_key");
                if (command.idempotencyKey().equals(key)) current = slot;
                if (siblingIdempotencyKey.equals(key)) sibling = slot;
            }
            BigDecimal expectedMargin = command.notional().divide(BigDecimal.valueOf(command.leverage()), 16,
                java.math.RoundingMode.UP);
            if (!matchesPairSlot(current, command, currentSide, expectedMargin)
                || !matchesPairSlot(sibling, command, siblingSide, expectedMargin)) {
                throw new CapacityBlockedException("双腿容量预留缺失或身份、金额不匹配，拒绝消费");
            }
            String executionStatus = Objects.toString(current.get("execution_status"), "");
            if (!"RESERVED".equalsIgnoreCase(executionStatus)) {
                throw new CapacityBlockedException("当前双腿执行预留已变化，拒绝重复派发");
            }
        });
    }

    private static boolean matchesPairSlot(Map<String, Object> slot, OpenPositionCommand command,
                                           String expectedSide, BigDecimal expectedMargin) {
        if (slot == null || !Objects.equals(command.credentialId(), asLong(slot.get("credential_id")))
            || !Objects.equals(command.strategyId(), asLong(slot.get("strategy_id")))
            || !Objects.equals(command.strategyInstanceId(), asLong(slot.get("instance_id")))
            || !command.symbol().equalsIgnoreCase(Objects.toString(slot.get("symbol"), ""))
            || !expectedSide.equalsIgnoreCase(Objects.toString(slot.get("position_side"), ""))
            || !"RESERVED".equalsIgnoreCase(Objects.toString(slot.get("status"), ""))) {
            return false;
        }
        Object margin = slot.get("reserved_margin");
        return margin instanceof BigDecimal amount && amount.compareTo(expectedMargin) == 0;
    }

    private static Long asLong(Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }

    private void checkCapacity(List<CapacityRequest> requests, List<ExchangeGateway.PositionSnapshot> freshPositions,
                               AccountBalanceSnapshot balance, boolean reserve, boolean hedgeModeConfirmed) {
        checkCapacity(requests, freshPositions, balance, reserve, hedgeModeConfirmed, false);
    }

    private void checkCapacity(List<CapacityRequest> requests, List<ExchangeGateway.PositionSnapshot> freshPositions,
                               AccountBalanceSnapshot balance, boolean reserve, boolean hedgeModeConfirmed, boolean joinExistingTransaction) {
        checkCapacity(requests, freshPositions, balance, reserve, hedgeModeConfirmed, joinExistingTransaction, false);
    }

    private void checkCapacity(List<CapacityRequest> requests, List<ExchangeGateway.PositionSnapshot> freshPositions,
                               AccountBalanceSnapshot balance, boolean reserve, boolean hedgeModeConfirmed,
                               boolean joinExistingTransaction, boolean requireFlatSymbol) {
        if (requests.isEmpty() || requests.getFirst().command() == null) {
            throw new CapacityBlockedException("开仓容量检查缺少有效申请");
        }
        OpenPositionCommand command = requests.getFirst().command();
        if (requests.stream().anyMatch(request -> request.command() == null
            || request.command().credentialId() == null || !command.credentialId().equals(request.command().credentialId())
            || request.command().idempotencyKey() == null || request.command().idempotencyKey().isBlank()
            || request.command().symbol() == null || request.notional() == null || request.notional().signum() <= 0)
            || (!"PAPER".equalsIgnoreCase(command.runMode()) && freshPositions == null)) {
            throw new CapacityBlockedException("开仓容量检查缺少有效账户、金额或持仓事实");
        }
        if (requests.stream().map(request -> request.command().idempotencyKey()).distinct().count() != requests.size()) {
            throw new CapacityBlockedException("开仓容量检查存在重复幂等身份");
        }
        (joinExistingTransaction ? joinedTransaction : transaction).executeWithoutResult(status -> {
            long started = System.nanoTime();
            List<Long> credentials = mapper.lockCredential(command.credentialId());
            long locked = System.nanoTime();
            if (credentials.isEmpty()) {
                throw new CapacityBlockedException("开仓账户不存在");
            }
            if (!"PAPER".equalsIgnoreCase(command.runMode()) && (balance == null || !balance.fresh() || !command.credentialId().equals(balance.credentialId()))) {
                throw new CapacityBlockedException("缺少当前账户的可信可用余额快照，暂停新开仓");
            }
            if (!("PAPER".equalsIgnoreCase(command.runMode())) && mapper.countUnprotectedHedgeRecoveryLegs(command.credentialId()) > 0) {
                throw new CapacityBlockedException("Existing hedge leg in recovery has no confirmed hard-stop; new admissions suspended");
            }
            // Even after flat, an old native close-all could otherwise close a future holding.
            if ("TESTNET".equalsIgnoreCase(command.runMode()) &&
                mapper.countUnresolvedWholeLegStops(command.credentialId(), command.symbol()) > 0) {
                throw new CapacityBlockedException("Unresolved native whole-leg stop for this account and symbol");
            }
            List<Map<String, Object>> configs = mapper.riskConfigs(command.credentialId());
            if (configs.size() != 1) {
                throw new CapacityBlockedException("账户风控配置缺失或不唯一");
            }
            int accountLimit = positiveLimit(configs.get(0).get("max_open_positions"), "账户最大持仓数");
            boolean exclusive = requireFlatSymbol;
            int strategyLimit = Integer.MAX_VALUE;
            if (command.strategyId() != null) {
                List<Map<String, Object>> limits = mapper.strategyLimits(command.strategyId());
                if (limits.size() != 1) {
                    throw new CapacityBlockedException("策略配置不存在");
                }
                strategyLimit = positiveLimit(limits.getFirst().get("max_open_count"), "策略最大持仓数");
                exclusive |= exclusivePlugins.contains(Objects.toString(limits.getFirst().get("plugin_code"), ""));
            }
            Set<String> accountKeys = new HashSet<>();
            if (freshPositions != null) {
                for (var position : freshPositions) {
                    if (exclusive && command.symbol().equalsIgnoreCase(position.symbol()) && position.quantity() == null) {
                        throw new CapacityBlockedException("交易对持仓数量未知，暂停开仓");
                    }
                    if (position.quantity() != null && position.quantity().signum() != 0) {
                        String direction = "BOTH".equalsIgnoreCase(position.side()) ? (position.quantity().signum() < 0 ? "SHORT" : "LONG") : position.side();
                        accountKeys.add(key(position.symbol(), direction));
                    }
                }
            }
            for (var position : mapper.activePositions(command.credentialId())) {
                String side = Objects.toString(position.get("position_side"), "");
                Object quantity = position.get("quantity");
                if (!(quantity instanceof BigDecimal qty) || qty.signum() == 0 || !(side.equalsIgnoreCase("BOTH") || side.equalsIgnoreCase("LONG") || side.equalsIgnoreCase(
                    "SHORT"))) {
                    throw new CapacityBlockedException("本地持仓数量或方向不可信，暂停新开仓");
                }
                // BOTH 模式的本地空头数量可能为负；不允许被 quantity>0 过滤掉。
                if ("BOTH".equalsIgnoreCase(side)) {
                    side = qty.signum() < 0 ? "SHORT" : "LONG";
                }
                accountKeys.add(key(position.get("symbol"), side));
            }
            Set<String> strategyKeys = new HashSet<>();
            // OPEN_PENDING 尚未经过容量准入，只有容量表中已批准的占位参与计数。
            // 升级迁移必须回填旧服务遗留的待确认执行，再整体切换新服务。
            for (var state : mapper.activeStrategyStates(command.credentialId())) {
                exclusive |= command.symbol().equalsIgnoreCase(Objects.toString(state.get("symbol")))
                    && exclusivePlugins.contains(Objects.toString(state.get("plugin_code"), ""));
                String positionKey = key(state.get("symbol"), state.get("direction"));
                accountKeys.add(positionKey);
                if (sameId(state.get("strategy_id"), command.strategyId())) {
                    strategyKeys.add(positionKey);
                }
            }
            List<Map<String, Object>> slots = mapper.reservedSlots(command.credentialId());
            Map<String, Map<String, Object>> existingRequestSlots = new HashMap<>();
            Set<String> releasable = new HashSet<>();
            for (var slot : slots) {
                String positionKey = key(slot.get("symbol"), slot.get("position_side"));
                boolean failed = "FAILED".equals(slot.get("execution_status"));
                String executionStatus = Objects.toString(slot.get("execution_status"), "");
                String orderStatus = Objects.toString(slot.get("exchange_order_status"), "");
                boolean terminal = Set.of("CONFIRMED", "RECOVERED").contains(executionStatus) && Set.of("FILLED", "CANCELED", "EXPIRED", "REJECTED").contains(orderStatus);
                java.time.LocalDateTime updated = localTime(slot.get("state_updated"));
                java.time.LocalDateTime created = localTime(slot.get("created_at"));
                boolean closed = "CLOSED".equals(slot.get("state_status")) && slot.get("state_pending_action") == null
                    && !isTrue(slot.get("state_recovery_required")) && !isTrue(slot.get("state_unsafe_recovery"))
                    && updated != null && created != null && !updated.isBefore(created);
                // 必须同时确认执行终态、持仓归零和此次开仓之后的关闭事实；不能因初始空仓释放名额。
                if (failed || terminal && closed && !accountKeys.contains(positionKey)) {
                    releasable.add(Objects.toString(slot.get("idempotency_key")));
                    if (reserve) {
                        mapper.release(command.credentialId(), Objects.toString(slot.get("idempotency_key")));
                    }
                    continue;
                }
                exclusive |= command.symbol().equalsIgnoreCase(Objects.toString(slot.get("symbol")))
                    && exclusivePlugins.contains(Objects.toString(slot.get("plugin_code"), ""));
                accountKeys.add(positionKey);
                if (sameId(slot.get("strategy_id"), command.strategyId())) {
                    strategyKeys.add(positionKey);
                }
                for (CapacityRequest request : requests) {
                    if (request.command().idempotencyKey().equals(slot.get("idempotency_key"))) {
                        existingRequestSlots.put(request.command().idempotencyKey(), slot);
                    }
                }
            }
            if (!existingRequestSlots.isEmpty()) {
                if (existingRequestSlots.size() != requests.size()) {
                    throw new CapacityBlockedException("双腿开仓容量占位不完整，必须先恢复核验，禁止继续派单");
                }
                for (CapacityRequest request : requests) {
                    OpenPositionCommand requested = request.command();
                    Map<String, Object> existing = existingRequestSlots.get(requested.idempotencyKey());
                    String direction = "SELL".equalsIgnoreCase(requested.side()) ? "SHORT" : "LONG";
                    int leverage = requested.leverage() == null ? 1 : Math.max(1, requested.leverage());
                    BigDecimal expectedMargin = request.notional().divide(BigDecimal.valueOf(leverage), 16, java.math.RoundingMode.UP);
                    Object existingMargin = existing == null ? null : existing.get("reserved_margin");
                    if (existing == null
                        || !sameId(existing.get("strategy_id"), requested.strategyId())
                        || !sameId(existing.get("instance_id"), requested.strategyInstanceId())
                        || !requested.symbol().equalsIgnoreCase(Objects.toString(existing.get("symbol"), ""))
                        || !direction.equalsIgnoreCase(Objects.toString(existing.get("position_side"), ""))
                        || !(existingMargin instanceof BigDecimal margin) || margin.compareTo(expectedMargin) != 0) {
                        throw new CapacityBlockedException("已有双腿容量占位与当前请求身份或金额不一致，必须先恢复核验");
                    }
                }
                return;
            }
            if (exclusive) {
                String symbolPrefix = command.symbol().toUpperCase(Locale.ROOT) + ":";
                if (accountKeys.stream().anyMatch(positionKey -> positionKey.startsWith(symbolPrefix))) {
                    throw new CapacityBlockedException("同交易对已有持仓或待确认开仓，必须全部平仓后等待新信号",
                        false, true);
                }
            }
            if ("LIVE".equalsIgnoreCase(command.runMode()) && command.strategyInstanceId() != null && !hedgeModeConfirmed) {
                String symbolPrefix = command.symbol().toUpperCase(Locale.ROOT) + ":";
                if (accountKeys.stream().anyMatch(positionKey -> positionKey.startsWith(symbolPrefix))) {
                    throw new CapacityBlockedException("LIVE 单向持仓模式下同交易对已有仓位或待确认订单: " + command.symbol(), true);
                }
            }
            int requestedSlots = requests.size();
            if (command.strategyId() != null && strategyKeys.size() + requestedSlots > strategyLimit) {
                throw new CapacityBlockedException("策略最大持仓数已达到: 已持仓及待确认=" + strategyKeys.size() + ", 本次申请=" + requestedSlots + ", 上限=" + strategyLimit, true);
            }
            if (accountKeys.size() + requestedSlots > accountLimit) {
                throw new CapacityBlockedException("账户最大持仓数已达到: 已持仓及待确认=" + accountKeys.size() + ", 本次申请=" + requestedSlots + ", 上限=" + accountLimit, true);
            }
            BigDecimal totalMargin = BigDecimal.ZERO;
            for (CapacityRequest request : requests) {
                OpenPositionCommand requested = request.command();
                String direction = "SELL".equalsIgnoreCase(requested.side()) ? "SHORT" : "LONG";
                if (accountKeys.contains(key(requested.symbol(), direction))) {
                    throw new CapacityBlockedException("同账户同交易对方向已有持仓或待确认开仓，禁止重复扩仓: " + requested.symbol(), true);
                }
                int leverage = requested.leverage() == null ? 1 : Math.max(1, requested.leverage());
                totalMargin = totalMargin.add(request.notional().divide(BigDecimal.valueOf(leverage), 16, java.math.RoundingMode.UP));
            }
            long occupancyChecked = System.nanoTime();
            try {
                if (requireFlatSymbol && requests.size() == 2) {
                    var first = requests.getFirst();
                    var second = requests.getLast();
                    // Both legs share the same locked account risk facts; frequency still excludes only itself.
                    risk.requireOpenPairApprovedForCapacity(command.credentialId(), command.symbol(), first.notional(),
                        second.notional(), command.runMode(), first.command().idempotencyKey(), second.command().idempotencyKey());
                } else {
                    for (CapacityRequest request : requests) {
                        var requested = request.command();
                        risk.requireOpenApprovedForCapacity(requested.credentialId(), requested.symbol(), request.notional(),
                            requested.runMode(), requested.idempotencyKey());
                    }
                }
            } catch (RiskDecisionService.OpenRiskRejectedException ex) {
                throw new CapacityBlockedException(ex.getMessage(), false, ex.signalInvalid());
            } catch (org.dromara.common.core.exception.ServiceException ex) {
                throw new CapacityBlockedException(ex.getMessage());
            }
            long riskChecked = System.nanoTime();
            if (!"PAPER".equalsIgnoreCase(command.runMode()) && totalMargin.compareTo(availableBalance(command.credentialId(), balance, releasable)) > 0) {
                throw new CapacityBlockedException("双腿开仓总保证金超过账户剩余可用保证金，暂停两腿派单", true);
            }
            long marginChecked = System.nanoTime();
            if (reserve) {
                for (CapacityRequest request : requests) {
                    OpenPositionCommand requested = request.command();
                    String direction = "SELL".equalsIgnoreCase(requested.side()) ? "SHORT" : "LONG";
                    int leverage = requested.leverage() == null ? 1 : Math.max(1, requested.leverage());
                    BigDecimal margin = request.notional().divide(BigDecimal.valueOf(leverage), 16, java.math.RoundingMode.UP);
                    mapper.insertReservation(requested.credentialId(), requested.idempotencyKey(), requested.strategyId(), requested.strategyInstanceId(),
                        requested.symbol().toUpperCase(Locale.ROOT), direction, margin);
                }
            }
            long finished = System.nanoTime();
            if (requireFlatSymbol && finished - started >= java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(250)) {
                log.info("双腿共同容量预留耗时拆分 credentialId={} symbol={} lockMs={} occupancyMs={} riskMs={} marginMs={} writeMs={} totalMs={}",
                    command.credentialId(), command.symbol(), millis(locked - started), millis(occupancyChecked - locked),
                    millis(riskChecked - occupancyChecked), millis(marginChecked - riskChecked),
                    millis(finished - marginChecked), millis(finished - started));
            }
        });
    }

    private static long millis(long nanos) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(nanos);
    }

    private record CapacityRequest(OpenPositionCommand command, BigDecimal notional) {
    }

    /**
     * 在运行时将 CLOSED 改为 OPEN_PENDING 之前，独立提交已确认关闭的历史占位清理。
     * freshPositions 必须来自可信账户缓存；不执行交易所请求，也不释放未知或部分成交执行。
     */
    public void releaseClosedForInstance(Long credentialId, Long instanceId, String symbol, List<ExchangeGateway.PositionSnapshot> freshPositions) {
        if (credentialId == null || instanceId == null || symbol == null || freshPositions == null) {
            throw new CapacityBlockedException("清理历史开仓预留缺少可信账户持仓事实");
        }
        if (freshPositions.stream().anyMatch(position -> symbol.equalsIgnoreCase(position.symbol()) && (position.quantity() == null || position.quantity().signum() != 0))) {
            return;
        }
        transaction.executeWithoutResult(status -> {
            List<Long> credentials = mapper.lockCredential(credentialId);
            if (credentials.isEmpty()) {
                throw new CapacityBlockedException("开仓账户不存在");
            }
            Long localCount = mapper.countActiveLocalPositions(credentialId, symbol);
            if (localCount == null || localCount > 0) {
                return;
            }
            List<String> closedKeys = mapper.closedKeys(credentialId, instanceId, symbol);
            for (String closedKey : closedKeys) {
                mapper.release(credentialId, closedKey);
            }
        });
    }

    /**
     * 仅在余额请求发出前采集；UNKNOWN 和部分成交不得计入已覆盖集合。
     */
    public Set<String> balanceCoverage(Long credentialId) {
        return new HashSet<>(mapper.balanceCoverage(credentialId));
    }

    /**
     * 运行时用于原有比例计算；最终准入必须在账户行锁内再次读取预留。
     */
    public BigDecimal availableBalance(Long credentialId, AccountBalanceSnapshot snapshot) {
        return availableBalance(credentialId, snapshot, Set.of());
    }

    private BigDecimal availableBalance(Long credentialId, AccountBalanceSnapshot snapshot, Set<String> releasable) {
        if (snapshot == null || !credentialId.equals(snapshot.credentialId()) || !snapshot.fresh()) {
            throw new CapacityBlockedException("账户余额快照不可信或已过期");
        }
        BigDecimal reserved = BigDecimal.ZERO;
        for (var row : mapper.marginReservations(credentialId)) {
            String key = Objects.toString(row.get("idempotency_key"));
            if (releasable.contains(key) || snapshot.coveredExecutions().contains(key) || "FAILED".equals(row.get("execution_status"))) {
                continue;
            }
            if (!(row.get("reserved_margin") instanceof BigDecimal amount) || amount.signum() <= 0) {
                throw new CapacityBlockedException("遗留待确认开仓缺少保证金金额，必须恢复核实后才能新增开仓");
            }
            reserved = reserved.add(amount);
        }
        return snapshot.availableBalance().subtract(reserved).max(BigDecimal.ZERO);
    }

    /**
     * 明确未成交/未发送且执行记录已经标为 FAILED，才允许释放此次占位。
     */
    public void releaseFailed(Long credentialId, String idempotencyKey) {
        mapper.releaseFailed(credentialId, idempotencyKey);
    }

    /**
     * 拒绝原因可直接用于业务提示，不包含凭证。
     */
    public static class CapacityBlockedException extends IllegalStateException {
        private final boolean waitForCapacityChange;
        private final boolean signalInvalid;

        public CapacityBlockedException(String reason) {
            this(reason, false, false);
        }

        public CapacityBlockedException(String reason, boolean waitForCapacityChange) {
            this(reason, waitForCapacityChange, false);
        }

        public CapacityBlockedException(String reason, boolean waitForCapacityChange, boolean signalInvalid) {
            super(reason);
            this.waitForCapacityChange = waitForCapacityChange;
            this.signalInvalid = signalInvalid;
        }

        /**
         * 指示容量不足时是否等待后续账户事实更新。
         */
        public boolean waitForCapacityChange() {
            return waitForCapacityChange;
        }

        /**
         * 指示当前冻结信号是否已永久失效。
         */
        public boolean signalInvalid() {
            return signalInvalid;
        }
    }
}
