"""ALG-003: Purely synthetic pytest suite for tools/verify_collection_completeness.py.

No real participant data, no real research keys, no team passwords.
Covers:
  - Valid control (.rce in-memory decrypt, 695 B & 495 B RAW frames, all 5 streams PASS)
  - Section 3A: Security boundaries & container entry (4 cases + RCE auth/header tests)
  - Section 3B: Cross-ring isolation (3 cases reproducing main ExportZipBuilder bugs)
  - Section 3C: Five real-collection streams (17 cases, incorporating Section 5 errata)
  - Section 3D: Explained missing vs silent missing (3 cases)
"""
from __future__ import annotations

import base64
import csv
import hashlib
import io
import json
import struct
import subprocess
import sys
import zipfile
from pathlib import Path

import pytest
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

WT_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = WT_ROOT / "tools" / "verify_collection_completeness.py"

# Published synthetic test key only (32 bytes).
KEY = bytes(range(32))
KEY_TEXT = base64.urlsafe_b64encode(KEY).decode().rstrip("=")
WRONG_KEY_TEXT = base64.urlsafe_b64encode(bytes(reversed(range(32)))).decode().rstrip("=")

START_EPOCH = 1794960000  # 2026-11-18T00:00:00Z
START = "2026-11-18T00:00:00Z"
END = "2026-11-18T00:00:10Z"
DIR = "sessions/20261118_EXERCISE_001"
SID = "synthetic-session-A"
SERIAL = "SYNTHETIC-RING-A"
PARTICIPANT = "SYNTHETIC-OWNER-A"


def jb(doc: object) -> bytes:
    return json.dumps(doc, ensure_ascii=False).encode("utf-8")


def cb(header: list[str], rows: list[list[object]] = ()) -> bytes:
    buf = io.StringIO(newline="")
    writer = csv.writer(buf, lineterminator="\n")
    writer.writerow(header)
    writer.writerows(rows)
    return ("\ufeff" + buf.getvalue()).encode("utf-8")


def iso_utc(epoch_ms: int) -> str:
    from datetime import datetime, timezone

    dt = datetime.fromtimestamp(epoch_ms / 1000.0, tz=timezone.utc)
    if epoch_ms % 1000:
        return dt.strftime("%Y-%m-%dT%H:%M:%S.") + f"{epoch_ms % 1000:03d}Z"
    return dt.strftime("%Y-%m-%dT%H:%M:%SZ")


def make_raw_v2_695(
    anchor_s: int,
    session: int = 123,
    seq: int = 0,
    sample_index: int = 0,
    count: int = 25,
    temp_count: int = 1,
    all_zero_acc: bool = False,
    proto_ver: int = 2,
    drop_count: int = 0,
) -> bytes:
    """Build a valid 695-byte Apollo R18 streamRaw packet (proto 2 or 3)."""
    buf = bytearray(695)
    buf[0] = 0
    buf[1] = proto_ver
    struct.pack_into("<H", buf, 2, session)
    struct.pack_into("<I", buf, 4, seq)
    struct.pack_into("<I", buf, 8, anchor_s)
    struct.pack_into("<I", buf, 12, sample_index)
    buf[16] = 1  # wear_raw
    buf[17] = count
    buf[18] = temp_count
    buf[19] = 0  # flags (high nibble must be 0)
    buf[20] = drop_count
    for i in range(count):
        base = 21 + i * 20
        red = 100000 + (i % 5) * 100 + seq * 10
        ir = 200000 + (i % 7) * 80
        env = 500 + i
        green = 150000 + (i % 3) * 120
        uv = 300 + (i % 4)
        struct.pack_into("<iiiii", buf, base, red, ir, env, green, uv)
        acc_base = 521 + i * 6
        if all_zero_acc:
            ax, ay, az = 0, 0, 0
        else:
            ax = -100 + i * 3
            ay = 50 - i * 2
            az = 16384 + (i % 5) - 2
        struct.pack_into("<hhh", buf, acc_base, ax, ay, az)
    for t in range(temp_count):
        tbase = 671 + t * 12
        skin_centi = 3350 + t * 10
        heat_raw = 4200 + t * 5
        heat_uv_centi = 1250 + t * 15
        flux_raw = 3340
        struct.pack_into("<hii h", buf, tbase, skin_centi, heat_raw, heat_uv_centi, flux_raw)
    return bytes(buf)


def make_raw_v1_495(
    anchor_s: int,
    session: int = 123,
    sample_index: int = 0,
    count: int = 25,
    all_zero_acc: bool = False,
) -> bytes:
    """Build a valid 495-byte legacy RAW v1 packet."""
    buf = bytearray(495)
    buf[0] = 1
    struct.pack_into("<H", buf, 1, session)
    struct.pack_into("<I", buf, 7, anchor_s)
    struct.pack_into("<I", buf, 11, sample_index)
    buf[16] = count
    buf[17] = 0
    for i in range(count):
        if all_zero_acc:
            ax, ay, az = 0, 0, 0
        else:
            ax, ay, az = -50 + i, 20 + i, 16000 - i
        struct.pack_into("<hhh", buf, 320 + i * 6, ax, ay, az)
    return bytes(buf)


def frame_waveforms(payloads: list[tuple[int, bytes]]) -> bytes:
    out = bytearray()
    for host_ms, payload in payloads:
        out += struct.pack("<QI", host_ms, len(payload))
        out += payload
    return bytes(out)


def expectation_doc() -> dict:
    return {
        "schema_version": 1,
        "enrollmentId": 1,
        "participant": PARTICIPANT,
        "sessionIds": [SID],
        "deviceIds": [1],
        "devices": [{"ring_type": "XALGO", "serial": SERIAL}],
        "forbidden": {
            "participants": ["SYNTHETIC-OWNER-B"],
            "sessionIds": ["synthetic-session-B"],
            "deviceSerials": ["SYNTHETIC-RING-B"],
        },
    }


def build_control_files(
    *,
    seconds: int = 10,
    raw_version: int = 2,
    all_zero_acc: bool = False,
    include_own_spo2: bool = True,
) -> dict[str, bytes]:
    """Build a fully valid synthetic export file map (before manifest.json)."""
    files: dict[str, bytes] = {}
    end_iso = iso_utc((START_EPOCH + seconds) * 1000)
    summary = {
        "session_id": SID,
        "dir": DIR,
        "kind": "EXERCISE",
        "status": "ENDED",
        "start_utc": START,
        "end_utc": end_iso,
        "pad_s": 120,
    }
    session = dict(
        summary,
        session_dir=DIR,
        ring_session_id=123,
        ring_mark_start_state="CONFIRMED",
        ring_mark_end_state="ACKED",
        ring_mark_start_ring_utc=START,
        raw_acc_source="REALTIME_RAW_25HZ",
        raw_acc_packet_version=raw_version,
        raw_acc_sample_hz=25,
        raw_acc_axis_unit="signed_int16_counts",
    )
    files[f"{DIR}/session.json"] = jb({"layout_version": 2, "session": session, "labels": [], "attachments": []})
    files["sessions/index.csv"] = cb(
        ["session_id", "kind", "start_utc", "end_utc", "status", "session_dir", "start_local", "activity_type_id", "name_zh"],
        [[SID, "EXERCISE", START, end_iso, "ENDED", DIR, "2026-11-18 08:00:00.000", "1", "步行"]],
    )
    files["sessions/night_index.csv"] = cb(["night_local_date", "session_id"])
    for label_path in (
        "labels/period.csv",
        "labels/period_daily.csv",
        "labels/lh_test.csv",
        "labels/not_tested.csv",
        "labels/not_worn.csv",
        "labels/sleep_diary.csv",
    ):
        files[label_path] = cb(["id"])
    files["labels/attachments.csv"] = cb(["attachment_id", "sha256", "bytes", "exif_stripped", "zip_path"])
    files["sync_sessions.csv"] = cb(["ring_type", "device_serial"], [["XALGO", SERIAL]])
    files["oura/capture/manifest.tsv"] = b"path\tbytes\tsha256\n"

    # Build raw waveform packets + derived CSV rows
    raw_frames: list[tuple[int, bytes]] = []
    ppg_acc_rows: list[list[object]] = []
    acc_rows: list[list[object]] = []
    raw_temp_rows: list[list[object]] = []
    skin_temp_rows: list[list[object]] = []
    hr_rows: list[list[object]] = []
    hr_1hz_rows: list[list[object]] = []
    spo2_rows: list[list[object]] = []
    samples_all_rows: list[list[object]] = []
    xalgo_hr_rows: list[list[object]] = []
    xalgo_temp_rows: list[list[object]] = []
    xalgo_spo2_rows: list[list[object]] = []
    stream_feat_rows: list[list[object]] = []

    for s in range(seconds):
        anchor_s = START_EPOCH + s
        ts_sec = iso_utc(anchor_s * 1000)
        ts_local = f"2026-11-18 08:00:{s:02d}.000"
        if raw_version == 2:
            pkt = make_raw_v2_695(
                anchor_s, session=123, seq=s, sample_index=s * 25, count=25, temp_count=1, all_zero_acc=all_zero_acc
            )
        else:
            pkt = make_raw_v1_495(anchor_s, session=123, sample_index=s * 25, count=25, all_zero_acc=all_zero_acc)
        raw_frames.append((anchor_s * 1000, pkt))

        for i in range(25):
            pt_ms = anchor_s * 1000 + i * 40
            pt_iso = iso_utc(pt_ms)
            if raw_version == 2:
                red, ir, env, green, uv = struct.unpack_from("<iiiii", pkt, 21 + i * 20)
                ax, ay, az = struct.unpack_from("<hhh", pkt, 521 + i * 6)
                layout = "stream_v2_695"
            else:
                red, ir, env, green, uv = 100000 + i * 10, 200000 + i * 5, 500 + i, 150000 + i * 8, 300 + (i % 4)
                ax, ay, az = struct.unpack_from("<hhh", pkt, 320 + i * 6)
                layout = "stream_v1_495"
            ppg_acc_rows.append([
                1, s + 1, s + 1, layout, anchor_s, 0, pt_iso, i * 40, 123, s, s * 25 + i,
                0, 0, 1, "", "", "", red, ir, env, green, uv, ax, ay, az, 25,
            ])
            acc_rows.append([pt_iso, ts_local, ax, ay, az, "true"])

        skin_c = round(33.5 + 0.05 * s, 2)
        raw_temp_rows.append([1, s + 1, s + 1, "stream_v2_695", anchor_s, 0, ts_sec, skin_c, 4200 + s, 12.5 + s * 0.1, "", 3340])
        skin_temp_rows.append(["SKIN_TEMP", ts_sec, ts_local, skin_c, "", "", "true"])
        xalgo_temp_rows.append([ts_sec, ts_local, skin_c])
        samples_all_rows.append(["XALGO", SERIAL, "SKIN_TEMP", ts_sec, ts_local, 1, skin_c, "", "", "", "RING", "{}"])

        bpm = 65 + (s % 5)
        hr_rows.append(["HR", ts_sec, ts_local, bpm, "", 100, "true"])
        hr_1hz_rows.append(["HR", ts_sec, ts_local, bpm, "", 100, "true"])
        xalgo_hr_rows.append([ts_sec, ts_local, bpm])
        samples_all_rows.append(["XALGO", SERIAL, "HR", ts_sec, ts_local, 2, bpm, "", "", 100, "RING", "{}"])

        spo2_val = 98
        raw_sqi = 850
        scaled_sqi = 85
        spo2_rows.append(["SPO2_PCT", ts_sec, ts_local, spo2_val, "", scaled_sqi, "true"])
        xalgo_spo2_rows.append([ts_sec, ts_local, spo2_val])
        samples_all_rows.append(["XALGO", SERIAL, "SPO2_PCT", ts_sec, ts_local, 127, spo2_val, "", "", scaled_sqi, "RING", '{"quality_scale_divisor":10}'])
        stream_feat_rows.append([
            1, 100 + s, 123, 2, 27, "SPO2_EX", 8, 0, ts_sec, "", "00" * 8,
            json.dumps({"timestamp": anchor_s, "spo2": spo2_val, "reserved": 0, "spo2_sqi": raw_sqi}), "false",
        ])

    wave_bytes = frame_waveforms(raw_frames)
    wave_arc = "xalgo/waveform/sleep_raw/synthetic_raw.bin"
    files[wave_arc] = wave_bytes

    files["samples_all.csv"] = cb(
        ["ring_type", "device_serial", "metric", "ts_utc", "ts_local", "seq", "value", "value2", "end_utc", "quality", "source", "extra_json"],
        samples_all_rows,
    )
    files["xalgo/raw_packets.csv"] = cb(["kind", "device_ts", "host_ts_utc", "ts_utc", "ts_local", "raw_hex", "decoded_json"])
    files["xalgo/raw_ppg_acc.csv"] = cb(
        [
            "device_id", "first_raw_packet_id", "last_raw_packet_id", "layout", "device_timestamp_s",
            "timestamp_offset_sec", "ts_utc", "offset_ms", "session_id", "packet_seq", "sample_index",
            "flags", "drop_count", "wear_raw", "measurement_mode_raw", "result0_raw", "result1_raw",
            "red_i32", "ir_i32", "env_i32", "green_i32", "uv_i32", "acc_x_lsb", "acc_y_lsb", "acc_z_lsb",
            "sample_rate_hz",
        ],
        ppg_acc_rows,
    )
    files["xalgo/raw_temperature.csv"] = cb(
        [
            "device_id", "first_raw_packet_id", "last_raw_packet_id", "layout", "device_timestamp_s",
            "timestamp_offset_sec", "ts_utc", "skin_temp_c", "heat_flux_adc_raw", "heat_flux_uv",
            "estimated_core_temp_c", "flux_sensor_temp_raw_centi_c",
        ],
        raw_temp_rows,
    )
    files["xalgo/stream_features_v2.csv"] = cb(
        [
            "device_id", "raw_packet_id", "session_id", "proto_ver", "feature_type", "feature_name",
            "record_bytes", "record_index", "timestamp_utc", "peak_sample_index", "record_hex",
            "record_fields_raw_json", "same_native_record_seen",
        ],
        stream_feat_rows,
    )
    files["xalgo/firmware_decode_status.csv"] = cb(["device_id", "raw_packet_id", "status", "reference_profile"])
    files["xalgo/hr.csv"] = cb(["ts_utc", "ts_local", "value"], xalgo_hr_rows)
    files["xalgo/spo2.csv"] = cb(["ts_utc", "ts_local", "value"], xalgo_spo2_rows)
    files["xalgo/temperature.csv"] = cb(["ts_utc", "ts_local", "value"], xalgo_temp_rows)
    files["oura/hr_ibi.csv"] = cb(["ts_utc", "ts_local", "ibi_ms", "amplitude", "hr_bpm", "channel", "quality"])
    files["oura/temperature.csv"] = cb(["ts_utc", "ts_local", "value"])

    # Session files
    stream_stats: dict[str, dict[str, object]] = {}

    def put_session_csv(rel: str, header: list[str], rows: list[list[object]]) -> None:
        files[f"{DIR}/{rel}"] = cb(header, rows)
        in_sess = sum(1 for r in rows if "in_session" in header and r[header.index("in_session")] == "true") if "in_session" in header else len(rows)
        stream_stats[rel] = {"rows": len(rows), "rows_in_session": in_sess, "coverage_pct": None}

    put_session_csv("clock_sync.csv", ["event", "phone_utc", "phone_local", "ring_utc", "offset_s", "source"], [])
    put_session_csv("labels.csv", ["id", "type", "value_json"], [])
    put_session_csv("own_ring/hr.csv", ["metric", "ts_utc", "ts_local", "hr_bpm", "value2", "quality", "in_session"], hr_rows)
    put_session_csv("own_ring/hr_1hz.csv", ["metric", "ts_utc", "ts_local", "hr_bpm", "value2", "quality", "in_session"], hr_1hz_rows)
    put_session_csv("own_ring/ibi.csv", ["metric", "ts_utc", "ts_local", "ibi_ms", "amplitude", "quality", "in_session"], [])
    put_session_csv("own_ring/skin_temp.csv", ["metric", "ts_utc", "ts_local", "temp_c", "value2", "quality", "in_session"], skin_temp_rows)
    put_session_csv("own_ring/core_temp.csv", ["metric", "ts_utc", "ts_local", "estimated_core_temp_c", "value2", "quality", "in_session"], [])
    put_session_csv("own_ring/motion_features.csv", ["metric", "ts_utc", "ts_local", "value", "value2", "quality", "in_session"], [])
    put_session_csv("own_ring/steps.csv", ["metric", "ts_utc", "ts_local", "steps", "value2", "quality", "in_session"], [])
    put_session_csv("own_ring/wear_events.csv", ["metric", "ts_utc", "ts_local", "wear", "value2", "quality", "in_session"], [])
    put_session_csv(
        "own_ring/ring_session_marks.csv",
        ["record_seq", "mark_kind", "ring_ts_utc", "user_ts_utc", "session_kind", "ring_session_id", "activity_type_id", "end_reason", "flags"],
        [[1, "START", START, START, "EXERCISE", 123, 1, "", 0]],
    )
    put_session_csv("own_ring/acc_raw.csv", ["ts_utc", "ts_local", "x", "y", "z", "in_session"], acc_rows)
    put_session_csv(
        "own_ring/waveform_refs.csv",
        ["kind", "file", "bytes", "record_count", "start_utc", "end_utc", "byte_offset_start", "byte_offset_end"],
        [["XALGO_SLEEP_RAW", wave_arc, len(wave_bytes), len(raw_frames), START, end_iso, 0, len(wave_bytes)]],
    )
    if include_own_spo2:
        put_session_csv("own_ring/spo2.csv", ["metric", "ts_utc", "ts_local", "spo2_pct", "value2", "quality", "in_session"], spo2_rows)

    for rel, val_col in (
        ("oura/hr_ibi.csv", "value"),
        ("oura/temperature.csv", "temp_c"),
        ("oura/motion.csv", "value"),
        ("oura/sleep_stage.csv", "stage"),
        ("oura/steps.csv", "steps"),
    ):
        put_session_csv(rel, ["metric", "ts_utc", "ts_local", val_col, "value2", "quality", "in_session"], [])

    files[f"{DIR}/slice_manifest.json"] = jb({
        "layout_version": 2,
        "session_id": SID,
        "pad_s": 120,
        "window_start_utc": iso_utc((START_EPOCH - 120) * 1000),
        "window_end_utc": iso_utc((START_EPOCH + seconds + 120) * 1000),
        "session_start_utc": START,
        "session_end_utc": end_iso,
        "unavailable_streams": {},
        "streams": stream_stats,
        "references": ["samples_all.csv", wave_arc],
    })
    return files


def rebuild_slice_manifest_counts(files: dict[str, bytes]) -> None:
    """Sync slice_manifest.json stream row counts with actual CSV contents."""
    sl_path = f"{DIR}/slice_manifest.json"
    sl = json.loads(files[sl_path].decode("utf-8"))
    for rel, stat in list(sl["streams"].items()):
        full = f"{DIR}/{rel}"
        if full not in files:
            del sl["streams"][rel]
            continue
        rows = list(csv.reader(io.StringIO(files[full].decode("utf-8-sig"))))
        header = rows[0] if rows else []
        data = rows[1:] if len(rows) > 1 else []
        stat["rows"] = len(data)
        if "in_session" in header:
            idx = header.index("in_session")
            stat["rows_in_session"] = sum(1 for r in data if r[idx] == "true")
        else:
            stat["rows_in_session"] = len(data)
    files[sl_path] = jb(sl)


def pack_zip(
    files: dict[str, bytes],
    *,
    schema_version: int = 2,
    layout_version: int = 2,
    tamper_path: str | None = None,
) -> bytes:
    """Build manifest.json and pack into an in-memory ZIP."""
    files = dict(files)
    if f"{DIR}/slice_manifest.json" in files:
        rebuild_slice_manifest_counts(files)
    end_iso = json.loads(files[f"{DIR}/session.json"].decode("utf-8"))["session"]["end_utc"]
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
        "schema_version": schema_version,
        "layout_version": layout_version,
        "export_id": 1,
        "created_utc": START,
        "timezone": "Asia/Shanghai",
        "participant": PARTICIPANT,
        "range": {"start_utc": START, "end_utc": end_iso, "mode": "FULL"},
        "app": {"version": "0.1.0", "build": 1},
        "oura_capture": {"app_version": None, "build": None, "status": {}},
        "phone": {"model": "SYNTHETIC", "android": 34},
        "devices": [{"ring_type": "XALGO", "serial": SERIAL}],
        "files": file_docs,
        "coverage": [],
        "sessions": [{
            "session_id": SID,
            "ring_session_id": 123,
            "kind": "EXERCISE",
            "dir": DIR,
            "status": "ENDED",
            "start_utc": START,
            "end_utc": end_iso,
            "pad_s": 120,
        }],
    }
    files["manifest.json"] = jb(manifest)
    if tamper_path is not None:
        files[tamper_path] = files[tamper_path] + b" "
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for path, blob in files.items():
            zf.writestr(path, blob)
    return buf.getvalue()


def encrypt_rce(zip_blob: bytes, key: bytes = KEY) -> bytes:
    nonce = b"\x01" * 12
    ct = AESGCM(key).encrypt(nonce, zip_blob, None)
    return b"RCE\x01" + nonce + ct


def make_encrypted_zip_stub() -> bytes:
    """Create a minimal ZIP whose single entry has GPBF bit 0 (encrypted) set."""
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr("manifest.json", b"{}")
    raw = bytearray(buf.getvalue())
    # Set bit 0 in Local File Header (offset 6) and Central Directory Header
    raw[6] |= 1
    cd_pos = raw.find(b"PK\x01\x02")
    assert cd_pos > 0
    raw[cd_pos + 8] |= 1
    return bytes(raw)


def run_cli(
    tmp_path: Path,
    pkg_blob: bytes,
    *,
    suffix: str = ".rce",
    expect: dict | None = None,
    key_stdin: str | None = KEY_TEXT,
    extra_args: list[str] = (),
) -> tuple[int, dict | None, subprocess.CompletedProcess]:
    pkg = tmp_path / f"pkg{suffix}"
    pkg.write_bytes(pkg_blob)
    report = tmp_path / "report.json"
    cmd = [sys.executable, str(SCRIPT), str(pkg), "--report", str(report)]
    if expect is not None:
        exp_path = tmp_path / "expectation.json"
        exp_path.write_bytes(jb(expect))
        cmd += ["--expectation", str(exp_path)]
    stdin_data = None
    if suffix == ".rce" and key_stdin is not None and not any(a.startswith("--key") for a in extra_args):
        cmd += ["--key-stdin"]
        stdin_data = key_stdin + "\n"
    cmd += list(extra_args)
    proc = subprocess.run(cmd, input=stdin_data, text=True, capture_output=True)
    rep = json.loads(report.read_text(encoding="utf-8")) if report.is_file() else None
    return proc.returncode, rep, proc


# ===========================================================================
# 2. Valid Control (ALG-003-CTRL-01) + 495B compatibility + no-expectation
# ===========================================================================


def test_alg003_ctrl_01_valid_rce_695b(tmp_path: Path) -> None:
    rce = encrypt_rce(pack_zip(build_control_files(raw_version=2)))
    rc, rep, proc = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 0, proc.stderr
    assert rep is not None
    assert rep["status"] == "PASS"
    for stream in ("ppg", "acc", "skin_temp", "hr", "hr_1hz", "spo2"):
        assert rep["streams"][stream]["status"] == "PASS"
    # Redaction check: never leak key or participant plaintext
    text = json.dumps(rep) + proc.stdout + proc.stderr
    assert KEY_TEXT not in text
    assert PARTICIPANT not in text


def test_alg003_ctrl_valid_rce_495b(tmp_path: Path) -> None:
    rce = encrypt_rce(pack_zip(build_control_files(raw_version=1)))
    rc, rep, proc = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 0, proc.stderr
    assert rep["status"] == "PASS"
    assert rep["streams"]["acc"]["status"] == "PASS"


def test_alg003_missing_expectation_is_not_verified(tmp_path: Path) -> None:
    rce = encrypt_rce(pack_zip(build_control_files(raw_version=2)))
    rc, rep, _ = run_cli(tmp_path, rce, expect=None)
    assert rc == 2
    assert rep["status"] == "NOT_VERIFIED"
    assert rep["checks"]["identity_scope"]["code"] == "INDEPENDENT_EXPECTATION_MISSING"


# ===========================================================================
# 3A. Security boundaries & container entry
# ===========================================================================


def test_alg003_sec_01_rejects_inline_cli_key(tmp_path: Path) -> None:
    rce = encrypt_rce(pack_zip(build_control_files()))
    rc, rep, proc = run_cli(tmp_path, rce, key_stdin=None, extra_args=["--key", KEY_TEXT])
    assert rc == 1
    assert rep is not None and rep["code"] == "KEY_CLI_ARG_REJECTED"
    assert KEY_TEXT not in proc.stdout and KEY_TEXT not in proc.stderr and KEY_TEXT not in json.dumps(rep)


def test_alg003_sec_01_rejects_inline_key_b64(tmp_path: Path) -> None:
    rce = encrypt_rce(pack_zip(build_control_files()))
    rc, rep, proc = run_cli(tmp_path, rce, key_stdin=None, extra_args=[f"--key-b64={KEY_TEXT}"])
    assert rc == 1
    assert rep is not None and rep["code"] == "KEY_CLI_ARG_REJECTED"
    assert KEY_TEXT not in proc.stdout and KEY_TEXT not in proc.stderr


def test_alg003_sec_02_rejects_encrypted_zip(tmp_path: Path) -> None:
    rc, rep, _ = run_cli(tmp_path, make_encrypted_zip_stub(), suffix=".zip", expect=expectation_doc())
    assert rc == 3
    assert rep["status"] == "UNSUPPORTED"
    assert rep["code"] == "UNSUPPORTED_ENCRYPTED_ZIP"


def test_alg003_sec_03_rejects_unsupported_schema(tmp_path: Path) -> None:
    rce = encrypt_rce(pack_zip(build_control_files(), schema_version=1))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 3
    assert rep["status"] == "UNSUPPORTED"
    assert rep["code"] == "UNSUPPORTED_EXPORT_SCHEMA"


def test_alg003_sec_03_rejects_unsupported_layout_version(tmp_path: Path) -> None:
    rce = encrypt_rce(pack_zip(build_control_files(), layout_version=1))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 3
    assert rep["status"] == "UNSUPPORTED"
    assert rep["code"] == "UNSUPPORTED_EXPORT_SCHEMA"


def test_alg003_sec_04_rejects_tampered_csv_hash(tmp_path: Path) -> None:
    rce = encrypt_rce(pack_zip(build_control_files(), tamper_path="samples_all.csv"))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["status"] == "FAIL"
    assert rep["code"] == "BASELINE_INTEGRITY_FAILED"


def test_alg003_sec_wrong_rce_key_fails_without_leak(tmp_path: Path) -> None:
    rce = encrypt_rce(pack_zip(build_control_files()))
    rc, rep, proc = run_cli(tmp_path, rce, key_stdin=WRONG_KEY_TEXT, expect=expectation_doc())
    assert rc == 1
    assert rep["status"] == "FAIL"
    assert rep["code"] == "RCE_AUTHENTICATION_FAILED"
    assert WRONG_KEY_TEXT not in proc.stdout + proc.stderr + json.dumps(rep)


# ===========================================================================
# 3B. Cross-ring isolation (main ExportZipBuilder bugs)
# ===========================================================================


def test_alg003_iso_01_oura_csv_contains_xalgo_data(tmp_path: Path) -> None:
    files = build_control_files()
    # Reproduce main ExportZipBuilder.kt:325-330 bug: XALGO HR leaks into oura/hr_ibi.csv
    files["oura/hr_ibi.csv"] = cb(
        ["ts_utc", "ts_local", "ibi_ms", "amplitude", "hr_bpm", "channel", "quality"],
        [[START, "2026-11-18 08:00:00.000", "", "", 65, "", 100]],
    )
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["status"] == "FAIL"
    assert "OURA_CSV_CONTAINS_XALGO_DATA" in rep["codes"]


def test_alg003_iso_01_oura_temp_contains_xalgo_data(tmp_path: Path) -> None:
    files = build_control_files()
    files["oura/temperature.csv"] = cb(["ts_utc", "ts_local", "value"], [[START, "2026-11-18 08:00:00.000", 33.5]])
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["status"] == "FAIL"
    assert "OURA_CSV_CONTAINS_XALGO_DATA" in rep["codes"]


@pytest.mark.parametrize("dropped_path", ["xalgo/hr.csv", "xalgo/spo2.csv", "xalgo/temperature.csv"])
def test_alg003_iso_02_xalgo_csv_silently_dropped(tmp_path: Path, dropped_path: str) -> None:
    files = build_control_files()
    # Reproduce main ExportZipBuilder.kt:355-357 bug: xalgo/{hr,spo2,temperature}.csv is header-only
    files[dropped_path] = cb(["ts_utc", "ts_local", "value"], [])
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["status"] == "FAIL"
    assert "XALGO_EXPORT_CSV_SILENTLY_DROPPED" in rep["codes"]


def test_alg003_iso_03_core_temp_pollutes_skin_temp(tmp_path: Path) -> None:
    files = build_control_files()
    files[f"{DIR}/own_ring/skin_temp.csv"] = cb(
        ["metric", "ts_utc", "ts_local", "temp_c", "value2", "quality", "in_session"],
        [["CORE_TEMP", START, "2026-11-18 08:00:00.000", 36.8, "", "", "true"]],
    )
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["status"] == "FAIL"
    assert "CORE_TEMP_POLLUTES_SKIN_TEMP" in rep["codes"]


# ===========================================================================
# 3C1. 25 Hz PPG (4 cases)
# ===========================================================================


def test_alg003_ppg_01_raw_columns_missing(tmp_path: Path) -> None:
    files = build_control_files()
    files["xalgo/raw_ppg_acc.csv"] = cb(["device_id", "ts_utc", "ir_i32"], [[1, START, 200000]])
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["ppg"]["status"] == "FAIL"
    assert "PPG_RAW_COLUMNS_MISSING" in rep["streams"]["ppg"]["codes"]


def test_alg003_ppg_02_all_constant_or_zero(tmp_path: Path) -> None:
    files = build_control_files()
    rows = list(csv.reader(io.StringIO(files["xalgo/raw_ppg_acc.csv"].decode("utf-8-sig"))))
    header, body = rows[0], rows[1:]
    for col in ("red_i32", "ir_i32", "env_i32", "green_i32", "uv_i32"):
        idx = header.index(col)
        for r in body:
            r[idx] = "0"
    files["xalgo/raw_ppg_acc.csv"] = cb(header, body)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["ppg"]["status"] == "FAIL"
    assert "PPG_ALL_CONSTANT_OR_ZERO" in rep["streams"]["ppg"]["codes"]


def test_alg003_ppg_03_continuity_gap_or_low_rate(tmp_path: Path) -> None:
    files = build_control_files()
    rows = list(csv.reader(io.StringIO(files["xalgo/raw_ppg_acc.csv"].decode("utf-8-sig"))))
    header, body = rows[0], rows[1:]
    # Keep only 1 in 5 rows -> 5 Hz (< 20 Hz threshold) + sample_index gaps
    files["xalgo/raw_ppg_acc.csv"] = cb(header, body[::5])
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["ppg"]["status"] == "FAIL"
    assert "PPG_CONTINUITY_OR_RATE_BELOW_THRESHOLD" in rep["streams"]["ppg"]["codes"]


def test_alg003_ppg_04_decode_failure_unaccounted(tmp_path: Path) -> None:
    files = build_control_files()
    rows = list(csv.reader(io.StringIO(files["xalgo/raw_ppg_acc.csv"].decode("utf-8-sig"))))
    files["xalgo/raw_ppg_acc.csv"] = cb(rows[0], [])
    # waveform .bin still present, firmware_decode_status.csv is empty
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["ppg"]["status"] == "FAIL"
    assert "PPG_DECODE_FAILURE_UNACCOUNTED" in rep["streams"]["ppg"]["codes"]


# ===========================================================================
# 3C2. 25 Hz ACC (4 cases, incorporating Section 5.1 #1 acc_x_lsb)
# ===========================================================================


def test_alg003_acc_01_invalid_int16_in_raw_ppg_acc_lsb(tmp_path: Path) -> None:
    files = build_control_files()
    rows = list(csv.reader(io.StringIO(files["xalgo/raw_ppg_acc.csv"].decode("utf-8-sig"))))
    header, body = rows[0], rows[1:]
    body[0][header.index("acc_x_lsb")] = "40000"
    files["xalgo/raw_ppg_acc.csv"] = cb(header, body)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["acc"]["status"] == "FAIL"
    assert "ACC_INVALID_INT16" in rep["streams"]["acc"]["codes"]


def test_alg003_acc_01_invalid_float_in_acc_raw(tmp_path: Path) -> None:
    files = build_control_files()
    rows = list(csv.reader(io.StringIO(files[f"{DIR}/own_ring/acc_raw.csv"].decode("utf-8-sig"))))
    header, body = rows[0], rows[1:]
    body[0][header.index("x")] = "1.5"
    files[f"{DIR}/own_ring/acc_raw.csv"] = cb(header, body)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["acc"]["status"] == "FAIL"
    assert "ACC_INVALID_INT16" in rep["streams"]["acc"]["codes"]


def test_alg003_acc_02_row_has_no_documented_raw_source(tmp_path: Path) -> None:
    files = build_control_files()
    rows = list(csv.reader(io.StringIO(files[f"{DIR}/own_ring/acc_raw.csv"].decode("utf-8-sig"))))
    header, body = rows[0], rows[1:]
    body[0][header.index("x")] = "12345"  # does not match .bin payload
    files[f"{DIR}/own_ring/acc_raw.csv"] = cb(header, body)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["acc"]["status"] == "FAIL"
    assert "ACC_ROW_HAS_NO_DOCUMENTED_RAW_SOURCE" in rep["streams"]["acc"]["codes"]


def test_alg003_acc_03_all_zero_flatline(tmp_path: Path) -> None:
    files = build_control_files(all_zero_acc=True)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["acc"]["status"] == "FAIL"
    assert "ACC_ALL_ZERO_FLATLINE" in rep["streams"]["acc"]["codes"]


def test_alg003_acc_04_metadata_contradiction(tmp_path: Path) -> None:
    files = build_control_files()
    files[f"{DIR}/own_ring/acc_raw.csv"] = cb(["ts_utc", "ts_local", "x", "y", "z", "in_session"], [])
    # session.json still says raw_acc_source="REALTIME_RAW_25HZ"
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["acc"]["status"] == "FAIL"
    assert "ACC_METADATA_CONTRADICTION" in rep["streams"]["acc"]["codes"]


# ===========================================================================
# 3C3. 1 Hz Skin Temperature + Heat Flux (3 cases)
# ===========================================================================


def test_alg003_temp_01_sentinel_or_out_of_range(tmp_path: Path) -> None:
    files = build_control_files()
    rows = list(csv.reader(io.StringIO(files["xalgo/raw_temperature.csv"].decode("utf-8-sig"))))
    header, body = rows[0], rows[1:]
    body[0][header.index("skin_temp_c")] = "-327.68"
    files["xalgo/raw_temperature.csv"] = cb(header, body)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["skin_temp"]["status"] == "FAIL"
    assert "TEMP_SENTINEL_OR_OUT_OF_RANGE" in rep["streams"]["skin_temp"]["codes"]


def test_alg003_temp_02_heat_flux_missing(tmp_path: Path) -> None:
    files = build_control_files()
    rows = list(csv.reader(io.StringIO(files["xalgo/raw_temperature.csv"].decode("utf-8-sig"))))
    header, body = rows[0], rows[1:]
    body[0][header.index("heat_flux_uv")] = ""
    files["xalgo/raw_temperature.csv"] = cb(header, body)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["skin_temp"]["status"] == "FAIL"
    assert "TEMP_HEAT_FLUX_MISSING" in rep["streams"]["skin_temp"]["codes"]


def test_alg003_temp_03_rate_below_1hz(tmp_path: Path) -> None:
    files = build_control_files()
    rows = list(csv.reader(io.StringIO(files["xalgo/raw_temperature.csv"].decode("utf-8-sig"))))
    # raw_temperature.csv is empty; own_ring/skin_temp.csv only has 60s-spaced low-rate samples
    files["xalgo/raw_temperature.csv"] = cb(rows[0], [])
    t0 = iso_utc(START_EPOCH * 1000)
    t1 = iso_utc((START_EPOCH + 60) * 1000)
    files[f"{DIR}/own_ring/skin_temp.csv"] = cb(
        ["metric", "ts_utc", "ts_local", "temp_c", "value2", "quality", "in_session"],
        [
            ["SKIN_TEMP", t0, "2026-11-18 08:00:00.000", 33.5, "", "", "true"],
            ["SKIN_TEMP", t1, "2026-11-18 08:01:00.000", 33.6, "", "", "false"],
        ],
    )
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["skin_temp"]["status"] == "FAIL"
    assert "TEMP_RATE_BELOW_1HZ" in rep["streams"]["skin_temp"]["codes"]


# ===========================================================================
# 3C4. HR (normal + 1 Hz, incorporating Section 5.1 #2 and #3)
# ===========================================================================


def test_alg003_hr_01_value_out_of_range(tmp_path: Path) -> None:
    files = build_control_files()
    rows = list(csv.reader(io.StringIO(files[f"{DIR}/own_ring/hr.csv"].decode("utf-8-sig"))))
    header, body = rows[0], rows[1:]
    body[0][header.index("hr_bpm")] = "300"
    files[f"{DIR}/own_ring/hr.csv"] = cb(header, body)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["hr"]["status"] == "FAIL"
    assert "HR_VALUE_OUT_OF_RANGE" in rep["streams"]["hr"]["codes"]


def test_alg003_hr_02_hr1hz_masqueraded_by_low_rate_or_wrong_seq(tmp_path: Path) -> None:
    files = build_control_files()
    # samples_all.csv marks HR rows as seq=0 (ordinary HR), not seq=2 (HR_1HZ), and spacing is 5s
    srows = list(csv.reader(io.StringIO(files["samples_all.csv"].decode("utf-8-sig"))))
    sh, sb = srows[0], srows[1:]
    seq_idx = sh.index("seq")
    metric_idx = sh.index("metric")
    for r in sb:
        if r[metric_idx] == "HR":
            r[seq_idx] = "0"
    files["samples_all.csv"] = cb(sh, sb)
    hrows = list(csv.reader(io.StringIO(files[f"{DIR}/own_ring/hr_1hz.csv"].decode("utf-8-sig"))))
    files[f"{DIR}/own_ring/hr_1hz.csv"] = cb(hrows[0], hrows[1::5])
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["hr_1hz"]["status"] == "FAIL"
    assert "HR1HZ_MASQUERADED_BY_LOW_RATE" in rep["streams"]["hr_1hz"]["codes"]


def test_alg003_hr_03_normal_hr1hz_with_unexported_pr_ex_end_state_passes(tmp_path: Path) -> None:
    """Anti-false-positive (R2 P1): unexported PR_EX end-state/tier=0 in stream_features_v2.csv
    at the same second as a valid seq=2 HR_1HZ row must NOT fail hr_1hz."""
    files = build_control_files()
    frows = list(csv.reader(io.StringIO(files["xalgo/stream_features_v2.csv"].decode("utf-8-sig"))))
    frows.append([
        "1", "200", "123", "2", "18", "PR_EX", "12", "0", START, "", "00" * 12,
        json.dumps({"timestamp": START_EPOCH, "pr": 65, "tier": 1, "conf": 80, "noise": 0, "sqi": 900, "wear": 1, "meas_state": 3}),
        "false",
    ])
    frows.append([
        "1", "201", "123", "2", "18", "PR_EX", "12", "0", iso_utc((START_EPOCH + 1) * 1000), "", "00" * 12,
        json.dumps({"timestamp": START_EPOCH + 1, "pr": 66, "tier": 0, "conf": 80, "noise": 0, "sqi": 900, "wear": 1, "meas_state": 2}),
        "false",
    ])
    files["xalgo/stream_features_v2.csv"] = cb(frows[0], frows[1:])
    rce = encrypt_rce(pack_zip(files))
    rc, rep, proc = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 0, proc.stderr
    assert rep["status"] == "PASS"
    assert rep["streams"]["hr_1hz"]["status"] == "PASS"


def test_alg003_hr_03a_hr1hz_bad_quality_zero(tmp_path: Path) -> None:
    """HR-03a: quality=0 in hr_1hz.csv fails independently without PR_EX."""
    files = build_control_files()
    hrows = list(csv.reader(io.StringIO(files[f"{DIR}/own_ring/hr_1hz.csv"].decode("utf-8-sig"))))
    header, body = hrows[0], hrows[1:]
    body[0][header.index("quality")] = "0"
    files[f"{DIR}/own_ring/hr_1hz.csv"] = cb(header, body)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["hr_1hz"]["status"] == "FAIL"
    assert "HR1HZ_UNFILTERED_BAD_QUALITY" in rep["streams"]["hr_1hz"]["codes"]


def test_alg003_hr_03b_unfiltered_pr_ex_end_state_exported(tmp_path: Path) -> None:
    """HR-03b: PR_EX(18) end-state (meas_state=3) actually leaked into samples_all.csv (seq=118)
    fails even when hr_1hz.csv rows all keep quality=100."""
    files = build_control_files()
    frows = list(csv.reader(io.StringIO(files["xalgo/stream_features_v2.csv"].decode("utf-8-sig"))))
    frows.append([
        "1", "200", "123", "2", "18", "PR_EX", "12", "0", START, "", "00" * 12,
        json.dumps({"timestamp": START_EPOCH, "pr": 65, "tier": 1, "conf": 80, "noise": 0, "sqi": 900, "wear": 1, "meas_state": 3}),
        "false",
    ])
    files["xalgo/stream_features_v2.csv"] = cb(frows[0], frows[1:])
    # Leak the bad PR_EX record into samples_all.csv with PR_EX slot 118
    srows = list(csv.reader(io.StringIO(files["samples_all.csv"].decode("utf-8-sig"))))
    srows.append(["XALGO", SERIAL, "HR", START, "2026-11-18 08:00:00.000", "118", "65", "", "", "80", "RING", '{"feat_type":18}'])
    files["samples_all.csv"] = cb(srows[0], srows[1:])
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["hr_1hz"]["status"] == "FAIL"
    assert "HR1HZ_UNFILTERED_BAD_QUALITY" in rep["streams"]["hr_1hz"]["codes"]


# ===========================================================================
# 3C5. SpO2 (3 cases)
# ===========================================================================


def test_alg003_spo2_01_value_out_of_range(tmp_path: Path) -> None:
    files = build_control_files()
    rows = list(csv.reader(io.StringIO(files[f"{DIR}/own_ring/spo2.csv"].decode("utf-8-sig"))))
    header, body = rows[0], rows[1:]
    body[0][header.index("spo2_pct")] = "255"
    files[f"{DIR}/own_ring/spo2.csv"] = cb(header, body)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["spo2"]["status"] == "FAIL"
    assert "SPO2_VALUE_OUT_OF_RANGE" in rep["streams"]["spo2"]["codes"]


def test_alg003_spo2_02_sqi_scale_or_bounds_error(tmp_path: Path) -> None:
    files = build_control_files()
    # Raw spo2_sqi=1200 (>1000 out of bounds), but samples_all.csv clamped quality to 100 instead of empty/null
    frows = list(csv.reader(io.StringIO(files["xalgo/stream_features_v2.csv"].decode("utf-8-sig"))))
    fh, fb = frows[0], frows[1:]
    fb[0][fh.index("record_fields_raw_json")] = json.dumps(
        {"timestamp": START_EPOCH, "spo2": 98, "reserved": 0, "spo2_sqi": 1200}
    )
    files["xalgo/stream_features_v2.csv"] = cb(fh, fb)
    srows = list(csv.reader(io.StringIO(files["samples_all.csv"].decode("utf-8-sig"))))
    sh, sb = srows[0], srows[1:]
    for r in sb:
        if r[sh.index("metric")] == "SPO2_PCT" and r[sh.index("ts_utc")] == START:
            r[sh.index("quality")] = "100"
    files["samples_all.csv"] = cb(sh, sb)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["spo2"]["status"] == "FAIL"
    assert "SPO2_SQI_SCALE_OR_BOUNDS_ERROR" in rep["streams"]["spo2"]["codes"]


def test_alg003_spo2_02_sqi_unscaled_850(tmp_path: Path) -> None:
    files = build_control_files()
    # Raw spo2_sqi=850 written unscaled as quality=850 instead of 85
    srows = list(csv.reader(io.StringIO(files["samples_all.csv"].decode("utf-8-sig"))))
    sh, sb = srows[0], srows[1:]
    for r in sb:
        if r[sh.index("metric")] == "SPO2_PCT" and r[sh.index("ts_utc")] == START:
            r[sh.index("quality")] = "850"
    files["samples_all.csv"] = cb(sh, sb)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["spo2"]["status"] == "FAIL"
    assert "SPO2_SQI_SCALE_OR_BOUNDS_ERROR" in rep["streams"]["spo2"]["codes"]


def test_alg003_spo2_03_session_slice_missing(tmp_path: Path) -> None:
    files = build_control_files(include_own_spo2=False)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["streams"]["spo2"]["status"] == "FAIL"
    assert "SPO2_SESSION_SLICE_MISSING" in rep["streams"]["spo2"]["codes"]


# ===========================================================================
# 3D. Explained missing vs silent missing (3 cases)
# ===========================================================================


def test_alg003_miss_01_empty_stream_without_reason(tmp_path: Path) -> None:
    files = build_control_files()
    files[f"{DIR}/own_ring/hr_1hz.csv"] = cb(["metric", "ts_utc", "ts_local", "hr_bpm", "value2", "quality", "in_session"], [])
    # unavailable_streams remains {}
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["status"] == "FAIL"
    assert "EMPTY_STREAM_WITHOUT_REASON" in rep["codes"]


def test_alg003_miss_02_nonempty_stream_marked_unavailable(tmp_path: Path) -> None:
    files = build_control_files()
    sl = json.loads(files[f"{DIR}/slice_manifest.json"].decode("utf-8"))
    sl["unavailable_streams"] = {"own_ring/hr_1hz.csv": "NO_SAMPLES_IN_WINDOW"}
    files[f"{DIR}/slice_manifest.json"] = jb(sl)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 1
    assert rep["status"] == "FAIL"
    assert "NONEMPTY_STREAM_MARKED_UNAVAILABLE" in rep["codes"]


def test_alg003_miss_03_explained_missing_never_promoted_to_pass(tmp_path: Path) -> None:
    files = build_control_files()
    # Empty hr_1hz and acc_raw with valid unavailable_streams reasons & consistent session metadata
    files[f"{DIR}/own_ring/hr_1hz.csv"] = cb(["metric", "ts_utc", "ts_local", "hr_bpm", "value2", "quality", "in_session"], [])
    files[f"{DIR}/own_ring/acc_raw.csv"] = cb(["ts_utc", "ts_local", "x", "y", "z", "in_session"], [])
    sj = json.loads(files[f"{DIR}/session.json"].decode("utf-8"))
    sj["session"]["raw_acc_source"] = "NONE"
    sj["session"]["raw_acc_packet_version"] = None
    sj["session"]["raw_acc_sample_hz"] = None
    sj["session"]["raw_acc_axis_unit"] = None
    files[f"{DIR}/session.json"] = jb(sj)
    sl = json.loads(files[f"{DIR}/slice_manifest.json"].decode("utf-8"))
    sl["unavailable_streams"] = {
        "own_ring/hr_1hz.csv": "NO_SAMPLES_IN_WINDOW",
        "own_ring/acc_raw.csv": "NO_REALTIME_RAW_DATA_IN_WINDOW",
    }
    files[f"{DIR}/slice_manifest.json"] = jb(sl)
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 2
    assert rep["status"] == "NOT_VERIFIED"
    assert rep["streams"]["hr_1hz"]["status"] == "MISSING_EXPLAINED"
    assert rep["streams"]["acc"]["status"] == "MISSING_EXPLAINED"
    assert rep["streams"]["ppg"]["status"] == "PASS"
    assert rep["streams"]["skin_temp"]["status"] == "PASS"
    assert rep["streams"]["hr"]["status"] == "PASS"
    assert rep["streams"]["spo2"]["status"] == "PASS"


def test_alg003_miss_03_firmware_decode_status_explains_empty_streams(tmp_path: Path) -> None:
    files = build_control_files()
    files[f"{DIR}/own_ring/hr_1hz.csv"] = cb(["metric", "ts_utc", "ts_local", "hr_bpm", "value2", "quality", "in_session"], [])
    files[f"{DIR}/own_ring/acc_raw.csv"] = cb(["ts_utc", "ts_local", "x", "y", "z", "in_session"], [])
    sj = json.loads(files[f"{DIR}/session.json"].decode("utf-8"))
    sj["session"]["raw_acc_source"] = "NONE"
    sj["session"]["raw_acc_packet_version"] = None
    sj["session"]["raw_acc_sample_hz"] = None
    sj["session"]["raw_acc_axis_unit"] = None
    files[f"{DIR}/session.json"] = jb(sj)
    files["xalgo/firmware_decode_status.csv"] = cb(
        ["device_id", "raw_packet_id", "status", "reference_profile"],
        [["1", "10", "timestamp_offset_unverified", "apollo330p_r18_c5826745"]],
    )
    rce = encrypt_rce(pack_zip(files))
    rc, rep, _ = run_cli(tmp_path, rce, expect=expectation_doc())
    assert rc == 2
    assert rep["status"] == "NOT_VERIFIED"
    assert rep["streams"]["hr_1hz"]["status"] == "MISSING_EXPLAINED"
    assert rep["streams"]["acc"]["status"] == "MISSING_EXPLAINED"
