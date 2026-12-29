#!/usr/bin/env bash
# Times this scanner against `./bin/mage -token-scan`. Takes about a minute.
set -euo pipefail

cd "$(dirname "$0")"
if [[ ! -x scan_tokens ]]; then
  blood build --release scan_tokens.main -o ./scan_tokens
fi
cd ../..

python3 -I - "${RUNS:-15}" "${SLOW_RUNS:-5}" <<'EOF'
import os, statistics, subprocess, sys, time

runs, slow_runs = int(sys.argv[1]), int(sys.argv[2])
blood, mage = ["bin/scan-tokens/scan_tokens"], ["./bin/mage", "-token-scan"]

# mage's scanner, given the file list this tool uses. It separates the gain from listing files with
# `git ls-files` from the gain from Blood.
control = ["./bin/bb", "-e", """
(require '[babashka.process :as p] '[clojure.string :as str] '[mage.token-scan :as ts])
(with-redefs-fn
  {#'ts/get-all-files (fn [] (remove #(or (not (str/includes? % "/")) (re-find #"(^|/)\\\\." %))
                                     (str/split (:out (p/sh "git" "ls-files" "-z" "-co" "--exclude-standard")) #"\\u0000")))
   #'ts/remove-ignored identity}
  #(ts/run-scan {:options {:all-files true :verbose true}}))"""]

def once(cmd):
    t0 = time.perf_counter()
    p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    out = p.stdout.read()
    _, status, usage = os.wait4(p.pid, 0)
    ms = (time.perf_counter() - t0) * 1000
    if status != 0:
        raise SystemExit(f"{cmd[:3]} failed:\n{out.decode()[-2000:]}")
    rss = usage.ru_maxrss / (1 << 20 if sys.platform == "darwin" else 1 << 10)
    return ms, rss, usage.ru_utime + usage.ru_stime

def bench(scope, n, tools):
    results = {name: [] for name, _ in tools}
    for _, cmd in tools:
        once(cmd)  # warm the file cache
    for _ in range(n):  # interleaved, so drift in machine load hits every tool
        for name, cmd in tools:
            results[name].append(once(cmd))
    base = statistics.median(r[0] for r in results[tools[0][0]])
    for name, rs in results.items():
        ms = [r[0] for r in rs]
        med = statistics.median(ms)
        print(f"{scope:10} {name:22} median {med:8.1f} ms  min {min(ms):8.1f}  max {max(ms):8.1f}  "
              f"cpu {statistics.median(r[2] for r in rs):6.2f} s  rss {max(r[1] for r in rs):6.1f} MB  "
              f"{med / base:6.1f}x  n={n}")

files = subprocess.check_output(["git", "ls-files", "src/*.clj"], text=True).split("\n")[:-1]
for n in (1, 4, 39):
    sample = files[:: len(files) // n][:n]
    bench(f"{n} file(s)", runs, [("blood", blood + sample), ("mage", mage + sample)])
bench("all files", slow_runs, [("blood", blood + ["-a", "-v"]), ("mage + git ls-files", control), ("mage", mage + ["-a", "-v"])])
EOF
