-- Create the account-level LIVE user data stream lease for existing installations.
-- Apply after taking a database backup. The table is also present in quant_db_表结构.sql.
CREATE TABLE IF NOT EXISTS quant_live_user_stream_lease (
    credential_id BIGINT NOT NULL,
    owner_token VARCHAR(96) NOT NULL,
    lease_epoch BIGINT NOT NULL DEFAULT 1,
    lease_until DATETIME(6) NOT NULL,
    PRIMARY KEY (credential_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='LIVE 用户数据流账户级租约';
