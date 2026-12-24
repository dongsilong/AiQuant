package org.dromara.quant.strategy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StrategyPackageDependencyBoundaryTest {

    private static String withoutComments(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", "")
            .replaceAll("(?m)^\\s*//.*$", "");
    }

    private static final Set<String> COMMON_STRATEGY_PACKAGES = Set.of("controller", "domain", "mapper", "service", "spi");

    private static Map<String, Path> concreteStrategyPackages(Path strategySource) throws IOException {
        try (Stream<Path> directories = Files.list(strategySource)) {
            return directories.filter(Files::isDirectory)
                .filter(path -> !COMMON_STRATEGY_PACKAGES.contains(path.getFileName().toString()))
                .collect(Collectors.toMap(path -> path.getFileName().toString(), path -> path));
        }
    }

    @Test
    void infrastructureDoesNotDependOnConcreteStrategyImplementations() throws IOException {
        Path quantSource = Path.of("src/main/java/org/dromara/quant");
        Path strategySource = quantSource.resolve("strategy");
        assertTrue(Files.isDirectory(strategySource), "必须从 ruoyi-quant 模块根目录执行该架构测试");

        Map<String, Path> concretePackages = concreteStrategyPackages(strategySource);
        List<String> concretePrefixes = concretePackages.keySet().stream()
            .map(name -> "org.dromara.quant.strategy." + name + ".")
            .toList();
        List<Path> concreteRoots = new ArrayList<>(concretePackages.values());
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(quantSource)) {
            files.filter(file -> file.toString().endsWith(".java"))
                .filter(file -> concreteRoots.stream().noneMatch(file::startsWith))
                .forEach(file -> {
                    try {
                        String source = Files.readString(file)
                            .replaceAll("(?s)/\\*.*?\\*/", "")
                            .replaceAll("(?m)^\\s*//.*$", "");
                        for (String concretePrefix : concretePrefixes) {
                            if (source.contains(concretePrefix)) {
                                violations.add(quantSource.relativize(file) + " -> " + concretePrefix);
                            }
                        }
                    } catch (IOException exception) {
                        throw new java.io.UncheckedIOException(exception);
                    }
                });
        }

        assertTrue(violations.isEmpty(),
            () -> "通用基础设施不能依赖具体策略实现：" + String.join("; ", violations));
    }

    @Test
    void runtimeInternalStateIsOnlyUsedByRuntime() throws IOException {
        Path quantSource = Path.of("src/main/java/org/dromara/quant");
        Path runtimeSource = quantSource.resolve("runtime");
        List<String> internalTypes = List.of("org.dromara.quant.runtime.internal.",
            "org.dromara.quant.runtime.market.RuntimeDecisionState",
            "org.dromara.quant.runtime.protection.RuntimeProtectionState",
            "org.dromara.quant.runtime.telemetry.RuntimeTelemetryState");
        try (Stream<Path> files = Files.walk(quantSource)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java"))
                .filter(path -> !path.startsWith(runtimeSource)).toList()) {
                String source = withoutComments(Files.readString(file));
                assertFalse(internalTypes.stream().anyMatch(source::contains),
                    () -> "运行时内部共享状态不能被外部模块直接引用：" + quantSource.relativize(file));
            }
        }
    }

    @Test
    void runtimeSubsystemStateHasNoPublicFields() {
        for (Class<?> type : List.of(org.dromara.quant.runtime.internal.MarketRuntime.class,
            org.dromara.quant.runtime.market.RuntimeDecisionState.class,
            org.dromara.quant.runtime.protection.RuntimeProtectionState.class,
            org.dromara.quant.runtime.telemetry.RuntimeTelemetryState.class)) {
            assertTrue(type.getFields().length == 0, () -> type.getSimpleName() + " 必须通过所属包访问字段");
        }
    }

    @Test
    void runtimeExtensionBoundaryDoesNotExposePersistenceEntities() throws IOException {
        Path strategySource = Path.of("src/main/java/org/dromara/quant/strategy");
        List<Path> boundaryFiles = List.of(
            strategySource.resolve("spi/StrategyRuntimeExtension.java"),
            strategySource.resolve("spi/StrategyRuntimeDefinitionSnapshot.java"),
            strategySource.resolve("spi/StrategyRuntimeInstanceSnapshot.java"),
            strategySource.resolve("StrategyRuntimeExtensionCoordinator.java")
        );
        List<String> forbiddenTypes = List.of("QuantStrategy", "QuantStrategyInstance");
        for (Path file : boundaryFiles) {
            String source = withoutComments(Files.readString(file));
            for (String forbiddenType : forbiddenTypes) {
                assertFalse(source.contains(forbiddenType),
                    file + " 不得将持久化实体暴露到 Runtime 扩展边界：" + forbiddenType);
            }
        }
    }

    @Test
    void optionalStrategyCapabilitiesAreNotPartOfTheBasePluginContract() throws IOException {
        Path strategySource = Path.of("src/main/java/org/dromara/quant/strategy");
        String pluginContract = Files.readString(strategySource.resolve("StrategyPlugin.java"));

        for (String strategySpecificMethod : List.of(
            "referenceKlineLookbackBars(", "marketDataRequirement(", "requiresEntryMarketData(",
            "requiresFrozenProtectionFacts(", "initialTakeProfitTargetQuantity(", "snapshotPositionParams(",
            "legacyPositionParams(", "protectionPolicyVersion(", "frozenStopLossRatio(",
            "requiresEntryProtectionCleanup(", "evaluateExitAfterOpen(", "supportsStepProtection(",
            "reachedProtectionStep(", "positionPerformanceReturnRate(", "usesUnifiedProtection(",
            "usesMarkPriceProtection(", "protectionPrice(", "supportsSymbolStopLossProtection(",
            "protectionExitType(", "isFirstTakeProfitProtection(", "evaluateProtection(",
            "supportsSlopeTelemetry(", "evaluateSlope("
        )) {
            assertFalse(pluginContract.contains(strategySpecificMethod), strategySpecificMethod);
        }
    }

    @Test
    void concreteStrategyImplementationsAreContainedInTheirOwnPackages() throws IOException {
        Path strategySource = Path.of("src/main/java/org/dromara/quant/strategy");
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.list(strategySource)) {
            files.filter(file -> file.toString().endsWith(".java")).forEach(file -> {
                try {
                    String source = Files.readString(file)
                        .replaceAll("(?s)/\\*.*?\\*/", "")
                        .replaceAll("(?m)^\\s*//.*$", "");
                    if (source.matches("(?s).*\\bimplements\\s+[^;{]*StrategyPlugin.*")
                        || source.matches("(?s).*\\bimplements\\s+[^;{]*\\bStrategyRuntimeExtension\\b.*")) {
                        violations.add(strategySource.relativize(file).toString());
                    }
                } catch (IOException exception) {
                    throw new java.io.UncheckedIOException(exception);
                }
            });
        }

        assertTrue(violations.isEmpty(),
            () -> "具体策略实现必须位于独立子包：" + String.join("; ", violations));
    }


    @Test
    void concreteStrategyMapperXmlResourcesStayInsideTheirOwnPackages() throws IOException {
        Path strategySource = Path.of("src/main/java/org/dromara/quant/strategy");
        Path mapperResourceRoot = Path.of("src/main/resources/mapper/quant");
        Map<String, Path> strategyPackages = concreteStrategyPackages(strategySource);
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(mapperResourceRoot)) {
            files.filter(file -> file.toString().endsWith(".xml")).forEach(file -> {
                try {
                    String source = Files.readString(file).replaceAll("(?s)<!--.*?-->", "");
                    Path relative = mapperResourceRoot.relativize(file);
                    for (String packageName : strategyPackages.keySet()) {
                        String prefix = "org.dromara.quant.strategy." + packageName + ".";
                        if (source.contains(prefix) && !relative.startsWith(Path.of("strategy", packageName))) {
                            violations.add(relative + " -> " + prefix);
                        }
                    }
                } catch (IOException exception) {
                    throw new java.io.UncheckedIOException(exception);
                }
            });
        }
        assertTrue(violations.isEmpty(),
            () -> "具体策略 Mapper XML 必须保存在对应策略资源目录：" + String.join("; ", violations));
    }

    @Test
    void concreteStrategiesDoNotDependOnEachOther() throws IOException {
        Path strategySource = Path.of("src/main/java/org/dromara/quant/strategy");
        Map<String, Path> strategyPackages = concreteStrategyPackages(strategySource);
        List<String> violations = new ArrayList<>();

        for (Map.Entry<String, Path> strategy : strategyPackages.entrySet()) {
            List<String> otherPrefixes = strategyPackages.keySet().stream()
                .filter(other -> !other.equals(strategy.getKey()))
                .map(other -> "org.dromara.quant.strategy." + other + ".")
                .toList();
            try (Stream<Path> files = Files.walk(strategy.getValue())) {
                files.filter(file -> file.toString().endsWith(".java")).forEach(file -> {
                    try {
                        String source = withoutComments(Files.readString(file));
                        for (String otherPrefix : otherPrefixes) {
                            if (source.contains(otherPrefix)) {
                                violations.add(strategySource.relativize(file) + " -> " + otherPrefix);
                            }
                        }
                    } catch (IOException exception) {
                        throw new java.io.UncheckedIOException(exception);
                    }
                });
            }
        }

        assertTrue(violations.isEmpty(),
            () -> "具体策略之间不能相互依赖：" + String.join("; ", violations));
    }
    @Test
    void optionalStrategyCapabilityContractsAreLocatedInThePublicSpiPackage() {
        Path strategySource = Path.of("src/main/java/org/dromara/quant/strategy");
        Path spiSource = strategySource.resolve("spi");
        for (String contract : List.of(
            "StrategyMarketDataCapability.java",
            "StrategyPositionLifecyclePolicy.java",
            "StrategyPositionPerformancePolicy.java",
            "StrategyProtectionPolicy.java",
            "StrategyRuntimeExtension.java",
            "StrategyRuntimeInstanceContext.java"
        )) {
            assertTrue(Files.isRegularFile(spiSource.resolve(contract)), contract + " 必须位于 strategy.spi");
            assertFalse(Files.exists(strategySource.resolve(contract)), contract + " 不得留在 strategy 根包");
        }

        Path executionSpiSource = Path.of("src/main/java/org/dromara/quant/execution/spi");
        for (String contract : List.of(
            "StrategyRuntimeTradingAccess.java",
            "StrategyRuntimeExecutionCapability.java"
        )) {
            assertTrue(Files.isRegularFile(executionSpiSource.resolve(contract)),
                contract + " 必须位于 execution.spi");
            assertFalse(Files.exists(spiSource.resolve(contract)),
                contract + " 不得在 strategy.spi 保留重复定义");
        }

        Path protectionSpiSource = Path.of("src/main/java/org/dromara/quant/protection/spi");
        assertTrue(Files.isRegularFile(protectionSpiSource.resolve("StrategyProtectionCapability.java")),
            "StrategyProtectionCapability 必须位于 protection.spi");
        assertFalse(Files.exists(spiSource.resolve("StrategyProtectionCapability.java")),
            "StrategyProtectionCapability 不得在 strategy.spi 保留重复定义");
    }

    @Test
    void dualHedgeRuntimeDependsOnStrategyTradingContractInsteadOfExecutionImplementation() throws IOException {
        Path plugin = Path.of("src/main/java/org/dromara/quant/strategy/dualhedge/DualHedgeStrategyRuntimePlugin.java");
        String source = Files.readString(plugin);
        assertTrue(source.contains("StrategyRuntimeTradingAccess"), "双向策略必须通过策略 SPI 获取公共交易准备能力");
        assertFalse(source.contains("org.dromara.quant.execution.TradeExecutionApplicationService"),
            "策略运行时不得直接依赖公共交易应用服务实现");
    }

    @Test
    void concreteStrategyPluginsAreDiscoverableSpringComponents() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner =
            new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(StrategyPlugin.class));

        Set<BeanDefinition> candidates = scanner.findCandidateComponents("org.dromara.quant.strategy");
        List<String> missingComponentStereotype = new ArrayList<>();
        int topLevelPluginCount = 0;
        for (BeanDefinition candidate : candidates) {
            Class<?> pluginType = ClassUtils.forName(
                candidate.getBeanClassName(), getClass().getClassLoader());
            // 测试替身和辅助类型可能是嵌套类，不属于可独立注册的生产策略插件。
            if (pluginType.isMemberClass() || pluginType.isAnonymousClass() || pluginType.isLocalClass()) {
                continue;
            }
            topLevelPluginCount++;
            if (!AnnotatedElementUtils.hasAnnotation(pluginType, Component.class)) {
                missingComponentStereotype.add(candidate.getBeanClassName());
            }
        }

        assertTrue(topLevelPluginCount > 0, "策略包必须至少包含一个可发现的顶层 StrategyPlugin 实现");
        assertTrue(missingComponentStereotype.isEmpty(),
            () -> "策略插件必须使用 Spring 组件注解，以支持新增策略自动注册："
                + String.join("; ", missingComponentStereotype));
    }

    @Test
    void dualHedgeExecutionConsumersUsePublicExecutionContracts() throws IOException {
        Path strategyRoot = Path.of("src/main/java/org/dromara/quant/strategy");
        Map<String, String> executionContracts = Map.of(
            "dualhedge/hedge/service/DualHedgeOpenReservationConsumer.java", "StrategyRuntimeExecutionCapability",
            "dualhedge/hedge/service/DualHedgeCloseReservationConsumer.java", "StrategyRuntimeExecutionCapability",
            "dualhedge/hedge/service/DualHedgeProtectionCoordinator.java", "StrategyProtectionCapability"
        );
        for (Map.Entry<String, String> entry : executionContracts.entrySet()) {
            String source = Files.readString(strategyRoot.resolve(entry.getKey()));
            assertTrue(source.contains(entry.getValue()), entry.getKey() + " 必须依赖公共策略 SPI");
            assertFalse(source.contains("TradeExecutionApplicationService"),
                entry.getKey() + " 不得直接依赖公共执行应用服务实现");
        }

        Path executionService = Path.of("src/main/java/org/dromara/quant/execution/TradeExecutionApplicationService.java");
        assertTrue(Files.readString(executionService).contains("implements org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability"),
            "公共交易执行应用服务必须实现策略执行 SPI");
        assertTrue(Files.readString(executionService).contains("ExchangeCredentialAccess"),
            "统一执行服务必须实现公共交易所凭证访问端口");
        Path executionContract = Path.of("src/main/java/org/dromara/quant/execution/spi/StrategyRuntimeExecutionCapability.java");
        String contract = Files.readString(executionContract);
        for (String operation : List.of(
            "openByRuntime(", "closeByRuntime(", "cancelByRuntime(",
            "releaseClosedOpenReservationsForRuntime(", "requireOpenCapacityForRuntime(",
            "buildOpenReservedCommand(", "openReservedByRuntime(",
            "closeReservedByRuntime(", "queryPositionsForRuntime("
        )) {
            assertTrue(contract.contains(operation), operation + " 必须公开在策略执行契约中");
        }
        String tradingAccess = Files.readString(Path.of("src/main/java/org/dromara/quant/execution/spi/StrategyRuntimeTradingAccess.java"));
        assertFalse(tradingAccess.contains("TradingPreparationService"),
            "稳定交易准备契约不得暴露准备服务实现类型");
        for (String operation : List.of(
            "prepareOpenForRuntime(", "requireReadyForRuntime(", "requireCurrentPreparationForRuntime(",
            "retainPreparationForRuntime(", "releasePreparationForRuntime("
        )) {
            assertTrue(tradingAccess.contains(operation), operation + " 必须公开在公共交易准备契约中");
        }

        String runtimePlugin = Files.readString(strategyRoot.resolve("dualhedge/DualHedgeStrategyRuntimePlugin.java"));
        assertFalse(runtimePlugin.contains("TradingPreparationService"),
            "策略 Runtime 不得依赖交易准备服务实现或其内部类型");
        String cleanupRecovery = Files.readString(strategyRoot.resolve(
            "dualhedge/hedge/service/HedgeProtectionCleanupRecoveryService.java"));
        assertTrue(cleanupRecovery.contains("StrategyRuntimeExecutionCapability"));
        assertTrue(cleanupRecovery.contains("StrategyProtectionCapability"));
        assertFalse(cleanupRecovery.contains("TradeExecutionApplicationService"));
        assertFalse(cleanupRecovery.contains("ProtectionOrderService"));
        assertFalse(cleanupRecovery.contains("QuantCredential"));
        String openConsumer = Files.readString(strategyRoot.resolve("dualhedge/hedge/service/DualHedgeOpenReservationConsumer.java"));
        assertFalse(openConsumer.contains("TradingPreparationService"),
            "策略开仓消费者不得依赖交易准备服务实现或其内部类型");
        String entryRoundFactory = Files.readString(strategyRoot.resolve("dualhedge/hedge/service/DualHedgeEntryRoundFactory.java"));
        assertFalse(entryRoundFactory.contains("TradingPreparationService"),
            "双向入场轮次工厂不得依赖交易准备服务实现或其内部类型");
        String openingCoordinator = Files.readString(strategyRoot.resolve("dualhedge/hedge/service/QuantStrategyHedgeOpeningCoordinator.java"));
        assertFalse(openingCoordinator.contains("TradingPreparationService"),
            "双腿开仓协调器不得依赖交易准备服务实现或其内部类型");
        String runtimePreparation = Files.readString(Path.of("src/main/java/org/dromara/quant/execution/spi/RuntimeTradingPreparationSnapshot.java"));
        assertTrue(runtimePreparation.contains("record RuntimeTradingPreparationSnapshot("),
            "公共交易准备结果必须通过独立稳定 DTO 暴露");

        String runtimeTradingAccess = Files.readString(Path.of("src/main/java/org/dromara/quant/execution/spi/StrategyRuntimeTradingAccess.java"));
        assertTrue(runtimeTradingAccess.contains("RuntimeCredentialSnapshot requireRuntimeCredential("),
            "策略账户访问契约只能返回非敏感凭证快照");
        assertFalse(runtimeTradingAccess.contains("QuantCredential"),
            "策略账户访问契约不得暴露凭证实体");

        Path runtimeCredential = Path.of("src/main/java/org/dromara/quant/execution/spi/RuntimeCredentialSnapshot.java");
        String runtimeCredentialSource = Files.readString(runtimeCredential);
        assertTrue(runtimeCredentialSource.contains("record RuntimeCredentialSnapshot("),
            "策略运行时凭证必须使用独立快照 DTO");
        for (String sensitiveField : List.of("apiKey", "secretKey", "apiSecret", "signatureSecret")) {
            assertFalse(runtimeCredentialSource.contains(sensitiveField),
                "非敏感凭证快照不得暴露密钥字段：" + sensitiveField);
        }
        Map<String, Path> concretePackages = concreteStrategyPackages(strategyRoot);
        try (Stream<Path> strategyFiles = Files.walk(strategyRoot)) {
            assertFalse(strategyFiles.filter(file -> file.toString().endsWith(".java"))
                .filter(file -> concretePackages.values().stream().anyMatch(file::startsWith))
                .filter(file -> !file.startsWith(strategyRoot.resolve("klineslope/controller")))
                .anyMatch(file -> {
                    try {
                        String source = withoutComments(Files.readString(file));
                        return source.contains("QuantCredential") || source.contains("ExchangeCredentialAccess");
                    } catch (IOException exception) {
                        throw new java.io.UncheckedIOException(exception);
                    }
                }), "具体策略不得依赖包含密钥的凭证实体或交易所凭证访问端口");
        }

        String protectionContract = Files.readString(Path.of("src/main/java/org/dromara/quant/protection/spi/StrategyProtectionCapability.java"));
        for (String operation : List.of(
            "ensureMarginHardStop(", "syncStrategyProtections(",
            "isHardStopWorking(", "isSingleHardStopWorking(",
            "hasUnresolvedOrdersForStrategy(", "hasUnresolvedOrdersForInstances(",
            "recoverDispatchBeforeStrategyStart(", "prepareEntryProtectionCleanup(",
            "prepareLocalExit(", "quiesceCycleProtections(", "firstTakeProfitExecutedQuantity(",
            "confirmedFillSince(", "confirmedStep(", "cancelActiveProtectionOrders(",
            "cancelActiveProtectionOrdersForSymbol("
        )) {
            assertTrue(protectionContract.contains(operation), operation + " 必须公开在策略保护契约中");
        }
        Path slopeMonitor = Path.of("src/main/java/org/dromara/quant/strategy/klineslope/KlineSlopeMonitorService.java");
        String slopeMonitorSource = Files.readString(slopeMonitor);
        assertTrue(slopeMonitorSource.contains("RuntimeCredentialSnapshot"),
            "斜率监控只能接收非敏感凭证快照");
        assertFalse(slopeMonitorSource.contains("QuantCredential"),
            "斜率监控不得依赖含密钥的凭证实体");
        String slopeController = Files.readString(Path.of(
            "src/main/java/org/dromara/quant/strategy/klineslope/controller/StrategySlopeTelemetryController.java"));
        assertTrue(slopeController.contains("new RuntimeCredentialSnapshot("),
            "SSE 控制器完成账户访问校验后必须向策略监控传递非敏感凭证快照");

        Path protectionService = Path.of("src/main/java/org/dromara/quant/protection/ProtectionOrderService.java");
        assertTrue(Files.readString(protectionService).contains("implements StrategyProtectionCapability"),
            "公共保护服务必须实现策略保护 SPI");
    }

    @Test
    void runtimeExecutionUsesPublicDecisionAndNotificationCapabilities() throws IOException {
        String runtimeSource = commonRuntimeSource();
        assertTrue(runtimeSource.contains("StrategyDecisionLogCapability decisionLogs"),
            "策略运行时必须通过公共决策日志能力写入事件");
        assertTrue(runtimeSource.contains("StrategyTradeNotificationCapability notificationService"),
            "策略运行时必须通过公共交易通知能力发布生命周期事件");
        assertTrue(runtimeSource.contains("StrategyRuntimeExecutionCapability executionService"),
            "公共运行时必须通过执行能力接口调用交易执行");
        assertFalse(runtimeSource.contains("TradeExecutionApplicationService"),
            "公共运行时不得依赖统一交易执行应用服务实现");
        assertTrue(runtimeSource.contains("StrategyProtectionCapability protectionOrderService"),
            "公共运行时必须通过保护能力接口管理止盈止损和恢复");
        assertFalse(runtimeSource.contains("ProtectionOrderService"),
            "公共运行时不得依赖保护单服务实现");
        assertFalse(runtimeSource.contains("TradingPreparationService"),
            "公共运行时不得依赖交易准备服务实现或其内部类型");
        assertTrue(runtimeSource.contains("ExchangeCredentialFactory.from("),
            "交易所凭证转换应由公共交易所适配工厂承担");
        assertFalse(runtimeSource.contains("TradeDecisionLogService"),
            "策略运行时不得依赖决策日志服务实现或其静态工具方法");
        assertFalse(runtimeSource.contains("QuantTradeNotificationService"),
            "策略运行时不得依赖交易通知服务实现");

        Path execution = Path.of("src/main/java/org/dromara/quant/execution/TradeExecutionApplicationService.java");
        String executionSource = Files.readString(execution);
        assertTrue(executionSource.contains("StrategyDecisionLogCapability decisionLogs"),
            "统一交易执行服务必须通过公共决策日志能力记录人工交易");
        assertTrue(executionSource.contains("StrategyTradeNotificationCapability notificationService"),
            "统一交易执行服务必须通过公共通知能力发布人工交易事件");
        assertFalse(executionSource.contains("TradeDecisionLogService"),
            "统一交易执行服务不得依赖日志服务实现或其静态工具方法");
        assertFalse(executionSource.contains("QuantTradeNotificationService"),
            "统一交易执行服务不得依赖通知服务实现");
        assertFalse(executionSource.contains("reserveDualHedgeOpenCapacityForRuntime"),
            "公共执行应用服务不得暴露未使用的双向策略专属容量 API");

        Path protection = Path.of("src/main/java/org/dromara/quant/protection/ProtectionOrderService.java");
        assertTrue(Files.readString(protection).contains("StrategyDecisionLogCapability decisionLogs"),
            "公共保护单服务必须通过公共日志能力记录保护事实");
        String protectionSource = Files.readString(protection);
        assertTrue(protectionSource.contains("ExchangeCredentialAccess executionApplicationService"),
            "公共保护服务必须通过凭证访问端口获取交易所凭证");
        assertFalse(protectionSource.contains("TradeExecutionApplicationService"),
            "公共保护服务不得依赖统一执行应用服务实现");
        try (Stream<Path> strategyFiles = Files.walk(Path.of("src/main/java/org/dromara/quant/strategy"))) {
            assertFalse(strategyFiles.filter(file -> file.toString().endsWith(".java"))
                .anyMatch(file -> {
                    try {
                        return withoutComments(Files.readString(file)).contains("ExchangeCredentialAccess");
                    } catch (IOException exception) {
                        throw new java.io.UncheckedIOException(exception);
                    }
                }), "具体策略不得依赖公共交易所凭证访问端口");
        }

        Path decisionService = Path.of("src/main/java/org/dromara/quant/decision/TradeDecisionLogService.java");
        assertTrue(Files.readString(decisionService).contains("implements org.dromara.quant.decision.spi.StrategyDecisionLogCapability"),
            "异步决策日志服务必须实现公共日志能力");
        String decisionServiceSource = Files.readString(decisionService);
        assertTrue(decisionServiceSource.contains("StrategyTradeNotificationCapability notifications"),
            "异步日志服务的丢失告警必须通过通知能力发送");
        String decisionSupport = Files.readString(Path.of("src/main/java/org/dromara/quant/decision/TradeDecisionLogSupport.java"));
        assertTrue(decisionSupport.contains("safeReason(") && decisionSupport.contains("withPlannedQuantityAndNotional("),
            "日志安全原因和计划金额格式化必须独立于日志服务实现");
        Path notificationService = Path.of("src/main/java/org/dromara/quant/notification/QuantTradeNotificationService.java");
        assertTrue(Files.readString(notificationService).contains("implements StrategyTradeNotificationCapability"),
            "通知 Outbox 服务必须实现公共通知能力");

        String decisionContract = Files.readString(Path.of("src/main/java/org/dromara/quant/decision/spi/StrategyDecisionLogCapability.java"));
        for (String operation : List.of("record(", "order(", "protection(")) {
            assertTrue(decisionContract.contains(operation), operation + " 必须公开在公共决策日志契约中");
        }
        String notificationContract = Files.readString(Path.of("src/main/java/org/dromara/quant/notification/spi/StrategyTradeNotificationCapability.java"));
        assertFalse(notificationContract.contains("QuantCredential"),
            "策略通知契约不得暴露包含 API Key/Secret 的凭证实体");
        assertTrue(notificationContract.contains("Long credentialId"),
            "策略通知契约只接受非敏感凭证 ID");
        for (String operation : List.of(
            "notifyOpen(", "notifyClosePaper(", "notifyCloseByOrder(", "notifyCloseByOrderDeferred(",
            "notifyCloseByProtectionOrders(", "notifyCloseByStrategyOrder(",
            "notifyPositionReconciliation(", "notifyLiveBlocked("
        )) {
            assertTrue(notificationContract.contains(operation), operation + " 必须公开在公共交易通知契约中");
        }
    }

    @Test
    void commonRuntimeDoesNotContainConcreteStrategyIdentifiers() throws IOException {
        String source = withoutComments(commonRuntimeSource());
        for (String strategyIdentifier : List.of(
            "kline_slope_rate", "dual_hedge_slope",
            "KlineSlopeRateStrategy", "DualHedgeStrategy",
            "entryMaDirectionFilterEnabled", "MA5/MA7"
        )) {
            assertFalse(source.contains(strategyIdentifier),
                "公共运行时不得包含具体策略标识或实现名称：" + strategyIdentifier);
        }
    }

    private String commonRuntimeSource() throws IOException {
        Path runtimePackage = Path.of("src/main/java/org/dromara/quant/runtime");
        StringBuilder source = new StringBuilder();
        try (var paths = Files.walk(runtimePackage)) {
            for (Path path : paths.filter(path -> path.toString().endsWith(".java")).toList()) {
                source.append(Files.readString(path)).append('\n');
            }
        }
        return source.toString();
    }

    @Test
    void hedgePositionStateTransitionsAreOwnedByTheDualHedgePackage() throws IOException {
        Path commonStateService = Path.of("src/main/java/org/dromara/quant/runtime/service/StrategyPositionStateService.java");
        String commonSource = withoutComments(Files.readString(commonStateService));
        for (String operation : List.of(
            "prepareHedgeLegOpen(", "failUnexecutedHedgeLegOpen(", "confirmHedgeLegOpen(", "reserveHedgeLegClose(", "settleConfirmedHedgeLegClose("
        )) {
            assertFalse(commonSource.contains(operation),
                "公共持仓状态服务不得实现双腿专属状态转换：" + operation);
        }

        Path hedgeStateService = Path.of(
            "src/main/java/org/dromara/quant/strategy/dualhedge/hedge/service/DualHedgePositionStateService.java");
        assertTrue(Files.isRegularFile(hedgeStateService), "双向策略必须拥有独立的持仓状态转换服务");
        String hedgeSource = Files.readString(hedgeStateService);
        for (String operation : List.of(
            "prepareHedgeLegOpen(", "failUnexecutedHedgeLegOpen(", "confirmHedgeLegOpen(",
            "reserveHedgeLegClose(", "settleConfirmedHedgeLegClose("
        )) {
            assertTrue(hedgeSource.contains(operation), operation + " 必须由双向策略专属服务实现");
        }
    }

    @Test
    void hedgePositionStateMapperAndXmlAreOwnedByTheDualHedgePackage() throws IOException {
        Path commonMapper = Path.of("src/main/java/org/dromara/quant/runtime/mapper/QuantStrategyPositionStateMapper.java");
        String commonMapperSource = withoutComments(Files.readString(commonMapper));
        Path commonMapperXml = Path.of("src/main/resources/mapper/quant/QuantStrategyPositionStateMapper.xml");
        String commonMapperXmlSource = Files.readString(commonMapperXml);
        for (String operation : List.of("reserveHedgeLegClose(", "settleConfirmedHedgeLegClose(")) {
            assertFalse(commonMapperSource.contains(operation),
                "公共持仓 Mapper 不得暴露双腿专属操作：" + operation);
            assertFalse(commonMapperXmlSource.contains("id=\"" + operation.substring(0, operation.length() - 1) + "\""),
                "公共持仓 Mapper XML 不得包含双腿专属 SQL：" + operation);
        }

        Path hedgeMapper = Path.of(
            "src/main/java/org/dromara/quant/strategy/dualhedge/hedge/mapper/QuantStrategyHedgePositionStateMapper.java");
        Path hedgeMapperXml = Path.of(
            "src/main/resources/mapper/quant/strategy/dualhedge/hedge/QuantStrategyHedgePositionStateMapper.xml");
        assertTrue(Files.isRegularFile(hedgeMapper), "双向策略必须拥有专属持仓状态 Mapper");
        assertTrue(Files.isRegularFile(hedgeMapperXml), "双向策略专属 Mapper XML 必须位于策略资源目录");
        String hedgeMapperSource = Files.readString(hedgeMapper);
        String hedgeMapperXmlSource = Files.readString(hedgeMapperXml);
        assertTrue(hedgeMapperXmlSource.contains(
            "org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgePositionStateMapper"),
            "双向策略 Mapper XML namespace 必须指向策略专属 Mapper");
        for (String operation : List.of("reserveHedgeLegClose(", "settleConfirmedHedgeLegClose(")) {
            assertTrue(hedgeMapperSource.contains(operation), operation + " 必须由双向策略 Mapper 暴露");
            assertTrue(hedgeMapperXmlSource.contains("id=\"" + operation.substring(0, operation.length() - 1) + "\""),
                operation + " 必须由双向策略 Mapper XML 实现");
        }
    }

    @Test
    void hedgeCloseCallersDoNotInvokeGenericPositionStateTransitions() throws IOException {
        Path openingCoordinator = Path.of(
            "src/main/java/org/dromara/quant/strategy/dualhedge/hedge/service/QuantStrategyHedgeOpeningCoordinator.java");
        String openingSource = withoutComments(Files.readString(openingCoordinator));
        assertTrue(openingSource.contains("positionStateService.prepareHedgeLegOpen("));
        assertTrue(openingSource.contains("positionStateService.failUnexecutedHedgeLegOpen("));

        Path closeService = Path.of(
            "src/main/java/org/dromara/quant/strategy/dualhedge/hedge/service/QuantStrategyHedgeCloseService.java");
        Path settlement = Path.of(
            "src/main/java/org/dromara/quant/strategy/dualhedge/hedge/service/QuantStrategyHedgeCloseSettlementCoordinator.java");
        String closeSource = withoutComments(Files.readString(closeService));
        String settlementSource = withoutComments(Files.readString(settlement));
        assertFalse(closeSource.contains("positionStateService.reserveHedgeLegClose("),
            "双向平仓意图必须调用双向策略专属状态服务");
        assertFalse(settlementSource.contains("positionStateService.settleConfirmedHedgeLegClose("),
            "双向平仓结算必须调用双向策略专属状态服务");
        assertTrue(closeSource.contains("hedgePositionStateService.reserveHedgeLegClose("));
        assertTrue(settlementSource.contains("hedgePositionStateService.settleConfirmedHedgeLegClose("));
    }


    @Test
    void concreteStrategyMapperXmlDoesNotReferenceOtherStrategyNamespaces() throws IOException {
        Path strategySource = Path.of("src/main/java/org/dromara/quant/strategy");
        Path mapperResourceRoot = Path.of("src/main/resources/mapper/quant/strategy");
        Map<String, Path> concretePackages = concreteStrategyPackages(strategySource);
        List<String> violations = new ArrayList<>();

        for (String owner : concretePackages.keySet()) {
            Path ownerResources = mapperResourceRoot.resolve(owner);
            if (!Files.isDirectory(ownerResources)) {
                continue;
            }
            List<String> forbiddenNamespaces = concretePackages.keySet().stream()
                .filter(name -> !name.equals(owner))
                .map(name -> "org.dromara.quant.strategy." + name + ".")
                .toList();
            try (Stream<Path> files = Files.walk(ownerResources)) {
                files.filter(file -> file.toString().endsWith(".xml")).forEach(file -> {
                    try {
                        String source = Files.readString(file).replaceAll("(?s)<!--.*?-->", "");
                        for (String forbiddenNamespace : forbiddenNamespaces) {
                            if (source.contains(forbiddenNamespace)) {
                                violations.add(mapperResourceRoot.relativize(file) + " -> " + forbiddenNamespace);
                            }
                        }
                    } catch (IOException exception) {
                        throw new java.io.UncheckedIOException(exception);
                    }
                });
            }
        }

        assertTrue(violations.isEmpty(),
            () -> "具体策略 Mapper XML 不得引用其他策略的 Mapper namespace：" + String.join("; ", violations));
    }

}
