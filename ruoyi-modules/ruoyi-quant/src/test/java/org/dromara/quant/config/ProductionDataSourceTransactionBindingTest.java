package org.dromara.quant.config;

import com.baomidou.dynamic.datasource.DynamicRoutingDataSource;
import com.baomidou.dynamic.datasource.spring.boot.autoconfigure.DynamicDataSourceAutoConfiguration;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.dromara.common.mybatis.config.MybatisPlusConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProductionDataSourceTransactionBindingTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(
            DynamicDataSourceAutoConfiguration.class,
            DataSourceAutoConfiguration.class,
            DataSourceTransactionManagerAutoConfiguration.class,
            MybatisPlusAutoConfiguration.class
        ))
        .withUserConfiguration(MybatisPlusConfig.class)
        .withPropertyValues(
            "spring.datasource.dynamic.primary=master",
            "spring.datasource.dynamic.strict=true",
            "spring.datasource.dynamic.datasource.master.type=com.zaxxer.hikari.HikariDataSource",
            "spring.datasource.dynamic.datasource.master.driver-class-name=org.h2.Driver",
            "spring.datasource.dynamic.datasource.master.url=jdbc:h2:mem:datasource-binding;DB_CLOSE_DELAY=-1",
            "spring.datasource.dynamic.datasource.master.username=sa",
            "spring.datasource.dynamic.datasource.master.password=",
            "mybatis-plus.mapperPackage=org.dromara.quant.datasourcebinding.mapper"
        );

    @Test
    void productionAutoConfigurationUsesOneDynamicDataSourceForMybatisAndTransactions() {
        contextRunner.run(context -> {
            assertTrue(context.isRunning(), () -> String.valueOf(context.getStartupFailure()));

            DynamicRoutingDataSource dynamicDataSource = context.getBean(DynamicRoutingDataSource.class);
            SqlSessionFactory sqlSessionFactory = context.getBean(SqlSessionFactory.class);
            PlatformTransactionManager transactionManager = context.getBean(PlatformTransactionManager.class);

            assertNotNull(dynamicDataSource.getDataSources().get("master"));
            assertSame(dynamicDataSource, sqlSessionFactory.getConfiguration().getEnvironment().getDataSource());
            assertInstanceOf(DataSourceTransactionManager.class, transactionManager);
            assertSame(dynamicDataSource, ((DataSourceTransactionManager) transactionManager).getDataSource());

            try (Connection connection = dynamicDataSource.getConnection()) {
                assertTrue(connection.isValid(1));
                assertTrue(connection.getMetaData().getURL().startsWith("jdbc:h2:mem:datasource-binding"));
            }
        });
    }
}
