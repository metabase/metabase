#!/usr/bin/env bash
# Smoke-test a Metabase process on http://localhost:3000/api/health, failing fast if the JVM exits.
# Sends SIGTERM to <pid> on exit via `trap cleanup EXIT` (both on exit 0 after /api/health passes
# and on failure) and prints the last 100 lines of <log-file> on non-zero exit.
# Usage: wait-for-metabase-health.sh <pid> <log-file> [label]
set -euo pipefail

MB_PID="${1:?usage: wait-for-metabase-health.sh <pid> <log-file> [label]}"
LOG_FILE="${2:?usage: wait-for-metabase-health.sh <pid> <log-file> [label]}"
LABEL="${3:-Metabase}"

process_alive() {
  kill -0 "$MB_PID" 2>/dev/null || return 1
  local state
  state=$(ps -o stat= -p "$MB_PID" 2>/dev/null | tr -d '[:space:]' || true)
  [ -n "$state" ] && [[ "$state" != Z* ]]
}

cleanup() {
  local exit_code=$?
  kill "$MB_PID" 2>/dev/null || true
  if [ "$exit_code" -ne 0 ] && [ -f "$LOG_FILE" ]; then
    echo "::group::Last 100 lines of ${LOG_FILE}"
    tail -n 100 "$LOG_FILE"
    echo "::endgroup::"
  fi
}
trap cleanup EXIT
trap 'exit 143' TERM
trap 'exit 130' INT

while true; do
  body=$(curl -sf 'http://localhost:3000/api/health' || true)
  if grep -qF '{"status":"ok"}' <<<"$body"; then
    echo "${LABEL} started and passed /api/health"
    exit 0
  fi
  if ! process_alive; then
    echo "::error::${LABEL} process exited before becoming healthy"
    exit 1
  fi
  sleep 1
done
