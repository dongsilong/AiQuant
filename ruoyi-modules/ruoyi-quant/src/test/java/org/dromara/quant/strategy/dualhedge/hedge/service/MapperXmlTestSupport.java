package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.Map;

final class MapperXmlTestSupport {
    private static final String NAMESPACE =
        "org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper";

    private MapperXmlTestSupport() {
    }

    static String statement(String id) throws IOException {
        var configuration = new Configuration();
        var resource = new ClassPathResource("mapper/quant/QuantStrategyHedgeRoundMapper.xml");
        try (var input = resource.getInputStream()) {
            new XMLMapperBuilder(input, configuration, resource.toString(),
                configuration.getSqlFragments()).parse();
        }
        var boundSql = configuration.getMappedStatement(NAMESPACE + "." + id).getBoundSql(Map.of());
        String sql = boundSql.getSql();
        for (var mapping : boundSql.getParameterMappings()) {
            sql = sql.replaceFirst("\\?", java.util.regex.Matcher.quoteReplacement("#{" + mapping.getProperty() + "}"));
        }
        return sql;
    }
}
