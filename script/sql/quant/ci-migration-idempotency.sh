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
DROP TABLE IF EXISTS quant_live_recovery_case;
CREATE TABLE quant_live_recovery_case (
    id BIGINT NOT NULL PRIMARY KEY,
    operation_type VARCHAR(32) NOT NULL
) ENGINE=InnoDB;

INSERT INTO quant_live_recovery_case (id, operation_type) VALUES (1, 'OPEN');

DROP TABLE IF EXISTS quant_strategy_hedge_round;
CREATE TABLE quant_strategy_hedge_round (
    id BIGINT NOT NULL PRIMARY KEY,
    status VARCHAR(24) NOT NULL,
    long_leg_status VARCHAR(24) NOT NULL DEFAULT 'NOT_STARTED',
    short_leg_status VARCHAR(24) NOT NULL DEFAULT 'NOT_STARTED'
) ENGINE=InnoDB;

INSERT INTO quant_strategy_hedge_round (id, status, long_leg_status, short_leg_status)
VALUES (1, 'OPEN', 'NOT_STARTED', 'NOT_STARTED');
SQL

migration_dir="script/sql/quant"
migrations=(
  V20261118_02__quant_live_recovery_mode.sql
  V20261125_03__dual_hedge_signal_execution_snapshot.sql
  V20261202_09__dual_hedge_reference_open_price.sql
  V20261203_01__dual_hedge_leg_status_length.sql
)

for migration in "${migrations[@]}"; do
  mysql_cmd < "$migration_dir/$migration"
done

# A second pass must be a no-op for already migrated schemas.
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
assert_value "SELECT CONCAT(status, '|', long_leg_status, '|', short_leg_status) FROM quant_strategy_hedge_round WHERE id=1" "OPEN|NOT_STARTED|NOT_STARTED"
assert_value "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round' AND column_name IN ('reference_price','signal_event_time','reference_open_price')" "3"
assert_value "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='quant_strategy_hedge_round' AND column_name IN ('long_leg_status','short_leg_status') AND data_type='varchar' AND character_maximum_length >= 40 AND is_nullable='NO'" "2"

printf 'MySQL migration idempotency checks passed.\n'
