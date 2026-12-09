#!/usr/bin/env python3
"""Read-only RCE v1 / test ZIP acceptance. Decryption stays in memory.

Independent expectation JSON (synthetic example):
{"schema_version":1,"enrollmentId":1,"participant":"SYNTHETIC-A",
 "sessionIds":["synthetic-session"],"deviceIds":[1],
 "devices":[{"ring_type":"XALGO","serial":"SYNTHETIC-RING"}],
 "forbidden":{"participants":["SYNTHETIC-B"],"sessionIds":[],"deviceSerials":[]}}

The current app schema omits enrollmentId and numeric deviceId. Those boundaries
remain NOT_VERIFIED even when all observable identities match the expectation.
No package self-declaration can establish provenance of otherwise unlabelled rows.
Exit codes: 0 PASS, 1 FAIL, 2 NOT_VERIFIED, 3 UNSUPPORTED.
"""
from __future__ import annotations

import argparse
import base64
import csv
import getpass
import hashlib
import importlib.util
import io
import json
import math
import re
import stat
import struct
import sys
import warnings
import zipfile
import zlib
from datetime import datetime, timezone
from pathlib import Path

TOOLS = Path(__file__).resolve().parents[1]
_spec = importlib.util.spec_from_file_location("ring_acceptance_legacy_check", TOOLS / "check_export.py")
legacy = importlib.util.module_from_spec(_spec)
sys.modules[_spec.name] = legacy
_spec.loader.exec_module(legacy)

STREAMS = {"hr_1hz": "own_ring/hr_1hz.csv", "acc_raw": "own_ring/acc_raw.csv"}
MARK_STATES = {"NOT_SENT", "PENDING", "ACKED", "CONFIRMED", "FAILED"}
EXIT = {"PASS": 0, "FAIL": 1, "NOT_VERIFIED": 2, "UNSUPPORTED": 3}
MAX_PACKAGE = 256 * 1024 * 1024
MAX_ENTRY = 64 * 1024 * 1024
MAX_TOTAL = 256 * 1024 * 1024
MAX_FILES = 4096


class Invalid(Exception):
    """Only fixed, non-sensitive reason codes may be raised."""


class Unsupported(Exception):
    pass


def require(ok, code):
    if not ok:
        raise Invalid(code)


def unique_object(pairs):
    out = {}
    for key, value in pairs:
        require(key not in out, "DUPLICATE_JSON_KEY")
        out[key] = value
    return out


def json_doc(blob):
    return json.loads(blob, object_pairs_hook=unique_object,
                      parse_constant=lambda _: (_ for _ in ()).throw(Invalid("NONFINITE_JSON")))


def utc(value):
    require(isinstance(value, str), "INVALID_TIMESTAMP")
    dt = datetime.fromisoformat(value.replace("Z", "+00:00"))
    require(dt.tzinfo is not None and dt.utcoffset().total_seconds() == 0, "NON_UTC_TIMESTAMP")
    return dt.timestamp()


def csv_rows(blob):
    rows = list(csv.reader(io.StringIO(blob.decode("utf-8-sig"), newline=""), strict=True))
    require(bool(rows) and bool(rows[0]) and all(rows[0]), "CSV_HEADER_MISSING")
    require(len(rows[0]) == len(set(rows[0])), "CSV_DUPLICATE_HEADER")
    require(all(len(r) == len(rows[0]) for r in rows[1:]), "CSV_ROW_WIDTH")
    return rows[0], [dict(zip(rows[0], r)) for r in rows[1:]]


def safe_path(name):
    require(isinstance(name, str) and 0 < len(name) <= 1024, "UNSAFE_ZIP_PATH")
    require(not name.startswith("/") and "\\" not in name and ":" not in name and
            not any(ord(c) < 32 for c in name) and
            all(p not in ("", ".", "..") for p in name.split("/")), "UNSAFE_ZIP_PATH")


def load_archive(blob, *, max_entry=MAX_ENTRY, max_total=MAX_TOTAL):
    require(len(blob) <= MAX_PACKAGE, "PACKAGE_SIZE_LIMIT")
    with zipfile.ZipFile(io.BytesIO(blob)) as zf:
        infos = zf.infolist()
        require(len(infos) <= MAX_FILES, "ZIP_ENTRY_COUNT_LIMIT")
        names = [i.filename for i in infos]
        require(len(names) == len(set(names)), "DUPLICATE_ZIP_ENTRY")
        require(sum(i.file_size for i in infos) <= max_total, "ZIP_TOTAL_SIZE_LIMIT")
        for i in infos:
            safe_path(i.filename)
            require(not i.is_dir() and not stat.S_ISLNK(i.external_attr >> 16), "ZIP_NONREGULAR_ENTRY")
            require(not (i.flag_bits & 1), "ZIP_NESTED_ENCRYPTION")
            require(i.file_size <= max_entry, "ZIP_ENTRY_SIZE_LIMIT")
            require(i.file_size <= max(1024 * 1024, i.compress_size * 200), "ZIP_EXPANSION_LIMIT")
        # read() verifies CRC; entries never leave memory and are never extracted.
        files = {i.filename: zf.read(i) for i in infos}
        baseline = legacy.check_zip(zf)
        require(baseline.ok, "BASE_EXPORT_CHECK_FAILED")
    return files


def check_manifest(files):
    m = json_doc(files["manifest.json"])
    if m.get("layout_version") != 2 or m.get("schema_version") != 2:
        raise Unsupported("UNSUPPORTED_EXPORT_SCHEMA")
    require(isinstance(m.get("files"), list), "MANIFEST_FILE_LIST")
    index = {}
    tables = {}
    for entry in m["files"]:
        path = entry["path"]
        safe_path(path)
        require(path not in index and path != "manifest.json", "MANIFEST_DUPLICATE_PATH")
        index[path] = entry
        require(path in files, "MANIFEST_FILE_MISSING")
        blob = files[path]
        require(type(entry.get("bytes")) is int and entry["bytes"] == len(blob), "MANIFEST_BYTES_MISMATCH")
        require(entry.get("sha256") == hashlib.sha256(blob).hexdigest(), "MANIFEST_HASH_MISMATCH")
        if path.endswith(".csv"):
            header, rows = csv_rows(blob)
            tables[path] = (header, rows)
            require(type(entry.get("rows")) is int and entry["rows"] == len(rows), "MANIFEST_CSV_ROWS_MISMATCH")
    require(set(index) == set(files) - {"manifest.json"}, "UNINDEXED_ARCHIVE_FILE")
    require(utc(m["range"]["start_utc"]) <= utc(m["range"]["end_utc"]), "EXPORT_TIME_RANGE")
    return m, tables


def check_expectation(m, tables, files, expectation):
    if expectation is None:
        return {"status": "NOT_VERIFIED", "code": "INDEPENDENT_EXPECTATION_MISSING"}
    e = expectation
    require(e.get("schema_version") == 1, "EXPECTATION_SCHEMA")
    require(type(e.get("enrollmentId")) is int and e["enrollmentId"] > 0, "EXPECTATION_ENROLLMENT")
    require(isinstance(e.get("participant"), str) and bool(e["participant"]), "EXPECTATION_PARTICIPANT")
    for key in ("sessionIds", "deviceIds", "devices"):
        require(isinstance(e.get(key), list) and bool(e[key]), "EXPECTATION_IDENTITIES_REQUIRED")
    require(all(type(x) is int and x > 0 for x in e["deviceIds"]), "EXPECTATION_DEVICE_IDS")
    require(all(isinstance(x, str) and x for x in e["sessionIds"]), "EXPECTATION_SESSION_IDS")
    require(len(set(e["sessionIds"])) == len(e["sessionIds"]) and
            len(set(e["deviceIds"])) == len(e["deviceIds"]), "EXPECTATION_DUPLICATE_ID")
    require(m.get("participant") == e["participant"], "UNEXPECTED_PARTICIPANT")
    actual_sessions = {x["session_id"] for x in m["sessions"]}
    require(actual_sessions == set(e["sessionIds"]), "UNEXPECTED_SESSION_SET")
    expected_devices = e["devices"]
    actual_devices = m["devices"]
    require(len(actual_devices) == len(expected_devices), "UNEXPECTED_DEVICE_SET")
    def matches(want, actual):
        require(isinstance(want, dict) and want.get("ring_type") in ("XALGO", "OURA") and
                bool(want.get("serial") or want.get("mac")), "EXPECTATION_DEVICE_IDENTITY")
        require(set(want) <= {"ring_type", "serial", "mac", "device_code"}, "EXPECTATION_DEVICE_FIELDS")
        return all(actual.get(k) == v for k, v in want.items())
    remaining = list(actual_devices)
    for want in expected_devices:
        found = [i for i, actual in enumerate(remaining) if matches(want, actual)]
        require(len(found) == 1, "UNEXPECTED_DEVICE_IDENTITY")
        remaining.pop(found[0])
    forbidden = e.get("forbidden", {})
    require(m["participant"] not in forbidden.get("participants", []), "FORBIDDEN_PARTICIPANT")
    require(not actual_sessions.intersection(forbidden.get("sessionIds", [])), "FORBIDDEN_SESSION")
    require(not {d.get("serial") for d in actual_devices}.intersection(forbidden.get("deviceSerials", [])), "FORBIDDEN_DEVICE")
    # Inspect all structured identity columns, not merely package metadata.
    # Firmware u16 session ids live only on the two raw stream tables. ALG-003
    # already excludes them; other tables still have to match manifest sessions.
    serials = {v for d in actual_devices for v in (d.get("serial"), d.get("mac")) if v}
    ring_stream_tables = {"xalgo/raw_ppg_acc.csv", "xalgo/stream_features_v2.csv"}
    for path, (_, rows) in tables.items():
        for row in rows:
            if row.get("device_serial"):
                require(row["device_serial"] in serials, "ROW_FOREIGN_DEVICE")
            if path not in ring_stream_tables and row.get("session_id"):
                require(row["session_id"] in actual_sessions, "ROW_FOREIGN_SESSION")
            if row.get("enrollmentId") or row.get("enrollment_id"):
                require(str(e["enrollmentId"]) == (row.get("enrollmentId") or row.get("enrollment_id")), "ROW_FOREIGN_ENROLLMENT")
    windows = e.get("sessionWindows", {})
    require(isinstance(windows, dict) and set(windows) <= actual_sessions, "EXPECTATION_SESSION_WINDOWS")
    for doc in m["sessions"]:
        window = windows.get(doc["session_id"])
        if window is None:
            continue
        require(doc["start_utc"] == window["start_utc"] and doc.get("end_utc") == window["end_utc"], "EXPECTED_SESSION_CLOCK_MISMATCH")
        lo, hi = utc(window["allowed_start_utc"]), utc(window["allowed_end_utc"])
        require(lo <= hi, "EXPECTATION_SAMPLE_WINDOW")
        for path, (header, rows) in tables.items():
            if path.startswith(doc["dir"] + "/") and "in_session" in header:
                require(all(lo <= utc(r["ts_utc"]) <= hi for r in rows), "ROW_OUTSIDE_EXPECTED_WINDOW")
    # Fingerprints: SHA256 of canonical JSON row objects, not plaintext in reports.
    fingerprints = e.get("knownRowSha256", {})
    require(isinstance(fingerprints, dict), "EXPECTATION_ROW_FINGERPRINTS")
    for path, hashes in fingerprints.items():
        require(path in tables and isinstance(hashes, list) and all(isinstance(x, str) and re.fullmatch(r"[0-9a-f]{64}", x) for x in hashes), "EXPECTATION_ROW_FINGERPRINTS")
        actual = {hashlib.sha256(json.dumps(r, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()).hexdigest() for r in tables[path][1]}
        require(set(hashes) <= actual, "KNOWN_ROW_FINGERPRINT_MISSING")
    mark_states = e.get("sessionMarkStates", {})
    require(isinstance(mark_states, dict) and set(mark_states) <= actual_sessions, "EXPECTATION_MARK_STATES")
    for doc in m["sessions"]:
        expected = mark_states.get(doc["session_id"], {})
        require(isinstance(expected, dict) and set(expected) <= {"start", "end"}, "EXPECTATION_MARK_STATES")
        row = json_doc(files[doc["dir"] + "/session.json"])["session"]
        for side, state in expected.items():
            require(state in MARK_STATES, "EXPECTATION_MARK_STATES")
            require(row.get("ring_mark_" + side + "_state") == state, "EXPECTED_MARK_STATE_MISMATCH")
    return {"status": "PASS", "code": "OBSERVABLE_IDENTITIES_MATCH_INDEPENDENT_EXPECTATION"}


def waveform_frames(blob):
    offset = 0
    records = []
    while offset < len(blob):
        require(len(blob) - offset >= 12, "TRUNCATED_WAVEFORM_FRAME")
        host_ms, size = struct.unpack_from("<QI", blob, offset)
        offset += 12
        require(size <= len(blob) - offset, "TRUNCATED_WAVEFORM_PAYLOAD")
        records.append((host_ms, blob[offset:offset + size]))
        offset += size
    return records


def check_sessions(m, tables, files, required):
    summaries = m["sessions"]
    require(isinstance(summaries, list), "SESSION_SUMMARIES")
    ids, dirs = [s["session_id"] for s in summaries], [s["dir"] for s in summaries]
    require(len(ids) == len(set(ids)) and len(dirs) == len(set(dirs)), "DUPLICATE_SESSION")
    index = tables["sessions/index.csv"][1]
    require(len(index) == len(summaries) and {r["session_id"] for r in index} == set(ids), "SESSION_INDEX_SET")
    require(all(any(p.startswith(d + "/") for d in dirs) for p in files if p.startswith("sessions/") and p not in
                ("sessions/index.csv", "sessions/night_index.csv")), "UNDECLARED_SESSION_DIRECTORY")
    totals = {k: {"rows": 0, "in_session": 0, "unavailable_sessions": 0} for k in STREAMS}
    missing = []
    session_data_count = 0
    mark_counts = {side: {state: 0 for state in sorted(MARK_STATES)} for side in ("start", "end")}
    for doc in summaries:
        d = doc["dir"]
        safe_path(d)
        require(d.startswith("sessions/"), "INVALID_SESSION_DIRECTORY")
        row = json_doc(files[d + "/session.json"])["session"]
        sl = json_doc(files[d + "/slice_manifest.json"])
        ix = next(r for r in index if r["session_id"] == doc["session_id"])
        for key in ("session_id", "kind", "status", "start_utc", "end_utc"):
            require(doc.get(key) == row.get(key) and (ix.get(key) or None) == (row.get(key) if row.get(key) is not None else None), "SESSION_METADATA_MISMATCH")
        require(row["session_dir"] == d == ix["session_dir"], "SESSION_DIRECTORY_MISMATCH")
        require(sl["session_id"] == doc["session_id"], "SLICE_SESSION_MISMATCH")
        for side in ("start", "end"):
            state = row.get("ring_mark_" + side + "_state")
            require(state in MARK_STATES, "SESSION_MARK_STATE_MISSING_OR_INVALID")
            mark_counts[side][state] += 1
        start = utc(row["start_utc"])
        pad = 1800 if row["kind"] == "SLEEP" else 120
        require(sl["pad_s"] == doc["pad_s"] == pad, "SESSION_PAD_MISMATCH")
        lo, hi = utc(sl["window_start_utc"]), utc(sl["window_end_utc"])
        require(lo == start - pad and utc(sl["session_start_utc"]) == start, "SESSION_WINDOW_START")
        require(sl.get("session_end_utc") == row.get("end_utc"), "SESSION_WINDOW_END_METADATA")
        if row.get("end_utc"):
            end = utc(row["end_utc"])
            require(end >= start and hi == end + pad, "SESSION_WINDOW_END")
        else:
            end = hi - pad
            require(start <= end <= utc(m["range"]["end_utc"]), "OPEN_SESSION_WINDOW")
        unavailable = sl.get("unavailable_streams", {})
        inside_total = 0
        for rel, stats in sl["streams"].items():
            safe_path(rel)
            require(d + "/" + rel in tables, "SLICE_STREAM_FILE_MISSING")
            header, values = tables[d + "/" + rel]
            require(type(stats["rows"]) is int and stats["rows"] == len(values), "SLICE_ROW_COUNT")
            if "in_session" in header:
                count = 0
                previous = None
                for v in values:
                    ts = utc(v["ts_utc"])
                    require(lo <= ts <= hi, "STREAM_OUTSIDE_PAD_WINDOW")
                    require(v["in_session"] in ("true", "false") and (v["in_session"] == "true") == (start <= ts <= end), "IN_SESSION_FLAG_MISMATCH")
                    count += v["in_session"] == "true"
                    require(previous is None or ts >= previous, "STREAM_TIME_ORDER")
                    previous = ts
                require(stats["rows_in_session"] == count, "SLICE_IN_SESSION_COUNT")
                inside_total += count
        for key, rel in STREAMS.items():
            path = d + "/" + rel
            require(rel in sl["streams"], "TARGET_STREAM_NOT_DECLARED")
            header, values = tables[path]
            needed = ("ts_utc", "in_session", "hr_bpm", "metric") if key == "hr_1hz" else ("ts_utc", "in_session", "x", "y", "z")
            require(set(needed) <= set(header), "TARGET_STREAM_COLUMNS")
            for v in values:
                if key == "hr_1hz":
                    require(v["metric"] == "HR", "HR1HZ_METRIC")
                    require(math.isfinite(float(v["hr_bpm"])) and float(v["hr_bpm"]) > 0, "HR1HZ_INVALID_VALUE")
                else:
                    require(all(re.fullmatch(r"-?\d+", v[a]) and -32768 <= int(v[a]) <= 32767 for a in ("x", "y", "z")), "ACC_INVALID_INT16")
            count = sum(v["in_session"] == "true" for v in values)
            totals[key]["rows"] += len(values)
            totals[key]["in_session"] += count
            if not values:
                require(isinstance(unavailable.get(rel), str) and bool(unavailable[rel]), "EMPTY_STREAM_WITHOUT_REASON")
                totals[key]["unavailable_sessions"] += 1
            else:
                require(rel not in unavailable, "NONEMPTY_STREAM_MARKED_UNAVAILABLE")
            if key in required and count == 0:
                missing.append("REQUIRED_STREAM_HAS_NO_IN_SESSION_DATA")
            if key == "acc_raw" and count:
                require(row.get("raw_acc_source") == "REALTIME_RAW_25HZ" and row.get("raw_acc_packet_version") == 1 and
                        row.get("raw_acc_sample_hz") == 25 and row.get("raw_acc_axis_unit") == "signed_int16_counts", "ACC_SOURCE_METADATA")
        for ref in sl.get("references", []):
            require(ref in files, "SLICE_REFERENCE_MISSING")
        raw_points = set()
        for ref in tables[d + "/own_ring/waveform_refs.csv"][1]:
            require(ref["file"] in files, "WAVEFORM_REFERENCE_MISSING")
            require(int(ref["bytes"]) == len(files[ref["file"]]) and
                    0 <= int(ref["byte_offset_start"]) <= int(ref["byte_offset_end"]) <= len(files[ref["file"]]), "WAVEFORM_REFERENCE_SIZE")
            frames = waveform_frames(files[ref["file"]])
            require(len(frames) == int(ref["record_count"]), "WAVEFORM_REFERENCE_RECORD_COUNT")
            if ref["kind"] == "XALGO_SLEEP_RAW":
                for _, payload in frames:
                    # Exactly the production reader's documented RAW v1 body.
                    # Unassigned final byte is opaque; no units/TLV are invented.
                    if len(payload) != 495 or payload[0] != 1:
                        continue
                    anchor = struct.unpack_from("<I", payload, 7)[0]
                    count = payload[16]
                    if count > 25 or payload[17] > 2 or anchor < 1577836800:
                        continue
                    for i in range(count):
                        raw_points.add((anchor * 1000 + 40 * i,) + struct.unpack_from("<hhh", payload, 320 + 6 * i))
        for point in tables[d + "/own_ring/acc_raw.csv"][1]:
            # Membership is observable; exact per-device completeness is not:
            # session CSV omits device ids, and two devices may share timestamps.
            require((round(utc(point["ts_utc"]) * 1000), int(point["x"]), int(point["y"]), int(point["z"])) in raw_points,
                    "ACC_ROW_HAS_NO_DOCUMENTED_RAW_SOURCE")
        marks = tables[d + "/own_ring/ring_session_marks.csv"][1]
        for side, kinds in (("start", {"START", "BACKFILL_START"}), ("end", {"END", "BACKFILL_END"})):
            matching = [mark for mark in marks if mark.get("mark_kind") in kinds]
            if row.get("ring_mark_" + side + "_state") == "CONFIRMED":
                require(bool(matching), "CONFIRMED_MARK_RECORD_MISSING")
                timestamp = row.get("ring_mark_" + side + "_ring_utc")
                if timestamp:
                    require(any(utc(mark["ring_ts_utc"]) == utc(timestamp) for mark in matching), "CONFIRMED_MARK_TIME_MISMATCH")
        for mark in marks:
            require(mark.get("ring_session_id") == str(row["ring_session_id"]), "RING_MARK_SESSION_MISMATCH")
            for side, kinds in (("start", {"START", "BACKFILL_START"}), ("end", {"END", "BACKFILL_END"})):
                if mark.get("mark_kind") in kinds and row.get("ring_mark_" + side + "_seq") is not None:
                    require(mark.get("record_seq") == str(row["ring_mark_" + side + "_seq"]), "RING_MARK_SEQUENCE_MISMATCH")
        if inside_total:
            session_data_count += 1
    if required:
        require(bool(summaries) and not missing, "REQUIRED_STREAM_HAS_NO_IN_SESSION_DATA")
    return totals, session_data_count, len(summaries), mark_counts


def evaluate(blob, expectation=None, require_stream=(), *, max_entry=MAX_ENTRY, max_total=MAX_TOTAL):
    """Accept plaintext ZIP bytes in memory; returns a redacted summary only."""
    report = {"schema_version": 1, "status": "FAIL", "checks": {}, "synthetic_hardware_claim": False}
    try:
        require(set(require_stream) <= set(STREAMS), "UNKNOWN_REQUIRED_STREAM")
        files = load_archive(blob, max_entry=max_entry, max_total=max_total)
        manifest, tables = check_manifest(files)
        report["checks"]["package_integrity"] = {"status": "PASS"}
        owner = check_expectation(manifest, tables, files, expectation)
        report["checks"]["identity_scope"] = owner
        report["checks"]["per_row_enrollment_isolation"] = {
            "status": "NOT_VERIFIED", "code": "ENROLLMENT_AND_DB_DEVICE_IDS_NOT_EXPORTED"}
        totals, with_data, sessions, mark_counts = check_sessions(manifest, tables, files, require_stream)
        report["counts"] = {"files": len(files), "sessions": sessions, "sessions_with_data": with_data, "streams": totals}
        report["checks"]["session_structure"] = {"status": "PASS"}
        report["checks"]["data_received"] = {"status": "PASS" if sessions and with_data == sessions else "NOT_VERIFIED",
                                                  "code": "IN_SESSION_ROWS_PRESENT" if sessions and with_data == sessions else "NO_IN_SESSION_DATA"}
        report["checks"]["session_mark_observation"] = {"status": "PASS", "state_counts": mark_counts}
        report["checks"]["physical_device_acceptance"] = {"status": "NOT_VERIFIED", "code": "CONTROLLED_DEVICE_EVIDENCE_REQUIRED"}
        report["status"] = "NOT_VERIFIED" if any(c["status"] == "NOT_VERIFIED" for c in report["checks"].values()) else "PASS"
    except Unsupported as exc:
        report["status"] = "UNSUPPORTED"
        report["code"] = str(exc)
    except Invalid as exc:
        report["code"] = str(exc)
    except (ValueError, KeyError, TypeError, AttributeError, IndexError, OverflowError, UnicodeError,
            csv.Error, zipfile.BadZipFile, zlib.error, RuntimeError):
        report["code"] = "MALFORMED_EXPORT"
    return report


def decrypt_memory(blob, key_text):
    require(len(blob) <= MAX_PACKAGE, "PACKAGE_SIZE_LIMIT")
    require(len(blob) >= 32 and blob[:3] == b"RCE", "INVALID_RCE_HEADER")
    if blob[3] != 1:
        raise Unsupported("UNSUPPORTED_RCE_VERSION")
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    except ImportError:
        raise Unsupported("CRYPTOGRAPHY_DEPENDENCY_MISSING") from None
    try:
        text = key_text.strip()
        require(bool(re.fullmatch(r"[A-Za-z0-9_-]+={0,2}", text)), "INVALID_KEY_ENCODING")
        key = base64.b64decode(text + "=" * (-len(text) % 4), altchars=b"-_", validate=True)
        require(len(key) == 32, "INVALID_KEY_LENGTH")
        return AESGCM(key).decrypt(blob[4:16], blob[16:], None)
    except Invalid:
        raise
    except Exception:
        raise Invalid("RCE_AUTHENTICATION_FAILED") from None


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("package", type=Path)
    p.add_argument("--expectation", type=Path, help="independent test identities; never inferred from package")
    p.add_argument("--report", type=Path, required=True, help="redacted JSON summary; refuses overwrite")
    key = p.add_mutually_exclusive_group()
    key.add_argument("--key-stdin", action="store_true", help="read one base64url key line from a secure pipe")
    key.add_argument("--test-key-file", type=Path, help="explicit synthetic-test key file only")
    p.add_argument("--require-stream", action="append", choices=tuple(STREAMS), default=[])
    args = p.parse_args(argv)
    report = {"schema_version": 1, "status": "FAIL"}
    try:
        require(not args.report.exists() and args.report.resolve() not in
                {x.resolve() for x in (args.package, args.expectation, args.test_key_file) if x}, "REPORT_OUTPUT_EXISTS_OR_ALIASES_INPUT")
        require(args.package.stat().st_size <= MAX_PACKAGE, "PACKAGE_SIZE_LIMIT")
        blob = args.package.read_bytes()
        if args.package.suffix.lower() == ".rce" or blob.startswith(b"RCE"):
            if args.key_stdin:
                key_text = sys.stdin.readline(4096)
            elif args.test_key_file:
                require(args.test_key_file.stat().st_size <= 4096, "KEY_INPUT_SIZE_LIMIT")
                key_text = args.test_key_file.read_text()
            else:
                require(sys.stdin.isatty(), "INTERACTIVE_KEY_REQUIRES_TTY_OR_SECURE_STDIN")
                with warnings.catch_warnings():
                    # getpass may otherwise fall back to echoed stdin on a bad TTY.
                    warnings.simplefilter("error", getpass.GetPassWarning)
                    try:
                        key_text = getpass.getpass("Research key (hidden): ")
                    except getpass.GetPassWarning:
                        raise Invalid("SECURE_KEY_PROMPT_UNAVAILABLE") from None
            blob = decrypt_memory(blob, key_text)
            del key_text
        expectation = None
        if args.expectation:
            require(args.expectation.stat().st_size <= 1024 * 1024, "EXPECTATION_SIZE_LIMIT")
            expectation = json_doc(args.expectation.read_bytes())
        report = evaluate(blob, expectation, args.require_stream)
    except Unsupported as exc:
        report.update(status="UNSUPPORTED", code=str(exc))
    except Invalid as exc:
        report["code"] = str(exc)
    except (OSError, ValueError, TypeError, EOFError, KeyboardInterrupt):
        report["code"] = "INPUT_OR_KEY_UNAVAILABLE"
    try:
        with args.report.open("x", encoding="utf-8") as stream:
            json.dump(report, stream, indent=2, sort_keys=True)
            stream.write("\n")
    except OSError:
        print("FAIL REPORT_OUTPUT_UNAVAILABLE")
        return 1
    print(report["status"])
    return EXIT[report["status"]]


if __name__ == "__main__":
    sys.exit(main())
