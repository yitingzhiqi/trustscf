#!/bin/bash
# Runs once, on an empty data directory (docker-entrypoint-initdb.d).
# Creates one database per service and a single application user that can only
# touch databases named trustscf_*.
set -euo pipefail

mysql -uroot -p"${MYSQL_ROOT_PASSWORD}" <<SQL
CREATE DATABASE IF NOT EXISTS trustscf_scf_core;
CREATE DATABASE IF NOT EXISTS trustscf_reconcile;
CREATE DATABASE IF NOT EXISTS trustscf_ledger;
CREATE DATABASE IF NOT EXISTS trustscf_knowledge;
CREATE DATABASE IF NOT EXISTS trustscf_risk_agent;
CREATE DATABASE IF NOT EXISTS trustscf_llm_gateway;
CREATE USER IF NOT EXISTS '${MYSQL_APP_USER}'@'%' IDENTIFIED BY '${MYSQL_APP_PASSWORD}';
GRANT ALL PRIVILEGES ON \`trustscf\_%\`.* TO '${MYSQL_APP_USER}'@'%';
FLUSH PRIVILEGES;
SQL
