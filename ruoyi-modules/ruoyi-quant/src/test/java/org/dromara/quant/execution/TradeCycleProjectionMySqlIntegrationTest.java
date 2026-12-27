package org.dromara.quant.execution;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.dromara.quant.account.TradeCycleAssembler;
import org.dromara.quant.account.mapper.TradeCycleMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class TradeCycleProjectionMySqlIntegrationTest {
    private DataSource dataSource;
    private String databaseName;
    private SqlSessionTemplate sqlSession;

    @BeforeEach
    void setUp() throws Exception {
        String sourceUrl = System.getenv("QUANT_MYSQL_URL");
        databaseName = "quant_cycle_it_" + UUID.randomUUID().toString().replace("-", "");
        int query = sourceUrl.indexOf('?');
        int slash = sourceUrl.lastIndexOf('/', query < 0 ? sourceUrl.length() : query);
        String testUrl = sourceUrl.substring(0, slash + 1) + databaseName
            + (query < 0 ? "" : sourceUrl.substring(query));
        var admin = mysqlDataSource(sourceUrl);
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + databaseName);
        }
        dataSource = mysqlDataSource(testUrl);
        createSchema(new JdbcTemplate(dataSource));

        var configuration = new org.apache.ibatis.session.Configuration(
            new Environment("trade-cycle-projection-mysql-test", new SpringManagedTransactionFactory(), dataSource));
        try (InputStream mapperXml = getClass().getClassLoader()
            .getResourceAsStream("mapper/quant/TradeCycleMapper.xml")) {
            if (mapperXml == null) throw new IllegalStateException("未找到 TradeCycleMapper.xml");
            new XMLMapperBuilder(mapperXml, configuration, "mapper/quant/TradeCycleMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(configuration);
        sqlSession = new SqlSessionTemplate(factory);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (databaseName == null) return;
        String sourceUrl = System.getenv("QUANT_MYSQL_URL");
        var admin = mysqlDataSource(sourceUrl);
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + databaseName);
        }
    }

    @Test
    void openingStrategyNamesRespectExactOpeningOwnershipAndPageGeneration() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("ALTER TABLE quant_order ADD strategy_id BIGINT NULL, ADD idempotency_key VARCHAR(128) NULL");
        jdbc.execute("ALTER TABLE quant_strategy_order_intent ADD client_order_id VARCHAR(80) NULL");
        jdbc.execute("CREATE TABLE quant_strategy (id BIGINT PRIMARY KEY,strategy_name VARCHAR(100) NOT NULL)");
        jdbc.execute("CREATE TABLE quant_strategy_fill_allocation (id BIGINT PRIMARY KEY, credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL, exchange_trade_id BIGINT NOT NULL, exchange_order_id BIGINT NOT NULL, strategy_id BIGINT NOT NULL, strategy_instance_id BIGINT NOT NULL, side VARCHAR(8), position_side VARCHAR(8), fill_role VARCHAR(8), position_cycle_key VARCHAR(64), allocated_qty DECIMAL(20,10), UNIQUE KEY uk_strategy_exchange_fill(credential_id,symbol,exchange_trade_id))");
        jdbc.update("INSERT INTO quant_strategy VALUES (1,'MA'),(2,'HEDGE')");
        jdbc.update("INSERT INTO quant_trade_cycle_scope(credential_id,symbol,active_projection_generation) VALUES(10,'BTCUSDT',2),(20,'BTCUSDT',2)");
        for (int cycle=1;cycle<=9;cycle++) {
            jdbc.update("INSERT INTO quant_trade_cycle(id,cycle_key,credential_id,symbol,projection_generation,position_side,status,reconstruction_source,reconciliation_status,opening_quantity,opening_notional,closing_quantity,closing_notional,remaining_quantity,commission_display,commission_by_asset,fill_count,created_at,updated_at) VALUES(?,?,?,'BTCUSDT',?,'LONG','CLOSED',?,'VERIFIED',2,200,2,200,0,'0','{}',2,NOW(),NOW())",cycle,"cycle"+cycle,cycle==9?20:10,cycle==8?1:2,cycle==7?"INFERRED":"EXCHANGE");
            for (int j=0;j<2;j++) {
                int trade=cycle*10+j;
                jdbc.update("INSERT INTO quant_trade_cycle_fill(id,cycle_id,credential_id,symbol,projection_generation,exchange_trade_id,exchange_order_id,allocation_seq,fill_role,position_side,allocated_quantity,price,trade_time,created_at) VALUES(?,?,?,'BTCUSDT',?,?,?,0,'OPEN','LONG',1,100,NOW(),NOW())",trade,cycle,cycle==9?20:10,cycle==8?1:2,trade,cycle*100+j);
                if(cycle==5) {
                    jdbc.update("INSERT INTO quant_order(credential_id,symbol,exchange_order_id,client_order_id,idempotency_key,side,position_side,reduce_only,close_position) VALUES(10,'BTCUSDT',?, ?,?,'BUY','LONG','0','0')",cycle*100+j,"terminal:manual"+trade,"terminal:manual"+trade);
                } else if(cycle!=4 && !(cycle==6 && j==1)) {
                    int strategy=cycle==3&&j==1?2:1;
                    jdbc.update("INSERT INTO quant_strategy_order_intent(credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,fill_role,exchange_side,position_cycle_key,client_order_id) VALUES(?,'BTCUSDT',?,?,?,'LONG','OPEN','BUY',?,?)",cycle==9?20:10,cycle*100+j,strategy,strategy+100,"source-"+cycle,"OPEN"+trade);
                    if(cycle!=2) jdbc.update("INSERT INTO quant_strategy_fill_allocation VALUES(?,?,'BTCUSDT',?,?,?,?, 'BUY','LONG','OPEN',?,1)",trade,cycle==9?20:10,trade,cycle*100+j,cycle==6?2:strategy,strategy+100,"source-"+cycle);
                }
            }
        }
        // A manual close must never change the opening strategy name.
        jdbc.update("INSERT INTO quant_trade_cycle_fill(id,cycle_id,credential_id,symbol,projection_generation,exchange_trade_id,exchange_order_id,allocation_seq,fill_role,position_side,allocated_quantity,price,trade_time,created_at) VALUES(999,1,10,'BTCUSDT',2,999,999,0,'CLOSE','LONG',2,100,NOW(),NOW())");
        jdbc.update("INSERT INTO quant_order(credential_id,symbol,exchange_order_id,client_order_id,idempotency_key,side,position_side,reduce_only,close_position) VALUES(10,'BTCUSDT',999,'terminal:close','terminal:close','SELL','LONG','1','0')");
        var mapper=sqlSession.getMapper(TradeCycleMapper.class);
        var names=new java.util.HashMap<String,String>();
        for(var row:mapper.selectOpeningStrategyNames(List.of(1L,2L,3L,4L,5L,6L,7L,8L,9L),List.of(10L))) names.put(row.get("cycleId").toString(),row.get("strategyName").toString());
        assertEquals(Map.of("1","MA","2","MA","3","待核实","4","待核实","5","人工操作","6","待核实"),names);
        assertEquals(1,mapper.selectOpeningStrategyNames(List.of(1L),List.of(10L)).size());
        // MySQL's default collation is case-insensitive; the terminal protocol is not.
        jdbc.update("UPDATE quant_order SET client_order_id='Terminal:manual50',idempotency_key='Terminal:manual50' WHERE credential_id=10 AND exchange_order_id=500");
        assertEquals("待核实",mapper.selectOpeningStrategyNames(List.of(5L),List.of(10L)).getFirst().get("strategyName"));
        jdbc.update("UPDATE quant_order SET client_order_id='terminal:manual50',idempotency_key='terminal:MANUAL50' WHERE credential_id=10 AND exchange_order_id=500");
        assertEquals("待核实",mapper.selectOpeningStrategyNames(List.of(5L),List.of(10L)).getFirst().get("strategyName"));
        jdbc.update("UPDATE quant_order SET client_order_id='terminal:manual50',idempotency_key='terminal:manual50' WHERE credential_id=10 AND exchange_order_id=500");
        assertEquals("人工操作",mapper.selectOpeningStrategyNames(List.of(5L),List.of(10L)).getFirst().get("strategyName"));

        // The page/filter must match the previously deployed display proof, including unknown complement.
        jdbc.update("INSERT INTO quant_credential VALUES(10,'account A','2026-01-01'),(20,'account B','2026-01-01')");
        jdbc.update("UPDATE quant_trade_cycle SET opened_at=DATE_ADD('2026-01-02', INTERVAL id SECOND)");
        assertOpeningFilter(mapper,"1",List.of("2","1"),"MA");
        assertOpeningFilter(mapper,"MANUAL",List.of("5"),"人工操作");
        assertOpeningFilter(mapper,"UNKNOWN",List.of("7","6","4","3"),"待核实");
        assertOpeningFilter(mapper,"2",List.of(),"HEDGE");
        assertEquals(7,mapper.countCycles(List.of(10L),"BTCUSDT",null,null,null));
        // Same exchange IDs in a different account, with a different owner, remain isolated.
        jdbc.update("UPDATE quant_trade_cycle_fill SET exchange_trade_id=exchange_trade_id-80,exchange_order_id=exchange_order_id-800 WHERE credential_id=20");
        jdbc.update("UPDATE quant_strategy_order_intent SET exchange_order_id=exchange_order_id-800,strategy_id=2,strategy_instance_id=102 WHERE credential_id=20");
        jdbc.update("UPDATE quant_strategy_fill_allocation SET exchange_trade_id=exchange_trade_id-80,exchange_order_id=exchange_order_id-800,strategy_id=2,strategy_instance_id=102 WHERE credential_id=20");
        assertEquals(0,mapper.countCycles(List.of(20L),"BTCUSDT",null,null,"1"));
        assertEquals(1,mapper.countCycles(List.of(20L),"BTCUSDT",null,null,"2"));
        assertEquals("9",mapper.selectCycles(List.of(20L),"BTCUSDT",null,null,"openedAt","DESC",0,10,"2").getFirst().get("id"));
        assertOpeningFilter(mapper,"1",List.of("2","1"),"MA");
        // Renaming a strategy does not change its ID filter. Deleted historical ownership becomes UNKNOWN.
        jdbc.update("UPDATE quant_strategy SET strategy_name='RENAMED' WHERE id=1");
        assertOpeningFilter(mapper,"1",List.of("2","1"),"RENAMED");
        jdbc.update("DELETE FROM quant_strategy WHERE id=1");
        assertOpeningFilter(mapper,"1",List.of(),"RENAMED");
        assertOpeningFilter(mapper,"UNKNOWN",List.of("7","6","4","3","2","1"),"待核实");
        jdbc.update("INSERT INTO quant_strategy VALUES(1,'MA'),(9007199254740993,'MA'),(4,?),(5,?)", "\t\u2003", "\u00a0");
        // Same display name at a different snowflake ID must not be merged; invalid whitespace and absent fills stay unknown.
        for(int cycle=10;cycle<=18;cycle++) {
            jdbc.update("INSERT INTO quant_trade_cycle(id,cycle_key,credential_id,symbol,projection_generation,position_side,status,reconstruction_source,reconciliation_status,opening_quantity,opening_notional,closing_quantity,closing_notional,remaining_quantity,commission_display,commission_by_asset,fill_count,opened_at,created_at,updated_at) VALUES(?,? ,10,'BTCUSDT',2,'LONG','CLOSED','EXCHANGE','VERIFIED',2,200,2,200,0,'0','{}',2,DATE_ADD('2026-01-02', INTERVAL ? SECOND),NOW(),NOW())",cycle,"extra-"+cycle,cycle);
            if(cycle==10) continue; // no opening allocations
            for(int part=0;part<2;part++) {
                int trade=cycle*10+part, order=cycle*100+part;
                long strategy=cycle==11?9007199254740993L:cycle==12?3L:cycle==13?4L:cycle==18?5L:1L;
                if(cycle==14 && part==1) {
                    jdbc.update("INSERT INTO quant_order(credential_id,symbol,exchange_order_id,client_order_id,idempotency_key,side,position_side,reduce_only,close_position) VALUES(10,'BTCUSDT',?, ?,?,'BUY','LONG','0','0')",order,"terminal:mixed"+trade,"terminal:mixed"+trade);
                } else {
                    jdbc.update("INSERT INTO quant_strategy_order_intent(credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,fill_role,exchange_side,position_cycle_key,client_order_id) VALUES(10,'BTCUSDT',?,?,?,'LONG','OPEN','BUY',?,?)",order,strategy,cycle==16&&part==1?102:101,"extra-"+cycle,"extra-"+trade);
                }
                jdbc.update("INSERT INTO quant_trade_cycle_fill(id,cycle_id,credential_id,symbol,projection_generation,exchange_trade_id,exchange_order_id,allocation_seq,fill_role,position_side,allocated_quantity,price,trade_time,created_at) VALUES(?,?,10,'BTCUSDT',2,?,?,0,'OPEN','LONG',?,100,NOW(),NOW())",trade,cycle,trade,order,cycle==17?new java.math.BigDecimal("0.5"):java.math.BigDecimal.ONE);
            }
        }
        jdbc.update("UPDATE quant_trade_cycle SET opened_at='2025-01-01' WHERE id=15");
        assertOpeningFilter(mapper,"1",List.of("2","1"),"MA");
        assertOpeningFilter(mapper,"9007199254740993",List.of("11"),"MA");
        assertOpeningFilter(mapper,"5",List.of("18"),"\u00a0");
        assertOpeningFilter(mapper,"4",List.of(),"\t\u2003");
        assertOpeningFilter(mapper,"MANUAL",List.of("5"),"人工操作");
        assertOpeningFilter(mapper,"UNKNOWN",List.of("17","16","14","13","12","10","7","6","4","3"),"待核实");
        assertEquals(0,mapper.countCycles(List.of(10L),"ETHUSDT",null,null,"1"));
        assertEquals(0,mapper.countCycles(List.of(10L),"BTCUSDT",LocalDateTime.parse("2026-01-03T00:00:00"),null,"1"));
        assertEquals(1,mapper.countCycles(List.of(10L),"BTCUSDT",LocalDateTime.parse("2026-01-02T00:00:02"),LocalDateTime.parse("2026-01-02T00:00:03"),"1"));

        // Match the production fill/active account indexes and add unrelated history in this isolated test schema.
        jdbc.execute("ALTER TABLE quant_trade_cycle ADD KEY idx_quant_trade_cycle_account_time(credential_id,opened_at,id), ADD KEY idx_quant_trade_cycle_active_opened(credential_id,symbol,projection_generation,opened_at,id)");
        jdbc.execute("ALTER TABLE quant_trade_cycle_fill ADD KEY idx_quant_trade_cycle_fill_generation_cycle(cycle_id,projection_generation,fill_role,trade_time,id)");
        jdbc.execute("CREATE TABLE column_plan_numbers AS SELECT a.n+10*b.n+100*c.n+1000*d.n AS n FROM (SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) a CROSS JOIN (SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) b CROSS JOIN (SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) c CROSS JOIN (SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) d");
        jdbc.update("INSERT INTO quant_trade_cycle(id,cycle_key,credential_id,symbol,projection_generation,position_side,status,reconstruction_source,reconciliation_status,opening_quantity,opening_notional,closing_quantity,closing_notional,remaining_quantity,commission_display,commission_by_asset,fill_count,created_at,updated_at) SELECT n+10000,CONCAT('synthetic-',n),10,'BTCUSDT',2,'LONG','CLOSED','EXCHANGE','VERIFIED',1,100,1,100,0,'0','{}',1,NOW(),NOW() FROM column_plan_numbers");
        jdbc.update("INSERT INTO quant_trade_cycle_fill(id,cycle_id,credential_id,symbol,projection_generation,exchange_trade_id,exchange_order_id,allocation_seq,fill_role,position_side,allocated_quantity,price,trade_time,created_at) SELECT n+10000,n+10000,10,'BTCUSDT',2,n+10000,n+10000,0,'OPEN','LONG',1,100,NOW(),NOW() FROM column_plan_numbers");
        jdbc.update("INSERT INTO quant_strategy_order_intent(credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,position_side,fill_role,exchange_side,position_cycle_key,client_order_id) SELECT 10,'BTCUSDT',n+10000,1,101,'LONG','OPEN','BUY',CONCAT('synthetic-',n),CONCAT('OPEN-',n) FROM column_plan_numbers");
        jdbc.update("INSERT INTO quant_strategy_fill_allocation SELECT n+10000,10,'BTCUSDT',n+10000,n+10000,1,101,'BUY','LONG','OPEN',CONCAT('synthetic-',n),1 FROM column_plan_numbers");
        jdbc.update("INSERT INTO quant_order(credential_id,symbol,exchange_order_id,client_order_id,idempotency_key,side,position_side,reduce_only,close_position) SELECT 10,'BTCUSDT',n+10000,CONCAT('OPEN-',n),CONCAT('OPEN-',n),'BUY','LONG','0','0' FROM column_plan_numbers");
        jdbc.queryForList("ANALYZE TABLE quant_trade_cycle, quant_trade_cycle_fill, quant_strategy_order_intent, quant_strategy_fill_allocation, quant_order");
        for (int pageSize : List.of(10,100)) {
            List<Long> ids = java.util.stream.LongStream.range(10000,10000+pageSize).boxed().toList();
            var params = Map.of("cycleIds", ids, "ids",List.of(10L));
            var bound = sqlSession.getSqlSessionFactory().getConfiguration()
                .getMappedStatement("org.dromara.quant.account.mapper.TradeCycleMapper.selectOpeningStrategyNames").getBoundSql(params);
            Object[] args = bound.getParameterMappings().stream().map(mapping -> bound.hasAdditionalParameter(mapping.getProperty())
                ? bound.getAdditionalParameter(mapping.getProperty()) : params.get(mapping.getProperty())).toArray();
            var plan = jdbc.queryForList("EXPLAIN "+bound.getSql(),args);
            System.out.println("OPENING_STRATEGY_PLAN pageSize="+pageSize+" "+plan);
            var cyclePlan=plan.stream().filter(row -> "c".equals(row.get("table"))).findFirst().orElseThrow();
            var fillPlan=plan.stream().filter(row -> "f".equals(row.get("table"))).findFirst().orElseThrow();
            assertEquals("PRIMARY",cyclePlan.get("key"),plan.toString());
            assertEquals("idx_quant_trade_cycle_fill_generation_cycle",fillPlan.get("key"),plan.toString());
            assertTrue(((Number)cyclePlan.get("rows")).longValue() <= pageSize * 2L,plan.toString());
            for(String alias:List.of("a","i","o")) {
                var join=plan.stream().filter(row -> alias.equals(row.get("table"))).findFirst().orElseThrow();
                assertTrue(join.get("key") != null,plan.toString());
                assertTrue(List.of("eq_ref","ref").contains(join.get("type")),plan.toString());
            }
            assertEquals(pageSize,mapper.selectOpeningStrategyNames(ids,List.of(10L)).size());
        }
        jdbc.update("UPDATE quant_trade_cycle SET opened_at='2026-01-04' WHERE id>=10000");
        jdbc.queryForList("ANALYZE TABLE quant_trade_cycle, quant_trade_cycle_fill, quant_strategy_order_intent, quant_strategy_fill_allocation, quant_order");
        for(String filter:java.util.Arrays.asList(null,"1","MANUAL","UNKNOWN","9007199254740993")) {
            long expected=filter==null?10015:"1".equals(filter)?10002:"UNKNOWN".equals(filter)?10:1;
            assertEquals(expected,mapper.countCycles(List.of(10L),"BTCUSDT",null,null,filter));
            for(int pageSize:List.of(10,100)) {
                var params=new java.util.HashMap<String,Object>();
                params.put("ids",List.of(10L));params.put("symbol","BTCUSDT");params.put("from",null);params.put("to",null);
                params.put("sortField","openedAt");params.put("sortOrder","DESC");params.put("offset",0L);params.put("pageSize",pageSize);params.put("openingStrategy",filter);
                for(String method:List.of("countCycles","selectCycles")) {
                    var bound=sqlSession.getSqlSessionFactory().getConfiguration().getMappedStatement("org.dromara.quant.account.mapper.TradeCycleMapper."+method).getBoundSql(params);
                    Object[] args=bound.getParameterMappings().stream().map(mapping->bound.hasAdditionalParameter(mapping.getProperty())?bound.getAdditionalParameter(mapping.getProperty()):params.get(mapping.getProperty())).toArray();
                    var plan=jdbc.queryForList("EXPLAIN ANALYZE "+bound.getSql(),args);
                    System.out.println("OPENING_FILTER_PLAN filter="+filter+" pageSize="+pageSize+" method="+method+" "+plan);
                }
                long started=System.nanoTime();
                var page=mapper.selectCycles(List.of(10L),"BTCUSDT",null,null,"openedAt","DESC",0,pageSize,filter);
                assertEquals(Math.min(expected,pageSize),page.size());
                assertEquals(page.size(),page.stream().map(row->row.get("id")).distinct().count());
                System.out.println("OPENING_FILTER_PAGE filter="+filter+" pageSize="+pageSize+" ms="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
            }
        }
    }

    private void assertOpeningFilter(TradeCycleMapper mapper,String filter,List<String> expected,String name) {
        assertEquals(expected.size(),mapper.countCycles(List.of(10L),"BTCUSDT",null,null,filter),filter);
        var rows=mapper.selectCycles(List.of(10L),"BTCUSDT",null,null,"openedAt","DESC",0,100,filter);
        assertEquals(expected,rows.stream().map(row->row.get("id").toString()).toList(),filter);
        assertTrue(rows.stream().allMatch(row->name.equals(row.get("strategyName"))),rows.toString());
        for(int i=0;i<expected.size();i++) assertEquals(expected.get(i),mapper.selectCycles(List.of(10L),"BTCUSDT",null,null,"openedAt","DESC",i,1,filter).getFirst().get("id"));
        assertTrue(mapper.selectCycles(List.of(10L),"BTCUSDT",null,null,"openedAt","DESC",expected.size(),1,filter).isEmpty());
    }

    @Test
    void mysqlProjectionRebuildsFromImmutableFillsAndAdvancesScopeVersion() throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        String cycleKey = "cycle-20261207-00000000000001";
        insertFill(jdbc, 1L, 101L, 201L, "1.0000000000", "100.0000000000", cycleKey);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        var service = new TradeCycleProjectionService(mapper, new DataSourceTransactionManager(dataSource));

        mapper.markDirty(10L, "BTCUSDT");
        assertEquals(1, jdbc.queryForObject(
            "SELECT dirty_version FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
            Long.class));
        service.projectNow(10L, "BTCUSDT");

        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM quant_trade_cycle WHERE projection_generation=1", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM quant_trade_cycle_fill WHERE projection_generation=1", Integer.class));
        assertEquals(1L, jdbc.queryForObject(
            "SELECT active_projection_generation FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
            Long.class));
        assertEquals("READY", jdbc.queryForObject(
            "SELECT projection_status FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
            String.class));
        assertEquals(1L, jdbc.queryForObject(
            "SELECT projected_version FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
            Long.class));
        assertEquals("OPEN", jdbc.queryForObject("SELECT status FROM quant_trade_cycle WHERE projection_generation=1", String.class));

        insertFill(jdbc, 2L, 102L, 202L, "0.5000000000", "120.0000000000", cycleKey);
        mapper.markDirty(10L, "BTCUSDT");
        assertEquals(2, jdbc.queryForObject(
            "SELECT dirty_version FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
            Long.class));
        service.projectNow(10L, "BTCUSDT");

        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM quant_trade_cycle", Integer.class));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM quant_trade_cycle_fill", Integer.class));
        assertEquals(0, new java.math.BigDecimal("1.5000000000").compareTo(jdbc.queryForObject(
            "SELECT opening_quantity FROM quant_trade_cycle WHERE projection_generation=2", java.math.BigDecimal.class)));
        assertEquals(2, jdbc.queryForObject("SELECT fill_count FROM quant_trade_cycle WHERE projection_generation=2", Integer.class));
        assertEquals(0, new java.math.BigDecimal("160.0000000000").compareTo(jdbc.queryForObject(
            "SELECT opening_notional FROM quant_trade_cycle WHERE projection_generation=2", java.math.BigDecimal.class)));
        assertEquals(2L, jdbc.queryForObject(
            "SELECT active_projection_generation FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
            Long.class));
        assertEquals(2L, jdbc.queryForObject(
            "SELECT projected_version FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
            Long.class));

        service.projectNow(10L, "BTCUSDT");
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM quant_trade_cycle", Integer.class));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM quant_trade_cycle_fill", Integer.class));
        assertEquals(2L, jdbc.queryForObject(
            "SELECT active_projection_generation FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
            Long.class));
    }

    @Test
    void generationProjectionStreamsOpenAndCloseAcrossKeysetPageBoundary() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        String cycleKey = "page-cycle-20261207-00000000000001";
        jdbc.update("""
            INSERT INTO quant_order
                (credential_id,symbol,exchange_order_id,client_order_id,strategy_instance_id,side,position_side,
                 executed_quantity)
            VALUES
                (10,'BTCUSDT',3001,'page-open-order',5001,'BUY','BOTH',200),
                (10,'BTCUSDT',3002,'page-close-order',5001,'SELL','BOTH',200)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
                (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,
                 position_side,fill_role,exchange_side,position_cycle_key)
            VALUES
                (10,'BTCUSDT',3001,5000,5001,'LONG','OPEN','BUY',?),
                (10,'BTCUSDT',3002,5000,5001,'LONG','CLOSE','SELL',?)
            """, cycleKey, cycleKey);
        for (int i = 1; i <= 200; i++) {
            jdbc.update("""
                INSERT INTO quant_trade
                    (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,
                     strategy_instance_id,quantity,price,commission,commission_asset,realized_pnl,trade_time)
                VALUES (?,10,'BTCUSDT',?,3001,'BUY','BOTH',5001,1,100,0.01,'USDT',0,
                        DATE_ADD('2026-12-07 00:00:00', INTERVAL ? SECOND))
                """, 10000L + i, 20000L + i, i);
        }
        jdbc.update("""
            INSERT INTO quant_trade
                (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,
                 strategy_instance_id,quantity,price,commission,commission_asset,realized_pnl,trade_time)
            VALUES (10201,10,'BTCUSDT',20201,3002,'SELL','BOTH',5001,200,110,0.02,'USDT',2000,
                    '2026-12-07 00:03:21')
            """);

        mapper.markDirty(10L, "BTCUSDT");
        var service = new TradeCycleProjectionService(mapper, new DataSourceTransactionManager(dataSource));
        service.projectNow(10L, "BTCUSDT");

        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_trade_cycle WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1",
            Integer.class));
        assertEquals(201, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_trade_cycle_fill WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1",
            Integer.class));
        assertEquals("CLOSED", jdbc.queryForObject(
            "SELECT status FROM quant_trade_cycle WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1",
            String.class));
        assertEquals(201, jdbc.queryForObject(
            "SELECT fill_count FROM quant_trade_cycle WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1",
            Integer.class));
        assertEquals(0, new java.math.BigDecimal("200.0000000000").compareTo(jdbc.queryForObject(
            "SELECT opening_quantity FROM quant_trade_cycle WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1",
            java.math.BigDecimal.class)));
        assertEquals(0, new java.math.BigDecimal("200.0000000000").compareTo(jdbc.queryForObject(
            "SELECT closing_quantity FROM quant_trade_cycle WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1",
            java.math.BigDecimal.class)));
        assertEquals(0, new java.math.BigDecimal("0E-10").compareTo(jdbc.queryForObject(
            "SELECT remaining_quantity FROM quant_trade_cycle WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1",
            java.math.BigDecimal.class)));
        assertEquals(200, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1 AND fill_role='OPEN'
            """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1 AND fill_role='CLOSE'
            """, Integer.class));
        assertEquals(1L, jdbc.queryForObject(
            "SELECT projected_version FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
            Long.class));
        assertEquals(1L, jdbc.queryForObject(
            "SELECT active_projection_generation FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
            Long.class));
    }

    @Test
    void sourceFillKeysetRetainsAllTieBreakersAndScope() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        // The integration fixture intentionally permits a duplicate exchange trade ID to exercise the full
        // lexicographic tie-breaker; the formal schema is stricter within an account/symbol.
        jdbc.update("""
            INSERT INTO quant_trade
                (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,
                 strategy_instance_id,quantity,price,commission,commission_asset,realized_pnl,trade_time)
            VALUES
                (11,10,'BTCUSDT',101,3001,'BUY','BOTH',5001,1,100,0.01,'USDT',0,'2026-12-07 00:00:00'),
                (12,10,'BTCUSDT',101,3001,'BUY','BOTH',5001,1,100,0.01,'USDT',0,'2026-12-07 00:00:00'),
                (13,10,'BTCUSDT',102,3001,'BUY','BOTH',5001,1,100,0.01,'USDT',0,'2026-12-07 00:00:00'),
                (14,10,'BTCUSDT',100,3001,'BUY','BOTH',5001,1,100,0.01,'USDT',0,'2026-12-07 00:00:01'),
                (21,11,'BTCUSDT',101,3001,'BUY','BOTH',5001,1,100,0.01,'USDT',0,'2026-12-07 00:00:00'),
                (22,10,'ETHUSDT',101,3001,'BUY','BOTH',5001,1,100,0.01,'USDT',0,'2026-12-07 00:00:00')
            """);
        var first = mapper.selectSourceFillsPage(10L, "BTCUSDT", null, null, null, 1);
        assertEquals(List.of(11L), first.stream().map(fill -> fill.getId()).toList());
        var cursor = first.getLast();
        var second = mapper.selectSourceFillsPage(10L, "BTCUSDT",
            cursor.getTradeTime(), cursor.getExchangeTradeId(), cursor.getId(), 2);
        assertEquals(List.of(12L, 13L), second.stream().map(fill -> fill.getId()).toList());
        cursor = second.getLast();
        var third = mapper.selectSourceFillsPage(10L, "BTCUSDT",
            cursor.getTradeTime(), cursor.getExchangeTradeId(), cursor.getId(), 2);
        assertEquals(List.of(14L), third.stream().map(fill -> fill.getId()).toList());
        cursor = third.getLast();
        assertTrue(mapper.selectSourceFillsPage(10L, "BTCUSDT",
            cursor.getTradeTime(), cursor.getExchangeTradeId(), cursor.getId(), 2).isEmpty());
        assertEquals(List.of(21L), mapper.selectSourceFillsPage(11L, "BTCUSDT", null, null, null, 2)
            .stream().map(fill -> fill.getId()).toList());
        assertEquals(List.of(22L), mapper.selectSourceFillsPage(10L, "ETHUSDT", null, null, null, 2)
            .stream().map(fill -> fill.getId()).toList());
    }

    @Test
    void generationProjectionStreamsLargeAccountAcrossManyKeysetPages() throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        String cycleKey = "large-page-20261207-000000000001";
        int fillCount = 2_001;

        jdbc.update("""
            INSERT INTO quant_order
                (credential_id,symbol,exchange_order_id,client_order_id,strategy_instance_id,side,position_side,
                 executed_quantity)
            VALUES (10,'BTCUSDT',3001,'large-page-order',5001,'BUY','BOTH',?)
            """, fillCount);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
                (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,
                 position_side,fill_role,exchange_side,position_cycle_key)
            VALUES (10,'BTCUSDT',3001,5000,5001,'LONG','OPEN','BUY',?)
            """, cycleKey);

        String insertSql = """
            INSERT INTO quant_trade
                (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,
                 strategy_instance_id,quantity,price,commission,commission_asset,realized_pnl,trade_time)
            VALUES (?,10,'BTCUSDT',?,3001,'BUY','BOTH',5001,1,100,0.01,'USDT',0,
                    DATE_ADD('2026-12-07 00:00:00', INTERVAL ? SECOND))
            """;
        List<Object[]> batch = new ArrayList<>(fillCount);
        for (int i = 1; i <= fillCount; i++) {
            batch.add(new Object[]{100000L + i, 200000L + i, i});
        }
        jdbc.batchUpdate(insertSql, batch);

        Map<String, Object> explainParameters = Map.of(
            "credentialId", 10L,
            "symbol", "BTCUSDT",
            "lastTradeTime", LocalDateTime.of(2026, 12, 7, 0, 10),
            "lastExchangeTradeId", 200600L,
            "lastId", 100600L,
            "limit", 200
        );
        var pageBoundSql = sqlSession.getSqlSessionFactory().getConfiguration()
            .getMappedStatement("org.dromara.quant.account.mapper.TradeCycleMapper.selectSourceFillsPage")
            .getBoundSql(explainParameters);
        Object[] explainArguments = pageBoundSql.getParameterMappings().stream()
            .map(mapping -> explainParameters.get(mapping.getProperty()))
            .toArray();
        List<Map<String, Object>> explainRows = jdbc.queryForList(
            "EXPLAIN " + pageBoundSql.getSql(), explainArguments);
        Map<String, Object> sourcePlan = explainRows.stream()
            .filter(row -> "t".equals(row.get("table")))
            .findFirst().orElseThrow();
        assertEquals("idx_quant_trade_cycle_scope", sourcePlan.get("key"));
        assertEquals("range", sourcePlan.get("type"), "deep page must range-seek from the full cursor: " + explainRows);
        String deepPlanJson = jdbc.queryForObject("EXPLAIN FORMAT=JSON " + pageBoundSql.getSql(),
            String.class, explainArguments);
        var nodes = new java.util.ArrayDeque<com.fasterxml.jackson.databind.JsonNode>();
        nodes.add(new com.fasterxml.jackson.databind.ObjectMapper().readTree(deepPlanJson));
        com.fasterxml.jackson.databind.JsonNode sourceJson = null;
        while (!nodes.isEmpty()) {
            var node = nodes.removeFirst();
            if ("idx_quant_trade_cycle_scope".equals(node.path("key").asText())) {
                sourceJson = node;
                break;
            }
            node.elements().forEachRemaining(nodes::addLast);
        }
        assertTrue(sourceJson != null, "source index absent from JSON plan: " + deepPlanJson);
        var keyParts = sourceJson.path("used_key_parts");
        assertTrue(keyParts.toString().contains("\"trade_time\"") && keyParts.toString().contains("\"exchange_trade_id\""),
            "deep page must bound the index by the cursor, not just the account and symbol: " + sourceJson);

        assertTrue(!String.valueOf(sourcePlan.get("Extra")).contains("Using filesort"),
            "真实成交分页 Mapper 的主表扫描不应退化为 filesort: " + explainRows);

        mapper.markDirty(10L, "BTCUSDT");
        new TradeCycleProjectionService(mapper, new DataSourceTransactionManager(dataSource))
            .projectNow(10L, "BTCUSDT");

        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));
        assertEquals(fillCount, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));
        assertEquals(fillCount, jdbc.queryForObject("""
            SELECT fill_count FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));
        assertEquals(0, new java.math.BigDecimal("2001.0000000000").compareTo(jdbc.queryForObject("""
            SELECT opening_quantity FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, java.math.BigDecimal.class)));
        assertEquals(0, new java.math.BigDecimal("2001.0000000000").compareTo(jdbc.queryForObject("""
            SELECT remaining_quantity FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, java.math.BigDecimal.class)));
        assertEquals(1L, jdbc.queryForObject("""
            SELECT active_projection_generation FROM quant_trade_cycle_scope
            WHERE credential_id=10 AND symbol='BTCUSDT'
            """, Long.class));
        assertEquals(1L, jdbc.queryForObject("""
            SELECT projected_version FROM quant_trade_cycle_scope
            WHERE credential_id=10 AND symbol='BTCUSDT'
            """, Long.class));
    }

    @Test
    void generationProjectionResolvesManyOrderIntentsAndExecutionFactsPerPage() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        int cycleCount = 400;
        int fillsPerCycle = 5;
        int fillCount = cycleCount * fillsPerCycle;

        List<Object[]> orders = new ArrayList<>(cycleCount * 2);
        List<Object[]> intents = new ArrayList<>(cycleCount * 2);
        List<Object[]> preDispatch = new ArrayList<>(cycleCount * 2);
        List<Object[]> executions = new ArrayList<>(cycleCount * 2);
        for (int cycleNo = 1; cycleNo <= cycleCount; cycleNo++) {
            long openOrderId = 20_000L + cycleNo * 2L;
            long closeOrderId = openOrderId + 1L;
            String cycleKey = "many-" + String.format("%04d", cycleNo) + "-20261208";
            String openClientOrderId = "many-open-" + cycleNo;
            String closeClientOrderId = "many-close-" + cycleNo;

            orders.add(new Object[]{openOrderId, openClientOrderId, 5001L, 2});
            orders.add(new Object[]{closeOrderId, closeClientOrderId, 5001L, 2});
            intents.add(new Object[]{openOrderId, 5000L, 5001L, "LONG", "OPEN", cycleKey, "BUY"});
            intents.add(new Object[]{closeOrderId, 5000L, 5001L, "LONG", "CLOSE", cycleKey, "SELL"});
            preDispatch.add(new Object[]{openClientOrderId, "OPEN", "LONG", cycleKey, "BUY", 5001L});
            preDispatch.add(new Object[]{closeClientOrderId, "CLOSE", "LONG", cycleKey, "SELL", 5001L});
            executions.add(new Object[]{openOrderId, "OPEN"});
            executions.add(new Object[]{closeOrderId, "CLOSE"});
        }
        jdbc.batchUpdate("""
            INSERT INTO quant_order
                (credential_id,symbol,exchange_order_id,client_order_id,strategy_instance_id,side,position_side,
                 executed_quantity)
            VALUES (10,'BTCUSDT',?,?,?,'BUY','BOTH',?)
            """, orders.stream().filter(row -> ((Long) row[0]) % 2 == 0).toList());
        jdbc.batchUpdate("""
            INSERT INTO quant_order
                (credential_id,symbol,exchange_order_id,client_order_id,strategy_instance_id,side,position_side,
                 executed_quantity)
            VALUES (10,'BTCUSDT',?,?,?,'SELL','BOTH',?)
            """, orders.stream().filter(row -> ((Long) row[0]) % 2 != 0).toList());
        jdbc.batchUpdate("""
            INSERT INTO quant_strategy_order_intent
                (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,
                 position_side,fill_role,position_cycle_key,exchange_side)
            VALUES (10,'BTCUSDT',?,?,?,?,?,?,?)
            """, intents);
        jdbc.batchUpdate("""
            INSERT INTO quant_strategy_pre_dispatch_intent
                (credential_id,symbol,client_order_id,operation_type,position_side,position_cycle_key,
                 exchange_side,strategy_instance_id)
            VALUES (10,'BTCUSDT',?,?,?,?,?,?)
            """, preDispatch);
        jdbc.batchUpdate("""
            INSERT INTO quant_execution_record (credential_id,symbol,exchange_order_id,operation_type)
            VALUES (10,'BTCUSDT',?,?)
            """, executions);

        String insertFill = """
            INSERT INTO quant_trade
                (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,
                 strategy_instance_id,quantity,price,commission,commission_asset,realized_pnl,trade_time)
            VALUES (?,10,'BTCUSDT',?,?,?,'BOTH',5001,?,100,0.01,'USDT',0,
                    DATE_ADD('2026-12-07 02:00:00', INTERVAL ? SECOND))
            """;
        List<Object[]> fills = new ArrayList<>(fillCount);
        for (int cycleNo = 1; cycleNo <= cycleCount; cycleNo++) {
            long openOrderId = 20_000L + cycleNo * 2L;
            long closeOrderId = openOrderId + 1L;
            long firstSequence = (long) (cycleNo - 1) * fillsPerCycle + 1;
            fills.add(new Object[]{500_000L + firstSequence, 600_000L + firstSequence,
                openOrderId, "BUY", java.math.BigDecimal.ONE, firstSequence});
            fills.add(new Object[]{503_000L + firstSequence, 603_000L + firstSequence,
                openOrderId, "BUY", java.math.BigDecimal.ONE, firstSequence + 1});
            fills.add(new Object[]{506_000L + firstSequence, 606_000L + firstSequence,
                closeOrderId, "SELL", java.math.BigDecimal.ONE, firstSequence + 2});
            fills.add(new Object[]{509_000L + firstSequence, 609_000L + firstSequence,
                closeOrderId, "SELL", new java.math.BigDecimal("0.5"), firstSequence + 3});
            fills.add(new Object[]{512_000L + firstSequence, 612_000L + firstSequence,
                closeOrderId, "SELL", new java.math.BigDecimal("0.5"), firstSequence + 4});
        }
        jdbc.batchUpdate(insertFill, fills);

        var firstPage = mapper.selectSourceFillsPage(10L, "BTCUSDT", null, null, null, 200);
        assertEquals(200, firstPage.size());
        assertEquals("OPEN", firstPage.getFirst().getFillRole());
        assertEquals("LONG", firstPage.getFirst().getPositionSide());
        assertEquals(Boolean.FALSE, firstPage.getFirst().getSourceConflict());

        Map<String, Object> explainParameters = Map.of(
            "credentialId", 10L,
            "symbol", "BTCUSDT",
            "limit", 200
        );
        var pageBoundSql = sqlSession.getSqlSessionFactory().getConfiguration()
            .getMappedStatement("org.dromara.quant.account.mapper.TradeCycleMapper.selectSourceFillsPage")
            .getBoundSql(explainParameters);
        Object[] explainArguments = pageBoundSql.getParameterMappings().stream()
            .map(mapping -> explainParameters.get(mapping.getProperty()))
            .toArray();
        String explainJson = jdbc.queryForObject(
            "EXPLAIN FORMAT=JSON " + pageBoundSql.getSql(), String.class, explainArguments);
        assertTrue(explainJson.contains("uq_pre_dispatch_client"),
            "pre-dispatch LATERAL lookup must use the client-order unique index: " + explainJson);
        assertTrue(explainJson.contains("idx_quant_execution_cycle_lookup"),
            "execution LATERAL lookup must use the account-symbol-order index: " + explainJson);

        mapper.markDirty(10L, "BTCUSDT");
        new TradeCycleProjectionService(mapper, new DataSourceTransactionManager(dataSource))
            .projectNow(10L, "BTCUSDT");

        assertEquals(cycleCount, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));
        assertEquals(fillCount, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));
        assertEquals(cycleCount, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
              AND status='CLOSED' AND reconciliation_status='VERIFIED'
            """, Integer.class));
        assertEquals(cycleCount * 2, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
              AND fill_role='OPEN' AND position_side='LONG'
            """, Integer.class));
        assertEquals(cycleCount * 3, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
              AND fill_role='CLOSE' AND position_side='LONG'
            """, Integer.class));
        assertEquals(0, jdbc.queryForObject("""
            SELECT incomplete_count FROM quant_trade_cycle_scope
            WHERE credential_id=10 AND symbol='BTCUSDT'
            """, Integer.class));
    }

    void generationProjectionStreamsMoreThanOneHundredThousandFillsAcrossKeysetPages() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        String cycleKey = "over-100k-20261208-000000000001";
        int fillCount = 100_001;

        jdbc.update("""
            INSERT INTO quant_order
                (credential_id,symbol,exchange_order_id,client_order_id,strategy_instance_id,side,position_side,
                 executed_quantity)
            VALUES (10,'BTCUSDT',3101,'over-100k-order',5101,'BUY','BOTH',?)
            """, fillCount);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
                (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,
                 position_side,fill_role,exchange_side,position_cycle_key)
            VALUES (10,'BTCUSDT',3101,5100,5101,'LONG','OPEN','BUY',?)
            """, cycleKey);

        String insertSql = """
            INSERT INTO quant_trade
                (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,
                 strategy_instance_id,quantity,price,commission,commission_asset,realized_pnl,trade_time)
            VALUES (?,10,'BTCUSDT',?,3101,'BUY','BOTH',5101,1,100,0.01,'USDT',0,
                    DATE_ADD('2026-12-07 00:00:00', INTERVAL ? SECOND))
            """;
        List<Object[]> batch = new ArrayList<>(5_000);
        for (int i = 1; i <= fillCount; i++) {
            batch.add(new Object[]{300_000L + i, 400_000L + i, i});
            if (batch.size() == 5_000) {
                jdbc.batchUpdate(insertSql, batch);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            jdbc.batchUpdate(insertSql, batch);
        }

        mapper.markDirty(10L, "BTCUSDT");
        new TradeCycleProjectionService(mapper, new DataSourceTransactionManager(dataSource))
            .projectNow(10L, "BTCUSDT");

        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));
        assertEquals(fillCount, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));
        assertEquals(fillCount, jdbc.queryForObject("""
            SELECT fill_count FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));
        assertEquals(0, new java.math.BigDecimal("100001.0000000000").compareTo(jdbc.queryForObject("""
            SELECT opening_quantity FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, java.math.BigDecimal.class)));
        assertEquals(0, new java.math.BigDecimal("100001.0000000000").compareTo(jdbc.queryForObject("""
            SELECT remaining_quantity FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, java.math.BigDecimal.class)));
        assertEquals(1L, jdbc.queryForObject("""
            SELECT active_projection_generation FROM quant_trade_cycle_scope
            WHERE credential_id=10 AND symbol='BTCUSDT'
            """, Long.class));
        assertEquals(1L, jdbc.queryForObject("""
            SELECT projected_version FROM quant_trade_cycle_scope
            WHERE credential_id=10 AND symbol='BTCUSDT'
            """, Long.class));
    }

    @Test
    void generationProjectionKeepsHedgeDirectionGateAcrossKeysetPageBoundary() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        String longCycleKey = "page-long-20261207-000000000001";
        String shortCycleKey = "page-short-20261207-00000000001";
        jdbc.update("""
            INSERT INTO quant_order
                (credential_id,symbol,exchange_order_id,client_order_id,strategy_instance_id,side,position_side,
                 executed_quantity)
            VALUES
                (10,'BTCUSDT',3001,'long-conflict',5001,'SELL','LONG',1),
                (10,'BTCUSDT',3002,'short-open',5001,'SELL','SHORT',199),
                (10,'BTCUSDT',3003,'long-open',5001,'BUY','LONG',1),
                (10,'BTCUSDT',3004,'short-close',5001,'BUY','SHORT',199)
            """);
        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
                (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,
                 position_side,fill_role,exchange_side,position_cycle_key)
            VALUES
                (10,'BTCUSDT',3001,5000,5001,'LONG','OPEN','BUY',?),
                (10,'BTCUSDT',3002,5000,5001,'SHORT','OPEN','SELL',?),
                (10,'BTCUSDT',3003,5000,5001,'LONG','OPEN','BUY',?),
                (10,'BTCUSDT',3004,5000,5001,'SHORT','CLOSE','BUY',?)
            """, longCycleKey, shortCycleKey, longCycleKey, shortCycleKey);
        jdbc.update("""
            INSERT INTO quant_trade
                (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,
                 strategy_instance_id,quantity,price,commission,commission_asset,realized_pnl,trade_time)
            VALUES (30001,10,'BTCUSDT',40001,3001,'BUY','LONG',5001,1,100,0.01,'USDT',0,
                    '2026-12-07 00:00:01')
            """);
        for (int i = 1; i <= 199; i++) {
            jdbc.update("""
                INSERT INTO quant_trade
                    (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,
                     strategy_instance_id,quantity,price,commission,commission_asset,realized_pnl,trade_time)
                VALUES (?,10,'BTCUSDT',?,3002,'SELL','SHORT',5001,1,100,0.01,'USDT',0,
                        DATE_ADD('2026-12-07 00:00:00', INTERVAL ? SECOND))
                """, 50000L + i, 41000L + i, i + 1L);
        }
        jdbc.update("""
            INSERT INTO quant_trade
                (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,
                 strategy_instance_id,quantity,price,commission,commission_asset,realized_pnl,trade_time)
            VALUES
                (60001,10,'BTCUSDT',42001,3003,'BUY','LONG',5001,1,100,0.01,'USDT',0,'2026-12-07 00:03:21'),
                (60002,10,'BTCUSDT',42002,3004,'BUY','SHORT',5001,199,90,0.02,'USDT',1990,'2026-12-07 00:03:22')
            """);

        mapper.markDirty(10L, "BTCUSDT");
        new TradeCycleProjectionService(mapper, new DataSourceTransactionManager(dataSource))
            .projectNow(10L, "BTCUSDT");

        assertEquals(2, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
              AND position_side='LONG' AND status='RECONCILE_REQUIRED'
            """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
              AND position_side='SHORT' AND status='CLOSED'
            """, Integer.class));
        assertEquals(201, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1 AND fill_role='UNKNOWN'
            """, Integer.class));
        assertEquals(199, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
              AND position_side='SHORT' AND fill_role='OPEN'
            """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
              AND position_side='SHORT' AND fill_role='CLOSE'
            """, Integer.class));
        assertEquals(0, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND exchange_trade_id=42001
            """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
            SELECT incomplete_count FROM quant_trade_cycle_scope
            WHERE credential_id=10 AND symbol='BTCUSDT'
            """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
            SELECT inferred_count FROM quant_trade_cycle_scope
            WHERE credential_id=10 AND symbol='BTCUSDT'
            """, Integer.class));
    }

    @Test
    void orderFillPreflightUsesWholeOrderTotalsAndReturnsEarliestConflictingFill() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);

        insertRawTrade(jdbc, 1L, 101L, 201L, "BTCUSDT", "0.4");
        insertRawTrade(jdbc, 2L, 102L, 201L, "BTCUSDT", "0.5");
        insertRawTrade(jdbc, 3L, 103L, 202L, "BTCUSDT", "0.2");
        insertRawTrade(jdbc, 4L, 104L, 202L, "BTCUSDT", "0.3");
        insertOrder(jdbc, 201L, "BTCUSDT", "1.0");
        insertOrder(jdbc, 202L, "BTCUSDT", "1.0");
        insertRawTrade(jdbc, 5L, 105L, 205L, "ETHUSDT", "0.5");
        insertOrder(jdbc, 205L, "ETHUSDT", "0.7");

        Long firstConflictFillId = mapper.selectFirstInconsistentOrderFillId(10L, "BTCUSDT");
        assertEquals(1L, firstConflictFillId);

        var sourceFills = mapper.selectSourceFillsPage(10L, "BTCUSDT", null, null, null, 200);
        var session = TradeCycleAssembler.newSessionAfterOrderFillPreflight(firstConflictFillId);
        var firstBatch = session.acceptBatch(sourceFills.subList(0, 1));
        session.acceptBatch(sourceFills.subList(1, sourceFills.size()));
        var summary = session.finish();
        assertEquals(1, summary.incompleteCount());
        assertEquals("UNKNOWN", firstBatch.allocations().getFirst().getFillRole());
        assertTrue(summary.cycles().stream().anyMatch(cycle ->
            "RECONCILE_REQUIRED".equals(cycle.getStatus())));

        jdbc.update("UPDATE quant_order SET executed_quantity=0.9 WHERE credential_id=10 AND symbol='BTCUSDT' AND exchange_order_id=201");
        assertEquals(3L, mapper.selectFirstInconsistentOrderFillId(10L, "BTCUSDT"));

        jdbc.update("UPDATE quant_order SET executed_quantity=0.5 WHERE credential_id=10 AND symbol='BTCUSDT' AND exchange_order_id=202");
        assertNull(mapper.selectFirstInconsistentOrderFillId(10L, "BTCUSDT"));
    }

    @Test
    void tradeHistoryQueriesOnlyReadScopeActiveProjectionGeneration() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        jdbc.update("""
            INSERT INTO quant_credential (id,account_name,effective_time)
            VALUES (10,'Generation test', '2026-01-01 00:00:00.000')
            """);
        jdbc.update("""
            INSERT INTO quant_trade_cycle_scope
                (credential_id,symbol,active_projection_generation,dirty_version,projected_version,projection_status)
            VALUES (10,'BTCUSDT',2,8,8,'READY')
            """);

        var openedAt = LocalDateTime.of(2026, 12, 6, 0, 0);
        insertProjectedCycle(jdbc, 900L, 0L, "same-cycle-key", "EXCHANGE", openedAt);
        insertProjectedCycle(jdbc, 901L, 2L, "same-cycle-key", "INFERRED", openedAt);
        insertProjectedCycle(jdbc, 902L, 3L, "same-cycle-key", "INFERRED", openedAt);

        insertProjectedCloseFill(jdbc, 910L, 900L, 0L, 700L, LocalDateTime.of(2026, 12, 6, 1, 0));
        insertProjectedCloseFill(jdbc, 911L, 901L, 2L, 700L, LocalDateTime.of(2026, 12, 7, 0, 0));
        insertProjectedCloseFill(jdbc, 912L, 902L, 3L, 700L, LocalDateTime.of(2026, 12, 7, 2, 0));

        assertEquals(1L, mapper.countCycles(List.of(10L), "BTCUSDT", null, null, null));
        assertEquals(1, mapper.countInferredCycles(List.of(10L), "BTCUSDT", null, null));

        var rows = mapper.selectCycles(List.of(10L), "BTCUSDT", null, null,
            "closedAt", "DESC", 0L, 10, null);
        assertEquals(1, rows.size());
        assertEquals("901", rows.getFirst().get("id"));
        assertEquals("2026-12-07T00:00:00Z", rows.getFirst().get("closeEventTime"));
    }

    @Test
    void inactiveGenerationCleanupPreservesActiveAndBuildingGenerations() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        jdbc.update("""
            INSERT INTO quant_credential (id,account_name,effective_time)
            VALUES (10,'Generation cleanup test', '2026-01-01 00:00:00.000')
            """);
        jdbc.update("""
            INSERT INTO quant_trade_cycle_scope
                (credential_id,symbol,active_projection_generation,build_generation,dirty_version,projected_version,projection_status)
            VALUES (10,'BTCUSDT',2,4,8,8,'BUILDING')
            """);

        var openedAt = LocalDateTime.of(2026, 12, 6, 0, 0);
        insertProjectedCycle(jdbc, 920L, 0L, "cleanup-cycle-0", "EXCHANGE", openedAt);
        insertProjectedCycle(jdbc, 921L, 2L, "cleanup-cycle-2", "EXCHANGE", openedAt);
        insertProjectedCycle(jdbc, 922L, 3L, "cleanup-cycle-3", "EXCHANGE", openedAt);
        insertProjectedCycle(jdbc, 923L, 4L, "cleanup-cycle-4", "EXCHANGE", openedAt);
        insertProjectedCloseFill(jdbc, 930L, 920L, 0L, 800L, openedAt);
        insertProjectedCloseFill(jdbc, 931L, 921L, 2L, 800L, openedAt);
        insertProjectedCloseFill(jdbc, 932L, 922L, 3L, 800L, openedAt);
        insertProjectedCloseFill(jdbc, 933L, 923L, 4L, 800L, openedAt);

        assertEquals(1, mapper.selectScopesWithInactiveGenerations(20).size());
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
            new DataSourceTransactionManager(dataSource));
        transaction.executeWithoutResult(status -> {
            assertEquals(4L, ((Number) mapper.lockScope(10L, "BTCUSDT").get("buildGeneration")).longValue());
            assertEquals(2, mapper.deleteInactiveCycleFillsBatch(10L, "BTCUSDT", 1000));
            assertEquals(2, mapper.deleteInactiveCyclesBatch(10L, "BTCUSDT", 1000));
        });

        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_trade_cycle WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=2",
            Integer.class));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_trade_cycle_fill WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=2",
            Integer.class));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_trade_cycle WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=4",
            Integer.class));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_trade_cycle_fill WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=4",
            Integer.class));
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_trade_cycle WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation IN (0,3)",
            Integer.class));
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_trade_cycle_fill WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation IN (0,3)",
            Integer.class));

        jdbc.update("""
            UPDATE quant_trade_cycle_scope
            SET build_generation=NULL,build_dirty_version=NULL,build_token=NULL,build_lease_until=NULL
            WHERE credential_id=10 AND symbol='BTCUSDT'
            """);
        assertEquals(1, mapper.deleteInactiveCycleFillsBatch(10L, "BTCUSDT", 1000));
        assertEquals(1, mapper.deleteInactiveCyclesBatch(10L, "BTCUSDT", 1000));
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_trade_cycle WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=4",
            Integer.class));
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_trade_cycle_fill WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=4",
            Integer.class));
        assertTrue(mapper.selectScopesWithInactiveGenerations(20).isEmpty());
    }

    @Test
    void crashedGenerationIsFencedReclaimedAndCleanedBeforeNewGenerationBecomesActive() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
            new DataSourceTransactionManager(dataSource));
        String firstToken = UUID.randomUUID().toString();
        String secondToken = UUID.randomUUID().toString();
        String cycleKey = "crash-recovery-cycle-20261207";

        mapper.markDirty(10L, "BTCUSDT");
        Map<String, Object> firstClaim = transaction.execute(status -> {
            mapper.lockScope(10L, "BTCUSDT");
            assertEquals(1, mapper.claimProjectionBuild(10L, "BTCUSDT", firstToken, 60));
            return mapper.lockScope(10L, "BTCUSDT");
        });
        assertEquals(1L, ((Number) firstClaim.get("buildGeneration")).longValue());
        assertEquals(0L, ((Number) firstClaim.get("activeGeneration")).longValue());

        var openedAt = LocalDateTime.of(2026, 12, 7, 0, 0);
        insertProjectedCycle(jdbc, 930L, 0L, cycleKey, "EXCHANGE", openedAt);
        insertProjectedCloseFill(jdbc, 931L, 930L, 0L, 9001L, openedAt);
        insertProjectedCycle(jdbc, 940L, 1L, cycleKey, "EXCHANGE", openedAt);
        insertProjectedCloseFill(jdbc, 941L, 940L, 1L, 9001L, openedAt);

        jdbc.update("""
            UPDATE quant_trade_cycle_scope
            SET build_lease_until=DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 SECOND)
            WHERE credential_id=10 AND symbol='BTCUSDT'
            """);
        assertEquals(0, mapper.renewProjectionBuild(10L, "BTCUSDT", 1L, 1L, firstToken, 60));

        Map<String, Object> secondClaim = transaction.execute(status -> {
            var scope = mapper.lockScope(10L, "BTCUSDT");
            assertEquals(0L, ((Number) scope.get("activeGeneration")).longValue());
            assertEquals(1, mapper.claimProjectionBuild(10L, "BTCUSDT", secondToken, 60));
            return mapper.lockScope(10L, "BTCUSDT");
        });
        assertEquals(2L, ((Number) secondClaim.get("buildGeneration")).longValue());
        assertEquals(0, mapper.renewProjectionBuild(10L, "BTCUSDT", 1L, 1L, firstToken, 60));
        assertEquals(0, mapper.completeGenerationProjection(10L, "BTCUSDT", 1L, 1L,
            firstToken, 0, 0));

        assertEquals(1, mapper.selectScopesWithInactiveGenerations(20).size());
        transaction.executeWithoutResult(status -> {
            mapper.lockScope(10L, "BTCUSDT");
            assertEquals(1, mapper.deleteInactiveCycleFillsBatch(10L, "BTCUSDT", 1000));
            assertEquals(1, mapper.deleteInactiveCyclesBatch(10L, "BTCUSDT", 1000));
        });
        assertEquals(0, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));
        assertEquals(0, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=1
            """, Integer.class));

        insertProjectedCycle(jdbc, 950L, 2L, cycleKey, "EXCHANGE", openedAt);
        insertProjectedCloseFill(jdbc, 951L, 950L, 2L, 9001L, openedAt);
        assertEquals(1, mapper.completeGenerationProjection(10L, "BTCUSDT", 2L, 1L,
            secondToken, 0, 0));
        assertEquals(2L, ((Number) mapper.lockScope(10L, "BTCUSDT").get("activeGeneration")).longValue());

        transaction.executeWithoutResult(status -> {
            mapper.lockScope(10L, "BTCUSDT");
            assertEquals(1, mapper.deleteInactiveCycleFillsBatch(10L, "BTCUSDT", 1000));
            assertEquals(1, mapper.deleteInactiveCyclesBatch(10L, "BTCUSDT", 1000));
        });
        assertEquals(0, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=0
            """, Integer.class));
        assertEquals(0, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=0
            """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=2
            """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM quant_trade_cycle_fill
            WHERE credential_id=10 AND symbol='BTCUSDT' AND projection_generation=2
            """, Integer.class));
        Map<String, Object> completed = mapper.lockScope(10L, "BTCUSDT");
        assertEquals(2L, ((Number) completed.get("activeGeneration")).longValue());
        assertEquals(1L, ((Number) completed.get("projectedVersion")).longValue());
        assertEquals("READY", completed.get("projectionStatus"));
        assertNull(completed.get("buildGeneration"));
        assertTrue(mapper.selectScopesWithInactiveGenerations(20).isEmpty());
    }

    @Test
    void generationBuildLeaseIsExclusiveAndFencesExpiredOrDirtyWorkers() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
            new DataSourceTransactionManager(dataSource));
        String firstToken = UUID.randomUUID().toString();
        String secondToken = UUID.randomUUID().toString();
        String thirdToken = UUID.randomUUID().toString();

        mapper.markDirty(10L, "BTCUSDT");
        Map<String, Object> firstClaim = transaction.execute(status -> {
            var scope = mapper.lockScope(10L, "BTCUSDT");
            assertEquals(1L, ((Number) scope.get("dirtyVersion")).longValue());
            assertEquals(1, mapper.claimProjectionBuild(10L, "BTCUSDT", firstToken, 60));
            return mapper.lockScope(10L, "BTCUSDT");
        });
        assertEquals(1L, ((Number) firstClaim.get("buildGeneration")).longValue());
        assertEquals(1L, ((Number) firstClaim.get("buildDirtyVersion")).longValue());
        assertEquals(firstToken, firstClaim.get("buildToken"));

        int concurrentClaim = transaction.execute(status -> {
            mapper.lockScope(10L, "BTCUSDT");
            return mapper.claimProjectionBuild(10L, "BTCUSDT", secondToken, 60);
        });
        assertEquals(0, concurrentClaim);
        assertEquals(1, mapper.renewProjectionBuild(10L, "BTCUSDT", 1L, 1L, firstToken, 60));

        mapper.markDirty(10L, "BTCUSDT");
        assertEquals(0, mapper.renewProjectionBuild(10L, "BTCUSDT", 1L, 1L, firstToken, 60));
        assertEquals(0, mapper.completeGenerationProjection(10L, "BTCUSDT", 1L, 1L,
            firstToken, 0, 0));

        Map<String, Object> secondClaim = transaction.execute(status -> {
            var scope = mapper.lockScope(10L, "BTCUSDT");
            assertEquals(2L, ((Number) scope.get("dirtyVersion")).longValue());
            assertEquals(1, mapper.claimProjectionBuild(10L, "BTCUSDT", secondToken, 60));
            return mapper.lockScope(10L, "BTCUSDT");
        });
        assertEquals(2L, ((Number) secondClaim.get("buildGeneration")).longValue());

        jdbc.update("""
            UPDATE quant_trade_cycle_scope
            SET build_lease_until=DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 SECOND)
            WHERE credential_id=10 AND symbol='BTCUSDT'
            """);
        assertEquals(0, mapper.renewProjectionBuild(10L, "BTCUSDT", 2L, 2L, secondToken, 60));

        Map<String, Object> thirdClaim = transaction.execute(status -> {
            mapper.lockScope(10L, "BTCUSDT");
            assertEquals(1, mapper.claimProjectionBuild(10L, "BTCUSDT", thirdToken, 60));
            return mapper.lockScope(10L, "BTCUSDT");
        });
        assertEquals(3L, ((Number) thirdClaim.get("buildGeneration")).longValue());
        assertEquals(4L, ((Number) thirdClaim.get("nextGeneration")).longValue());
        assertEquals(0, mapper.completeGenerationProjection(10L, "BTCUSDT", 2L, 2L,
            secondToken, 0, 0));
        assertEquals(1, mapper.completeGenerationProjection(10L, "BTCUSDT", 3L, 2L,
            thirdToken, 1, 2));

        Map<String, Object> completed = mapper.lockScope(10L, "BTCUSDT");
        assertEquals(3L, ((Number) completed.get("activeGeneration")).longValue());
        assertEquals(2L, ((Number) completed.get("projectedVersion")).longValue());
        assertNull(completed.get("buildGeneration"));
        assertNull(completed.get("buildToken"));
        assertNull(completed.get("buildLeaseUntil"));
        assertEquals("READY", completed.get("projectionStatus"));

        mapper.markDirty(10L, "BTCUSDT");
        Map<String, Object> fourthClaim = transaction.execute(status -> {
            mapper.lockScope(10L, "BTCUSDT");
            assertEquals(1, mapper.claimProjectionBuild(10L, "BTCUSDT", UUID.randomUUID().toString(), 60));
            return mapper.lockScope(10L, "BTCUSDT");
        });
        long fourthGeneration = ((Number) fourthClaim.get("buildGeneration")).longValue();
        String fourthToken = (String) fourthClaim.get("buildToken");
        assertEquals(4L, fourthGeneration);
        assertEquals(1, mapper.releaseProjectionBuild(10L, "BTCUSDT", fourthGeneration, fourthToken, "test release"));

        Map<String, Object> released = mapper.lockScope(10L, "BTCUSDT");
        assertEquals(3L, ((Number) released.get("activeGeneration")).longValue());
        assertEquals(2L, ((Number) released.get("projectedVersion")).longValue());
        assertEquals(5L, ((Number) released.get("nextGeneration")).longValue());
        assertEquals("FAILED", released.get("projectionStatus"));
        assertEquals("test release", released.get("lastError"));
        assertNull(released.get("buildGeneration"));
        assertNull(released.get("buildToken"));
        assertNull(released.get("buildLeaseUntil"));
    }

    @Test
    void concurrentDirtyMarkDuringProjectionIsPreservedForNextRebuild() throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var mapper = sqlSession.getMapper(TradeCycleMapper.class);
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
            new DataSourceTransactionManager(dataSource));
        var service = new TradeCycleProjectionService(mapper, new DataSourceTransactionManager(dataSource));
        mapper.markDirty(10L, "BTCUSDT");

        try (var executor = Executors.newSingleThreadExecutor()) {
            var started = new CountDownLatch(1);
            var concurrentUpdate = new AtomicReference<Future<Integer>>();
            transaction.executeWithoutResult(status -> {
                var scope = mapper.lockScope(10L, "BTCUSDT");
                assertEquals(1L, ((Number) scope.get("dirtyVersion")).longValue());

                concurrentUpdate.set(executor.submit(() -> {
                    started.countDown();
                    return mapper.markDirty(10L, "BTCUSDT");
                }));
                try {
                    assertTrue(started.await(5, TimeUnit.SECONDS));
                    assertThrows(TimeoutException.class,
                        () -> concurrentUpdate.get().get(200, TimeUnit.MILLISECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("等待并发 dirty 标记线程中断", interrupted);
                }

                String buildToken = UUID.randomUUID().toString();
                assertEquals(1, mapper.claimProjectionBuild(10L, "BTCUSDT", buildToken, 60));
                Map<String, Object> building = mapper.lockScope(10L, "BTCUSDT");
                assertEquals(1L, ((Number) building.get("buildDirtyVersion")).longValue());
                assertEquals(1, mapper.completeGenerationProjection(10L, "BTCUSDT",
                    ((Number) building.get("buildGeneration")).longValue(), 1L, buildToken, 0, 0));
            });

            concurrentUpdate.get().get(5, TimeUnit.SECONDS);
            assertEquals(2L, jdbc.queryForObject(
                "SELECT dirty_version FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
                Long.class));
            assertEquals(1L, jdbc.queryForObject(
                "SELECT projected_version FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
                Long.class));

            service.projectNow(10L, "BTCUSDT");
            assertEquals(2L, jdbc.queryForObject(
                "SELECT projected_version FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
                Long.class));
            assertEquals("READY", jdbc.queryForObject(
                "SELECT projection_status FROM quant_trade_cycle_scope WHERE credential_id=10 AND symbol='BTCUSDT'",
                String.class));
        }
    }

    private void insertProjectedCycle(JdbcTemplate jdbc, long id, long generation, String cycleKey,
                                      String reconstructionSource, LocalDateTime openedAt) {
        jdbc.update("""
            INSERT INTO quant_trade_cycle
                (id,cycle_key,credential_id,symbol,projection_generation,position_side,status,
                 reconstruction_source,reconciliation_status,opened_at,closed_at,opening_quantity,
                 opening_notional,entry_price,closing_quantity,closing_notional,close_price,
                 remaining_quantity,realized_pnl,commission_display,commission_by_asset,fill_count,
                 created_at,updated_at)
            VALUES (?, ?,10,'BTCUSDT',?,'LONG','CLOSED',?,'VERIFIED',?,?,1,100,100,1,110,110,0,10,
                    'USDT 0.01',JSON_OBJECT('USDT',0.01),2,CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3))
            """, id, cycleKey, generation, reconstructionSource, openedAt, openedAt.plusHours(1));
    }

    private void insertProjectedCloseFill(JdbcTemplate jdbc, long id, long cycleId, long generation,
                                          long exchangeTradeId, LocalDateTime tradeTime) {
        jdbc.update("""
            INSERT INTO quant_trade_cycle_fill
                (id,cycle_id,credential_id,symbol,projection_generation,exchange_trade_id,exchange_order_id,
                 allocation_seq,fill_role,position_side,allocated_quantity,price,trade_time,created_at)
            VALUES (?, ?,10,'BTCUSDT',?,?,2001,0,'CLOSE','LONG',1,110,?,CURRENT_TIMESTAMP(3))
            """, id, cycleId, generation, exchangeTradeId, tradeTime);
    }

    private void insertRawTrade(JdbcTemplate jdbc, long id, long tradeId, long orderId,
                                String symbol, String quantity) {
        jdbc.update("""
            INSERT INTO quant_trade
                (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,
                 quantity,price,commission,commission_asset,realized_pnl,trade_time)
            VALUES (?,10,?,?,?,'BUY','BOTH',?,100,0,'USDT',0,
                    DATE_ADD('2026-12-07 00:00:00', INTERVAL ? SECOND))
            """, id, symbol, tradeId, orderId, new java.math.BigDecimal(quantity), tradeId);
    }

    private void insertOrder(JdbcTemplate jdbc, long orderId, String symbol, String executedQuantity) {
        jdbc.update("""
            INSERT INTO quant_order (credential_id,symbol,exchange_order_id,executed_quantity)
            VALUES (10,?,?,?)
            """, symbol, orderId, new java.math.BigDecimal(executedQuantity));
    }

    private DriverManagerDataSource mysqlDataSource(String url) {
        var source = new DriverManagerDataSource();
        source.setDriverClassName("com.mysql.cj.jdbc.Driver");
        source.setUrl(url);
        source.setUsername(System.getenv("QUANT_MYSQL_USER"));
        source.setPassword(System.getenv("QUANT_MYSQL_PASSWORD"));
        return source;
    }

    private void insertFill(JdbcTemplate jdbc, long id, long tradeId, long orderId,
                            String quantity, String price, String cycleKey) {
        jdbc.update("""
            INSERT INTO quant_trade
                (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,position_side,
                 strategy_instance_id,quantity,price,commission,commission_asset,realized_pnl,trade_time)
            VALUES (?,?, 'BTCUSDT', ?, ?, 'BUY', 'BOTH', 5001, ?, ?, 0.0100000000, 'USDT', 0,
                    DATE_ADD('2026-12-07 00:00:00', INTERVAL ? SECOND))
            """, id, 10L, tradeId, orderId, new java.math.BigDecimal(quantity),
            new java.math.BigDecimal(price), tradeId);

        jdbc.update("""
            INSERT INTO quant_strategy_order_intent
                (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,
                 position_side,fill_role,exchange_side,position_cycle_key)
            VALUES (10,'BTCUSDT',?,5000,5001,'LONG','OPEN','BUY',?)
            """, orderId, cycleKey);
    }

    private static void createSchema(JdbcTemplate jdbc) {
        jdbc.execute("""
            CREATE TABLE quant_trade (
                id BIGINT NOT NULL PRIMARY KEY,
                credential_id BIGINT NOT NULL,
                symbol VARCHAR(32) NOT NULL,
                exchange_trade_id BIGINT NOT NULL,
                exchange_order_id BIGINT NOT NULL,
                side VARCHAR(10) NOT NULL,
                position_side VARCHAR(20) NULL,
                strategy_instance_id BIGINT NULL,
                quantity DECIMAL(20,10) NOT NULL,
                price DECIMAL(20,10) NOT NULL,
                commission DECIMAL(20,10) NOT NULL,
                commission_asset VARCHAR(32) NULL,
                realized_pnl DECIMAL(20,10) NOT NULL,
                trade_time DATETIME NOT NULL,
                KEY idx_quant_trade_cycle_scope (credential_id,symbol,trade_time,exchange_trade_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_order (
                credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
                exchange_order_id BIGINT NOT NULL, client_order_id VARCHAR(128) NULL,
                strategy_instance_id BIGINT NULL, side VARCHAR(10) NULL, position_side VARCHAR(20) NULL,
                reduce_only_source VARCHAR(24) NULL, reduce_only CHAR(1) NULL,
                close_position CHAR(1) NULL, executed_quantity DECIMAL(20,8) NULL,
                PRIMARY KEY (credential_id,symbol,exchange_order_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_order_intent (
                credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
                exchange_order_id BIGINT NOT NULL, strategy_id BIGINT NOT NULL,
                strategy_instance_id BIGINT NOT NULL, position_side VARCHAR(5) NOT NULL,
                fill_role VARCHAR(5) NOT NULL, exchange_side VARCHAR(4) NOT NULL,
                position_cycle_key VARCHAR(36) NULL,
                PRIMARY KEY (credential_id,symbol,exchange_order_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_pre_dispatch_intent (
                credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
                client_order_id VARCHAR(80) NOT NULL, operation_type VARCHAR(5) NOT NULL,
                position_side VARCHAR(5) NOT NULL, position_cycle_key VARCHAR(36) NULL,
                exchange_side VARCHAR(4) NOT NULL, strategy_instance_id BIGINT NOT NULL,
                UNIQUE KEY uq_pre_dispatch_client (credential_id,symbol,client_order_id)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_execution_record (
                credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
                exchange_order_id BIGINT NOT NULL, operation_type VARCHAR(8) NOT NULL,
                KEY idx_quant_execution_cycle_lookup (credential_id,symbol,exchange_order_id,operation_type)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_strategy_fill_journal (
                credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
                exchange_trade_id BIGINT NOT NULL, position_side VARCHAR(20) NULL,
                attribution_status VARCHAR(24) NULL, commission DECIMAL(20,10) NULL,
                commission_asset VARCHAR(32) NULL, realized_pnl DECIMAL(20,10) NULL
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_credential (
                id BIGINT NOT NULL PRIMARY KEY, account_name VARCHAR(100) NOT NULL,
                effective_time DATETIME(3) NULL
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade_close_equity (
                credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
                exchange_order_id BIGINT NOT NULL, closing_equity DECIMAL(20,8) NULL,
                wallet_balance DECIMAL(20,8) NULL, unrealized_pnl DECIMAL(20,8) NULL,
                captured_at DATETIME(3) NULL, rest_response_received_at DATETIME(3) NULL,
                capture_source VARCHAR(24) NULL, account_update_transaction_time DATETIME(3) NULL
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade_cycle_scope (
                credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
                active_projection_generation BIGINT NOT NULL DEFAULT 0,
                next_projection_generation BIGINT NOT NULL DEFAULT 1,
                build_generation BIGINT NULL, build_dirty_version BIGINT NULL,
                build_token VARCHAR(64) NULL, build_lease_until DATETIME(3) NULL,
                dirty_version BIGINT NOT NULL DEFAULT 0, projected_version BIGINT NOT NULL DEFAULT 0,
                projection_status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
                incomplete_count INT NOT NULL DEFAULT 0, inferred_count INT NOT NULL DEFAULT 0,
                last_error VARCHAR(1000) NULL, last_projected_at DATETIME(3) NULL,
                updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                PRIMARY KEY (credential_id,symbol)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade_cycle (
                id BIGINT NOT NULL PRIMARY KEY, cycle_key VARCHAR(64) NOT NULL,
                credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
                projection_generation BIGINT NOT NULL DEFAULT 0,
                position_side VARCHAR(8) NOT NULL, status VARCHAR(24) NOT NULL,
                reconstruction_source VARCHAR(16) NOT NULL, reconciliation_status VARCHAR(24) NOT NULL,
                reconciliation_reason VARCHAR(500) NULL, opened_at DATETIME(3) NULL, closed_at DATETIME(3) NULL,
                opening_quantity DECIMAL(20,10) NOT NULL, opening_notional DECIMAL(20,10) NOT NULL,
                entry_price DECIMAL(20,10) NULL, closing_quantity DECIMAL(20,10) NOT NULL,
                closing_notional DECIMAL(20,10) NOT NULL, close_price DECIMAL(20,10) NULL,
                remaining_quantity DECIMAL(20,10) NOT NULL, realized_pnl DECIMAL(20,10) NULL,
                commission_display VARCHAR(1000) NOT NULL, commission_by_asset JSON NOT NULL,
                fill_count INT NOT NULL, created_at DATETIME(3) NOT NULL, updated_at DATETIME(3) NOT NULL,
                UNIQUE KEY uk_cycle_generation_key (credential_id,symbol,projection_generation,cycle_key)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_trade_cycle_fill (
                id BIGINT NOT NULL PRIMARY KEY, cycle_id BIGINT NOT NULL,
                credential_id BIGINT NOT NULL, symbol VARCHAR(32) NOT NULL,
                projection_generation BIGINT NOT NULL DEFAULT 0,
                exchange_trade_id BIGINT NOT NULL, exchange_order_id BIGINT NOT NULL,
                allocation_seq INT NOT NULL, fill_role VARCHAR(8) NOT NULL,
                position_side VARCHAR(8) NOT NULL, allocated_quantity DECIMAL(20,10) NOT NULL,
                price DECIMAL(20,10) NOT NULL, commission DECIMAL(20,10) NULL,
                commission_asset VARCHAR(32) NULL, realized_pnl DECIMAL(20,10) NULL,
                trade_time DATETIME(3) NOT NULL, created_at DATETIME(3) NOT NULL,
                UNIQUE KEY uk_cycle_fill_generation
                    (credential_id,symbol,projection_generation,exchange_trade_id,allocation_seq)
            ) ENGINE=InnoDB
            """);
    }
}
