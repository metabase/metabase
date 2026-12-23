#!/usr/bin/env bash
set -euo pipefail

# Reproducible benchmark comparing the Blood module checker against Metabase's
# original Clojure module checker (metabase.core.modules-test + module-cycles-test)
# and clj-kondo single-file lint.

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
BIN="$SCRIPT_DIR/check_modules"
RUNS="${RUNS:-15}"
SAMPLE_FILE="${SAMPLE_FILE:-src/metabase/actions/core.clj}"

if [[ ! -x "$BIN" ]]; then
  echo "Building release binary..."
  (cd "$SCRIPT_DIR" && blood build --release check_modules.main -o ./check_modules)
fi

echo "Machine: $(sysctl -n machdep.cpu.brand_string 2>/dev/null || uname -m) ($(sysctl -n hw.ncpu 2>/dev/null || nproc) cores)"
echo "Binary size: $(ls -lh "$BIN" | awk '{print $5}')"
echo "Blood version: $(blood --version 2>/dev/null || echo 'prebuilt')"
echo ""

python3 - "$REPO_ROOT" "$BIN" "$RUNS" "$SAMPLE_FILE" <<'EOF'
import subprocess, sys, time, statistics

root, bin_path, runs, sample = sys.argv[1], sys.argv[2], int(sys.argv[3]), sys.argv[4]

def bench(label, cmd, n):
    times = []
    for _ in range(n):
        t0 = time.perf_counter()
        r = subprocess.run(cmd, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        t1 = time.perf_counter()
        if r.returncode != 0:
            raise SystemExit(f"{label} failed (exit {r.returncode}):\n{r.stdout}\n{r.stderr}")
        times.append((t1 - t0) * 1000.0)
    print(f"{label:45s}  min={min(times):7.1f}ms  median={statistics.median(times):7.1f}ms  mean={statistics.mean(times):7.1f}ms  max={max(times):7.1f}ms  (n={n})")

bench("Blood full repo (18 checks, all files)", [bin_path, "--root", ".", "--quiet"], runs)
bench("Blood --files (1 file)", [bin_path, "--root", ".", "--quiet", "--files", sample], runs)
if subprocess.run(["which", "clj-kondo"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0:
    bench("clj-kondo --lint (1 file)", ["clj-kondo", "--lint", sample], 5)
EOF

if [[ "${INCLUDE_CLOJURE:-0}" == "1" ]]; then
  echo ""
  echo "Running Clojure baseline (metabase.core.modules-test + metabase.core.module-cycles-test)..."
  if [[ "$(uname -s)" == "Darwin" ]]; then
    TIME_CMD=(/usr/bin/time -l)
  elif [[ -x /usr/bin/time ]]; then
    TIME_CMD=(/usr/bin/time -v)
  else
    TIME_CMD=(time)
  fi
  (cd "$REPO_ROOT" && "${TIME_CMD[@]}" clojure -X:dev:dev/test:ee:ee-dev:drivers:drivers-dev:test:ci :only '[metabase.core.modules-test metabase.core.module-cycles-test]')
fi
