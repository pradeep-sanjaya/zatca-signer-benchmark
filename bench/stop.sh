#!/usr/bin/env bash
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
for impl in "$@"; do
  f="$ROOT/bench/.pids/$impl.pid"
  [ -f "$f" ] || continue
  pid=$(cat "$f"); kill "$pid" 2>/dev/null
  for _ in $(seq 1 40); do kill -0 "$pid" 2>/dev/null || break; sleep 0.25; done
  kill -9 "$pid" 2>/dev/null; rm -f "$f"; echo "stopped $impl"
done
