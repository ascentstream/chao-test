"""Failure signatures of chao-test runs, each one learned from an archived run.

A signature is recognised from the evidence alone and says whose fault it suggests:
"harness-or-client" (the Kafka client or this harness, not KoP), "kop-suspect" (KoP or the
platform), or "platform" (the storage or recovery of the cluster under chaos - context that
explains what the client ran into, not a defect by itself).

The functions take lines, not files, so that they can be tested on the lines of the runs that
taught them. Sources are (display name, lines) pairs.
"""

from __future__ import annotations

import csv
import re
from collections import Counter
from collections.abc import Iterable, Iterator
from dataclasses import dataclass
from typing import NamedTuple

from chaolib import broker_time_ms, harness_time_ms, iso_utc

Source = Iterable[tuple[str, Iterable[str]]]

HARNESS_OR_CLIENT = "harness-or-client"
KOP_SUSPECT = "kop-suspect"
PLATFORM = "platform"

HIGH = "high"
MEDIUM = "medium"


@dataclass(frozen=True)
class Finding:
    """One signature recognised in the evidence."""

    name: str
    title: str
    confidence: str
    verdict: str
    detail: str
    evidence: tuple[str, ...] = ()


class Hit(NamedTuple):
    """One line of the evidence that carries a signature."""

    where: str  # file:line
    ms: int | None  # when, by the clock its own file states
    excerpt: str


def numbered(source: Source, time_of) -> Iterator[tuple[str, int, str, int | None]]:
    """(file, line number, line, epoch ms) for every line of every file of a source."""
    for name, lines in source:
        for number, line in enumerate(lines, start=1):
            yield name, number, line, time_of(line)


def excerpt(line: str, limit: int = 220) -> str:
    return line.strip()[:limit]


def cited(hit: Hit) -> str:
    return f"{hit.where}: {hit.excerpt}"


# --- the client side: kafka_client*.log of the harness ------------------------------------

NEVER_SET = "never set for this partition"
UNCAUGHT = "Uncaught error in request completion"
ROLLBACK = re.compile(
    r"send to partition (\S+) failed fatally\. Reducing future sequence numbers by (\d+)"
)
NEVER_SET_PARTITION = re.compile(r"txnPartitionEntry for (\S+?),")


@dataclass(frozen=True)
class ClientScan:
    """What the Kafka client's own log says about the three client-side mishaps."""

    uncaught: tuple[Hit, ...] = ()
    never_set: tuple[Hit, ...] = ()
    seq_rollbacks: tuple[Hit, ...] = ()


def scan_client_logs(source: Source) -> ClientScan:
    uncaught: list[Hit] = []
    never_set: list[Hit] = []
    rollbacks: list[Hit] = []
    for name, number, line, ms in numbered(source, harness_time_ms):
        if UNCAUGHT in line:
            uncaught.append(Hit(f"{name}:{number}", ms, excerpt(line)))
        elif NEVER_SET in line:
            never_set.append(Hit(f"{name}:{number}", ms, excerpt(line)))
        if "Reducing future sequence numbers" in line:
            match = ROLLBACK.search(line)
            rollbacks.append(
                Hit(
                    f"{name}:{number}",
                    ms,
                    match.group(1) if match else excerpt(line),
                )
            )
    return ClientScan(tuple(uncaught), tuple(never_set), tuple(rollbacks))


EXPIRED = re.compile(r"Expiring (\d+) record\(s\) for (\S+?):(\d+) ms has passed")


def expired_failures(name: str, lines: Iterable[str]) -> tuple[Hit, ...]:
    """The batches the Kafka client expired, one per failure: a failed send logs its exception
    twice (the wrapper line and its "Caused by" line)."""
    hits = [
        Hit(f"{name}:{number}", None, match.group(2))
        for number, line in enumerate(lines, start=1)
        if not line.startswith("Caused by")
        for match in [EXPIRED.search(line)]
        if match
    ]
    return tuple(hits)


def muted_partition(
    client: ClientScan,
    expired: tuple[Hit, ...],
    piled_partitions: int = 2,
    piled_events: int = 10,
) -> tuple[Finding, ...]:
    """kafka-clients 3.9.1 (same code in 4.0 and 4.2): with max.in.flight.requests.per.connection=1
    a partition is muted when a batch is drained and unmuted only after its produce response was
    looked up in the transaction manager's partition table. An epoch bump that lands while that
    response is on the wire empties the table, the lookup throws, and the partition stays muted
    for good (2026-12-16 network-loss: transaction-2-8; 2026-12-21 network-corrupt: t1-9, t2-6).
    """
    if client.never_set:
        partitions = sorted(
            {
                match.group(1)
                for hit in client.never_set
                for match in [NEVER_SET_PARTITION.search(hit.excerpt)]
                if match
            }
        )
        return (
            Finding(
                "client-muted-partition",
                "Kafka client left partitions muted for good",
                HIGH,
                HARNESS_OR_CLIENT,
                f"{len(client.never_set)} partition-table lookup failure(s) after an epoch "
                f"bump: {', '.join(partitions) or '?'}. The unmute that follows the lookup was "
                "skipped, so every later record to those partitions expires at "
                "delivery.timeout.ms. Not a KoP fault.",
                tuple(
                    cited(hit) for hit in (client.uncaught[:1] + client.never_set[:1])
                ),
            ),
        )
    per_partition = Counter(hit.excerpt for hit in expired)
    total = sum(per_partition.values())
    dominant = per_partition.most_common(piled_partitions)
    piled = sum(count for _, count in dominant)
    # one stray failure elsewhere (a chaos window can expire a batch on any partition) must
    # not hide a pile: 81 of the 82 failures of overnight-c4 sat on two partitions
    if total >= piled_events and piled >= 0.9 * total:
        piled_on = ", ".join(sorted(name for name, _ in dominant))
        return (
            Finding(
                "client-muted-partition",
                "Almost every expired batch sits on one or two partitions",
                MEDIUM,
                HARNESS_OR_CLIENT,
                f"{piled} of {total} expired batches on {piled_on}. That is what a partition "
                "the client stopped draining looks like; the client log of the moment is "
                "needed to confirm it ('never set for this partition').",
                tuple(cited(hit) for hit in expired[:3]),
            ),
        )
    return ()


# --- the broker side: pulsar/<pod>-files/pulsar-broker.log* -------------------------------


class SlowWrite(NamedTuple):
    latency_ms: int
    created_ms: int | None
    topic: str
    marker: bool
    rc: int
    where: str


@dataclass(frozen=True)
class BrokerScan:
    """One pass over the broker file logs: what the three broker-side signatures need."""

    log_end_ms: int | None
    last_txn: tuple[
        tuple[str, Hit], ...
    ]  # transactional id -> its last transition line
    duplicates: tuple[Hit, ...]
    slowest_writes: tuple[SlowWrite, ...]  # the longest SLOWEST_KEEP, longest first
    write_count: int


class TxnEvent(NamedTuple):
    kind: str  # prepare | complete
    state: str
    ms: int | None
    where: str
    excerpt: str


SLOWEST_KEEP = 5
TOPIC = r"[^,]*?([a-z0-9-]+-partition-\d+),"
TXN = re.compile(
    r"TransactionalId (\S+) (prepare|complete) transition from \w+ to .*?txnState=(\w+)"
)
DUPLICATE = re.compile(
    r"Duplicate batch found for topic: \S*?([a-z0-9-]+-partition-\d+), "
    r"batch: BatchMetadata\(firstSeq=(\d+)"
)
CREATED = re.compile(
    r"Created new OpAddEntry OpAddEntry\{mlName="
    + TOPIC
    + r" ledgerId=null, entryId=-1, startTime=(\d+)"
)
WRITE_DONE = re.compile(
    r"\[OpAddEntry\{mlName=" + TOPIC + r" ledgerId=\d+, entryId=-?\d+, startTime=(\d+)"
)
CONTROL = re.compile(
    r"Transaction control batch: .*? for topic: \S*?([a-z0-9-]+-partition-\d+)"
)
MARKER_WINDOW_MS = 500


def scan_broker_logs(source: Source) -> BrokerScan:
    """Scan broker file logs in one pass. Only lines that mention something of interest are
    looked at closer; the logs run to hundreds of megabytes."""
    last_txn: dict[str, TxnEvent] = {}
    duplicates: list[Hit] = []
    writes: list[SlowWrite] = []
    pending_writes: dict[str, tuple[str, int, bool, int]] = (
        {}
    )  # startTime -> created state
    pending_markers: dict[str, int] = {}  # topic -> when its control batch was logged
    write_count = 0
    log_end: int | None = None
    for name, lines in source:
        last_line = ""
        for number, line in enumerate(lines, start=1):
            last_line = line
            if "TransactionalId " in line:
                match = TXN.search(line)
                if match:
                    event = TxnEvent(
                        match.group(2),
                        match.group(3),
                        broker_time_ms(line),
                        f"{name}:{number}",
                        excerpt(line),
                    )
                    known = last_txn.get(match.group(1))
                    if known is None or _later(event.ms, known.ms):
                        last_txn[match.group(1)] = event
            elif "Duplicate batch found" in line:
                match = DUPLICATE.search(line)
                duplicates.append(
                    Hit(
                        f"{name}:{number}",
                        broker_time_ms(line),
                        (
                            f"{match.group(1)} firstSeq={match.group(2)}"
                            if match
                            else excerpt(line)
                        ),
                    )
                )
            elif "Transaction control batch" in line:
                match = CONTROL.search(line)
                if match:
                    pending_markers[match.group(1)] = broker_time_ms(line) or 0
            elif "OpAddEntry" in line:
                writes, pending_writes, pending_markers, write_count = _write_line(
                    line,
                    name,
                    number,
                    writes,
                    pending_writes,
                    pending_markers,
                    write_count,
                )
        end_of_file = broker_time_ms(last_line)
        if end_of_file is not None and (log_end is None or end_of_file > log_end):
            log_end = end_of_file
    slowest = tuple(sorted(writes, key=lambda write: -write.latency_ms)[:SLOWEST_KEEP])
    return BrokerScan(
        log_end,
        tuple(sorted(last_txn.items())),
        tuple(duplicates),
        slowest,
        write_count,
    )


def _later(candidate: int | None, known: int | None) -> bool:
    return candidate is not None and (known is None or candidate > known)


def _write_line(
    line: str,
    name: str,
    number: int,
    writes: list[SlowWrite],
    pending: dict[str, tuple[str, int, bool, int]],
    markers: dict[str, int],
    write_count: int,
) -> tuple[list[SlowWrite], dict, dict, int]:
    created = CREATED.search(line)
    if created:
        now = broker_time_ms(line) or 0
        topic = created.group(1)
        marker_at = markers.pop(topic, None)
        marker = marker_at is not None and 0 <= now - marker_at <= MARKER_WINDOW_MS
        pending[created.group(2)] = (topic, now, marker, number)
        return writes, pending, markers, write_count
    done = WRITE_DONE.search(line)
    if done and "write-complete" in line:
        known = pending.pop(done.group(2), None)
        if known is None:
            return writes, pending, markers, write_count
        topic, created_ms, marker, created_line = known
        now = broker_time_ms(line) or created_ms
        rc = re.search(r" rc=(-?\d+)", line)
        writes.append(
            SlowWrite(
                now - created_ms,
                created_ms,
                topic,
                marker,
                int(rc.group(1)) if rc else 0,
                f"{name}:{created_line}",
            )
        )
        return writes, pending, markers, write_count + 1
    return writes, pending, markers, write_count


def sequence_rollback(client: ClientScan, broker: BrokerScan) -> tuple[Finding, ...]:
    """overnight-c12 (issue asp-kop#424, closed as not planned): a produce request timed out
    while its transaction was being aborted, the Kafka client rolled the partition's sequence
    number back, and the next committed record to that partition reused it. The broker answers
    a repeated sequence as a duplicate (as Apache Kafka does), so that record is never written.
    """
    if not client.seq_rollbacks:
        return ()
    times = [hit.ms for hit in client.seq_rollbacks if hit.ms is not None]
    first = min(times) if times else None
    after = tuple(
        hit
        for hit in broker.duplicates
        if first is not None and hit.ms is not None and hit.ms >= first
    )
    partitions = sorted({hit.excerpt for hit in client.seq_rollbacks})
    deduplicated = sorted({hit.excerpt for hit in after})
    consequence = (
        f"; the broker afterwards answered {len(after)} batch(es) as duplicates without "
        f"writing them ({'; '.join(deduplicated)})"
        if after
        else "; no duplicate batch found in the broker logs afterwards"
    )
    return (
        Finding(
            "client-sequence-rollback",
            "Kafka client rolled sequence numbers back",
            HIGH if after else MEDIUM,
            HARNESS_OR_CLIENT,
            f"{len(client.seq_rollbacks)} sequence-number rollback(s) on "
            f"{', '.join(partitions)}{consequence}. A committed record can be lost this way "
            "(2026-12-18 network-corrupt). Not a KoP fault.",
            tuple(cited(hit) for hit in (client.seq_rollbacks[:1] + after[:1])),
        ),
    )


def transaction_stuck(
    broker: BrokerScan,
    prepare_stuck_ms: int = 60_000,
    ongoing_idle_ms: int = 120_000,
) -> tuple[Finding, ...]:
    """The #421 family: the coordinator accepted an EndTxn (or a transaction ran past its
    timeout) and the transaction never reached its final state.

    A transition is logged twice, "prepare transition" when it begins and "complete
    transition" when it is done. A transaction that was cut short can therefore sit in any of
    three places: preparing (PREPARE_COMMIT / PREPARE_ABORT, markers not written), or with
    its markers written but its COMPLETE_COMMIT / COMPLETE_ABORT transition begun and never
    completed - which the log states as the state it was heading for.
    """
    findings = []
    for txn_id, event in sorted(broker.last_txn):
        if broker.log_end_ms is None or event.ms is None:
            continue
        idle = broker.log_end_ms - event.ms
        in_prepare = (
            event.state in ("PREPARE_COMMIT", "PREPARE_ABORT")
            and idle >= prepare_stuck_ms
        )
        finishing = (
            event.kind == "prepare"
            and event.state in ("COMPLETE_COMMIT", "COMPLETE_ABORT")
            and idle >= prepare_stuck_ms
        )
        left_open = event.state == "ONGOING" and idle >= ongoing_idle_ms
        if not (in_prepare or finishing or left_open):
            continue
        stood = (
            f"waiting to become {event.state} (the transition began, never completed)"
            if finishing
            else f"in state {event.state} ({event.kind} transition)"
        )
        findings.append(
            Finding(
                "kop-transaction-stuck",
                "A transaction never reached its final state",
                MEDIUM,
                KOP_SUSPECT,
                f"transaction {txn_id} was last seen {round(idle / 1000)} s before the end "
                f"of the broker log, {stood}. An EndTxn the coordinator accepted, or a "
                "transaction past its timeout, must not stay there.",
                (cited(Hit(event.where, event.ms, event.excerpt)),),
            )
        )
    return tuple(findings)


def slow_ledger_writes(
    broker: BrokerScan, threshold_ms: int = 2000
) -> tuple[Finding, ...]:
    """Ledger writes that took seconds (bookie or broker stalled under chaos). A commit marker
    that is slow keeps the coordinator from finishing the transaction, and the client's next
    AddPartitionsToTxn is answered CONCURRENT_TRANSACTIONS until it does."""
    slow = tuple(
        write for write in broker.slowest_writes if write.latency_ms >= threshold_ms
    )
    if not slow:
        return ()
    worst = slow[0]
    kind = "a transaction marker" if worst.marker else "a data batch"
    when = iso_utc(worst.created_ms) if worst.created_ms is not None else "?"
    return (
        Finding(
            "platform-slow-ledger-writes",
            "Ledger writes stalled",
            HIGH,
            PLATFORM,
            f"the slowest ledger write took {worst.latency_ms / 1000:.1f} s ({kind} on "
            f"{worst.topic}, started {when}); {len(slow)} of the {broker.write_count} tracked "
            f"writes took {threshold_ms / 1000:.0f} s or more. Context, not a defect by itself.",
            tuple(
                f"{write.where}: {write.latency_ms / 1000:.1f} s, {write.topic}"
                for write in slow
            ),
        ),
    )


# --- the KoP broker roster: pulsar/<pod>-kop-roster.txt ------------------------------------


@dataclass(frozen=True)
class Roster:
    """The last rebuild of one broker's KoP broker roster."""

    pod: str
    rebuilds: int
    last_ms: int | None
    brokers: frozenset[str]
    last_where: str
    last_excerpt: str


ROSTER_FILE = "-kop-roster.txt"
# the broker's name is the first label of its headless service DNS name
BROKER_ENTRY = re.compile(r"([a-z0-9-]+)[a-z0-9.-]*:9092 \(id:")


def parse_rosters(rosters: Source) -> dict[str, Roster]:
    """The roster history of every broker, from the files collect-artifacts.sh writes."""
    history: dict[str, list[tuple[int | None, frozenset[str], str, str]]] = {}
    for name, number, line, ms in numbered(rosters, broker_time_ms):
        if "Refresh kop brokers new cache" not in line:
            continue
        pod = name.rsplit("/", 1)[-1].replace(ROSTER_FILE, "")
        new_cache = line.split("Refresh kop brokers new cache ", 1)[1].split(
            "}, old brokers cache", 1
        )[0]
        history.setdefault(pod, []).append(
            (
                ms,
                frozenset(BROKER_ENTRY.findall(new_cache)),
                f"{name}:{number}",
                excerpt(line),
            )
        )
    parsed = []
    for pod, rebuilds in sorted(history.items()):
        last = max(rebuilds, key=lambda item: item[0] or 0)
        parsed.append(
            (pod, Roster(pod, len(rebuilds), last[0], last[1], last[2], last[3]))
        )
    return dict(parsed)


def stale_roster(rosters: dict[str, Roster]) -> tuple[Finding, ...]:
    """asp-kop#425: KoP rebuilds its broker roster only on a children-changed notification of
    /loadbalance/brokers. A broker that is back while another one's ZooKeeper session was down
    never appears in that other broker's METADATA responses again."""
    expected = frozenset(rosters).union(
        *(roster.brokers for roster in rosters.values())
    )
    findings = []
    for pod, roster in sorted(rosters.items()):
        missing = sorted(expected - roster.brokers)
        if not missing:
            continue
        back_later = sorted(
            other.pod
            for other in rosters.values()
            if other.pod in missing and _later(other.last_ms, roster.last_ms)
        )
        seen = iso_utc(roster.last_ms) if roster.last_ms is not None else "?"
        findings.append(
            Finding(
                "kop-stale-roster",
                "A broker's KoP roster never took a returning broker back",
                HIGH if back_later else MEDIUM,
                KOP_SUSPECT,
                f"{pod}'s last roster rebuild ({seen}) lists {sorted(roster.brokers)}; "
                f"{missing} do not appear"
                + (
                    f" although {back_later} registered again afterwards"
                    if back_later
                    else " (no evidence that they registered again afterwards)"
                )
                + ". Clients of that broker then see those partitions without a leader "
                "(asp-kop#425).",
                (f"{roster.last_where}: {roster.last_excerpt}",),
            )
        )
    return tuple(findings)


# --- the harness log -------------------------------------------------------------------------


class Lost(NamedTuple):
    topic: str
    value: str
    count: int
    where: str


LOST = re.compile(
    r"lost data: topic (\S+), value (\S+), expected count (\d+), received count \d+"
)


def lost_records(source: Source) -> tuple[Lost, ...]:
    """The records the harness reports as lost at the end of a red iteration."""
    return tuple(
        Lost(match.group(1), match.group(2), int(match.group(3)), f"{name}:{number}")
        for name, number, line, _ in numbered(source, harness_time_ms)
        for match in [LOST.search(line)]
        if match
    )


def head_of_partition_loss(
    lost: tuple[Lost, ...], producer_csv: Source
) -> tuple[Finding, ...]:
    """asp-kop#423: ListOffsets(earliest) on a partition whose first append is still in flight
    answered one past the first offset, so a consumer started behind the first committed record
    (2026-12-18 network-loss: value 1059 at offset 0)."""
    if not lost:
        return ()
    offsets = _produced_offsets(producer_csv)
    places = [offsets.get((record.topic, record.value)) for record in lost]
    if any(place is None or place > 0 for place in places):
        return ()
    records = sorted({record.value for record in lost})
    return (
        Finding(
            "kop-head-of-partition-loss",
            "The first record of a partition was never delivered",
            HIGH,
            KOP_SUSPECT,
            f"{len(records)} lost record(s), every one of them at offset 0 of its partition: "
            f"{', '.join(records)}. A consumer that started behind the first record points at "
            "ListOffsets(earliest) skipping an append in flight (asp-kop#423).",
            tuple(
                f"{record.where}: {record.topic} value {record.value}"
                for record in lost[:3]
            ),
        ),
    )


def _produced_offsets(producer_csv: Source) -> dict[tuple[str, str], int]:
    offsets: dict[tuple[str, str], int] = {}
    for _, lines in producer_csv:
        for partition, offset, value, topic in _rows(lines):
            key = (topic, value)
            if key not in offsets or int(offset) < offsets[key]:
                offsets[key] = int(offset)
    return offsets


def _rows(lines: Iterable[str]) -> Iterator[tuple[str, str, str, str]]:
    rows = csv.reader(lines)
    next(rows, None)  # the header
    for row in rows:
        if len(row) >= 4:
            yield row[0], row[1], row[2], row[3]


NOT_RUN = re.compile(r"(iter-\d+)=not-run \(cleanup failed")
UNREACHABLE_ZOOKEEPER = re.compile(
    r"ERROR: (\S+) cannot open a TCP connection to ZooKeeper"
)
NOT_RECOVERED = "ERROR: the platform did not recover"


def platform_recovery(logs: Source) -> tuple[Finding, ...]:
    """Between iterations the platform must be itself again; when it is not, run-iterations.sh
    says so and stops the job."""
    not_run: list[str] = []
    pods: list[str] = []
    evidence: list[str] = []
    for name, number, line, _ in numbered(logs, harness_time_ms):
        match = NOT_RUN.search(line)
        if match:
            not_run.append(match.group(1))
        elif "cannot open a TCP connection to ZooKeeper" in line:
            found = UNREACHABLE_ZOOKEEPER.search(line)
            pods.append(found.group(1) if found else "?")
        elif NOT_RECOVERED in line:
            evidence.append(f"{name}:{number}: {excerpt(line)}")
    if not (not_run or pods or evidence):
        return ()
    what = ", ".join(
        part
        for part in (
            f"iteration(s) not run: {', '.join(not_run)}" if not_run else "",
            f"broker(s) cut off from ZooKeeper: {', '.join(pods)}" if pods else "",
        )
        if part
    )
    return (
        Finding(
            "platform-not-recovered",
            "The platform did not recover between iterations",
            HIGH,
            PLATFORM,
            what
            + ". Later iterations ran (or would have run) against a cluster the scenario "
            "does not describe.",
            tuple(evidence[:3]),
        ),
    )
