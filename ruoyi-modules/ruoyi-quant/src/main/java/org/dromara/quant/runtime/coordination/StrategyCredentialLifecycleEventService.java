package org.dromara.quant.runtime.coordination;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.util.function.BiConsumer;

/**
 * 管理凭证 Runtime 失效与禁用事件的跨节点通知。
 */
@Slf4j
@RequiredArgsConstructor
@Component
public class StrategyCredentialLifecycleEventService {
    private final RedissonClient redissonClient;

    private RTopic invalidationTopic;
    private RTopic disableTopic;
    private int invalidationListenerId = -1;
    private int disableListenerId = -1;

    public void start(BiConsumer<Long, Boolean> handler) {
        invalidationTopic = redissonClient.getTopic("quant:credential-runtime-invalidation");
        invalidationListenerId = invalidationTopic.addListener(Long.class,
            (channel, credentialId) -> handler.accept(credentialId, false));
        disableTopic = redissonClient.getTopic("quant:credential-runtime-disable");
        disableListenerId = disableTopic.addListener(Long.class,
            (channel, credentialId) -> handler.accept(credentialId, true));
    }

    public void publishInvalidation(Long credentialId) {
        publish(invalidationTopic, credentialId);
    }

    public void publishDisable(Long credentialId) {
        publish(disableTopic, credentialId);
    }

    private void publish(RTopic topic, Long credentialId) {
        try {
            if (topic != null) {
                topic.publish(credentialId);
            }
        } catch (RuntimeException ex) {
            log.error("凭证生命周期跨节点通知发送失败 credentialId={}；数据库版本轮询将负责兜底", credentialId, ex);
        }
    }

    public void close() {
        if (invalidationTopic != null && invalidationListenerId >= 0) {
            invalidationTopic.removeListener(invalidationListenerId);
            invalidationListenerId = -1;
        }
        if (disableTopic != null && disableListenerId >= 0) {
            disableTopic.removeListener(disableListenerId);
            disableListenerId = -1;
        }
    }
}
