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
        List<Path> packages = List.of(
            QUANT_SOURCE.resolve("runtime"),
            QUANT_SOURCE.resolve("account"),
            QUANT_SOURCE.resolve("execution"),
            QUANT_SOURCE.resolve("exchange"),
            QUANT_SOURCE.resolve("market"),
            QUANT_SOURCE.resolve("protection"),
            QUANT_SOURCE.resolve("risk"),
            QUANT_SOURCE.resolve("reconcile")
        );
        for (Path sourcePackage : packages) {
            assertNoConcreteStrategyReference(sourcePackage, KLINE_SLOPE);
            assertNoConcreteStrategyReference(sourcePackage, DUAL_HEDGE);
        }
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
        assertTrue(!runtime.contains("klineslope") && !runtime.contains("dualhedge"),
            "公共运行时不得按具体策略编码分支");

        String coordinator = Files.readString(
            QUANT_SOURCE.resolve("strategy/StrategyRuntimeExtensionCoordinator.java"));
        assertTrue(coordinator.contains("pluginRegistry.runtimeExtensions()"),
            "生命周期协调器必须动态发现扩展，不能维护具体策略清单");
        assertTrue(coordinator.contains("catch (RuntimeException ex)"),
            "单个扩展异常不得中断其他扩展的生命周期处理");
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
            return Files.readString(sourceFile).contains(forbiddenPackage);
        } catch (IOException exception) {
            throw new IllegalStateException("无法读取源码文件: " + sourceFile, exception);
        }
    }
}
