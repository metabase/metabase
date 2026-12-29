#!/usr/bin/env bash
#
# Run a backend test job as several copies of one JVM. The JVM loads all the tests, is saved as an image before the
# first one runs, and is restored several times. Each copy runs its share of the tests.
#
# Arguments are those of `clojure -X:...:test`, and select the tests of the whole job.
#
# INPUTS (environment)
# --------------------
#   JAVA_HOME              a JDK with CRaC
#   CLOJURE_ALIASES        alias string for `clojure -X`, e.g. dev:ci:test:ee:ee-dev
#   TEST_COPIES            how many copies to run (default 2)
#   TEST_HEAP_PER_COPY     -Xmx of each copy (default 2560m). The heap size cannot change after the image is made.
#   TEST_LIMIT_SECONDS     stop the tests when the script has run this long (default 2040). Keep it below the job's
#                          timeout. Only the limits below apply before the tests start.
#   LOAD_LIMIT_SECONDS, CHECKPOINT_LIMIT_SECONDS, RESTORE_LIMIT_SECONDS
#                          limits on each step before the tests
#
# OUTPUTS
# -------
#   target/junit/copy-N       test reports of copy N, with a summary file if it ran all its tests
#   logs/test-log-copy-N.json log of copy N. logs/test-log.json is the log from before the image was made.
#   incomplete=true           in GITHUB_OUTPUT, if not every copy ran all its tests
#
# Exits nonzero if a test failed, if the image could not be made or restored, or if a copy did not finish.
#
# In CI, start this with `exec`: a cancelled job signals only the step's first process. An image holds the memory of a
# process, secrets included, so it must not outlive this script, nor be anywhere that CI uploads or caches.

set -uo pipefail

# shellcheck source=.github/scripts/crac-cleanup.sh
source "$(dirname "${BASH_SOURCE[0]}")/crac-cleanup.sh"

: "${JAVA_HOME:?JAVA_HOME is required}"
: "${CLOJURE_ALIASES:?CLOJURE_ALIASES is required}"
TEST_ARGS=("$@")
TEST_COPIES="${TEST_COPIES:-2}"
TEST_HEAP_PER_COPY="${TEST_HEAP_PER_COPY:-2560m}"
TEST_LIMIT_SECONDS="${TEST_LIMIT_SECONDS:-2040}"
LOAD_LIMIT_SECONDS="${LOAD_LIMIT_SECONDS:-900}"
CHECKPOINT_LIMIT_SECONDS="${CHECKPOINT_LIMIT_SECONDS:-180}"
RESTORE_LIMIT_SECONDS="${RESTORE_LIMIT_SECONDS:-120}"
# the exit code of -XX:+ExitOnOutOfMemoryError
JAVA_OUT_OF_MEMORY=3

WORKSPACE="$PWD"
WORK=""
FAILED=0
COMPLETE=0
IMAGE_LEFT=0
MEASUREMENTS=()
# name -> process ID, which is also the ID of its process group
declare -A PIDS=() READERS=() PEAK_MB=()
# copy number -> when it was seen to run
declare -A RUNNING_SINCE=()
PEAK_TOTAL_MB=0
LEAST_AVAILABLE_MB=""
LAST_SAMPLE=0

# Milliseconds since the machine started. Unlike the wall clock, which runners correct, this never jumps.
now_ms() {
  local uptime
  read -r uptime _ < /proc/uptime
  echo $((10#${uptime/./} * 10))
}
seconds() { printf '%d.%01d s' $(($1 / 1000)) $(($1 % 1000 / 100)); }

say() { echo "[job] $1"; }

error() {
  echo "::error::$1"
  FAILED=1
}

# shellcheck disable=SC2329  # invoked by the EXIT trap below, which shellcheck can't see.
finish() {
  local status=$? name number
  begin_cleanup
  [ "$FAILED" = 0 ] || [ "$status" != 0 ] || status=1
  kill_groups "${PIDS[@]}"
  for name in "${!READERS[@]}"; do kill -KILL "${READERS[$name]}" 2>/dev/null; done
  # Incomplete, so that the job fails even if every failed test is quarantined.
  if [ -n "$WORK" ] && ! delete_image_directory "$WORK"; then
    IMAGE_LEFT=1
  fi
  for ((number = 1; number <= TEST_COPIES; number++)); do
    mv "$WORKSPACE/logs/copy-$number/test-log.json" "$WORKSPACE/logs/test-log-copy-$number.json" 2>/dev/null
    rmdir "$WORKSPACE/logs/copy-$number" 2>/dev/null
  done
  if [ "$COMPLETE" != 1 ] || [ "$IMAGE_LEFT" = 1 ]; then
    [ "$COMPLETE" = 1 ] || echo "::error::The tests stopped before the end. Re-run this job to run all of them again."
    echo "incomplete=true" >> "${GITHUB_OUTPUT:-/dev/null}"
    [ "$status" != 0 ] || status=1
  fi
  if [ "${#MEASUREMENTS[@]}" -gt 0 ]; then
    { printf '### Measurements of %s copies, -Xmx%s each\n\n' "$TEST_COPIES" "$TEST_HEAP_PER_COPY"
      printf -- '- %s\n' "${MEASUREMENTS[@]}"
      printf '\nMemory is sampled every 5 seconds, so a short peak can be missed. The peaks leave out other JVMs that tests start.\n'; } | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
  fi
  exit "$status"
}
on_end finish

[[ "$TEST_COPIES" =~ ^[1-9][0-9]*$ ]] || { error "TEST_COPIES must be a positive integer, got '$TEST_COPIES'"; exit 1; }

# mktemp makes the directory private.
WORK="$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/crac.XXXXXX")" || { error "No directory for the image"; exit 1; }
IMAGE="$WORK/image"

# start NAME COMMAND...: run it in the background, in a process group of its own, with its name before each line.
start() {
  local name="$1"
  shift
  mkfifo "$WORK/$name.out"
  sed -u "s/^/[$name] /" < "$WORK/$name.out" &
  READERS[$name]=$!
  setsid "$@" < /dev/null > "$WORK/$name.out" 2>&1 &
  PIDS[$name]=$!
}

running() { kill -0 "${PIDS[$1]}" 2>/dev/null; }

# Set EXIT_CODE to that of a process that has exited, once its output is printed.
# Children that it left behind may hold its output open, so end those too.
collect() {
  wait "${PIDS[$1]}"
  EXIT_CODE=$?
  kill_groups "${PIDS[$1]}"
  for _ in {1..50}; do kill -0 "${READERS[$1]}" 2>/dev/null || break; sleep 0.1; done
}

# Every 5 seconds, keep the highest real memory of each process, where memory in common is divided among its users.
sample_memory() {
  local name mb total=0 available
  ((SECONDS - LAST_SAMPLE >= 5)) || return 0
  LAST_SAMPLE=$SECONDS
  for name in "${!PIDS[@]}"; do
    mb="$(awk '/^Pss:/ {print int($2 / 1024)}' "/proc/${PIDS[$name]}/smaps_rollup" 2>/dev/null)"
    [ -n "$mb" ] || continue
    total=$((total + mb))
    [ "$mb" -le "${PEAK_MB[$name]:-0}" ] || PEAK_MB[$name]=$mb
  done
  [ "$total" -le "$PEAK_TOTAL_MB" ] || PEAK_TOTAL_MB=$total
  available="$(awk '/^MemAvailable:/ {print int($2 / 1024)}' /proc/meminfo)"
  [ -n "$LEAST_AVAILABLE_MB" ] && [ "$available" -ge "$LEAST_AVAILABLE_MB" ] || LEAST_AVAILABLE_MB=$available
}

stop_hung() {
  error "$2"
  kill -QUIT "${PIDS[$1]}" 2>/dev/null
  sleep 3
}

why_killed() {
  echo "exit code 137, so it was killed, most likely because the machine ran out of memory"
}

show_kernel_kills() {
  sudo -n dmesg 2>/dev/null | grep -iE 'out of memory|oom-kill|killed process' | tail -5
}

### Load and checkpoint

rm -rf target/junit
rm -f logs/test-log*.json
"$JAVA_HOME/bin/java" -XX:+PrintFlagsFinal -version 2>/dev/null | grep -qE 'CRaCEngine +=' ||
  { error "The JDK at JAVA_HOME has no CRaC: $JAVA_HOME"; exit 1; }
free -m
df -h "$WORK"

started="$(now_ms)"
mkdir "$WORK/tmp"
# `-J` options land after the aliases' `:jvm-opts`, so they override the 12 GB heap of the :ci alias.
JAVA_CMD="$JAVA_HOME/bin/java" start loading \
  clojure -Sdeps '{:aliases {:crac {:extra-paths [".github/crac/src"]}}}' \
  -J-Xms512m "-J-Xmx$TEST_HEAP_PER_COPY" -J-XX:+ExitOnOutOfMemoryError \
  "-J-XX:CRaCCheckpointTo=$IMAGE" -J--add-opens -Jjava.desktop/sun.font=ALL-UNNAMED \
  "-J-Djava.io.tmpdir=$WORK/tmp" \
  "-X:$CLOJURE_ALIASES:crac" metabase-crac.tests/run "${TEST_ARGS[@]}" \
  :crac/copies "$TEST_COPIES" :crac/loaded-file "\"$WORK/loaded\""

loaded_at=""
while running loading; do
  sample_memory
  if [ ! -e "$WORK/loaded" ]; then
    if (($(now_ms) - started > LOAD_LIMIT_SECONDS * 1000)); then
      stop_hung loading "The tests were not loaded within $LOAD_LIMIT_SECONDS seconds"
      exit 1
    fi
  elif [ -z "$loaded_at" ]; then
    loaded_at="$(now_ms)"
  elif (($(now_ms) - loaded_at > CHECKPOINT_LIMIT_SECONDS * 1000)); then
    stop_hung loading "The checkpoint did not finish within $CHECKPOINT_LIMIT_SECONDS seconds"
    exit 1
  fi
  sleep 0.2
done
ended="$(now_ms)"
collect loading
if [ ! -e "$WORK/loaded" ]; then
  case "$EXIT_CODE" in
    137) error "The JVM that loads the tests was lost: $(why_killed)"; show_kernel_kills ;;
    "$JAVA_OUT_OF_MEMORY") error "The JVM that loads the tests ran out of its heap of $TEST_HEAP_PER_COPY" ;;
    *) error "Loading the tests failed, with exit code $EXIT_CODE" ;;
  esac
  exit 1
fi
if [ "$EXIT_CODE" != 137 ]; then
  error "The checkpoint failed, with exit code $EXIT_CODE. The output above names what blocked it."
  exit 1
fi
loaded_at="${loaded_at:-$ended}"
# how long the JVM had run, then the recorded time of each copy's tests
mapfile -t loaded < "$WORK/loaded"
for ((number = 1; number <= TEST_COPIES; number++)); do
  say "The tests of copy $number took ${loaded[number]:-unknown} s when recorded"
done
MEASUREMENTS+=("Start of the JVM: $(seconds $((loaded_at - loaded[0] - started)))"
  "Load: $(seconds "${loaded[0]}")"
  "Suspend and checkpoint: $(seconds $((ended - loaded_at)))"
  "Image: $(du -sm "$IMAGE" 2>/dev/null | cut -f1) MB. Free disk beside it: $(df -m --output=avail "$WORK" | tail -1 | tr -d ' ') MB"
  "Peak memory while loading: ${PEAK_MB[loading]:-unknown} MB. Least memory available: ${LEAST_AVAILABLE_MB:-unknown} MB")
unset 'PIDS[loading]'
PEAK_TOTAL_MB=0
LEAST_AVAILABLE_MB=""

### Restore

restored="$(now_ms)"
for ((number = 1; number <= TEST_COPIES; number++)); do
  mkdir "$WORK/tmp-$number"
  METABASE_CRAC_COPY="{:number $number
                       :log-dir \"$WORKSPACE/logs/copy-$number\"
                       :junit-dir \"$WORKSPACE/target/junit/copy-$number\"
                       :running-file \"$WORK/running-$number\"}" \
    start "copy-$number" "$JAVA_HOME/bin/java" "-Djava.io.tmpdir=$WORK/tmp-$number" "-XX:CRaCRestoreFrom=$IMAGE"
done

all_running() {
  local number
  for ((number = 1; number <= TEST_COPIES; number++)); do
    [ -n "${RUNNING_SINCE[$number]:-}" ] || [ ! -e "$WORK/running-$number" ] || RUNNING_SINCE[$number]="$(now_ms)"
  done
  [ "${#RUNNING_SINCE[@]}" = "$TEST_COPIES" ]
}

until all_running; do
  sample_memory
  for ((number = 1; number <= TEST_COPIES; number++)); do
    [ ! -e "$WORK/running-$number" ] || continue
    if ! running "copy-$number"; then
      collect "copy-$number"
      # it may have run all its tests since the check above
      [ ! -e "$WORK/running-$number" ] || continue
      if [ "$EXIT_CODE" = 137 ]; then
        error "Copy $number was not restored: $(why_killed)"
        show_kernel_kills
      elif [ "$EXIT_CODE" = "$JAVA_OUT_OF_MEMORY" ]; then
        error "Copy $number was not restored: it ran out of its heap of $TEST_HEAP_PER_COPY"
      else
        error "Copy $number was not restored: exit code $EXIT_CODE"
      fi
      exit 1
    elif (($(now_ms) - restored > RESTORE_LIMIT_SECONDS * 1000)); then
      stop_hung "copy-$number" "Copy $number was not restored within $RESTORE_LIMIT_SECONDS seconds"
      exit 1
    fi
  done
  sleep 0.1
done
rm -rf "$IMAGE" || { error "The image was not deleted"; exit 1; }
say "All copies are running, and the image is deleted"
for ((number = 1; number <= TEST_COPIES; number++)); do
  MEASUREMENTS+=("Copy $number was restored after $(seconds $((RUNNING_SINCE[$number] - restored)))")
done

### Run the tests

finished_copies=0
declare -A DONE=()
while [ "$finished_copies" -lt "$TEST_COPIES" ]; do
  sample_memory
  for ((number = 1; number <= TEST_COPIES; number++)); do
    name="copy-$number"
    [ -z "${DONE[$name]:-}" ] || continue
    if ! running "$name"; then
      took="$(seconds $(($(now_ms) - RUNNING_SINCE[$number])))"
      collect "$name"
      DONE[$name]=1
      finished_copies=$((finished_copies + 1))
      say "Copy $number exited with code $EXIT_CODE after $took of tests"
      MEASUREMENTS+=("Copy $number ran its tests in $took. They took ${loaded[number]:-unknown} s when recorded. Peak memory: ${PEAK_MB[$name]:-unknown} MB")
      if [ -e "target/junit/$name/mb_hawk_summary.json" ]; then
        [ "$EXIT_CODE" = 0 ] || error "Tests failed in copy $number"
      else
        case "$EXIT_CODE" in
          137) error "Copy $number was lost before its tests finished: $(why_killed)"; show_kernel_kills ;;
          "$JAVA_OUT_OF_MEMORY") error "Copy $number ran out of its heap of $TEST_HEAP_PER_COPY before its tests finished" ;;
          *) error "Copy $number exited with code $EXIT_CODE before its tests finished" ;;
        esac
      fi
    elif (($(now_ms) - started > TEST_LIMIT_SECONDS * 1000)); then
      for name in "${!PIDS[@]}"; do running "$name" && kill -QUIT "${PIDS[$name]}"; done
      stop_hung "copy-$number" "The tests did not finish within $TEST_LIMIT_SECONDS seconds"
      exit 1
    fi
  done
  sleep 0.5
done

MEASUREMENTS+=("Peak memory of all copies together: $PEAK_TOTAL_MB MB. Least memory available while they ran: $LEAST_AVAILABLE_MB MB"
  "Total: $(seconds $(($(now_ms) - started)))")
[ "$(find target/junit -name mb_hawk_summary.json | wc -l)" -lt "$TEST_COPIES" ] || COMPLETE=1
exit "$FAILED"
