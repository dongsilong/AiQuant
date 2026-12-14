#!/usr/bin/env bash
set -euo pipefail

: "${MYSQL_HOST:=127.0.0.1}"
: "${MYSQL_PORT:=3306}"
: "${MYSQL_USER:=root}"
: "${MYSQL_PASSWORD:?MYSQL_PASSWORD is required}"
: "${MYSQL_DATABASE:=aiquant_migration_test}"

mysql_cmd() {
  MYSQL_PWD="$MYSQL_PASSWORD" mysql \
    --host="$MYSQL_HOST" \
    --port="$MYSQL_PORT" \
    --user="$MYSQL_USER" \
    --default-character-set=utf8mb4 \
    --database="$MYSQL_DATABASE" \
    --batch --skip-column-names "$@"
}

MYSQL_PWD="$MYSQL_PASSWORD" mysql \
  --host="$MYSQL_HOST" \
  --port="$MYSQL_PORT" \
  --user="$MYSQL_USER" \
  --default-character-set=utf8mb4 \
  -e "CREATE DATABASE IF NOT EXISTS \`$MYSQL_DATABASE\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci"

mysql_cmd <<'SQL'
DROP TABLE IF EXISTS quant_execution_record;
DROP TABLE IF EXISTS quant_order;
DROP TABLE IF EXISTS quant_protection_order;
DROP TABLE IF EXISTS quant_strategy_runtime_lease;
DROP TABLE IF EXISTS quant_credential;
DROP TABLE IF EXISTS quant_strategy_pre_dispatch_intent;
DROP TABLE IF EXISTS quant_strategy_order_intent;
DROP TABLE IF EXISTS quant_strategy_position_state;
DROP TABLE IF EXISTS quant_live_dispatch_guard;
DROP TABLE IF EXISTS quant_live_recovery_case;
CREATE TABLE quant_execution_record (
    id BIGINT NOT NULL PRIMARY KEY,
    credential_id BIGINT NOT NULL,
    operation_type VARCHAR(20) NOT NULL,
    symbol VARCHAR(32) NOT NULL,
    strategy_instance_id BIGINT NULL,
    execution_status VARCHAR(20) NOT NULL,
    exchange_order_status VARCHAR(30) NULL
) ENGINE=InnoDB;

CREATE TABLE quant_protection_order (
    id BIGINT NOT NULL PRIMARY KEY
) ENGINE=InnoDB;

CREATE TABLE quant_order (
    id BIGINT NOT NULL PRIMARY KEY,
    credential_id BIGINT NOT NULL,
    symbol VARCHAR(32) NOT NULL,
    exchange_order_id BIGINT NULL,
    status VARCHAR(30) NOT NULL
) ENGINE=InnoDB;

CREATE TABLE quant_strategy_pre_dispatch_intent (
    credential_id BIGINT NOT NULL,
    idempotency_key VARCHAR(160) NOT NULL,
    PRIMARY KEY (credential_id, idempotency_key)
) ENGINE=InnoDB;
CREATE TABLE quant_strategy_order_intent (
    credential_id BIGINT NOT NULL,
    idempotency_key VARCHAR(160) NOT NULL,
    PRIMARY KEY (credential_id, idempotency_key)
) ENGINE=InnoDB;

CREATE TABLE quant_credential (
    id BIGINT NOT NULL PRIMARY KEY,
    update_time DATETIME NULL
) ENGINE=InnoDB;
INSERT INTO quant_credential (id, update_time) VALUES (1, NOW());

CREATE TABLE quant_strategy_position_state (
    id BIGINT NOT NULL PRIMARY KEY,
    instance_id BIGINT NOT NULL,
    initial_margin DECIMAL(20,8) NULL,
    first_take_profit_triggered CHAR(1) NOT NULL DEFAULT '0',
    UNIQUE KEY uk_quant_strategy_position_state_instance (instance_id)
) ENGINE=InnoDB;

CREATE TABLE quant_strategy_runtime_lease (
    id BIGINT NOT NULL PRIMARY KEY,
    instance_id BIGINT NOT NULL,
    credential_id BIGINT NOT NULL,
    symbol VARCHAR(32) NOT NULL,
    owner_token VARCHAR(128) NOT NULL,
    lease_until DATETIME NOT NULL,
    create_time DATETIME NOT NULL,
    update_time DATETIME NOT NULL,
    lease_epoch BIGINT NOT NULL DEFAULT 1,
    UNIQUE KEY uk_quant_runtime_lease (credential_id, symbol)
) ENGINE=InnoDB;

INSERT INTO quant_strategy_position_state (id, instance_id) VALUES (1, 1001);
INSERT INTO quant_strategy_runtime_lease
    (id, instance_id, credential_id, symbol, owner_token, lease_until, create_time, update_time)
VALUES (1, 1001, 2001, 'BTCUSDT', 'owner', NOW(), NOW(), NOW());

CREATE TABLE quant_live_dispatch_guard (
    credential_id BIGINT NOT NULL,
    symbol VARCHAR(32) NOT NULL,
    active_dispatch_key VARCHAR(160) NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (credential_id, symbol)
) ENGINE=InnoDB;

CREATE TABLE quant_live_recovery_case (
    id BIGINT NOT NULL PRIMARY KEY,
    operation_type VARCHAR(32) NOT NULL
) ENGINE=InnoDB;

INSERT INTO quant_live_recovery_case (id, operation_type) VALUES (1, 'OPEN');

DROP TABLE IF EXISTS quant_strategy_hedge_round;
CREATE TABLE quant_strategy_hedge_round (
    id BIGINT NOT NULL PRIMARY KEY,
    hedge_round_key VARCHAR(36) NOT NULL,
    instance_id BIGINT NOT NULL,
    symbol VARCHAR(64) NOT NULL,
    entry_kline_open_time DATETIME NOT NULL,
    status VARCHAR(24) NOT NULL,
    long_leg_status VARCHAR(24) NOT NULL DEFAULT 'NOT_STARTED',
    short_leg_status VARCHAR(24) NOT NULL DEFAULT 'NOT_STARTED',
    created_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL
) ENGINE=InnoDB;

INSERT INTO quant_strategy_hedge_round
    (id, hedge_round_key, instance_id, symbol, entry_kline_open_time, status, long_leg_status, short_leg_status, created_at, updated_at)
VALUES
    (1, 'round-1', 1001, 'BTCUSDT', '2026-12-01 00:00:00', 'OPEN', 'NOT_STARTED', 'NOT_STARTED', NOW(), NOW()),
    (2, 'round-2', 1001, 'BTCUSDT', '2026-12-01 00:15:00', 'CLOSED', 'NOT_STARTED', 'NOT_STARTED', NOW(), NOW());
SQL

migration_dir="script/sql/quant"
mysql_cmd < "$migration_dir/V20261117_01__credential_runtime_version.sql"

migrations=(
  V20261103_01__trade_history_position_cycle_key.sql
  V20261118_02__quant_live_recovery_mode.sql
  V20261121_01__quant_protection_trigger_telemetry.sql
  V20261125_01__dual_hedge_position_state.sql
  V20261125_02__dual_hedge_round.sql
  V20261125_03__dual_hedge_signal_execution_snapshot.sql
  V20261202_03__strategy_runtime_lease_scope.sql
  V20261202_04__index_execution_trade_lease_guard.sql
  V20261202_07__order_fill_history_verification.sql
  V20261202_08__order_fill_verification_attempt_cooldown.sql
  V20261204_01__execution_record_run_mode.sql
  V20261202_09__dual_hedge_reference_open_price.sql
  V20261203_01__dual_hedge_leg_status_length.sql
  V20261204_02__entry_protection_cleanup_gate.sql
)

for migration in "${migrations[@]}"; do
  mysql_cmd < "$migration_dir/$migration"
done

for migration in "${migrations[@]}"; do
  mysql_cmd < "$migration_dir/$migration"
done

assert_value() {
  local query="$1"
  local expected="$2"
  local actual
  actual="$(mysql_cmd --execute="$query")"
  if [[ "$actual" != "$expected" ]]; then
    printf 'Migration assertion failed: expected [%s], got [%s]\n' "$expected" "$actual" >&2
    exit 1
  fi
}

assert_value "SELECT recovery_mode FROM quant_live_recovery_case WHERE id=1" "TICKETED"
assert_value "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name IN ('trigger_time_epoch_ms','trigger_mark_price','trigger_mark_price_at_epoch_ms','trigger_contract_trade_price','trigger_contract_trade_at_epoch_ms','child_created_at_epoch_ms','trigger_to_child_delay_ms','actual_fill_price','adverse_slippage_pct')" "9"
assert_value "SELECT CONCAT(data_type, '|', is_nullable, '|', column_comment) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_time_epoch_ms'" "bigint|YES|Binance Algo 实际触发时间，Unix epoch 毫秒"
assert_value "SELECT CONCAT(data_type, '|', numeric_precision, '|', numeric_scale, '|', is_nullable, '|', column_comment) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_mark_price'" "decimal|30|12|YES|触发时间前最近有效 MARK_PRICE 样本"
assert_value "SELECT CONCAT(data_type, '|', is_nullable, '|', column_comment) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_mark_price_at_epoch_ms'" "bigint|YES|MARK_PRICE 样本时间，Unix epoch 毫秒"
assert_value "SELECT CONCAT(data_type, '|', numeric_precision, '|', numeric_scale, '|', is_nullable, '|', column_comment) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_contract_trade_price'" "decimal|30|12|YES|触发时间前最近有效 aggTrade 合约成交价样本"
assert_value "SELECT CONCAT(data_type, '|', is_nullable, '|', column_comment) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_contract_trade_at_epoch_ms'" "bigint|YES|合约成交价样本时间，Unix epoch 毫秒"
assert_value "SELECT CONCAT(data_type, '|', is_nullable, '|', column_comment) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='child_created_at_epoch_ms'" "bigint|YES|Binance 实际子市价单创建时间，Unix epoch 毫秒"
assert_value "SELECT CONCAT(data_type, '|', is_nullable, '|', column_comment) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='trigger_to_child_delay_ms'" "bigint|YES|Algo 实际触发至子市价单创建的耗时"
assert_value "SELECT CONCAT(data_type, '|', numeric_precision, '|', numeric_scale, '|', is_nullable, '|', column_comment) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='actual_fill_price'" "decimal|30|12|YES|实际子市价单成交均价"
assert_value "SELECT CONCAT(data_type, '|', numeric_precision, '|', numeric_scale, '|', is_nullable, '|', column_comment) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_protection_order' AND column_name='adverse_slippage_pct'" "decimal|20|8|YES|相对保护触发价的方向性不利滑点百分比"

# Keep the checked-in baseline schema aligned with the migration contract.
protection_ddl="$(awk '/^CREATE TABLE / && /quant_protection_order/{capture=1} capture { print } capture && /^\) ENGINE = InnoDB/{exit}' "$migration_dir/quantdb.sql")"
if [[ -z "$protection_ddl" ]]; then
  echo "quant_protection_order baseline DDL was not found." >&2
  exit 1
fi
while IFS='|' read -r column definition; do
  tick="$(printf '%b' '\140')"
  expected_column="  ${tick}${column}${tick} ${definition} NULL DEFAULT NULL COMMENT"
  if ! grep -Fq "$expected_column" <<< "$protection_ddl"; then
    printf 'Baseline DDL is missing or has an incompatible definition for quant_protection_order.%s (%s).\n' "$column" "$definition" >&2
    exit 1
  fi
done <<'COLUMNS'
trigger_time_epoch_ms|bigint
trigger_mark_price|decimal(30, 12)
trigger_mark_price_at_epoch_ms|bigint
trigger_contract_trade_price|decimal(30, 12)
trigger_contract_trade_at_epoch_ms|bigint
child_created_at_epoch_ms|bigint
trigger_to_child_delay_ms|bigint
actual_fill_price|decimal(30, 12)
adverse_slippage_pct|decimal(20, 8)
COLUMNS

runtime_lease_ddl="$(awk '/^CREATE TABLE `quant_strategy_runtime_lease`/{capture=1} capture { print } capture && /^\) ENGINE = InnoDB/{exit}' "$migration_dir/quantdb.sql")"
if [[ -z "$runtime_lease_ddl" ]] \
  || ! grep -Fq '`lease_type` varchar(16)' <<< "$runtime_lease_ddl" \
  || ! grep -Fq '`scope_strategy_id` bigint' <<< "$runtime_lease_ddl" \
  || ! grep -Fq 'uk_quant_runtime_lease_scope' <<< "$runtime_lease_ddl" \
  || ! grep -Fq '`credential_id` ASC, `symbol` ASC, `lease_type` ASC, `scope_strategy_id` ASC' <<< "$runtime_lease_ddl" \
  || grep -Fq 'uk_quant_runtime_lease`(' <<< "$runtime_lease_ddl"; then
  echo "Baseline DDL for quant_strategy_runtime_lease is not aligned with the runtime lease migration contract." >&2
  exit 1
fi



guard_ddl="$(awk '/^CREATE TABLE `quant_live_dispatch_guard`/{capture=1} capture { print } capture && /^\) ENGINE = InnoDB/{exit}' "$migration_dir/quantdb.sql")"
if [[ -z "$guard_ddl" ]] \
  || ! grep -Fq '`active_dispatch_key` varchar(160)' <<< "$guard_ddl" \
  || ! grep -Fq '`cleanup_owner_token` varchar(36)' <<< "$guard_ddl" \
  || ! grep -Fq '`cleanup_lease_until` datetime NULL DEFAULT NULL' <<< "$guard_ddl" \
  || ! grep -Fq 'PRIMARY KEY (`credential_id`, `symbol`)' <<< "$guard_ddl"; then
  echo "Baseline DDL for quant_live_dispatch_guard is not aligned with the dispatch lease contract." >&2
  exit 1
fi

ticket_ddl="$(awk '/^CREATE TABLE `quant_order_dispatch_ticket`/{capture=1} capture { print } capture && /^\) ENGINE = InnoDB/{exit}' "$migration_dir/quantdb.sql")"
if [[ -z "$ticket_ddl" ]] \
  || ! grep -Fq '`idempotency_key` varchar(160)' <<< "$ticket_ddl" \
  || ! grep -Fq '`operation_type` varchar(16)' <<< "$ticket_ddl" \
  || ! grep -Fq '`client_order_id` varchar(80)' <<< "$ticket_ddl" \
  || ! grep -Fq '`strategy_instance_id` bigint NULL DEFAULT NULL' <<< "$ticket_ddl" \
  || ! grep -Fq '`lease_epoch` bigint NULL DEFAULT NULL' <<< "$ticket_ddl" \
  || ! grep -Fq '`dispatch_status` varchar(32)' <<< "$ticket_ddl" \
  || ! grep -Fq '`exchange_order_id` bigint NULL DEFAULT NULL' <<< "$ticket_ddl" \
  || ! grep -Fq 'uk_live_ticket_credential_key`(`credential_id` ASC, `idempotency_key` ASC)' <<< "$ticket_ddl" \
  || ! grep -Fq 'ix_live_ticket_unresolved`(`dispatch_status` ASC, `credential_id` ASC, `symbol` ASC)' <<< "$ticket_ddl"; then
  echo "Baseline DDL for quant_order_dispatch_ticket is not aligned with the durable dispatch ticket contract." >&2
  exit 1
fi


assert_value "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_execution_record' AND column_name='run_mode' AND data_type='varchar' AND character_maximum_length=16 AND is_nullable='YES'" "1"
assert_value "SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='quant_execution_record' AND index_name='idx_quant_execution_trade_lease_guard'" "credential_id,symbol,execution_status,exchange_order_status,strategy_instance_id"
assert_value "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_order' AND column_name IN ('exchange_created_at','fill_history_verified_quantity','fill_history_verified_trade_count','fill_history_verified_at','fill_history_verification_attempted_at')" "5"
assert_value "SELECT CONCAT(data_type, '|', numeric_precision, '|', numeric_scale, '|', is_nullable) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_order' AND column_name='fill_history_verified_quantity'" "decimal|36|18|YES"
assert_value "SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='quant_order' AND index_name='idx_quant_order_fill_verification'" "credential_id,symbol,status,exchange_created_at,exchange_order_id"
assert_value "SELECT CONCAT(data_type, '|', datetime_precision, '|', is_nullable) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_order' AND column_name='exchange_created_at'" "datetime|3|YES"
assert_value "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name IN ('quant_strategy_pre_dispatch_intent', 'quant_strategy_order_intent') AND column_name='position_cycle_key' AND data_type='varchar' AND character_maximum_length=36 AND is_nullable='YES'" "2"
assert_value "SELECT credential_runtime_version FROM quant_credential WHERE id=1" "1"
assert_value "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_credential' AND column_name='credential_runtime_version' AND data_type='bigint' AND is_nullable='NO'" "1"
assert_value "SELECT CONCAT(status, '|', long_leg_status, '|', short_leg_status) FROM quant_strategy_hedge_round WHERE id=1" "OPEN|NOT_STARTED|NOT_STARTED"
assert_value "SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round' AND index_name='uk_quant_hedge_round_key'" "hedge_round_key"
assert_value "SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round' AND index_name='uk_quant_hedge_round_instance_symbol_kline'" "instance_id,symbol,entry_kline_open_time"
assert_value "SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round' AND index_name='uk_quant_hedge_round_active_scope'" "active_scope_key"
assert_value "SELECT active_scope_key FROM quant_strategy_hedge_round WHERE id=1" "1001:BTCUSDT"
assert_value "SELECT IF(active_scope_key IS NULL, 'NULL', active_scope_key) FROM quant_strategy_hedge_round WHERE id=2" "NULL"
assert_value "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round' AND column_name IN ('reference_price','signal_event_time','reference_open_price')" "3"
assert_value "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round' AND column_name IN ('long_leg_status','short_leg_status') AND data_type='varchar' AND character_maximum_length >= 40 AND is_nullable='NO' AND column_default='NOT_STARTED'" "2"

assert_value "SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='quant_strategy_position_state' AND index_name='uk_quant_strategy_position_state_instance_leg'" "instance_id,leg_key"
assert_value "SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index SEPARATOR ',') FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='quant_strategy_runtime_lease' AND index_name='uk_quant_runtime_lease_scope'" "credential_id,symbol,lease_type,scope_strategy_id"
assert_value "SELECT leg_key FROM quant_strategy_position_state WHERE id=1" "SINGLE"
assert_value "SELECT CONCAT(lease_type, '|', scope_strategy_id) FROM quant_strategy_runtime_lease WHERE id=1" "TRADE|0"
assert_value "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_live_dispatch_guard' AND column_name IN ('cleanup_owner_token', 'cleanup_lease_until') AND is_nullable='YES'" "2"

# A partially drifted column with the right length but wrong default must be repaired.
mysql_cmd -e "ALTER TABLE quant_strategy_hedge_round MODIFY COLUMN long_leg_status VARCHAR(40) NOT NULL DEFAULT 'BROKEN'"
mysql_cmd < "$migration_dir/V20261203_01__dual_hedge_leg_status_length.sql"
assert_value "SELECT column_default FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round' AND column_name='long_leg_status'" "NOT_STARTED"

# A malformed same-name hedge-round index must block migration.
mysql_cmd <<'SQL'
ALTER TABLE quant_strategy_hedge_round DROP INDEX uk_quant_hedge_round_active_scope;
ALTER TABLE quant_strategy_hedge_round ADD UNIQUE INDEX uk_quant_hedge_round_active_scope (status);
SQL
if mysql_cmd < "$migration_dir/V20261125_02__dual_hedge_round.sql" >/dev/null 2>&1; then
  echo "Hedge-round migration accepted a malformed same-name active-scope index." >&2
  exit 1
fi

# Same-name but structurally incorrect indexes must block migration, never be silently accepted.
mysql_cmd <<'SQL'
ALTER TABLE quant_strategy_position_state DROP INDEX uk_quant_strategy_position_state_instance_leg;
ALTER TABLE quant_strategy_position_state ADD UNIQUE INDEX uk_quant_strategy_position_state_instance_leg (instance_id);
SQL
if mysql_cmd < "$migration_dir/V20261125_01__dual_hedge_position_state.sql" >/dev/null 2>&1; then
  echo "Position-state migration accepted a malformed same-name unique index." >&2
  exit 1
fi

mysql_cmd <<'SQL'
ALTER TABLE quant_strategy_runtime_lease DROP INDEX uk_quant_runtime_lease_scope;
ALTER TABLE quant_strategy_runtime_lease ADD UNIQUE INDEX uk_quant_runtime_lease_scope (credential_id);
SQL
if mysql_cmd < "$migration_dir/V20261202_03__strategy_runtime_lease_scope.sql" >/dev/null 2>&1; then
  echo "Runtime-lease migration accepted a malformed same-name unique index." >&2
  exit 1
fi

printf 'MySQL migration idempotency and index-contract checks passed.\n'
