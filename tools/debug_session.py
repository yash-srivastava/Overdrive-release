#!/usr/bin/env python3
"""Read a local debug export (Python 3.9+).

Start with the summary. Check reason, dropped, rotatedOut and unreadable.
Use --incidents to find an event, then --around MONO_NS or --link ID.
Compare --windows across sessions for aggregate counts and worst latencies.
--profile computes nearest-rank percentiles only for individually timed calls.
Temporary files may need as much space as the uncompressed session.
"""

import argparse
import json
import re
import sqlite3
import tempfile
import zipfile
from pathlib import Path


def timeline(archive, summary, db, options):
    db.execute("CREATE TABLE events(t INTEGER, pid INTEGER, seq INTEGER, row TEXT)")
    db.execute("CREATE TABLE timings(site TEXT, ns INTEGER, cpu INTEGER)")
    db.execute("CREATE TABLE windows(site TEXT, n INTEGER, slow INTEGER, worst INTEGER, elapsed INTEGER)")
    for item in archive.infolist():
        if not re.fullmatch(r"events-[0-9]+\.jsonl", item.filename):
            continue
        with archive.open(item) as lines:
            while line := lines.readline(256 * 1024):
                if not line.endswith(b"\n"):
                    raise ValueError(f"Oversize or incomplete row in {item.filename}")
                event = json.loads(line)
                if event["session"] != summary["session"]:
                    raise ValueError("Mixed sessions")
                if any(value and value != event.get(field) for field, value in (
                    ("component", options.component), ("category", options.category),
                    ("process", options.process), ("trace", options.trace),
                )):
                    continue
                if options.link is not None and options.link != event.get("link"):
                    continue
                if options.around is not None and abs(event["monoNs"] - options.around) > options.seconds * 1e9:
                    continue
                if options.incidents and not (event.get("anomaly") or event["severity"] in {"ERROR", "FATAL"}):
                    continue
                if options.windows:
                    if event["category"] == "frames" and event["event"] == "window":
                        key = "/".join(event[field] for field in ("process", "site"))
                        db.execute("INSERT INTO windows VALUES(?,?,?,?,?)", (
                            key, event["frames"], event["slow32ms"], event["maxFrameNs"],
                            event.get("windowMs")))
                    continue
                if options.profile:
                    if "durationNs" in event:
                        key = "/".join(event[field] for field in ("process", "category", "site", "event"))
                        db.execute("INSERT INTO timings VALUES(?,?,?)",
                                   (key, event["durationNs"], event.get("cpuNs")))
                    continue
                db.execute("INSERT INTO events VALUES(?,?,?,?)", (
                    event["monoNs"], event["pid"], event["seq"], line.decode("utf-8").strip()))
    if options.windows:
        # Idle windows may be omitted. elapsedMs covers only the windows present.
        for fields in db.execute("""SELECT site, COUNT(*), SUM(n), SUM(slow), MAX(worst), SUM(elapsed)
                                    FROM windows GROUP BY site ORDER BY site"""):
            print(json.dumps(dict(zip(("site", "windows", "calls", "slow32ms", "maxNs", "elapsedMs"), fields))))
        return
    if options.profile:
        # Nearest-rank percentiles. Only the retained, selected rows enter the distribution.
        db.execute("CREATE INDEX durations ON timings(site,ns)")
        query = """WITH ranked AS (
            SELECT site, ns, cpu, ROW_NUMBER() OVER (PARTITION BY site ORDER BY ns) AS rank,
                   COUNT(*) OVER (PARTITION BY site) AS n FROM timings
        ) SELECT site, COUNT(*), SUM(ns), SUM(cpu),
                 MIN(CASE WHEN rank * 100 >= n * 50 THEN ns END),
                 MIN(CASE WHEN rank * 100 >= n * 95 THEN ns END),
                 MAX(ns) FROM ranked GROUP BY site ORDER BY SUM(ns) DESC, site"""
        for fields in db.execute(query):
            print(json.dumps(dict(zip(("site", "calls", "totalNs", "cpuNs", "p50Ns", "p95Ns", "maxNs"), fields))))
        return
    for row, in db.execute("SELECT row FROM events ORDER BY t,pid,seq"):
        print(row)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--timeline", action="store_true", help="Print ordered JSON Lines instead of the summary")
    parser.add_argument("--incidents", action="store_true", help="Show errors, fatal events and flagged anomalies")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--windows", action="store_true", help="Combine frame, swap and inference windows by site")
    mode.add_argument("--profile", action="store_true", help="Rank retained timed sites by total elapsed time")
    parser.add_argument("--around", type=int, metavar="MONO_NS", help="Center the selection on an event timestamp")
    parser.add_argument("--seconds", type=float, default=5, help="Seconds before and after the selected timestamp")
    parser.add_argument("--link", type=int, help="Match a native loopback request across processes")
    for field in ("process", "category", "component", "trace"):
        parser.add_argument("--" + field)
    options = parser.parse_args()
    if options.seconds < 0:
        parser.error("--seconds must be non-negative")
    with zipfile.ZipFile(options.archive) as archive:
        if archive.namelist().count("summary.json") != 1 or archive.getinfo("summary.json").file_size > 1024 * 1024:
            raise ValueError("Invalid summary size")
        summary = json.loads(archive.read("summary.json"))
        if not any((options.timeline, options.incidents, options.process, options.category,
                    options.profile, options.windows, options.around is not None, options.link is not None,
                    options.component, options.trace)):
            print(json.dumps(summary, indent=2))
            return
        with tempfile.TemporaryDirectory() as work:
            db = sqlite3.connect(Path(work) / "events.db")
            try:
                timeline(archive, summary, db, options)
            finally:
                db.close()


if __name__ == "__main__":
    main()
