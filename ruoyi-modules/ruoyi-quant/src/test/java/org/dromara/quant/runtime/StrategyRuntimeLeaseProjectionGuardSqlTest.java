package org.dromara.quant.runtime;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class StrategyRuntimeLeaseProjectionGuardSqlTest {

    @Test
    void periodicOrderVerificationCandidatesMustBeRecentAndBounded() throws Exception {
        String mapper;
        try (var stream = getClass().getClassLoader().getResourceAsStream("mapper/quant/QuantOrderMapper.xml")) {
            org.junit.jupiter.api.Assertions.assertNotNull(stream, "quant order mapper XML must be available");
            mapper = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        int queryStart = mapper.indexOf("<select id=\"selectPendingFillHistoryVerificationOrders\"");
        int queryEnd = mapper.indexOf("</select>", queryStart);
        assertTrue(queryStart >= 0 && queryEnd > queryStart,
            "periodic order verification query must exist");
        String query = mapper.substring(queryStart, queryEnd);
        assertTrue(query.contains("AND symbol=#{symbol}"),
            "candidate query must retain the credential/symbol index prefix");
        assertTrue(query.contains("fill_history_verification_attempted_at<=DATE_SUB(UTC_TIMESTAMP(), INTERVAL 5 MINUTE)")
                && query.contains("COALESCE(fill_history_verification_attempted_at, exchange_created_at)"),
            "failed candidates must cool down and allow later orders to rotate forward");
        assertTrue(query.contains("exchange_order_id IS NOT NULL")
                && query.contains("executed_quantity>0")
                && query.contains("status IN ('FILLED','PARTIALLY_FILLED')")
                && query.contains("INTERVAL 3 MONTH")
                && query.contains("fill_history_verified_at IS NULL")
                && query.contains("LIMIT #{limit}"),
            "periodic verification candidates must be recent, filled, unverified, and bounded");
    }

    @Test
    void tradeLeaseCannotBeTakenOverWhileSiblingFillProjectionIsBlocked() throws Exception {
        String xml;
        try (var stream = getClass().getClassLoader().getResourceAsStream("mapper/quant/StrategyRuntimeLeaseMapper.xml")) {
            org.junit.jupiter.api.Assertions.assertNotNull(stream, "strategy runtime lease mapper XML must be available");
            xml = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }

        int tradeGuard = xml.indexOf("#{leaseType}<>'TRADE'");
        int acceptedFillGuard = xml.indexOf("FROM quant_execution_record e");
        int acceptedOrderLookup = xml.indexOf("FROM quant_order o\n                    WHERE o.credential_id=e.credential_id", acceptedFillGuard);
        int orderHistoryVerificationGuard = xml.indexOf("o.fill_history_verified_at IS NULL");
        int unresolvedJournalGuard = xml.indexOf("j.attribution_status IS NULL OR j.attribution_status<>'ATTRIBUTED'");
        int journalAllocationGuard = xml.indexOf("FROM quant_strategy_fill_journal j", unresolvedJournalGuard + 1);
        int orderFillGuard = xml.indexOf("FROM quant_order o\n              WHERE o.strategy_instance_id", journalAllocationGuard + 1);
        int allocationGuard = xml.indexOf("FROM quant_strategy_fill_allocation a", orderFillGuard);
        int projectionGuard = xml.indexOf("i.fill_projection_status IN ('BLOCKED', 'REBUILDING')");
        int hedgeRoundGuard = xml.indexOf("FROM quant_strategy_hedge_round r");

        assertTrue(tradeGuard >= 0, "fill completeness barriers must remain inside TRADE-only takeover checks");
        assertTrue(acceptedFillGuard > tradeGuard && acceptedOrderLookup > acceptedFillGuard
                && acceptedOrderLookup < orderFillGuard,
            "a confirmed FILLED execution must block takeover until its local order ledger row exists");
        String acceptedGuard = xml.substring(acceptedFillGuard, orderFillGuard);
        assertTrue(acceptedGuard.contains("e.execution_status IN ('CONFIRMED', 'RECOVERED')")
                && acceptedGuard.contains("e.exchange_order_status='FILLED'")
                && acceptedGuard.contains("o.exchange_order_id=e.exchange_order_id"),
            "the pre-order-ledger barrier must target confirmed FILLED facts and match the exact exchange order");

        assertTrue(orderHistoryVerificationGuard > acceptedOrderLookup && orderHistoryVerificationGuard < unresolvedJournalGuard,
            "sibling FILLED orders must have persisted order-level collection completeness before lease takeover");
        String orderHistoryVerification = xml.substring(xml.lastIndexOf("FROM quant_order o", orderHistoryVerificationGuard), unresolvedJournalGuard);
        assertTrue(orderHistoryVerification.contains("fill_history_verified_quantity<>o.executed_quantity")
                && orderHistoryVerification.contains("fill_history_verified_trade_count")
                && orderHistoryVerification.contains("SELECT COUNT(*)")
                && orderHistoryVerification.contains("o.exchange_created_at>=DATE_SUB(UTC_TIMESTAMP(), INTERVAL 3 MONTH)")
                && orderHistoryVerification.contains("UPPER(c.run_mode)='LIVE'")
                && orderHistoryVerification.contains("SUM(j.quantity)")
                && orderHistoryVerification.contains("j.exchange_order_id=o.exchange_order_id"),
            "order-level completeness must match verified quantity and raw journal cardinality");

        assertTrue(unresolvedJournalGuard > orderHistoryVerificationGuard && unresolvedJournalGuard < journalAllocationGuard
                && journalAllocationGuard < orderFillGuard,
            "each captured raw fill must be resolved and matched before order-level aggregate checks");
        String unresolvedJournal = xml.substring(unresolvedJournalGuard, journalAllocationGuard);
        assertTrue(unresolvedJournal.contains("j.attribution_status IS NULL OR j.attribution_status<>'ATTRIBUTED'")
                && unresolvedJournal.contains("source_order.strategy_instance_id<>#{instanceId}"),
            "unresolved raw fills belonging to a sibling order must block takeover");
        String journalIdentity = xml.substring(journalAllocationGuard, orderFillGuard);
        assertTrue(journalIdentity.contains("a.exchange_trade_id=j.exchange_trade_id")
                && journalIdentity.contains("a.exchange_order_id=j.exchange_order_id")
                && journalIdentity.contains("a.allocated_qty=j.quantity"),
            "every raw exchange trade identity and quantity must have an exact immutable allocation");
        
        assertTrue(orderFillGuard > acceptedOrderLookup && orderFillGuard < allocationGuard,
            "a sibling order with executed quantity not yet fully allocated must block TRADE takeover");
        String orderGuard = xml.substring(orderFillGuard, allocationGuard);
        assertTrue(orderGuard.contains("o.strategy_instance_id<>#{instanceId}")
                && orderGuard.contains("o.credential_id=#{credentialId}")
                && orderGuard.contains("o.symbol=#{symbol}"),
            "order completeness must be scoped to another instance on the same credential and symbol");

        assertTrue(orderGuard.contains("source.fill_projection_status IN ('PENDING', 'BLOCKED', 'REBUILDING')")
                && orderGuard.contains("source.id=o.strategy_instance_id"),
            "an order's source strategy projection must be ready before another instance can take over");

        assertTrue(allocationGuard > orderFillGuard && allocationGuard < projectionGuard,
            "allocation coverage must be checked before the projection-state barrier");
        String allocationCoverage = xml.substring(allocationGuard, projectionGuard);
        assertTrue(allocationCoverage.contains("SUM(a.allocated_qty)")
                && allocationCoverage.contains("a.exchange_order_id=o.exchange_order_id"),
            "allocation coverage must be compared by exact exchange order identity");
        assertTrue(allocationCoverage.contains("o.executed_quantity IS NULL OR o.executed_quantity<=0")
                && allocationCoverage.contains("), 0)<>o.executed_quantity"),
            "unknown FILLED/PARTIALLY_FILLED quantity and any allocation mismatch must block");

        assertTrue(projectionGuard > allocationGuard && projectionGuard < hedgeRoundGuard,
            "a sibling instance with incomplete fill projection must continue to block TRADE takeover");
        assertTrue(xml.substring(projectionGuard, hedgeRoundGuard).contains("i.credential_id=#{credentialId}")
                && xml.substring(projectionGuard, hedgeRoundGuard).contains("UPPER(s.symbol)=UPPER(#{symbol})")
                && xml.substring(projectionGuard, hedgeRoundGuard).contains("i.id<>#{instanceId}"),
            "projection barrier must be scoped to the same credential and symbol while excluding the recovering owner");
    }
}
