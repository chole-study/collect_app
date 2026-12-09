"""Synthetic nightly feature bridge. No real exports, keys, or participant identifiers."""
from __future__ import annotations

import csv
import importlib.util
import json
import statistics
import subprocess
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools" / "device_acceptance" / "build_ring_nightly_features.py"
AUDIT = ROOT / "tools" / "device_acceptance" / "audit_menstrual_causality.py"

SKIN_HEADER = ["metric", "ts_utc", "ts_local", "temp_c", "value2", "quality", "in_session"]
HR_HEADER = ["metric", "ts_utc", "ts_local", "hr_bpm", "value2", "quality", "in_session"]
IBI_HEADER = ["metric", "ts_utc", "ts_local", "ibi_ms", "amplitude", "quality", "in_session"]
SESSION_HEADER = [
    "session_id", "kind", "session_dir", "start_utc", "end_utc", "status", "start_local",
    "subject_id", "activity_type_id", "name_zh",
]
CONTRACT = {
    "night_date", "skin_temp_c", "skin_temp_p10_c", "skin_temp_p90_c", "skin_temp_iqr_c",
    "outlier_count", "stable_window_min", "skin_coverage_h", "skin_quality", "rhr_bpm",
    "p10_hr_bpm", "hr_coverage", "hrv_rmssd_ms", "hrv_sdnn_ms", "hrv_nn_count",
    "valid_nn_ratio", "wear_quality_code", "eligible_night", "session_count", "quality_reasons",
}


def _load(path: Path, name: str):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(module)
    return module


FEATURES = _load(SCRIPT, "build_ring_nightly_features")
AUDIT_MOD = _load(AUDIT, "audit_menstrual_causality")


def _stamp(moment: datetime) -> str:
    return moment.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _write(path: Path, header: list[str], rows: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=header, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)


def _session(sid: str, kind: str, directory: str, start: datetime, end: datetime, local: str) -> dict:
    return {
        "session_id": sid,
        "kind": kind,
        "session_dir": directory,
        "start_utc": _stamp(start),
        "end_utc": _stamp(end),
        "status": "closed",
        "start_local": local,
        "subject_id": "SUBJ_SYN",
        "activity_type_id": "",
        "name_zh": "",
    }


def _skin_rows(start: datetime, end: datetime, temp: float, step_s: int = 60, extras: list[tuple[int, float]] | None = None) -> list[dict]:
    rows = []
    span = int((end - start).total_seconds())
    for offset in range(0, span + 1, step_s):
        rows.append(
            {
                "metric": "SKIN_TEMP",
                "ts_utc": _stamp(start + timedelta(seconds=offset)),
                "ts_local": "",
                "temp_c": f"{temp:.2f}",
                "value2": "",
                "quality": "1",
                "in_session": "true",
            }
        )
    for offset, value in extras or []:
        rows.append(
            {
                "metric": "SKIN_TEMP",
                "ts_utc": _stamp(start + timedelta(seconds=offset)),
                "ts_local": "",
                "temp_c": f"{value:.2f}",
                "value2": "",
                "quality": "1",
                "in_session": "true",
            }
        )
    return rows


def _hr_rows(start: datetime, seconds: int, bpm: float) -> list[dict]:
    return [
        {
            "metric": "HR_1HZ",
            "ts_utc": _stamp(start + timedelta(seconds=offset)),
            "ts_local": "",
            "hr_bpm": f"{bpm:.1f}",
            "value2": "",
            "quality": "1",
            "in_session": "true",
        }
        for offset in range(seconds)
    ]


def _ibi_rows(start: datetime, values: list[int]) -> list[dict]:
    return [
        {
            "metric": "IBI",
            "ts_utc": _stamp(start + timedelta(seconds=offset)),
            "ts_local": "",
            "ibi_ms": str(value),
            "amplitude": "1",
            "quality": "1",
            "in_session": "true",
        }
        for offset, value in enumerate(values)
    ]


def _write_channels(root: Path, directory: str, skin: list[dict], hr: list[dict], ibi: list[dict]) -> None:
    base = root / directory / "own_ring"
    _write(base / "skin_temp.csv", SKIN_HEADER, skin)
    _write(base / "hr_1hz.csv", HR_HEADER, hr)
    _write(base / "ibi.csv", IBI_HEADER, ibi)


def _qualified_night(root: Path, sid: str, start: datetime, local: str, temp: float = 36.4, bpm: float = 60.0, hours: float = 4.0, nn: int = 40) -> dict:
    end = start + timedelta(hours=hours)
    directory = f"sleep/{local[:10]}/{sid}"
    seconds = int(hours * 3600)
    _write_channels(
        root,
        directory,
        _skin_rows(start, end, temp),
        _hr_rows(start, seconds, bpm),
        _ibi_rows(start, [1000] * nn),
    )
    return _session(sid, "SLEEP", directory, start, end, local)


def test_qualified_sleep_night_is_pass(tmp_path: Path) -> None:
    start = datetime(2026, 11, 17, 16, 0, tzinfo=timezone.utc)
    row = _qualified_night(tmp_path, "sleep-ok", start, "2026-11-18 00:00:00")
    skin_path = tmp_path / row["session_dir"] / "own_ring" / "skin_temp.csv"
    with skin_path.open(newline="", encoding="utf-8") as handle:
        existing = list(csv.DictReader(handle))
    existing.append(
        {
            "metric": "SKIN_TEMP",
            "ts_utc": _stamp(start + timedelta(minutes=30)),
            "ts_local": "",
            "temp_c": "10.00",
            "value2": "",
            "quality": "0",
            "in_session": "false",
        }
    )
    _write(skin_path, SKIN_HEADER, existing)
    _write(tmp_path / "sessions.csv", SESSION_HEADER, [row])
    nights = FEATURES.build_nightly_features(tmp_path)
    assert len(nights) == 1
    night = nights[0]
    assert night["night_date"] == "2026-11-18"
    assert night["session_count"] == 1
    assert night["eligible_night"] is True
    assert night["wear_quality_code"] == "PASS"
    assert night["skin_quality"] == "PASS"
    assert night["skin_temp_c"] == pytest.approx(36.4)
    assert night["skin_temp_p10_c"] == pytest.approx(36.4)
    assert night["skin_temp_p90_c"] == pytest.approx(36.4)
    assert night["skin_temp_iqr_c"] == pytest.approx(0.0)
    assert night["outlier_count"] == 0
    assert night["skin_coverage_h"] == pytest.approx(4.0)
    assert night["stable_window_min"] == pytest.approx(240.0)
    assert night["rhr_bpm"] == pytest.approx(60.0)
    assert night["p10_hr_bpm"] == pytest.approx(60.0)
    assert night["hr_coverage"] == pytest.approx(1.0)
    assert night["hrv_nn_count"] == 40
    assert night["hrv_rmssd_ms"] == pytest.approx(0.0)
    assert night["hrv_sdnn_ms"] == pytest.approx(0.0)
    assert night["valid_nn_ratio"] == pytest.approx(1.0)
    assert night["quality_reasons"] == ""


def test_exercise_and_daytime_do_not_enter_the_night(tmp_path: Path) -> None:
    sleep_start = datetime(2026, 11, 18, 0, 0, tzinfo=timezone.utc)
    exercise_start = datetime(2026, 11, 19, 0, 0, tzinfo=timezone.utc)
    daytime_start = datetime(2026, 11, 20, 0, 0, tzinfo=timezone.utc)
    sessions = [
        _session("sleep-1", "SLEEP", "sleep/sleep-1", sleep_start, sleep_start + timedelta(hours=4), "2026-11-18 00:00:00"),
        _session("ex-1", "EXERCISE", "exercise/ex-1", exercise_start, exercise_start + timedelta(hours=1), "2026-11-19 00:00:00"),
        _session("day-1", "DAYTIME", "day/day-1", daytime_start, daytime_start + timedelta(hours=1), "2026-11-20 00:00:00"),
    ]
    _write(tmp_path / "sessions.csv", SESSION_HEADER, sessions)
    skin = (
        _skin_rows(sleep_start, sleep_start + timedelta(hours=4), 36.5, step_s=300)
        + _skin_rows(exercise_start, exercise_start + timedelta(hours=1), 18.0, step_s=300)
        + _skin_rows(daytime_start, daytime_start + timedelta(hours=1), 41.0, step_s=300)
    )
    hr = _hr_rows(sleep_start, 20, 55.0) + _hr_rows(exercise_start, 20, 180.0) + _hr_rows(daytime_start, 20, 130.0)
    _write(tmp_path / "own_ring" / "skin_temp.csv", SKIN_HEADER, skin)
    _write(tmp_path / "own_ring" / "hr_1hz.csv", HR_HEADER, hr)
    _write(tmp_path / "own_ring" / "ibi.csv", IBI_HEADER, _ibi_rows(sleep_start, [1000] * 5))
    nights = FEATURES.build_nightly_features(tmp_path)
    assert [night["night_date"] for night in nights] == ["2026-11-18"]
    assert nights[0]["skin_temp_c"] == pytest.approx(36.5)
    assert nights[0]["outlier_count"] == 0
    assert nights[0]["rhr_bpm"] == pytest.approx(55.0)
    assert nights[0]["session_count"] == 1


def test_out_of_range_skin_is_counted_and_excluded_from_median(tmp_path: Path) -> None:
    start = datetime(2026, 11, 18, 0, 0, tzinfo=timezone.utc)
    row = _qualified_night(tmp_path, "sleep-glitch", start, "2026-11-18 00:00:00", temp=36.2)
    skin_path = tmp_path / row["session_dir"] / "own_ring" / "skin_temp.csv"
    with skin_path.open(newline="", encoding="utf-8") as handle:
        existing = list(csv.DictReader(handle))
    existing.extend(
        [
            {
                "metric": "SKIN_TEMP",
                "ts_utc": _stamp(start + timedelta(seconds=offset)),
                "ts_local": "",
                "temp_c": f"{value:.2f}",
                "value2": "",
                "quality": "1",
                "in_session": "true",
            }
            for offset, value in ((120, 18.0), (180, 18.0), (240, 50.0), (300, 18.0), (360, 50.0))
        ]
    )
    _write(skin_path, SKIN_HEADER, existing)
    _write(tmp_path / "sessions.csv", SESSION_HEADER, [row])
    night = FEATURES.build_nightly_features(tmp_path)[0]
    assert night["outlier_count"] == 5
    assert night["skin_temp_c"] == pytest.approx(36.2)
    assert night["skin_temp_p10_c"] == pytest.approx(36.2)
    assert night["skin_temp_p90_c"] == pytest.approx(36.2)
    assert night["skin_temp_iqr_c"] == pytest.approx(0.0)
    assert night["skin_quality"] == "WARN"
    assert night["wear_quality_code"] == "WARN"
    assert night["eligible_night"] is True


def test_short_span_and_low_nn_are_ineligible_with_reasons(tmp_path: Path) -> None:
    short_root = tmp_path / "short"
    start = datetime(2026, 11, 18, 0, 0, tzinfo=timezone.utc)
    short = _qualified_night(short_root, "sleep-short", start, "2026-11-18 00:00:00", hours=2.0)
    _write(short_root / "sessions.csv", SESSION_HEADER, [short])
    short_night = FEATURES.build_nightly_features(short_root)[0]
    assert short_night["eligible_night"] is False
    assert short_night["wear_quality_code"] == "WARN"
    assert "SKIN_SPAN_BELOW_4H" in short_night["quality_reasons"].split(";")
    assert short_night["hr_coverage"] == pytest.approx(1.0)
    assert short_night["hrv_nn_count"] == 40

    low_root = tmp_path / "low-nn"
    low = _qualified_night(low_root, "sleep-nn", start, "2026-11-18 00:00:00", nn=12)
    _write(low_root / "sessions.csv", SESSION_HEADER, [low])
    low_night = FEATURES.build_nightly_features(low_root)[0]
    assert low_night["eligible_night"] is False
    assert low_night["wear_quality_code"] == "WARN"
    assert "HRV_NN_BELOW_30" in low_night["quality_reasons"].split(";")
    assert low_night["hrv_nn_count"] == 12
    assert low_night["skin_coverage_h"] == pytest.approx(4.0)


def test_same_night_sessions_merge_independent_of_input_order(tmp_path: Path) -> None:
    def build(order: list[str]) -> dict:
        root = tmp_path / "-".join(order)
        short_start = datetime(2026, 11, 18, 0, 0, tzinfo=timezone.utc)
        long_start = datetime(2026, 11, 18, 1, 0, tzinfo=timezone.utc)
        short = _session("sleep-short", "SLEEP", "sleep/short", short_start, short_start + timedelta(minutes=30), "2026-11-18 00:00:00")
        long = _session("sleep-long", "SLEEP", "sleep/long", long_start, long_start + timedelta(hours=4), "2026-11-18 01:00:00")
        by_id = {"sleep-short": short, "sleep-long": long}
        _write_channels(
            root,
            short["session_dir"],
            _skin_rows(short_start, short_start + timedelta(minutes=30), 30.0),
            _hr_rows(short_start, 10, 70.0),
            _ibi_rows(short_start, [800] * 5),
        )
        _write_channels(
            root,
            long["session_dir"],
            _skin_rows(long_start, long_start + timedelta(hours=4), 36.6),
            _hr_rows(long_start, 10, 52.0),
            _ibi_rows(long_start, [1000] * 5),
        )
        _write(root / "sessions.csv", SESSION_HEADER, [by_id[sid] for sid in order])
        nights = FEATURES.build_nightly_features(root)
        assert len(nights) == 1
        return nights[0]

    forward = build(["sleep-short", "sleep-long"])
    reverse = build(["sleep-long", "sleep-short"])
    assert forward == reverse
    assert forward["session_count"] == 2
    assert forward["session_ids"] == "sleep-short|sleep-long"
    assert forward["primary_session_id"] == "sleep-long"
    assert forward["skin_temp_c"] == pytest.approx(36.6)
    assert forward["skin_coverage_h"] == pytest.approx(4.5)
    assert forward["night_date"] == "2026-11-18"


def test_missing_and_empty_channels_degrade_without_raising(tmp_path: Path) -> None:
    start = datetime(2026, 11, 18, 0, 0, tzinfo=timezone.utc)
    end = start + timedelta(hours=4)
    missing_root = tmp_path / "missing"
    directory = "sleep/2026-11-18/bare"
    base = missing_root / directory / "own_ring"
    _write(base / "hr_1hz.csv", HR_HEADER, _hr_rows(start, 10, 60.0))
    _write(base / "ibi.csv", IBI_HEADER, _ibi_rows(start, [1000] * 40))
    _write(missing_root / "sessions.csv", SESSION_HEADER, [_session("bare", "SLEEP", directory, start, end, "2026-11-18 00:00:00")])
    missing = FEATURES.build_nightly_features(missing_root)[0]
    assert missing["skin_temp_c"] is None
    assert missing["wear_quality_code"] == "FAIL"
    assert missing["eligible_night"] is False
    assert "MISSING_SKIN" in missing["quality_reasons"].split(";")

    empty_root = tmp_path / "empty"
    empty_dir = "sleep/2026-11-18/empty"
    _write(empty_root / empty_dir / "own_ring" / "skin_temp.csv", SKIN_HEADER, [])
    _write(empty_root / empty_dir / "own_ring" / "hr_1hz.csv", HR_HEADER, _hr_rows(start, 10, 60.0))
    _write(empty_root / empty_dir / "own_ring" / "ibi.csv", IBI_HEADER, _ibi_rows(start, [1000] * 40))
    _write(empty_root / "sessions.csv", SESSION_HEADER, [_session("empty", "SLEEP", empty_dir, start, end, "2026-11-18 00:00:00")])
    empty = FEATURES.build_nightly_features(empty_root)[0]
    assert empty["skin_temp_c"] is None
    assert empty["wear_quality_code"] == "FAIL"
    assert "EMPTY_SKIN" in empty["quality_reasons"].split(";")


def test_extract_layout_reads_session_json_and_skips_exercise(tmp_path: Path) -> None:
    start = datetime(2026, 11, 18, 0, 0, tzinfo=timezone.utc)
    end = start + timedelta(hours=1)
    sleep_dir = tmp_path / "sleep" / "2026-11-18" / "from-json"
    _write(sleep_dir / "own_ring" / "skin_temp.csv", SKIN_HEADER, _skin_rows(start, end, 36.1, step_s=600))
    _write(sleep_dir / "own_ring" / "hr_1hz.csv", HR_HEADER, _hr_rows(start, 5, 58.0))
    _write(sleep_dir / "own_ring" / "ibi.csv", IBI_HEADER, _ibi_rows(start, [1000] * 4))
    (sleep_dir / "session.json").write_text(
        json.dumps(
            {
                "layout_version": 2,
                "session": {
                    "session_id": "from-json",
                    "kind": "SLEEP",
                    "start_utc": _stamp(start),
                    "end_utc": _stamp(end),
                    "start_local": "2026-11-18 00:00:00",
                    "subject_id": "SUBJ_SYN",
                },
            }
        ),
        encoding="utf-8",
    )
    exercise_dir = tmp_path / "exercise" / "segments" / "run"
    ex_start = start + timedelta(days=1)
    _write(exercise_dir / "own_ring" / "skin_temp.csv", SKIN_HEADER, _skin_rows(ex_start, ex_start + timedelta(hours=1), 18.0, step_s=600))
    (exercise_dir / "session.json").write_text(
        json.dumps(
            {
                "layout_version": 2,
                "session": {
                    "session_id": "run",
                    "kind": "EXERCISE",
                    "start_utc": _stamp(ex_start),
                    "end_utc": _stamp(ex_start + timedelta(hours=1)),
                    "start_local": "2026-11-19 00:00:00",
                },
            }
        ),
        encoding="utf-8",
    )
    nights = FEATURES.build_nightly_features(tmp_path)
    assert len(nights) == 1
    assert nights[0]["night_date"] == "2026-11-18"
    assert nights[0]["primary_session_id"] == "from-json"
    assert nights[0]["skin_temp_c"] == pytest.approx(36.1)
    assert nights[0]["outlier_count"] == 0


def test_optional_quality_report_fail_blocks_eligibility(tmp_path: Path) -> None:
    start = datetime(2026, 11, 18, 0, 0, tzinfo=timezone.utc)
    row = _qualified_night(tmp_path, "sleep-report", start, "2026-11-18 00:00:00")
    report = tmp_path / row["session_dir"] / "signal_quality.json"
    report.write_text(json.dumps({"status": "FAIL", "codes": ["SYNTHETIC_REPORT"]}), encoding="utf-8")
    _write(tmp_path / "sessions.csv", SESSION_HEADER, [row])
    night = FEATURES.build_nightly_features(tmp_path)[0]
    assert night["wear_quality_code"] == "FAIL"
    assert night["eligible_night"] is False
    assert "QUALITY_REPORT_FAIL" in night["quality_reasons"].split(";")


def test_cli_and_causal_audit_accept_the_nightly_table(tmp_path: Path) -> None:
    later = datetime(2026, 11, 19, 0, 0, tzinfo=timezone.utc)
    earlier = datetime(2026, 11, 18, 0, 0, tzinfo=timezone.utc)
    second = _session("night-b", "SLEEP", "sleep/b", later, later + timedelta(hours=1), "2026-11-19 00:00:00")
    first = _session("night-a", "SLEEP", "sleep/a", earlier, earlier + timedelta(hours=1), "2026-11-18 00:00:00")
    _write_channels(
        tmp_path,
        first["session_dir"],
        _skin_rows(earlier, earlier + timedelta(hours=1), 36.4, step_s=600),
        _hr_rows(earlier, 5, 60.0),
        _ibi_rows(earlier, [1000] * 4),
    )
    _write(tmp_path / second["session_dir"] / "own_ring" / "hr_1hz.csv", HR_HEADER, _hr_rows(later, 5, 61.0))
    _write(tmp_path / second["session_dir"] / "own_ring" / "ibi.csv", IBI_HEADER, _ibi_rows(later, [1000] * 4))
    _write(tmp_path / "sessions.csv", SESSION_HEADER, [second, first])
    out_csv = tmp_path / "nightly.csv"
    out_json = tmp_path / "nightly.json"
    completed = subprocess.run(
        [sys.executable, str(SCRIPT), "--input-dir", str(tmp_path), "--out-csv", str(out_csv), "--out-json", str(out_json)],
        check=False,
        capture_output=True,
        text=True,
    )
    assert completed.returncode == 0, completed.stderr
    with out_csv.open(newline="", encoding="utf-8") as handle:
        reader = csv.DictReader(handle)
        assert reader.fieldnames is not None
        assert CONTRACT <= set(reader.fieldnames)
        table = list(reader)
    assert [row["night_date"] for row in table] == ["2026-11-18", "2026-11-19"]
    assert table[0]["skin_temp_c"] == "36.4"
    assert table[1]["skin_temp_c"] == ""
    payload = json.loads(out_json.read_text(encoding="utf-8"))
    assert payload[1]["skin_temp_c"] is None
    assert "SUBJ_SYN" in out_csv.read_text(encoding="utf-8")
    audited = subprocess.run(
        [sys.executable, str(AUDIT), "--table", str(out_csv), "--n-boot", "20"],
        check=False,
        capture_output=True,
        text=True,
    )
    assert audited.returncode == 0, audited.stderr
    prediction = {
        "subject_id": "SUBJ_SYN",
        "cycle_start": "2026-11-01",
        "as_of_date": "2026-11-18",
        "next_cycle_start": "2026-11-29",
        "calendar_baseline_next_cycle_start": "2026-12-06",
    }
    frame = {
        "temperatures": [
            {"date": "2026-11-18", "temp_c": 36.4},
            {"date": "2026-11-19", "temp_c": 36.8},
        ],
        "period_starts": ["2026-11-29"],
        "closed_cycles": [],
    }

    def causal(row, as_of, source):
        values = []
        for item in source.get("temperatures") or []:
            day = AUDIT_MOD.parse_date(item["date"])
            if day is not None and day <= as_of and item.get("temp_c") is not None:
                values.append(float(item["temp_c"]))
        shift = round((statistics.median(values) - 36.0) if values else 0.0)
        start = AUDIT_MOD.parse_date(row["cycle_start"])
        assert start is not None
        return start + timedelta(days=28 + shift)

    def leaky(row, as_of, source):
        del as_of
        values = [float(item["temp_c"]) for item in source.get("temperatures") or []]
        shift = round((statistics.median(values) - 36.0) if values else 0.0)
        start = AUDIT_MOD.parse_date(row["cycle_start"])
        assert start is not None
        return start + timedelta(days=28 + shift)

    assert AUDIT_MOD.future_injection_check(causal, prediction, frame)["unchanged"] is True
    assert AUDIT_MOD.future_injection_check(leaky, prediction, frame)["unchanged"] is False
CONTRACT_PY = ROOT / "docs" / "中层" / "固件" / "资料" / "夜间多模态信号契约_v1_20261207" / "verify_contract.py"
VERIFY = _load(CONTRACT_PY, "r18_verify_contract")


def _contract_errors(record: dict) -> list[str]:
    from jsonschema import Draft202012Validator, FormatChecker

    schema = VERIFY.read_json(CONTRACT_PY.parent / "multimodal_night_v1.schema.json")
    validator = Draft202012Validator(schema, format_checker=FormatChecker())
    return VERIFY.validate(record, validator)


def _assert_r18_closed(record: dict) -> None:
    errors = _contract_errors(record)
    assert errors == [], errors
    encoded = json.dumps(record, ensure_ascii=False)
    assert "@" not in encoded
    assert "next_cycle_start" not in encoded
    assert record["prediction_accuracy_claim"] == "not_evaluated"
    assert record["causality"]["uses_future_data"] is False
    respiration = record["features"]["rr_breaths_min"]
    assert respiration["value"] is None
    assert respiration["status"] == "unsupported"
    assert "not_supported" in respiration["missing_reasons"]
    assert record["input_eligibility"] in {"degraded", "blocked"}
    assert record["qualification_blockers"]


def test_r18_night_v1_exports_pass_the_frozen_schema(tmp_path: Path) -> None:
    start = datetime(2026, 11, 18, 0, 0, tzinfo=timezone.utc)
    normal = tmp_path / "normal"
    normal_row = _qualified_night(normal, "sleep-ok", start, "2026-11-18 00:00:00")
    _write(normal / "sessions.csv", SESSION_HEADER, [normal_row])
    short = tmp_path / "short"
    short_row = _qualified_night(short, "sleep-short", start, "2026-11-18 00:00:00", hours=2.0)
    _write(short / "sessions.csv", SESSION_HEADER, [short_row])
    missing = tmp_path / "missing"
    end = start + timedelta(hours=4)
    directory = "sleep/2026-11-18/bare"
    _write(missing / directory / "own_ring" / "hr_1hz.csv", HR_HEADER, _hr_rows(start, 10, 60.0))
    _write(missing / directory / "own_ring" / "ibi.csv", IBI_HEADER, _ibi_rows(start, [1000] * 40))
    _write(missing / "sessions.csv", SESSION_HEADER, [_session("bare", "SLEEP", directory, start, end, "2026-11-18 00:00:00")])

    normal_records = FEATURES.build_r18_night_v1_records(normal, synthetic_only=True)
    short_records = FEATURES.build_r18_night_v1_records(short, synthetic_only=True)
    missing_records = FEATURES.build_r18_night_v1_records(missing, synthetic_only=True)
    assert [len(normal_records), len(short_records), len(missing_records)] == [1, 1, 1]
    for record in (normal_records[0], short_records[0], missing_records[0]):
        _assert_r18_closed(record)
    assert normal_records[0]["input_eligibility"] == "degraded"
    assert normal_records[0]["features"]["skin_temp_c"]["status"] == "provisional"
    assert normal_records[0]["features"]["skin_delta_c"]["value"] is None
    assert "baseline_unavailable" in normal_records[0]["features"]["skin_delta_c"]["missing_reasons"]
    assert "INSUFFICIENT_COVERAGE" in short_records[0]["qualification_blockers"]
    assert short_records[0]["input_eligibility"] == "degraded"
    assert missing_records[0]["input_eligibility"] == "blocked"
    assert missing_records[0]["features"]["skin_temp_c"]["status"] == "missing"
    assert missing_records[0]["features"]["heat_sensor_uv"]["value"] is None

    out_csv = tmp_path / "nightly.csv"
    r18_dir = tmp_path / "r18"
    completed = subprocess.run(
        [
            sys.executable,
            str(SCRIPT),
            "--input-dir",
            str(normal),
            "--out-csv",
            str(out_csv),
            "--out-r18-night-dir",
            str(r18_dir),
            "--synthetic-only",
        ],
        check=False,
        capture_output=True,
        text=True,
    )
    assert completed.returncode == 0, completed.stderr
    exported = r18_dir / "2026-11-18.r18.night.v1.json"
    checked = subprocess.run(
        [sys.executable, str(CONTRACT_PY), "--record", str(exported)],
        check=False,
        capture_output=True,
        text=True,
    )
    assert checked.returncode == 0, checked.stdout + checked.stderr
    assert "CONTRACT RECORD PASS" in checked.stdout
    with out_csv.open(newline="", encoding="utf-8") as handle:
        assert CONTRACT <= set(csv.DictReader(handle).fieldnames or [])

