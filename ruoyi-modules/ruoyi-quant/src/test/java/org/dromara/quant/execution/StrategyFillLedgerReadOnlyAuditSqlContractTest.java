package org.dromara.quant.execution;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class StrategyFillLedgerReadOnlyAuditSqlContractTest {
    private static final Path AUDIT_SQL = Path.of("script", "sql", "quant", "quant_fill_ledger_read_only_audit.sql");

    private static String sql() throws IOException {
        Path directory = Path.of("").toAbsolutePath().normalize();
        while (directory != null) {
            Path candidate = directory.resolve(AUDIT_SQL);
            if (Files.isRegularFile(candidate)) {
                return Files.readString(candidate);
            }
            directory = directory.getParent();
        }
        throw new IOException("Missing repository SQL file: " + AUDIT_SQL);
    }

    private static String section(String sql, char current, char next) {
        String startMarker = "-- " + current + ".";
        String endMarker = "-- " + next + ".";
        int start = sql.indexOf(startMarker);
        int end = sql.indexOf(endMarker, start + startMarker.length());
        if (start < 0 || end <= start) {
            throw new IllegalStateException("Missing audit section " + current + " or following section " + next);
        }
        return sql.substring(start, end);
    }

    @Test
    void everyAuditStatementIsReadOnlyAndAllTwelveSectionsArePresent() throws IOException {
        String sql = sql();
        String executable = sql.replaceAll("(?s)/\\*.*?\\*/", "")
            .replaceAll("(?m)^\\s*--.*$", "")
            .trim();
        List<String> statements = new ArrayList<>();
        for (String statement : executable.split(";")) {
            if (!statement.isBlank()) {
                statements.add(statement.trim());
            }
        }

        long auditResultSets = statements.stream()
            .filter(statement -> statement.matches("(?is)^(?:SELECT|WITH)\\b[\\s\\S]*"))
            .filter(statement -> !statement.matches("(?is)^SELECT\\s+'[A-L]:[^']+'\\s+AS\\s+audit_section$"))
            .count();
        assertEquals(12, auditResultSets, "audit must keep its twelve independently reviewable result sets");
        assertTrue(statements.contains("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ"));
        assertTrue(statements.contains("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY"));
        assertTrue(statements.contains("COMMIT"));
        for (String statement : statements) {
            assertTrue(statement.matches("(?is)^(?:(?:SELECT|WITH)\\b[\\s\\S]*|SET TRANSACTION ISOLATION LEVEL REPEATABLE READ|START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY|COMMIT)$"),
                "unexpected audit statement: " + statement);
            assertFalse(statement.matches("(?is).*\\b(?:INSERT|UPDATE|DELETE|REPLACE|ALTER|CREATE|DROP|TRUNCATE|CALL)\\b.*"),
                "audit must not mutate production data");
        }
        for (char section = 'A'; section <= 'L'; section++) {
            assertTrue(sql.contains("-- " + section + "."), "missing audit result section " + section);
            assertTrue(sql.contains("SELECT '" + section + ":"), "missing visible audit section label " + section);
        }
    }

    @Test
    void crossLedgerChecksUseExactFillIdentityAndPreserveStrategyOwnershipSemantics() throws IOException {
        String sql = sql();
        String mainVersusAllocation = section(sql, 'A', 'B');
        assertTrue(mainVersusAllocation.contains("a.credential_id = t.credential_id"));
        assertTrue(mainVersusAllocation.contains("a.symbol = t.symbol"));
        assertTrue(mainVersusAllocation.contains("a.exchange_trade_id = t.exchange_trade_id"));
        assertTrue(mainVersusAllocation.contains("t.position_side) IN ('LONG', 'SHORT')"));
        assertTrue(mainVersusAllocation.contains("t.position_side) <=> UPPER(a.position_side)"));

        String ownedWithoutAllocation = section(sql, 'C', 'D');
        assertTrue(ownedWithoutAllocation.contains("t.strategy_id IS NOT NULL OR t.strategy_instance_id IS NOT NULL"));
        assertTrue(ownedWithoutAllocation.contains("PARTIAL_STRATEGY_OWNERSHIP"));

        String allocationWithoutMainFill = section(sql, 'D', 'E');
        assertTrue(allocationWithoutMainFill.contains("LEFT JOIN quant_trade t"));
        assertTrue(allocationWithoutMainFill.contains("WHERE t.id IS NULL"));

        String tradeIdentity = section(sql, 'E', 'F');
        assertTrue(tradeIdentity.contains("quant_trade"));
        assertTrue(tradeIdentity.contains("credential_id,symbol,exchange_trade_id"));
        assertTrue(tradeIdentity.contains("OK_SYMBOL_SCOPED_UNIQUE_INDEX"));
        assertTrue(tradeIdentity.contains("READY_TO_MIGRATE_EXPECTED_LEGACY_INDEX"));
        assertTrue(tradeIdentity.contains("index_name = 'uk_quant_trade'"));
        assertTrue(tradeIdentity.contains("other_indexes.index_name <> 'uk_quant_trade'"));
        assertTrue(tradeIdentity.indexOf("READY_TO_MIGRATE_EXPECTED_LEGACY_INDEX")
            < tradeIdentity.indexOf("BLOCK_GLOBAL_TRADE_ID_UNIQUENESS"));
        assertTrue(tradeIdentity.contains("BLOCK_GLOBAL_TRADE_ID_UNIQUENESS"));
        assertFalse(tradeIdentity.contains("AND index_name = 'uk_quant_trade'"));
    }

    @Test
    void immutableOrderIntentAndAttributedStatusAreAuditedWithoutMisclassifyingLegacyRows() throws IOException {
        String sql = sql();
        String intentMismatch = section(sql, 'G', 'H');
        assertTrue(intentMismatch.contains("INNER JOIN quant_strategy_order_intent i"));
        assertTrue(intentMismatch.contains("i.exchange_order_id = a.exchange_order_id"));
        assertTrue(intentMismatch.contains("a.position_cycle_key <=> i.position_cycle_key"));

        String attributedWithoutAllocation = section(sql, 'H', 'I');
        assertTrue(attributedWithoutAllocation.contains("j.attribution_status = 'ATTRIBUTED'"));
        assertTrue(attributedWithoutAllocation.contains("LEFT JOIN quant_strategy_fill_allocation a"));
        assertTrue(attributedWithoutAllocation.contains("AND a.exchange_trade_id = j.exchange_trade_id"));
        assertTrue(attributedWithoutAllocation.contains("AND a.id IS NULL"));

        String legacyWithoutIntent = section(sql, 'I', 'J');
        assertTrue(legacyWithoutIntent.contains("LEFT JOIN quant_strategy_order_intent i"));
        assertTrue(legacyWithoutIntent.contains("WHERE i.exchange_order_id IS NULL"));
        assertTrue(legacyWithoutIntent.contains("review-only, not automatic failures"));
    }

    @Test
    void conflictJournalWithExistingStrategyOwnershipOrAllocationIsExplicitlySurfaced() throws IOException {
        String sql = sql();
        String conflictJournal = sql.substring(sql.indexOf("SELECT 'J: CONFLICT_JOURNAL_WITH_EXISTING_STRATEGY_OWNERSHIP'"));
        assertTrue(conflictJournal.contains("CONFLICT_JOURNAL_WITH_EXISTING_STRATEGY_OWNERSHIP"));
        assertTrue(conflictJournal.contains("LEFT JOIN quant_trade t"));
        assertTrue(conflictJournal.contains("LEFT JOIN quant_strategy_fill_allocation a"));
        assertTrue(conflictJournal.contains("j.attribution_status = 'CONFLICT'"));
        assertTrue(conflictJournal.contains("a.id IS NOT NULL OR t.strategy_id IS NOT NULL OR t.strategy_instance_id IS NOT NULL"));
        assertTrue(conflictJournal.contains("CONFLICT_WITH_EXISTING_STRATEGY_ALLOCATION"));
        assertTrue(conflictJournal.contains("CONFLICT_WITH_MAIN_LEDGER_STRATEGY_OWNERSHIP"));
        assertTrue(conflictJournal.contains("review-only: keep both ledgers"));
    }

    @Test
    void unresolvedRawFactsKeepNullMoneyFieldsVisibleAndFeesAreNotCombinedAcrossAssets() throws IOException {
        String sql = sql();
        String summary = sql.substring(sql.indexOf("-- F."), sql.indexOf("-- G."));
        assertTrue(summary.contains("SUM(quantity IS NULL)"));
        assertTrue(summary.contains("SUM(price IS NULL)"));
        assertTrue(summary.contains("SUM(commission IS NULL)"));
        assertTrue(summary.contains("SUM(commission_asset IS NULL)"));
        assertTrue(summary.contains("SUM(realized_pnl IS NULL)"));
        assertTrue(summary.contains("GROUP BY attribution_status"));
        assertTrue(sql.contains("keeps commission assets separate"));
        assertTrue(sql.contains("NULL is UNKNOWN, never an implicit zero"));
    }

    @Test
    void strategyPositionQuantityAuditUsesExactAccountSymbolSideAndKeepsUnknownsBlocked() throws IOException {
        String sql = sql();
        String reconciliation = section(sql, 'K', 'L');
        assertTrue(reconciliation.contains("quant_strategy_instance"));
        assertTrue(reconciliation.contains("quant_strategy_symbol"));
        assertTrue(reconciliation.contains("quant_symbol"));
        assertTrue(reconciliation.contains("quant_strategy_position_state"));
        assertTrue(reconciliation.contains("quant_strategy_fill_allocation"));
        assertTrue(reconciliation.contains("quant_position"));
        assertTrue(reconciliation.contains("quant_position_sync_fence"));
        assertTrue(reconciliation.contains("credential_id, symbol, position_side"));
        assertTrue(reconciliation.contains("state_vs_allocation_delta"));
        assertTrue(reconciliation.contains("state_vs_exchange_snapshot_delta"));
        assertTrue(reconciliation.contains("st.null_state_quantity_count=0"));
        assertTrue(reconciliation.contains("al.invalid_allocation_count=0"));
        assertTrue(reconciliation.contains("scope_blockers"));
        assertTrue(reconciliation.contains("unresolved_source_count"));
        assertTrue(reconciliation.contains("COALESCE(sb.unresolved_source_count,0)=0"));
        assertTrue(reconciliation.contains("a.allocated_qty <=> t.quantity"));
        assertTrue(reconciliation.contains("j.attribution_status='ATTRIBUTED' AND a.id IS NULL"));
        assertTrue(reconciliation.contains("a.position_cycle_key <=> i.position_cycle_key"));
        assertTrue(reconciliation.contains("t.id IS NULL"));
        assertTrue(reconciliation.contains("fence.snapshot_started_at IS NULL"));
        assertFalse(reconciliation.contains("COALESCE(ps.position_qty"));
        assertFalse(reconciliation.contains("COALESCE(a.allocated_qty"));
        assertFalse(reconciliation.contains("COALESCE(p.quantity"));
    }

    @Test
    void strategyPositionAuditSurfacesUnresolvedOwnershipAndDoesNotCompareBothToLogicalSides() throws IOException {
        String sql = sql();
        String blockers = sql.substring(sql.indexOf("SELECT 'L:"));
        assertTrue(blockers.contains("ACTIVE_STATE_IDENTITY_OR_LIFECYCLE_BLOCKER"));
        assertTrue(blockers.contains("ALLOCATION_IDENTITY_OR_ROLE_BLOCKER"));
        assertTrue(blockers.contains("TRADE_WITHOUT_VERIFIED_ALLOCATION"));
        assertTrue(blockers.contains("TRADE_OWNERSHIP_UNRESOLVED_NO_EXACT_ALLOCATION"));
        assertTrue(blockers.contains("WHERE a.id IS NULL"));
        assertFalse(blockers.contains("WHERE (t.strategy_id IS NOT NULL OR t.strategy_instance_id IS NOT NULL)"));
        assertTrue(blockers.contains("UNRESOLVED_RAW_FILL_JOURNAL"));
        assertTrue(blockers.contains("ONE_WAY_BOTH_POSITION_NOT_SIDE_COMPARABLE"));
        assertTrue(blockers.contains("WHERE UPPER(p.position_side)='BOTH'"));
        assertTrue(blockers.contains("WHERE a.position_side NOT IN ('LONG','SHORT') OR a.position_side IS NULL"));
    }

}
