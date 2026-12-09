from __future__ import annotations

import base64
import hashlib
import json
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

import pytest
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

ROOT = Path(__file__).resolve().parents[1]
DECRYPT = ROOT / "decrypt_export.py"
CHECK = ROOT / "check_export.py"


def make_min_zip(path: Path) -> bytes:
    buf = path
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr(
            "manifest.json",
            json.dumps(
                {
                    "schema_version": 1,
                    "timezone": "UTC",
                    "devices": [],
                    "coverage": [],
                    "oura_capture": {},
                    "files": [],
                    "range": {},
                }
            ),
        )
        zf.writestr("samples_all.csv", "\ufeffring_type\n")
        zf.writestr("sync_sessions.csv", "\ufeffid\n")
        zf.writestr("oura/capture/manifest.tsv", "path\tbytes\tsha256\n")
    return path.read_bytes()


def encrypt_rce(plain: bytes, key: bytes) -> bytes:
    nonce = b"\x01" * 12
    body = b"RCE\x01" + nonce + AESGCM(key).encrypt(nonce, plain, None)
    return body


def test_decrypt_roundtrip_and_check():
    key = bytes(range(32))
    key_b64 = base64.urlsafe_b64encode(key).decode().rstrip("=")
    with tempfile.TemporaryDirectory() as td:
        td_path = Path(td)
        zpath = td_path / "mini.zip"
        plain = make_min_zip(zpath)
        rce = td_path / "pkg.rce"
        rce.write_bytes(encrypt_rce(plain, key))
        out = td_path / "out.zip"
        rc = subprocess.run(
            [sys.executable, str(DECRYPT), str(rce), "-o", str(out), "--key", key_b64],
            capture_output=True,
            text=True,
        )
        assert rc.returncode == 0, rc.stderr
        assert hashlib.sha256(out.read_bytes()).hexdigest() == hashlib.sha256(plain).hexdigest()
        blob = rce.read_bytes()
        assert b"manifest.json" not in blob
        assert b"ring_type" not in blob


def test_wrong_key_fails():
    key = bytes([7] * 32)
    wrong = bytes([9] * 32)
    with tempfile.TemporaryDirectory() as td:
        td_path = Path(td)
        zpath = td_path / "mini.zip"
        plain = make_min_zip(zpath)
        rce = td_path / "pkg.rce"
        rce.write_bytes(encrypt_rce(plain, key))
        out = td_path / "out.zip"
        rc = subprocess.run(
            [
                sys.executable,
                str(DECRYPT),
                str(rce),
                "-o",
                str(out),
                "--key",
                base64.urlsafe_b64encode(wrong).decode().rstrip("="),
            ],
            capture_output=True,
            text=True,
        )
        assert rc.returncode != 0
