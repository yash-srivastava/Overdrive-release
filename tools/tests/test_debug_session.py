"""Exercise the offline reader on deliberately interleaved process batches."""

import json
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

READER = Path(__file__).resolve().parents[1] / "debug_session.py"


class DebugSessionTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.archive = Path(work.name) / "sample.zip"
        self.rows = [
            dict(session="one", monoNs=i * 10**9, pid=98 + i % 2, seq=i + 1,
                 durationNs=i + 1, cpuNs=1, severity="ERROR" if i == 2 else "INFO",
                 event="tick", site="camera.Test#render", component="Test",
                 category="render", process="camera" if i % 2 else "app", link=i // 2, trace=str(i))
            for i in range(20)
        ]
        with zipfile.ZipFile(self.archive, "w") as archive:
            archive.writestr("summary.json", json.dumps({"session": "one"}))
            for index in range(2):
                lines = "".join(json.dumps(row) + "\n" for row in self.rows[index::2])
                archive.writestr(f"events-{index:08d}.jsonl", lines)

    def query(self, *args):
        data = subprocess.check_output([sys.executable, READER, self.archive, *args])
        return [json.loads(row) for row in data.splitlines()]

    def test_timeline(self):
        self.assertEqual(self.rows, self.query("--timeline"))
        self.assertEqual([self.rows[2]], self.query("--incidents"))
        self.assertEqual(self.rows[2:4], self.query("--link", "1"))
        self.assertEqual(self.rows[6:11], self.query("--around", "8000000000", "--seconds", "2"))
        self.assertEqual([self.rows[2]], self.query("--category", "render", "--component", "Test",
                                                   "--process", "app", "--trace", "2"))

    def test_profile(self):
        result = self.query("--profile", "--process", "camera")
        self.assertEqual(1, len(result))
        row = result[0]
        self.assertEqual((10, 110, 10, 10, 20, 20), tuple(
            row[key] for key in ("calls", "totalNs", "cpuNs", "p50Ns", "p95Ns", "maxNs")
        ))


if __name__ == "__main__":
    unittest.main()
