#!/usr/bin/env bash
# Drops and recreates a database in the zatca-pg container: fresh ICV chain for a conformance/bench run.
set -euo pipefail
db="$1"
podman exec zatca-pg psql -q -U zatca -d postgres -c "DROP DATABASE IF EXISTS $db WITH (FORCE)" -c "CREATE DATABASE $db"
