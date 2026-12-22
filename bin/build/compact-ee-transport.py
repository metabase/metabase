"""Pack and restore trusted JARs for the compact EE CI experiment."""

import argparse
import mmap
import os
import struct
import subprocess
import zipfile


SKIP = (".gz", ".br", ".png")
LITERAL = 0xFFFFFFFF


def group(name):
    if name.endswith(".class"):
        return "0" if name.startswith(("metabase/", "metabase_enterprise/")) else "1"
    return name.rsplit(".", 1)[-1]


def manifest(stock):
    with open(stock, "rb") as file, zipfile.ZipFile(file) as jar, mmap.mmap(
        file.fileno(), 0, access=mmap.ACCESS_READ
    ) as data:
        entries = sorted(jar.infolist(), key=lambda entry: entry.header_offset)
        spans = bytearray(struct.pack("<II", len(data), sum(e.compress_size > 0 for e in entries)))
        payloads = []
        previous_end = 0
        for entry in entries:
            header = entry.header_offset
            if not previous_end <= header <= len(data) - 30 or data[header : header + 4] != b"PK\x03\x04":
                raise ValueError("Invalid ZIP local header")
            # zipfile provides ZIP64 sizes and header offsets, but not payload offsets.
            name_size, extra_size = struct.unpack_from("<HH", data, header + 26)
            offset = header + 30 + name_size + extra_size
            size = entry.compress_size
            previous_end = offset + size
            if previous_end > jar.start_dir:
                raise ValueError("Invalid ZIP payload span")
            if size:
                spans.extend(struct.pack("<II", offset, size))
                name = entry.filename
                plain = entry.file_size
                if entry.compress_type != zipfile.ZIP_DEFLATED or name.endswith(SKIP) or plain >= LITERAL:
                    plain = LITERAL
                payloads.append((group(name), name, len(payloads), plain))
        for _, _, index, plain in sorted(payloads):
            spans.extend(struct.pack("<II", index, plain))
        return spans


def pack(native, stock, output):
    spans = manifest(stock)
    with subprocess.Popen(
        ["zstd", "-q", "-10", "--long=27", "-T4", "-c"], stdin=subprocess.PIPE, stdout=output
    ) as zstd:
        try:
            subprocess.run([native, "pack", stock], input=spans, stdout=zstd.stdin, check=True)
        finally:
            zstd.stdin.close()
        if zstd.wait():
            raise RuntimeError("Zstd encode failed")
    os.fsync(output.fileno())


def restore(native, archive, output):
    with open(archive, "rb") as source, subprocess.Popen(
        ["zstd", "-dqc"], stdin=source, stdout=subprocess.PIPE
    ) as zstd:
        try:
            subprocess.run([native, "restore"], stdin=zstd.stdout, stdout=output, check=True)
        finally:
            zstd.stdout.close()
        if zstd.wait():
            raise RuntimeError("Zstd decode failed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("pack", "restore"))
    parser.add_argument("source")
    parser.add_argument("output")
    args = parser.parse_args()
    native = os.environ["COMPACT_NATIVE"]
    with open(args.output, "x+b") as output:
        try:
            operation = pack if args.mode == "pack" else restore
            operation(native, args.source, output)
        except BaseException:
            os.unlink(args.output)
            raise


if __name__ == "__main__":
    main()
