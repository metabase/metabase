#!/usr/bin/env bash
set -uo pipefail

STATUS_DIR="${RUNNER_TEMP}/host-app-status"
STATUS_FILE="${STATUS_DIR}/${SUITE}-${HOST_APP_ENVIRONMENT}"
PID_FILE="${RUNNER_TEMP}/host-app-${SUITE}-${HOST_APP_ENVIRONMENT}.pid"
COMBO_QUARANTINE="${RUNNER_TEMP}/quarantine-${SUITE}-${HOST_APP_ENVIRONMENT}.jsonl"
TARGET_QUARANTINE="${QUARANTINE_FAILURES_FILE:-./target/quarantine-failures.jsonl}"

mkdir -p "$STATUS_DIR"
echo "incomplete" > "$STATUS_FILE"
rm -rf "$PID_FILE" "$COMBO_QUARANTINE" ./cypress

active_pid=""
passed=false

# shellcheck disable=SC2329
cleanup() {
  trap - INT TERM
  if [ -n "$active_pid" ] && kill -0 "$active_pid" 2>/dev/null; then
    pkill -TERM -P "$active_pid" 2>/dev/null || true
    kill -TERM "$active_pid" 2>/dev/null || true
    for _ in 1 2 3 4; do
      kill -0 "$active_pid" 2>/dev/null || break
      sleep 0.5
    done
    pkill -KILL -P "$active_pid" 2>/dev/null || true
    kill -KILL "$active_pid" 2>/dev/null || true
  fi
  if [ "$passed" != "true" ] && [ -d ./cypress ]; then
    local artifact_dest="./cypress-artifacts/${SUITE}-${HOST_APP_ENVIRONMENT}"
    rm -rf "$artifact_dest"
    mkdir -p ./cypress-artifacts
    mv ./cypress "$artifact_dest"
  fi
  if [ -f "$PID_FILE" ]; then
    pid="$(cat "$PID_FILE" 2>/dev/null || true)"
    if [ -n "$pid" ] && kill -TERM -- "-$pid" 2>/dev/null; then
      sleep 1
      kill -KILL -- "-$pid" 2>/dev/null || true
    fi
    rm -f "$PID_FILE"
  fi
  while IFS= read -r port_pid; do
    [ -n "$port_pid" ] && kill -KILL "$port_pid" 2>/dev/null || true
  done < <(lsof -ti:"$CLIENT_PORT" 2>/dev/null || true)
}
trap cleanup EXIT
trap 'exit 143' TERM
trap 'exit 130' INT

HOST_APP_PID_FILE="$PID_FILE" npx tsx ./e2e/runner/embedding-sdk/host-apps/start-ci.ts "$SUITE" &
active_pid=$!
wait "$active_pid"
rc=$?
active_pid=""
if [ "$rc" -ne 0 ]; then
  exit "$rc"
fi

QUARANTINE_FAILURES_FILE="$COMBO_QUARANTINE" node e2e/runner/run_cypress_ci.js "$SUITE" &
active_pid=$!
wait "$active_pid"
rc=$?
active_pid=""

if [ "$rc" -eq 0 ]; then
  passed=true
  echo "passed" > "$STATUS_FILE"
  exit 0
fi

if [ "$rc" -lt 128 ] && [ -s "$COMBO_QUARANTINE" ] && mkdir -p "$(dirname "$TARGET_QUARANTINE")" && cat "$COMBO_QUARANTINE" >> "$TARGET_QUARANTINE"; then
  echo "failed" > "$STATUS_FILE"
fi

exit "$rc"
