import json
import os
import re
import struct


MODULES = {"libc.so.6", "libpthread.so.0", "libm.so.6", "libstdc++.so.6",
           "libgcc_s.so.1", "ld-linux-x86-64.so.2", "libnode.so"}
IDENTIFIER = re.compile(r"[A-Za-z_][A-Za-z0-9_]*(?:::[A-Za-z_][A-Za-z0-9_]*)*")


def symbol(name):
    # Do not render frames: even a normal GDB backtrace can print argument values.
    return name if name and len(name) <= 120 and IDENTIFIER.fullmatch(name) else "unknown"


def mappings(text):
    for line in text.splitlines():
        fields = line.split(None, 4)
        if len(fields) != 5 or not all(re.fullmatch(r"0x[0-9a-fA-F]+", s) for s in fields[:4]):
            continue
        start, end, _, offset = (int(s, 16) for s in fields[:4])
        path = re.sub(r"^[r-][w-][x-][ps-]\s+", "", fields[4])
        yield start, end, offset, path


def location(address, files, loads, executable, probe):
    for start, end, offset, path in files:
        if not start <= address < end:
            continue
        base = os.path.basename(path)
        if path == executable:
            module = "python-probe" if probe else "node"
        elif "/.swc/" in path or "/swc-plugin-cache/" in path:
            module = "swc-plugin-cache"
        elif "/@swc/" in path and base.endswith(".node"):
            module = "swc-native"
        elif path.startswith(("/dev/shm/", "/memfd:", "/SYSV", "/dev/zero (deleted)")):
            module = "shared-memory"
        else:
            module = base if base in MODULES else "other-file"
        return {"module": module, "file_offset": offset + address - start}
    if not loads:
        return {"module": "unknown"}
    return {"module": "anonymous" if any(start <= address < start + size
                                         for start, size, _, _ in loads) else "unmapped"}


def core_loads(core):
    # This experiment uses the x86-64 Ubuntu runner's ELF64 little-endian cores.
    header = core.read(64)
    if header[:6] != b"\x7fELF\x02\x01" or len(header) != 64:
        return
    phoff, _, _, _, phentsize, phnum = struct.unpack_from("<QQIHHH", header, 32)
    if phentsize != 56 or phnum > 16384:
        return
    core.seek(phoff)
    for _ in range(phnum):
        entry = core.read(56)
        if len(entry) != 56:
            return
        kind, _, offset, address, _, stored, size, _ = struct.unpack("<IIQQQQQQ", entry)
        if kind == 1:  # PT_LOAD
            yield address, size, offset, stored


def recorded_build_id(core, loads, base):
    # Read only an ELF header page backed by the core, never GDB's file fallback.
    for address, _, offset, stored in loads:
        if address != base or not stored:
            continue
        core.seek(offset)
        page = core.read(min(4096, stored))
        if not page.startswith(b"\x7fELF"):
            return None
        for match in re.finditer(b"\x04\0\0\0(.)(?:\0){3}\x03\0\0\0GNU\0", page):
            size = match[1][0]
            if match.start() % 4 == 0 and 16 <= size <= 64 and match.end() + size <= len(page):
                return page[match.end():match.end() + size].hex()
    return None


def collect(gdb):
    executable = gdb.current_progspace().filename
    files = list(mappings(gdb.execute("info proc mappings", to_string=True)))
    entry = re.search(r"\bAT_ENTRY\b[^\n]*\b(0x[0-9a-f]+)\s*$",
                      gdb.execute("info auxv", to_string=True), re.MULTILINE)
    if not entry or not any(start <= int(entry[1], 16) < end and path == executable
                            for start, end, _, path in files):
        return {"gap": "executable-mismatch"}

    with open(os.environ["JEST_TRACE_CORE"], "rb") as core:
        loads = list(core_loads(core))
        disk_id = next((obj.build_id for obj in gdb.objfiles() if obj.filename == executable), None)
        base = next((start for start, _, offset, path in files if offset == 0 and path == executable), None)
        core_id = recorded_build_id(core, loads, base) if base is not None else None
    if disk_id and core_id and disk_id != core_id:
        return {"gap": "build-id-mismatch"}

    info = gdb.parse_and_eval("$_siginfo")
    if int(info["si_signo"]) != 7:
        return {"gap": "not-sigbus"}
    code = int(info["si_code"])
    probe = os.environ["JEST_TRACE_PROBE"] == "1"
    fault = {"module": "not-synchronous"}
    if code > 0:
        try:
            address = int(info["_sifields"]["_sigfault"]["si_addr"])
            fault = location(address, files, loads, executable, probe)
        except (gdb.error, TypeError):
            fault = {"module": "address-unavailable"}
    frames = []
    # GDB selects the faulting thread when it loads a Linux signal core.
    frame = gdb.newest_frame()
    while frame is not None and len(frames) < 16:
        try:
            frames.append({"symbol": symbol(frame.name()),
                           **location(frame.pc(), files, loads, executable, probe)})
            frame = frame.older()
        except gdb.error:
            break
    return {"si_code": code, "fault": fault, "stack": frames,
            "executable_check": "build-id" if disk_id and core_id else "mapping",
            **({"gap": "no-unwindable-frames"} if not frames else {})}


if __name__ == "__main__":
    import gdb

    with open(os.environ["JEST_TRACE_RESULT"], "w") as result:
        json.dump(collect(gdb), result, separators=(",", ":"))
