#!/usr/bin/env bash

set -euo pipefail

cd "$(dirname "$0")/../.."
shard=${1:-}
if [[ ! $shard =~ ^[1-3]$ ]]; then
  printf 'Pass a shard number from 1 to 3.\n' >&2
  exit 2
fi

suites=(
  frontend/build/openapi/contracts.unit.spec.ts
  frontend/src/metabase-lib/metric/core.unit.spec.ts
  frontend/src/metabase/metrics-viewer/components/DimensionPickerSidebar/DimensionPickerSidebar.unit.spec.tsx
  frontend/src/metabase/visualizer/visualizations/cartesian.unit.spec.ts
)

work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/openapi-jest-probe.XXXXXX")
trap 'rm -rf -- "$work"' EXIT

classify() {
  node - "$@" "${suites[@]}" <<'NODE'
const fs = require('node:fs');
const path = require('node:path');
const { stripVTControlCharacters } = require('node:util');
const [trial, mode, pair, exit, ...suites] = process.argv.slice(2);
const expected = suites.map(file => path.resolve(file));
let report;
try {
  const parsed = JSON.parse(fs.readFileSync(path.join(trial, 'results.json'), 'utf8'));
  if (Array.isArray(parsed?.testResults) && parsed.testResults.every(result => typeof result?.name === 'string')) {
    report = parsed;
  }
} catch {
  // Jest may exit before it writes a report.
}
const results = report?.testResults;
const names = results?.map(result => path.resolve(result.name));
const missing = names && expected.some(name => !names.includes(name));
const unexpected = names && (names.some(name => !expected.includes(name)) || new Set(names).size !== names.length);
const selection = !names ? 'unverified' : missing ? 'missing' : unexpected ? 'unexpected' : 'exact';
const contractsIndex = names?.indexOf(expected[0]) ?? -1;
const contractsResult = results?.[contractsIndex];
const workerSigbus = /A jest worker process \(pid=\d+\) was terminated by another process: signal=SIGBUS,/;
let sigbus = contractsResult?.status === 'failed' && workerSigbus.test(stripVTControlCharacters(contractsResult.message ?? ''));
let contracts = ['passed', 'failed'].includes(contractsResult?.status)
  ? contractsResult.status : names && contractsIndex < 0 ? 'missing' : 'unknown';
if (contractsIndex < 0) {
  // A process exit or a journal record alone does not identify the failed suite.
  const log = stripVTControlCharacters(fs.readFileSync(path.join(trial, 'jest.log'), 'utf8'));
  const failure = /^FAIL (?:build-tooling )?(\S+)[^\S\n]*\n[ \t]*● Test suite failed to run[ \t]*\n\s*([^\n]+)/gm;
  for (const [, file, message] of log.matchAll(failure)) {
    if (path.resolve(file) === expected[0] && workerSigbus.test(message)) {
      sigbus = true;
      contracts = 'failed';
      break;
    }
  }
}
function suitePassed(result, index) {
  if (result.status === 'passed') return true;
  // Jest reports Cartesian's passing suite as focused because it has a skipped test.
  return names[index] === expected[3] && result.status === 'focused' &&
    Array.isArray(result.assertionResults) &&
    result.assertionResults.some(assertion => assertion?.status === 'passed') &&
    !result.assertionResults.some(assertion => assertion?.status === 'failed');
}
const otherFailure = unexpected || results?.some((result, index) =>
  !suitePassed(result, index) && !(index === contractsIndex && sigbus)) ||
  (!sigbus && (exit !== '0' || report?.success !== true));
// Report only allowlisted statuses, in the fixed suite order above.
const suiteStatuses = names ? expected.map(name => {
  const index = names.indexOf(name);
  if (index < 0) return 'missing';
  const { status } = results[index];
  return ['passed', 'failed', 'focused', 'skipped'].includes(status) ? status : 'unknown';
}).join(',') : 'unverified';
console.log(`mode=${mode} pair=${pair} exit=${exit} contracts=${contracts} contracts_sigbus=${sigbus ? 'yes' : 'no'} selection=${selection} other_failure=${otherFailure ? 'yes' : 'no'} suite_statuses=${suiteStatuses}`);
process.exitCode = exit === '0' && selection === 'exact' && report.success === true && !sigbus && !otherFailure ? 0 : 1;
NODE
}

run_trial() {
  local pair=$1 mode=$2 flag=$3 trial="$work/$1-$2" status=0
  mkdir -p "$trial/cache"
  # Keep raw Jest output separate from the wrapper's bounded diagnostics.
  JEST_JUNIT_OUTPUT_DIR="$trial" bash .github/scripts/run-jest-with-diagnostics.sh \
    bash -c 'log=$1; shift; "$@" > "$log" 2>&1' _ "$trial/jest.log" \
    bun run test-unit-jest-keep-cljs --silent --json "--outputFile=$trial/results.json" \
    "--cacheDirectory=$trial/cache" "$flag" --runTestsByPath "${suites[@]}" 2>/dev/null || status=$?
  classify "$trial" "$mode" "$pair" "$status" || failed=1
  rm -rf -- "$trial"
}

failed=0
for ((pair = (shard - 1) * 10 + 1; pair <= shard * 10; pair++)); do
  if (( pair % 2 )); then
    run_trial "$pair" parallel --maxWorkers=4
    run_trial "$pair" serial --runInBand
  else
    run_trial "$pair" serial --runInBand
    run_trial "$pair" parallel --maxWorkers=4
  fi
done
exit "$failed"
