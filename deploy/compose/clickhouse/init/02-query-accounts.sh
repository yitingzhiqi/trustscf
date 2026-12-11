#!/bin/bash
# Read-only ClickHouse accounts (T302 decision, ADR-0008; created by T307).
# Runs once on an empty data directory (docker-entrypoint-initdb.d), and again on an instance that already has
# data through `make clickhouse-accounts` (sudo trustscf-deps clickhouse-accounts).
# Idempotent: re-running creates what is missing and resets the password to the .env value.
# An account whose password variable is empty is skipped, so an older .env keeps working.
# Prints no secret values; the admin password reaches clickhouse-client through its environment only.
set -euo pipefail

: "${CLICKHOUSE_PASSWORD:?CLICKHOUSE_PASSWORD (the admin account) is not set}"
ADMIN="${CLICKHOUSE_USER:-trustscf}"
DB="${CLICKHOUSE_DB:-trustscf}"

query_account() {
  local account="$1" password="$2" table="$3"
  if [[ -z "$password" ]]; then
    echo "skip ${account}: its password is not set in .env"
    return
  fi
  if [[ ! "$password" =~ ^[A-Za-z0-9]+$ ]]; then
    echo "password for ${account} must be letters and digits only" >&2
    exit 1
  fi
  # SELECT on one table and nothing else. readonly = 2 also refuses writes and DDL should a broader grant ever
  # be added by mistake, while still letting the client set query settings (FORMAT, max_result_rows).
  # The grant does not need the table to exist yet: the Flink job (or a demo) creates it later.
  clickhouse-client --user "$ADMIN" --multiquery <<SQL
CREATE USER IF NOT EXISTS ${account} IDENTIFIED WITH sha256_password BY '${password}' SETTINGS readonly = 2;
ALTER USER ${account} IDENTIFIED WITH sha256_password BY '${password}' SETTINGS readonly = 2;
REVOKE ALL ON *.* FROM ${account};
GRANT SELECT ON ${DB}.${table} TO ${account};
SQL
  echo "account ${account} can SELECT ${DB}.${table} only"
}

# iot-ingest's batch-window query for the risk agent (T302): TRUSTSCF_IOT_QUERY_CLICKHOUSE_PASSWORD in .env.
query_account iot_query_ro "${IOT_QUERY_PASSWORD:-}" iot_batch_anchor
