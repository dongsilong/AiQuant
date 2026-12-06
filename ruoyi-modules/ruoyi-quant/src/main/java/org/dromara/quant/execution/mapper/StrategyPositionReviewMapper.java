package org.dromara.quant.execution.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * Two-person strategy position review case CAS. Review decisions never clear recovery gates.
 */
@Mapper
public interface StrategyPositionReviewMapper {
    int request(@Param("caseId") long caseId, @Param("credentialId") long credentialId,
                @Param("instanceId") long instanceId, @Param("positionId") long positionId,
                @Param("cycleKey") String cycleKey, @Param("symbol") String symbol,
                @Param("reviewType") String reviewType, @Param("tradeId") Long tradeId,
                @Param("orderId") Long orderId, @Param("requesterId") long requesterId,
                @Param("evidenceHash") String evidenceHash, @Param("detailHash") String detailHash, @Param("superAdmin") boolean superAdmin);

    Map<String, Object> findCase(@Param("caseId") long caseId);

    int approve(@Param("caseId") long caseId, @Param("reviewerId") long reviewerId,
                @Param("evidenceHash") String evidenceHash, @Param("actorId") long actorId, @Param("superAdmin") boolean superAdmin);

    int reject(@Param("caseId") long caseId, @Param("reviewerId") long reviewerId,
               @Param("evidenceHash") String evidenceHash, @Param("actorId") long actorId, @Param("superAdmin") boolean superAdmin);

    int claimExecution(@Param("caseId") long caseId, @Param("actorId") long actorId,
                       @Param("claimToken") String claimToken, @Param("leaseSeconds") int leaseSeconds,
                       @Param("actorOwnerId") long actorOwnerId, @Param("superAdmin") boolean superAdmin);

    int completeExecution(@Param("caseId") long caseId, @Param("claimToken") String claimToken,
                         @Param("actorId") long actorId, @Param("resultHash") String resultHash,
                         @Param("actorOwnerId") long actorOwnerId, @Param("superAdmin") boolean superAdmin);

    int failExecution(@Param("caseId") long caseId, @Param("claimToken") String claimToken,
                      @Param("actorId") long actorId, @Param("error") String error,
                      @Param("evidenceHash") String evidenceHash,
                      @Param("actorOwnerId") long actorOwnerId, @Param("superAdmin") boolean superAdmin);

    int appendAudit(@Param("auditId") long auditId, @Param("caseId") long caseId,
                    @Param("actorId") long actorId, @Param("action") String action,
                    @Param("evidenceHash") String evidenceHash, @Param("detailHash") String detailHash);

    List<Map<String, Object>> listAudit(@Param("caseId") long caseId);
}
