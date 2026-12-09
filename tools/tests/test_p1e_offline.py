"""P1-E 离线工具：只用合成包，不使用真实被试数据。"""
from __future__ import annotations

import base64
import csv
import hashlib
import io
import json
import os
import subprocess
import sys
import zipfile
from pathlib import Path

import pytest
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

from export_pkg import read_csv  # noqa: E402
from extract_sessions import main as extract_main  # noqa: E402
from make_strip_scoring_sheet import main as score_main  # noqa: E402
from merge_strip_scores import cohen_kappa, main as merge_main  # noqa: E402

TINY_JPEG = bytes.fromhex(
    "ffd8ffe000104a46494600010100000100010000ffdb00430008060607060508070707090908"
    "0a0c140d0c0b0b0c1912130f141d1a1f1e1d1a1c1c20242e2720222c231c1c2837292c303134"
    "34341f27393d38323c2e333432ffc0000b080001000101011100ffc4001f0000010501010101"
    "010100000000000000000102030405060708090a0bffc400b510000201030302040305050404"
    "0000017d01020300041105122131410613516107227114328191a1082342b1c11552d1f02433"
    "627282090a161718191a25262728292a3435363738393a434445464748494a53545556575859"
    "5a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5"
    "a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6"
    "e7e8e9eaf1f2f3f4f5f6f7f8f9faffda000800010100003f007fff d9".replace(" ", "")
)

KEY = bytes(range(32))
KEY_B64 = base64.urlsafe_b64encode(KEY).decode().rstrip("=")
PARTICIPANT = "SYNTHPART"
HR_HEADER = ["metric", "ts_utc", "ts_local", "hr_bpm", "value2", "quality", "in_session"]
TEMP_HEADER = ["metric", "ts_utc", "ts_local", "temp_c", "value2", "quality", "in_session"]


def _csv(header: list[str], rows: list[list[str]]) -> bytes:
    buf = io.StringIO()
    writer = csv.writer(buf, lineterminator="\n")
    writer.writerow(header)
    writer.writerows(rows)
    return ("\ufeff" + buf.getvalue()).encode("utf-8")


def _encrypt(plain: bytes) -> bytes:
    nonce = b"\x22" * 12
    return b"RCE\x01" + nonce + AESGCM(KEY).encrypt(nonce, plain, None)


def _session_row(**kwargs: str) -> dict[str, str]:
    base = {
        "session_id": "",
        "kind": "SLEEP",
        "session_dir": "",
        "night_local_date": "",
        "start_utc": "",
        "end_utc": "",
        "start_local": "",
        "source_start": "USER",
        "source_end": "USER",
        "status": "ENDED",
        "flags": "",
        "activity_type_id": "",
        "catalog_version": "",
        "name_zh": "",
        "rpe": "",
        "deleted": "false",
    }
    base.update(kwargs)
    return base


def build_zip(
    *,
    schema: int = 2,
    omit: set[str] | None = None,
    photos: list[dict] | None = None,
    skip_index_ids: set[str] | None = None,
    empty_manifest_sessions: bool = False,
    session_overrides: dict[str, dict[str, str]] | None = None,
    extra_files: dict[str, bytes] | None = None,
    participant: str = PARTICIPANT,
) -> bytes:
    omit = omit or set()
    photos = photos if photos is not None else [
        {"id": "att-photo", "date": "2026-11-12", "read": "PEAK"},
    ]
    sessions = [
        _session_row(
            session_id="sleep-empty",
            session_dir="sessions/20261109_SLEEP_001",
            night_local_date="2026-11-09",
            start_utc="2026-11-08T15:00:00Z",
            end_utc="2026-11-08T22:00:00Z",
            start_local="2026-11-08 23:00:00",
            status="ENDED",
        ),
        _session_row(
            session_id="sleep-midnight",
            session_dir="sessions/20261110_SLEEP_001",
            night_local_date="2026-11-11",
            start_utc="2026-11-10T15:00:00Z",
            end_utc="2026-11-10T23:00:00Z",
            start_local="2026-11-10 23:00:00",
            flags="tz_changed",
        ),
        _session_row(
            session_id="ex-backfill",
            kind="EXERCISE",
            session_dir="sessions/20261111_EXERCISE_001",
            night_local_date="",
            start_utc="2026-11-11T01:00:00Z",
            end_utc="2026-11-11T01:20:00Z",
            start_local="2026-11-11 09:00:00",
            source_start="BACKFILL",
            source_end="BACKFILL",
            flags="short_duration|ring_mode_missing",
            activity_type_id="3",
            catalog_version="1",
            name_zh="跑步",
            rpe="6",
        ),
        _session_row(
            session_id="ex-walk",
            kind="EXERCISE",
            session_dir="sessions/20261111_EXERCISE_002",
            start_utc="2026-11-11T06:00:00Z",
            end_utc="2026-11-11T06:30:00Z",
            start_local="2026-11-11 14:00:00",
            source_start="USER",
            activity_type_id="1",
            catalog_version="1",
            name_zh="步行",
            rpe="3",
        ),
    ]
    for item in sessions:
        item.update((session_overrides or {}).get(item["session_id"], {}))
    index_header = list(sessions[0].keys())
    index_sessions = [item for item in sessions if item["session_id"] not in (skip_index_ids or set())]
    manifest_sessions: list[dict[str, str]] = []
    if not empty_manifest_sessions:
        manifest_sessions = [
            {
                "session_id": item["session_id"],
                "kind": item["kind"],
                "dir": item["session_dir"],
                "status": item["status"],
            }
            for item in sessions
        ]
    files: dict[str, bytes] = {
        "manifest.json": json.dumps(
            {
                "schema_version": schema,
                "layout_version": 2,
                "participant": participant,
                "sessions": manifest_sessions,
            },
            ensure_ascii=False,
        ).encode("utf-8"),
        "sessions/index.csv": _csv(index_header, [[item[col] for col in index_header] for item in index_sessions]),
        "labels/period.csv": _csv(
            ["id", "period_start_local_date", "period_end_local_date", "tz_offset_min", "source", "deleted", "updated_utc", "flow"],
            [["p1", "2026-11-01", "2026-11-05", "480", "USER", "false", "2026-11-05T00:00:00Z", "medium"]],
        ),
        "labels/not_tested.csv": _csv(
            ["id", "local_date", "reason", "source", "deleted"],
            [["n1", "2026-11-08", "forgot", "USER", "false"]],
        ),
        "labels/sleep_diary.csv": _csv(
            ["id", "session_id", "night_local_date", "quality_1to5", "note", "source", "deleted"],
            [["d1", "sleep-midnight", "2026-11-11", "4", "synth", "USER", "false"]],
        ),
        "labels/exercise_rpe.csv": _csv(
            ["id", "session_id", "local_date", "scale", "rpe", "source", "deleted"],
            [],
        ),
    }
    lh_rows = []
    att_rows = []
    for photo in photos:
        lh_rows.append(["lh-" + photo["id"], "2026-11-12T08:00:00Z", "2026-11-12 16:00:00", photo["date"], "480", photo["read"], photo["id"], "false", "", "", "USER", "false"])
        att_rows.append([photo["id"], "lh-" + photo["id"], "abc", "128", "1", "1", "true", "2026-11-12T08:00:00Z", "LABEL", "", f"labels/attachments/{photo['id']}.jpg", "false", "false"])
        files[f"labels/attachments/{photo['id']}.jpg"] = photo.get("jpeg", TINY_JPEG)
    files["labels/lh_test.csv"] = _csv(
        ["id", "test_utc", "test_local", "local_date", "tz_offset_min", "self_read", "attachment_id", "no_photo", "quality_flag", "note", "source", "deleted"],
        lh_rows,
    )
    files["labels/attachments.csv"] = _csv(
        ["attachment_id", "owner_label_id", "sha256", "bytes", "width", "height", "exif_stripped", "captured_utc", "owner_type", "owner_session_id", "zip_path", "purged", "deleted"],
        att_rows,
    )
    for session in sessions:
        prefix = session["session_dir"]
        files[f"{prefix}/session.json"] = json.dumps({"layout_version": 2, "session": session}, ensure_ascii=False).encode("utf-8")
        files[f"{prefix}/own_ring/hr.csv"] = _csv(HR_HEADER, [])
        files[f"{prefix}/oura/hr_ibi.csv"] = _csv(["metric", "ts_utc", "ts_local", "value", "amplitude", "quality", "in_session"], [])
    files["sessions/20261110_SLEEP_001/own_ring/hr.csv"] = _csv(
        HR_HEADER,
        [["HR", "2026-11-10T16:10:00.000Z", "2026-11-11 00:10:00.000", "61", "", "1", "true"]],
    )
    if extra_files:
        files.update(extra_files)
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        for name, blob in files.items():
            if name in omit:
                continue
            zf.writestr(name, blob)
    return buf.getvalue()


def _write_rce(path: Path, plain: bytes | None = None) -> Path:
    path.write_bytes(_encrypt(plain if plain is not None else build_zip()))
    return path


def _key_file(directory: Path) -> Path:
    target = directory / "research_key.txt"
    target.write_text(KEY_B64 + "\n", encoding="utf-8")
    return target


def _rows(path: Path) -> list[dict[str, str]]:
    return read_csv(path.read_bytes())[1]


def test_missing_stream_empty_midnight_and_backfill(tmp_path: Path):
    package = _write_rce(tmp_path / "demo.rce", build_zip(omit={"sessions/20261110_SLEEP_001/oura/temperature.csv"}))
    out = tmp_path / "extract"
    code = extract_main([str(package), "--key-file", str(_key_file(tmp_path)), "-o", str(out)])
    assert code == 0

    midnight = out / "sleep" / "2026-11-10" / "20261110_SLEEP_001"
    assert midnight.is_dir()
    assert not (out / "sleep" / "2026-11-11").exists()
    hr = _rows(midnight / "own_ring" / "hr.csv")
    assert len(hr) == 1
    assert hr[0]["hr_bpm"] == "61"
    temp_header, temp_rows = read_csv((midnight / "companion" / "temperature.csv").read_bytes())
    assert temp_rows == []
    assert "temp_c" in temp_header
    diary = _rows(midnight / "sleep_diary.csv")
    assert diary[0]["session_id"] == "sleep-midnight"
    assert "2026-11-11" in (midnight / "session.json").read_text(encoding="utf-8")

    empty = out / "sleep" / "2026-11-08" / "20261109_SLEEP_001"
    assert empty.is_dir()
    assert not (out / "sleep" / "2026-11-09").exists()
    assert _rows(empty / "own_ring" / "hr.csv") == []
    assert _rows(empty / "companion" / "hr_ibi.csv") == []
    assert _rows(empty / "sleep_diary.csv") == []
    assert (empty / "session.json").is_file()

    backfill = _rows(out / "exercise" / "by_type" / "3_跑步.csv")
    assert len(backfill) == 1
    assert backfill[0]["来源"] == "BACKFILL"
    assert backfill[0]["是否短片段"] == "是"
    assert backfill[0]["RPE"] == "6"
    assert backfill[0]["目录版本"] == "1"
    assert backfill[0]["时长_min"] == "20"
    assert (out / "exercise" / "segments" / "20261111_EXERCISE_001" / "companion" / "hr_ibi.csv").is_file()
    walk = _rows(out / "exercise" / "by_type" / "1_步行.csv")
    assert walk[0]["来源"] == "USER"
    assert walk[0]["是否短片段"] == "否"
    assert walk[0]["时长_min"] == "30"

    period = _rows(out / "cycle" / "period.csv")
    assert period[0]["period_start_local_date"] == "2026-11-01"
    lh = _rows(out / "cycle" / "lh_test.csv")
    assert lh[0]["日期"] == "2026-11-12"
    assert lh[0]["自判读"] == "PEAK"
    assert lh[0]["附件文件名"] == "att-photo.jpg"
    assert _rows(out / "cycle" / "not_tested.csv")[0]["reason"] == "forgot"


def test_schema_version_rejected(tmp_path: Path):
    package = _write_rce(tmp_path / "old.rce", build_zip(schema=1))
    out = tmp_path / "extract"
    code = extract_main([str(package), "--key-file", str(_key_file(tmp_path)), "-o", str(out)])
    assert code == 2
    assert not out.exists()


def test_tools_do_not_print_key(tmp_path: Path, capsys: pytest.CaptureFixture[str]):
    package = _write_rce(tmp_path / "demo.rce")
    key_file = _key_file(tmp_path)
    extract_out = tmp_path / "extract"
    score_out = tmp_path / "score"
    assert extract_main([str(package), "--key-file", str(key_file), "-o", str(extract_out)]) == 0
    assert score_main([str(package), "--key-file", str(key_file), "--seed", "7", "-o", str(score_out)]) == 0
    captured = capsys.readouterr()
    blob = captured.out + captured.err
    assert KEY_B64 not in blob
    assert KEY.hex() not in blob
    for path in list(extract_out.rglob("*")) + list(score_out.rglob("*")):
        if path.is_file() and path.suffix != ".jpg":
            text = path.read_text(encoding="utf-8", errors="ignore")
            assert KEY_B64 not in text
            assert KEY.hex() not in text


def test_scoring_seed_hides_identity_and_kappa(tmp_path: Path):
    photos = [
        {"id": "att-aa", "date": "2026-11-08", "read": "NEG", "jpeg": TINY_JPEG + b"\x01"},
        {"id": "att-bb", "date": "2026-11-09", "read": "POS", "jpeg": TINY_JPEG + b"\x02"},
        {"id": "att-cc", "date": "2026-11-10", "read": "PEAK", "jpeg": TINY_JPEG + b"\x03"},
        {"id": "att-dd", "date": "2026-11-12", "read": "INVALID", "jpeg": TINY_JPEG + b"\x04"},
    ]
    package = _write_rce(tmp_path / "demo.rce", build_zip(photos=photos))
    key_file = _key_file(tmp_path)
    first = tmp_path / "score1"
    second = tmp_path / "score2"
    other = tmp_path / "score3"
    assert score_main([str(package), "--key-file", str(key_file), "--seed", "11", "-o", str(first)]) == 0
    assert score_main([str(package), "--key-file", str(key_file), "--seed", "11", "-o", str(second)]) == 0
    assert score_main([str(package), "--key-file", str(key_file), "--seed", "12", "-o", str(other)]) == 0
    ids_a = [row["原附件ID"] for row in _rows(first / "对照表.csv")]
    assert ids_a == [row["原附件ID"] for row in _rows(second / "对照表.csv")]
    assert ids_a != [row["原附件ID"] for row in _rows(other / "对照表.csv")]
    names_a = [row["随机文件名"] for row in _rows(first / "对照表.csv")]

    for sheet_name in ("评分表_A.csv", "评分表_B.csv"):
        text = (first / sheet_name).read_text(encoding="utf-8")
        assert PARTICIPANT not in text
        for token in ("2026-11-08", "2026-11-09", "2026-11-10", "2026-11-12", "NEG", "POS", "PEAK", "INVALID", "att-aa", "att-bb"):
            assert token not in text
        header, rows = read_csv((first / sheet_name).read_bytes())
        assert header == ["文件名", "阴性", "阳性", "峰值", "无效", "无法判读"]
        assert rows
        assert all(not any(row[column] for column in header[1:]) for row in rows)
    key_rows = _rows(first / "对照表.csv")
    assert {row["被试编号"] for row in key_rows} == {PARTICIPANT}
    assert {row["自判读"] for row in key_rows} == {"NEG", "POS", "PEAK", "INVALID"}
    assert (first / "photos" / names_a[0]).read_bytes().startswith(b"\xff\xd8")

    filled_a = first / "评分表_A.csv"
    filled_b = first / "评分表_B.csv"
    _fill(filled_a, ["阴性", "阳性", "阴性", "峰值"])
    _fill(filled_b, ["阴性", "阴性", "阴性", "峰值"])
    merged = tmp_path / "merged"
    assert merge_main([str(filled_a), str(filled_b), str(first / "对照表.csv"), "-o", str(merged)]) == 0
    summary = {row["指标"]: row["值"] for row in _rows(merged / "一致性.csv")}
    pairs = list(zip(["阴性", "阳性", "阴性", "峰值"], ["阴性", "阴性", "阴性", "峰值"]))
    kappa, _, _ = cohen_kappa(pairs)
    assert kappa is not None
    assert summary["cohen_kappa"] == f"{kappa:.6f}"
    assert summary["一致数"] == "3"
    disagree = _rows(merged / "不一致清单.csv")
    assert len(disagree) == 1
    assert disagree[0]["评分A"] == "阳性"
    assert disagree[0]["评分B"] == "阴性"
    assert disagree[0]["被试编号"] == PARTICIPANT


def test_cli_rejects_inline_key(tmp_path: Path):
    script = TOOLS / "extract_sessions.py"
    result = subprocess.run(
        [sys.executable, str(script), str(tmp_path / "missing.rce"), "--key", KEY_B64, "-o", str(tmp_path / "out")],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        env={**os.environ, "PYTHONIOENCODING": "utf-8"},
        check=False,
    )
    assert result.returncode != 0
    assert KEY_B64 not in result.stdout
    assert KEY_B64 not in result.stderr


def test_pipeline_commands(tmp_path: Path):
    package = _write_rce(tmp_path / "demo.rce")
    key_file = _key_file(tmp_path)
    extract_out = tmp_path / "out" / "extract"
    score_out = tmp_path / "out" / "score"
    merged = tmp_path / "out" / "merged"
    commands = [
        [sys.executable, str(TOOLS / "extract_sessions.py"), str(package), "--key-file", str(key_file), "-o", str(extract_out)],
        [sys.executable, str(TOOLS / "make_strip_scoring_sheet.py"), str(package), "--key-file", str(key_file), "--seed", "7", "-o", str(score_out)],
        [sys.executable, str(TOOLS / "merge_strip_scores.py"), str(score_out / "评分表_A.csv"), str(score_out / "评分表_B.csv"), str(score_out / "对照表.csv"), "-o", str(merged)],
    ]
    for command in commands:
        result = subprocess.run(
            command,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            env={**os.environ, "PYTHONIOENCODING": "utf-8"},
            check=False,
        )
        assert result.returncode == 0, result.stderr
        assert KEY_B64 not in result.stdout + result.stderr
    assert (extract_out / "cycle" / "lh_test.csv").is_file()
    assert (score_out / "评分表_A.csv").is_file()
    assert (merged / "一致性.csv").is_file()


def _tree(root: Path) -> dict[Path, bytes]:
    return {path.relative_to(root): path.read_bytes() for path in root.rglob("*") if path.is_file()}


def _extract(package: Path, output: Path, key_file: Path, *extra: str) -> int:
    return extract_main([str(package), "--key-file", str(key_file), "-o", str(output), *extra])


def test_output_paths_cannot_escape_or_overwrite_outside(tmp_path: Path, capsys: pytest.CaptureFixture[str]):
    key_file = _key_file(tmp_path)
    sentinel = tmp_path / "sentinel_x.csv"
    sentinel.write_text("keep", encoding="utf-8")
    outside = tmp_path / "outside_sleep.txt"
    outside.write_text("keep", encoding="utf-8")

    escaped_type = _write_rce(
        tmp_path / "type.rce",
        build_zip(session_overrides={"ex-walk": {"activity_type_id": "..\\..\\..\\sentinel", "name_zh": "x"}}),
    )
    type_out = tmp_path / "type-out"
    before = _tree(tmp_path)
    assert _extract(escaped_type, type_out, key_file) == 1
    assert "不合法" in capsys.readouterr().err
    assert _tree(tmp_path) == before
    assert not type_out.exists()

    escaped_date = _write_rce(
        tmp_path / "date.rce",
        build_zip(session_overrides={"sleep-empty": {"start_local": "..\\..\\..\\sentinel"}}),
    )
    assert _extract(escaped_date, tmp_path / "date-out", key_file) == 1
    assert "YYYY-MM-DD" in capsys.readouterr().err
    slash_date = _write_rce(
        tmp_path / "slash.rce",
        build_zip(session_overrides={"sleep-midnight": {"start_local": "2026-11-10/../../sentinel"}}),
    )
    assert _extract(slash_date, tmp_path / "slash-out", key_file) == 1
    capsys.readouterr()
    bad_wave = _csv(
        ["kind", "file", "bytes", "record_count", "start_utc", "end_utc", "byte_offset_start", "byte_offset_end"],
        [["XALGO_PPG_RAW", "../sentinel.bin", "4", "1", "2026-11-10T16:00:00Z", "2026-11-10T17:00:00Z", "0", "4"]],
    )
    wave_pkg = _write_rce(
        tmp_path / "wave.rce",
        build_zip(extra_files={"sessions/20261110_SLEEP_001/own_ring/waveform_refs.csv": bad_wave}),
    )
    assert _extract(wave_pkg, tmp_path / "wave-out", key_file) == 1
    assert "波形路径不合法" in capsys.readouterr().err
    assert sentinel.read_text(encoding="utf-8") == "keep"
    assert outside.read_text(encoding="utf-8") == "keep"

    occupied = tmp_path / "occupied"
    occupied.mkdir()
    (occupied / "existing.txt").write_text("keep", encoding="utf-8")
    valid = _write_rce(tmp_path / "valid.rce")
    assert _extract(valid, occupied, key_file) == 1
    assert "非空" in capsys.readouterr().err
    assert (occupied / "existing.txt").read_text(encoding="utf-8") == "keep"
    assert not (occupied / "sleep").exists()
    assert _extract(valid, occupied, key_file, "--overwrite") == 0
    capsys.readouterr()
    assert (occupied / "existing.txt").read_text(encoding="utf-8") == "keep"
    assert (occupied / "sleep").is_dir()

    collide = _write_rce(
        tmp_path / "collide.rce",
        build_zip(session_overrides={
            "ex-backfill": {"activity_type_id": "1", "name_zh": "a/b"},
            "ex-walk": {"activity_type_id": "1", "name_zh": "a_b"},
        }),
    )
    collide_out = tmp_path / "collide-out"
    assert _extract(collide, collide_out, key_file) == 1
    assert "碰撞" in capsys.readouterr().err
    assert not collide_out.exists()

    if os.name == "nt":
        folded = _write_rce(
            tmp_path / "case.rce",
            build_zip(session_overrides={
                "ex-backfill": {"activity_type_id": "1", "name_zh": "ABC"},
                "ex-walk": {"activity_type_id": "1", "name_zh": "abc"},
            }),
        )
        case_out = tmp_path / "case-out"
        assert _extract(folded, case_out, key_file) == 1
        assert "碰撞" in capsys.readouterr().err
        assert not case_out.exists()


def test_manifest_index_directory_mismatch_fails_missing_stream_warns(tmp_path: Path, capsys: pytest.CaptureFixture[str]):
    key_file = _key_file(tmp_path)
    dropped = _write_rce(tmp_path / "dropped.rce", build_zip(skip_index_ids={"sleep-empty"}))
    dropped_out = tmp_path / "dropped-out"
    assert _extract(dropped, dropped_out, key_file) == 1
    dropped_err = capsys.readouterr().err
    assert "sleep-empty" in dropped_err
    assert "不一致" in dropped_err
    assert not dropped_out.exists()

    empty_manifest = _write_rce(tmp_path / "empty-manifest.rce", build_zip(empty_manifest_sessions=True))
    assert _extract(empty_manifest, tmp_path / "empty-out", key_file) == 1
    assert "仅 index" in capsys.readouterr().err

    missing_dir = _write_rce(
        tmp_path / "no-dir.rce",
        build_zip(omit={
            "sessions/20261109_SLEEP_001/session.json",
            "sessions/20261109_SLEEP_001/own_ring/hr.csv",
            "sessions/20261109_SLEEP_001/oura/hr_ibi.csv",
        }),
    )
    assert _extract(missing_dir, tmp_path / "nodir-out", key_file) == 1
    assert "目录缺失" in capsys.readouterr().err
    assert not (tmp_path / "nodir-out").exists()

    warned = _write_rce(
        tmp_path / "missing-stream.rce",
        build_zip(omit={"sessions/20261110_SLEEP_001/oura/temperature.csv"}),
    )
    warned_out = tmp_path / "warned-out"
    assert _extract(warned, warned_out, key_file) == 0
    err = capsys.readouterr().err
    assert "警告：缺少数据流 sessions/20261110_SLEEP_001/oura/temperature.csv" in err
    assert "包损坏" not in err
    header, rows = read_csv((warned_out / "sleep" / "2026-11-10" / "20261110_SLEEP_001" / "companion" / "temperature.csv").read_bytes())
    assert rows == []
    assert "temp_c" in header


def test_waveform_bins_are_copied_with_refs(tmp_path: Path, capsys: pytest.CaptureFixture[str]):
    refs = _csv(
        ["kind", "file", "bytes", "record_count", "start_utc", "end_utc", "byte_offset_start", "byte_offset_end"],
        [["XALGO_PPG_RAW", "xalgo/waveform/ppg_raw/synth.bin", "4", "1", "2026-11-10T16:00:00Z", "2026-11-10T17:00:00Z", "0", "4"]],
    )
    package = _write_rce(
        tmp_path / "wave.rce",
        build_zip(extra_files={
            "sessions/20261110_SLEEP_001/own_ring/waveform_refs.csv": refs,
            "xalgo/waveform/ppg_raw/synth.bin": b"WAVE",
        }),
    )
    out = tmp_path / "extract"
    assert _extract(package, out, _key_file(tmp_path)) == 0
    capsys.readouterr()
    copied = _rows(out / "sleep" / "2026-11-10" / "20261110_SLEEP_001" / "own_ring" / "waveform_refs.csv")
    assert copied[0]["file"] == "xalgo/waveform/ppg_raw/synth.bin"
    assert (out / "xalgo" / "waveform" / "ppg_raw" / "synth.bin").read_bytes() == b"WAVE"

    dangling = _write_rce(
        tmp_path / "dangling.rce",
        build_zip(extra_files={"sessions/20261110_SLEEP_001/own_ring/waveform_refs.csv": refs}),
    )
    dangling_out = tmp_path / "dangling-out"
    assert _extract(dangling, dangling_out, _key_file(tmp_path)) == 1
    assert "波形引用缺失" in capsys.readouterr().err
    assert not dangling_out.exists()


def test_photos_dedup_by_sha256_and_record_packages(tmp_path: Path, capsys: pytest.CaptureFixture[str]):
    key_file = _key_file(tmp_path)
    first = _write_rce(tmp_path / "a.rce")
    second = _write_rce(tmp_path / "b.rce")
    deduped = tmp_path / "dedup"
    assert score_main([str(first), str(second), "--key-file", str(key_file), "--seed", "3", "-o", str(deduped)]) == 0
    capsys.readouterr()
    assert len(list((deduped / "photos").iterdir())) == 1
    assert len(_rows(deduped / "评分表_A.csv")) == 1
    key_rows = _rows(deduped / "对照表.csv")
    assert len(key_rows) == 1
    assert key_rows[0]["来源包"] == f"{first} | {second}"
    assert key_rows[0]["sha256"] == hashlib.sha256(TINY_JPEG).hexdigest()
    assert key_rows[0]["被试编号"] == PARTICIPANT

    other_jpeg = TINY_JPEG + b"\x00"
    changed = _write_rce(
        tmp_path / "changed.rce",
        build_zip(photos=[{"id": "att-photo", "date": "2026-11-12", "read": "PEAK", "jpeg": other_jpeg}]),
    )
    conflict = tmp_path / "conflict"
    assert score_main([str(first), str(changed), "--key-file", str(key_file), "--seed", "3", "-o", str(conflict)]) == 1
    assert "内容不一致" in capsys.readouterr().err
    assert not conflict.exists()

    other_person = _write_rce(
        tmp_path / "other.rce",
        build_zip(
            participant="SYNTHOTHER",
            photos=[{"id": "att-photo", "date": "2026-11-12", "read": "NEG", "jpeg": other_jpeg}],
        ),
    )
    separate = tmp_path / "separate"
    assert score_main([str(first), str(other_person), "--key-file", str(key_file), "--seed", "4", "-o", str(separate)]) == 0
    capsys.readouterr()
    assert len(list((separate / "photos").iterdir())) == 2
    rows = _rows(separate / "对照表.csv")
    assert {row["原附件ID"] for row in rows} == {"att-photo"}
    assert {row["被试编号"] for row in rows} == {PARTICIPANT, "SYNTHOTHER"}
    assert {row["sha256"] for row in rows} == {hashlib.sha256(TINY_JPEG).hexdigest(), hashlib.sha256(other_jpeg).hexdigest()}


def test_kappa_is_undefined_when_scores_do_not_vary(tmp_path: Path):
    header = ["文件名", "阴性", "阳性", "峰值", "无效", "无法判读"]
    marks = [["S0001.jpg", "1", "", "", "", ""], ["S0002.jpg", "1", "", "", "", ""], ["S0003.jpg", "1", "", "", "", ""]]
    sheet_a = tmp_path / "a.csv"
    sheet_b = tmp_path / "b.csv"
    key = tmp_path / "key.csv"
    sheet_a.write_bytes(_csv(header, marks))
    sheet_b.write_bytes(_csv(header, marks))
    key.write_bytes(_csv(
        ["随机文件名", "被试编号", "日期", "原附件ID", "自判读"],
        [["S0001.jpg", "P", "2026-11-01", "a1", "NEG"], ["S0002.jpg", "P", "2026-11-02", "a2", "NEG"], ["S0003.jpg", "P", "2026-11-03", "a3", "NEG"]],
    ))
    observed = 3 / 3
    expected = (3 / 3) * (3 / 3)
    assert observed == 1 and expected == 1
    kappa, po, pe = cohen_kappa([("阴性", "阴性"), ("阴性", "阴性"), ("阴性", "阴性")])
    assert kappa is None
    assert po == 1
    assert pe == 1
    merged = tmp_path / "merged"
    assert merge_main([str(sheet_a), str(sheet_b), str(key), "-o", str(merged)]) == 0
    summary = {row["指标"]: row["值"] for row in _rows(merged / "一致性.csv")}
    assert summary["cohen_kappa"] == "不可计算"
    assert summary["cohen_kappa"] != "1.000000"
    assert summary["观察一致率"] == "1.000000"
    assert summary["期望一致率"] == "1.000000"
    assert summary["双方有效"] == "3"
    assert summary["一致数"] == "3"
    assert "零变异" in summary["原因"]
    assert _rows(merged / "不一致清单.csv") == []


def test_blank_and_unreadable_scores_are_anomalies(tmp_path: Path):
    header = ["文件名", "阴性", "阳性", "峰值", "无效", "无法判读"]
    marks = [["S0001.jpg", "", "", "", "", ""], ["S0002.jpg", "脏", "", "", "", ""]]
    sheet_a = tmp_path / "a.csv"
    sheet_b = tmp_path / "b.csv"
    key = tmp_path / "key.csv"
    sheet_a.write_bytes(_csv(header, marks))
    sheet_b.write_bytes(_csv(header, marks))
    key.write_bytes(_csv(
        ["随机文件名", "被试编号", "日期", "原附件ID", "自判读"],
        [["S0001.jpg", "P", "2026-11-01", "a1", ""], ["S0002.jpg", "P", "2026-11-02", "a2", ""]],
    ))
    merged = tmp_path / "merged"
    assert merge_main([str(sheet_a), str(sheet_b), str(key), "-o", str(merged)]) == 0
    summary = {row["指标"]: row["值"] for row in _rows(merged / "一致性.csv")}
    assert summary["双方有效"] == "0"
    issues = _rows(merged / "不一致清单.csv")
    assert {row["随机文件名"]: row["原因"] for row in issues} == {"S0001.jpg": "双方未填", "S0002.jpg": "双方无法识别"}


def test_score_ids_must_match_key_and_be_unique(tmp_path: Path, capsys: pytest.CaptureFixture[str]):
    header = ["文件名", "阴性", "阳性", "峰值", "无效", "无法判读"]
    sheet_a = tmp_path / "a.csv"
    sheet_b = tmp_path / "b.csv"
    key = tmp_path / "key.csv"
    sheet_a.write_bytes(_csv(header, [["S9999.jpg", "1", "", "", "", ""]]))
    sheet_b.write_bytes(_csv(header, [["S9999.jpg", "1", "", "", "", ""]]))
    key.write_bytes(_csv(
        ["随机文件名", "被试编号", "日期", "原附件ID", "自判读"],
        [["S0001.jpg", "P", "2026-11-01", "a1", "NEG"]],
    ))
    mismatched = tmp_path / "mismatched"
    assert merge_main([str(sheet_a), str(sheet_b), str(key), "-o", str(mismatched)]) == 1
    err = capsys.readouterr().err
    assert "S9999.jpg" in err
    assert "S0001.jpg" in err
    assert not (mismatched / "一致性.csv").exists()

    sheet_a.write_bytes(_csv(header, [["S0001.jpg", "1", "", "", "", ""], ["S0001.jpg", "", "1", "", "", ""]]))
    sheet_b.write_bytes(_csv(header, [["S0001.jpg", "1", "", "", "", ""]]))
    duplicated = tmp_path / "duplicated"
    assert merge_main([str(sheet_a), str(sheet_b), str(key), "-o", str(duplicated)]) == 1
    assert "重复" in capsys.readouterr().err
    assert not (duplicated / "一致性.csv").exists()

    sheet_a.write_bytes(_csv(["阴性"], [["1"]]))
    missing_col = tmp_path / "missing-col"
    assert merge_main([str(sheet_a), str(sheet_b), str(key), "-o", str(missing_col)]) == 1
    assert "缺少列" in capsys.readouterr().err


def _fill(path: Path, marks: list[str]) -> None:
    header, rows = read_csv(path.read_bytes())
    assert len(rows) == len(marks)
    for row, mark in zip(rows, marks):
        row[mark] = "1"
    buf = io.StringIO()
    writer = csv.DictWriter(buf, fieldnames=header, lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)
    path.write_text("\ufeff" + buf.getvalue(), encoding="utf-8")
