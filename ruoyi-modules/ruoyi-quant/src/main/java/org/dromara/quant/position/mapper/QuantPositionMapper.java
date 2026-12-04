package org.dromara.quant.position.mapper;

import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.position.domain.QuantPosition;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * QuantPositionMapper，负责对应实体的 MyBatis-Plus 持久化操作。
 */
public interface QuantPositionMapper extends BaseMapperPlus<QuantPosition, QuantPosition> {

    @Update("UPDATE quant_position SET quantity = #{quantity}, entry_price = #{entryPrice}, mark_price = #{markPrice}, unrealized_pnl = #{unrealizedPnl}, margin = #{margin}, leverage = #{leverage}, updated_at = #{updatedAt} WHERE id = #{id} AND credential_id = #{credentialId} AND symbol = #{symbol} AND position_side = #{positionSide} AND quantity = #{expectedQuantity} AND updated_at <=> #{expectedUpdatedAt}")
    int updateVerifiedPartialPosition(@Param("id") Long id,
                                      @Param("credentialId") Long credentialId,
                                      @Param("symbol") String symbol,
                                      @Param("positionSide") String positionSide,
                                      @Param("expectedQuantity") BigDecimal expectedQuantity,
                                      @Param("expectedUpdatedAt") LocalDateTime expectedUpdatedAt,
                                      @Param("quantity") BigDecimal quantity,
                                      @Param("entryPrice") BigDecimal entryPrice,
                                      @Param("markPrice") BigDecimal markPrice,
                                      @Param("unrealizedPnl") BigDecimal unrealizedPnl,
                                      @Param("margin") BigDecimal margin,
                                      @Param("leverage") Integer leverage,
                                      @Param("updatedAt") LocalDateTime updatedAt);
    @org.apache.ibatis.annotations.Update("UPDATE quant_position SET quantity = #{quantity}, updated_at = #{updatedAt} WHERE id = #{id} AND credential_id = #{credentialId} AND symbol = #{symbol} AND position_side = #{positionSide} AND quantity = #{expectedQuantity} AND updated_at = #{expectedUpdatedAt}")
    int updatePositionQuantityIfUnchanged(@Param("id") Long id,
                                          @Param("credentialId") Long credentialId,
                                          @Param("symbol") String symbol,
                                          @Param("positionSide") String positionSide,
                                          @Param("expectedQuantity") BigDecimal expectedQuantity,
                                          @Param("expectedUpdatedAt") LocalDateTime expectedUpdatedAt,
                                          @Param("quantity") BigDecimal quantity,
                                          @Param("updatedAt") LocalDateTime updatedAt);
    @Update("UPDATE quant_position SET quantity = #{quantity}, entry_price = #{entryPrice}, mark_price = #{markPrice}, unrealized_pnl = #{unrealizedPnl}, liquidation_price = #{liquidationPrice}, margin = #{margin}, leverage = #{leverage}, updated_at = #{updatedAt} WHERE id = #{id} AND credential_id = #{credentialId} AND symbol = #{symbol} AND position_side = #{positionSide} AND quantity = #{expectedQuantity} AND updated_at <=> #{expectedUpdatedAt}")
    int updateExchangeSnapshotIfUnchanged(@Param("id") Long id,
                                          @Param("credentialId") Long credentialId,
                                          @Param("symbol") String symbol,
                                          @Param("positionSide") String positionSide,
                                          @Param("expectedQuantity") BigDecimal expectedQuantity,
                                          @Param("expectedUpdatedAt") LocalDateTime expectedUpdatedAt,
                                          @Param("quantity") BigDecimal quantity,
                                          @Param("entryPrice") BigDecimal entryPrice,
                                          @Param("markPrice") BigDecimal markPrice,
                                          @Param("unrealizedPnl") BigDecimal unrealizedPnl,
                                          @Param("liquidationPrice") BigDecimal liquidationPrice,
                                          @Param("margin") BigDecimal margin,
                                          @Param("leverage") Integer leverage,
                                          @Param("updatedAt") LocalDateTime updatedAt);

    @Update("UPDATE quant_position SET quantity = 0, unrealized_pnl = 0, updated_at = #{updatedAt} WHERE id = #{id} AND credential_id = #{credentialId} AND symbol = #{symbol} AND position_side = #{positionSide} AND quantity = #{expectedQuantity} AND updated_at <=> #{expectedUpdatedAt}")
    int markExchangePositionFlatIfUnchanged(@Param("id") Long id,
                                            @Param("credentialId") Long credentialId,
                                            @Param("symbol") String symbol,
                                            @Param("positionSide") String positionSide,
                                            @Param("expectedQuantity") BigDecimal expectedQuantity,
                                            @Param("expectedUpdatedAt") LocalDateTime expectedUpdatedAt,
                                            @Param("updatedAt") LocalDateTime updatedAt);
}
