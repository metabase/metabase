#!/usr/bin/env bash

set -euo pipefail

cd "$(dirname "$0")/../.."
test_dir=$(mktemp -d "$PWD/.openapi-probe-test.XXXXXX")
trap 'rm -rf -- "$test_dir"' EXIT
export TMPDIR="$test_dir" CALLS="$test_dir/calls"

bun() {
  [[ $# == 12 && "$1 $2 $3 $4" == 'run test-unit-jest-keep-cljs --silent --json' ]] || return 99
  [[ $5 == --outputFile=* && $6 == --cacheDirectory=* && $8 == --runTestsByPath ]] || return 99
  local report=${5#*=} cache=${6#*=} mode=$7 call suite separator=
  shift 8
  [[ $1 == frontend/build/openapi/contracts.unit.spec.ts &&
    $2 == frontend/src/metabase-lib/metric/core.unit.spec.ts &&
    $3 == frontend/src/metabase/metrics-viewer/components/DimensionPickerSidebar/DimensionPickerSidebar.unit.spec.tsx &&
    $4 == frontend/src/metabase/visualizer/visualizations/cartesian.unit.spec.ts ]] || return 99
  [[ ! -e $report && -d $cache && -z $(ls -A "$cache") ]] || return 99
  printf '%s %s\n' "$mode" "$cache" >> "$CALLS"
  call=$(awk 'END { print NR }' "$CALLS")
  : > "$cache/used"

  local status=0 success=true message='' suite_status assertions
  local bus='A jest worker process (pid=123) was terminated by another process: signal=SIGBUS, exitCode=null.'
  case $call in
    1|3) status=1 success=false ;;
    4) # Without JSON, attribute only the worker error in the contracts failure block.
      printf 'FAIL build-tooling %s\n  ● Test suite failed to run\n\n    %s\n' "$1" "$bus" >&2
      printf 'private-raw-log\n' >&2
      return 1 ;;
    5) # A process-level SIGBUS alone does not identify a suite.
      printf 'Bus error (core dumped)\n' >&2
      return 135 ;;
    6) set -- "$1" "$2" "$3" "$2" ;;
    46) success=false ;;
  esac
  {
    printf '{"success":%s,"testResults":[' "$success"
    for suite; do
      if (( call == 2 )) && [[ $suite == "$4" ]]; then
        continue
      fi
      message=''
      if { (( call == 1 )) && [[ $suite == "$1" ]]; } || { (( call == 3 )) && [[ $suite == "$2" ]]; }; then
        message=$bus
      fi
      if [[ -n $message ]]; then
        printf '%s{"name":"%s/%s","status":"failed","message":"%s"}' "$separator" "$PWD" "$suite" "$message"
      else
        suite_status=passed assertions='[]'
        case "$call:$suite" in
          "21:$4"|"41:$1"|"42:$2"|"44:$4"|"45:$4"|"46:$4")
            suite_status=focused
            assertions='[{"status":"passed"},{"status":"pending"}]'
            ;;
          "43:$4") suite_status=skipped ;;
        esac
        case "$call:$suite" in
          "44:$4") assertions='[{"status":"pending"}]' ;;
          "45:$4") assertions='[{"status":"passed"},{"status":"failed"}]' ;;
        esac
        printf '%s{"name":"%s/%s","status":"%s","assertionResults":%s}' \
          "$separator" "$PWD" "$suite" "$suite_status" "$assertions"
      fi
      separator=,
    done
    printf ']}\n'
  } > "$report"
  return "$status"
}
export -f bun

for shard in 1 2 3; do
  status=0
  bash .github/scripts/openapi-jest-probe.sh "$shard" > "$test_dir/shard-$shard" 2>&1 || status=$?
  expected=0
  if (( shard != 2 )); then expected=1; fi
  if (( status != expected )); then
    printf 'Shard %s: expected exit %s, got %s\n' "$shard" "$expected" "$status" >&2
    grep '^mode=.* other_failure=yes' "$test_dir/shard-$shard" >&2 || true
    exit 1
  fi
done

checks=(
  'mode=parallel pair=1 exit=1 contracts=failed contracts_sigbus=yes selection=exact other_failure=no suite_statuses=failed,passed,passed,passed'
  'mode=serial pair=1 exit=0 contracts=passed contracts_sigbus=no selection=missing other_failure=no suite_statuses=passed,passed,passed,missing'
  'mode=serial pair=2 exit=1 contracts=passed contracts_sigbus=no selection=exact other_failure=yes suite_statuses=passed,failed,passed,passed'
  'mode=parallel pair=2 exit=1 contracts=failed contracts_sigbus=yes selection=unverified other_failure=no suite_statuses=unverified'
  'mode=parallel pair=3 exit=135 contracts=unknown contracts_sigbus=no selection=unverified other_failure=yes suite_statuses=unverified'
  'mode=serial pair=3 exit=0 contracts=passed contracts_sigbus=no selection=missing other_failure=yes suite_statuses=passed,passed,passed,missing'
)
line=0
exec 3< "$CALLS"
for shard in 1 2 3; do
  awk '/^mode=/' "$test_dir/shard-$shard" > "$test_dir/statuses"
  [[ $(wc -l < "$test_dir/statuses" | xargs) == 20 ]]
  while read -r actual; do
    pair=$((line / 2 + 1))
    mode=parallel flag=--maxWorkers=4
    if (( line % 2 == pair % 2 )); then mode=serial flag=--runInBand; fi
    expected="mode=$mode pair=$pair exit=0 contracts=passed contracts_sigbus=no selection=exact other_failure=no"
    suite_statuses=passed,passed,passed,passed
    case $((line + 1)) in
      21|44|45|46) suite_statuses=passed,passed,passed,focused ;;
      41)
        expected=${expected/contracts=passed/contracts=unknown}
        suite_statuses=focused,passed,passed,passed
        ;;
      42) suite_statuses=passed,focused,passed,passed ;;
      43) suite_statuses=passed,passed,passed,skipped ;;
    esac
    if (( line >= 40 && line <= 45 )); then
      expected=${expected/other_failure=no/other_failure=yes}
    fi
    expected+=" suite_statuses=$suite_statuses"
    if (( line < ${#checks[@]} )); then expected=${checks[line]}; fi
    if [[ $actual != "$expected" ]]; then
      printf 'Expected: %s\nActual:   %s\n' "$expected" "$actual" >&2
      exit 1
    fi
    read -r actual_flag cache <&3
    [[ $actual_flag == "$flag" && ! -e $cache ]]
    line=$((line + 1))
  done < "$test_dir/statuses"
done
[[ $line == 60 && $(wc -l < "$CALLS" | xargs) == 60 ]]
[[ $(awk '{ print $2 }' "$CALLS" | sort -u | wc -l | xargs) == 60 ]]
grep -qx 'Linux Jest failure diagnostics' "$test_dir/shard-1"
if grep -q 'private-raw-log' "$test_dir/shard-1"; then exit 1; fi
printf 'OpenAPI Jest probe smoke passed (30 pairs)\n'
