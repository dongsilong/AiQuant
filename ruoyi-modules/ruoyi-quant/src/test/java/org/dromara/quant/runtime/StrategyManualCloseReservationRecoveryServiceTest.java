package org.dromara.quant.runtime;

import org.dromara.quant.runtime.recovery.StrategyManualCloseReservationRecoveryService;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.junit.jupiter.api.Test;
import org.redisson.api.RTopic;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class StrategyManualCloseReservationRecoveryServiceTest {

    @Test
    void consumesLocallyWhenCrossNodeNotificationFails() {
        var redissonClient = mock(org.redisson.api.RedissonClient.class);
        var executionRecordService = mock(ExecutionRecordService.class);
        var topic = mock(RTopic.class);
        var record = new QuantExecutionRecord();
        record.setId(19L);
        record.setStrategyInstanceId(7L);
        when(executionRecordService.findById(19L)).thenReturn(record);
        doThrow(new IllegalStateException("redis unavailable")).when(topic).publish(19L);

        var service = new StrategyManualCloseReservationRecoveryService(redissonClient, executionRecordService);
        AtomicBoolean dispatched = new AtomicBoolean();
        ReflectionTestUtils.setField(service, "reservationTopic", topic);
        ReflectionTestUtils.setField(service, "recoveryExecutor", (java.util.concurrent.Executor) Runnable::run);
        ReflectionTestUtils.setField(service, "dispatcher", (java.util.function.BiPredicate<Long, Long>)
            (instanceId, executionRecordId) -> {
                assertTrue(instanceId.equals(7L));
                assertTrue(executionRecordId.equals(19L));
                dispatched.set(true);
                return true;
            });

        service.publishAndConsumeLocally(19L);

        assertTrue(dispatched.get());
        verify(topic).publish(19L);
        verify(executionRecordService).findById(19L);
        service.close();
    }

    @Test
    void ignoresMissingReservationId() {
        var redissonClient = mock(org.redisson.api.RedissonClient.class);
        var executionRecordService = mock(ExecutionRecordService.class);
        var topic = mock(RTopic.class);
        var service = new StrategyManualCloseReservationRecoveryService(redissonClient, executionRecordService);
        ReflectionTestUtils.setField(service, "reservationTopic", topic);
        ReflectionTestUtils.setField(service, "recoveryExecutor", (java.util.concurrent.Executor) Runnable::run);

        service.publishAndConsumeLocally(null);

        verifyNoInteractions(topic, executionRecordService);
        assertFalse(serviceRecoveryWasScheduled(service));
        service.close();
    }

    @Test
    void doesNotDispatchReservationWithoutStrategyInstanceIdentity() {
        var redissonClient = mock(org.redisson.api.RedissonClient.class);
        var executionRecordService = mock(ExecutionRecordService.class);
        var record = new QuantExecutionRecord();
        record.setId(23L);
        when(executionRecordService.findById(23L)).thenReturn(record);
        var service = new StrategyManualCloseReservationRecoveryService(redissonClient, executionRecordService);
        ReflectionTestUtils.setField(service, "recoveryExecutor", (java.util.concurrent.Executor) Runnable::run);
        var dispatched = new AtomicBoolean();
        ReflectionTestUtils.setField(service, "dispatcher", (java.util.function.BiPredicate<Long, Long>)
            (instanceId, executionRecordId) -> {
                dispatched.set(true);
                return true;
            });

        service.publishAndConsumeLocally(23L);

        assertFalse(dispatched.get());
        verify(executionRecordService).findById(23L);
        service.close();
    }

    private static boolean serviceRecoveryWasScheduled(StrategyManualCloseReservationRecoveryService service) {
        return ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(service, "recoveryRunning")).get();
    }
}
