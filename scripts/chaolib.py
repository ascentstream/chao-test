"""Helpers shared by the chao-test log tools (extract_metrics, triage, metrics_table)."""

from __future__ import annotations

import datetime
import re
from collections.abc import Iterator
from pathlib import Path
from typing import Callable

# A harness log line starts with its timestamp. Read from the job log instead of the pod log,
# the same line carries an RFC 3339 prefix in front of it, so that is allowed for.
# The harness pods log in UTC.
HARNESS_LINE = re.compile(
    r"^(?:\S+ )?\[(\d{4})-(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2}),(\d{3})\]"
)
# A broker file log line carries its own offset, e.g. 2026-12-22T00:07:06,635+0800.
BROKER_LINE = re.compile(
    # optionally behind the UTC timestamp `kubectl logs` puts in front of the broker's line
    r"^(?:\d{4}-\d{2}-\d{2}T[0-9:.]+Z )?(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2}),(\d{3})([+-]\d{4})"
)


def harness_time_ms(line: str) -> int | None:
    """Milliseconds since the epoch of a harness log line's timestamp, None without one."""
    match = HARNESS_LINE.match(line)
    if match is None:
        return None
    year, month, day, hour, minute, second, millis = (int(g) for g in match.groups())
    return _epoch_ms(
        datetime.timezone.utc, year, month, day, hour, minute, second, millis
    )


def broker_time_ms(line: str) -> int | None:
    """Milliseconds since the epoch of a broker file log line's timestamp, None without one."""
    match = BROKER_LINE.match(line)
    if match is None:
        return None
    year, month, day, hour, minute, second, millis = (
        int(g) for g in match.groups()[:7]
    )
    sign, offset_hour, offset_minute = (
        match.group(8)[0],
        int(match.group(8)[1:3]),
        int(match.group(8)[3:5]),
    )
    offset = datetime.timedelta(hours=offset_hour, minutes=offset_minute)
    zone = datetime.timezone(-offset if sign == "-" else offset)
    return _epoch_ms(zone, year, month, day, hour, minute, second, millis)


def _epoch_ms(
    zone: datetime.timezone,
    year: int,
    month: int,
    day: int,
    hour: int,
    minute: int,
    second: int,
    millis: int,
) -> int | None:
    try:
        stamp = datetime.datetime(year, month, day, hour, minute, second, tzinfo=zone)
    except ValueError:
        return None
    return int(stamp.timestamp()) * 1000 + millis


def iso_utc(epoch_ms: int) -> str:
    """An epoch in milliseconds as 2026-12-22T06:38:47Z."""
    stamp = datetime.datetime.fromtimestamp(epoch_ms / 1000, tz=datetime.timezone.utc)
    return stamp.strftime("%Y-%m-%dT%H:%M:%SZ")


# an RFC 3339 timestamp as the Kubernetes API states it, e.g. 2026-12-22T06:37:11.500123456Z
RFC3339 = re.compile(
    r"^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?(Z|[+-]\d{2}:\d{2})$"
)


def rfc3339_ms(stamp: str) -> int | None:
    """An RFC 3339 timestamp in milliseconds since the epoch, None if it is not one."""
    match = RFC3339.match(stamp.strip())
    if match is None:
        return None
    zone = match.group(3).replace("Z", "+00:00")
    try:
        moment = datetime.datetime.fromisoformat(match.group(1) + zone)
    except ValueError:
        return None
    millis = int((match.group(2) or "0")[:3].ljust(3, "0"))
    return int(moment.timestamp()) * 1000 + millis


def parse_kv(text: str) -> dict[str, str]:
    """The key=value lines of a file; blank lines and lines without '=' are ignored."""
    pairs = [line.split("=", 1) for line in text.splitlines() if "=" in line]
    return {key.strip(): value.strip() for key, value in pairs}


def last_match(pattern: str, text: str) -> re.Match | None:
    """The last occurrence of a pattern, e.g. of a report the harness prints more than once."""
    found = None
    for found in re.finditer(pattern, text):
        pass
    return found


def last_int(pattern: str, text: str, group: int | str = 1) -> int | None:
    """The integer of the last occurrence of a capturing pattern, None without one."""
    match = last_match(pattern, text)
    return None if match is None else int(match.group(group))


ITERATION_LOG = re.compile(r"iter-(\d+)\.log")


def iteration_logs(directory: Path) -> list[Path]:
    """The harness logs of a multi-iteration job, iter-N.log in iteration order - directly
    in the directory or in its phase subdirectories (a two-phase job like
    scripts/run-baseline.sh numbers them 1-3 and 4-6 in two directories).

    Anything else that ends in .log is not one: the watcher of the first failure writes
    iter-N.first-failure.log into the same directory.
    """
    if not directory.is_dir():
        return []
    found = [
        (int(matched.group(1)), path)
        for path in directory.rglob("iter-*.log")
        if (matched := ITERATION_LOG.fullmatch(path.name)) and path.is_file()
    ]
    return [path for _, path in sorted(found)]


def read_text(path: Path) -> str:
    """A log file as text; undecodable bytes (truncated multi-byte characters) are replaced."""
    return path.read_text(encoding="utf-8", errors="replace")


def walk(root: Path, suffix: str) -> Iterator[Path]:
    """Every file below root whose name ends with the suffix, in stable order."""
    if root.is_dir():
        for path in sorted(root.rglob("*" + suffix)):
            if path.is_file():
                yield path


def time_range_ms(
    text: str, time_of: Callable[[str], int | None]
) -> tuple[int | None, int | None]:
    """First and last timestamp of a log, by the clock its lines carry (None when there is none)."""
    stamps: list[int] = [
        ms for ms in (time_of(line) for line in text.splitlines()) if ms is not None
    ]
    return (stamps[0], stamps[-1]) if stamps else (None, None)
