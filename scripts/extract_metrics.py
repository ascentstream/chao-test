#!/usr/bin/env python3
"""One small metrics record per test iteration, read from the log the harness already prints.

Green runs left nothing behind that could be compared run over run: how hard a scenario hit,
how long recovery took, whether a fix made things faster or slower. Every iteration prints all
of that anyway, so this writes it out as <artifacts>/metrics/iter-N.json plus one TSV row per
iteration - a few kilobytes that every job uploads, green or not.

How the numbers are read (all from the iteration log, plus the chaos timing that
scripts/run-iterations.sh records next to it):

  send_failures          "send batch N error"
  send_wait_timeouts     the harness's own 10 s wait for a send expired ("Timeout after waiting for")
  expired_events/records batches the Kafka client expired at delivery.timeout.ms
  commit_skips           commits whose outcome stayed unknown; the harness skips instead of resending
  aborts_est             send_failures + commit_failures: the harness aborts the transaction after each
  producer_recreates     the producer was rebuilt (fenced, an abort that never completed, or a
                         failed send whose abort went through)
  stalls_resumed /       send stalls that ended by themselves, and the longest of them
  max_resumed_stall_ms
  max_stall_ms /         the harness's own recovery report
  stall_ok / terminal_stall_ms
  after_chaos_s          time the test still needed after the chaos lifted

A lane whose subject the platform does not provide ends with the verdict "not applicable"
(the harness's words). Its record says "not-applicable": not a pass, not a failure, no sample.

Usage: extract_metrics.py <artifacts-root> [<output-dir>]     (default output: <artifacts-root>/metrics)
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path
from typing import Any

from chaolib import (
    harness_time_ms,
    iso_utc,
    iteration_logs,
    last_int,
    last_match,
    parse_kv,
    read_text,
    rfc3339_ms,
    time_range_ms,
)

COLUMNS = (
    "iteration",
    "harness",
    "verdict",
    "duration_s",
    "total",
    "sent",
    "skipped",
    "received",
    "send_failures",
    "send_wait_timeouts",
    "expired_events",
    "expired_records",
    "commit_skips",
    "commit_failures",
    "aborts_est",
    "producer_recreates",
    "stalls_resumed",
    "max_resumed_stall_ms",
    "max_stall_ms",
    "stall_budget_ms",
    "stall_ok",
    "terminal_stall_ms",
    "duplicates",
    "regressions",
    "lost",
    "unexpected",
    "wedge",
    "budget_exhausted",
    "accounted",
    "agreed",
    "chaos_applied_s",
    "chaos_started_s",
    "chaos_done_s",
    "after_chaos_s",
    "start",
    "end",
)

SENT_LINE = r"sent msg : suc (\d+), failed (\d+), total (\d+)\."
STALL_LINE = (
    r"recovery-report: max send-progress stall (\d+) ms, budget (\d+) ms : (true|false)"
)
# the streams harness calls its producer the processor
WEDGE_LINE = r"(?:producer|processor) wedge: accounted (\d+)/(\d+) messages"
# the account is short and the producer was still progressing: cut off by the budget
INCOMPLETE_LINE = r"producer incomplete: accounted (\d+)/(\d+) messages"
BUDGET_LINE = r"Waiting for (\d+) s exceed (\d+) s, will exit!"


# the harnesses whose runs can end with a producer that stopped for good, and that print
# the producer-wedge line when it happens (scripts/triage.py keys on it)
WEDGE_HARNESSES = ("exactly-once", "streams-eos", "interleave-eos")

# what a lane answers whose subject the platform does not provide: not a pass, not a failure
NOT_APPLICABLE = "not-applicable"


def harness_of(log_text: str) -> str:
    """Which of the harnesses printed the log, from the wording of its final report."""
    if "exactly once test end" in log_text:
        return "exactly-once"
    if "streams test end" in log_text:
        return "streams-eos"
    if "interleave test end" in log_text:
        return "interleave-eos"
    if "replay durability test end" in log_text:
        return "replay"
    if "sent offset is sequence" in log_text:
        return "idempotence"
    if "sent offset is increasing" in log_text:
        return "at-least-once"
    return "unknown"


def failure_counts(log_text: str) -> dict[str, Any]:
    """How often the harness hit each kind of send or commit failure.

    One failure is one event, not one line: the exception of a failed send is logged twice, as
    the wrapper line and again as its "Caused by" line.
    """
    send_failures = len(re.findall(r"send batch \d+ error", log_text))
    commit_failures = len(re.findall(r"commit batch \d+ error", log_text))
    expired = [
        int(n)
        for n in re.findall(
            r"^(?!Caused by).*Expiring (\d+) record\(s\) for", log_text, re.MULTILINE
        )
    ]
    return {
        "send_failures": send_failures,
        "send_wait_timeouts": len(
            re.findall(r"Timeout after waiting for \d+ ms", log_text)
        ),
        "expired_events": len(expired),
        "expired_records": sum(expired),
        "commit_skips": len(
            re.findall(r"outcome is unknown, skip this batch", log_text)
        ),
        "commit_failures": commit_failures,
        "aborts_est": send_failures + commit_failures,
        "producer_recreates": len(
            re.findall(r"recreate producer with transactional id", log_text)
        ),
    }


def stall_report(log_text: str) -> dict[str, Any]:
    """The send stalls of the iteration: those that ended by themselves and the final report."""
    resumed = [
        int(n)
        for n in re.findall(r"send progress resumed after (\d+) ms stall", log_text)
    ]
    stall = last_match(STALL_LINE, log_text)
    return {
        "stalls_resumed": len(resumed),
        "max_resumed_stall_ms": max(resumed) if resumed else None,
        "max_stall_ms": _int(stall, 1),
        "stall_budget_ms": _int(stall, 2),
        "stall_ok": None if stall is None else stall.group(3) == "true",
        "terminal_stall_ms": last_int(
            r"recovery-report: terminal send-progress stall (\d+) ms", log_text
        ),
    }


def delivery_report(log_text: str, harness: str) -> dict[str, Any]:
    """What was agreed, sent, received and found wrong at the end of the iteration."""
    sent = last_match(SENT_LINE, log_text)
    wedge = last_match(WEDGE_LINE, log_text)
    # a short account with the producer still progressing: the budget ran out first
    incomplete = last_match(INCOMPLETE_LINE, log_text)
    redelivery = last_match(
        r"redelivery-report: duplicates=(\d+), regressions=(\d+)", log_text
    )
    received = last_match(
        r"received msg count (\d+)|number of successful consumption : (\d+)"
        r"|number of replayed messages : (\d+)",
        log_text,
    )
    return {
        "total": (
            _int(sent, 3)
            if sent
            else _either(
                last_match(
                    r"number of original messages : (\d+)|number of committed messages : (\d+)",
                    log_text,
                )
            )
        ),
        "sent": (
            _int(sent, 1)
            if sent
            else last_int(r"number of successfully sent messages : (\d+)", log_text)
        ),
        "skipped": _int(sent, 2),
        "received": _either(received),
        "duplicates": _int(redelivery, 1),
        "regressions": _int(redelivery, 2),
        "lost": len(re.findall(r"lost data: topic", log_text)),
        "unexpected": len(
            re.findall(r"unexpected data \(outside produced universe\)", log_text)
        ),
        # a wedged producer is a concept of the transactional harnesses; the wedge line
        # itself is evidence whatever the harness, the False is only asserted where the
        # concept exists
        "wedge": True if wedge else (False if harness in WEDGE_HARNESSES else None),
        # every known harness prints this line when its waiting budget runs out
        "budget_exhausted": (
            None
            if harness == "unknown"
            else last_match(BUDGET_LINE, log_text) is not None
        ),
        "accounted": _int(wedge or incomplete, 1),
        "agreed": _int(wedge or incomplete, 2),
    }


def chaos_window(timing_text: str | None, end_ms: int | None) -> dict[str, Any]:
    """When the chaos was applied and lifted, and how long the test ran on after it.

    The chaos Workflow states its own start and finish (RFC 3339); a timing file without them
    only has the end in epoch seconds."""
    timing = parse_kv(timing_text) if timing_text else {}
    started_ms = rfc3339_ms(timing.get("chaos_start_time", ""))
    finish_ms = rfc3339_ms(timing.get("chaos_finish_time", ""))
    done = (
        finish_ms // 1000
        if finish_ms is not None
        else _int_or_none(timing.get("chaos_done"))
    )
    return {
        "chaos_applied_s": _int_or_none(timing.get("chaos_applied")),
        "chaos_started_s": None if started_ms is None else started_ms // 1000,
        "chaos_done_s": done,
        # whole seconds the log's last line is past the end of the chaos
        "after_chaos_s": (
            end_ms // 1000 - done if end_ms is not None and done is not None else None
        ),
    }


def parse_iteration(log_text: str, timing_text: str | None = None) -> dict[str, Any]:
    """The metrics of one iteration: None for what its log does not say, 0 for what it reports none of."""
    start_ms, end_ms = time_range_ms(log_text, harness_time_ms)
    verdict = last_match(r"chao test result : (true|false|not applicable)\.", log_text)
    harness = harness_of(log_text)
    return {
        "iteration": None,
        "harness": harness,
        "verdict": None if verdict is None else _verdict(verdict.group(1)),
        "duration_s": (
            None if start_ms is None else round((end_ms - start_ms) / 1000, 1)
        ),
        **delivery_report(log_text, harness),
        **failure_counts(log_text),
        **stall_report(log_text),
        **chaos_window(timing_text, end_ms),
        "start": None if start_ms is None else iso_utc(start_ms),
        "end": None if end_ms is None else iso_utc(end_ms),
    }


def iteration_number(path: Path) -> int:
    match = re.search(r"iter-(\d+)\.log$", path.name)
    if match is None:
        raise ValueError(f"not an iteration log: {path}")
    return int(match.group(1))


def harness_logs(root: Path) -> list[tuple[Path, int]]:
    """The harness logs below an artifacts root with their iteration numbers: every
    iter-N.log of the job - directly in iterations/, or in the phase directories a
    two-phase job (scripts/run-baseline.sh) writes beside it - or, for a job that
    predates scripts/run-iterations.sh, its pod log.
    """
    found: list[tuple[Path, int]] = []
    for directory in sorted((root / "chao-test").glob("iterations*")):
        if directory.is_dir():
            found += [(log, iteration_number(log)) for log in iteration_logs(directory)]
    if found:
        return sorted(found, key=lambda item: item[1])
    pod_log = root / "chao-test" / "chao-test.log"
    return [(pod_log, 1)] if pod_log.is_file() else []


def iteration_record(log_path: Path, number: int) -> dict[str, Any]:
    """The metrics record of one harness log, with the timing file next to it when there is one."""
    timing_path = log_path.with_suffix(".timing")
    timing_text = read_text(timing_path) if timing_path.is_file() else None
    record = parse_iteration(read_text(log_path), timing_text)
    return {**record, "iteration": number}


def _cell(value: Any) -> str:
    if value is None:
        return ""
    return str(value).lower() if isinstance(value, bool) else str(value)


def table(records: list[dict[str, Any]]) -> str:
    """The records as a tab separated table with a header, one row per iteration."""
    lines = ["\t".join(COLUMNS)]
    lines.extend(
        "\t".join(_cell(record.get(column)) for column in COLUMNS) for record in records
    )
    return "\n".join(lines) + "\n"


def collect(artifacts_root: str, out_dir: str | None = None) -> list[dict[str, Any]]:
    """Write the metrics of every harness log below the artifacts root; the records are returned."""
    root = Path(artifacts_root)
    destination = Path(out_dir) if out_dir else root / "metrics"
    destination.mkdir(parents=True, exist_ok=True)
    records = [iteration_record(log, number) for log, number in harness_logs(root)]
    for record in records:
        body = json.dumps(record, indent=1, sort_keys=True) + "\n"
        (destination / f"iter-{record['iteration']}.json").write_text(
            body, encoding="utf-8"
        )
    (destination / "iterations.tsv").write_text(table(records), encoding="utf-8")
    return records


def main(argv: list[str]) -> int:
    if not argv or len(argv) > 2:
        sys.stderr.write(__doc__.rsplit("Usage:", 1)[1].strip() + "\n")
        return 2
    records = collect(argv[0], argv[1] if len(argv) == 2 else None)
    out = argv[1] if len(argv) == 2 else str(Path(argv[0]) / "metrics")
    sys.stdout.write(
        f"metrics: {len(records)} iteration(s) written to {out}; "
        f"red iterations: {_with_verdict(records, False)}; "
        f"not applicable iterations: {_with_verdict(records, NOT_APPLICABLE)}\n"
    )
    return 0


def _with_verdict(records: list[dict[str, Any]], verdict: Any) -> str:
    """The iterations that ended with this verdict, by number; 'none' without any."""
    numbers = [
        str(record["iteration"]) for record in records if record["verdict"] == verdict
    ]
    return ", ".join(numbers) if numbers else "none"


def _verdict(word: str) -> bool | str:
    """What the harness said, as the record states it."""
    return NOT_APPLICABLE if word == "not applicable" else word == "true"


def _int(match: re.Match | None, group: int) -> int | None:
    return None if match is None else int(match.group(group))


def _either(match: re.Match | None) -> int | None:
    if match is None:
        return None
    return int(next(group for group in match.groups() if group is not None))


def _int_or_none(text: str | None) -> int | None:
    return None if text is None else int(text)


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
