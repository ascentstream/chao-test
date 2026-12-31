"""Unit tests for scripts/extract_metrics.py: one metrics record per test iteration, read from
the iteration log the harness already prints (and the chaos timing run-iterations.sh records).
"""

import json

import pytest

import extract_metrics

# The first failure carries its exception twice, the way the harness logs it: the wrapper
# line and the "Caused by" line. One failure is one event, not two lines.
EO_LOG = """[2026-12-22 06:38:00,123][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:40]- start
[2026-12-22 06:38:05,000][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:226]- *************exactly once test end *************
[2026-12-22 06:38:10,000][txn-send-worker][ERROR][com.ascentsream.tests.kop.task.ProducerTransactionTask:162]- send batch 465 error
java.util.concurrent.ExecutionException: org.apache.kafka.common.errors.TimeoutException: Expiring 1 record(s) for transaction-1-9:6395 ms has passed since batch creation
Caused by: org.apache.kafka.common.errors.TimeoutException: Expiring 1 record(s) for transaction-1-9:6395 ms has passed since batch creation
[2026-12-22 06:38:11,000][txn-send-worker][ERROR][com.ascentsream.tests.kop.task.ProducerTransactionTask:162]- send batch 465 error
java.util.concurrent.ExecutionException: org.apache.kafka.common.errors.TimeoutException: Expiring 2 record(s) for transaction-2-6:5000 ms has passed since batch creation
[2026-12-22 06:38:12,000][txn-send-worker][WARN][com.ascentsream.tests.kop.task.ProducerTransactionTask:332]- abortTransaction timeOut, retry 1/3
[2026-12-22 06:38:13,000][txn-send-worker][ERROR][com.ascentsream.tests.kop.task.ProducerTransactionTask:162]- send batch 466 error
java.util.concurrent.TimeoutException: Timeout after waiting for 10000 ms
[2026-12-22 06:38:14,000][txn-send-worker][ERROR][com.ascentsream.tests.kop.task.ProducerTransactionTask:182]- commit of batch 467 timed out, outcome is unknown, skip this batch (2 messages)
[2026-12-22 06:38:15,000][txn-send-worker][WARN][com.ascentsream.tests.kop.task.ProducerTransactionTask:346]- abortTransaction timed out 3 times, recreating producer to fence the stuck transaction
[2026-12-22 06:38:16,000][txn-send-worker][INFO][com.ascentsream.tests.kop.task.ProducerTransactionTask:308]- recreate producer with transactional id id-1 success
[2026-12-22 06:38:20,000][txn-send-monitor][WARN][com.ascentsream.tests.kop.task.ProducerTransactionTask:251]- recovery-report: send progress resumed after 15001 ms stall (suc 930 -> 936)
[2026-12-22 06:38:30,000][txn-send-monitor][WARN][com.ascentsream.tests.kop.task.ProducerTransactionTask:251]- recovery-report: send progress resumed after 27001 ms stall (suc 954 -> 956)
[2026-12-22 06:38:40,000][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:169]- group[group-1] received msg count 1998
[2026-12-22 06:38:41,000][txn-send-monitor][INFO][com.ascentsream.tests.kop.task.ProducerTransactionTask:280]- sent msg : suc 1996, failed 2, total 2000.
[2026-12-22 06:38:42,000][main][WARN][com.ascentsream.tests.kop.common.DataUtil:286]- lost data: topic transaction-1, value 699, expected count 1, received count 0
[2026-12-22 06:38:43,000][main][WARN][com.ascentsream.tests.kop.common.DataUtil:317]- unexpected data (outside produced universe): topic transaction-1, value 700, count 1
[2026-12-22 06:38:44,000][main][INFO][com.ascentsream.tests.kop.common.DataUtil:382]- redelivery-report: duplicates=1, regressions=0
[2026-12-22 06:38:45,000][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:248]- recovery-report: max send-progress stall 27001 ms, budget 360000 ms : true
[2026-12-22 06:38:46,000][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:253]- recovery-report: terminal send-progress stall 5475 ms
[2026-12-22 06:38:47,000][main][INFO][com.ascentsream.tests.kop.common.DataUtil:323]- exactly once check (completeness + purity, bounded duplicates tolerated) : false
[2026-12-22 06:38:47,500][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:57]- chao test result : false.
"""

ALO_LOG = """[2026-12-22 07:00:01,000][main][INFO][com.ascentsream.tests.kop.AtLeastOnceMessaging:40]- start
[2026-12-22 07:00:51,029][main][INFO][com.ascentsream.tests.kop.AtLeastOnceMessaging:127]- *************results analysis*************
[2026-12-22 07:00:51,054][main][INFO][com.ascentsream.tests.kop.AtLeastOnceMessaging:129]- number of successfully sent messages : 50000
[2026-12-22 07:00:51,065][main][INFO][com.ascentsream.tests.kop.AtLeastOnceMessaging:130]- number of successful consumption : 50000
[2026-12-22 07:00:51,105][main][INFO][com.ascentsream.tests.kop.AtLeastOnceMessaging:133]- check whether the sent offset is increasing : true
[2026-12-22 07:00:51,554][main][INFO][com.ascentsream.tests.kop.AtLeastOnceMessaging:139]- chao test result : true.
"""

WEDGE_LINE = (
    "[2026-12-22 06:38:48,000][main][ERROR][com.ascentsream.tests.kop.ExactlyOnceMessaging:261]- "
    "producer wedge: accounted 1630/2000 messages (sent 1630 + skipped 0) - a terminally wedged "
    "producer is a recovery failure"
)

# The chaos window of the EO log above, in the form scripts/run-iterations.sh records it: the
# runner's own clock in epoch seconds, the chaos Workflow's in RFC 3339. Its last line is
# 2026-12-22T06:38:47Z = 1797921527.
TIMING = (
    "iteration=2\niteration_start=1797921400\npod_created=1797921401\n"
    "chaos_applied=1797921431\nchaos_start_time=2026-12-22T06:37:11.500123456Z\n"
    "chaos_finish_time=2026-12-22T06:38:41Z\ntest_done=1797921527\n"
)
# An older timing file that only states when the chaos was over.
TIMING_EPOCH_ONLY = "chaos_done=1797921521\n"


@pytest.mark.unit
def test_exactly_once_iteration_is_summarised_from_its_log_lines() -> None:
    m = extract_metrics.parse_iteration(EO_LOG)
    assert m["harness"] == "exactly-once"
    assert m["send_failures"] == 3
    assert m["send_wait_timeouts"] == 1
    assert m["expired_events"] == 2
    assert m["expired_records"] == 3
    assert m["commit_skips"] == 1
    assert m["producer_recreates"] == 1
    assert m["aborts_est"] == 3, "every failed send or commit is followed by one abort"


@pytest.mark.unit
def test_counts_and_stalls_come_from_the_final_reports() -> None:
    m = extract_metrics.parse_iteration(EO_LOG)
    assert (m["total"], m["sent"], m["skipped"], m["received"]) == (2000, 1996, 2, 1998)
    assert m["stalls_resumed"] == 2
    assert m["max_resumed_stall_ms"] == 27001
    assert (m["max_stall_ms"], m["stall_budget_ms"], m["stall_ok"]) == (
        27001,
        360000,
        True,
    )
    assert m["terminal_stall_ms"] == 5475
    assert (m["duplicates"], m["regressions"]) == (1, 0)
    assert (m["lost"], m["unexpected"]) == (1, 1)


@pytest.mark.unit
def test_verdict_and_duration_come_from_the_log_clock() -> None:
    m = extract_metrics.parse_iteration(EO_LOG)
    assert m["verdict"] is False
    assert m["wedge"] is False
    assert (m["start"], m["end"]) == ("2026-12-22T06:38:00Z", "2026-12-22T06:38:47Z")
    assert m["duration_s"] == pytest.approx(47.4, abs=0.1)


BUDGET_LINE = (
    "[2026-12-22 06:38:48,000][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:166]- "
    "Waiting for 602 s exceed 600 s, will exit!"
)

# The other way an account can be short: the producer was still sending when the run
# budget ended. The harness says so instead of calling it a wedge.
INCOMPLETE_LINE = (
    "[2026-12-25 06:24:07,361][main][ERROR][com.ascentsream.tests.kop.ExactlyOnceMessaging:290]- "
    "producer incomplete: accounted 1524/2000 messages (sent 1524 + skipped 0) - last "
    "progress 3890 ms before the run stopped, under the 120000 ms wedge threshold; the "
    "600 s run budget ended first"
)

# The lines an iteration prints at its end, as the archive of 2026-12-25 06:26 has
# them, with the account line and the two stall reports left to the caller.
_ITERATION_END = """
*************exactly once test end *************
[2026-12-25 06:24:07,161][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:227]- *************results analysis*************
[2026-12-25 06:24:07,161][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:231]- number of original messages : 2000
{sent_line}
[2026-12-25 06:24:07,292][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:235]- check whether the sent offset is increasing : true
[2026-12-25 06:24:07,360][main][INFO][com.ascentsream.tests.kop.common.DataUtil:400]- redelivery-report: duplicates=0, regressions=0
[2026-12-25 06:24:07,360][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:248]- {stall_line}
[2026-12-25 06:24:07,360][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:253]- recovery-report: terminal send-progress stall {terminal_stall} ms
{account_line}
[2026-12-25 06:24:11,184][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:57]- chao test result : false.
"""

_STALL_OK = "recovery-report: max send-progress stall 15459 ms, budget 360000 ms : true"
_STALL_TOO_LONG = (
    "recovery-report: max send-progress stall 400001 ms, budget 360000 ms : false"
)


def _iteration(
    account_line: str, stall_line: str = _STALL_OK, terminal_stall: int = 3890
):
    """One red iteration that ran out of its budget, with the given account line."""
    return (
        "[2026-12-25 06:24:00,825][main][INFO][com.ascentsream.tests.kop.ExactlyOnceMessaging:166]- "
        "Waiting for 603 s exceed 600 s, will exit!\n"
        "[2026-12-25 06:24:03,472][txn-send-monitor][INFO]"
        "[com.ascentsream.tests.kop.task.ProducerTransactionTask:280]- "
        + "sent msg : suc 1524, failed 0, total 2000.\n"
        + _ITERATION_END.format(
            sent_line=(
                "[2026-12-25 06:24:07,188][main][INFO]"
                "[com.ascentsream.tests.kop.ExactlyOnceMessaging:232]- "
                "number of successfully sent messages : 1524"
            ),
            stall_line=stall_line,
            terminal_stall=terminal_stall,
            account_line=account_line,
        )
    )


# The 2026-12-25 06:26 iteration with the account line the harness prints now. No
# client-side signature anywhere in it, so the triage reaches its producer rule by
# elimination - the situation the old line was read in.
CUTOFF_LOG = _iteration(INCOMPLETE_LINE)
# A real wedge: the account is short and the producer had stopped for good.
WEDGE_LOG = _iteration(
    "[2026-12-25 06:24:07,361][main][ERROR][com.ascentsream.tests.kop.ExactlyOnceMessaging:285]- "
    "producer wedge: accounted 322/2000 messages (sent 322 + skipped 0) - no progress for "
    "902000 ms before the run stopped: a recovery failure whatever the consumer saw",
    terminal_stall=902000,
)
# The account line of a cutoff, but the run also had a stall it never recovered from
# in time: not "the budget was too tight", a recovery that was too slow.
SLOW_RECOVERY_LOG = _iteration(
    INCOMPLETE_LINE, stall_line=_STALL_TOO_LONG, terminal_stall=59000
)


@pytest.mark.unit
def test_running_out_of_the_waiting_budget_is_recorded() -> None:
    # every known harness prints this line when its budget is gone; an unknown log says nothing
    spent = extract_metrics.parse_iteration(EO_LOG + BUDGET_LINE)
    assert spent["budget_exhausted"] is True
    assert extract_metrics.parse_iteration(EO_LOG)["budget_exhausted"] is False
    assert extract_metrics.parse_iteration(ALO_LOG)["budget_exhausted"] is False


@pytest.mark.unit
def test_a_wedged_producer_is_flagged_with_the_accounted_counts() -> None:
    m = extract_metrics.parse_iteration(EO_LOG + WEDGE_LINE + "\n")
    assert m["wedge"] is True
    assert (m["accounted"], m["agreed"]) == (1630, 2000)


@pytest.mark.unit
def test_a_producer_cut_off_by_the_budget_is_not_a_wedge() -> None:
    # 2026-12-25: 1524/2000 at the run's fastest rate, reported as "producer wedge"
    # by a count-only gate. The account is still recorded, the wedge is not claimed.
    m = extract_metrics.parse_iteration(EO_LOG + INCOMPLETE_LINE + "\n")
    assert m["wedge"] is False
    assert (m["accounted"], m["agreed"]) == (1524, 2000)


@pytest.mark.unit
def test_at_least_once_iteration_keeps_the_fields_its_harness_prints() -> None:
    m = extract_metrics.parse_iteration(ALO_LOG)
    assert m["harness"] == "at-least-once"
    assert m["verdict"] is True
    assert (m["sent"], m["received"]) == (50000, 50000)
    assert m["send_failures"] == 0, "a log without failure lines reports zero failures"
    assert m["total"] is None, "and None for what the log does not say"


STREAMS_LOG = """[2026-12-22 07:10:00,000][main][INFO]- fed 1000 of 1000
[2026-12-22 07:10:05,000][main][INFO]- streams test end
[2026-12-22 07:10:06,000][main][INFO]- sent msg : suc 998, failed 2, total 1000.
[2026-12-22 07:10:07,000][main][INFO]- chao test result : true.
"""

INTERLEAVE_LOG = """[2026-12-22 07:20:00,000][main][INFO]- interleave test end
[2026-12-22 07:20:01,000][main][ERROR][com.ascentsream.tests.kop.InterleavedProducersMessaging:1]- producer wedge: accounted 500/666 messages
[2026-12-22 07:20:02,000][main][INFO]- chao test result : false.
"""

REPLAY_LOG = """[2026-12-22 07:30:00,000][main][INFO]- number of committed messages : 2000
[2026-12-22 07:30:01,000][main][INFO]- number of replayed messages : 1998
[2026-12-22 07:30:02,000][main][INFO]- replay check (cold restart durability) : false
[2026-12-22 07:30:03,000][main][INFO]- replay durability test end
[2026-12-22 07:30:04,000][main][INFO]- chao test result : false.
"""


@pytest.mark.unit
def test_the_streams_and_interleave_runs_are_known_harnesses() -> None:
    streams = extract_metrics.parse_iteration(STREAMS_LOG)
    assert (streams["harness"], streams["verdict"]) == ("streams-eos", True)
    assert (streams["sent"], streams["skipped"], streams["total"]) == (998, 2, 1000)
    interleave = extract_metrics.parse_iteration(INTERLEAVE_LOG)
    assert (interleave["harness"], interleave["verdict"]) == ("interleave-eos", False)
    assert interleave["wedge"] is True
    assert (interleave["accounted"], interleave["agreed"]) == (500, 666)


@pytest.mark.unit
def test_a_wedged_streams_processor_is_flagged() -> None:
    # the streams harness says "processor wedge"; the pattern knew only "producer wedge",
    # so a wedged streams run was recorded as not wedged
    wedged = STREAMS_LOG.replace(
        "chao test result : true.", "chao test result : false."
    ) + (
        "[2026-12-22 07:10:05,000][main][ERROR]- processor wedge: accounted 275/1000 messages\n"
    )
    streams = extract_metrics.parse_iteration(wedged)

    assert streams["wedge"] is True
    assert (streams["accounted"], streams["agreed"]) == (275, 1000)


@pytest.mark.unit
def test_a_replay_run_counts_committed_and_replayed_messages() -> None:
    replay = extract_metrics.parse_iteration(REPLAY_LOG)
    assert (replay["harness"], replay["verdict"]) == ("replay", False)
    assert (replay["total"], replay["received"]) == (2000, 1998)
    assert replay["wedge"] is None, "a replay has no producer to wedge"


@pytest.mark.unit
def test_running_out_of_budget_is_recorded_for_every_known_harness() -> None:
    budget = "[2026-12-22 07:30:05,000][main][INFO]- Waiting for 602 s exceed 600 s, will exit!"
    assert (
        extract_metrics.parse_iteration(STREAMS_LOG + budget + "\n")["budget_exhausted"]
        is True
    )
    assert extract_metrics.parse_iteration(ALO_LOG)["budget_exhausted"] is False
    assert (
        extract_metrics.parse_iteration("no harness here\n")["budget_exhausted"] is None
    )


@pytest.mark.unit
def test_a_log_without_a_verdict_is_not_mistaken_for_a_pass() -> None:
    m = extract_metrics.parse_iteration(
        "[2026-12-22 06:38:00,123][main][INFO]- half a log\n"
    )
    assert m["verdict"] is None
    assert m["harness"] == "unknown"


# 2026-12-31: the platform's Kafka handler stopped committing offsets inside a transaction. The
# streams lane says so at its first record instead of failing record by record until its budget
# runs out; its verdict is neither a pass nor a failure.
NOT_APPLICABLE_LOG = """[2026-12-31 02:43:13,721][main][INFO][com.ascentsream.tests.kop.ConsumeProcessProduceMessaging:116]- fed 1000 of 1000 input records (0 failed for good)
[2026-12-31 02:43:19,175][main][WARN][com.ascentsream.tests.kop.ConsumeProcessProduceMessaging:125]- not applicable: this platform does not commit offsets inside a transaction (The node does not support ADD_OFFSETS_TO_TXN); nothing of this lane was tested
[2026-12-31 02:43:19,176][main][INFO][com.ascentsream.tests.kop.ConsumeProcessProduceMessaging:187]- streams test end
[2026-12-31 02:43:19,177][main][INFO][com.ascentsream.tests.kop.ConsumeProcessProduceMessaging:188]- chao test result : not applicable.
"""


@pytest.mark.unit
def test_a_lane_that_is_not_applicable_is_neither_a_pass_nor_a_failure() -> None:
    m = extract_metrics.parse_iteration(NOT_APPLICABLE_LOG)

    assert m["verdict"] == "not-applicable"
    assert m["harness"] == "streams-eos"
    assert m["duration_s"] == pytest.approx(5.5, abs=0.1)


@pytest.mark.integration
def test_the_report_of_a_collect_names_the_iterations_that_were_not_applicable(
    tmp_path, capsys
) -> None:
    iters = tmp_path / "artifacts" / "chao-test" / "iterations"
    iters.mkdir(parents=True)
    (iters / "iter-1.log").write_text(NOT_APPLICABLE_LOG, encoding="utf-8")

    assert extract_metrics.main([str(tmp_path / "artifacts")]) == 0

    written = json.loads(
        (tmp_path / "artifacts" / "metrics" / "iter-1.json").read_text(encoding="utf-8")
    )
    assert written["verdict"] == "not-applicable"
    report = capsys.readouterr().out
    assert "red iterations: none" in report
    assert "not applicable iterations: 1" in report


@pytest.mark.unit
def test_the_chaos_timing_adds_the_window_and_the_time_needed_after_it() -> None:
    with_timing = extract_metrics.parse_iteration(EO_LOG, TIMING)
    assert with_timing["chaos_applied_s"] == 1797921431, "the runner applied the chaos"
    assert with_timing["chaos_started_s"] == 1797921431, "and the Workflow began then"
    assert (
        with_timing["chaos_done_s"] == 1797921521
    ), "the Workflow says when it was over"
    # the log's own clock ends at 06:38:47, six seconds after the chaos lifted in this fixture
    assert with_timing["after_chaos_s"] == 6
    without_timing = extract_metrics.parse_iteration(EO_LOG)
    assert (
        without_timing["chaos_applied_s"] is None
    ), "without the timing file the field stays None"


@pytest.mark.unit
def test_a_timing_file_without_the_workflow_times_falls_back_to_the_epoch_field() -> (
    None
):
    with_timing = extract_metrics.parse_iteration(EO_LOG, TIMING_EPOCH_ONLY)
    assert with_timing["chaos_done_s"] == 1797921521
    assert with_timing["after_chaos_s"] == 6
    assert with_timing["chaos_started_s"] is None


@pytest.mark.integration
def test_collect_writes_one_json_per_iteration_and_a_table(tmp_path) -> None:
    iters = tmp_path / "artifacts" / "chao-test" / "iterations"
    iters.mkdir(parents=True)
    (iters / "iter-1.log").write_text(ALO_LOG, encoding="utf-8")
    (iters / "iter-2.log").write_text(EO_LOG, encoding="utf-8")
    (iters / "iter-2.timing").write_text(TIMING, encoding="utf-8")

    records = extract_metrics.collect(str(tmp_path / "artifacts"))

    out = tmp_path / "artifacts" / "metrics"
    assert [r["iteration"] for r in records] == [1, 2]
    written = json.loads((out / "iter-2.json").read_text(encoding="utf-8"))
    assert written["send_failures"] == 3
    assert written["chaos_done_s"] == 1797921521
    table = (out / "iterations.tsv").read_text(encoding="utf-8").splitlines()
    assert len(table) == 3, "a header and one row per iteration"
    assert "send_failures" in table[0].split("\t")
    assert [line.split("\t")[0] for line in table[1:]] == ["1", "2"]


@pytest.mark.integration
def test_collect_without_iteration_logs_still_writes_an_empty_table(tmp_path) -> None:
    root = tmp_path / "artifacts"
    root.mkdir()

    assert extract_metrics.collect(str(root)) == []

    header = (root / "metrics" / "iterations.tsv").read_text(encoding="utf-8")
    assert header.startswith("iteration\t")


@pytest.mark.integration
def test_the_watchers_log_next_to_an_iteration_log_is_not_an_iteration(
    tmp_path,
) -> None:
    iters = tmp_path / "artifacts" / "chao-test" / "iterations"
    iters.mkdir(parents=True)
    (iters / "iter-1.log").write_text(ALO_LOG, encoding="utf-8")
    (iters / "iter-1.first-failure.log").write_text(
        "first-failure: copied\n", encoding="utf-8"
    )

    records = extract_metrics.collect(str(tmp_path / "artifacts"))

    assert [record["iteration"] for record in records] == [1]


@pytest.mark.integration
def test_collect_falls_back_to_the_pod_log_of_a_single_iteration_job(tmp_path) -> None:
    # jobs before scripts/run-iterations.sh had no iterations/ directory
    logs = tmp_path / "artifacts" / "chao-test"
    logs.mkdir(parents=True)
    (logs / "chao-test.log").write_text(EO_LOG, encoding="utf-8")

    records = extract_metrics.collect(str(tmp_path / "artifacts"))

    assert [r["iteration"] for r in records] == [1]
    assert records[0]["send_failures"] == 3
    assert (tmp_path / "artifacts" / "metrics" / "iter-1.json").is_file()


@pytest.mark.integration
def test_collect_reads_both_directories_of_a_two_phase_job(tmp_path) -> None:
    # scripts/run-baseline.sh: iterations-eo/iter-{1,2,3}.log and
    # iterations-alo/iter-{4,5,6}.log beside each other
    for number, log in ((1, ALO_LOG), (4, EO_LOG)):
        phase = (
            tmp_path
            / "artifacts"
            / "chao-test"
            / ("iterations-eo" if number == 1 else "iterations-alo")
        )
        phase.mkdir(parents=True)
        (phase / f"iter-{number}.log").write_text(log, encoding="utf-8")

    records = extract_metrics.collect(str(tmp_path / "artifacts"))

    assert [r["iteration"] for r in records] == [1, 4]
    assert [r["harness"] for r in records] == ["at-least-once", "exactly-once"]
