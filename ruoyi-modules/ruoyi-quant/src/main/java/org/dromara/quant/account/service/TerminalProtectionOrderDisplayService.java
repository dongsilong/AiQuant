package org.dromara.quant.account.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Adds strategy meaning to exchange-confirmed open orders without inventing a working order. */
@Service
@RequiredArgsConstructor
public class TerminalProtectionOrderDisplayService {
    private final QuantProtectionOrderMapper orders;

    public enum Purpose { FIRST_TAKE_PROFIT, LADDER_TAKE_PROFIT, STOP_LOSS }

    public record View(@JsonUnwrapped ExchangeGateway.ProtectionOrderSnapshot snapshot, Purpose purpose) {}

    public List<View> project(Long credentialId, List<ExchangeGateway.ProtectionOrderSnapshot> snapshots) {
        var ids = snapshots.stream().map(ExchangeGateway.ProtectionOrderSnapshot::algoId)
            .filter(Objects::nonNull).filter(id -> id > 0).distinct().toList();
        if (ids.isEmpty()) return withoutPurpose(snapshots);
        var candidates = orders.selectList(new LambdaQueryWrapper<QuantProtectionOrder>()
            .eq(QuantProtectionOrder::getCredentialId, credentialId)
            .in(QuantProtectionOrder::getExchangeOrderId, ids));
        Map<Long, List<QuantProtectionOrder>> byId = candidates.stream()
            .filter(o -> o.getExchangeOrderId() != null)
            .collect(Collectors.groupingBy(QuantProtectionOrder::getExchangeOrderId));
        return snapshots.stream().map(actual -> {
            var matches = byId.getOrDefault(actual.algoId(), List.of()).stream()
                .filter(local -> exact(credentialId, local, actual)).toList();
            return new View(actual, matches.size() == 1 ? purpose(matches.getFirst().getProtectionType()) : null);
        }).toList();
    }

    public static List<View> withoutPurpose(List<ExchangeGateway.ProtectionOrderSnapshot> snapshots) {
        return snapshots.stream().map(actual -> new View(actual, null)).toList();
    }

    private static boolean exact(Long credentialId, QuantProtectionOrder local, ExchangeGateway.ProtectionOrderSnapshot actual) {
        if (!credentialId.equals(local.getCredentialId()) || local.getSymbol() == null
            || !local.getSymbol().equalsIgnoreCase(actual.symbol()) || local.getOrderType() == null
            || !local.getOrderType().equalsIgnoreCase(actual.type())
            || actual.clientAlgoId() == null || actual.clientAlgoId().isBlank()
            || !actual.clientAlgoId().equals(local.getClientOrderId()) || local.getPositionSide() == null) {
            return false;
        }
        String direction = local.getPositionSide();
        String closingSide = "LONG".equals(direction) ? "SELL" : "SHORT".equals(direction) ? "BUY" : null;
        return closingSide != null && closingSide.equalsIgnoreCase(actual.side())
            && (direction.equalsIgnoreCase(actual.positionSide()) || "BOTH".equalsIgnoreCase(actual.positionSide())
                && (Boolean.TRUE.equals(actual.reduceOnly()) || Boolean.TRUE.equals(actual.closePosition())));
    }

    private static Purpose purpose(String type) {
        return switch (Objects.toString(type, "")) {
            case "STEP_TP", "DUAL_HEDGE_STEP_SL" -> Purpose.LADDER_TAKE_PROFIT;
            case "FIRST_TP" -> Purpose.FIRST_TAKE_PROFIT;
            case "HARD_STOP", "LOCAL_STOP", "SYMBOL_STOP" -> Purpose.STOP_LOSS;
            default -> null;
        };
    }
}
