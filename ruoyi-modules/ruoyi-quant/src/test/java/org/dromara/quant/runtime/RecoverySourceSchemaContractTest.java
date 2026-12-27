package org.dromara.quant.runtime;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class RecoverySourceSchemaContractTest {
    private Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            if (Files.isDirectory(current.resolve("script/sql/quant"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("无法定位仓库根目录");
    }

    @Test
    void baselineSchemaContainsAllRecoverySourceColumns() throws Exception {
        String ddl = Files.readString(repositoryRoot().resolve("script/sql/quant/quant_db_表结构.sql"));
        int tableStart = ddl.indexOf("CREATE TABLE `quant_strategy_position_state`");
        int tableEnd = ddl.indexOf(") ENGINE =", tableStart);
        String table = ddl.substring(tableStart, tableEnd);
        assertTrue(table.contains("`other_recovery_required` char(1)"));
        assertTrue(table.contains("`other_unsafe_recovery` char(1)"));
        assertTrue(table.contains("`protection_recovery_required` char(1)"));
        assertTrue(table.contains("`protection_unsafe_recovery` char(1)"));
        assertTrue(table.contains("`open_notification_snapshot` json"));
    }

    @Test
    void migrationBackfillsOnlyAggregateFlagsWithoutAnExistingSourceAndCanBeRerun() throws Exception {
        String migration = Files.readString(repositoryRoot().resolve(
            "script/sql/quant/V20261206_03__strategy_position_recovery_sources.sql"));
        assertTrue(migration.contains("recovery_required='1' AND other_recovery_required='0'"));
        assertTrue(migration.contains("AND protection_recovery_required='0'"));
        assertTrue(migration.contains("unsafe_recovery='1' AND other_unsafe_recovery='0'"));
        assertTrue(migration.contains("AND protection_unsafe_recovery='0'"));
        assertTrue(migration.contains("UPDATE quant_strategy_position_state"));
    }
}
