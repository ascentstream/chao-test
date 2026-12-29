"""Tests for the failure signatures (scripts/signatures.py) and the triage built from them
(scripts/triage.py). Every signature was learned from an archived run; the fixture lines below
are those archives' own lines, shortened only where the cut part plays no role.
"""

import json
from datetime import datetime, timezone

import pytest
from test_extract_metrics import (
    CUTOFF_LOG,
    EO_LOG,
    SLOW_RECOVERY_LOG,
    WEDGE_LINE,
    WEDGE_LOG,
)

import signatures as sig
import triage

CLIENT_MUTED = [
    # 2026-12-16 eo-chaos-network-loss, kafka_client2026-12-16.log
    (
        "[2026-12-16 14:24:01,701][kafka-producer-network-thread | producer-id-1797430970256][ERROR]"
        "[org.apache.kafka.clients.NetworkClient:621] [Producer clientId=producer-id-1797430970256, "
        "transactionalId=id-1797430970256] Uncaught error in request completion"
    ),
    (
        "java.lang.IllegalStateException: Trying to get txnPartitionEntry for transaction-2-8, "
        "but it was never set for this partition."
    ),
    "\tat org.apache.kafka.clients.producer.internals.TxnPartitionMap.get(TxnPartitionMap.java:45)",
    "\tat org.apache.kafka.clients.producer.internals.Sender.completeBatch(Sender.java:751)",
]

CLIENT_ROLLBACK = [
    # 2026-12-18 overnight-c12, kafka_client2026-12-18.log
    (
        "[2026-12-18 18:33:02,933][kafka-producer-network-thread | producer-id-1797618640917][DEBUG]"
        "[org.apache.kafka.clients.producer.internals.TransactionManager:446] [Producer "
        "clientId=producer-id-1797618640917, transactionalId=id-1797618640917] Skipping transition "
        "to abortable error state since the transaction is already being aborted. Underlying exception: "
    ),
    (
        "[2026-12-18 18:33:02,934][kafka-producer-network-thread | producer-id-1797618640917][DEBUG]"
        "[org.apache.kafka.clients.producer.internals.TxnPartitionMap:111] [Producer "
        "clientId=producer-id-1797618640917, transactionalId=id-1797618640917] producerId: 1000, send "
        "to partition transaction-1-7 failed fatally. Reducing future sequence numbers by 1"
    ),
]

BROKER_DUPLICATE = (
    # overnight-c12, broker-1 file log: the next record to the partition reuses the rolled back
    # sequence number and is answered as a duplicate without being written
    "2026-12-19T02:33:04,148+0800 [BookKeeperClientWorker-OrderedExecutor-0-0] DEBUG "
    "io.streamnative.pulsar.handlers.kop.storage.PartitionLog - Duplicate batch found for topic: "
    "persistent://public/default/transaction-1-partition-7, batch: BatchMetadata(firstSeq=32, "
    "lastSeq=32, firstOffset=154, timestamp=1797430382801)"
)


def broker_line(stamp: str, body: str) -> str:
    return f"{stamp}+0800 [thread] DEBUG some.Logger - {body}"


def txn_line(
    stamp: str, kind: str, from_state: str, to_state: str, txn_id: str = "id-1"
) -> str:
    return broker_line(
        stamp,
        f"TransactionalId {txn_id} {kind} transition from {from_state} to "
        f"TransactionMetadata.TxnTransitMetadata(producerId=0, txnState={to_state}, "
        f"topicPartitions=[], txnLastUpdateTimestamp=1)",
    )


def add_entry_lines(
    created: str, done: str, start_ns: int, topic: str, marker: bool
) -> list:
    sizes = (187, 195) if marker else (75, 83)
    return [
        broker_line(
            created,
            f"Created new OpAddEntry OpAddEntry{{mlName=public/default/persistent/{topic}, "
            f"ledgerId=null, entryId=-1, startTime={start_ns}, dataLength={sizes[0]}}}",
        ),
        broker_line(
            done,
            f"[OpAddEntry{{mlName=public/default/persistent/{topic}, ledgerId=13, entryId=105, "
            f"startTime={start_ns}, dataLength={sizes[1]}}}] [{topic}] write-complete: "
            f"ledger-id=13 entry-id=105 size={sizes[1]} rc=0",
        ),
    ]


def failed_batch(number: int, partition: str, age: int = 5000) -> list:
    message = (
        f"org.apache.kafka.common.errors.TimeoutException: Expiring 1 record(s) for "
        f"{partition}:{age} ms has passed since batch creation"
    )
    return [
        (
            f"[2026-12-21 16:07:{number % 60:02d},{number:03d}][txn-send-worker][ERROR]"
            f"[com.ascentsream.tests.kop.task.ProducerTransactionTask:162]- send batch {number} error"
        ),
        f"java.util.concurrent.ExecutionException: {message}",
        f"Caused by: {message}",
    ]


def harness(times: int, partition_for) -> list:
    return [line for n in range(times) for line in failed_batch(n, partition_for(n))]


def roster_line(stamp: str, brokers: list) -> str:
    entries = ", ".join(
        f"pulsar-asp-broker-{b}.pulsar-asp-broker-headless.pulsar-cluster.svc.cluster.local:9092 "
        f"(id: {b} rack: null)"
        for b in brokers
    )
    return (
        f"{stamp}+0800 [metadata-store-event-10-1] INFO  io.streamnative.pulsar.handlers.kop."
        f"KopEventManager - Refresh kop brokers new cache {{PLAINTEXT=[{entries}]}}"
    )


# the #425 run (2026-12-20): the survivor saw broker-0 leave and never saw it come back
ROSTER_SURVIVOR = [
    "== kop roster history (pulsar-asp-broker-1) ==",
    roster_line("2026-12-20T11:37:15,100", [1, 0]),
    roster_line("2026-12-20T11:39:56,200", [1]),
]
ROSTER_RETURNED = [
    "== kop roster history (pulsar-asp-broker-0) ==",
    roster_line("2026-12-20T11:40:14,900", [0, 1]),
]
# a healthy pair (2026-12-22 green run): broker-0's last rebuild lists both again
ROSTER_HEALTHY_0 = [
    "== kop roster history (pulsar-asp-broker-0) ==",
    roster_line("2026-12-22T14:31:20,889", [1, 0]),
    roster_line("2026-12-22T14:34:32,586", [1]),
    roster_line("2026-12-22T14:34:32,612", [1, 0]),
]
ROSTER_HEALTHY_1 = [
    "== kop roster history (pulsar-asp-broker-1) ==",
    roster_line("2026-12-22T14:31:20,800", [1, 0]),
    roster_line("2026-12-22T14:34:32,600", [1, 0]),
]


def client_scan(lines: list) -> sig.ClientScan:
    return sig.scan_client_logs([("kafka_client.log", lines)])


def expired_of(lines: list) -> tuple:
    return sig.expired_failures("iter-1.log", lines)


class TestClientLogScan:
    @pytest.mark.unit
    def test_the_partition_lookup_exception_is_found_with_the_error_above_it(
        self,
    ) -> None:
        scan = client_scan(CLIENT_MUTED)
        assert [(hit.where, hit.ms) for hit in scan.never_set] == [
            ("kafka_client.log:2", None)
        ]
        assert [hit.where for hit in scan.uncaught] == ["kafka_client.log:1"]

    @pytest.mark.unit
    def test_sequence_rollbacks_are_found_with_their_time(self) -> None:
        scan = client_scan(CLIENT_ROLLBACK)
        assert [hit.where for hit in scan.seq_rollbacks] == ["kafka_client.log:2"]
        # 2026-12-18T18:33:02,934Z, by the clock the client log itself states
        expected = (
            int(
                datetime(2026, 12, 18, 18, 33, 2, tzinfo=timezone.utc).timestamp()
                * 1000
            )
            + 934
        )
        assert scan.seq_rollbacks[0].ms == expected

    @pytest.mark.unit
    def test_an_ordinary_log_yields_nothing(self) -> None:
        scan = client_scan(
            ["[2026-12-22 06:00:00,000][main][INFO][x.Y:1] nothing to see"]
        )
        assert (scan.never_set, scan.uncaught, scan.seq_rollbacks) == ((), (), ())


class TestMutedPartition:
    @pytest.mark.unit
    def test_the_exception_in_the_client_log_is_a_high_confidence_finding(self) -> None:
        findings = sig.muted_partition(client_scan(CLIENT_MUTED), expired=())
        [finding] = findings
        assert (finding.name, finding.confidence, finding.verdict) == (
            "client-muted-partition",
            "high",
            "harness-or-client",
        )
        assert "transaction-2-8" in finding.detail
        assert any("kafka_client.log:2" in line for line in finding.evidence)

    @pytest.mark.unit
    def test_expired_batches_piled_on_two_partitions_infer_it(self) -> None:
        # overnight-c4: the client log of the moment had rotated away, 81 of 82 failures on 2 partitions
        log = harness(40, lambda n: "transaction-1-9") + harness(
            30, lambda n: "transaction-2-6"
        )
        [finding] = sig.muted_partition(client_scan([]), expired=expired_of(log))
        assert finding.confidence == "medium"
        assert "70" in finding.detail and "transaction-1-9" in finding.detail

    @pytest.mark.unit
    def test_one_stray_failure_on_a_third_partition_does_not_hide_the_pile(
        self,
    ) -> None:
        # overnight-c4: 81 of the 82 failures on two partitions, one stray on a third
        log = (
            harness(45, lambda n: "transaction-1-9")
            + harness(36, lambda n: "transaction-2-6")
            + failed_batch(99, "transaction-1-4", age=5800)
        )
        [finding] = sig.muted_partition(client_scan([]), expired=expired_of(log))
        assert finding.confidence == "medium"
        assert "82" in finding.detail and "81" in finding.detail
        assert (
            "transaction-1-9" in finding.detail and "transaction-2-6" in finding.detail
        )

    @pytest.mark.unit
    def test_failures_spread_over_many_partitions_are_not_a_muted_partition(
        self,
    ) -> None:
        log = harness(30, lambda n: f"transaction-1-{n % 10}")
        assert sig.muted_partition(client_scan([]), expired=expired_of(log)) == ()

    @pytest.mark.unit
    def test_the_exception_lines_are_counted_once_not_twice(self) -> None:
        assert len(expired_of(failed_batch(1, "transaction-1-9"))) == 1


class TestSequenceRollback:
    @pytest.mark.unit
    def test_a_broker_duplicate_after_the_rollback_makes_it_high_confidence(
        self,
    ) -> None:
        client = client_scan(CLIENT_ROLLBACK)
        broker = sig.scan_broker_logs([("pulsar-asp-broker-1.log", [BROKER_DUPLICATE])])
        [finding] = sig.sequence_rollback(client, broker)
        assert (finding.confidence, finding.verdict) == ("high", "harness-or-client")
        assert "transaction-1-partition-7" in finding.detail

    @pytest.mark.unit
    def test_without_a_duplicate_afterwards_it_stays_medium(self) -> None:
        broker = sig.scan_broker_logs([("pulsar-asp-broker-1.log", [])])
        [finding] = sig.sequence_rollback(client_scan(CLIENT_ROLLBACK), broker)
        assert finding.confidence == "medium"

    @pytest.mark.unit
    def test_nothing_to_report_without_a_rollback(self) -> None:
        broker = sig.scan_broker_logs([("pulsar-asp-broker-1.log", [BROKER_DUPLICATE])])
        assert sig.sequence_rollback(client_scan([]), broker) == ()


class TestStaleRoster:
    @pytest.mark.unit
    def test_a_roster_that_never_saw_a_broker_come_back_is_the_425_signature(
        self,
    ) -> None:
        rosters = sig.parse_rosters(
            [
                ("pulsar-asp-broker-1-kop-roster.txt", ROSTER_SURVIVOR),
                ("pulsar-asp-broker-0-kop-roster.txt", ROSTER_RETURNED),
            ]
        )
        [finding] = sig.stale_roster(rosters)
        assert (finding.name, finding.confidence, finding.verdict) == (
            "kop-stale-roster",
            "high",
            "kop-suspect",
        )
        assert "pulsar-asp-broker-1" in finding.detail
        assert "pulsar-asp-broker-0" in finding.detail

    @pytest.mark.unit
    def test_rosters_that_end_up_complete_raise_nothing(self) -> None:
        rosters = sig.parse_rosters(
            [
                ("pulsar-asp-broker-0-kop-roster.txt", ROSTER_HEALTHY_0),
                ("pulsar-asp-broker-1-kop-roster.txt", ROSTER_HEALTHY_1),
            ]
        )
        assert sig.stale_roster(rosters) == ()


class TestTransactionStuck:
    @pytest.mark.unit
    def test_a_transaction_left_in_prepare_commit_for_minutes_is_a_wedge(self) -> None:
        # the #421 family: EndTxn was accepted, the markers never finished
        lines = [
            txn_line("2026-12-22T00:07:00,263", "prepare", "ONGOING", "PREPARE_COMMIT"),
            txn_line(
                "2026-12-22T00:07:00,268", "complete", "ONGOING", "PREPARE_COMMIT"
            ),
            txn_line(
                "2026-12-22T00:07:00,268",
                "prepare",
                "PREPARE_COMMIT",
                "COMPLETE_COMMIT",
            ),
            txn_line("2026-12-22T00:08:30,000", "prepare", "EMPTY", "ONGOING", "id-2"),
        ]
        [finding] = sig.transaction_stuck(
            sig.scan_broker_logs([("broker-0.log", lines)])
        )
        assert (finding.name, finding.verdict) == (
            "kop-transaction-stuck",
            "kop-suspect",
        )
        assert "id-1" in finding.detail and "PREPARE_COMMIT" in finding.detail
        assert (
            "90" in finding.detail
        ), "stuck for the 90 s between the event and the log's end"

    @pytest.mark.unit
    def test_a_transaction_that_was_completed_raises_nothing(self) -> None:
        lines = [
            txn_line("2026-12-22T00:07:00,263", "prepare", "ONGOING", "PREPARE_COMMIT"),
            txn_line(
                "2026-12-22T00:07:00,268",
                "prepare",
                "PREPARE_COMMIT",
                "COMPLETE_COMMIT",
            ),
            txn_line(
                "2026-12-22T00:07:06,647",
                "complete",
                "PREPARE_COMMIT",
                "COMPLETE_COMMIT",
            ),
            txn_line("2026-12-22T00:09:00,000", "prepare", "EMPTY", "ONGOING", "id-2"),
        ]
        assert (
            sig.transaction_stuck(sig.scan_broker_logs([("broker-0.log", lines)])) == ()
        )

    @pytest.mark.unit
    def test_a_final_transition_that_began_and_never_completed_is_a_wedge(
        self,
    ) -> None:
        lines = [
            txn_line("2026-12-22T00:07:00,000", "prepare", "ONGOING", "PREPARE_COMMIT"),
            txn_line(
                "2026-12-22T00:07:00,004", "complete", "ONGOING", "PREPARE_COMMIT"
            ),
            txn_line(
                "2026-12-22T00:07:00,005",
                "prepare",
                "PREPARE_COMMIT",
                "COMPLETE_COMMIT",
            ),
            txn_line("2026-12-22T00:08:30,000", "prepare", "EMPTY", "ONGOING", "id-2"),
        ]
        [finding] = sig.transaction_stuck(
            sig.scan_broker_logs([("broker-0.log", lines)])
        )
        assert "waiting to become COMPLETE_COMMIT" in finding.detail

    @pytest.mark.unit
    def test_a_transaction_left_ongoing_long_past_its_timeout_is_reported(self) -> None:
        lines = [
            txn_line("2026-12-22T00:07:00,000", "prepare", "EMPTY", "ONGOING"),
            txn_line("2026-12-22T00:10:00,000", "prepare", "EMPTY", "ONGOING", "id-2"),
        ]
        [finding] = sig.transaction_stuck(
            sig.scan_broker_logs([("broker-0.log", lines)]),
            prepare_stuck_ms=60_000,
            ongoing_idle_ms=120_000,
        )
        assert "id-1" in finding.detail and "ONGOING" in finding.detail

    @pytest.mark.unit
    def test_a_short_lived_open_transaction_is_not_a_wedge(self) -> None:
        lines = [
            txn_line("2026-12-22T00:07:00,000", "prepare", "EMPTY", "ONGOING", "id-1"),
            txn_line("2026-12-22T00:07:20,000", "prepare", "EMPTY", "ONGOING", "id-2"),
        ]
        assert (
            sig.transaction_stuck(
                sig.scan_broker_logs([("broker-0.log", lines)]),
                prepare_stuck_ms=60_000,
                ongoing_idle_ms=120_000,
            )
            == ()
        )


LOST_LOG = [
    (
        "iter-1.log",
        [
            "[2026-12-18 19:38:24,530][main][WARN][x.DataUtil:282]- lost data: topic transaction-2, value 1059, expected count 1, received count 0"
        ],
    )
]


class TestHeadOfPartitionLoss:
    @pytest.mark.unit
    def test_lost_records_sitting_at_offset_zero_are_the_423_signature(self) -> None:
        csv = [
            ("offset.csv", ["partition,offset,value,topic", "9,0,1059,transaction-2"])
        ]
        [finding] = sig.head_of_partition_loss(sig.lost_records(LOST_LOG), csv)
        assert (finding.name, finding.confidence, finding.verdict) == (
            "kop-head-of-partition-loss",
            "high",
            "kop-suspect",
        )
        assert "1059" in finding.detail

    @pytest.mark.unit
    def test_losses_elsewhere_in_the_partition_are_not_this_signature(self) -> None:
        csv = [
            ("offset.csv", ["partition,offset,value,topic", "9,57,1059,transaction-2"])
        ]
        assert sig.head_of_partition_loss(sig.lost_records(LOST_LOG), csv) == ()

    @pytest.mark.unit
    def test_losses_the_producer_file_does_not_know_are_not_this_signature(
        self,
    ) -> None:
        csv = [("offset.csv", ["partition,offset,value,topic", "9,0,1,transaction-2"])]
        assert sig.head_of_partition_loss(sig.lost_records(LOST_LOG), csv) == ()


class TestSlowLedgerWrites:
    @pytest.mark.unit
    def test_a_marker_write_that_took_six_seconds_is_a_storage_stall(self) -> None:
        # overnight-c4, broker-1: the commit marker of batch 464
        lines = [
            broker_line(
                "2026-12-22T00:07:00,331",
                "Transaction control batch: RecordBatch(magic=2, isControlBatch=true) for topic: "
                "persistent://public/default/transaction-1-partition-8 with no pending batch",
            ),
            *add_entry_lines(
                "2026-12-22T00:07:00,331",
                "2026-12-22T00:07:06,633",
                672567040782,
                "transaction-1-partition-8",
                marker=True,
            ),
        ]
        [finding] = sig.slow_ledger_writes(
            sig.scan_broker_logs([("broker-1.log", lines)])
        )
        assert (finding.name, finding.verdict) == (
            "platform-slow-ledger-writes",
            "platform",
        )
        assert "6.3" in finding.detail and "marker" in finding.detail
        assert "transaction-1-partition-8" in finding.detail

    @pytest.mark.unit
    def test_fast_writes_raise_nothing(self) -> None:
        lines = add_entry_lines(
            "2026-12-22T00:06:07,508",
            "2026-12-22T00:06:07,513",
            619743595152,
            "transaction-1-partition-9",
            marker=False,
        )
        scan = sig.scan_broker_logs([("broker-1.log", lines)])
        assert scan.write_count == 1
        assert sig.slow_ledger_writes(scan) == ()


class TestPlatformRecovery:
    @pytest.mark.unit
    def test_an_iteration_that_could_not_run_is_a_recovery_failure(self) -> None:
        logs = [
            (
                "chao-test.log",
                [
                    "iteration-summary: iter-1=true iter-2=not-run (cleanup failed, see the ERROR line above)"
                ],
            )
        ]
        [finding] = sig.platform_recovery(logs)
        assert (finding.name, finding.confidence, finding.verdict) == (
            "platform-not-recovered",
            "high",
            "platform",
        )

    @pytest.mark.unit
    def test_a_zookeeper_a_broker_cannot_reach_is_a_recovery_failure(self) -> None:
        logs = [
            (
                "chao-test.log",
                [
                    (
                        "ERROR: pulsar-asp-broker-1 cannot open a TCP connection to ZooKeeper "
                        "(pulsar-asp-zookeeper:2181) after iteration 2"
                    )
                ],
            )
        ]
        [finding] = sig.platform_recovery(logs)
        assert finding.name == "platform-not-recovered"
        assert "pulsar-asp-broker-1" in finding.detail

    @pytest.mark.unit
    def test_a_clean_run_raises_nothing(self) -> None:
        assert (
            sig.platform_recovery(
                [("chao-test.log", ["iteration-summary: iter-1=true"])]
            )
            == ()
        )


def write(path, lines) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


class TestTriage:
    @pytest.mark.integration
    def test_a_red_tree_is_classified_from_the_client_log(self, tmp_path) -> None:
        root = tmp_path / "artifacts"
        wedged = EO_LOG + WEDGE_LINE + "\n"
        write(root / "chao-test/iterations/iter-1.log", wedged.splitlines())
        write(root / "chao-test/data/logs/kafka_client.log", CLIENT_MUTED)

        report = triage.triage(root)

        assert report.red_iterations == (1,)
        assert report.assessment == "harness-or-client"
        text = triage.render(report)
        assert "client-muted-partition" in text
        assert "kafka_client.log:2" in text
        assert "never set for this partition" in text
        # the numbers of the iteration, for the reader of the report
        assert "send_failures" in text and "3" in text

    @pytest.mark.integration
    def test_a_wedge_no_client_signature_explains_is_a_kop_suspect(
        self, tmp_path
    ) -> None:
        # the #421 family (2026-12-16/17): the coordinator never finished a transaction;
        # nothing on the client side explains why the producer stopped
        root = tmp_path / "artifacts"
        write(
            root / "chao-test/iterations/iter-1.log", (EO_LOG + WEDGE_LINE).splitlines()
        )

        report = triage.triage(root)

        [finding] = report.findings
        assert (finding.name, finding.confidence, finding.verdict) == (
            "kop-producer-wedge",
            "medium",
            "kop-suspect",
        )
        assert "1630 of 2000" in finding.detail
        assert report.assessment == "kop-suspect"

    @pytest.mark.integration
    def test_a_wedged_streams_processor_is_a_kop_suspect(self, tmp_path) -> None:
        # the streams harness says "processor wedge"; triage knew only "producer wedge"
        root = tmp_path / "artifacts"
        write(
            root / "chao-test/iterations/iter-1.log",
            [
                "[2026-12-28 07:10:05,000][main][ERROR]- processor wedge: accounted 275/1000 messages",
                "[2026-12-28 07:10:06,000][main][INFO]- streams test end",
                "[2026-12-28 07:10:07,000][main][INFO]- chao test result : false.",
            ],
        )

        report = triage.triage(root)

        [finding] = report.findings
        assert finding.name == "kop-producer-wedge"
        assert "275 of 1000" in finding.detail
        assert "processor wedge: accounted 275/1000" in finding.evidence[0]

    @pytest.mark.integration
    def test_a_wedge_the_client_log_explains_stays_a_client_finding(
        self, tmp_path
    ) -> None:
        root = tmp_path / "artifacts"
        write(
            root / "chao-test/iterations/iter-1.log", (EO_LOG + WEDGE_LINE).splitlines()
        )
        write(root / "chao-test/data/logs/kafka_client.log", CLIENT_MUTED)

        report = triage.triage(root)

        assert [finding.name for finding in report.findings] == [
            "client-muted-partition"
        ]
        assert report.assessment == "harness-or-client"

    @pytest.mark.integration
    def test_a_producer_cut_off_by_the_budget_is_not_blamed_on_kop(
        self, tmp_path
    ) -> None:
        # 1524/2000, still sending at the run's fastest rate when the budget ended. The
        # count alone read as the #421 family; the terminal stall (3.9 s) says the
        # harness stopped a healthy producer.
        root = tmp_path / "artifacts"
        write(root / "chao-test/iterations/iter-1.log", CUTOFF_LOG.splitlines())

        report = triage.triage(root)

        assert [finding.name for finding in report.findings] == [
            "harness-budget-cutoff"
        ]
        assert report.assessment == "harness-or-client"

    @pytest.mark.integration
    def test_a_cutoff_in_one_iteration_does_not_hide_a_wedge_in_another(
        self, tmp_path
    ) -> None:
        root = tmp_path / "artifacts"
        write(root / "chao-test/iterations/iter-1.log", WEDGE_LOG.splitlines())
        write(root / "chao-test/iterations/iter-2.log", CUTOFF_LOG.splitlines())

        report = triage.triage(root)

        assert "kop-producer-wedge" in [finding.name for finding in report.findings]
        assert report.assessment == "kop-suspect"

    @pytest.mark.integration
    def test_a_slow_recovery_is_not_read_as_a_tight_budget(self, tmp_path) -> None:
        # the account line is the cutoff's, but the run had a stall longer than its
        # recovery budget: the producer did stop, it just moved again before the end
        root = tmp_path / "artifacts"
        write(root / "chao-test/iterations/iter-1.log", SLOW_RECOVERY_LOG.splitlines())

        report = triage.triage(root)

        assert "harness-budget-cutoff" not in [
            finding.name for finding in report.findings
        ]
        assert report.assessment == "kop-suspect"

    @pytest.mark.integration
    def test_a_green_tree_says_so_and_finds_nothing(self, tmp_path) -> None:
        root = tmp_path / "artifacts"
        write(
            root / "chao-test/iterations/iter-1.log",
            EO_LOG.replace(
                "chao test result : false.", "chao test result : true."
            ).splitlines(),
        )
        write(
            root / "pulsar/pulsar-asp-broker-0-kop-roster.txt",
            ROSTER_HEALTHY_0,
        )
        write(
            root / "pulsar/pulsar-asp-broker-1-kop-roster.txt",
            ROSTER_HEALTHY_1,
        )

        report = triage.triage(root)

        assert report.red_iterations == ()
        assert report.findings == ()
        assert report.assessment == "not-red"
        assert "no red iteration" in triage.render(report)

    @pytest.mark.integration
    def test_the_command_writes_the_report_next_to_the_evidence(self, tmp_path) -> None:
        root = tmp_path / "artifacts"
        write(
            root / "chao-test/iterations/iter-1.log",
            EO_LOG.replace(
                "chao test result : false.", "chao test result : true."
            ).splitlines(),
        )

        assert triage.main([str(root)]) == 0

        written = (root / "triage.md").read_text(encoding="utf-8")
        assert written.startswith("# chao-test triage")
        assert json.loads((root / "metrics/iter-1.json").read_text(encoding="utf-8"))[
            "verdict"
        ]


STUCK_LINES = [
    txn_line("2026-12-16T19:52:00,000", "prepare", "ONGOING", "PREPARE_COMMIT"),
    txn_line("2026-12-16T19:52:00,004", "complete", "ONGOING", "PREPARE_COMMIT"),
    txn_line("2026-12-16T19:52:00,005", "prepare", "PREPARE_COMMIT", "COMPLETE_COMMIT"),
    txn_line("2026-12-16T20:00:00,000", "prepare", "EMPTY", "ONGOING", "id-9"),
]


class TestSingleIterationLayout:
    @pytest.mark.integration
    def test_the_pod_log_and_the_kubelet_broker_logs_are_read(self, tmp_path) -> None:
        root = tmp_path / "artifacts"
        write(root / "chao-test/chao-test.log", EO_LOG.splitlines())
        write(root / "pulsar/pulsar-asp-broker-0.log", STUCK_LINES)

        report = triage.triage(root)

        assert report.red_iterations == (1,)
        assert [finding.name for finding in report.findings] == [
            "kop-transaction-stuck"
        ]

    @pytest.mark.integration
    def test_the_file_logs_replace_the_kubelet_logs_when_both_are_there(
        self, tmp_path
    ) -> None:
        # the file logs hold the whole window, the kubelet stdout only its last rotations;
        # reading both would count every hit twice
        root = tmp_path / "artifacts"
        write(root / "chao-test/chao-test.log", EO_LOG.splitlines())
        write(root / "pulsar/pulsar-asp-broker-0.log", STUCK_LINES)
        write(
            root / "pulsar/pulsar-asp-broker-0-files/pulsar-broker.log",
            [
                line.replace("19:52:00", "19:53:00").replace("20:00:00", "20:01:00")
                for line in STUCK_LINES
            ],
        )

        report = triage.triage(root)

        [finding] = report.findings
        assert finding.name == "kop-transaction-stuck"
        assert all("pulsar-broker.log" in item for item in finding.evidence)
