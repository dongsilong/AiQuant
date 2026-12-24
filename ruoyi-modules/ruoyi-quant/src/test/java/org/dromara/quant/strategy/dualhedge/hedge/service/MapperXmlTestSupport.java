package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

final class MapperXmlTestSupport {
    private static final String NAMESPACE =
        "org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper";

    private MapperXmlTestSupport() {
    }

    static String statement(String id) throws IOException {
        return statement("mapper/quant/strategy/dualhedge/QuantStrategyHedgeRoundMapper.xml", NAMESPACE, id);
    }

    static String statement(String resourcePath, String namespace, String id) throws IOException {
        var configuration = new Configuration();
        var resource = new ClassPathResource(resourcePath);
        try (var input = resource.getInputStream()) {
            new XMLMapperBuilder(input, configuration, resource.toString(),
                configuration.getSqlFragments()).parse();
        }
        configuration.getMappedStatement(namespace + "." + id);
        String xml;
        try (var input = resource.getInputStream()) {
            xml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var pattern = Pattern.compile("(?s)<(?:select|insert|update|delete)\\s+id=\""
            + Pattern.quote(id) + "\"[^>]*>\\s*<!\\[CDATA\\[(.*?)]]>\\s*</(?:select|insert|update|delete)>");
        var matcher = pattern.matcher(xml);
        if (!matcher.find()) {
            throw new IllegalArgumentException("Mapper XML statement must contain a CDATA SQL body: " + id);
        }
        return matcher.group(1).trim();
    }
}
