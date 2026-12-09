#!/usr/bin/env python3
"""One-command offline acceptance report (ALG-005).

Decrypts one RingCollect ``.rce`` in memory and runs, without writing plaintext:

1. ``validate_export`` container / hash / identity baseline
2. ALG-003 collection completeness
3. ALG-004 HR / HRV / skin / PPG / ACC quality
4. SpO2 70–100% and SQI 0–100 coverage
5. R18 IBI (type 1) / BEAT (type 32) beat-level HRV when ``own_ring/ibi.csv`` is empty

``validate_export`` always leaves enrollment isolation and controlled-device
evidence NOT_VERIFIED, because those ids are not in the export. Those two
results stay visible and do not by themselves fail an otherwise green package.

HRV uses ALG-004 ``filter_nn`` / ``hrv_numbers`` (300–2000 ms, reject a jump
above 20% of the last kept NN). One session never mixes NN values:

* ``ibi_csv`` when that session file has in-window rows
* ``stream_features_v2_fallback`` when it does not and deduped beats remain
* ``missing`` otherwise

When sessions disagree, the package ``hrv_source`` is ``mixed`` and each
session keeps its own source. It is not the last session's source.

IBI ``peak_sample_index`` is not a Unix timestamp. It is mapped through
``raw_ppg_acc.csv`` rows inside the session time window (``sample_index`` →
``ts_utc``). That column's ``session_id`` is the firmware u16, not the random
``ring_session_id``. When both the IBI and the PPG row have a firmware
session id, the ids must be equal. A different non-empty id is not a beat
and is counted as ``unmapped_ibi``. A blank id on either side may still use
the window index. BEAT time is ``unix_s * 1000 + ms`` and is kept when it
falls in the same window. The same millisecond is one beat. A conflicting
``ibi_ms`` keeps the BEAT value. IBI validity must be 1. BEAT flags must be
exactly 1 (pure VALID). ``same_native_record_seen`` repeats are skipped.
An IBI with no mapped time is not a beat and is not reported as transport loss.

Exit codes: 0 PASS, 1 FAIL, 2 WARN_OR_PARTIAL.
Keys, participant names, serials, phone models, and session ids are not printed.
"""
from __future__ import annotations

import argparse
import csv
import getpass
import hashlib
import importlib.util
import json
import struct
import sys
import warnings
import zipfile
from pathlib import Path

from analyze_signal_quality import (
    THRESHOLDS as QUALITY_THRESHOLDS,
    analyze,
    analyze_hrv,
    decode_has_reason,
    filter_nn,
    hrv_numbers,
    in_window,
    judge_low,
    kept_rows,
    load_sessions,
    package_secrets,
    parse_int,
    table,
    try_utc,
)
import verify_collection_completeness as completeness
from verify_collection_completeness import (
    MAX_PACKAGE,
    FailError,
    UnsupportedError,
    decrypt_rce_memory,
    load_zip_memory,
    parse_float,
)

EXIT = {"PASS": 0, "FAIL": 1, "WARN_OR_PARTIAL": 2}
INLINE_KEY_FLAGS = ("--key", "--key-b64", "--research-key")
ALGORITHM = "alg005.v1"
TOOL = "run_acceptance_report"
PERMANENT_NOT_VERIFIED = (
    "ENROLLMENT_AND_DB_DEVICE_IDS_NOT_EXPORTED",
    "CONTROLLED_DEVICE_EVIDENCE_REQUIRED",
)
QUALITY_STREAMS = ("hr", "hr_1hz", "hrv", "skin_temp", "ppg", "acc")
MAX_EXPECTATION = 262144
THRESHOLDS = {
    "hrv_filter": "alg004.v1",
    "ibi_jump_ratio": QUALITY_THRESHOLDS["ibi_jump_ratio"],
    "ibi_max_ms": QUALITY_THRESHOLDS["ibi_max_ms"],
    "ibi_min_ms": QUALITY_THRESHOLDS["ibi_min_ms"],
    "nn_ratio_pass": QUALITY_THRESHOLDS["nn_ratio_pass"],
    "nn_ratio_warn": QUALITY_THRESHOLDS["nn_ratio_warn"],
    "spo2_coverage_pass": 0.90,
    "spo2_coverage_warn": 0.50,
    "spo2_max_pct": 100.0,
    "spo2_min_pct": 70.0,
    "spo2_sqi_max": 100.0,
    "spo2_sqi_min": 0.0,
}


def load_validate():
    path = Path(__file__).resolve().parent / "device_acceptance" / "validate_export.py"
    spec = importlib.util.spec_from_file_location("alg005_validate_export", path)
    if spec is None or spec.loader is None:
        raise FailError("VALIDATOR_UNAVAILABLE")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def fail_report(code: str) -> dict:
    return {
        "algorithm": ALGORITHM,
        "code": code,
        "codes": [code],
        "hrv_source": "missing",
        "package_sha256": None,
        "plates": {},
        "schema_version": 1,
        "status": "FAIL",
        "thresholds": THRESHOLDS,
        "tool": TOOL,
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


def selected_outputs(argv: list[str]) -> list[Path]:
    paths = []
    for name in ("--out-json", "--out-md"):
        found = extract_option(argv, name)
        if found is not None:
            paths.append(found)
    return paths


def worse(status: str, new_status: str) -> str:
    rank = {"PASS": 0, "WARN_OR_PARTIAL": 1, "FAIL": 2}
    if rank[new_status] > rank[status]:
        return new_status
    return status


def add_code(codes: list[str], code: str) -> None:
    if code not in codes:
        codes.append(code)


def as_int(value: object) -> int | None:
    if isinstance(value, bool) or value is None:
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, float) and value.is_integer():
        return int(value)
    if isinstance(value, str):
        return parse_int(value)
    return None


def field_int(fields: dict, *names: str) -> int | None:
    for name in names:
        if name not in fields:
            continue
        value = as_int(fields.get(name))
        if value is not None:
            return value
    return None


def fields_from_hex(text: str, feature_type: int) -> dict:
    compact = "".join((text or "").split())
    if not compact:
        return {}
    try:
        blob = bytes.fromhex(compact)
    except ValueError:
        return {}
    if feature_type == 1 and len(blob) == 10:
        peak, ibi, amp, validity, quality = struct.unpack_from("<IHHBB", blob)
        return {
            "amp": amp,
            "ibi_ms": ibi,
            "peak_sample_index": peak,
            "quality": quality,
            "validity": validity,
        }
    if feature_type == 32 and len(blob) == 12:
        unix_s, ms, ibi, amp, flags, quality = struct.unpack_from("<IHHHBB", blob)
        return {
            "amp": amp,
            "flags": flags,
            "ibi_ms": ibi,
            "ms": ms,
            "quality": quality,
            "unix_s": unix_s,
        }
    return {}


def feature_fields(row: dict[str, str], feature_type: int) -> dict:
    raw = (row.get("record_fields_raw_json") or "").strip()
    if raw:
        try:
            document = json.loads(raw)
        except json.JSONDecodeError:
            document = None
        if isinstance(document, dict) and document:
            return document
    return fields_from_hex(row.get("record_hex") or "", feature_type)


def time_ms(seconds: float) -> int:
    return int(round(seconds * 1000.0))


def repeated_receipt(row: dict[str, str]) -> bool:
    return (row.get("same_native_record_seen") or "").strip().lower() in {"1", "true", "yes"}


def ppg_index_times(
    files: dict[str, bytes], session: dict
) -> tuple[dict[tuple[str, int], int], dict[int, int], dict[int, int]]:
    """Map sample_index to time using PPG rows in the session window.

    ``exact`` requires the same firmware ``session_id``. ``blank_index`` is
    only rows with no firmware session id. ``any_index`` is every in-window
    row and is used only when the IBI itself has no firmware session id.
    Never compare either id with ``ring_session_id``.
    """
    exact: dict[tuple[str, int], int] = {}
    any_index: dict[int, int] = {}
    blank_index: dict[int, int] = {}
    for row in in_window(table(files, "xalgo/raw_ppg_acc.csv"), session["start"], session["end"]):
        index = parse_int(row.get("sample_index"))
        stamp = try_utc(row.get("ts_utc"))
        if index is None or stamp is None:
            continue
        millis = time_ms(stamp)
        any_index.setdefault(index, millis)
        firmware_sid = (row.get("session_id") or "").strip()
        if firmware_sid:
            exact.setdefault((firmware_sid, index), millis)
        else:
            blank_index.setdefault(index, millis)
    return exact, any_index, blank_index


def mapped_peak_ms(
    exact: dict[tuple[str, int], int],
    any_index: dict[int, int],
    blank_index: dict[int, int],
    peak: int | None,
    firmware_sid: str,
) -> int | None:
    if peak is None:
        return None
    if firmware_sid:
        hit = exact.get((firmware_sid, peak))
        if hit is not None:
            return hit
        # The IBI names a firmware session. Another session's index is not a beat.
        return blank_index.get(peak)
    return any_index.get(peak)


def beat_in_session(session: dict, stamp_ms: int) -> bool:
    return time_ms(session["start"]) - 1 <= stamp_ms <= time_ms(session["end"]) + 1


def empty_hrv(source: str, status: str, codes: list[str], **counts: int) -> dict:
    body = {
        "beat_count": 0,
        "codes": codes,
        "hrv_source": source,
        "ibi_beat_mismatch": 0,
        "ibi_count": 0,
        "invalid_records": 0,
        "nn_count": 0,
        "pnn50_pct": None,
        "rejected_jump": 0,
        "rejected_range": 0,
        "repeated_receipts": 0,
        "rmssd_ms": None,
        "sdnn_ms": None,
        "status": status,
        "unmapped_ibi": 0,
        "valid_nn_ratio": None,
    }
    body.update(counts)
    return body


def hrv_from_values(values: list[float], source: str, counts: dict, extra_codes: list[str]) -> dict:
    accepted, rejected_range, rejected_jump = filter_nn(values)
    ratio = (len(accepted) / len(values)) if values else None
    status = "PASS"
    codes: list[str] = []
    for code in extra_codes:
        add_code(codes, code)
        status = worse(status, "WARN_OR_PARTIAL")
    rmssd = sdnn = pnn50 = None
    if len(accepted) >= 2:
        rmssd, sdnn, pnn50 = hrv_numbers(accepted)
    elif values:
        status = worse(status, "WARN_OR_PARTIAL")
        add_code(codes, "HRV_INSUFFICIENT_NN")
    if ratio is not None:
        judged = judge_low(ratio, THRESHOLDS["nn_ratio_pass"], THRESHOLDS["nn_ratio_warn"])
        if judged == "FAIL":
            status = "FAIL"
            add_code(codes, "IBI_NN_RATIO_LOW")
        elif judged == "WARN":
            status = worse(status, "WARN_OR_PARTIAL")
            add_code(codes, "IBI_NN_RATIO_LOW")
    body = empty_hrv(source, status, codes)
    body.update(counts)
    body.update({
        "ibi_count": len(values),
        "nn_count": len(accepted),
        "pnn50_pct": pnn50,
        "rejected_jump": rejected_jump,
        "rejected_range": rejected_range,
        "rmssd_ms": rmssd,
        "sdnn_ms": sdnn,
        "status": status,
        "valid_nn_ratio": ratio,
    })
    return body


def csv_hrv(rows: list[dict[str, str]]) -> dict:
    metrics = analyze_hrv(rows, False)
    status = metrics.get("status") or "FAIL"
    if status == "WARN":
        status = "WARN_OR_PARTIAL"
    elif status not in EXIT:
        status = "FAIL"
    count = metrics.get("ibi_count") or 0
    return empty_hrv("ibi_csv", status, list(metrics.get("codes") or [])) | {
        "beat_count": count,
        "ibi_count": count,
        "nn_count": metrics.get("nn_count") or 0,
        "pnn50_pct": metrics.get("pnn50_pct"),
        "rejected_jump": metrics.get("rejected_jump") or 0,
        "rejected_range": metrics.get("rejected_range") or 0,
        "rmssd_ms": metrics.get("rmssd_ms"),
        "sdnn_ms": metrics.get("sdnn_ms"),
        "valid_nn_ratio": metrics.get("valid_nn_ratio"),
    }


def fallback_hrv(files: dict[str, bytes], session: dict, explained: bool) -> dict:
    exact, any_index, blank_index = ppg_index_times(files, session)
    beats: dict[int, dict[str, float | str]] = {}
    repeated = invalid = unmapped = mismatches = 0
    for row in table(files, "xalgo/stream_features_v2.csv"):
        feature_type = parse_int(row.get("feature_type"))
        if feature_type not in (1, 32):
            continue
        firmware_sid = (row.get("session_id") or "").strip()
        fields = feature_fields(row, feature_type)
        if feature_type == 32:
            unix_s = field_int(fields, "unix_s")
            millis = field_int(fields, "ms")
            if unix_s is None or millis is None:
                continue
            stamp = unix_s * 1000 + millis
            if not beat_in_session(session, stamp):
                continue
        else:
            peak = field_int(fields, "peak_sample_index")
            if peak is None:
                peak = parse_int(row.get("peak_sample_index"))
            stamp = mapped_peak_ms(exact, any_index, blank_index, peak, firmware_sid)
            if stamp is None or not beat_in_session(session, stamp):
                if not repeated_receipt(row) and field_int(fields, "validity") == 1:
                    unmapped += 1
                continue
        if repeated_receipt(row):
            repeated += 1
            continue
        ibi = field_int(fields, "ibi_ms")
        if feature_type == 1:
            if field_int(fields, "validity") != 1:
                invalid += 1
                continue
            if ibi is None:
                unmapped += 1
                continue
            origin = "ibi"
        else:
            if field_int(fields, "flags") != 1 or ibi is None:
                invalid += 1
                continue
            origin = "beat"
        current = beats.get(stamp)
        if current is None:
            beats[stamp] = {"ibi_ms": float(ibi), "origin": origin}
            continue
        if float(current["ibi_ms"]) != float(ibi):
            mismatches += 1
            if origin == "beat":
                current["ibi_ms"] = float(ibi)
                current["origin"] = "beat"
        # Equal values, or an IBI that disagrees with an existing BEAT, stay one beat.
    counts = {
        "beat_count": len(beats),
        "ibi_beat_mismatch": mismatches,
        "invalid_records": invalid,
        "repeated_receipts": repeated,
        "unmapped_ibi": unmapped,
    }
    if not beats:
        if explained:
            return empty_hrv("missing", "WARN_OR_PARTIAL", ["MISSING_EXPLAINED"], **counts)
        return empty_hrv("missing", "FAIL", ["HRV_SOURCE_MISSING"], **counts)
    ordered = [float(beats[stamp]["ibi_ms"]) for stamp in sorted(beats)]
    extra = ["IBI_BEAT_VALUE_MISMATCH"] if mismatches else []
    return hrv_from_values(ordered, "stream_features_v2_fallback", counts, extra)


def session_hrv(files: dict[str, bytes], session: dict, explained: bool) -> dict:
    path = f"{session['dir']}/own_ring/ibi.csv"
    rows = in_window(kept_rows(table(files, path)), session["start"], session["end"])
    if rows:
        body = csv_hrv(rows)
    else:
        body = fallback_hrv(files, session, explained)
    body["session_index"] = session["index"]
    return body


SPO2_GLOBAL_DECODE_STATUS = {
    "history_count_length_mismatch",
    "history_record_invalid",
    "invalid_history_frames",
    "timestamp_offset_unverified",
    "unverified_stream_layout_or_timestamp",
}


def firmware_status_explains_spo2(status: str) -> bool:
    text = status.strip().lower()
    if not text:
        return False
    if "spo2" in text or "血氧" in text:
        return True
    return text in SPO2_GLOBAL_DECODE_STATUS


def spo2_explained(files: dict[str, bytes], session: dict) -> bool:
    for row in table(files, "xalgo/firmware_decode_status.csv"):
        if firmware_status_explains_spo2(row.get("status") or ""):
            return True
    for key, reason in (session.get("unavail") or {}).items():
        if "spo2" in str(key).lower() and isinstance(reason, str) and reason.strip():
            return True
    return False


def spo2_rows_for(files: dict[str, bytes], session: dict) -> tuple[str, list[dict[str, str]], str]:
    own = in_window(
        kept_rows(table(files, f"{session['dir']}/own_ring/spo2.csv")),
        session["start"],
        session["end"],
    )
    if own:
        return "own_ring/spo2.csv", own, "spo2_pct"
    samples = [
        row for row in table(files, "samples_all.csv")
        if (row.get("metric") or "").strip() == "SPO2_PCT"
    ]
    samples = in_window(samples, session["start"], session["end"])
    if samples:
        return "samples_all", samples, "value"
    return "none", [], "value"


def session_spo2(files: dict[str, bytes], session: dict) -> dict:
    source, rows, value_key = spo2_rows_for(files, session)
    duration = session["end"] - session["start"]
    if not rows:
        explained = spo2_explained(files, session)
        status = "WARN_OR_PARTIAL" if explained else "FAIL"
        code = "MISSING_EXPLAINED" if explained else "EMPTY_STREAM_WITHOUT_REASON"
        return {
            "codes": [code],
            "coverage": None,
            "missing_count": 0,
            "sample_count": 0,
            "session_index": session["index"],
            "source": source,
            "status": status,
            "valid_count": 0,
        }
    missing = valid = 0
    status = "PASS"
    codes: list[str] = []
    lo = THRESHOLDS["spo2_min_pct"]
    hi = THRESHOLDS["spo2_max_pct"]
    for row in rows:
        value = parse_float(row.get(value_key) or "")
        quality = parse_float(row.get("quality") or "")
        if value is None:
            missing += 1
        elif lo <= value <= hi:
            valid += 1
        else:
            status = "FAIL"
            add_code(codes, "SPO2_OUT_OF_RANGE")
        if quality is not None and not (THRESHOLDS["spo2_sqi_min"] <= quality <= THRESHOLDS["spo2_sqi_max"]):
            status = "FAIL"
            add_code(codes, "SPO2_SQI_OUT_OF_RANGE")
    coverage = (valid / duration) if duration > 0 else 0.0
    if missing:
        add_code(codes, "SPO2_VALUE_MISSING")
        status = worse(status, "FAIL" if duration <= 0 or (valid / duration) < THRESHOLDS["spo2_coverage_warn"] else "WARN_OR_PARTIAL")
    if duration > 0:
        judged = judge_low(coverage, THRESHOLDS["spo2_coverage_pass"], THRESHOLDS["spo2_coverage_warn"])
        if judged == "FAIL":
            status = "FAIL"
            add_code(codes, "SPO2_COVERAGE_LOW")
        elif judged == "WARN":
            status = worse(status, "WARN_OR_PARTIAL")
            add_code(codes, "SPO2_COVERAGE_LOW")
    elif not valid:
        status = "FAIL"
        add_code(codes, "SPO2_COVERAGE_LOW")
    return {
        "codes": codes,
        "coverage": coverage,
        "missing_count": missing,
        "sample_count": len(rows),
        "session_index": session["index"],
        "source": source,
        "status": status,
        "valid_count": valid,
    }


def rollup(parts: list[dict]) -> tuple[str, list[str]]:
    status = "PASS"
    codes: list[str] = []
    for part in parts:
        status = worse(status, part.get("status") or "FAIL")
        for code in part.get("codes") or []:
            add_code(codes, code)
    return status, codes


def plate_validate(raw: dict) -> dict:
    raw_status = raw.get("status") or "FAIL"
    if raw_status in ("FAIL", "UNSUPPORTED"):
        code = raw.get("code") if isinstance(raw.get("code"), str) else raw_status
        return {
            "code": code,
            "codes": [code],
            "non_blocking": [],
            "raw_status": raw_status,
            "status": "FAIL",
        }
    blocking: list[tuple[str, str]] = []
    non_blocking: list[str] = []
    for check in (raw.get("checks") or {}).values():
        if not isinstance(check, dict):
            continue
        state = check.get("status")
        code = check.get("code") if isinstance(check.get("code"), str) else "NOT_VERIFIED"
        if state in (None, "PASS"):
            continue
        if state == "NOT_VERIFIED" and code in PERMANENT_NOT_VERIFIED:
            add_code(non_blocking, code)
            continue
        if state == "FAIL":
            blocking.append(("FAIL", code))
        else:
            blocking.append(("WARN_OR_PARTIAL", code))
    status = "PASS"
    codes: list[str] = []
    for state, code in blocking:
        status = worse(status, state)
        add_code(codes, code)
    return {
        "code": codes[0] if codes else "PASS",
        "codes": codes,
        "non_blocking": non_blocking,
        "raw_status": raw_status,
        "status": status,
    }


def plate_external(raw: dict, *, fail_statuses: tuple[str, ...] = ("FAIL", "UNSUPPORTED")) -> dict:
    raw_status = raw.get("status") if isinstance(raw.get("status"), str) else "FAIL"
    codes = [item for item in (raw.get("codes") or []) if isinstance(item, str)]
    code = raw.get("code") if isinstance(raw.get("code"), str) else (codes[0] if codes else raw_status)
    if code and code not in codes and raw_status != "PASS":
        codes = [code, *codes]
    if raw_status == "PASS":
        status = "PASS"
    elif raw_status in fail_statuses:
        status = "FAIL"
    else:
        status = "WARN_OR_PARTIAL"
    return {"code": code, "codes": codes, "raw_status": raw_status, "status": status}


def only_empty_ibi(raw: dict) -> bool:
    sessions = raw.get("sessions") or []
    if not sessions:
        return False
    for session in sessions:
        for name in QUALITY_STREAMS:
            part = session.get(name) or {}
            if name == "hrv":
                if part.get("status") != "FAIL":
                    return False
                if part.get("codes") != ["EMPTY_STREAM_WITHOUT_REASON"]:
                    return False
                if part.get("ibi_count") not in (0, None):
                    return False
            elif part.get("status") == "FAIL":
                return False
    return True


def plate_quality(raw: dict, hrv_sessions: list[dict]) -> dict:
    plate = plate_external(raw)
    if plate["status"] != "FAIL" or not only_empty_ibi(raw):
        return plate
    by_index = {item["session_index"]: item for item in hrv_sessions}
    for session in raw.get("sessions") or []:
        match = by_index.get(session.get("session_index"))
        if match is None or match.get("hrv_source") != "stream_features_v2_fallback":
            return plate
        if (match.get("nn_count") or 0) < 2:
            return plate
    add_code(plate["codes"], "IBI_CSV_EMPTY_COVERED_BY_STREAM_FEATURES")
    plate["status"] = "WARN_OR_PARTIAL"
    plate["code"] = "IBI_CSV_EMPTY_COVERED_BY_STREAM_FEATURES"
    return plate


def safe_call(fn) -> dict:
    try:
        value = fn()
    except (FailError, UnsupportedError, OSError, ValueError, KeyError, TypeError, csv.Error, zipfile.BadZipFile, UnicodeError, json.JSONDecodeError):
        return {
            "code": "MALFORMED_EXPORT",
            "codes": ["MALFORMED_EXPORT"],
            "non_blocking": [],
            "raw_status": "FAIL",
            "status": "FAIL",
        }
    return value if isinstance(value, dict) else {
        "code": "MALFORMED_EXPORT",
        "codes": ["MALFORMED_EXPORT"],
        "non_blocking": [],
        "raw_status": "FAIL",
        "status": "FAIL",
    }


def coerce_validate(raw: dict) -> dict:
    if "checks" in raw and "non_blocking" not in raw:
        return plate_validate(raw)
    raw.setdefault("non_blocking", [])
    return raw


def coerce_external(raw: dict) -> dict:
    if "raw_status" in raw and "checks" not in raw and "streams" not in raw and "sessions" not in raw:
        return raw
    return plate_external(raw)


def build_report(files: dict[str, bytes], zip_bytes: bytes, expectation: dict | None, package_sha256: str) -> dict:
    sessions = load_sessions(files)
    if not sessions:
        report = fail_report("NO_SESSIONS")
        report["package_sha256"] = package_sha256
        return report
    validate_plate = coerce_validate(safe_call(lambda: load_validate().evaluate(zip_bytes, expectation)))
    completeness_plate = coerce_external(
        safe_call(lambda: completeness.evaluate(zip_bytes, expectation=expectation))
    )
    quality_raw = safe_call(lambda: analyze(files))
    explained = decode_has_reason(files)
    hrv_sessions = [session_hrv(files, session, explained) for session in sessions]
    spo2_sessions = [session_spo2(files, session) for session in sessions]
    if "sessions" in quality_raw:
        quality_plate = plate_quality(quality_raw, hrv_sessions)
    else:
        quality_plate = quality_raw
    spo2_status, spo2_codes = rollup(spo2_sessions)
    hrv_status, hrv_codes = rollup(hrv_sessions)
    sources = [item["hrv_source"] for item in hrv_sessions]
    if sources and all(item == sources[0] for item in sources):
        hrv_source = sources[0]
    elif len(set(sources)) > 1:
        hrv_source = "mixed"
        hrv_status = worse(hrv_status, "WARN_OR_PARTIAL")
        add_code(hrv_codes, "HRV_SOURCE_CONFLICT")
    else:
        hrv_source = "missing"
    spo2_plate = {
        "code": spo2_codes[0] if spo2_codes else "PASS",
        "codes": spo2_codes,
        "sessions": spo2_sessions,
        "source": spo2_sessions[0]["source"] if len(spo2_sessions) == 1 else "mixed",
        "status": spo2_status,
    }
    hrv_plate = {
        "code": hrv_codes[0] if hrv_codes else "PASS",
        "codes": hrv_codes,
        "hrv_source": hrv_source,
        "sessions": hrv_sessions,
        "status": hrv_status,
    }
    plates = {
        "alg003_completeness": completeness_plate,
        "alg004_signal_quality": quality_plate,
        "r18_hrv": hrv_plate,
        "spo2": spo2_plate,
        "validate_export": validate_plate,
    }
    status, codes = rollup([
        plates["validate_export"],
        plates["alg003_completeness"],
        plates["alg004_signal_quality"],
        plates["spo2"],
        plates["r18_hrv"],
    ])
    if status == "PASS":
        code = "ALL_ACCEPTANCE_CHECKS_PASSED"
    elif codes:
        code = codes[0]
    else:
        code = "FAIL" if status == "FAIL" else "ACCEPTANCE_PARTIAL"
    return {
        "algorithm": ALGORITHM,
        "code": code,
        "codes": codes,
        "hrv_source": hrv_source,
        "package_sha256": package_sha256,
        "plates": plates,
        "schema_version": 1,
        "status": status,
        "thresholds": THRESHOLDS,
        "tool": TOOL,
    }


def fmt(value: object, digits: int = 6) -> str:
    if value is None:
        return "n/a"
    if isinstance(value, float):
        return f"{value:.{digits}f}"
    if isinstance(value, (int, str)):
        return str(value)
    return "n/a"


def render_md(report: dict) -> str:
    lines = [
        "# ALG-005 acceptance report",
        "",
        f"- algorithm: `{report.get('algorithm')}`",
        f"- status: **{report.get('status')}**",
        f"- code: `{report.get('code')}`",
        f"- hrv_source: `{report.get('hrv_source')}`",
        f"- package_sha256: `{report.get('package_sha256')}`",
        "",
        "## Plates",
        "",
        "| plate | status | code |",
        "| --- | --- | --- |",
    ]
    plates = report.get("plates") or {}
    for name in ("validate_export", "alg003_completeness", "alg004_signal_quality", "spo2", "r18_hrv"):
        plate = plates.get(name) or {}
        lines.append(f"| {name} | {plate.get('status', 'n/a')} | {fmt(plate.get('code'))} |")
        for code in plate.get("codes") or []:
            if code != plate.get("code"):
                lines.append(f"| {name} | note | {code} |")
    validate = plates.get("validate_export") or {}
    lines.extend(["", "## Non-blocking validate checks", ""])
    non_blocking = validate.get("non_blocking") or []
    if non_blocking:
        lines.append("These remain NOT_VERIFIED because the export does not carry the ids. They do not change a PASS by themselves.")
        for code in non_blocking:
            lines.append(f"- `{code}`")
    else:
        lines.append("- none")
    lines.extend([
        "",
        "## HRV",
        "",
        "| session | source | beats | nn | rejected_range | RMSSD | SDNN | pNN50 | status |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ])
    for session in (plates.get("r18_hrv") or {}).get("sessions") or []:
        lines.append(
            "| {session} | {source} | {beats} | {nn} | {rejected} | {rmssd} | {sdnn} | {pnn50} | {status} |".format(
                session=fmt(session.get("session_index")),
                source=fmt(session.get("hrv_source")),
                beats=fmt(session.get("beat_count")),
                nn=fmt(session.get("nn_count")),
                rejected=fmt(session.get("rejected_range")),
                rmssd=fmt(session.get("rmssd_ms")),
                sdnn=fmt(session.get("sdnn_ms")),
                pnn50=fmt(session.get("pnn50_pct")),
                status=fmt(session.get("status")),
            )
        )
    lines.extend(["", "## SpO2", "", "| session | source | valid | missing | coverage | status |", "| --- | --- | --- | --- | --- | --- |"])
    for session in (plates.get("spo2") or {}).get("sessions") or []:
        lines.append(
            "| {session} | {source} | {valid} | {missing} | {coverage} | {status} |".format(
                session=fmt(session.get("session_index")),
                source=fmt(session.get("source")),
                valid=fmt(session.get("valid_count")),
                missing=fmt(session.get("missing_count")),
                coverage=fmt(session.get("coverage")),
                status=fmt(session.get("status")),
            )
        )
    lines.append("")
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
    resolved_inputs = {path.resolve() for path in inputs if path is not None}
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


def expectation_secrets(document: dict) -> list[str]:
    found: list[str] = []

    def add(value: object) -> None:
        if isinstance(value, str):
            found.append(value)

    add(document.get("participant"))
    for key in ("sessionIds",):
        for item in document.get(key) or []:
            add(item)
    for device in document.get("devices") or []:
        if isinstance(device, dict):
            add(device.get("serial"))
    forbidden = document.get("forbidden") if isinstance(document.get("forbidden"), dict) else {}
    add_list = forbidden.get("participants") or []
    add_list = list(add_list) + list(forbidden.get("sessionIds") or []) + list(forbidden.get("deviceSerials") or [])
    for item in add_list:
        add(item)
    return found


def load_expectation(path: Path | None) -> tuple[dict | None, list[str]]:
    if path is None:
        return None, []
    if not path.is_file() or path.stat().st_size > MAX_EXPECTATION:
        raise FailError("EXPECTATION_INVALID")
    document = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(document, dict):
        raise FailError("EXPECTATION_INVALID")
    return document, expectation_secrets(document)


def open_inputs(args: argparse.Namespace) -> tuple[bytes, dict[str, bytes], dict | None, list[str], str]:
    if not args.package.is_file() or args.package.stat().st_size > MAX_PACKAGE:
        raise FailError("INPUT_OR_KEY_UNAVAILABLE")
    blob = args.package.read_bytes()
    package_sha256 = hashlib.sha256(blob).hexdigest()
    secrets: list[str] = []
    if args.package.suffix.lower() != ".rce" and not blob.startswith(b"RCE"):
        raise FailError("UNSUPPORTED_CONTAINER")
    key_text = read_key(args)
    secrets.append(key_text.strip())
    try:
        plain = decrypt_rce_memory(blob, key_text)
    finally:
        del key_text
    files = load_zip_memory(plain)
    expectation, extra_secrets = load_expectation(args.expectation)
    secrets.extend(package_secrets(files))
    secrets.extend(extra_secrets)
    return plain, files, expectation, [item for item in secrets if item and len(item) >= 8], package_sha256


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
    parser.add_argument("--expectation", type=Path, help="independent expectation JSON; not copied into the report")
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
    if args.expectation is not None:
        inputs.append(args.expectation)
    if output_conflict(paths, inputs):
        print("FAIL")
        print("FAIL REPORT_OUTPUT_EXISTS_OR_ALIASES_INPUT", file=sys.stderr)
        return EXIT["FAIL"]
    secrets: list[str] = []
    try:
        plain, files, expectation, secrets, package_sha256 = open_inputs(args)
        report = build_report(files, plain, expectation, package_sha256)
        del files
        del plain
    except UnsupportedError as exc:
        report = fail_report(str(exc) or "UNSUPPORTED")
    except FailError as exc:
        report = fail_report(str(exc) or "FAIL")
    except (OSError, ValueError, KeyError, TypeError, csv.Error, zipfile.BadZipFile, UnicodeError, json.JSONDecodeError):
        report = fail_report("MALFORMED_EXPORT")
    return emit(paths, report, secrets)


if __name__ == "__main__":
    sys.exit(main())
