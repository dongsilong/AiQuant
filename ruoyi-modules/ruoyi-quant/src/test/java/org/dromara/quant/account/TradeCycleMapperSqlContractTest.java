package org.dromara.quant.account;

import org.dromara.quant.account.mapper.TradeCycleMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class TradeCycleMapperSqlContractTest {

    @Test
    void obsoleteAndGenerationUnsafeMapperOperationsAreAbsent() throws IOException {
        String mapperXml;
        try (InputStream input = getClass().getResourceAsStream("/mapper/quant/TradeCycleMapper.xml")) {
            if (input == null) {
                throw new IllegalStateException("TradeCycleMapper.xml is not on the test classpath");
            }
            mapperXml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }

        for (String statementId : java.util.List.of(
            "deleteCycleFills", "deleteCycles", "insertCycle", "insertCycleFill", "completeProjection",
            "countSourceFills", "selectSourceFills", "upsertGenerationCycle",
            "upsertGenerationCycleFill", "markFailed")) {
            assertFalse(mapperXml.contains("id=\"" + statementId + "\""),
                statementId + " must not expose obsolete or generation-unsafe operations");
        }
        assertFalse(java.util.Arrays.stream(TradeCycleMapper.class.getDeclaredMethods())
            .anyMatch(method -> java.util.Set.of(
                "deleteCycleFills", "deleteCycles", "insertCycle", "insertCycleFill", "completeProjection",
                "countSourceFills", "selectSourceFills", "upsertGenerationCycle",
                "upsertGenerationCycleFill", "markFailed")
                .contains(method.getName())),
            "obsolete or generation-unsafe mapper methods must not be exposed");
    }

    @Test
    void sourceFillProjectionUsesPageScopedIndexedIntentAndExecutionLookups() throws IOException {
        String mapperXml;
        try (InputStream input = getClass().getResourceAsStream("/mapper/quant/TradeCycleMapper.xml")) {
            if (input == null) {
                throw new IllegalStateException("TradeCycleMapper.xml is not on the test classpath");
            }
            mapperXml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        int joinsStart = mapperXml.indexOf("<sql id=\"sourceFillProjectionJoins\">");
        int joinsEnd = mapperXml.indexOf("</sql>", joinsStart);
        assertTrue(joinsStart >= 0 && joinsEnd > joinsStart, "source fill joins must exist");
        String joins = mapperXml.substring(joinsStart, joinsEnd);

        assertTrue(joins.contains("LEFT JOIN LATERAL ("));
        assertTrue(joins.contains("p.client_order_id=o.client_order_id"));
        assertTrue(joins.contains("e.exchange_order_id=t.exchange_order_id"));
        assertTrue(joins.contains("idx_quant_execution_cycle_lookup") == false,
            "index definitions belong to schema/EXPLAIN, not SQL join predicates");
        assertFalse(joins.contains("GROUP BY credential_id,symbol,client_order_id"),
            "pre-dispatch history must not be re-aggregated in full for every keyset page");
        assertFalse(joins.contains("GROUP BY credential_id,symbol,exchange_order_id"),
            "execution history must be looked up for page rows, not aggregated across the whole scope");
    }

    @Test
    void closeAccountBalancesUseOnlySnapshotForFinalCloseOrder() throws IOException {
        String mapperXml;
        try (InputStream input = getClass().getResourceAsStream("/mapper/quant/TradeCycleMapper.xml")) {
            if (input == null) {
                throw new IllegalStateException("TradeCycleMapper.xml is not on the test classpath");
            }
            mapperXml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        int selectStart = mapperXml.indexOf("<select id=\"selectCycles\"");
        int selectEnd = mapperXml.indexOf("</select>", selectStart);
        assertTrue(selectStart >= 0 && selectEnd > selectStart, "selectCycles SQL must exist");
        String sql = mapperXml.substring(selectStart, selectEnd);

        assertTrue(sql.contains("<when test=\"sortField == 'closedAt'\">"));
        assertTrue(sql.contains("CASE WHEN COALESCE(last_close_fill.trade_time,c.closed_at) IS NULL THEN 1 ELSE 0 END ASC"));
        assertTrue(sql.contains("COALESCE(last_close_fill.trade_time,c.closed_at) ${sortOrder}"));
        assertTrue(sql.contains("c.opened_at ${sortOrder},c.id DESC"));

        assertTrue(sql.contains("LEFT JOIN quant_trade_cycle_fill last_close_fill"));
        assertTrue(sql.contains("last_close_fill.id=("));
        assertTrue(sql.contains("WHERE f.cycle_id=c.id"));
        assertTrue(sql.contains("AND f.fill_role='CLOSE'"));
        assertTrue(sql.contains("ORDER BY f.trade_time DESC,f.id DESC"));
        assertTrue(sql.contains("INNER JOIN quant_trade_cycle_scope s"));
        assertTrue(sql.contains("s.active_projection_generation=c.projection_generation"));
        assertTrue(sql.contains("f.projection_generation=c.projection_generation"));

        int countCyclesStart = mapperXml.indexOf("<select id=\"countCycles\"");
        int countCyclesEnd = mapperXml.indexOf("</select>", countCyclesStart);
        String countCyclesSql = mapperXml.substring(countCyclesStart, countCyclesEnd);
        assertTrue(countCyclesSql.contains("s.active_projection_generation=c.projection_generation"));

        int countInferredStart = mapperXml.indexOf("<select id=\"countInferredCycles\"");
        int countInferredEnd = mapperXml.indexOf("</select>", countInferredStart);
        String countInferredSql = mapperXml.substring(countInferredStart, countInferredEnd);
        assertTrue(countInferredSql.contains("s.active_projection_generation=c.projection_generation"));

        assertTrue(sql.contains("LEFT JOIN quant_trade_close_equity ce"));
        assertTrue(sql.contains("ce.exchange_order_id=last_close_fill.exchange_order_id"));

        assertTrue(sql.contains("ce.closing_equity AS closingEquity"));
        assertTrue(sql.contains("ce.wallet_balance AS walletBalance"));
        assertTrue(sql.contains("ce.unrealized_pnl AS unrealizedPnl"));
        assertTrue(sql.contains("DATE_FORMAT(ce.captured_at"));
        assertTrue(sql.contains("COALESCE(ce.rest_response_received_at, ce.captured_at)"));
        assertTrue(sql.contains("AS closingEquityResponseReceivedAt"));
        assertTrue(sql.contains("ce.capture_source AS closingEquityCaptureSource"));
        assertTrue(sql.contains("last_close_fill.trade_time"));
        assertTrue(sql.contains("AS closeEventTime"));
        assertTrue(sql.contains("DATE_FORMAT(ce.account_update_transaction_time"));

        assertFalse(sql.contains("close_fill.cycle_id=c.id"),
            "balance fields must not fall back to snapshots from earlier close orders");
        assertFalse(sql.contains("ORDER BY snapshot.captured_at DESC"),
            "balance fields must come from one final-order snapshot, not independently selected snapshots");
    }
}
