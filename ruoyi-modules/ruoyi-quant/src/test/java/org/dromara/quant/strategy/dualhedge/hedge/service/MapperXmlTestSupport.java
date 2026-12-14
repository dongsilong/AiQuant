package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.parsing.XPathParser;
import org.apache.ibatis.session.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;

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
        configuration.getMappedStatement(NAMESPACE + "." + id);
        try (var input = resource.getInputStream()) {
            return new XPathParser(input, true, configuration.getVariables(), null)
                .evalNode("/mapper/*[@id='" + id + "']")
                .getStringBody();
        }
    }
}
