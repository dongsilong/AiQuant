package org.dromara.quant.account.service;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.account.domain.vo.TerminalPositionLadderFacts;
import org.dromara.quant.account.mapper.TerminalPositionLadderMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.spi.StrategyPositionPerformancePolicy;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class TerminalPositionLadderService {
    private static final String DUAL_HEDGE = "dual_hedge_slope";
    private final TerminalPositionLadderMapper mapper;
    private final StrategyPluginRegistry pluginRegistry;

    public record Position(@JsonUnwrapped ExchangeGateway.PositionSnapshot snapshot, Ladder ladder) {}

    public record Ladder(String positionId, String cycleKey, BigDecimal maximumReturnRate,
                         int highestStep, int confirmedProtectionStep, BigDecimal triggerPrice) {}

    public List<Position> project(Long credentialId, List<ExchangeGateway.PositionSnapshot> snapshots) {
        if (snapshots.isEmpty()) {
            return List.of();
        }
        List<String> symbols = snapshots.stream().map(ExchangeGateway.PositionSnapshot::symbol)
            .filter(Objects::nonNull).map(TerminalPositionLadderService::upper).distinct().toList();
        if (symbols.isEmpty()) {
            return withoutLadders(snapshots);
        }
        Map<Key, List<TerminalPositionLadderFacts>> bySide = new HashMap<>();
        for (TerminalPositionLadderFacts facts : mapper.selectActive(credentialId, symbols)) {
            bySide.computeIfAbsent(new Key(upper(facts.getSymbol()), upper(facts.getDirection())),
                ignored -> new java.util.ArrayList<>()).add(facts);
        }
        return snapshots.stream().map(snapshot -> new Position(snapshot, verified(snapshot, bySide))).toList();
    }

    public static List<Position> withoutLadders(List<ExchangeGateway.PositionSnapshot> snapshots) {
        return snapshots.stream().map(snapshot -> new Position(snapshot, null)).toList();
    }

    private Ladder verified(ExchangeGateway.PositionSnapshot snapshot, Map<Key, List<TerminalPositionLadderFacts>> bySide) {
        if (snapshot.quantity() == null || snapshot.quantity().signum() == 0
            || snapshot.entryPrice() == null || snapshot.entryPrice().signum() <= 0) {
            return null;
        }
        String direction = upper(snapshot.side());
        if ("BOTH".equals(direction)) direction = snapshot.quantity().signum() < 0 ? "SHORT" : "LONG";
        List<TerminalPositionLadderFacts> candidates = bySide.getOrDefault(new Key(upper(snapshot.symbol()), direction), List.of());
        if (candidates.size() != 1) {
            return null;
        }
        var fact = candidates.getFirst();
        if (fact.getPositionId() == null || fact.getCycleKey() == null
            || fact.getQuantity() == null || fact.getQuantity().compareTo(snapshot.quantity().abs()) != 0
            || fact.getEntryPrice() == null || fact.getEntryPrice().compareTo(snapshot.entryPrice()) != 0) {
            return null;
        }
        BigDecimal peak = DUAL_HEDGE.equals(fact.getPluginCode()) ? fact.getMaximumReturnRate() : klinePeak(fact);
        return new Ladder(fact.getPositionId().toString(), fact.getCycleKey(), peak,
            nonnegative(fact.getHighestStep()), nonnegative(fact.getConfirmedStep()), fact.getTriggerPrice());
    }

    private BigDecimal klinePeak(TerminalPositionLadderFacts fact) {
        var plugin = pluginRegistry.find(fact.getPluginCode()).orElse(null);
        if (!(plugin instanceof StrategyPositionPerformancePolicy policy)) {
            return null;
        }
        if (policy.usesMarkPricePeak()) {
            return fact.getMaximumReturnRate();
        }
        if (fact.getFavorablePrice() == null || fact.getFrozenLeverage() == null || fact.getFrozenLeverage() <= 0) {
            return null;
        }
        BigDecimal roi = policy.positionPerformanceReturnRate(fact.getDirection(),
            fact.getFavorablePrice(), fact.getEntryPrice(), fact.getFrozenLeverage());
        return roi == null ? null : roi.max(BigDecimal.ZERO).multiply(BigDecimal.valueOf(100));
    }

    private static int nonnegative(Integer step) {
        return step == null ? 0 : Math.max(step, 0);
    }

    private static String upper(String value) {
        return value == null ? "" : value.toUpperCase(Locale.ROOT);
    }

    private record Key(String symbol, String side) {}
}
