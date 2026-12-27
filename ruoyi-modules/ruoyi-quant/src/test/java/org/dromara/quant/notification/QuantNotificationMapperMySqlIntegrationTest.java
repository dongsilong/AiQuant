package org.dromara.quant.notification;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.dromara.quant.notification.mapper.QuantNotificationMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class QuantNotificationMapperMySqlIntegrationTest {
    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private String databaseName;
    private SqlSessionFactory sessionFactory;

    @BeforeEach
    void setUp() throws Exception {
        String sourceUrl = System.getenv("QUANT_MYSQL_URL");
        databaseName = "quant_notification_it_" + UUID.randomUUID().toString().replace("-", "");
        int query = sourceUrl.indexOf('?');
        int slash = sourceUrl.lastIndexOf('/', query < 0 ? sourceUrl.length() : query);
        String testUrl = sourceUrl.substring(0, slash + 1) + databaseName
            + (query < 0 ? "" : sourceUrl.substring(query));
        var admin = mysqlDataSource(sourceUrl);
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + databaseName);
        }

        dataSource = mysqlDataSource(testUrl);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
            CREATE TABLE quant_notification (
                id BIGINT NOT NULL PRIMARY KEY,
                status VARCHAR(16) NOT NULL,
                retry_count INT NOT NULL DEFAULT 0,
                sent_at DATETIME(3) NULL,
                next_retry_at DATETIME(3) NULL,
                last_error VARCHAR(1000) NULL,
                owner_token VARCHAR(36) NULL,
                lease_until DATETIME(3) NULL
            ) ENGINE=InnoDB
            """);

        var configuration = new org.apache.ibatis.session.Configuration(
            new Environment("quant-notification-mysql-test", new JdbcTransactionFactory(), dataSource));
        try (InputStream mapperXml = getClass().getClassLoader()
            .getResourceAsStream("mapper/quant/QuantNotificationMapper.xml")) {
            if (mapperXml == null) throw new IllegalStateException("未找到 QuantNotificationMapper.xml");
            new XMLMapperBuilder(mapperXml, configuration, "mapper/quant/QuantNotificationMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        sessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (databaseName == null) return;
        var admin = mysqlDataSource(System.getenv("QUANT_MYSQL_URL"));
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + databaseName);
        }
    }

    @Test
    void staleWorkerCannotOverwriteTheWorkerThatReclaimedItsLease() {
        jdbc.update("""
            INSERT INTO quant_notification
                (id, status, retry_count, owner_token, lease_until)
            VALUES (1, 'SENDING', 0, 'worker-a', DATE_SUB(NOW(3), INTERVAL 1 SECOND))
            """);

        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantNotificationMapper.class);
            assertEquals(1, mapper.claim(1L, "worker-b", LocalDateTime.now().plusMinutes(1)));

            assertEquals(0, mapper.updateClaimedFactPendingTask(1L, "worker-a", "SENT", 0,
                LocalDateTime.now(), null, null));
            var afterStaleWorker = jdbc.queryForMap(
                "SELECT status, owner_token FROM quant_notification WHERE id = 1");
            assertEquals("SENDING", afterStaleWorker.get("status"));
            assertEquals("worker-b", afterStaleWorker.get("owner_token"));

            assertEquals(1, mapper.updateClaimedFactPendingTask(1L, "worker-b", "SENT", 0,
                LocalDateTime.now(), null, null));
        }

        var completed = jdbc.queryForMap(
            "SELECT status, owner_token, lease_until FROM quant_notification WHERE id = 1");
        assertEquals("SENT", completed.get("status"));
        assertNull(completed.get("owner_token"));
        assertNull(completed.get("lease_until"));
    }

    @Test
    void expiredLeaseCannotBeCompletedEvenBeforeAnotherWorkerReclaimsIt() {
        jdbc.update("""
            INSERT INTO quant_notification
                (id, status, retry_count, owner_token, lease_until)
            VALUES (2, 'SENDING', 0, 'worker-a', DATE_SUB(NOW(3), INTERVAL 1 SECOND))
            """);

        try (var session = sessionFactory.openSession(true)) {
            var mapper = session.getMapper(QuantNotificationMapper.class);
            assertEquals(0, mapper.updateClaimedFactPendingTask(2L, "worker-a", "SENT", 0,
                LocalDateTime.now(), null, null));
        }

        var row = jdbc.queryForMap(
            "SELECT status, owner_token FROM quant_notification WHERE id = 2");
        assertEquals("SENDING", row.get("status"));
        assertEquals("worker-a", row.get("owner_token"));
    }

    private static DataSource mysqlDataSource(String url) {
        return new DriverManagerDataSource(url, System.getenv("QUANT_MYSQL_USER"),
            System.getenv("QUANT_MYSQL_PASSWORD"));
    }
}
