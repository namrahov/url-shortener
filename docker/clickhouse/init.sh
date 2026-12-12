#!/usr/bin/env bash
# Creates the analytics database and its integration-test twin, then applies every schema file to each, in name order.
# Schema files use unqualified table names, so the same file serves both databases (--database selects one).
set -euo pipefail

HOST=clickhouse

for db in analytics analytics_test; do
  echo "Database ${db}"
  clickhouse-client --host "$HOST" --query "CREATE DATABASE IF NOT EXISTS ${db}"
  for f in /clickhouse/schema/*.sql; do
    echo "  applying $(basename "$f")"
    clickhouse-client --host "$HOST" --database "$db" --multiquery --queries-file "$f"
  done
done

echo "ClickHouse schema ready"
