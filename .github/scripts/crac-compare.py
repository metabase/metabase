#!/usr/bin/env python3
"""Temporary: run `EE App DB Tests (Part 1)` in one of several ways, and measure each in the same manner.

    crac-compare.py MODE RUN CLOJURE_ARGUMENT...
    crac-compare.py --table FILE...

MODE is `today`, `copies-2` or `copies-3`. Prints one line for each measurement, and writes them to
target/compare/measurements.txt, beside the samples they come from:

    MEASURE mode=copies-2 run=1 name=tests_seconds copy=1 value=812.3

All times come from /proc/uptime, or from the JVM's monotonic clock. Exits as the tests do.
"""
import glob, hashlib, os, re, signal, statistics, subprocess, sys, threading, time
import xml.etree.ElementTree as ET

ALIASES = "dev:ci:test:ee:ee-dev"
LIMIT_SECONDS = 3000
OUT = "target/compare"


def uptime():
    with open("/proc/uptime") as file:
        return float(file.read().split()[0])


# One unit of the CPU benchmark: a fixed amount of work for an interpreter, about 1 s.
BENCHMARK = """
import sys
for _ in range(int(sys.argv[1])):
    table, total = {}, 0
    for i in range(1_500_000):
        key = (i * 7919) % 100_003
        table[key] = table.get(key, 0) + i
        total ^= hash((key, i))
"""


def benchmark(threads, units):
    started = uptime()
    # processes, since Python's threads do not run at the same time
    workers = [subprocess.Popen([sys.executable, "-c", BENCHMARK, str(units)]) for _ in range(threads)]
    for worker in workers:
        if worker.wait() != 0:
            raise RuntimeError("the benchmark failed")
    return uptime() - started


def key_values(path):
    with open(path) as file:
        return {line.split(":")[0]: int(line.split()[1]) // 1024
                for line in file if line.rstrip().endswith("kB") and ":" in line}


def descendants(root):
    """The processes that `root` started, directly or not. Not found by name: a JVM with CRaC is called `exe`."""
    children = {}
    for path in glob.glob("/proc/[0-9]*/stat"):
        try:
            with open(path) as file:
                parent = int(file.read().rpartition(")")[2].split()[1])
        except OSError:  # it has exited
            continue
        children.setdefault(parent, []).append(int(path.split("/")[2]))
    found, left = [], [root]
    while left:
        found.append(left.pop())
        left += children.get(found[-1], [])
    return found


def tests_memory(root):
    """MB of `root` and its descendants. PSS divides a page among the processes that map it, so sums count it once."""
    totals = {"Pss": 0, "Pss_Anon": 0, "Pss_File": 0, "Pss_Shmem": 0}
    for process in descendants(root):
        try:
            rollup = key_values(f"/proc/{process}/smaps_rollup")
        except OSError:  # it has exited
            continue
        for name in totals:
            totals[name] += rollup.get(name, 0)
    return totals


class Sampler(threading.Thread):
    def __init__(self, root):
        super().__init__(daemon=True)
        self.root = root
        self.samples = []
        self.done = threading.Event()

    def sample(self, with_pss):
        with open("/proc/stat") as file:
            # user nice system idle iowait irq softirq steal
            ticks = [int(n) for n in file.readline().split()[1:9]]
        memory = key_values("/proc/meminfo")
        sample = {"at": uptime(), "ticks": ticks,
                  **{name: memory[name] for name in ("MemAvailable", "MemFree", "AnonPages", "Cached", "Mapped")}}
        if with_pss:
            sample.update(tests_memory(self.root))
        self.samples.append(sample)

    def run(self):
        count = 0
        while not self.done.is_set():
            try:
                self.sample(with_pss=count % 10 == 0)
            except Exception as e:  # a measurement must not stop the tests
                print(f"[compare] no sample: {e!r}", flush=True)
            count += 1
            self.done.wait(1)


def cpu_use(samples):
    first, last = samples[0]["ticks"], samples[-1]["ticks"]
    user, nice, system, idle, iowait, irq, softirq, steal = [b - a for a, b in zip(first, last)]
    total = max(1, user + nice + system + idle + iowait + irq + softirq + steal)
    return {"cpu_busy_percent": 100 * (user + nice + system + irq + softirq) / total,
            "cpu_iowait_percent": 100 * iowait / total,
            "cpu_steal_percent": 100 * steal / total}


def cpu_model():
    with open("/proc/cpuinfo") as file:
        return next((line.split(":")[1].strip() for line in file if line.startswith("model name")), "unknown")


def tests_in_reports():
    """The count of the tests in the JUnit reports, how many ran more than once, and a digest of their names."""
    names = []
    for path in glob.glob("target/junit/**/*.xml", recursive=True):
        names += [f'{case.get("classname")}/{case.get("name")}' for case in ET.parse(path).iter("testcase")]
    digest = hashlib.sha256("\n".join(sorted(set(names))).encode()).hexdigest()[:12]
    return len(names), len(names) - len(set(names)), digest


def main(mode, run, test_args):
    os.makedirs(OUT, exist_ok=True)
    measurements = open(f"{OUT}/measurements.txt", "w")

    def measure(name, value, copy="-"):
        value = f"{value:.1f}" if isinstance(value, float) else str(value).replace(" ", "_")
        line = f"MEASURE mode={mode} run={run} name={name} copy={copy} value={value}"
        print(line, flush=True)
        measurements.write(line + "\n")
        measurements.flush()

    measure("cpu_model", cpu_model())
    measure("cpu_count", os.cpu_count())
    measure("memory_total_mb", key_values("/proc/meminfo")["MemTotal"])
    measure("benchmark_1_thread_seconds", benchmark(1, 5))
    measure("benchmark_4_threads_seconds", benchmark(4, 5))

    environment = dict(os.environ)
    if mode == "today":
        command = ["timeout", "--kill-after=30", str(LIMIT_SECONDS), "clojure", f"-X:{ALIASES}", *test_args]
    else:
        command = [".github/scripts/run-backend-test-copies.sh", *test_args]
        environment.update(CLOJURE_ALIASES=ALIASES, TEST_COPIES=mode.split("-")[1],
                           TEST_LIMIT_SECONDS=str(LIMIT_SECONDS))

    started = uptime()
    tests = subprocess.Popen(command, env=environment, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             text=True, errors="replace")
    # The copies script must get to delete its image when the job is cancelled.
    for number in (signal.SIGINT, signal.SIGTERM):
        signal.signal(number, lambda *_: tests.send_signal(signal.SIGTERM))
    sampler = Sampler(tests.pid)
    sampler.start()

    found = tests_started = None
    ran = {}
    for line in tests.stdout:
        now = uptime()
        sys.stdout.write(line)
        sys.stdout.flush()
        name = re.match(r"\[copy-(\d+)\] ", line)
        text = re.sub(r"^\[[\w-]+\] ", "", line)
        if not name and found is None and text.startswith("Finding tests took "):
            found = now
        if tests_started is None and (line.startswith("[job] All copies are running")
                                      or (mode == "today" and re.match(r"Running \d+ tests$", text))):
            tests_started = now
        # the JVM's own count, by its monotonic clock
        if finished := re.match(r"Ran (\d+) tests in ([\d.]+) seconds", text):
            ran[name[1] if name else "1"] = (int(finished[1]), float(finished[2]), now)
    exit_code = tests.wait()
    ended = uptime()
    sampler.done.set()
    sampler.join(5)

    measure("exit_code", exit_code)
    measure("total_seconds", ended - started)
    if found:
        measure("load_seconds", found - started)
    if found and tests_started:
        measure("from_loaded_to_tests_seconds", tests_started - found)
    for copy, (count, seconds, _) in sorted(ran.items()):
        measure("tests_seconds", seconds, copy)
        measure("tests_ran", count, copy)
    measure("tests_ran_in_all", sum(count for count, _, _ in ran.values()))
    in_reports, repeated, digest = tests_in_reports()
    measure("tests_in_reports", in_reports)
    measure("tests_repeated", repeated)
    measure("tests_digest", digest)

    # While only some copies still run, the machine is less busy, so that time counts apart.
    first_end = min((at for _, _, at in ran.values()), default=ended)
    last_end = max((at for _, _, at in ran.values()), default=ended)
    phases = {"load": (started, found or ended)}
    if tests_started:
        phases["tests"] = (tests_started, last_end)
        if len(ran) > 1:
            phases["tests_until_first_copy_ends"] = (tests_started, first_end)
    for phase, (start, end) in phases.items():
        samples = [s for s in sampler.samples if start <= s["at"] <= end]
        if len(samples) < 2:
            continue
        for name, value in cpu_use(samples).items():
            measure(f"{phase}_{name}", value)
        lowest = min(samples, key=lambda s: s["MemAvailable"])
        measure(f"{phase}_least_available_mb", lowest["MemAvailable"])
        measure(f"{phase}_anon_pages_mb_at_that_time", lowest["AnonPages"])
        with_pss = [s for s in samples if "Pss" in s]
        for name in ("Pss", "Pss_Anon", "Pss_File", "Pss_Shmem"):
            if with_pss:
                measure(f"{phase}_peak_{name.lower()}_mb", max(s[name] for s in with_pss))
        if with_pss:
            peak = max(with_pss, key=lambda s: s["Pss"])
            measure(f"{phase}_pss_anon_mb_at_peak_pss", peak["Pss_Anon"])
            measure(f"{phase}_pss_file_mb_at_peak_pss", peak["Pss_File"])
            measure(f"{phase}_available_mb_at_peak_pss", peak["MemAvailable"])
    with open(f"{OUT}/samples.txt", "w") as file:
        file.writelines(f"{sample}\n" for sample in sampler.samples)
    return exit_code if exit_code >= 0 else 128 - exit_code


def table(paths):
    """A Markdown table of all jobs. Fails if they did not all run the same tests."""
    values, jobs, names = {}, set(), []
    for path in paths:
        with open(path) as file:
            for line in file:
                fields = dict(field.split("=", 1) for field in line.split()[1:])
                job = (fields["mode"], fields["run"])
                name = fields["name"] + ("" if fields["copy"] == "-" else f' (copy {fields["copy"]})')
                jobs.add(job)
                values[job, name] = fields["value"]
                if name not in names:
                    names.append(name)
    modes = ["today", "copies-2", "copies-3"]
    jobs = sorted(jobs, key=lambda job: (modes.index(job[0]), job[1]))
    print("| | " + " | ".join(f"{mode} #{run}" for mode, run in jobs) + " |")
    print("|---" * (len(jobs) + 1) + "|")
    for name in names:
        print(f"| {name} | " + " | ".join(values.get((job, name), "") for job in jobs) + " |")
    print("\nMedian total_seconds: " + ", ".join(
        f"{mode} {statistics.median(totals):.0f}" for mode in modes
        if (totals := [float(values[job, 'total_seconds']) for job in jobs
                       if job[0] == mode and (job, "total_seconds") in values])))
    different = {tuple(values.get((job, name)) for name in ("tests_ran_in_all", "tests_digest")) for job in jobs}
    print(f"\nJobs with measurements: {len(jobs)}. All ran the same tests: {len(different) == 1}")
    return 0 if len(different) == 1 else 1


if __name__ == "__main__":
    if sys.argv[1] == "--table":
        sys.exit(table(sys.argv[2:]))
    sys.exit(main(sys.argv[1], sys.argv[2], sys.argv[3:]))
