"""Contract tests of the sampling loop (scripts/ci-bigloop.sh), run against the stub gh: a
cycle completes at once and every artifact "download" takes one second. What is checked is
the loop's own behaviour - what a green cycle keeps (nothing), what a red cycle keeps
(everything, in parallel, retried, then archived by the archiver next to it), that no rerun
fires once the deadline has passed, that one failed status query does not stop it, and where
everything lands.
"""

from __future__ import annotations

import os
import pathlib
import re
import shutil
import subprocess
import time
from datetime import datetime, timedelta, timezone

import pytest
from gh_stub import RUN_ID, calls, events, start_new_state, write_gh

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
METRICS = frozenset(f"metrics-{index:02d}" for index in range(8))
BUNDLES = frozenset(f"artifacts-{index:02d}" for index in range(8))
FAILED_JOB = "222"
DOWNLOADED = METRICS | BUNDLES

pytestmark = pytest.mark.integration

# the stub of archive-failure.sh: only records how the loop calls it
ARCHIVER = '#!/usr/bin/env bash\necho "$1|$2|$3|$4" >> "$GH_STUB_DIR/archived.log"\n'


def iso_in(seconds_from_now: float) -> str:
    moment = datetime.now(timezone.utc) + timedelta(seconds=seconds_from_now)
    return moment.strftime("%Y-%m-%dT%H:%M:%SZ")


def environment(state: pathlib.Path, stubs: pathlib.Path) -> dict[str, str]:
    """The inherited environment, the stub first on PATH, the loop's timing collapsed."""
    inherited = {key: value for key, value in os.environ.items() if key != "BRANCH"}
    return {
        **inherited,
        "PATH": f"{stubs}{os.pathsep}{os.environ['PATH']}",
        "GH_STUB_DIR": str(state),
        "GH_METRICS_COUNT": str(len(METRICS)),
        "GH_BUNDLES_COUNT": str(len(BUNDLES)),
        "BRANCH": "feature/under-test",
        "DOWNLOAD_JOBS": "4",
        "POLL": "0",
        "FAST_FAILURE_SECONDS": "0",
        "RERUN_POST_TIMEOUT": "3",
        "RERUN_VISIBLE_SECONDS": "0",
        "RERUN_SETTLE_SECONDS": "0",
        "RERUN_RETRY_SLEEP": "0",
        "STATUS_RETRIES": "3",
        "STATUS_RETRY_SLEEP": "0",
    }


def without(mapping: dict[str, str], key: str) -> dict[str, str]:
    return {name: value for name, value in mapping.items() if name != key}


def download_times(state: pathlib.Path) -> tuple[float, float]:
    """How long the downloads kept the stub busy in total, and over what span they ran."""
    started = {
        match.group(1): at
        for at, line in events(state)
        if " run download " in line
        for match in [re.search(r"--name (\S+)", line)]
        if match
    }
    ended = [
        (at, line[len("event download-end ") :])
        for at, line in events(state)
        if line.startswith("event download-end ")
    ]
    busy = sum(at - started[name] for at, name in ended)
    return busy, max(at for at, _ in ended) - min(started.values())


class Loop:
    """A loop to run: the real script copied next to the recording archiver (so the archiver
    of the loop's own directory is the one that gets called), the stub gh first on PATH, and
    an archive directory holding what an earlier loop left behind."""

    def __init__(self, root: pathlib.Path) -> None:
        self.root = root
        self.state = root / "state"
        start_new_state(self.state)
        self.bin = root / "bin"
        self.bin.mkdir()
        write_gh(self.bin)
        self.scripts = root / "scripts"
        self.scripts.mkdir()
        shutil.copy(SCRIPTS / "ci-bigloop.sh", self.scripts / "ci-bigloop.sh")
        (self.scripts / "archive-failure.sh").write_text(ARCHIVER, encoding="utf-8")
        (self.scripts / "archive-failure.sh").chmod(0o755)
        self.archive = root / "archives"
        stale = self.archive / "loop-metrics" / "cycle-1-attempt-2"
        stale.mkdir(parents=True)
        (stale / "stale.zip").touch()

    def command(self, *args: str) -> list[str]:
        return ["bash", str(self.scripts / "ci-bigloop.sh"), *args]

    def run(
        self,
        deadline: str,
        cycles: int,
        red: bool = False,
        **settings: str,
    ) -> tuple[subprocess.CompletedProcess[str], float]:
        """One run of the loop, and how many seconds it took."""
        conclusion = {"GH_CONCLUSION": "failure"} if red else {}
        started = time.monotonic()
        result = subprocess.run(
            self.command(str(self.archive), deadline, str(cycles)),
            env={**environment(self.state, self.bin), **conclusion, **settings},
            capture_output=True,
            text=True,
            timeout=180,
            check=False,
        )
        return result, time.monotonic() - started

    def calls(self) -> list[str]:
        return calls(self.state)

    def count(self, call: str) -> int:
        return sum(call in line for line in self.calls())

    def downloaded(self) -> list[str]:
        prefix = "event download-end "
        return [line[len(prefix) :] for line in self.calls() if line.startswith(prefix)]

    def log_text(self) -> str:
        return (self.archive / "ci-bigloop.log").read_text(encoding="utf-8")

    def archived(self) -> list[str]:
        path = self.state / "archived.log"
        return path.read_text(encoding="utf-8").splitlines() if path.is_file() else []


@pytest.fixture(name="loop")
def loop_fixture(tmp_path: pathlib.Path) -> Loop:
    return Loop(tmp_path)


def test_a_green_cycle_preserves_nothing_and_reruns_at_once(loop: Loop) -> None:
    result, _ = loop.run(iso_in(120), cycles=2)

    assert result.returncode == 0, result.stderr
    assert loop.downloaded() == []
    # the rerun that starts the loop off its finished attempt, then one per green cycle
    assert loop.count("gh run rerun") == 2, loop.calls()
    assert "green - nothing preserved" in loop.log_text()
    assert not (loop.archive / "loop-last-cycle").exists()


def test_a_red_cycle_preserves_everything_in_parallel(loop: Loop) -> None:
    result, _ = loop.run(iso_in(120), cycles=1, red=True)

    assert result.returncode == 0, result.stderr
    assert set(loop.downloaded()) == DOWNLOADED
    # the sixteen one-second downloads overlap: taken one after the other they would occupy
    # the whole span, four at a time about a quarter of it - whatever the machine's speed
    busy, span = download_times(loop.state)
    assert span < busy * 0.6, (span, busy, loop.calls())
    assert "red - artifacts preserved" in loop.log_text()


def test_a_download_that_failed_once_is_retried_and_still_kept(loop: Loop) -> None:
    result, _ = loop.run(iso_in(120), cycles=1, red=True, GH_FAIL_FIRST="metrics-03")

    assert result.returncode == 0, result.stderr
    assert loop.count("--name metrics-03 ") == 2, loop.calls()
    assert loop.count("event download-end metrics-03") == 1
    kept = sorted(
        path.name for path in (loop.archive / "loop-metrics").rglob("metrics-*.zip")
    )
    assert kept == sorted(name + ".zip" for name in METRICS)
    assert "(artifact metrics-03 download failed)" in loop.log_text()


def test_the_metrics_directory_never_collides_with_an_earlier_loop(loop: Loop) -> None:
    result, _ = loop.run(iso_in(120), cycles=1, red=True)

    assert result.returncode == 0, result.stderr
    root = loop.archive / "loop-metrics"
    # what an earlier loop left in the old, run-less layout is left alone
    assert (root / "cycle-1-attempt-2" / "stale.zip").exists()
    kept = list(root.rglob("metrics-00.zip"))
    assert len(kept) == 1
    assert kept[0].parent.name == "cycle-1-attempt-2"
    assert kept[0].parent.parent.name == f"run-{RUN_ID}"


def test_a_red_cycle_is_archived_with_the_archiver_next_to_the_loop(loop: Loop) -> None:
    result, _ = loop.run(iso_in(120), cycles=1, red=True, GH_FAILED_JOBS=FAILED_JOB)

    assert result.returncode == 0, result.stderr
    assert loop.archived() == [f"{loop.archive}|{RUN_ID}|{FAILED_JOB}|bigloop-c1"]
    assert "cycle 1: 1 failed or cancelled job(s)" in loop.log_text()


def test_no_more_than_three_failed_jobs_are_archived_per_cycle(loop: Loop) -> None:
    result, _ = loop.run(
        iso_in(120), cycles=1, red=True, GH_FAILED_JOBS="11,22,33,44,55"
    )

    assert result.returncode == 0, result.stderr
    assert [line.split("|")[2] for line in loop.archived()] == ["11", "22", "33"]
    assert "cycle 1: 5 failed or cancelled job(s)" in loop.log_text()
    assert loop.log_text().count("NOT archived (cap") == 2


def test_the_loop_stops_when_too_many_jobs_fail_in_one_cycle(loop: Loop) -> None:
    result, _ = loop.run(
        iso_in(120), cycles=3, red=True, GH_FAILED_JOBS="1,2,3,4,5,6,7,8"
    )

    assert result.returncode == 1
    assert "ABORT: 8 of the matrix jobs failed" in loop.log_text()
    assert loop.count("gh run rerun") == 1


def test_the_loop_stops_when_a_cycle_fails_faster_than_a_test_can(loop: Loop) -> None:
    result, _ = loop.run(iso_in(120), cycles=3, red=True, FAST_FAILURE_SECONDS="60")

    assert result.returncode == 1
    assert "too fast for a test failure" in loop.log_text()
    assert loop.downloaded() == []
    assert loop.count("gh run rerun") == 1


def test_a_rerun_request_that_never_answers_does_not_hold_the_loop(loop: Loop) -> None:
    # 2026-12-30, 17:57Z on: every rerun request was accepted, but its answer did not come
    # back for over an hour and the loop sat waiting for it - one cycle an hour instead of
    # three. The request is now given up after a few seconds; whether it took is read from
    # the attempt number.
    started = time.monotonic()
    result, _ = loop.run(iso_in(120), cycles=2, GH_RERUN_HANG="300", RERUN_POST_TIMEOUT="2")

    assert result.returncode == 0, result.stderr
    assert time.monotonic() - started < 60, "the loop waited for the answer of a rerun request"
    assert loop.count("event rerun-accepted") == 2, loop.calls()
    assert loop.log_text().count("no answer within 2s") == 2
    assert loop.log_text().count("cycle 1 COMPLETED: success") == 1
    assert loop.log_text().count("cycle 2 COMPLETED: success") == 1
    assert loop.downloaded() == []


def test_a_red_attempt_that_ran_while_the_loop_was_held_is_still_archived(loop: Loop) -> None:
    # the attempt ran its full 20 minutes while the loop sat on the hung rerun request. When
    # the loop finally looked, the run was finished - and by the loop's own clock the cycle
    # had lasted a few seconds. A red like that was reported as "too fast for a test
    # failure" and never archived. The attempt's own duration decides now.
    result, _ = loop.run(
        iso_in(120),
        cycles=1,
        GH_RERUN_HANG="300",
        RERUN_POST_TIMEOUT="2",
        FAST_FAILURE_SECONDS="300",
        GH_ATTEMPT_CONCLUSIONS="2:failure",
        GH_FAILED_JOBS=FAILED_JOB,
        GH_ATTEMPT_SECONDS="2:1200",
    )

    assert result.returncode == 0, result.stderr
    assert "too fast for a test failure" not in loop.log_text()
    assert "the attempt ran 1200 s on its own" in loop.log_text()
    assert loop.archived() == [f"{loop.archive}|{RUN_ID}|{FAILED_JOB}|bigloop-c1"]


@pytest.mark.parametrize("answered", ["", "2:30"], ids=["unknown", "half a minute"])
def test_a_red_attempt_that_ran_no_longer_than_the_loop_saw_still_stops_the_loop(
    loop: Loop, answered: str
) -> None:
    # the attempt's own duration is asked for when the cycle looks too short; when GitHub
    # does not know it, or says it was short indeed (the build job, the checkout, the
    # network), the loop's own clock is right and the loop stops as before
    result, _ = loop.run(
        iso_in(120),
        cycles=1,
        GH_RERUN_HANG="300",
        RERUN_POST_TIMEOUT="2",
        FAST_FAILURE_SECONDS="300",
        GH_ATTEMPT_CONCLUSIONS="2:failure",
        GH_ATTEMPT_SECONDS=answered,
    )

    assert result.returncode == 1
    assert "too fast for a test failure" in loop.log_text()
    assert "on its own" not in loop.log_text()
    assert loop.archived() == []
    assert loop.downloaded() == []


def test_a_rerun_that_is_refused_at_once_still_stops_the_loop(loop: Loop) -> None:
    # the 50-attempt cap: refused right away, three times, and the loop stops - without
    # mistaking the refusal for a request that never answered
    result, _ = loop.run(iso_in(120), cycles=3, GH_RERUN_REFUSED="1")

    assert result.returncode == 1
    assert "cannot be rerun (attempt 1)" in loop.log_text()
    assert loop.count("event rerun-refused") == 3, loop.calls()
    assert "no answer within" not in loop.log_text()


def test_a_status_that_still_says_completed_after_a_rerun_is_not_read_as_the_result(
    loop: Loop,
) -> None:
    # right after a rerun the status can still answer the attempt before: on 2026-12-30 four
    # cycles were "completed" 4 seconds after their rerun. Here three answers in a row are
    # the stale success - the status, the status again, and the conclusion - and the new
    # attempt fails.
    result, _ = loop.run(
        iso_in(120),
        cycles=1,
        GH_STALE_STATUSES="3",
        RERUN_VISIBLE_SECONDS="5",
        FAST_FAILURE_SECONDS="300",
        GH_ATTEMPT_CONCLUSIONS="2:failure",
        GH_FAILED_JOBS=FAILED_JOB,
        GH_ATTEMPT_SECONDS="2:900",
    )

    assert result.returncode == 0, result.stderr
    # all three stale answers were asked past before the real one was read
    assert loop.count("event status-stale") == 3, loop.calls()
    assert "cycle 1 COMPLETED: success" not in loop.log_text()
    assert "cycle 1 COMPLETED: failure" in loop.log_text()
    assert loop.archived() == [f"{loop.archive}|{RUN_ID}|{FAILED_JOB}|bigloop-c1"]


def test_the_result_is_read_only_once_the_run_has_finished(loop: Loop) -> None:
    # a run that is still going has no conclusion yet: four answers in a row say in
    # progress (the loop asks once before its first cycle too), then the run completes
    # green. Reading the conclusion while answers still say in progress gets "null".
    result, _ = loop.run(iso_in(120), cycles=1, GH_RUNNING_ANSWERS="4")

    assert result.returncode == 0, result.stderr
    assert loop.count("event status-running") == 4, loop.calls()
    assert "cycle 1 COMPLETED: success" in loop.log_text()
    assert loop.archived() == []


def test_no_rerun_is_triggered_once_the_deadline_has_passed(loop: Loop) -> None:
    # the run reports itself in progress for 3 s and the deadline falls due after 2: cycle 1
    # then starts past the deadline and must not fire another rerun
    result, _ = loop.run(iso_in(2), cycles=5, GH_RUNNING_SECONDS="3")

    assert result.returncode == 0, result.stderr
    assert loop.count("gh run rerun") == 1, loop.calls()
    assert loop.downloaded() == []
    assert "deadline reached" in loop.log_text()


def test_a_failed_status_query_does_not_stop_the_loop(loop: Loop) -> None:
    # gh answers nothing twice (one network hiccup) and then recovers
    result, _ = loop.run(iso_in(120), cycles=2, GH_STATUS_FAILURES="2")

    assert result.returncode == 0, result.stderr
    assert loop.count("gh run rerun") == 2, loop.calls()
    assert "status query succeeded on try 3" in loop.log_text()


def test_the_loop_gives_up_only_when_the_status_stays_unknown(loop: Loop) -> None:
    result, _ = loop.run(iso_in(120), cycles=5, GH_STATUS_FAILURES="99")

    assert result.returncode == 1
    assert "status query empty, aborting loop" in loop.log_text()
    # every query is tried STATUS_RETRIES times before the loop believes it is blind:
    # once when it starts, once for the first cycle
    assert loop.count("event status-failed") == 6
    assert loop.count("gh run rerun") == 0


def test_the_log_is_written_next_to_the_archives(loop: Loop) -> None:
    result, _ = loop.run(iso_in(120), cycles=1)

    assert result.returncode == 0, result.stderr
    assert "=== bigloop start" in loop.log_text()


def test_the_start_line_names_the_deadline(loop: Loop) -> None:
    tomorrow = datetime.now(timezone.utc) + timedelta(days=1)
    deadline = tomorrow.replace(hour=8, minute=0, second=0, microsecond=0)
    deadline_iso = deadline.strftime("%Y-%m-%dT%H:%M:%SZ")

    result, _ = loop.run(deadline_iso, cycles=1)

    assert result.returncode == 0, result.stderr
    # formatting a unix timestamp differs between BSD and GNU date
    assert f"deadline={deadline_iso} " in loop.log_text()


def test_the_archive_directory_is_an_argument(loop: Loop) -> None:
    result = subprocess.run(
        loop.command(),
        env=environment(loop.state, loop.bin),
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )

    assert result.returncode != 0
    assert "usage: ci-bigloop.sh <archive-dir>" in result.stderr
    assert loop.calls() == []


def test_the_archive_directory_has_to_exist(loop: Loop) -> None:
    missing = loop.root / "nowhere"

    result = subprocess.run(
        loop.command(str(missing), iso_in(120), "1"),
        env=environment(loop.state, loop.bin),
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )

    assert result.returncode != 0
    assert "not a directory" in result.stderr
    assert not missing.exists()
    assert loop.calls() == []


def test_the_branch_is_read_from_the_checkout_the_loop_lives_in(
    tmp_path: pathlib.Path,
) -> None:
    state = tmp_path / "state"
    start_new_state(state)
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    write_gh(bin_dir)
    archive = tmp_path / "archives"
    archive.mkdir()
    branch = subprocess.run(
        ["git", "-C", str(SCRIPTS), "rev-parse", "--abbrev-ref", "HEAD"],
        capture_output=True,
        text=True,
        check=True,
    ).stdout.strip()

    # the real script, straight from this checkout; nothing but the log is written
    result = subprocess.run(
        [
            "bash",
            str(SCRIPTS / "ci-bigloop.sh"),
            str(archive),
            iso_in(120),
            "1",
        ],
        env=without(environment(state, bin_dir), "BRANCH"),
        capture_output=True,
        text=True,
        timeout=120,
        check=False,
    )

    assert result.returncode == 0, result.stderr
    assert f"--branch {branch} " in " ".join(calls(state)) + " "


def test_the_loop_refuses_to_guess_a_branch_outside_a_checkout(loop: Loop) -> None:
    # the copy sits in a plain directory, so there is no branch to read
    result = subprocess.run(
        loop.command(str(loop.archive), iso_in(120), "1"),
        env=without(environment(loop.state, loop.bin), "BRANCH"),
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )

    assert result.returncode != 0
    assert "BRANCH" in result.stderr + loop.log_text()
    assert loop.calls() == []


def test_both_scripts_are_executable() -> None:
    for name in ("ci-bigloop.sh", "archive-failure.sh"):
        assert os.access(SCRIPTS / name, os.X_OK), f"{name} lacks the executable bit"


def test_a_job_killed_by_its_timeout_is_kept_like_a_failed_one(loop: Loop) -> None:
    # 2026-12-23: a harness hung for an hour, the job's timeout concluded the job - and with
    # it the run - "cancelled", and the loop, taking a cancelled run for no sample, let the
    # next rerun wipe the only copy of its evidence
    result, _ = loop.run(
        iso_in(120), cycles=1, GH_CONCLUSION="cancelled", GH_FAILED_JOBS=FAILED_JOB
    )

    assert result.returncode == 0, result.stderr
    assert set(loop.downloaded()) == DOWNLOADED
    assert "red - artifacts preserved" in loop.log_text()
    assert loop.archived() == [f"{loop.archive}|{RUN_ID}|{FAILED_JOB}|bigloop-c1"]
