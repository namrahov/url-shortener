#!/usr/bin/env bash
# Creates the app keyspace and the integration-test keyspace, then applies every schema file to each, in name order.
# Schema files use unqualified table names, so the same file serves both keyspaces (cqlsh -k selects the keyspace).
set -euo pipefail

HOST=cassandra

for ks in url_shortener url_shortener_test; do
  echo "Keyspace ${ks}"
  # NetworkTopologyStrategy even on one node: production uses it, and only the per-DC replica count changes.
  cqlsh "$HOST" -e "CREATE KEYSPACE IF NOT EXISTS ${ks}
                    WITH replication = {'class': 'NetworkTopologyStrategy', 'datacenter1': 1};"
  for f in /cassandra/schema/*.cql; do
    echo "  applying $(basename "$f")"
    cqlsh "$HOST" -k "$ks" -f "$f"
  done
done

echo "Cassandra schema ready"
