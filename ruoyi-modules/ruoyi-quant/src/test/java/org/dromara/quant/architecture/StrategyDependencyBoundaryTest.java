package org.dromara.quant.architecture;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 防止具体策略之间及公共运行层对具体策略实现形成反向依赖。
 *
 * <p>只检查生产源码，不约束测试代码中的测试替身和架构断言。
 */
class StrategyDependencyBoundaryTest {
    private static final Path QUANT_SOURCE = Path.of("src/main/java/org/dromara/quant");
    private static final String KLINE_SLOPE = "org.dromara.quant.strategy.klineslope";
    private static final String DUAL_HEDGE = "org.dromara.quant.strategy.dualhedge";

    @Test
    void concreteStrategiesMustNotDependOnEachOther() throws IOException {
        assertNoConcreteStrategyReference(QUANT_SOURCE.resolve("strategy/klineslope"), DUAL_HEDGE);
        assertNoConcreteStrategyReference(QUANT_SOURCE.resolve("strategy/dualhedge"), KLINE_SLOPE);
    }

    @Test
    void runtimeAndSharedInfrastructureMustNotDependOnConcreteStrategies() throws IOException {
        try (Stream<Path> packages = Files.list(QUANT_SOURCE)) {
            for (Path sourcePackage : packages
                .filter(Files::isDirectory)
                .filter(path -> !path.getFileName().toString().equals("strategy"))
                .toList()) {
                assertNoConcreteStrategyReference(sourcePackage, KLINE_SLOPE);
                assertNoConcreteStrategyReference(sourcePackage, DUAL_HEDGE);
                assertNoStrategyCodeReference(sourcePackage, "kline_slope_rate");
                assertNoStrategyCodeReference(sourcePackage, "dual_hedge_slope");
            }
        }
    }

    @Test
    void sharedStrategyApiMustNotDependOnConcreteStrategyImplementations() throws IOException {
        Path strategySource = QUANT_SOURCE.resolve("strategy");
        try (Stream<Path> files = Files.walk(strategySource)) {
            List<String> violations = files
                .filter(path -> path.toString().endsWith(".java"))
                .filter(path -> !path.startsWith(strategySource.resolve("klineslope")))
                .filter(path -> !path.startsWith(strategySource.resolve("dualhedge")))
                .filter(path -> containsReference(path, KLINE_SLOPE)
                    || containsReference(path, DUAL_HEDGE)
                    || containsReference(path, "kline_slope_rate")
                    || containsReference(path, "dual_hedge_slope"))
                .map(Path::toString)
                .toList();
            assertTrue(violations.isEmpty(),
                () -> "通用策略 API/其他策略实现不得依赖 Kline 或 Dual 具体实现: " + violations);
        }
    }

    @Test
    void sharedAdminControllerMustNotDependOnConcreteStrategyImplementation() throws IOException {
        String controller = Files.readString(QUANT_SOURCE.resolve("controller/QuantAdminController.java"));
        assertTrue(!controller.contains("KlineSlopeRateStrategy")
                && !controller.contains(KLINE_SLOPE)
                && !controller.contains(DUAL_HEDGE),
            "公共管理控制器不得依赖具体策略实现包");
        assertTrue(controller.contains("StrategyPluginRegistry")
                && controller.contains("maximumFavorableReturnRate"),
            "策略专属展示指标必须通过插件能力计算");
    }

    @Test
    void executionProjectionMustNotDependOnRuntimePersistence() throws IOException {
        Path projectionService = QUANT_SOURCE.resolve("execution/StrategyPositionProjectionService.java");
        String source = Files.readString(projectionService);
        assertTrue(!source.contains("org.dromara.quant.runtime"),
            "执行成交投影不得直接依赖运行态持久化实现");
        assertTrue(source.contains("StrategyPositionRuntimeProjection"),
            "执行成交投影必须通过运行态投影端口写入持仓视图");
    }

    @Test
    void runtimeLifecycleMustUseGenericExtensionCoordinator() throws IOException {
        String runtime = Files.readString(QUANT_SOURCE.resolve("runtime/StrategyRuntimeService.java"));
        assertTrue(runtime.contains("runtimeExtensionCoordinator.ensureRuntime(plugin"),
            "策略扩展启动必须通过通用生命周期协调器");
        assertTrue(runtime.contains("runtimeExtensionCoordinator.stopInstance(instanceId)"),
            "策略扩展停止必须通过通用生命周期协调器");
        assertTrue(runtime.contains("runtimeExtensionCoordinator.retainOnly(activeIds)"),
            "策略扩展清理必须使用统一活动实例集合");
        assertTrue(runtime.contains("runtimeExtensionCoordinator.renewActiveRuntimeLeases()"),
            "策略扩展租约续期必须通过通用生命周期协调器");
        assertTrue(!runtime.contains("klineslope") && !runtime.contains("dualhedge")
                && !runtime.contains("KlineSlopeRateStrategy"),
            "公共运行时不得引用具体策略包、实现类或按具体策略编码分支");
        assertTrue(runtime.contains("runtime.plugin.supportsMarketTelemetry()"),
            "公共运行时的 MARK 遥测必须通过插件能力契约判断");

        String supervision = runtime.substring(
            runtime.indexOf("public void supervise()"),
            runtime.indexOf("public void assertNoUnresolvedPluginState"));
        assertTrue(supervision.contains("catch (TradingReconciliationService.SnapshotSupersededException ex) {")
                && supervision.contains("// 保留实例，避免 retainOnly 将本轮暂时无法核验的持仓/保护运行时误判为失效。\n                activeIds.add(instance.getId());"),
            "持仓快照暂时失效时必须保留实例，等待下一轮监督核验");
        assertTrue(supervision.contains("catch (RuntimeException ex) {")
                && supervision.contains("// 初始化/刷新异常不等于实例已失效；保留本轮实例，由下一次监督重试。\n                // 这也覆盖不在普通 activeRuntimes 中的独立策略扩展运行时。\n                activeIds.add(instance.getId());"),
            "策略运行时初始化异常不得触发扩展运行时清理");

        String coordinator = Files.readString(
            QUANT_SOURCE.resolve("strategy/StrategyRuntimeExtensionCoordinator.java"));
        assertTrue(coordinator.contains("pluginRegistry.runtimeExtensions()"),
            "生命周期协调器必须动态发现扩展，不能维护具体策略清单");
        assertTrue(coordinator.contains("catch (RuntimeException ex)"),
            "单个扩展异常不得中断其他扩展的生命周期处理");
    }

    @Test
    void sharedLifecycleAndProtectionExecutionMustRemainStrategyAgnostic() throws IOException {
        String openLifecycle = Files.readString(
            QUANT_SOURCE.resolve("runtime/service/StrategyOpenLifecycleService.java"));
        String closeLifecycle = Files.readString(
            QUANT_SOURCE.resolve("runtime/service/StrategyCloseLifecycleService.java"));
        String protectionExecution = Files.readString(
            QUANT_SOURCE.resolve("protection/ProtectionOrderService.java"));

        for (String sharedSource : List.of(openLifecycle, closeLifecycle, protectionExecution)) {
            assertTrue(!sharedSource.contains(KLINE_SLOPE)
                    && !sharedSource.contains(DUAL_HEDGE)
                    && !sharedSource.contains("KlineSlopeRateStrategy")
                    && !sharedSource.contains("DualHedgeSlopeStrategy")
                    && !sharedSource.contains("kline_slope_rate")
                    && !sharedSource.contains("dual_hedge_slope"),
                "公共开仓/平仓生命周期与保护执行不得依赖具体策略实现");
        }

        String klinePlugin = Files.readString(
            QUANT_SOURCE.resolve("strategy/klineslope/KlineSlopeRateStrategy.java"));
        String dualHedgePlugin = Files.readString(
            QUANT_SOURCE.resolve("strategy/dualhedge/DualHedgeSlopeStrategy.java"));
        assertTrue(klinePlugin.contains("implements StrategyPlugin")
                && !klinePlugin.contains("implements StrategyRuntimeExtension"),
            "Kline 必须继续使用公共单持仓 Runtime，不得意外切换到独立扩展运行时");
        assertTrue(dualHedgePlugin.contains("implements StrategyRuntimeExtension"),
            "DualHedge 必须继续由独立运行时扩展接管");

        String dualOpen = Files.readString(
            QUANT_SOURCE.resolve("strategy/dualhedge/runtime/service/StrategyHedgeRoundExecutionService.java"));
        String dualClose = Files.readString(
            QUANT_SOURCE.resolve("strategy/dualhedge/runtime/service/DualHedgeLocalProtectionService.java"));
        assertTrue(dualOpen.contains("StrategyOpenLifecycleService")
                && dualClose.contains("StrategyCloseLifecycleService"),
            "DualHedge 开仓与平仓必须复用公共通知生命周期入口");
        assertTrue(dualOpen.contains("openLifecycleService.notifyOpen"),
            "DualHedge 已接受开仓必须进入公共开仓通知生命周期");
        assertTrue(dualClose.contains("closeLifecycleService.recordOrderFact")
                && dualClose.contains("closeLifecycleService.notifyCloseByOrder")
                && dualClose.contains("closeLifecycleService.notifyStrategyOrderClose"),
            "DualHedge 主动平仓及交易所保护退出必须记录订单事实并进入公共平仓通知生命周期");
        assertTrue(dualClose.indexOf("tradeLedgerVerifier.verify")
                < dualClose.indexOf("closeLifecycleService.notifyCloseByOrder"),
            "主动平仓通知必须晚于完整成交账本核验");
        assertTrue(dualClose.indexOf("protectionCycleCloseVerifier.verifyProtectionCycleClose")
                < dualClose.indexOf("closeLifecycleService.notifyStrategyOrderClose"),
            "交易所保护退出通知必须晚于当前持仓周期成交事实核验");
    }

    private static void assertNoStrategyCodeReference(Path sourcePackage, String forbiddenCode)
        throws IOException {
        assertTrue(Files.isDirectory(sourcePackage), "源码目录不存在: " + sourcePackage);
        try (Stream<Path> files = Files.walk(sourcePackage)) {
            List<String> violations = files
                .filter(path -> path.toString().endsWith(".java"))
                .filter(path -> containsReference(path, forbiddenCode))
                .map(Path::toString)
                .toList();
            assertTrue(violations.isEmpty(),
                () -> "公共基础设施发现具体策略编码依赖 " + forbiddenCode + ": " + violations);
        }
    }

    private static void assertNoConcreteStrategyReference(Path sourcePackage, String forbiddenPackage)
        throws IOException {
        assertTrue(Files.isDirectory(sourcePackage), "源码目录不存在: " + sourcePackage);
        try (Stream<Path> files = Files.walk(sourcePackage)) {
            List<String> violations = files
                .filter(path -> path.toString().endsWith(".java"))
                .filter(path -> containsReference(path, forbiddenPackage))
                .map(Path::toString)
                .toList();
            assertTrue(violations.isEmpty(),
                () -> "发现越界依赖 " + forbiddenPackage + ": " + violations);
        }
    }

    private static boolean containsReference(Path sourceFile, String forbiddenPackage) {
        try {
            String source = Files.readString(sourceFile);
            return source.contains(forbiddenPackage)
                || (KLINE_SLOPE.equals(forbiddenPackage) && source.contains("KlineSlopeRateStrategy"))
                || (DUAL_HEDGE.equals(forbiddenPackage)
                    && (source.contains("DualHedge") || source.contains("HedgeRound")));
        } catch (IOException exception) {
            throw new IllegalStateException("无法读取源码文件: " + sourceFile, exception);
        }
    }
}
