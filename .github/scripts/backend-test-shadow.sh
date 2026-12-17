#!/usr/bin/env bash
set -euo pipefail

now_ms() {
  if date +%s%3N 2>/dev/null | grep -Eq '^[0-9]{13,}$'; then
    date +%s%3N
  else
    echo "$(( $(date +%s) * 1000 ))"
  fi
}

run_timeout() {
  if command -v timeout >/dev/null 2>&1; then
    timeout "$@"
  else
    while [[ "${1:-}" == --* ]]; do
      shift
    done
    shift
    "$@"
  fi
}

parse_iso_epoch() {
  local iso="$1"
  if date -u -d "$iso" +%s 2>/dev/null; then
    return 0
  fi
  if command -v python3 >/dev/null 2>&1; then
    python3 -c 'import sys, datetime; print(int(datetime.datetime.fromisoformat(sys.argv[1].replace("Z", "+00:00")).timestamp()))' "$iso" 2>/dev/null
    return $?
  fi
  return 1
}

write_output() {
  local key="$1"
  local value="$2"
  if [ -n "${GITHUB_OUTPUT:-}" ]; then
    printf '%s=%s\n' "$key" "$value" >> "$GITHUB_OUTPUT"
  fi
}

emit_prefilter() {
  local started_ms="$1"
  local needs_clojure="$2"
  local status="$3"
  local error_reason="$4"
  local rejected_sample="$5"
  local changed_count="$6"
  local fetch_ms="$7"
  local diff_ms="$8"
  local done_ms
  done_ms=$(now_ms)
  write_output "started_ms" "$started_ms"
  write_output "needs_clojure" "$needs_clojure"
  write_output "status" "$status"
  write_output "error_reason" "$error_reason"
  write_output "rejected_sample" "$rejected_sample"
  write_output "changed_count" "$changed_count"
  write_output "fetch_ms" "$fetch_ms"
  write_output "diff_ms" "$diff_ms"
  write_output "done_ms" "$done_ms"
  jq -cn \
    --arg status "$status" \
    --argjson needs_clojure "$needs_clojure" \
    --arg error_reason "$error_reason" \
    --arg rejected_sample "$rejected_sample" \
    --argjson changed_count "$changed_count" \
    --argjson fetch_ms "$fetch_ms" \
    --argjson diff_ms "$diff_ms" \
    '{event:"backend-shadow-prefilter",status:$status,needs_clojure:$needs_clojure,changed_count:$changed_count,fetch_ms:$fetch_ms,diff_ms:$diff_ms}
     + (if $error_reason != "" then {error_reason:$error_reason} else {} end)
     + (if $rejected_sample != "" then {rejected_sample:$rejected_sample} else {} end)'
}

case "${1:-}" in
  prefilter)
    t_start=$(now_ms)
    fetch_ms=0
    base="${BACKEND_SHADOW_BASE:-}"
    tested="${GITHUB_SHA:-}"
    repo="${GITHUB_REPOSITORY:-}"
    run_id="${GITHUB_RUN_ID:-}"
    attempt="${GITHUB_RUN_ATTEMPT:-}"

    if [[ ! "$base" =~ ^[0-9a-f]{40}$ || ! "$tested" =~ ^[0-9a-f]{40}$ || "$base" == "$tested" ]]; then
      emit_prefilter "$t_start" "false" "error" "Missing or invalid shadow base/tested SHAs" "" 0 0 0
      exit 0
    fi
    if [[ ! "$run_id" =~ ^[1-9][0-9]*$ || "$attempt" != "1" || ! "$repo" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]]; then
      emit_prefilter "$t_start" "false" "error" "Missing or invalid shadow run identity" "" 0 0 0
      exit 0
    fi
    head_sha=$(git rev-parse HEAD 2>/dev/null || true)
    if [[ "$head_sha" != "$tested" ]]; then
      emit_prefilter "$t_start" "false" "error" "Checkout HEAD differs from GITHUB_SHA" "" 0 0 0
      exit 0
    fi

    if ! git cat-file -e "${base}^{tree}" 2>/dev/null; then
      t_fetch=$(now_ms)
      if ! run_timeout --kill-after=5s 45s git fetch --no-tags --depth=1 origin "$base" >/dev/null 2>&1; then
        fetch_ms=$(( $(now_ms) - t_fetch ))
        emit_prefilter "$t_start" "false" "transfer-error" "Failed to fetch shadow base commit" "" 0 "$fetch_ms" 0
        exit 0
      fi
      fetch_ms=$(( $(now_ms) - t_fetch ))
    fi

    t_diff=$(now_ms)
    diff_tmp=$(mktemp "${RUNNER_TEMP:-/tmp}/shadow-diff.XXXXXX")
    trap 'rm -f "$diff_tmp"' EXIT
    if ! git diff --raw -z --no-renames --no-ext-diff --no-abbrev "$base" "$tested" -- > "$diff_tmp" 2>/dev/null; then
      emit_prefilter "$t_start" "false" "error" "git diff failed" "" 0 "$fetch_ms" "$(( $(now_ms) - t_diff ))"
      exit 0
    fi
    if [ ! -s "$diff_tmp" ]; then
      emit_prefilter "$t_start" "false" "error" "Empty Git diff" "" 0 "$fetch_ms" "$(( $(now_ms) - t_diff ))"
      exit 0
    fi

    changed_count=0
    rejected_sample=""
    malformed=0
    while IFS= read -r -d '' header; do
      if ! IFS= read -r -d '' path; then
        malformed=1
        break
      fi
      if [[ ! "$header" =~ ^:[0-9]{6}\ [0-9]{6}\ [0-9a-f]{40}\ [0-9a-f]{40}\ [A-Z]$ ]]; then
        malformed=1
        break
      fi
      changed_count=$((changed_count + 1))
      if [[ -z "$rejected_sample" && ! "$path" =~ ^(test|enterprise/backend/test)/.+\.cljc?$ ]]; then
        rejected_sample="$path"
      fi
    done < "$diff_tmp"

    diff_ms=$(( $(now_ms) - t_diff ))
    if [ "$malformed" -ne 0 ] || [ "$changed_count" -eq 0 ]; then
      emit_prefilter "$t_start" "false" "error" "Malformed or empty raw Git diff" "" "$changed_count" "$fetch_ms" "$diff_ms"
      exit 0
    fi
    if [ -n "$rejected_sample" ]; then
      emit_prefilter "$t_start" "false" "fast-rejected" "" "$rejected_sample" "$changed_count" "$fetch_ms" "$diff_ms"
      exit 0
    fi
    emit_prefilter "$t_start" "true" "candidate" "" "" "$changed_count" "$fetch_ms" "$diff_ms"
    ;;

  produce)
    t_produce=$(now_ms)
    base="${BACKEND_SHADOW_BASE:-}"
    tested="${GITHUB_SHA:-}"
    repo="${GITHUB_REPOSITORY:-}"
    run_id="${GITHUB_RUN_ID:-}"
    attempt="${GITHUB_RUN_ATTEMPT:-1}"
    prefilter_status="${PREFILTER_STATUS:-error}"
    needs_clojure="${PREFILTER_NEEDS_CLOJURE:-false}"
    error_reason="${PREFILTER_ERROR_REASON:-}"
    rejected_sample="${PREFILTER_REJECTED_SAMPLE:-}"
    fetch_ms="${PREFILTER_FETCH_MS:-0}"
    diff_ms="${PREFILTER_DIFF_MS:-0}"
    prefilter_started_ms="${PREFILTER_STARTED_MS:-0}"
    prefilter_done_ms="${PREFILTER_DONE_MS:-0}"
    prepare_backend_ms=0
    if [[ "$needs_clojure" == "true" && "$prefilter_done_ms" =~ ^[1-9][0-9]*$ ]]; then
      prepare_backend_ms=$(( t_produce - prefilter_done_ms ))
      [ "$prepare_backend_ms" -lt 0 ] && prepare_backend_ms=0
    fi

    dir=$(mktemp -d "${RUNNER_TEMP:-/tmp}/backend-shadow-plan.XXXXXX")
    status="$prefilter_status"
    fallback_reason="$error_reason"
    plan_sha256=""
    affected_json="[]"
    changes_count=0
    reasons_count=0
    clojure_ms=0
    write_ms=0
    verify_ms=0

    if [[ "$needs_clojure" == "true" ]]; then
      plan_file="$dir/plan.edn"
      result_file="$dir/result.json"
      run_log="$dir/clojure.log"
      t_clj=$(now_ms)
      rc=0
      SHADOW_PLAN_FILE="$plan_file" \
      SHADOW_RESULT_FILE="$result_file" \
      SHADOW_BASE="$base" \
      SHADOW_TESTED="$tested" \
      SHADOW_REPO="$repo" \
      SHADOW_RUN_ID="$run_id" \
      run_timeout --kill-after=10s 110s clojure -M:dev:ci:test:ee:ee-dev -e '
        (require (quote [clojure.java.io :as io])
                 (quote [clojure.string :as str])
                 (quote [dev.backend-test-selection :as sel])
                 (quote [metabase.util.json :as json]))
        (import (java.nio.file Files)
                (java.security MessageDigest)
                (java.util HexFormat))
        (let [plan-file   (System/getenv "SHADOW_PLAN_FILE")
              result-file (System/getenv "SHADOW_RESULT_FILE")
              req         {:file       plan-file
                           :base       (System/getenv "SHADOW_BASE")
                           :tested     (System/getenv "SHADOW_TESTED")
                           :repository (System/getenv "SHADOW_REPO")
                           :run-id     (System/getenv "SHADOW_RUN_ID")
                           :attempt    1}
              t0          (System/nanoTime)
              out         (with-out-str (sel/write-plan! req))
              write-ms    (quot (- (System/nanoTime) t0) 1000000)
              f           (io/file plan-file)]
          (if (and (.isFile f) (pos? (.length f)))
            (let [bytes     (Files/readAllBytes (.toPath f))
                  digest    (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") bytes))
                  t1        (System/nanoTime)
                  verified  (sel/verified-plan (assoc req :digest digest))
                  verify-ms (quot (- (System/nanoTime) t1) 1000000)]
              (if (and (map? verified) (not (:fallback verified)) (map? (:affected verified)))
                (spit result-file
                      (json/encode {:status              "planned"
                                    :plan_sha256         digest
                                    :affected_namespaces (vec (sort (map name (keys (:affected verified)))))
                                    :changes_count       (count (:changes verified))
                                    :reasons_count       (count (:reasons verified))
                                    :write_ms            write-ms
                                    :verify_ms           verify-ms}))
                (spit result-file
                      (json/encode {:status          "verify-error"
                                    :fallback_reason (or (:fallback verified) "Missing verified affected namespaces")
                                    :write_ms        write-ms
                                    :verify_ms       verify-ms}))))
            (let [fallback (some-> (re-find #"Backend test selection fallback:\s*(.+)" out) second str/trim)]
              (spit result-file
                    (json/encode {:status          "fallback"
                                  :fallback_reason (or fallback "Selector returned fallback without reason")
                                  :write_ms        write-ms
                                  :verify_ms       0})))))
      ' >"$run_log" 2>&1 || rc=$?
      clojure_ms=$(( $(now_ms) - t_clj ))

      if [ "$rc" -eq 124 ] || [ "$rc" -eq 137 ]; then
        status="timeout"
        fallback_reason="Selection producer timed out"
        rm -f "$plan_file"
      elif [ "$rc" -ne 0 ] || [ ! -s "$result_file" ]; then
        status="error"
        fallback_reason=$(tail -n 5 "$run_log" | tr '\n' ' ' | cut -c1-400)
        [ -z "$fallback_reason" ] && fallback_reason="Selection producer exited with status $rc"
        rm -f "$plan_file"
      else
        status=$(jq -r '.status // "error"' "$result_file")
        write_ms=$(jq -r '.write_ms // 0' "$result_file")
        verify_ms=$(jq -r '.verify_ms // 0' "$result_file")
        if [ "$status" == "planned" ] && [ -s "$plan_file" ]; then
          plan_sha256=$(jq -r '.plan_sha256 // empty' "$result_file")
          affected_json=$(jq -c '.affected_namespaces // []' "$result_file")
          changes_count=$(jq -r '.changes_count // 0' "$result_file")
          reasons_count=$(jq -r '.reasons_count // 0' "$result_file")
          gzip -c "$plan_file" > "$dir/plan.edn.gz"
          rm -f "$plan_file"
        else
          fallback_reason=$(jq -r '.fallback_reason // "Unknown producer failure"' "$result_file")
          plan_sha256=""
          rm -f "$plan_file"
        fi
      fi
      rm -f "$result_file" "$run_log"
    fi

    if [[ "$prefilter_started_ms" =~ ^[1-9][0-9]*$ ]]; then
      total_ms=$(( $(now_ms) - prefilter_started_ms ))
    else
      total_ms=$(( $(now_ms) - t_produce ))
    fi
    [ "$total_ms" -lt 0 ] && total_ms=0
    jq -n \
      --arg repo "$repo" \
      --arg run_id "$run_id" \
      --argjson attempt "${attempt:-1}" \
      --arg base "$base" \
      --arg tested "$tested" \
      --arg status "$status" \
      --arg fallback_reason "$fallback_reason" \
      --arg rejected_sample "$rejected_sample" \
      --arg plan_sha256 "$plan_sha256" \
      --argjson affected_namespaces "$affected_json" \
      --argjson changes_count "$changes_count" \
      --argjson reasons_count "$reasons_count" \
      --argjson fetch_ms "$fetch_ms" \
      --argjson diff_ms "$diff_ms" \
      --argjson prepare_backend_ms "$prepare_backend_ms" \
      --argjson clojure_ms "$clojure_ms" \
      --argjson write_ms "$write_ms" \
      --argjson verify_ms "$verify_ms" \
      --argjson total_ms "$total_ms" \
      '{
        schema: 1,
        identity: {
          repository: $repo,
          run_id: $run_id,
          attempt: $attempt,
          base: $base,
          tested: $tested
        },
        status: $status,
        fallback_reason: (if $fallback_reason != "" then $fallback_reason else null end),
        rejected_sample: (if $rejected_sample != "" then $rejected_sample else null end),
        plan_sha256: (if $plan_sha256 != "" then $plan_sha256 else null end),
        affected_namespaces: $affected_namespaces,
        changes_count: $changes_count,
        reasons_count: $reasons_count,
        timings_ms: {
          fetch_ms: $fetch_ms,
          diff_ms: $diff_ms,
          prepare_backend_ms: $prepare_backend_ms,
          clojure_ms: $clojure_ms,
          write_ms: $write_ms,
          verify_ms: $verify_ms,
          total_ms: $total_ms
        }
      }' > "$dir/shadow-plan-meta.json"

    write_output "dir" "$dir"
    write_output "status" "$status"
    write_output "digest" "$plan_sha256"
    jq -cn \
      --arg status "$status" \
      --arg plan_sha256 "$plan_sha256" \
      --arg fallback_reason "$fallback_reason" \
      --argjson affected_count "$(jq 'length' <<<"$affected_json")" \
      --argjson clojure_ms "$clojure_ms" \
      --argjson verify_ms "$verify_ms" \
      --argjson total_ms "$total_ms" \
      '{event:"backend-shadow-plan",status:$status,affected_count:$affected_count,clojure_ms:$clojure_ms,verify_ms:$verify_ms,total_ms:$total_ms}
       + (if $plan_sha256 != "" then {plan_sha256:$plan_sha256} else {} end)
       + (if $fallback_reason != "" then {fallback_reason:$fallback_reason} else {} end)'
    ;;

  headroom)
    timeout_min="${BACKEND_SHADOW_JOB_TIMEOUT_MIN:-40}"
    reserve_sec="${BACKEND_SHADOW_RESERVE_SEC:-240}"
    now_sec=$(date +%s)
    started_epoch=""
    source_kind="fallback"

    if [ -n "${JOB_ID:-}" ] && [ -n "${GITHUB_REPOSITORY:-}" ] && [ -n "${GH_TOKEN:-}" ] && command -v gh >/dev/null 2>&1; then
      started_iso=$(run_timeout --kill-after=2s 10s gh api "repos/$GITHUB_REPOSITORY/actions/jobs/$JOB_ID" --jq '.started_at // empty' 2>/dev/null || true)
      if [ -n "$started_iso" ]; then
        started_epoch=$(parse_iso_epoch "$started_iso" || true)
        [ -n "$started_epoch" ] && source_kind="github-api"
      fi
    fi

    if [ -z "$started_epoch" ]; then
      if [[ "${BACKEND_SHADOW_JOB_STARTED:-}" =~ ^[1-9][0-9]*$ ]]; then
        started_epoch=$(( BACKEND_SHADOW_JOB_STARTED - 120 ))
        source_kind="step-start-minus-120s"
      else
        started_epoch="$now_sec"
        source_kind="now-fallback"
      fi
    fi

    remaining=$(( timeout_min * 60 - (now_sec - started_epoch) ))
    if [ "$remaining" -ge "$reserve_sec" ]; then
      write_output "proceed" "true"
      write_output "remaining_sec" "$remaining"
      write_output "started_ms" "$(now_ms)"
      jq -cn --arg source "$source_kind" --argjson remaining "$remaining" --argjson reserve "$reserve_sec" \
        '{event:"backend-shadow-headroom",status:"proceed",source:$source,remaining_sec:$remaining,reserve_sec:$reserve}'
    else
      write_output "proceed" "false"
      write_output "remaining_sec" "$remaining"
      jq -cn --arg source "$source_kind" --argjson remaining "$remaining" --argjson reserve "$reserve_sec" \
        '{event:"backend-shadow-headroom",status:"skipped-low-headroom",source:$source,remaining_sec:$remaining,reserve_sec:$reserve}'
    fi
    ;;

  *)
    echo "Usage: $0 {prefilter|produce|headroom}" >&2
    exit 2
    ;;
esac
