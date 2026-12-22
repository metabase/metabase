import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import time


ANSI_COLOR = re.compile(r"\x1b\[[0-9;]*m")
PREPARE = r'''
set -euo pipefail
work=$1
stock=$2
TIMEFORMAT='Compact EE dependency classpath resolution: %3R s'
time clojure -Srepro -Spath -A:ee:drivers > "$work/classpath"
classpath=$(<"$work/classpath")
TIMEFORMAT='Compact EE javac: %3R s'
time javac -cp "$classpath" -d "$work" bin/build/CompactEe.java
exec java -Djava.io.tmpdir="$work" --enable-native-access=ALL-UNNAMED \
  -cp "$work:$classpath" CompactEe stage "$stock" "$work" "$work"
'''


def terminate(signum, _frame):
    raise SystemExit(128 + signum)


def stop(process):
    if process is not None:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait()


def now_ms():
    return time.time_ns() // 1_000_000


def report(work, build_start, frontend_start, frontend_end, stock_ready, build_end):
    zstd_start = int((work / "zstd-start").read_text())
    zstd_end, compact_ready = map(int, (work / "staged-times").read_text().split())
    overlap = max(0, min(frontend_end, zstd_end) - max(frontend_start, zstd_start)) if frontend_end else 0
    for name, elapsed in (
        ("shadow build.sh", build_end - build_start),
        ("frontend", frontend_end - frontend_start),
        ("frontend start to first compressed dependency input", zstd_start - frontend_start),
        ("dependency Zstd", zstd_end - zstd_start),
        ("frontend / dependency Zstd overlap", overlap),
        ("post-stock dependency wait", max(0, zstd_end - stock_ready)),
        ("post-stock residual", compact_ready - stock_ready),
        ("build start to staged JAR ready", compact_ready - build_start),
    ):
        print(f"Compact EE timing: {name}: {elapsed / 1000:.3f} s", flush=True)
    if overlap <= 0:
        raise RuntimeError("Dependency Zstd did not overlap the real frontend build")


def run(output):
    output = Path(output).resolve()
    target = Path("target").resolve()
    stock = target / "uberjar/metabase.jar"
    if output == target or target in output.parents or output.exists():
        raise ValueError("Output must not exist and must be outside target/")

    stage_prefix = []
    if sys.platform == "linux":
        stage_prefix = ["nice", "-n", "10"]
        print(f"Compact EE runner: {len(os.sched_getaffinity(0))} CPUs in affinity mask; "
              "staging nice +10 (including tail)", flush=True)

    env = dict(os.environ, CI="true", MB_EDITION="ee", INTERACTIVE="false", SKIP_LICENSES="true",
               EMIT_BUNDLE_STATS="true", GITHUB_ACTIONS="true", MB_JAR_FILENAME="metabase.jar")
    with tempfile.TemporaryDirectory(prefix=".compact-ee-", dir=output.parent) as directory:
        work = Path(directory)
        build = stage = None
        frontend_start = frontend_end = stock_ready = 0
        try:
            build_start = now_ms()
            build = subprocess.Popen(["./bin/build.sh"], env=env, stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, text=True, errors="replace", start_new_session=True)
            with build.stdout as logs:
                for line in logs:
                    print(line, end="", flush=True)
                    marker = ANSI_COLOR.sub("", line).strip()
                    if marker == "::group::frontend" and stage is None:
                        frontend_start = now_ms()
                        stage = subprocess.Popen(
                            stage_prefix + ["bash", "-c", PREPARE, "compact-ee-prepare", directory, str(stock)],
                            env=env, start_new_session=True,
                        )
                    elif marker == "Frontend built successfully.":
                        frontend_end = now_ms()
                    elif marker == "Uberjar built successfully.":
                        stock_ready = now_ms()
                        (work / "stock-ready").touch()
            build_status = build.wait()
            build_end = now_ms()
            if build_status:
                raise subprocess.CalledProcessError(build_status, build.args)
            if stage is None or not (frontend_start < frontend_end < stock_ready) or not stock.is_file():
                raise RuntimeError("Fresh build did not report frontend and stock JAR readiness")
            stage_status = stage.wait()
            if (work / "staged-times").exists():
                report(work, build_start, frontend_start, frontend_end, stock_ready, build_end)
            if stage_status:
                raise subprocess.CalledProcessError(stage_status, stage.args)
            (work / "staged.jar").rename(output)
        finally:
            stop(stage)
            stop(build)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, terminate)
    run(sys.argv[1])
