#!/usr/bin/env python3
"""First assessment of a red chao-test job: which known failure signatures the evidence carries.

A red job used to need an hour of reading before anyone could say whether KoP, the Kafka client
or the harness was at fault. The signatures of the runs that were already read are in
signatures.py; this collects the evidence of one job, runs them over it and writes
<root>/triage.md: an assessment, every finding with the lines it rests on, and the numbers of
each iteration.

An assessment is a starting point, not a verdict: a signature says that the evidence looks like
an earlier run's, not that the same thing happened here.

Usage: triage.py <evidence-root>
    The root holds chao-test/ and pulsar/ - an unpacked artifact, or an archive directory.
    Writes <root>/triage.md and <root>/metrics/.
"""

from __future__ import annotations

import gzip
import os
import re
import sys
from collections.abc import Iterable, Iterator
from dataclasses import dataclass
from itertools import chain
from pathlib import Path

import extract_metrics
from chaolib import read_text
from signatures import (
    HARNESS_OR_CLIENT,
    HIGH,
    KOP_SUSPECT,
    PLATFORM,
    ClientScan,
    Finding,
    Source,
    expired_failures,
    head_of_partition_loss,
    lost_records,
    muted_partition,
    parse_rosters,
    platform_recovery,
    scan_broker_logs,
    scan_client_logs,
    sequence_rollback,
    slow_ledger_writes,
    stale_roster,
    transaction_stuck,
)

NOT_RED = "not-red"
UNKNOWN = "unknown"
# the streams harness calls its producer the processor
WEDGE_ACCOUNT = re.compile(r"(?:producer|processor) wedge: accounted")

ASSESSMENT_TEXT = {
    NOT_RED: "no red iteration in this evidence",
    HARNESS_OR_CLIENT: "the Kafka client or this harness, not KoP",
    KOP_SUSPECT: "KoP (or the platform) - worth a forensic look",
    PLATFORM: "the platform's recovery or storage under chaos",
    UNKNOWN: "no known signature matched - read the logs",
}

VERDICT_ORDER = (HARNESS_OR_CLIENT, KOP_SUSPECT, PLATFORM)
CONFIDENCE_ORDER = (HIGH, "medium")

TABLE_COLUMNS = (
    "iteration",
    "verdict",
    "duration_s",
    "total",
    "sent",
    "received",
    "send_failures",
    "send_wait_timeouts",
    "expired_events",
    "aborts_est",
    "producer_recreates",
    "max_resumed_stall_ms",
    "terminal_stall_ms",
    "wedge",
    "after_chaos_s",
)


@dataclass(frozen=True)
class Report:
    """The triage of one job's evidence."""

    root: str
    red_iterations: tuple[int, ...]
    findings: tuple[Finding, ...]
    rows: tuple[dict, ...]
    assessment: str


def lines_of(path: Path) -> Iterator[str]:
    """A log file line by line, compressed or not."""
    opener = gzip.open if path.suffix == ".gz" else open
    with opener(path, "rt", encoding="utf-8", errors="replace") as handle:  # type: ignore[operator]
        yield from handle


def source(root: Path, paths: Iterable[Path]) -> Source:
    """(path relative to the root, its lines) for each file; a file is only opened once read."""
    return tuple((str(path.relative_to(root)), lines_of(path)) for path in paths)


def broker_logs(root: Path) -> list[Path]:
    """The brokers' file logs (the whole window); without them - archives of before they
    were collected - the kubelet stdout, which holds only the last rotations. Never both:
    reading both would count every hit twice."""
    files = sorted(root.glob("pulsar/*-files/pulsar-broker.log*"))
    return files or sorted(root.glob("pulsar/pulsar-asp-broker-*.log"))


def harness_log_lines(root: Path, red: tuple[int, ...]) -> list[tuple[str, list[str]]]:
    """Harness logs in memory (they are small): those of the red iterations, or all of them."""
    pod_log = root / "chao-test" / "chao-test.log"
    by_number = {number: path for path, number in extract_metrics.harness_logs(root)}
    if red:
        paths = [by_number[n] for n in red if n in by_number]
        # a single-iteration job has no iterations/: its one log is the pod log
        paths = paths or [pod_log]
    else:
        paths = list(by_number.values())[::-1] + [pod_log]
    present = [(str(path.relative_to(root)), path) for path in paths if path.is_file()]
    return [(name, read_text(path).splitlines()) for name, path in present]


def triage(root: Path) -> Report:
    """Run every signature over the evidence below the root."""
    records = extract_metrics.collect(str(root))
    red = tuple(record["iteration"] for record in records if record["verdict"] is False)
    if not red:
        return Report(str(root), red, (), tuple(records), NOT_RED)

    client: ClientScan = scan_client_logs(
        source(root, sorted(root.glob("chao-test/data/logs/kafka_client*.log")))
    )
    broker = scan_broker_logs(source(root, broker_logs(root)))
    red_logs = harness_log_lines(root, red)
    expired = tuple(
        chain.from_iterable(expired_failures(name, lines) for name, lines in red_logs)
    )
    others = (
        *muted_partition(client, expired),
        *sequence_rollback(client, broker),
        *stale_roster(
            parse_rosters(source(root, sorted(root.glob("pulsar/*-kop-roster.txt"))))
        ),
        *transaction_stuck(broker),
        *head_of_partition_loss(
            lost_records(red_logs),
            source(
                root,
                sorted(root.glob("chao-test/data/chao_test/*/producer/offset.csv")),
            ),
        ),
        *slow_ledger_writes(broker),
        *platform_recovery(harness_log_lines(root, ())),
    )
    findings = (*others, *producer_wedge(tuple(records), others, red_logs))
    ordered = tuple(
        sorted(
            findings,
            key=lambda finding: (
                VERDICT_ORDER.index(finding.verdict),
                CONFIDENCE_ORDER.index(finding.confidence),
                finding.name,
            ),
        )
    )
    return Report(str(root), red, ordered, tuple(records), assess(ordered))


def producer_wedge(
    rows: tuple[dict, ...],
    others: tuple[Finding, ...],
    red_logs: list[tuple[str, list[str]]],
) -> tuple[Finding, ...]:
    """A red run whose producer did not get through its messages.

    Two shapes share the short account, and the harness's own account line tells them
    apart. "producer wedge": the producer had stopped for the rest of the run and
    nothing on the client side says why - by elimination that leaves KoP or the
    platform, so the coordinator's transaction log and the broker thread dumps are the
    places to look. "producer incomplete": the account is short but the producer had
    only just moved, and no stall of the run overran the recovery budget - the run
    budget ended first, which is this harness's timing.
    """
    if any(finding.verdict == HARNESS_OR_CLIENT for finding in others):
        return ()
    red = tuple(row for row in rows if row["verdict"] is False)
    cut_off = tuple(
        row
        for row in red
        if row["accounted"] is not None
        and row["accounted"] < row["agreed"]
        and row["wedge"] is False
        and row["stall_ok"] is not False
    )
    stopped = tuple(
        row
        for row in red
        if row not in cut_off and (row["wedge"] or row["budget_exhausted"])
    )
    lines = tuple(
        (name, number, line.strip()[:220])
        for name, lines in red_logs
        for number, line in enumerate(lines, start=1)
    )
    cut_off_evidence = tuple(
        f"{name}:{number}: {text}"
        for name, number, text in lines
        if "producer incomplete: accounted" in text
    )
    wedge_evidence = tuple(
        f"{name}:{number}: {text}"
        for name, number, text in lines
        if WEDGE_ACCOUNT.search(text) or ("exceed" in text and "will exit" in text)
    )
    described = "; ".join(
        (
            f"iter-{row['iteration']}: accounted {row['accounted']} of {row['agreed']}"
            if row["wedge"]
            else f"iter-{row['iteration']}: ran out of its waiting budget"
        )
        for row in stopped
    )
    # a wedge in any iteration is the finding that saves a forensic look; a cutoff
    # elsewhere in the same job must not answer for it
    if stopped:
        return (
            Finding(
                "kop-producer-wedge",
                "The producer stopped for the rest of the run",
                "medium",
                KOP_SUSPECT,
                f"{described}, and no client-side signature explains it. That is the shape of "
                "the #421 family, a transaction the coordinator never finished; by elimination, "
                "check the coordinator's transaction log and the broker thread dumps.",
                wedge_evidence,
            ),
        )
    if not cut_off:
        return ()
    return (
        Finding(
            "harness-budget-cutoff",
            "The run budget ended before the producer had finished",
            "medium",
            HARNESS_OR_CLIENT,
            "; ".join(
                f"iter-{row['iteration']}: accounted {row['accounted']} of "
                f"{row['agreed']}, last progress {row['terminal_stall_ms']} ms before "
                "the run stopped"
                for row in cut_off
            )
            + ". The producer had only just moved and no stall overran the recovery "
            "budget: the run budget ran out first. Not a wedge.",
            cut_off_evidence,
        ),
    )


def assess(findings: Iterable[Finding]) -> str:
    """Whose fault the findings suggest: the one that saves a forensic look comes first."""
    for verdict in VERDICT_ORDER:
        if any(finding.verdict == verdict for finding in findings):
            return verdict
    return UNKNOWN


def _cell(value: object) -> str:
    return (
        ""
        if value is None
        else str(value).lower() if isinstance(value, bool) else str(value)
    )


def table(rows: tuple[dict, ...]) -> str:
    """The numbers of every iteration as a markdown table."""
    lines = ["| " + " | ".join(TABLE_COLUMNS) + " |"]
    lines.append("|" + "---|" * len(TABLE_COLUMNS))
    lines.extend(
        "| " + " | ".join(_cell(row.get(column)) for column in TABLE_COLUMNS) + " |"
        for row in rows
    )
    return "\n".join(lines)


def render(report: Report) -> str:
    """The report as markdown."""
    red = ", ".join(f"iter-{number}" for number in report.red_iterations)
    signatures = ", ".join(
        f"{finding.name} ({finding.confidence})" for finding in report.findings
    )
    lines = [
        f"# chao-test triage: {report.root}",
        "",
        f"Red iterations: {red or ASSESSMENT_TEXT[NOT_RED]}",
        "",
        f"**First assessment: {report.assessment}** - {ASSESSMENT_TEXT[report.assessment]}",
        "",
        f"Signatures: {signatures or 'none'}",
        "",
    ]
    if report.findings:
        lines.append("## Findings")
        lines.append("")
        for finding in report.findings:
            lines.append(
                f"### {finding.name} - {finding.title}"
                f"  [{finding.confidence} / {finding.verdict}]"
            )
            lines.append("")
            lines.append(finding.detail)
            lines.append("")
            lines.extend(f"- {item}" for item in finding.evidence)
            lines.append("")
    lines += ["## Numbers per iteration", "", table(report.rows), ""]
    lines.append(
        "An assessment is a starting point: a signature says that the evidence looks like an "
        "earlier run's, not that the same thing happened here."
    )
    return "\n".join(lines) + "\n"


def main(argv: list[str]) -> int:
    if len(argv) != 1 or argv[0] in ("-h", "--help"):
        sys.stderr.write(__doc__.rsplit("Usage:", 1)[1].strip() + "\n")
        return 2
    root = Path(argv[0])
    if not root.is_dir():
        sys.stderr.write(f"not a directory: {root}\n")
        return 2
    # an error here prints its traceback and fails the command; the caller goes on regardless
    report = triage(root)
    text = render(report)
    (root / "triage.md").write_text(text, encoding="utf-8")
    step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if step_summary:
        with open(step_summary, "a", encoding="utf-8") as handle:
            handle.write(text)
    sys.stdout.write(
        f"triage: {ASSESSMENT_TEXT[report.assessment]} ({report.assessment}); "
        f"report written to {root / 'triage.md'}\n"
    )
    for finding in report.findings:
        sys.stdout.write(
            f"  {finding.confidence:6s} {finding.verdict:18s} {finding.name}: "
            f"{finding.title}\n"
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
