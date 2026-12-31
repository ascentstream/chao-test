"""Tests for scripts/metrics_table.py: the per-scenario table many cycles of metrics leave."""

import zipfile
from pathlib import Path

import pytest

import metrics_table


def record(start: str, **fields) -> dict:
    return {
        "iteration": 1,
        "verdict": True,
        "start": start,
        "duration_s": 100.0,
        "send_failures": 0,
        "send_wait_timeouts": 0,
        "expired_events": 0,
        "aborts_est": 0,
        "producer_recreates": 0,
        "commit_skips": 0,
        "lost": 0,
        "max_resumed_stall_ms": None,
        "after_chaos_s": None,
        **fields,
    }


@pytest.mark.unit
def test_percentiles_take_the_nearest_rank() -> None:
    values = list(range(1, 11))
    assert metrics_table.percentile(values, 50) == 5
    assert metrics_table.percentile(values, 90) == 9
    assert metrics_table.percentile(values, 100) == 10
    assert metrics_table.percentile([], 50) is None
    assert (
        metrics_table.percentile([None, 7, None], 50) == 7
    ), "missing values are left out"


@pytest.mark.unit
def test_records_are_summed_up_per_test() -> None:
    rows = metrics_table.summarize(
        [
            record(
                "2026-12-22T06:00:00Z",
                source="eo-loss",
                send_failures=2,
                max_resumed_stall_ms=1000,
            ),
            record(
                "2026-12-22T06:10:00Z",
                source="eo-loss",
                verdict=False,
                send_failures=1,
                lost=3,
                max_resumed_stall_ms=9000,
            ),
            record("2026-12-22T06:20:00Z", source="eo-loss", max_resumed_stall_ms=None),
            record("2026-12-22T06:30:00Z", source="eo-mix", verdict=None),
        ]
    )

    assert [row["test"] for row in rows] == ["eo-loss", "eo-mix"]
    loss = rows[0]
    assert (loss["iterations"], loss["red"], loss["unknown"]) == (3, 1, 0)
    assert (loss["send_failures"], loss["lost"], loss["stall_max"]) == (3, 3, 9000)
    # the nearest rank of two stalls is the lower one; the third has none and is left out
    assert loss["stall_p50"] == 1000
    mix = rows[1]
    assert (mix["iterations"], mix["red"], mix["unknown"]) == (1, 0, 1)


@pytest.mark.unit
def test_iterations_that_were_not_applicable_are_counted_on_their_own() -> None:
    # 2026-12-31: on a platform that does not commit offsets inside a transaction the streams
    # lane ends at its first record with "not applicable": no sample, and no failure either
    rows = metrics_table.summarize(
        [
            record("2026-12-31T02:43:00Z", source="eo-chaos-streams"),
            record(
                "2026-12-31T03:05:00Z",
                source="eo-chaos-streams",
                verdict="not-applicable",
                duration_s=20.0,
                send_failures=5,
            ),
            record(
                "2026-12-31T03:30:00Z",
                source="eo-chaos-streams",
                verdict="not-applicable",
                duration_s=20.0,
            ),
        ]
    )

    [streams] = rows
    assert (streams["iterations"], streams["red"], streams["unknown"]) == (1, 0, 0)
    assert streams["not_applicable"] == 2
    assert (streams["send_failures"], streams["duration_p50"]) == (
        0,
        100.0,
    ), "a lane that tested nothing is no sample"


@pytest.mark.unit
def test_the_time_window_is_applied_on_the_iteration_start() -> None:
    records = [
        {"source": "t", "start": "2026-12-22T06:00:00Z"},
        {"source": "t", "start": "2026-12-22T07:00:00Z"},
        {"source": "t", "start": "2026-12-22T08:00:00Z"},
        {"source": "t", "start": None},
    ]

    inside = metrics_table.within(
        records, since="2026-12-22T06:30:00Z", until="2026-12-22T08:00:00Z"
    )

    assert [r["start"] for r in inside] == ["2026-12-22T07:00:00Z"]
    assert metrics_table.within(records, since=None, until=None) == records


def write_zip(path: Path, name: str, builds: str, records: list) -> None:
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr("artifacts/build-info.txt", builds)
        for number, item in enumerate(records, start=1):
            import json

            archive.writestr(f"artifacts/metrics/iter-{number}.json", json.dumps(item))


@pytest.mark.integration
def test_metric_archives_are_read_and_named_after_the_archive(tmp_path) -> None:
    write_zip(
        tmp_path / "metrics-eo-mix.zip",
        "eo-mix",
        "test_name: eo-mix\n",
        [record("2026-12-22T06:00:00Z"), record("2026-12-22T06:05:00Z")],
    )
    write_zip(
        tmp_path / "metrics-eo-pod.zip",
        "eo-pod",
        "test_name: eo-pod\n",
        [record("2026-12-22T06:00:00Z")],
    )

    records = metrics_table.read_records(
        [tmp_path / "metrics-eo-mix.zip", tmp_path / "metrics-eo-pod.zip"]
    )

    assert sorted(r["source"] for r in records) == ["eo-mix", "eo-mix", "eo-pod"]
    assert all(r["iteration"] for r in records)


@pytest.mark.integration
def test_unpacked_directories_are_read_too(tmp_path) -> None:
    (tmp_path / "cycle-3" / "artifacts" / "metrics").mkdir(parents=True)
    (tmp_path / "cycle-3" / "artifacts" / "metrics" / "iter-1.json").write_text(
        '{"iteration": 1, "verdict": true, "start": "2026-12-22T06:00:00Z"}',
        encoding="utf-8",
    )
    (tmp_path / "cycle-3" / "artifacts" / "build-info.txt").write_text(
        "test_name: eo-x\n", encoding="utf-8"
    )

    [only] = metrics_table.read_records([tmp_path / "cycle-3"])

    assert only["source"] == "eo-x"


@pytest.mark.integration
def test_the_table_has_a_header_and_one_row_per_test(tmp_path) -> None:
    write_zip(
        tmp_path / "metrics-eo-mix.zip",
        "eo-mix",
        "test_name: eo-mix\n",
        [record("2026-12-22T06:00:00Z")],
    )

    assert metrics_table.main([str(tmp_path / "metrics-eo-mix.zip")]) == 0

    lines = metrics_table.table(
        metrics_table.summarize(
            metrics_table.read_records([tmp_path / "metrics-eo-mix.zip"])
        )
    ).splitlines()
    assert len(lines) == 2
    assert lines[0].split("\t")[:3] == ["test", "iterations", "red"]
    assert lines[1].split("\t")[:3] == ["eo-mix", "1", "0"]


@pytest.mark.integration
def test_no_input_gives_a_header_only_table(capsys, tmp_path) -> None:
    assert metrics_table.main([str(tmp_path)]) == 0

    out = capsys.readouterr().out.splitlines()
    assert len(out) == 1 and out[0].startswith("test\t")
