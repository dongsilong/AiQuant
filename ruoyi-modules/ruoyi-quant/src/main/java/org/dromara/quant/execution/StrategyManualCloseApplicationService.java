package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.strategy.domain.QuantStrategyAccount;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyAccountMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.strategy.service.QuantStrategyService;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * 策略实例定向人工平仓入口。
 * 所有账户/策略/交易对身份从服务端关联数据解析，不接受客户端指定。
 */
@RequiredArgsConstructor
@Service
public class StrategyManualCloseApplicationService {
    private final QuantStrategyInstanceMapper instanceMapper;
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final QuantStrategyAccountMapper strategyAccountMapper;
    private final QuantCredentialMapper credentialMapper;
    private final QuantSymbolMapper symbolMapper;
    private final QuantStrategyService strategyService;
    private final StrategyManualCloseReservationService reservationService;

    public StrategyManualCloseReservationResult reserve(StrategyManualCloseRequest request) {
        if (request == null || request.getInstanceId() == null || request.getQuantity() == null
            || request.getQuantity().signum() <= 0 || request.getIdempotencyKey() == null
            || request.getIdempotencyKey().isBlank()) {
            throw new ServiceException("策略人工平仓请求参数不完整");
        }

        QuantStrategyInstance instance = instanceMapper.selectById(request.getInstanceId());
        if (instance == null || instance.getStrategyId() == null || instance.getCredentialId() == null
            || instance.getStrategySymbolId() == null) {
            throw new ServiceException("策略实例不存在或实例关联信息不完整");
        }

        if (!"RUNNING".equals(instance.getStatus())) {
            throw new ServiceException("策略实例未运行，不能提交由 ActiveRuntime 消费的人工平仓命令");
        }

        var strategy = strategyService.get(instance.getStrategyId());
        QuantStrategySymbol strategySymbol = strategySymbolMapper.selectById(instance.getStrategySymbolId());
        if (strategySymbol == null || !Objects.equals(strategySymbol.getStrategyId(), instance.getStrategyId())
            || strategySymbol.getSymbolId() == null || !"0".equals(strategySymbol.getStatus())) {
            throw new ServiceException("策略实例交易对绑定不存在、已停用或归属不匹配");
        }

        QuantStrategyAccount accountBinding = strategyAccountMapper.selectOne(
            new LambdaQueryWrapper<QuantStrategyAccount>()
                .eq(QuantStrategyAccount::getStrategyId, instance.getStrategyId())
                .eq(QuantStrategyAccount::getCredentialId, instance.getCredentialId())
                .eq(QuantStrategyAccount::getStatus, "0"));
        if (accountBinding == null) {
            throw new ServiceException("策略实例未绑定有效交易账户");
        }

        QuantCredential credential = credentialMapper.selectById(instance.getCredentialId());
        Long userId = LoginHelper.getUserId();
        if (credential == null || !"0".equals(credential.getStatus())
            || (!LoginHelper.isSuperAdmin(userId) && !Objects.equals(userId, credential.getUserId()))) {
            throw new ServiceException("策略实例交易账户不存在、已禁用或无权访问");
        }

        QuantSymbol symbol = symbolMapper.selectById(strategySymbol.getSymbolId());
        if (symbol == null || !"0".equals(symbol.getStatus()) || symbol.getSymbol() == null
            || symbol.getSymbol().isBlank()) {
            throw new ServiceException("策略实例交易对不存在或不可交易");
        }

        var reservation = reservationService.reserve(credential.getId(), strategy.getId(), instance.getId(),
            symbol.getSymbol(), request.getQuantity(), request.getIdempotencyKey(), userId);
        return new StrategyManualCloseReservationResult(reservation.getId(), reservation.getExecutionStatus());
    }
}
