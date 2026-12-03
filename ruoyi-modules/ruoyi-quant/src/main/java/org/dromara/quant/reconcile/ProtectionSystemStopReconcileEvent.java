package org.dromara.quant.reconcile;

import org.dromara.quant.exchange.ExchangeGateway;

import java.util.List;

/**
 * 账户级保护单对账完成后的系统整仓止损数量协调事件。
 */
public record ProtectionSystemStopReconcileEvent(
    Long credentialId,
    ExchangeGateway.Credential credential,
    String symbol,
    List<ExchangeGateway.ProtectionOrderSnapshot> snapshots
) {
    public ProtectionSystemStopReconcileEvent {
        snapshots = snapshots == null ? List.of() : List.copyOf(snapshots);
    }
}
