package org.dromara.quant.credential.mapper;

import org.dromara.common.mybatis.core.mapper.BaseMapperPlus;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.domain.vo.QuantCredentialVo;
import org.apache.ibatis.annotations.Param;

/**
 * 凭证数据访问。
 */
public interface QuantCredentialMapper extends BaseMapperPlus<QuantCredential, QuantCredentialVo> {
    int incrementRuntimeVersion(@Param("id") Long id);
}
