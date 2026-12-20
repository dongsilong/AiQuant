package org.dromara.quant.strategy.spi;

import org.dromara.quant.strategy.StrategyPlugin;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 策略专属运行时扩展。实现类拥有自己的运行状态和资源，不进入公共单持仓 Runtime。
 *
 * <p>公共运行时只通过该通用接口分发生命周期事件，不依赖具体策略编码或实现类型。
 */
public interface StrategyRuntimeExtension extends StrategyPlugin {
    /** 初始化或刷新该策略自己的运行时；返回 true 表示该实例由扩展运行时接管。 */
    boolean ensureRuntime(StrategyRuntimeInstanceSnapshot instance, StrategyRuntimeDefinitionSnapshot strategy,
                          Map<String, Object> params);

    /**
     * 是否具备持续管理已有持仓的完整能力，包括保护、对账和恢复。
     * 默认不具备；只有完整实现该链路的生产扩展才能显式声明支持。
     */
    default boolean supportsPositionManagement() {
        return false;
    }

    /**
     * 是否可在首次申请 COMPUTE 租约尚未就绪时保留持仓管理并等待下一次监督重试。
     * 实现必须在所有新开仓入口独立校验有效租约，且不得把接管成功当作开仓就绪。
     */
    default boolean supportsDeferredEntryLease() {
        return false;
    }

    /**
     * 公共 Runtime 已完成账户、策略、交易对和实例准入判断后，将权限边界传递给扩展。
     * 禁止新开仓时，扩展必须显式实现保护模式；默认拒绝，不能回退到普通开仓路径。
     */
    default boolean ensureRuntime(StrategyRuntimeInstanceSnapshot instance, StrategyRuntimeDefinitionSnapshot strategy,
                                  Map<String, Object> params, RuntimeAdmission admission) {
        if (admission == null || !admission.allowPositionManagement() || !supportsPositionManagement()) {
            throw new IllegalStateException("独立策略扩展未声明持仓管理能力或未获持仓管理准入");
        }
        if (!admission.allowNewEntries()) {
            throw new IllegalStateException("独立策略扩展未实现禁止新开仓时的持仓管理模式");
        }
        return ensureRuntime(instance, strategy, params);
    }

    default boolean ensureRuntime(StrategyRuntimeInstanceSnapshot instance, StrategyRuntimeDefinitionSnapshot strategy,
                                  Map<String, Object> params, RuntimeAdmission admission,
                                  StrategyRuntimeInstanceContext context) {
        return ensureRuntime(instance, strategy, params, admission);
    }

    /**
     * 在首次创建实例上下文前执行策略专属持久化事实恢复。实现必须幂等、不得重发 UNKNOWN 订单；
     * 恢复无法确认时应保留阻断事实，由后续 inspectRuntimeAdmission 只读拒绝接管。
     * 默认空实现，普通策略行为不变。
     */
    default void recoverBeforeAdmission(StrategyRuntimeInstanceSnapshot instance, StrategyRuntimeDefinitionSnapshot strategy,
                                        Map<String, Object> params) {
    }

    /**
     * 在首次创建实例上下文前，由扩展提供自己的只读事实准入决策。
     * 默认扩展沿用公共交易开关；有策略专属恢复事实的扩展必须覆盖该方法。
     */
    default Optional<RuntimeAdmission> inspectRuntimeAdmission(Long instanceId, boolean tradingAllowed) {
        return Optional.of(new RuntimeAdmission(tradingAllowed, true));
    }

    record RuntimeAdmission(boolean allowNewEntries, boolean allowPositionManagement) {
    }

    /** 停止指定实例。非本扩展拥有的实例必须安全忽略。 */
    default void stopInstance(Long instanceId) {
    }

    /** 关闭该扩展持有的全部运行时。 */
    default void stopAll() {
    }

    /** 凭证身份变更或删除时，关闭引用旧凭证的运行时。 */
    default void invalidateCredential(Long credentialId) {
    }

    /** 凭证禁用时，按策略自身语义停止或转入保护模式。 */
    default void disableCredential(Long credentialId) {
    }

    /** 交易对运行开关关闭时停止该扩展对应的实例。 */
    default void setStrategySymbolRuntimeEnabled(Long strategySymbolId, boolean enabled) {
    }

    /** 监督周期结束后，仅清理不在数据库发现集合中的实例；集合内初始化失败的实例仍需保留以等待重试。 */
    default void retainOnly(Set<Long> discoveredInstanceIds) {
    }

    /** 返回本插件仍有未完成持久化事实、必须继续恢复保护的实例 ID。 */
    default Set<Long> unresolvedInstanceIds() {
        return Set.of();
    }

    /** 按策略定义身份检查该扩展持久化的未完成恢复事实。 */
    default boolean hasUnresolvedFactsForStrategy(Long strategyId) {
        if (!unresolvedInstanceIds().isEmpty()) {
            throw new IllegalStateException("策略扩展必须实现按策略身份的恢复事实查询，禁止忽略未完成事实");
        }
        return false;
    }

    /** 核对运行中凭证的生命周期版本。 */
    default void refreshCredentialVersions() {
    }

    /**
     * 周期性核验并管理指定实例已有持仓；不得在此入口创建新开仓。
     * 由扩展协调器按已接管的实例上下文逐个调用。
     */
    default void reconcileManagedPositions(Long instanceId) {
    }

    /** 恢复该策略已关闭持仓周期遗留的保护单；由公共调度器通过扩展协调器广播。 */
    default void recoverClosedProtectionCleanup() {
    }

    /** 续期扩展运行时持有的租约。 */
    default void renewActiveRuntimeLeases() {
    }

    /** COMPUTE 租约失效时停止该实例的新信号计算，但保留持仓保护管理。 */
    default void onComputeLeaseLost(Long instanceId) {
    }
}
