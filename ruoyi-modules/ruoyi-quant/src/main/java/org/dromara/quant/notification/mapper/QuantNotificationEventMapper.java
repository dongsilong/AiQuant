package org.dromara.quant.notification.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.notification.domain.QuantNotificationEvent;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 已确认交易通知事件事实 Mapper。
 */
@Mapper
public interface QuantNotificationEventMapper extends BaseMapperPlus<QuantNotificationEvent, QuantNotificationEvent> {

    List<QuantNotificationEvent> selectPending(@Param("now") LocalDateTime now, @Param("limit") int limit);

    int claim(@Param("id") Long id, @Param("ownerToken") String ownerToken,
              @Param("leaseUntil") LocalDateTime leaseUntil, @Param("now") LocalDateTime now);

    int markOutboxed(@Param("id") Long id, @Param("ownerToken") String ownerToken,
                     @Param("now") LocalDateTime now);

    int markRetry(@Param("id") Long id, @Param("ownerToken") String ownerToken,
                  @Param("retryCount") int retryCount, @Param("nextRetryAt") LocalDateTime nextRetryAt,
                  @Param("lastError") String lastError, @Param("now") LocalDateTime now);
}
