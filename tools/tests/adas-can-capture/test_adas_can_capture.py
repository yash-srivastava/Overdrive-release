"""Checks tools/adas-can/adas_can_capture.py on synthetic captures written here byte for byte.

Run from the repository root: python3 -B -m unittest discover -s tools/tests/adas-can-capture
The analysis tests need numpy and are skipped without it. The app's writer is checked against this reader by
AdasCanCaptureTest.thePythonReaderAgreesWithTheWriter.
"""

import io
import json
import random
import sys
import tempfile
import unittest
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "adas-can"))
import adas_can_capture as cap  # noqa: E402

try:
    import numpy  # noqa: F401
    HAVE_NUMPY = True
except ImportError:
    HAVE_NUMPY = False


def header(session, segment, flags=0, minutes=20, cap_kib=20480):
    return cap.HEADER.pack(b"ODCN", 1, 64, 32, segment, session, 1_764_590_000_000, 5_000_000_000, 100_000, flags,
                           minutes, cap_kib, bytes(16))


def record(t_s, ident, mux, payload, length=8, flags=cap.OWNED, speed=50.0, steering=0.0, yaw=None, gear=4,
           age=0.05, decode=0, drops=0, sel2=0):
    report = ident.to_bytes(4, "big") + bytes([mux, sel2])
    return cap.RECORD.pack(round(t_s * 10_000), report, bytes(payload), length, flags,
                           cap.UNKNOWN_U16 if speed is None else round(speed * 100),
                           cap.UNKNOWN_S16 if steering is None else round(steering * 10),
                           cap.UNKNOWN_S16 if yaw is None else round(yaw * 100),
                           cap.UNKNOWN_U8 if gear is None else gear, cap.UNKNOWN_U8 if age is None else round(age * 100),
                           decode, drops)


def put(payload, start, length, value):
    for i in range(length):
        bit = start + i
        if (value >> i) & 1:
            payload[bit // 8] |= 1 << (bit % 8)
        else:
            payload[bit // 8] &= ~(1 << (bit % 8)) & 0xFF
    return payload


def target(mux, x_raw, y_raw, cls, primary=0, layout=cap.LAYOUTS[cap.FRONT], shift=0):
    p = put(bytearray(8), 0, 8, mux)
    put(p, layout.x + shift, 8, x_raw)
    put(p, layout.y + shift, 11, y_raw)
    put(p, layout.cls + shift, 4, cls)
    put(p, layout.primary + shift, 1, primary)
    return p


def write(folder, name, session, segment, records, torn=b""):
    path = Path(folder) / name
    path.write_bytes(header(session, segment) + b"".join(records) + torn)
    return path


def drive(ident, mux, episodes=12, seed=7, shift=0, layout=None, extra=None):
    """Objects that approach and leave a slot at 20 Hz, a new one after each gap or jump."""
    rnd = random.Random(seed)
    layout = layout or cap.LAYOUTS[cap.FRONT]
    rows, t = [], 0.0
    for e in range(episodes):
        y, rel, x = rnd.uniform(25, 60), rnd.uniform(-6, 4), rnd.uniform(-3, 3)
        speed = rnd.uniform(30, 90)
        for i in range(rnd.randint(60, 120)):
            y += rel * 0.05
            p = target(mux, round((x + rnd.uniform(-0.03, 0.03) + 12) * 10), max(0, round((y + 10) * 10)), 1 + e % 2,
                       layout=layout, shift=shift)
            if extra:
                extra(p, e, rel)
            rows.append((t, p, speed))
            t += 0.05
        for _ in range(rnd.randint(4, 12)):
            rows.append((t, put(bytearray(8), 0, 8, mux), speed))
            t += 0.05
    return [record(t, ident, mux, p, speed=s, decode=0) for t, p, s in rows]


class Reading(unittest.TestCase):
    def test_headers_records_and_a_torn_tail(self):
        with tempfile.TemporaryDirectory() as d:
            p = target(2, 120, 300, 1, primary=1)
            path = write(d, "cap-000001-000.odcan", 1, 0,
                         [record(0.0123, 0x295, 2, p, speed=72.5, steering=-12.3, gear=4, age=0.07, decode=0x71, drops=3)],
                         torn=b"\x01" * 7)
            seg, frames = cap.read_segment(path)
            self.assertEqual((seg.session, seg.segment, seg.records, seg.torn_bytes, seg.minutes), (1, 0, 1, 7, 20))
            f = frames[0]
            self.assertEqual((f.key, f.sel2, f.length, f.decode, f.drops, f.gear), ("295/2", 0, 8, 0x71, 3, 4))
            self.assertAlmostEqual(f.t, 0.0123)
            self.assertAlmostEqual(f.speed, 72.5)
            self.assertAlmostEqual(f.steering, -12.3)
            self.assertAlmostEqual(f.ego_age, 0.07)
            self.assertIsNone(f.yaw)
            self.assertEqual(f.payload, bytes(p))

    def test_unknown_values_read_as_none(self):
        with tempfile.TemporaryDirectory() as d:
            path = write(d, "cap-000001-000.odcan", 1, 0,
                         [record(0, 0x418, 0, bytes(8), speed=None, steering=None, gear=None, age=None)])
            f = cap.read_segment(path)[1][0]
            self.assertEqual((f.speed, f.steering, f.yaw, f.gear, f.ego_age), (None, None, None, None, None))

    def test_sessions_and_segments_come_in_order_and_strangers_are_skipped(self):
        with tempfile.TemporaryDirectory() as d:
            write(d, "cap-000002-000.odcan", 2, 0, [record(0, 0x418, 0, bytes(8))])
            write(d, "cap-000001-001.odcan", 1, 1, [record(9, 0x418, 0, bytes(8))])
            write(d, "cap-000001-000.odcan", 1, 0, [record(1, 0x418, 0, bytes(8))])
            (Path(d) / "other.odcan").write_bytes(b"NOPE" + bytes(80))
            err = io.StringIO()
            old, sys.stderr = sys.stderr, err
            try:
                segments, frames = cap.read_captures([d])
            finally:
                sys.stderr = old
            self.assertEqual([(s.session, s.segment) for s in segments], [(1, 0), (1, 1), (2, 0)])
            self.assertEqual([(f.session, f.t) for f in frames], [(1, 1.0), (1, 9.0), (2, 0.0)])
            self.assertIn("not a capture", err.getvalue())


class Decoder(unittest.TestCase):
    """The decode byte the app writes, for the frames AdasCanDecoderTest pins."""

    def frame(self, ident, mux, payload, length=8, sel2=0):
        return cap.Frame(1, 0.0, ident, mux, sel2, bytes(payload), length, cap.OWNED, None, None, None, None, None, 0, 0)

    def test_targets_decode_like_the_app(self):
        cases = [
            (0x295, 2, target(2, 120, 300, 1, primary=1), 0x71, (0.0, 20.0)),
            (0x295, 1, target(1, 241, 300, 1), 0x11, None),
            (0x295, 3, target(3, 120, 1601, 2), 0x12, None),
            (0x295, 4, target(4, 0, 0, 5), 0x15, None),
            (0x295, 5, target(5, 120, 300, 1), 0x01, None),
            (0x295, 1, target(2, 120, 300, 1), 0x01, None),
            (0x291, 1, target(1, 0, 0, 0, layout=cap.LAYOUTS[cap.REAR]), 0x10, None),
            (0x291, 3, target(3, 140, 150, 4, primary=1, layout=cap.LAYOUTS[cap.REAR]), 0x74, (2.0, 5.0)),
            (0x291, 4, target(4, 140, 150, 4, layout=cap.LAYOUTS[cap.REAR]), 0x04, None),
        ]
        legacy = put(put(put(put(bytearray(8), 0, 8, 1), 8, 8, 150), 16, 8, 120), 44, 4, 2)
        cases.append((0x374, 1, legacy, 0xB2, (5.0, 20.0)))
        cases.append((0x36F, 2, put(bytearray(legacy), 0, 8, 2), 0xB2, (5.0, 20.0)))
        for ident, mux, payload, expected, xy in cases:
            f = self.frame(ident, mux, payload)
            self.assertEqual(cap.decode_byte(f), expected, f"{ident:x}/{mux}")
            d = cap.decode_target(f)
            if xy:
                self.assertAlmostEqual(d["x"], xy[0])
                self.assertAlmostEqual(d["y"], xy[1])
        self.assertEqual(cap.decode_byte(self.frame(0x295, 2, target(2, 120, 300, 1), sel2=1)), 0x01)
        self.assertEqual(cap.decode_byte(self.frame(0x295, 2, target(2, 120, 300, 1), length=7)), 0x01)
        self.assertEqual(cap.decode_byte(self.frame(0x418, 0, bytes(8))), 0)
        self.assertEqual(cap.blind_spot(self.frame(0x418, 0, put(bytearray(8), 8, 4, 0b1101))), (1, -1))

    def test_motorola_fields_run_into_the_next_byte(self):
        self.assertEqual(cap.motorola(19, 6), [30, 31, 16, 17, 18, 19])
        self.assertIsNone(cap.motorola(60, 9))


class Reports(unittest.TestCase):
    def test_summary_and_dump(self):
        with tempfile.TemporaryDirectory() as d:
            rear = cap.LAYOUTS[cap.REAR]
            recs = [record(i * 0.05, 0x291, 1, target(1, 0, 0, 0, layout=rear), decode=0x10) for i in range(21)]
            recs += [record(i * 0.05, 0x295, 2, target(2, 120, 300 + i, 1), decode=0x31) for i in range(3)]
            recs.append(record(1.0, 0x295, 6, put(bytearray(8), 0, 8, 6), length=12, flags=cap.EXTRA, decode=0))
            write(d, "cap-000001-000.odcan", 1, 0, recs, torn=b"\x00\x01")
            segments, frames = cap.read_captures([d])
            out = io.StringIO()
            cap.summary(segments, frames, out)
            text = out.getvalue()
            self.assertIn("2 bytes of a torn last record ignored", text)
            self.assertIn("291/1: 21 frames, 20.0 Hz; type 0:21; objects 0; byte sd 0.0 0.0 0.0 0.0 0.0 0.0 0.0 0.0; "
                          "changed bits 00 00 00 00 00 00 00 00", text)
            self.assertIn("295/2: 3 frames, 20.0 Hz; type 1:3; objects 3;", text)
            self.assertIn("changed bits 00 00 00 00 00 03 00 00", text)
            self.assertIn("295/6: 1 frames, 0.0 Hz; type 0:1; objects 0;", text)
            self.assertIn("payload bytes 12; 1 frames from an entry this app does not own; extra slot", text)
            self.assertIn("decoder check: 0 frames", text)
            out = io.StringIO()
            cap.dump(frames, ["295/2"], True, out)
            rows = [json.loads(line) for line in out.getvalue().splitlines()]
            self.assertEqual([r["y"] for r in rows], [20.0, 20.1, 20.2])
            self.assertEqual({(r["key"], r["object"], r["type"], r["x"]) for r in rows}, {("295/2", True, 1, 0.0)})
            out = io.StringIO()
            cap.dump(frames, ["291"], False, out)
            lines = out.getvalue().splitlines()
            self.assertEqual(len(lines), 22)
            self.assertTrue(lines[1].startswith("1,0.0,291/1,0,0100000000000000,8,1,0,50.0,0.0,,4,0.05,16,0,1,0,0,,,0"))


@unittest.skipUnless(HAVE_NUMPY, "analyze needs numpy")
class Analysis(unittest.TestCase):
    def run_analyze(self, records, key):
        with tempfile.TemporaryDirectory() as d:
            write(d, "cap-000001-000.odcan", 1, 0, records)
            _, frames = cap.read_captures([d])
            out = io.StringIO()
            cap.analyze(frames, [key], 3, None, 2.92, 13.0, 100, out)
            return out.getvalue()

    def test_a_relative_speed_field_is_found_with_its_scale(self):
        def extra(p, episode, rel):
            put(p, 24, 12, round(rel / 0.05) & 0xFFF)  # signed, 0.05 m/s per step
        text = self.run_analyze(drive(0x295, 2, extra=extra), "295/2")
        best = text.split("vs the slot's dy/dt (m/s): relative speed:")[1].splitlines()[1]
        self.assertTrue(best.strip().startswith("bits 24-35 signed: r=+"), best)
        r = float(best.split("r=")[1].split()[0])
        scale = float(best.split("dy/dt = ")[1].split(" * raw")[0])
        self.assertGreater(r, 0.97)
        self.assertAlmostEqual(scale, 0.05, delta=0.004)

    def test_a_track_id_is_found(self):
        def extra(p, episode, rel):
            put(p, 56, 6, (episode * 37 + 5) % 64)  # one id per object
        text = self.run_analyze(drive(0x295, 1, extra=extra), "295/1")
        best = text.split("track id candidates")[1].splitlines()[1]
        self.assertTrue(best.strip().startswith("bits 56-61:"), best)
        self.assertIn("steady in 100% of frames within an object, changes at 100% of new objects, 12 values", best)

    def test_counters_and_checksums_are_set_aside(self):
        recs = []
        for i in range(400):
            p = put(bytearray(8), 0, 8, 1)
            put(p, 48, 4, i % 16)
            put(p, 8, 8, (i * 7) % 256)
            p[7] = sum(p[:7]) & 0xFF
            recs.append(record(i * 0.05, 0x316, 0, p))
        text = self.run_analyze(recs, "316/0")
        self.assertIn("counter/checksum: bits 48-51 (4-bit, +1 per frame)", text)
        self.assertIn("counter/checksum: byte 7 = sum of the other bytes", text)

    def test_the_rear_layout_search_finds_a_shifted_layout(self):
        text = self.run_analyze(drive(0x291, 1, layout=cap.LAYOUTS[cap.FRONT], shift=8), "291/1")
        best = text.split("layout hypotheses, best first")[1].splitlines()[1]
        self.assertIn("the 0x295 layout shifted +8 bits, y unsigned 0.1 m - 10, x unsigned 0.1 m - 12", best)
        self.assertIn("in range 100%", best)
        self.assertIn("verdict: the 0x295 layout shifted +8 bits", text)
        self.assertIn("class-like bits 28-31", text)

    def test_a_slot_with_only_a_counter_reads_as_unused(self):
        recs = [record(i * 0.05, 0x291, 2, put(put(bytearray(8), 0, 8, 2), 56, 4, i % 16)) for i in range(300)]
        text = self.run_analyze(recs, "291/2")
        self.assertIn("counter/checksum: bits 56-59", text)
        self.assertIn("only counters and checksums change, so the slot looks unused on this car", text)

    def test_a_slot_that_never_changes_says_so(self):
        text = self.run_analyze([record(i * 0.05, 0x291, 3, put(bytearray(8), 0, 8, 3)) for i in range(200)], "291/3")
        self.assertIn("no bit ever changes", text)


if __name__ == "__main__":
    unittest.main()
