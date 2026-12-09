"""ALG-006: session extract must keep SpO2, core temperature, and step snapshots."""
from __future__ import annotations

import importlib.util
from pathlib import Path

import pytest

_FIXTURE = importlib.util.spec_from_file_location(
    "alg006_p1e_fixture",
    Path(__file__).with_name("test_p1e_offline.py"),
)
p1e = importlib.util.module_from_spec(_FIXTURE)
assert _FIXTURE.loader is not None
_FIXTURE.loader.exec_module(p1e)

SPO2_HEADER = ["metric", "ts_utc", "ts_local", "spo2_pct", "value2", "quality", "in_session"]
CORE_HEADER = ["metric", "ts_utc", "ts_local", "estimated_core_temp_c", "value2", "quality", "in_session"]
SNAPSHOT_HEADER = ["ts_utc", "ts_local", "cumulative_steps", "cumulative", "source", "extra_json", "in_session"]
STREAMS = {
    "spo2.csv": SPO2_HEADER,
    "core_temp.csv": CORE_HEADER,
    "step_counter_snapshots.csv": SNAPSHOT_HEADER,
}
SLEEP = Path("sleep") / "2026-11-10" / "20261110_SLEEP_001" / "own_ring"
EXERCISE = Path("exercise") / "segments" / "20261111_EXERCISE_002" / "own_ring"


def _streams(spo2: str, core: str, steps: str) -> dict[str, list[list[str]]]:
    return {
        "spo2.csv": [SPO2_HEADER, [["SPO2_PCT", "2026-11-10T16:10:00.000Z", "", spo2, "", "90", "true"]]],
        "core_temp.csv": [CORE_HEADER, [["CORE_TEMP", "2026-11-10T16:10:00.000Z", "", core, "", "", "true"]]],
        "step_counter_snapshots.csv": [
            SNAPSHOT_HEADER,
            [["2026-11-10T16:10:00.000Z", "", steps, "true", "current_steps_snapshot", "{}", "true"]],
        ],
    }


def test_sleep_and_exercise_keep_spo2_core_temp_and_step_snapshots(tmp_path: Path) -> None:
    extra: dict[str, bytes] = {}
    for prefix, spo2, core, steps in (
        ("sessions/20261110_SLEEP_001", "97", "36.7", "1200"),
        ("sessions/20261111_EXERCISE_002", "96", "36.6", "800"),
    ):
        for name, (header, rows) in _streams(spo2, core, steps).items():
            extra[f"{prefix}/own_ring/{name}"] = p1e._csv(header, rows)
    package = p1e._write_rce(tmp_path / "with-streams.rce", p1e.build_zip(extra_files=extra))
    out = tmp_path / "extract"
    assert p1e._extract(package, out, p1e._key_file(tmp_path)) == 0
    sleep = p1e._rows(out / SLEEP / "spo2.csv")
    exercise = p1e._rows(out / EXERCISE / "spo2.csv")
    assert sleep[0]["spo2_pct"] == "97"
    assert exercise[0]["spo2_pct"] == "96"
    assert p1e._rows(out / SLEEP / "core_temp.csv")[0]["estimated_core_temp_c"] == "36.7"
    assert p1e._rows(out / EXERCISE / "core_temp.csv")[0]["estimated_core_temp_c"] == "36.6"
    assert p1e._rows(out / SLEEP / "step_counter_snapshots.csv")[0]["cumulative_steps"] == "1200"
    assert p1e._rows(out / EXERCISE / "step_counter_snapshots.csv")[0]["cumulative_steps"] == "800"
    assert p1e._rows(out / SLEEP.parent / "own_ring" / "hr.csv")[0]["hr_bpm"] == "61"


def test_old_package_without_new_tables_writes_headers_only(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    package = p1e._write_rce(tmp_path / "old.rce", p1e.build_zip())
    out = tmp_path / "extract"
    assert p1e._extract(package, out, p1e._key_file(tmp_path)) == 0
    err = capsys.readouterr().err
    assert "包损坏" not in err
    for folder, arc in (
        (out / SLEEP, "sessions/20261110_SLEEP_001"),
        (out / EXERCISE, "sessions/20261111_EXERCISE_002"),
    ):
        for name, header in STREAMS.items():
            got_header, rows = p1e.read_csv((folder / name).read_bytes())
            assert rows == []
            assert got_header == header
            assert f"警告：缺少数据流 {arc}/own_ring/{name}，只写表头" in err
    assert p1e._rows(out / SLEEP / "hr.csv")[0]["hr_bpm"] == "61"
