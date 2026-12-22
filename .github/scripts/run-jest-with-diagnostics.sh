#!/usr/bin/env bash

set -o pipefail

report_memory() {
  local cgroup stats file
  cgroup=$(cat /proc/self/cgroup | awk '/^0::\// { print substr($0, 4); exit }') || cgroup=
  if [[ -n "$cgroup" ]]; then
    cgroup="/sys/fs/cgroup${cgroup%/}"
    stats=$(
      cat "$cgroup/memory.events" | awk '
        NF == 2 && $1 ~ /^(low|high|max|oom|oom_kill|oom_group_kill)$/ &&
          $2 ~ /^[0-9]+$/ && length($2) <= 20 && !seen[$1]++ {
            printf "memory.events %s %s\n", $1, $2
          }'
      for file in memory.peak memory.max; do
        cat "$cgroup/$file" | awk -v name="$file" '
          ($0 ~ /^[0-9]+$/ && length($0) <= 20) || (name == "memory.max" && $0 == "max") {
            printf "%s bytes=%s\n", name, $0
            exit
          }'
      done
    )
  fi
  printf '%s\n' "${stats:-cgroup v2 memory: unavailable}"
}

report_space() {
  local label=$1 path=$2 stats
  if stats=$(timeout 3s df -Pk -- "$path" | awk '
    NR == 2 && $2 ~ /^[0-9]+$/ && $3 ~ /^[0-9]+$/ && $4 ~ /^[0-9]+$/ &&
      length($2) <= 20 && length($3) <= 20 && length($4) <= 20 {
        printf "KiB total=%s used=%s available=%s", $2, $3, $4
      }') && [[ -n "$stats" ]]; then
    printf '%s %s\n' "$label" "$stats"
  else
    printf '%s: unavailable\n' "$label"
  fi
}

report_sigbus() {
  local started_at=$1 count
  # Request only the signal field so crash messages and process metadata stay out of the log.
  if [[ "$started_at" =~ ^[0-9]{1,12}$ ]] &&
    count=$(timeout 3s journalctl --system --quiet --no-pager -b --since="@$started_at" -n 10 \
      -o cat --output-fields=COREDUMP_SIGNAL \
      MESSAGE_ID=fc2e22bc6ee647b6b90729ab34a250b1 COREDUMP_SIGNAL=7 |
      awk '$0 == "7" && count < 10 { count++ } END { print count+0 }'); then
    printf 'systemd SIGBUS records since Jest launch (up to 10 visible): %s\n' "$count"
  else
    printf 'systemd SIGBUS records: unavailable\n'
  fi
}

started_at=$(date +%s 2>/dev/null) || started_at=
status=0
"$@" || status=$?
if (( status != 0 )); then
  (
    export LC_ALL=C
    printf 'Linux Jest failure diagnostics\n'
    report_memory
    report_space workspace .
    report_space /dev/shm /dev/shm
    report_sigbus "$started_at"
  ) 2>/dev/null || true
fi
exit "$status"
