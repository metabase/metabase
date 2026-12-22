#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd "$(dirname "$0")" && pwd)
fail() { echo "FAIL: $1" >&2; exit 1; }

# The local gate may run outside mise with only the macOS Java shim on PATH.
if ! java -version >/dev/null 2>&1; then
  command -v mise >/dev/null || fail 'a JDK is required'
  exec mise -C "$script_dir/../.." exec -- bash -c '
    java -version >/dev/null 2>&1 || { echo "FAIL: a JDK is required" >&2; exit 1; }
    exec bash "$1"
  ' bash "$script_dir/run-backend-test-jvms-test.sh"
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/bin" "$work/checkout/.github/scripts"
cp "$script_dir"/run-backend-test-jvms.sh "$work/checkout/.github/scripts/"
if [ -f "$script_dir/AthenaThreadSampler.java" ]; then
  cp "$script_dir/AthenaThreadSampler.java" "$work/checkout/.github/scripts/"
fi

# A real JVM with a known test frame and a thread name that must not be logged.
cat > "$work/AthenaFixture_test.java" <<'JAVA'
package metabase.driver;

class AthenaFixture_test {
    public static void main(String[] args) throws InterruptedException {
        if (args[0].equals("0")) {
            long millis = Long.parseLong(args[1]);
            Thread.currentThread().setName("synthetic-private-thread-name");
            if (millis > 0) {
                for (int i = 0; i < 10; i++) {
                    Thread worker = new Thread(() -> stalledTest(millis), "synthetic-private-thread-name");
                    worker.setDaemon(true);
                    worker.start();
                }
            }
            stalledTest(millis);
            System.exit(Integer.parseInt(args[2]));
        }
    }

    static void stalledTest(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
JAVA
javac -d "$work" "$work/AthenaFixture_test.java"
cat > "$work/bin/clojure" <<'BASH'
#!/usr/bin/env bash
[ "$1" != -P ] || exit 0
java_opts=()
while [ "${1#-J}" != "$1" ]; do
  java_opts+=("${1#-J}")
  shift
done
exec java "${java_opts[@]}" -cp "$FIXTURE_CLASSES" metabase.driver.AthenaFixture_test \
  "${@: -1}" "$FIXTURE_STALL_MS" "$FIXTURE_EXIT"
BASH
chmod +x "$work/bin/clojure"

cd "$work/checkout"
export PATH="$work/bin:$PATH" FIXTURE_CLASSES="$work"
export CLOJURE_ALIASES=fixture TEST_RUNNER_INDEX=0 TEST_RUNNER_COUNT=1 TEST_JVMS_PER_RUNNER=2

run_partitions() {
  output=$(timeout 15 bash .github/scripts/run-backend-test-jvms.sh :only-tags '[:mb/driver-tests]' 2>&1) && rc=0 || rc=$?
}

export ATHENA_THREAD_SAMPLE_DELAYS_MS=120000,120000 FIXTURE_STALL_MS=0 FIXTURE_EXIT=0
run_partitions
[ "$rc" -eq 0 ] || fail 'healthy partitions did not exit promptly and successfully'
[[ "$output" != *'Athena thread sample'* ]] || fail 'healthy partitions emitted a sample'

export ATHENA_THREAD_SAMPLE_DELAYS_MS=1000,500 FIXTURE_STALL_MS=2500 FIXTURE_EXIT=7
run_partitions
[ "$rc" -eq 1 ] || fail 'the partition failure did not reach the caller'
[[ "$output" == *'partition 0 exit status: 7'* && "$output" == *'partition 1 exit status: 0'* ]] ||
  fail 'partition exit statuses changed'
[ "$(grep -c '^\[p0\] Athena thread sample [12]$' <<< "$output")" -eq 2 ] ||
  fail 'stalled partition did not emit two samples'
[ "$(grep -c '^\[p0\]   active test: metabase.driver.AthenaFixture_test.stalledTest$' <<< "$output")" -eq 16 ] ||
  fail 'samples did not identify the active test frames within the thread budget'
[ "$(grep -c '^\[p0\]   state: TIMED_WAITING$' <<< "$output")" -eq 16 ] ||
  fail 'samples did not report the stalled thread states within the thread budget'
[[ "$output" != *'[p1] Athena thread sample'* && "$output" != *'synthetic-private-thread-name'* ]] ||
  fail 'sample included a completed partition or private thread name'
[ "$(grep -c '^\[p0\]' <<< "$output")" -le 226 ] || fail 'samples exceeded their line budget'

unset ATHENA_THREAD_SAMPLE_DELAYS_MS
export FIXTURE_STALL_MS=0
run_partitions
[ "$rc" -eq 1 ] && [[ "$output" != *'Athena thread sampl'* ]] || fail 'opt-out changed output or status'

printf '#!/usr/bin/env bash\nprintf "synthetic-private-tool-error\\n" >&2\nexit 1\n' > "$work/bin/javac"
chmod +x "$work/bin/javac"
export ATHENA_THREAD_SAMPLE_DELAYS_MS=1000,500
run_partitions
[ "$rc" -eq 1 ] && [[ "$output" == *'partition 0 exit status: 7'* ]] ||
  fail 'unavailable sampling changed the test status'
[[ "$output" == *'Athena thread sampling unavailable'* && "$output" != *'synthetic-private-tool-error'* ]] ||
  fail 'setup failure did not produce a sanitized warning'

echo 'Athena sampling checks passed'
