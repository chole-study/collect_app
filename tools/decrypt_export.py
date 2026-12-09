#!/usr/bin/env python3
"""Decrypt RingCollect .rce export to ZIP (RCE v1 container)."""
from __future__ import annotations

import argparse
import base64
import hashlib
import subprocess
import sys
import tempfile
from pathlib import Path

try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except ImportError as exc:  # pragma: no cover
    raise SystemExit("pip install cryptography") from exc

MAGIC = b"RCE"
HEADER_SIZE = 16
NONCE_SIZE = 12


def read_header(blob: bytes) -> tuple[int, bytes]:
    if len(blob) < HEADER_SIZE:
        raise ValueError("truncated .rce header")
    if blob[:3] != MAGIC:
        raise ValueError("bad magic (expected RCE)")
    version = blob[3]
    if version != 1:
        raise ValueError(f"unsupported version {version}")
    nonce = blob[4:HEADER_SIZE]
    if len(nonce) != NONCE_SIZE:
        raise ValueError("bad nonce length")
    return version, nonce


def decrypt_file(rce_path: Path, key: bytes, zip_out: Path) -> None:
    if len(key) != 32:
        raise ValueError("AES-256 key must be 32 bytes")
    data = rce_path.read_bytes()
    _, nonce = read_header(data)
    ciphertext = data[HEADER_SIZE:]
    plain = AESGCM(key).decrypt(nonce, ciphertext, None)
    zip_out.write_bytes(plain)


def load_key(raw: str) -> bytes:
    raw = raw.strip()
    try:
        key = base64.urlsafe_b64decode(raw + "=" * ((4 - len(raw) % 4) % 4))
    except Exception as exc:
        raise ValueError("invalid base64url research key") from exc
    if len(key) != 32:
        raise ValueError("research key must decode to 32 bytes")
    return key


def main() -> None:
    p = argparse.ArgumentParser(description="Decrypt RingCollect .rce to ZIP")
    p.add_argument("rce", type=Path)
    p.add_argument("-o", "--output", type=Path, help="output ZIP (default: <rce>.zip)")
    p.add_argument("--key", help="base64url research key (32 bytes decoded)")
    p.add_argument("--key-file", type=Path, help="file with single-line base64url key")
    p.add_argument("--check", action="store_true", help="run tools/check_export.py on decrypted ZIP")
    args = p.parse_args()
    if not args.rce.is_file():
        raise SystemExit(f"missing file: {args.rce}")
    key_src = args.key
    if args.key_file:
        key_src = args.key_file.read_text(encoding="utf-8").strip()
    if not key_src:
        raise SystemExit("provide --key or --key-file")
    key = load_key(key_src)
    out = args.output or args.rce.with_suffix(".zip")
    decrypt_file(args.rce, key, out)
    print(f"wrote {out} ({out.stat().st_size} bytes, sha256={hashlib.sha256(out.read_bytes()).hexdigest()})")
    if args.check:
        check = Path(__file__).resolve().parent / "check_export.py"
        rc = subprocess.call([sys.executable, str(check), str(out)])
        raise SystemExit(rc)


if __name__ == "__main__":
    main()
