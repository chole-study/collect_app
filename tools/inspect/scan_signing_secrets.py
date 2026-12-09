"""Scan a directory tree and/or a zip for signing keys / keystores (read-only).

Usage: python scan_signing_secrets.py <dir> [--zip <zipfile>]
Never prints secret material; only paths, marker names and counts.
"""
import os
import re
import sys
import zipfile
import hashlib

NAME_RE = re.compile(r"\.(jks|keystore|p12|pfx|pk8|pem|key|der|bks|jceks|p7b|csr)$|keystore|signing|apksigner|jarsigner|private", re.I)
MARKERS = [
    b"-----BEGIN PRIVATE KEY", b"-----BEGIN RSA PRIVATE KEY", b"-----BEGIN EC PRIVATE KEY",
    b"-----BEGIN ENCRYPTED PRIVATE KEY", b"-----BEGIN OPENSSH PRIVATE KEY", b"-----BEGIN DSA PRIVATE KEY",
    b"storePassword", b"keyPassword", b"storepass", b"keypass", b"keyAlias", b"storeFile",
    b"apksigner", b"jarsigner", b"keytool", b"keystore.properties", b"signingConfig",
]
MAGICS = {b"\xfe\xed\xfe\xed": "JKS", b"\xce\xce\xce\xce": "JCEKS"}
TEXT_EXT = {".py", ".cmd", ".ps1", ".bat", ".sh", ".json", ".md", ".txt", ".html", ".tsv", ".properties", ".gradle", ".cfg", ".ini", ".yml", ".yaml", ".toml", ".pem", ".key"}


def scan_bytes(label, data, hits):
    for m in MARKERS:
        n = data.count(m)
        if n:
            hits.append((label, m.decode(), n))
    if data[:4] in MAGICS:
        hits.append((label, "magic:" + MAGICS[data[:4]], 1))


def scan_stream(label, fobj, size, hits, chunk=64 << 20):
    head = fobj.read(4)
    if head in MAGICS:
        hits.append((label, "magic:" + MAGICS[head], 1))
    fobj.seek(0)
    counts = {}
    tail = b""
    while True:
        b = fobj.read(chunk)
        if not b:
            break
        buf = tail + b
        for m in MARKERS:
            counts[m] = counts.get(m, 0) + buf.count(m)
        tail = buf[-64:]
    for m, n in counts.items():
        if n:
            hits.append((label, m.decode(), n))


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    root = sys.argv[1]
    zpath = sys.argv[sys.argv.index("--zip") + 1] if "--zip" in sys.argv else None
    name_hits, content_hits, inner_hits = [], [], []
    nfiles = 0
    for dp, dn, fn in os.walk(root):
        for f in fn:
            p = os.path.join(dp, f)
            rel = os.path.relpath(p, root)
            nfiles += 1
            if NAME_RE.search(f):
                name_hits.append(rel)
            try:
                with open(p, "rb") as fh:
                    scan_stream(rel, fh, os.path.getsize(p), content_hits)
            except Exception as e:
                print("ERR", rel, e)
            if f.lower().endswith(".apk"):
                try:
                    with zipfile.ZipFile(p) as z:
                        for zi in z.infolist():
                            if NAME_RE.search(zi.filename) and not zi.filename.startswith("res/"):
                                inner_hits.append((rel, zi.filename, "name"))
                            if re.search(r"META-INF/.*\.(RSA|DSA|EC)$", zi.filename):
                                inner_hits.append((rel, zi.filename, "v1 cert block (public)"))
                except Exception as e:
                    print("ERR apk", rel, e)
    print("files scanned in dir:", nfiles)
    print("\n== filename/extension hits ==")
    for h in name_hits:
        print(" ", h)
    print("\n== content marker hits (path, marker, count) ==")
    for h in content_hits:
        print(" ", h)
    print("\n== inside APK entries ==")
    for h in inner_hits:
        print(" ", h)

    if zpath:
        zhits, zname = [], []
        with zipfile.ZipFile(zpath) as z:
            infos = z.infolist()
            print("\nzip entries:", len(infos))
            for zi in infos:
                if zi.is_dir():
                    continue
                if NAME_RE.search(zi.filename):
                    zname.append(zi.filename)
                # stream scan without seek support: read in chunks
                with z.open(zi) as fh:
                    head = fh.read(4)
                    if head in MAGICS:
                        zhits.append((zi.filename, "magic:" + MAGICS[head], 1))
                    counts = {}
                    tail = b""
                    data = head
                    while data:
                        buf = tail + data
                        for m in MARKERS:
                            counts[m] = counts.get(m, 0) + buf.count(m)
                        tail = buf[-64:]
                        data = fh.read(32 << 20)
                    for m, n in counts.items():
                        if n:
                            zhits.append((zi.filename, m.decode(), n))
        print("\n== ZIP filename hits ==")
        for h in zname:
            print(" ", h)
        print("\n== ZIP content marker hits ==")
        for h in zhits:
            print(" ", h)
    return 0


if __name__ == "__main__":
    sys.exit(main())
