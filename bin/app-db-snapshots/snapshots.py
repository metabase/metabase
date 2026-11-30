import argparse
import gzip
import hashlib
import re
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MANIFEST = ROOT / "test_resources/app_db_snapshots/SHA256SUMS"
CACHE = ROOT / "target/app-db-snapshots/cache"
BUCKET = "metabase-ci-infra"
CDN = "https://d3rmfk6uwjyg5s.cloudfront.net"
SQL_PATH = re.compile(r"v[0-9]+/[a-z0-9_]+\.sql")


def checksum(data):
    return hashlib.sha256(data).hexdigest()


def object_key(name, digest):
    version, file = name.split("/")
    return f"app-db-snapshots/{version}/{digest}/{file}.gz"


def download(key):
    result = subprocess.run(
        ["curl", "--fail", "--silent", "--show-error", "--retry", "2",
         "--connect-timeout", "10", "--max-time", "60", f"{CDN}/{key}"],
        stdout=subprocess.PIPE,
    )
    if result.returncode == 0:
        return result.stdout
    return subprocess.check_output(["aws", "s3", "cp", f"s3://{BUCKET}/{key}", "-", "--only-show-errors"])


def fetch(cache, name, digest):
    if not SQL_PATH.fullmatch(name) or not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise ValueError(f"Invalid snapshot pin: {digest} {name}")
    path = cache / digest / name
    if path.is_file() and checksum(path.read_bytes()) == digest:
        return path
    sql = gzip.decompress(download(object_key(name, digest)))
    if checksum(sql) != digest:
        raise ValueError(f"Snapshot checksum mismatch for {name}, expected {digest}")
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent) as directory:
        temp = Path(directory) / "download"
        temp.write_bytes(sql)
        temp.replace(path)
    return path


def fetch_pinned(name):
    entries = (line.split() for line in MANIFEST.read_text().splitlines())
    pins = {path: digest for digest, path in entries}
    for path in ([name] if name else pins):
        print(fetch(CACHE, path, pins[path]))


def upload(name, digest, sql, body):
    key = object_key(name, digest)
    body.write_bytes(gzip.compress(sql, mtime=0))
    result = subprocess.run(
        ["aws", "s3api", "put-object", "--bucket", BUCKET, "--key", key, "--body", str(body),
         "--content-type", "application/gzip", "--if-none-match", "*"],
        capture_output=True, text=True,
    )
    if result.returncode:
        if "(PreconditionFailed)" in result.stderr:
            previous = subprocess.check_output(["aws", "s3", "cp", f"s3://{BUCKET}/{key}", "-"])
            if checksum(gzip.decompress(previous)) == digest:
                return
        raise RuntimeError(f"Could not publish {key}: {result.stderr.strip()}")


def publish(directory):
    files = sorted(directory.glob("v*/*.sql"))
    if not files:
        raise ValueError(f"No snapshot SQL in {directory}")
    pins = []
    with tempfile.TemporaryDirectory() as temp:
        for file in files:
            name = file.relative_to(directory).as_posix()
            sql = file.read_bytes()
            if not SQL_PATH.fullmatch(name) or not sql:
                raise ValueError(f"Invalid snapshot: {file}")
            digest = checksum(sql)
            upload(name, digest, sql, Path(temp) / "snapshot.gz")
            pins.append(f"{digest}  {name}\n")
    sys.stdout.writelines(pins)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Fetch or publish app DB test snapshots")
    commands = parser.add_subparsers(dest="command", required=True)
    reader = commands.add_parser("fetch")
    reader.add_argument("name", nargs="?", help="Fetch one version/flavor.sql, or all when omitted")
    commands.add_parser("publish", help="Publish the generated SQL files")
    args = parser.parse_args()
    if args.command == "fetch":
        fetch_pinned(args.name)
    else:
        publish(ROOT / "target/app-db-snapshots/generated")
