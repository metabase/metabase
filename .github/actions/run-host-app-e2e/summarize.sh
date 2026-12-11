#!/usr/bin/env bash
set -euo pipefail

STATUS_DIR="${RUNNER_TEMP}/host-app-status"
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
