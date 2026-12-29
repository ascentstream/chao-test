"""Contract tests of the failure archiver (scripts/archive-failure.sh), run against the stub
gh: the log of a failed job, its artifact bundle, a triage and a summary skeleton must land in
the archive directory; a job that did not fail must not be archived at all.
"""

from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import zipfile

import pytest
from gh_stub import JOB_ID, REPO, RUN_ID, calls, rerun, start_new_state, write_gh

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
COMPLETED = "2026-12-22T14:07:04Z"
POD_JOB = "eo-cha (eo-chaos-pod, deploy/chaos-mesh/chaos-mesh-pod-chaos.yaml, -DX=true)"
POD_BUNDLE = "artifacts-eo-chaos-pod"
BUILD_INFO = "chao_test_commit: 436afa64beac01f5b248d26c86903eaa83f4bc1c\n"

pytestmark = pytest.mark.integration

# the stub of triage.py: records the directory it was asked to triage, leaves a triage there
TRIAGE = """#!/usr/bin/env python3
import os
import sys

with open(os.environ["GH_STUB_DIR"] + "/triage-called", "a", encoding="utf-8") as handle:
    handle.write(sys.argv[1] + "\\n")
with open(sys.argv[1] + "/triage.md", "w", encoding="utf-8") as handle:
    handle.write("# triage title\\n\\nfindings of the stub\\n")
"""


def write_bundle(path: pathlib.Path, entries: dict[str, str]) -> None:
    """A job's artifact bundle as CI uploads it: one zip holding the artifacts/ tree."""
    with zipfile.ZipFile(path, "w") as archive:
        for name, content in entries.items():
            archive.writestr(name, content)


class Archiver:
    """An archiver to run: the real script copied next to the recording triage stub (so the
    triage of the archiver's own directory is the one that gets called), the stub gh first on
    PATH, and an empty archive directory."""

    def __init__(self, root: pathlib.Path) -> None:
        self.root = root
        self.state = root / "state"
        start_new_state(self.state)
        self.bin = root / "bin"
        self.bin.mkdir()
        write_gh(self.bin)
        self.scripts = root / "scripts"
        self.scripts.mkdir()
        shutil.copy(SCRIPTS / "archive-failure.sh", self.scripts / "archive-failure.sh")
        (self.scripts / "triage.py").write_text(TRIAGE, encoding="utf-8")
        self.archive = root / "archives"
        self.archive.mkdir()

    def command(self, *args: str) -> list[str]:
        return ["bash", str(self.scripts / "archive-failure.sh"), *args]

    def run(
        self,
        *tags: str,
        job_name: str = POD_JOB,
        conclusion: str = "failure",
        job_log: str = "",
        bundle: dict[str, str] | None = None,
        missing: str = "",
    ) -> subprocess.CompletedProcess[str]:
        settings = {
            **os.environ,
            "PATH": f"{self.bin}{os.pathsep}{os.environ['PATH']}",
            "GH_STUB_DIR": str(self.state),
            "GH_JOB_NAME": job_name,
            "GH_JOB_CONCLUSION": conclusion,
            "GH_JOB_COMPLETED": COMPLETED,
            "GH_JOB_LOG": job_log,
            "GH_MISSING_ARTIFACTS": missing,
        }
        if bundle is not None:
            source = self.root / "bundle.zip"
            write_bundle(source, bundle)
            settings["GH_ZIP_SOURCE"] = str(source)
        return subprocess.run(
            self.command(str(self.archive), RUN_ID, JOB_ID, *tags),
            env=settings,
            capture_output=True,
            text=True,
            timeout=120,
            check=False,
        )

    def calls(self) -> list[str]:
        return calls(self.state)

    def count(self, call: str) -> int:
        return sum(call in line for line in self.calls())

    def archived_dirs(self) -> list[pathlib.Path]:
        return sorted(path for path in self.archive.iterdir() if path.is_dir())

    def triaged(self) -> list[str]:
        path = self.state / "triage-called"
        return path.read_text(encoding="utf-8").splitlines() if path.is_file() else []


@pytest.fixture(name="archiver")
def archiver_fixture(tmp_path: pathlib.Path) -> Archiver:
    return Archiver(tmp_path)


def test_a_failed_job_is_archived_with_its_log_its_bundle_and_a_summary(
    archiver: Archiver,
) -> None:
    job_log = (
        "2026-12-22T14:07:03.178Z [2026-12-22 14:07:03,178][main][INFO]"
        "[com.ascentsream.tests.kop.ExactlyOnceMessaging:57]- chao test result : false.\n"
        "2026-12-22T14:07:11.041Z test_name: eo-chaos-pod\n"
    )

    result = archiver.run(
        "bigloop-c1",
        job_log=job_log,
        bundle={"artifacts/build-info.txt": BUILD_INFO},
    )

    assert result.returncode == 0, result.stderr
    assert len(archiver.archived_dirs()) == 1
    archived = archiver.archived_dirs()[0]
    # completed at 2026-12-22T14:07 UTC, the job, the tag
    assert archived.name.startswith("20261222-1407_utc_")
    assert archived.name.endswith("_bigloop-c1")
    assert result.stdout.strip() == f"archived to: {archived}"
    assert (archived / "ci-job.log").read_text(encoding="utf-8") == job_log
    assert (archived / "build-info.txt").read_text(encoding="utf-8") == BUILD_INFO
    summary = (archived / "summary.md").read_text(encoding="utf-8")
    assert f"https://github.com/{REPO}/actions/runs/{RUN_ID}" in summary
    assert f"https://github.com/{REPO}/actions/jobs/{JOB_ID}" in summary
    assert "chao test result : false." in summary
    assert "436afa64beac" in summary
    assert "(待补)" in summary


def test_the_summary_keeps_the_line_that_says_why_the_account_is_short(
    archiver: Archiver,
) -> None:
    # the harness prints one of two account lines under a short count: a wedge, or a
    # producer that was still sending when the budget ended. The summary must carry
    # whichever it was - the wedge line made it in, the other one did not.
    account = (
        "2026-12-25T06:24:07,361Z [2026-12-25 06:24:07,361][main][ERROR]"
        "[com.ascentsream.tests.kop.ExactlyOnceMessaging:290]- producer incomplete: "
        "accounted 1524/2000 messages (sent 1524 + skipped 0) - last progress 3890 ms "
        "before the run stopped, under the 120000 ms wedge threshold; the 600 s run "
        "budget ended first\n"
    )
    job_log = (
        "2026-12-25T06:24:11,184Z [2026-12-25 06:24:11,184][main][INFO]"
        "[com.ascentsream.tests.kop.ExactlyOnceMessaging:57]- chao test result : false.\n"
        + account
        + "2026-12-25T06:24:13,140Z test_name: eo-chaos-mix\n"
    )

    result = archiver.run("bigloop-c1", job_log=job_log, bundle=None)

    assert result.returncode == 0, result.stderr
    summary = (archiver.archived_dirs()[0] / "summary.md").read_text(encoding="utf-8")
    assert "producer incomplete: accounted 1524/2000 messages" in summary


def test_the_summary_keeps_the_streams_line_that_says_why_the_account_is_short(
    archiver: Archiver,
) -> None:
    # the streams harness calls its producer the processor; the archiver knew only the
    # other two wordings, so the account of a wedged streams run never reached its summary
    job_log = (
        "2026-12-28T11:43:46,001Z [2026-12-28 11:43:45,982][main][ERROR]"
        "[com.ascentsream.tests.kop.ConsumeProcessProduceMessaging:360]- processor wedge: "
        "accounted 994/1000 messages\n"
        "2026-12-28T11:44:19,728Z [2026-12-28 11:44:19,727][main][INFO]- chao test result : false.\n"
        "2026-12-28T11:44:20,000Z test_name: eo-chaos-streams\n"
    )

    result = archiver.run("bigloop-c2", job_log=job_log, bundle=None)

    assert result.returncode == 0, result.stderr
    summary = (archiver.archived_dirs()[0] / "summary.md").read_text(encoding="utf-8")
    assert "processor wedge: accounted 994/1000 messages" in summary


def test_the_summary_keeps_the_line_that_names_a_failed_topic_reset(
    archiver: Archiver,
) -> None:
    # 2026-12-29: a run whose topic could not be reset ended as "test aborted by
    # unexpected error". Its summary showed a false and nothing of the reset; the line
    # now names the reset and says what the creates were answered.
    job_log = (
        "2026-12-28T16:15:49,879Z [2026-12-28 16:15:49,877][main][ERROR]"
        "[com.ascentsream.tests.kop.InterleavedProducersMessaging:65]- topic reset failed: "
        "failed to create topic interleave after 30 attempts, abort test: the creates "
        "were answered 29 x \"This topic already exists\", 1 x \"HTTP 502 Bad Gateway\"\n"
        "2026-12-28T16:15:49,890Z [2026-12-28 16:15:49,885][main][INFO]- chao test result : false.\n"
        "2026-12-28T16:15:53,023Z test_name: eo-chaos-interleave\n"
    )

    result = archiver.run("bigloop-c3", job_log=job_log, bundle=None)

    assert result.returncode == 0, result.stderr
    summary = (archiver.archived_dirs()[0] / "summary.md").read_text(encoding="utf-8")
    assert "topic reset failed: failed to create topic interleave after 30 attempts" in summary


def test_the_triage_is_run_from_the_archivers_own_directory(archiver: Archiver) -> None:
    result = archiver.run("bigloop-c1", bundle={"artifacts/build-info.txt": BUILD_INFO})

    assert result.returncode == 0, result.stderr
    archived = archiver.archived_dirs()[0]
    assert archiver.triaged() == [str(archived)]
    assert "findings of the stub" in (archived / "triage.md").read_text(
        encoding="utf-8"
    )
    summary = (archived / "summary.md").read_text(encoding="utf-8")
    # the summary carries the triage without its title line
    assert "findings of the stub" in summary
    assert "# triage title" not in summary


def test_a_bundle_that_already_carries_its_triage_is_not_triaged_again(
    archiver: Archiver,
) -> None:
    result = archiver.run(
        "bigloop-c1",
        bundle={
            "artifacts/build-info.txt": BUILD_INFO,
            "artifacts/triage.md": "# triage from CI\n",
        },
    )

    assert result.returncode == 0, result.stderr
    archived = archiver.archived_dirs()[0]
    assert archiver.triaged() == []
    assert (archived / "triage.md").read_text(encoding="utf-8") == "# triage from CI\n"


def test_a_job_that_did_not_fail_is_not_archived(archiver: Archiver) -> None:
    result = archiver.run("bigloop-c1", conclusion="success")

    assert result.returncode == 0, result.stderr
    assert "nothing to archive" in result.stdout
    assert list(archiver.archive.iterdir()) == []
    assert archiver.count("run download") == 0


def test_a_job_killed_by_its_timeout_is_archived(archiver: Archiver) -> None:
    result = archiver.run(
        "bigloop-c44",
        conclusion="cancelled",
        job_log="log line\n",
        bundle={"artifacts/build-info.txt": BUILD_INFO},
    )

    assert result.returncode == 0, result.stderr
    archived = archiver.archived_dirs()[0]
    assert archived.name.endswith("_bigloop-c44")
    assert "log line" in (archived / "ci-job.log").read_text(encoding="utf-8")
    assert (archived / "build-info.txt").read_text(encoding="utf-8") == BUILD_INFO


def test_another_attempts_bundle_is_never_passed_off_as_this_jobs(
    archiver: Archiver,
) -> None:
    # a rerun wipes the previous attempt's artifacts and gh run download always serves the
    # newest attempt's: archived late, a job would get another attempt's bundle under its name
    rerun(archiver.state)

    result = archiver.run(
        "bigloop-c1",
        job_log="log line\n",
        bundle={"artifacts/build-info.txt": BUILD_INFO},
    )

    assert result.returncode == 0, result.stderr
    assert archiver.count("run download") == 0
    archived = archiver.archived_dirs()[0]
    assert not (archived / "build-info.txt").exists()
    assert "the job ran in attempt 1, the run is on attempt 2" in (
        archived / "ci-job.log"
    ).read_text(encoding="utf-8")
    assert (archived / "summary.md").exists()


def test_the_bundle_is_found_by_the_test_the_job_log_names(archiver: Archiver) -> None:
    # the durability job is called eo-durability but ran the test eo-chaos-durability, and
    # its bundle is uploaded under the test's name
    result = archiver.run(
        "bigloop-c1",
        job_name="eo-durability",
        job_log="2026-12-23T07:17:35.002Z test_name: eo-chaos-durability\n",
        bundle={"artifacts/build-info.txt": BUILD_INFO},
    )

    assert result.returncode == 0, result.stderr
    assert "--name artifacts-eo-chaos-durability " in " ".join(archiver.calls()) + " "
    assert (archiver.archived_dirs()[0] / "build-info.txt").exists()


def test_the_bundle_is_named_after_the_matrix_entry_when_the_log_names_no_test(
    archiver: Archiver,
) -> None:
    result = archiver.run(
        "bigloop-c1", job_log="", bundle={"artifacts/build-info.txt": BUILD_INFO}
    )

    assert result.returncode == 0, result.stderr
    assert f"--name {POD_BUNDLE} " in " ".join(archiver.calls()) + " "
    assert (archiver.archived_dirs()[0] / "build-info.txt").exists()


def test_the_archive_is_kept_when_the_bundle_is_gone(archiver: Archiver) -> None:
    result = archiver.run("bigloop-c1", job_log="log line\n", missing=POD_BUNDLE)

    assert result.returncode == 0, result.stderr
    archived = archiver.archived_dirs()[0]
    assert "log line" in (archived / "ci-job.log").read_text(encoding="utf-8")
    assert f"(artifact '{POD_BUNDLE}' unavailable" in (
        archived / "ci-job.log"
    ).read_text(encoding="utf-8")
    assert (archived / "summary.md").exists()


def test_the_usage_names_the_arguments(archiver: Archiver) -> None:
    result = subprocess.run(
        archiver.command(),
        env={**os.environ, "PATH": f"{archiver.bin}{os.pathsep}{os.environ['PATH']}"},
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )

    assert result.returncode != 0
    assert "usage: archive-failure.sh <archive-dir> <run-id> <job-id>" in result.stderr
    assert archiver.calls() == []
