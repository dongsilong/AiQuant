package org.dromara.quant.notification.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.notification.domain.QuantNotificationEvent;

/**
 * 已确认交易通知事件事实 Mapper。
 */
@Mapper
public interface QuantNotificationEventMapper extends BaseMapperPlus<QuantNotificationEvent, QuantNotificationEvent> {
}
