import hashlib
import os
from pathlib import Path
import platform
import re
import shutil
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
shift 2
if [[ ! -f "$work/classpath" ]]; then
  TIMEFORMAT='Compact EE dependency classpath resolution: %3R s'
  time clojure -Srepro -Spath -A:ee:drivers > "$work/classpath"
fi
classpath=$(<"$work/classpath")
TIMEFORMAT='Compact EE javac: %3R s'
time javac -cp "$classpath" -d "$work" bin/build/CompactEe.java
exec java -Djava.io.tmpdir="$work" --enable-native-access=ALL-UNNAMED \
  -cp "$work:$classpath" CompactEe stage "$stock" "$work" "$work" "$@"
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


def file_digest(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.digest()


def prepare_cache(inputs):
    classpath = inputs / "classpath"
    with classpath.open("w") as output:
        subprocess.run(["clojure", "-Srepro", "-Spath", "-A:ee:drivers"], stdout=output, check=True)
    jars = dict.fromkeys(Path(p) for p in classpath.read_text().strip().split(os.pathsep) if p.endswith(".jar"))
    if not jars:
        raise RuntimeError("No dependency JARs on the EE classpath")

    digest = hashlib.sha256(b"compact-ee-dependency-frame-v1")
    digest.update(file_digest(Path("bin/build/CompactEe.java")))
    digest.update(hashlib.sha256(subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT)).digest())
    for setting in (sys.platform, platform.machine(), os.environ.get("TZ", ""),
                    os.environ.get("JDK_JAVA_OPTIONS", ""), os.environ.get("JAVA_TOOL_OPTIONS", ""),
                    os.environ.get("_JAVA_OPTIONS", "")):
        digest.update(hashlib.sha256(setting.encode()).digest())
    localtime = Path("/etc/localtime")
    if localtime.is_file() and "TZ" not in os.environ:
        digest.update(file_digest(localtime))
    for jar in jars:
        digest.update(file_digest(jar))
    key = digest.hexdigest()
    (inputs / "key").write_text(key)
    return key


def report(work, build_start, frontend_start, frontend_end, stock_ready, build_end, cache_hit):
    dependencies_ready, compact_ready = map(int, (work / "staged-times").read_text().split())
    timings = [("shadow build.sh", build_end - build_start), ("frontend", frontend_end - frontend_start)]
    zstd_elapsed = overlap = 0
    if not cache_hit:
        zstd_start = int((work / "zstd-start").read_text())
        zstd_elapsed = dependencies_ready - zstd_start
        overlap = max(0, min(frontend_end, dependencies_ready) - max(frontend_start, zstd_start))
        timings.append(("frontend start to first compressed dependency input", zstd_start - frontend_start))
    timings += [
        ("dependency Zstd", zstd_elapsed),
        ("frontend / dependency Zstd overlap", overlap),
        ("post-stock dependency wait", max(0, dependencies_ready - stock_ready)),
        ("post-stock residual", compact_ready - stock_ready),
        ("build start to staged JAR ready", compact_ready - build_start),
    ]
    for name, elapsed in timings:
        print(f"Compact EE timing: {name}: {elapsed / 1000:.3f} s", flush=True)
    if not cache_hit and overlap <= 0:
        raise RuntimeError("Dependency Zstd did not overlap the real frontend build")


def run(output):
    output = Path(output).resolve()
    target = Path("target").resolve()
    stock = target / "uberjar/metabase.jar"
    if output == target or target in output.parents or output.exists():
        raise ValueError("Output must not exist and must be outside target/")

    env = dict(os.environ, CI="true", MB_EDITION="ee", INTERACTIVE="false", SKIP_LICENSES="true",
               EMIT_BUNDLE_STATS="true", GITHUB_ACTIONS="true", MB_JAR_FILENAME="metabase.jar")
    with tempfile.TemporaryDirectory(prefix=".compact-ee-", dir=output.parent) as directory:
        work = Path(directory)
        frame = None
        cache_hit = False
        if cache_dir := env.get("COMPACT_CACHE_DIR"):
            cache_dir = Path(cache_dir)
            if not cache_dir.is_absolute():
                raise ValueError("COMPACT_CACHE_DIR must be absolute")
            if inputs := env.get("COMPACT_CACHE_INPUTS"):
                # CI prepares these inputs before restore and excludes them from the Actions cache.
                inputs = Path(inputs)
                key = (inputs / "key").read_text()
                if not re.fullmatch(r"[0-9a-f]{64}", key):
                    raise ValueError("Invalid dependency frame cache key")
                shutil.copyfile(inputs / "classpath", work / "classpath")
            else:
                key_start = now_ms()
                key = prepare_cache(work)
                print(f"Compact EE timing: cache key: {(now_ms() - key_start) / 1000:.3f} s", flush=True)
            frame = cache_dir / f"{key}.zst"
            if frame.is_symlink() or (frame.exists() and (not frame.is_file() or frame.stat().st_size == 0)):
                raise ValueError(f"Invalid cached dependency frame: {frame}")
            cache_hit = frame.is_file()
            print(f"Compact EE cache: {'hit' if cache_hit else 'miss'}", flush=True)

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
                        stage_args = ["bash", "-c", PREPARE, "compact-ee-prepare", directory, str(stock)]
                        if cache_hit:
                            stage_args.append(str(frame))
                        stage = subprocess.Popen(stage_args, env=env, start_new_session=True)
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
                report(work, build_start, frontend_start, frontend_end, stock_ready, build_end, cache_hit)
            if stage_status:
                raise subprocess.CalledProcessError(stage_status, stage.args)
            if frame is not None and not cache_hit:
                frame.parent.mkdir(parents=True, exist_ok=True)
                with tempfile.TemporaryDirectory(prefix=".compact-ee-", dir=frame.parent) as pending:
                    verified = Path(pending) / frame.name
                    shutil.copyfile(work / "dependencies.zst", verified)
                    verified.replace(frame)
            (work / "staged.jar").rename(output)
        finally:
            stop(stage)
            stop(build)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, terminate)
    if len(sys.argv) == 3 and sys.argv[1] == "--cache-key":
        inputs = Path(sys.argv[2])
        inputs.mkdir(parents=True, exist_ok=True)
        print(prepare_cache(inputs))
    else:
        run(sys.argv[1])
