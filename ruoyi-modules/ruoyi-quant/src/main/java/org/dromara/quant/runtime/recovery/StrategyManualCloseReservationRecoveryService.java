package org.dromara.quant.runtime.recovery;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/**
 * 管理人工平仓预留命令的跨节点通知与数据库补偿扫描。
 */
@Slf4j
@RequiredArgsConstructor
@Component
public class StrategyManualCloseReservationRecoveryService {
    private final RedissonClient redissonClient;
    private final ExecutionRecordService executionRecordService;
    private final AtomicBoolean recoveryRunning = new AtomicBoolean();
    private final ScheduledExecutorService recoveryScheduler = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "quant-manual-close-reservation-recovery");
        thread.setDaemon(true);
        return thread;
    });

    private RTopic reservationTopic;
    private int reservationListenerId = -1;
    private Executor recoveryExecutor;
    private Supplier<List<Long>> localInstanceIds;
    private BiPredicate<Long, Long> dispatcher;

    public void start(Executor recoveryExecutor, Supplier<List<Long>> localInstanceIds,
               BiPredicate<Long, Long> dispatcher) {
        this.recoveryExecutor = recoveryExecutor;
        this.localInstanceIds = localInstanceIds;
        this.dispatcher = dispatcher;
        reservationTopic = redissonClient.getTopic("quant:strategy-manual-close-reserved");
        reservationListenerId = reservationTopic.addListener(Long.class,
            (channel, executionRecordId) -> scheduleConsumption(executionRecordId));
        recoveryScheduler.scheduleWithFixedDelay(this::scheduleRecovery, 15, 30, TimeUnit.SECONDS);
    }

    /**
     * 预留事务提交后广播；无论 Pub/Sub 是否成功，都在当前节点尝试消费。
     */
    public void publishAndConsumeLocally(Long executionRecordId) {
        if (executionRecordId == null) {
            return;
        }
        try {
            if (reservationTopic != null) {
                reservationTopic.publish(executionRecordId);
            }
        } catch (RuntimeException ex) {
            log.error("策略人工平仓跨节点消费通知发送失败 executionRecordId={}", executionRecordId, ex);
        }
        scheduleConsumption(executionRecordId);
    }

    private void scheduleRecovery() {
        if (!recoveryRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            recoveryExecutor.execute(() -> {
                try {
                    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
                    List<Long> localIds = List.copyOf(localInstanceIds.get());
                    if (localIds.isEmpty()) {
                        return;
                    }
                    Set<Long> localIdSet = new HashSet<>(localIds);
                    List<QuantExecutionRecord> records =
                        executionRecordService.findReservedManualCloses(localIds, now, 100);
                    for (QuantExecutionRecord record : records) {
                        Long instanceId = record.getStrategyInstanceId();
                        if (instanceId != null && localIdSet.contains(instanceId)) {
                            dispatcher.test(instanceId, record.getId());
                        }
                    }
                } catch (RuntimeException ex) {
                    log.error("扫描策略人工平仓预留命令失败", ex);
                } finally {
                    recoveryRunning.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            recoveryRunning.set(false);
            log.warn("策略人工平仓预留命令扫描任务未能提交，等待下一轮补偿", ex);
        }
    }

    private void scheduleConsumption(Long executionRecordId) {
        if (executionRecordId == null) {
            return;
        }
        try {
            recoveryExecutor.execute(() -> {
                QuantExecutionRecord record = executionRecordService.findById(executionRecordId);
                if (record == null || record.getStrategyInstanceId() == null
                    || !dispatcher.test(record.getStrategyInstanceId(), executionRecordId)) {
                    log.debug("当前节点未领取策略人工平仓命令 executionRecordId={} instanceId={}",
                        executionRecordId, record == null ? null : record.getStrategyInstanceId());
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            log.error("策略人工平仓消费通知无法提交 executionRecordId={}", executionRecordId, ex);
        }
    }

    public void close() {
        if (reservationTopic != null && reservationListenerId >= 0) {
            reservationTopic.removeListener(reservationListenerId);
            reservationListenerId = -1;
        }
        recoveryScheduler.shutdownNow();
    }
}
