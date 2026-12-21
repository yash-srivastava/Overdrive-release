#!/usr/bin/env python3
"""Read a local debug export (Python 3.9+).

Start with the summary. Check reason, dropped, rotatedOut and unreadable.
Use --explain for triage, then --around MONO_NS --before 60 --after 20 or --link ID.
--coverage reports source continuity. Sequence gaps and drop reports may overlap. Never sum them.
--context prints the protected incident metadata and rows separately to avoid double counting.
--incidents includes interrupted transport. --perfetto emits Trace Event JSON.
Check coverage before comparing sessions. Missing intervals are unknown.
Compare --windows across sessions for aggregate counts and worst latencies.
--profile computes nearest-rank percentiles for timed calls. unionNs counts overlapping
intervals once per site. It includes waiting. Do not sum it across sites.
Use --epoch with --trip or --flow if an alias was reused after reconnecting.
Temporary files may need as much space as the uncompressed session.
"""

import argparse
import json
import math
import re
import sqlite3
import tempfile
import zipfile
from pathlib import Path


def bounds(event):
    end = event["monoNs"]
    start = event.get("startedNs", end - event.get("durationNs", event.get("windowMs", 0) * 1_000_000))
    # Emission may follow completion. Keep serialization and queue delay out of the measured span.
    if "startedNs" in event and "durationNs" in event:
        end = start + event["durationNs"]
    return min(start, end), end


def incident(event):
    return (event.get("anomaly") or event.get("anomalies") or event["severity"] in {"ERROR", "FATAL"}
            or event.get("dropped", 0) > 0 and event["category"] == "session"
            or event["event"] in {"daemon_drain_timeout", "daemon_unavailable", "incomplete_tail",
                                  "clock_jump", "coverage_gap"})


def trace_events(rows):
    # The trace uses a session-relative origin. Keep only typed operation metadata.
    origin = None
    for encoded, in rows:
        event = json.loads(encoded)
        start, end = bounds(event)
        if origin is None:
            origin = start
        args = {k: event[k] for k in ("severity", "anomaly", "anomalies", "site", "trace", "span",
                                       "parent", "link", "route", "status", "outcome", "epoch",
                                       "rowSeq", "cpuNs", "trip", "generation", "flow", "queueNs",
                                       "fetchNs", "deliveryNs", "streamNs", "windowMs", "stages",
                                       "on", "authoritative", "success", "persisted", "voltageAgeMs",
                                       "expectedIdleMs", "idleMs", "processChanged", "serviceCoverage",
                                       "hardwareSource", "pressureMs", "sleepMs", "coverageGap") if k in event}
        common = dict(pid=event["pid"], tid=event.get("tid", 0), ts=(start - origin) / 1000)
        item = dict(common, cat=event["category"], name=event["event"], args=args)
        if start < end:
            item.update(ph="X", dur=(end - start) / 1000)
        else:
            item.update(ph="i", s="t")
        yield item
        for group in (event, event.get("pipeline", {}), event.get("cpuBusyPct", {})):
            for field in ("cpu", "cpuPct", "rssKb", "heapBytes", "runnable", "fds", "pending",
                          "maxFrameNs", "queue", "frames", "waitNs", "delayMs", "drops"):
                if isinstance(group.get(field), (int, float)):
                    yield dict(common, ph="C", name=event["process"] + "/" + field,
                               ts=(end - origin) / 1000, args={"value": group[field]})


def explain(event):
    reasons = set(event.get("anomalies", [])) | {event.get("anomaly")}
    hints = []
    for key, hint in (
        ("system_pressure", "Compare runnable delay with CPU time, queue age and missed deadlines."),
        ("slow_inference", "Compare detector latency with its own threshold and scheduler wait."),
        ("encoder_stall", "Check capture, codec input, output and mux progress across this generation."),
        ("main_stall", "Inspect overlapping work, scheduler delay and main-thread stack."),
        ("heap_growth_after_gc", "Compare retained heap after equivalent lifecycle cycles."),
        ("slow_operation", "Separate queue time from execution, IPC and storage latency."),
        ("dispatch_drops", "Check queue delay, callbacks and delivery before assuming source loss."),
        ("stale_voltage", "Check sample age against the observed ACC state and poll generation."),
        ("energy_disagreement", "Verify genuine boundaries and signs on both energy sources."),
        ("charging_write_pending", "Find the next persistence result before declaring a lost sample."),
        ("write_incomplete", "Follow the trip alias to its write, affected rows and key outcome."),
        ("queue_delay", "Compare admission with worker start, then inspect overlapping requests."),
        ("encoder_start_delay", "Compare the first acquired frame, codec output and mux write."),
        ("mux_write_failed", "Check storage headroom and the last accepted write in this generation."),
        ("parked_poll", "Compare expected cadence, ACC source and poll generation."),
    ):
        if key in reasons:
            hints.append(hint)
    return dict(observed=event, nextChecks=hints or ["Check adjacent transitions and recording integrity."])


def timeline(archive, summary, db, options):
    db.execute("CREATE TABLE events(start INTEGER, t INTEGER, pid INTEGER, seq INTEGER, row TEXT)")
    db.execute("CREATE TABLE timings(site TEXT, ns INTEGER, cpu INTEGER, start INTEGER, finish INTEGER)")
    db.execute("CREATE TABLE windows(site TEXT, n INTEGER, slow INTEGER, worst INTEGER, elapsed INTEGER, threshold INTEGER)")
    db.execute("CREATE TABLE sources(epoch TEXT, role TEXT, seq INTEGER, endMarker INTEGER, lost INTEGER)")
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
                if options.coverage:
                    db.execute("INSERT INTO sources VALUES(?,?,?,?,?)", (
                        event.get("epoch"), event["process"], event.get("rowSeq"),
                        int(event.get("event") in {"stop", "disconnected"}), event.get("dropped", 0)))
                    continue
                if any(value and value != event.get(field) for field, value in (
                    ("component", options.component), ("category", options.category),
                    ("process", options.process), ("trace", options.trace), ("epoch", options.epoch),
                )):
                    continue
                if options.trip is not None and options.trip != event.get("trip"):
                    continue
                if options.flow is not None and options.flow != event.get("flow"):
                    continue
                if options.link is not None and options.link != event.get("link"):
                    continue
                start, end = bounds(event)
                if options.around is not None:
                    if end < options.around - options.before or start > options.around + options.after:
                        continue
                if (options.incidents or options.explain) and not incident(event):
                    continue
                if options.windows:
                    if event["category"] == "frames" and event["event"] == "window":
                        key = "/".join(event[field] for field in ("process", "site"))
                        db.execute("INSERT INTO windows VALUES(?,?,?,?,?,?)", (
                            key, event["frames"], event.get("slowCount", event.get("slow32ms")),
                            event["maxFrameNs"], event.get("windowMs"), event.get("slowThresholdMs", 32)))
                    continue
                if options.profile:
                    if "durationNs" in event:
                        key = "/".join(event[field] for field in ("process", "category", "site", "event"))
                        for dim in ("route", "outcome", "status"):
                            if dim in event:
                                key += "/" + str(event[dim])
                        db.execute("INSERT INTO timings VALUES(?,?,?,?,?)",
                                   (key, event["durationNs"], event.get("cpuNs"), start, end))
                    continue
                db.execute("INSERT INTO events VALUES(?,?,?,?,?)", (
                    start, end, event["pid"], event.get("rowSeq", event.get("seq", 0)), line.decode("utf-8").strip()))
    if options.coverage:
        print(json.dumps({key: summary.get(key) for key in (
            "reason", "projection", "interrupted", "rotatedOut", "dropped", "droppedTotal", "unreadable",
            "skippedSegments", "skippedContext", "integrity")}))
        query = """SELECT epoch,role,COUNT(*),COUNT(DISTINCT seq),MAX(seq),MAX(endMarker),MAX(lost)
                   FROM sources GROUP BY role,epoch ORDER BY role,epoch"""
        for epoch, role, count, unique, last, closed, lost in db.execute(query):
            print(json.dumps(dict(process=role, epoch=epoch, retained=count, reportedDrops=lost,
                                  sequenceGaps=last-unique if last is not None else None,
                                  duplicates=count-unique if unique else None,
                                  tail="marker" if closed else "unknown")))
        return
    if options.windows:
        # Idle windows may be omitted. elapsedMs covers only the windows present.
        for site, count, n, slow, worst, elapsed, threshold in db.execute("""
                SELECT site, COUNT(*), SUM(n), SUM(slow), MAX(worst), SUM(elapsed), threshold
                FROM windows GROUP BY site,threshold ORDER BY site,threshold"""):
            row = dict(site=site, windows=count, calls=n, maxNs=worst, elapsedMs=elapsed)
            if threshold == 32:
                row["slow32ms"] = slow
            else:
                row.update(slowThresholdMs=threshold, slowCount=slow)
            print(json.dumps(row))
        return
    if options.profile:
        # Nearest-rank percentiles. Only the retained, selected rows enter the distribution.
        db.execute("CREATE INDEX durations ON timings(site,ns)")
        query = """WITH ranked AS (
            SELECT site, ns, cpu, ROW_NUMBER() OVER (PARTITION BY site ORDER BY ns) AS rank,
                   COUNT(*) OVER (PARTITION BY site) AS n, start, finish,
                   MAX(finish) OVER (PARTITION BY site ORDER BY start, finish, rowid
                                      ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING) AS prior
            FROM timings
        ) SELECT site, COUNT(*), SUM(ns), SUM(cpu),
                 MIN(CASE WHEN rank * 100 >= n * 50 THEN ns END),
                 MIN(CASE WHEN rank * 100 >= n * 95 THEN ns END),
                 MAX(ns), SUM(MAX(0, finish - MAX(start, COALESCE(prior, start)))), COUNT(cpu)
            FROM ranked GROUP BY site ORDER BY SUM(ns) DESC, site"""
        for fields in db.execute(query):
            print(json.dumps(dict(zip(("site", "calls", "totalNs", "cpuNs", "p50Ns", "p95Ns", "maxNs", "unionNs", "cpuSamples"), fields))))
        return
    if options.perfetto:
        print('{"traceEvents":[')
        for i, item in enumerate(trace_events(db.execute("SELECT row FROM events ORDER BY start,pid,seq"))):
            print(("," if i else "") + json.dumps(item))
        print("]}")
        return
    for row, in db.execute("SELECT row FROM events ORDER BY t,pid,seq"):
        print(json.dumps(explain(json.loads(row))) if options.explain else row)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--timeline", action="store_true", help="Print ordered JSON Lines instead of the summary")
    parser.add_argument("--incidents", action="store_true", help="Show errors, fatal events and flagged anomalies")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--coverage", action="store_true", help="Audit epochs, gaps, duplicate rows and final markers")
    mode.add_argument("--context", action="store_true", help="Read the protected incident snapshot only")
    mode.add_argument("--perfetto", action="store_true", help="Emit local Trace Event JSON for offline viewing")
    mode.add_argument("--explain", action="store_true", help="Show incident evidence and suggested checks")
    mode.add_argument("--windows", action="store_true", help="Combine frame, swap and inference windows by site")
    mode.add_argument("--profile", action="store_true", help="Rank retained timed sites by total elapsed time")
    parser.add_argument("--around", type=int, metavar="MONO_NS", help="Center the selection on an event timestamp")
    parser.add_argument("--seconds", type=float, default=5, help="Seconds before and after the selected timestamp")
    parser.add_argument("--before", type=float, help="Override the lookback in seconds, e.g. 60")
    parser.add_argument("--after", type=float, help="Override the follow-up in seconds, e.g. 20")
    parser.add_argument("--trip", type=int, help="Match an ephemeral trip alias")
    parser.add_argument("--flow", type=int, help="Match a local dashboard or executor handoff")
    parser.add_argument("--link", type=int, help="Match a native loopback request across processes")
    for field in ("process", "category", "component", "trace", "epoch"):
        parser.add_argument("--" + field)
    options = parser.parse_args()
    if (options.context or options.coverage) and any((options.timeline, options.incidents,
            options.trip is not None, options.flow is not None, options.link is not None, options.component,
            options.process, options.category, options.trace, options.epoch, options.around is not None)):
        parser.error("--context and --coverage inspect the whole archive and cannot be filtered")
    for name in ("before", "after"):
        value = getattr(options, name)
        if value is not None and options.around is None:
            parser.error("--before and --after require --around")
        value = options.seconds if value is None else value
        if not math.isfinite(value) or value < 0:
            parser.error("Intervals must be finite and non-negative")
        setattr(options, name, round(value * 1e9))
    with zipfile.ZipFile(options.archive) as archive:
        if archive.namelist().count("summary.json") != 1 or archive.getinfo("summary.json").file_size > 1024 * 1024:
            raise ValueError("Invalid summary size")
        summary = json.loads(archive.read("summary.json"))
        if options.context:
            if "context.jsonl" not in archive.namelist():
                parser.error("No protected incident in this archive")
            if archive.getinfo("context.jsonl").file_size > 1024 * 1024:
                parser.error("Oversized incident")
            header, *rows = [json.loads(line) for line in archive.read("context.jsonl").splitlines()]
            if len(rows) != header["rows"] or any(row["session"] != summary["session"] for row in rows):
                parser.error("Incomplete or mixed incident")
            print(json.dumps(header))
            for row in sorted(rows, key=lambda row: row["monoNs"]):
                print(json.dumps(row))
            return
        if not any((options.coverage, options.trip is not None, options.flow is not None, options.perfetto, options.explain, options.timeline, options.incidents, options.process, options.category,
                    options.profile, options.windows, options.around is not None, options.link is not None,
                    options.component, options.trace, options.epoch)):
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
