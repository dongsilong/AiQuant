package org.dromara.quant.strategy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StrategyPackageDependencyBoundaryTest {

    private static final Set<String> INFRASTRUCTURE_PACKAGES = Set.of(
        "account", "config", "credential", "decision", "exchange", "execution", "finance",
        "market", "notification", "order", "paper", "position", "protection", "reconcile",
        "risk", "runtime", "security", "util", "controller", "strategy/domain", "strategy/mapper", "strategy/service"
    );

    private static final List<String> CONCRETE_STRATEGY_REFERENCES = List.of(
        "org.dromara.quant.strategy.klineslope.KlineSlopeRateStrategy",
        "org.dromara.quant.strategy.EmaCrossRateStrategy",
        "org.dromara.quant.strategy.realtimekline.RealtimeKlineMomentumStrategy",
        "org.dromara.quant.strategy.dualhedge.",
        "org.dromara.quant.strategy.dualhedge.hedge."
    );

    @Test
    void infrastructureDoesNotDependOnConcreteStrategyImplementations() throws IOException {
        Path quantSource = Path.of("src/main/java/org/dromara/quant");
        assertTrue(Files.isDirectory(quantSource), "必须从 ruoyi-quant 模块根目录执行该架构测试");

        List<String> violations = new ArrayList<>();
        for (String packageName : INFRASTRUCTURE_PACKAGES) {
            Path packagePath = quantSource.resolve(packageName);
            if (!Files.isDirectory(packagePath)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(packagePath)) {
                files.filter(file -> file.toString().endsWith(".java")).forEach(file -> {
                    try {
                        String source = Files.readString(file);
                        for (String forbiddenReference : CONCRETE_STRATEGY_REFERENCES) {
                            if (source.contains(forbiddenReference)) {
                                violations.add(quantSource.relativize(file) + " -> " + forbiddenReference);
                            }
                        }
                    } catch (IOException exception) {
                        throw new java.io.UncheckedIOException(exception);
                    }
                });
            }
        }

        assertTrue(violations.isEmpty(),
            () -> "通用基础设施不能依赖具体策略实现：" + String.join("; ", violations));
    }
    @Test
    void optionalStrategyCapabilitiesAreNotPartOfTheBasePluginContract() throws IOException {
        Path strategySource = Path.of("src/main/java/org/dromara/quant/strategy");
        String pluginContract = Files.readString(strategySource.resolve("StrategyPlugin.java"));
        String klineImplementation = Files.readString(strategySource.resolve("klineslope/KlineSlopeRateStrategy.java"));

        for (String strategySpecificMethod : List.of(
            "referenceKlineLookbackBars(", "marketDataRequirement(", "requiresEntryMarketData(",
            "requiresFrozenProtectionFacts(", "initialTakeProfitTargetQuantity(", "snapshotPositionParams(",
            "legacyPositionParams(", "protectionPolicyVersion(", "frozenStopLossRatio(",
            "requiresEntryProtectionCleanup(", "evaluateExitAfterOpen(", "supportsStepProtection(",
            "reachedProtectionStep(", "positionPerformanceReturnRate(", "usesUnifiedProtection(",
            "usesMarkPriceProtection(", "protectionPrice(", "supportsSymbolStopLossProtection(",
            "protectionExitType(", "isFirstTakeProfitProtection(", "evaluateProtection("
        )) {
            assertFalse(pluginContract.contains(strategySpecificMethod), strategySpecificMethod);
        }
        assertFalse(pluginContract.contains("supportsSlopeTelemetry"));
        assertFalse(pluginContract.contains("evaluateSlope("));
        assertTrue(klineImplementation.contains("implements StrategyPlugin, StrategyMarketDataCapability"));
        assertTrue(klineImplementation.contains("StrategySlopeTelemetry"));
        assertTrue(klineImplementation.contains("StrategyPositionLifecyclePolicy"));
        assertTrue(klineImplementation.contains("StrategyProtectionPolicy"));
        assertTrue(klineImplementation.contains("StrategyPositionPerformancePolicy"));
        String momentumImplementation = Files.readString(strategySource.resolve("realtimekline/RealtimeKlineMomentumStrategy.java"));
        assertTrue(momentumImplementation.contains("implements StrategyPlugin, StrategyProtectionPolicy"));
    }

    @Test
    void concreteStrategyImplementationsAreContainedInTheirOwnPackages() {
        Path strategySource = Path.of("src/main/java/org/dromara/quant/strategy");

        assertTrue(Files.isRegularFile(strategySource.resolve("klineslope/KlineSlopeRateStrategy.java")));
        assertTrue(Files.isRegularFile(strategySource.resolve("klineslope/KlineSlopeMonitorService.java")));
        assertTrue(Files.isRegularFile(strategySource.resolve("realtimekline/RealtimeKlineMomentumStrategy.java")));
        assertTrue(Files.isRegularFile(strategySource.resolve("dualhedge/DualHedgeStrategyRuntimePlugin.java")));
        assertTrue(Files.isRegularFile(strategySource.resolve("dualhedge/hedge/mapper/QuantStrategyHedgeRoundMapper.java")));

        assertFalse(Files.exists(strategySource.resolve("KlineSlopeRateStrategy.java")));
        assertFalse(Files.exists(strategySource.resolve("KlineSlopeMonitorService.java")));
        assertFalse(Files.exists(strategySource.resolve("RealtimeKlineMomentumStrategy.java")));
        assertFalse(Files.isDirectory(strategySource.resolve("hedge")));
    }

    @Test
    void concreteStrategiesDoNotDependOnEachOther() throws IOException {
        Path strategySource = Path.of("src/main/java/org/dromara/quant/strategy");
        assertTrue(Files.isDirectory(strategySource), "必须从 ruoyi-quant 模块根目录执行该架构测试");

        List<String> violations = new ArrayList<>();
        List<Path> klineFiles = List.of(
            strategySource.resolve("klineslope/KlineSlopeRateStrategy.java"),
            strategySource.resolve("klineslope/KlineSlopeMonitorService.java")
        );
        List<String> klineReferences = List.of(
            "org.dromara.quant.strategy.dualhedge.",
            "org.dromara.quant.strategy.dualhedge.hedge.",
            "org.dromara.quant.strategy.EmaCrossRateStrategy",
            "org.dromara.quant.strategy.realtimekline.RealtimeKlineMomentumStrategy"
        );
        for (Path file : klineFiles) {
            if (!Files.isRegularFile(file)) {
                continue;
            }
            String source = Files.readString(file);
            for (String forbiddenReference : klineReferences) {
                if (source.contains(forbiddenReference)) {
                    violations.add(strategySource.relativize(file) + " -> " + forbiddenReference);
                }
            }
        }

        Path realtimeStrategy = strategySource.resolve("realtimekline/RealtimeKlineMomentumStrategy.java");
        if (Files.isRegularFile(realtimeStrategy)) {
            String source = Files.readString(realtimeStrategy);
            for (String forbiddenReference : List.of(
                "org.dromara.quant.strategy.klineslope.",
                "org.dromara.quant.strategy.dualhedge."
            )) {
                if (source.contains(forbiddenReference)) {
                    violations.add(strategySource.relativize(realtimeStrategy) + " -> " + forbiddenReference);
                }
            }
        }

        List<String> dualHedgeReferences = List.of(
            "org.dromara.quant.strategy.klineslope.KlineSlopeRateStrategy",
            "org.dromara.quant.strategy.klineslope.KlineSlopeMonitorService",
            "org.dromara.quant.strategy.EmaCrossRateStrategy",
            "org.dromara.quant.strategy.realtimekline.RealtimeKlineMomentumStrategy"
        );
        for (String packageName : List.of("dualhedge")) {
            Path packagePath = strategySource.resolve(packageName);
            if (!Files.isDirectory(packagePath)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(packagePath)) {
                files.filter(file -> file.toString().endsWith(".java")).forEach(file -> {
                    try {
                        String source = Files.readString(file);
                        for (String forbiddenReference : dualHedgeReferences) {
                            if (source.contains(forbiddenReference)) {
                                violations.add(strategySource.relativize(file) + " -> " + forbiddenReference);
                            }
                        }
                    } catch (IOException exception) {
                        throw new java.io.UncheckedIOException(exception);
                    }
                });
            }
        }

        assertTrue(violations.isEmpty(),
            () -> "具体策略之间不能直接依赖：" + String.join("; ", violations));
    }

}
