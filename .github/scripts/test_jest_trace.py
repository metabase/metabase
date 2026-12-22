import contextlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import jest_trace as trace
import jest_trace_gdb as native


class JestTraceTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(dir=Path.cwd())
        self.addCleanup(temporary.cleanup)
        self.work = Path(temporary.name)

    def test_non_runner_passes_through_output_and_exit_status(self):
        helper = Path(trace.__file__).resolve()
        for child, status in [("print('test stdout')", 0), ("raise SystemExit(17)", 17),
                              ("import os, signal; os.kill(os.getpid(), signal.SIGTERM)", 143)]:
            with self.subTest(status=status):
                run = subprocess.run([sys.executable, "-B", helper, sys.executable, "-c", child],
                                     env={}, capture_output=True, text=True)
                self.assertEqual(run.returncode, status)
                self.assertEqual(run.stderr, "")
                self.assertIn('gap":"ineligible-runner"', run.stdout)
                if status == 0:
                    self.assertIn("test stdout\n", run.stdout)

    def test_restores_pattern_and_preserves_jest_status_with_a_missing_probe(self):
        def setting(value):
            events.append(("set", value))
            return True

        def jest(_command, *, core, sample):
            events.append(("run", core))
            return 17

        events = []
        with patch.object(trace, "GDB", Path(sys.executable)), patch.object(trace, "read", return_value="previous\n"), \
                patch.object(trace.shutil, "disk_usage", return_value=type("Disk", (), {"free": 3 * trace.CORE_LIMIT})()), \
                patch.object(trace, "set_pattern", side_effect=setting), patch.object(trace, "run", side_effect=jest), \
                patch.object(trace, "probe_core", side_effect=OSError("private path")), \
                contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(trace.trace(["jest"], self.work), 17)
        self.assertEqual(events, [("set", str(self.work / "core.%p.%t.%s")),
                                  ("set", "previous"), ("run", False)])
        self.assertIn("probe-unavailable", output.getvalue())
        self.assertNotIn("private path", output.getvalue())

    def test_collection_failure_cannot_turn_a_passing_trial_red(self):
        events = []
        with patch.object(trace, "GDB", Path(sys.executable)), patch.object(trace, "read", return_value="previous\n"), \
                patch.object(trace.shutil, "disk_usage", return_value=type("Disk", (), {"free": 3 * trace.CORE_LIMIT})()), \
                patch.object(trace, "set_pattern", side_effect=lambda value: events.append(value) or True), \
                patch.object(trace, "probe_core"), patch.object(trace, "run", return_value=0) as run, \
                patch.object(trace, "collect", side_effect=OSError("private path")), \
                contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(trace.trace(["jest"], self.work), 0)
        self.assertTrue(run.call_args.kwargs["core"])
        self.assertEqual(events, [str(self.work / "core.%p.%t.%s"), "previous"])
        self.assertIn("collection-unavailable", output.getvalue())
        self.assertNotIn("private path", output.getvalue())

    def test_missing_gdb_is_installed_before_the_probe_and_jest(self):
        gdb = self.work / "gdb"
        events = []

        def apt(command, **kwargs):
            events.append(command)
            self.assertLessEqual(kwargs["timeout"], 70)
            for stream in ("stdin", "stdout", "stderr"):
                self.assertEqual(kwargs[stream], subprocess.DEVNULL)
            if "install" in command:
                gdb.touch()
            return subprocess.CompletedProcess(command, 0)

        with patch.object(trace, "GDB", gdb), patch.object(trace, "read", return_value="previous\n"), \
                patch.object(trace.shutil, "disk_usage", return_value=type("Disk", (), {"free": 3 * trace.CORE_LIMIT})()), \
                patch.object(trace.subprocess, "run", side_effect=apt), \
                patch.object(trace, "set_pattern", return_value=True), \
                patch.object(trace, "probe_core", side_effect=lambda _path: events.append("probe")), \
                patch.object(trace, "run", side_effect=lambda *_args, **_: events.append("jest") or 17) as jest, \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(trace.trace(["jest"], self.work), 17)
        self.assertEqual(len(events), 4)
        self.assertEqual(events[0][-1], "update")
        self.assertEqual(events[1][-4:], ["install", "-y", "--no-install-recommends", "gdb"])
        self.assertEqual(events[2:], ["probe", "jest"])
        self.assertTrue(jest.call_args.kwargs["core"])

    def test_install_failure_preserves_status_and_keeps_memory_sampling(self):
        with patch.object(trace, "GDB", self.work / "gdb"), patch.object(trace, "read", return_value="previous\n"), \
                patch.object(trace.shutil, "disk_usage", return_value=type("Disk", (), {"free": 3 * trace.CORE_LIMIT})()), \
                patch.object(trace.subprocess, "run", side_effect=subprocess.TimeoutExpired("private command", 1)) as apt, \
                patch.object(trace, "set_pattern") as pattern, patch.object(trace, "probe_core") as probe, \
                patch.object(trace, "run", return_value=17) as jest, contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(trace.trace(["jest"], self.work), 17)
        apt.assert_called()
        pattern.assert_not_called()
        probe.assert_not_called()
        self.assertFalse(jest.call_args.kwargs["core"])
        self.assertIsInstance(jest.call_args.kwargs["sample"], trace.Samples)
        self.assertIn("gdb-install-failed", output.getvalue())
        self.assertNotIn("private command", output.getvalue())

    def test_reported_worker_memory_survives_missing_matching_core(self):
        samples = trace.Samples()
        samples.nodes = {12: object(), 14: object()}
        last = {"ms": 5800, "rss_kib": 200, "hwm_kib": 240, "available_kib": 1200, "cgroup_bytes": 9000}
        exit_sample = {"ms": 5950, "available_kib": 1000, "cgroup_bytes": 10000}
        samples.rows = {12: [(99.90, last)]}
        samples.peaks = {12: 240}
        samples.exits = {12: exit_sample}
        for index, core in enumerate((None, "core.14.100.7", "core.12.100.7")):
            with self.subTest(core=core):
                directory = self.work / str(index)
                directory.mkdir()
                if core:
                    (directory / core).touch()
                with patch.object(trace, "completed", side_effect=lambda pid: pid == 14), \
                        patch.object(trace, "inspect_core", return_value={"gap": "unreadable-core"}), \
                        contextlib.redirect_stdout(io.StringIO()) as output:
                    trace.collect(directory, samples, {12: "contracts"})
                workers = [json.loads(line.split(": ", 1)[1]) for line in output.getvalue().splitlines()
                           if line.startswith("Jest native trace worker: ")]
                worker = next(entry for entry in workers if entry.get("pid") == 12)
                self.assertEqual(worker["correlation"], "contracts")
                self.assertEqual(worker["last_sample"], last)
                self.assertEqual(worker["worker_exit_observed"], exit_sample)
                self.assertEqual(worker["peak_kib"], 240)
                self.assertEqual(worker["gap"], "no-matching-completed-core")

    def test_only_matching_sigbus_pid_uses_contracts_label_and_fault_memory(self):
        def result(pid, name, signal="SIGBUS"):
            return {"name": str(name), "status": "failed", "message": (
                f"\x1b[31mA jest worker process (pid={pid}) was terminated by another process: "
                f"signal={signal}, secret details\x1b[39m")}

        report = self.work / "report"
        report.write_text(json.dumps({"testResults": [result(12, trace.CONTRACTS),
                                                      result(13, trace.CONTRACTS, "SIGKILL"),
                                                      result(14, "some-other-suite")]}))
        samples = trace.Samples()
        samples.nodes = {12: object(), 13: object(), 14: object()}
        samples.rows = {12: [(98.80, {"rss_kib": 125}), (99.90, {"rss_kib": 200}), (100.10, {"rss_kib": 240})]}
        samples.peaks = {12: 240}
        samples.exits = {12: {"available_kib": 1000, "cgroup_bytes": 10000}}
        for name in ("core.13.99.7", "core.12.100.7", "core.14.90.11", "core.999.89.7"):
            (self.work / name).touch()
        with patch.object(trace, "completed", return_value=True), \
                patch.object(trace, "inspect_core", return_value={"gap": "unreadable-core"}), \
                contextlib.redirect_stdout(io.StringIO()) as output:
            trace.collect(self.work, samples, trace.reported_workers(report))
        worker = json.loads(output.getvalue().split("Jest native trace worker: ")[1])
        self.assertEqual(worker["pid"], 12)
        self.assertEqual(worker["correlation"], "contracts")
        self.assertEqual(worker["before_fault_second"], {"rss_kib": 200})
        self.assertEqual(worker["peak_kib"], 240)
        self.assertEqual(worker["worker_exit_observed"]["cgroup_bytes"], 10000)
        self.assertNotIn("secret", output.getvalue())

    def test_native_evidence_contains_only_allowed_symbols_categories_and_offsets(self):
        files = list(native.mappings("""
          0x1000 0x2000 0x1000 0x400 r-xp /private path/node
          0x2000 0x3000 0x1000 0x000 /home/runner/.swc/plugins/sensitive_name
          0x3000 0x4000 0x1000 0x000 /dev/shm/private-name (deleted)
          0x4000 0x5000 0x1000 0x000 /tmp/private-name
        """))
        locations = [native.location(pc, files, [(0x5000, 0x1000, 0, 0)], "/private path/node", False)
                     for pc in (0x1012, 0x2020, 0x3030, 0x4040, 0x5050, 0x6060)]
        self.assertEqual([entry["module"] for entry in locations],
                         ["node", "swc-plugin-cache", "shared-memory", "other-file", "anonymous", "unmapped"])
        self.assertEqual(locations[0]["file_offset"], 0x412)
        self.assertEqual(native.symbol("node::Start"), "node::Start")
        for name in ("/private/path", "send(token=secret)", "name\n::error::private", "path.node", "x" * 121):
            self.assertEqual(native.symbol(name), "unknown")
        evidence = json.dumps(locations)
        for secret in ("private", "sensitive", "1012", "2020"):
            self.assertNotIn(secret, evidence)


if __name__ == "__main__":
    unittest.main()
