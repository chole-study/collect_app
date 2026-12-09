"""Entirely synthetic app-schema ZIP/RCE fixtures. No device or research data."""
from __future__ import annotations

import base64
import copy
import csv
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import struct
import subprocess
import sys
import warnings
import zipfile

import pytest
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

SCRIPT = Path(__file__).resolve().parents[1] / "validate_export.py"
spec = importlib.util.spec_from_file_location("device_acceptance_validator", SCRIPT)
v = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = v
spec.loader.exec_module(v)

KEY = bytes(range(32))  # Published synthetic test key only.
KEY_TEXT = base64.urlsafe_b64encode(KEY).decode().rstrip("=")
START = "2026-11-18T00:00:00Z"
END = "2026-11-18T00:00:02Z"
DIR = "sessions/20261118_EXERCISE_001"
SID = "synthetic-session-A"
SERIAL = "SYNTHETIC-RING-A"
PARTICIPANT = "SYNTHETIC-OWNER-A"


def jb(doc):
    return json.dumps(doc, ensure_ascii=False).encode()


def cb(header, rows=()):
    out = io.StringIO(newline="")
    w = csv.writer(out, lineterminator="\r\n")
    w.writerow(header)
    w.writerows(rows)
    return out.getvalue().encode()


def expectation():
    return {"schema_version": 1, "enrollmentId": 1, "participant": PARTICIPANT,
            "sessionIds": [SID], "deviceIds": [1],
            "devices": [{"ring_type": "XALGO", "serial": SERIAL}],
            "forbidden": {"participants": ["SYNTHETIC-OWNER-B"], "sessionIds": ["synthetic-session-B"], "deviceSerials": ["SYNTHETIC-RING-B"]}}


def fixture(empty=False):
    files = {}
    summary = {"session_id": SID, "dir": DIR, "kind": "EXERCISE", "status": "ENDED",
               "start_utc": START, "end_utc": END, "pad_s": 120}
    session = dict(summary, session_dir=DIR, ring_session_id=123, note='PRIVATE note\nquoted "value"',
                   ring_mark_start_state="NOT_SENT" if empty else "CONFIRMED", ring_mark_end_state="NOT_SENT" if empty else "ACKED",
                   ring_mark_start_ring_utc=None if empty else START,
                   raw_acc_source="NONE" if empty else "REALTIME_RAW_25HZ",
                   raw_acc_packet_version=None if empty else 1, raw_acc_sample_hz=None if empty else 25,
                   raw_acc_axis_unit=None if empty else "signed_int16_counts")
    files[DIR + "/session.json"] = jb({"layout_version": 2, "session": session, "labels": [], "attachments": []})
    h = ["session_id", "kind", "start_utc", "end_utc", "status", "session_dir", "note"]
    files["sessions/index.csv"] = cb(h, [[SID, "EXERCISE", START, END, "ENDED", DIR, session["note"]]])
    files["sessions/night_index.csv"] = cb(["night_local_date", "session_id"])
    for path in v.legacy.REQUIRED_V2:
        if path not in files:
            files[path] = cb(["attachment_id", "sha256", "bytes", "exif_stripped", "zip_path"] if path.endswith("attachments.csv") else ["id"])
    files["samples_all.csv"] = cb(["ring_type", "device_serial", "metric", "ts_utc", "seq", "value"],
                                    [] if empty else [["XALGO", SERIAL, "HR", START, 2, 60]])
    files["sync_sessions.csv"] = cb(["ring_type", "device_serial"], [["XALGO", SERIAL]])
    files["oura/capture/manifest.tsv"] = b"relative_path\tversion\n"
    stream_stats = {}
    for rel in v.legacy.SESSION_FILES:
        if not rel.endswith(".csv"):
            continue
        if rel == "own_ring/waveform_refs.csv":
            header = ["kind", "file", "bytes", "record_count", "start_utc", "end_utc", "byte_offset_start", "byte_offset_end"]
            rows = []
        elif rel == "own_ring/ring_session_marks.csv":
            header = ["record_seq", "mark_kind", "ring_ts_utc", "user_ts_utc", "session_kind", "ring_session_id", "activity_type_id", "end_reason", "flags"]
            rows = [] if empty else [[1, "START", START, START, "EXERCISE", 123, 1, "", 0]]
        elif rel == "clock_sync.csv":
            header, rows = ["event", "phone_utc"], []
        elif rel == "labels.csv":
            header, rows = ["id", "value_json"], [[1, '{"note":"SYNTHETIC private\\ntext"}']]
        elif rel == "own_ring/acc_raw.csv":
            header = ["ts_utc", "ts_local", "x", "y", "z", "in_session"]
            rows = [] if empty else [[f"2026-11-18T00:00:00.{i*40:03d}Z", "2026-11-18 00:00:00", -i, i, -32768, "true"] for i in range(25)]
        else:
            header = ["metric", "ts_utc", "ts_local", "hr_bpm", "value2", "quality", "in_session"]
            rows = [] if empty or rel != "own_ring/hr_1hz.csv" else [["HR", START, "2026-11-18 00:00:00", 60, "", "", "true"], ["HR", "2026-11-18T00:00:01Z", "2026-11-18 00:00:01", 61, "", "", "true"]]
        files[DIR + "/" + rel] = cb(header, rows)
        stream_stats[rel] = {"rows": len(rows), "rows_in_session": len(rows), "coverage_pct": None}
    if not empty:
        # RAW v1: 495 bytes, twenty-byte header, 300 PPG bytes, xyz int16 at320.
        raw = bytearray(495)
        raw[0] = 1
        struct.pack_into("<H", raw, 1, 123)
        struct.pack_into("<I", raw, 7, 1794960000)
        struct.pack_into("<I", raw, 11, 100)
        raw[16] = 25
        for i in range(25):
            struct.pack_into("<hhh", raw, 320 + i * 6, -i, i, -32768)
        frame = struct.pack("<QI", 1794960000000, 495) + raw
        arc = "xalgo/waveform/sleep_raw/synthetic.bin"
        files[arc] = bytes(frame)
        files[DIR + "/own_ring/waveform_refs.csv"] = cb(
            ["kind", "file", "bytes", "record_count", "start_utc", "end_utc", "byte_offset_start", "byte_offset_end"],
            [["XALGO_SLEEP_RAW", arc, len(frame), 1, START, START, 0, len(frame)]])
        stream_stats["own_ring/waveform_refs.csv"] = {"rows": 1, "rows_in_session": 1, "coverage_pct": None}
    files[DIR + "/slice_manifest.json"] = jb({"layout_version": 2, "session_id": SID, "pad_s": 120,
        "window_start_utc": "2026-11-17T23:58:00Z", "window_end_utc": "2026-11-18T00:02:02Z",
        "session_start_utc": START, "session_end_utc": END,
        "unavailable_streams": {p: "NO_SAMPLES_IN_WINDOW" for p in v.STREAMS.values()} if empty else {},
        "streams": stream_stats, "references": ["samples_all.csv"]})
    manifest = {"schema_version": 2, "layout_version": 2, "timezone": "UTC", "participant": PARTICIPANT,
        "range": {"start_utc": START, "end_utc": END, "mode": "FULL"}, "coverage": [], "oura_capture": {},
        "devices": [{"ring_type": "XALGO", "serial": SERIAL, "mac": "00:11:22:33:44:55"}],
        "sessions": [summary], "files": []}
    return files, manifest


def pack(files, manifest, update=True, extra=()):
    m = copy.deepcopy(manifest)
    if update:
        m["files"] = [{"path": p, "bytes": len(b), "sha256": hashlib.sha256(b).hexdigest(),
                       "rows": len(list(csv.reader(io.StringIO(b.decode(), newline="")))) - 1 if p.endswith(".csv") else None}
                      for p, b in files.items()]
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as zf:
        for p, b in list(files.items()) + [("manifest.json", jb(m))] + list(extra):
            zf.writestr(p, b)
    return out.getvalue()


def test_real_schema_nonempty_fixture_is_not_hardware_or_row_owner_pass():
    r = v.evaluate(pack(*fixture()), expectation(), ["hr_1hz", "acc_raw"])
    assert r["status"] == "NOT_VERIFIED", r
    assert r["checks"]["identity_scope"]["status"] == "PASS"
    assert r["checks"]["per_row_enrollment_isolation"]["status"] == "NOT_VERIFIED"
    assert r["checks"]["data_received"]["status"] == "PASS"
    assert r["counts"]["streams"]["acc_raw"]["in_session"] == 25
    assert r["counts"]["streams"]["hr_1hz"]["in_session"] == 2


def test_multiline_csv_is_one_logical_record():
    r = v.evaluate(pack(*fixture()), expectation())
    assert r["status"] == "NOT_VERIFIED", r


@pytest.mark.parametrize("field,value", [("participant", "SYNTHETIC-OWNER-B"), ("sessionIds", ["synthetic-session-B"]), ("devices", [{"ring_type": "XALGO", "serial": "SYNTHETIC-RING-B"}])])
def test_independent_foreign_identity_fails(field, value):
    e = expectation(); e[field] = value
    assert v.evaluate(pack(*fixture()), e)["status"] == "FAIL"


def test_foreign_row_device_not_just_metadata_fails():
    files, m = fixture()
    files["samples_all.csv"] = cb(["device_serial"], [["SYNTHETIC-RING-B"]])
    assert v.evaluate(pack(files, m), expectation())["code"] == "ROW_FOREIGN_DEVICE"


def test_no_expectation_never_passes():
    assert v.evaluate(pack(*fixture()))["checks"]["identity_scope"]["status"] == "NOT_VERIFIED"


def test_empty_streams_explicit_absence_is_not_success():
    blob = pack(*fixture(empty=True))
    r = v.evaluate(blob, expectation())
    assert r["status"] == "NOT_VERIFIED", r
    assert r["checks"]["data_received"]["status"] == "NOT_VERIFIED"
    assert "UNSUPPORTED" not in json.dumps(r)
    assert v.evaluate(blob, expectation(), ["acc_raw"])["status"] == "FAIL"


def test_empty_stream_requires_explicit_reason():
    files, m = fixture(empty=True)
    s = json.loads(files[DIR + "/slice_manifest.json"]); s["unavailable_streams"] = {}
    files[DIR + "/slice_manifest.json"] = jb(s)
    assert v.evaluate(pack(files, m), expectation())["code"] == "EMPTY_STREAM_WITHOUT_REASON"


@pytest.mark.parametrize("change,code", [
    (lambda rows: rows[0].__setitem__("hr_bpm", "NaN"), "HR1HZ_INVALID_VALUE"),
    (lambda rows: rows.reverse(), "STREAM_TIME_ORDER"),
    (lambda rows: rows[0].__setitem__("in_session", "false"), "IN_SESSION_FLAG_MISMATCH"),
    (lambda rows: rows[0].__setitem__("ts_utc", "2020-01-01T00:00:00Z"), "STREAM_OUTSIDE_PAD_WINDOW"),
])
def test_stream_semantic_failures(change, code):
    files, m = fixture(); p = DIR + "/own_ring/hr_1hz.csv"
    h, rows = v.csv_rows(files[p]); change(rows); files[p] = cb(h, [[r[k] for k in h] for r in rows])
    assert v.evaluate(pack(files, m), expectation())["code"] == code


@pytest.mark.parametrize("value", ["32768", "-32769", "1.2", "NaN", ""])
def test_acc_is_signed_integer_counts(value):
    files, m = fixture(); p = DIR + "/own_ring/acc_raw.csv"
    h, rows = v.csv_rows(files[p]); rows[0]["x"] = value
    files[p] = cb(h, [[r[k] for k in h] for r in rows])
    assert v.evaluate(pack(files, m), expectation())["code"] == "ACC_INVALID_INT16"


def test_unknown_end_uses_effective_window_without_fabricating_end():
    files, m = fixture()
    m["sessions"][0]["end_utc"] = None
    obj = json.loads(files[DIR + "/session.json"]); obj["session"]["end_utc"] = None
    files[DIR + "/session.json"] = jb(obj)
    obj = json.loads(files[DIR + "/slice_manifest.json"]); obj["session_end_utc"] = None
    files[DIR + "/slice_manifest.json"] = jb(obj)
    h, rows = v.csv_rows(files["sessions/index.csv"]); rows[0]["end_utc"] = ""
    files["sessions/index.csv"] = cb(h, [[r[k] for k in h] for r in rows])
    assert v.evaluate(pack(files, m), expectation())["status"] == "NOT_VERIFIED"


def test_independent_window_and_known_row_fingerprint():
    files, m = fixture(); e = expectation()
    e["sessionWindows"] = {SID: {"start_utc": START, "end_utc": END, "allowed_start_utc": START, "allowed_end_utc": END}}
    row = v.csv_rows(files["samples_all.csv"])[1][0]
    digest = hashlib.sha256(json.dumps(row, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    e["knownRowSha256"] = {"samples_all.csv": [digest]}
    assert v.evaluate(pack(files, m), e)["status"] == "NOT_VERIFIED"
    e["knownRowSha256"]["samples_all.csv"] = ["0" * 64]
    assert v.evaluate(pack(files, m), e)["code"] == "KNOWN_ROW_FINGERPRINT_MISSING"


@pytest.mark.parametrize("path", ["../escape", "/abs", "x/../y", "x\\y", "x//y", "C:/x"])
def test_zip_traversal_rejected_before_read(path):
    f, m = fixture(); f[path] = b"x"
    assert v.evaluate(pack(f, m))["code"] == "UNSAFE_ZIP_PATH"


def test_duplicate_entry_rejected():
    with warnings.catch_warnings():
        warnings.simplefilter("ignore")
        blob = pack(*fixture(), extra=[("samples_all.csv", b"secret")])
    assert v.evaluate(blob)["code"] == "DUPLICATE_ZIP_ENTRY"


def test_size_limits_and_corrupt_zip():
    blob = pack(*fixture())
    assert v.evaluate(blob, max_entry=10)["code"] == "ZIP_ENTRY_SIZE_LIMIT"
    assert v.evaluate(blob, max_total=10)["code"] == "ZIP_TOTAL_SIZE_LIMIT"
    assert v.evaluate(b"broken")["status"] == "FAIL"


def test_manifest_tamper_and_csv_count_mismatch():
    files, m = fixture(); blob = pack(files, m)
    with zipfile.ZipFile(io.BytesIO(blob)) as zf:
        original = json.loads(zf.read("manifest.json"))
    files["samples_all.csv"] += b"bad"
    assert v.evaluate(pack(files, original, update=False))["status"] == "FAIL"
    files, _ = fixture()
    next(x for x in original["files"] if x["path"].endswith(".csv"))["rows"] = 999
    assert v.evaluate(pack(files, original, update=False))["code"] == "MANIFEST_CSV_ROWS_MISMATCH"


def test_malformed_csv_quote_rejected_without_echo():
    files, m = fixture(); files["samples_all.csv"] = b'column\n"SENSITIVE unterminated'
    assert v.evaluate(pack(files, m))["code"] == "MALFORMED_EXPORT"


def encrypted(blob):
    nonce = bytes(range(12))  # Fixed nonce is strictly synthetic, never a real-key fixture.
    return b"RCE\x01" + nonce + AESGCM(KEY).encrypt(nonce, blob, None)


def test_real_rce_container_wrong_key_tamper_and_version():
    plain = pack(*fixture()); rce = encrypted(plain)
    assert v.decrypt_memory(rce, KEY_TEXT) == plain
    for data, key in [(rce, base64.urlsafe_b64encode(bytes(32)).decode()), (rce[:-1] + bytes([rce[-1] ^ 1]), KEY_TEXT)]:
        with pytest.raises(v.Invalid, match="RCE_AUTHENTICATION_FAILED"):
            v.decrypt_memory(data, key)
    with pytest.raises(v.Unsupported):
        v.decrypt_memory(b"RCE\x02" + rce[4:], KEY_TEXT)
    with pytest.raises(v.Invalid):
        v.decrypt_memory(b"RCE\x01", KEY_TEXT)


def test_cli_secure_stdin_no_plaintext_artifact_or_pii(tmp_path):
    src = tmp_path / "synthetic.rce"; src.write_bytes(encrypted(pack(*fixture())))
    expected = tmp_path / "expected.json"; expected.write_bytes(jb(expectation()))
    report = tmp_path / "report.json"
    before = set(tmp_path.iterdir())
    result = subprocess.run([sys.executable, str(SCRIPT), str(src), "--expectation", str(expected), "--key-stdin", "--report", str(report), "--require-stream", "hr_1hz", "--require-stream", "acc_raw"], input=KEY_TEXT + "\n", text=True, capture_output=True)
    assert result.returncode == 2, (result.stdout, result.stderr, report.read_text())
    assert set(tmp_path.iterdir()) - before == {report}
    output = report.read_text() + result.stdout + result.stderr
    for private in (KEY_TEXT, SERIAL, PARTICIPANT, SID, "PRIVATE", "00:11:22:33:44:55"):
        assert private not in output
    assert json.loads(report.read_text())["status"] == "NOT_VERIFIED"


def test_cli_test_key_file_and_wrong_key_redacted(tmp_path):
    src = tmp_path / "synthetic.rce"; src.write_bytes(encrypted(pack(*fixture())))
    key = tmp_path / "synthetic.key"; key.write_text(base64.urlsafe_b64encode(bytes(32)).decode())
    report = tmp_path / "report.json"
    result = subprocess.run([sys.executable, str(SCRIPT), str(src), "--test-key-file", str(key), "--report", str(report)], capture_output=True, text=True)
    assert result.returncode == 1
    assert json.loads(report.read_text())["code"] == "RCE_AUTHENTICATION_FAILED"
    assert result.stderr == ""


def test_report_refuses_overwrite_or_input_alias(tmp_path):
    src = tmp_path / "synthetic.zip"; src.write_bytes(pack(*fixture())); original = src.read_bytes()
    assert v.main([str(src), "--report", str(src)]) == 1
    assert src.read_bytes() == original


def test_mark_observation_and_external_state_requirement():
    e = expectation(); e["sessionMarkStates"] = {SID: {"start": "CONFIRMED", "end": "ACKED"}}
    r = v.evaluate(pack(*fixture()), e)
    assert r["checks"]["session_mark_observation"]["state_counts"]["start"]["CONFIRMED"] == 1
    assert r["checks"]["physical_device_acceptance"]["status"] == "NOT_VERIFIED"
    e["sessionMarkStates"][SID]["end"] = "CONFIRMED"
    assert v.evaluate(pack(*fixture()), e)["code"] == "EXPECTED_MARK_STATE_MISMATCH"


def test_not_sent_is_observation_never_hardware_unsupported():
    files, m = fixture()
    obj = json.loads(files[DIR + "/session.json"])
    obj["session"].update(ring_mark_start_state="NOT_SENT", ring_mark_end_state="NOT_SENT")
    files[DIR + "/session.json"] = jb(obj)
    r = v.evaluate(pack(files, m), expectation())
    assert r["status"] == "NOT_VERIFIED"
    assert "UNSUPPORTED" not in json.dumps(r)


def test_acc_requires_documented_raw_source_not_only_nonempty_csv():
    files, m = fixture()
    arc = "xalgo/waveform/sleep_raw/synthetic.bin"
    b = bytearray(files[arc]); b[12 + 320] ^= 1; files[arc] = bytes(b)
    assert v.evaluate(pack(files, m), expectation())["code"] == "ACC_ROW_HAS_NO_DOCUMENTED_RAW_SOURCE"


def test_framed_waveform_truncation_is_rejected_even_with_new_manifest_hash():
    files, m = fixture(); arc = "xalgo/waveform/sleep_raw/synthetic.bin"
    files[arc] = files[arc][:-1]
    p = DIR + "/own_ring/waveform_refs.csv"
    h, rows = v.csv_rows(files[p]); rows[0].update(bytes=str(len(files[arc])), byte_offset_end=str(len(files[arc])))
    files[p] = cb(h, [[r[k] for k in h] for r in rows])
    assert v.evaluate(pack(files, m), expectation())["code"] == "TRUNCATED_WAVEFORM_PAYLOAD"


def test_symlink_and_zip_expansion_are_rejected():
    blob = io.BytesIO()
    with zipfile.ZipFile(blob, "w") as zf:
        entry = zipfile.ZipInfo("link"); entry.create_system = 3
        entry.external_attr = (0o120777 << 16)
        zf.writestr(entry, "../secret")
    assert v.evaluate(blob.getvalue())["code"] == "ZIP_NONREGULAR_ENTRY"
    blob = io.BytesIO()
    with zipfile.ZipFile(blob, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("bomb", b"0" * (2 * 1024 * 1024))
    assert v.evaluate(blob.getvalue())["code"] == "ZIP_EXPANSION_LIMIT"


def test_unindexed_extra_file_rejected_and_json_duplicate_rejected():
    assert v.evaluate(pack(*fixture(), extra=[("private.txt", b"not-indexed")]))["code"] == "UNINDEXED_ARCHIVE_FILE"
    with pytest.raises(v.Invalid, match="DUPLICATE_JSON_KEY"):
        v.json_doc(b'{"participant":"A","participant":"B"}')


def test_unknown_schema_is_unsupported_not_collection_success():
    files, m = fixture(); m["schema_version"] = 99
    assert v.evaluate(pack(files, m))["status"] == "UNSUPPORTED"


def test_cli_require_stream_returns_nonzero_on_empty_data(tmp_path):
    src = tmp_path / "empty.zip"; src.write_bytes(pack(*fixture(empty=True)))
    report = tmp_path / "report.json"
    assert v.main([str(src), "--report", str(report), "--require-stream", "hr_1hz"]) == 1
    assert json.loads(report.read_text())["code"] == "REQUIRED_STREAM_HAS_NO_IN_SESSION_DATA"


def test_cli_existing_key_argument_is_not_supported(tmp_path):
    result = subprocess.run([sys.executable, str(SCRIPT), "synthetic.rce", "--report", str(tmp_path / "r.json"), "--key-b64", "SYNTHETIC-NOT-A-REAL-KEY"], capture_output=True)
    assert result.returncode == 2
    assert not (tmp_path / "r.json").exists()


def test_malformed_container_structure_returns_redacted_failure():
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w") as zf:
        zf.writestr("manifest.json", b'[]')
    assert v.evaluate(out.getvalue())["status"] == "FAIL"
    assert v.evaluate(pack(*fixture()), ["not-an-expectation-object"])["code"] == "MALFORMED_EXPORT"


def test_confirmed_mark_requires_consistent_record_not_a_write_claim():
    files, m = fixture(); path = DIR + "/own_ring/ring_session_marks.csv"
    h, rows = v.csv_rows(files[path]); rows[0]["ring_session_id"] = "456"
    files[path] = cb(h, [[r[k] for k in h] for r in rows])
    assert v.evaluate(pack(files, m), expectation())["code"] == "RING_MARK_SESSION_MISMATCH"


def test_empty_merged_csv_with_declared_rows_is_not_whitelisted():
    # Reproduces actual Kotlin sample's unflushed writer defect; never exempt it.
    files, m = fixture(); path = "xalgo/SYNTHETIC_01_merged.csv"; files[path] = b""
    blob = pack(files, m)
    with zipfile.ZipFile(io.BytesIO(blob)) as zf:
        meta = json.loads(zf.read("manifest.json"))
    next(x for x in meta["files"] if x["path"] == path)["rows"] = 6
    assert v.evaluate(pack(files, meta, update=False))["code"] == "CSV_HEADER_MISSING"
