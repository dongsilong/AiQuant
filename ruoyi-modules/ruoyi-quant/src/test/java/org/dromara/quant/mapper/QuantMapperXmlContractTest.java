package org.dromara.quant.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuantMapperXmlContractTest {

    @Test
    void everyQuantMapperXmlCanBeLoadedTogether() throws Exception {
        Resource[] resources = new PathMatchingResourcePatternResolver()
            .getResources("classpath*:mapper/quant/**/*.xml");
        assertFalse(resources.length == 0, "Quant Mapper XML resources must exist");

        Arrays.sort(resources, java.util.Comparator.comparing(Resource::getFilename));
        var configuration = new Configuration();
        int parsedStatements = 0;

        for (Resource resource : resources) {
            int statementsBefore = configuration.getMappedStatementNames().size();
            try (var input = resource.getInputStream()) {
                new XMLMapperBuilder(input, configuration, resource.toString(),
                    configuration.getSqlFragments()).parse();
            }
            int statementsAfter = configuration.getMappedStatementNames().size();
            assertTrue(statementsAfter > statementsBefore,
                () -> "Mapper XML must define at least one statement: " + resource.getFilename());
            parsedStatements += statementsAfter - statementsBefore;
        }

        assertTrue(parsedStatements > 0, "Quant Mapper XML statements must be registered");
    }

    @Test
    void terminatingUnsentCloseAfterProtectionFillChecksClaimExpiryInSql() throws Exception {
        String resource = "mapper/quant/QuantExecutionRecordMapper.xml";
        var configuration = new Configuration();
        try (var input = org.apache.ibatis.io.Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, configuration, resource, configuration.getSqlFragments()).parse();
        }
        String statement = "org.dromara.quant.execution.mapper.QuantExecutionRecordMapper.failReservedManualCloseAfterProtectionFill";
        String sql = configuration.getMappedStatement(statement).getBoundSql(java.util.Map.of()).getSql();
        assertTrue(sql.contains("claim_until <= ?"));
        assertFalse(sql.contains("&lt;"));
    }
}
