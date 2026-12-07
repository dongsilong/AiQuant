package org.dromara.quant.protection;

/** H2 compatibility function for the production MySQL mapper's UTC_TIMESTAMP(). */
public final class ProtectionTargetCoordinatorTestFunctions {
    private ProtectionTargetCoordinatorTestFunctions() {
    }

    public static java.sql.Timestamp utcTimestamp() {
        return java.sql.Timestamp.from(java.time.Instant.now());
    }
}
