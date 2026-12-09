"""ALG-001b: deleted RPE history must not conflict with live session labels.

Synthetic schema-v2 ZIPs only, following ALG-001a's manifest/hash fixture.
Both deleted rows mean no current RPE: extraction must succeed with an empty
RPE cell. The baseline rejects this case as well as deleted + live history.
"""
from __future__ import annotations

import base64
import csv
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import zipfile

TOOLS = Path(__file__).resolve().parents[1]


def _csv(header, rows):
    buffer = io.StringIO()
    writer = csv.writer(buffer, lineterminator="\n")
    writer.writerow(header)
    writer.writerows(rows)
    return ("\ufeff" + buffer.getvalue()).encode("utf-8")


def _extract(root, deleted):
    session = dict(
        session_id="exercise1", kind="EXERCISE", session_dir="sessions/exercise1",
        start_utc="2026-11-01T10:00:00Z", end_utc="2026-11-01T10:30:00Z",
        status="ENDED", start_local="2026-11-01 18:00:00",
        activity_type_id="1", name_zh="合成运动",
    )
    files = {
        "sessions/index.csv": _csv(list(session), [list(session.values())]),
        "sessions/exercise1/session.json": json.dumps(
            {"layout_version": 2, "session": session}).encode(),
        "labels/exercise_rpe.csv": _csv(
            ["id", "session_id", "rpe", "deleted"],
            [["rpe-old", "exercise1", "2", deleted[0]],
             ["rpe-new", "exercise1", "8", deleted[1]]]),
    }
    manifest = {
        "schema_version": 2, "layout_version": 2, "participant": "SYNTHETIC",
        "sessions": [{"session_id": session["session_id"], "kind": session["kind"],
                      "dir": session["session_dir"]}],
        "files": [{"path": name, "bytes": len(blob),
                   "sha256": hashlib.sha256(blob).hexdigest()}
                  for name, blob in files.items()],
    }
    files["manifest.json"] = json.dumps(manifest).encode()
    package = root / "synthetic.zip"
    with zipfile.ZipFile(package, "w") as archive:
        for name, blob in files.items():
            archive.writestr(name, blob)
    key = root / "synthetic-key.txt"
    key.write_text(base64.urlsafe_b64encode(bytes(range(32))).decode())
    before = package.read_bytes()
    out = root / "extract"
    result = subprocess.run(
        [sys.executable, str(TOOLS / "extract_sessions.py"), str(package),
         "--key-file", str(key), "-o", str(out)],
        cwd=root, env={**os.environ, "PYTHONIOENCODING": "utf-8"},
        capture_output=True, text=True, encoding="utf-8", timeout=30,
    )
    diagnostic = result.stdout + result.stderr
    assert "pip install cryptography" not in diagnostic, "dependency failure is not a business RED"
    assert "ModuleNotFoundError" not in diagnostic, "import failure is not a business RED"
    assert "Traceback (most recent call last)" not in diagnostic, "unhandled crash is not a business RED"
    assert package.read_bytes() == before, "input package was modified"
    return result, out


def _assert_rpe(out, expected):
    tables = list((out / "exercise" / "by_type").glob("*.csv"))
    assert len(tables) == 1, "exactly one exercise type table must be exported"
    with tables[0].open(encoding="utf-8-sig", newline="") as stream:
        rows = list(csv.DictReader(stream))
    assert len(rows) == 1
    assert rows[0]["会话"] == "exercise1"
    assert rows[0]["RPE"] == expected, "export must use only the live RPE label"


def test_alg001b_deleted_and_live_uses_live_rpe(tmp_path):
    result, out = _extract(tmp_path, ("true", "false"))
    assert result.returncode == 0, "deleted history must not reject a live RPE: " + result.stderr
    _assert_rpe(out, "8")


def test_alg001b_two_live_rpe_rows_rejected_without_files(tmp_path):
    result, out = _extract(tmp_path, ("false", "false"))
    assert result.returncode == 1, "two live labels for one session must be rejected"
    assert "CSV 重复 ID（session_id）：exercise1" in result.stderr
    assert not out.exists() or not any(out.rglob("*")), "rejection must leave no output files"


def test_alg001b_all_deleted_rpe_rows_export_empty_rpe(tmp_path):
    result, out = _extract(tmp_path, ("true", "true"))
    assert result.returncode == 0, "deleted-only history must export an empty RPE: " + result.stderr
    _assert_rpe(out, "")
