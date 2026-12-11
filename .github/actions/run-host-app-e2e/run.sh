#!/usr/bin/env bash
set -uo pipefail

ACTION_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
STATUS_DIR="${RUNNER_TEMP}/host-app-status"
PID_DIR="${RUNNER_TEMP}/host-app-pids"
STATUS_FILE="${STATUS_DIR}/${SUITE}-${HOST_APP_ENVIRONMENT}"
PID_FILE="${PID_DIR}/${SUITE}-${HOST_APP_ENVIRONMENT}.pid"
RESULT_FILE="${RUNNER_TEMP}/cypress-result-${SUITE}-${HOST_APP_ENVIRONMENT}.json"
COMBO_QUARANTINE="${RUNNER_TEMP}/quarantine-${SUITE}-${HOST_APP_ENVIRONMENT}.jsonl"
TARGET_QUARANTINE="${QUARANTINE_FAILURES_FILE:-./target/quarantine-failures.jsonl}"
ARTIFACT_DIR="cypress-artifacts/${SUITE}-${HOST_APP_ENVIRONMENT}"
HOST_APP_LABEL="${HOST_APP_LABEL:-${SUITE} - ${HOST_APP_ENVIRONMENT}}"
export HOST_APP_LABEL

mkdir -p "$STATUS_DIR" "$PID_DIR"
echo "incomplete" > "$STATUS_FILE"
rm -f "$RESULT_FILE" "$COMBO_QUARANTINE"
rm -rf "$ARTIFACT_DIR"

CHILD_PID=""

kill_process_group() {
  local pid="$1"
  if [ -n "$pid" ] && kill -TERM -- "-$pid" 2>/dev/null; then
    for _ in 1 2 3 4 5 6 7 8 9 10; do
      kill -0 -- "-$pid" 2>/dev/null || break
      sleep 0.1
    done
    kill -KILL -- "-$pid" 2>/dev/null || true
  fi
}

reap_pid_file() {
  local file="$1"
  if [ -f "$file" ]; then
    local pid
    pid="$(cat "$file" 2>/dev/null || true)"
    kill_process_group "$pid"
    rm -f "$file"
  fi
}

reap_stale_hosts() {
  local file
  for file in "$PID_DIR"/*.pid; do
    [ -f "$file" ] || continue
    reap_pid_file "$file"
  done
}

# shellcheck disable=SC2329
cleanup() {
  trap - INT TERM
  if [ -n "$CHILD_PID" ]; then
    pkill -TERM -P "$CHILD_PID" 2>/dev/null || true
    kill -TERM "$CHILD_PID" 2>/dev/null || true
    for _ in 1 2 3 4 5 6 7 8 9 10; do
      kill -0 "$CHILD_PID" 2>/dev/null || break
      sleep 0.1
    done
    pkill -KILL -P "$CHILD_PID" 2>/dev/null || true
    kill -KILL "$CHILD_PID" 2>/dev/null || true
    wait "$CHILD_PID" 2>/dev/null || true
    CHILD_PID=""
  fi
  reap_pid_file "$PID_FILE"
  while IFS= read -r port_pid; do
    [ -n "$port_pid" ] && kill -KILL "$port_pid" 2>/dev/null || true
  done < <(lsof -ti:"$CLIENT_PORT" 2>/dev/null || true)
}
trap cleanup EXIT
trap 'exit 143' TERM
trap 'exit 130' INT

run_interruptible() {
  "$@" &
  CHILD_PID=$!
  local rc=0
  wait "$CHILD_PID" || rc=$?
  CHILD_PID=""
  return "$rc"
}

# Reap any detached host left behind if a previous step was hard-killed.
reap_stale_hosts

HOST_APP_PID_FILE="$PID_FILE" run_interruptible npx tsx ./e2e/runner/embedding-sdk/host-apps/start-ci.ts "$SUITE" || exit $?

rc=0
CYPRESS_ARTIFACT_DIR="$ARTIFACT_DIR" \
  CYPRESS_RESULT_FILE="$RESULT_FILE" \
  QUARANTINE_FAILURES_FILE="$COMBO_QUARANTINE" \
  run_interruptible node e2e/runner/run_cypress_ci.js "$SUITE" || rc=$?

status="$(bun "${ACTION_DIR}/reconcile.ts" "$rc" "$RESULT_FILE" "$COMBO_QUARANTINE" "$TARGET_QUARANTINE" || echo "incomplete")"
echo "$status" > "$STATUS_FILE"

if [ "$status" = "passed" ]; then
  rm -rf "$ARTIFACT_DIR"
  exit 0
fi

if [ "$rc" -eq 0 ]; then
  exit 1
fi
exit "$rc"
