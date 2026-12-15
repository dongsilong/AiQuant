package org.dromara.quant.runtime;

import org.junit.jupiter.api.Test;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class StrategyCredentialLifecycleEventServiceTest {

    @Test
    void publishesInvalidationAndDisableEventsAndRemovesListenersOnClose() {
        var redissonClient = mock(RedissonClient.class);
        var invalidationTopic = mock(RTopic.class);
        var disableTopic = mock(RTopic.class);
        when(redissonClient.getTopic("quant:credential-runtime-invalidation")).thenReturn(invalidationTopic);
        when(redissonClient.getTopic("quant:credential-runtime-disable")).thenReturn(disableTopic);

        var service = new StrategyCredentialLifecycleEventService(redissonClient);
        var handled = new AtomicReference<String>();
        service.start((credentialId, disabled) ->
            handled.set(credentialId + ":" + disabled));

        service.publishInvalidation(17L);
        service.publishDisable(23L);

        verify(invalidationTopic).publish(17L);
        verify(disableTopic).publish(23L);
        assertEquals(null, handled.get());

        service.close();

        verify(invalidationTopic).removeListener(0);
        verify(disableTopic).removeListener(0);
    }
}
