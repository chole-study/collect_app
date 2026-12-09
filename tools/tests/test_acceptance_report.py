"""ALG-005 synthetic acceptance-pipeline tests.

No real participant data and no real research keys. Every package is an
in-memory AES-GCM ``.rce`` built from invented rows.
"""
from __future__ import annotations

import base64
import csv
import hashlib
import importlib.util
import io
import json
import math
import statistics
import struct
import subprocess
import sys
import zipfile
from pathlib import Path

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools" / "run_acceptance_report.py"
_FIXTURE = importlib.util.spec_from_file_location(
    "alg005_alg003_fixture",
    Path(__file__).with_name("test_alg003_completeness.py"),
)
a = importlib.util.module_from_spec(_FIXTURE)
assert _FIXTURE.loader is not None
_FIXTURE.loader.exec_module(a)

KEY = bytes(range(32))
KEY_TEXT = base64.urlsafe_b64encode(KEY).decode().rstrip("=")
WRONG_KEY_TEXT = base64.urlsafe_b64encode(bytes(reversed(range(32)))).decode().rstrip("=")
MARKER = "SYNTHETIC_PLAINTEXT_MARKER_ALG005"
NON_BLOCKING = (
    "ENROLLMENT_AND_DB_DEVICE_IDS_NOT_EXPORTED",
    "CONTROLLED_DEVICE_EVIDENCE_REQUIRED",
)


def hrv_oracle(nn: list[float]) -> tuple[float, float, float]:
    diffs = [nn[index] - nn[index - 1] for index in range(1, len(nn))]
    rmssd = math.sqrt(sum(delta * delta for delta in diffs) / len(diffs))
    sdnn = float(statistics.stdev(nn))
    pnn50 = 100.0 * sum(1 for delta in diffs if abs(delta) > 50.0) / len(diffs)
    return rmssd, sdnn, pnn50


def read_csv(blob: bytes) -> tuple[list[str], list[list[str]]]:
    rows = list(csv.reader(io.StringIO(blob.decode("utf-8-sig"))))
    if not rows:
        return [], []
    return rows[0], rows[1:]


def write_csv(header: list[str], body: list[list[object]]) -> bytes:
    return a.cb(header, body)


def rewrite(files: dict[str, bytes], path: str, header: list[str], body: list[list[object]]) -> None:
    files[path] = write_csv(header, body)


def retarget_session_ids(files: dict[str, bytes], sid: str) -> None:
    for path in list(files):
        if not path.endswith(".csv"):
            continue
        header, body = read_csv(files[path])
        if "session_id" not in header:
            continue
        column = header.index("session_id")
        changed = False
        for row in body:
            if row[column] and row[column] != sid:
                row[column] = sid
                changed = True
        if changed:
            rewrite(files, path, header, body)


FIRMWARE_STREAMS = ("xalgo/raw_ppg_acc.csv", "xalgo/stream_features_v2.csv")
FIRMWARE_SESSION_ID = "4660"


def align_ring_session(files: dict[str, bytes]) -> None:
    """Point the manifest ring id and business session ids at one synthetic id.

    ``raw_ppg_acc.csv`` and ``stream_features_v2.csv`` keep firmware u16
    ``4660``. That value is not the manifest ``session_id``.
    """
    session_path = f"{a.DIR}/session.json"
    document = json.loads(files[session_path])
    document["session"]["ring_session_id"] = a.SID
    files[session_path] = a.jb(document)
    marks = f"{a.DIR}/own_ring/ring_session_marks.csv"
    header, body = read_csv(files[marks])
    column = header.index("ring_session_id")
    for row in body:
        row[column] = a.SID
    rewrite(files, marks, header, body)
    retarget_session_ids(files, a.SID)
    for path in FIRMWARE_STREAMS:
        header, body = read_csv(files[path])
        column = header.index("session_id")
        for row in body:
            row[column] = FIRMWARE_SESSION_ID
        rewrite(files, path, header, body)


def fill_ibi(files: dict[str, bytes], values: list[int]) -> None:
    hr_header, hr_body = read_csv(files[f"{a.DIR}/own_ring/hr.csv"])
    stamp = hr_header.index("ts_utc")
    rows = [
        ["IBI", hr_body[index][stamp], "", value, "", 90, "true"]
        for index, value in enumerate(values)
    ]
    rewrite(
        files,
        f"{a.DIR}/own_ring/ibi.csv",
        ["metric", "ts_utc", "ts_local", "ibi_ms", "amplitude", "quality", "in_session"],
        rows,
    )


def clear_ibi(files: dict[str, bytes]) -> None:
    rewrite(
        files,
        f"{a.DIR}/own_ring/ibi.csv",
        ["metric", "ts_utc", "ts_local", "ibi_ms", "amplitude", "quality", "in_session"],
        [],
    )


def append_features(files: dict[str, bytes], extra: list[list[object]]) -> None:
    path = "xalgo/stream_features_v2.csv"
    header, body = read_csv(files[path])
    body.extend(extra)
    rewrite(files, path, header, body)


def beat_hex(unix_s: int, ms: int, ibi_ms: int, amp: int = 321, flags: int = 1, quality: int = 90) -> str:
    return struct.pack("<IHHHBB", unix_s, ms, ibi_ms, amp, flags, quality).hex()


def feature_row(
    *,
    packet_id: int,
    feature_type: int,
    name: str,
    record_bytes: int,
    timestamp_utc: str = "",
    peak_sample_index: object = "",
    record_hex: str = "",
    fields: dict | None = None,
    repeated: bool = False,
    session_id: str = FIRMWARE_SESSION_ID,
) -> list[object]:
    payload = "" if not fields else json.dumps(fields, separators=(",", ":"))
    return [
        1,
        packet_id,
        session_id,
        3 if feature_type == 32 else 2,
        feature_type,
        name,
        record_bytes,
        0,
        timestamp_utc,
        peak_sample_index,
        record_hex,
        payload,
        "true" if repeated else "false",
    ]


def pack(files: dict[str, bytes]) -> bytes:
    files = dict(files)
    a.rebuild_slice_manifest_counts(files)
    session = json.loads(files[f"{a.DIR}/session.json"])["session"]
    file_docs = []
    for path in sorted(files):
        if path == "manifest.json":
            continue
        blob = files[path]
        rows = None
        if path.endswith(".csv"):
            parsed = list(csv.reader(io.StringIO(blob.decode("utf-8-sig"))))
            rows = max(len(parsed) - 1, 0)
        file_docs.append({
            "path": path,
            "rows": rows,
            "bytes": len(blob),
            "sha256": hashlib.sha256(blob).hexdigest(),
        })
    manifest = {
        "schema_version": 2,
        "layout_version": 2,
        "export_id": 1,
        "created_utc": a.START,
        "timezone": "Asia/Shanghai",
        "participant": a.PARTICIPANT,
        "range": {"start_utc": a.START, "end_utc": session["end_utc"], "mode": "FULL"},
        "app": {"version": "0.1.0", "build": 1},
        "oura_capture": {"app_version": None, "build": None, "status": {}},
        "phone": {"model": "SYNTHETIC", "android": 34},
        "devices": [{"ring_type": "XALGO", "serial": a.SERIAL}],
        "files": file_docs,
        "coverage": [],
        "sessions": [{
            "session_id": a.SID,
            "ring_session_id": session["ring_session_id"],
            "kind": "EXERCISE",
            "dir": a.DIR,
            "status": "ENDED",
            "start_utc": a.START,
            "end_utc": session["end_utc"],
            "pad_s": 120,
        }],
    }
    files["manifest.json"] = a.jb(manifest)
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zipped:
        for path, blob in files.items():
            zipped.writestr(path, blob)
    return buf.getvalue()


def encrypt_rce(blob: bytes, key: bytes = KEY) -> bytes:
    nonce = b"\x21" * 12
    return b"RCE\x01" + nonce + AESGCM(key).encrypt(nonce, blob, None)


def prepared(*, seconds: int = 10, include_own_spo2: bool = True, ibi: list[int] | None = None) -> dict[str, bytes]:
    files = a.build_control_files(seconds=seconds, raw_version=1, include_own_spo2=include_own_spo2)
    align_ring_session(files)
    if ibi is None:
        ibi = [880 + (index % 5) * 8 for index in range(seconds)]
    fill_ibi(files, ibi)
    return files


def run_cli(
    tmp_path: Path,
    blob: bytes,
    *,
    expectation: dict | None = None,
    key_mode: str = "stdin",
    key_text: str = KEY_TEXT,
    extra: list[str] = (),
) -> tuple[subprocess.CompletedProcess[str], dict | None, str]:
    package = tmp_path / "pkg.rce"
    package.write_bytes(blob)
    out_json = tmp_path / "acceptance.json"
    out_md = tmp_path / "acceptance.md"
    cmd = [sys.executable, str(SCRIPT), str(package), "--out-json", str(out_json), "--out-md", str(out_md)]
    stdin = None
    if key_mode == "stdin":
        cmd.append("--key-stdin")
        stdin = key_text + "\n"
    elif key_mode == "file":
        key_path = tmp_path / "synth.key"
        key_path.write_text(key_text + "\n", encoding="utf-8")
        cmd.extend(["--test-key-file", str(key_path)])
    if expectation is not None:
        exp_path = tmp_path / "expectation.json"
        exp_path.write_bytes(a.jb(expectation))
        cmd.extend(["--expectation", str(exp_path)])
    cmd.extend(extra)
    proc = subprocess.run(cmd, input=stdin, text=True, capture_output=True)
    report = json.loads(out_json.read_text(encoding="utf-8")) if out_json.is_file() else None
    markdown = out_md.read_text(encoding="utf-8") if out_md.is_file() else ""
    return proc, report, markdown


def assert_redacted(proc: subprocess.CompletedProcess[str], report: dict | None, markdown: str) -> None:
    blob = proc.stdout + proc.stderr + markdown + (json.dumps(report) if report is not None else "")
    for secret in (KEY_TEXT, WRONG_KEY_TEXT, a.PARTICIPANT, a.SERIAL, a.SID, "SYNTHETIC"):
        assert secret not in blob
    assert proc.stdout.strip() in {"", "PASS", "FAIL", "WARN_OR_PARTIAL"}
    assert "\n" not in proc.stdout.strip()


def test_all_green_synthetic_package_exits_0(tmp_path: Path) -> None:
    files = prepared()
    append_features(files, [
        feature_row(
            packet_id=900,
            feature_type=1,
            name="IBI",
            record_bytes=10,
            peak_sample_index=20,
            fields={"peak_sample_index": 20, "ibi_ms": 5000, "amp": 321, "validity": 1, "quality": 90},
        ),
    ])
    proc, report, markdown = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert proc.returncode == 0, proc.stderr
    assert report is not None
    assert proc.stdout.strip() == "PASS"
    assert proc.stderr == ""
    assert report["tool"] == "run_acceptance_report"
    assert report["algorithm"] == "alg005.v1"
    assert report["status"] == "PASS"
    assert report["hrv_source"] == "ibi_csv"
    plates = report["plates"]
    assert plates["validate_export"]["status"] == "PASS"
    assert plates["validate_export"]["raw_status"] == "NOT_VERIFIED"
    for code in NON_BLOCKING:
        assert code in plates["validate_export"]["non_blocking"]
        assert code in markdown
    assert plates["alg003_completeness"]["status"] == "PASS"
    assert plates["alg004_signal_quality"]["status"] == "PASS"
    assert plates["spo2"]["status"] == "PASS"
    hrv = plates["r18_hrv"]
    assert hrv["status"] == "PASS"
    assert hrv["hrv_source"] == "ibi_csv"
    assert hrv["sessions"][0]["nn_count"] == 10
    assert hrv["sessions"][0]["rejected_range"] == 0
    assert hrv["sessions"][0]["rejected_jump"] == 0
    rmssd, sdnn, pnn50 = hrv_oracle([880 + (index % 5) * 8 for index in range(10)])
    assert hrv["sessions"][0]["rmssd_ms"] == pytest_approx(rmssd)
    assert hrv["sessions"][0]["sdnn_ms"] == pytest_approx(sdnn)
    assert hrv["sessions"][0]["pnn50_pct"] == pytest_approx(pnn50)
    assert "RMSSD" in markdown
    assert_redacted(proc, report, markdown)


def pytest_approx(value: float):
    import pytest
    return pytest.approx(value, abs=1e-6)


def fallback_feature_rows() -> tuple[list[list[object]], list[float]]:
    """IBI/BEAT pairs, one repeated receipt, invalid rows, one value mismatch, one hex-only beat."""
    accepted = [800, 820, 810, 830, 825, 815, 840, 835]
    peaks = [20, 40, 60, 80, 100, 120]
    rows: list[list[object]] = []
    packet = 1000
    for peak, ibi in zip(peaks, accepted[:6]):
        rows.append(feature_row(
            packet_id=packet,
            feature_type=1,
            name="IBI",
            record_bytes=10,
            peak_sample_index=peak,
            fields={"peak_sample_index": peak, "ibi_ms": ibi, "amplitude": 321, "validity": 1, "quality": 90},
        ))
        packet += 1
    rows.append(feature_row(
        packet_id=packet,
        feature_type=32,
        name="BEAT",
        record_bytes=12,
        fields={"unix_s": a.START_EPOCH, "ms": 800, "ibi_ms": 800, "amp": 321, "flags": 1, "quality": 90},
    ))
    packet += 1
    rows.append(feature_row(
        packet_id=packet,
        feature_type=1,
        name="IBI",
        record_bytes=10,
        peak_sample_index=20,
        fields={"peak_sample_index": 20, "ibi_ms": 800, "amp": 321, "validity": 1, "quality": 90},
        repeated=True,
    ))
    packet += 1
    rows.append(feature_row(
        packet_id=packet,
        feature_type=1,
        name="IBI",
        record_bytes=10,
        peak_sample_index=10,
        fields={"peak_sample_index": 10, "ibi_ms": 700, "amp": 10, "validity": 0, "quality": 0},
    ))
    packet += 1
    rows.append(feature_row(
        packet_id=packet,
        feature_type=32,
        name="BEAT",
        record_bytes=12,
        fields={"unix_s": a.START_EPOCH + 6, "ms": 0, "ibi_ms": 900, "amp": 10, "flags": 2, "quality": 10},
    ))
    packet += 1
    rows.append(feature_row(
        packet_id=packet,
        feature_type=1,
        name="IBI",
        record_bytes=10,
        peak_sample_index=99999,
        fields={"peak_sample_index": 99999, "ibi_ms": 850, "amp": 10, "validity": 1, "quality": 90},
    ))
    packet += 1
    rows.append(feature_row(
        packet_id=packet,
        feature_type=1,
        name="IBI",
        record_bytes=10,
        peak_sample_index=140,
        fields={"peak_sample_index": 140, "ibi_ms": 900, "amp": 321, "validity": 1, "quality": 80},
    ))
    packet += 1
    rows.append(feature_row(
        packet_id=packet,
        feature_type=32,
        name="BEAT",
        record_bytes=12,
        fields={"unix_s": a.START_EPOCH + 5, "ms": 600, "ibi_ms": 840, "amp": 321, "flags": 1, "quality": 80},
    ))
    packet += 1
    rows.append(feature_row(
        packet_id=packet,
        feature_type=32,
        name="BEAT",
        record_bytes=12,
        record_hex=beat_hex(a.START_EPOCH + 6, 200, 835),
        fields=None,
    ))
    packet += 1
    rows.append(feature_row(
        packet_id=packet,
        feature_type=1,
        name="IBI",
        record_bytes=10,
        peak_sample_index=160,
        fields={"peak_sample_index": 160, "ibi_ms": 50, "amp": 10, "validity": 1, "quality": 90},
    ))
    return rows, [float(value) for value in accepted]


def test_empty_ibi_uses_deduped_stream_features_fallback(tmp_path: Path) -> None:
    files = prepared()
    clear_ibi(files)
    rows, accepted = fallback_feature_rows()
    append_features(files, rows)
    proc, report, markdown = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert proc.returncode == 2, proc.stderr
    assert report is not None
    assert report["status"] == "WARN_OR_PARTIAL"
    assert report["hrv_source"] == "stream_features_v2_fallback"
    quality = report["plates"]["alg004_signal_quality"]
    assert quality["raw_status"] == "FAIL"
    assert quality["status"] == "WARN_OR_PARTIAL"
    assert "IBI_CSV_EMPTY_COVERED_BY_STREAM_FEATURES" in quality["codes"]
    hrv = report["plates"]["r18_hrv"]
    session = hrv["sessions"][0]
    assert hrv["hrv_source"] == "stream_features_v2_fallback"
    assert session["hrv_source"] == "stream_features_v2_fallback"
    assert session["beat_count"] == 9
    assert session["nn_count"] == 8
    assert session["rejected_range"] == 1
    assert session["rejected_jump"] == 0
    assert session["repeated_receipts"] == 1
    assert session["invalid_records"] == 2
    assert session["unmapped_ibi"] == 1
    assert session["ibi_beat_mismatch"] == 1
    assert "IBI_BEAT_VALUE_MISMATCH" in session["codes"]
    assert "IBI_LOST" not in json.dumps(hrv)
    rmssd, sdnn, pnn50 = hrv_oracle(accepted)
    assert session["rmssd_ms"] == pytest_approx(rmssd)
    assert session["sdnn_ms"] == pytest_approx(sdnn)
    assert session["pnn50_pct"] == pytest_approx(pnn50)
    assert "stream_features_v2_fallback" in markdown
    assert_redacted(proc, report, markdown)


def force_session_id(files: dict[str, bytes], path: str, value: str) -> None:
    header, body = read_csv(files[path])
    column = header.index("session_id")
    for row in body:
        row[column] = value
    rewrite(files, path, header, body)


def session_id_values(files: dict[str, bytes], path: str) -> set[str]:
    header, body = read_csv(files[path])
    column = header.index("session_id")
    return {row[column] for row in body}


def test_firmware_u16_session_id_passes_with_expectation(tmp_path: Path) -> None:
    """Firmware u16 session ids are not manifest foreign keys."""
    files = prepared()
    for path in FIRMWARE_STREAMS:
        assert session_id_values(files, path) == {FIRMWARE_SESSION_ID}
        assert FIRMWARE_SESSION_ID != a.SID
    proc, report, markdown = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert proc.returncode == 0, proc.stderr
    assert report is not None
    assert report["status"] == "PASS"
    assert "ROW_FOREIGN_SESSION" not in json.dumps(report) + markdown + proc.stdout + proc.stderr
    validate_plate = report["plates"]["validate_export"]
    assert validate_plate["status"] == "PASS"
    assert "ROW_FOREIGN_SESSION" not in validate_plate.get("codes", [])

    package = tmp_path / "firmware-session.rce"
    package.write_bytes(encrypt_rce(pack(files)))
    expectation = tmp_path / "expectation.json"
    expectation.write_bytes(a.jb(a.expectation_doc()))
    key_path = tmp_path / "synth.key"
    key_path.write_text(KEY_TEXT + "\n", encoding="utf-8")
    report_path = tmp_path / "validate.json"
    validator = ROOT / "tools" / "device_acceptance" / "validate_export.py"
    checked = subprocess.run(
        [
            sys.executable,
            str(validator),
            str(package),
            "--expectation",
            str(expectation),
            "--test-key-file",
            str(key_path),
            "--report",
            str(report_path),
        ],
        capture_output=True,
        text=True,
    )
    checked_report = json.loads(report_path.read_text(encoding="utf-8"))
    assert checked_report.get("code") != "ROW_FOREIGN_SESSION"
    assert "ROW_FOREIGN_SESSION" not in json.dumps(checked_report) + checked.stdout + checked.stderr
    assert checked_report["checks"]["identity_scope"]["status"] == "PASS"
    # Enrollment isolation and controlled-device evidence stay NOT_VERIFIED, so the
    # validator process itself exits 2. The acceptance command above is the exit 0.
    assert checked_report["status"] == "NOT_VERIFIED"
    assert checked.returncode == 2, checked.stdout + checked.stderr

    foreign = dict(files)
    night_header, night_body = read_csv(foreign["sessions/night_index.csv"])
    night_body.append(["2026-11-18", "9999"])
    rewrite(foreign, "sessions/night_index.csv", night_header, night_body)
    spec = importlib.util.spec_from_file_location("alg005_validate_foreign", validator)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    rejected = module.evaluate(pack(foreign), a.expectation_doc())
    assert rejected["status"] == "FAIL"
    assert rejected["code"] == "ROW_FOREIGN_SESSION"


def test_mismatched_firmware_session_ibi_stays_unmapped(tmp_path: Path) -> None:
    """A non-empty firmware session id must not borrow another session's PPG index."""
    files = prepared()
    clear_ibi(files)
    force_session_id(files, "xalgo/raw_ppg_acc.csv", "111")
    intervals = [800, 820, 810, 830, 825, 815, 840, 835]
    rows = [
        feature_row(
            packet_id=2000 + index,
            feature_type=1,
            name="IBI",
            record_bytes=10,
            peak_sample_index=20 + index * 10,
            fields={
                "peak_sample_index": 20 + index * 10,
                "ibi_ms": ibi,
                "amp": 321,
                "validity": 1,
                "quality": 90,
            },
            session_id="222",
        )
        for index, ibi in enumerate(intervals)
    ]
    append_features(files, rows)
    proc, report, markdown = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert report is not None, proc.stderr
    session = report["plates"]["r18_hrv"]["sessions"][0]
    assert session["unmapped_ibi"] == 8
    assert session["beat_count"] == 0
    assert session["nn_count"] == 0
    assert session["rmssd_ms"] is None
    assert session["hrv_source"] == "missing"
    assert "15.468863" not in markdown
    assert_redacted(proc, report, markdown)


def test_fallback_hrv_maps_ppg_by_time_window_not_ring_id(tmp_path: Path) -> None:
    """IBI peak lookup must use the session window, not the random ring session id."""
    files = prepared()
    clear_ibi(files)
    rows, accepted = fallback_feature_rows()
    append_features(files, rows)
    force_session_id(files, "xalgo/raw_ppg_acc.csv", "4660")
    force_session_id(files, "xalgo/stream_features_v2.csv", "4660")
    proc, report, markdown = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert proc.returncode == 2, proc.stderr
    assert report is not None
    assert report["status"] == "WARN_OR_PARTIAL"
    assert "ROW_FOREIGN_SESSION" not in json.dumps(report)
    assert report["plates"]["validate_export"]["status"] == "PASS"
    quality = report["plates"]["alg004_signal_quality"]
    assert quality["status"] == "WARN_OR_PARTIAL"
    assert "IBI_CSV_EMPTY_COVERED_BY_STREAM_FEATURES" in quality["codes"]
    hrv = report["plates"]["r18_hrv"]
    session = hrv["sessions"][0]
    assert hrv["hrv_source"] == "stream_features_v2_fallback"
    assert session["beat_count"] == 9
    assert session["nn_count"] == 8
    assert session["unmapped_ibi"] == 1
    assert session["repeated_receipts"] == 1
    assert session["invalid_records"] == 2
    rmssd, _, _ = hrv_oracle(accepted)
    assert session["rmssd_ms"] == pytest_approx(rmssd)
    assert_redacted(proc, report, markdown)


def set_own_spo2(files: dict[str, bytes], values: list[object] | None = None, qualities: list[object] | None = None, keep: int | None = None) -> None:
    path = f"{a.DIR}/own_ring/spo2.csv"
    header, body = read_csv(files[path])
    if keep is not None:
        body = body[:keep]
    value_at = header.index("spo2_pct")
    quality_at = header.index("quality")
    if values is not None:
        for row, value in zip(body, values):
            row[value_at] = "" if value is None else str(value)
    if qualities is not None:
        for row, quality in zip(body, qualities):
            row[quality_at] = "" if quality is None else str(quality)
    rewrite(files, path, header, body)


def drop_spo2_features(files: dict[str, bytes]) -> None:
    path = "xalgo/stream_features_v2.csv"
    header, body = read_csv(files[path])
    type_at = header.index("feature_type")
    body = [row for row in body if row[type_at] != "27"]
    rewrite(files, path, header, body)


def test_spo2_out_of_range_fails(tmp_path: Path) -> None:
    files = prepared()
    set_own_spo2(files, values=[40] + [98] * 9)
    proc, report, markdown = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert proc.returncode == 1, proc.stderr
    assert report is not None
    assert report["status"] == "FAIL"
    assert report["plates"]["spo2"]["status"] == "FAIL"
    assert "SPO2_OUT_OF_RANGE" in report["plates"]["spo2"]["codes"]
    assert report["plates"]["alg003_completeness"]["status"] == "PASS"
    assert report["plates"]["alg004_signal_quality"]["status"] == "PASS"
    assert "SPO2_OUT_OF_RANGE" in markdown
    assert_redacted(proc, report, markdown)


def test_spo2_sqi_out_of_range_fails(tmp_path: Path) -> None:
    files = prepared()
    drop_spo2_features(files)
    set_own_spo2(files, qualities=[101] + [85] * 9)
    proc, report, _ = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert proc.returncode == 1, proc.stderr
    assert report is not None
    assert report["plates"]["spo2"]["status"] == "FAIL"
    assert "SPO2_SQI_OUT_OF_RANGE" in report["plates"]["spo2"]["codes"]
    assert report["plates"]["alg003_completeness"]["status"] == "PASS"
    assert report["status"] == "FAIL"


def test_spo2_sparse_coverage_warns(tmp_path: Path) -> None:
    files = prepared()
    set_own_spo2(files, keep=5)
    proc, report, _ = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert proc.returncode == 2, proc.stderr
    assert report is not None
    assert report["status"] == "WARN_OR_PARTIAL"
    spo2 = report["plates"]["spo2"]
    assert spo2["status"] == "WARN_OR_PARTIAL"
    assert "SPO2_COVERAGE_LOW" in spo2["codes"]
    assert spo2["sessions"][0]["coverage"] == pytest_approx(0.5)
    assert report["plates"]["alg003_completeness"]["status"] == "PASS"
    assert report["plates"]["alg004_signal_quality"]["status"] == "PASS"


def test_spo2_missing_value_warns_while_alg003_fails(tmp_path: Path) -> None:
    files = prepared()
    set_own_spo2(files, values=[None, None] + [98] * 8)
    proc, report, _ = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert proc.returncode == 1, proc.stderr
    assert report is not None
    assert report["status"] == "FAIL"
    assert report["plates"]["alg003_completeness"]["status"] == "FAIL"
    spo2 = report["plates"]["spo2"]
    assert spo2["status"] == "WARN_OR_PARTIAL"
    assert "SPO2_VALUE_MISSING" in spo2["codes"]
    assert spo2["sessions"][0]["missing_count"] == 2


def strip_spo2_evidence(files: dict[str, bytes]) -> None:
    path = f"{a.DIR}/own_ring/spo2.csv"
    header, _ = read_csv(files[path])
    rewrite(files, path, header, [])
    path = "xalgo/spo2.csv"
    header, _ = read_csv(files[path])
    rewrite(files, path, header, [])
    path = "samples_all.csv"
    header, body = read_csv(files[path])
    metric = header.index("metric")
    rewrite(files, path, header, [row for row in body if row[metric] != "SPO2_PCT"])
    drop_spo2_features(files)


def test_spo2_explained_missing_is_partial(tmp_path: Path) -> None:
    files = prepared()
    strip_spo2_evidence(files)
    files["xalgo/firmware_decode_status.csv"] = a.cb(
        ["device_id", "raw_packet_id", "status", "reference_profile"],
        [["1", "10", "timestamp_offset_unverified", "apollo330p_r18_c5826745"]],
    )
    proc, report, markdown = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert proc.returncode == 2, proc.stderr
    assert report is not None
    assert report["status"] == "WARN_OR_PARTIAL"
    assert report["plates"]["spo2"]["status"] == "WARN_OR_PARTIAL"
    assert "MISSING_EXPLAINED" in report["plates"]["spo2"]["codes"]
    assert report["plates"]["alg003_completeness"]["status"] == "WARN_OR_PARTIAL"
    blob = markdown + json.dumps(report)
    assert "timestamp_offset_unverified" not in blob
    assert "apollo330p_r18_c5826745" not in blob
    assert_redacted(proc, report, markdown)


def rezip_with_flipped_entry(blob: bytes, name: str) -> bytes:
    stored: dict[str, bytes] = {}
    with zipfile.ZipFile(io.BytesIO(blob)) as zipped:
        for info in zipped.infolist():
            stored[info.filename] = zipped.read(info)
    original = bytearray(stored[name])
    original[-1] ^= 0x01
    stored[name] = bytes(original)
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zipped:
        for path, data in stored.items():
            zipped.writestr(path, data)
    return buf.getvalue()


def test_validate_failure_forces_exit_1(tmp_path: Path) -> None:
    files = prepared()
    blob = rezip_with_flipped_entry(pack(files), f"{a.DIR}/own_ring/hr.csv")
    proc, report, _ = run_cli(tmp_path, encrypt_rce(blob), expectation=a.expectation_doc())
    assert proc.returncode == 1, proc.stderr
    assert report is not None
    assert report["status"] == "FAIL"
    assert report["plates"]["validate_export"]["status"] == "FAIL"
    assert report["plates"]["spo2"]["status"] == "PASS"
    assert report["plates"]["r18_hrv"]["hrv_source"] == "ibi_csv"


def test_alg003_failure_forces_exit_1(tmp_path: Path) -> None:
    files = prepared(include_own_spo2=False)
    proc, report, _ = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert proc.returncode == 1, proc.stderr
    assert report is not None
    assert report["status"] == "FAIL"
    assert report["plates"]["alg003_completeness"]["status"] == "FAIL"
    assert report["plates"]["validate_export"]["status"] == "PASS"
    assert report["plates"]["alg004_signal_quality"]["status"] == "PASS"
    assert report["plates"]["spo2"]["status"] == "PASS"
    assert report["plates"]["spo2"]["source"] == "samples_all"


def flatten_ppg_red(files: dict[str, bytes]) -> None:
    path = "xalgo/raw_ppg_acc.csv"
    header, body = read_csv(files[path])
    column = header.index("red_i32")
    for row in body:
        row[column] = "1000"
    rewrite(files, path, header, body)


def test_alg004_failure_forces_exit_1(tmp_path: Path) -> None:
    files = prepared()
    flatten_ppg_red(files)
    proc, report, _ = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=a.expectation_doc())
    assert proc.returncode == 1, proc.stderr
    assert report is not None
    assert report["status"] == "FAIL"
    quality = report["plates"]["alg004_signal_quality"]
    assert quality["status"] == "FAIL"
    assert "PPG_FLATLINE" in quality["codes"]
    assert "IBI_CSV_EMPTY_COVERED_BY_STREAM_FEATURES" not in quality["codes"]
    assert report["plates"]["validate_export"]["status"] == "PASS"
    assert report["plates"]["alg003_completeness"]["status"] == "PASS"
    assert report["plates"]["spo2"]["status"] == "PASS"


def test_missing_expectation_is_partial(tmp_path: Path) -> None:
    files = prepared()
    proc, report, _ = run_cli(tmp_path, encrypt_rce(pack(files)), expectation=None)
    assert proc.returncode == 2, proc.stderr
    assert report is not None
    assert report["status"] == "WARN_OR_PARTIAL"
    assert report["plates"]["validate_export"]["status"] == "WARN_OR_PARTIAL"
    assert report["plates"]["alg003_completeness"]["status"] == "WARN_OR_PARTIAL"


def test_redaction_overwrite_and_no_plaintext(tmp_path: Path) -> None:
    files = prepared()
    files["labels/period.csv"] = a.cb(["id"], [[MARKER]])
    plain = pack(files)
    with zipfile.ZipFile(io.BytesIO(plain)) as zipped:
        assert MARKER.encode() in zipped.read("labels/period.csv")
    encrypted = encrypt_rce(plain)
    assert MARKER.encode() not in encrypted
    proc, report, markdown = run_cli(
        tmp_path, encrypted, expectation=a.expectation_doc(), key_mode="file",
    )
    assert proc.returncode == 0, proc.stderr
    assert report is not None and report["status"] == "PASS"
    assert_redacted(proc, report, markdown)
    json_path = tmp_path / "acceptance.json"
    md_path = tmp_path / "acceptance.md"
    json_before = json_path.read_bytes()
    md_before = md_path.read_bytes()
    names_before = sorted(path.name for path in tmp_path.iterdir() if path.is_file())
    assert names_before == ["acceptance.json", "acceptance.md", "expectation.json", "pkg.rce", "synth.key"]
    for path in tmp_path.rglob("*"):
        if path.is_file():
            assert MARKER.encode() not in path.read_bytes()
            assert path.suffix.lower() not in {".zip", ".csv"}
    proc2, _, _ = run_cli(tmp_path, encrypted, expectation=a.expectation_doc(), key_mode="file")
    assert proc2.returncode == 1
    assert proc2.stdout.strip() == "FAIL"
    assert "REPORT_OUTPUT_EXISTS_OR_ALIASES_INPUT" in proc2.stderr
    assert json_path.read_bytes() == json_before
    assert md_path.read_bytes() == md_before
    assert sorted(path.name for path in tmp_path.iterdir() if path.is_file()) == names_before
    assert KEY_TEXT not in proc2.stdout + proc2.stderr
    assert a.PARTICIPANT not in proc2.stdout + proc2.stderr


def test_inline_key_rejected(tmp_path: Path) -> None:
    files = prepared()
    proc, report, markdown = run_cli(
        tmp_path,
        encrypt_rce(pack(files)),
        expectation=a.expectation_doc(),
        key_mode="none",
        extra=["--key", KEY_TEXT],
    )
    assert proc.returncode == 1
    assert report is not None
    assert report["status"] == "FAIL"
    assert report["code"] == "KEY_CLI_ARG_REJECTED"
    assert_redacted(proc, report, markdown)


def test_wrong_key_fails_closed(tmp_path: Path) -> None:
    files = prepared()
    proc, report, markdown = run_cli(
        tmp_path,
        encrypt_rce(pack(files)),
        expectation=a.expectation_doc(),
        key_text=WRONG_KEY_TEXT,
    )
    assert proc.returncode == 1
    assert report is not None
    assert report["status"] == "FAIL"
    assert report["code"] == "RCE_AUTHENTICATION_FAILED"
    assert_redacted(proc, report, markdown)


def load_acceptance():
    spec = importlib.util.spec_from_file_location("alg008_acceptance_report", SCRIPT)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.path.insert(0, str(SCRIPT.parent))
    spec.loader.exec_module(module)
    return module


def test_mixed_session_hrv_sources_stay_visible() -> None:
    """Two sessions must keep their own sources, and the package label must be mixed."""
    files = prepared()
    extra, _ = fallback_feature_rows()
    append_features(files, extra)
    with zipfile.ZipFile(io.BytesIO(pack(files))) as zf:
        stored = {info.filename: zf.read(info) for info in zf.infolist() if not info.is_dir()}
    second_dir = "sessions/20261118_EXERCISE_002"
    prefix = a.DIR + "/"
    for path, blob in list(stored.items()):
        if path.startswith(prefix):
            stored[second_dir + "/" + path[len(prefix):]] = blob
    rewrite(
        stored,
        f"{second_dir}/own_ring/ibi.csv",
        ["metric", "ts_utc", "ts_local", "ibi_ms", "amplitude", "quality", "in_session"],
        [],
    )
    manifest = json.loads(stored["manifest.json"].decode("utf-8"))
    second = dict(manifest["sessions"][0])
    second["dir"] = second_dir
    second["session_id"] = "synthetic-session-B"
    manifest["sessions"].append(second)
    stored["manifest.json"] = json.dumps(manifest).encode("utf-8")
    tool = load_acceptance()
    report = tool.build_report(stored, b"not-a-zip", None, "0" * 64)
    markdown = tool.render_md(report)
    hrv = report["plates"]["r18_hrv"]
    assert [item["hrv_source"] for item in hrv["sessions"]] == [
        "ibi_csv",
        "stream_features_v2_fallback",
    ]
    assert hrv["hrv_source"] == "mixed"
    assert report["hrv_source"] == "mixed"
    assert "HRV_SOURCE_CONFLICT" in hrv["codes"]
    assert "| 1 | ibi_csv |" in markdown
    assert "| 2 | stream_features_v2_fallback |" in markdown
    assert "hrv_source: `mixed`" in markdown


def test_unrelated_decode_status_does_not_explain_empty_spo2(tmp_path: Path) -> None:
    files = prepared()
    strip_spo2_evidence(files)
    files["xalgo/firmware_decode_status.csv"] = a.cb(
        ["device_id", "raw_packet_id", "status", "reference_profile"],
        [["1", "10", "ppg_packet_gap", "apollo330p_r18_c5826745"]],
    )
    unrelated = tmp_path / "unrelated"
    unrelated.mkdir()
    proc, report, markdown = run_cli(
        unrelated,
        encrypt_rce(pack(files)),
        expectation=a.expectation_doc(),
    )
    assert proc.returncode == 1, proc.stderr
    assert report is not None
    spo2 = report["plates"]["spo2"]
    assert spo2["status"] == "FAIL"
    assert "EMPTY_STREAM_WITHOUT_REASON" in spo2["codes"]
    assert "MISSING_EXPLAINED" not in spo2["codes"]
    blob = markdown + json.dumps(report)
    assert "ppg_packet_gap" not in blob
    assert "apollo330p_r18_c5826745" not in blob

    files = prepared()
    strip_spo2_evidence(files)
    slice_path = f"{a.DIR}/slice_manifest.json"
    document = json.loads(files[slice_path].decode("utf-8"))
    document["unavailable_streams"] = {"own_ring/spo2.csv": "NO_SAMPLES_IN_WINDOW"}
    files[slice_path] = json.dumps(document).encode("utf-8")
    explained = tmp_path / "explained"
    explained.mkdir()
    proc, report, markdown = run_cli(
        explained,
        encrypt_rce(pack(files)),
        expectation=a.expectation_doc(),
    )
    assert report is not None
    spo2 = report["plates"]["spo2"]
    assert spo2["status"] == "WARN_OR_PARTIAL"
    assert "MISSING_EXPLAINED" in spo2["codes"]
    assert "NO_SAMPLES_IN_WINDOW" not in markdown + json.dumps(report)
