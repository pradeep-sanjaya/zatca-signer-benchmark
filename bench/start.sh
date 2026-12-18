#!/usr/bin/env bash
# start.sh <impl> <port> [extra env...] : starts one implementation against a fresh Postgres DB.
# Writes the PID to bench/.pids/<impl>.pid; stop with bench/stop.sh <impl>.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
impl="$1"; port="$2"; shift 2
mkdir -p "$ROOT/bench/.pids" "$ROOT/bench/.logs"
db="zatca_${impl}"
[ "${FRESH_DB:-1}" = "1" ] && "$ROOT/bench/fresh-db.sh" "$db" 2>/dev/null
export PORT="$port"
export ZATCA_DEVICE_IDS="${ZATCA_DEVICE_IDS:-egs-1}"
export ZATCA_DEVICE_CERT_PATH="$ROOT/keys/dev/cert.pem" ZATCA_DEVICE_KEY_PATH="$ROOT/keys/dev/private-key.pem"
export ZATCA_PG_URL="postgres://zatca:zatca@localhost:55432/$db"
for kv in "$@"; do export "$kv"; done
case "$impl" in
  springboot)
    export ZATCA_DB_URL="jdbc:postgresql://localhost:55432/$db" ZATCA_DB_USER=zatca ZATCA_DB_PASSWORD=zatca
    export ZATCA_DEVICE_CERT="file:$ZATCA_DEVICE_CERT_PATH" ZATCA_DEVICE_KEY="file:$ZATCA_DEVICE_KEY_PATH"
    cmd=(java -jar "$ROOT/springboot/target/zatca-signing-service-1.0.0.jar") ;;
  go)     cmd=("$ROOT/go/bin/zatca-signer") ;;
  nodejs) NODE_BIN="${NODE_BIN:-$(ls -d "$HOME"/.nvm/versions/node/v24*/bin 2>/dev/null | tail -1)/node}"
          cmd=("$NODE_BIN" "$ROOT/nodejs/src/server.ts") ;;
  rust)   cmd=("$ROOT/rust/target/release/zatca-signer") ;;
  *) echo "unknown impl $impl" >&2; exit 2 ;;
esac
nohup "${cmd[@]}" > "$ROOT/bench/.logs/$impl.log" 2>&1 &
echo $! > "$ROOT/bench/.pids/$impl.pid"
for _ in $(seq 1 600); do
  curl -sf "localhost:$port/healthz" >/dev/null 2>&1 && { echo "$impl up on :$port (pid $(cat "$ROOT/bench/.pids/$impl.pid"))"; exit 0; }
  sleep 0.05
done
echo "$impl failed to start; see bench/.logs/$impl.log" >&2; tail -20 "$ROOT/bench/.logs/$impl.log" >&2; exit 1
