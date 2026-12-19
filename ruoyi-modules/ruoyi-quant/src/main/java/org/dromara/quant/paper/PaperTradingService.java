package org.dromara.quant.paper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.paper.domain.QuantPaperAccount;
import org.dromara.quant.paper.mapper.PaperAtomicMapper;
import org.dromara.quant.paper.mapper.QuantPaperAccountMapper;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.notification.PaperTradeNotificationContext;
import org.dromara.quant.notification.PaperTradeNotificationSnapshot;
import org.dromara.quant.notification.QuantNotificationEventRecorder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * PAPER 虚拟撮合账本。PAPER 不访问交易所私有账户，也不发送真实订单。
 */
@RequiredArgsConstructor
@Service
public class PaperTradingService {
    /**
     * 量化模块配置。
     */
    private final QuantProperties properties;
    /**
     * 账户相关 Mapper。
     */
    private final QuantPaperAccountMapper accountMapper;
    /**
     * 持仓 Mapper。
     */
    private final QuantPositionMapper positionMapper;
    /**
     * 执行记录 Mapper。
     */
    private final QuantExecutionRecordMapper executionRecordMapper;
    /**
     * 用于执行需要数据库原子语义的 SQL 操作。
     */
    private final PaperAtomicMapper atomicMapper;
    /** 在 PAPER 交易结算事务内持久化不可丢失的通知事件事实。 */
    private final QuantNotificationEventRecorder notificationEventRecorder;

    /**
     * 返回正数值；非法时使用默认值。
     */
    private static BigDecimal positive(BigDecimal value, BigDecimal fallback) {
        return value == null || value.signum() <= 0 ? fallback : value;
    }

    /**
     * 确保 PAPER 账户存在。
     */
    public QuantPaperAccount ensure(Long credentialId) {
        if (!properties.getPaper().isEnabled()) {
            throw new IllegalStateException("PAPER 模式已禁用");
        }
        QuantPaperAccount account = find(credentialId);
        if (account != null) {
            return account;
        }
        QuantPaperAccount entity = new QuantPaperAccount();
        entity.setCredentialId(credentialId);
        entity.setQuoteAsset(properties.getPaper().getQuoteAsset());
        BigDecimal initial = positive(properties.getPaper().getInitialBalance(), new BigDecimal("1000"));
        entity.setInitialBalance(initial);
        entity.setBalance(initial);
        entity.setAvailableBalance(initial);
        entity.setRealizedPnl(BigDecimal.ZERO);
        entity.setUnrealizedPnl(BigDecimal.ZERO);
        entity.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        try {
            accountMapper.insert(entity);
            return entity;
        } catch (DuplicateKeyException ex) {
            return find(credentialId);
        }
    }

    /**
     * 查询符合条件的记录。
     */
    public QuantPaperAccount find(Long credentialId) {
        return accountMapper.selectOne(new LambdaQueryWrapper<QuantPaperAccount>().eq(QuantPaperAccount::getCredentialId, credentialId));
    }

    /**
     * 查询 PAPER 账户可用余额。
     */
    public BigDecimal availableBalance(Long credentialId) {
        QuantPaperAccount account = ensure(credentialId);
        return account.getAvailableBalance() == null ? BigDecimal.ZERO : account.getAvailableBalance();
    }

    /**
     * 在 PAPER 开仓前预留保证金。
     */
    @Transactional
    public void reserveMargin(Long credentialId, BigDecimal margin) {
        if (margin == null || margin.signum() <= 0) {
            throw new IllegalArgumentException("PAPER 保证金必须大于零");
        }
        ensure(credentialId);
        QuantPaperAccount account = atomicMapper.lockAccount(credentialId);
        if (account == null) {
            throw new IllegalStateException("PAPER 账户不存在");
        }
        if (account.getAvailableBalance().compareTo(margin) < 0) {
            throw new IllegalStateException("PAPER 可用余额不足");
        }
        if (atomicMapper.reserveMargin(account.getId(), margin) != 1) {
            throw new IllegalStateException("PAPER 可用余额不足或账户状态已变化");
        }
    }

    /**
     * 对尚未形成持仓且已被业务执行流程明确确认失败的 PAPER 保证金做原子退款。
     * LIVE/TESTNET 订单不得调用此方法；仅当订单明确未发送时由策略协调层调用。
     */
    @Transactional
    public boolean refundFailedOpenMargin(Long credentialId, String idempotencyKey, BigDecimal margin) {
        QuantExecutionRecord record = lockExecution(credentialId, idempotencyKey);
        if (!"FAILED".equalsIgnoreCase(record.getExecutionStatus()) || Boolean.TRUE.equals(record.getPaperSettled())) {
            return false;
        }
        BigDecimal refund = margin == null || margin.signum() <= 0 ? BigDecimal.ZERO : margin;
        if (refund.signum() > 0) {
            ensure(credentialId);
            QuantPaperAccount account = atomicMapper.lockAccount(credentialId);
            if (account == null || atomicMapper.refundMargin(account.getId(), refund) != 1) {
                throw new IllegalStateException("PAPER 预留保证金退款失败");
            }
        }
        record.setPaperSettled(true);
        record.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        if (executionRecordMapper.updateById(record) != 1) {
            throw new IllegalStateException("PAPER 失败退款状态持久化失败");
        }
        return true;
    }

    /**
     * 处理 PAPER 开仓失败并回滚预留保证金。
     */
    @Transactional
    public boolean failPendingOpen(Long credentialId, String idempotencyKey, BigDecimal reservedMargin, String message) {
        QuantExecutionRecord record = lockExecution(credentialId, idempotencyKey);
        if (!"PENDING".equalsIgnoreCase(record.getExecutionStatus())) {
            return false;
        }
        ensure(credentialId);
        QuantPaperAccount account = atomicMapper.lockAccount(credentialId);
        if (account == null) {
            throw new IllegalStateException("PAPER 账户不存在");
        }
        BigDecimal refund = reservedMargin == null || reservedMargin.signum() <= 0 ? BigDecimal.ZERO : reservedMargin;
        if (refund.signum() > 0) {
            if (atomicMapper.refundMargin(account.getId(), refund) != 1) {
                throw new IllegalStateException("PAPER 保证金退款失败");
            }
        }
        record.setRecoveryAttempts((record.getRecoveryAttempts() == null ? 0 : record.getRecoveryAttempts()) + 1);
        record.setLastRecoveryAt(LocalDateTime.now(ZoneOffset.UTC));
        record.setExecutionStatus("FAILED");
        record.setPaperSettled(true);
        record.setErrorMessage(message == null ? "PAPER 执行未确认" : message);
        record.setUpdatedAt(record.getLastRecoveryAt());
        if (executionRecordMapper.updateById(record) != 1) {
            throw new IllegalStateException("PAPER 开仓失败状态持久化失败");
        }
        return true;
    }

    /**
     * 记录 PAPER 开仓成交和持仓。
     */
    @Transactional
    public QuantPosition recordOpenFill(Long credentialId, String idempotencyKey, String symbol, String direction, BigDecimal quantity, BigDecimal entryPrice, int leverage) {
        return recordOpenFill(credentialId, idempotencyKey, symbol, direction, quantity, entryPrice, leverage, null);
    }

    @Transactional
    public QuantPosition recordOpenFill(Long credentialId, String idempotencyKey, String symbol, String direction,
                                        BigDecimal quantity, BigDecimal entryPrice, int leverage,
                                        PaperTradeNotificationContext notificationContext) {
        QuantExecutionRecord record = lockExecution(credentialId, idempotencyKey);
        if ("FAILED".equalsIgnoreCase(record.getExecutionStatus())) {
            throw new IllegalStateException("PAPER 开仓执行已失败，禁止创建成交持仓");
        }
        if (!"CONFIRMED".equalsIgnoreCase(record.getExecutionStatus())) {
            throw new IllegalStateException("PAPER 开仓执行尚未确认，禁止结算成交");
        }
        // 重放相同成交事件时只返回既有结果，不重复生成持仓或扣减保证金。
        if (Boolean.TRUE.equals(record.getPaperSettled())) {
            QuantPosition position = positionMapper.selectOne(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credentialId).eq(QuantPosition::getSymbol, symbol).eq(QuantPosition::getPositionSide, direction));
            recordOpenNotification(record, idempotencyKey, notificationContext);
            return position;
        }
        QuantPosition position = positionMapper.selectOne(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credentialId).eq(QuantPosition::getSymbol,
            symbol).eq(QuantPosition::getPositionSide, direction));
        BigDecimal margin = entryPrice.multiply(quantity).divide(BigDecimal.valueOf(Math.max(1, leverage)), 16, RoundingMode.HALF_UP);
        if (position == null) {
            position = new QuantPosition();
            position.setCredentialId(credentialId);
            position.setSymbol(symbol);
            position.setPositionSide(direction);
            position.setQuantity(quantity);
            position.setEntryPrice(entryPrice);
            position.setMarkPrice(entryPrice);
            position.setMargin(margin);
            position.setLeverage(leverage);
            position.setUnrealizedPnl(BigDecimal.ZERO);
            position.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            positionMapper.insert(position);
        }
        LocalDateTime settledAt = LocalDateTime.now(ZoneOffset.UTC);
        record.setPositionId(position.getId());
        record.setPaperOpenQuantity(quantity);
        record.setPaperOpenPrice(entryPrice);
        record.setPaperOpenDirection(direction);
        record.setPaperOpenLeverage(Math.max(1, leverage));
        record.setPaperOpenTime(settledAt);
        record.setPaperSettled(true);
        record.setExecutionStatus("CONFIRMED");
        record.setExchangeOrderStatus("FILLED");
        record.setUpdatedAt(settledAt);
        if (executionRecordMapper.updateById(record) != 1) {
            throw new IllegalStateException("PAPER 开仓事实持久化失败");
        }
        recordOpenNotification(record, idempotencyKey, notificationContext);
        return position;
    }

    /**
     * 结算 PAPER 平仓并返回结算结果。
     */
    @Transactional
    public PaperCloseSettlement settlePaperExecution(Long credentialId, String idempotencyKey, Long positionId, BigDecimal quantity, BigDecimal fillPrice) {
        return settlePaperExecution(credentialId, idempotencyKey, positionId, quantity, fillPrice, null);
    }

    @Transactional
    public PaperCloseSettlement settlePaperExecution(Long credentialId, String idempotencyKey, Long positionId,
                                                       BigDecimal quantity, BigDecimal fillPrice,
                                                       PaperTradeNotificationContext notificationContext) {
        QuantExecutionRecord record = lockExecution(credentialId, idempotencyKey);
        if (!"CLOSE".equalsIgnoreCase(record.getOperationType())) {
            throw new IllegalStateException("PAPER 平仓结算的执行记录类型必须为 CLOSE");
        }
        if ("FAILED".equalsIgnoreCase(record.getExecutionStatus())) {
            throw new IllegalStateException("PAPER 平仓执行已失败，禁止结算平仓");
        }
        if (positionId == null || quantity == null || quantity.signum() <= 0
            || record.getTargetQuantity() == null || record.getTargetQuantity().compareTo(quantity) != 0
            || record.getPositionId() != null && !record.getPositionId().equals(positionId)
            || record.getPositionId() == null && record.getStrategyInstanceId() == null) {
            throw new IllegalStateException("PAPER 平仓请求与持久化持仓上下文不匹配，禁止结算");
        }
        if (!"CONFIRMED".equalsIgnoreCase(record.getExecutionStatus())) {
            throw new IllegalStateException("PAPER 平仓执行尚未确认，禁止结算平仓");
        }
        // 成交价格必须来自执行确认时的持久化事实，调用方不得用后续行情覆盖。
        if (!Boolean.TRUE.equals(record.getPaperSettled())) {
            BigDecimal confirmedPrice = record.getPaperClosePrice();
            if (confirmedPrice == null || confirmedPrice.signum() <= 0
                || fillPrice == null || confirmedPrice.compareTo(fillPrice) != 0) {
                throw new IllegalStateException("PAPER 平仓结算价格与已确认成交事实不一致");
            }
            fillPrice = confirmedPrice;
        }
        // 幂等重放必须返回首次结算的原始事实，不能用当前行情或剩余持仓重新估算。
        if (Boolean.TRUE.equals(record.getPaperSettled())) {
            QuantPosition current = positionId == null ? null : positionMapper.selectById(positionId);
            recordCloseNotification(record, idempotencyKey, notificationContext);
            return new PaperCloseSettlement(current, BigDecimal.ZERO, record.getPaperRealizedPnl(),
                record.getPaperClosedQuantity(), record.getPaperClosePrice(),
                record.getPaperCloseTime() == null ? null : record.getPaperCloseTime().toInstant(ZoneOffset.UTC));
        }
        if (positionId == null || quantity == null || quantity.signum() <= 0 || fillPrice == null || fillPrice.signum() <= 0) {
            throw new IllegalArgumentException("PAPER 平仓参数无效");
        }
        if (atomicMapper.lockPosition(positionId) == null) {
            throw new IllegalStateException("PAPER 持仓不存在");
        }
        QuantPosition position = positionMapper.selectById(positionId);
        if (position == null || position.getQuantity() == null || position.getQuantity().signum() <= 0) {
            throw new IllegalStateException("PAPER 持仓不存在");
        }
        if (quantity.compareTo(position.getQuantity()) > 0) {
            throw new IllegalStateException("PAPER 平仓数量超过当前持仓数量，禁止按较小数量确认成交");
        }
        BigDecimal closeQty = quantity;
        BigDecimal oldUnrealizedPnl = position.getUnrealizedPnl() == null ? BigDecimal.ZERO : position.getUnrealizedPnl();
        BigDecimal delta = fillPrice.subtract(position.getEntryPrice());
        if ("SHORT".equalsIgnoreCase(position.getPositionSide())) {
            delta = delta.negate();
        }
        BigDecimal realized = delta.multiply(closeQty);
        BigDecimal oldQty = position.getQuantity();
        BigDecimal releasedMargin = (position.getMargin() == null ? BigDecimal.ZERO : position.getMargin()).multiply(closeQty).divide(oldQty, 16, RoundingMode.HALF_UP);
        BigDecimal remain = oldQty.subtract(closeQty).max(BigDecimal.ZERO);
        if (properties.getPaper().isEnabled()) {
            ensure(credentialId);
        }
        QuantPaperAccount lockedAccount = atomicMapper.lockAccount(credentialId);
        if (lockedAccount == null) {
            throw new IllegalStateException("PAPER 账户不存在");
        }
        if (remain.signum() == 0) {
            positionMapper.deleteById(positionId);
        } else {
            position.setQuantity(remain);
            position.setMargin((position.getMargin() == null ? BigDecimal.ZERO : position.getMargin()).subtract(releasedMargin).max(BigDecimal.ZERO));
            position.setMarkPrice(fillPrice);
            position.setUnrealizedPnl(BigDecimal.ZERO);
            position.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            if (positionMapper.updateById(position) != 1) {
                throw new IllegalStateException("PAPER 持仓平仓数量更新失败");
            }
        }
        if (atomicMapper.settleClose(lockedAccount.getId(), realized, releasedMargin, oldUnrealizedPnl) != 1) {
            throw new IllegalStateException("PAPER 平仓资金结算失败");
        }
        LocalDateTime settledAt = LocalDateTime.now(ZoneOffset.UTC);
        record.setPaperClosedQuantity(closeQty);
        record.setPaperClosePrice(fillPrice);
        record.setPaperRealizedPnl(realized);
        record.setPaperCloseTime(settledAt);
        record.setPaperSettled(true);
        record.setExecutionStatus("CONFIRMED");
        record.setExchangeOrderStatus("FILLED");
        record.setUpdatedAt(settledAt);
        if (executionRecordMapper.updateById(record) != 1) {
            throw new IllegalStateException("PAPER 平仓事实持久化失败");
        }
        QuantPosition current = remain.signum() == 0 ? null : positionMapper.selectById(positionId);
        recordCloseNotification(record, idempotencyKey, notificationContext);
        return new PaperCloseSettlement(current, releasedMargin, realized, closeQty, fillPrice, settledAt.toInstant(ZoneOffset.UTC));
    }

    private void recordOpenNotification(QuantExecutionRecord record, String idempotencyKey,
                                        PaperTradeNotificationContext context) {
        if (context == null) {
            return;
        }
        if (record.getPaperOpenQuantity() == null || record.getPaperOpenPrice() == null || record.getPaperOpenTime() == null) {
            throw new IllegalStateException("PAPER 开仓通知缺少已持久化的成交事实");
        }
        String quantity = record.getPaperOpenQuantity().toPlainString();
        String price = record.getPaperOpenPrice().toPlainString();
        String leverage = String.valueOf(record.getPaperOpenLeverage());
        String settledAt = record.getPaperOpenTime().toInstant(ZoneOffset.UTC).toString();
        String subject = "量化开仓通知 - " + context.symbol() + " " + context.direction();
        String content = "【PAPER 开仓通知】\n交易对: " + context.symbol() + "\n方向: " + context.direction()
            + "\n开仓数量: " + quantity + "\n开仓价格: " + price + "\n杠杆倍数: " + leverage
            + "\n开仓时间: " + settledAt + "\n持仓 ID: " + record.getPositionId();
        notificationEventRecorder.record(new PaperTradeNotificationSnapshot(
            record.getCredentialId(), "PAPER:OPEN:" + idempotencyKey, "OPEN", "PAPER_SETTLEMENT",
            context.strategyId(), context.strategyInstanceId(), record.getPositionId(), context.positionCycleKey(),
            context.symbol(), context.direction(), context.runMode(), subject, content,
            java.util.Map.of("quantity", quantity, "price", price, "leverage", leverage, "settledAt", settledAt)));
    }

    private void recordCloseNotification(QuantExecutionRecord record, String idempotencyKey,
                                         PaperTradeNotificationContext context) {
        if (context == null) {
            return;
        }
        if (record.getPaperClosedQuantity() == null || record.getPaperClosePrice() == null
            || record.getPaperRealizedPnl() == null) {
            throw new IllegalStateException("PAPER 平仓通知缺少已持久化的成交事实");
        }
        String quantity = record.getPaperClosedQuantity().toPlainString();
        String price = record.getPaperClosePrice().toPlainString();
        String realizedPnl = record.getPaperRealizedPnl().toPlainString();
        String settledAt = record.getPaperCloseTime() == null ? "" : record.getPaperCloseTime().toInstant(ZoneOffset.UTC).toString();
        String subject = "量化平仓通知 - " + context.symbol() + " " + context.direction();
        String content = "【PAPER 平仓通知】\n交易对: " + context.symbol() + "\n方向: " + context.direction()
            + "\n平仓数量: " + quantity + "\n平仓价格: " + price + "\n已实现盈亏: " + realizedPnl
            + "\n平仓时间: " + (settledAt.isEmpty() ? "待核实" : settledAt) + "\n持仓 ID: " + record.getPositionId();
        notificationEventRecorder.record(new PaperTradeNotificationSnapshot(
            record.getCredentialId(), "PAPER:CLOSE:" + idempotencyKey, "CLOSE", "PAPER_SETTLEMENT",
            context.strategyId(), context.strategyInstanceId(), record.getPositionId(), context.positionCycleKey(),
            context.symbol(), context.direction(), context.runMode(), subject, content,
            java.util.Map.of("closedQuantity", quantity, "fillPrice", price, "realizedPnl", realizedPnl, "settledAt", settledAt)));
    }

    /**
     * 根据最新价格刷新 PAPER 未实现盈亏。
     */
    @Transactional
    public void refreshUnrealizedPnl(Long credentialId) {
        ensure(credentialId);
        List<QuantPosition> positions =
            positionMapper.selectList(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credentialId).gt(QuantPosition::getQuantity, BigDecimal.ZERO));
        BigDecimal total = BigDecimal.ZERO;
        for (QuantPosition p : positions) {
            BigDecimal mark = p.getMarkPrice() == null ? p.getEntryPrice() : p.getMarkPrice();
            BigDecimal pnl = mark.subtract(p.getEntryPrice()).multiply(p.getQuantity());
            if ("SHORT".equalsIgnoreCase(p.getPositionSide())) {
                pnl = pnl.negate();
            }
            p.setUnrealizedPnl(pnl);
            p.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            positionMapper.updateById(p);
            total = total.add(pnl);
        }
        if (atomicMapper.updateUnrealized(credentialId, total) != 1) {
            throw new IllegalStateException("PAPER 未实现盈亏更新失败");
        }
    }

    /**
     * 更新 PAPER 持仓标记价格。
     */
    @Transactional
    public void updateMarkPrice(QuantPosition position, BigDecimal markPrice) {
        if (position == null || position.getId() == null || markPrice == null || markPrice.signum() <= 0) {
            return;
        }
        BigDecimal oldPnl = position.getUnrealizedPnl() == null ? BigDecimal.ZERO : position.getUnrealizedPnl();
        BigDecimal pnl = markPrice.subtract(position.getEntryPrice()).multiply(position.getQuantity());
        if ("SHORT".equalsIgnoreCase(position.getPositionSide())) {
            pnl = pnl.negate();
        }
        position.setMarkPrice(markPrice);
        position.setUnrealizedPnl(pnl);
        position.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        positionMapper.updateById(position);
        if (atomicMapper.adjustUnrealized(position.getCredentialId(), pnl, oldPnl) != 1) {
            throw new IllegalStateException("PAPER 标记盈亏更新失败");
        }
    }

    /**
     * 锁定对应执行记录，保证同一幂等键的成交确认和资金结算串行执行。
     * <p>数据库锁与 {@code @Transactional} 必须处于同一事务；调用方须先确认执行模式为 PAPER。
     * 找不到记录时直接失败，避免在资金状态不明时重复结算。
     */
    private QuantExecutionRecord lockExecution(Long credentialId, String idempotencyKey) {
        Long id = atomicMapper.lockExecution(credentialId, idempotencyKey);
        if (id == null) {
            throw new IllegalStateException("PAPER 执行记录不存在: " + idempotencyKey);
        }
        QuantExecutionRecord record = executionRecordMapper.selectById(id);
        if (record == null) {
            throw new IllegalStateException("PAPER 执行记录不存在: " + idempotencyKey);
        }
        return record;
    }

    /**
     * PAPER 平仓结算结果。
     *
     * @param position       结算后的本地持仓
     * @param releasedMargin PAPER 平仓释放的保证金
     * @param realizedPnl    已实现盈亏
     */
    public record PaperCloseSettlement(QuantPosition position, BigDecimal releasedMargin, BigDecimal realizedPnl,
                                       BigDecimal closedQuantity, BigDecimal fillPrice, java.time.Instant settledAt) {
    }
}
