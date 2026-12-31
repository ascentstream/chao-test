"""The stub of ``gh`` that the tests of the sampling loop and of the failure archiver run
against. ``write_gh`` puts it into a directory the caller places first on PATH. Every call is
appended to ``calls.log`` in the state directory, the behaviour comes from ``GH_*``
environment variables, and a call the stub does not know exits with 99 - so a script that
starts relying on something untested fails its test instead of reaching GitHub.
"""

from __future__ import annotations

import json
import pathlib

RUN_ID = "111"
JOB_ID = "222"
REPO = "ascentstream/chao-test"

GH = r'''#!/usr/bin/env python3
"""Stub of the gh commands the sampling loop and the failure archiver use.

GH_STUB_DIR names the state directory (it must hold state.json with the run's attempt
number). Every call is logged to calls.log before it runs; "event <name>" lines mark what
happened inside a call.
"""
from __future__ import annotations

import json
import os
import pathlib
import shutil
import sys
import time

STATE = pathlib.Path(os.environ["GH_STUB_DIR"])
RUN = "111"
REPO = "ascentstream/chao-test"
JOB = "222"


def env(name: str, default: str = "") -> str:
    return os.environ.get(name, default)


def flag(argv: list[str], name: str) -> str:
    return argv[argv.index(name) + 1]


def log(text: str) -> None:
    with (STATE / "calls.log").open("a", encoding="utf-8") as handle:
        handle.write("%s %s\n" % (format(time.time(), ".3f"), text))


def read_state() -> dict:
    return json.loads((STATE / "state.json").read_text(encoding="utf-8"))


def write_state(state: dict) -> None:
    (STATE / "state.json").write_text(json.dumps(state), encoding="utf-8")


def failed_jobs() -> list[str]:
    return [job for job in env("GH_FAILED_JOBS").split(",") if job]


def per_attempt(name: str) -> dict[int, str]:
    """GH_ATTEMPT_CONCLUSIONS="2:failure,3:cancelled": a value per attempt number."""
    table = {}
    for item in env(name).split(","):
        if ":" in item:
            attempt, _, value = item.partition(":")
            table[int(attempt)] = value
    return table


def artifact_names() -> list[str]:
    names = ["chao-test-image"]
    names += ["metrics-%02d" % i for i in range(int(env("GH_METRICS_COUNT", "0")))]
    names += ["artifacts-%02d" % i for i in range(int(env("GH_BUNDLES_COUNT", "0")))]
    return names


def job_record() -> dict:
    return {
        "name": env("GH_JOB_NAME", "eo-cha (eo-chaos-pod, deploy/chaos.yaml, -DX=true)"),
        "conclusion": env("GH_JOB_CONCLUSION", "failure"),
        "completed_at": env("GH_JOB_COMPLETED", "2026-12-22T14:07:04Z"),
        "run_attempt": env("GH_JOB_RUN_ATTEMPT", "1"),
    }


def unhandled(argv: list[str]) -> int:
    sys.stderr.write("stub gh: UNHANDLED: gh %s\n" % " ".join(argv))
    return 99


def download(argv: list[str]) -> int:
    name = flag(argv, "--name")
    target = pathlib.Path(flag(argv, "--dir"))
    time.sleep(float(env("GH_DOWNLOAD_SECONDS", "1")))
    if name in env("GH_MISSING_ARTIFACTS").split(","):
        sys.stderr.write("stub gh: artifact not found: %s\n" % name)
        return 1
    failed_once = STATE / ("timed-out-" + name)
    if name == env("GH_FAIL_FIRST") and not failed_once.exists():
        failed_once.touch()
        log("event download-failed " + name)
        sys.stderr.write("stub gh: read tcp: operation timed out\n")
        return 1
    target.mkdir(parents=True, exist_ok=True)
    source = env("GH_ZIP_SOURCE")
    if source:
        shutil.copy(source, str(target / (name + ".zip")))
    else:
        (target / (name + ".zip")).touch()
    log("event download-end " + name)
    return 0


def view(argv: list[str]) -> int:
    fields = flag(argv, "--json")
    query = flag(argv, "--jq") if "--jq" in argv else ""
    state = read_state()
    conclusion = per_attempt("GH_ATTEMPT_CONCLUSIONS").get(int(state["attempt"]), env("GH_CONCLUSION", "success"))
    if fields == "status,conclusion":
        # the run "runs" for this long before reporting itself completed
        time.sleep(float(env("GH_RUNNING_SECONDS", "0")))
        used = int(state.get("status_failures", 0))
        if used < int(env("GH_STATUS_FAILURES", "0")):
            # the way a network hiccup makes gh fail: no output, non-zero exit
            state["status_failures"] = used + 1
            write_state(state)
            log("event status-failed")
            sys.stderr.write("stub gh: network error\n")
            return 1
    if "running_answers" not in state:
        state["running_answers"] = int(env("GH_RUNNING_ANSWERS", "0"))
        write_state(state)
    running = int(state["running_answers"])
    if running > 0 and fields == "status,conclusion":
        # the run is in progress (GH_RUNNING_ANSWERS answers in a row from the first query)
        state["running_answers"] = running - 1
        write_state(state)
        log("event status-running")
        sys.stdout.write("in_progress/-\n")
        return 0
    if running > 0 and fields == "conclusion":
        # what GitHub answers for a run that is still going
        sys.stdout.write("null\n")
        return 0
    stale = int(state.get("stale_statuses", 0))
    if stale > 0 and fields in ("status,conclusion", "conclusion"):
        # the answer GitHub gave right after a rerun on 2026-12-30: the attempt before,
        # completed and green (GH_STALE_STATUSES answers per rerun)
        state["stale_statuses"] = stale - 1
        write_state(state)
        log("event status-stale " + fields)
        sys.stdout.write(("completed/" if fields == "status,conclusion" else "") + "success\n")
        return 0
    answers = {
        ("attempt", ".attempt"): str(state["attempt"]),
        ("conclusion", ".conclusion"): conclusion,
        ("status,conclusion", '.status+"/"+(.conclusion//"-")'): "completed/" + conclusion,
        (
            "jobs",
            '[.jobs[] | select(.conclusion=="failure" or .conclusion=="cancelled") '
            "| .databaseId] | join(\",\")",
        ): ",".join(failed_jobs()),
    }
    if (fields, query) not in answers:
        return unhandled(argv)
    sys.stdout.write(answers[(fields, query)] + "\n")
    return 0


def api(argv: list[str]) -> int:
    path = argv[1]
    query = flag(argv, "--jq") if "--jq" in argv else ""
    if path == "repos/%s/actions/runs/%s/artifacts" % (REPO, RUN):
        if query != ".artifacts[].name":
            return unhandled(argv)
        out = "".join(name + "\n" for name in artifact_names())
    elif path == "repos/%s/actions/jobs/%s/logs" % (REPO, JOB):
        out = env("GH_JOB_LOG")
        if out and not out.endswith("\n"):
            out += "\n"
    elif path == "repos/%s/actions/jobs/%s" % (REPO, JOB):
        record = job_record()
        if query not in (".name", ".conclusion", ".completed_at", ".run_attempt"):
            return unhandled(argv)
        out = record[query[1:]] + "\n"
    elif path.startswith("repos/%s/actions/runs/%s/attempts/" % (REPO, RUN)):
        # how long that attempt ran, in seconds (GH_ATTEMPT_SECONDS="2:1200"); unknown otherwise
        if query != "(.updated_at|fromdateiso8601) - (.run_started_at|fromdateiso8601)":
            return unhandled(argv)
        seconds = per_attempt("GH_ATTEMPT_SECONDS").get(int(path.rsplit("/", 1)[1]))
        if seconds is None:
            sys.stderr.write("stub gh: HTTP 404: attempt not found\n")
            return 1
        sys.stdout.write(seconds + "\n")
        return 0
    else:
        return unhandled(argv)
    sys.stdout.write(out)
    return 0


def main(argv: list[str]) -> int:
    log("gh " + " ".join(argv))
    if argv[:2] == ["run", "list"]:
        sys.stdout.write(RUN + "\n")
    elif argv[:2] == ["run", "view"]:
        return view(argv)
    elif argv[:2] == ["run", "rerun"]:
        state = read_state()
        state["attempt"] += 1
        state["stale_statuses"] = int(env("GH_STALE_STATUSES", "0"))
        write_state(state)
        log("event rerun-accepted %d" % state["attempt"])
        if env("GH_RERUN_REFUSED"):
            # what the 50-attempt cap looks like: refused at once, the attempt stays
            state["attempt"] -= 1
            write_state(state)
            log("event rerun-refused")
            sys.stderr.write("stub gh: HTTP 409: max number of attempts reached\n")
            return 1
        hang = float(env("GH_RERUN_HANG", "0"))
        if hang:
            # the request is accepted, but its answer does not come back for a long time
            # (2026-12-30, 17:57Z on: over an hour each)
            time.sleep(hang)
            sys.stderr.write("stub gh: read tcp: operation timed out\n")
            return 1
    elif argv[:2] == ["run", "download"]:
        return download(argv)
    elif argv[0] == "api":
        return api(argv)
    else:
        return unhandled(argv)
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
'''


def write_gh(bin_dir: pathlib.Path) -> None:
    """Put the stub into ``bin_dir``; the caller puts that directory first on PATH."""
    stub = bin_dir / "gh"
    stub.write_text(GH, encoding="utf-8")
    stub.chmod(0o755)


def events(state_dir: pathlib.Path) -> list[tuple[float, str]]:
    """What the stub was asked and what happened inside, oldest first: (when, what)."""
    path = state_dir / "calls.log"
    if not path.exists():
        return []
    history: list[tuple[float, str]] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        stamp, _, text = line.partition(" ")
        history.append((float(stamp), text))
    return history


def calls(state_dir: pathlib.Path) -> list[str]:
    """What the stub was asked and what happened inside, oldest first, without timestamps."""
    return [text for _, text in events(state_dir)]


def start_new_state(state_dir: pathlib.Path) -> None:
    """A run that is on its first attempt, finished and not yet rerun."""
    state_dir.mkdir(parents=True)
    (state_dir / "state.json").write_text('{"attempt": 1}', encoding="utf-8")


def rerun(state_dir: pathlib.Path) -> None:
    """The run moves on to its next attempt, which wipes the previous attempt's artifacts."""
    path = state_dir / "state.json"
    state = json.loads(path.read_text(encoding="utf-8"))
    state["attempt"] += 1
    path.write_text(json.dumps(state), encoding="utf-8")
