"""ALG-004 synthetic signal-quality tests.

No real participant data and no real research keys. The package under test is an
in-memory AES-GCM ``.rce`` built from invented rows.
"""
from __future__ import annotations

import base64
import csv
import io
import json
import math
import statistics
import subprocess
import sys
import zipfile
from datetime import datetime, timezone
from pathlib import Path

import pytest
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools" / "analyze_signal_quality.py"

KEY = bytes(range(32))
KEY_TEXT = base64.urlsafe_b64encode(KEY).decode().rstrip("=")
WRONG_KEY_TEXT = base64.urlsafe_b64encode(bytes(reversed(range(32)))).decode().rstrip("=")

PARTICIPANT = "SYNTHETIC-OWNER-ALG004"
SERIAL = "SYNTHETIC-SERIAL-ALG004"
MARKER = "SYNTHETIC_PLAINTEXT_MARKER_ALG004"
SLEEP_SID = "synthetic-session-sleep"
EXERCISE_SID = "synthetic-session-exercise"
BASE_MS = 1794960000 * 1000  # 2026-11-18T00:00:00Z

# Hand-built IBI sequence. 1200 is exactly +20% from the last kept NN (1000) and
# must be kept; 1600 is +60% and must be dropped. The following 1200 is judged
# against 1000, not against the rejected 1600.
RAW_IBI_MS = [1000, 100, 1600, 1200, 1200, 1190, 5000, 1180, 1210]
ACCEPTED_NN_MS = [1000, 1200, 1200, 1190, 1180, 1210]


def iso_ms(ms: int) -> str:
    sec, milli = divmod(int(ms), 1000)
    base = datetime.fromtimestamp(sec, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%S")
    if milli:
        return f"{base}.{milli:03d}Z"
    return base + "Z"


def csv_bytes(header: list[str], rows: list[list[object]]) -> bytes:
    buf = io.StringIO(newline="")
    writer = csv.writer(buf, lineterminator="\n")
    writer.writerow(header)
    writer.writerows(rows)
    return buf.getvalue().encode("utf-8")


def json_bytes(doc: dict) -> bytes:
    return json.dumps(doc, ensure_ascii=False, sort_keys=True).encode("utf-8")


def pack_zip(files: dict[str, bytes]) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for path in sorted(files):
            zf.writestr(path, files[path])
    return buf.getvalue()


def encrypt_rce(blob: bytes, key: bytes = KEY) -> bytes:
    nonce = b"\x11" * 12
    return b"RCE\x01" + nonce + AESGCM(key).encrypt(nonce, blob, None)


def gentle_ibi(count: int, base: int) -> list[int]:
    return [base + (i % 5) * 8 for i in range(count)]


def build_export(specs: list[dict], *, decode_status: list[list[object]] | None = None) -> dict[str, bytes]:
    files: dict[str, bytes] = {}
    manifest_sessions = []
    ppg_rows: list[list[object]] = []
    raw_temp_rows: list[list[object]] = []
    for index, spec in enumerate(specs, start=1):
        kind = spec["kind"]
        duration_s = int(spec["duration_s"])
        start_ms = int(spec["start_ms"])
        end_ms = start_ms + duration_s * 1000
        ring_sid = int(spec["ring_sid"])
        directory = spec["dir"]
        sid = spec["session_id"]
        manifest_sessions.append(
            {
                "session_id": sid,
                "kind": kind,
                "dir": directory,
                "start_utc": iso_ms(start_ms),
                "end_utc": iso_ms(end_ms),
                "ring_session_id": ring_sid,
                "status": "ENDED",
            }
        )
        files[f"{directory}/session.json"] = json_bytes(
            {
                "layout_version": 2,
                "session": {
                    "session_id": sid,
                    "kind": kind,
                    "start_utc": iso_ms(start_ms),
                    "end_utc": iso_ms(end_ms),
                    "ring_session_id": ring_sid,
                },
            }
        )
        files[f"{directory}/slice_manifest.json"] = json_bytes(
            {"unavailable_streams": spec.get("unavailable") or {}}
        )
        hr_rows = []
        for i in range(duration_s):
            ts = iso_ms(start_ms + i * 1000)
            bpm = int(spec["hr_base"]) + (i % 4)
            value2 = MARKER if spec.get("mark") and i == 0 else ""
            hr_rows.append(["HR", ts, "", bpm, value2, 100, "true"])
        hr_header = ["metric", "ts_utc", "ts_local", "hr_bpm", "value2", "quality", "in_session"]
        files[f"{directory}/own_ring/hr.csv"] = csv_bytes(hr_header, hr_rows)
        files[f"{directory}/own_ring/hr_1hz.csv"] = csv_bytes(hr_header, hr_rows)
        ibi_rows = []
        for i, ibi in enumerate(spec["ibi_ms"]):
            ts = iso_ms(start_ms + i * 1000)
            ibi_rows.append(["IBI", ts, "", ibi, "", 100, "true"])
        files[f"{directory}/own_ring/ibi.csv"] = csv_bytes(
            ["metric", "ts_utc", "ts_local", "ibi_ms", "amplitude", "quality", "in_session"],
            ibi_rows,
        )
        step = int(spec.get("temp_step_s", 1))
        if step <= 1:
            temp_offsets = list(range(duration_s))
        else:
            temp_offsets = list(range(0, duration_s + 1, step))
        skin_rows = []
        metric = spec.get("skin_metric", "SKIN_TEMP")
        for n, offset in enumerate(temp_offsets):
            ts = iso_ms(start_ms + offset * 1000)
            temp_c = round(float(spec.get("temp_c", 33.5)) + n * 0.01, 2)
            skin_rows.append([metric, ts, "", f"{temp_c:.2f}", "", "", "true"])
            raw_temp_rows.append([ring_sid, ts, f"{temp_c:.2f}", 4000 + n, round(12.5 + n * 0.01, 2), ""])
        files[f"{directory}/own_ring/skin_temp.csv"] = csv_bytes(
            ["metric", "ts_utc", "ts_local", "temp_c", "value2", "quality", "in_session"],
            skin_rows,
        )
        files[f"{directory}/own_ring/core_temp.csv"] = csv_bytes(
            ["metric", "ts_utc", "ts_local", "estimated_core_temp_c", "value2", "quality", "in_session"],
            [],
        )
        ppg_mode = spec.get("ppg_mode", "good")
        acc_mode = spec.get("acc_mode", "good")
        acc_rows: list[list[object]] = []
        if ppg_mode != "absent" or acc_mode == "good":
            sample_i = 0
            for sec in range(duration_s):
                for sub in range(25):
                    ts = iso_ms(start_ms + sec * 1000 + sub * 40)
                    ax = -200 + (sample_i % 17) * 3
                    ay = 40 + (sample_i % 13)
                    az = 16000 + (sample_i % 9) - 4
                    if acc_mode == "good":
                        acc_rows.append([ts, "", ax, ay, az, "true"])
                    if ppg_mode == "flat_drop":
                        ppg_rows.append([ring_sid, 0, ts, sample_i, 40, 524287, 524287, 500, 524287, 300, ax, ay, az, 25])
                    elif ppg_mode != "absent":
                        red = 100000 + (sample_i % 11) * 100
                        ir = 200000 + (sample_i % 7) * 80
                        green = 150000 + (sample_i % 5) * 60
                        ppg_rows.append([ring_sid, sec, ts, sample_i, 0, red, ir, 500, green, 300, ax, ay, az, 25])
                    sample_i += 1
        files[f"{directory}/own_ring/acc_raw.csv"] = csv_bytes(
            ["ts_utc", "ts_local", "x", "y", "z", "in_session"],
            acc_rows,
        )
    files["xalgo/raw_ppg_acc.csv"] = csv_bytes(
        [
            "session_id",
            "packet_seq",
            "ts_utc",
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
        ],
        ppg_rows,
    )
    files["xalgo/raw_temperature.csv"] = csv_bytes(
        ["device_id", "ts_utc", "skin_temp_c", "heat_flux_adc_raw", "heat_flux_uv", "estimated_core_temp_c"],
        raw_temp_rows,
    )
    files["xalgo/firmware_decode_status.csv"] = csv_bytes(
        ["device_id", "raw_packet_id", "status", "reference_profile"],
        decode_status or [],
    )
    files["manifest.json"] = json_bytes(
        {
            "schema_version": 2,
            "layout_version": 2,
            "participant": PARTICIPANT,
            "devices": [{"ring_type": "XALGO", "serial": SERIAL}],
            "phone": {"model": "SYNTHETIC-PHONE-ALG004"},
            "sessions": manifest_sessions,
        }
    )
    return files


def good_spec(**overrides: object) -> dict:
    spec = {
        "kind": "SLEEP",
        "dir": "sessions/20261118_SLEEP_001",
        "session_id": SLEEP_SID,
        "start_ms": BASE_MS,
        "duration_s": 30,
        "ring_sid": 11,
        "hr_base": 62,
        "ibi_ms": gentle_ibi(30, 900),
        "temp_step_s": 1,
        "temp_c": 33.5,
        "ppg_mode": "good",
        "acc_mode": "good",
        "skin_metric": "SKIN_TEMP",
    }
    spec.update(overrides)
    return spec


def run_cli(
    tmp_path: Path,
    blob: bytes,
    *,
    key_mode: str = "stdin",
    key_text: str = KEY_TEXT,
    extra: list[str] | None = None,
    out_json: Path | None = None,
    out_md: Path | None = None,
) -> tuple[subprocess.CompletedProcess[str], dict | None, str]:
    pkg = tmp_path / "pkg.rce"
    pkg.write_bytes(blob)
    out_json = out_json or (tmp_path / "quality.json")
    out_md = out_md or (tmp_path / "quality.md")
    cmd = [sys.executable, str(SCRIPT), str(pkg), "--out-json", str(out_json), "--out-md", str(out_md)]
    stdin = None
    if key_mode == "stdin":
        cmd.append("--key-stdin")
        stdin = key_text + "\n"
    elif key_mode == "file":
        key_path = tmp_path / "synth.key"
        key_path.write_text(key_text + "\n", encoding="utf-8")
        cmd.extend(["--test-key-file", str(key_path)])
    cmd.extend(extra or [])
    proc = subprocess.run(cmd, input=stdin, text=True, capture_output=True, cwd=tmp_path)
    rep = json.loads(out_json.read_text(encoding="utf-8")) if out_json.is_file() else None
    md = out_md.read_text(encoding="utf-8") if out_md.is_file() else ""
    return proc, rep, md


def assert_no_secrets(proc: subprocess.CompletedProcess[str], rep: dict, md: str, *extra: str) -> None:
    blob = "\n".join([proc.stdout, proc.stderr, json.dumps(rep, sort_keys=True), md])
    for secret in (KEY_TEXT, WRONG_KEY_TEXT, PARTICIPANT, SERIAL, "SYNTHETIC-PHONE-ALG004", MARKER, *extra):
        assert secret not in blob


def hrv_oracle(nn: list[int]) -> tuple[float, float, float]:
    diffs = [nn[i] - nn[i - 1] for i in range(1, len(nn))]
    rmssd = math.sqrt(sum(d * d for d in diffs) / len(diffs))
    sdnn = statistics.stdev(nn)
    pnn50 = 100.0 * sum(1 for d in diffs if abs(d) > 50.0) / len(diffs)
    return rmssd, sdnn, pnn50


def test_sleep_and_exercise_all_pass(tmp_path: Path) -> None:
    exercise = good_spec(
        kind="EXERCISE",
        dir="sessions/20261118_EXERCISE_001",
        session_id=EXERCISE_SID,
        start_ms=BASE_MS + 3600 * 1000,
        duration_s=20,
        ring_sid=22,
        hr_base=120,
        ibi_ms=gentle_ibi(20, 600),
        temp_c=34.2,
    )
    rce = encrypt_rce(pack_zip(build_export([good_spec(), exercise])))
    proc, rep, md = run_cli(tmp_path, rce)
    assert proc.returncode == 0, proc.stderr
    assert rep is not None
    assert rep["tool"] == "analyze_signal_quality"
    assert rep["status"] == "PASS"
    assert rep["code"] == "ALL_QUALITY_CHECKS_PASSED"
    assert rep["codes"] == []
    assert [s["kind"] for s in rep["sessions"]] == ["SLEEP", "EXERCISE"]
    for spec, session in zip((good_spec(), exercise), rep["sessions"]):
        assert session["duration_s"] == pytest.approx(spec["duration_s"])
        assert session["status"] == "PASS"
        assert session["hr"]["coverage"] == pytest.approx(1.0)
        assert session["hr"]["continuity"] == pytest.approx(1.0)
        assert session["hr"]["sample_count"] == spec["duration_s"]
        assert session["hr_1hz"]["coverage"] == pytest.approx(1.0)
        assert session["hr_1hz"]["continuity"] == pytest.approx(1.0)
        assert session["hr_1hz"]["median_interval_s"] == pytest.approx(1.0)
        assert session["hrv"]["status"] == "PASS"
        assert session["hrv"]["valid_nn_ratio"] == pytest.approx(1.0)
        assert session["hrv"]["pnn50_pct"] == pytest.approx(0.0)
        assert session["hrv"]["rmssd_ms"] > 0
        assert session["skin_temp"]["status"] == "PASS"
        assert session["skin_temp"]["rate_class"] == "1Hz"
        assert session["skin_temp"]["median_interval_s"] == pytest.approx(1.0)
        assert session["skin_temp"]["valid_rate"] == pytest.approx(1.0)
        assert session["skin_temp"]["sentinel_ratio"] == pytest.approx(0.0)
        assert session["skin_temp"]["core_temp_mixed"] is False
        assert session["skin_temp"]["heat_flux_present_ratio"] == pytest.approx(1.0)
        assert session["ppg"]["status"] == "PASS"
        assert session["ppg"]["sample_count"] == spec["duration_s"] * 25
        assert session["ppg"]["actual_hz"] == pytest.approx(25.0, abs=1e-3)
        assert session["ppg"]["nominal_hz"] == pytest.approx(25.0)
        assert session["ppg"]["drop_count"] == 0
        assert session["ppg"]["drop_rate"] == pytest.approx(0.0)
        assert session["ppg"]["rail_rate"] == pytest.approx(0.0)
        assert session["ppg"]["flatline"] is False
        assert session["acc"]["status"] == "PASS"
        assert session["acc"]["actual_hz"] == pytest.approx(25.0, abs=1e-3)
        assert session["acc"]["var_x"] > 1
        assert session["acc"]["var_y"] > 1
        assert session["acc"]["var_z"] > 1
    assert "| 1Hz |" in md
    assert "RMSSD" in md
    assert_no_secrets(proc, rep, md, SLEEP_SID, EXERCISE_SID)


def test_ibi_jump_rejection_and_hrv_precision(tmp_path: Path) -> None:
    spec = good_spec(duration_s=15, ibi_ms=list(RAW_IBI_MS), hr_base=70)
    proc, rep, md = run_cli(tmp_path, encrypt_rce(pack_zip(build_export([spec]))))
    assert proc.returncode == 2, proc.stderr
    assert rep is not None
    assert rep["status"] == "WARN_OR_PARTIAL"
    session = rep["sessions"][0]
    hrv = session["hrv"]
    assert hrv["status"] == "WARN"
    assert hrv["ibi_count"] == len(RAW_IBI_MS)
    assert hrv["nn_count"] == len(ACCEPTED_NN_MS)
    assert hrv["rejected_range"] == 2
    assert hrv["rejected_jump"] == 1
    assert hrv["valid_nn_ratio"] == pytest.approx(len(ACCEPTED_NN_MS) / len(RAW_IBI_MS))
    rmssd, sdnn, pnn50 = hrv_oracle(ACCEPTED_NN_MS)
    assert hrv["rmssd_ms"] == pytest.approx(rmssd, abs=1e-6)
    assert hrv["sdnn_ms"] == pytest.approx(sdnn, abs=1e-6)
    assert hrv["pnn50_pct"] == pytest.approx(pnn50, abs=1e-6)
    assert pnn50 == pytest.approx(20.0)
    assert "IBI_NN_RATIO_LOW" in hrv["codes"]
    for name in ("hr", "hr_1hz", "skin_temp", "ppg", "acc"):
        assert session[name]["status"] == "PASS"
    assert "WARN_OR_PARTIAL" in md
    assert_no_secrets(proc, rep, md, SLEEP_SID)


def test_low_freq_skin_temp_not_labeled_1hz(tmp_path: Path) -> None:
    spec = good_spec(duration_s=180, ibi_ms=gentle_ibi(40, 880), temp_step_s=60, temp_c=34.0)
    proc, rep, md = run_cli(tmp_path, encrypt_rce(pack_zip(build_export([spec]))))
    assert proc.returncode == 0, proc.stderr
    assert rep is not None
    skin = rep["sessions"][0]["skin_temp"]
    assert skin["status"] == "PASS"
    assert skin["rate_class"] == "low_freq"
    assert skin["rate_class"] != "1Hz"
    assert skin["median_interval_s"] == pytest.approx(60.0)
    assert skin["valid_rate"] == pytest.approx(1.0)
    assert skin["sample_count"] == 4
    assert rep["status"] == "PASS"
    row = next(line for line in md.splitlines() if line.startswith("| 1 |"))
    assert "low_freq" in row
    assert "| 1Hz |" not in row
    assert_no_secrets(proc, rep, md, SLEEP_SID)


def test_ppg_rail_and_high_drop_fails(tmp_path: Path) -> None:
    spec = good_spec(duration_s=2, ibi_ms=gentle_ibi(4, 800), ppg_mode="flat_drop")
    proc, rep, md = run_cli(tmp_path, encrypt_rce(pack_zip(build_export([spec]))))
    assert proc.returncode == 1, proc.stderr
    assert rep is not None
    assert rep["status"] == "FAIL"
    ppg = rep["sessions"][0]["ppg"]
    assert ppg["status"] == "FAIL"
    assert ppg["sample_count"] == 50
    assert ppg["drop_count"] == 40
    assert ppg["drop_rate"] == pytest.approx(40 / 90)
    assert ppg["actual_hz"] == pytest.approx(25.0, abs=1e-3)
    assert ppg["rail_rate"] == pytest.approx(1.0)
    assert ppg["flatline"] is True
    for code in ("PPG_HIGH_DROP", "PPG_RAIL", "PPG_FLATLINE"):
        assert code in rep["codes"]
    assert rep["sessions"][0]["hr"]["status"] == "PASS"
    assert rep["sessions"][0]["skin_temp"]["status"] == "PASS"
    assert rep["sessions"][0]["acc"]["status"] == "PASS"
    assert "FAIL" in md
    assert_no_secrets(proc, rep, md, SLEEP_SID)


def test_missing_stream_explained_is_partial(tmp_path: Path) -> None:
    spec = good_spec(
        ppg_mode="absent",
        acc_mode="absent",
        unavailable={
            "xalgo/raw_ppg_acc.csv": "NO_SAMPLES_IN_WINDOW",
            "own_ring/acc_raw.csv": "NO_REALTIME_RAW_DATA_IN_WINDOW",
        },
    )
    files = build_export(
        [spec],
        decode_status=[["1", "10", "timestamp_offset_unverified", "synthetic-profile"]],
    )
    proc, rep, md = run_cli(tmp_path, encrypt_rce(pack_zip(files)))
    assert proc.returncode == 2, proc.stderr
    assert rep is not None
    assert rep["status"] == "WARN_OR_PARTIAL"
    assert rep["code"] == "MISSING_EXPLAINED"
    session = rep["sessions"][0]
    assert session["ppg"]["status"] == "MISSING_EXPLAINED"
    assert session["acc"]["status"] == "MISSING_EXPLAINED"
    assert session["hr"]["status"] == "PASS"
    assert session["hr_1hz"]["status"] == "PASS"
    assert session["hrv"]["status"] == "PASS"
    assert session["skin_temp"]["status"] == "PASS"
    assert "timestamp_offset_unverified" not in md
    assert "NO_SAMPLES_IN_WINDOW" not in json.dumps(rep)
    assert_no_secrets(proc, rep, md, SLEEP_SID)


def test_missing_stream_without_reason_fails(tmp_path: Path) -> None:
    spec = good_spec(ppg_mode="absent")
    proc, rep, md = run_cli(tmp_path, encrypt_rce(pack_zip(build_export([spec]))))
    assert proc.returncode == 1, proc.stderr
    assert rep is not None
    assert rep["status"] == "FAIL"
    assert rep["sessions"][0]["ppg"]["status"] == "FAIL"
    assert "EMPTY_STREAM_WITHOUT_REASON" in rep["codes"]
    assert rep["sessions"][0]["acc"]["status"] == "PASS"
    assert_no_secrets(proc, rep, md, SLEEP_SID)


def test_core_temp_mixed_into_skin_fails(tmp_path: Path) -> None:
    spec = good_spec(skin_metric="CORE_TEMP", temp_c=36.6)
    proc, rep, md = run_cli(tmp_path, encrypt_rce(pack_zip(build_export([spec]))))
    assert proc.returncode == 1, proc.stderr
    assert rep is not None
    assert rep["status"] == "FAIL"
    assert rep["sessions"][0]["skin_temp"]["core_temp_mixed"] is True
    assert "CORE_TEMP_MIXED_INTO_SKIN" in rep["codes"]
    assert_no_secrets(proc, rep, md, SLEEP_SID)


def test_refuses_overwrite_and_keeps_plaintext_off_disk(tmp_path: Path) -> None:
    files = build_export([good_spec(duration_s=8, ibi_ms=gentle_ibi(8, 860), mark=True)])
    plain = pack_zip(files)
    with zipfile.ZipFile(io.BytesIO(plain)) as zipped:
        hr_csv = zipped.read("sessions/20261118_SLEEP_001/own_ring/hr.csv")
    assert MARKER.encode() in hr_csv
    rce = encrypt_rce(plain)
    assert MARKER.encode() not in rce
    proc, rep, md = run_cli(tmp_path, rce, key_mode="file")
    assert proc.returncode == 0, proc.stderr
    assert rep is not None and rep["status"] == "PASS"
    assert_no_secrets(proc, rep, md, SLEEP_SID)
    json_path = tmp_path / "quality.json"
    md_path = tmp_path / "quality.md"
    json_bytes_before = json_path.read_bytes()
    md_bytes_before = md_path.read_bytes()
    names_before = sorted(p.name for p in tmp_path.iterdir() if p.is_file())
    assert names_before == ["pkg.rce", "quality.json", "quality.md", "synth.key"]
    for path in tmp_path.rglob("*"):
        if path.is_file():
            assert MARKER.encode() not in path.read_bytes()
            assert path.suffix.lower() not in {".zip", ".csv"}
    proc2, _, _ = run_cli(tmp_path, rce, key_mode="file")
    assert proc2.returncode == 1
    assert "REPORT_OUTPUT_EXISTS_OR_ALIASES_INPUT" in proc2.stderr
    assert json_path.read_bytes() == json_bytes_before
    assert md_path.read_bytes() == md_bytes_before
    assert sorted(p.name for p in tmp_path.iterdir() if p.is_file()) == names_before
    assert KEY_TEXT not in proc2.stdout + proc2.stderr
    assert PARTICIPANT not in proc2.stdout + proc2.stderr


def test_rejects_inline_key_without_leaking(tmp_path: Path) -> None:
    rce = encrypt_rce(pack_zip(build_export([good_spec(duration_s=8, ibi_ms=gentle_ibi(8, 860))])))
    proc, rep, md = run_cli(tmp_path, rce, key_mode="none", extra=["--key", KEY_TEXT])
    assert proc.returncode == 1
    assert rep is not None
    assert rep["status"] == "FAIL"
    assert rep["code"] == "KEY_CLI_ARG_REJECTED"
    assert_no_secrets(proc, rep, md, SLEEP_SID)


def test_wrong_key_fails_without_leaking(tmp_path: Path) -> None:
    rce = encrypt_rce(pack_zip(build_export([good_spec(duration_s=8, ibi_ms=gentle_ibi(8, 860))])))
    proc, rep, md = run_cli(tmp_path, rce, key_text=WRONG_KEY_TEXT)
    assert proc.returncode == 1
    assert rep is not None
    assert rep["status"] == "FAIL"
    assert rep["code"] == "RCE_AUTHENTICATION_FAILED"
    assert_no_secrets(proc, rep, md, SLEEP_SID)


PPG_HEADER = [
    "session_id",
    "packet_seq",
    "ts_utc",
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
]
RAW_TEMP_HEADER = [
    "device_id",
    "ts_utc",
    "skin_temp_c",
    "heat_flux_adc_raw",
    "heat_flux_uv",
    "estimated_core_temp_c",
]


def read_table(blob: bytes) -> tuple[list[str], list[list[str]]]:
    rows = list(csv.reader(io.StringIO(blob.decode("utf-8"))))
    return rows[0], rows[1:]


def test_ppg_joins_by_time_window_not_ring_session_id(tmp_path: Path) -> None:
    """Firmware session_id is a u16, or blank on history rows. It is not ring_session_id."""
    spec = good_spec(duration_s=30)
    for firmware_sid in ("4660", ""):
        files = build_export([spec])
        header, body = read_table(files["xalgo/raw_ppg_acc.csv"])
        column = header.index("session_id")
        for row in body:
            row[column] = firmware_sid
        files["xalgo/raw_ppg_acc.csv"] = csv_bytes(header, body)
        label = firmware_sid or "blank"
        proc, rep, md = run_cli(
            tmp_path,
            encrypt_rce(pack_zip(files)),
            out_json=tmp_path / f"window_{label}.json",
            out_md=tmp_path / f"window_{label}.md",
        )
        assert proc.returncode == 0, proc.stderr
        assert rep is not None
        ppg = rep["sessions"][0]["ppg"]
        assert ppg["status"] == "PASS"
        assert ppg["sample_count"] == 750
        assert ppg["actual_hz"] == pytest.approx(25.0, abs=1e-3)
        assert_no_secrets(proc, rep, md, SLEEP_SID)
    files = build_export(
        [spec],
        decode_status=[["1", "10", "timestamp_offset_unverified", "synthetic-profile"]],
    )
    header, body = read_table(files["xalgo/raw_ppg_acc.csv"])
    column = header.index("session_id")
    for row in body:
        row[column] = "4660"
    files["xalgo/raw_ppg_acc.csv"] = csv_bytes(header, body)
    proc, rep, md = run_cli(
        tmp_path,
        encrypt_rce(pack_zip(files)),
        out_json=tmp_path / "window_explained.json",
        out_md=tmp_path / "window_explained.md",
    )
    assert proc.returncode == 0, proc.stderr
    assert rep is not None
    ppg = rep["sessions"][0]["ppg"]
    assert ppg["sample_count"] == 750
    assert ppg["status"] == "PASS"
    assert "MISSING_EXPLAINED" not in rep["codes"]
    assert "timestamp_offset_unverified" not in md
    assert_no_secrets(proc, rep, md, SLEEP_SID)


def test_ppg_u8_drop_saturation_counts_timestamp_gap(tmp_path: Path) -> None:
    """120s / 3000-sample hole stored as drop_count=255 must not pass the 2% gate."""
    duration_s = 640
    files = build_export([good_spec(duration_s=duration_s, ibi_ms=gentle_ibi(duration_s, 900))])
    rows: list[list[object]] = []
    for packet in range(520):
        shift_s = 120 if packet >= 200 else 0
        drop = 255 if packet == 200 else 0
        for sub in range(25):
            sample_i = packet * 25 + sub
            ts = iso_ms(BASE_MS + (packet + shift_s) * 1000 + sub * 40)
            sample_index = (packet + shift_s) * 25 + sub
            red = 100000 + (sample_i % 11) * 100
            ir = 200000 + (sample_i % 7) * 80
            green = 150000 + (sample_i % 5) * 60
            rows.append(["4660", packet, ts, sample_index, drop, red, ir, 500, green, 300, 1, 2, 16000, 25])
    files["xalgo/raw_ppg_acc.csv"] = csv_bytes(PPG_HEADER, rows)
    proc, rep, _ = run_cli(tmp_path, encrypt_rce(pack_zip(files)))
    assert proc.returncode == 1, proc.stderr
    assert rep is not None
    ppg = rep["sessions"][0]["ppg"]
    assert ppg["sample_count"] == 13000
    assert ppg["drop_count"] == 255
    assert ppg["missing_sample_count"] == 3000
    assert ppg["drop_rate"] == pytest.approx(3000 / 16000)
    assert ppg["actual_hz"] == pytest.approx(12999 / 639.960, rel=1e-4)
    assert ppg["actual_hz"] > 20
    assert ppg["status"] == "FAIL"
    assert "PPG_HIGH_DROP" in ppg["codes"]
    for name in ("hr", "hr_1hz", "hrv", "skin_temp", "acc"):
        assert rep["sessions"][0][name]["status"] == "PASS"


def test_raw_temperature_not_masked_by_sparse_skin_table(tmp_path: Path) -> None:
    duration_s = 180
    spec = good_spec(duration_s=duration_s, temp_step_s=60, ibi_ms=gentle_ibi(40, 880))
    files = build_export([spec])
    zeros = []
    for offset in range(duration_s):
        zeros.append([11, iso_ms(BASE_MS + offset * 1000), "0", 4200, 12.5, ""])
    files["xalgo/raw_temperature.csv"] = csv_bytes(RAW_TEMP_HEADER, zeros)
    proc, rep, _ = run_cli(
        tmp_path,
        encrypt_rce(pack_zip(files)),
        out_json=tmp_path / "raw_zero.json",
        out_md=tmp_path / "raw_zero.md",
    )
    assert proc.returncode == 1, proc.stderr
    assert rep is not None
    skin = rep["sessions"][0]["skin_temp"]
    assert skin["status"] == "FAIL"
    assert skin["sample_count"] == 180
    assert skin["rate_class"] == "1Hz"
    assert skin["valid_rate"] == pytest.approx(0.0)
    assert skin["sentinel_ratio"] == pytest.approx(1.0)
    assert rep["sessions"][0]["hr"]["status"] == "PASS"

    noisy = []
    for offset in range(duration_s):
        temp_c = 33.0 if offset % 2 == 0 else 33.6
        noisy.append([11, iso_ms(BASE_MS + offset * 1000), f"{temp_c:.1f}", 4200, 12.5, ""])
    files["xalgo/raw_temperature.csv"] = csv_bytes(RAW_TEMP_HEADER, noisy)
    proc, rep, _ = run_cli(
        tmp_path,
        encrypt_rce(pack_zip(files)),
        out_json=tmp_path / "raw_noise.json",
        out_md=tmp_path / "raw_noise.md",
    )
    assert proc.returncode == 1, proc.stderr
    assert rep is not None
    skin = rep["sessions"][0]["skin_temp"]
    assert skin["status"] == "FAIL"
    assert skin["sample_count"] == 180
    assert skin["rate_class"] == "1Hz"
    assert skin["median_interval_s"] == pytest.approx(1.0)
    assert skin["noise_rms_c"] == pytest.approx(0.6, abs=1e-6)
    assert skin["valid_rate"] == pytest.approx(1.0)
    assert "TEMP_NOISE_HIGH" in skin["codes"]


def test_ppg_signed_samples_rail_only_at_20bit_full_scale(tmp_path: Path) -> None:
    spec = good_spec(duration_s=2, ibi_ms=gentle_ibi(4, 800))
    files = build_export([spec])
    header, body = read_table(files["xalgo/raw_ppg_acc.csv"])
    ir_at = header.index("ir_i32")
    for index, row in enumerate(body):
        row[ir_at] = str(-2000 - index)
    files["xalgo/raw_ppg_acc.csv"] = csv_bytes(header, body)
    proc, rep, md = run_cli(
        tmp_path,
        encrypt_rce(pack_zip(files)),
        out_json=tmp_path / "signed_negative.json",
        out_md=tmp_path / "signed_negative.md",
    )
    assert proc.returncode == 0, proc.stderr
    assert rep is not None
    ppg = rep["sessions"][0]["ppg"]
    assert ppg["rail_rate"] == pytest.approx(0.0)
    assert ppg["flatline"] is False
    assert ppg["status"] == "PASS"
    assert "PPG_RAIL" not in rep["codes"]
    assert_no_secrets(proc, rep, md, SLEEP_SID)

    header, body = read_table(build_export([spec])["xalgo/raw_ppg_acc.csv"])
    red_at = header.index("red_i32")
    for index, row in enumerate(body):
        row[red_at] = "524286" if index % 2 == 0 else "524287"
    files["xalgo/raw_ppg_acc.csv"] = csv_bytes(header, body)
    proc, rep, md = run_cli(
        tmp_path,
        encrypt_rce(pack_zip(files)),
        out_json=tmp_path / "signed_rail.json",
        out_md=tmp_path / "signed_rail.md",
    )
    assert proc.returncode == 1, proc.stderr
    assert rep is not None
    ppg = rep["sessions"][0]["ppg"]
    assert ppg["sample_count"] == 50
    assert ppg["rail_rate"] == pytest.approx(0.5)
    assert ppg["flatline"] is False
    assert "PPG_RAIL" in ppg["codes"]
    assert ppg["status"] == "FAIL"
    assert_no_secrets(proc, rep, md, SLEEP_SID)


def test_ppg_sample_index_gap_counts_when_timestamps_are_dense(tmp_path: Path) -> None:
    """A 3000-sample index hole must fail even when timestamps stay on a 40 ms grid."""
    duration_s = 520
    files = build_export([good_spec(duration_s=duration_s, ibi_ms=gentle_ibi(duration_s, 900))])
    rows: list[list[object]] = []
    for packet in range(520):
        jump = 3000 if packet >= 200 else 0
        drop = 255 if packet == 200 else 0
        for sub in range(25):
            sample_i = packet * 25 + sub
            ts = iso_ms(BASE_MS + sample_i * 40)
            rows.append([
                "4660", packet, ts, sample_i + jump, drop,
                100000 + (sample_i % 11) * 100,
                200000 + (sample_i % 7) * 80,
                500,
                150000 + (sample_i % 5) * 60,
                300, 1, 2, 16000, 25,
            ])
    files["xalgo/raw_ppg_acc.csv"] = csv_bytes(PPG_HEADER, rows)
    proc, rep, _ = run_cli(
        tmp_path,
        encrypt_rce(pack_zip(files)),
        out_json=tmp_path / "index_gap.json",
        out_md=tmp_path / "index_gap.md",
    )
    assert proc.returncode == 1, proc.stderr
    assert rep is not None
    ppg = rep["sessions"][0]["ppg"]
    assert ppg["sample_count"] == 13000
    assert ppg["drop_count"] == 255
    assert ppg["missing_sample_count"] == 3000
    assert ppg["drop_rate"] == pytest.approx(3000 / 16000)
    assert ppg["actual_hz"] == pytest.approx(25.0)
    assert ppg["actual_hz"] > 20
    assert ppg["status"] == "FAIL"
    assert "PPG_HIGH_DROP" in ppg["codes"]
    for name in ("hr", "hr_1hz", "hrv", "skin_temp", "acc"):
        assert rep["sessions"][0][name]["status"] == "PASS"
