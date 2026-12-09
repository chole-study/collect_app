import hashlib
import io
import json
import zipfile
from pathlib import Path

import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from check_export import check_zip, sha256_bytes


def test_check_minimal_zip(tmp_path):
    payload = b"col1,col2\n1,2\n"
    sha = sha256_bytes(payload)
    manifest = {
        "schema_version": 1,
        "timezone": "Asia/Shanghai",
        "devices": [],
        "coverage": [],
        "oura_capture": {"status": {}},
        "range": {"start_utc": "2026-01-01T00:00:00Z", "end_utc": "2026-01-02T00:00:00Z"},
        "files": [
            {"path": "samples_all.csv", "rows": 1, "bytes": len(payload), "sha256": sha},
        ],
    }
    zpath = tmp_path / "t.zip"
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr("manifest.json", json.dumps(manifest))
        zf.writestr("samples_all.csv", payload)
        zf.writestr("sync_sessions.csv", "h\n")
        zf.writestr("oura/capture/manifest.tsv", "path\tbytes\tsha256\n")
    zpath.write_bytes(buf.getvalue())
    with zipfile.ZipFile(zpath) as zf:
        rep = check_zip(zf)
    assert rep.ok, rep
