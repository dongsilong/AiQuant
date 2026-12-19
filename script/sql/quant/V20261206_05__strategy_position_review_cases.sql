-- Two-person review workflow for unsafe strategy position reconciliation.
-- This workflow records evidence and decisions only; it never clears recovery gates.
CREATE TABLE quant_strategy_position_review_case (
    case_id BIGINT NOT NULL,
    credential_id BIGINT NOT NULL,
    strategy_id BIGINT NOT NULL,
    strategy_instance_id BIGINT NOT NULL,
    position_id BIGINT NOT NULL,
    position_cycle_key VARCHAR(36) NOT NULL,
    symbol VARCHAR(32) NOT NULL,
    position_side VARCHAR(8) NOT NULL,
    review_type VARCHAR(32) NOT NULL COMMENT 'STRATEGY_FILL / EXTERNAL_ADJUSTMENT',
    exchange_trade_id BIGINT NULL,
    exchange_order_id BIGINT NULL,
    position_qty_snapshot DECIMAL(20,8) NOT NULL,
    position_updated_at DATETIME NOT NULL,
    requested_by BIGINT NOT NULL,
    reviewed_by BIGINT NULL,
    evidence_sha256 CHAR(64) NOT NULL,
    detail_sha256 CHAR(64) NOT NULL,
    review_evidence_sha256 CHAR(64) NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    reviewed_at DATETIME(6) NULL,
    active_case_key VARCHAR(160) GENERATED ALWAYS AS (
        CASE WHEN state IN ('PENDING','APPROVED') THEN
            CONCAT(credential_id, ':', strategy_instance_id, ':', position_cycle_key)
        ELSE NULL END
    ) STORED,
    PRIMARY KEY (case_id),
    UNIQUE KEY uq_position_review_active (active_case_key),
    KEY idx_position_review_state (state, created_at),
    KEY idx_position_review_cycle (credential_id, strategy_instance_id, position_cycle_key),
    CONSTRAINT chk_position_review_type CHECK (review_type IN ('STRATEGY_FILL','EXTERNAL_ADJUSTMENT')),
    CONSTRAINT chk_position_review_state CHECK (state IN ('PENDING','APPROVED','REJECTED')),
    CONSTRAINT chk_position_review_distinct CHECK (reviewed_by IS NULL OR reviewed_by <> requested_by),
    CONSTRAINT chk_position_review_fill_identity CHECK (
        (review_type='STRATEGY_FILL' AND exchange_trade_id IS NOT NULL AND exchange_order_id IS NOT NULL)
        OR (review_type='EXTERNAL_ADJUSTMENT' AND exchange_trade_id IS NULL AND exchange_order_id IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='策略持仓人工核实工单；审批不直接解除恢复门禁';

CREATE TABLE quant_strategy_position_review_audit (
    audit_id BIGINT NOT NULL,
    case_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    action VARCHAR(16) NOT NULL,
    evidence_sha256 CHAR(64) NOT NULL,
    detail_sha256 CHAR(64) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (audit_id),
    KEY idx_position_review_audit_case (case_id, created_at),
    CONSTRAINT fk_position_review_audit_case FOREIGN KEY (case_id)
        REFERENCES quant_strategy_position_review_case (case_id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT chk_position_review_audit_action CHECK (action IN ('REQUEST','APPROVE','REJECT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='策略持仓人工核实追加式审计事件';
