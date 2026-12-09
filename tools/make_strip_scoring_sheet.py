#!/usr/bin/env python3
"""从导出包抽出试纸照片，生成双人盲评表。

评分表只有随机文件名和空的评分列。被试编号、日期、自判读只写入对照表。
随机顺序由 --seed 决定，同一种子可复现。密钥只从 --key-file 读取，不会打印。
跨包按照片 SHA-256 去重；同一内容只占一行评分，对照表记下全部来源包。
"""
from __future__ import annotations

import argparse
import hashlib
import secrets
import sys
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from random import Random

from export_pkg import (
    PackageError,
    SchemaError,
    assert_schema_v2,
    confine,
    ensure_empty_dir,
    load_key_file,
    member_bytes,
    open_package,
    read_csv_member,
    read_manifest,
    rows_by_unique_id,
    reject_inline_key,
    write_csv,
)

SCORE_COLUMNS = ["阴性", "阳性", "峰值", "无效", "无法判读"]
SHEET_HEADER = ["文件名", *SCORE_COLUMNS]
KEY_HEADER = ["随机文件名", "被试编号", "日期", "原附件ID", "自判读", "sha256", "来源包"]


@dataclass(frozen=True)
class PhotoSource:
    package: str
    participant: str
    local_date: str
    attachment_id: str
    self_read: str


@dataclass
class StripPhoto:
    blob: bytes
    sha256: str
    sources: list[PhotoSource] = field(default_factory=list)


def _live(row: dict[str, str]) -> bool:
    return row.get("deleted", "").strip().lower() != "true"


def _unique(values: list[str]) -> str:
    seen: list[str] = []
    for value in values:
        if value not in seen:
            seen.append(value)
    return " | ".join(seen)


def collect_photos(zf: zipfile.ZipFile, package: str) -> list[StripPhoto]:
    manifest = read_manifest(zf)
    assert_schema_v2(manifest)
    participant = str(manifest.get("participant", ""))
    _, attachments = read_csv_member(zf, "labels/attachments.csv")
    path_by_id = {
        att_id: row.get("zip_path", "").strip().replace("\\", "/")
        for att_id, row in rows_by_unique_id(attachments, "attachment_id").items()
    }
    _, tests = read_csv_member(zf, "labels/lh_test.csv")
    photos: list[StripPhoto] = []
    by_sha: dict[str, StripPhoto] = {}
    seen: set[str] = set()
    for row in tests:
        if not _live(row):
            continue
        if row.get("no_photo", "").strip().lower() == "true":
            continue
        att_id = row.get("attachment_id", "").strip()
        if not att_id or att_id in seen:
            continue
        zip_path = path_by_id.get(att_id, "")
        if not zip_path:
            zip_path = f"labels/attachments/{att_id}.jpg"
        blob = member_bytes(zf, zip_path)
        if blob is None or not blob.startswith(b"\xff\xd8"):
            continue
        seen.add(att_id)
        source = PhotoSource(
            package=package,
            participant=participant,
            local_date=row.get("local_date", ""),
            attachment_id=att_id,
            self_read=row.get("self_read", ""),
        )
        digest = hashlib.sha256(blob).hexdigest()
        existing = by_sha.get(digest)
        if existing is None:
            photo = StripPhoto(blob=blob, sha256=digest, sources=[source])
            by_sha[digest] = photo
            photos.append(photo)
        else:
            existing.sources.append(source)
    photos.sort(key=lambda item: (item.sources[0].participant, item.sources[0].local_date, item.sources[0].attachment_id, item.sha256))
    return photos


def merge_photos(groups: list[list[StripPhoto]]) -> list[StripPhoto]:
    """同一 SHA-256 只保留一份样本。同一被试的同一附件 ID 若内容不同则失败。"""
    by_sha: dict[str, StripPhoto] = {}
    identity_sha: dict[tuple[str, str], str] = {}
    order: list[str] = []
    for group in groups:
        for photo in group:
            for source in photo.sources:
                ident = (source.participant, source.attachment_id)
                previous = identity_sha.get(ident)
                if previous is not None and previous != photo.sha256:
                    raise PackageError(f"不同包里同一附件的内容不一致，已停止生成评分表（附件 {source.attachment_id}）")
                identity_sha[ident] = photo.sha256
            existing = by_sha.get(photo.sha256)
            if existing is None:
                by_sha[photo.sha256] = StripPhoto(blob=photo.blob, sha256=photo.sha256, sources=list(photo.sources))
                order.append(photo.sha256)
            else:
                existing.sources.extend(photo.sources)
    merged = [by_sha[digest] for digest in order]
    merged.sort(key=lambda item: (item.sources[0].participant, item.sources[0].local_date, item.sources[0].attachment_id, item.sha256))
    return merged


def assign_names(photos: list[StripPhoto], seed: int) -> list[tuple[str, StripPhoto]]:
    order = list(photos)
    Random(seed).shuffle(order)
    return [(f"S{index:04d}.jpg", photo) for index, photo in enumerate(order, start=1)]


def write_sheets(assigned: list[tuple[str, StripPhoto]], output: Path) -> None:
    ensure_empty_dir(output)
    root = output.resolve()
    photo_dir = confine(root, Path("photos"))
    photo_dir.mkdir()
    sheet_rows = [{"文件名": name, **{column: "" for column in SCORE_COLUMNS}} for name, _photo in assigned]
    write_csv(root / "评分表_A.csv", SHEET_HEADER, sheet_rows, root=root)
    write_csv(root / "评分表_B.csv", SHEET_HEADER, sheet_rows, root=root)
    key_rows = []
    for name, photo in assigned:
        key_rows.append(
            {
                "随机文件名": name,
                "被试编号": _unique([source.participant for source in photo.sources]),
                "日期": _unique([source.local_date for source in photo.sources]),
                "原附件ID": _unique([source.attachment_id for source in photo.sources]),
                "自判读": _unique([source.self_read for source in photo.sources]),
                "sha256": photo.sha256,
                "来源包": " | ".join(source.package for source in photo.sources),
            }
        )
    write_csv(root / "对照表.csv", KEY_HEADER, key_rows, root=root)
    for name, photo in assigned:
        confine(root, Path("photos") / name).write_bytes(photo.blob)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="生成试纸双人盲评表。密钥只从 --key-file 读取，不会打印。")
    parser.add_argument("packages", nargs="+", type=Path, help="一个或多个 .rce / .zip")
    parser.add_argument("--key-file", type=Path, required=True, help="一行 base64url 研究密钥，不会打印")
    parser.add_argument("-o", "--output", type=Path, required=True)
    parser.add_argument("--seed", type=int, default=None, help="随机重命名的种子；省略时自动生成并打印")
    return parser


def main(argv: list[str] | None = None) -> int:
    raw = list(sys.argv[1:] if argv is None else argv)
    try:
        reject_inline_key(raw)
    except PackageError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    args = build_parser().parse_args(raw)
    seed = secrets.randbits(31) if args.seed is None else args.seed
    try:
        key = load_key_file(args.key_file)
        groups: list[list[StripPhoto]] = []
        for package in args.packages:
            with open_package(package, key) as zf:
                groups.append(collect_photos(zf, str(package)))
        photos = merge_photos(groups)
        write_sheets(assign_names(photos, seed), args.output)
    except SchemaError as exc:
        print(str(exc), file=sys.stderr)
        return 2
    except PackageError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    print(f"photos={len(photos)} seed={seed}")
    print(f"output={args.output}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
