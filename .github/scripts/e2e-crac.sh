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
# `run` sets the step output `incomplete` to false once the specs have finished, whether they passed or not. With any
# other value, or none, the job must fail even if no test did.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
java="${JAVA_HOME:-}/bin/java"
port="${MB_JETTY_PORT:-4000}"
host="http://localhost:$port"
sample_database=plugins/sample-database.db.mv.db

# Images hold the memory of a process, secrets included, so the directory is private, and no step uploads or caches it.
# The original, the copies, and the specs have its name in the environment, for `our_processes`.
dir="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/crac-e2e"
image="$dir/image"
check_snapshot=crac_check # the name of a snapshot that this script saves

checkpoint_limit="${CRAC_CHECKPOINT_LIMIT:-240}" # seconds; a suspend gives each kind of running work a minute
restore_limit="${CRAC_RESTORE_LIMIT:-60}"        # seconds
specs_limit="${CRAC_SPECS_LIMIT:-25m}"           # with the job's setup, less than its timeout, which would skip the uploads
reset_rounds="${CRAC_RESET_ROUNDS:-0}"           # how often to time a reload and a replacement; 0 checks no reset at all

original=""
copy=""
copies=0
specs_status="" # empty until the specs have finished
failed=""
measurements=""

fail() {
  failed=true
  echo "::error::CRaC: $1"
  exit 1
}

# In steps of 10 ms. The wall clock of a runner can jump, even back.
now_ms() {
  local uptime
  read -r uptime _ </proc/uptime
  echo $((10#${uptime/./} * 10))
}

report() {
  measurements+="$1"$'\n'
  echo "[e2e-crac] $1"
}

# The processes whose environment names the directory, the copy, and the descendants of all these. A restored copy shows
# no environment, and Chrome overwrites its own.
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
  for log in "$dir/original.log" "$dir/copy-$copies.log" "$dir/measured-logs/test.log"; do
    [[ -s "$log" ]] || continue
    echo "::group::The end of $(basename "$log")"
    tail -n 200 "$log"
    echo "::endgroup::"
  done
}

finish() {
  local status="${specs_status:-$?}" incomplete=true
  # Nothing below may keep the image from being deleted: not an error, and not a second signal.
  set +e
  trap - EXIT
  trap '' INT TERM HUP
  if [[ -n "$failed" || -z "$specs_status" ]]; then
    show_logs
    free -m
    df -h "$dir"
  fi
  rm -f "e2e/snapshots/$check_snapshot.sql"
  # Hides the same message as in `stop_copy`.
  if stop_everything 2>/dev/null; then
    [[ -z "$specs_status" ]] || incomplete=false
  else
    [[ $status != 0 ]] || status=1
  fi
  echo "incomplete=$incomplete" >>"${GITHUB_OUTPUT:-/dev/null}"
  if [[ -n "$measurements" ]]; then
    printf '### Metabase restored from an image\n\n%s\n' "$measurements" >>"${GITHUB_STEP_SUMMARY:-/dev/null}"
  fi
  exit "$status"
}

healthy() {
  [[ "$(curl -s --max-time 2 "$host/api/health")" == *'"ok"'* ]]
}

# Restores a copy that logs to <directory>/test.log. Its `:number` is always 1, since only one runs at a time.
restore_copy() {
  local log_dir="$1" number=$((++copies)) deadline=$((SECONDS + restore_limit))
  METABASE_CRAC_DIR="$dir" \
    METABASE_CRAC_COPY="{:number 1, :log-dir \"$log_dir\", :resume {:web-server {:port $port}}}" \
    "$java" "-XX:CRaCRestoreFrom=$image" >"$dir/copy-$number.log" 2>&1 </dev/null &
  copy=$!
  echo "$copy" >"$dir/copy.pid"
  until healthy; do
    is_running "$copy" || fail "Copy $number exited before it answered a request"
    ((SECONDS < deadline)) || fail "Copy $number did not answer a request within $restore_limit seconds"
    sleep 0.01
  done
}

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
  # A JVM that made an image is killed. A kill for lack of memory can look the same. The restore then fails.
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
  # Bash writes there that the copy was killed, as it does for lack of memory.
  {
    while is_running "$copy"; do
      ((SECONDS < deadline)) || fail "The copy did not exit within 30 seconds"
      sleep 0.005
    done
    wait "$copy" || true
  } 2>/dev/null
  rm "$dir/copy.pid"
}

# Sets `specs_status`, `copy_peak_mb`, and `least_available_mb`.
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
  status=0
  wait "$specs" || status=$?
  if [[ $status == 124 || $status == 137 ]]; then
    fail "The specs did not finish within $specs_limit, or were killed"
  fi
  specs_status="$status"
}

# Runs a command, and adds its time in ms to the array of the given name.
time_into() {
  local -n times="$1"
  local started
  started="$(now_ms)"
  "${@:2}" || return 1
  times+=($(($(now_ms) - started)))
}

table_header() {
  report ""
  report "| $1 | Median (ms) | Longest (ms) | Each (ms) |"
  report "|---|---|---|---|"
}

row() {
  local -n values="$2"
  local sorted
  mapfile -t sorted < <(printf '%s\n' "${values[@]}" | sort -n)
  report "| $1 | ${sorted[${#sorted[@]} / 2]} | ${sorted[-1]} | $(printf '%s, ' "${values[@]}" | sed 's/, $//') |"
}

admin_request() {
  curl -sSf --max-time 60 -H "X-Metabase-Session: $admin_session" -H 'Content-Type: application/json' "$@"
}

# As specs do, uses a session that is in the snapshot.
query_sample_database() {
  [[ "$(admin_request "$host/api/dataset" \
    -d '{"database": 1, "type": "native", "native": {"query": "SELECT count(*) FROM orders"}}')" == *'"rows":[[18760]]'* ]]
}

replace_copy() {
  stop_copy
  restore_copy "$1"
}

# The kernel does the same when it needs the memory.
drop_image_from_cache() {
  # The first pass can leave pages that were only just written.
  for _ in 1 2; do
    find "$image" -type f -exec sync {} + -exec dd if={} iflag=nocache count=0 status=none \;
  done
}

time_resets() {
  # shellcheck disable=SC2034 # used through namerefs
  local reloads=() reloaded_queries=() replacements=() replaced_queries=()
  local logs="$dir/measured-logs"
  for _ in $(seq "$reset_rounds"); do
    time_into reloads reset_to default || fail "A reload of the default snapshot failed"
    time_into reloaded_queries query_sample_database || fail "A query after a reload failed"
    time_into replacements replace_copy "$logs"
    time_into replaced_queries query_sample_database || fail "A query after a replacement failed"
  done
  table_header "$1"
  row "$2" reloads
  row "First query after that" reloaded_queries
  row "$3" replacements
  row "First query after that" replaced_queries
}

time_uncached_restore() {
  # shellcheck disable=SC2034 # used through namerefs
  local restores=() queries=()
  for _ in 1 2 3; do
    stop_copy
    drop_image_from_cache
    time_into restores restore_copy "$dir/measured-logs"
    time_into queries query_sample_database || fail "A query after a restore failed"
  done
  row "Restore with the image read from disk (the old copy had already exited)" restores
  row "First query after that" queries
}

# The site's language is a setting that Metabase shows without a login, which some of the snapshots do not allow.
language_is_changed() {
  [[ "$(curl -sSf --max-time 60 "$host/api/session/properties")" == *'"site-locale":"fr"'* ]]
}

# Saves a snapshot, and checks that a reload of it and of each existing one brings back the data.
check_snapshots() {
  local snapshots snapshot
  # shellcheck disable=SC2034 # used through a nameref
  local reloads=()
  snapshots=(e2e/snapshots/*.sql)
  admin_request -X PUT "$host/api/setting/site-locale" -d '{"value": "fr"}' >/dev/null || fail "A setting could not be changed"
  language_is_changed || fail "A changed setting did not show"
  curl -sSf -o /dev/null --max-time 60 -X POST "$host/api/testing/snapshot/$check_snapshot" ||
    fail "A snapshot could not be saved"
  for snapshot in "${snapshots[@]}"; do
    snapshot="$(basename "$snapshot" .sql)"
    time_into reloads reset_to "$snapshot" || fail "A reload of the snapshot $snapshot failed"
    ! language_is_changed || fail "A reload of the snapshot $snapshot left a changed setting"
    reset_to "$check_snapshot" || fail "A reload of a snapshot saved in a copy failed"
    language_is_changed || fail "A reload of a snapshot saved in a copy did not bring back its data"
  done
  report ""
  report "Reloads that brought back the data: a snapshot saved in this copy, $(printf '%s ' "${snapshots[@]##*/}")"
}

check_resets_before_specs() {
  restore_copy "$dir/measured-logs"
  time_resets "Before the specs" "Reload the default snapshot in a new copy" "Replace that copy"
  check_snapshots
  stop_copy
}

check_resets_after_specs() {
  # shellcheck disable=SC2034 # used through namerefs
  local reloads=() replacements=()
  for _ in $(seq "$reset_rounds"); do
    time_into reloads reset_to default || fail "A reload of the default snapshot after the specs failed"
  done
  time_into replacements replace_copy "$dir/measured-logs"
  time_resets "After the specs" "Reload the default snapshot in a new copy" "Replace that copy"
  row "Reload the default snapshot in the copy that ran the specs" reloads
  row "Replace the copy that ran the specs" replacements
  time_uncached_restore
}

start() {
  "$java" -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E 'CRaCEngine +=.* warp ' >/dev/null ||
    fail "The JDK does not use the Warp engine"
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
  original="$(cat "$dir/pid")"
  is_running "$original" || fail "Metabase is not running"

  make_image
  if ((reset_rounds > 0)); then
    admin_session="$(node -p 'JSON.parse(fs.readFileSync("e2e/support/cypress_sample_instance_data.json")).loginCache.admin.sessionId')"
    check_resets_before_specs
  fi
  started="$(now_ms)"
  restore_copy "$PWD/logs"
  report "Restore, until the copy answered: $(($(now_ms) - started)) ms."

  run_specs "$@"
  report "Peak memory of the copy: $copy_peak_mb MB. Least memory available while the specs ran: $least_available_mb MB."
  ((reset_rounds == 0)) || check_resets_after_specs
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
