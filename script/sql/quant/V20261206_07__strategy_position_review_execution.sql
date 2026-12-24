-- Extend the existing two-person review case into an auditable, lease-claimed execution workflow.
-- Execution state never implies that the recovery gate has been cleared.
ALTER TABLE quant_strategy_position_review_case
    DROP CHECK chk_position_review_state,
    DROP INDEX uq_position_review_active,
    ADD COLUMN execution_claim_token VARCHAR(96) NULL AFTER reviewed_at,
    ADD COLUMN execution_claim_until DATETIME(6) NULL AFTER execution_claim_token,
    ADD COLUMN execution_started_by BIGINT NULL AFTER execution_claim_until,
    ADD COLUMN execution_started_at DATETIME(6) NULL AFTER execution_started_by,
    ADD COLUMN execution_finished_by BIGINT NULL AFTER execution_started_at,
    ADD COLUMN execution_finished_at DATETIME(6) NULL AFTER execution_finished_by,
    ADD COLUMN execution_result_sha256 CHAR(64) NULL AFTER execution_finished_at,
    ADD COLUMN execution_error VARCHAR(500) NULL AFTER execution_result_sha256,
    MODIFY active_case_key VARCHAR(160) GENERATED ALWAYS AS (
        CASE WHEN state IN ('PENDING','APPROVED','EXECUTING','EXECUTION_FAILED') THEN
            CONCAT(credential_id, ':', strategy_instance_id, ':', position_cycle_key)
        ELSE NULL END
    ) STORED,
    ADD UNIQUE KEY uq_position_review_active (active_case_key),
    ADD CONSTRAINT chk_position_review_state CHECK (
        state IN ('PENDING','APPROVED','EXECUTING','EXECUTION_FAILED','EXECUTED','REJECTED')
    );

ALTER TABLE quant_strategy_position_review_audit
    DROP CHECK chk_position_review_audit_action,
    MODIFY action VARCHAR(32) NOT NULL,
    ADD CONSTRAINT chk_position_review_audit_action CHECK (
        action IN ('REQUEST','APPROVE','REJECT','EXECUTION_START','EXECUTION_FAILED','EXECUTION_SUCCEEDED','EXECUTION_RETRY')
    );
