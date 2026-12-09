"""ALG-001a: black-box counterexamples; synthetic ZIPs and CSVs only.

Requires the existing tool dependency cryptography; pytest supplies tmp_path.
Run on p1e-export-tools, baseline 9e6524b64857c80d6110391bc268aaafb43cb5f6.
No test changes implementation, permissions, encryption or the input package.
"""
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

TOOLS = Path(__file__).resolve().parents[1]
SHEET = ["文件名", "阴性", "阳性", "峰值", "无效", "无法判读"]
KEY_COLUMNS = ["随机文件名", "被试编号", "日期", "原附件ID", "自判读"]
WAVE = "xalgo/waveform/ppg_raw/synthetic.bin"
WAVE_BYTES = b"synthetic-waveform-only\x00\x01"


def _csv(header, rows):
    buffer = io.StringIO()
    writer = csv.writer(buffer, lineterminator="\n")
    writer.writerow(header)
    writer.writerows(rows)
    return ("\ufeff" + buffer.getvalue()).encode("utf-8")


def _run(script, args, cwd):
    result = subprocess.run(
        [sys.executable, str(TOOLS / script), *map(str, args)], cwd=cwd,
        env={**os.environ, "PYTHONIOENCODING": "utf-8"},
        capture_output=True, text=True, encoding="utf-8", timeout=30,
    )
    diagnostic = result.stdout + result.stderr
    assert "pip install cryptography" not in diagnostic, "dependency failure is not a business RED"
    assert "ModuleNotFoundError" not in diagnostic, "dependency failure is not a business RED"
    assert "Traceback (most recent call last)" not in diagnostic, "unhandled crash is not clean input rejection"
    return result


def _package(root, variant="valid", wave=None):
    rows = [dict(session_id="s" + str(i), kind="SLEEP",
                 session_dir="sessions/s" + str(i), start_utc="2026-11-01T14:00:00Z",
                 end_utc="2026-11-01T22:00:00Z", status="ENDED",
                 start_local="2026-11-01 22:00:00", activity_type_id="", name_zh="")
            for i in (1, 2)]
    manifest_rows = [dict(session_id=r["session_id"], kind=r["kind"], dir=r["session_dir"])
                     for r in rows]
    index_rows = [dict(r) for r in rows]
    if variant == "double_omission":
        manifest_rows = manifest_rows[:1]
        index_rows = index_rows[:1]
    elif variant == "empty_kind":
        index_rows[0]["kind"] = ""
    files = {"sessions/index.csv": _csv(list(rows[0]),
             [[r[k] for k in rows[0]] for r in index_rows])}
    for row in rows:
        body = dict(row)
        if variant == "wrong_identity" and row["session_id"] == "s1":
            body["session_id"] = "another-session"
        files[row["session_dir"] + "/session.json"] = json.dumps(
            {"layout_version": 2, "session": body}).encode()
    if wave is not None:
        files["sessions/s1/own_ring/waveform_refs.csv"] = _csv(
            ["kind", "file", "bytes", "record_count", "start_utc", "end_utc",
             "byte_offset_start", "byte_offset_end"],
            [["PPG_RAW", wave, str(len(WAVE_BYTES)), "1", "", "", "0", str(len(WAVE_BYTES))]])
        files[WAVE] = WAVE_BYTES
    # One synthetic photo is enough to exercise the CLI scoring pipeline.
    files["labels/lh_test.csv"] = _csv(
        ["id", "local_date", "attachment_id", "self_read", "no_photo", "deleted"],
        [["lh1", "2026-11-01", "att1", "NEG", "false", "false"]])
    files["labels/attachments.csv"] = _csv(
        ["attachment_id", "zip_path"], [["att1", "labels/attachments/att1.jpg"]])
    files["labels/attachments/att1.jpg"] = b"\xff\xd8synthetic-only\xff\xd9"
    manifest = {"schema_version": 2, "layout_version": 2, "participant": "SYNTHETIC",
                "sessions": manifest_rows, "files": [
                    {"path": n, "bytes": len(v), "sha256": hashlib.sha256(v).hexdigest()}
                    for n, v in files.items()]}
    files["manifest.json"] = json.dumps(manifest).encode()
    target = root / "synthetic.zip"
    with zipfile.ZipFile(target, "w") as archive:
        for name, content in files.items():
            archive.writestr(name, content)
    key = root / "synthetic-key.txt"
    key.write_text(base64.urlsafe_b64encode(bytes(range(32))).decode())
    return target, key


def _extract(root, variant="valid", wave=None):
    package, key = _package(root, variant, wave)
    before = package.read_bytes()
    out = root / "extract"
    result = _run("extract_sessions.py", [package, "--key-file", key, "-o", out], root)
    assert package.read_bytes() == before, "input package was modified"
    return result, out


def _reject_bad_session(root, variant):
    result, out = _extract(root, variant)
    assert result.returncode == 1, "malformed session package must fail cleanly before output"
    assert not out.exists() or not any(out.rglob("*")), "partial successful output remains"


def test_alg001a_valid_control(tmp_path):
    result, out = _extract(tmp_path)
    assert result.returncode == 0, result.stderr
    assert len(list(out.rglob("session.json"))) == 2


def test_alg001a_rejects_session_omitted_from_both_lists(tmp_path):
    _reject_bad_session(tmp_path, "double_omission")


def test_alg001a_rejects_empty_index_kind(tmp_path):
    _reject_bad_session(tmp_path, "empty_kind")


def test_alg001a_rejects_conflicting_session_json_identity(tmp_path):
    _reject_bad_session(tmp_path, "wrong_identity")


def test_alg001a_relative_scoring_pipeline(tmp_path):
    package, key = _package(tmp_path)
    result = _run("make_strip_scoring_sheet.py", [package, "--key-file", key,
                  "--seed", "7", "-o", "out/score"], tmp_path)
    assert result.returncode == 0, result.stderr
    score = tmp_path / "out/score"
    for name in ("评分表_A.csv", "评分表_B.csv", "对照表.csv"):
        assert (score / name).is_file(), "CLI output root was applied twice: " + name
    assert (score / "photos/S0001.jpg").is_file()
    merged = _run("merge_strip_scores.py", ["out/score/评分表_A.csv",
                  "out/score/评分表_B.csv", "out/score/对照表.csv", "-o", "out/merged"], tmp_path)
    assert merged.returncode == 0, merged.stderr
    assert (tmp_path / "out/merged/一致性.csv").is_file()
    assert (tmp_path / "out/merged/不一致清单.csv").is_file()


def _score_files(root):
    a, b, key = [root / name for name in ("a.csv", "b.csv", "key.csv")]
    for p in (a, b):
        p.write_bytes(_csv(SHEET, [["S0001.jpg", "", "1", "", "", ""]]))
    key.write_bytes(_csv(KEY_COLUMNS, [["S0001.jpg", "SYNTHETIC", "2026-11-01", "att1", "POS"]]))
    return a, b, key


def test_alg001a_relative_merge_output(tmp_path):
    a, b, key = _score_files(tmp_path)
    result = _run("merge_strip_scores.py", [a, b, key, "-o", "out/merged"], tmp_path)
    assert result.returncode == 0, result.stderr
    assert (tmp_path / "out/merged/一致性.csv").is_file(), "merge output root was applied twice"
    assert (tmp_path / "out/merged/不一致清单.csv").is_file()


def _reject_csv(root, target, mutation):
    a, b, key = _score_files(root)
    path = {"a": a, "b": b, "key": key}[target]
    header = KEY_COLUMNS if target == "key" else SHEET
    row = ["S0001.jpg", "SYNTHETIC", "2026-11-01", "att1", "POS"] if target == "key" else ["S0001.jpg", "", "1", "", "", ""]
    if mutation == "duplicate_score":
        header = header + ["阴性"]
        row = ["S0001.jpg", "1", "1", "", "", "", ""]
    elif mutation == "duplicate_id":
        header = header + [header[0]]
        row = ["S9999.jpg", *row[1:], "S0001.jpg"]
    elif mutation == "wide":
        row = row + ["nonempty_extra_cell"]
    elif mutation == "short":
        row = row[:-1]
    path.write_bytes(_csv(header, [row]))
    out = root / "merged"
    result = _run("merge_strip_scores.py", [a, b, key, "-o", out], root)
    assert result.returncode == 1, target + ": " + mutation + " must be cleanly rejected before statistics"
    assert not (out / "一致性.csv").exists()
    assert result.stderr.strip(), "malformed input needs a diagnostic"


def test_alg001a_a_duplicate_score(tmp_path):
    _reject_csv(tmp_path, "a", "duplicate_score")


def test_alg001a_b_duplicate_score(tmp_path):
    _reject_csv(tmp_path, "b", "duplicate_score")


def test_alg001a_a_duplicate_id(tmp_path):
    _reject_csv(tmp_path, "a", "duplicate_id")


def test_alg001a_b_duplicate_id(tmp_path):
    _reject_csv(tmp_path, "b", "duplicate_id")


def test_alg001a_key_duplicate_id(tmp_path):
    _reject_csv(tmp_path, "key", "duplicate_id")


def test_alg001a_a_extra_cell(tmp_path):
    _reject_csv(tmp_path, "a", "wide")


def test_alg001a_b_extra_cell(tmp_path):
    _reject_csv(tmp_path, "b", "wide")


def test_alg001a_key_extra_cell(tmp_path):
    _reject_csv(tmp_path, "key", "wide")


def test_alg001a_a_short_row(tmp_path):
    _reject_csv(tmp_path, "a", "short")


def test_alg001a_b_short_row(tmp_path):
    _reject_csv(tmp_path, "b", "short")


def test_alg001a_key_short_row(tmp_path):
    _reject_csv(tmp_path, "key", "short")


def _wave_resolves_or_rejects(root, ref):
    result, out = _extract(root, wave=ref)
    if result.returncode != 0:
        assert result.returncode == 1, "noncanonical waveform must be cleanly rejected"
        assert not out.exists() or not any(out.rglob("*")), "reject before publishing output"
        return
    refs = list(out.rglob("waveform_refs.csv"))
    found = 0
    for table in refs:
        for row in csv.DictReader(io.StringIO(table.read_text(encoding="utf-8-sig"))):
            found += 1
            # Deliberately do not strip or normalize the exported value: consumers
            # should resolve exactly what the tool publishes.
            assert row["file"] == row["file"].strip().replace("\\", "/"), "successful refs must be portable canonical paths"
            actual = out / row["file"]
            assert actual.is_file(), "successful extraction published a dangling waveform reference"
            assert actual.read_bytes() == WAVE_BYTES
    assert found == 1


def test_alg001a_waveform_outer_whitespace(tmp_path):
    _wave_resolves_or_rejects(tmp_path, " " + WAVE + " ")


def test_alg001a_waveform_backslash(tmp_path):
    _wave_resolves_or_rejects(tmp_path, WAVE.replace("/", "\\"))
