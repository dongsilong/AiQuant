package org.dromara.quant.execution.spi;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.ExecutionResult;
import org.dromara.quant.execution.OpenPositionCommand;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.market.AccountBalanceSnapshot;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * 独立策略运行时的公共交易执行能力。
 *
 * <p>策略负责生成并持久化交易意图、轮次和幂等身份；该契约负责把已领取的预留命令交给
 * 公共执行应用层。执行账本、风控、交易所请求和结果核实仍由公共执行层统一处理。</p>
 */
public interface StrategyRuntimeExecutionCapability extends StrategyRuntimeTradingAccess {

    /** 普通策略通过统一风控、容量占位和执行账本发起开仓。 */
    ExecutionResult openByRuntime(
        Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, BigDecimal price,
        int leverage, String marginMode, String idempotencyKey, Instant eventTime,
        Long credentialRuntimeVersion, Long computeEpoch
    );

    /** Local, non-persistent approval checked immediately before an MA order is sent. */
    ExecutionResult openGuardedByRuntime(
        Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, BigDecimal price,
        int leverage, String marginMode, String idempotencyKey, Instant eventTime,
        Long credentialRuntimeVersion, java.util.function.BooleanSupplier dispatchApproval
    );

    default ExecutionResult openByRuntime(
        Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, BigDecimal price,
        int leverage, String marginMode, String idempotencyKey
    ) {
        return openByRuntime(credentialId, strategyId, strategyInstanceId, symbol, side, positionSide,
            quantity, price, leverage, marginMode, idempotencyKey, null, null, null);
    }

    default ExecutionResult openByRuntime(
        Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, BigDecimal price,
        int leverage, String marginMode, String idempotencyKey, Instant eventTime
    ) {
        return openByRuntime(credentialId, strategyId, strategyInstanceId, symbol, side, positionSide,
            quantity, price, leverage, marginMode, idempotencyKey, eventTime, null, null);
    }

    default ExecutionResult openByRuntime(
        Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, BigDecimal price,
        int leverage, String marginMode, String idempotencyKey, Instant eventTime,
        Long credentialRuntimeVersion
    ) {
        return openByRuntime(credentialId, strategyId, strategyInstanceId, symbol, side, positionSide,
            quantity, price, leverage, marginMode, idempotencyKey, eventTime, credentialRuntimeVersion, null);
    }

    /** 普通策略通过统一持仓身份、风控和执行账本发起平仓。 */
    ExecutionResult closeByRuntime(
        Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, String idempotencyKey,
        Long credentialRuntimeVersion, BigDecimal paperClosePrice, Long paperPositionId,
        Long positionId, String positionCycleKey
    );

    default ExecutionResult closeByRuntime(
        Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, String idempotencyKey
    ) {
        return closeByRuntime(credentialId, strategyId, strategyInstanceId, symbol, side, positionSide,
            quantity, idempotencyKey, null, null, null, null, null);
    }

    default ExecutionResult closeByRuntime(
        Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, String idempotencyKey,
        Long credentialRuntimeVersion
    ) {
        return closeByRuntime(credentialId, strategyId, strategyInstanceId, symbol, side, positionSide,
            quantity, idempotencyKey, credentialRuntimeVersion, null, null, null, null);
    }

    default ExecutionResult closeByRuntime(
        Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, String idempotencyKey,
        Long credentialRuntimeVersion, BigDecimal paperClosePrice
    ) {
        return closeByRuntime(credentialId, strategyId, strategyInstanceId, symbol, side, positionSide,
            quantity, idempotencyKey, credentialRuntimeVersion, paperClosePrice, null, null, null);
    }

    default ExecutionResult closeByRuntime(
        Long credentialId, Long strategyId, Long strategyInstanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, String idempotencyKey,
        Long credentialRuntimeVersion, BigDecimal paperClosePrice, Long paperPositionId
    ) {
        return closeByRuntime(credentialId, strategyId, strategyInstanceId, symbol, side, positionSide,
            quantity, idempotencyKey, credentialRuntimeVersion, paperClosePrice, paperPositionId, null, null);
    }

    /** 撤销已确认身份的策略待处理订单。 */
    ExecutionResult cancelByRuntime(
        Long credentialId, String symbol, Long orderId, String clientOrderId, String idempotencyKey
    );


    /**
     * 根据已校验的策略开仓事实构建执行预留命令。凭证转换和密钥封装留在公共执行层。
     */
    OpenPositionCommand buildOpenReservedCommand(
        Long credentialId, Long strategyId, Long instanceId, String symbol,
        String side, String positionSide, BigDecimal quantity, BigDecimal price,
        int leverage, String marginMode, String idempotencyKey,
        ExchangeGateway.SymbolRule symbolRule, Long credentialRuntimeVersion,
        Long computeEpoch, Instant eventTime,
        OpenPositionCommand.ExecutionRuleSnapshot executionRuleSnapshot
    );

    /** 消费已经原子领取的 OPEN RESERVED，不创建第二份执行意图。 */
    ExecutionResult openReservedByRuntime(
        QuantExecutionRecord reservation, String positionSide, String claimToken,
        BigDecimal price, int leverage, String marginMode,
        Long credentialRuntimeVersion, Long computeEpoch, Instant eventTime,
        OpenPositionCommand.ExecutionRuleSnapshot executionRuleSnapshot
    );

    /** 消费双向策略先前共同准入的双腿容量预留，不重复依赖已被首腿成交失效的账户缓存。 */
    ExecutionResult openPreapprovedHedgeLegByRuntime(
        QuantExecutionRecord reservation, String positionSide, String claimToken,
        String siblingIdempotencyKey, BigDecimal price, int leverage, String marginMode,
        Long credentialRuntimeVersion, Long computeEpoch, Instant eventTime,
        OpenPositionCommand.ExecutionRuleSnapshot executionRuleSnapshot
    );

    /** 只读取得指定账户运行环境的交易规则，不依赖本地交易对镜像。 */
    ExchangeGateway.SymbolRule queryCloseQuantityRuleForRuntime(Long credentialId, String symbol);

    /** 精确补齐已确认策略订单的交易所成交事实与现有成交归属账本。 */
    /** Signals at or before this exchange-clock cutoff are not dispatchable. */
    java.time.Instant openSignalExpiryCutoffForRuntime(String runMode);

    final class OpenSignalExpiredException extends org.dromara.quant.risk.OpenCapacityService.CapacityBlockedException {
        public OpenSignalExpiredException() {
            super("开仓信号已过期，禁止按旧点位追单", false, true);
        }
    }

    int reconcileOrderFillsForRuntime(Long credentialId, String symbol, Long exchangeOrderId);

    /** Wake the existing execution recovery for one already reported FILLED hedge entry. */
    ExchangeGateway.OrderSnapshot recheckFilledHedgeOpenForRuntime(Long credentialId, Long instanceId, String symbol, String leg,
                                        String idempotencyKey, Long exchangeOrderId);

    /** Reuse only the exact terminal opening order just verified in this recovery pass. */
    int reconcileOrderFillsForRuntime(Long credentialId, String symbol, Long exchangeOrderId, ExchangeGateway.OrderSnapshot verifiedOpeningOrder);

    /** Opaque, read-only order and complete trade facts; no mutable ledger ownership on worker threads. */
    interface PreparedHedgeOpen { }

    PreparedHedgeOpen prepareHedgeOpenForRuntime(Long credentialId, Long instanceId, String symbol, String leg,
                                                String idempotencyKey, Long exchangeOrderId);

    int commitHedgeOpenForRuntime(PreparedHedgeOpen proof, Long credentialId, Long instanceId, String symbol,
                                 String leg, String idempotencyKey, Long exchangeOrderId);


    /** Optional single-pass position fact, usable only after the exact trade proof is committed. */
    default List<ExchangeGateway.PositionSnapshot> tryCommitPreparedHedgeOpenPositions(
            PreparedHedgeOpen proof, Long credentialId, Long instanceId, String symbol, String leg,
            String idempotencyKey, Long exchangeOrderId, Integer leverage) { return null; }

    /** 消费已经原子领取的 CLOSE RESERVED，不创建第二份执行意图。 */
    ExecutionResult closeReservedByRuntime(
        QuantExecutionRecord reservation, String direction, String claimToken,
        Long credentialRuntimeVersion, BigDecimal paperClosePrice
    );

    /** 关闭持仓后释放已确认关闭实例的旧开仓容量预留。 */
    void releaseClosedOpenReservationsForRuntime(
        Long credentialId, Long instanceId, String symbol, String runMode
    );

    /** 只读重试开仓容量校验，不派发订单或创建执行事实。 */
    void requireOpenCapacityForRuntime(
        Long credentialId, Long strategyId, Long instanceId, String symbol, String side,
        BigDecimal quantity, BigDecimal price, int leverage, String marginMode, String runMode,
        AccountBalanceSnapshot balance
    );

    /** 通过公共凭证校验和账户持仓快照合并服务读取全量持仓，不向策略暴露交易所密钥对象。 */
    List<ExchangeGateway.PositionSnapshot> queryPositionsForRuntime(Long credentialId);

    /** Scope final reduce-order verification to the same symbol, not a coalesced account-wide read. */
    List<ExchangeGateway.PositionSnapshot> queryClosePositionsForRuntime(Long credentialId, String symbol);

    /** 返回已提交到底层账户持仓表的完整账户快照，供需要绑定本地持仓ID的开仓恢复使用。 */
    List<ExchangeGateway.PositionSnapshot> reconcilePositionsForOpenRecovery(Long credentialId);
}
