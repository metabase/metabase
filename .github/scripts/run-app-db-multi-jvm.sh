#!/usr/bin/env bash
# Run 2 concurrent JVMs against 2 isolated MySQL 9 tmpfs containers on one runner,
# splitting `test/` non-migration namespaces with strided 4-way partitioning across 2 runners.
set -uo pipefail

: "${RUNNER_INDEX:?RUNNER_INDEX is required (0 or 1)}"
: "${CLOJURE_ALIASES:?CLOJURE_ALIASES is required}"
HEAP_PER_JVM="${HEAP_PER_JVM:-4g}"
PARTITION_TOTAL=4
INDEXES=("$RUNNER_INDEX" "$((RUNNER_INDEX + 2))")
PORTS=(3306 3307)

WORKSPACE="$PWD"
JVM_DIRS_ROOT="$(dirname "$WORKSPACE")/app-db-multi-jvm"
STATUS_DIR="$JVM_DIRS_ROOT/status"

cleanup() {
  mkdir -p "$WORKSPACE/target/junit" "$WORKSPACE/logs"
  local idx jvm_dir
  for idx in "${INDEXES[@]}"; do
    jvm_dir="$JVM_DIRS_ROOT/partition-$idx"
    if [ -d "$jvm_dir/target/junit" ]; then
      mkdir -p "$WORKSPACE/target/junit/p$idx"
      cp -a "$jvm_dir/target/junit/." "$WORKSPACE/target/junit/p$idx/" || true
    fi
    if [ -f "$jvm_dir/logs/test-log.json" ]; then
      cp -a "$jvm_dir/logs/test-log.json" "$WORKSPACE/logs/test-log-p$idx.json" || true
    fi
  done
  docker rm -f mysql-jvm-0 mysql-jvm-1 >/dev/null 2>&1 || true
}
trap cleanup EXIT
trap 'exit 143' TERM
trap 'exit 130' INT

docker pull mysql:9 >/dev/null

for slot in 0 1; do
  port="${PORTS[$slot]}"
  name="mysql-jvm-$slot"
  docker rm -f "$name" >/dev/null 2>&1 || true
  docker run -d --name "$name" \
    --tmpfs /var/lib/mysql:rw \
    -p "$port:3306" \
    -e MYSQL_ALLOW_EMPTY_PASSWORD=true \
    -e MYSQL_DATABASE=mb_test \
    mysql:9 >/dev/null
done

for slot in 0 1; do
  name="mysql-jvm-$slot"
  ready=0
  for _ in $(seq 1 60); do
    if docker exec "$name" mysql -u root -e "USE mb_test; SELECT 1;" >/dev/null 2>&1; then
      ready=1
      break
    fi
    sleep 1
  done
  if [ "$ready" -ne 1 ]; then
    echo "::error::$name failed to start"
    docker logs "$name"
    exit 1
  fi
done
echo "Started 2 isolated MySQL 9 tmpfs containers on ports ${PORTS[*]}."

prepare_jvm_dir() {
  local jvm_dir="$1" entry
  rm -rf "$jvm_dir"
  mkdir -p "$jvm_dir/tmp"
  for entry in "$WORKSPACE"/* "$WORKSPACE"/.[!.]*; do
    [ -e "$entry" ] || continue
    case "$(basename "$entry")" in
      .git | node_modules | target | logs | .cpcache) continue ;;
    esac
    cp -al "$entry" "$jvm_dir/" 2>/dev/null || cp -a "$entry" "$jvm_dir/"
  done
}

rm -rf "$JVM_DIRS_ROOT"
mkdir -p "$STATUS_DIR"

for idx in "${INDEXES[@]}"; do
  prepare_jvm_dir "$JVM_DIRS_ROOT/partition-$idx"
done

clojure -P -X:"$CLOJURE_ALIASES" >/dev/null || { echo "::error::clojure -P failed"; exit 1; }

run_partition() {
  local idx="$1" port="$2" jvm_dir="$3" rc line
  (
    cd "$jvm_dir" || exit 1
    export MB_DB_PORT="$port"
    export MB_MYSQL_TEST_PORT="$port"
    exec clojure -J-Xms512m -J-Xmx"$HEAP_PER_JVM" -J-Djava.io.tmpdir="$jvm_dir/tmp" \
      -X:"$CLOJURE_ALIASES" dev.app-db-sharding/trial \
      :total "$PARTITION_TOTAL" \
      :index "$idx"
  ) 2>&1 | while IFS= read -r line || [ -n "$line" ]; do printf '[p%s:%s] %s\n' "$idx" "$port" "$line"; done
  rc="${PIPESTATUS[0]}"
  echo "$rc" > "$STATUS_DIR/p$idx"
}

pids=()
for slot in 0 1; do
  idx="${INDEXES[$slot]}"
  port="${PORTS[$slot]}"
  run_partition "$idx" "$port" "$JVM_DIRS_ROOT/partition-$idx" &
  pids+=("$!")
done

for pid in "${pids[@]}"; do
  wait "$pid" || true
done

rc=0
for idx in "${INDEXES[@]}"; do
  status_file="$STATUS_DIR/p$idx"
  if [ ! -f "$status_file" ]; then
    echo "::error::Partition $idx did not record an exit status"
    rc=1
  else
    p_rc="$(cat "$status_file")"
    if [ "$p_rc" -ne 0 ]; then
      echo "::error::Partition $idx exited with code $p_rc"
      rc="$p_rc"
    fi
  fi
done
exit "$rc"
