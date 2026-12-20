package org.dromara.quant.account.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.dromara.quant.account.domain.vo.TerminalPositionLadderFacts;

import java.util.List;

@Mapper
public interface TerminalPositionLadderMapper {
    List<TerminalPositionLadderFacts> selectActive(@Param("credentialId") Long credentialId,
                                                    @Param("symbols") List<String> symbols);
}
