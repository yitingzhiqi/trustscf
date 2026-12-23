#!/usr/bin/env bash
# Sourced by the MySQL image while its private initialization server is running.
set +x
for schema in ledger scf reconcile gateway risk; do
  variable=OBS_${schema^^}_DB_PASSWORD
  password=${!variable}
  if [[ ! $password =~ ^[a-f0-9]{48}$ ]]; then
    printf 'Missing generated database credential for %s\n' "$schema" >&2
    exit 1
  fi
  docker_process_sql <<SQL
CREATE DATABASE obs_${schema} CHARACTER SET utf8mb4;
CREATE USER 'obs_${schema}'@'%' IDENTIFIED BY '${password}';
GRANT ALL ON obs_${schema}.* TO 'obs_${schema}'@'%';
SQL
done
if [[ ! ${OBS_USAGE_READER_PASSWORD:-} =~ ^[a-f0-9]{48}$ ]]; then
  printf 'Missing generated usage-reader credential\n' >&2
  exit 1
fi
docker_process_sql <<SQL
CREATE USER 'obs_usage_reader'@'%' IDENTIFIED BY '${OBS_USAGE_READER_PASSWORD}';
GRANT SELECT ON obs_gateway.* TO 'obs_usage_reader'@'%';
SQL
unset schema variable password
