#!/usr/bin/env python3
"""Aggregate extract_sessions output into one row per sleep night.

The function is pure: ``build_nightly_features(input_dir)`` reads CSVs under
that directory and returns plain dicts. It does not open ``.rce`` files, does
not take a key, and does not copy subject names, phone numbers, or secrets.

A night uses only ``kind=SLEEP`` samples whose timestamps fall inside that
night's own session windows. Later nights are never written back into earlier
rows. Several sleep sessions on the same local night are pooled. The session
with the longer in-range skin span is ``primary_session_id``; ``session_count``
is the number of sessions that were pooled.
"""
from __future__ import annotations

import argparse
import csv
import json
import math
import re
import statistics
import sys
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Iterable, Mapping, Sequence
from zoneinfo import ZoneInfo

COLUMNS = (
    "night_date",
    "subject_id",
    "session_count",
    "primary_session_id",
    "session_ids",
    "skin_temp_c",
    "skin_temp_p10_c",
    "skin_temp_p90_c",
    "skin_temp_iqr_c",
    "outlier_count",
    "stable_window_min",
    "skin_coverage_h",
    "skin_quality",
    "rhr_bpm",
    "p10_hr_bpm",
    "hr_coverage",
    "hrv_rmssd_ms",
    "hrv_sdnn_ms",
    "hrv_nn_count",
    "valid_nn_ratio",
    "wear_quality_code",
    "eligible_night",
    "quality_reasons",
)

SKIN_MIN_C = 20.0
SKIN_MAX_C = 45.0
HR_MIN_BPM = 20.0
HR_MAX_BPM = 250.0
IBI_MIN_MS = 300.0
IBI_MAX_MS = 2000.0
IBI_JUMP_RATIO = 0.20
MIN_SKIN_SPAN_H = 4.0
MIN_HR_COVERAGE = 0.90
MIN_NN = 30
STABLE_WINDOW_S = 30.0 * 60.0
STABLE_IQR_C = 0.15
STABLE_POINT_COVERAGE = 0.80
DATE_RE = re.compile(r"^(\d{4}-\d{2}-\d{2})")
LONG_DIGITS = re.compile(r"\d{11,}")
REASON_ORDER = (
    "MISSING_SKIN",
    "EMPTY_SKIN",
    "SKIN_UNREADABLE",
    "NO_VALID_SKIN",
    "MISSING_HR",
    "EMPTY_HR",
    "HR_UNREADABLE",
    "MISSING_IBI",
    "EMPTY_IBI",
    "IBI_UNREADABLE",
    "SKIN_SPAN_BELOW_4H",
    "HR_COVERAGE_BELOW_0_90",
    "HRV_NN_BELOW_30",
    "QUALITY_REPORT_FAIL",
    "QUALITY_REPORT_WARN",
    "QUALITY_REPORT_UNREADABLE",
)
_FALSE = {"0", "false", "no", "n", "f"}


def _confine(root: Path, relative: str) -> Path | None:
    if not relative or relative.startswith(("/", "\\")) or ".." in Path(relative).parts:
        return None
    root_resolved = root.resolve()
    target = (root_resolved / relative).resolve()
    if target != root_resolved and root_resolved not in target.parents:
        return None
    return target


def _parse_ts(value: object) -> datetime | None:
    text = str(value or "").strip()
    if not text:
        return None
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError:
        return None
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed.astimezone(timezone.utc)


def _night_date(start_local: object, start_utc: datetime | None) -> str:
    match = DATE_RE.match(str(start_local or "").strip())
    if match:
        return match.group(1)
    if start_utc is None:
        return ""
    return start_utc.date().isoformat()


def _float(value: object) -> float | None:
    text = str(value or "").strip()
    if not text:
        return None
    try:
        number = float(text)
    except ValueError:
        return None
    if math.isnan(number) or math.isinf(number):
        return None
    return number


def _in_session(row: Mapping[str, str]) -> bool:
    if "in_session" not in row:
        return True
    text = str(row.get("in_session") or "").strip().lower()
    if not text:
        return True
    return text not in _FALSE


def _percentile(values: Sequence[float], fraction: float) -> float:
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    rank = (len(ordered) - 1) * fraction
    low = math.floor(rank)
    high = math.ceil(rank)
    if low == high:
        return ordered[low]
    weight = rank - low
    return ordered[low] * (1.0 - weight) + ordered[high] * weight


def _iqr(values: Sequence[float]) -> float:
    if len(values) < 2:
        return 0.0
    return _percentile(values, 0.75) - _percentile(values, 0.25)


def _union_seconds(intervals: Sequence[tuple[float, float]]) -> float:
    if not intervals:
        return 0.0
    ordered = sorted(intervals)
    start, end = ordered[0]
    total = 0.0
    for left, right in ordered[1:]:
        if left <= end:
            end = max(end, right)
        else:
            total += max(0.0, end - start)
            start, end = left, right
    total += max(0.0, end - start)
    return total


def stable_window_minutes(points: Sequence[tuple[float, float]]) -> float:
    """Minutes covered by 30-minute windows whose IQR is <= 0.15°C.

    A window counts only when it holds at least 80% of the points implied by
    the series' median sampling interval (and at least 5 points).
    """
    ordered = sorted(points, key=lambda item: item[0])
    if len(ordered) < 2:
        return 0.0
    diffs = [b[0] - a[0] for a, b in zip(ordered, ordered[1:]) if b[0] > a[0]]
    if not diffs:
        return 0.0
    median_dt = statistics.median(diffs)
    if median_dt <= 0:
        return 0.0
    min_points = max(5, math.ceil(STABLE_POINT_COVERAGE * STABLE_WINDOW_S / median_dt))
    end_index = 0
    last_t = ordered[-1][0]
    intervals: list[tuple[float, float]] = []
    for start_index, (start_t, _) in enumerate(ordered):
        limit = start_t + STABLE_WINDOW_S
        if end_index < start_index:
            end_index = start_index
        while end_index < len(ordered) and ordered[end_index][0] <= limit:
            end_index += 1
        if end_index - start_index < min_points:
            continue
        temps = [ordered[index][1] for index in range(start_index, end_index)]
        if _iqr(temps) > STABLE_IQR_C:
            continue
        intervals.append((start_t, min(limit, last_t)))
    return _union_seconds(intervals) / 60.0


def filter_nn(values: Sequence[float]) -> tuple[list[float], int]:
    """Same 300–2000 ms and 20% jump rule as analyze_signal_quality.filter_nn."""
    accepted: list[float] = []
    rejected = 0
    for value in values:
        if value is None or not (IBI_MIN_MS <= value <= IBI_MAX_MS):
            rejected += 1
            continue
        if accepted:
            previous = accepted[-1]
            if previous > 0 and abs(value - previous) / previous > IBI_JUMP_RATIO:
                rejected += 1
                continue
        accepted.append(value)
    return accepted, rejected


def hrv_numbers(nn: Sequence[float]) -> tuple[float, float]:
    diffs = [nn[index] - nn[index - 1] for index in range(1, len(nn))]
    rmssd = math.sqrt(sum(delta * delta for delta in diffs) / len(diffs))
    sdnn = float(statistics.stdev(nn))
    return rmssd, sdnn


def _read_csv(path: Path) -> list[dict[str, str]] | None:
    """Return rows, an empty list, or None when the file cannot be read."""
    try:
        with path.open(newline="", encoding="utf-8-sig") as handle:
            return [dict(row) for row in csv.DictReader(handle)]
    except (OSError, UnicodeError, csv.Error):
        return None


def _load_channel(path: Path | None) -> tuple[str, list[dict[str, str]]]:
    if path is None or not path.is_file():
        return "missing", []
    rows = _read_csv(path)
    if rows is None:
        return "unreadable", []
    if not rows:
        return "empty", []
    return "ok", rows


def _subject_id(value: object) -> str:
    text = str(value or "").strip()
    if not text or LONG_DIGITS.search(text) or "@" in text:
        return ""
    return text


def _session_from_mapping(row: Mapping[str, str], root: Path, directory: str) -> dict | None:
    kind = str(row.get("kind") or "").strip().upper()
    if not kind:
        return None
    start = _parse_ts(row.get("start_utc"))
    end = _parse_ts(row.get("end_utc"))
    if start is None or end is None or end < start:
        return None
    session_id = str(row.get("session_id") or "").strip() or directory or kind
    return {
        "session_id": session_id,
        "kind": kind,
        "subject_id": _subject_id(row.get("subject_id")),
        "directory": directory,
        "start": start,
        "end": end,
        "night_date": _night_date(row.get("start_local"), start),
    }


def _load_sessions(root: Path) -> list[dict]:
    table = root / "sessions.csv"
    sessions: list[dict] = []
    if table.is_file():
        for row in _read_csv(table) or []:
            directory = str(row.get("session_dir") or row.get("directory") or "").strip()
            parsed = _session_from_mapping(row, root, directory)
            if parsed is not None:
                sessions.append(parsed)
        return sessions
    for path in sorted(root.rglob("session.json")):
        confined = _confine(root, str(path.relative_to(root)))
        if confined is None or not confined.is_file():
            continue
        try:
            payload = json.loads(confined.read_text(encoding="utf-8"))
        except (OSError, UnicodeError, json.JSONDecodeError):
            continue
        row = payload.get("session") if isinstance(payload, dict) else None
        if not isinstance(row, dict):
            continue
        directory = str(confined.parent.relative_to(root.resolve()))
        parsed = _session_from_mapping({str(k): "" if v is None else str(v) for k, v in row.items()}, root, directory)
        if parsed is not None:
            sessions.append(parsed)
    return sessions


def _channel_path(root: Path, session: Mapping, filename: str) -> Path | None:
    directory = str(session.get("directory") or "")
    if directory:
        candidate = _confine(root, str(Path(directory) / "own_ring" / filename))
        if candidate is not None and candidate.is_file():
            return candidate
    merged = _confine(root, str(Path("own_ring") / filename))
    if merged is not None and merged.is_file():
        return merged
    return None


def _row_in_window(row: Mapping[str, str], session: Mapping) -> bool:
    if not _in_session(row):
        return False
    session_id = str(row.get("session_id") or "").strip()
    if session_id and session_id != session["session_id"]:
        return False
    stamp = _parse_ts(row.get("ts_utc") or row.get("ts_local"))
    if stamp is None:
        return False
    return session["start"] <= stamp <= session["end"]


def _select_rows(rows: Sequence[Mapping[str, str]], session: Mapping) -> list[dict[str, str]]:
    return [dict(row) for row in rows if _row_in_window(row, session)]


def _quality_report(root: Path, session: Mapping) -> tuple[str | None, bool]:
    candidates = []
    directory = str(session.get("directory") or "")
    if directory:
        candidates.append(_confine(root, str(Path(directory) / "signal_quality.json")))
    candidates.append(_confine(root, str(Path("signal_quality") / f"{session['session_id']}.json")))
    for path in candidates:
        if path is None or not path.is_file():
            continue
        try:
            payload = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, UnicodeError, json.JSONDecodeError):
            return None, True
        if not isinstance(payload, dict):
            return None, True
        status = str(payload.get("status") or "").strip().upper()
        if status == "WARN_OR_PARTIAL":
            status = "WARN"
        if status in {"PASS", "WARN", "FAIL"}:
            return status, False
        return None, True
    return None, False


def _worst(statuses: Iterable[str]) -> str:
    rank = {"PASS": 0, "WARN": 1, "FAIL": 2}
    chosen = "PASS"
    for status in statuses:
        if rank.get(status, 1) > rank[chosen]:
            chosen = status
    return chosen


def _skin_block(rows: Sequence[Mapping[str, str]]) -> dict:
    outliers = 0
    valid: list[tuple[float, float]] = []
    for row in rows:
        temp = _float(row.get("temp_c"))
        if temp is None:
            continue
        stamp = _parse_ts(row.get("ts_utc") or row.get("ts_local"))
        if stamp is None:
            continue
        if temp < SKIN_MIN_C or temp > SKIN_MAX_C:
            outliers += 1
            continue
        valid.append((stamp.timestamp(), temp))
    temps = [temp for _, temp in valid]
    span_s = 0.0
    if len(valid) >= 2:
        stamps = [item[0] for item in valid]
        span_s = max(stamps) - min(stamps)
    if not temps:
        median = p10 = p90 = iqr = None
        stable = 0.0
    else:
        median = _percentile(temps, 0.5)
        p10 = _percentile(temps, 0.10)
        p90 = _percentile(temps, 0.90)
        iqr = _iqr(temps)
        stable = stable_window_minutes(valid)
    return {
        "skin_temp_c": median,
        "skin_temp_p10_c": p10,
        "skin_temp_p90_c": p90,
        "skin_temp_iqr_c": iqr,
        "outlier_count": outliers,
        "stable_window_min": stable,
        "span_h": span_s / 3600.0,
        "valid_count": len(temps),
    }


def _hr_block(rows: Sequence[Mapping[str, str]], duration_s: float) -> dict:
    values: list[float] = []
    for row in rows:
        bpm = _float(row.get("hr_bpm"))
        if bpm is None or not (HR_MIN_BPM <= bpm <= HR_MAX_BPM):
            continue
        values.append(bpm)
    expected = max(1, int(round(duration_s))) if duration_s > 0 else 0
    coverage = (len(values) / expected) if expected else None
    if not values:
        return {"rhr_bpm": None, "p10_hr_bpm": None, "hr_coverage": coverage, "sample_count": 0}
    return {
        "rhr_bpm": _percentile(values, 0.5),
        "p10_hr_bpm": _percentile(values, 0.10),
        "hr_coverage": coverage,
        "sample_count": len(values),
    }


def _hrv_block(rows: Sequence[Mapping[str, str]]) -> dict:
    parsed: list[tuple[float, float]] = []
    for row in rows:
        value = _float(row.get("ibi_ms"))
        if value is None:
            continue
        stamp = _parse_ts(row.get("ts_utc") or row.get("ts_local"))
        parsed.append((stamp.timestamp() if stamp is not None else float("inf"), value))
    parsed.sort(key=lambda item: item[0])
    accepted, rejected = filter_nn([value for _, value in parsed])
    total = len(accepted) + rejected
    ratio = (len(accepted) / total) if total else None
    rmssd = sdnn = None
    if len(accepted) >= 2:
        rmssd, sdnn = hrv_numbers(accepted)
    return {
        "hrv_rmssd_ms": rmssd,
        "hrv_sdnn_ms": sdnn,
        "hrv_nn_count": len(accepted),
        "valid_nn_ratio": ratio,
        "ibi_rows": total,
    }


def _reasons_for_night(
    skin_state: str,
    hr_state: str,
    ibi_state: str,
    skin: Mapping,
    hr: Mapping,
    hrv: Mapping,
    report_statuses: Sequence[str],
    report_broken: bool,
) -> list[str]:
    reasons: list[str] = []
    if skin_state == "missing":
        reasons.append("MISSING_SKIN")
    elif skin_state == "unreadable":
        reasons.append("SKIN_UNREADABLE")
    elif skin_state == "empty" or skin["valid_count"] + skin["outlier_count"] == 0:
        reasons.append("EMPTY_SKIN")
    elif skin["valid_count"] == 0:
        reasons.append("NO_VALID_SKIN")
    elif skin["span_h"] < MIN_SKIN_SPAN_H:
        reasons.append("SKIN_SPAN_BELOW_4H")
    if hr_state == "missing":
        reasons.append("MISSING_HR")
    elif hr_state == "unreadable":
        reasons.append("HR_UNREADABLE")
    elif hr_state == "empty" or hr["sample_count"] == 0:
        reasons.append("EMPTY_HR")
    elif hr["hr_coverage"] is None or hr["hr_coverage"] < MIN_HR_COVERAGE:
        reasons.append("HR_COVERAGE_BELOW_0_90")
    if ibi_state == "missing":
        reasons.append("MISSING_IBI")
    elif ibi_state == "unreadable":
        reasons.append("IBI_UNREADABLE")
    elif ibi_state == "empty" or hrv["ibi_rows"] == 0:
        reasons.append("EMPTY_IBI")
    elif hrv["hrv_nn_count"] < MIN_NN:
        reasons.append("HRV_NN_BELOW_30")
    if "FAIL" in report_statuses:
        reasons.append("QUALITY_REPORT_FAIL")
    elif "WARN" in report_statuses:
        reasons.append("QUALITY_REPORT_WARN")
    if report_broken:
        reasons.append("QUALITY_REPORT_UNREADABLE")
    order = {name: index for index, name in enumerate(REASON_ORDER)}
    return sorted(set(reasons), key=lambda name: order.get(name, len(order)))


def _channel_status(state: str, ok: bool) -> str:
    if state in {"missing", "unreadable", "empty"} or not ok:
        if state == "ok" and not ok:
            return "WARN"
        return "FAIL"
    return "PASS"


def _aggregate_night(root: Path, sessions: Sequence[Mapping]) -> dict:
    ordered = sorted(sessions, key=lambda item: (item["start"], item["session_id"]))
    skin_rows: list[dict[str, str]] = []
    hr_rows: list[dict[str, str]] = []
    ibi_rows: list[dict[str, str]] = []
    skin_state = hr_state = ibi_state = "missing"
    duration_s = 0.0
    spans: list[tuple[str, float]] = []
    reports: list[str] = []
    report_broken = False
    rank = {"missing": 0, "empty": 1, "unreadable": 2, "ok": 3}

    def bump(current: str, new: str) -> str:
        return new if rank[new] > rank[current] else current

    for session in ordered:
        duration_s += (session["end"] - session["start"]).total_seconds()
        skin_path = _channel_path(root, session, "skin_temp.csv")
        hr_path = _channel_path(root, session, "hr_1hz.csv")
        ibi_path = _channel_path(root, session, "ibi.csv")
        skin_flag, skin_all = _load_channel(skin_path)
        hr_flag, hr_all = _load_channel(hr_path)
        ibi_flag, ibi_all = _load_channel(ibi_path)
        skin_state = bump(skin_state, skin_flag)
        hr_state = bump(hr_state, hr_flag)
        ibi_state = bump(ibi_state, ibi_flag)
        chosen_skin = _select_rows(skin_all, session)
        skin_rows.extend(chosen_skin)
        hr_rows.extend(_select_rows(hr_all, session))
        ibi_rows.extend(_select_rows(ibi_all, session))
        block = _skin_block(chosen_skin)
        spans.append((session["session_id"], block["span_h"]))
        status, broken = _quality_report(root, session)
        if status:
            reports.append(status)
        report_broken = report_broken or broken

    skin = _skin_block(skin_rows)
    # Sum each session's own in-range span. The clock gap between two sleeps
    # is not worn time and must not turn two short sessions into one long span.
    skin["span_h"] = sum(span for _, span in spans)
    hr = _hr_block(hr_rows, duration_s)
    hrv = _hrv_block(ibi_rows)
    reasons = _reasons_for_night(skin_state, hr_state, ibi_state, skin, hr, hrv, reports, report_broken)
    skin_quality = "PASS"
    if skin_state != "ok" or skin["valid_count"] == 0:
        skin_quality = "FAIL"
    elif "SKIN_SPAN_BELOW_4H" in reasons or skin["outlier_count"]:
        skin_quality = "WARN"
    hr_quality = _channel_status(hr_state, hr["sample_count"] > 0 and (hr["hr_coverage"] or 0) >= MIN_HR_COVERAGE)
    hrv_quality = _channel_status(ibi_state, hrv["hrv_nn_count"] >= MIN_NN)
    report_quality = "FAIL" if "FAIL" in reports or report_broken else "WARN" if "WARN" in reports else "PASS"
    wear = _worst((skin_quality, hr_quality, hrv_quality, report_quality))
    eligible = not any(
        reason in reasons
        for reason in (
            "MISSING_SKIN",
            "EMPTY_SKIN",
            "SKIN_UNREADABLE",
            "NO_VALID_SKIN",
            "MISSING_HR",
            "EMPTY_HR",
            "HR_UNREADABLE",
            "MISSING_IBI",
            "EMPTY_IBI",
            "IBI_UNREADABLE",
            "SKIN_SPAN_BELOW_4H",
            "HR_COVERAGE_BELOW_0_90",
            "HRV_NN_BELOW_30",
            "QUALITY_REPORT_FAIL",
            "QUALITY_REPORT_UNREADABLE",
        )
    )
    if wear == "FAIL":
        eligible = False
    longest = sorted(spans, key=lambda item: (-item[1], item[0]))
    primary = longest[0][0] if longest else ordered[0]["session_id"]
    subject_ids = [session["subject_id"] for session in ordered if session["subject_id"]]
    return {
        "night_date": ordered[0]["night_date"],
        "subject_id": subject_ids[0] if subject_ids else "",
        "session_count": len(ordered),
        "primary_session_id": primary,
        "session_ids": "|".join(session["session_id"] for session in ordered),
        "skin_temp_c": skin["skin_temp_c"],
        "skin_temp_p10_c": skin["skin_temp_p10_c"],
        "skin_temp_p90_c": skin["skin_temp_p90_c"],
        "skin_temp_iqr_c": skin["skin_temp_iqr_c"],
        "outlier_count": skin["outlier_count"],
        "stable_window_min": skin["stable_window_min"],
        "skin_coverage_h": skin["span_h"],
        "skin_quality": skin_quality,
        "rhr_bpm": hr["rhr_bpm"],
        "p10_hr_bpm": hr["p10_hr_bpm"],
        "hr_coverage": hr["hr_coverage"],
        "hrv_rmssd_ms": hrv["hrv_rmssd_ms"],
        "hrv_sdnn_ms": hrv["hrv_sdnn_ms"],
        "hrv_nn_count": hrv["hrv_nn_count"],
        "valid_nn_ratio": hrv["valid_nn_ratio"],
        "wear_quality_code": wear,
        "eligible_night": eligible,
        "quality_reasons": ";".join(reasons),
    }


def _sleep_groups(root: Path) -> list[list[dict]]:
    grouped: dict[tuple[str, str], list[dict]] = defaultdict(list)
    for session in _load_sessions(root):
        if session["kind"] != "SLEEP" or not session["night_date"]:
            continue
        grouped[(session["subject_id"], session["night_date"])].append(session)
    return [grouped[key] for key in sorted(grouped)]


def build_nightly_features(input_dir: str | Path) -> list[dict]:
    root = Path(input_dir)
    if not root.is_dir():
        raise FileNotFoundError(f"input dir not found: {root}")
    return [_aggregate_night(root, sessions) for sessions in _sleep_groups(root)]


# Contract baseline published in the R3 v1 note. These are git revisions, not keys.
_CONTRACT_FIRMWARE_COMMIT = "c99bbed7a3b6afcca935a31f770d3eed0c3c415f"
_CONTRACT_APP_COMMIT = "969d54948d6e3d0298e91288ec4f5110fe1d6cdf"
_HEX40 = re.compile(r"^[0-9a-f]{40}$")
_HEX64 = re.compile(r"^[0-9a-f]{64}$")
_SOURCE_FIELDS = (
    "firmware_commit",
    "path_a_patch_sha256",
    "app_commit",
    "firmware_profile",
    "skin_sensor_model",
    "skin_native_quantum_c",
    "skin_wire_quantum_c",
    "skin_component_accuracy_c",
    "accuracy_scope",
    "heat_frontend_initialized",
    "respiratory_capability",
)


def _ms(moment: datetime) -> int:
    return int(moment.timestamp() * 1000)


def _default_source(synthetic_only: bool) -> dict:
    return {
        "firmware_commit": _CONTRACT_FIRMWARE_COMMIT,
        "path_a_patch_sha256": None,
        "app_commit": _CONTRACT_APP_COMMIT,
        "firmware_profile": "synthetic_fixture" if synthetic_only else "pathB_target",
        "skin_sensor_model": "unknown",
        "skin_native_quantum_c": None,
        "skin_wire_quantum_c": None,
        "skin_component_accuracy_c": None,
        "accuracy_scope": "unknown",
        "heat_frontend_initialized": None,
        "respiratory_capability": "unsupported",
    }


def _apply_source_overrides(source: dict, overrides: Mapping | None, synthetic_only: bool) -> dict:
    merged = dict(source)
    for key in _SOURCE_FIELDS:
        if not overrides or key not in overrides:
            continue
        merged[key] = overrides[key]
    # This exporter has no validated respiration estimator. Never let an override invent one.
    merged["respiratory_capability"] = "unsupported"
    if not _HEX40.fullmatch(str(merged.get("firmware_commit") or "")):
        merged["firmware_commit"] = _CONTRACT_FIRMWARE_COMMIT
    if not _HEX40.fullmatch(str(merged.get("app_commit") or "")):
        merged["app_commit"] = _CONTRACT_APP_COMMIT
    patch = merged.get("path_a_patch_sha256")
    if patch is not None and not _HEX64.fullmatch(str(patch)):
        merged["path_a_patch_sha256"] = None
    if not synthetic_only and merged.get("firmware_profile") == "synthetic_fixture":
        merged["firmware_profile"] = "pathB_target"
    allowed_profiles = {"pathA", "pathB_target", "synthetic_fixture", "pathA_plus_verified"}
    if merged.get("firmware_profile") not in allowed_profiles:
        merged["firmware_profile"] = "synthetic_fixture" if synthetic_only else "pathB_target"
    if merged.get("skin_sensor_model") not in {"MAX30210", "AS6221", "unknown"}:
        merged["skin_sensor_model"] = "unknown"
    if merged.get("accuracy_scope") not in {"component_datasheet_only", "assembled_system_verified", "unknown"}:
        merged["accuracy_scope"] = "unknown"
    return merged


def _context(overrides: Mapping | None) -> dict:
    raw_zone = "UTC"
    pseudonym = ""
    device = "UNATTRIBUTED-RING"
    if overrides:
        raw_zone = str(overrides.get("timezone") or "UTC")
        pseudonym = _subject_id(overrides.get("subject_pseudonym"))
        device_text = _subject_id(overrides.get("device_pseudonym"))
        if device_text:
            device = device_text
    try:
        zone = ZoneInfo(raw_zone)
        zone_name = raw_zone
    except (KeyError, ValueError):
        zone = ZoneInfo("UTC")
        zone_name = "UTC"
    return {"timezone": zone_name, "zone": zone, "subject_pseudonym": pseudonym, "device_pseudonym": device}


def _timed_points(rows: Sequence[Mapping[str, str]], key: str, low: float | None, high: float | None) -> list[tuple[datetime, float]]:
    points: list[tuple[datetime, float]] = []
    for row in rows:
        value = _float(row.get(key))
        stamp = _parse_ts(row.get("ts_utc") or row.get("ts_local"))
        if value is None or stamp is None:
            continue
        if low is not None and high is not None and not (low <= value <= high):
            continue
        points.append((stamp, value))
    points.sort(key=lambda item: item[0])
    return points


def _nn_segments(points: Sequence[tuple[datetime, float]]) -> list[list[tuple[datetime, float]]]:
    """Keep 300–2000 ms beats. A rejected beat or a time gap ends the contiguous run."""
    segments: list[list[tuple[datetime, float]]] = []
    current: list[tuple[datetime, float]] = []
    for stamp, value in points:
        if not (IBI_MIN_MS <= value <= IBI_MAX_MS):
            if current:
                segments.append(current)
                current = []
            continue
        if current:
            previous_stamp, previous = current[-1]
            gap_s = (stamp - previous_stamp).total_seconds()
            if gap_s > max(2.0, 2.0 * previous / 1000.0):
                segments.append(current)
                current = []
            elif previous > 0 and abs(value - previous) / previous > IBI_JUMP_RATIO:
                segments.append(current)
                current = []
                continue
        current.append((stamp, value))
    if current:
        segments.append(current)
    return segments


def _segment_rmssd(segments: Sequence[Sequence[tuple[datetime, float]]]) -> tuple[float | None, int, int, datetime | None]:
    pair_count = 0
    accepted = 0
    values: list[float] = []
    last: datetime | None = None
    for segment in segments:
        accepted += len(segment)
        if segment:
            last = segment[-1][0]
        if len(segment) < 2:
            continue
        pair_count += len(segment) - 1
        series = [value for _, value in segment]
        rmssd, _sdnn = hrv_numbers(series)
        values.append(rmssd)
    if not values or not (0 < pair_count < accepted):
        return None, accepted, pair_count, last
    return _percentile(values, 0.5), accepted, pair_count, last


def _blank_metric(unit: str, expected: float, reasons: Sequence[str], source_kind: str, status: str) -> dict:
    return {
        "value": None,
        "unit": unit,
        "status": status,
        "missing_reasons": list(dict.fromkeys(reasons)),
        "source_kind": source_kind,
        "source_quantum": None,
        "valid_minutes": 0,
        "expected_minutes": expected,
        "coverage_fraction": 0,
        "qualified_5min_windows": 0,
        "quality_code_basis": "not_supported",
        "quality_semantics": "ordinal_gate_not_probability",
        "wear_basis": "not_applicable",
        "unknown_wear_fraction_among_accepted": None,
        "timing_basis": "not_available",
        "alignment_error_bound_ms": None,
        "event_max_utc_ms": None,
        "available_max_utc_ms": None,
        "accepted_nn_count": None,
        "adjacent_nn_pair_count": None,
        "nn_pairing": "not_applicable",
        "cross_epoch_pairs": None,
        "source_refs": [],
    }


def _provisional_metric(
    unit: str,
    value: float,
    expected: float,
    reasons: Sequence[str],
    source_kind: str,
    source_quantum: float,
    event_ms: int,
    available_ms: int,
    source_ref: str,
    *,
    nn_count: int | None = None,
    nn_pairs: int | None = None,
    nn_pairing: str = "not_applicable",
) -> dict:
    metric = _blank_metric(unit, expected, reasons, source_kind, "provisional")
    metric.update(
        {
            "value": value,
            "quality_code_basis": "unqualified",
            "wear_basis": "unknown",
            "timing_basis": "unverified_packet_anchor",
            "event_max_utc_ms": event_ms,
            "available_max_utc_ms": available_ms,
            "source_quantum": source_quantum,
            "source_refs": [source_ref],
            "nn_pairing": nn_pairing,
            "accepted_nn_count": nn_count,
            "adjacent_nn_pair_count": nn_pairs,
            "cross_epoch_pairs": 0 if nn_pairing == "adjacent_in_contiguous_segment" else None,
        }
    )
    return metric


def _clip_event(stamp: datetime | None, start_ms: int, end_ms: int) -> int | None:
    if stamp is None:
        return None
    event = _ms(stamp)
    if event < start_ms or event > end_ms:
        return None
    return event


def _observe_channels(root: Path, sessions: Sequence[Mapping]) -> dict:
    ordered = sorted(sessions, key=lambda item: (item["start"], item["session_id"]))
    start = ordered[0]["start"]
    end = max(session["end"] for session in ordered)
    skin_rows: list[dict[str, str]] = []
    hr_rows: list[dict[str, str]] = []
    ibi_rows: list[dict[str, str]] = []
    for session in ordered:
        for filename, sink in (
            ("skin_temp.csv", skin_rows),
            ("hr_1hz.csv", hr_rows),
            ("ibi.csv", ibi_rows),
        ):
            _flag, rows = _load_channel(_channel_path(root, session, filename))
            sink.extend(_select_rows(rows, session))
    return {
        "start": start,
        "end": end,
        "subject_id": next((session["subject_id"] for session in ordered if session["subject_id"]), ""),
        "skin": _timed_points(skin_rows, "temp_c", SKIN_MIN_C, SKIN_MAX_C),
        "hr": _timed_points(hr_rows, "hr_bpm", HR_MIN_BPM, HR_MAX_BPM),
        "ibi": _timed_points(ibi_rows, "ibi_ms", None, None),
        "legacy": _aggregate_night(root, list(ordered)),
    }


def _to_r18_record(observed: Mapping, *, synthetic_only: bool, source_overrides: Mapping | None) -> dict:
    start_ms = _ms(observed["start"])
    end_ms = _ms(observed["end"])
    if end_ms <= start_ms:
        end_ms = start_ms + 1
    expected = (end_ms - start_ms) / 60000.0
    context = _context(source_overrides)
    local_end = datetime.fromtimestamp(end_ms / 1000, timezone.utc).astimezone(context["zone"])
    night_local_date = local_end.date().isoformat()
    as_of = end_ms
    legacy = observed["legacy"]
    weak = any(
        token in str(legacy.get("quality_reasons") or "")
        for token in ("SKIN_SPAN_BELOW_4H", "HR_COVERAGE_BELOW_0_90", "HRV_NN_BELOW_30")
    )
    research_reasons = ["pipeline_not_implemented", "unknown_wear", "unverified_time"]
    if weak:
        research_reasons.append("insufficient_coverage")

    skin_event = _clip_event(observed["skin"][-1][0] if observed["skin"] else None, start_ms, end_ms)
    hr_event = _clip_event(observed["hr"][-1][0] if observed["hr"] else None, start_ms, end_ms)
    segments = _nn_segments(observed["ibi"])
    rmssd, nn_count, nn_pairs, rmssd_stamp = _segment_rmssd(segments)
    rmssd_event = _clip_event(rmssd_stamp, start_ms, end_ms)
    present_events = [event for event in (skin_event, hr_event, rmssd_event) if event is not None]
    source_event = max(present_events) if present_events else end_ms
    source_available = end_ms

    def present_number(points: Sequence[tuple[datetime, float]]) -> float | None:
        if not points:
            return None
        return _percentile([value for _, value in points], 0.5)

    skin_value = present_number(observed["skin"])
    hr_value = present_number(observed["hr"])
    if skin_value is None:
        skin = _blank_metric("degC", expected, ["no_samples"], "not_available", "missing")
    else:
        skin = _provisional_metric(
            "degC", skin_value, expected, research_reasons, "raw_temp_sample", 0.01,
            skin_event or source_event, source_available, "own_ring/skin_temp.csv",
        )
    if hr_value is None:
        heart = _blank_metric("bpm", expected, ["no_samples"], "not_available", "missing")
    else:
        heart = _provisional_metric(
            "bpm", hr_value, expected, research_reasons, "hr_valid_16", 1,
            hr_event or source_event, source_available, "own_ring/hr_1hz.csv",
        )
    if rmssd is None:
        variability = _blank_metric("ms", expected, ["no_samples" if nn_count == 0 else "insufficient_coverage"], "not_available", "missing")
    else:
        variability = _provisional_metric(
            "ms", rmssd, expected, research_reasons, "ibi_beat_recomputed", 1,
            rmssd_event or source_event, source_available, "own_ring/ibi.csv",
            nn_count=nn_count, nn_pairs=nn_pairs, nn_pairing="adjacent_in_contiguous_segment",
        )
    delta = _blank_metric("degC", expected, ["baseline_unavailable"], "not_available", "missing")
    respiration = _blank_metric("breaths/min", expected, ["not_supported"], "not_supported", "unsupported")
    heat = _blank_metric("uV", expected, ["no_samples"], "not_available", "missing")
    core_missing = any(metric["value"] is None for metric in (skin, heart, variability))
    blockers = ["CONTRACT_REDUCER_NOT_APPLIED", "WEAR_UNVERIFIED", "CLOCK_UNVERIFIED"]
    if weak:
        blockers.append("INSUFFICIENT_COVERAGE")
    if core_missing:
        blockers.append("NO_ACCEPTABLE_MODAL_COVERAGE")
    subject = context["subject_pseudonym"] or observed["subject_id"] or "ANON"
    record_id = f"r18-{night_local_date}-{subject}"
    return {
        "schema_version": "r18.night.v1",
        "synthetic_only": bool(synthetic_only),
        "record_id": record_id,
        "subject_pseudonym": subject,
        "device_pseudonym": context["device_pseudonym"],
        "source": _apply_source_overrides(_default_source(synthetic_only), source_overrides, synthetic_only),
        "window": {
            "start_utc_ms": start_ms,
            "end_utc_ms": end_ms,
            "night_local_date": night_local_date,
            "timezone": context["timezone"],
            "sleep_window_source": "manual_confirmed_sleep",
            "segmentation_version": "extract_sessions_sleep_kind_v1",
            "segmentation_available_at_utc_ms": end_ms,
        },
        "causality": {
            "as_of_utc_ms": as_of,
            "source_event_max_utc_ms": source_event,
            "source_available_max_utc_ms": source_available,
            "uses_future_data": False,
        },
        "processing": {
            "feature_algorithm_id": "r18_nightly_features_v1",
            "quality_profile_id": "r18_night_engineering_candidate_v1",
            "computed_at_utc_ms": as_of,
            "hrv_measurement_kind": "ppg_prv_rmssd",
            "boot_epochs": ["not_observed"],
            "clock_reset_count": 0,
            "unresolved_time_anchor_count": 0,
            "record_available_at_utc_ms": as_of,
        },
        "baseline": {
            "kind": "unavailable",
            "valid_nights_count": 0,
            "skin_reference_c": None,
            "source_end_utc_ms": None,
            "available_max_utc_ms": None,
        },
        "qualification": {
            "device_evidence_level": "synthetic_fixture" if synthetic_only else "not_bench_verified",
            "evidence_ref": None,
            "skin_timestamp_verified": False,
            "driver_freshness_verified": False,
            "wear_contact_verified": False,
            "full_night_power_coverage_verified": False,
            "clock_sync_verified": False,
        },
        "joint_valid_minutes": 0,
        "input_eligibility": "blocked" if core_missing else "degraded",
        "qualification_blockers": blockers,
        "prediction_accuracy_claim": "not_evaluated",
        "features": {
            "skin_temp_c": skin,
            "skin_delta_c": delta,
            "rhr_bpm": heart,
            "rmssd_ms": variability,
            "rr_breaths_min": respiration,
            "heat_sensor_uv": heat,
        },
    }


def build_r18_night_v1_records(
    input_dir: str | Path,
    *,
    synthetic_only: bool = False,
    source_overrides: Mapping | None = None,
) -> list[dict]:
    """One closed ``r18.night.v1`` object per sleep night.

    Values copied from the CSV bridge stay ``provisional`` or ``missing``.
    Respiration is always ``unsupported``. This function does not emit
    ``qualified`` or ``prediction`` claims.
    """
    root = Path(input_dir)
    if not root.is_dir():
        raise FileNotFoundError(f"input dir not found: {root}")
    return [
        _to_r18_record(_observe_channels(root, sessions), synthetic_only=synthetic_only, source_overrides=source_overrides)
        for sessions in _sleep_groups(root)
    ]


def write_r18_night_records(records: Sequence[Mapping], directory: str | Path) -> list[Path]:
    target = Path(directory)
    target.mkdir(parents=True, exist_ok=True)
    written: list[Path] = []
    used: set[str] = set()
    for record in records:
        date = str(record["window"]["night_local_date"])
        name = f"{date}.r18.night.v1.json"
        if name in used:
            name = f"{date}__{record['subject_pseudonym']}.r18.night.v1.json"
        used.add(name)
        path = target / name
        path.write_text(json.dumps(record, ensure_ascii=False, indent=2, allow_nan=False) + "\n", encoding="utf-8")
        written.append(path)
    return written


def _csv_cell(value: object) -> str:
    if value is None:
        return ""
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, float):
        return f"{value:.6f}".rstrip("0").rstrip(".")
    return str(value)


def write_outputs(rows: Sequence[Mapping], out_csv: str | Path, out_json: str | Path | None = None) -> None:
    csv_path = Path(out_csv)
    csv_path.parent.mkdir(parents=True, exist_ok=True)
    with csv_path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=list(COLUMNS), extrasaction="ignore")
        writer.writeheader()
        for row in rows:
            writer.writerow({column: _csv_cell(row.get(column)) for column in COLUMNS})
    if out_json:
        json_path = Path(out_json)
        json_path.parent.mkdir(parents=True, exist_ok=True)
        payload = [{column: row.get(column) for column in COLUMNS} for row in rows]
        json_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Build nightly ring features from an extract_sessions directory")
    parser.add_argument("--input-dir", required=True, type=Path)
    parser.add_argument("--out-csv", required=True, type=Path)
    parser.add_argument("--out-json", type=Path)
    parser.add_argument("--out-r18-night-dir", type=Path)
    parser.add_argument("--synthetic-only", action="store_true")
    args = parser.parse_args(argv)
    try:
        rows = build_nightly_features(args.input_dir)
        r18_records = build_r18_night_v1_records(args.input_dir, synthetic_only=args.synthetic_only) if args.out_r18_night_dir else []
    except FileNotFoundError as exc:
        print(str(exc), file=sys.stderr)
        return 2
    except (OSError, UnicodeError, csv.Error, json.JSONDecodeError) as exc:
        print(f"nightly feature build failed: {exc.__class__.__name__}", file=sys.stderr)
        return 1
    write_outputs(rows, args.out_csv, args.out_json)
    if args.out_r18_night_dir:
        write_r18_night_records(r18_records, args.out_r18_night_dir)
        print(f"r18_nights={len(r18_records)}")
    eligible = sum(1 for row in rows if row["eligible_night"])
    print(f"nights={len(rows)} eligible={eligible}")
    print(f"output={args.out_csv}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
