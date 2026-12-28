#!/usr/bin/env bash
# Runs an E2E shard's specs against a copy of Metabase, restored from an image that this job makes with the JDK at
# JAVA_HOME, which must have CRaC. Run it from the root of the checkout:
#
#   e2e-crac.sh start           Boots Metabase from the uberjar, and returns once it answers requests. The snapshots can
#                               then be generated against it.
#   e2e-crac.sh run <command>   Loads the default snapshot, makes the image, restores a copy on the same port, and runs
#                               the command. Exits with its exit code, once every process and the image are gone.
#   e2e-crac.sh clean           Stops every process and deletes the image, if `run` did not get to it.
#
# In CI, start `run` with `exec`: a cancelled job signals only the step's first process.
# If anything but the specs fails, `run` sets the step output `incomplete` to true, and the job must then fail even if
# no test did.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
java="${JAVA_HOME:-}/bin/java"
port="${MB_JETTY_PORT:-4000}"
host="http://localhost:$port"
sample_database=plugins/sample-database.db.mv.db

# Images hold the memory of a process, secrets included, so the directory is private, and no step uploads or caches it.
# Every process that this script starts has its name in the environment, which `stop_everything` looks for.
dir="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/crac-e2e"
image="$dir/image"

checkpoint_limit="${CRAC_CHECKPOINT_LIMIT:-240}" # seconds; a suspend gives each kind of running work a minute
restore_limit="${CRAC_RESTORE_LIMIT:-60}"        # seconds
specs_limit="${CRAC_SPECS_LIMIT:-30m}"           # less than the job's timeout, which would skip the uploads
reset_rounds="${CRAC_RESET_ROUNDS:-0}"           # how often to measure each kind of reset

original=""
copy=""
copies=0
incomplete=""
measurements=""

fail() {
  echo "::error::CRaC: $1"
  exit 1
}

now_ms() {
  local now="$EPOCHREALTIME"
  echo $((${now/[.,]/} / 1000))
}

report() {
  measurements+="$1"$'\n'
  echo "[e2e-crac] $1"
}

# The processes whose environment names the directory, the copy, whose environment does not show, and all their descendants,
# since Chrome overwrites its environment.
our_processes() {
  local environment pid
  {
    for environment in /proc/[0-9]*/environ; do
      pid="${environment#/proc/}"
      if grep -qzxF "METABASE_CRAC_DIR=$dir" "$environment" 2>/dev/null; then echo "${pid%/environ}"; fi
    done
    cat "$dir/copy.pid" 2>/dev/null
    echo tree
    ps -eo pid=,ppid=
  } | awk '
    $1 == "tree" {in_tree = 1; next}
    !in_tree {ours[$1]; next}
    {parent[$1] = $2}
    END {
      do {
        found = 0
        for (pid in parent) if (!(pid in ours) && (parent[pid] in ours)) {ours[pid]; found = 1}
      } while (found)
      for (pid in ours) print pid
    }'
}

is_running() {
  [[ -n "$1" ]] && [[ "$(ps -o stat= -p "$1" 2>/dev/null)" =~ ^[^Z] ]]
}

# Returns 1 if something is left. Needs `set +e`.
stop_everything() {
  local pids pid left
  for _ in $(seq 50); do
    left=""
    # A process whose parent is killed can no longer be found by it, so let none start another one before the kill.
    our_processes | xargs -r kill -STOP 2>/dev/null
    pids="$(our_processes) $(jobs -p)"
    for pid in $pids; do
      is_running "$pid" || continue
      left+=" $pid"
      kill -KILL "$pid" 2>/dev/null
    done
    if [[ -z "$left" ]]; then
      rm -rf "$dir" && return 0
    fi
    sleep 0.1
  done
  echo "::error::CRaC: these processes or files are left:$left $(ls -d "$dir" 2>/dev/null)"
  return 1
}

show_logs() {
  local log
  for log in "$dir"/*.log; do
    [[ -s "$log" ]] || continue
    echo "::group::The end of $(basename "$log")"
    tail -n 200 "$log"
    echo "::endgroup::"
  done
}

finish() {
  local status=$?
  # Nothing below may keep the image from being deleted: not an error, and not a second signal.
  set +e
  trap - EXIT
  trap '' INT TERM HUP
  if [[ -n "$incomplete" ]]; then
    echo "incomplete=true" >>"${GITHUB_OUTPUT:-/dev/null}"
    show_logs
    free -m
    df -h "$dir"
  fi
  if ! stop_everything; then
    echo "incomplete=true" >>"${GITHUB_OUTPUT:-/dev/null}"
    [[ $status != 0 ]] || status=1
  fi
  if [[ -n "$measurements" ]]; then
    printf '### Metabase restored from an image\n\n%s\n' "$measurements" >>"${GITHUB_STEP_SUMMARY:-/dev/null}"
  fi
  exit "$status"
}

healthy() {
  [[ "$(curl -s --max-time 2 "$host/api/health")" == *'"ok"'* ]]
}

# Restores a copy that logs to <directory>/test.log.
restore_copy() {
  local log_dir="$1" number=$((++copies)) deadline=$((SECONDS + restore_limit))
  METABASE_CRAC_DIR="$dir" \
    METABASE_CRAC_COPY="{:number $number, :log-dir \"$log_dir\", :resume {:web-server {:port $port}}}" \
    "$java" "-XX:CRaCRestoreFrom=$image" >"$dir/copy-$number.log" 2>&1 </dev/null &
  copy=$!
  echo "$copy" >"$dir/copy.pid"
  until healthy; do
    is_running "$copy" || fail "Copy $number exited before it answered a request"
    ((SECONDS < deadline)) || fail "Copy $number did not answer a request within $restore_limit seconds"
    sleep 0.01
  done
}

# What `restore()` in the specs does.
reset_to() {
  curl -s -o /dev/null --max-time 60 -X POST "$host/api/testing/reset-throttlers"
  curl -sSf -o /dev/null --max-time 60 -X POST "$host/api/testing/restore/$1"
}

make_image() {
  local started deadline
  reset_to default || fail "Metabase did not load the default snapshot"

  started="$(now_ms)"
  deadline=$((SECONDS + checkpoint_limit))
  echo >"$dir/stdin"
  while is_running "$original"; do
    ((SECONDS < deadline)) || fail "Metabase made no image within $checkpoint_limit seconds"
    sleep 0.05
  done
  # JVMs that made an image are killed. A kill for lack of memory looks the same, but leaves an image that is not whole.
  [[ "$(cat "$dir/exit-code")" == 137 && -e "$image" ]] || fail "Metabase made no image"
  report "Suspend and checkpoint: $(($(now_ms) - started)) ms. Image: $(du -sm "$image" | cut -f1) MB."
  mv logs/test.log logs/before-checkpoint.log

  # H2 lets several processes read a file at once only if none of them can write it. The original changed the file's
  # time. Metabase would extract the file again, and make it writable, when a spec adds the sample database.
  # Unlike unzip, the JDK's tool keeps the milliseconds of the time in the jar, which Metabase compares.
  rm "$sample_database"
  "$JAVA_HOME/bin/jar" --extract --file target/uberjar/metabase.jar \
    --dir "$(dirname "$sample_database")" "$(basename "$sample_database")"
  chmod a-w "$sample_database"
}

stop_copy() {
  local deadline=$((SECONDS + 30))
  kill -KILL "$copy"
  while is_running "$copy"; do
    ((SECONDS < deadline)) || fail "The copy did not exit within 30 seconds"
    sleep 0.005
  done
  rm "$dir/copy.pid"
}

# Sets `specs_status`, and what the specs used.
run_specs() {
  local specs status=0 mb
  copy_peak_mb=0
  least_available_mb=999999
  METABASE_CRAC_DIR="$dir" timeout --kill-after=30s "$specs_limit" "$@" &
  specs=$!
  while is_running "$specs"; do
    if ! is_running "$copy"; then
      wait "$copy" || status=$?
      fail "The copy exited while the specs ran (exit code $status; 137 can mean that the runner had no memory left)"
    fi
    mb="$(awk '/^VmHWM/ {print int($2 / 1024)}' "/proc/$copy/status" 2>/dev/null || true)"
    ((${mb:-0} <= copy_peak_mb)) || copy_peak_mb="$mb"
    mb="$(awk '/^MemAvailable/ {print int($2 / 1024)}' /proc/meminfo)"
    ((mb >= least_available_mb)) || least_available_mb="$mb"
    # Bash runs a trap for a signal at once during `wait`, but not while a command runs in the foreground.
    sleep 1 &
    wait $!
  done
  specs_status=0
  wait "$specs" || specs_status=$?
  if [[ $specs_status == 124 || $specs_status == 137 ]]; then
    fail "The specs did not finish within $specs_limit, or were killed"
  fi
}

# shellcheck disable=SC2034 # used through namerefs, here and in the functions below
reloads=() replacements=() stops=() reloaded_uses=() replaced_uses=() kinds=() warm_reloads=()

# Runs a command, and adds its time in ms to the array of the given name.
time_into() {
  local -n times="$1"
  local started
  started="$(now_ms)"
  "${@:2}" || return 1
  times+=($(($(now_ms) - started)))
}

row() {
  local -n values="$2"
  local sorted
  mapfile -t sorted < <(printf '%s\n' "${values[@]}" | sort -n)
  report "| $1 | ${sorted[${#sorted[@]} / 2]} | ${sorted[-1]} | $(printf '%s, ' "${values[@]}" | sed 's/, $//') |"
}

# The first thing that specs do after a reset, and a query on the sample database.
log_in_and_query() {
  local session
  session="$(curl -sSf --max-time 60 "$host/api/session" -H 'Content-Type: application/json' \
    -d '{"username": "admin@metabase.test", "password": "12341234"}' | sed -E 's/.*"id":"([^"]+)".*/\1/')"
  curl -sSf -o /dev/null --max-time 60 "$host/api/dataset" -H 'Content-Type: application/json' \
    -H "X-Metabase-Session: $session" \
    -d '{"database": 1, "type": "native", "native": {"query": "SELECT count(*) FROM orders"}}'
}

table_header() {
  report ""
  report "| $1 | Median (ms) | Longest (ms) | Each (ms) |"
  report "|---|---|---|---|"
}

replace_copy() {
  time_into stops stop_copy
  restore_copy "$1"
}

# Today's reset beside the one that replaces the copy, each followed by the same requests.
measure_resets() {
  local snapshot logs="$dir/measured-logs"
  mkdir -p "$logs"
  restore_copy "$logs"
  for _ in $(seq "$reset_rounds"); do
    time_into reloads reset_to default || fail "A reload of the default snapshot failed"
    time_into reloaded_uses log_in_and_query || fail "Metabase did not work after a reload"
    time_into replacements replace_copy "$logs"
    time_into replaced_uses log_in_and_query || fail "Metabase did not work after it was replaced"
  done
  table_header "Before the specs"
  row "Reload in a new copy" reloads
  row "Login and query after a reload" reloaded_uses
  row "Replace the copy" replacements
  row "The part of that until the old copy had exited" stops
  row "Login and query after a replacement" replaced_uses
  for snapshot in e2e/snapshots/*.sql; do
    snapshot="$(basename "$snapshot" .sql)"
    # shellcheck disable=SC2034 # used through a nameref
    kinds=()
    time_into kinds reset_to "$snapshot" || fail "A reload of the snapshot $snapshot failed"
    row "Reload of the snapshot $snapshot" kinds
  done
  stop_copy
}

measure_resets_after_specs() {
  for _ in $(seq "$reset_rounds"); do
    time_into warm_reloads reset_to default || return 1
  done
  table_header "After the specs"
  row "Reload in the copy that ran the specs" warm_reloads
}

start() {
  "$java" -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E 'CRaCEngine +=.* warp ' >/dev/null ||
    echo "::warning::CRaC: the JDK does not use the Warp engine"
  (umask 077 && mkdir "$dir")
  mkfifo "$dir/stdin"
  if ! METABASE_CRAC_DIR="$dir" node "$root/e2e/runner/run_cypress_ci.js" start; then
    show_logs
    fail "Metabase did not start"
  fi
}

run() {
  local started
  trap finish EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  incomplete=true
  original="$(cat "$dir/pid")"
  is_running "$original" || fail "Metabase is not running"

  make_image
  ((reset_rounds == 0)) || measure_resets
  started="$(now_ms)"
  restore_copy "$PWD/logs"
  report "Restore, until the copy answered: $(($(now_ms) - started)) ms."

  run_specs "$@"
  incomplete=""
  report "Peak memory of the copy: $copy_peak_mb MB. Least memory available while the specs ran: $least_available_mb MB."
  ((reset_rounds == 0)) || measure_resets_after_specs || echo "::warning::CRaC: a reset after the specs failed"
  exit "$specs_status"
}

case "${1:-}" in
  start) start ;;
  run)
    shift
    run "$@"
    ;;
  clean)
    set +e
    stop_everything
    ;;
  *) fail "Unknown command: ${1:-}" ;;
esac
