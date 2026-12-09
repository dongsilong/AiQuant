package org.dromara.quant.strategy.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.strategy.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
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

    private static final Set<String> ROUND_STATUSES = Set.of(
        "SIGNAL_READY", "OPENING", "DEGRADED", "OPEN", "CLOSING", "CLOSED", "ABORTED");
    private static final Set<String> LEG_STATUSES = Set.of(
        "NOT_STARTED", "DISPATCHING", "ACCEPTED", "PARTIALLY_FILLED", "OPEN", "FAILED", "UNKNOWN", "CLOSED");
    private static final Map<String, Set<String>> TRANSITIONS = Map.of(
        "SIGNAL_READY", Set.of("OPENING", "ABORTED"),
        "OPENING", Set.of("DEGRADED", "OPEN", "ABORTED"),
        "DEGRADED", Set.of("OPENING", "OPEN", "CLOSING", "ABORTED"),
        "OPEN", Set.of("CLOSING", "DEGRADED"),
        "CLOSING", Set.of("CLOSED", "DEGRADED"),
        "CLOSED", Set.of(),
        "ABORTED", Set.of()
    );

    private final QuantStrategyHedgeRoundMapper mapper;

    @Transactional(rollbackFor = Exception.class)
    public QuantStrategyHedgeRound create(QuantStrategyHedgeRound round) {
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
        round.setStatus("SIGNAL_READY");
        round.setLongLegStatus("NOT_STARTED");
        round.setShortLegStatus("NOT_STARTED");
        round.setVersion(0);
        LocalDateTime now = LocalDateTime.now();
        round.setCreatedAt(now);
        round.setUpdatedAt(now);
        mapper.insert(round);
        return round;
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
}
