#!/usr/bin/env bash
# Makes an image of Metabase with the JDK at JAVA_HOME, which must have CRaC, and restores copies of it.
# Also runs the tests of suspend and resume, for which ordinary jobs have too little time and memory.
# Prints the measurements, also to the job summary in CI. Fails if a test fails, if there are no measurements, or if the
# image was not deleted. In CI, start it with `exec`: a cancelled job signals only the step's first process.
set -euo pipefail

export CRAC_JAVA_HOME="${JAVA_HOME:?}"
# Every test below runs only with this. The measurements show that it had its effect.
export PROCESS_TESTS=true

# Images hold the memory of a process, secrets included. mktemp makes the directory private.
work="$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/crac.XXXXXX")"
export CRAC_MEASUREMENTS_FILE="$work/measurements.md"

limit="${CRAC_TESTS_LIMIT:-25m}"
tests=""
finish() {
  status=$?
  # Nothing below may keep the image from being deleted: not an error, and not a second signal.
  set +e
  trap - EXIT
  trap '' INT TERM
  # `timeout` leads a process group that every JVM is in. Restored copies have no command line to find them by.
  [[ -z "$tests" ]] || kill -KILL -- "-$tests" 2>/dev/null
  # Postgres has a group of its own, and runs from the directory.
  pkill -KILL -f -- "$work"
  measurements="$(cat "$CRAC_MEASUREMENTS_FILE" 2>/dev/null)"
  # A killed JVM may still be writing.
  for _ in 1 2 3 4 5; do rm -rf "$work" && break; sleep 1; done
  if [[ -e "$work" ]]; then
    echo "::error::The image was not deleted"
    [[ $status != 0 ]] || status=1
  fi
  if [[ $status == 124 || $status == 137 ]]; then
    echo "::error::The CRaC tests did not finish in $limit, or were killed"
  fi
  if [[ -n "$measurements" ]]; then
    printf '### CRaC measurements\n\n%s\n' "$measurements" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
  elif [[ $status == 0 ]]; then
    echo "::error::The CRaC tests did not run"
    status=1
  fi
  exit "$status"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

"$JAVA_HOME/bin/java" -version
"$JAVA_HOME/bin/java" -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E 'CRaCEngine +=.* warp '
nproc
free -m
df -h "$work"

# Not the :ci alias, whose 12 GB heap would leave no memory for the copies.
HAWK_MODE=cli/ci timeout --kill-after=30s "$limit" \
  clojure -J-Xmx2g "-J-Djava.io.tmpdir=$work" -X:dev:test:ee:ee-dev \
  :only '[metabase.core.crac-test metabase.core.suspend-test]' &
tests=$!
# Bash runs a trap for a signal at once during `wait`, but not while a command runs in the foreground.
wait "$tests"
