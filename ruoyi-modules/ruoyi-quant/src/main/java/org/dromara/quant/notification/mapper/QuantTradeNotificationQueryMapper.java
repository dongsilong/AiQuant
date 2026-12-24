package org.dromara.quant.notification.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 交易通知相关的跨表查询及快照 SQL。
 * 单表实体 CRUD 仍使用对应的 MyBatis-Plus BaseMapper。
 */
@Mapper
public interface QuantTradeNotificationQueryMapper {

    List<Long> selectActiveAdminUserIds();

    int updateIncompleteCloseEquity(@Param("credentialId") Long credentialId,
                                    @Param("symbol") String symbol,
                                    @Param("orderId") Long orderId,
                                    @Param("closingEquity") java.math.BigDecimal closingEquity,
                                    @Param("walletBalance") java.math.BigDecimal walletBalance,
                                    @Param("unrealizedPnl") java.math.BigDecimal unrealizedPnl,
                                    @Param("captureSource") String captureSource,
                                    @Param("closeEventTime") LocalDateTime closeEventTime,
                                    @Param("accountUpdateTransactionTime") LocalDateTime accountUpdateTransactionTime,
                                    @Param("exchangeEventTime") LocalDateTime exchangeEventTime,
                                    @Param("streamReceivedAt") LocalDateTime streamReceivedAt,
                                    @Param("restRequestTime") LocalDateTime restRequestTime,
                                    @Param("restResponseTime") LocalDateTime restResponseTime);

    int insertCloseEquityIfAbsent(@Param("credentialId") Long credentialId,
                                  @Param("symbol") String symbol,
                                  @Param("orderId") Long orderId,
                                  @Param("closingEquity") java.math.BigDecimal closingEquity,
                                  @Param("walletBalance") java.math.BigDecimal walletBalance,
                                  @Param("unrealizedPnl") java.math.BigDecimal unrealizedPnl,
                                  @Param("captureSource") String captureSource,
                                  @Param("closeEventTime") LocalDateTime closeEventTime,
                                  @Param("accountUpdateTransactionTime") LocalDateTime accountUpdateTransactionTime,
                                  @Param("exchangeEventTime") LocalDateTime exchangeEventTime,
                                  @Param("streamReceivedAt") LocalDateTime streamReceivedAt,
                                  @Param("restRequestTime") LocalDateTime restRequestTime,
                                  @Param("restResponseTime") LocalDateTime restResponseTime);

    List<Long> selectRecentCloseSnapshotCredentialIds();

    List<Map<String, Object>> selectRecentCloseSnapshotCandidates(@Param("credentialId") Long credentialId);

    int reactivateIncompleteCloseSnapshotTask(@Param("credentialId") Long credentialId,
                                              @Param("symbol") String symbol,
                                              @Param("orderId") Long orderId);

    Integer existsVerifiedCloseOrder(@Param("credentialId") Long credentialId,
                                     @Param("symbol") String symbol,
                                     @Param("orderId") Long orderId,
                                     @Param("clientOrderId") String clientOrderId);

    Integer existsCompleteCloseEquity(@Param("credentialId") Long credentialId,
                                      @Param("symbol") String symbol,
                                      @Param("orderId") Long orderId);

    /** 首次开仓成交必须由同一精确订单、执行意图和完整成交量共同证明。 */
    LocalDateTime selectVerifiedOpenFillTime(@Param("credentialId") Long credentialId,
                                             @Param("strategyId") Long strategyId,
                                             @Param("instanceId") Long instanceId,
                                             @Param("symbol") String symbol,
                                             @Param("orderId") Long orderId,
                                             @Param("clientOrderId") String clientOrderId,
                                             @Param("idempotencyKey") String idempotencyKey,
                                             @Param("direction") String direction,
                                             @Param("side") String side,
                                             @Param("quantity") java.math.BigDecimal quantity);

    /** Opening leverage from the exact close-order cycle, never current strategy configuration. */
    Integer selectCloseOpeningLeverage(@Param("credentialId") Long credentialId, @Param("symbol") String symbol,
                                       @Param("direction") String direction, @Param("orderIds") List<Long> orderIds,
                                       @Param("orderCount") int orderCount);

    Long selectCredentialOwnerId(@Param("credentialId") Long credentialId);

    int clearNotificationLastError(@Param("notificationId") Long notificationId);
}
