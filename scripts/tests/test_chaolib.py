"""Tests for the log line clocks in scripts/chaolib.py."""

from datetime import datetime, timezone

import pytest

from chaolib import (
    broker_time_ms,
    harness_time_ms,
    iteration_logs,
    parse_kv,
    rfc3339_ms,
)


@pytest.mark.unit
def test_a_harness_line_states_utc() -> None:
    assert harness_time_ms("[2026-12-22 06:38:47,500][main][INFO][x.Y:1]- message") == (
        iso_utc_ms("2026-12-22T06:38:47Z") + 500
    )


@pytest.mark.unit
def test_a_harness_line_read_from_the_job_log_keeps_its_time() -> None:
    prefixed = "2026-12-22T06:38:47.502103456Z [2026-12-22 06:38:47,500][main][INFO][x.Y:1]- message"
    assert harness_time_ms(prefixed) == iso_utc_ms("2026-12-22T06:38:47Z") + 500


@pytest.mark.unit
def test_a_broker_line_honours_its_own_offset() -> None:
    # 00:07:06 at +0800 is 16:07:06 UTC of the day before
    assert broker_time_ms("2026-12-22T00:07:06,635+0800 [t] DEBUG x.Y - message") == (
        iso_utc_ms("2026-12-21T16:07:06Z") + 635
    )


@pytest.mark.unit
def test_a_broker_line_read_from_kubelet_stdout_keeps_the_brokers_clock() -> None:
    # archives before the file logs were collected only have `kubectl logs` output: a UTC
    # kubelet timestamp in front of the broker's own +0800 line
    prefixed = "2026-12-21T16:07:06.636123456Z 2026-12-22T00:07:06,635+0800 [t] DEBUG x.Y - message"
    assert broker_time_ms(prefixed) == iso_utc_ms("2026-12-21T16:07:06Z") + 635


@pytest.mark.unit
def test_lines_without_a_clock_have_no_time() -> None:
    assert harness_time_ms("\tat org.example.Foo.bar(Foo.java:45)") is None
    assert broker_time_ms("java.lang.IllegalStateException: no clock here") is None
    assert broker_time_ms("2026-13-40T99:00:00,000+0800 impossible") is None


@pytest.mark.unit
def test_key_value_lines_are_parsed_and_noise_is_skipped() -> None:
    assert parse_kv("a=1\n\nno equals sign\nb = two words \n") == {
        "a": "1",
        "b": "two words",
    }


def iso_utc_ms(stamp: str) -> int:
    moment = datetime.strptime(stamp, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)
    return int(moment.timestamp()) * 1000


@pytest.mark.unit
def test_rfc3339_is_read_to_the_millisecond() -> None:
    # the form the Kubernetes API states times in: nanoseconds and a 'Z'
    assert rfc3339_ms("2026-12-22T06:37:11.500123456Z") == (
        iso_utc_ms("2026-12-22T06:37:11Z") + 500
    )
    assert rfc3339_ms("2026-12-22T14:37:11+08:00") == iso_utc_ms("2026-12-22T06:37:11Z")
    assert rfc3339_ms("2026-12-22T06:37:11Z") == iso_utc_ms("2026-12-22T06:37:11Z")
    assert rfc3339_ms("") is None
    assert rfc3339_ms("not a time") is None


@pytest.mark.integration
def test_iteration_logs_are_exactly_iter_n_log(tmp_path) -> None:
    # the watcher of the first failure writes iter-N.first-failure.log into the same directory
    for name in (
        "iter-10.log",
        "iter-2.log",
        "iter-1.log",
        "iter-1.first-failure.log",
        "iter-1.timing",
    ):
        (tmp_path / name).write_text("", encoding="utf-8")

    assert [path.name for path in iteration_logs(tmp_path)] == [
        "iter-1.log",
        "iter-2.log",
        "iter-10.log",
    ]
    assert iteration_logs(tmp_path / "missing") == []


@pytest.mark.integration
def test_iteration_logs_are_found_in_phase_subdirectories(tmp_path) -> None:
    # scripts/run-baseline.sh numbers its phases 1-3 and 4-6 in two directories
    (tmp_path / "eo").mkdir()
    (tmp_path / "alo").mkdir()
    for name in (
        "eo/iter-1.log",
        "eo/iter-1.first-failure.log",
        "alo/iter-4.log",
        "alo/iter-6.log",
        "other.txt",
    ):
        (tmp_path / name).write_text("", encoding="utf-8")

    assert [p.name for p in iteration_logs(tmp_path)] == [
        "iter-1.log",
        "iter-4.log",
        "iter-6.log",
    ]
