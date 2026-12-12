#!/bin/bash
# One MySQL account per service, allowed only on its own database (ADR-005, T102).
# Runs once on an empty data directory (docker-entrypoint-initdb.d), and again on an
# instance that already has data through `make mysql-accounts` (sudo trustscf-deps mysql-accounts).
# Idempotent: re-running creates what is missing and resets the passwords to the .env values.
# A service whose password variable is empty is skipped, so an older .env keeps working.
# Prints no secret values.
set -euo pipefail

export MYSQL_PWD="${MYSQL_ROOT_PASSWORD:?MYSQL_ROOT_PASSWORD is not set}"

service_account() {
  local account="$1" database="$2" password="$3"
  if [[ -z "$password" ]]; then
    echo "skip ${account}: its password is not set in .env"
    return
  fi
  if [[ ! "$password" =~ ^[A-Za-z0-9]+$ ]]; then
    echo "password for ${account} must be letters and digits only" >&2
    exit 1
  fi
  # No DROP and no global privileges: Flyway only creates and alters tables in its own database.
  mysql -uroot <<SQL
CREATE DATABASE IF NOT EXISTS \`${database}\`;
CREATE USER IF NOT EXISTS '${account}'@'%' IDENTIFIED BY '${password}';
ALTER USER '${account}'@'%' IDENTIFIED BY '${password}';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES ON \`${database}\`.* TO '${account}'@'%';
SQL
  echo "account ${account} can use ${database} only"
}

# Add one line per service as each one starts using MySQL (scf-core in T105, reconcile in T107, knowledge in T203, risk-agent in T303, llm-gateway in T406).
service_account trustscf_ledger trustscf_ledger "${MYSQL_LEDGER_PASSWORD:-}"
service_account trustscf_scf_core trustscf_scf_core "${MYSQL_SCF_CORE_PASSWORD:-}"
service_account trustscf_reconcile trustscf_reconcile "${MYSQL_RECONCILE_PASSWORD:-}"
service_account trustscf_knowledge trustscf_knowledge "${MYSQL_KNOWLEDGE_PASSWORD:-}"
service_account trustscf_risk_agent trustscf_risk_agent "${MYSQL_RISK_AGENT_PASSWORD:-}"
service_account trustscf_llm_gateway trustscf_llm_gateway "${MYSQL_LLM_GATEWAY_PASSWORD:-}"
