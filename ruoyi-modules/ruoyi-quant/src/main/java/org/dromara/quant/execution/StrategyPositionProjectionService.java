package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.exchange.TradingSymbolValidator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Opt-in strict strategy position projection. The caller must prove the fill's
 * OPEN/CLOSE role from immutable execution intent; Binance BUY/SELL alone does
 * NOT establish it. Runtime incremental projection is enabled only after the instance reaches READY.
 * <p>
 * An InnoDB row lock spans read / cycle / fill / inventory / runtime-state updates,
 * but never external HTTP. Runtime updates are scoped by immutable cycle key and
 * touch accounting fields only. Gaps or out-of-order facts require explicit reconciliation.
 */
@Service
public class StrategyPositionProjectionService {
    private final StrategyPositionProjectionMapper mapper;
    private final StrategyPositionRuntimeProjection runtimeProjection;
    private final TransactionTemplate tx;

    public StrategyPositionProjectionService(StrategyPositionProjectionMapper mapper, StrategyPositionRuntimeProjection runtimeProjection,
                                              PlatformTransactionManager manager) {
        this.mapper = Objects.requireNonNull(mapper);
        this.runtimeProjection = Objects.requireNonNull(runtimeProjection);
        this.tx = new TransactionTemplate(Objects.requireNonNull(manager));
        this.tx.setTimeout(8);
    }

    public String currentRuntimeCycleKey(long instanceId, String legKey, BigDecimal expectedQuantity, BigDecimal expectedEntryPrice) {
        if (instanceId <= 0 || legKey == null || legKey.isBlank() || expectedQuantity == null) {
            throw new IllegalArgumentException("Invalid runtime position-cycle lookup identity");
        }
        return runtimeProjection.currentCycleKey(instanceId, legKey, expectedQuantity, expectedEntryPrice);
    }


    private static long asLong(Map<String, Object> map, String name) {
        Object v = map.get(name);
        if (!(v instanceof Number n)) {
            throw new IllegalStateException("Missing " + name);
        }
        return n.longValue();
    }

    private static BigDecimal decimal(Map<String, Object> map, String name) {
        Object v = map.get(name);
        if (!(v instanceof BigDecimal n)) {
            throw new IllegalStateException("Missing decimal " + name);
        }
        return n;
    }

    private static LocalDateTime time(Map<String, Object> map, String name) {
        Object v = map.get(name);
        if (v == null) {
            return null;
        }
        if (v instanceof java.sql.Timestamp t) {
            return t.toLocalDateTime();
        }
        if (v instanceof LocalDateTime t) {
            return t;
        }
        throw new IllegalStateException("Invalid " + name);
    }

    /** 将指定实例置为重放中；崩溃后允许从已提交水位继续重放。 */
    public void beginReplay(long instanceId) {
        if (instanceId <= 0) {
            throw new IllegalArgumentException("Invalid strategy instance ID");
        }
        tx.executeWithoutResult(status -> {
            int updated = mapper.beginReplay(instanceId);
            if (updated == 1) {
                return;
            }
            Map<String, Object> current = mapper.replayCursor(instanceId);
            if (current == null || !"REBUILDING".equals(current.get("fill_projection_status"))) {
                throw new IllegalStateException("Strategy fill projection cannot enter REBUILDING: instanceId=" + instanceId);
            }
        });
    }

    /**
     * 账户级成交无法证明属于哪个策略实例时，阻断其发生时已存在的同账户同交易对实例。
     * 不将人工单或外部单分配给任何策略。
     */
    public void blockForUnattributedFill(long credentialId, String symbol, LocalDateTime tradeTime) {
        if (credentialId <= 0 || symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("Invalid unattributed fill identity");
        }
        String normalizedSymbol = TradingSymbolValidator.normalize(symbol);
        tx.executeWithoutResult(status ->
            mapper.blockInstancesForUnattributedFill(credentialId, normalizedSymbol, tradeTime));
    }

    /** 已归属成交也会改变账户级同交易对仓位，因此阻断其他策略实例，防止共享净持仓污染。 */
    public void blockSiblingInstancesForStrategyFill(long credentialId, String symbol, LocalDateTime tradeTime, long sourceInstanceId) {
        if (credentialId <= 0 || symbol == null || symbol.isBlank() || sourceInstanceId <= 0) {
            throw new IllegalArgumentException("Invalid strategy fill identity");
        }
        String normalizedSymbol = TradingSymbolValidator.normalize(symbol);
        tx.executeWithoutResult(status -> {
            // Lock the source and all eligible siblings in one stable order. Two
            // concurrent fills from different instances must not each lock the other's row.
            mapper.lockInstancesForSymbol(credentialId, normalizedSymbol, tradeTime);
            mapper.blockSiblingInstancesForStrategyFill(credentialId, normalizedSymbol, tradeTime, sourceInstanceId);
        });
    }

    /** 成交身份或归属无法证明时持久化阻断状态。 */
    public void blockReplay(long instanceId) {
        if (instanceId <= 0) {
            throw new IllegalArgumentException("Invalid strategy instance ID");
        }
        tx.executeWithoutResult(status -> {
            if (mapper.blockReplay(instanceId) != 1) {
                Map<String, Object> current = mapper.replayCursor(instanceId);
                if (current == null || !"BLOCKED".equals(current.get("fill_projection_status"))) {
                    throw new IllegalStateException("Strategy fill projection cannot be blocked: instanceId=" + instanceId);
                }
            }
        });
    }

    /** 仅当最终成交水位与本次完整历史上界一致时，才允许实例进入 READY。 */
    public void completeReplay(long instanceId, LocalDateTime tradeTime, Long tradeId, LocalDateTime verifiedThrough) {
        if (instanceId <= 0 || (tradeTime == null) != (tradeId == null) || verifiedThrough == null
            || tradeTime != null && tradeTime.isAfter(verifiedThrough)) {
            throw new IllegalArgumentException("Invalid strategy fill projection completion boundary");
        }
        tx.executeWithoutResult(status -> {
            if (mapper.completeReplay(instanceId, tradeTime, tradeId, verifiedThrough) != 1) {
                throw new IllegalStateException("Strategy fill projection cursor does not match verified history boundary: instanceId=" + instanceId);
            }
        });
    }

    /**
     * 将归属确定的成交投影到账户内对应的策略持仓状态。
     */
    public void project(long credentialId, QuantOrder verifiedOrder, ExchangeGateway.TradeSnapshot trade,
                        StrategyPositionAccounting.PositionSide positionSide, StrategyPositionAccounting.Role verifiedRole) {
        if (!project(credentialId, verifiedOrder, trade, positionSide, verifiedRole, "REBUILDING", true, true, false)) {
            throw new IllegalStateException("Strategy fill projection is not rebuilding");
        }
    }

    /**
     * 历史回放只在最后一笔成交完成库存重建后同步 Runtime，避免旧周期覆盖当前持仓状态。
     */
    public void projectHistorical(long credentialId, QuantOrder verifiedOrder, ExchangeGateway.TradeSnapshot trade,
                                  StrategyPositionAccounting.PositionSide positionSide, StrategyPositionAccounting.Role verifiedRole,
                                  boolean synchronizeRuntime) {
        if (!project(credentialId, verifiedOrder, trade, positionSide, verifiedRole, "REBUILDING", true, synchronizeRuntime, synchronizeRuntime)) {
            throw new IllegalStateException("Strategy fill projection is not rebuilding");
        }
    }

    /** 运行期成交只能在完整历史已核验的 READY 实例上增量投影。 */
    public boolean projectLive(long credentialId, QuantOrder verifiedOrder, ExchangeGateway.TradeSnapshot trade,
                               StrategyPositionAccounting.PositionSide positionSide, StrategyPositionAccounting.Role verifiedRole) {
        return project(credentialId, verifiedOrder, trade, positionSide, verifiedRole, "READY", false, true, false);
    }

    private boolean project(long credentialId, QuantOrder verifiedOrder, ExchangeGateway.TradeSnapshot trade,
                            StrategyPositionAccounting.PositionSide positionSide, StrategyPositionAccounting.Role verifiedRole,
                            String expectedProjectionStatus, boolean requireProjectionStatus, boolean synchronizeRuntime,
                            boolean synchronizeRuntimeOnDuplicate) {
        if (credentialId <= 0 || verifiedOrder == null || trade == null || verifiedOrder.getCredentialId() == null || verifiedOrder.getCredentialId() != credentialId || verifiedOrder.getStrategyId() == null || verifiedOrder.getStrategyId() <= 0 || verifiedOrder.getStrategyInstanceId() == null || verifiedOrder.getStrategyInstanceId() <= 0 || trade.tradeId() == null || trade.tradeId() <= 0 || trade.orderId() == null || trade.orderId() <= 0 || !trade.orderId().equals(verifiedOrder.getExchangeOrderId()) || trade.symbol() == null || verifiedOrder.getSymbol() == null || !trade.symbol().equalsIgnoreCase(verifiedOrder.getSymbol()) || trade.time() == null || trade.side() == null || !(trade.side().equalsIgnoreCase("BUY") || trade.side().equalsIgnoreCase("SELL")) || trade.quantity() == null || trade.price() == null || trade.commission() == null || trade.realizedPnl() == null || positionSide == null || verifiedRole == null || verifiedOrder.getPositionSide() == null || !(verifiedOrder.getPositionSide().equalsIgnoreCase("BOTH") || verifiedOrder.getPositionSide().equalsIgnoreCase(positionSide.name())) || trade.positionSide() != null && !trade.positionSide().equalsIgnoreCase(verifiedOrder.getPositionSide()) || verifiedOrder.getSide() == null || !verifiedOrder.getSide().equalsIgnoreCase(trade.side()) || verifiedRole == StrategyPositionAccounting.Role.OPEN && Boolean.TRUE.equals(verifiedOrder.getReduceOnly()) || verifiedRole == StrategyPositionAccounting.Role.CLOSE && !Boolean.TRUE.equals(verifiedOrder.getReduceOnly()) && !Boolean.TRUE.equals(verifiedOrder.getClosePosition())) {
            throw new IllegalStateException("Unverified strategy order, position side or OPEN/CLOSE origin");
        }
        String symbol = TradingSymbolValidator.normalize(trade.symbol());
        if (!symbol.equals(TradingSymbolValidator.normalize(verifiedOrder.getSymbol()))) {
            throw new IllegalStateException("Strategy order and fill symbols do not match");
        }
        // Commission amounts are not fungible across assets (USDT/BNB/etc).
        // Refuse unknown fees and mixed-asset positions rather than converting
        // them at an unverified FX rate or silently aggregating currencies.
        String feeAsset = trade.commissionAsset() == null ? "" : trade.commissionAsset().toUpperCase(Locale.ROOT);
        if (!feeAsset.matches("[A-Z0-9]{2,20}")) {
            throw new IllegalStateException("Missing authenticated Binance commission asset");
        }
        var fact = new StrategyPositionAccounting.Fill(positionSide, verifiedRole, trade.side().toUpperCase(Locale.ROOT), trade.quantity(), trade.price(), trade.commission(),
            trade.realizedPnl());
        long strategyId = verifiedOrder.getStrategyId();
        long instanceId = verifiedOrder.getStrategyInstanceId();
        LocalDateTime when = LocalDateTime.ofInstant(trade.time(), ZoneOffset.UTC);
        Boolean projected = tx.execute(status -> {
            // Never trust a requested role or mutable QuantOrder alone. Intent
            // must originate from a separately persisted exact-order record.
            Map<String, Object> intent = mapper.verifiedIntent(credentialId, symbol, trade.orderId());
            Object intentCycleKeyValue = intent == null ? null : intent.get("position_cycle_key");
            if (intent == null || asLong(intent, "strategy_id") != strategyId || asLong(intent, "strategy_instance_id") != instanceId || !positionSide.name().equals(intent.get(
                "position_side")) || !verifiedRole.name().equals(intent.get("fill_role")) || !trade.side().equalsIgnoreCase(String.valueOf(intent.get("exchange_side"))) || verifiedOrder.getClientOrderId() == null || !verifiedOrder.getClientOrderId().equals(intent.get("client_order_id")) || !(intentCycleKeyValue instanceof String intentCycleKey) || intentCycleKey.isBlank()) {
                throw new IllegalStateException("No immutable, matching strategy execution intent or position-cycle identity");
            }
            String positionCycleKey = (String) intentCycleKeyValue;
            Map<String, Object> projectionCursor = mapper.replayCursor(instanceId);
            if (projectionCursor == null || !expectedProjectionStatus.equals(projectionCursor.get("fill_projection_status"))
                || "READY".equals(expectedProjectionStatus) && time(projectionCursor, "fill_projection_verified_through") == null) {
                if (requireProjectionStatus) {
                    throw new IllegalStateException("Strategy fill projection instance is not verified for the requested projection phase");
                }
                return false;
            }
            LocalDateTime cursorTime = time(projectionCursor, "fill_projection_trade_time");
            Long cursorTradeId = projectionCursor.get("fill_projection_trade_id") == null ? null : asLong(projectionCursor, "fill_projection_trade_id");
            if ((cursorTime == null) != (cursorTradeId == null)) {
                throw new IllegalStateException("Strategy instance fill projection cursor identity is incomplete");
            }
            mapper.ensure(credentialId, symbol, instanceId, positionSide.name(), strategyId);
            Map<String, Object> row = mapper.lock(credentialId, symbol, instanceId, positionSide.name());
            if (row == null || asLong(row, "strategy_id") != strategyId) {
                throw new IllegalStateException("Strategy ownership changed within inventory lock");
            }
            var current = new StrategyPositionAccounting.State(decimal(row, "open_quantity"), decimal(row, "cost_basis"), decimal(row, "realized_pnl"), decimal(row, "commissions"
            ), asLong(row, "cycle_number"));
            Map<String, Object> previous = mapper.existing(credentialId, symbol, trade.tradeId());
            if (previous != null) {
                if (asLong(previous, "strategy_id") != strategyId || asLong(previous, "strategy_instance_id") != instanceId || asLong(previous, "exchange_order_id") != trade.orderId() || !positionSide.name().equals(previous.get("position_side")) || !verifiedRole.name().equals(previous.get("fill_role")) || !trade.side().equalsIgnoreCase(String.valueOf(previous.get("exchange_side"))) || !positionCycleKey.equals(previous.get("position_cycle_key")) || decimal(previous, "quantity").compareTo(trade.quantity()) != 0 || decimal(previous, "fill_price").compareTo(trade.price()) != 0 || decimal(previous, "commission").compareTo(trade.commission()) != 0 || !feeAsset.equals(previous.get("commission_asset")) || decimal(previous, "realized_pnl").compareTo(trade.realizedPnl()) != 0 || !when.equals(time(previous, "trade_time"))) {
                    throw new IllegalStateException("Exchange trade replay conflicts with immutable attribution");
                }
                if (cursorTime == null || cursorTime.isBefore(when)
                    || cursorTime.equals(when) && (cursorTradeId == null || cursorTradeId < trade.tradeId())) {
                    throw new IllegalStateException("Committed strategy fill is ahead of its instance projection cursor");
                }
                if (synchronizeRuntimeOnDuplicate) {
                    BigDecimal currentEntryPrice = current.openQuantity().signum() == 0 ? null
                        : current.costBasis().divide(current.openQuantity(), MathContext.DECIMAL128);
                    String legKey = verifiedOrder.getPositionSide().equalsIgnoreCase("BOTH") ? "SINGLE" : positionSide.name();
                    if (!runtimeProjection.updateFillProjection(instanceId, legKey, positionCycleKey,
                        current.openQuantity(), currentEntryPrice, current.realizedPnl())
                        && (current.openQuantity().signum() != 0 || !runtimeProjection.isFlat(instanceId, legKey))) {
                        throw new IllegalStateException("Runtime position state does not match the latest immutable position-cycle identity");
                    }
                }
                return true;
            }
            if (cursorTime != null && (when.isBefore(cursorTime)
                || when.equals(cursorTime) && cursorTradeId != null && trade.tradeId() <= cursorTradeId)) {
                throw new IllegalStateException("New strategy fill is behind the instance projection cursor");
            }
            LocalDateTime previousTime = time(row, "last_trade_time");
            Long previousId = row.get("last_trade_id") == null ? null : asLong(row, "last_trade_id");
            if (previousTime != null && (when.isBefore(previousTime) || when.equals(previousTime) && previousId != null && trade.tradeId() <= previousId)) {
                throw new IllegalStateException("Unordered historical fill; reconstruct from verified history first");
            }
            Object originalAsset = row.get("commission_asset");
            if (current.openQuantity().signum() > 0 && originalAsset != null && !feeAsset.equals(originalAsset)) {
                throw new IllegalStateException("Mixed commission assets within one position cycle require separate financial ledgers");
            }
            Long cycleId = row.get("cycle_id") == null ? null : asLong(row, "cycle_id");
            if (current.openQuantity().signum() > 0) {
                if (cycleId == null || !positionCycleKey.equals(mapper.cyclePositionKey(cycleId))) {
                    throw new IllegalStateException("Active inventory does not match immutable position-cycle identity");
                }
            } else if (verifiedRole != StrategyPositionAccounting.Role.OPEN) {
                throw new IllegalStateException("Close fill has no active strategy position cycle");
            }
            var next = StrategyPositionAccounting.apply(current, fact);
            if (verifiedRole == StrategyPositionAccounting.Role.OPEN && current.openQuantity().signum() == 0) {
                cycleId = IdWorker.getId();
                if (mapper.openCycle(cycleId, credentialId, symbol, instanceId, positionSide.name(), next.cycle(), positionCycleKey, when) != 1) {
                    throw new IllegalStateException("Cannot create position cycle");
                }
            }
            if (cycleId == null) {
                throw new IllegalStateException("Position cycle not provable");
            }
            if (mapper.insertFill(IdWorker.getId(), credentialId, symbol, strategyId, instanceId, cycleId, positionCycleKey, trade.tradeId(), trade.orderId(), positionSide.name(),
                verifiedRole.name(), trade.side().toUpperCase(Locale.ROOT), trade.quantity(), trade.price(), trade.commission(), feeAsset, trade.realizedPnl(), when) != 1) {
                throw new IllegalStateException("Cannot persist immutable fill event");
            }
            if (verifiedRole == StrategyPositionAccounting.Role.CLOSE && next.openQuantity().signum() == 0) {
                if (mapper.closeCycle(cycleId, when) != 1) {
                    throw new IllegalStateException("Cannot close position cycle");
                }
                cycleId = null;
            }
            if (mapper.update(credentialId, symbol, instanceId, positionSide.name(), strategyId, next.openQuantity(), next.costBasis(), next.realizedPnl(), next.commissions(),
                feeAsset, next.cycle(), cycleId, when, trade.tradeId()) != 1) {
                throw new IllegalStateException("Inventory CAS failed");
            }
            if (synchronizeRuntime) {
                BigDecimal entryPrice = next.openQuantity().signum() == 0 ? null
                    : next.costBasis().divide(next.openQuantity(), MathContext.DECIMAL128);
                String legKey = verifiedOrder.getPositionSide().equalsIgnoreCase("BOTH") ? "SINGLE" : positionSide.name();
                if (!runtimeProjection.updateFillProjection(instanceId, legKey, positionCycleKey, next.openQuantity(), entryPrice, next.realizedPnl())
                    && (next.openQuantity().signum() != 0 || !runtimeProjection.isFlat(instanceId, legKey))) {
                    throw new IllegalStateException("Runtime position state does not match the latest immutable position-cycle identity");
                }
            }
            if (mapper.advanceReplayCursor(instanceId, when, trade.tradeId(), expectedProjectionStatus) != 1) {
                throw new IllegalStateException("Strategy instance fill projection cursor did not advance monotonically");
            }
            return true;
        });
        return Boolean.TRUE.equals(projected);
    }
}
