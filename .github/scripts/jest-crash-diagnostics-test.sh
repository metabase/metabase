#!/usr/bin/env bash

set -euo pipefail

cd "$(dirname "$0")/../.."
test_dir=$(mktemp -d "$PWD/.jest-crash-test.XXXXXX")
trap 'rm -rf -- "$test_dir"' EXIT
export UNIT_TEST_RESULTS_FILE="$test_dir/results.json"
export JEST_JUNIT_OUTPUT_DIR="$test_dir"
export JEST_JUNIT_OUTPUT_NAME=results.xml

# CI puts Bun on PATH. A local checkout can use the version pinned by mise.
bun_cmd=(bun)
if ! command -v bun >/dev/null; then
  bun_cmd=(mise -C "$PWD" exec -- bun)
fi

# Keep the Actions expressions literal until the test substitutes the shard.
# shellcheck disable=SC2016
run_step=$("${bun_cmd[@]}" -e '
  const workflow = Bun.YAML.parse(await Bun.file(process.argv[1]).text());
  const { run } = workflow.jobs["fe-tests-unit-jest"].steps.find(({ id }) => id === "fe-tests");
  console.log(run.replaceAll("${{ matrix.shard }}", "1").replaceAll("${{ env.SHARDS }}", "3"));
' .github/workflows/frontend.yml)

bun() {
  [[ "$*" == "run test-unit-jest --silent --shard=1/3 --json --outputFile=$UNIT_TEST_RESULTS_FILE" ]] || return 99
  [[ ! -e "$UNIT_TEST_RESULTS_FILE" && ! -e "$JEST_JUNIT_OUTPUT_DIR/$JEST_JUNIT_OUTPUT_NAME" ]] || return 99
  printf 'jest stdout\n'
  printf 'jest stderr\n' >&2
  printf 'JSON report\n' > "$UNIT_TEST_RESULTS_FILE"
  printf 'JUnit report\n' > "$JEST_JUNIT_OUTPUT_DIR/$JEST_JUNIT_OUTPUT_NAME"
  return "$JEST_STATUS"
}

cat() {
  [[ "$MISSING_DIAGNOSTICS" == 0 ]] || { printf 'private read error\n' >&2; return 1; }
  case "$1" in
    /proc/self/cgroup) printf '0::/runner.slice/jest.scope\n' ;;
    /sys/fs/cgroup/runner.slice/jest.scope/memory.events) printf 'oom 2\noom_kill 0\nprivate_key 42\nhigh private-value\n' ;;
    /sys/fs/cgroup/runner.slice/jest.scope/memory.peak) printf '1024\n' ;;
    /sys/fs/cgroup/runner.slice/jest.scope/memory.max) printf 'max\n' ;;
    *) return 1 ;;
  esac
}

timeout() { shift; "$@"; }

df() {
  [[ "$MISSING_DIAGNOSTICS" == 0 ]] || { printf 'private df error\n' >&2; return 1; }
  printf 'Filesystem 1024-blocks Used Available Capacity Mounted on\n'
  case "${*: -1}" in
    .) printf 'private-device 100 25 75 25%% /private-path\n' ;;
    /dev/shm) printf 'private-device 50 10 40 20%% /private-path\n' ;;
    *) return 1 ;;
  esac
}

journalctl() {
  [[ "$MISSING_DIAGNOSTICS" == 0 ]] || { printf 'private journal error\n' >&2; return 1; }
  [[ " $* " == *' --output-fields=COREDUMP_SIGNAL '* && " $* " == *' COREDUMP_SIGNAL=7 '* ]] || return 99
  [[ " $* " =~ --since=@[0-9]+\  ]] || return 99
  printf '7\nprivate journal text\n7\n'
}

export -f bun cat df timeout journalctl

check_step() {
  local expected_status=$1 missing_sources=$2 expected_output=$3 status=0 output
  printf 'stale JSON\n' > "$UNIT_TEST_RESULTS_FILE"
  printf 'stale JUnit\n' > "$JEST_JUNIT_OUTPUT_DIR/$JEST_JUNIT_OUTPUT_NAME"
  output=$(JEST_STATUS=$expected_status MISSING_DIAGNOSTICS=$missing_sources bash -e -c "$run_step" 2>&1) || status=$?
  if [[ "$status" != "$expected_status" ]]; then
    printf 'Expected Jest exit %s, got %s\n' "$expected_status" "$status" >&2
    return 1
  fi
  if [[ "$output" != "$expected_output" ]]; then
    printf 'Unexpected output for Jest exit %s (diagnostics unavailable: %s)\n' "$expected_status" "$missing_sources" >&2
    return 1
  fi
  [[ $(<"$UNIT_TEST_RESULTS_FILE") == 'JSON report' ]]
  [[ $(<"$JEST_JUNIT_OUTPUT_DIR/$JEST_JUNIT_OUTPUT_NAME") == 'JUnit report' ]]
}

jest_output=$'jest stdout\njest stderr'
check_step 17 0 "$jest_output
Linux Jest failure diagnostics
memory.events oom 2
memory.events oom_kill 0
memory.peak bytes=1024
memory.max bytes=max
workspace KiB total=100 used=25 available=75
/dev/shm KiB total=50 used=10 available=40
systemd SIGBUS records since Jest launch (up to 10 visible): 2"
check_step 0 0 "$jest_output"
check_step 17 1 "$jest_output
Linux Jest failure diagnostics
cgroup v2 memory: unavailable
workspace: unavailable
/dev/shm: unavailable
systemd SIGBUS records: unavailable"
printf 'Jest crash diagnostics tests passed\n'
