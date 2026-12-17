package org.dromara.quant.runtime.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.notification.StrategyOpenNotification;
import org.dromara.quant.notification.spi.StrategyTradeNotificationCapability;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class StrategyOpenNotificationRecoveryService {
    private final StrategyPositionStateService stateService;
    private final StrategyTradeNotificationCapability notificationService;

    /** Retry bounded, confirmed open facts until the notification fact is durably enqueued. */
    public void recoverPendingOpenNotifications() {
        Long afterId = null;
        while (true) {
            var batch = stateService.findPendingOpenNotificationsAfter(afterId);
            if (batch.isEmpty()) {
                return;
            }
            for (QuantStrategyPositionState state : batch) {
                String snapshot = state.getOpenNotificationSnapshot();
                try {
                    var notifications = StrategyOpenNotification.fromSnapshotMap(QuantJsonMapper.readMap(snapshot));
                    if (notifications.isEmpty()) {
                        continue;
                    }
                    boolean enqueued = true;
                    for (StrategyOpenNotification notification : notifications) {
                        if (!notificationService.enqueueOpen(notification)) {
                            enqueued = false;
                        }
                    }
                    if (!enqueued) {
                        continue;
                    }
                    if (!stateService.clearOpenNotificationSnapshot(state, snapshot)) {
                        log.warn("开仓通知恢复已入队，但快照清理发生状态冲突 instanceId={} positionId={}",
                            state.getInstanceId(), state.getPositionId());
                    }
                } catch (Exception ex) {
                    log.error("开仓通知快照恢复失败，保留原事实供后续重试 instanceId={} positionId={}",
                        state.getInstanceId(), state.getPositionId(), ex);
                }
            }
            afterId = batch.getLast().getId();
            if (batch.size() < 50) {
                return;
            }
        }
    }
}
