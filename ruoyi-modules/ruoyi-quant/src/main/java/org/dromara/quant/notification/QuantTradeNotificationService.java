package org.dromara.quant.notification;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.extern.slf4j.Slf4j;
import org.dromara.common.core.enums.PushSourceEnum;
import org.dromara.common.core.enums.PushTypeEnum;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.mail.core.MailBuilder;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.StrategyOrderIntentMapper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.notification.domain.QuantNotification;
import org.dromara.quant.notification.mapper.QuantNotificationMapper;
import org.dromara.quant.notification.mapper.QuantTradeNotificationQueryMapper;
import org.dromara.quant.risk.domain.QuantRiskConfig;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.dromara.quant.reconcile.TradingReconciliationService.ManualTradingHistoryRange;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.util.QuantJsonMapper;
import org.dromara.system.api.MessageService;
import org.dromara.system.api.domain.PushPayloadDTO;
import org.springframework.core.task.TaskExecutor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
/**
 * 开仓/平仓统一通知；投递失败进入 Outbox 重试，不回滚已完成的交易事实。
 */
@Slf4j
@Service
public class QuantTradeNotificationService {
    private static final ZoneId NOTIFICATION_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter NOTIFICATION_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String SNAPSHOT_TASK_PREFIX = "SNAPSHOT:";
    private static final Duration CLOSE_SNAPSHOT_RETRY_WINDOW = Duration.ofMinutes(2);
    /**
     * 风险配置 Mapper。
     */
    private final QuantRiskConfigMapper riskConfigMapper;
    /**
     * 通知 Outbox Mapper。
     */
    private final QuantNotificationMapper notificationMapper;
    /**
     * 量化模块配置。
     */
    private final QuantProperties properties;
    private final MessageService messageService;
    private final QuantTradeNotificationQueryMapper tradeNotificationQueryMapper;
    private final ExchangeGateway gateway;
    private final TaskExecutor notificationExecutor;
    @Autowired
    private QuantCredentialMapper credentialMapper;
    @Autowired
    private StrategyOrderIntentMapper strategyOrderIntentMapper;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> blockedNoticeTimes = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<String> activeStreamCloseCaptures = ConcurrentHashMap.newKeySet();

    /**
     * 创建 QuantTradeNotificationService 实例并初始化其依赖。
     */
    public QuantTradeNotificationService(QuantRiskConfigMapper riskConfigMapper, QuantNotificationMapper notificationMapper, QuantProperties properties,
                                         MessageService messageService, QuantTradeNotificationQueryMapper tradeNotificationQueryMapper, ExchangeGateway gateway,
                                         @Qualifier("quantNotificationExecutor") TaskExecutor notificationExecutor) {
        this.riskConfigMapper = riskConfigMapper;
        this.notificationMapper = notificationMapper;
        this.properties = properties;
        this.messageService = messageService;
        this.tradeNotificationQueryMapper = tradeNotificationQueryMapper;
        this.gateway = gateway;
        this.notificationExecutor = notificationExecutor;
    }

    /**
     * 订单与成交历史同步完成后，仅发送系统消息，不触发邮件通知。
     */
    public void notifyOrderTradeSyncResult(QuantCredential credential, String symbol, int symbolCount, int orderCount,
                                           int tradeCount, ManualTradingHistoryRange historyRange) {
        String subject = "订单与成交同步成功";
        String symbolText = symbol == null || symbol.isBlank() ? "全部交易对" : symbol.trim().toUpperCase(java.util.Locale.ROOT);
        String resultText = symbolCount == 0
            ? "未查询到需要同步的历史订单。"
            : "涉及交易对：" + symbolCount + " 个\n"
                + "处理订单数：" + orderCount + " 笔\n"
                + "完整且已核实的成交数：" + tradeCount + " 笔";
        String content = "同步状态：成功\n"
            + "同步范围：" + historyRange.displayText() + "\n"
            + "同步交易对：" + symbolText + "\n"
            + resultText + "\n"
            + "账户模式：" + (credential == null || credential.getRunMode() == null ? "未知" : credential.getRunMode()) + "\n"
            + "完成时间：" + NOTIFICATION_TIME_FORMAT.format(LocalDateTime.now(NOTIFICATION_ZONE));
        enqueueSystemNotification(credential == null ? null : credential.getId(), subject, content);
    }

    /**
     * 同步中断时发送系统消息；按交易对提交的历史数据可能已有部分成功落库。
     */
    public void notifyOrderTradeSyncFailure(QuantCredential credential, String symbol,
                                             ManualTradingHistoryRange historyRange, RuntimeException failure) {
        String subject = "订单与成交同步未完成";
        String symbolText = symbol == null || symbol.isBlank() ? "全部交易对" : symbol.trim().toUpperCase(java.util.Locale.ROOT);
        String reason = failure == null ? "未知异常" : failure.getMessage();
        if (reason == null || reason.isBlank()) {
            reason = failure == null ? "未知异常" : failure.getClass().getSimpleName();
        }
        if (reason.length() > 1000) {
            reason = reason.substring(0, 1000) + "...";
        }
        String content = "同步状态：未完成\n"
            + "同步范围：" + historyRange.displayText() + "\n"
            + "同步交易对：" + symbolText + "\n"
            + "失败原因：" + reason + "\n"
            + "说明：同步按交易对分别提交，失败前已完成的交易对数据可能已经保存；请结合日志核对后重试。\n"
            + "发生时间：" + NOTIFICATION_TIME_FORMAT.format(LocalDateTime.now(NOTIFICATION_ZONE));
        enqueueSystemNotification(credential == null ? null : credential.getId(), subject, content);
    }

    private void enqueueSystemNotification(Long credentialId, String subject, String content) {
        if (credentialId == null) {
            log.warn("订单与成交同步结果系统消息未入队：交易凭证 ID 为空");
            return;
        }
        QuantNotification notification = new QuantNotification();
        notification.setCredentialId(credentialId);
        notification.setChannel("SYSTEM");
        notification.setRecipient("TERMINAL");
        notification.setSubject(subject);
        notification.setContent(content);
        notification.setStatus("PENDING");
        notification.setRetryCount(0);
        notification.setNextRetryAt(LocalDateTime.now());
        notification.setCreatedAt(LocalDateTime.now());
        try {
            if (notificationMapper.insert(notification) != 1) {
                log.error("订单与成交同步结果系统消息入队失败 credentialId={} subject={}", credentialId, subject);
                return;
            }
            if (notification.getId() != null) {
                dispatchNotification(notification.getId());
            }
        } catch (RuntimeException ex) {
            // 通知故障不得覆盖已完成的同步结果或原始同步异常。
            log.error("订单与成交同步结果系统消息入队失败 credentialId={} subject={}", credentialId, subject, ex);
        }
    }

    /**
     * 把 LONG/SHORT 转换为中文方向文本。
     */
    private static String cnDirection(String direction) {
        return "SHORT".equalsIgnoreCase(direction) ? "做空" : "做多";
    }

    /**
     * 安全转换可能为空的通知文本。
     */
    private static String percentage(BigDecimal value) {
        // maximumReturnRate is persisted as a percentage value (for example, 5.86 means 5.86%).
        return value == null ? "待核实" : value.setScale(2, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    private static String returnRatePercentage(BigDecimal ratio) {
        return ratio == null ? "待核实" : percentage(ratio.multiply(BigDecimal.valueOf(100)));
    }

    private static String amount2(BigDecimal value) {
        return value == null ? "待核实" : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String fee4(BigDecimal value) {
        return value == null ? "N/A" : value.setScale(4, RoundingMode.HALF_UP).toPlainString();
    }

    private static String plain(BigDecimal value) {
        return value == null ? "N/A" : value.stripTrailingZeros().toPlainString();
    }

    private static String tradeTime(Instant value) {
        return value == null ? "待核实" : LocalDateTime.ofInstant(value, NOTIFICATION_ZONE).format(NOTIFICATION_TIME_FORMAT);
    }

    /**
     * 开仓时间以该订单最早一笔实际成交为准；订单更新时间不能代替成交时间。
     */
    private Instant resolveOpenFillTime(QuantCredential credential, String symbol, String direction, Long orderId) {
        if (credential == null || orderId == null || symbol == null || direction == null) {
            return null;
        }
        ExchangeGateway.Credential exchangeCredential = new ExchangeGateway.Credential(
            credential.getApiKey(), credential.getSecretKey(), credential.getSignatureType(), credential.getRunMode());
        Instant to = Instant.now().plusSeconds(1);
        Instant from = to.minus(Duration.ofDays(6));
        ExchangeGateway.OrderSnapshot order = gateway.queryOrder(exchangeCredential, symbol, orderId, null);
        if (order == null || !orderId.equals(order.orderId()) || !symbol.equalsIgnoreCase(order.symbol())
            || !"FILLED".equalsIgnoreCase(order.status()) || order.executedQuantity() == null
            || order.executedQuantity().signum() <= 0) {
            return null;
        }
        List<ExchangeGateway.TradeSnapshot> fills = gateway.queryTradesByOrder(
            exchangeCredential, symbol, orderId, new ExchangeGateway.TimeRange(from, to), 1000L);
        if (fills == null || fills.isEmpty() || fills.size() >= 1000) {
            return null;
        }
        String expectedSide = "SHORT".equalsIgnoreCase(direction) ? "SELL" : "BUY";
        BigDecimal filledQuantity = BigDecimal.ZERO;
        Instant firstFillTime = null;
        for (ExchangeGateway.TradeSnapshot fill : fills) {
            if (fill == null || !symbol.equalsIgnoreCase(fill.symbol()) || !orderId.equals(fill.orderId())
                || !expectedSide.equalsIgnoreCase(fill.side()) || fill.quantity() == null || fill.quantity().signum() <= 0
                || fill.time() == null || fill.positionSide() != null && !fill.positionSide().isBlank()
                    && !"BOTH".equalsIgnoreCase(fill.positionSide()) && !direction.equalsIgnoreCase(fill.positionSide())) {
                return null;
            }
            filledQuantity = filledQuantity.add(fill.quantity());
            firstFillTime = firstFillTime == null || fill.time().isBefore(firstFillTime) ? fill.time() : firstFillTime;
        }
        return filledQuantity.compareTo(order.executedQuantity()) == 0 ? firstFillTime : null;
    }

    /**
     * 隔离执行单个后台同步步骤，单项异常不阻断整轮任务。
     */
    private static String safe(String value) {
        return value == null || value.isBlank() ? "N/A" : value;
    }

    /**
     * 日志线程调用；与交易风险消息分开，发布到顶部工作分类。
     */
    public void notifyDecisionLogLoss(long count) {
        List<Long> admins = tradeNotificationQueryMapper.selectActiveAdminUserIds();
        if (!admins.isEmpty()) {
            messageService.publishMessage(admins, PushPayloadDTO.of(PushTypeEnum.MESSAGE, PushSourceEnum.WORKFLOW, "开平仓日志写入故障，累计丢失 " + count + " 条，请检查日志队列和数据库。", null, "/trade" +
                "/trade-decision-log"));
        }
    }

    /**
     * 把实盘闸门拒绝原因推送到管理员的顶部工作消息。
     */
    public void notifyLiveBlocked(QuantCredential credential, String symbol, String reason) {
        long now = System.currentTimeMillis();
        String noticeKey = (credential == null ? "unknown" : credential.getId()) + ":" + symbol + ":" + reason;
        var publish = new java.util.concurrent.atomic.AtomicBoolean();
        blockedNoticeTimes.compute(noticeKey, (key, previous) -> {
            if (previous == null || now - previous >= 60_000L) {
                publish.set(true);
                return now;
            }
            return previous;
        });
        if (!publish.get()) {
            return;
        }
        if (blockedNoticeTimes.size() > 1024) {
            blockedNoticeTimes.entrySet().removeIf(entry -> now - entry.getValue() > 60_000L);
        }
        String content =
            "实盘开仓已阻止\n账户: " + safe(credential == null ? null : credential.getAccountName()) + "\n交易对: " + safe(symbol) + "\n原因: " + safe(reason) + "\n时间: " + LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
        try {
            List<Long> adminIds = tradeNotificationQueryMapper.selectActiveAdminUserIds();
            if (!adminIds.isEmpty()) {
                messageService.publishMessage(adminIds, PushPayloadDTO.of(PushTypeEnum.MESSAGE, PushSourceEnum.WORKFLOW, content, null, "/quant/terminal/index"));
            }
            log.warn("实盘开仓已阻止信息：{}", content);
        } catch (RuntimeException ex) {
            log.error("实盘闸门原因推送管理员消息失败 symbol={}", symbol, ex);
        }
    }

    /**
     * 发布开仓站内消息并持久化待发送邮件，由后台 Outbox 任务投递。
     */
    public void notifyOpen(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal quantity, BigDecimal price, int leverage,
                           BigDecimal openRatio, String reason) {
        notifyOpen(strategy, credential, symbol, direction, quantity, price, leverage, openRatio, null, reason);
    }

    public void notifyOpen(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal quantity, BigDecimal price, int leverage,
                           BigDecimal openRatio, Instant openTime, String reason) {
        notifyOpen(strategy, credential, symbol, direction, quantity, price, leverage, openRatio, openTime, null, reason);
    }

    public void notifyOpen(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal quantity, BigDecimal price, int leverage,
                           BigDecimal openRatio, Instant openTime, Long orderId, String reason) {
        if (orderId != null) {
            enqueuePendingOpenFact(strategy, credential, symbol, direction, quantity, price, leverage, openRatio, orderId, reason);
            return;
        }
        sendOpenNotification(strategy, credential, symbol, direction, quantity, price, leverage, openRatio, openTime, reason, null);
    }

    /**
     * PAPER 开仓通知以执行幂等键持久化；通知任务可在进程重启后从执行账本补建。
     */
    public void notifyPaperOpen(QuantStrategy strategy, QuantCredential credential, String symbol, String direction,
                                BigDecimal quantity, BigDecimal price, int leverage, BigDecimal openRatio,
                                Instant openTime, String executionKey, String reason) {
        enqueuePaperOpenFact(strategy, credential, symbol, direction, quantity, price, leverage, openRatio,
            openTime, executionKey, reason);
    }

    private void enqueuePaperOpenFact(QuantStrategy strategy, QuantCredential credential, String symbol, String direction,
                                      BigDecimal quantity, BigDecimal price, int leverage, BigDecimal openRatio,
                                      Instant openTime, String executionKey, String reason) {
        if (credential == null || credential.getId() == null || executionKey == null || executionKey.isBlank()
            || symbol == null || direction == null || quantity == null || quantity.signum() <= 0
            || price == null || price.signum() <= 0 || leverage <= 0) {
            log.error("PAPER 开仓通知缺少可核验的执行身份或成交数据 credentialId={} symbol={}",
                credential == null ? null : credential.getId(), symbol);
            return;
        }
        String taskKey = "PAPER_OPEN:" + executionKey;
        try {
            QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getCredentialId, credential.getId())
                .eq(QuantNotification::getChannel, "FACT_PENDING")
                .eq(QuantNotification::getRecipient, taskKey).last("LIMIT 1"));
            if (existing != null) {
                return;
            }
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("taskType", "PAPER_OPEN");
            task.put("executionKey", executionKey);
            task.put("credentialId", String.valueOf(credential.getId()));
            task.put("strategyName", strategy == null ? null : strategy.getStrategyName());
            task.put("symbol", symbol);
            task.put("direction", direction);
            task.put("quantity", quantity.toPlainString());
            task.put("price", price.toPlainString());
            task.put("leverage", leverage);
            task.put("openRatio", openRatio == null ? null : openRatio.toPlainString());
            task.put("openTime", openTime == null ? null : openTime.toString());
            task.put("reason", reason);
            QuantNotification pending = new QuantNotification();
            pending.setCredentialId(credential.getId());
            pending.setChannel("FACT_PENDING");
            pending.setRecipient(taskKey);
            pending.setDedupKey(factDedupKey(credential.getId(), "PAPER_OPEN:" + executionKey));
            pending.setSubject("PAPER 开仓通知待发送");
            pending.setContent(QuantJsonMapper.writeMap(task));
            pending.setStatus("PENDING");
            pending.setRetryCount(0);
            pending.setNextRetryAt(LocalDateTime.now());
            pending.setCreatedAt(LocalDateTime.now());
            notificationMapper.insert(pending);
        } catch (Exception ex) {
            QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getCredentialId, credential.getId())
                .eq(QuantNotification::getChannel, "FACT_PENDING")
                .eq(QuantNotification::getRecipient, taskKey).last("LIMIT 1"));
            if (existing == null) {
                log.error("PAPER 开仓通知持久化失败 credentialId={} symbol={} executionKey={}",
                    credential.getId(), symbol, executionKey, ex);
            }
        }
    }

    /**
     * 执行记录已完成 PAPER 持仓结算，但进程可能在通知入队前退出；根据订单账本补建通知任务。
     */
    @Scheduled(fixedDelay = 30000L, initialDelay = 30000L)
    public void recoverMissingPaperOpenNotifications() {
        List<Map<String, Object>> candidates = tradeNotificationQueryMapper.selectPaperOpenNotificationCandidates(100);
        for (Map<String, Object> candidate : candidates) {
            try {
                Long credentialId = Long.valueOf(String.valueOf(candidate.get("credentialId")));
                QuantCredential credential = credentialMapper.selectById(credentialId);
                if (credential == null) {
                    continue;
                }
                QuantStrategy strategy = new QuantStrategy();
                strategy.setStrategyName(String.valueOf(candidate.get("strategyName")));
                String direction = String.valueOf(candidate.get("direction"));
                String openTimeValue = String.valueOf(candidate.get("openTime"));
                Instant openTime = LocalDateTime.parse(openTimeValue).toInstant(ZoneOffset.UTC);
                enqueuePaperOpenFact(strategy, credential, String.valueOf(candidate.get("symbol")), direction,
                    decimal(candidate.get("quantity")), decimal(candidate.get("price")),
                    Integer.parseInt(String.valueOf(candidate.get("leverage"))), decimal(candidate.get("openRatio")),
                    openTime, String.valueOf(candidate.get("idempotencyKey")), "PAPER 开仓成交");
            } catch (RuntimeException ex) {
                log.error("PAPER 开仓通知恢复失败，保留执行账本等待下轮补偿 executionKey={}",
                    candidate.get("idempotencyKey"), ex);
            }
        }
    }

    private boolean sendOpenNotification(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal quantity,
                                         BigDecimal price, int leverage, BigDecimal openRatio, Instant openTime,
                                         String reason, String executionKey) {
        String subject = openNotificationSubject(symbol, direction);
        String content = openNotificationContent(strategy, credential, symbol, direction, quantity, price, leverage, openRatio, openTime, reason);
        if (executionKey == null || executionKey.isBlank()) {
            send(credential == null ? null : credential.getId(), subject, content);
            return true;
        }
        if (credential == null || credential.getId() == null) {
            log.error("开仓通知缺少交易凭证，无法建立幂等 Outbox executionKey={}", executionKey);
            return false;
        }
        return enqueueTradeNotificationChannels(credential.getId(),
            "LIVE_OPEN_NOTICE:" + executionKey, subject, content);
    }

    private static String openNotificationSubject(String symbol, String direction) {
        return "量化开仓通知 - " + symbol + " " + cnDirection(direction);
    }

    private static String openNotificationContent(QuantStrategy strategy, QuantCredential credential, String symbol, String direction,
                                                  BigDecimal quantity, BigDecimal price, int leverage, BigDecimal openRatio,
                                                  Instant openTime, String reason) {
        return "【量化开仓通知】\n" + "策略名称: " + safe(strategy == null ? null : strategy.getStrategyName()) + "\n"
            + "账户: " + safe(credential == null ? null : credential.getAccountName()) + "\n"
            + "交易对: " + symbol + "\n" + "方向: " + cnDirection(direction) + "\n"
            + "开仓数量: " + plain(quantity) + "\n" + "开仓价格: " + plain(price) + "\n"
            + "杠杆倍数: " + leverage + "倍\n" + "开仓比例: " + plain(openRatio) + "\n"
            + "开仓时间: " + tradeTime(openTime) + "\n" + "触发原因: " + safe(reason);
    }

    private void enqueuePaperCloseFact(QuantCredential credential, String symbol, String executionKey,
                                       String subject, String notificationContent) {
        String taskKey = "PAPER_CLOSE:" + executionKey;
        try {
            QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getDedupKey, factDedupKey(credential.getId(), taskKey)).last("LIMIT 1"));
            if (existing != null) {
                return;
            }
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("taskType", "PAPER_CLOSE");
            task.put("credentialId", String.valueOf(credential.getId()));
            task.put("executionKey", executionKey);
            task.put("notificationSubject", subject);
            task.put("notificationContent", notificationContent);
            QuantNotification pending = new QuantNotification();
            pending.setCredentialId(credential.getId());
            pending.setChannel("FACT_PENDING");
            pending.setRecipient(taskKey);
            pending.setDedupKey(factDedupKey(credential.getId(), taskKey));
            pending.setSubject("PAPER 平仓通知待投递");
            pending.setContent(QuantJsonMapper.writeMap(task));
            pending.setStatus("PENDING");
            pending.setRetryCount(0);
            pending.setNextRetryAt(LocalDateTime.now());
            pending.setCreatedAt(LocalDateTime.now());
            if (notificationMapper.insert(pending) == 1 && pending.getId() != null) {
                dispatchPendingPaperCloseFact(pending.getId());
            } else {
                log.error("PAPER 平仓通知事实入队失败 credentialId={} symbol={} executionKey={}",
                    credential.getId(), symbol, executionKey);
            }
        } catch (RuntimeException ex) {
            QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getDedupKey, factDedupKey(credential.getId(), taskKey)).last("LIMIT 1"));
            if (existing == null) {
                log.error("PAPER 平仓通知事实入队异常 credentialId={} symbol={} executionKey={}",
                    credential.getId(), symbol, executionKey, ex);
            }
        }
    }

    private boolean sendPaperCloseNotificationOnce(Long credentialId, String executionKey,
                                                    String subject, String content) {
        return enqueueTradeNotificationChannels(credentialId,
            "PAPER_CLOSE_NOTICE:" + executionKey, subject, content);
    }

    private boolean sendPaperOpenNotificationOnce(QuantStrategy strategy, QuantCredential credential, String symbol, String direction,
                                                  BigDecimal quantity, BigDecimal price, int leverage, BigDecimal openRatio,
                                                  Instant openTime, String reason, String executionKey) {
        String subject = openNotificationSubject(symbol, direction);
        String content = openNotificationContent(strategy, credential, symbol, direction, quantity, price, leverage, openRatio, openTime, reason);
        return enqueueTradeNotificationChannels(credential.getId(),
            "PAPER_OPEN_NOTICE:" + executionKey, subject, content);
    }

    private boolean enqueueNotificationOnce(Long credentialId, String channel, String recipient, String subject,
                                            String content, String dedupKey) {
        try {
            QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getDedupKey, dedupKey).last("LIMIT 1"));
            if (existing != null) {
                return true;
            }
            QuantNotification notification = new QuantNotification();
            notification.setCredentialId(credentialId);
            notification.setChannel(channel);
            notification.setRecipient(recipient);
            notification.setDedupKey(dedupKey);
            notification.setSubject(subject);
            notification.setContent(content);
            notification.setStatus("PENDING");
            notification.setRetryCount(0);
            notification.setNextRetryAt(LocalDateTime.now());
            notification.setCreatedAt(LocalDateTime.now());
            if (notificationMapper.insert(notification) == 1) {
                if (notification.getId() != null) {
                    dispatchNotification(notification.getId());
                }
                return true;
            }
            return false;
        } catch (RuntimeException ex) {
            QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getDedupKey, dedupKey).last("LIMIT 1"));
            if (existing != null) {
                return true;
            }
            log.error("幂等通知 Outbox 入队失败 credentialId={} channel={} dedupKey={}", credentialId, channel, dedupKey, ex);
            return false;
        }
    }

    /**
     * 开仓、平仓共用的通知渠道入口；系统消息和邮件分别持久化、独立重试。
     */
    private boolean enqueueTradeNotificationChannels(Long credentialId, String eventIdentity,
                                                      String subject, String content) {
        if (credentialId == null || eventIdentity == null || eventIdentity.isBlank()) {
            return false;
        }
        boolean queued = enqueueNotificationOnce(credentialId, "SYSTEM", "TERMINAL", subject, content,
            factDedupKey(credentialId, eventIdentity + ":SYSTEM"));
        List<String> emailRecipients;
        try {
            emailRecipients = recipients(credentialId);
        } catch (RuntimeException ex) {
            log.error("量化交易通知邮件接收人解析失败 credentialId={} eventIdentity={}",
                credentialId, eventIdentity, ex);
            return false;
        }
        if (emailRecipients.isEmpty()) {
            log.warn("量化交易系统通知已入队，但未配置邮件接收人，保留交易通知事实 credentialId={} eventIdentity={}",
                credentialId, eventIdentity);
            return false;
        }
        for (String email : emailRecipients) {
            queued &= enqueueNotificationOnce(credentialId, "EMAIL", email, subject, content,
                factDedupKey(credentialId, eventIdentity + ":EMAIL:" + email));
        }
        return queued;
    }

    /**
     * 按交易所订单成交明细核算平仓结果；成交事实不完整时不发送估算通知。
     */
    public void notifyCloseByStrategyOrder(QuantStrategy strategy, QuantCredential credential, Long strategyInstanceId, String positionCycleKey,
                                           String symbol, String direction, BigDecimal requestedQuantity, BigDecimal entryPrice, String quoteAsset,
                                           BigDecimal maximumReturnRate, String closeType, String reason) {
        notifyCloseByStrategyOrder(strategy, credential, strategyInstanceId, positionCycleKey, symbol, direction, requestedQuantity,
            entryPrice, quoteAsset, maximumReturnRate, null, closeType, reason);
    }

    public void notifyCloseByStrategyOrder(QuantStrategy strategy, QuantCredential credential, Long strategyInstanceId, String positionCycleKey,
                                           String symbol, String direction, BigDecimal requestedQuantity, BigDecimal entryPrice, String quoteAsset,
                                           BigDecimal maximumReturnRate, BigDecimal triggerReturnRate, String closeType, String reason) {
        notifyCloseByStrategyOrder(strategy, credential, strategyInstanceId, positionCycleKey, symbol, direction, requestedQuantity,
            entryPrice, quoteAsset, maximumReturnRate, null, triggerReturnRate, closeType, reason);
    }

    public void notifyCloseByStrategyOrder(QuantStrategy strategy, QuantCredential credential, Long strategyInstanceId, String positionCycleKey,
                                           String symbol, String direction, BigDecimal requestedQuantity, BigDecimal entryPrice, String quoteAsset,
                                           BigDecimal maximumReturnRate, Instant openTime, BigDecimal triggerReturnRate, String closeType, String reason) {
        Long orderId = resolveStrategyCloseOrderId(credential == null ? null : credential.getId(), strategyInstanceId,
            positionCycleKey, symbol, direction, requestedQuantity);
        if (orderId != null) {
            notifyCloseByOrder(strategy, credential, symbol, direction, requestedQuantity, entryPrice, orderId, quoteAsset,
                maximumReturnRate, openTime, triggerReturnRate, closeType, reason);
            return;
        }
        enqueuePendingCloseFact(strategy, credential, symbol, direction, requestedQuantity, entryPrice, null, strategyInstanceId,
            positionCycleKey, quoteAsset, maximumReturnRate, openTime, triggerReturnRate, closeType, reason);
    }

    private Long resolveStrategyCloseOrderId(Long credentialId, Long strategyInstanceId, String positionCycleKey,
                                             String symbol, String direction, BigDecimal quantity) {
        if (strategyOrderIntentMapper == null || credentialId == null || strategyInstanceId == null
            || positionCycleKey == null || positionCycleKey.isBlank() || symbol == null || direction == null
            || quantity == null || quantity.signum() <= 0) {
            return null;
        }
        String closeSide = "SHORT".equalsIgnoreCase(direction) ? "BUY" : "SELL";
        List<Long> matches = strategyOrderIntentMapper.findCloseOrderIdsByCycle(
            credentialId, symbol, strategyInstanceId, positionCycleKey, direction, closeSide, quantity);
        return matches != null && matches.size() == 1 ? matches.getFirst() : null;
    }

    public void notifyCloseByOrder(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal requestedQuantity,
                                  BigDecimal entryPrice, Long orderId, String quoteAsset, String closeType, String reason) {
        notifyCloseByOrder(strategy, credential, symbol, direction, requestedQuantity, entryPrice, orderId, quoteAsset, null, null, closeType, reason);
    }

    public void notifyCloseByOrder(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal requestedQuantity,
                                  BigDecimal entryPrice, Long orderId, String quoteAsset, BigDecimal maximumReturnRate, String closeType, String reason) {
        notifyCloseByOrder(strategy, credential, symbol, direction, requestedQuantity, entryPrice, orderId, quoteAsset,
            maximumReturnRate, null, closeType, reason);
    }

    public void notifyCloseByOrder(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal requestedQuantity,
                                  BigDecimal entryPrice, Long orderId, String quoteAsset, BigDecimal maximumReturnRate,
                                  BigDecimal triggerReturnRate, String closeType, String reason) {
        notifyCloseByOrder(strategy, credential, symbol, direction, requestedQuantity, entryPrice, orderId, quoteAsset,
            maximumReturnRate, null, triggerReturnRate, closeType, reason);
    }

    public void notifyCloseByOrder(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal requestedQuantity,
                                  BigDecimal entryPrice, Long orderId, String quoteAsset, BigDecimal maximumReturnRate, Instant openTime,
                                  BigDecimal triggerReturnRate, String closeType, String reason) {
        if (credential == null || orderId == null || entryPrice == null || entryPrice.signum() <= 0) {
            log.warn("平仓成交通知暂缓：缺少账户、订单或开仓价 credentialId={} symbol={} orderId={}",
                credential == null ? null : credential.getId(), symbol, orderId);
            return;
        }
        QuantNotification pendingTask = enqueuePendingCloseFact(strategy, credential, symbol, direction, requestedQuantity, entryPrice,
            orderId, null, null, quoteAsset, maximumReturnRate, openTime, triggerReturnRate, closeType, reason);
        if (pendingTask == null) {
            log.error("平仓通知待核验任务未能持久化，跳过即时核验以避免产生不可恢复的通知事实 credentialId={} symbol={} orderId={}",
                credential.getId(), symbol, orderId);
            return;
        }
        String ownerToken = UUID.randomUUID().toString();
        LocalDateTime leaseUntil = LocalDateTime.now().plusMinutes(2);
        try {
            if (pendingTask.getId() == null
                || notificationMapper.claim(pendingTask.getId(), ownerToken, leaseUntil) != 1) {
                return;
            }
        } catch (RuntimeException ex) {
            log.warn("平仓通知待核验任务抢占失败，等待后台补偿 credentialId={} symbol={} orderId={}",
                credential.getId(), symbol, orderId, ex);
            return;
        }
        pendingTask.setStatus("SENDING");
        pendingTask.setOwnerToken(ownerToken);
        pendingTask.setLeaseUntil(leaseUntil);
        try {
            if (tryNotifyCloseByOrder(strategy, credential, symbol, direction, requestedQuantity, entryPrice, orderId, quoteAsset,
                maximumReturnRate, openTime, triggerReturnRate, closeType, reason)) {
                pendingTask.setStatus("SENT");
                pendingTask.setSentAt(LocalDateTime.now());
                pendingTask.setNextRetryAt(null);
                pendingTask.setLastError(null);
            } else {
                retryCloseFactTask(pendingTask, "平仓成交事实暂未完整确认");
                log.warn("平仓成交事实暂未完整确认，保留后台补偿任务 credentialId={} symbol={} orderId={}",
                    credential.getId(), symbol, orderId);
            }
        } catch (RuntimeException ex) {
            retryCloseFactTask(pendingTask, "平仓成交事实核验失败：" + ex.getMessage());
            log.warn("平仓成交事实核验失败，保留后台补偿任务 credentialId={} symbol={} orderId={}",
                credential.getId(), symbol, orderId, ex);
        } finally {
            pendingTask.setOwnerToken(null);
            pendingTask.setLeaseUntil(null);
            try {
                updateFactPendingTask(pendingTask);
            } catch (RuntimeException ex) {
                // 任务租约会在超时后自动释放，通知失败不能影响已确认的平仓事实。
                log.error("平仓通知待核验任务状态更新失败，等待租约超时恢复 credentialId={} symbol={} orderId={}",
                    credential.getId(), symbol, orderId, ex);
            }
        }
    }

    private boolean tryNotifyCloseByOrder(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal requestedQuantity,
                                          BigDecimal entryPrice, Long orderId, String quoteAsset, BigDecimal maximumReturnRate, Instant openTime,
                                          BigDecimal triggerReturnRate, String closeType, String reason) {
        if (credential == null || orderId == null || entryPrice == null || entryPrice.signum() <= 0 || requestedQuantity == null
            || requestedQuantity.signum() <= 0) {
            return false;
        }
        Instant to = Instant.now().plusSeconds(1);
        Instant from = to.minus(Duration.ofDays(6));
        ExchangeGateway.Credential exchangeCredential = new ExchangeGateway.Credential(
            credential.getApiKey(), credential.getSecretKey(), credential.getSignatureType(), credential.getRunMode());
        ExchangeGateway.OrderSnapshot order = gateway.queryOrder(exchangeCredential, symbol, orderId, null);
        if (order == null || !orderId.equals(order.orderId()) || !symbol.equalsIgnoreCase(order.symbol())
            || !java.util.Set.of("FILLED", "CANCELED", "EXPIRED", "REJECTED").contains(order.status() == null ? "" : order.status().toUpperCase(java.util.Locale.ROOT))
            || order.executedQuantity() == null || order.executedQuantity().signum() <= 0
            || order.executedQuantity().compareTo(requestedQuantity) > 0) {
            log.warn("平仓订单尚未确认终态成交，等待补偿 credentialId={} symbol={} orderId={} status={} executedQuantity={}",
                credential.getId(), symbol, orderId, order == null ? null : order.status(), order == null ? null : order.executedQuantity());
            return false;
        }
        List<ExchangeGateway.TradeSnapshot> fills = gateway.queryTradesByOrder(
            exchangeCredential, symbol, orderId, new ExchangeGateway.TimeRange(from, to), 1000L);
        if (fills == null || fills.isEmpty() || fills.size() >= 1000) {
            log.warn("平仓成交明细未完整确认，等待补偿 credentialId={} symbol={} orderId={} fillCount={}",
                credential.getId(), symbol, orderId, fills == null ? null : fills.size());
            return false;
        }
        BigDecimal filledQuantity = BigDecimal.ZERO;
        BigDecimal quoteAmount = BigDecimal.ZERO;
        BigDecimal realizedPnl = BigDecimal.ZERO;
        Instant closeTime = null;
        java.util.Map<String, BigDecimal> commissions = new java.util.TreeMap<>();
        boolean commissionComplete = true;
        for (ExchangeGateway.TradeSnapshot fill : fills) {
            if (fill == null || !symbol.equalsIgnoreCase(fill.symbol()) || !orderId.equals(fill.orderId())
                || fill.quantity() == null || fill.quantity().signum() <= 0 || fill.price() == null || fill.price().signum() <= 0
                || fill.realizedPnl() == null || fill.time() == null) {
                log.warn("平仓成交明细字段不完整，等待补偿 credentialId={} symbol={} orderId={}",
                    credential.getId(), symbol, orderId);
                return false;
            }
            filledQuantity = filledQuantity.add(fill.quantity());
            quoteAmount = quoteAmount.add(fill.quantity().multiply(fill.price()));
            realizedPnl = realizedPnl.add(fill.realizedPnl());
            closeTime = closeTime == null || fill.time().isAfter(closeTime) ? fill.time() : closeTime;
            if (fill.commission() == null || fill.commissionAsset() == null || fill.commissionAsset().isBlank()) {
                commissionComplete = false;
            } else {
                commissions.merge(fill.commissionAsset(), fill.commission(), BigDecimal::add);
            }
        }
        if (order.executedQuantity().compareTo(filledQuantity) != 0) {
            log.warn("平仓订单累计成交量与成交明细不一致，等待补偿 credentialId={} symbol={} orderId={} orderExecuted={} tradeExecuted={}",
                credential.getId(), symbol, orderId, order.executedQuantity(), filledQuantity);
            return false;
        }
        BigDecimal averageClosePrice = quoteAmount.divide(filledQuantity, 18, RoundingMode.HALF_UP);
        String feeText = !commissionComplete || commissions.isEmpty() ? "N/A（成交手续费字段不完整）" :
            commissions.entrySet().stream().map(entry -> fee4(entry.getValue()) + " " + entry.getKey()).collect(java.util.stream.Collectors.joining(", "));
        ExchangeGateway.AccountSnapshot account = null;
        if (withinCloseSnapshotWindow(closeTime)) {
            QuantNotification snapshotTask = enqueuePendingCloseSnapshot(credential.getId(), symbol, orderId,
                order.clientOrderId(), closeTime, null, null, null, null);
            String ownerToken = UUID.randomUUID().toString();
            LocalDateTime leaseUntil = LocalDateTime.now().plusSeconds(30);
            boolean snapshotClaimed = snapshotTask != null && snapshotTask.getId() != null
                && notificationMapper.claim(snapshotTask.getId(), ownerToken, leaseUntil) == 1;
            if (snapshotClaimed) {
                snapshotTask.setStatus("SENDING");
                snapshotTask.setOwnerToken(ownerToken);
                snapshotTask.setLeaseUntil(leaseUntil);
            }
            if (snapshotClaimed) {
                Instant restRequestStartedAt = Instant.now();
                try {
                    account = gateway.queryAccountFresh(exchangeCredential);
                    Instant restResponseReceivedAt = Instant.now();
                    boolean persisted = withinCloseSnapshotWindow(closeTime)
                        && persistCloseEquitySnapshot(credential.getId(), symbol, orderId, account,
                            "REST_CLOSE_QUERY", closeTime, null, null, null, restRequestStartedAt, restResponseReceivedAt);
                    if (persisted && hasCompleteCloseEquitySnapshot(credential.getId(), symbol, orderId)) {
                        snapshotTask.setStatus("SENT");
                        snapshotTask.setSentAt(LocalDateTime.now());
                        snapshotTask.setNextRetryAt(null);
                        snapshotTask.setLastError(null);
                    } else {
                        retryCloseFactTask(snapshotTask, "平仓后 REST 资金采样尚未完整");
                    }
                } catch (RuntimeException ex) {
                    retryCloseFactTask(snapshotTask, "平仓后账户资金快照获取或持久化失败: " + ex.getClass().getSimpleName());
                    log.warn("平仓后账户资金快照获取或持久化失败 credentialId={} orderId={}", credential.getId(), orderId, ex);
                } finally {
                    snapshotTask.setOwnerToken(null);
                    snapshotTask.setLeaseUntil(null);
                    try {
                        updateFactPendingTask(snapshotTask);
                    } catch (RuntimeException ex) {
                        log.error("更新平仓账户资金快照任务状态失败 notificationId={}", snapshotTask.getId(), ex);
                    }
                }
            } else {
                if (snapshotTask == null) {
                    log.error("平仓后账户资金快照任务无法持久化 credentialId={} symbol={} orderId={}",
                        credential.getId(), symbol, orderId);
                }
                // 另一个线程可能正在采集或已经完成同一订单的快照。
                // 任务租约只负责避免重复持久化，不应导致本次邮件丢失可即时取得的账户资金。
                try {
                    account = gateway.queryAccountFresh(exchangeCredential);
                } catch (RuntimeException ex) {
                    log.warn("平仓通知并发快照兜底查询失败 credentialId={} symbol={} orderId={}",
                        credential.getId(), symbol, orderId, ex);
                }
            }
        } else {
            log.warn("平仓时间已超出即时账户快照窗口，不使用当前余额冒充平仓时余额 credentialId={} symbol={} orderId={} closeTime={}",
                credential.getId(), symbol, orderId, closeTime);
        }
        String asset = safe(quoteAsset);
        String subject = "量化平仓通知 - " + symbol + " " + cnDirection(direction);
        String content = "【量化平仓通知】\n"
            + "策略名称: " + safe(strategy == null ? null : strategy.getStrategyName()) + "\n"
            + "账户: " + safe(credential.getAccountName()) + "\n"
            + "交易对: " + symbol + "\n"
            + "方向: " + cnDirection(direction) + "\n"
            + "平仓类型: " + safe(closeType) + "\n"
            + "触发条件: " + safe(reason) + "\n"
            + "平仓订单: " + orderId + "\n"
            + "平仓数量: " + plain(filledQuantity) + "\n"
            + "开仓价格: " + plain(entryPrice) + "\n"
            + "开仓时间: " + tradeTime(openTime) + "\n"
            + "实际平仓均价: " + plain(averageClosePrice) + "\n"
            + "平仓时间: " + tradeTime(closeTime) + "\n"
            + "平仓触发时回报率: " + returnRatePercentage(triggerReturnRate) + "\n"
            + "最大回报率: " + percentage(maximumReturnRate) + "\n"
            + "交易所已实现盈亏（未扣手续费）: " + amount2(realizedPnl) + " " + asset + "\n"
            + "手续费: " + feeText + "\n"
            + "平仓后账户资金\n"
            + "钱包余额: " + (account == null ? "待核实" : amount2(account.walletBalance()) + " " + asset) + "\n"
            + "账户权益: " + (account == null ? "待核实" : amount2(account.marginBalance()) + " " + asset) + "\n"
            + "可用余额: " + (account == null ? "待核实" : amount2(account.availableBalance()) + " " + asset) + "\n"
            + "时间: " + LocalDateTime.now();
        return sendCloseOnce(credential.getId(), orderId, subject, content);
    }

    private static boolean withinCloseSnapshotWindow(Instant closeTime) {
        Instant now = Instant.now();
        return closeTime != null && !closeTime.isAfter(now.plusSeconds(5))
            && !closeTime.isBefore(now.minus(CLOSE_SNAPSHOT_RETRY_WINDOW));
    }

    private boolean persistCloseEquitySnapshot(Long credentialId, String symbol, Long orderId,
                                               ExchangeGateway.AccountSnapshot account, String captureSource,
                                               Instant closeEventTime, Instant accountUpdateTransactionTime,
                                               Instant exchangeEventTime, Instant streamReceivedAt,
                                               Instant restRequestStartedAt, Instant restResponseReceivedAt) {
        if (account == null || (account.marginBalance() == null && account.walletBalance() == null)
            || restRequestStartedAt == null || restResponseReceivedAt == null) {
            return false;
        }
        LocalDateTime closeTime = closeEventTime == null ? null : LocalDateTime.ofInstant(closeEventTime, ZoneOffset.UTC);
        LocalDateTime accountTransactionTime = accountUpdateTransactionTime == null ? null
            : LocalDateTime.ofInstant(accountUpdateTransactionTime, ZoneOffset.UTC);
        LocalDateTime exchangeTime = exchangeEventTime == null ? null : LocalDateTime.ofInstant(exchangeEventTime, ZoneOffset.UTC);
        LocalDateTime receivedTime = streamReceivedAt == null ? null : LocalDateTime.ofInstant(streamReceivedAt, ZoneOffset.UTC);
        LocalDateTime restRequestTime = LocalDateTime.ofInstant(restRequestStartedAt, ZoneOffset.UTC);
        LocalDateTime restResponseTime = LocalDateTime.ofInstant(restResponseReceivedAt, ZoneOffset.UTC);
        try {
            int upgraded = tradeNotificationQueryMapper.updateIncompleteCloseEquity(
                credentialId, symbol, orderId, account.marginBalance(), account.walletBalance(),
                account.unrealizedPnl(), captureSource, closeTime, accountTransactionTime,
                exchangeTime, receivedTime, restRequestTime, restResponseTime);
            if (upgraded == 1) {
                return true;
            }
            tradeNotificationQueryMapper.insertCloseEquityIfAbsent(
                credentialId, symbol, orderId, account.marginBalance(), account.walletBalance(),
                account.unrealizedPnl(), captureSource, closeTime, accountTransactionTime,
                exchangeTime, receivedTime, restRequestTime, restResponseTime);
            return true;
        } catch (RuntimeException ex) {
            log.warn("平仓账户资金快照持久化失败 credentialId={} symbol={} orderId={}",
                credentialId, symbol, orderId, ex);
            return false;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * 仅凭已终态且有实际成交量的订单事件建立待采集任务。
     * ACCOUNT_UPDATE 是稀疏增量，不直接还原整账户权益；订单确认后通过 REST 获取完整账户总览。
     * 事件先持久化为快照任务，再立即 REST 采样，进程重启后仍可在有效窗口内重试。
     */
    public void captureCloseSnapshotFromUserDataEvent(Long credentialId, ExchangeGateway.Credential credential,
                                                       ExchangeGateway.UserDataEvent event) {
        if (credentialId == null || credential == null || event == null
            || !"ORDER_TRADE_UPDATE".equalsIgnoreCase(event.eventType())
            || event.rawJson() == null || event.rawJson().isBlank()) {
            return;
        }
        Map<String, Object> payload;
        try {
            payload = QuantJsonMapper.readMap(event.rawJson());
        } catch (RuntimeException ex) {
            log.warn("平仓账户快照忽略无法解析的 Binance 用户事件 credentialId={} eventType={}",
                credentialId, event.eventType(), ex);
            return;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        if (!(payload.get("o") instanceof Map<?, ?> order)) {
            return;
        }
        String symbol = Objects.toString(order.get("s"), "").trim().toUpperCase(java.util.Locale.ROOT);
        Long orderId = longValue(order.get("i"));
        String orderStatus = Objects.toString(order.get("X"), "");
        BigDecimal executedQuantity = decimal(order.get("z"));
        Instant closeEventTime = instantMillis(order.get("T"));
        Instant orderTransactionTime = instantMillis(payload.get("T"));
        String positionSide = Objects.toString(order.get("ps"), "").trim().toUpperCase(java.util.Locale.ROOT);
        String side = Objects.toString(order.get("S"), "").trim().toUpperCase(java.util.Locale.ROOT);
        boolean reduceOnly = Boolean.TRUE.equals(order.get("R"))
            || "true".equalsIgnoreCase(Objects.toString(order.get("R"), ""));
        boolean closePosition = Boolean.TRUE.equals(order.get("cp"))
            || "true".equalsIgnoreCase(Objects.toString(order.get("cp"), ""));
        if (!positionSide.isBlank() && !side.isBlank()) {
            boolean closeOrder = switch (positionSide) {
                case "LONG" -> "SELL".equals(side);
                case "SHORT" -> "BUY".equals(side);
                case "BOTH" -> ("BUY".equals(side) || "SELL".equals(side)) && (reduceOnly || closePosition);
                default -> false;
            };
            if (!closeOrder) {
                return;
            }
        }
        if (symbol.isBlank() || orderId == null
            || !java.util.Set.of("FILLED", "CANCELED", "EXPIRED", "EXPIRED_IN_MATCH").contains(orderStatus.toUpperCase(java.util.Locale.ROOT))
            || executedQuantity == null || executedQuantity.signum() <= 0
            || closeEventTime == null || !withinCloseSnapshotWindow(closeEventTime)) {
            return;
        }

        Instant streamReceivedAt = event.receivedAt();
        Instant captureStartedAt = Instant.now();
        long exchangeToReceiveMillis = event.eventTime() == null || streamReceivedAt == null
            ? -1L : Duration.between(event.eventTime(), streamReceivedAt).toMillis();
        long receiveToCaptureMillis = streamReceivedAt == null
            ? -1L : Duration.between(streamReceivedAt, captureStartedAt).toMillis();
        log.info("平仓资金快照事件到达 credentialId={} symbol={} orderId={} exchangeEventTime={} streamReceivedAt={} captureStartedAt={} exchangeToReceiveMs={} receiveToCaptureMs={}",
            credentialId, symbol, orderId, event.eventTime(), streamReceivedAt, captureStartedAt,
            exchangeToReceiveMillis, receiveToCaptureMillis);

        String captureKey = credentialId + ":" + symbol + ":" + orderId;
        if (!activeStreamCloseCaptures.add(captureKey)) {
            return;
        }
        // ACCOUNT_UPDATE 是稀疏增量，不是完整资金快照；交易记录资金值由确认平仓后的 REST 总览提供。
        // ORDER_TRADE_UPDATE 的 E/接收时间不是 ACCOUNT_UPDATE 元数据，不能写入对应字段。
        QuantNotification task = enqueuePendingCloseSnapshot(credentialId, symbol, orderId,
            Objects.toString(order.get("c"), ""), closeEventTime, orderTransactionTime,
            null, null, null);
        if (task == null) {
            activeStreamCloseCaptures.remove(captureKey);
            log.error("平仓账户资金快照无法建立持久化任务 credentialId={} symbol={} orderId={}",
                credentialId, symbol, orderId);
            return;
        }

        dispatchCloseSnapshotCapture(credentialId, credential, symbol, orderId,
            Objects.toString(order.get("c"), ""), closeEventTime, orderTransactionTime, task, captureKey);
    }

    private void dispatchCloseSnapshotCapture(Long credentialId, ExchangeGateway.Credential credential,
                                               String symbol, Long orderId, String clientOrderId,
                                               Instant closeEventTime, Instant orderTransactionTime,
                                               QuantNotification task, String captureKey) {
        Thread.ofVirtual().name("quant-close-equity-stream").start(() -> {
            boolean claimed = false;
            String ownerToken = UUID.randomUUID().toString();
            try {
                LocalDateTime leaseUntil = LocalDateTime.now().plusSeconds(30);
                claimed = task.getId() != null
                    && notificationMapper.claim(task.getId(), ownerToken, leaseUntil) == 1;
                if (!claimed) {
                    return;
                }
                task.setStatus("SENDING");
                task.setOwnerToken(ownerToken);
                task.setLeaseUntil(leaseUntil);
                if (captureCloseEquitySnapshot(credentialId, credential, symbol, orderId,
                    clientOrderId, closeEventTime, orderTransactionTime, null, null, null)) {
                    task.setStatus("SENT");
                    task.setSentAt(LocalDateTime.now());
                    task.setNextRetryAt(null);
                    task.setLastError(null);
                } else {
                    retryCloseFactTask(task, "平仓后 REST 资金采样尚未完整，或平仓订单身份尚未核实");
                }
            } catch (RuntimeException ex) {
                if (claimed) {
                    retryCloseFactTask(task, ex.getClass().getSimpleName() + ": " + ex.getMessage());
                }
                log.warn("平仓后账户资金采样失败 credentialId={} symbol={} orderId={}",
                    credentialId, symbol, orderId, ex);
            } finally {
                if (claimed) {
                    task.setOwnerToken(null);
                    task.setLeaseUntil(null);
                    try {
                        updateFactPendingTask(task);
                    } catch (RuntimeException ex) {
                        log.error("更新平仓账户资金快照任务状态失败 notificationId={}", task.getId(), ex);
                    }
                }
                activeStreamCloseCaptures.remove(captureKey);
            }
        });
    }

    /**
     * 补偿 WebSocket 事件未触发或任务未落库的近期已平仓周期。
     * 只在两分钟即时采样窗口内处理，绝不使用当前余额回填历史成交。
     */
    public void recoverRecentCloseSnapshots(Long credentialId, ExchangeGateway.Credential exchangeCredential) {
        if (credentialId == null || exchangeCredential == null || "PAPER".equalsIgnoreCase(exchangeCredential.runMode())) {
            return;
        }
        List<Map<String, Object>> candidates = tradeNotificationQueryMapper.selectRecentCloseSnapshotCandidates(credentialId);
        Set<String> scheduled = new java.util.HashSet<>();
        for (Map<String, Object> row : candidates) {
            Long candidateCredentialId = longValue(row.get("credential_id"));
            Long orderId = longValue(row.get("exchange_order_id"));
            String symbol = Objects.toString(row.get("symbol"), "");
            if (candidateCredentialId == null || orderId == null || symbol.isBlank()) {
                continue;
            }
            String captureKey = candidateCredentialId + ":" + symbol + ":" + orderId;
            if (!scheduled.add(captureKey) || !activeStreamCloseCaptures.add(captureKey)) {
                continue;
            }
            try {
                Instant closeTime = LocalDateTime.parse(String.valueOf(row.get("close_time_utc")))
                    .toInstant(ZoneOffset.UTC);
                if (!withinCloseSnapshotWindow(closeTime)) {
                    activeStreamCloseCaptures.remove(captureKey);
                    continue;
                }
                QuantNotification task = enqueuePendingCloseSnapshot(
                    candidateCredentialId, symbol, orderId, null, closeTime, null, null, null, null);
                if (task == null || task.getId() == null) {
                    activeStreamCloseCaptures.remove(captureKey);
                    log.error("近期已平仓周期缺少快照任务，补偿任务创建失败 credentialId={} symbol={} orderId={}",
                        credentialId, symbol, orderId);
                    continue;
                }
                if ("FAILED".equalsIgnoreCase(task.getStatus()) || "SENT".equalsIgnoreCase(task.getStatus())) {
                    tradeNotificationQueryMapper.reactivateIncompleteCloseSnapshotTask(
                        candidateCredentialId, symbol, orderId);
                    task = notificationMapper.selectById(task.getId());
                    if (task == null || !"RETRY".equalsIgnoreCase(task.getStatus())) {
                        activeStreamCloseCaptures.remove(captureKey);
                        continue;
                    }
                }
                log.warn("发现近期已平仓周期缺少账户快照，已创建或恢复补偿任务 credentialId={} symbol={} orderId={}",
                    credentialId, symbol, orderId);
                dispatchCloseSnapshotCapture(candidateCredentialId, exchangeCredential, symbol, orderId,
                    null, closeTime, null, task, captureKey);
            } catch (RuntimeException ex) {
                activeStreamCloseCaptures.remove(captureKey);
                log.warn("近期平仓账户快照补偿失败 credentialId={} symbol={} orderId={}",
                    credentialId, symbol, orderId, ex);
            }
        }
    }

    /**
     * 独立于 WebSocket 用户数据流补偿近期缺失的平仓资金快照任务。
     * 仅扫描两分钟即时采样窗口内、尚无完整快照且尚无对应任务的已平仓周期。
     */
    @Scheduled(fixedDelay = 30000L, initialDelay = 30000L)
    public void recoverRecentCloseSnapshotsWithoutUserStream() {
        List<Long> credentialIds = tradeNotificationQueryMapper.selectRecentCloseSnapshotCredentialIds();
        for (Long credentialId : credentialIds) {
            if (credentialId == null) {
                continue;
            }
            try {
                QuantCredential credential = credentialMapper.selectById(credentialId);
                if (credential == null || !("LIVE".equalsIgnoreCase(credential.getRunMode())
                    || "TESTNET".equalsIgnoreCase(credential.getRunMode()))) {
                    continue;
                }
                ExchangeGateway.Credential exchangeCredential = new ExchangeGateway.Credential(
                    credential.getApiKey(), credential.getSecretKey(),
                    credential.getSignatureType(), credential.getRunMode());
                recoverRecentCloseSnapshots(credentialId, exchangeCredential);
            } catch (RuntimeException ex) {
                log.warn("独立平仓资金快照补偿扫描失败 credentialId={}", credentialId, ex);
            }
        }
    }

    private boolean isVerifiedCloseOrder(Long credentialId, ExchangeGateway.Credential credential,
                                          String symbol, Long orderId, String clientOrderId) {
        Integer matched = tradeNotificationQueryMapper.existsVerifiedCloseOrder(
            credentialId, symbol, orderId, clientOrderId);
        if (matched != null && matched == 1) {
            return true;
        }

        try {
            ExchangeGateway.OrderSnapshot order = gateway.queryOrder(credential, symbol, orderId, null);
            if (order == null || !orderId.equals(order.orderId()) || !symbol.equalsIgnoreCase(order.symbol())
                || clientOrderId != null && !clientOrderId.isBlank()
                    && !clientOrderId.equals(order.clientOrderId())
                || !Set.of("FILLED", "CANCELED", "EXPIRED", "EXPIRED_IN_MATCH")
                    .contains(order.status() == null ? "" : order.status().toUpperCase(java.util.Locale.ROOT))
                || order.executedQuantity() == null || order.executedQuantity().signum() <= 0) {
                return false;
            }

            String positionSide = order.positionSide() == null ? "" : order.positionSide().toUpperCase(java.util.Locale.ROOT);
            String side = order.side() == null ? "" : order.side().toUpperCase(java.util.Locale.ROOT);
            return switch (positionSide) {
                case "LONG" -> "SELL".equals(side);
                case "SHORT" -> "BUY".equals(side);
                case "", "BOTH" -> Boolean.TRUE.equals(order.reduceOnly()) || Boolean.TRUE.equals(order.closePosition());
                default -> false;
            };
        } catch (RuntimeException ex) {
            log.warn("平仓资金快照无法通过 Binance 订单回查确认身份 credentialId={} symbol={} orderId={} errorType={}",
                credentialId, symbol, orderId, ex.getClass().getSimpleName());
            return false;
        }
    }

    private boolean hasCompleteCloseEquitySnapshot(Long credentialId, String symbol, Long orderId) {
        Integer complete = tradeNotificationQueryMapper.existsCompleteCloseEquity(credentialId, symbol, orderId);
        return complete != null && complete == 1;
    }

    private static Long longValue(Object value) {
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        return value instanceof Number number ? number.longValue() : Long.valueOf(String.valueOf(value));
    }

    private static Instant instantMillis(Object value) {
        Long millis = longValue(value);
        return millis == null || millis <= 0 ? null : Instant.ofEpochMilli(millis);
    }

    private boolean captureCloseEquitySnapshot(Long credentialId, ExchangeGateway.Credential credential,
                                                String symbol, Long orderId, String clientOrderId,
                                                Instant closeEventTime, Instant orderTransactionTime,
                                                Instant accountUpdateTransactionTime, Instant accountUpdateEventTime,
                                                Instant accountUpdateReceivedAt) {
        if (credentialId == null || credential == null || symbol == null || orderId == null
            || closeEventTime == null || !withinCloseSnapshotWindow(closeEventTime)) {
            return false;
        }
        if (!isVerifiedCloseOrder(credentialId, credential, symbol, orderId, clientOrderId)
            || !withinCloseSnapshotWindow(closeEventTime)) {
            return false;
        }
        if (hasCompleteCloseEquitySnapshot(credentialId, symbol, orderId)) {
            return true;
        }
        Instant restRequestStartedAt = Instant.now();
        ExchangeGateway.AccountSnapshot account;
        try {
            account = gateway.queryAccountFresh(credential);
        } catch (RuntimeException ex) {
            log.warn("平仓资金快照独立重试失败 credentialId={} symbol={} orderId={}",
                credentialId, symbol, orderId, ex);
            return false;
        }
        Instant restResponseReceivedAt = Instant.now();
        if (!withinCloseSnapshotWindow(closeEventTime)) {
            return false;
        }
        boolean persisted = persistCloseEquitySnapshot(credentialId, symbol, orderId, account,
            "REST_CLOSE_QUERY", closeEventTime, accountUpdateTransactionTime,
            accountUpdateEventTime, accountUpdateReceivedAt, restRequestStartedAt, restResponseReceivedAt);
        return persisted && hasCompleteCloseEquitySnapshot(credentialId, symbol, orderId);
    }

    private QuantNotification enqueuePendingCloseSnapshot(Long credentialId, String symbol, Long orderId,
                                                            String clientOrderId, Instant closeEventTime,
                                                            Instant orderTransactionTime,
                                                            Instant accountUpdateTransactionTime,
                                                            Instant exchangeEventTime, Instant streamReceivedAt) {
        if (credentialId == null || symbol == null || orderId == null || closeEventTime == null) {
            return null;
        }
        String taskKey = SNAPSHOT_TASK_PREFIX + symbol + ":" + orderId;
        try {
            QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getCredentialId, credentialId)
                .eq(QuantNotification::getChannel, "FACT_PENDING")
                .eq(QuantNotification::getRecipient, taskKey)
                .last("LIMIT 1"));
            if (existing != null) {
                return existing;
            }
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("taskType", "SNAPSHOT");
            task.put("credentialId", String.valueOf(credentialId));
            task.put("symbol", symbol);
            task.put("orderId", String.valueOf(orderId));
            task.put("clientOrderId", clientOrderId);
            task.put("closeTime", closeEventTime.toString());
            task.put("orderTransactionTime", orderTransactionTime == null ? null : orderTransactionTime.toString());
            task.put("accountUpdateTransactionTime", accountUpdateTransactionTime == null
                ? null : accountUpdateTransactionTime.toString());
            task.put("exchangeEventTime", exchangeEventTime == null ? null : exchangeEventTime.toString());
            task.put("streamReceivedAt", streamReceivedAt == null ? null : streamReceivedAt.toString());
            QuantNotification pending = new QuantNotification();
            pending.setCredentialId(credentialId);
            pending.setChannel("FACT_PENDING");
            pending.setRecipient(taskKey);
            pending.setDedupKey(factDedupKey(credentialId, "SNAPSHOT:" + symbol + ":" + orderId));
            pending.setSubject("平仓账户资金快照待采集");
            pending.setContent(QuantJsonMapper.writeMap(task));
            pending.setStatus("PENDING");
            pending.setRetryCount(0);
            pending.setNextRetryAt(LocalDateTime.now().plusSeconds(30));
            pending.setCreatedAt(LocalDateTime.now());
            if (notificationMapper.insert(pending) != 1) {
                return null;
            }
            log.warn("平仓账户资金快照已进入独立重试队列 credentialId={} symbol={} orderId={} exchangeEventTime={}",
                credentialId, symbol, orderId, exchangeEventTime);
            return pending;
        } catch (RuntimeException ex) {
            QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getCredentialId, credentialId)
                .eq(QuantNotification::getChannel, "FACT_PENDING")
                .eq(QuantNotification::getRecipient, taskKey)
                .last("LIMIT 1"));
            if (existing != null) {
                return existing;
            }
            log.error("平仓账户资金快照重试任务持久化失败 credentialId={} symbol={} orderId={}",
                credentialId, symbol, orderId, ex);
            return null;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private boolean sendCloseOnce(Long credentialId, Long orderId, String subject, String content) {
        return enqueueTradeNotificationChannels(credentialId, "CLOSE_NOTICE:" + orderId, subject, content);
    }

    private void enqueuePendingCloseFact(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal requestedQuantity,
                                         BigDecimal entryPrice, Long orderId, String quoteAsset, BigDecimal maximumReturnRate, String closeType, String reason) {
        enqueuePendingCloseFact(strategy, credential, symbol, direction, requestedQuantity, entryPrice, orderId, null, null, quoteAsset,
            maximumReturnRate, null, null, closeType, reason);
    }

    private void enqueuePendingCloseFact(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal requestedQuantity,
                                         BigDecimal entryPrice, Long orderId, String quoteAsset, BigDecimal maximumReturnRate,
                                         BigDecimal triggerReturnRate, String closeType, String reason) {
        enqueuePendingCloseFact(strategy, credential, symbol, direction, requestedQuantity, entryPrice, orderId, null, null, quoteAsset,
            maximumReturnRate, null, triggerReturnRate, closeType, reason);
    }

    private void enqueuePendingCloseFact(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal requestedQuantity,
                                         BigDecimal entryPrice, Long orderId, String quoteAsset, BigDecimal maximumReturnRate,
                                         Instant openTime, BigDecimal triggerReturnRate, String closeType, String reason) {
        enqueuePendingCloseFact(strategy, credential, symbol, direction, requestedQuantity, entryPrice, orderId, null, null, quoteAsset,
            maximumReturnRate, openTime, triggerReturnRate, closeType, reason);
    }

    private QuantNotification enqueuePendingCloseFact(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal requestedQuantity,
                                                       BigDecimal entryPrice, Long orderId, Long strategyInstanceId, String positionCycleKey, String quoteAsset,
                                                       BigDecimal maximumReturnRate, Instant openTime, BigDecimal triggerReturnRate, String closeType, String reason) {
        if (credential == null || credential.getId() == null || entryPrice == null || entryPrice.signum() <= 0
            || orderId == null && strategyInstanceId == null) {
            log.error("平仓通知无法建立待核验任务：缺少账户、订单或策略身份 credentialId={} symbol={} orderId={} strategyInstanceId={}",
                credential == null ? null : credential.getId(), symbol, orderId, strategyInstanceId);
            return null;
        }
        String taskKey = orderId == null
            ? "STRATEGY:" + strategyInstanceId + ":" + (positionCycleKey == null ? "UNKNOWN" : positionCycleKey)
                + ":" + symbol + ":" + Objects.toString(closeType, "UNKNOWN")
                + ":" + (requestedQuantity == null ? "UNKNOWN" : requestedQuantity.stripTrailingZeros().toPlainString())
                + ":" + (triggerReturnRate == null ? "UNKNOWN" : triggerReturnRate.stripTrailingZeros().toPlainString())
            : "CLOSE:" + symbol + ":" + orderId;
        try {
            QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getCredentialId, credential.getId()).eq(QuantNotification::getChannel, "FACT_PENDING")
                .eq(QuantNotification::getRecipient, taskKey).last("LIMIT 1"));
            if (existing != null) {
                return existing;
            }
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("credentialId", String.valueOf(credential.getId()));
            task.put("strategyName", strategy == null ? null : strategy.getStrategyName());
            task.put("strategyInstanceId", strategyInstanceId == null ? null : String.valueOf(strategyInstanceId));
            task.put("positionCycleKey", positionCycleKey);
            task.put("symbol", symbol);
            task.put("direction", direction);
            task.put("requestedQuantity", requestedQuantity == null ? null : requestedQuantity.toPlainString());
            task.put("entryPrice", entryPrice.toPlainString());
            task.put("orderId", orderId == null ? null : String.valueOf(orderId));
            task.put("quoteAsset", quoteAsset);
            task.put("maximumReturnRate", maximumReturnRate == null ? null : maximumReturnRate.toPlainString());
            task.put("openTime", openTime == null ? null : openTime.toString());
            task.put("triggerReturnRate", triggerReturnRate == null ? null : triggerReturnRate.toPlainString());
            task.put("closeType", closeType);
            task.put("reason", reason);
            QuantNotification pending = new QuantNotification();
            pending.setCredentialId(credential.getId());
            pending.setChannel("FACT_PENDING");
            pending.setRecipient(taskKey);
            pending.setDedupKey(factDedupKey(credential.getId(), "CLOSE:" + symbol + ":" + taskKey));
            pending.setSubject("平仓成交事实待核验");
            pending.setContent(QuantJsonMapper.writeMap(task));
            pending.setStatus("PENDING");
            pending.setRetryCount(0);
            pending.setNextRetryAt(LocalDateTime.now().plusSeconds(30));
            pending.setCreatedAt(LocalDateTime.now());
            if (notificationMapper.insert(pending) != 1) {
                return null;
            }
            log.warn("平仓通知已进入持久化待核验队列 credentialId={} symbol={} orderId={} strategyInstanceId={}",
                credential.getId(), symbol, orderId, strategyInstanceId);
            return pending;
        } catch (Exception ex) {
            QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getCredentialId, credential.getId())
                .eq(QuantNotification::getChannel, "FACT_PENDING")
                .eq(QuantNotification::getRecipient, taskKey)
                .last("LIMIT 1"));
            if (existing != null) {
                return existing;
            }
            log.error("平仓通知待核验任务持久化失败 credentialId={} symbol={} orderId={} strategyInstanceId={}",
                credential.getId(), symbol, orderId, strategyInstanceId, ex);
            return null;
        }
    }

    private static String readTaskType(QuantNotification task) {
        try {
            return String.valueOf(QuantJsonMapper.readMap(task.getContent()).get("taskType"));
        } catch (Exception ex) {
            return null;
        }
    }

    private void updateFactPendingTask(QuantNotification task) {
        notificationMapper.updateById(task);
        if (task.getId() != null && "SENT".equalsIgnoreCase(task.getStatus())) {
            tradeNotificationQueryMapper.clearNotificationLastError(task.getId());
        }
    }

    private void enqueuePendingOpenFact(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal quantity,
                                        BigDecimal price, int leverage, BigDecimal openRatio, Long orderId, String reason) {
        if (credential == null || credential.getId() == null || orderId == null || symbol == null || direction == null
            || quantity == null || quantity.signum() <= 0 || price == null || price.signum() <= 0) {
            log.error("开仓通知无法建立待核验任务：缺少账户、订单或开仓数据 credentialId={} symbol={} orderId={}",
                credential == null ? null : credential.getId(), symbol, orderId);
            return;
        }
        String taskKey = "OPEN:" + symbol + ":" + orderId;
        try {
            long existing = notificationMapper.selectCount(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getCredentialId, credential.getId()).eq(QuantNotification::getChannel, "FACT_PENDING")
                .eq(QuantNotification::getRecipient, taskKey));
            if (existing > 0) {
                return;
            }
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("taskType", "OPEN");
            task.put("credentialId", String.valueOf(credential.getId()));
            task.put("strategyName", strategy == null ? null : strategy.getStrategyName());
            task.put("symbol", symbol);
            task.put("direction", direction);
            task.put("quantity", quantity.toPlainString());
            task.put("price", price.toPlainString());
            task.put("leverage", leverage);
            task.put("openRatio", openRatio == null ? null : openRatio.toPlainString());
            task.put("orderId", String.valueOf(orderId));
            task.put("reason", reason);
            QuantNotification pending = new QuantNotification();
            pending.setCredentialId(credential.getId());
            pending.setChannel("FACT_PENDING");
            pending.setRecipient(taskKey);
            pending.setDedupKey(factDedupKey(credential.getId(), "OPEN:" + symbol + ":" + orderId));
            pending.setSubject("开仓成交事实待核验");
            pending.setContent(QuantJsonMapper.writeMap(task));
            pending.setStatus("PENDING");
            pending.setRetryCount(0);
            pending.setNextRetryAt(LocalDateTime.now());
            pending.setCreatedAt(LocalDateTime.now());
            if (notificationMapper.insert(pending) == 1 && pending.getId() != null) {
                dispatchPendingOpenFact(pending.getId());
            }
            log.info("开仓通知已进入即时成交时间核验队列 credentialId={} symbol={} orderId={}", credential.getId(), symbol, orderId);
        } catch (Exception ex) {
            QuantNotification existing = notificationMapper.selectOne(new LambdaQueryWrapper<QuantNotification>()
                .eq(QuantNotification::getCredentialId, credential.getId())
                .eq(QuantNotification::getChannel, "FACT_PENDING")
                .eq(QuantNotification::getRecipient, taskKey)
                .last("LIMIT 1"));
            if (existing == null) {
                log.error("开仓通知待核验任务持久化失败 credentialId={} symbol={} orderId={}", credential.getId(), symbol, orderId, ex);
            }
        }
    }

    private static String factDedupKey(Long credentialId, String taskIdentity) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest((credentialId + ":FACT_PENDING:" + taskIdentity).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("当前JDK不支持SHA-256", ex);
        }
    }

    @Scheduled(fixedDelay = 30000L, initialDelay = 30000L)
    public void retryPendingCloseFacts() {
        LocalDateTime now = LocalDateTime.now();
        List<QuantNotification> pending = notificationMapper.selectList(new LambdaQueryWrapper<QuantNotification>()
            .eq(QuantNotification::getChannel, "FACT_PENDING")
            .and(query -> query.in(QuantNotification::getStatus, "PENDING", "RETRY").le(QuantNotification::getNextRetryAt, now)
                .or().eq(QuantNotification::getStatus, "SENDING").lt(QuantNotification::getLeaseUntil, now))
            .orderByAsc(QuantNotification::getCreatedAt).last("LIMIT 50"));
        for (QuantNotification task : pending) {
            if (task.getRecipient() != null && task.getRecipient().startsWith(SNAPSHOT_TASK_PREFIX)
                && task.getCreatedAt() != null && task.getCreatedAt().isBefore(now.minus(CLOSE_SNAPSHOT_RETRY_WINDOW))) {
                task.setStatus("FAILED");
                task.setNextRetryAt(null);
                task.setLastError("超过平仓后即时资金快照窗口，不使用当前账户余额冒充历史平仓余额");
                notificationMapper.updateById(task);
                log.warn("平仓资金快照超过即时采集窗口，停止重试 notificationId={} recipient={}", task.getId(), task.getRecipient());
                continue;
            }
            if (task.getCreatedAt() != null && task.getCreatedAt().isBefore(now.minusDays(5))
                && !"PAPER_OPEN".equalsIgnoreCase(readTaskType(task))
                && !"PAPER_CLOSE".equalsIgnoreCase(readTaskType(task))) {
                task.setStatus("FAILED");
                task.setNextRetryAt(null);
                task.setLastError("超过 Binance 成交明细可查询窗口，无法继续自动核验");
                notificationMapper.updateById(task);
                log.error("交易通知待核验任务超过可查询窗口，停止自动重试 notificationId={} recipient={}", task.getId(), task.getRecipient());
                continue;
            }
            String ownerToken = UUID.randomUUID().toString();
            LocalDateTime leaseUntil = LocalDateTime.now().plusMinutes(2);
            if (notificationMapper.claim(task.getId(), ownerToken, leaseUntil) != 1) {
                continue;
            }
            task.setStatus("SENDING");
            task.setOwnerToken(ownerToken);
            task.setLeaseUntil(leaseUntil);
            try {
                Map<String, Object> data = QuantJsonMapper.readMap(task.getContent());
                Long credentialId = Long.valueOf(String.valueOf(data.get("credentialId")));
                QuantCredential credential = credentialMapper.selectById(credentialId);
                if (credential == null) {
                    throw new IllegalStateException("平仓通知待核验任务对应的交易凭证不存在");
                }
                QuantStrategy strategy = null;
                if (data.get("strategyName") != null) {
                    strategy = new QuantStrategy();
                    strategy.setStrategyName(String.valueOf(data.get("strategyName")));
                }
                if ("SNAPSHOT".equalsIgnoreCase(String.valueOf(data.get("taskType")))) {
                    String symbol = String.valueOf(data.get("symbol"));
                    Long orderId = Long.valueOf(String.valueOf(data.get("orderId")));
                    if (data.get("closeTime") == null) {
                        task.setStatus("FAILED");
                        task.setNextRetryAt(null);
                        task.setLastError("资金快照重试任务缺少平仓成交时间，无法确认采样时点");
                    } else {
                        Instant closeTime = Instant.parse(String.valueOf(data.get("closeTime")));
                        Instant orderTransactionTime = data.get("orderTransactionTime") == null
                            ? null : Instant.parse(String.valueOf(data.get("orderTransactionTime")));
                        Instant accountUpdateTransactionTime = data.get("accountUpdateTransactionTime") == null
                            ? null : Instant.parse(String.valueOf(data.get("accountUpdateTransactionTime")));
                        Instant exchangeEventTime = data.get("exchangeEventTime") != null
                            ? Instant.parse(String.valueOf(data.get("exchangeEventTime")))
                            : data.get("accountUpdateEventTime") == null ? null
                                : Instant.parse(String.valueOf(data.get("accountUpdateEventTime")));
                        Instant streamReceivedAt = data.get("streamReceivedAt") != null
                            ? Instant.parse(String.valueOf(data.get("streamReceivedAt")))
                            : data.get("accountUpdateReceivedAt") == null ? null
                                : Instant.parse(String.valueOf(data.get("accountUpdateReceivedAt")));
                        if (!withinCloseSnapshotWindow(closeTime)) {
                            task.setStatus("FAILED");
                            task.setNextRetryAt(null);
                            task.setLastError("超过平仓后即时资金快照窗口，不使用当前账户余额冒充历史平仓余额");
                        } else if (captureCloseEquitySnapshot(credentialId,
                            new ExchangeGateway.Credential(credential.getApiKey(), credential.getSecretKey(),
                                credential.getSignatureType(), credential.getRunMode()),
                            symbol, orderId, data.get("clientOrderId") == null ? null : String.valueOf(data.get("clientOrderId")),
                            closeTime, orderTransactionTime, accountUpdateTransactionTime, exchangeEventTime, streamReceivedAt)) {
                            task.setStatus("SENT");
                            task.setSentAt(LocalDateTime.now());
                            task.setNextRetryAt(null);
                            task.setLastError(null);
                        } else {
                            retryCloseFactTask(task, "平仓账户资金快照尚未完整");
                        }
                    }
                } else if ("PAPER_OPEN".equalsIgnoreCase(String.valueOf(data.get("taskType")))) {
                    Instant openTime = data.get("openTime") == null ? null
                        : LocalDateTime.parse(String.valueOf(data.get("openTime"))).toInstant(ZoneOffset.UTC);
                    if (sendPaperOpenNotificationOnce(strategy, credential, String.valueOf(data.get("symbol")),
                        String.valueOf(data.get("direction")), decimal(data.get("quantity")), decimal(data.get("price")),
                        Integer.parseInt(String.valueOf(data.get("leverage"))), decimal(data.get("openRatio")),
                        openTime, String.valueOf(data.get("reason")), String.valueOf(data.get("executionKey")))) {
                        task.setStatus("SENT");
                        task.setSentAt(LocalDateTime.now());
                        task.setNextRetryAt(null);
                        task.setLastError(null);
                    } else {
                        retryCloseFactTask(task, "PAPER 开仓通知子 Outbox 尚未完整入队");
                    }
                } else if ("PAPER_CLOSE".equalsIgnoreCase(String.valueOf(data.get("taskType")))) {
                    String executionKey = String.valueOf(data.get("executionKey"));
                    if (sendPaperCloseNotificationOnce(credentialId, executionKey,
                        String.valueOf(data.get("notificationSubject")), String.valueOf(data.get("notificationContent")))) {
                        task.setStatus("SENT");
                        task.setSentAt(LocalDateTime.now());
                        task.setNextRetryAt(null);
                        task.setLastError(null);
                    } else {
                        retryCloseFactTask(task, "PAPER 平仓通知子 Outbox 尚未完整入队");
                    }
                } else if ("OPEN".equalsIgnoreCase(String.valueOf(data.get("taskType")))) {
                    Instant openTime = resolveOpenFillTime(credential, String.valueOf(data.get("symbol")),
                        String.valueOf(data.get("direction")), Long.valueOf(String.valueOf(data.get("orderId"))));
                    if (openTime == null) {
                        retryCloseFactTask(task, "开仓订单成交明细尚未完整，无法确认最早成交时间");
                    } else {
                        boolean queued = sendOpenNotification(strategy, credential, String.valueOf(data.get("symbol")), String.valueOf(data.get("direction")),
                            decimal(data.get("quantity")), decimal(data.get("price")), Integer.parseInt(String.valueOf(data.get("leverage"))),
                            decimal(data.get("openRatio")), openTime, String.valueOf(data.get("reason")), String.valueOf(data.get("orderId")));
                        if (queued) {
                            task.setStatus("SENT");
                            task.setSentAt(LocalDateTime.now());
                            task.setNextRetryAt(null);
                            task.setLastError(null);
                        } else {
                            retryCloseFactTask(task, "开仓通知子 Outbox 尚未完整入队");
                        }
                    }
                } else {
                String symbol = String.valueOf(data.get("symbol"));
                String direction = String.valueOf(data.get("direction"));
                BigDecimal requestedQuantity = decimal(data.get("requestedQuantity"));
                Long orderId = data.get("orderId") == null ? null : Long.valueOf(String.valueOf(data.get("orderId")));
                if (orderId == null && data.get("strategyInstanceId") != null) {
                    orderId = resolveStrategyCloseOrderId(credentialId,
                        Long.valueOf(String.valueOf(data.get("strategyInstanceId"))),
                        data.get("positionCycleKey") == null ? null : String.valueOf(data.get("positionCycleKey")),
                        symbol, direction, requestedQuantity);
                }
                boolean sent = orderId != null && tryNotifyCloseByOrder(strategy, credential, symbol, direction, requestedQuantity,
                    decimal(data.get("entryPrice")), orderId, String.valueOf(data.get("quoteAsset")),
                    decimal(data.get("maximumReturnRate")), data.get("openTime") == null ? null : Instant.parse(String.valueOf(data.get("openTime"))),
                    decimal(data.get("triggerReturnRate")), String.valueOf(data.get("closeType")), String.valueOf(data.get("reason")));
                if (sent) {
                    task.setStatus("SENT");
                    task.setSentAt(LocalDateTime.now());
                    task.setNextRetryAt(null);
                    task.setLastError(null);
                } else {
                    retryCloseFactTask(task, "交易所订单或成交明细尚未完整");
                }
                }
            } catch (Exception ex) {
                retryCloseFactTask(task, ex.getClass().getSimpleName() + ": " + ex.getMessage());
                log.warn("交易通知待核验任务执行失败 notificationId={} taskKey={}", task.getId(), task.getRecipient(), ex);
            }
            task.setOwnerToken(null);
            task.setLeaseUntil(null);
            updateFactPendingTask(task);
        }
    }

    private static BigDecimal decimal(Object value) {
        return value == null || String.valueOf(value).isBlank() || "null".equals(String.valueOf(value))
            ? null : new BigDecimal(String.valueOf(value));
    }

    private static void retryCloseFactTask(QuantNotification task, String reason) {
        int retry = (task.getRetryCount() == null ? 0 : task.getRetryCount()) + 1;
        task.setRetryCount(retry);
        task.setStatus("RETRY");
        task.setLastError(reason);
        task.setNextRetryAt(LocalDateTime.now().plusSeconds(Math.min(1800L, 30L * (1L << Math.min(retry - 1, 6)))));
    }

    /**
     * PAPER 平仓按模拟账本结算结果通知，不使用行情估算替代结算金额。
     */
    public void notifyClosePaper(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal quantity,
                                 BigDecimal entryPrice, BigDecimal closePrice, BigDecimal realizedPnl, String quoteAsset,
                                 BigDecimal walletBalance, BigDecimal availableBalance, BigDecimal unrealizedPnl, String closeType, String reason) {
        notifyClosePaper(strategy, credential, symbol, direction, quantity, entryPrice, closePrice, realizedPnl, quoteAsset,
            walletBalance, availableBalance, unrealizedPnl, null, null, closeType, reason);
    }

    public void notifyClosePaper(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal quantity,
                                 BigDecimal entryPrice, BigDecimal closePrice, BigDecimal realizedPnl, String quoteAsset,
                                 BigDecimal walletBalance, BigDecimal availableBalance, BigDecimal unrealizedPnl, BigDecimal maximumReturnRate,
                                 String closeType, String reason) {
        notifyClosePaper(strategy, credential, symbol, direction, quantity, entryPrice, closePrice, realizedPnl, quoteAsset,
            walletBalance, availableBalance, unrealizedPnl, maximumReturnRate, null, closeType, reason);
    }

    public void notifyClosePaper(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal quantity,
                                 BigDecimal entryPrice, BigDecimal closePrice, BigDecimal realizedPnl, String quoteAsset,
                                 BigDecimal walletBalance, BigDecimal availableBalance, BigDecimal unrealizedPnl, BigDecimal maximumReturnRate,
                                 BigDecimal triggerReturnRate, String closeType, String reason) {
        notifyClosePaper(strategy, credential, symbol, direction, quantity, entryPrice, closePrice, realizedPnl, quoteAsset,
            walletBalance, availableBalance, unrealizedPnl, maximumReturnRate, null, null, triggerReturnRate, closeType, reason);
    }

    public void notifyClosePaper(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal quantity,
                                 BigDecimal entryPrice, BigDecimal closePrice, BigDecimal realizedPnl, String quoteAsset,
                                 BigDecimal walletBalance, BigDecimal availableBalance, BigDecimal unrealizedPnl, BigDecimal maximumReturnRate,
                                 Instant openTime, Instant closeTime, BigDecimal triggerReturnRate, String closeType, String reason) {
        String subject = "量化平仓通知 - " + symbol + " " + cnDirection(direction);
        String content = paperCloseNotificationContent(strategy, credential, symbol, direction, quantity, entryPrice,
            closePrice, realizedPnl, quoteAsset, walletBalance, availableBalance, unrealizedPnl, maximumReturnRate,
            openTime, closeTime, triggerReturnRate, closeType, reason);
        send(credential == null ? null : credential.getId(), subject, content);
    }

    public void notifyClosePaper(QuantStrategy strategy, QuantCredential credential, String symbol, String direction, BigDecimal quantity,
                                 BigDecimal entryPrice, BigDecimal closePrice, BigDecimal realizedPnl, String quoteAsset,
                                 BigDecimal walletBalance, BigDecimal availableBalance, BigDecimal unrealizedPnl, BigDecimal maximumReturnRate,
                                 Instant openTime, Instant closeTime, BigDecimal triggerReturnRate, String closeType,
                                 String reason, String executionKey) {
        if (credential == null || credential.getId() == null || executionKey == null || executionKey.isBlank()) {
            log.error("PAPER 平仓通知缺少凭证或执行幂等键，无法持久化通知事实 credentialId={} symbol={}",
                credential == null ? null : credential.getId(), symbol);
            return;
        }
        String subject = "量化平仓通知 - " + symbol + " " + cnDirection(direction);
        String content = paperCloseNotificationContent(strategy, credential, symbol, direction, quantity, entryPrice,
            closePrice, realizedPnl, quoteAsset, walletBalance, availableBalance, unrealizedPnl, maximumReturnRate,
            openTime, closeTime, triggerReturnRate, closeType, reason);
        enqueuePaperCloseFact(credential, symbol, executionKey, subject, content);
    }

    private static String paperCloseNotificationContent(QuantStrategy strategy, QuantCredential credential,
            String symbol, String direction, BigDecimal quantity, BigDecimal entryPrice, BigDecimal closePrice,
            BigDecimal realizedPnl, String quoteAsset, BigDecimal walletBalance, BigDecimal availableBalance,
            BigDecimal unrealizedPnl, BigDecimal maximumReturnRate, Instant openTime, Instant closeTime,
            BigDecimal triggerReturnRate, String closeType, String reason) {
        String asset = safe(quoteAsset);
        BigDecimal marginBalance = walletBalance == null || unrealizedPnl == null ? null : walletBalance.add(unrealizedPnl);
        return "【量化平仓通知】\n"
            + "策略名称: " + safe(strategy == null ? null : strategy.getStrategyName()) + "\n"
            + "账户: " + safe(credential == null ? null : credential.getAccountName()) + "\n"
            + "交易对: " + symbol + "\n"
            + "方向: " + cnDirection(direction) + "\n"
            + "平仓类型: " + safe(closeType) + "\n"
            + "触发条件: " + safe(reason) + "\n"
            + "平仓数量: " + plain(quantity) + "\n"
            + "开仓价格: " + plain(entryPrice) + "\n"
            + "实际平仓价格: " + plain(closePrice) + "\n"
            + "开仓时间: " + tradeTime(openTime) + "\n"
            + "平仓时间: " + tradeTime(closeTime) + "\n"
            + "平仓触发时回报率: " + returnRatePercentage(triggerReturnRate) + "\n"
            + "最大回报率: " + percentage(maximumReturnRate) + "\n"
            + "模拟账本已实现盈亏: " + amount2(realizedPnl) + " " + asset + "\n"
            + "手续费: PAPER 模式未计入交易所手续费\n"
            + "平仓后账户资金\n"
            + "钱包余额: " + amount2(walletBalance) + " " + asset + "\n"
            + "账户权益: " + amount2(marginBalance) + " " + asset + "\n"
            + "可用余额: " + amount2(availableBalance) + " " + asset + "\n"
            + "时间: " + LocalDateTime.now();
    }

    /**
     * 站内消息和邮件先写入 Outbox；邮件 SMTP 网络请求由后台任务执行。
     */
    private void send(Long credentialId, String subject, String content) {
        // 站内消息也走 Outbox，避免即时推送失败后仍被误标记为已发送。
        QuantNotification systemNotification = new QuantNotification();
        systemNotification.setCredentialId(credentialId);
        systemNotification.setChannel("SYSTEM");
        systemNotification.setRecipient("TERMINAL");
        systemNotification.setSubject(subject);
        systemNotification.setContent(content);
        systemNotification.setStatus("PENDING");
        systemNotification.setRetryCount(0);
        systemNotification.setNextRetryAt(LocalDateTime.now());
        systemNotification.setCreatedAt(LocalDateTime.now());
        try {
            notificationMapper.insert(systemNotification);
            if (systemNotification.getId() != null) {
                dispatchNotification(systemNotification.getId());
            }
        } catch (RuntimeException ex) {
            log.error("量化交易站内通知入队或即时投递失败 credentialId={} subject={}", credentialId, subject, ex);
        }

        List<String> recipients;
        try {
            recipients = recipients(credentialId);
        } catch (RuntimeException ex) {
            log.error("量化交易通知邮箱解析失败 credentialId={} subject={}", credentialId, subject, ex);
            return;
        }
        if (recipients.isEmpty()) {
            log.warn("未配置量化交易通知邮箱，邮件未发送: subject={}", subject);
            return;
        }
        for (String email : recipients) {
            QuantNotification notification = new QuantNotification();
            notification.setCredentialId(credentialId);
            notification.setChannel("EMAIL");
            notification.setRecipient(email);
            notification.setSubject(subject);
            notification.setContent(content);
            notification.setStatus("PENDING");
            notification.setRetryCount(0);
            notification.setNextRetryAt(LocalDateTime.now());
            notification.setCreatedAt(LocalDateTime.now());
            try {
                notificationMapper.insert(notification);
                if (notification.getId() != null) {
                    dispatchNotification(notification.getId());
                }
                // 邮件网络请求在独立线程执行；定时任务负责失败重试和异常恢复。
            } catch (RuntimeException ex) {
                // Outbox 入库本身失败时不能影响交易，但必须留下高优先级错误日志。
                log.error("量化交易通知 Outbox 写入失败 credentialId={} recipient={} subject={}", credentialId, email, subject, ex);
            }
        }
    }

    /**
     * 通过系统内置消息中心推送通知；失败由 Outbox 记录并重试。
     * 收件人：
     * 1. 凭证所属用户（若可解析）
     * 2. 系统管理员（兜底）
     * 保证交易账户所有者无论如何都能收到。
     */
    private void publishSystemMessage(Long credentialId, String subject, String content) {
        java.util.LinkedHashSet<Long> recipients = new java.util.LinkedHashSet<>();
        if (credentialId != null) {
            try {
                Long ownerId = tradeNotificationQueryMapper.selectCredentialOwnerId(credentialId);
                if (ownerId != null) {
                    recipients.add(ownerId);
                }
            } catch (org.springframework.dao.EmptyResultDataAccessException ignored) {
                // 凭证不存在或已删除：交给管理员兜底
            }
        }
        List<Long> admins = tradeNotificationQueryMapper.selectActiveAdminUserIds();
        if (admins != null) {
            recipients.addAll(admins);
        }
        if (recipients.isEmpty()) {
            throw new IllegalStateException("量化交易系统消息没有有效接收人");
        }
        messageService.publishMessage(new java.util.ArrayList<>(recipients), PushPayloadDTO.of(PushTypeEnum.MESSAGE, PushSourceEnum.WORKFLOW, subject + "\n" + content, null,
            "/quant/terminal/index"));
    }

    private void dispatchNotification(Long notificationId) {
        try {
            notificationExecutor.execute(() -> {
                QuantNotification notification = notificationMapper.selectById(notificationId);
                if (notification != null) {
                    claimAndDeliver(notification);
                }
            });
        } catch (RuntimeException ex) {
            // 保留 PENDING 状态，由定时 Outbox 扫描任务补发。
            log.warn("通知异步投递任务提交失败，等待后台重试 notificationId={}", notificationId, ex);
        }
    }

    private void dispatchPendingPaperCloseFact(Long notificationId) {
        try {
            notificationExecutor.execute(() -> {
                QuantNotification task = notificationMapper.selectById(notificationId);
                String ownerToken = UUID.randomUUID().toString();
                LocalDateTime leaseUntil = LocalDateTime.now().plusMinutes(2);
                if (task == null || notificationMapper.claim(task.getId(), ownerToken, leaseUntil) != 1) {
                    return;
                }
                task.setStatus("SENDING");
                task.setOwnerToken(ownerToken);
                task.setLeaseUntil(leaseUntil);
                try {
                    Map<String, Object> data = QuantJsonMapper.readMap(task.getContent());
                    Long credentialId = Long.valueOf(String.valueOf(data.get("credentialId")));
                    if (credentialMapper.selectById(credentialId) == null) {
                        throw new IllegalStateException("PAPER 平仓通知对应的交易凭证不存在");
                    }
                    if (sendPaperCloseNotificationOnce(credentialId, String.valueOf(data.get("executionKey")),
                        String.valueOf(data.get("notificationSubject")), String.valueOf(data.get("notificationContent")))) {
                        task.setStatus("SENT");
                        task.setSentAt(LocalDateTime.now());
                        task.setNextRetryAt(null);
                        task.setLastError(null);
                    } else {
                        retryCloseFactTask(task, "PAPER 平仓通知子 Outbox 尚未完整入队");
                    }
                } catch (Exception ex) {
                    retryCloseFactTask(task, ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    log.warn("PAPER 平仓通知即时投递失败，保留后台补偿任务 notificationId={}", task.getId(), ex);
                }
                task.setOwnerToken(null);
                task.setLeaseUntil(null);
                updateFactPendingTask(task);
            });
        } catch (RuntimeException ex) {
            log.warn("PAPER 平仓通知即时任务提交失败，等待后台补偿 notificationId={}", notificationId, ex);
        }
    }

    private void dispatchPendingOpenFact(Long notificationId) {
        try {
            notificationExecutor.execute(() -> {
                QuantNotification task = notificationMapper.selectById(notificationId);
                String ownerToken = UUID.randomUUID().toString();
                LocalDateTime leaseUntil = LocalDateTime.now().plusMinutes(2);
                if (task == null || notificationMapper.claim(task.getId(), ownerToken, leaseUntil) != 1) {
                    return;
                }
                task.setStatus("SENDING");
                task.setOwnerToken(ownerToken);
                task.setLeaseUntil(leaseUntil);
                try {
                    Map<String, Object> data = QuantJsonMapper.readMap(task.getContent());
                    Long credentialId = Long.valueOf(String.valueOf(data.get("credentialId")));
                    QuantCredential credential = credentialMapper.selectById(credentialId);
                    if (credential == null) {
                        throw new IllegalStateException("开仓通知待核验任务对应的交易凭证不存在");
                    }
                    Instant openTime = resolveOpenFillTime(credential, String.valueOf(data.get("symbol")),
                        String.valueOf(data.get("direction")), Long.valueOf(String.valueOf(data.get("orderId"))));
                    if (openTime == null) {
                        retryCloseFactTask(task, "开仓订单成交明细尚未完整，无法确认最早成交时间");
                    } else {
                        QuantStrategy strategy = null;
                        if (data.get("strategyName") != null) {
                            strategy = new QuantStrategy();
                            strategy.setStrategyName(String.valueOf(data.get("strategyName")));
                        }
                        boolean queued = sendOpenNotification(strategy, credential, String.valueOf(data.get("symbol")), String.valueOf(data.get("direction")),
                            decimal(data.get("quantity")), decimal(data.get("price")), Integer.parseInt(String.valueOf(data.get("leverage"))),
                            decimal(data.get("openRatio")), openTime, String.valueOf(data.get("reason")), String.valueOf(data.get("orderId")));
                        if (queued) {
                            task.setStatus("SENT");
                            task.setSentAt(LocalDateTime.now());
                            task.setNextRetryAt(null);
                            task.setLastError(null);
                        } else {
                            retryCloseFactTask(task, "开仓通知子 Outbox 尚未完整入队");
                        }
                    }
                } catch (Exception ex) {
                    retryCloseFactTask(task, ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    log.warn("开仓通知即时核验失败，保留后台补偿任务 notificationId={}", task.getId(), ex);
                }
                task.setOwnerToken(null);
                task.setLeaseUntil(null);
                updateFactPendingTask(task);
            });
        } catch (RuntimeException ex) {
            log.warn("开仓通知即时核验任务提交失败，等待后台补偿 notificationId={}", notificationId, ex);
        }
    }

    /**
     * 由管理端发起单条通知重试。
     */
    public void retry(Long id) {
        QuantNotification notification = notificationMapper.selectById(id);
        if (notification == null) {
            throw new ServiceException("通知不存在");
        }
        if ("FACT_PENDING".equalsIgnoreCase(notification.getChannel())) {
            throw new ServiceException("该记录为平仓成交核验任务，由后台自动处理");
        }
        if (claimAndDeliver(notification)) {
            return;
        }
        throw new ServiceException("通知正在发送或已处理");
    }

    /**
     * 定期重试仍处于可重试状态的通知。
     */
    @Scheduled(fixedDelay = 30000L, initialDelay = 30000L)
    public void retryPendingNotifications() {
        LocalDateTime now = LocalDateTime.now();
        List<QuantNotification> pending = notificationMapper.selectList(new LambdaQueryWrapper<QuantNotification>()
            .in(QuantNotification::getChannel, "EMAIL", "SYSTEM")
            .and(query -> query.in(QuantNotification::getStatus, "PENDING", "RETRY").le(QuantNotification::getNextRetryAt, now)
                .or().eq(QuantNotification::getStatus, "SENDING").lt(QuantNotification::getLeaseUntil, now))
            .orderByAsc(QuantNotification::getCreatedAt).last("LIMIT 50"));
        String ownerToken = UUID.randomUUID().toString();
        LocalDateTime leaseUntil = LocalDateTime.now().plusMinutes(2);
        for (QuantNotification notification : pending) {
            claimAndDeliver(notification, ownerToken, leaseUntil);
        }
    }

    private boolean claimAndDeliver(QuantNotification notification) {
        return claimAndDeliver(notification, UUID.randomUUID().toString(), LocalDateTime.now().plusMinutes(2));
    }

    private boolean claimAndDeliver(QuantNotification notification, String ownerToken, LocalDateTime leaseUntil) {
        if (notificationMapper.claim(notification.getId(), ownerToken, leaseUntil) != 1) {
            return false;
        }
        notification.setStatus("SENDING");
        notification.setOwnerToken(ownerToken);
        notification.setLeaseUntil(leaseUntil);
        deliver(notification);
        return true;
    }

    /**
     * 执行实际通知投递并更新 Outbox 状态。
     */
    private void deliver(QuantNotification notification) {
        try {
            if ("SYSTEM".equalsIgnoreCase(notification.getChannel())) {
                publishSystemMessage(notification.getCredentialId(), notification.getSubject(), notification.getContent());
            } else {
                MailBuilder.of().to(notification.getRecipient()).subject(notification.getSubject()).text(notification.getContent()).send();
            }
            notification.setStatus("SENT");
            notification.setNextRetryAt(null);
            notification.setOwnerToken(null);
            notification.setLeaseUntil(null);
            notification.setLastError(null);
            notification.setSentAt(LocalDateTime.now());
            notificationMapper.updateById(notification);
        } catch (RuntimeException ex) {
            int retry = (notification.getRetryCount() == null ? 0 : notification.getRetryCount()) + 1;
            notification.setRetryCount(retry);
            notification.setStatus("RETRY");
            notification.setOwnerToken(null);
            notification.setLeaseUntil(null);
            notification.setLastError(ex.getMessage());
            long delaySeconds = Math.min(1800L, 30L * (1L << Math.min(retry - 1, 6)));
            notification.setNextRetryAt(LocalDateTime.now().plusSeconds(delaySeconds));
            try {
                notificationMapper.updateById(notification);
            } catch (RuntimeException dbEx) {
                log.error("更新通知重试状态失败 notificationId={}", notification.getId(), dbEx);
            }
            log.error("量化交易通知发送失败，将自动重试 notificationId={} channel={} recipient={} subject={}", notification.getId(), notification.getChannel(), notification.getRecipient(), notification.getSubject(), ex);
        }
    }

    /**
     * 解析交易通知收件人列表。
     */
    private List<String> recipients(Long credentialId) {
        String raw = null;
        if (credentialId != null) {
            try {
                QuantRiskConfig risk = riskConfigMapper.selectOne(new LambdaQueryWrapper<QuantRiskConfig>().eq(QuantRiskConfig::getCredentialId, credentialId));
                if (risk != null && risk.getNotificationEmails() != null && !risk.getNotificationEmails().isBlank()) {
                    raw = risk.getNotificationEmails();
                }
            } catch (RuntimeException ex) {
                log.error("量化交易通知邮箱配置查询失败，尝试使用默认邮箱 credentialId={}", credentialId, ex);
            }
        }
        if ((raw == null || raw.isBlank()) && credentialId != null) {
            try {
                raw = tradeNotificationQueryMapper.selectCredentialOwnerEmail(credentialId);
            } catch (RuntimeException ex) {
                log.error("量化交易通知所属用户邮箱查询失败，尝试使用默认邮箱 credentialId={}", credentialId, ex);
            }
        }
        if ((raw == null || raw.isBlank()) && properties.getNotification() != null) {
            raw = properties.getNotification().getDefaultEmails();
        }
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split("[,;\\s]+")).map(String::trim).filter(v -> !v.isBlank()).distinct().toList();
    }

}
