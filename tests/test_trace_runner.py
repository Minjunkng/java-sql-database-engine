"""Trace provenance and explicit-input measurement contracts."""
import csv
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]


class TraceRunnerChecks(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        subprocess.run(["make", "-s", "all"], cwd=ROOT, check=True, capture_output=True)

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="trace-check-", dir=ROOT)
        self.path = Path(self.temp.name)

    def tearDown(self):
        self.temp.cleanup()

    def run_tool(self, *args):
        return subprocess.run([sys.executable, str(ROOT / "tools/run_traces.py"), *map(str, args)],
                              cwd=ROOT, capture_output=True, text=True, timeout=30)

    def test_three_supplied_files_do_not_become_five(self):
        payloads = ["1\n2\n3\n1\n4\n2\n", "1\n1\n1\n", "3\n2\n1\n"]
        files = []
        for index, payload in enumerate(payloads):
            path = self.path / f"input-{index}.txt"
            path.write_text(payload)
            files.append(path)
        output = self.path / "results.csv"
        result = self.run_tool(*files, "--frames", 3, "--source", "instructor", "--output", output)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout)["trace_files"], 3)
        with output.open(newline="") as source:
            rows = list(csv.DictReader(source))
        self.assertEqual(len(rows), 6)
        self.assertEqual({row["trace"] for row in rows}, {path.name for path in files})
        for row in rows:
            path = next(path for path in files if path.name == row["trace"])
            self.assertEqual(row["declared_source"], "instructor")
            self.assertEqual(row["sha256"], hashlib.sha256(path.read_bytes()).hexdigest())
        worked = {row["policy"]: row for row in rows if row["trace"] == files[0].name}
        self.assertEqual([worked["lru"][key] for key in ["hits", "misses", "evictions"]], ["1", "5", "2"])
        self.assertEqual([worked["clock"][key] for key in ["hits", "misses", "evictions"]], ["2", "4", "1"])

    def test_missing_input_is_not_replaced_by_a_synthetic_trace(self):
        output = self.path / "results.csv"
        result = self.run_tool(self.path / "missing.txt", "--output", output)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("trace file not found", result.stderr)
        self.assertFalse(output.exists())

    def test_default_provenance_is_custom(self):
        trace = self.path / "sample.txt"
        trace.write_text("1\n2\n1\n")
        output = self.path / "results.csv"
        result = self.run_tool(trace, "--frames", 4, "--output", output)
        self.assertEqual(result.returncode, 0, result.stderr)
        with output.open(newline="") as source:
            rows = list(csv.DictReader(source))
        self.assertEqual(len(rows), 2)
        self.assertEqual({row["declared_source"] for row in rows}, {"custom"})


if __name__ == "__main__":
    unittest.main()
