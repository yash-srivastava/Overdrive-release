#!/usr/bin/env python3
"""Read and analyse the raw ADAS CAN captures the daemon writes (*.odcan).

On the car (DiLink 3/4, ignition on), with adb:
    adb shell 'echo "minutes=20 extra=1" > /data/local/tmp/overdrive_adas_capture.flag'   # arm
        records only while the gear is out of P: it starts when the gear leaves P, pauses after 15 s back in P
        (each drive is a new session) and keeps its budget across ignitions; add start=now to record from ignition
    adb shell rm /data/local/tmp/overdrive_adas_capture.flag                               # stop early
    adb pull /data/local/tmp/overdrive_adas_capture ./capture

Then here:
    adas_can_capture.py summary capture/
        per ID/mux: frames, rate, type codes (0 included), byte spread, bits that change; ego coverage;
        whether this script's decoder agrees with the app's for every frame
    adas_can_capture.py dump capture/ [--key 291/1] [--json]
        one line per record: time, key, payload, ego state, the app's decode and this script's x/y
    adas_can_capture.py analyze capture/ [--key 291] [--top 5] [--plots out/]
        per slot: bit-activity map, counters and checksums, candidate fields correlated with ego speed,
        steering, yaw rate and the slot's own motion (relative speed), track-id candidates, and for slots
        that never decode (the rear 0x291 ones) the layout hypotheses: the current rear layout, the 0x295
        layout, byte shifts of both, signed and unsigned, two scalings, plus a free search for
        class-like and distance-like fields

summary and dump need only the standard library; analyze needs numpy, and --plots matplotlib.
The format is defined in app/src/main/java/com/overdrive/app/byd/can/AdasCanCapture.kt. Bits are numbered
LSB first as in AdasCanDecoder: bit n is bit n % 8 of payload byte n / 8; "motorola" fields run from their
most significant bit down and on into the next byte's bit 7.
"""

from __future__ import annotations

import argparse
import json
import math
import struct
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass
from pathlib import Path

MAGIC = b"ODCN"
HEADER = struct.Struct("<4sHHHHIqqIIII16s")
RECORD = struct.Struct("<I6s8sBBHhhBBBxH")
OWNED, EXTRA, CLOCK_PREFIX = 1, 2, 4
HEADER_EXTRA, HEADER_DEBUG, HEADER_ALL = 1, 2, 4
DECODE_SLOT, DECODE_OBJECT, DECODE_PRIMARY, DECODE_LEGACY = 0x10, 0x20, 0x40, 0x80
UNKNOWN_U16, UNKNOWN_S16, UNKNOWN_U8 = 0xFFFF, 0x7FFF, 0xFF

FRONT, REAR, FRONT_LEGACY, REAR_LEGACY, BLIND_SPOT = 0x295, 0x291, 0x374, 0x36F, 0x418
SLOTS = {(False, 1): "front left", (False, 2): "ahead", (False, 3): "front right", (False, 4): "ahead 2",
         (True, 1): "rear left", (True, 2): "behind", (True, 3): "rear right"}
# A frame continues the one before in its slot when it comes within this many seconds.
GAP_S = 0.25


@dataclass(frozen=True)
class Layout:
    x: int        # 8-bit lateral field start
    y: int        # 11-bit (1-byte when legacy) longitudinal field start
    cls: int      # 4-bit type code start
    primary: int  # one bit
    legacy: bool = False


# AdasCanDecoder's layouts.
LAYOUTS = {
    FRONT: Layout(x=8, y=40, cls=20, primary=19),
    REAR: Layout(x=8, y=16, cls=48, primary=47),
    FRONT_LEGACY: Layout(x=8, y=16, cls=44, primary=43, legacy=True),
    REAR_LEGACY: Layout(x=8, y=16, cls=44, primary=43, legacy=True),
}


@dataclass
class Segment:
    path: Path
    session: int
    segment: int
    start_wall_ms: int
    start_ns: int
    tick_ns: int
    flags: int
    minutes: int
    cap_kib: int
    records: int
    torn_bytes: int


@dataclass
class Frame:
    session: int
    t: float
    id: int
    mux: int
    sel2: int
    payload: bytes
    length: int
    flags: int
    speed: float | None      # km/h
    steering: float | None   # degrees
    yaw: float | None        # degrees per second
    gear: int | None
    ego_age: float | None    # seconds
    decode: int
    drops: int

    @property
    def key(self) -> str:
        return f"{self.id:03x}/{self.mux}"


# ---------------------------------------------------------------- reading

def capture_files(paths):
    files = []
    for p in map(Path, paths):
        if p.is_dir():
            files += sorted(p.glob("*.odcan"))
        elif p.is_file():
            files.append(p)
        else:
            raise SystemExit(f"{p}: no such file or folder")
    return files


def read_segment(path: Path):
    """One file's header and whole records; a partial last record (a crash mid-write) is left out."""
    data = path.read_bytes()
    if len(data) < HEADER.size:
        raise ValueError(f"{path}: shorter than a header")
    (magic, version, header_bytes, record_bytes, segment, session, wall_ms, start_ns, tick_ns, flags, minutes,
     cap_kib, _) = HEADER.unpack_from(data)
    if magic != MAGIC:
        raise ValueError(f"{path}: not a capture")
    if version != 1 or record_bytes != RECORD.size or header_bytes < HEADER.size:
        raise ValueError(f"{path}: unsupported version {version} or record size {record_bytes}")
    count, torn = divmod(len(data) - header_bytes, record_bytes)
    seg = Segment(path, session, segment, wall_ms, start_ns, tick_ns, flags, minutes, cap_kib, count, torn)
    frames = [frame_of(session, tick_ns, RECORD.unpack_from(data, header_bytes + i * record_bytes)) for i in range(count)]
    return seg, frames


def frame_of(session, tick_ns, r):
    t, report, payload, length, flags, speed, steering, yaw, gear, age, decode, drops = r
    return Frame(session=session, t=t * tick_ns / 1e9, id=int.from_bytes(report[:4], "big"), mux=report[4],
                 sel2=report[5], payload=payload, length=length, flags=flags,
                 speed=None if speed == UNKNOWN_U16 else speed / 100,
                 steering=None if steering == UNKNOWN_S16 else steering / 10,
                 yaw=None if yaw == UNKNOWN_S16 else yaw / 100,
                 gear=None if gear == UNKNOWN_U8 else gear,
                 ego_age=None if age == UNKNOWN_U8 else age / 100, decode=decode, drops=drops)


def read_captures(paths):
    """Every segment and frame, sessions in order and each session's segments in order."""
    loaded = []
    for f in capture_files(paths):
        try:
            loaded.append(read_segment(f))
        except ValueError as e:
            print(f"skipped {e}", file=sys.stderr)
    loaded.sort(key=lambda sf: (sf[0].session, sf[0].segment))
    return [s for s, _ in loaded], [fr for _, frames in loaded for fr in frames]


def key_filter(keys):
    """--key 291/1 matches that slot, --key 291 every mux of 0x291."""
    if not keys:
        return lambda f: True
    wanted = set()
    for k in keys:
        ident, _, mux = k.partition("/")
        wanted.add((int(ident, 16), int(mux) if mux else None))
    return lambda f: (f.id, f.mux) in wanted or (f.id, None) in wanted


# ---------------------------------------------------------------- the app's decoder, mirrored

def bits(payload: bytes, start: int, length: int) -> int:
    return (int.from_bytes(payload, "little") >> start) & ((1 << length) - 1)


def slot_name(ident, mux):
    if ident not in LAYOUTS:
        return None
    return SLOTS.get((ident in (REAR, REAR_LEGACY), mux))


def decode_target(f: Frame):
    """AdasCanDecoder.target for a radar slot frame, or None for other reports."""
    layout = LAYOUTS.get(f.id)
    if layout is None:
        return None
    p = f.payload
    out = {"type": bits(p, layout.cls, 4), "slot": None, "object": False, "primary": False, "x": None, "y": None}
    whole = f.sel2 == 0 and f.length >= 8
    if not whole or p[0] != f.mux or slot_name(f.id, f.mux) is None:
        return out
    out["slot"] = slot_name(f.id, f.mux)
    x_raw = p[1]
    if layout.legacy:
        y_raw = p[2]
        ok, x, y = x_raw <= 200 and y_raw <= 200, (x_raw - 100) / 10, y_raw - 100.0
    else:
        y_raw = bits(p, layout.y, 11)
        ok, x, y = x_raw <= 240 and y_raw <= 1600, x_raw * 0.1 - 12, y_raw * 0.1 - 10
    if 1 <= out["type"] <= 4 and ok:
        out.update(object=True, primary=bool(bits(p, layout.primary, 1)), x=round(x, 3), y=round(y, 3))
    return out


def decode_byte(f: Frame) -> int:
    """The decode byte the app writes (CaptureSession.decodeByte), from this script's decoder."""
    d = decode_target(f)
    if d is None:
        return 0
    v = d["type"]
    if d["slot"] is not None:
        v |= DECODE_SLOT | (DECODE_LEGACY if LAYOUTS[f.id].legacy else 0)
        if d["object"]:
            v |= DECODE_OBJECT | (DECODE_PRIMARY if d["primary"] else 0)
    return v


def blind_spot(f: Frame):
    """0x418 levels per side: 0 clear, 1-2 occupied, -1 invalid."""
    side = lambda raw: -1 if raw == 3 else raw
    return side(bits(f.payload, 8, 2)), side(bits(f.payload, 10, 2))


# ---------------------------------------------------------------- summary and dump

def summary(segments, frames, out=sys.stdout):
    w = lambda s="": print(s, file=out)
    w(f"{len(frames)} frames in {len(segments)} files")
    for session in sorted({s.session for s in segments}):
        segs = [s for s in segments if s.session == session]
        fs = [f for f in frames if f.session == session]
        first = segs[0]
        flags = [name for bit, name in ((HEADER_EXTRA, "extra slots"), (HEADER_DEBUG, "debug build"), (HEADER_ALL, "all ids"))
                 if first.flags & bit]
        torn = sum(s.torn_bytes for s in segs)
        span = fs[-1].t - fs[0].t if fs else 0.0
        w(f"session {session}: {len(segs)} segments from {min(s.segment for s in segs)}, {len(fs)} frames over {span:.0f} s, "
          f"budget {first.minutes} min, cap {first.cap_kib // 1024} MB" + (", " + ", ".join(flags) if flags else "")
          + (f", {torn} bytes of a torn last record ignored" if torn else "") + (", drops " + str(fs[-1].drops) if fs and fs[-1].drops else ""))
    egos = [f for f in frames if f.speed is not None]
    if frames:
        steer = [f.steering for f in frames if f.steering is not None]
        w(f"ego: speed known in {100 * len(egos) // len(frames)}% of frames"
          + (f" ({min(f.speed for f in egos):.0f}-{max(f.speed for f in egos):.0f} km/h)" if egos else "")
          + (f", steering {min(steer):.0f}..{max(steer):.0f} deg" if steer else ", no steering")
          + f", gears {sorted({f.gear for f in frames if f.gear is not None})}"
          + (", yaw rate recorded" if any(f.yaw is not None for f in frames) else ", no yaw rate (derived from steering in analyze)"))
    by_key = defaultdict(list)
    for f in frames:
        by_key[(f.id, f.mux)].append(f)
    mismatches = 0
    for (ident, mux), fs in sorted(by_key.items()):
        spans = defaultdict(list)
        for f in fs:
            spans[f.session].append(f.t)
        span = sum(max(v) - min(v) for v in spans.values())
        hz = (len(fs) - len(spans)) / span if span > 0 else 0.0
        n = len(fs)
        means = [sum(f.payload[i] for f in fs) / n for i in range(8)]
        sds = [math.sqrt(max(0.0, sum(f.payload[i] ** 2 for f in fs) / n - means[i] ** 2)) for i in range(8)]
        first = fs[0].payload
        changed = [0] * 8
        for f in fs:
            for i in range(8):
                changed[i] |= f.payload[i] ^ first[i]
        line = f"{ident:03x}/{mux}: {n} frames, {hz:.1f} Hz"
        if ident in LAYOUTS:
            types = Counter(bits(f.payload, LAYOUTS[ident].cls, 4) for f in fs)
            objects = sum(1 for f in fs if f.decode & DECODE_OBJECT)
            line += "; type " + " ".join(f"{k}:{v}" for k, v in sorted(types.items())) + f"; objects {objects}"
        line += "; byte sd " + " ".join(f"{s:.1f}" for s in sds) + "; changed bits " + " ".join(f"{c:02x}" for c in changed)
        lengths = Counter(f.length for f in fs)
        if set(lengths) != {8}:
            line += "; payload bytes " + ",".join(str(k) for k in sorted(lengths))
        owned = sum(1 for f in fs if f.flags & OWNED)
        if owned < n:
            line += f"; {n - owned} frames from an entry this app does not own"
        if any(f.flags & EXTRA for f in fs):
            line += "; extra slot"
        prefixed = sum(1 for f in fs if f.flags & CLOCK_PREFIX)
        if prefixed:
            line += f"; {prefixed} frames carried the DiLink 5 clock prefix (left out of the record)"
        elif lengths.get(12):
            # #2337: written before the app left the prefix out: these records hold the 4-byte clock and data bytes 0-3.
            line += "; 12-byte payloads without the prefix flag: bytes 0-3 are the head unit's clock, 4-7 are CAN data 0-3"
        w(line)
        mismatches += sum(1 for f in fs if decode_byte(f) != f.decode)
    w(f"decoder check: {mismatches} frames where this script and the app decode differently")


def dump(frames, keys, as_json, out=sys.stdout):
    match = key_filter(keys)
    if not as_json:
        print("session,t,key,sel2,payload,length,owned,extra,speed_kmh,steering_deg,yaw_dps,gear,ego_age_s,"
              "type,slot,object,primary,x,y,drops", file=out)
    for f in frames:
        if not match(f):
            continue
        d = decode_target(f) or {}
        row = {"session": f.session, "t": round(f.t, 4), "key": f.key, "sel2": f.sel2, "payload": f.payload.hex(),
               "length": f.length, "owned": bool(f.flags & OWNED), "extra": bool(f.flags & EXTRA), "speed": f.speed,
               "steering": f.steering, "yaw": f.yaw, "gear": f.gear, "egoAge": f.ego_age, "decode": f.decode,
               "type": f.decode & 0xF, "slot": bool(f.decode & DECODE_SLOT), "object": bool(f.decode & DECODE_OBJECT),
               "primary": bool(f.decode & DECODE_PRIMARY), "x": d.get("x"), "y": d.get("y"), "drops": f.drops}
        if as_json:
            print(json.dumps(row, separators=(",", ":")), file=out)
        else:
            print(",".join("" if v is None else str(int(v) if isinstance(v, bool) else v) for v in row.values()), file=out)


# ---------------------------------------------------------------- analysis (numpy)

def motorola(msb, length):
    """The LSB-first bit indices, least significant first, of a Motorola field with its top bit at msb; None if it runs off."""
    seq, b = [], msb
    for _ in range(length):
        if b > 63:
            return None
        seq.append(b)
        b = b + 15 if b % 8 == 0 else b - 1
    return seq[::-1]


class Slot:
    """One ID/mux's frames as arrays."""

    def __init__(self, np, frames, wheelbase, ratio):
        self.np = np
        self.n = len(frames)
        self.payload = np.frombuffer(b"".join(f.payload for f in frames), dtype=np.uint8).reshape(-1, 8)
        self.bits = np.unpackbits(self.payload, axis=1, bitorder="little").astype(np.int64)
        self.t = np.array([f.t for f in frames])
        session = np.array([f.session for f in frames])
        # cont[i]: frame i follows frame i-1 closely in the same session.
        self.cont = np.r_[False, (session[1:] == session[:-1]) & (np.diff(self.t) <= GAP_S) & (np.diff(self.t) >= 0)]
        fresh = lambda v, f: v if v is not None and (f.ego_age is None or f.ego_age <= 0.5) else np.nan
        self.speed = np.array([fresh(f.speed, f) for f in frames], dtype=float) / 3.6
        self.steering = np.array([fresh(f.steering, f) for f in frames], dtype=float)
        yaw = np.array([fresh(f.yaw, f) for f in frames], dtype=float)
        derived = np.degrees(self.speed * np.tan(np.radians(self.steering) / ratio) / wheelbase)
        self.yaw = np.where(np.isfinite(yaw), yaw, derived)
        self.session = session

    def field(self, idx, signed=False):
        v = self.bits[:, idx] @ (1 << self.np.arange(len(idx), dtype=self.np.int64))
        if signed:
            v = self.np.where(v >= 1 << (len(idx) - 1), v - (1 << len(idx)), v)
        return v

    def le(self, start, length, signed=False):
        return self.field(list(range(start, start + length)), signed)


def bit_map(slot):
    np = slot.np
    p1 = slot.bits.mean(axis=0)
    pairs = slot.cont[1:]
    flips = (slot.bits[1:] != slot.bits[:-1])[pairs].mean(axis=0) if pairs.any() else np.zeros(64)
    rows = []
    for byte in range(8):
        cells = []
        for bit in range(7, -1, -1):
            i = byte * 8 + bit
            if p1[i] == 0:
                cells.append("   .")
            elif p1[i] == 1:
                cells.append("   #")
            elif flips[i] < 0.01:
                cells.append("   r")
            else:
                cells.append(f"{min(100, round(flips[i] * 100)):4d}")
        rows.append(f"  byte {byte} (bits {byte * 8 + 7:2d}..{byte * 8:2d}) " + "".join(cells))
    active = (p1 > 0) & (p1 < 1)
    return rows, active, flips


def counters(slot, active):
    """Fields that step by one (either way) between consecutive frames and use most of their range."""
    np = slot.np
    found = []
    pairs = slot.cont[1:]
    if pairs.sum() < 20:
        return found
    for length in range(8, 1, -1):
        for start in range(0, 65 - length):
            idx = list(range(start, start + length))
            if not active[idx].all() or any(set(idx) <= set(f[1]) for f in found):
                continue
            v = slot.field(idx)
            d = ((v[1:] - v[:-1]) % (1 << length))[pairs]
            up, down = (d == 1).mean(), (d == (1 << length) - 1).mean()
            if max(up, down) >= 0.9 and len(np.unique(v)) >= 0.75 * (1 << length):
                found.append((f"bits {start}-{start + length - 1} ({length}-bit, {'+1' if up >= down else '-1'} per frame)", idx))
    return found


def crc8_j1850(rows):
    table = []
    for i in range(256):
        c = i
        for _ in range(8):
            c = ((c << 1) ^ 0x1D) & 0xFF if c & 0x80 else (c << 1) & 0xFF
        table.append(c)
    import numpy as np
    table = np.array(table, dtype=np.int64)
    crc = np.full(rows.shape[0], 0xFF, dtype=np.int64)
    for j in range(rows.shape[1]):
        crc = table[crc ^ rows[:, j]]
    return crc ^ 0xFF


def checksums(slot, ident):
    np = slot.np
    found = []
    p = slot.payload.astype(np.int64)
    for k in range(8):
        others = np.delete(p, k, axis=1)
        s = others.sum(axis=1)
        x = np.bitwise_xor.reduce(others, axis=1)
        idbytes = (ident >> 8) + (ident & 0xFF)
        tests = {"sum": s & 0xFF, "inverted sum": ~s & 0xFF, "xor": x, "inverted xor": ~x & 0xFF,
                 "sum with the ID": (s + idbytes) & 0xFF, "CRC-8 SAE J1850": crc8_j1850(others)}
        for name, v in tests.items():
            hit = (v == p[:, k]).mean()
            if hit >= 0.95 and len(np.unique(p[:, k])) > 4:
                found.append((f"byte {k} = {name} of the other bytes ({hit:.0%})", list(range(8 * k, 8 * k + 8))))
                break
    return found


def candidates(active, excluded, min_len=2, max_len=16):
    """Contiguous fields whose top and bottom bits change and that avoid counters and checksums."""
    out = []
    ok = lambda idx: active[idx[0]] and active[idx[-1]] and not excluded[idx].any()
    for length in range(min_len, max_len + 1):
        for start in range(0, 65 - length):
            idx = list(range(start, start + length))
            if ok(idx):
                out.append((f"bits {start}-{start + length - 1}", idx))
        for msb in range(64):
            idx = motorola(msb, length)
            if idx and idx[0] // 8 != idx[-1] // 8 and ok(idx):
                out.append((f"motorola msb {msb}+{length} (bytes {msb // 8}-{idx[0] // 8})", idx))
    return out


def correlate(np, values, ref):
    """Pearson r of a field against a reference, with the least-squares map ref = a * raw + b, or None."""
    m = np.isfinite(ref)
    n = int(m.sum())
    if n < 30:
        return None
    v, r = values[m].astype(float), ref[m]
    sv, sr = v.std(), r.std()
    if sv == 0 or sr == 0:
        return None
    c = float(((v - v.mean()) * (r - r.mean())).mean() / (sv * sr))
    a = c * sr / sv
    return c, a, float(r.mean() - a * v.mean()), n


def best_fields(slot, cands, refs, top):
    """Per reference, the fields (unsigned or signed) with the strongest linear relation, overlapping ones folded."""
    np = slot.np
    results = {name: [] for name in refs}
    for label, idx in cands:
        for signed in (False, True):
            v = slot.field(idx, signed)
            for name, (_, ref) in refs.items():
                c = correlate(np, v, ref)
                if c is not None:
                    results[name].append((abs(c[0]), label + (" signed" if signed else ""), idx, c))
    picked = {}
    for name, rows in results.items():
        # Between equals the decoder's LSB-first order wins (a byte-swapped reading of small values is a scaled copy),
        # then the widest field, as a sign-extended field reads the same as its narrower copies.
        rows.sort(key=lambda r: (-round(r[0], 3), r[1].startswith("motorola"), -len(r[2])))
        keep = []
        for row in rows:
            if all(len(set(row[2]) & set(k[2])) <= len(row[2]) // 2 for k in keep):
                keep.append(row)
            if len(keep) == top:
                break
        picked[name] = keep
    return picked


def objects_of(slot, frames):
    """The app's decoded objects in this slot, split into episodes at gaps, class changes and jumps."""
    np = slot.np
    dec = [decode_target(f) for f in frames]
    present = np.array([bool(d and d["object"]) for d in dec])
    x = np.array([d["x"] if d and d["object"] else np.nan for d in dec], dtype=float)
    y = np.array([d["y"] if d and d["object"] else np.nan for d in dec], dtype=float)
    cls = np.array([d["type"] if d else 0 for d in dec])
    return episodes(np, slot, present, x, y, cls)


def episodes(np, slot, present, x, y, cls):
    ep = np.full(slot.n, -1)
    current = -1
    for i in range(slot.n):
        if not present[i]:
            continue
        same = (i > 0 and slot.cont[i] and present[i - 1] and cls[i] == cls[i - 1]
                and abs(y[i] - y[i - 1]) <= 3.0 and abs(x[i] - x[i - 1]) <= 1.5)
        if not same:
            current += 1
        ep[i] = current
    return present, x, y, ep


def velocity(np, t, v, ep, half=5):
    """d(v)/dt within each episode from symmetric differences up to `half` frames apart, weighted like a regression."""
    out = np.full(len(v), np.nan)
    num = np.zeros(len(v))
    den = np.zeros(len(v))
    for k in range(1, half + 1):
        a, b = np.arange(0, len(v) - 2 * k), np.arange(2 * k, len(v))
        mid = a + k
        ok = (ep[a] >= 0) & (ep[a] == ep[b]) & (ep[mid] == ep[a]) & (t[b] > t[a])
        num[mid[ok]] += k * k * (v[b[ok]] - v[a[ok]]) / (t[b[ok]] - t[a[ok]])
        den[mid[ok]] += k * k
    have = den >= 1 + 4 + 9
    out[have] = num[have] / den[have]
    return out


def track_ids(slot, cands, present, ep, top):
    """Fields steady within an object's episode that change when a new object takes the slot."""
    np = slot.np
    inside = np.zeros(slot.n, dtype=bool)
    inside[1:] = (ep[1:] >= 0) & (ep[1:] == ep[:-1])
    last_of = {}
    for i in range(slot.n):
        if ep[i] >= 0:
            last_of[ep[i]] = i
    first_of = {ep[i]: i for i in reversed(range(slot.n)) if ep[i] >= 0}
    handovers = [(last_of[e - 1], first_of[e]) for e in range(1, int(ep.max()) + 1)
                 if e - 1 in last_of and e in first_of and slot.t[first_of[e]] - slot.t[last_of[e - 1]] <= 2.0
                 and slot.session[first_of[e]] == slot.session[last_of[e - 1]]]
    if inside.sum() < 50 or len(handovers) < 5:
        return [], len(handovers)
    before = np.array([a for a, _ in handovers])
    after = np.array([b for _, b in handovers])
    rows = []
    for label, idx in cands:
        if len(idx) > 10:
            continue
        v = slot.field(idx)
        steady = (v[1:] == v[:-1])[inside[1:]].mean()
        changes = (v[after] != v[before]).mean()
        distinct = len(np.unique(v[present]))
        if steady >= 0.9 and distinct >= 3:
            rows.append((steady * changes, label, idx, steady, changes, distinct))
    rows.sort(key=lambda r: (-round(r[0], 3), r[1].startswith("motorola"), -len(r[2])))
    keep = []
    for r in rows:
        if all(not set(r[2]) & set(k[2]) for k in keep):
            keep.append(r)
        if len(keep) == top:
            break
    return keep, len(handovers)


Y_VARIANTS = (("unsigned 0.1 m - 10", False, 0.1, -10.0), ("unsigned 0.1 m", False, 0.1, 0.0), ("signed 0.1 m", True, 0.1, 0.0))
X_VARIANTS = (("unsigned 0.1 m - 12", False, 0.1, -12.0), ("signed 0.1 m", True, 0.1, 0.0))


def layout_hypotheses():
    front, rear = LAYOUTS[FRONT], LAYOUTS[REAR]
    out = [("the current rear layout (y 16, class 48, primary 47)", rear),
           ("the 0x295 layout (y 40, class 20, primary 19)", front)]
    for name, base in (("0x295", front), ("rear", rear)):
        for shift in (-24, -16, -8, 8, 16, 24):
            moved = Layout(base.x + shift, base.y + shift, base.cls + shift, base.primary + shift)
            fields = [moved.x, moved.x + 7, moved.y, moved.y + 10, moved.cls, moved.cls + 3, moved.primary]
            if min(fields) >= 8 and max(fields) <= 63:
                out.append((f"the {name} layout shifted {shift:+d} bits", moved))
    return out


def score_layout(slot, layout, yv, xv, bsd_side, excluded):
    np = slot.np
    used = [layout.primary] + list(range(layout.cls, layout.cls + 4)) + list(range(layout.x, layout.x + 8)) \
        + list(range(layout.y, layout.y + 11))
    if excluded[used].any():
        return None
    cls = slot.le(layout.cls, 4)
    present = (cls >= 1) & (cls <= 4)
    count = int(present.sum())
    if count < 20:
        return None
    y = slot.le(layout.y, 11, yv[1]) * yv[2] + yv[3]
    x = slot.le(layout.x, 8, xv[1]) * xv[2] + xv[3]
    in_range = ((np.abs(x) <= 12) & (y >= -60) & (y <= 160))[present].mean()
    pairs = present[1:] & present[:-1] & slot.cont[1:]
    if pairs.sum() < 10:
        return None
    smooth_y = (np.abs(np.diff(y)) <= 1.0)[pairs].mean()
    smooth_x = (np.abs(np.diff(x)) <= 0.5)[pairs].mean()
    starts = present & ~np.r_[False, present[:-1] & slot.cont[1:]]
    mean_run = count / max(1, int(starts.sum()))
    score = in_range * smooth_y * smooth_x * min(1.0, mean_run / 10)
    agree = None
    if bsd_side is not None:
        warn = bsd_side >= 1
        if warn.any():
            agree = (float(present[warn].mean()), float(warn[present].mean()))
    return score, count / slot.n, in_range, smooth_y, smooth_x, mean_run, agree


def nearest_bsd(np, slot, bsd, side):
    """The 0x418 level of one side at each frame, from a frame within 0.2 s, else -1."""
    if bsd is None or side is None:
        return None
    t, sess, levels = bsd
    out = np.full(slot.n, -1)
    for s in np.unique(slot.session):
        m = np.where(slot.session == s)[0]
        b = sess == s
        if not b.any():
            continue
        bt, bl, ft = t[b], levels[b, side], slot.t[m]
        i = np.searchsorted(bt, ft)
        lo, hi = np.clip(i - 1, 0, len(bt) - 1), np.clip(i, 0, len(bt) - 1)
        j = np.where(np.abs(bt[lo] - ft) <= np.abs(bt[hi] - ft), lo, hi)
        near = np.abs(bt[j] - ft) <= 0.2
        out[m[near]] = bl[j[near]]
    return out


def class_like(slot, active, excluded, top):
    """3-4 bit fields that are mostly 0, else small codes that persist: where a type code could be."""
    np = slot.np
    rows = []
    for length in (4, 3):
        for start in range(8, 65 - length):
            idx = list(range(start, start + length))
            if not active[idx].any() or excluded[idx].any():
                continue
            v = slot.field(idx)
            zero = (v == 0).mean()
            nonzero = v != 0
            if not 0.02 <= zero <= 0.995:
                continue
            small = (v[nonzero] <= 7).mean()
            starts = nonzero & ~np.r_[False, nonzero[:-1] & slot.cont[1:]]
            run = nonzero.sum() / max(1, starts.sum())
            values = Counter(v[nonzero].tolist()).most_common(4)
            rows.append((small * min(1.0, run / 10), f"bits {start}-{start + length - 1}", idx, zero, values, run))
    # The decoder's type codes sit on nibble boundaries; between equals the aligned, wider field wins.
    rows.sort(key=lambda r: (-round(r[0], 3), r[2][0] % 4 != 0, -len(r[2])))
    keep = []
    for r in rows:
        if all(not set(r[2]) & set(k[2]) for k in keep):
            keep.append(r)
        if len(keep) == top:
            break
    return keep


def analyze(frames, keys, top, plots, wheelbase, ratio, min_frames, out=sys.stdout):
    try:
        import numpy as np
    except ImportError:
        raise SystemExit("analyze needs numpy: pip install numpy")
    w = lambda s="": print(s, file=out)
    match = key_filter(keys)
    by_key = defaultdict(list)
    for f in frames:
        by_key[(f.id, f.mux)].append(f)
    bsd_frames = by_key.get((BLIND_SPOT, 0), [])
    bsd = None
    if bsd_frames:
        bsd = (np.array([f.t for f in bsd_frames]), np.array([f.session for f in bsd_frames]),
               np.array([blind_spot(f) for f in bsd_frames]))
    for (ident, mux), fs in sorted(by_key.items()):
        if not match(fs[0]) or len(fs) < min_frames:
            continue
        slot = Slot(np, fs, wheelbase, ratio)
        name = slot_name(ident, mux) or ("blind spot" if ident == BLIND_SPOT else "")
        w(f"== {ident:03x}/{mux}{' (' + name + ')' if name else ''}: {slot.n} frames")
        rows, active, flips = bit_map(slot)
        w("bits: rows are payload bytes, columns bits high to low; . never set, # always set, r changes in under 1%"
          " of frames, else the % of frames it flips")
        for r in rows:
            w(r)
        if not active.any():
            w("no bit ever changes: nothing to decode in this slot")
            w()
            continue
        excluded = np.zeros(64, dtype=bool)
        excluded[:8] = ident in LAYOUTS  # byte 0 repeats the mux
        for label, idx in counters(slot, active) + checksums(slot, ident):
            w(f"counter/checksum: {label}")
            excluded[idx] = True
        cands = candidates(active, excluded)
        present, x, y, ep = (objects_of(slot, fs) if ident in LAYOUTS
                             else (np.zeros(slot.n, bool), None, None, np.full(slot.n, -1)))
        layout = LAYOUTS.get(ident)
        if ident in LAYOUTS:
            runs = present.sum() / max(1, int(ep.max()) + 1)
            w(f"the app's decoder: {int(present.sum())} object frames in {int(ep.max()) + 1} episodes"
              + (f", {runs:.1f} frames each: objects that jump like this mean the layout is wrong" if present.sum() and runs < 5 else ""))
            if present.sum() < 50 or runs < 5:
                present = np.zeros(slot.n, bool)
                best = rear_hypotheses(np, w, slot, mux, active, excluded, bsd, top)
                if best is not None:
                    layout, yv, xv, label = best
                    present, x, y, ep = hypothesis_objects(np, slot, layout, yv, xv)
                    w(f"the searches below read objects with {label}")
        refs = {"ego speed (m/s)": ("speed", slot.speed), "steering (deg)": ("steering", slot.steering),
                "yaw rate (deg/s, from steering unless recorded)": ("yaw", slot.yaw)}
        known = np.zeros(64, dtype=bool)
        if present.sum() >= 50:
            known[[layout.primary] + list(range(layout.cls, layout.cls + 4)) + list(range(layout.x, layout.x + 8))
                  + list(range(layout.y, layout.y + (8 if layout.legacy else 11)))] = True
            refs["the slot's dy/dt (m/s): relative speed"] = ("dy/dt", velocity(np, slot.t, y, ep))
            refs["the slot's dx/dt (m/s)"] = ("dx/dt", velocity(np, slot.t, x, ep))
            w("the objects' x, y, type and primary bits are left out of the searches below")
        unknown = [(label, idx) for label, idx in cands if not known[idx].any()]
        w(f"{len(unknown)} candidate fields")
        for ref, rows in best_fields(slot, unknown, refs, top).items():
            if rows:
                w(f"vs {ref}:")
                for absr, label, idx, (r, a, b, n) in rows:
                    w(f"  {label}: r={r:+.2f} over {n} frames, {refs[ref][0]} = {a:.4g} * raw {b:+.4g}")
        if ident in LAYOUTS:
            ids, handovers = track_ids(slot, unknown, present, ep, top)
            if ids:
                w(f"track id candidates ({handovers} object changes):")
                for score, label, idx, steady, changes, distinct in ids:
                    w(f"  {label}: steady in {steady:.0%} of frames within an object, changes at {changes:.0%} of new"
                      f" objects, {distinct} values")
            elif present.sum() >= 50:
                w(f"track id: no steady field ({handovers} object changes)")
        if plots:
            plot_slot(np, Path(plots), f"{ident:03x}-{mux}", slot, flips, active)
        w()


def hypothesis_objects(np, slot, layout, yv, xv):
    """Objects as a layout hypothesis reads them, split into episodes like the app's."""
    cls = slot.le(layout.cls, 4)
    present = (cls >= 1) & (cls <= 4)
    y = slot.le(layout.y, 11, yv[1]) * yv[2] + yv[3]
    x = slot.le(layout.x, 8, xv[1]) * xv[2] + xv[3]
    return episodes(np, slot, present, np.where(present, x, np.nan), np.where(present, y, np.nan), cls)


def rear_hypotheses(np, w, slot, mux, active, excluded, bsd, top):
    """Prints the layout hypotheses for a slot the app cannot decode; returns the best plausible one, or None."""
    side = {1: 0, 3: 1}.get(mux)
    bsd_side = nearest_bsd(np, slot, bsd, side) if side is not None else None
    rows = []
    for label, layout in layout_hypotheses():
        for yv in Y_VARIANTS:
            for xv in X_VARIANTS:
                s = score_layout(slot, layout, yv, xv, bsd_side, excluded)
                if s is not None:
                    rows.append((s[0], f"{label}, y {yv[0]}, x {xv[0]}", s, (layout, yv, xv)))
    rows.sort(key=lambda r: -r[0])
    if rows:
        w("layout hypotheses, best first (present = type 1-4; smooth = consecutive frames move under 1 m in y, 0.5 m in x):")
        for score, label, (_, frac, in_range, sy, sx, run, agree), _ in rows[:top]:
            w(f"  {score:.2f} {label}: present {frac:.1%}, in range {in_range:.0%}, smooth y {sy:.0%} x {sx:.0%},"
              f" mean run {run:.0f} frames" + (f", present while the blind spot warns {agree[0]:.0%},"
                                               f" warns while present {agree[1]:.0%}" if agree else ""))
    else:
        w("layout hypotheses: no layout reads a type 1-4 in 20 frames or more")
    classes = class_like(slot, active, excluded, top)
    for score, label, idx, zero, values, run in classes:
        w(f"  class-like {label}: 0 in {zero:.0%} of frames, most common others "
          + " ".join(f"{v}:{c}" for v, c in values) + f", runs of {run:.0f} frames")
    changing = [i for i in range(64) if active[i] and not excluded[i]]
    if not rows and not classes:
        w("verdict: no layout or type-like field finds objects here; "
          + (f"apart from counters and checksums only bits {compact(changing)} change" if changing
             else "only counters and checksums change, so the slot looks unused on this car"))
    elif rows and rows[0][0] >= 0.5:
        w(f"verdict: {rows[0][1]} reads plausible objects; check it against the blind-spot warnings and a drive video")
        return rows[0][3] + (rows[0][1],)
    return None


def compact(indices):
    """1,2,3,7 -> 1-3,7."""
    out, start = [], None
    for i, v in enumerate(indices):
        if start is None:
            start = v
        if i + 1 == len(indices) or indices[i + 1] != v + 1:
            out.append(f"{start}-{v}" if v > start else str(v))
            start = None
    return ",".join(out)


def plot_slot(np, folder, name, slot, flips, active):
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
    except ImportError:
        raise SystemExit("--plots needs matplotlib")
    folder.mkdir(parents=True, exist_ok=True)
    grid = np.where(active, flips, np.nan).reshape(8, 8)[:, ::-1]
    fig, ax = plt.subplots(figsize=(5, 5))
    im = ax.imshow(grid, cmap="viridis", vmin=0, vmax=1)
    ax.set_xticks(range(8), [str(b) for b in range(7, -1, -1)])
    ax.set_yticks(range(8), [f"byte {b}" for b in range(8)])
    ax.set_xlabel("bit")
    ax.set_title(f"{name}: share of frames each bit flips")
    fig.colorbar(im, ax=ax)
    fig.savefig(folder / f"{name}-bits.png", dpi=120, bbox_inches="tight")
    plt.close(fig)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="command", required=True)
    for name in ("summary", "dump", "analyze"):
        p = sub.add_parser(name)
        p.add_argument("paths", nargs="+", help="capture files or folders")
        if name != "summary":
            p.add_argument("--key", action="append", help="291/1 for one slot, 291 for every mux (repeatable)")
    sub.choices["dump"].add_argument("--json", action="store_true", help="JSON lines instead of CSV")
    a = sub.choices["analyze"]
    a.add_argument("--top", type=int, default=5, help="results per list")
    a.add_argument("--plots", help="also write PNG bit maps to this folder")
    a.add_argument("--wheelbase", type=float, default=2.92, help="metres, for the yaw rate from steering (Seal 2.92)")
    a.add_argument("--steer-ratio", type=float, default=13.0, help="steering-wheel to road-wheel ratio")
    a.add_argument("--min-frames", type=int, default=100)
    args = ap.parse_args(argv)
    segments, frames = read_captures(args.paths)
    if not segments:
        raise SystemExit("no capture files found")
    if args.command == "summary":
        summary(segments, frames)
    elif args.command == "dump":
        dump(frames, args.key, args.json)
    else:
        analyze(frames, args.key, args.top, args.plots, args.wheelbase, args.steer_ratio, args.min_frames)


if __name__ == "__main__":
    main()
