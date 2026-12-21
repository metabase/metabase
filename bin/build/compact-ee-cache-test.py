"""Lightweight cache checks: run with JDK 25, zstd and the EE dependency classpath as argv[1]."""

import os
from pathlib import Path
import random
import subprocess
import sys
import tempfile
import zipfile


def run(*args, **kwargs):
    return subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **kwargs)


def check_key(work, dependency):
    clojure = work / "clojure"
    clojure.write_text('#!/bin/sh\nprintf "%s\\n" "$TEST_DEPENDENCY"\n')
    clojure.chmod(0o700)
    env = dict(os.environ, PATH=f"{work}{os.pathsep}{os.environ['PATH']}", TEST_DEPENDENCY=str(dependency))

    def key():
        return run(sys.executable, "bin/build/compact-ee-parallel.py", "--cache-key", str(work),
                   env=env, check=True).stdout.strip()

    original = key()
    assert key() == original
    with zipfile.ZipFile(dependency, "a") as jar:
        jar.comment = b"Different JAR bytes, same filename"
    assert key() != original
    print("Cache key changes when JAR bytes change at the same path")


def check_frames(work, dependency, classpath):
    stock = work / "stock.jar"
    classes = work / "classes"
    classes.mkdir()
    run("javac", "-cp", classpath, "-d", str(classes), "bin/build/CompactEe.java", check=True)
    stock_extra = {
        "META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\r\n\r\n",
        "metabase/core/bootstrap.class": b"bootstrap",
        "frontend_client/app/assets/img/favicon.ico": b"favicon",
    }
    body = random.Random(0).randbytes(64 * 1024)
    deps = {"org/postgresql/Driver.class": body, **{f"dep/Class{i}.class": body for i in range(12)}}
    for path, entries in [(dependency, deps), (stock, {**stock_extra, **deps})]:
        with zipfile.ZipFile(path, "w") as jar:
            for name, data in entries.items():
                entry = zipfile.ZipInfo(name, date_time=(2024, 1, 1, 0, 0, 0))
                jar.writestr(entry, data, compress_type=zipfile.ZIP_DEFLATED)

    def stage(name, *cached):
        stage_dir = work / name
        stage_dir.mkdir()
        (stage_dir / "classpath").write_text(str(dependency))
        (stage_dir / "stock-ready").touch()
        result = run("java", "--enable-native-access=ALL-UNNAMED", "-cp", f"{classes}{os.pathsep}{classpath}",
                     "CompactEe", "stage", str(stock), str(stage_dir), str(classes), *map(str, cached))
        return result, stage_dir

    cold, cold_dir = stage("cold")
    assert cold.returncode == 0, cold.stdout.decode()
    frame = cold_dir / "dependencies.zst"
    warm, warm_dir = stage("warm", frame)
    assert warm.returncode == 0 and b"Classes-hot entry payload and metadata parity" in warm.stdout, warm.stdout.decode()
    assert not (warm_dir / "zstd-start").exists()
    print("Cold frame and warm replay both pass stock parity")

    records = bytearray(run("zstd", "-dcq", str(frame), check=True).stdout)
    assert records[:4] == b"PK\x03\x04"
    records[14] ^= 1  # The local CRC changes while class bytes and replayed central metadata stay the same.
    mismatched = work / "mismatched.zst"
    mismatched.write_bytes(run("zstd", "-cq", input=records, check=True).stdout)
    corrupt = work / "corrupt.zst"
    corrupt.write_bytes(b"not a Zstd frame")
    for name, candidate in [("mismatched", mismatched), ("corrupt", corrupt)]:
        result, stage_dir = stage(name, candidate)
        assert result.returncode != 0, f"Stage accepted {name} cache:\n{result.stdout.decode()}"
        assert not (stage_dir / "staged.jar").exists(), result.stdout.decode()
        print(f"Stage rejects {name} cache before assembling a JAR")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="compact-ee-cache-test-") as directory:
        work = Path(directory)
        dependency = work / "dependency.jar"
        check_frames(work, dependency, sys.argv[1])
        check_key(work, dependency)
