#!/usr/bin/env python3
"""One table row per scenario, from many cycles of iteration metrics.

scripts/extract_metrics.py writes the numbers of each iteration. Kept from every cycle, those
records are what a scenario or a fix is measured against: how often a scenario makes the
harness abort, how long the producer stalled, how long the test still needed after the chaos
- and whether any of that changed. A time window (--since / --until, by each iteration's
start) compares the cycles before a fix with those after it.

Usage: metrics_table.py [--since ISO] [--until ISO] [<metrics-archive.zip> | <directory>]...
    A directory is searched for unpacked metrics (…/metrics/iter-N.json with a build-info.txt
    next to the metrics directory). Prints a tab separated table.

Percentiles take the nearest rank; iterations without a value are left out of it.
A lane that was not applicable on the platform (its harness said so) is no sample either:
those iterations are counted in their own column, not_applicable.
"""

from __future__ import annotations

import json
import re
import sys
import zipfile
from collections.abc import Iterable
from pathlib import Path
from typing import Any

SUMS = (
    "send_failures",
    "send_wait_timeouts",
    "expired_events",
    "aborts_est",
    "producer_recreates",
    "commit_skips",
    "lost",
)
COLUMNS = (
    "test",
    "iterations",
    "red",
    "unknown",
    "not_applicable",
    *SUMS,
    "stall_p50",
    "stall_p90",
    "stall_max",
    "after_chaos_p50",
    "duration_p50",
)
STALL = "max_resumed_stall_ms"
# the verdict of a lane whose subject the platform did not provide (scripts/extract_metrics.py)
NOT_APPLICABLE = "not-applicable"
METRICS_ARCHIVE = re.compile(r"^metrics-(.+)\.zip$")
RECORD = re.compile(r"iter-\d+\.json$")


def percentile(values: Iterable[int | None], rank: int) -> int | None:
    """The nearest-rank percentile of the values that are present; None without any."""
    present = sorted(value for value in values if value is not None)
    if not present:
        return None
    place = (len(present) * rank + 99) // 100 - 1
    return present[min(len(present) - 1, max(0, place))]


def test_name(build_info: str, fallback: str) -> str:
    """The matrix entry a bundle belongs to, as scripts/build-info.sh states it."""
    for line in build_info.splitlines():
        if line.startswith("test_name: ") and line[len("test_name: ") :].strip():
            return line[len("test_name: ") :].strip()
    return fallback


def records_from_zip(path: Path) -> list[dict[str, Any]]:
    """The records of a metrics-<test>.zip: artifacts/metrics/iter-N.json and a build-info.txt."""
    matched = METRICS_ARCHIVE.match(path.name)
    fallback = matched.group(1) if matched else path.stem
    records = []
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        build_info = next((n for n in names if n.endswith("build-info.txt")), None)
        info = archive.read(build_info).decode("utf-8", "replace") if build_info else ""
        source = test_name(info, fallback)
        for name in names:
            if RECORD.search(name):
                record = json.loads(archive.read(name).decode("utf-8", "replace"))
                records.append({**record, "source": source})
    return records


def records_from_dir(path: Path) -> list[dict[str, Any]]:
    """The records below a directory of unpacked bundles (any depth)."""
    records = []
    for record_file in sorted(path.rglob("iter-*.json")):
        if not RECORD.search(record_file.name) or record_file.parent.name != "metrics":
            continue
        build_info = record_file.parent.parent / "build-info.txt"
        info = (
            build_info.read_text(encoding="utf-8", errors="replace")
            if build_info.is_file()
            else ""
        )
        record = json.loads(record_file.read_text(encoding="utf-8", errors="replace"))
        records.append({**record, "source": test_name(info, path.name)})
    return records


def read_records(paths: Iterable[Path]) -> list[dict[str, Any]]:
    """Every iteration record below the given paths; 'source' names the scenario."""
    records = []
    for path in paths:
        if path.is_dir():
            records.extend(records_from_dir(path))
        elif zipfile.is_zipfile(path):
            records.extend(records_from_zip(path))
    return records


def within(
    records: list[dict[str, Any]],
    since: str | None = None,
    until: str | None = None,
) -> list[dict[str, Any]]:
    """The records whose iteration started at or after `since` and before `until` (ISO, UTC)."""
    if since is None and until is None:
        return records
    return [
        record
        for record in records
        if record.get("start") is not None
        and (since is None or record["start"] >= since)
        and (until is None or record["start"] < until)
    ]


def _row(test: str, group: list[dict[str, Any]]) -> dict[str, Any]:
    # a lane that was not applicable on the platform tested nothing: it is counted, not sampled
    samples = [record for record in group if record.get("verdict") != NOT_APPLICABLE]
    return {
        "test": test,
        "iterations": len(samples),
        "red": sum(record.get("verdict") is False for record in samples),
        "unknown": sum(record.get("verdict") is None for record in samples),
        "not_applicable": len(group) - len(samples),
        **{
            column: sum(record.get(column) or 0 for record in samples)
            for column in SUMS
        },
        "stall_p50": percentile((record.get(STALL) for record in samples), 50),
        "stall_p90": percentile((record.get(STALL) for record in samples), 90),
        "stall_max": percentile((record.get(STALL) for record in samples), 100),
        "after_chaos_p50": percentile(
            (record.get("after_chaos_s") for record in samples), 50
        ),
        "duration_p50": percentile(
            (record.get("duration_s") for record in samples), 50
        ),
    }


def summarize(records: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """One row per scenario, in alphabetical order."""
    tests = sorted({record["source"] for record in records})
    return [
        _row(test, [record for record in records if record["source"] == test])
        for test in tests
    ]


def _cell(value: Any) -> str:
    if value is None:
        return ""
    return f"{value:g}" if isinstance(value, float) else str(value)


def table(rows: list[dict[str, Any]]) -> str:
    return "\n".join(
        ["\t".join(COLUMNS)]
        + ["\t".join(_cell(row.get(column)) for column in COLUMNS) for row in rows]
    )


def main(argv: list[str]) -> int:
    since = until = None
    paths: list[Path] = []
    rest = list(argv)
    while rest:
        argument = rest.pop(0)
        if argument in ("--since", "--until") and rest:
            if argument == "--since":
                since = rest.pop(0)
            else:
                until = rest.pop(0)
        elif argument in ("-h", "--help"):
            sys.stdout.write(__doc__.rsplit("Usage:", 1)[1].strip() + "\n")
            return 0
        else:
            paths.append(Path(argument))
    records = within(read_records(paths or [Path(".")]), since=since, until=until)
    sys.stdout.write(table(summarize(records)) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
