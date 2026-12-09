package org.dromara.quant.strategy.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.ProtectionOrderService;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 双向轮次两条持仓腿的硬止损协调入口。
 * 每条腿仍由公共 ProtectionOrderService 独立创建、恢复和核实。
 */
@Service
@RequiredArgsConstructor
public class DualHedgeProtectionCoordinator {

    public record ProtectionResult(Long roundId, boolean longProtected, boolean shortProtected) {
        public boolean ready() {
            return longProtected && shortProtected;
        }
    }

    private final DualHedgeProtectionPositionResolver positionResolver;
    private final ProtectionOrderService protectionOrderService;
    private final StrategyPositionStateService positionStateService;

    @Transactional(rollbackFor = Exception.class)
    public ProtectionResult ensureBothHardStops(Long roundId, boolean live) {
        if (roundId == null) {
            throw new IllegalArgumentException("双向保护缺少有效轮次");
        }
        if (!live) {
            throw new IllegalArgumentException("双向交易所硬止损协调仅接受 TESTNET/LIVE 交易所模式");
        }

        DualHedgeProtectionPositionResolver.ProtectionPosition longFacts = positionResolver.requireProtectionPosition(roundId, "LONG");
        QuantPosition longPosition = longFacts.position();
        try {
            protectionOrderService.ensureMarginHardStop(longPosition.getCredentialId(), longPosition, longFacts.marginLossRatio(), true);
            if (!protectionOrderService.isHardStopWorking(longPosition.getCredentialId(), longPosition)) {
                throw new IllegalStateException("双向策略 LONG 腿硬止损尚未确认，轮次保持保护阻断");
            }
        } catch (RuntimeException ex) {
            positionStateService.updateProtectionRecoveryState(longFacts.stateId(), true, false);
            throw ex;
        }

        DualHedgeProtectionPositionResolver.ProtectionPosition shortFacts = positionResolver.requireProtectionPosition(roundId, "SHORT");
        QuantPosition shortPosition = shortFacts.position();
        try {
            protectionOrderService.ensureMarginHardStop(shortPosition.getCredentialId(), shortPosition, shortFacts.marginLossRatio(), true);
            if (!protectionOrderService.isHardStopWorking(shortPosition.getCredentialId(), shortPosition)) {
                throw new IllegalStateException("双向策略 SHORT 腿硬止损尚未确认，轮次保持保护阻断");
            }
        } catch (RuntimeException ex) {
            positionStateService.updateProtectionRecoveryState(shortFacts.stateId(), true, false);
            throw ex;
        }

        return new ProtectionResult(roundId, true, true);
    }
}
