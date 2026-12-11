#!/usr/bin/env bash
set -euo pipefail

STATUS_DIR="${RUNNER_TEMP}/host-app-status"
PID_DIR="${RUNNER_TEMP}/host-app-pids"

# Reap any detached host left behind if the last variant step was hard-killed.
if [ -d "$PID_DIR" ]; then
  for pid_file in "$PID_DIR"/*.pid; do
    [ -f "$pid_file" ] || continue
    pid="$(cat "$pid_file" 2>/dev/null || true)"
    if [ -n "$pid" ] && kill -TERM -- "-$pid" 2>/dev/null; then
      for _ in 1 2 3 4 5 6 7 8 9 10; do
        kill -0 -- "-$pid" 2>/dev/null || break
        sleep 0.1
      done
      kill -KILL -- "-$pid" 2>/dev/null || true
    fi
    rm -f "$pid_file"
  done
fi

count=0
failed=false
incomplete=false

for file in "$STATUS_DIR"/*; do
  [ -f "$file" ] || continue
  count=$((count + 1))
  status="$(cat "$file")"
  echo "$(basename "$file"): $status"
  if [ "$status" != "passed" ]; then
    failed=true
  fi
  if [ "$status" != "passed" ] && [ "$status" != "failed" ]; then
    incomplete=true
  fi
done

if [ "$count" -ne "$EXPECTED_RUNS" ]; then
  echo "::error::Expected $EXPECTED_RUNS host app run(s), found $count"
  failed=true
  incomplete=true
fi

{
  echo "failed=$failed"
  echo "incomplete=$incomplete"
} >> "$GITHUB_OUTPUT"
