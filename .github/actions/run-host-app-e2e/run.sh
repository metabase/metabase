#!/usr/bin/env bash
set -uo pipefail

STATUS_DIR="${RUNNER_TEMP}/host-app-status"
STATUS_FILE="${STATUS_DIR}/${SUITE}-${HOST_APP_ENVIRONMENT}"
PID_FILE="${RUNNER_TEMP}/host-app-${SUITE}-${HOST_APP_ENVIRONMENT}.pid"
COMBO_QUARANTINE="${RUNNER_TEMP}/quarantine-${SUITE}-${HOST_APP_ENVIRONMENT}.jsonl"
TARGET_QUARANTINE="${QUARANTINE_FAILURES_FILE:-./target/quarantine-failures.jsonl}"

mkdir -p "$STATUS_DIR"
echo "incomplete" > "$STATUS_FILE"
rm -f "$PID_FILE" "$COMBO_QUARANTINE"

# shellcheck disable=SC2329
cleanup() {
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

HOST_APP_PID_FILE="$PID_FILE" npx tsx ./e2e/runner/embedding-sdk/host-apps/start-ci.ts "$SUITE" || exit $?

rm -rf ./cypress
QUARANTINE_FAILURES_FILE="$COMBO_QUARANTINE" node e2e/runner/run_cypress_ci.js "$SUITE"
rc=$?

if [ "$rc" -eq 0 ]; then
  echo "passed" > "$STATUS_FILE"
  exit 0
fi

if [ -d ./cypress ]; then
  artifact_dest="./cypress-artifacts/${SUITE}-${HOST_APP_ENVIRONMENT}"
  rm -rf "$artifact_dest"
  mkdir -p ./cypress-artifacts
  mv ./cypress "$artifact_dest"
fi

if [ -s "$COMBO_QUARANTINE" ] && mkdir -p "$(dirname "$TARGET_QUARANTINE")" && cat "$COMBO_QUARANTINE" >> "$TARGET_QUARANTINE"; then
  echo "failed" > "$STATUS_FILE"
fi

exit "$rc"
