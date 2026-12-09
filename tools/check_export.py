#!/usr/bin/env python3
"""校验 RingCollect 导出包（D13 / PRD §8）。

用法::

    python tools/check_export.py export.zip
    python tools/check_export.py export.rce --key-b64 <研究密钥(URL-safe base64)>   # 需要 pip install cryptography

检查项：
  1. manifest.json 的 files 逐个文件 sha256 校验；
  2. 必备文件齐全（缺数据流时表头文件也必须在）；
  3. layout_version >= 2：sessions/index.csv 行数与 manifest.sessions 一致；每个会话目录文件齐全；
     slice_manifest.json 里每个流的行数与对应 CSV 实际行数一致；night_index.csv 存在；
  4. 附件：labels/attachments.csv 里每个有 zip_path 的附件，字节数、SHA-256 与文件一致，是 JPEG，且不含 EXIF/GPS；
  5. 会话覆盖报告（每个会话：自研戒指心率行数、会话内行数、覆盖率）。
退出码 0 = 通过。输出里不打印任何密钥或被试个人数据。
"""
from __future__ import annotations

import argparse
import base64
import csv
import hashlib
import io
import json
import sys
import tempfile
import zipfile
from dataclasses import dataclass, field
from pathlib import Path

REQUIRED = [
    "manifest.json",
    "samples_all.csv",
    "sync_sessions.csv",
    "oura/capture/manifest.tsv",
]

REQUIRED_V2 = [
    "sessions/index.csv",
    "sessions/night_index.csv",
    "labels/period.csv",
    "labels/period_daily.csv",
    "labels/lh_test.csv",
    "labels/not_tested.csv",
    "labels/not_worn.csv",
    "labels/sleep_diary.csv",
    "labels/attachments.csv",
]

SESSION_FILES = [
    "session.json",
    "slice_manifest.json",
    "clock_sync.csv",
    "labels.csv",
    "own_ring/hr.csv",
    "own_ring/hr_1hz.csv",
    "own_ring/ibi.csv",
    "own_ring/skin_temp.csv",
    "own_ring/motion_features.csv",
    "own_ring/steps.csv",
    "own_ring/wear_events.csv",
    "own_ring/ring_session_marks.csv",
    "own_ring/acc_raw.csv",
    "own_ring/waveform_refs.csv",
    "oura/hr_ibi.csv",
    "oura/temperature.csv",
    "oura/motion.csv",
    "oura/sleep_stage.csv",
    "oura/steps.csv",
]


@dataclass
class Report:
    ok: bool = True
    missing_paths: list[str] = field(default_factory=list)
    sha_mismatch: list[str] = field(default_factory=list)
    manifest_issues: list[str] = field(default_factory=list)
    session_issues: list[str] = field(default_factory=list)
    attachment_issues: list[str] = field(default_factory=list)
    time_range: dict[str, str] = field(default_factory=dict)
    sessions_table: list[dict] = field(default_factory=list)

    def fail(self, msg: str) -> None:
        self.ok = False
        self.manifest_issues.append(msg)

    def session_fail(self, msg: str) -> None:
        self.ok = False
        self.session_issues.append(msg)

    def attachment_fail(self, msg: str) -> None:
        self.ok = False
        self.attachment_issues.append(msg)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def rows_of(blob: bytes) -> list[list[str]]:
    text = blob.decode("utf-8-sig")
    return list(csv.reader(io.StringIO(text)))


def data_row_count(blob: bytes) -> int:
    rows = rows_of(blob)
    return max(len(rows) - 1, 0)


def has_exif(jpeg: bytes) -> bool:
    """重新编码后的试纸照片不应带任何 APP1(Exif/XMP)、GPS 字段。"""
    if b"Exif\x00\x00" in jpeg[:4096] or b"http://ns.adobe.com/xap" in jpeg[:4096]:
        return True
    return b"GPS" in jpeg[:4096]


def check_attachments(zf: zipfile.ZipFile, names: set[str], rep: Report) -> None:
    if "labels/attachments.csv" not in names:
        return
    rows = rows_of(zf.read("labels/attachments.csv"))
    if not rows:
        return
    header = rows[0]
    for need in ("attachment_id", "sha256", "bytes", "exif_stripped"):
        if need not in header:
            rep.attachment_fail(f"attachments.csv 缺列 {need}")
            return
    idx = {name: i for i, name in enumerate(header)}
    for row in rows[1:]:
        if not row:
            continue
        att_id = row[idx["attachment_id"]]
        if row[idx["exif_stripped"]] != "true":
            rep.attachment_fail(f"附件 {att_id} 的 exif_stripped 不是 true")
        path = row[idx["zip_path"]] if "zip_path" in idx and idx["zip_path"] < len(row) else ""
        if not path:
            continue  # 文件已按保留期清理或被删除，行保留
        if path not in names:
            rep.attachment_fail(f"附件 {att_id} 的文件缺失：{path}")
            continue
        blob = zf.read(path)
        if sha256_bytes(blob) != row[idx["sha256"]]:
            rep.attachment_fail(f"附件 {att_id} SHA-256 与记录不一致")
        if str(len(blob)) != row[idx["bytes"]]:
            rep.attachment_fail(f"附件 {att_id} 字节数与记录不一致")
        if not blob.startswith(b"\xff\xd8"):
            rep.attachment_fail(f"附件 {att_id} 不是 JPEG")
        if has_exif(blob):
            rep.attachment_fail(f"附件 {att_id} 含 EXIF/XMP/GPS 元数据")


def check_sessions(zf: zipfile.ZipFile, names: set[str], manifest: dict, rep: Report) -> None:
    for req in REQUIRED_V2:
        if req not in names:
            rep.missing_paths.append(req)
            rep.ok = False
    if "sessions/index.csv" not in names:
        return
    index_rows = rows_of(zf.read("sessions/index.csv"))
    n_index = max(len(index_rows) - 1, 0)
    docs = manifest.get("sessions", [])
    if n_index != len(docs):
        rep.session_fail(f"sessions/index.csv 有 {n_index} 行，manifest.sessions 有 {len(docs)} 条")
    header = index_rows[0] if index_rows else []
    for need in ("session_id", "kind", "start_utc", "end_utc", "status", "session_dir"):
        if need not in header:
            rep.session_fail(f"sessions/index.csv 缺列 {need}")
    index_ids = {r[header.index("session_id")] for r in index_rows[1:]} if "session_id" in header else set()

    for doc in docs:
        d = doc["dir"]
        if doc["session_id"] not in index_ids:
            rep.session_fail(f"{d}: 不在 index.csv 里")
        for f in SESSION_FILES:
            if f"{d}/{f}" not in names:
                rep.missing_paths.append(f"{d}/{f}")
                rep.ok = False
        slice_path = f"{d}/slice_manifest.json"
        if slice_path not in names:
            continue
        sl = json.loads(zf.read(slice_path).decode("utf-8"))
        if sl.get("session_id") != doc["session_id"]:
            rep.session_fail(f"{d}: slice_manifest 的 session_id 不一致")
        own_hr = {"rows": 0, "in": 0, "coverage": None}
        for rel, stat in sl.get("streams", {}).items():
            p = f"{d}/{rel}"
            if p not in names:
                rep.session_fail(f"{d}: slice_manifest 列出的 {rel} 不在包里")
                continue
            actual = data_row_count(zf.read(p))
            if actual != stat["rows"]:
                rep.session_fail(f"{d}/{rel}: 行数 {actual} != slice_manifest 的 {stat['rows']}")
            if rel == "own_ring/hr.csv":
                own_hr = {"rows": actual, "in": stat["rows_in_session"], "coverage": stat.get("coverage_pct")}
        rep.sessions_table.append(
            {
                "dir": d,
                "kind": doc["kind"],
                "status": doc["status"],
                "pad_s": doc["pad_s"],
                "own_hr_rows": own_hr["rows"],
                "own_hr_in_session": own_hr["in"],
                "own_hr_coverage_pct": own_hr["coverage"],
            }
        )


def check_zip(zf: zipfile.ZipFile) -> Report:
    rep = Report()
    names = set(zf.namelist())
    for req in REQUIRED:
        if req not in names:
            rep.missing_paths.append(req)
            rep.ok = False
    if "manifest.json" not in names:
        return rep
    manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
    rep.time_range = manifest.get("range") or {}
    for key in ("timezone", "devices", "coverage", "oura_capture", "files"):
        if key not in manifest:
            rep.fail(f"manifest missing {key}")
    file_index = {f["path"]: f for f in manifest.get("files", [])}
    for arc, meta in file_index.items():
        if arc not in names:
            rep.missing_paths.append(arc)
            rep.ok = False
            continue
        blob = zf.read(arc)
        if sha256_bytes(blob) != meta.get("sha256"):
            rep.sha_mismatch.append(arc)
            rep.ok = False
    if manifest.get("layout_version", 1) >= 2:
        check_sessions(zf, names, manifest, rep)
        check_attachments(zf, names, rep)
    return rep


def open_package(path: Path, key_b64: str | None) -> tuple[zipfile.ZipFile, Path | None]:
    if path.suffix.lower() != ".rce":
        return zipfile.ZipFile(path), None
    if not key_b64:
        raise SystemExit("加密包 (.rce) 需要 --key-b64（研究密钥）")
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    except ImportError:  # pragma: no cover
        raise SystemExit("解密需要 `pip install cryptography`")
    raw = path.read_bytes()
    if raw[:3] != b"RCE" or raw[3] != 1:
        raise SystemExit("不是 RCE v1 文件")
    nonce, body = raw[4:16], raw[16:]
    pad = "=" * (-len(key_b64) % 4)
    key = base64.urlsafe_b64decode(key_b64 + pad)
    plain = AESGCM(key).decrypt(nonce, body, None)
    tmp = tempfile.TemporaryFile()
    tmp.write(plain)
    tmp.seek(0)
    return zipfile.ZipFile(tmp), None


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("package", type=Path, help=".zip（测试包）或 .rce（加密包）")
    p.add_argument("--key-b64", help="研究密钥（URL-safe base64），仅解密 .rce 用，不会被打印")
    args = p.parse_args()
    zf, _ = open_package(args.package, args.key_b64)
    with zf:
        rep = check_zip(zf)
    if rep.missing_paths:
        print("MISSING:", *rep.missing_paths, sep="\n  ")
    if rep.sha_mismatch:
        print("SHA256_MISMATCH:", *rep.sha_mismatch, sep="\n  ")
    if rep.manifest_issues:
        print("MANIFEST:", *rep.manifest_issues, sep="\n  ")
    if rep.session_issues:
        print("SESSIONS:", *rep.session_issues, sep="\n  ")
    if rep.attachment_issues:
        print("ATTACHMENTS:", *rep.attachment_issues, sep="\n  ")
    print("TIME_RANGE:", rep.time_range)
    if rep.sessions_table:
        print("SESSION_COVERAGE:")
        for r in rep.sessions_table:
            print(
                f"  {r['dir']} {r['kind']} {r['status']} pad={r['pad_s']}s "
                f"own_hr={r['own_hr_rows']} in_session={r['own_hr_in_session']} coverage={r['own_hr_coverage_pct']}"
            )
    print("OK" if rep.ok else "FAIL")
    return 0 if rep.ok else 1


if __name__ == "__main__":
    sys.exit(main())
