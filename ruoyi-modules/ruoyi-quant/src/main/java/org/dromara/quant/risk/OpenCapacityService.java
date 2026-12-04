package org.dromara.quant.risk;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.OpenPositionCommand;
import org.dromara.quant.market.AccountBalanceSnapshot;
import org.dromara.quant.risk.mapper.OpenCapacityMapper;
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
@Service
public class OpenCapacityService {
    private final OpenCapacityMapper mapper;
    private final TransactionTemplate transaction;
    private final RiskDecisionService risk;

    public OpenCapacityService(OpenCapacityMapper mapper, PlatformTransactionManager manager, RiskDecisionService risk) {
        this.mapper = Objects.requireNonNull(mapper);
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setTimeout(5);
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

    private static boolean sameNullableId(Object value, Long id) {
        return id == null ? value == null : value instanceof Number n && n.longValue() == id;
    }

    private static boolean isTrue(Object value) {
        return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue() != 0
            || "true".equalsIgnoreCase(Objects.toString(value, ""));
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
        transaction.executeWithoutResult(status ->
            checkCapacityInTransaction(command, notional, freshPositions, balance, reserve, hedgeModeConfirmed));
    }

    /**
     * 将一组开仓容量预留放入同一个短事务；任一命令准入失败时整组回滚。
     */
    public void reserveBatch(List<OpenPositionCommand> commands, List<BigDecimal> notionals,
                             List<ExchangeGateway.PositionSnapshot> freshPositions,
                             AccountBalanceSnapshot balance, boolean hedgeModeConfirmed) {
        if (commands == null || commands.isEmpty() || commands.getFirst() == null
            || notionals == null || commands.size() != notionals.size()) {
            throw new IllegalArgumentException("批量开仓容量预留缺少命令或名义金额");
        }
        Long credentialId = commands.getFirst().credentialId();
        String runMode = commands.getFirst().runMode();
        Set<String> idempotencyKeys = new HashSet<>();
        for (OpenPositionCommand command : commands) {
            if (command == null || command.credentialId() == null || !Objects.equals(credentialId, command.credentialId())
                || !Objects.equals(runMode, command.runMode()) || command.idempotencyKey() == null
                || command.idempotencyKey().isBlank() || !idempotencyKeys.add(command.idempotencyKey())) {
                throw new IllegalArgumentException("批量开仓容量预留必须使用同一账户、运行模式和互不重复的幂等键");
            }
        }
        transaction.executeWithoutResult(status -> {
            for (int i = 0; i < commands.size(); i++) {
                checkCapacityInTransaction(commands.get(i), notionals.get(i), freshPositions, balance, true, hedgeModeConfirmed);
            }
        });
    }

    private void checkCapacityInTransaction(OpenPositionCommand command, BigDecimal notional, List<ExchangeGateway.PositionSnapshot> freshPositions, AccountBalanceSnapshot balance,
                                            boolean reserve, boolean hedgeModeConfirmed) {
            List<Long> credentials = mapper.lockCredential(command.credentialId());
            if (credentials.isEmpty()) {
                throw new CapacityBlockedException("开仓账户不存在");
            }
            if (!"PAPER".equalsIgnoreCase(command.runMode()) && (balance == null || !balance.fresh() || !command.credentialId().equals(balance.credentialId()))) {
                throw new CapacityBlockedException("缺少当前账户的可信可用余额快照，暂停新开仓");
            }
            if (!"PAPER".equalsIgnoreCase(command.runMode()) && freshPositions == null) {
                throw new CapacityBlockedException("缺少当前账户的可信持仓快照，暂停新开仓");
            }
            List<Map<String, Object>> configs = mapper.riskConfigs(command.credentialId());
            if (configs.size() != 1) {
                throw new CapacityBlockedException("账户风控配置缺失或不唯一");
            }
            int accountLimit = positiveLimit(configs.get(0).get("max_open_positions"), "账户最大持仓数");
            int strategyLimit = Integer.MAX_VALUE;
            if (command.strategyId() != null) {
                List<Integer> limits = mapper.strategyLimits(command.strategyId());
                if (limits.size() != 1) {
                    throw new CapacityBlockedException("策略配置不存在");
                }
                strategyLimit = positiveLimit(limits.get(0), "策略最大持仓数");
            }
            Set<String> accountKeys = new HashSet<>();
            if (freshPositions != null) {
                for (var position : freshPositions) {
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
                String positionKey = key(state.get("symbol"), state.get("direction"));
                accountKeys.add(positionKey);
                if (sameId(state.get("strategy_id"), command.strategyId())) {
                    strategyKeys.add(positionKey);
                }
            }
            String direction = "SELL".equalsIgnoreCase(command.side()) ? "SHORT" : "LONG";
            BigDecimal margin = notional.divide(BigDecimal.valueOf(command.leverage() == null ? 1 : Math.max(1, command.leverage())), 16, java.math.RoundingMode.UP);
            List<Map<String, Object>> slots = mapper.reservedSlots(command.credentialId());
            boolean alreadyReserved = false;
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
                accountKeys.add(positionKey);
                if (sameId(slot.get("strategy_id"), command.strategyId())) {
                    strategyKeys.add(positionKey);
                }
                if (command.idempotencyKey().equals(slot.get("idempotency_key"))) {
                    boolean sameReservation = sameNullableId(slot.get("strategy_id"), command.strategyId())
                        && sameNullableId(slot.get("instance_id"), command.strategyInstanceId())
                        && command.symbol().equalsIgnoreCase(Objects.toString(slot.get("symbol"), ""))
                        && direction.equalsIgnoreCase(Objects.toString(slot.get("position_side"), ""))
                        && slot.get("reserved_margin") instanceof BigDecimal reservedMargin
                        && reservedMargin.compareTo(margin) == 0;
                    if (!sameReservation) {
                        throw new CapacityBlockedException("开仓幂等键已绑定不同的策略、交易对、方向或保证金参数");
                    }
                    alreadyReserved = true;
                }
            }
            if (alreadyReserved) {
                return;
            }
            // One-way mode aggregates both sides into BOTH, so the whole symbol stays exclusive.
            // A confirmed Hedge Mode may hold opposite directions independently; the exact-side
            // check below still prevents same-direction strategies from sharing or adding size.
            if ("LIVE".equalsIgnoreCase(command.runMode()) && command.strategyInstanceId() != null && !hedgeModeConfirmed) {
                String symbolPrefix = command.symbol().toUpperCase(Locale.ROOT) + ":";
                if (accountKeys.stream().anyMatch(positionKey -> positionKey.startsWith(symbolPrefix))) {
                    throw new CapacityBlockedException("LIVE 单向持仓模式下同交易对已有仓位或待确认订单: " + command.symbol(), true);
                }
            }
            if (command.strategyId() != null && strategyKeys.size() >= strategyLimit) {
                throw new CapacityBlockedException("策略最大持仓数已达到: 已持仓及待确认=" + strategyKeys.size() + ", 上限=" + strategyLimit, true);
            }
            if (accountKeys.size() >= accountLimit) {
                throw new CapacityBlockedException("账户最大持仓数已达到: 已持仓及待确认=" + accountKeys.size() + ", 上限=" + accountLimit, true);
            }
            if (accountKeys.contains(key(command.symbol(), direction))) {
                throw new CapacityBlockedException("同账户同交易对方向已有持仓或待确认开仓，禁止重复扩仓: " + command.symbol(), true);
            }
            if (!"PAPER".equalsIgnoreCase(command.runMode()) && margin.compareTo(availableBalance(command.credentialId(), balance, releasable)) > 0) {
                throw new CapacityBlockedException("账户剩余可用保证金不足，已计入并发及待确认开仓预留", true);
            }
            // 用最新配置再次执行其余风险规则，TESTNET/PAPER 也不能绕过。
            try {
                risk.requireOpenApproved(command.credentialId(), command.symbol(), notional, command.runMode(), command.idempotencyKey());
            } catch (org.dromara.common.core.exception.ServiceException ex) {
                throw new CapacityBlockedException(ex.getMessage());
            }
            if (!reserve) {
                return;
            }
            int reactivated = mapper.reactivateReservation(command.credentialId(), command.idempotencyKey(), command.strategyId(),
                command.strategyInstanceId(), command.symbol().toUpperCase(Locale.ROOT), direction, margin);
            if (reactivated == 1) {
                return;
            }
            if (mapper.countReservation(command.credentialId(), command.idempotencyKey()) > 0) {
                throw new CapacityBlockedException("已释放的开仓幂等键绑定了不同的策略、交易对、方向或保证金参数");
            }
            mapper.insertReservation(command.credentialId(), command.idempotencyKey(), command.strategyId(), command.strategyInstanceId(),
                command.symbol().toUpperCase(Locale.ROOT), direction, margin);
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
     * 账户事件可能使批量开仓期间的余额快照换代；用新鲜快照重新核对全部未覆盖的保证金预留。
     * 已被快照覆盖的成交不重复扣减，UNKNOWN/PENDING 预留继续计入。
     */
    public void requireReservedCapacityAffordable(Long credentialId, AccountBalanceSnapshot snapshot) {
        if (credentialId == null || snapshot == null || !credentialId.equals(snapshot.credentialId()) || !snapshot.fresh()) {
            throw new CapacityBlockedException("账户余额快照缺失、过期或账户不匹配，暂停批量开仓派发");
        }
        transaction.executeWithoutResult(status -> {
            if (mapper.lockCredential(credentialId).isEmpty()) {
                throw new CapacityBlockedException("开仓账户不存在");
            }
            BigDecimal reserved = BigDecimal.ZERO;
            for (var row : mapper.marginReservations(credentialId)) {
                String key = Objects.toString(row.get("idempotency_key"));
                if (snapshot.coveredExecutions().contains(key) || "FAILED".equals(row.get("execution_status"))) {
                    continue;
                }
                if (!(row.get("reserved_margin") instanceof BigDecimal amount) || amount.signum() <= 0) {
                    throw new CapacityBlockedException("待确认开仓缺少保证金预留金额，必须恢复核实后才能继续派发");
                }
                reserved = reserved.add(amount);
            }
            if (snapshot.availableBalance().compareTo(reserved) < 0) {
                throw new CapacityBlockedException("账户最新可用保证金不足以覆盖全部待确认开仓预留，暂停批量开仓派发", true);
            }
        });
    }

    /**
     * 明确未成交/未发送且执行记录已经标为 FAILED，才允许释放此次占位。
     */
    public void releaseFailed(Long credentialId, String idempotencyKey) {
        releaseWithAccountLock(credentialId, idempotencyKey, true);
    }

    /**
     * 仅释放尚未创建执行记录的预留；已进入执行/恢复链路的订单不受影响。
     */
    public void releaseNotDispatched(Long credentialId, String idempotencyKey) {
        releaseWithAccountLock(credentialId, idempotencyKey, false);
    }

    private void releaseWithAccountLock(Long credentialId, String idempotencyKey, boolean failed) {
        transaction.executeWithoutResult(status -> {
            if (mapper.lockCredential(credentialId).isEmpty()) {
                throw new CapacityBlockedException("开仓账户不存在，拒绝释放容量预留");
            }
            if (failed) {
                mapper.releaseFailed(credentialId, idempotencyKey);
            } else {
                mapper.releaseNotDispatched(credentialId, idempotencyKey);
            }
        });
    }

    /**
     * 拒绝原因可直接用于业务提示，不包含凭证。
     */
    public static class CapacityBlockedException extends IllegalStateException {
        private final boolean waitForCapacityChange;

        public CapacityBlockedException(String reason) {
            this(reason, false);
        }

        public CapacityBlockedException(String reason, boolean waitForCapacityChange) {
            super(reason);
            this.waitForCapacityChange = waitForCapacityChange;
        }

        /**
         * 指示容量不足时是否等待后续账户事实更新。
         */
        public boolean waitForCapacityChange() {
            return waitForCapacityChange;
        }
    }
}
