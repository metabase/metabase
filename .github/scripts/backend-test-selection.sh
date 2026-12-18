#!/usr/bin/env bash
set -euo pipefail

case "$1" in
  produce)
    # Leave time for the optional upload and for the job to finish within 15 minutes.
    if [ "$(( $(date +%s) - BACKEND_SELECTION_STARTED ))" -gt 660 ]; then
      echo 'Backend test selection fallback: insufficient build time'
      exit 0
    fi
    [[ "$BACKEND_SELECTION_BASE" =~ ^[0-9a-f]{40}$ && "$GITHUB_SHA" =~ ^[0-9a-f]{40}$ ]]
    [[ "$GITHUB_RUN_ID" =~ ^[1-9][0-9]*$ && "$GITHUB_RUN_ATTEMPT" == 1 ]]
    [[ "$GITHUB_REPOSITORY" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]]
    [[ "$(git rev-parse HEAD)" == "$GITHUB_SHA" ]]
    if ! git cat-file -e "$BACKEND_SELECTION_BASE^{tree}" 2>/dev/null; then
      git fetch --no-tags --depth=1 origin "$BACKEND_SELECTION_BASE"
    fi
    directory=$(mktemp -d "$RUNNER_TEMP/backend-selection.XXXXXX")
    file="$directory/plan.edn"
    clojure -X:dev:ci:test:ee:ee-dev dev.backend-test-selection/write-plan! \
      :file "\"$file\"" :base "\"$BACKEND_SELECTION_BASE\"" :tested "\"$GITHUB_SHA\"" \
      :repository "\"$GITHUB_REPOSITORY\"" :run-id "\"$GITHUB_RUN_ID\"" :attempt 1
    if [ -s "$file" ]; then
      digest=$(sha256sum "$file")
      printf 'file=%s\ndigest=%s\n' "$file" "${digest%% *}" >> "$GITHUB_OUTPUT"
    fi
    ;;
  prepare)
    if [[ ! "$BACKEND_SELECTION_ID" =~ ^[1-9][0-9]*$ || ! "$BACKEND_SELECTION_DIGEST" =~ ^[0-9a-f]{64}$ ]]; then
      echo 'Backend test selection fallback: missing or invalid artifact metadata'
      exit 0
    fi
    directory=$(mktemp -d "$RUNNER_TEMP/backend-selection.XXXXXX")
    printf 'directory=%s\n' "$directory" >> "$GITHUB_OUTPUT"
    ;;
  check)
    jq --exit-status --slurp --slurpfile decision "$BACKEND_SELECTION_DIR/decision.json" '
      def nonnegative_integer: type == "number" and isfinite and . >= 0 and . == floor;
      length == 1 and ($decision | length) == 1 and (
        $decision[0] as $d | .[0]
        | ($d | (.original | nonnegative_integer) and .original > 0
                and (.selected | nonnegative_integer) and .selected <= .original
                and (.reason | type) == "string" and ((.selected == 0) == (.reason == "verified-empty")))
        # Hawk writes the summary after completion. Fixtures can skip discovered vars.
        and (.test | nonnegative_integer) and .test <= $d.selected
        and (.pass | nonnegative_integer) and .fail == 0 and .error == 0
        and (if $d.selected == 0 then .pass == 0 else true end)
      )
    ' target/junit/mb_hawk_summary.json >/dev/null || {
      echo '::error::Backend test selection completion evidence is missing or inconsistent.'
      exit 1
    }
    ;;
  *) exit 2 ;;
esac
