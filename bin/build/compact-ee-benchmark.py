import http.client
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import zipfile


FAVICON = "/app/assets/img/favicon.ico"


def fetch(port, path):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        connection.request("GET", path, headers={"Accept-Encoding": "identity"})
        response = connection.getresponse()
        return response.status, response.read()
    finally:
        connection.close()


def process_tree_rss(pid, compact):
    output = subprocess.check_output(["ps", "-e", "-o", "pid=,ppid=,rss=,comm="], text=True, timeout=5)
    rows = [line.split(maxsplit=3) for line in output.splitlines()]
    processes = {int(pid): (int(parent), int(rss), Path(command).name) for pid, parent, rss, command in rows}
    if pid not in processes or (compact and not any(
        parent == pid and command == "java" for parent, _, command in processes.values()
    )):
        raise RuntimeError("Expected JVM process tree is missing at health")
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


def measure(jar, work, expected_favicon, compact, payload_dir=None):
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
                while time.monotonic() - start < 150 and proc.poll() is None:
                    try:
                        status, body = fetch(port, "/api/health")
                        if status == 200 and json.loads(body).get("status") == "ok":
                            break
                    except (OSError, http.client.HTTPException):
                        pass
                    time.sleep(0.25)
                else:
                    raise RuntimeError(f"{jar.name} failed to reach health within 150 s (exit {proc.poll()})")

                elapsed = time.monotonic() - start
                rss = process_tree_rss(proc.pid, compact)
                status, body = fetch(port, FAVICON)
                if status != 200 or body != expected_favicon:
                    raise RuntimeError(f"{jar.name}: favicon returned HTTP {status}, {len(body)} bytes")

                unpack = 0.0
                extracted = 0
                if compact:
                    match = re.search(rb"^Compact EE unpack: ([\d.]+) s, (\d+) bytes$", log_path.read_bytes(), re.M)
                    payload, = payload_dir.glob("compact-ee-*.jar")
                    extracted = payload.stat().st_size
                    if not match or extracted != int(match[2]):
                        raise RuntimeError(f"{jar.name}: missing or inconsistent unpack metrics")
                    unpack = float(match[1])
                return elapsed, rss, unpack, extracted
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
    print("| Arm | JAR bytes (% stock) | Health (s) | Δ vs stock (s) | Unpack (s) | Extracted JAR bytes | Tree RSS at health (KiB) |", flush=True)
    print("| --- | ---: | ---: | ---: | ---: | ---: | ---: |", flush=True)
    stock_size, staged_size = stock.stat().st_size, staged.stat().st_size
    stock_result = measure(stock, staged.parent, favicon, compact=False)
    stock_elapsed = stock_result[0]

    def row(name, size, result):
        elapsed, rss, unpack, extracted = result
        print(f"| {name} | {size:,} ({100 * size / stock_size:.1f}%) | {elapsed:.3f} | "
              f"{elapsed - stock_elapsed:+.3f} | {unpack:.3f} | {extracted:,} | {rss:,} |", flush=True)

    row("Stock", stock_size, stock_result)
    disk = measure(staged, staged.parent, favicon, compact=True)
    row("Staged classes-hot (disk)", staged_size, disk)
    root = Path("/dev/shm")
    skip = tmpfs_skip_reason(root, disk[3])
    if skip is None:
        with tempfile.TemporaryDirectory(prefix="compact-ee-", dir=root) as directory:
            ram = measure(staged, staged.parent, favicon, compact=True, payload_dir=Path(directory))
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


def terminate(signum, _frame):
    raise SystemExit(128 + signum)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, terminate)
    main(*sys.argv[1:])
