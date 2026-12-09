#!/usr/bin/env python3
"""Read-only collection completeness verifier for RingCollect exports (ALG-003).

In-memory .rce (AES-256-GCM) decryption only; never writes plaintext temp files,
never accepts inline CLI keys, and never prints keys or participant plaintext.

Exit codes:
  0 PASS         All baseline checks, cross-ring isolation, required streams,
                 and independent expectation (if provided) passed.
  1 FAIL         Authentication/integrity/isolation/data-quality failure.
  2 NOT_VERIFIED No failure, but missing independent expectation or one or more
                 streams are MISSING_EXPLAINED.
  3 UNSUPPORTED  Unsupported container (e.g. password-encrypted ZIP), schema
                 version, RCE version, or missing cryptography dependency.
"""
from __future__ import annotations

import argparse
import base64
import csv
import getpass
import hashlib
import io
import json
import math
import re
import stat
import statistics
import struct
import sys
import warnings
import zipfile
import zlib
from datetime import datetime
from pathlib import Path

EXIT = {"PASS": 0, "FAIL": 1, "NOT_VERIFIED": 2, "UNSUPPORTED": 3}

MAX_PACKAGE = 256 * 1024 * 1024
MAX_ENTRY = 64 * 1024 * 1024
MAX_TOTAL = 256 * 1024 * 1024
MAX_FILES = 4096

REQUIRED_BASE = (
    "manifest.json",
    "samples_all.csv",
    "sync_sessions.csv",
    "oura/capture/manifest.tsv",
)

REQUIRED_V2 = (
    "sessions/index.csv",
    "sessions/night_index.csv",
    "labels/period.csv",
    "labels/period_daily.csv",
    "labels/lh_test.csv",
    "labels/not_tested.csv",
    "labels/not_worn.csv",
    "labels/sleep_diary.csv",
    "labels/attachments.csv",
)

PPG_REQUIRED_COLS = (
    "ts_utc",
    "offset_ms",
    "session_id",
    "sample_index",
    "drop_count",
    "red_i32",
    "ir_i32",
    "env_i32",
    "green_i32",
    "uv_i32",
    "acc_x_lsb",
    "acc_y_lsb",
    "acc_z_lsb",
    "sample_rate_hz",
)

PPG_OPTICAL_COLS = ("red_i32", "ir_i32", "env_i32", "green_i32", "uv_i32")
INT_RE = re.compile(r"^-?\d+$")
INLINE_KEY_FLAGS = ("--key", "--key-b64", "--research-key")
ALL_STREAMS = ("ppg", "acc", "skin_temp", "hr", "hr_1hz", "spo2")


class FailError(Exception):
    """Fixed, non-sensitive failure code."""


class UnsupportedError(Exception):
    """Fixed, non-sensitive unsupported code."""


def require(cond: bool, code: str) -> None:
    if not cond:
        raise FailError(code)


def unique_object(pairs: list[tuple[str, object]]) -> dict:
    out: dict = {}
    for k, v in pairs:
        require(k not in out, "BASELINE_INTEGRITY_FAILED")
        out[k] = v
    return out


def json_doc(blob: bytes) -> dict:
    doc = json.loads(
        blob.decode("utf-8-sig"),
        object_pairs_hook=unique_object,
        parse_constant=lambda _: (_ for _ in ()).throw(FailError("BASELINE_INTEGRITY_FAILED")),
    )
    require(isinstance(doc, dict), "BASELINE_INTEGRITY_FAILED")
    return doc


def parse_utc(value: str) -> float:
    require(isinstance(value, str) and bool(value.strip()), "BASELINE_INTEGRITY_FAILED")
    dt = datetime.fromisoformat(value.strip().replace("Z", "+00:00"))
    require(dt.tzinfo is not None and dt.utcoffset() is not None and dt.utcoffset().total_seconds() == 0, "BASELINE_INTEGRITY_FAILED")
    return dt.timestamp()


def parse_float(value: str) -> float | None:
    text = (value or "").strip()
    if not text:
        return None
    try:
        v = float(text)
    except ValueError:
        return None
    return v if math.isfinite(v) else None


def parse_int16(value: str) -> int | None:
    text = (value or "").strip()
    if not INT_RE.fullmatch(text):
        return None
    v = int(text)
    return v if -32768 <= v <= 32767 else None


def csv_rows(blob: bytes) -> tuple[list[str], list[dict[str, str]]]:
    rows = list(csv.reader(io.StringIO(blob.decode("utf-8-sig"), newline=""), strict=True))
    require(bool(rows) and bool(rows[0]) and all(rows[0]), "BASELINE_INTEGRITY_FAILED")
    require(len(rows[0]) == len(set(rows[0])), "BASELINE_INTEGRITY_FAILED")
    require(all(len(r) == len(rows[0]) for r in rows[1:]), "BASELINE_INTEGRITY_FAILED")
    return rows[0], [dict(zip(rows[0], r)) for r in rows[1:]]


def safe_path(name: str) -> None:
    require(isinstance(name, str) and 0 < len(name) <= 1024, "BASELINE_INTEGRITY_FAILED")
    require(
        not name.startswith("/")
        and "\\" not in name
        and ":" not in name
        and not any(ord(c) < 32 for c in name)
        and all(p not in ("", ".", "..") for p in name.split("/")),
        "BASELINE_INTEGRITY_FAILED",
    )


def decrypt_rce_memory(blob: bytes, key_text: str) -> bytes:
    require(len(blob) <= MAX_PACKAGE, "BASELINE_INTEGRITY_FAILED")
    require(len(blob) >= 32 and blob[:3] == b"RCE", "INVALID_RCE_HEADER")
    if blob[3] != 1:
        raise UnsupportedError("UNSUPPORTED_RCE_VERSION")
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    except ImportError:
        raise UnsupportedError("CRYPTOGRAPHY_DEPENDENCY_MISSING") from None
    try:
        text = key_text.strip()
        require(bool(re.fullmatch(r"[A-Za-z0-9_-]+={0,2}", text)), "INVALID_KEY_ENCODING")
        key = base64.b64decode(text + "=" * (-len(text) % 4), altchars=b"-_", validate=True)
        require(len(key) == 32, "INVALID_KEY_LENGTH")
        return AESGCM(key).decrypt(blob[4:16], blob[16:], None)
    except FailError:
        raise
    except Exception:
        raise FailError("RCE_AUTHENTICATION_FAILED") from None


def load_zip_memory(blob: bytes) -> dict[str, bytes]:
    require(len(blob) <= MAX_PACKAGE, "BASELINE_INTEGRITY_FAILED")
    with zipfile.ZipFile(io.BytesIO(blob)) as zf:
        infos = zf.infolist()
        require(len(infos) <= MAX_FILES, "BASELINE_INTEGRITY_FAILED")
        names = [i.filename for i in infos]
        require(len(names) == len(set(names)), "BASELINE_INTEGRITY_FAILED")
        require(sum(i.file_size for i in infos) <= MAX_TOTAL, "BASELINE_INTEGRITY_FAILED")
        for info in infos:
            if info.flag_bits & 1:
                raise UnsupportedError("UNSUPPORTED_ENCRYPTED_ZIP")
            safe_path(info.filename)
            require(not info.is_dir() and not stat.S_ISLNK(info.external_attr >> 16), "BASELINE_INTEGRITY_FAILED")
            require(info.file_size <= MAX_ENTRY, "BASELINE_INTEGRITY_FAILED")
            require(info.file_size <= max(1024 * 1024, info.compress_size * 200), "BASELINE_INTEGRITY_FAILED")
        return {info.filename: zf.read(info) for info in infos}


def verify_manifest_and_tables(files: dict[str, bytes]) -> tuple[dict, dict[str, tuple[list[str], list[dict[str, str]]]]]:
    require("manifest.json" in files, "BASELINE_INTEGRITY_FAILED")
    manifest = json_doc(files["manifest.json"])
    if manifest.get("schema_version") != 2 or manifest.get("layout_version") != 2:
        raise UnsupportedError("UNSUPPORTED_EXPORT_SCHEMA")
    for req in REQUIRED_BASE + REQUIRED_V2:
        require(req in files, "BASELINE_INTEGRITY_FAILED")
    file_list = manifest.get("files")
    require(isinstance(file_list, list), "BASELINE_INTEGRITY_FAILED")
    indexed: set[str] = set()
    tables: dict[str, tuple[list[str], list[dict[str, str]]]] = {}
    for entry in file_list:
        require(isinstance(entry, dict), "BASELINE_INTEGRITY_FAILED")
        path = entry.get("path")
        safe_path(path)
        require(path not in indexed and path != "manifest.json", "BASELINE_INTEGRITY_FAILED")
        indexed.add(path)
        require(path in files, "BASELINE_INTEGRITY_FAILED")
        blob = files[path]
        require(type(entry.get("bytes")) is int and entry["bytes"] == len(blob), "BASELINE_INTEGRITY_FAILED")
        require(entry.get("sha256") == hashlib.sha256(blob).hexdigest(), "BASELINE_INTEGRITY_FAILED")
        if path.endswith(".csv"):
            header, rows = csv_rows(blob)
            tables[path] = (header, rows)
            require(type(entry.get("rows")) is int and entry["rows"] == len(rows), "BASELINE_INTEGRITY_FAILED")
    require(indexed == set(files) - {"manifest.json"}, "BASELINE_INTEGRITY_FAILED")
    rng = manifest.get("range", {})
    require(isinstance(rng, dict) and parse_utc(rng["start_utc"]) <= parse_utc(rng["end_utc"]), "BASELINE_INTEGRITY_FAILED")
    return manifest, tables


def verify_expectation(
    manifest: dict,
    tables: dict[str, tuple[list[str], list[dict[str, str]]]],
    expectation: dict | None,
) -> dict:
    if expectation is None:
        return {"status": "NOT_VERIFIED", "code": "INDEPENDENT_EXPECTATION_MISSING"}
    e = expectation
    require(e.get("schema_version") == 1, "EXPECTATION_SCHEMA")
    require(type(e.get("enrollmentId")) is int and e["enrollmentId"] > 0, "EXPECTATION_ENROLLMENT")
    require(isinstance(e.get("participant"), str) and bool(e["participant"]), "EXPECTATION_PARTICIPANT")
    require(manifest.get("participant") == e["participant"], "UNEXPECTED_PARTICIPANT")
    actual_sessions = {s["session_id"] for s in manifest.get("sessions", [])}
    require(actual_sessions == set(e.get("sessionIds", [])), "UNEXPECTED_SESSION_SET")
    actual_devices = manifest.get("devices", [])
    expected_devices = e.get("devices", [])
    require(len(actual_devices) == len(expected_devices), "UNEXPECTED_DEVICE_SET")
    remaining = list(actual_devices)
    for want in expected_devices:
        found = [i for i, act in enumerate(remaining) if all(act.get(k) == v for k, v in want.items())]
        require(len(found) == 1, "UNEXPECTED_DEVICE_IDENTITY")
        remaining.pop(found[0])
    forbidden = e.get("forbidden", {})
    require(manifest.get("participant") not in forbidden.get("participants", []), "FORBIDDEN_PARTICIPANT")
    require(not actual_sessions.intersection(forbidden.get("sessionIds", [])), "FORBIDDEN_SESSION")
    serials = {v for d in actual_devices for v in (d.get("serial"), d.get("mac")) if v}
    require(not serials.intersection(forbidden.get("deviceSerials", [])), "FORBIDDEN_DEVICE")
    ring_stream_tables = {"xalgo/raw_ppg_acc.csv", "xalgo/stream_features_v2.csv"}
    for path, (_, rows) in tables.items():
        for row in rows:
            if row.get("device_serial"):
                require(row["device_serial"] in serials, "ROW_FOREIGN_DEVICE")
            if path not in ring_stream_tables and row.get("session_id"):
                require(row["session_id"] in actual_sessions, "ROW_FOREIGN_SESSION")
    return {"status": "PASS", "code": "OBSERVABLE_IDENTITIES_MATCH_INDEPENDENT_EXPECTATION"}


def decode_waveform_frames(blob: bytes) -> list[tuple[int, bytes]]:
    offset = 0
    records: list[tuple[int, bytes]] = []
    while offset < len(blob):
        require(len(blob) - offset >= 12, "BASELINE_INTEGRITY_FAILED")
        host_ms, size = struct.unpack_from("<QI", blob, offset)
        offset += 12
        require(size <= len(blob) - offset, "BASELINE_INTEGRITY_FAILED")
        records.append((host_ms, blob[offset : offset + size]))
        offset += size
    return records


def decode_raw_acc_points(blob: bytes) -> set[tuple[int, int, int, int]]:
    """Decode both 495-byte legacy RAW v1 and 695-byte Apollo R18 v2/v3 frames."""
    points: set[tuple[int, int, int, int]] = set()
    for _, payload in decode_waveform_frames(blob):
        if len(payload) == 495 and payload[0] == 1:
            anchor = struct.unpack_from("<I", payload, 7)[0]
            count = payload[16]
            if count <= 25 and payload[17] <= 2 and anchor >= 1_577_836_800:
                for i in range(count):
                    ax, ay, az = struct.unpack_from("<hhh", payload, 320 + 6 * i)
                    points.add((anchor * 1000 + 40 * i, ax, ay, az))
        elif len(payload) == 695 and payload[0] == 0 and payload[1] == 2:
            anchor = struct.unpack_from("<I", payload, 8)[0]
            count = payload[17]
            temps = payload[18]
            flags = payload[19]
            if count <= 25 and temps <= 2 and (flags & 0xF0) == 0 and anchor >= 1_577_836_800:
                for i in range(count):
                    ax, ay, az = struct.unpack_from("<hhh", payload, 521 + 6 * i)
                    points.add((anchor * 1000 + 40 * i, ax, ay, az))
    return points


def check_cross_ring_isolation(
    manifest: dict,
    tables: dict[str, tuple[list[str], list[dict[str, str]]]],
) -> list[str]:
    codes: list[str] = []
    _, sample_rows = tables["samples_all.csv"]

    oura_hr_ts = {r["ts_utc"] for r in sample_rows if r.get("ring_type") == "OURA" and r.get("metric") == "HR"}
    oura_temp_ts = {r["ts_utc"] for r in sample_rows if r.get("ring_type") == "OURA" and r.get("metric") == "SKIN_TEMP"}
    xalgo_hr_rows = [r for r in sample_rows if r.get("ring_type") == "XALGO" and r.get("metric") == "HR"]
    xalgo_spo2_rows = [r for r in sample_rows if r.get("ring_type") == "XALGO" and r.get("metric") == "SPO2_PCT"]
    xalgo_temp_rows = [r for r in sample_rows if r.get("ring_type") == "XALGO" and r.get("metric") == "SKIN_TEMP"]
    xalgo_hr_ts = {r["ts_utc"] for r in xalgo_hr_rows}
    xalgo_temp_ts = {r["ts_utc"] for r in xalgo_temp_rows}

    if "oura/hr_ibi.csv" in tables:
        _, rows = tables["oura/hr_ibi.csv"]
        for r in rows:
            ts = r.get("ts_utc", "")
            if ts not in oura_hr_ts and (ts in xalgo_hr_ts or not oura_hr_ts):
                codes.append("OURA_CSV_CONTAINS_XALGO_DATA")
                break
    if "oura/temperature.csv" in tables and "OURA_CSV_CONTAINS_XALGO_DATA" not in codes:
        _, rows = tables["oura/temperature.csv"]
        for r in rows:
            ts = r.get("ts_utc", "")
            if ts not in oura_temp_ts and (ts in xalgo_temp_ts or not oura_temp_ts):
                codes.append("OURA_CSV_CONTAINS_XALGO_DATA")
                break

    for expected_rows, path in (
        (xalgo_hr_rows, "xalgo/hr.csv"),
        (xalgo_spo2_rows, "xalgo/spo2.csv"),
        (xalgo_temp_rows, "xalgo/temperature.csv"),
    ):
        if expected_rows and path in tables:
            _, actual_rows = tables[path]
            if len(actual_rows) == 0:
                if "XALGO_EXPORT_CSV_SILENTLY_DROPPED" not in codes:
                    codes.append("XALGO_EXPORT_CSV_SILENTLY_DROPPED")

    for doc in manifest.get("sessions", []):
        skin_path = f"{doc['dir']}/own_ring/skin_temp.csv"
        if skin_path in tables:
            _, rows = tables[skin_path]
            if any(r.get("metric") == "CORE_TEMP" or (r.get("metric") and r.get("metric") != "SKIN_TEMP") for r in rows):
                if "CORE_TEMP_POLLUTES_SKIN_TEMP" not in codes:
                    codes.append("CORE_TEMP_POLLUTES_SKIN_TEMP")
    return codes


def evaluate(
    zip_blob: bytes,
    *,
    expectation: dict | None = None,
    min_ppg_hz: float = 20.0,
    max_temp_interval_s: float = 2.0,
    max_hr1hz_interval_s: float = 2.0,
) -> dict:
    report: dict = {
        "schema_version": 1,
        "status": "FAIL",
        "code": None,
        "codes": [],
        "checks": {},
        "streams": {},
    }
    fail_codes: list[str] = []

    def add_code(target: list[str], code: str) -> None:
        if code not in target:
            target.append(code)
        if code not in fail_codes:
            fail_codes.append(code)

    try:
        files = load_zip_memory(zip_blob)
        manifest, tables = verify_manifest_and_tables(files)
        report["checks"]["package_integrity"] = {"status": "PASS"}
        identity = verify_expectation(manifest, tables, expectation)
        report["checks"]["identity_scope"] = identity

        iso_codes = check_cross_ring_isolation(manifest, tables)
        for c in iso_codes:
            add_code([], c)
        report["checks"]["cross_ring_isolation"] = {
            "status": "FAIL" if iso_codes else "PASS",
            "codes": iso_codes,
        }

        sessions = manifest.get("sessions", [])
        decode_status_rows = tables["xalgo/firmware_decode_status.csv"][1] if "xalgo/firmware_decode_status.csv" in tables else []
        has_decode_status_reason = any(bool(r.get("status", "").strip()) for r in decode_status_rows)
        _, sample_rows = tables["samples_all.csv"]
        feat_rows = tables["xalgo/stream_features_v2.csv"][1] if "xalgo/stream_features_v2.csv" in tables else []

        # Collect session metadata, slice manifests, and unavailable_streams consistency
        session_objs: list[tuple[dict, dict, dict]] = []
        for doc in sessions:
            d = doc["dir"]
            sj = json_doc(files[f"{d}/session.json"])["session"]
            sl = json_doc(files[f"{d}/slice_manifest.json"])
            session_objs.append((doc, sj, sl))
            unavailable = sl.get("unavailable_streams", {})
            for rel, stats in sl.get("streams", {}).items():
                if stats.get("rows", 0) > 0 and rel in unavailable:
                    add_code([], "NONEMPTY_STREAM_MARKED_UNAVAILABLE")

        # ------------------------------------------------------------------
        # 1. PPG (25 Hz)
        # ------------------------------------------------------------------
        ppg_codes: list[str] = []
        ppg_status = "PASS"
        has_raw_waveforms = any(
            p.startswith("xalgo/waveform/sleep_raw/") and len(files[p]) > 0 for p in files
        )
        raw_pkt_rows = tables["xalgo/raw_packets.csv"][1] if "xalgo/raw_packets.csv" in tables else []
        if "xalgo/raw_ppg_acc.csv" not in tables:
            add_code(ppg_codes, "PPG_RAW_COLUMNS_MISSING")
        else:
            ppg_hdr, ppg_rows = tables["xalgo/raw_ppg_acc.csv"]
            if not set(PPG_REQUIRED_COLS).issubset(set(ppg_hdr)):
                add_code(ppg_codes, "PPG_RAW_COLUMNS_MISSING")
            elif not ppg_rows:
                if (has_raw_waveforms or raw_pkt_rows) and not decode_status_rows:
                    add_code(ppg_codes, "PPG_DECODE_FAILURE_UNACCOUNTED")
                elif decode_status_rows or any(
                    "own_ring/acc_raw.csv" in sl.get("unavailable_streams", {}) for _, _, sl in session_objs
                ):
                    ppg_status = "MISSING_EXPLAINED"
                else:
                    add_code(ppg_codes, "EMPTY_STREAM_WITHOUT_REASON")
            else:
                # Check 5 optical channels not all zero/constant
                all_const = True
                for col in PPG_OPTICAL_COLS:
                    vals = {r[col].strip() for r in ppg_rows}
                    if len(vals) > 1 or (vals and vals != {"0"}):
                        if len(vals) > 1:
                            all_const = False
                            break
                if all_const:
                    add_code(ppg_codes, "PPG_ALL_CONSTANT_OR_ZERO")

                # Check drop_count, sample_index continuity, and effective rate
                by_sess: dict[str, list[dict[str, str]]] = {}
                for r in ppg_rows:
                    dc = parse_int16(r.get("drop_count", "0"))
                    if dc is not None and dc > 0:
                        add_code(ppg_codes, "PPG_CONTINUITY_OR_RATE_BELOW_THRESHOLD")
                    by_sess.setdefault(r.get("session_id", ""), []).append(r)
                for s_rows in by_sess.values():
                    indices = [int(r["sample_index"]) for r in s_rows if INT_RE.fullmatch(r.get("sample_index", "").strip())]
                    if len(indices) >= 2:
                        if any(indices[i] != indices[i - 1] + 1 for i in range(1, len(indices))):
                            add_code(ppg_codes, "PPG_CONTINUITY_OR_RATE_BELOW_THRESHOLD")
                    ts_list = [parse_utc(r["ts_utc"]) for r in s_rows]
                    if len(ts_list) >= 2:
                        span = max(ts_list) - min(ts_list)
                        if span >= 1.0 and (len(ts_list) / span) < min_ppg_hz:
                            add_code(ppg_codes, "PPG_CONTINUITY_OR_RATE_BELOW_THRESHOLD")
        if ppg_codes:
            ppg_status = "FAIL"
        report["streams"]["ppg"] = {"status": ppg_status, "codes": ppg_codes}

        # ------------------------------------------------------------------
        # 2. ACC (25 Hz raw int16 + 495B/695B waveform provenance)
        # ------------------------------------------------------------------
        acc_codes: list[str] = []
        acc_status = "PASS"
        # Check acc_x_lsb / acc_y_lsb / acc_z_lsb in xalgo/raw_ppg_acc.csv (Section 5.1 #1)
        if "xalgo/raw_ppg_acc.csv" in tables:
            ph, prows = tables["xalgo/raw_ppg_acc.csv"]
            if {"acc_x_lsb", "acc_y_lsb", "acc_z_lsb"}.issubset(set(ph)):
                for r in prows:
                    if any(parse_int16(r[c]) is None for c in ("acc_x_lsb", "acc_y_lsb", "acc_z_lsb")):
                        add_code(acc_codes, "ACC_INVALID_INT16")
                        break

        acc_has_data = False
        acc_explained = False
        for doc, sj, sl in session_objs:
            d = doc["dir"]
            acc_path = f"{d}/own_ring/acc_raw.csv"
            unavail = sl.get("unavailable_streams", {})
            _, acc_rows = tables[acc_path] if acc_path in tables else ([], [])
            raw_acc_src = sj.get("raw_acc_source")

            if not acc_rows:
                if raw_acc_src == "REALTIME_RAW_25HZ":
                    add_code(acc_codes, "ACC_METADATA_CONTRADICTION")
                if (
                    "own_ring/acc_raw.csv" in unavail
                    and isinstance(unavail["own_ring/acc_raw.csv"], str)
                    and unavail["own_ring/acc_raw.csv"]
                ) or has_decode_status_reason:
                    acc_explained = True
                elif not acc_codes:
                    add_code(acc_codes, "EMPTY_STREAM_WITHOUT_REASON")
                continue

            acc_has_data = True
            if raw_acc_src != "REALTIME_RAW_25HZ":
                add_code(acc_codes, "ACC_METADATA_CONTRADICTION")

            parsed_xyz: list[tuple[int, int, int, int]] = []
            for r in acc_rows:
                ix, iy, iz = parse_int16(r.get("x", "")), parse_int16(r.get("y", "")), parse_int16(r.get("z", ""))
                if ix is None or iy is None or iz is None:
                    add_code(acc_codes, "ACC_INVALID_INT16")
                    break
                parsed_xyz.append((round(parse_utc(r["ts_utc"]) * 1000), ix, iy, iz))

            if len(parsed_xyz) >= 2 and all(x == 0 and y == 0 and z == 0 for _, x, y, z in parsed_xyz):
                add_code(acc_codes, "ACC_ALL_ZERO_FLATLINE")

            # Verify every acc_raw.csv point against 495B/695B XALGO_SLEEP_RAW .bin frames
            raw_points: set[tuple[int, int, int, int]] = set()
            wref_path = f"{d}/own_ring/waveform_refs.csv"
            if wref_path in tables:
                for ref in tables[wref_path][1]:
                    if ref.get("kind") == "XALGO_SLEEP_RAW" and ref.get("file") in files:
                        raw_points |= decode_raw_acc_points(files[ref["file"]])
            if parsed_xyz and any(pt not in raw_points for pt in parsed_xyz):
                add_code(acc_codes, "ACC_ROW_HAS_NO_DOCUMENTED_RAW_SOURCE")

        if acc_codes:
            acc_status = "FAIL"
        elif not acc_has_data:
            if acc_explained:
                acc_status = "MISSING_EXPLAINED"
            else:
                add_code(acc_codes, "EMPTY_STREAM_WITHOUT_REASON")
                acc_status = "FAIL"
        report["streams"]["acc"] = {"status": acc_status, "codes": acc_codes}

        # ------------------------------------------------------------------
        # 3. 1 Hz Skin Temperature + Heat Flux
        # ------------------------------------------------------------------
        temp_codes: list[str] = []
        temp_status = "PASS"
        raw_temp_rows = tables["xalgo/raw_temperature.csv"][1] if "xalgo/raw_temperature.csv" in tables else []
        session_skin_rows: list[dict[str, str]] = []
        for doc, _, _ in session_objs:
            sp = f"{doc['dir']}/own_ring/skin_temp.csv"
            if sp in tables:
                session_skin_rows.extend(tables[sp][1])

        def check_temp_val(val_str: str) -> None:
            v = parse_float(val_str)
            if v is None or v == 0.0 or abs(v - (-327.68)) < 1e-6 or not (20.0 <= v <= 45.0):
                add_code(temp_codes, "TEMP_SENTINEL_OR_OUT_OF_RANGE")

        for r in raw_temp_rows:
            check_temp_val(r.get("skin_temp_c", ""))
            if parse_float(r.get("heat_flux_adc_raw", "")) is None or parse_float(r.get("heat_flux_uv", "")) is None:
                add_code(temp_codes, "TEMP_HEAT_FLUX_MISSING")

        for r in session_skin_rows:
            if r.get("metric") == "SKIN_TEMP":
                check_temp_val(r.get("temp_c", ""))

        if raw_temp_rows:
            ts_list = sorted(parse_utc(r["ts_utc"]) for r in raw_temp_rows)
            if len(ts_list) >= 2:
                deltas = [ts_list[i] - ts_list[i - 1] for i in range(1, len(ts_list)) if ts_list[i] > ts_list[i - 1]]
                if deltas and statistics.median(deltas) > max_temp_interval_s:
                    add_code(temp_codes, "TEMP_RATE_BELOW_1HZ")
        elif session_skin_rows:
            # raw_temperature.csv is empty while only low-rate skin_temp.csv exists
            ts_list = sorted(parse_utc(r["ts_utc"]) for r in session_skin_rows)
            if len(ts_list) >= 2:
                deltas = [ts_list[i] - ts_list[i - 1] for i in range(1, len(ts_list)) if ts_list[i] > ts_list[i - 1]]
                if deltas and statistics.median(deltas) > max_temp_interval_s:
                    add_code(temp_codes, "TEMP_RATE_BELOW_1HZ")
            else:
                add_code(temp_codes, "TEMP_RATE_BELOW_1HZ")
        else:
            if decode_status_rows:
                temp_status = "MISSING_EXPLAINED"
            else:
                add_code(temp_codes, "EMPTY_STREAM_WITHOUT_REASON")
        if temp_codes:
            temp_status = "FAIL"
        report["streams"]["skin_temp"] = {"status": temp_status, "codes": temp_codes}

        # ------------------------------------------------------------------
        # 4. HR (normal) & HR_1HZ (incorporating Section 5.1 #2 and #3)
        # ------------------------------------------------------------------
        hr_codes: list[str] = []
        hr_status = "PASS"
        hr1hz_codes: list[str] = []
        hr1hz_status = "PASS"

        # Build seq=2 lookup and check PR_EX(18) exported samples from samples_all.csv (Section 5.1 #2 & #3)
        has_seq_col = "seq" in tables["samples_all.csv"][0]
        seq2_hr_pairs: set[tuple[str, float]] = set()
        exported_pr_ex_ts: set[str] = set()
        for r in sample_rows:
            if r.get("ring_type") == "XALGO" and r.get("metric") == "HR":
                v = parse_float(r.get("value", ""))
                if v is None or not (20.0 <= v <= 250.0):
                    add_code(hr_codes, "HR_VALUE_OUT_OF_RANGE")
                else:
                    seq_val = r.get("seq", "").strip() if has_seq_col else ""
                    ts_str = r["ts_utc"].strip()
                    if seq_val == "2":
                        seq2_hr_pairs.add((ts_str, round(v, 4)))
                        q_val = parse_float(r.get("quality", ""))
                        if q_val is not None and q_val == 0.0:
                            add_code(hr1hz_codes, "HR1HZ_UNFILTERED_BAD_QUALITY")
                    is_pr_ex = seq_val == "118"
                    if not is_pr_ex and r.get("extra_json"):
                        try:
                            is_pr_ex = json.loads(r["extra_json"]).get("feat_type") == 18
                        except json.JSONDecodeError:
                            is_pr_ex = False
                    if is_pr_ex:
                        exported_pr_ex_ts.add(ts_str)

        # Build PR_EX(18) good/bad state timestamps from stream_features_v2.csv (Section 5.1 #3).
        # Unexported PR_EX end-states in stream_features_v2.csv must NOT fail normal seq=2 hr_1hz.csv rows;
        # only flag when a bad PR_EX record actually leaked into exported samples (seq=118 / feat_type=18).
        bad_pr_ex_ts: set[str] = set()
        good_pr_ex_ts: set[str] = set()
        for fr in feat_rows:
            if fr.get("feature_type", "").strip() == "18":
                raw_json = fr.get("record_fields_raw_json", "")
                try:
                    fields = json.loads(raw_json) if raw_json else {}
                except json.JSONDecodeError:
                    fields = {}
                ts_str = fr.get("timestamp_utc", "").strip()
                if not ts_str:
                    continue
                if fields.get("meas_state") == 2 and fields.get("tier") in (1, 2):
                    good_pr_ex_ts.add(ts_str)
                else:
                    bad_pr_ex_ts.add(ts_str)
        if any(ts in bad_pr_ex_ts and ts not in good_pr_ex_ts for ts in exported_pr_ex_ts):
            add_code(hr1hz_codes, "HR1HZ_UNFILTERED_BAD_QUALITY")

        hr_has_data = False
        hr1hz_has_data = False
        hr1hz_explained = False
        for doc, _, sl in session_objs:
            d = doc["dir"]
            unavail = sl.get("unavailable_streams", {})
            if f"{d}/own_ring/hr.csv" in tables:
                _, hrows = tables[f"{d}/own_ring/hr.csv"]
                if hrows:
                    hr_has_data = True
                for r in hrows:
                    v = parse_float(r.get("hr_bpm", ""))
                    if v is None or not (20.0 <= v <= 250.0):
                        add_code(hr_codes, "HR_VALUE_OUT_OF_RANGE")

            if f"{d}/own_ring/hr_1hz.csv" in tables:
                _, h1rows = tables[f"{d}/own_ring/hr_1hz.csv"]
                if not h1rows:
                    if (
                        "own_ring/hr_1hz.csv" in unavail
                        and isinstance(unavail["own_ring/hr_1hz.csv"], str)
                        and unavail["own_ring/hr_1hz.csv"]
                    ) or has_decode_status_reason:
                        hr1hz_explained = True
                    else:
                        add_code(hr1hz_codes, "EMPTY_STREAM_WITHOUT_REASON")
                else:
                    hr1hz_has_data = True
                    ts_list: list[float] = []
                    for r in h1rows:
                        v = parse_float(r.get("hr_bpm", ""))
                        if v is None or not (20.0 <= v <= 250.0):
                            add_code(hr1hz_codes, "HR_VALUE_OUT_OF_RANGE")
                            continue
                        ts_str = r["ts_utc"].strip()
                        ts_list.append(parse_utc(ts_str))
                        q = parse_float(r.get("quality", ""))
                        if q is not None and q == 0.0:
                            add_code(hr1hz_codes, "HR1HZ_UNFILTERED_BAD_QUALITY")
                        if has_seq_col and (ts_str, round(v, 4)) not in seq2_hr_pairs:
                            add_code(hr1hz_codes, "HR1HZ_MASQUERADED_BY_LOW_RATE")
                    if len(ts_list) >= 2:
                        ts_list.sort()
                        deltas = [ts_list[i] - ts_list[i - 1] for i in range(1, len(ts_list)) if ts_list[i] > ts_list[i - 1]]
                        if deltas and statistics.median(deltas) > max_hr1hz_interval_s:
                            add_code(hr1hz_codes, "HR1HZ_MASQUERADED_BY_LOW_RATE")

        if hr_codes:
            hr_status = "FAIL"
        elif not hr_has_data:
            hr_status = "MISSING_EXPLAINED" if decode_status_rows else "FAIL"
            if hr_status == "FAIL":
                add_code(hr_codes, "EMPTY_STREAM_WITHOUT_REASON")
        report["streams"]["hr"] = {"status": hr_status, "codes": hr_codes}

        if hr1hz_codes:
            hr1hz_status = "FAIL"
        elif not hr1hz_has_data:
            if hr1hz_explained:
                hr1hz_status = "MISSING_EXPLAINED"
            else:
                add_code(hr1hz_codes, "EMPTY_STREAM_WITHOUT_REASON")
                hr1hz_status = "FAIL"
        report["streams"]["hr_1hz"] = {"status": hr1hz_status, "codes": hr1hz_codes}

        # ------------------------------------------------------------------
        # 5. SpO2 (value range, SQI 0-1000 -> 0-100 scaling, session slice)
        # ------------------------------------------------------------------
        spo2_codes: list[str] = []
        spo2_status = "PASS"
        xalgo_spo2_samples = [r for r in sample_rows if r.get("ring_type") == "XALGO" and r.get("metric") == "SPO2_PCT"]
        sample_spo2_by_ts: dict[str, dict[str, str]] = {}
        for r in xalgo_spo2_samples:
            v = parse_float(r.get("value", ""))
            if v is None or not (1.0 <= v <= 100.0):
                add_code(spo2_codes, "SPO2_VALUE_OUT_OF_RANGE")
            q = parse_float(r.get("quality", ""))
            if q is not None and not (0.0 <= q <= 100.0):
                add_code(spo2_codes, "SPO2_SQI_SCALE_OR_BOUNDS_ERROR")
            sample_spo2_by_ts[r["ts_utc"].strip()] = r

        if "xalgo/spo2.csv" in tables:
            for r in tables["xalgo/spo2.csv"][1]:
                v = parse_float(r.get("value", ""))
                if v is None or not (1.0 <= v <= 100.0):
                    add_code(spo2_codes, "SPO2_VALUE_OUT_OF_RANGE")

        # Cross-check SPO2_EX(27) raw spo2_sqi against samples_all.csv quality
        for fr in feat_rows:
            if fr.get("feature_type", "").strip() == "27":
                ts_str = fr.get("timestamp_utc", "").strip()
                raw_json = fr.get("record_fields_raw_json", "")
                try:
                    fields = json.loads(raw_json) if raw_json else {}
                except json.JSONDecodeError:
                    fields = {}
                raw_sqi = fields.get("spo2_sqi")
                if isinstance(raw_sqi, int) and ts_str in sample_spo2_by_ts:
                    q_text = sample_spo2_by_ts[ts_str].get("quality", "").strip()
                    if raw_sqi > 1000 or raw_sqi < 0:
                        if q_text != "":
                            add_code(spo2_codes, "SPO2_SQI_SCALE_OR_BOUNDS_ERROR")
                    else:
                        q_val = parse_float(q_text)
                        if q_val is None or int(q_val) != raw_sqi // 10:
                            add_code(spo2_codes, "SPO2_SQI_SCALE_OR_BOUNDS_ERROR")

        # Check session slice presence & value range
        for doc, _, sl in session_objs:
            d = doc["dir"]
            lo, hi = parse_utc(sl["window_start_utc"]), parse_utc(sl["window_end_utc"])
            in_window = [r for r in xalgo_spo2_samples if lo <= parse_utc(r["ts_utc"]) <= hi]
            slice_path = f"{d}/own_ring/spo2.csv"
            if slice_path in tables:
                srows = tables[slice_path][1]
                for r in srows:
                    v = parse_float(r.get("spo2_pct", ""))
                    if v is None or not (1.0 <= v <= 100.0):
                        add_code(spo2_codes, "SPO2_VALUE_OUT_OF_RANGE")
                if in_window and not srows:
                    add_code(spo2_codes, "SPO2_SESSION_SLICE_MISSING")
            elif in_window:
                add_code(spo2_codes, "SPO2_SESSION_SLICE_MISSING")

        if spo2_codes:
            spo2_status = "FAIL"
        elif not xalgo_spo2_samples:
            spo2_status = "MISSING_EXPLAINED" if decode_status_rows else "FAIL"
            if spo2_status == "FAIL":
                add_code(spo2_codes, "EMPTY_STREAM_WITHOUT_REASON")
        report["streams"]["spo2"] = {"status": spo2_status, "codes": spo2_codes}

        # ------------------------------------------------------------------
        # Overall verdict
        # ------------------------------------------------------------------
        report["codes"] = fail_codes
        if fail_codes:
            report["status"] = "FAIL"
            report["code"] = fail_codes[0]
        elif identity["status"] == "NOT_VERIFIED" or any(
            s["status"] == "MISSING_EXPLAINED" for s in report["streams"].values()
        ):
            report["status"] = "NOT_VERIFIED"
            report["code"] = (
                "MISSING_EXPLAINED"
                if any(s["status"] == "MISSING_EXPLAINED" for s in report["streams"].values())
                else identity["code"]
            )
        else:
            report["status"] = "PASS"
            report["code"] = "ALL_CHECKS_PASSED"

    except UnsupportedError as exc:
        report["status"] = "UNSUPPORTED"
        report["code"] = str(exc)
        report["codes"] = [str(exc)]
    except FailError as exc:
        report["status"] = "FAIL"
        report["code"] = str(exc)
        report["codes"] = [str(exc)]
    except (
        ValueError,
        KeyError,
        TypeError,
        AttributeError,
        IndexError,
        OverflowError,
        UnicodeError,
        csv.Error,
        zipfile.BadZipFile,
        zlib.error,
        RuntimeError,
    ):
        report["status"] = "FAIL"
        report["code"] = "BASELINE_INTEGRITY_FAILED"
        report["codes"] = ["BASELINE_INTEGRITY_FAILED"]
    return report


def has_inline_key_arg(argv: list[str]) -> bool:
    for arg in argv:
        if arg in INLINE_KEY_FLAGS or any(arg.startswith(f + "=") for f in INLINE_KEY_FLAGS):
            return True
    return False


def extract_report_path_early(argv: list[str]) -> Path | None:
    for i, arg in enumerate(argv):
        if arg == "--report" and i + 1 < len(argv):
            return Path(argv[i + 1])
        if arg.startswith("--report="):
            return Path(arg.split("=", 1)[1])
    return None


def write_report(path: Path, report: dict) -> bool:
    try:
        with path.open("x", encoding="utf-8") as handle:
            json.dump(report, handle, indent=2, sort_keys=True)
            handle.write("\n")
        return True
    except OSError:
        return False


def main(argv: list[str] | None = None) -> int:
    raw_argv = list(sys.argv[1:] if argv is None else argv)
    if has_inline_key_arg(raw_argv):
        report = {
            "schema_version": 1,
            "status": "FAIL",
            "code": "KEY_CLI_ARG_REJECTED",
            "codes": ["KEY_CLI_ARG_REJECTED"],
            "checks": {},
            "streams": {},
        }
        rpath = extract_report_path_early(raw_argv)
        if rpath is not None and not rpath.exists():
            write_report(rpath, report)
        print("FAIL KEY_CLI_ARG_REJECTED", file=sys.stderr)
        return EXIT["FAIL"]

    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("package", type=Path, help=".rce (AES-256-GCM) or synthetic plaintext .zip")
    parser.add_argument("--expectation", type=Path, help="independent test expectation JSON")
    parser.add_argument("--report", type=Path, required=True, help="redacted JSON report path (refuses overwrite)")
    key_group = parser.add_mutually_exclusive_group()
    key_group.add_argument("--key-stdin", action="store_true", help="read one base64url key line from stdin")
    key_group.add_argument("--test-key-file", type=Path, help="explicit synthetic-test key file only")
    parser.add_argument("--min-ppg-hz", type=float, default=20.0)
    parser.add_argument("--max-temp-interval-s", type=float, default=2.0)
    parser.add_argument("--max-hr1hz-interval-s", type=float, default=2.0)
    args = parser.parse_args(raw_argv)

    report: dict = {"schema_version": 1, "status": "FAIL", "code": None, "codes": [], "checks": {}, "streams": {}}
    try:
        inputs = {x.resolve() for x in (args.package, args.expectation, args.test_key_file) if x is not None}
        require(not args.report.exists() and args.report.resolve() not in inputs, "REPORT_OUTPUT_EXISTS_OR_ALIASES_INPUT")
        require(args.package.is_file() and args.package.stat().st_size <= MAX_PACKAGE, "BASELINE_INTEGRITY_FAILED")
        blob = args.package.read_bytes()
        if args.package.suffix.lower() == ".rce" or blob.startswith(b"RCE"):
            if args.key_stdin:
                key_text = sys.stdin.readline(4096)
            elif args.test_key_file:
                require(args.test_key_file.stat().st_size <= 4096, "INVALID_KEY_LENGTH")
                key_text = args.test_key_file.read_text(encoding="utf-8")
            else:
                require(sys.stdin.isatty(), "INTERACTIVE_KEY_REQUIRES_TTY_OR_SECURE_STDIN")
                with warnings.catch_warnings():
                    warnings.simplefilter("error", getpass.GetPassWarning)
                    try:
                        key_text = getpass.getpass("Research key (hidden): ")
                    except getpass.GetPassWarning:
                        raise FailError("SECURE_KEY_PROMPT_UNAVAILABLE") from None
            blob = decrypt_rce_memory(blob, key_text)
            del key_text

        expectation = None
        if args.expectation is not None:
            require(args.expectation.is_file() and args.expectation.stat().st_size <= 1024 * 1024, "EXPECTATION_SCHEMA")
            expectation = json_doc(args.expectation.read_bytes())

        report = evaluate(
            blob,
            expectation=expectation,
            min_ppg_hz=args.min_ppg_hz,
            max_temp_interval_s=args.max_temp_interval_s,
            max_hr1hz_interval_s=args.max_hr1hz_interval_s,
        )
    except UnsupportedError as exc:
        report.update(status="UNSUPPORTED", code=str(exc), codes=[str(exc)])
    except FailError as exc:
        report.update(status="FAIL", code=str(exc), codes=[str(exc)])
    except (OSError, ValueError, TypeError, EOFError, KeyboardInterrupt):
        report.update(status="FAIL", code="INPUT_OR_KEY_UNAVAILABLE", codes=["INPUT_OR_KEY_UNAVAILABLE"])

    if not write_report(args.report, report):
        print("FAIL REPORT_OUTPUT_UNAVAILABLE", file=sys.stderr)
        return EXIT["FAIL"]
    print(report["status"])
    return EXIT[report["status"]]


if __name__ == "__main__":
    sys.exit(main())
