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


def core_notes(data):
    pos = 0
    while pos + 12 <= len(data):
        namesz, descsz, kind = struct.unpack_from("<III", data, pos)
        name = pos + 12
        desc = name + ((namesz + 3) & ~3)
        pos = desc + ((descsz + 3) & ~3)
        if pos > len(data):
            raise ValueError("truncated core note")
        if data[name:name + namesz] == b"CORE\0":
            yield kind, data[desc:desc + descsz]
    if pos != len(data):
        raise ValueError("truncated core note header")


def file_mappings(data):
    if len(data) < 16:
        raise ValueError("short NT_FILE")
    count, page_size = struct.unpack_from("<QQ", data)
    end = 16 + count * 24
    if not page_size or end > len(data):
        raise ValueError("invalid NT_FILE table")
    paths = data[end:].split(b"\0", count)
    if len(paths) != count + 1 or paths[-1]:
        raise ValueError("invalid NT_FILE paths")
    return [(start, stop, pages * page_size, os.fsdecode(path))
            for (start, stop, pages), path in zip(struct.iter_unpack("<QQQ", memoryview(data)[16:end]), paths)]


def entry_address(data):
    if len(data) % 16:
        raise ValueError("short NT_AUXV")
    entry = None
    for tag, value in struct.iter_unpack("<QQ", data):
        if tag == 0:  # AT_NULL
            return entry
        if tag == 9:  # AT_ENTRY
            entry = value
    raise ValueError("unterminated NT_AUXV")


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


def core_metadata(core):
    # ELF64 little-endian, ET_CORE, EM_X86_64.
    header = core.read(64)
    if (len(header) != 64 or header[:6] != b"\x7fELF\x02\x01"
            or struct.unpack_from("<HH", header, 16) != (4, 62)):
        raise ValueError("invalid core header")
    phoff, _, _, _, phentsize, phnum = struct.unpack_from("<QQIHHH", header, 32)
    if phentsize != 56 or phnum > 16384:
        raise ValueError("invalid core program headers")
    core.seek(phoff)
    headers = core.read(phnum * phentsize)
    if len(headers) != phnum * phentsize:
        raise ValueError("truncated core program headers")
    loads, files, entry = [], [], None
    for kind, _, offset, address, _, stored, size, _ in struct.iter_unpack("<IIQQQQQQ", headers):
        if kind == 1:  # PT_LOAD
            loads.append((address, size, offset, stored))
        elif kind == 4:  # PT_NOTE
            if stored > 16 * 1024 ** 2:
                raise ValueError("oversized core notes")
            core.seek(offset)
            data = core.read(stored)
            if len(data) != stored:
                raise ValueError("truncated core notes")
            for note, desc in core_notes(data):
                if note == 0x46494c45:  # NT_FILE
                    files = file_mappings(desc)
                elif note == 6:  # NT_AUXV
                    entry = entry_address(desc)
    return loads, files, entry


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
    executable = os.environ["JEST_TRACE_EXECUTABLE"]
    core_path = os.environ["JEST_TRACE_CORE"]
    with open(core_path, "rb") as core:
        try:
            loads, files, entry = core_metadata(core)
        except (OSError, ValueError):
            return {"gap": "unreadable-core-notes"}
        if not entry or not any(start <= entry < end and path == executable for start, end, _, path in files):
            return {"gap": "executable-mismatch"}
        main_objfile = gdb.current_progspace().filename
        disk_id = next((obj.build_id for obj in gdb.objfiles() if obj.filename == main_objfile), None)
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
    probe_map = False
    if code > 0:
        try:
            address = int(info["_sifields"]["_sigfault"]["si_addr"])
            fault = location(address, files, loads, executable, probe)
            if probe:
                expected = os.path.join(os.path.dirname(core_path), "probe-map")
                probe_map = any(start <= address < end and path == expected for start, end, _, path in files)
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
            **({"probe_map": probe_map} if probe else {}),
            **({"gap": "no-unwindable-frames"} if not frames else {})}


if __name__ == "__main__":
    import gdb

    with open(os.environ["JEST_TRACE_RESULT"], "w") as result:
        json.dump(collect(gdb), result, separators=(",", ":"))
