import http.client
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
from statistics import median
import subprocess
import sys
import tempfile
import time
import zipfile


FAVICON = "/app/assets/img/favicon.ico"


def fetch(port, path, encoding="identity"):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        connection.request("GET", path, headers={"Accept-Encoding": encoding})
        response = connection.getresponse()
        return response.status, response.getheader("Content-Encoding", "identity"), response.read()
    finally:
        connection.close()


def process_tree_rss(pid, require_child=False):
    output = subprocess.check_output(["ps", "-e", "-o", "pid=,ppid=,rss=,comm="], text=True, timeout=5)
    rows = [line.split(maxsplit=3) for line in output.splitlines()]
    processes = {int(pid): (int(parent), int(rss), Path(command).name) for pid, parent, rss, command in rows}
    if require_child and not any(
        parent == pid and command == "java" for parent, _, command in processes.values()
    ):
        raise RuntimeError("Expected child JVM is missing at health")
    if pid not in processes:
        return 0
    tree = [pid]
    for parent in tree:
        tree.extend(pid for pid, (ppid, _, _) in processes.items() if ppid == parent)
    return sum(processes[pid][1] for pid in tree)


def stop(proc):
    def send(sig):
        try:
            os.killpg(proc.pid, sig)
        except ProcessLookupError:
            pass

    send(signal.SIGTERM)
    try:
        proc.wait(timeout=10)
    except subprocess.TimeoutExpired:
        pass
    finally:
        send(signal.SIGKILL)
        proc.wait(timeout=5)


def measure(jar, work, probes, compact, payload_dir=None):
    with tempfile.TemporaryDirectory(prefix="server-", dir=work) as directory:
        tmp = Path(directory)
        if payload_dir is None:
            payload_dir = tmp
        with socket.socket() as reserved:
            reserved.bind(("127.0.0.1", 0))
            port = reserved.getsockname()[1]
        env = {key: os.environ[key] for key in ("PATH", "JAVA_HOME", "LANG", "LC_ALL") if key in os.environ}
        env.update(
            HOME=directory,
            TMPDIR=directory,
            MB_DB_TYPE="h2",
            MB_DB_FILE=str(tmp / "appdb"),
            MB_ANON_TRACKING_ENABLED="false",
            MB_CHECK_FOR_UPDATES="false",
            MB_JETTY_HOST="127.0.0.1",
            MB_JETTY_PORT=str(port),
            MB_PLUGINS_DIR=str(tmp / "plugins"),
        )
        log_path = tmp / "server.log"
        with log_path.open("wb") as log:
            start = time.monotonic()
            proc = subprocess.Popen(
                ["java", f"-Djava.io.tmpdir={tmp}", f"-Dcompact.payloadDir={payload_dir}",
                 "-Dcompact.timings=true", "-jar", str(jar)],
                cwd=tmp, env=env, stdout=log, stderr=log, start_new_session=True,
            )
            try:
                peak_rss = 0
                while time.monotonic() - start < 150 and proc.poll() is None:
                    peak_rss = max(peak_rss, process_tree_rss(proc.pid))
                    try:
                        status, _, body = fetch(port, "/api/health")
                        if status == 200 and json.loads(body).get("status") == "ok":
                            break
                    except (OSError, http.client.HTTPException):
                        pass
                    time.sleep(0.25)
                else:
                    raise RuntimeError(f"{jar.name} failed to reach health within 150 s (exit {proc.poll()})")

                elapsed = time.monotonic() - start
                rss = process_tree_rss(proc.pid, require_child=compact)
                if not rss:
                    raise RuntimeError("Expected JVM process tree is missing at health")
                peak_rss = max(peak_rss, rss)
                for path, encoding, expected in probes:
                    status, actual_encoding, body = fetch(port, path, encoding)
                    if (status, actual_encoding, body) != (200, encoding, expected):
                        raise RuntimeError(f"{jar}: {path} ({encoding}) returned HTTP {status}, "
                                           f"{actual_encoding}, {len(body)} bytes; expected {len(expected)}")

                unpack = 0.0
                extracted = 0
                if compact:
                    match = re.search(rb"^Compact EE unpack: ([\d.]+) s, (\d+) bytes$", log_path.read_bytes(), re.M)
                    payload, = payload_dir.glob("compact-ee-*.jar")
                    extracted = payload.stat().st_size
                    if not match or extracted != int(match[2]):
                        raise RuntimeError(f"{jar.name}: missing or inconsistent unpack metrics")
                    unpack = float(match[1])
                return elapsed, peak_rss, unpack, extracted
            except Exception:
                print(log_path.read_text(errors="replace")[-6000:], file=sys.stderr)
                raise
            finally:
                stop(proc)


def tmpfs_skip_reason(root, payload_bytes):
    if sys.platform != "linux":
        return "requires Linux /dev/shm"
    try:
        filesystem = subprocess.check_output(
            ["findmnt", "-n", "-o", "FSTYPE", "--target", str(root)], text=True, timeout=5,
        ).strip()
    except (OSError, subprocess.SubprocessError):
        return "could not verify the /dev/shm filesystem"
    if filesystem != "tmpfs":
        return "/dev/shm is not tmpfs"
    try:
        free = shutil.disk_usage(root).free
        available = re.search(r"^MemAvailable:\s+(\d+) kB$", Path("/proc/meminfo").read_text(), re.M)
    except OSError:
        return "could not read /dev/shm space or available RAM"
    space_needed = payload_bytes + 64 * 1024**2
    if free < space_needed:
        return f"/dev/shm has {free:,} bytes free; needs {space_needed:,}"
    if available is None:
        return "MemAvailable is unavailable"
    # Leave RAM for both JVMs and the rest of the startup workload.
    ram_needed = payload_bytes + 4 * 1024**3
    ram = int(available[1]) * 1024
    if ram < ram_needed:
        return f"MemAvailable is {ram:,} bytes; needs {ram_needed:,}"
    return None


def main(stock, staged):
    stock, staged = (Path(jar).resolve(strict=True) for jar in (stock, staged))
    with zipfile.ZipFile(stock) as reference:
        favicon = reference.read("frontend_client" + FAVICON)
    probes = [(FAVICON, "identity", favicon)]
    print("| Arm | JAR bytes (% stock) | Health (s) | Δ vs stock (s) | Unpack (s) | Extracted JAR bytes | Peak sampled tree RSS (KiB) |", flush=True)
    print("| --- | ---: | ---: | ---: | ---: | ---: | ---: |", flush=True)
    stock_size, staged_size = stock.stat().st_size, staged.stat().st_size
    stock_result = measure(stock, staged.parent, probes, compact=False)
    stock_elapsed = stock_result[0]

    def row(name, size, result):
        elapsed, rss, unpack, extracted = result
        print(f"| {name} | {size:,} ({100 * size / stock_size:.1f}%) | {elapsed:.3f} | "
              f"{elapsed - stock_elapsed:+.3f} | {unpack:.3f} | {extracted:,} | {rss:,} |", flush=True)

    row("Stock", stock_size, stock_result)
    disk = measure(staged, staged.parent, probes, compact=True)
    row("Staged classes-hot (disk)", staged_size, disk)
    root = Path("/dev/shm")
    skip = tmpfs_skip_reason(root, disk[3])
    if skip is None:
        with tempfile.TemporaryDirectory(prefix="compact-ee-", dir=root) as directory:
            ram = measure(staged, staged.parent, probes, compact=True, payload_dir=Path(directory))
        if ram[3] != disk[3]:
            raise RuntimeError("Disk and tmpfs extracted JAR sizes differ")
        row("Staged classes-hot (tmpfs)", staged_size, ram)
        print(f"\nThe tmpfs payload uses {ram[3]:,} bytes of RAM while running, not included in tree RSS.")
    else:
        print(f"\nCompact EE tmpfs skipped: {skip}", flush=True)
    print(f"\nAll responses matched the stock {len(favicon):,}-byte favicon. Fresh H2 DBs, one launch per arm. "
          "Filesystem caches were not cleared. Tree RSS can count shared pages more than once and excludes filesystem cache.")
    if staged_size >= stock_size:
        raise RuntimeError("Classes-hot packing must shrink the stock JAR")


def profile_probes(stock):
    root = "frontend_client"
    with zipfile.ZipFile(stock) as reference:
        names = set(reference.namelist())
        bundles = sorted(name for name in names if name.startswith(root + "/app/")
                         and name.endswith(".js") and name + ".map" in names
                         and name + ".br" in names and name + ".gz" in names)
        probes = [(FAVICON, "identity", reference.read(root + FAVICON))]
        if not bundles:
            print("JS/map probes skipped: no JS bundle has a map and both encoded variants.", flush=True)
            return probes
        bundle = max(bundles, key=lambda name: sum(name + ".map" + suffix in names for suffix in (".gz", ".br")))
        for name in (bundle, bundle + ".map"):
            for encoding, suffix in (("identity", ""), ("gzip", ".gz"), ("br", ".br")):
                if name + suffix in names:
                    probes.append((name[len(root):], encoding, reference.read(name + suffix)))
                else:
                    print(f"HTTP probe skipped: {name[len(root):]} has no {encoding} variant.", flush=True)
        return probes


def profiles(stock, work, staged=None):
    stock = Path(stock).resolve(strict=True)
    work = Path(work).resolve(strict=True)
    candidates = ("medium", "medium-fast", "medium-lean")
    jars = {name: work / name / "staged.jar" for name in candidates}
    jars["Stock"] = stock
    order = ("Stock", *candidates, *reversed(candidates), "Stock")
    if staged is not None:
        jars["Staged classes-hot"] = Path(staged).resolve(strict=True)
        order += ("Staged classes-hot",)
    sizes = {name: jar.stat().st_size for name, jar in jars.items()}
    probes = profile_probes(stock)
    print("\nFresh H2 per launch. Filesystem caches were not cleared. Tree RSS is sampled through health, "
          "can count shared pages twice and excludes filesystem cache. Two launches do not establish startup neutrality.")
    print("\n| Run | Arm | JAR bytes | Reduction | Health (s) | Unpack (s) | Extracted JAR bytes | Peak sampled tree RSS (KiB) |")
    print("| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |", flush=True)
    elapsed = {name: [] for name in jars}
    extracted = {}
    for run, name in enumerate(order, start=1):
        health, rss, unpack, disk = measure(jars[name], work, probes, compact=name != "Stock")
        elapsed[name].append(health)
        reduction = 100 * (1 - sizes[name] / sizes["Stock"])
        print(f"| {run} | {name} | {sizes[name]:,} | {reduction:.1f}% | {health:.3f} | "
              f"{unpack:.3f} | {disk:,} | {rss:,} |", flush=True)
        if extracted.setdefault(name, disk) != disk:
            raise RuntimeError(f"Extracted JAR size changed between {name} launches")

    stock_median = median(elapsed["Stock"])
    print(f"\nStock median to health: {stock_median:.3f} s (bracket spread "
          f"{abs(elapsed['Stock'][0] - elapsed['Stock'][1]):.3f} s).")
    for name in jars:
        if name != "Stock":
            delta = median(elapsed[name]) - stock_median
            print(f"- {name}: {delta:+.3f} s median delta vs stock "
                  f"({'over' if delta > 2 else 'within'} +2 s target in this run).")
    print("\nHTTP parity against stock entries: " + ", ".join(f"{path} ({encoding})" for path, encoding, _ in probes))
    medium, fast, lean = (extracted[name] for name in candidates)
    if not 0 < lean < medium == fast:
        raise RuntimeError(f"Expected 0 < Lean ({lean}) < Medium ({medium}) == Fast ({fast}) extracted bytes")


def terminate(signum, _frame):
    raise SystemExit(128 + signum)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, terminate)
    if sys.argv[1:2] == ["--profiles"]:
        profiles(*sys.argv[2:])
    else:
        main(*sys.argv[1:])
