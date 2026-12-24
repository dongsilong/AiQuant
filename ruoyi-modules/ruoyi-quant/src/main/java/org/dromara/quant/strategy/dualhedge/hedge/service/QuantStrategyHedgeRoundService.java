package org.dromara.quant.strategy.dualhedge.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Map;
import java.util.Set;

/**
 * 双向策略轮次协调事实服务。
 */
@Service
@RequiredArgsConstructor
public class QuantStrategyHedgeRoundService {

    public static final class RoundConflictException extends IllegalStateException {
        public RoundConflictException(Long roundId) {
            super("双向策略轮次已被其他执行推进，拒绝覆盖: roundId=" + roundId);
        }
    }

    public static final class RoundCreationConflictException extends IllegalStateException {
        public RoundCreationConflictException(String hedgeRoundKey) {
            super("双向策略轮次唯一约束冲突，且无法确认是相同请求重试: hedgeRoundKey=" + hedgeRoundKey);
        }
    }

    public static final class ActiveRoundExistsException extends IllegalStateException {
        private final Long roundId;
        private final String status;

        public ActiveRoundExistsException(QuantStrategyHedgeRound existing) {
            super("双向策略同一实例和交易对已有未结束轮次: roundId="
                + existing.getId() + ", status=" + existing.getStatus());
            this.roundId = existing.getId();
            this.status = existing.getStatus();
        }

        public Long getRoundId() {
            return roundId;
        }

        public String getStatus() {
            return status;
        }
    }

    /** A persisted signal belongs to its original lifecycle, even after the round has closed. */
    public static final class ExistingSignalException extends IllegalStateException {
        private final Long roundId;
        private final String status;

        public ExistingSignalException(QuantStrategyHedgeRound existing) {
            super("该 K 线双向开仓信号已被记录: roundId=" + existing.getId() + ", status=" + existing.getStatus());
            this.roundId = existing.getId();
            this.status = existing.getStatus();
        }

        public Long getRoundId() { return roundId; }
        public String getStatus() { return status; }
    }

    static final String UNSENT_EXPIRY = "原始开仓信号已过期，确认该预留未向交易所发送";

    static void assignSignalKeys(QuantStrategyHedgeRound round, String identity) {
        String key = stableKey(identity);
        String longKey = "DHL" + stableKey(key + ":LONG:OPEN").replace("-", "");
        String shortKey = "DHS" + stableKey(key + ":SHORT:OPEN").replace("-", "");
        round.setHedgeRoundKey(key);
        round.setLongIdempotencyKey(longKey);
        round.setShortIdempotencyKey(shortKey);
        round.setLongClientOrderId(longKey);
        round.setShortClientOrderId(shortKey);
    }

    private static String stableKey(String identity) {
        return java.util.UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    public static final class RecheckExpired extends IllegalStateException { }

    private record Creation(QuantStrategyHedgeRound round, boolean created) {}

    private static final Set<String> ROUND_STATUSES = Set.of(
        "SIGNAL_READY", "OPENING", "DEGRADED", "OPEN", "CLOSING", "CLOSED", "ABORTED");
    private static final Set<String> LEG_STATUSES = Set.of(
        "NOT_STARTED", "DISPATCHING", "ACCEPTED", "PARTIALLY_FILLED", "OPEN", "FAILED", "UNKNOWN");
    private static final Map<String, Set<String>> TRANSITIONS = Map.of(
        "SIGNAL_READY", Set.of("OPENING", "ABORTED"),
        "OPENING", Set.of("DEGRADED"),
        "DEGRADED", Set.of("OPEN", "CLOSING"),
        "OPEN", Set.of("CLOSING", "DEGRADED"),
        "CLOSING", Set.of("CLOSED", "DEGRADED"),
        "CLOSED", Set.of(),
        "ABORTED", Set.of()
    );

    private final QuantStrategyHedgeRoundMapper mapper;

    /** 读取轮次最新持久化状态；供非事务性监督周期在结算后刷新单轮事实。 */
    public QuantStrategyHedgeRound findById(Long roundId) {
        return roundId == null ? null : mapper.selectById(roundId);
    }

    /** 在调用方事务内锁定指定轮次；不创建轮次，也不推进任何状态。 */
    public QuantStrategyHedgeRound findByIdForUpdate(Long roundId) {
        return roundId == null ? null : mapper.findByIdForUpdate(roundId);
    }

    /**
     * 按执行幂等身份锁定唯一轮次，并核验策略、实例、交易对及客户端订单身份。
     * 必须在调用方事务内使用；零条或多条匹配均拒绝继续派发。
     */
    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyHedgeRound requireByExecutionIdentityForUpdate(Long credentialId, Long strategyId,
                                                                        Long instanceId, String symbol,
                                                                        String idempotencyKey, String clientOrderId) {
        if (credentialId == null || strategyId == null || instanceId == null
            || symbol == null || symbol.isBlank() || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()) {
            throw new IllegalArgumentException("双向开仓执行身份不完整");
        }
        var matches = mapper.findByExecutionIdentityForUpdate(credentialId, idempotencyKey);
        if (matches == null || matches.size() != 1) {
            throw new IllegalStateException("双向开仓执行身份未匹配到唯一轮次，拒绝继续派发");
        }
        QuantStrategyHedgeRound round = matches.get(0);
        boolean longMatch = Objects.equals(round.getLongIdempotencyKey(), idempotencyKey)
            && Objects.equals(round.getLongClientOrderId(), clientOrderId);
        boolean shortMatch = Objects.equals(round.getShortIdempotencyKey(), idempotencyKey)
            && Objects.equals(round.getShortClientOrderId(), clientOrderId);
        if (!Objects.equals(round.getCredentialId(), credentialId)
            || !Objects.equals(round.getStrategyId(), strategyId)
            || !Objects.equals(round.getInstanceId(), instanceId)
            || !Objects.equals(round.getSymbol(), symbol)
            || longMatch == shortMatch) {
            throw new IllegalStateException("双向开仓轮次与执行命令身份不一致，拒绝继续派发");
        }
        return round;
    }

    /** 查询指定实例、交易对当前未结束的轮次；与数据库活动范围唯一约束保持同一判定口径。 */
    public QuantStrategyHedgeRound findActiveByScope(Long instanceId, String symbol) {
        if (instanceId == null || symbol == null || symbol.isBlank()) {
            return null;
        }
        return mapper.findActiveByScope(instanceId, symbol.trim());
    }

    /** 查询指定实例尚未结束的轮次，供Runtime接管前核对两条腿的持仓事实。 */
    public java.util.List<QuantStrategyHedgeRound> findUnfinishedByInstance(Long instanceId) {
        return instanceId == null ? java.util.List.of() : mapper.findUnfinishedByInstance(instanceId);
    }

    /** 从持久化轮次发现仍需保护/恢复的实例，不依赖本地Runtime上下文缓存。 */
    public Set<Long> findUnresolvedInstanceIds() {
        return Set.copyOf(mapper.findUnresolvedInstanceIds());
    }

    /** 按策略定义身份发现未结束轮次，实例记录缺失时仍保留恢复责任。 */
    public boolean hasUnresolvedRoundsForStrategy(Long strategyId) {
        return strategyId != null && mapper.countUnresolvedByStrategy(strategyId) > 0;
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyHedgeRound create(QuantStrategyHedgeRound round) {
        return persist(round).round();
    }

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyHedgeRound createNewSignal(QuantStrategyHedgeRound round) {
        Creation result = persist(round);
        if (!result.created()) {
            throw new ExistingSignalException(result.round());
        }
        return result.round();
    }

    private Creation persist(QuantStrategyHedgeRound round) {
        if (round != null && (round.getExpiryRecheckAfterUtc() != null
            || (round.getSignalAttempt() != null && round.getSignalAttempt() != 0))) {
            throw new IllegalArgumentException("正常信号不能指定复评次数或过期证明");
        }
        return insertOrFind(round);
    }

    /** The original row is the cross-node mutex. Never reopen it or reuse its order identities. */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public QuantStrategyHedgeRound createAfterUnsentExpiry(Long originalId, QuantStrategyHedgeRound fresh,
            java.time.Instant receivedAt, java.util.function.BooleanSupplier stillFresh) {
        QuantStrategyHedgeRound old = findByIdForUpdate(originalId);
        if (old == null || fresh == null || !sameCreationIdentity(old, fresh)
            || !Integer.valueOf(0).equals(old.getSignalAttempt()) || !"ABORTED".equals(old.getStatus())
            || old.getExpiryRecheckAfterUtc() == null || old.getSignalEventTime() == null
            || fresh.getSignalAttempt() != null || fresh.getExpiryRecheckAfterUtc() != null
            || old.getLongOrderId() != null || old.getShortOrderId() != null
            || old.getLongPositionId() != null || old.getShortPositionId() != null) {
            throw new RoundConflictException(originalId);
        }
        if (fresh.getSignalEventTime() == null || !fresh.getSignalEventTime().isAfter(old.getSignalEventTime())
            || receivedAt == null || !receivedAt.isAfter(old.getExpiryRecheckAfterUtc().toInstant(java.time.ZoneOffset.UTC))
            || !fresh.getSignalEventTime().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).isAfter(old.getExpiryRecheckAfterUtc())
            || !fresh.getSignalEventTime().isBefore(old.getEntryKlineOpenTime().plusMinutes(15))
            || stillFresh == null || !stillFresh.getAsBoolean()) throw new RecheckExpired();
        assignSignalKeys(fresh, old.getHedgeRoundKey() + ":EXPIRY_RECHECK:1");
        fresh.setSignalAttempt(1);
        QuantStrategyHedgeRound previous = mapper.selectByHedgeRoundKeyForUpdate(fresh.getHedgeRoundKey());
        if (previous != null) throw new ExistingSignalException(requireSameSignal(previous, fresh).round());
        if (!mapper.verifiesUnsentExpiry(old, UNSENT_EXPIRY)) throw new ExistingSignalException(old);
        if (!stillFresh.getAsBoolean()) throw new RecheckExpired();
        Creation result = insertOrFind(fresh);
        if (!result.created()) throw new ExistingSignalException(result.round());
        // A blocked INSERT can also outlive this market event. Roll back rather than publish a stale attempt.
        if (!stillFresh.getAsBoolean()) throw new RecheckExpired();
        return result.round();
    }

    private Creation insertOrFind(QuantStrategyHedgeRound round) {
        if (round == null || round.getHedgeRoundKey() == null || round.getHedgeRoundKey().isBlank()
            || round.getStrategyId() == null || round.getInstanceId() == null || round.getCredentialId() == null
            || round.getSymbol() == null || round.getSymbol().isBlank()
            || round.getEntryKlineOpenTime() == null || round.getEntryEquitySnapshot() == null
            || round.getEntryEquitySnapshot().signum() <= 0) {
            throw new IllegalArgumentException("双向策略轮次缺少必要身份或有效权益快照");
        }
        if (round.getStatus() != null && !"SIGNAL_READY".equals(round.getStatus())) {
            throw new IllegalArgumentException("新建双向策略轮次只能处于 SIGNAL_READY");
        }
        QuantStrategyHedgeRound existing = mapper.selectByHedgeRoundKey(round.getHedgeRoundKey());
        if (existing != null) {
            return requireSameSignal(existing, round);
        }
        round.setStatus("SIGNAL_READY");
        round.setLongLegStatus("NOT_STARTED");
        round.setShortLegStatus("NOT_STARTED");
        round.setVersion(0);
        LocalDateTime now = LocalDateTime.now();
        round.setCreatedAt(now);
        round.setUpdatedAt(now);
        try {
            mapper.insert(round);
            return new Creation(round, true);
        } catch (DuplicateKeyException exception) {
            // A concurrent INSERT can win after the non-locking check. Use a current
            // read here so MySQL REPEATABLE READ does not hide the winning row.
            QuantStrategyHedgeRound winner = mapper.selectByHedgeRoundKeyForUpdate(round.getHedgeRoundKey());
            if (winner != null) {
                return requireSameSignal(winner, round);
            }
            QuantStrategyHedgeRound active = mapper.findActiveByScopeForUpdate(round.getInstanceId(), round.getSymbol());
            if (active != null) {
                throw new ActiveRoundExistsException(active);
            }
            throw new RoundCreationConflictException(round.getHedgeRoundKey());
        }
    }

    private Creation requireSameSignal(QuantStrategyHedgeRound existing, QuantStrategyHedgeRound requested) {
        if (!sameCreationIdentity(existing, requested)) {
            throw new RoundCreationConflictException(requested.getHedgeRoundKey());
        }
        return new Creation(existing, false);
    }

    private boolean sameCreationIdentity(QuantStrategyHedgeRound existing, QuantStrategyHedgeRound requested) {
        return Objects.equals(existing.getHedgeRoundKey(), requested.getHedgeRoundKey())
            && Objects.equals(existing.getStrategyId(), requested.getStrategyId())
            && Objects.equals(existing.getInstanceId(), requested.getInstanceId())
            && Objects.equals(existing.getCredentialId(), requested.getCredentialId())
            && existing.getSymbol() != null && requested.getSymbol() != null
            && existing.getSymbol().trim().equalsIgnoreCase(requested.getSymbol().trim())
            && Objects.equals(existing.getEntryKlineOpenTime(), requested.getEntryKlineOpenTime())
            && Objects.equals(existing.getLongIdempotencyKey(), requested.getLongIdempotencyKey())
            && Objects.equals(existing.getShortIdempotencyKey(), requested.getShortIdempotencyKey())
            && Objects.equals(existing.getLongClientOrderId(), requested.getLongClientOrderId())
            && Objects.equals(existing.getShortClientOrderId(), requested.getShortClientOrderId());
    }

    /**
     * 第一条腿发送前，原子地将轮次及 LONG/SHORT 两腿推进为 OPENING/DISPATCHING。
     * 更新条件同时核验两腿身份完整且互相独立；CAS 失败时不允许开始派单。
     */
    @Transactional(rollbackFor = Exception.class)
    public void beginOpeningDispatch(Long roundId, Integer expectedVersion) {
        if (roundId == null || expectedVersion == null || expectedVersion < 0) {
            throw new IllegalArgumentException("双向开仓共同派发准备参数无效");
        }
        if (mapper.beginOpeningDispatch(roundId, expectedVersion, LocalDateTime.now()) != 1) {
            throw new RoundConflictException(roundId);
        }
    }

    /**
     * 结束因持仓互斥或信号失效而过期的入场轮次。
     * 只允许 SIGNAL_READY 且两腿均未派发、没有订单或持仓身份的轮次终止。
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean abortSignalReady(Long roundId) {
        if (roundId == null) {
            return false;
        }
        QuantStrategyHedgeRound round = mapper.findByIdForUpdate(roundId);
        if (round == null || !"SIGNAL_READY".equals(round.getStatus())
            || !"NOT_STARTED".equals(round.getLongLegStatus())
            || !"NOT_STARTED".equals(round.getShortLegStatus())
            || round.getLongOrderId() != null || round.getShortOrderId() != null
            || round.getLongPositionId() != null || round.getShortPositionId() != null
            || round.getVersion() == null) {
            return false;
        }
        return mapper.abortSignalReady(roundId, round.getVersion(), LocalDateTime.now()) == 1;
    }

    /** Only the observed market-time expiry path may certify a never-reserved signal. */
    @Transactional(rollbackFor = Exception.class)
    public boolean abortExpiredSignalReady(Long id, java.time.Instant cutoff) {
        return id != null && cutoff != null && mapper.abortExpiredSignalReady(id,
            LocalDateTime.ofInstant(cutoff, java.time.ZoneOffset.UTC), LocalDateTime.now(java.time.ZoneOffset.UTC),
            LocalDateTime.now()) == 1;
    }

    /**
     * 两条腿都在派发前被确定标记 FAILED，且没有交易所订单或持仓身份时结束失败轮次。
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean abortFailedOpening(Long roundId) {
        if (roundId == null) {
            return false;
        }
        QuantStrategyHedgeRound round = mapper.findByIdForUpdate(roundId);
        if (round == null || !"DEGRADED".equals(round.getStatus())
            || !"FAILED".equals(round.getLongLegStatus()) || !"FAILED".equals(round.getShortLegStatus())
            || round.getLongOrderId() != null || round.getShortOrderId() != null
            || round.getLongPositionId() != null || round.getShortPositionId() != null
            || round.getVersion() == null) {
            return false;
        }
        return mapper.abortFailedOpening(roundId, round.getVersion(), LocalDateTime.now()) == 1;
    }

    @Transactional(rollbackFor = Exception.class)
    public void transition(Long roundId, String expectedStatus, String newStatus, Integer expectedVersion) {
        if (roundId == null || expectedVersion == null || !ROUND_STATUSES.contains(expectedStatus)
            || !ROUND_STATUSES.contains(newStatus)
            || !TRANSITIONS.getOrDefault(expectedStatus, Set.of()).contains(newStatus)) {
            throw new IllegalArgumentException("不允许的双向策略轮次状态迁移");
        }
        if (mapper.transitionStatus(roundId, expectedStatus, newStatus, expectedVersion, LocalDateTime.now()) != 1) {
            throw new RoundConflictException(roundId);
        }
    }

    /** 保护 Algo 的子订单成交及持仓剩余数量已由公共保护账本核验后，同步双向轮次腿。 */
    @Transactional(rollbackFor = Exception.class)
    public void reconcileProtectionTriggeredLeg(Long roundId, String legKey, Long positionId,
                                                 String legStatus, Integer expectedVersion) {
        if (roundId == null || positionId == null || expectedVersion == null
            || !("LONG".equals(legKey) || "SHORT".equals(legKey))
            || !("OPEN".equals(legStatus) || "CLOSED".equals(legStatus))) {
            throw new IllegalArgumentException("保护成交后的双向轮次同步参数无效");
        }
        if (mapper.reconcileProtectionTriggeredLeg(roundId, legKey, positionId, legStatus,
            expectedVersion, LocalDateTime.now()) != 1) {
            throw new RoundConflictException(roundId);
        }
    }

    /** 应与持仓结算处于同一事务；只允许已确认平仓腿回到 OPEN 或进入 CLOSED。 */
    @Transactional(rollbackFor = Exception.class)
    public void settleLegClose(Long roundId, String legKey, Long positionId, String legStatus, Integer expectedVersion) {
        if (roundId == null || positionId == null || expectedVersion == null
            || !("LONG".equals(legKey) || "SHORT".equals(legKey))
            || !("OPEN".equals(legStatus) || "CLOSED".equals(legStatus))) {
            throw new IllegalArgumentException("双向策略平仓腿结算参数无效");
        }
        LocalDateTime now = LocalDateTime.now();
        int updated = "LONG".equals(legKey)
            ? mapper.settleLongLegClose(roundId, positionId, legStatus, expectedVersion, now)
            : mapper.settleShortLegClose(roundId, positionId, legStatus, expectedVersion, now);
        if (updated != 1) {
            throw new RoundConflictException(roundId);
        }
    }

    /**
     * 锁定最新轮次后，按腿的精确幂等身份保存统一执行账本返回的交易所订单主键。
     * 版本号从锁定后的持久化记录读取，避免另一条腿先更新版本导致合法关联失败。
     */
    @Transactional(rollbackFor = Exception.class)
    public void attachExecutionOrder(Long roundId, String legKey, Long orderId,
                                     String idempotencyKey, String clientOrderId) {
        if (roundId == null || orderId == null || orderId <= 0
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank()
            || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("双向开仓交易所订单关联身份无效");
        }
        QuantStrategyHedgeRound round = mapper.findByIdForUpdate(roundId);
        if (round == null) {
            throw new RoundConflictException(roundId);
        }
        boolean longLeg = "LONG".equals(legKey);
        boolean identityMatches = longLeg
            ? Objects.equals(round.getLongIdempotencyKey(), idempotencyKey)
                && Objects.equals(round.getLongClientOrderId(), clientOrderId)
                && round.getLongOrderId() == null
                && round.getLongLegStatus() != null
                && Set.of("DISPATCHING", "ACCEPTED", "PARTIALLY_FILLED", "OPEN", "UNKNOWN")
                    .contains(round.getLongLegStatus())
            : Objects.equals(round.getShortIdempotencyKey(), idempotencyKey)
                && Objects.equals(round.getShortClientOrderId(), clientOrderId)
                && round.getShortOrderId() == null
                && round.getShortLegStatus() != null
                && Set.of("DISPATCHING", "ACCEPTED", "PARTIALLY_FILLED", "OPEN", "UNKNOWN")
                    .contains(round.getShortLegStatus());
        if (!identityMatches) {
            throw new RoundConflictException(roundId);
        }
        LocalDateTime now = LocalDateTime.now();
        int updated = longLeg
            ? mapper.attachLongExecutionOrder(roundId, orderId, idempotencyKey, clientOrderId, round.getVersion(), now)
            : mapper.attachShortExecutionOrder(roundId, orderId, idempotencyKey, clientOrderId, round.getVersion(), now);
        if (updated != 1) {
            throw new RoundConflictException(roundId);
        }
    }

    /** 账户快照证明空仓、原开仓成交分配身份匹配后，按轮次订单身份CAS关闭该腿。 */
    @Transactional(rollbackFor = Exception.class)
    public void reconcileFlatPositionLeg(Long roundId, String legKey, Long positionId, Long orderId,
            String idempotencyKey, String clientOrderId, Integer expectedVersion) {
        if (roundId == null || positionId == null || positionId <= 0 || orderId == null || orderId <= 0
            || idempotencyKey == null || idempotencyKey.isBlank()
            || clientOrderId == null || clientOrderId.isBlank() || expectedVersion == null
            || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("双向策略空仓腿结算身份不完整");
        }
        if (mapper.reconcileFlatPositionLeg(roundId, legKey, positionId, orderId,
            idempotencyKey, clientOrderId, expectedVersion, LocalDateTime.now()) != 1) {
            throw new RoundConflictException(roundId);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void updateLegStatus(Long roundId, String legKey, String legStatus, Integer expectedVersion) {
        if (roundId == null || expectedVersion == null || !LEG_STATUSES.contains(legStatus)
            || !("LONG".equals(legKey) || "SHORT".equals(legKey))) {
            throw new IllegalArgumentException("无效的双向策略持仓腿状态");
        }
        LocalDateTime now = LocalDateTime.now();
        int updated = "LONG".equals(legKey)
            ? mapper.updateLongLegStatus(roundId, legStatus, expectedVersion, now)
            : mapper.updateShortLegStatus(roundId, legStatus, expectedVersion, now);
        if (updated != 1) {
            throw new RoundConflictException(roundId);
        }
    }

    boolean hasZeroFillProof(QuantStrategyHedgeRound round, String leg, String key, String cycle,
                             boolean verifiedAbsent, boolean neverDispatched) {
        return mapper.exactZeroFillProof(round, leg, key, cycle, verifiedAbsent, neverDispatched);
    }

    void projectFailedOpenLeg(QuantStrategyHedgeRound round, String leg) {
        if (mapper.projectFailedOpenLeg(round.getId(), round.getVersion(), leg, LocalDateTime.now()) != 1) throw new RoundConflictException(round.getId());
    }

    boolean hasSettledCycle(QuantStrategyHedgeRound round, String leg, Long order, Long position, String key) {
        return order != null && position != null && key != null && mapper.exactSettledCycle(round, leg, order, position, key);
    }

    boolean finishVerifiedTerminal(QuantStrategyHedgeRound round, String target) {
        if (mapper.finishVerifiedTerminal(round, target, LocalDateTime.now()) != 1) return false;
        if ("ABORTED".equals(target)) {
            // This runs in the same transaction as terminalization, never as a historical backfill.
            mapper.stampExpiredUnsentPair(round, UNSENT_EXPIRY, LocalDateTime.now(java.time.ZoneOffset.UTC));
        }
        return true;
    }
}
