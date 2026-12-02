package org.dromara.quant.runtime;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class StrategyRuntimeLeaseProjectionGuardSqlTest {

    @Test
    void tradeLeaseCannotBeTakenOverWhileSiblingFillProjectionIsBlocked() throws Exception {
        String xml;
        try (var stream = getClass().getClassLoader().getResourceAsStream("mapper/quant/StrategyRuntimeLeaseMapper.xml")) {
            org.junit.jupiter.api.Assertions.assertNotNull(stream, "strategy runtime lease mapper XML must be available");
            xml = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }

        int tradeGuard = xml.indexOf("lease_type}<>'TRADE'");
        int acceptedFillGuard = xml.indexOf("FROM quant_execution_record e");
        int orderFillGuard = xml.indexOf("FROM quant_order o");
        int allocationGuard = xml.indexOf("FROM quant_strategy_fill_allocation a");
        int projectionGuard = xml.indexOf("i.fill_projection_status IN ('BLOCKED', 'REBUILDING')");
        int hedgeRoundGuard = xml.indexOf("FROM quant_strategy_hedge_round r");

        assertTrue(tradeGuard >= 0, "fill completeness barriers must remain inside TRADE-only takeover checks");
        assertTrue(acceptedFillGuard > tradeGuard && acceptedFillGuard < orderFillGuard,
            "a confirmed FILLED execution must block takeover until its local order ledger row exists");
        String acceptedGuard = xml.substring(acceptedFillGuard, orderFillGuard);
        assertTrue(acceptedGuard.contains("e.execution_status IN ('CONFIRMED', 'RECOVERED')")
                && acceptedGuard.contains("e.exchange_order_status='FILLED'"),
            "the pre-order-ledger barrier must target confirmed exchange FILLED facts");
        assertTrue(acceptedGuard.contains("o.exchange_order_id=e.exchange_order_id"),
            "the execution record must be matched to its exact local exchange order identity");

        assertTrue(orderFillGuard > acceptedFillGuard && orderFillGuard < allocationGuard,
            "a sibling order with executed quantity not yet fully allocated must block TRADE takeover");
        String orderGuard = xml.substring(orderFillGuard, allocationGuard);
        assertTrue(orderGuard.contains("o.strategy_instance_id<>#{instanceId}"),
            "only another strategy instance's order may block takeover");
        assertTrue(orderGuard.contains("o.credential_id=#{credentialId}") && orderGuard.contains("o.symbol=#{symbol}"),
            "order completeness must be scoped to the same credential and symbol");

        assertTrue(allocationGuard > orderFillGuard && allocationGuard < projectionGuard,
            "allocation coverage must be checked before the projection-state barrier");
        String allocationCoverage = xml.substring(allocationGuard, projectionGuard);
        assertTrue(allocationCoverage.contains("SUM(a.allocated_qty)")
                && allocationCoverage.contains("a.exchange_order_id=o.exchange_order_id"),
            "allocation coverage must be compared by exact exchange order identity");
        assertTrue(allocationCoverage.contains("COALESCE(o.executed_quantity, 0)>0")
                && allocationCoverage.contains("), 0)<o.executed_quantity"),
            "unknown/zero execution quantity must not block, while any unallocated executed quantity must block");

        assertTrue(projectionGuard > allocationGuard && projectionGuard < hedgeRoundGuard,
            "a sibling instance with incomplete fill projection must continue to block TRADE takeover");
        assertTrue(xml.substring(projectionGuard, hedgeRoundGuard).contains("i.credential_id=#{credentialId}"),
            "projection barrier must be scoped to the same credential");
        assertTrue(xml.substring(projectionGuard, hedgeRoundGuard).contains("UPPER(s.symbol)=UPPER(#{symbol})"),
            "projection barrier must be scoped to the same symbol");
        assertTrue(xml.substring(projectionGuard, hedgeRoundGuard).contains("i.id<>#{instanceId}"),
            "the recovering owner must not block its own lease");
    }
}
