package org.dromara.quant.notification;

import org.dromara.quant.execution.ConfirmedOpenExecution;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Confirmed open facts and strategy-specific protection state for the shared notification path. */
public record StrategyOpenNotification(
    ConfirmedOpenExecution execution,
    String strategyName,
    int leverage,
    BigDecimal openRatio,
    String reason,
    BigDecimal stopLossPrice,
    Integer highestStep,
    Integer confirmedProtectionStep,
    Boolean firstTakeProfitTriggered,
    BigDecimal firstTakeProfitTargetQuantity,
    String protectionStatus,
    String protectionTargets
) {
    public Map<String, Object> toMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        ConfirmedOpenExecution value = execution;
        Map<String, Object> fact = new LinkedHashMap<>();
        fact.put("credentialId", value.credentialId());
        fact.put("strategyId", value.strategyId());
        fact.put("strategyInstanceId", value.strategyInstanceId());
        fact.put("positionId", value.positionId());
        fact.put("idempotencyKey", value.idempotencyKey());
        fact.put("symbol", value.symbol());
        fact.put("direction", value.direction());
        fact.put("runMode", value.runMode());
        fact.put("orderExecutedQuantity", value.orderExecutedQuantity());
        fact.put("orderAveragePrice", value.orderAveragePrice());
        fact.put("positionQuantity", value.positionQuantity());
        fact.put("positionAveragePrice", value.positionAveragePrice());
        fact.put("confirmedAt", value.confirmedAt() == null ? null : value.confirmedAt().toString());
        fact.put("exchangeOrderId", value.exchangeOrderId());
        fact.put("clientOrderId", value.clientOrderId());
        fact.put("source", value.source() == null ? null : value.source().name());
        result.put("execution", fact);
        result.put("strategyName", strategyName);
        result.put("leverage", leverage);
        result.put("openRatio", openRatio);
        result.put("reason", reason);
        result.put("stopLossPrice", stopLossPrice);
        result.put("highestStep", highestStep);
        result.put("confirmedProtectionStep", confirmedProtectionStep);
        result.put("firstTakeProfitTriggered", firstTakeProfitTriggered);
        result.put("firstTakeProfitTargetQuantity", firstTakeProfitTargetQuantity);
        result.put("protectionStatus", protectionStatus);
        result.put("protectionTargets", protectionTargets);
        return result;
    }

    @SuppressWarnings("unchecked")
    public static StrategyOpenNotification fromMap(Map<String, Object> source) {
        Object rawExecution = source.get("execution");
        if (!(rawExecution instanceof Map<?, ?> raw)) {
            return null;
        }
        Map<String, Object> fact = (Map<String, Object>) raw;
        ConfirmedOpenExecution execution = new ConfirmedOpenExecution(
            longValue(fact.get("credentialId")), longValue(fact.get("strategyId")),
            longValue(fact.get("strategyInstanceId")), longValue(fact.get("positionId")),
            text(fact.get("idempotencyKey")), text(fact.get("symbol")), text(fact.get("direction")),
            text(fact.get("runMode")), decimal(fact.get("orderExecutedQuantity")),
            decimal(fact.get("orderAveragePrice")), decimal(fact.get("positionQuantity")),
            decimal(fact.get("positionAveragePrice")), instant(fact.get("confirmedAt")),
            longValue(fact.get("exchangeOrderId")), text(fact.get("clientOrderId")),
            fact.get("source") == null ? null : ConfirmedOpenExecution.Source.valueOf(text(fact.get("source"))));
        return new StrategyOpenNotification(execution, text(source.get("strategyName")),
            intValue(source.get("leverage")), decimal(source.get("openRatio")), text(source.get("reason")),
            decimal(source.get("stopLossPrice")), intValue(source.get("highestStep")),
            intValue(source.get("confirmedProtectionStep")), booleanValue(source.get("firstTakeProfitTriggered")),
            decimal(source.get("firstTakeProfitTargetQuantity")), text(source.get("protectionStatus")),
            text(source.get("protectionTargets")));
    }

    public static Map<String, Object> toSnapshotMap(List<StrategyOpenNotification> notifications) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("notifications", notifications.stream().map(StrategyOpenNotification::toMap).toList());
        return result;
    }

    @SuppressWarnings("unchecked")
    public static List<StrategyOpenNotification> fromSnapshotMap(Map<String, Object> source) {
        Object raw = source.get("notifications");
        if (!(raw instanceof List<?> values)) {
            StrategyOpenNotification notification = fromMap(source);
            return notification == null ? List.of() : List.of(notification);
        }
        List<StrategyOpenNotification> notifications = new ArrayList<>(values.size());
        for (Object value : values) {
            if (!(value instanceof Map<?, ?> item)) {
                return List.of();
            }
            StrategyOpenNotification notification = fromMap((Map<String, Object>) item);
            if (notification == null) {
                return List.of();
            }
            notifications.add(notification);
        }
        return List.copyOf(notifications);
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    private static Long longValue(Object value) {
        return value == null ? null : Long.valueOf(value.toString());
    }

    private static Integer intValue(Object value) {
        return value == null ? null : Integer.valueOf(value.toString());
    }

    private static BigDecimal decimal(Object value) {
        return value == null ? null : new BigDecimal(value.toString());
    }

    private static Instant instant(Object value) {
        return value == null ? null : Instant.parse(value.toString());
    }

    private static Boolean booleanValue(Object value) {
        return value == null ? null : Boolean.valueOf(value.toString());
    }
}
