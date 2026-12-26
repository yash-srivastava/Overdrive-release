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

    def test_windows_do_not_invent_per_frame_percentiles(self):
        with zipfile.ZipFile(self.archive, "a") as archive:
            rows = [dict(self.rows[i], category="frames", event="window", frames=i * 3, slow32ms=1,
                         windowMs=5000, maxFrameNs=i * 40000000) for i in (1, 3)]
            for row in rows:
                del row["durationNs"]
            archive.writestr("events-00000002.jsonl", "".join(json.dumps(row) + "\n" for row in rows))
        self.assertEqual([dict(site="camera/camera.Test#render", windows=2, calls=12, slow32ms=2,
                               maxNs=120000000, elapsedMs=10000)], self.query("--windows"))
        self.assertEqual([], self.query("--profile", "--category", "frames"))
        self.assertEqual([], self.query("--windows", "--process", "app"))

    def test_inference_windows_are_grouped_by_threshold(self):
        rows = [dict(self.rows[1], category="frames", event="window", frames=3, windowMs=5000,
                     maxFrameNs=300000000, slowThresholdMs=ms, slowCount=n)
                for ms, n in [(350, 0), (250, 1)]]
        with zipfile.ZipFile(self.archive, "a") as archive:
            archive.writestr("events-2.jsonl", "".join(json.dumps(row) + "\n" for row in rows))
        report = self.query("--windows")
        self.assertEqual([(250, 1), (350, 0)], [(r["slowThresholdMs"], r["slowCount"]) for r in report])
        self.assertFalse(any("slow32ms" in r for r in report))

    def test_reject_mixed_sessions(self):
        with zipfile.ZipFile(self.archive, "a") as archive:
            archive.writestr("events-00000002.jsonl", json.dumps(dict(self.rows[0], session="two")) + "\n")
        result = subprocess.run([sys.executable, READER, self.archive, "--timeline"], capture_output=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn(b"Mixed sessions", result.stderr)
        self.assertFalse(result.stdout)

    def test_overlapping_work_integrity_and_routes(self):
        rows = [dict(self.rows[1], monoNs=9*10**9, startedNs=10**9, durationNs=8*10**9,
                     route="GET status", anomaly="slow_operation", tid=2),
                dict(self.rows[1], monoNs=10**10, route="GET trips", durationNs=5000000),
                dict(self.rows[1], monoNs=13*10**9, event="daemon_drain_timeout", severity="WARN")]
        with zipfile.ZipFile(self.archive, "a") as archive:
            archive.writestr("events-2.jsonl", "".join(json.dumps(row) + "\n" for row in rows))
        self.assertIn(rows[0], self.query("--around", "5000000000", "--before", "1", "--after", "0"))
        self.assertIn(rows[2], self.query("--incidents"))
        self.assertEqual(2, sum("GET " in r["site"] for r in self.query("--profile")))
        self.assertIn("queue", self.query("--explain")[1]["nextChecks"][0])
        trace = json.loads(subprocess.check_output([sys.executable, READER, self.archive, "--perfetto"]))
        timed = next(e for e in trace["traceEvents"] if e["args"].get("route") == "GET status")
        self.assertEqual((8000000, 2), (timed["dur"], timed["tid"]))

    def test_instant_and_window_trace(self):
        row = dict(self.rows[0], event="window", windowMs=5000, frames=7, monoNs=9000000000)
        del row["durationNs"]
        with zipfile.ZipFile(self.archive, "a") as archive:
            archive.writestr("events-2.jsonl", json.dumps(row) + "\n")
        self.assertIn(row, self.query("--around", "4000000000", "--seconds", "0"))
        trace = json.loads(subprocess.check_output([sys.executable, READER, self.archive, "--perfetto"]))
        self.assertTrue(any(e["ph"] == "C" and e["args"]["value"] == 7 for e in trace["traceEvents"]))

    def test_context_is_separate_from_timeline(self):
        header = dict(rows=2, triggerNs=10**9, clipped=False, followUpComplete=True)
        with zipfile.ZipFile(self.archive, "a") as archive:
            archive.writestr("context.jsonl", "".join(json.dumps(row) + "\n"
                             for row in (header, self.rows[1], self.rows[0])))
        self.assertEqual(self.rows, self.query("--timeline"))
        self.assertEqual([header] + self.rows[:2], self.query("--context"))

    def test_epochs_do_not_reuse_sequence_or_trip_identity(self):
        rows = [dict(self.rows[1], epoch="a", rowSeq=1, trip=4, flow=10),
                dict(self.rows[3], epoch="a", rowSeq=3, event="disconnected"),
                dict(self.rows[5], epoch="b", rowSeq=1)]
        with zipfile.ZipFile(self.archive, "a") as archive:
            archive.writestr("events-2.jsonl", "".join(json.dumps(row) + "\n" for row in rows))
        report = {row["epoch"]: row for row in self.query("--coverage")[1:]}
        self.assertEqual((1, "marker"), (report["a"]["sequenceGaps"], report["a"]["tail"]))
        self.assertEqual((0, "unknown"), (report["b"]["sequenceGaps"], report["b"]["tail"]))
        self.assertIsNone(report[None]["sequenceGaps"])
        self.assertEqual([rows[0]], self.query("--trip", "4"))
        self.assertEqual([rows[0]], self.query("--flow", "10"))

    def test_epoch_scopes_reused_aliases(self):
        rows = [dict(self.rows[1], epoch=epoch, rowSeq=1, trip=1) for epoch in ("a", "b")]
        with zipfile.ZipFile(self.archive, "a") as archive:
            archive.writestr("events-2.jsonl", "".join(json.dumps(row) + "\n" for row in rows))
        self.assertEqual([rows[1]], self.query("--epoch", "b", "--trip", "1"))
        self.assertEqual([rows[0]], self.query("--epoch", "a"))

    def test_profile_counts_nested_and_parallel_time_once(self):
        intervals = [(10, 30), (11, 12), (13, 20), (28, 35), (28, 35), (40, 45)]
        rows = [dict(self.rows[1], epoch="a", startedNs=a, monoNs=b, durationNs=b-a) for a, b in intervals]
        # Delay emission until long after the operations finished.
        for row in rows:
            row["monoNs"] += 500
        del rows[-1]["cpuNs"]
        with zipfile.ZipFile(self.archive, "a") as archive:
            archive.writestr("events-2.jsonl", "".join(json.dumps(row) + "\n" for row in reversed(rows)))
        profile, = self.query("--epoch", "a", "--profile")
        self.assertEqual(47, profile["totalNs"])
        self.assertEqual(30, profile["unionNs"])
        self.assertEqual(5, profile["cpuSamples"])

    def test_inventory_lists_new_modules_without_claiming_runtime_coverage(self):
        root = self.archive.parent
        source = root / "app/src/main/java/com/overdrive/app"
        for name, line in [("new", "// DebugTrace.start()"), ("test", "WorkTrace.submit()")]:
            path = source / name / "Example.kt"
            path.parent.mkdir(parents=True)
            path.write_text(line)
        result = subprocess.check_output([sys.executable, READER.with_name("diagnostic_sources.py"), root])
        new, hooked = [json.loads(row) for row in result.splitlines()]
        self.assertFalse(new["explicit"])
        self.assertEqual({"test/Example.kt": [1]}, hooked["sites"])

    def test_profile(self):
        result = self.query("--profile", "--process", "camera")
        self.assertEqual(1, len(result))
        row = result[0]
        self.assertEqual((10, 110, 10, 10, 20, 20), tuple(
            row[key] for key in ("calls", "totalNs", "cpuNs", "p50Ns", "p95Ns", "maxNs")
        ))


if __name__ == "__main__":
    unittest.main()
