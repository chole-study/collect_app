#!/usr/bin/env python3
"""Offline HR / HRV / skin-temperature / PPG / ACC quality report (ALG-004).

Decrypts one RingCollect ``.rce`` in memory (AES-256-GCM, same container as
``verify_collection_completeness.py``). Plaintext is never written to disk.
Keys, participant names, serials, and session ids are never printed.

Exit codes:
  0 PASS
  1 FAIL
  2 WARN_OR_PARTIAL
"""
from __future__ import annotations

import argparse
import csv
import getpass
import json
import math
import re
import statistics
import sys
import warnings
import zipfile
from pathlib import Path

from verify_collection_completeness import (
    MAX_PACKAGE,
    FailError,
    UnsupportedError,
    csv_rows,
    decrypt_rce_memory,
    json_doc,
    load_zip_memory,
    parse_float,
    parse_int16,
    parse_utc,
)

EXIT = {"PASS": 0, "FAIL": 1, "WARN_OR_PARTIAL": 2}
INLINE_KEY_FLAGS = ("--key", "--key-b64", "--research-key")
INT_RE = re.compile(r"^-?\d+$")
KIND_RE = re.compile(r"^[A-Z0-9_]{1,32}$")
CORE_METRICS = {"CORE_TEMP", "ESTIMATED_CORE", "CORE", "BODY_TEMP"}
PPG_PRIMARY = ("red_i32", "ir_i32", "green_i32")
ALGORITHM = "alg004.v1"

# Thresholds are part of the reproducible report. Lower-is-better metrics use
# pass <= warn. Higher-is-better metrics use pass >= warn.
THRESHOLDS = {
    "hr_bpm_min": 20.0,
    "hr_bpm_max": 250.0,
    "hr_coverage_pass": 0.90,
    "hr_coverage_warn": 0.50,
    "hr_continuity_pass": 0.95,
    "hr_continuity_warn": 0.80,
    "hr_interval_min_s": 0.5,
    "hr_interval_max_s": 1.5,
    "ibi_min_ms": 300.0,
    "ibi_max_ms": 2000.0,
    "ibi_jump_ratio": 0.20,
    "nn_ratio_pass": 0.80,
    "nn_ratio_warn": 0.50,
    "temp_min_c": 20.0,
    "temp_max_c": 45.0,
    "temp_1hz_median_max_s": 2.0,
    "temp_low_freq_median_min_s": 30.0,
    "temp_valid_pass": 0.95,
    "temp_valid_warn": 0.80,
    "temp_sentinel_pass": 0.01,
    "temp_sentinel_warn": 0.05,
    "temp_noise_1hz_pass_c": 0.15,
    "temp_noise_1hz_warn_c": 0.50,
    "temp_noise_low_pass_c": 0.50,
    "temp_noise_low_warn_c": 1.50,
    "ppg_hz_pass": 20.0,
    "ppg_hz_warn": 12.0,
    "ppg_drop_pass": 0.02,
    "ppg_drop_warn": 0.10,
    "ppg_rail_pass": 0.02,
    "ppg_rail_warn": 0.20,
    # Signed 20-bit optical full scale is ±524287 (two's complement, sign-extended into int32).
    "ppg_rail_abs_max": 524287,
    "ppg_nominal_hz": 25.0,
    "acc_var_flatline": 1.0,
    "acc_hz_pass": 20.0,
    "acc_hz_warn": 10.0,
    "heat_flux_pass": 0.95,
}


def fail_report(code: str) -> dict:
    return {
        "algorithm": ALGORITHM,
        "code": code,
        "codes": [code],
        "schema_version": 1,
        "session_count": 0,
        "sessions": [],
        "status": "FAIL",
        "thresholds": THRESHOLDS,
        "tool": "analyze_signal_quality",
    }


def has_inline_key(argv: list[str]) -> bool:
    for arg in argv:
        if arg in INLINE_KEY_FLAGS or any(arg.startswith(flag + "=") for flag in INLINE_KEY_FLAGS):
            return True
    return False


def extract_option(argv: list[str], name: str) -> Path | None:
    for index, arg in enumerate(argv):
        if arg == name and index + 1 < len(argv):
            return Path(argv[index + 1])
        if arg.startswith(name + "="):
            return Path(arg.split("=", 1)[1])
    return None


def try_utc(value: object) -> float | None:
    if not isinstance(value, str):
        return None
    try:
        return parse_utc(value)
    except Exception:
        return None


def parse_int(value: object) -> int | None:
    text = ("" if value is None else str(value)).strip()
    if not INT_RE.fullmatch(text):
        return None
    try:
        return int(text)
    except ValueError:
        return None


def sanitize_kind(value: object) -> str:
    text = str(value or "").strip().upper()
    if KIND_RE.fullmatch(text):
        return text
    return "SESSION"


def table(files: dict[str, bytes], path: str) -> list[dict[str, str]]:
    if path not in files:
        return []
    return csv_rows(files[path])[1]


def kept_rows(rows: list[dict[str, str]]) -> list[dict[str, str]]:
    if not rows or "in_session" not in rows[0]:
        return list(rows)
    return [row for row in rows if (row.get("in_session") or "").strip().lower() == "true"]


def in_window(rows: list[dict[str, str]], start: float, end: float) -> list[dict[str, str]]:
    kept = []
    for row in rows:
        stamp = try_utc(row.get("ts_utc"))
        if stamp is not None and start - 1e-3 <= stamp <= end + 1e-3:
            kept.append(row)
    return kept


def rank_of(status: str) -> int:
    return {"PASS": 0, "MISSING_EXPLAINED": 1, "WARN": 2, "FAIL": 3}[status]


def bump(status: str, codes: list[str], new_status: str, code: str) -> str:
    if new_status == "PASS":
        return status
    if code not in codes:
        codes.append(code)
    if rank_of(new_status) > rank_of(status):
        return new_status
    return status


def judge_low(value: float, pass_at: float, warn_at: float) -> str:
    if value >= pass_at:
        return "PASS"
    if value >= warn_at:
        return "WARN"
    return "FAIL"


def judge_high(value: float, pass_at: float, warn_at: float) -> str:
    if value <= pass_at:
        return "PASS"
    if value <= warn_at:
        return "WARN"
    return "FAIL"


def rate_hz(times: list[float]) -> float | None:
    if len(times) < 2:
        return None
    ordered = sorted(times)
    span = ordered[-1] - ordered[0]
    if span <= 0:
        return None
    return (len(ordered) - 1) / span


def median_interval(times: list[float]) -> float | None:
    if len(times) < 2:
        return None
    ordered = sorted(times)
    deltas = [ordered[i] - ordered[i - 1] for i in range(1, len(ordered)) if ordered[i] > ordered[i - 1]]
    if not deltas:
        return None
    return float(statistics.median(deltas))


def continuity_ratio(times: list[float]) -> float | None:
    if len(times) < 2:
        return None
    ordered = sorted(times)
    deltas = [ordered[i] - ordered[i - 1] for i in range(1, len(ordered))]
    if not deltas:
        return None
    lo = THRESHOLDS["hr_interval_min_s"]
    hi = THRESHOLDS["hr_interval_max_s"]
    return sum(1 for delta in deltas if lo <= delta <= hi) / len(deltas)


def is_sentinel_temp(value: float | None) -> bool:
    if value is None:
        return False
    return value == 0.0 or value == -32768.0 or abs(value + 327.68) < 1e-6


def is_valid_temp(value: float | None) -> bool:
    if value is None or is_sentinel_temp(value):
        return False
    return THRESHOLDS["temp_min_c"] <= value <= THRESHOLDS["temp_max_c"]


def rate_class(median_s: float | None) -> str | None:
    if median_s is None:
        return None
    if median_s <= THRESHOLDS["temp_1hz_median_max_s"]:
        return "1Hz"
    if median_s >= THRESHOLDS["temp_low_freq_median_min_s"]:
        return "low_freq"
    return "irregular"


def noise_rms(points: list[tuple[float, float]]) -> float | None:
    if len(points) < 2:
        return None
    ordered = sorted(points, key=lambda item: item[0])
    diffs = [ordered[i][1] - ordered[i - 1][1] for i in range(1, len(ordered))]
    return math.sqrt(sum(delta * delta for delta in diffs) / len(diffs))


def empty_metrics(**metrics: object) -> dict:
    body = {"codes": [], "status": "PASS"}
    body.update(metrics)
    return body


def absent_stream(explained: bool, **metrics: object) -> dict:
    body = empty_metrics(**metrics)
    if explained:
        body["status"] = "MISSING_EXPLAINED"
        body["codes"] = ["MISSING_EXPLAINED"]
    else:
        body["status"] = "FAIL"
        body["codes"] = ["EMPTY_STREAM_WITHOUT_REASON"]
    return body


def explained(unavail: dict, keys: tuple[str, ...], global_reason: bool) -> bool:
    for key in keys:
        reason = unavail.get(key)
        if isinstance(reason, str) and reason.strip():
            return True
    return global_reason


def package_secrets(files: dict[str, bytes]) -> list[str]:
    secrets: list[str] = []
    if "manifest.json" not in files:
        return secrets
    try:
        manifest = json_doc(files["manifest.json"])
    except Exception:
        return secrets
    participant = manifest.get("participant")
    if isinstance(participant, str):
        secrets.append(participant)
    phone = manifest.get("phone")
    if isinstance(phone, dict) and isinstance(phone.get("model"), str):
        secrets.append(phone["model"])
    for device in manifest.get("devices") or []:
        if isinstance(device, dict) and isinstance(device.get("serial"), str):
            secrets.append(device["serial"])
    for session in manifest.get("sessions") or []:
        if isinstance(session, dict) and isinstance(session.get("session_id"), str):
            secrets.append(session["session_id"])
    return [item for item in secrets if len(item) >= 8]


def load_sessions(files: dict[str, bytes]) -> list[dict]:
    if "manifest.json" not in files:
        return []
    manifest = json_doc(files["manifest.json"])
    sessions = []
    for index, item in enumerate(manifest.get("sessions") or [], start=1):
        if not isinstance(item, dict):
            continue
        directory = item.get("dir") if isinstance(item.get("dir"), str) else ""
        nested: dict = {}
        session_path = f"{directory}/session.json" if directory else ""
        if session_path and session_path in files:
            document = json_doc(files[session_path])
            raw_session = document.get("session") if isinstance(document.get("session"), dict) else document
            if isinstance(raw_session, dict):
                nested = raw_session
        start = try_utc(item.get("start_utc") or nested.get("start_utc"))
        end = try_utc(item.get("end_utc") or nested.get("end_utc"))
        if start is None or end is None or end < start:
            continue
        ring = item.get("ring_session_id")
        if ring is None:
            ring = nested.get("ring_session_id")
        unavail: dict = {}
        slice_path = f"{directory}/slice_manifest.json" if directory else ""
        if slice_path and slice_path in files:
            slice_doc = json_doc(files[slice_path])
            raw_unavail = slice_doc.get("unavailable_streams")
            if isinstance(raw_unavail, dict):
                unavail = raw_unavail
        sessions.append(
            {
                "index": index,
                "kind": sanitize_kind(item.get("kind") or nested.get("kind")),
                "dir": directory,
                "start": start,
                "end": end,
                "ring_sid": "" if ring is None else str(ring).strip(),
                "unavail": unavail,
            }
        )
    return sessions


def decode_has_reason(files: dict[str, bytes]) -> bool:
    rows = table(files, "xalgo/firmware_decode_status.csv")
    return any((row.get("status") or "").strip() for row in rows)


def analyze_hr(rows: list[dict[str, str]], duration_s: float, is_explained: bool) -> dict:
    usable = kept_rows(rows)
    if not usable:
        return absent_stream(is_explained, continuity=None, coverage=None, expected_count=0, median_interval_s=None, sample_count=0)
    times: list[float] = []
    bad = 0
    for row in usable:
        stamp = try_utc(row.get("ts_utc"))
        value = parse_float(row.get("hr_bpm"))
        if stamp is None or value is None or not (THRESHOLDS["hr_bpm_min"] <= value <= THRESHOLDS["hr_bpm_max"]):
            bad += 1
            continue
        times.append(stamp)
    expected = max(1, int(round(duration_s)))
    coverage = len(times) / expected
    continuity = continuity_ratio(times)
    status = "PASS"
    codes: list[str] = []
    if bad:
        status = bump(status, codes, "FAIL", "HR_OUT_OF_RANGE")
    status = bump(status, codes, judge_low(coverage, THRESHOLDS["hr_coverage_pass"], THRESHOLDS["hr_coverage_warn"]), "HR_COVERAGE_LOW")
    if continuity is None:
        status = bump(status, codes, "WARN", "HR_TOO_FEW_SAMPLES")
    else:
        status = bump(
            status,
            codes,
            judge_low(continuity, THRESHOLDS["hr_continuity_pass"], THRESHOLDS["hr_continuity_warn"]),
            "HR_CONTINUITY_GAP",
        )
    return {
        "codes": codes,
        "continuity": continuity,
        "coverage": coverage,
        "expected_count": expected,
        "median_interval_s": median_interval(times),
        "sample_count": len(times),
        "status": status,
    }


def filter_nn(values: list[float]) -> tuple[list[float], int, int]:
    accepted: list[float] = []
    rejected_range = 0
    rejected_jump = 0
    lo = THRESHOLDS["ibi_min_ms"]
    hi = THRESHOLDS["ibi_max_ms"]
    jump = THRESHOLDS["ibi_jump_ratio"]
    for value in values:
        if value is None or not (lo <= value <= hi):
            rejected_range += 1
            continue
        if accepted:
            previous = accepted[-1]
            if previous > 0 and abs(value - previous) / previous > jump:
                rejected_jump += 1
                continue
        accepted.append(value)
    return accepted, rejected_range, rejected_jump


def hrv_numbers(nn: list[float]) -> tuple[float, float, float]:
    diffs = [nn[index] - nn[index - 1] for index in range(1, len(nn))]
    rmssd = math.sqrt(sum(delta * delta for delta in diffs) / len(diffs))
    sdnn = float(statistics.stdev(nn))
    pnn50 = 100.0 * sum(1 for delta in diffs if abs(delta) > 50.0) / len(diffs)
    return rmssd, sdnn, pnn50


def analyze_hrv(rows: list[dict[str, str]], is_explained: bool) -> dict:
    usable = kept_rows(rows)
    base = {
        "ibi_count": len(usable),
        "nn_count": 0,
        "pnn50_pct": None,
        "rejected_jump": 0,
        "rejected_range": 0,
        "rmssd_ms": None,
        "sdnn_ms": None,
        "valid_nn_ratio": None,
    }
    if not usable:
        return absent_stream(is_explained, **base)
    parsed: list[tuple[float, float]] = []
    for row in usable:
        stamp = try_utc(row.get("ts_utc"))
        value = parse_float(row.get("ibi_ms"))
        parsed.append((stamp if stamp is not None else float("inf"), value if value is not None else float("nan")))
    parsed.sort(key=lambda item: item[0])
    values = [value for _, value in parsed]
    accepted, rejected_range, rejected_jump = filter_nn(values)
    ratio = len(accepted) / len(values)
    status = "PASS"
    codes: list[str] = []
    rmssd = sdnn = pnn50 = None
    if len(accepted) >= 2:
        rmssd, sdnn, pnn50 = hrv_numbers(accepted)
    else:
        status = bump(status, codes, "WARN", "HRV_INSUFFICIENT_NN")
    status = bump(status, codes, judge_low(ratio, THRESHOLDS["nn_ratio_pass"], THRESHOLDS["nn_ratio_warn"]), "IBI_NN_RATIO_LOW")
    return {
        "codes": codes,
        "ibi_count": len(values),
        "nn_count": len(accepted),
        "pnn50_pct": pnn50,
        "rejected_jump": rejected_jump,
        "rejected_range": rejected_range,
        "rmssd_ms": rmssd,
        "sdnn_ms": sdnn,
        "status": status,
        "valid_nn_ratio": ratio,
    }


def score_temp_series(rows: list[dict[str, str]], value_key: str) -> dict:
    points: list[tuple[float, float]] = []
    times: list[float] = []
    valid = 0
    sentinel = 0
    for row in rows:
        value = parse_float(row.get(value_key))
        stamp = try_utc(row.get("ts_utc"))
        if is_sentinel_temp(value):
            sentinel += 1
        if is_valid_temp(value):
            valid += 1
            if stamp is not None:
                points.append((stamp, value))
        if stamp is not None:
            times.append(stamp)
    total = len(rows)
    valid_rate = valid / total
    sentinel_ratio = sentinel / total
    median_s = median_interval(times)
    klass = rate_class(median_s)
    noise = noise_rms(points)
    status = "PASS"
    codes: list[str] = []
    status = bump(
        status,
        codes,
        judge_low(valid_rate, THRESHOLDS["temp_valid_pass"], THRESHOLDS["temp_valid_warn"]),
        "TEMP_VALID_RATE_LOW",
    )
    status = bump(
        status,
        codes,
        judge_high(sentinel_ratio, THRESHOLDS["temp_sentinel_pass"], THRESHOLDS["temp_sentinel_warn"]),
        "TEMP_SENTINEL_HIGH",
    )
    if klass == "irregular":
        status = bump(status, codes, "WARN", "TEMP_RATE_IRREGULAR")
    elif klass is None:
        status = bump(status, codes, "WARN", "TEMP_RATE_UNKNOWN")
    if noise is not None:
        if klass == "1Hz" or klass == "irregular":
            noise_status = judge_high(noise, THRESHOLDS["temp_noise_1hz_pass_c"], THRESHOLDS["temp_noise_1hz_warn_c"])
        else:
            noise_status = judge_high(noise, THRESHOLDS["temp_noise_low_pass_c"], THRESHOLDS["temp_noise_low_warn_c"])
        status = bump(status, codes, noise_status, "TEMP_NOISE_HIGH")
    return {
        "codes": codes,
        "median_interval_s": median_s,
        "noise_rms_c": noise,
        "rate_class": klass,
        "sample_count": total,
        "sentinel_ratio": sentinel_ratio,
        "status": status,
        "valid_rate": valid_rate,
    }


def fold_temp(primary: dict, secondary: dict | None) -> dict:
    """Keep the primary series visible and fold in a stricter secondary verdict."""
    if secondary is None:
        return primary
    status = primary["status"]
    codes = list(primary["codes"])
    rank = {"PASS": 0, "WARN": 1, "MISSING_EXPLAINED": 1, "FAIL": 2}
    for code in secondary["codes"]:
        if code not in codes:
            codes.append(code)
    if rank.get(secondary["status"], 2) > rank.get(status, 2):
        status = secondary["status"]
    folded = dict(primary)
    folded["codes"] = codes
    folded["status"] = status
    return folded


def analyze_skin(
    skin_rows: list[dict[str, str]],
    raw_rows: list[dict[str, str]],
    is_explained: bool,
) -> dict:
    usable = kept_rows(skin_rows)
    mixed = False
    for row in usable:
        metric = (row.get("metric") or "").strip().upper()
        if metric in CORE_METRICS or (metric and metric != "SKIN_TEMP"):
            mixed = True
            break
    for row in raw_rows:
        skin_value = parse_float(row.get("skin_temp_c"))
        core_value = parse_float(row.get("estimated_core_temp_c"))
        if (skin_value is None or is_sentinel_temp(skin_value)) and core_value is not None and not is_sentinel_temp(core_value):
            mixed = True
            break
    skin_score = score_temp_series(usable, "temp_c") if usable else None
    # Raw 1 Hz temperature is an independent series. A few legal low-rate
    # skin_temp.csv rows must not hide sentinel or noise failures in it.
    raw_score = score_temp_series(raw_rows, "skin_temp_c") if raw_rows else None
    if raw_score is not None:
        chosen = fold_temp(raw_score, skin_score)
    elif skin_score is not None:
        chosen = skin_score
    else:
        return absent_stream(
            is_explained,
            core_temp_mixed=mixed,
            heat_flux_present_ratio=None,
            median_interval_s=None,
            noise_rms_c=None,
            rate_class=None,
            sample_count=0,
            sentinel_ratio=None,
            valid_rate=None,
        )
    heat_ok = 0
    for row in raw_rows:
        if parse_float(row.get("heat_flux_adc_raw")) is not None and parse_float(row.get("heat_flux_uv")) is not None:
            heat_ok += 1
    heat_ratio = (heat_ok / len(raw_rows)) if raw_rows else None
    status = chosen["status"]
    codes = list(chosen["codes"])
    if mixed:
        status = bump(status, codes, "FAIL", "CORE_TEMP_MIXED_INTO_SKIN")
    if heat_ratio is None:
        status = bump(status, codes, "WARN", "TEMP_HEAT_FLUX_MISSING")
    elif heat_ratio == 0:
        status = bump(status, codes, "FAIL", "TEMP_HEAT_FLUX_MISSING")
    else:
        status = bump(status, codes, judge_low(heat_ratio, THRESHOLDS["heat_flux_pass"], 0.0), "TEMP_HEAT_FLUX_MISSING")
    return {
        "codes": codes,
        "core_temp_mixed": mixed,
        "heat_flux_present_ratio": heat_ratio,
        "median_interval_s": chosen["median_interval_s"],
        "noise_rms_c": chosen["noise_rms_c"],
        "rate_class": chosen["rate_class"],
        "sample_count": chosen["sample_count"],
        "sentinel_ratio": chosen["sentinel_ratio"],
        "status": status,
        "valid_rate": chosen["valid_rate"],
    }


def index_gap_missing(rows: list[dict[str, str]]) -> int:
    """Count holes in sample_index inside one firmware session_id.

    Adjacent rows are one sample each, so a jump of N indexes hides N - 1
    samples. Blank session ids stay in their own group and are not compared
    with numbered firmware sessions. Duplicate indexes add nothing.
    """
    grouped: dict[str, list[int]] = {}
    for row in rows:
        index = parse_int(row.get("sample_index"))
        if index is None:
            continue
        grouped.setdefault((row.get("session_id") or "").strip(), []).append(index)
    missing = 0
    for indexes in grouped.values():
        ordered = sorted(indexes)
        for previous, current in zip(ordered, ordered[1:]):
            gap = current - previous - 1
            if gap > 0:
                missing += gap
    return missing


def gap_missing_samples(times: list[float], period_ms: int) -> int:
    if period_ms <= 0 or len(times) < 2:
        return 0
    ordered = sorted(int(round(stamp * 1000.0)) for stamp in times)
    missing = 0
    for previous, current in zip(ordered, ordered[1:]):
        delta = current - previous
        if delta <= period_ms:
            continue
        steps = int(round(delta / float(period_ms)))
        if steps > 1:
            missing += steps - 1
    return missing


def analyze_ppg(rows: list[dict[str, str]], is_explained: bool, duration_s: float) -> dict:
    base = {
        "actual_hz": None,
        "drop_count": 0,
        "drop_count_rate": None,
        "drop_rate": None,
        "flatline": False,
        "missing_sample_count": 0,
        "missing_sample_rate": None,
        "nominal_hz": None,
        "rail_rate": None,
        "sample_count": 0,
    }
    if not rows:
        return absent_stream(is_explained, **base)
    times: list[float] = []
    nominals: list[float] = []
    groups: dict[tuple[str, str], int] = {}
    invalid_drop = False
    uniques = {name: set() for name in PPG_PRIMARY}
    rail = 0
    full_scale = THRESHOLDS["ppg_rail_abs_max"]
    for row in rows:
        stamp = try_utc(row.get("ts_utc"))
        if stamp is not None:
            times.append(stamp)
        nominal = parse_float(row.get("sample_rate_hz"))
        if nominal is not None:
            nominals.append(nominal)
        drop = parse_int(row.get("drop_count"))
        if (row.get("drop_count") or "").strip() == "":
            drop = 0
        if drop is None or drop < 0:
            invalid_drop = True
            drop = 0
        key = ((row.get("session_id") or "").strip(), (row.get("packet_seq") or "").strip())
        groups[key] = max(groups.get(key, 0), drop)
        saturated = False
        for name in PPG_PRIMARY:
            value = parse_int(row.get(name))
            if value is not None:
                uniques[name].add(value)
            # Signed optical codes are legal below zero. Saturation is the 20-bit full scale.
            if value is None or abs(value) >= full_scale:
                saturated = True
        if saturated:
            rail += 1
    drops = sum(groups.values())
    count = len(rows)
    drop_count_rate = drops / (drops + count) if drops + count else 0.0
    nominal_hz = float(statistics.median(nominals)) if nominals else THRESHOLDS["ppg_nominal_hz"]
    period_ms = int(round(1000.0 / nominal_hz)) if nominal_hz > 0 else 40
    from_gaps = gap_missing_samples(times, period_ms)
    expected = int(round(duration_s * nominal_hz)) if duration_s > 0 and nominal_hz > 0 else 0
    from_window = max(0, expected - count)
    from_index = index_gap_missing(rows)
    missing = max(from_gaps, from_window, from_index)
    missing_rate = missing / (missing + count) if missing + count else 0.0
    drop_rate = max(drop_count_rate, missing_rate)
    rail_rate = rail / count
    flatline = count >= 8 and any(len(uniques[name]) <= 1 for name in PPG_PRIMARY)
    actual = rate_hz(times)
    status = "PASS"
    codes: list[str] = []
    if invalid_drop:
        status = bump(status, codes, "FAIL", "PPG_DROP_INVALID")
    if actual is None:
        status = bump(status, codes, "WARN", "PPG_RATE_UNKNOWN")
    else:
        status = bump(status, codes, judge_low(actual, THRESHOLDS["ppg_hz_pass"], THRESHOLDS["ppg_hz_warn"]), "PPG_RATE_LOW")
    status = bump(status, codes, judge_high(drop_rate, THRESHOLDS["ppg_drop_pass"], THRESHOLDS["ppg_drop_warn"]), "PPG_HIGH_DROP")
    status = bump(status, codes, judge_high(rail_rate, THRESHOLDS["ppg_rail_pass"], THRESHOLDS["ppg_rail_warn"]), "PPG_RAIL")
    if flatline:
        status = bump(status, codes, "FAIL", "PPG_FLATLINE")
    return {
        "actual_hz": actual,
        "codes": codes,
        "drop_count": drops,
        "drop_count_rate": drop_count_rate,
        "drop_rate": drop_rate,
        "flatline": flatline,
        "missing_sample_count": missing,
        "missing_sample_rate": missing_rate,
        "nominal_hz": nominal_hz,
        "rail_rate": rail_rate,
        "sample_count": count,
        "status": status,
    }


def analyze_acc(rows: list[dict[str, str]], is_explained: bool) -> dict:
    usable = kept_rows(rows)
    base = {"actual_hz": None, "sample_count": 0, "var_x": None, "var_y": None, "var_z": None}
    if not usable:
        return absent_stream(is_explained, **base)
    xs: list[int] = []
    ys: list[int] = []
    zs: list[int] = []
    times: list[float] = []
    invalid = False
    for row in usable:
        x_val = parse_int16(row.get("x"))
        y_val = parse_int16(row.get("y"))
        z_val = parse_int16(row.get("z"))
        stamp = try_utc(row.get("ts_utc"))
        if x_val is None or y_val is None or z_val is None or stamp is None:
            invalid = True
            continue
        xs.append(x_val)
        ys.append(y_val)
        zs.append(z_val)
        times.append(stamp)
    if not xs:
        body = absent_stream(False, **base)
        if invalid:
            body["codes"] = ["ACC_INVALID_INT16"]
        return body
    def pvar(values: list[int]) -> float | None:
        if len(values) < 2:
            return None
        return float(statistics.pvariance(values))

    var_x, var_y, var_z = pvar(xs), pvar(ys), pvar(zs)
    actual = rate_hz(times)
    status = "PASS"
    codes: list[str] = []
    if invalid:
        status = bump(status, codes, "FAIL", "ACC_INVALID_INT16")
    variances = [value for value in (var_x, var_y, var_z) if value is not None]
    if variances and max(variances) < THRESHOLDS["acc_var_flatline"]:
        status = bump(status, codes, "FAIL", "ACC_FLATLINE")
    elif not variances:
        status = bump(status, codes, "WARN", "ACC_TOO_FEW_SAMPLES")
    if actual is None:
        status = bump(status, codes, "WARN", "ACC_RATE_UNKNOWN")
    else:
        status = bump(status, codes, judge_low(actual, THRESHOLDS["acc_hz_pass"], THRESHOLDS["acc_hz_warn"]), "ACC_RATE_LOW")
    return {
        "actual_hz": actual,
        "codes": codes,
        "sample_count": len(xs),
        "status": status,
        "var_x": var_x,
        "var_y": var_y,
        "var_z": var_z,
    }


def rows_for_ring(rows: list[dict[str, str]], ring_sid: str) -> list[dict[str, str]]:
    if not ring_sid:
        return []
    return [row for row in rows if (row.get("session_id") or "").strip() == ring_sid]


def rollup(parts: list[dict]) -> tuple[str, list[str]]:
    codes: list[str] = []
    for part in parts:
        for code in part.get("codes") or []:
            if code not in codes:
                codes.append(code)
    statuses = [part.get("status", "FAIL") for part in parts]
    if any(status == "FAIL" for status in statuses):
        overall = "FAIL"
    elif any(status in ("WARN", "MISSING_EXPLAINED", "WARN_OR_PARTIAL") for status in statuses):
        overall = "WARN_OR_PARTIAL"
    else:
        overall = "PASS"
    return overall, codes


def headline(status: str, codes: list[str]) -> str:
    if status == "PASS":
        return "ALL_QUALITY_CHECKS_PASSED"
    if status != "FAIL" and "MISSING_EXPLAINED" in codes:
        return "MISSING_EXPLAINED"
    if status == "WARN_OR_PARTIAL":
        return "QUALITY_PARTIAL"
    return codes[0] if codes else "FAIL"


def analyze(files: dict[str, bytes]) -> dict:
    sessions = load_sessions(files)
    if not sessions:
        return fail_report("NO_SESSIONS")
    global_reason = decode_has_reason(files)
    ppg_all = table(files, "xalgo/raw_ppg_acc.csv")
    raw_temp_all = table(files, "xalgo/raw_temperature.csv")
    rendered = []
    for session in sessions:
        directory = session["dir"]
        duration = session["end"] - session["start"]
        unavail = session["unavail"]
        hr = analyze_hr(table(files, f"{directory}/own_ring/hr.csv"), duration, explained(unavail, ("own_ring/hr.csv",), global_reason))
        hr_1hz = analyze_hr(
            table(files, f"{directory}/own_ring/hr_1hz.csv"),
            duration,
            explained(unavail, ("own_ring/hr_1hz.csv",), global_reason),
        )
        hrv = analyze_hrv(table(files, f"{directory}/own_ring/ibi.csv"), explained(unavail, ("own_ring/ibi.csv",), global_reason))
        skin_rows = table(files, f"{directory}/own_ring/skin_temp.csv")
        raw_rows = in_window(raw_temp_all, session["start"], session["end"])
        skin = analyze_skin(skin_rows, raw_rows, explained(unavail, ("own_ring/skin_temp.csv", "xalgo/raw_temperature.csv"), global_reason))
        # raw_ppg_acc.session_id is the firmware u16 (blank on history). Join on the session window.
        ppg_rows = in_window(ppg_all, session["start"], session["end"])
        ppg = analyze_ppg(
            ppg_rows,
            explained(unavail, ("xalgo/raw_ppg_acc.csv",), global_reason),
            duration,
        )
        acc = analyze_acc(table(files, f"{directory}/own_ring/acc_raw.csv"), explained(unavail, ("own_ring/acc_raw.csv",), global_reason))
        parts = [hr, hr_1hz, hrv, skin, ppg, acc]
        status, codes = rollup(parts)
        rendered.append(
            {
                "acc": acc,
                "codes": codes,
                "duration_s": duration,
                "hr": hr,
                "hr_1hz": hr_1hz,
                "hrv": hrv,
                "kind": session["kind"],
                "ppg": ppg,
                "session_index": session["index"],
                "skin_temp": skin,
                "status": status,
            }
        )
    status, codes = rollup(rendered)
    return {
        "algorithm": ALGORITHM,
        "code": headline(status, codes),
        "codes": codes,
        "schema_version": 1,
        "session_count": len(rendered),
        "sessions": rendered,
        "status": status,
        "thresholds": THRESHOLDS,
        "tool": "analyze_signal_quality",
    }


def fmt(value: object, digits: int = 3) -> str:
    if value is None:
        return ""
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, float):
        return f"{value:.{digits}f}"
    return str(value)


def render_md(report: dict) -> str:
    lines = [
        "# ALG-004 生理信号质量报告",
        "",
        f"- status: {report.get('status')}",
        f"- code: {report.get('code')}",
        f"- algorithm: {report.get('algorithm')}",
        f"- sessions: {report.get('session_count', 0)}",
        "",
        "## 逐会话",
        "",
        "| # | kind | status | hr_cov | hr1_cov | hr1_cont | nn_ratio | rmssd_ms | sdnn_ms | pnn50_pct | skin_class | skin_valid | sentinel | noise_rms_c | ppg_hz | ppg_drop | ppg_rail | acc_var_x | acc_var_y | acc_var_z |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for session in report.get("sessions") or []:
        hr = session.get("hr") or {}
        hr1 = session.get("hr_1hz") or {}
        hrv = session.get("hrv") or {}
        skin = session.get("skin_temp") or {}
        ppg = session.get("ppg") or {}
        acc = session.get("acc") or {}
        lines.append(
            "| "
            + " | ".join(
                [
                    str(session.get("session_index", "")),
                    fmt(session.get("kind")),
                    fmt(session.get("status")),
                    fmt(hr.get("coverage")),
                    fmt(hr1.get("coverage")),
                    fmt(hr1.get("continuity")),
                    fmt(hrv.get("valid_nn_ratio")),
                    fmt(hrv.get("rmssd_ms")),
                    fmt(hrv.get("sdnn_ms")),
                    fmt(hrv.get("pnn50_pct")),
                    fmt(skin.get("rate_class")),
                    fmt(skin.get("valid_rate")),
                    fmt(skin.get("sentinel_ratio")),
                    fmt(skin.get("noise_rms_c")),
                    fmt(ppg.get("actual_hz")),
                    fmt(ppg.get("drop_rate")),
                    fmt(ppg.get("rail_rate")),
                    fmt(acc.get("var_x")),
                    fmt(acc.get("var_y")),
                    fmt(acc.get("var_z")),
                ]
            )
            + " |"
        )
    codes = report.get("codes") or []
    lines.extend(["", "## 判定码", ""])
    if codes:
        lines.extend(f"- {code}" for code in codes)
    else:
        lines.append("- (none)")
    lines.extend(
        [
            "",
            "## 公式与阈值",
            "",
            "- RMSSD = sqrt(sum(diff^2) / N_diff)，N_diff = 保留 NN 个数 - 1；SDNN 为样本标准差（ddof=1）；pNN50 = 100 * |diff| > 50 ms 的比例。",
            "- IBI 生理窗 300–2000 ms。相对上一保留 NN 的跳变比例 > 20% 的拍剔除，等于 20% 保留。",
            "- 皮温按中位采样间隔分类：<= 2s 为 1Hz，>= 30s 为 low_freq；有效温区 20–45°C；哨兵值为 0、-32768 和 -327.68。",
            "- PPG 实际采样率 = (n - 1) / (t_last - t_first)。丢包率取 max(drop_count 饱和率, 时间窗/时间戳缺口率, 同一固件 session_id 内 sample_index 跳号缺口率)。光路按有符号 20 bit 满量程 ±524287 判贴轨。",
            "- 加速度方差为三轴总体方差。最大轴方差 < 1 视为贴轨。",
            "",
        ]
    )
    return "\n".join(lines)


def render_json(report: dict) -> str:
    return json.dumps(report, indent=2, sort_keys=True, allow_nan=False) + "\n"


def leaked(text: str, secrets: list[str]) -> bool:
    for secret in secrets:
        if secret and len(secret) >= 8 and secret in text:
            return True
    return False


def write_new(path: Path, text: str) -> None:
    with path.open("x", encoding="utf-8") as handle:
        handle.write(text)


def output_conflict(paths: list[Path], inputs: list[Path]) -> bool:
    resolved_inputs = set()
    for path in inputs:
        if path is not None:
            resolved_inputs.add(path.resolve())
    resolved_outputs = []
    for path in paths:
        resolved = path.resolve()
        if path.exists() or resolved in resolved_inputs or resolved in resolved_outputs:
            return True
        resolved_outputs.append(resolved)
    return False


def emit(paths: list[Path], report: dict, secrets: list[str]) -> int:
    json_text = render_json(report)
    md_text = render_md(report)
    if leaked(json_text, secrets) or leaked(md_text, secrets):
        report = fail_report("REDACTION_FAILED")
        json_text = render_json(report)
        md_text = render_md(report)
    # main() passes --out-json then --out-md. A single file follows its suffix.
    try:
        if len(paths) == 1:
            write_new(paths[0], md_text if paths[0].suffix.lower() == ".md" else json_text)
        elif len(paths) >= 2:
            write_new(paths[0], json_text)
            write_new(paths[1], md_text)
    except OSError:
        print("FAIL")
        print("FAIL REPORT_OUTPUT_UNAVAILABLE", file=sys.stderr)
        return EXIT["FAIL"]
    status = report["status"]
    print(status)
    if status != "PASS":
        print(f"{status} {report.get('code')}", file=sys.stderr)
    return EXIT[status]


def selected_outputs(argv: list[str]) -> list[Path]:
    paths = []
    for name in ("--out-json", "--out-md"):
        found = extract_option(argv, name)
        if found is not None:
            paths.append(found)
    return paths


def read_key(args: argparse.Namespace) -> str:
    if args.key_stdin:
        return sys.stdin.readline(4096)
    if args.test_key_file is not None:
        if not args.test_key_file.is_file() or args.test_key_file.stat().st_size > 4096:
            raise FailError("INVALID_KEY_LENGTH")
        return args.test_key_file.read_text(encoding="utf-8")
    if not sys.stdin.isatty():
        raise FailError("INTERACTIVE_KEY_REQUIRES_TTY_OR_SECURE_STDIN")
    with warnings.catch_warnings():
        warnings.simplefilter("error", getpass.GetPassWarning)
        try:
            return getpass.getpass("Research key (hidden): ")
        except getpass.GetPassWarning:
            raise FailError("SECURE_KEY_PROMPT_UNAVAILABLE") from None


def open_package(args: argparse.Namespace) -> tuple[dict[str, bytes], list[str]]:
    if not args.package.is_file() or args.package.stat().st_size > MAX_PACKAGE:
        raise FailError("INPUT_OR_KEY_UNAVAILABLE")
    blob = args.package.read_bytes()
    secrets: list[str] = []
    if args.package.suffix.lower() == ".rce" or blob.startswith(b"RCE"):
        key_text = read_key(args)
        secrets.append(key_text.strip())
        try:
            blob = decrypt_rce_memory(blob, key_text)
        finally:
            del key_text
    else:
        raise FailError("UNSUPPORTED_CONTAINER")
    files = load_zip_memory(blob)
    del blob
    secrets.extend(package_secrets(files))
    return files, [item for item in secrets if item and len(item) >= 8]


def main(argv: list[str] | None = None) -> int:
    raw = list(sys.argv[1:] if argv is None else argv)
    if has_inline_key(raw):
        paths = [path for path in selected_outputs(raw) if not path.exists()]
        report = fail_report("KEY_CLI_ARG_REJECTED")
        if not paths and selected_outputs(raw):
            print("FAIL")
            print("FAIL REPORT_OUTPUT_EXISTS_OR_ALIASES_INPUT", file=sys.stderr)
            return EXIT["FAIL"]
        return emit(selected_outputs(raw), report, [])
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("package", type=Path, help="RingCollect .rce export")
    parser.add_argument("--out-json", type=Path, help="redacted JSON report; refuses overwrite")
    parser.add_argument("--out-md", type=Path, help="redacted Markdown report; refuses overwrite")
    key_group = parser.add_mutually_exclusive_group()
    key_group.add_argument("--key-stdin", action="store_true", help="read one base64url key line from stdin")
    key_group.add_argument("--test-key-file", type=Path, help="explicit synthetic-test key file only")
    args = parser.parse_args(raw)
    paths = [path for path in (args.out_json, args.out_md) if path is not None]
    if not paths:
        print("FAIL")
        print("FAIL OUTPUT_REQUIRED", file=sys.stderr)
        return EXIT["FAIL"]
    inputs = [args.package]
    if args.test_key_file is not None:
        inputs.append(args.test_key_file)
    if output_conflict(paths, inputs):
        print("FAIL")
        print("FAIL REPORT_OUTPUT_EXISTS_OR_ALIASES_INPUT", file=sys.stderr)
        return EXIT["FAIL"]
    secrets: list[str] = []
    try:
        files, secrets = open_package(args)
        report = analyze(files)
        del files
    except UnsupportedError as exc:
        report = fail_report(str(exc) or "UNSUPPORTED")
    except FailError as exc:
        report = fail_report(str(exc) or "FAIL")
    except (
        OSError,
        ValueError,
        KeyError,
        TypeError,
        csv.Error,
        zipfile.BadZipFile,
        UnicodeError,
        json.JSONDecodeError,
    ):
        report = fail_report("MALFORMED_EXPORT")
    return emit(paths, report, secrets)


if __name__ == "__main__":
    sys.exit(main())
