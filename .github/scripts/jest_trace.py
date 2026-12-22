import json
import os
from pathlib import Path
import re
import resource
import shutil
import signal
import subprocess
import sys
import tempfile
import time


PATTERN = Path("/proc/sys/kernel/core_pattern")
GDB = Path("/usr/bin/gdb")
CORE_LIMIT = 1024 ** 3
CORE_NAME = re.compile(r"core\.([1-9][0-9]{0,9})\.([0-9]{1,12})\.7")
JEST_SIGBUS = re.compile(r"A jest worker process \(pid=([1-9][0-9]{0,9})\) was terminated by another process: signal=SIGBUS,")
CONTRACTS = Path("frontend/build/openapi/contracts.unit.spec.ts")
SAMPLE_SECONDS = 20
TICK = 0.15
interrupted = 0


def note(label, **data):
    print(f"Jest native trace {label}: {json.dumps(data, separators=(',', ':'))}", flush=True)


def eligible():
    required = {"GITHUB_ACTIONS": "true", "RUNNER_ENVIRONMENT": "github-hosted", "RUNNER_OS": "Linux",
                "GITHUB_REF": "refs/heads/experiment/openapi-jest-sigbus-30",
                "GITHUB_EVENT_NAME": "workflow_dispatch"}
    return sys.platform == "linux" and all(os.environ.get(key) == value for key, value in required.items())


def read(path):
    try:
        return path.read_text(errors="replace")
    except OSError:
        return ""


def kib(text, field):
    match = re.search(rf"^{field}:\s+([0-9]{{1,15}}) kB$", text, re.MULTILINE)
    return int(match[1]) if match else None


def cgroup_dir():
    for line in read(Path("/proc/self/cgroup")).splitlines():
        if line.startswith("0::/"):
            return Path("/sys/fs/cgroup") / line[4:]
    return None


def bytes_value(path):
    value = read(path).strip()
    return int(value) if re.fullmatch(r"[0-9]{1,20}", value) else "max" if value == "max" else None


def executable(pid):
    proc_exe = Path(f"/proc/{pid}/exe")
    path = Path(os.readlink(proc_exe))
    if path.name not in {"node", "nodejs"}:
        return None
    return path, identity(proc_exe)


def identity(path):
    stat = path.stat()
    return stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime_ns


class Samples:
    def __init__(self):
        self.cg = cgroup_dir()
        self.launched = None
        self.nodes = {}
        self.rows = {}
        self.peaks = {}
        self.exits = {}
        self.active = set()

    def __call__(self, root, elapsed):
        if (self.launched is None and elapsed > 30) or (
            self.launched is not None and elapsed - self.launched > SAMPLE_SECONDS
        ):
            return False
        alive = {}
        for proc in Path("/proc").iterdir():
            if not proc.name.isdecimal():
                continue
            pid = int(proc.name)
            # comm can contain spaces and parentheses; the remaining fields cannot.
            stat = read(proc / "stat").rpartition(") ")[2].split()
            if len(stat) < 3 or stat[0] == "Z" or stat[2] != str(root):
                continue
            if pid not in self.nodes:
                try:
                    node = executable(pid)
                    if node is None:
                        # The command leader can exec Node after a shell/Bun launch.
                        continue
                    if len(self.nodes) >= 16:
                        continue
                    self.nodes[pid] = node
                    self.rows[pid] = []
                except OSError:
                    continue
            status = read(proc / "status")
            rss = kib(status, "VmRSS")
            if rss is not None and stat[1].isdigit():
                alive[pid] = (int(stat[1]), rss, kib(status, "VmHWM"))
        if self.launched is None:
            if not alive:
                return True
            self.launched = elapsed
        at = time.time()
        memory = {"ms": round(1000 * (elapsed - self.launched)),
                  "available_kib": kib(read(Path("/proc/meminfo")), "MemAvailable"),
                  "cgroup_bytes": bytes_value(self.cg / "memory.current") if self.cg else None}
        for pid, (ppid, rss, hwm) in alive.items():
            self.rows[pid].append((at, {**memory, "ppid": ppid, "rss_kib": rss, "hwm_kib": hwm}))
            self.peaks[pid] = max(self.peaks.get(pid, 0), rss, hwm or 0)
        for pid in self.active - alive.keys():
            self.exits[pid] = memory
        self.active = alive.keys()
        return True

    def evidence(self, pid, stamp=None):
        rows = self.rows.get(pid, ())
        memory = {"worker_exit_observed": self.exits.get(pid), "peak_kib": self.peaks.get(pid)}
        if stamp is not None:
            # %t is rounded down to whole seconds; prefer a sample before that boundary.
            before = next((sample for at, sample in reversed(rows) if 0 <= stamp - at <= 1.25), None)
            memory["before_fault_second"] = before
            if before is not None:
                return memory
        return {**memory, "last_sample": rows[-1][1] if rows else None}


def reported_workers(path):
    try:
        with path.open() as report:
            suites = json.load(report)["testResults"]
        workers = {}
        for suite in suites:
            if suite.get("status") != "failed" or not isinstance(suite.get("message"), str):
                continue
            message = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", suite["message"])
            for match in JEST_SIGBUS.finditer(message):
                pid = int(match[1])
                contracts = Path(suite["name"]).resolve() == CONTRACTS.resolve()
                if contracts or pid not in workers:
                    workers[pid] = "contracts" if contracts else "shard"
        return workers
    except (OSError, ValueError, KeyError, TypeError, AttributeError, RuntimeError):
        return {}


def candidates(directory, nodes, workers):
    matches = []
    for core in directory.iterdir():
        match = CORE_NAME.fullmatch(core.name)
        if match:
            pid, stamp = map(int, match.groups())
            if pid in nodes:
                matches.append((pid, stamp, core))
    return sorted(matches, key=lambda item: (item[0] not in workers, item[1], item[0]))


def set_limit():
    try:
        _, hard = resource.getrlimit(resource.RLIMIT_CORE)
        limit = CORE_LIMIT if hard == resource.RLIM_INFINITY else min(hard, CORE_LIMIT)
        resource.setrlimit(resource.RLIMIT_CORE, (limit, limit))
    except (OSError, ValueError):
        pass


def run(command, *, core=False, sample=None, **kwargs):
    if interrupted:
        return -interrupted
    try:
        process = subprocess.Popen(command, start_new_session=True, preexec_fn=set_limit if core else None, **kwargs)
    except FileNotFoundError:
        return 127
    except OSError:
        return 126
    started = time.monotonic()
    while process.poll() is None:
        if interrupted:
            try:
                os.killpg(process.pid, interrupted)
                process.wait(timeout=2)
            except (ProcessLookupError, subprocess.TimeoutExpired):
                pass
            # The command leader may exit before its workers during cancellation.
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            return process.wait()
        if sample:
            try:
                if not sample(process.pid, time.monotonic() - started):
                    sample = None
            except (OSError, ValueError):
                note("sampling", gap="proc-unavailable")
                sample = None
        try:
            return process.wait(timeout=TICK if sample else 0.25)
        except subprocess.TimeoutExpired:
            pass
    return process.returncode


def set_pattern(value):
    try:
        return subprocess.run(["sudo", "-n", "sysctl", "-w", f"kernel.core_pattern={value}"],
                              capture_output=True, timeout=3).returncode == 0
    except (OSError, subprocess.TimeoutExpired):
        return False


def ensure_gdb():
    if GDB.is_file():
        return True
    apt = ["sudo", "-n", "timeout", "--kill-after=5s", "60s", "env", "DEBIAN_FRONTEND=noninteractive",
           "/usr/bin/apt-get", "-o", "Acquire::Retries=0", "-o", "Acquire::http::Timeout=10",
           "-o", "Acquire::https::Timeout=10"]
    for args in (["update"], ["install", "-y", "--no-install-recommends", "gdb"]):
        if interrupted:
            return False
        try:
            subprocess.run([*apt, *args], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, timeout=70)
        except (OSError, subprocess.TimeoutExpired):
            return False
    return GDB.is_file()


def inspect_core(directory, core, node, probe=False):
    exe, expected = node
    result = directory / "result.json"
    try:
        if not core.is_file() or not core.stat().st_size or identity(exe) != expected:
            return {"gap": "empty-core-or-executable-changed"}
        result.unlink(missing_ok=True)
        env = {"HOME": str(directory), "PATH": "/usr/bin:/bin", "LC_ALL": "C", "DEBUGINFOD_URLS": "",
               "JEST_TRACE_CORE": str(core), "JEST_TRACE_RESULT": str(result),
               "JEST_TRACE_EXECUTABLE": str(exe), "JEST_TRACE_PROBE": str(int(probe))}
        script = Path(__file__).resolve().with_name("jest_trace_gdb.py")
        subprocess.run([GDB, "-nx", "-batch", "-iex", "set auto-load off",
                        "-iex", "set debuginfod enabled off", f"--se={exe}", f"--core={core}", "-x", script],
                       cwd=directory, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL, timeout=25, check=True)
        return json.loads(result.read_text())
    except (OSError, ValueError, subprocess.SubprocessError):
        return {"gap": "gdb-unavailable-or-unreadable-core"}


def probe_core(directory):
    # Access a previously valid mapping after truncation to raise synchronous SIGBUS.
    program = ("import mmap, os; f = os.open('probe-map', os.O_CREAT | os.O_RDWR, 0o600); "
               "os.ftruncate(f, 4096); m = mmap.mmap(f, 4096); os.ftruncate(f, 0); m[0]")
    exe = Path(sys.executable).resolve()
    status = run([exe, "-I", "-B", "-c", program], core=True, cwd=directory,
                 env={"HOME": str(directory), "PATH": "/usr/bin:/bin"},
                 stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    cores = list(directory.glob("core.*"))
    try:
        if status != -signal.SIGBUS or len(cores) != 1 or not CORE_NAME.fullmatch(cores[0].name):
            note("synthetic", gap="no-sigbus-core")
            return
        evidence = inspect_core(directory, cores[0], (exe, identity(exe)), probe=True)
        synchronous_stack = evidence.get("si_code", 0) > 0 and bool(evidence.get("stack"))
        probe_map = evidence.get("probe_map") is True
        if synchronous_stack and probe_map:
            note("synthetic", verified=True, si_code=evidence["si_code"], frames=len(evidence["stack"]),
                 executable_check=evidence["executable_check"], probe_map=True)
        else:
            gap = "unexpected-probe-mapping" if synchronous_stack else "missing-synchronous-stack"
            note("synthetic", gap=evidence.get("gap", gap), probe_map=probe_map)
    finally:
        for core in cores:
            core.unlink()


def completed(pid):
    deadline = time.monotonic() + 3
    while not interrupted:
        if not re.search(r"^CoreDumping:\s+1$", read(Path(f"/proc/{pid}/status")), re.MULTILINE):
            return True
        if time.monotonic() >= deadline:
            break
        time.sleep(TICK)
    return False


def collect(directory, samples, requested):
    note("sampling", node_peak_kib=samples.peaks, window_seconds=SAMPLE_SECONDS,
         **({"gap": "no-node-samples"} if not samples.rows else {}))
    selected = None
    for pid, stamp, core in candidates(directory, samples.nodes, requested):
        if completed(pid):
            note("worker", pid=pid, correlation=requested.get(pid, "sampled-node-only"),
                 **samples.evidence(pid, stamp), **inspect_core(directory, core, samples.nodes[pid]))
            selected = pid
            break
    if selected is None and not requested:
        note("worker", gap="no-completed-sampled-node-core")
    gap = "native-core-not-selected" if selected in requested else "no-matching-completed-core"
    for pid in [pid for pid in requested if pid != selected][:16]:
        note("worker", pid=pid, correlation=requested[pid], gap=gap, **samples.evidence(pid))


def trace(command, directory):
    samples = Samples()
    original = read(PATTERN).rstrip("\n")
    new = str(directory / "core.%p.%t.%s")
    _, hard = resource.getrlimit(resource.RLIMIT_CORE)
    gap = None
    try:
        if not original:
            gap = "core-pattern-unreadable"
        elif hard == 0:
            gap = "core-limit-zero"
        elif shutil.disk_usage(directory).free < 2 * CORE_LIMIT:
            gap = "insufficient-core-space"
        elif not ensure_gdb():
            gap = "gdb-install-failed"
    except OSError:
        gap = "core-preconditions-unavailable"

    def restore():
        if not set_pattern(original):
            note("cleanup", gap="core-pattern-restore-failed")
            return False
        return True

    changed = False
    try:
        if gap:
            note("setup", gap=gap)
        else:
            changed = set_pattern(new) or read(PATTERN).rstrip("\n") == new
            if not changed:
                note("setup", gap="core-pattern-unavailable")
        enabled = changed
        if enabled:
            try:
                probe_core(directory)
            except (OSError, ValueError):
                note("synthetic", gap="probe-unavailable")
                enabled = False
                changed = not restore()
        status = run(command, core=enabled, sample=samples)
    finally:
        if changed:
            restore()
    if not interrupted:
        try:
            collect(directory, samples, reported_workers(Path(os.environ.get("UNIT_TEST_RESULTS_FILE", ""))))
        except (OSError, ValueError):
            note("worker", gap="collection-unavailable")
    return status


def record_signal(signum, _frame):
    global interrupted
    interrupted = signum


def main(command):
    for sig in (signal.SIGINT, signal.SIGTERM):
        signal.signal(sig, record_signal)
    if not eligible():
        note("setup", gap="ineligible-runner")
        status = run(command)
    else:
        try:
            temporary = tempfile.TemporaryDirectory(prefix="jt-", dir="/tmp")
        except OSError:
            note("setup", gap="private-directory-unavailable")
            status = run(command)
        else:
            try:
                status = trace(command, Path(temporary.name))
            finally:
                try:
                    temporary.cleanup()
                except OSError:
                    note("cleanup", gap="private-directory-removal-failed")
    return status if status >= 0 else 128 - status


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
