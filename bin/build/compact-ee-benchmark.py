import http.client
import json
import os
from pathlib import Path
import re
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


def measure(jar, work, expected_favicon, compact):
    with tempfile.TemporaryDirectory(prefix="server-", dir=work) as directory:
        tmp = Path(directory)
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
                ["java", f"-Djava.io.tmpdir={tmp}", f"-Dcompact.payloadDir={tmp}",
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
                    payload, = tmp.glob("compact-ee-*.jar")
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


def main(stock, full, lazy):
    stock, full, lazy = (Path(jar).resolve(strict=True) for jar in (stock, full, lazy))
    with zipfile.ZipFile(stock) as reference:
        favicon = reference.read("frontend_client" + FAVICON)
    print("| Arm | JAR bytes (% stock) | Health (s) | Δ vs stock (s) | Unpack (s) | Extracted JAR bytes | Tree RSS at health (KiB) |", flush=True)
    print("| --- | ---: | ---: | ---: | ---: | ---: | ---: |", flush=True)
    sizes = {}
    for name, jar in (("Stock", stock), ("Full disk", full), ("Classes-hot", lazy)):
        elapsed, rss, unpack, extracted = measure(jar, full.parent, favicon, jar != stock)
        sizes[name] = extracted
        if jar == stock:
            stock_elapsed = elapsed
        size = jar.stat().st_size
        print(f"| {name} | {size:,} ({100 * size / stock.stat().st_size:.1f}%) | {elapsed:.3f} | "
              f"{elapsed - stock_elapsed:+.3f} | {unpack:.3f} | {extracted:,} | {rss:,} |", flush=True)
    print(f"\nAll responses matched the stock {len(favicon):,}-byte favicon. Fresh disk files and H2 DBs, one launch per arm. "
          "Filesystem caches were not cleared. Tree RSS can count shared pages more than once and excludes filesystem cache.")
    if lazy.stat().st_size >= stock.stat().st_size or sizes["Classes-hot"] >= sizes["Full disk"]:
        raise RuntimeError("Classes-hot packing must reduce stock JAR size and full-disk extracted bytes")


def terminate(signum, _frame):
    raise SystemExit(128 + signum)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, terminate)
    main(*sys.argv[1:])
