-- Persist a cross-node entry-protection cleanup gate on each account + symbol slot.
-- The owner token remains set after an unsuccessful cleanup; expiry only permits a recovery worker to take over.
DELIMITER $
DROP PROCEDURE IF EXISTS add_entry_protection_cleanup_gate$
CREATE PROCEDURE add_entry_protection_cleanup_gate()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'quant_live_dispatch_guard'
          AND column_name = 'cleanup_owner_token'
    ) THEN
        ALTER TABLE quant_live_dispatch_guard
            ADD COLUMN cleanup_owner_token varchar(36) NULL DEFAULT NULL
                COMMENT 'Current cross-node entry protection cleanup owner' AFTER active_dispatch_key;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'quant_live_dispatch_guard'
          AND column_name = 'cleanup_lease_until'
    ) THEN
        ALTER TABLE quant_live_dispatch_guard
            ADD COLUMN cleanup_lease_until datetime NULL DEFAULT NULL
                COMMENT 'Cleanup owner lease expiry; expired ownership blocks entry until recovery takeover' AFTER cleanup_owner_token;
    END IF;
END$
CALL add_entry_protection_cleanup_gate()$
DROP PROCEDURE add_entry_protection_cleanup_gate$
DELIMITER ;
