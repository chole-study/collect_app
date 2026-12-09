"""读取加密导出包的共用函数。

密钥只在内存里用于解密，任何异常信息都不带回密钥原文。
"""
from __future__ import annotations

import csv
import io
import json
import os
import zipfile
from pathlib import Path

from decrypt_export import load_key

MAGIC = b"RCE"
HEADER_SIZE = 16


class PackageError(Exception):
    """包打不开、缺文件或路径不合法。"""


class SchemaError(PackageError):
    """manifest.schema_version 不是 2。"""


def load_key_file(path: Path) -> bytes:
    if not path.is_file():
        raise PackageError("找不到密钥文件")
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as exc:
        raise PackageError("无法读取密钥文件") from exc
    line = ""
    for raw in text.splitlines():
        stripped = raw.strip()
        if stripped and not stripped.startswith("#"):
            line = stripped
            break
    if not line:
        raise PackageError("密钥文件是空的")
    try:
        return load_key(line)
    except ValueError as exc:
        raise PackageError("密钥文件内容不是 32 字节的 base64url 密钥") from exc


def decrypt_rce_to_bytes(blob: bytes, key: bytes) -> bytes:
    if len(key) != 32:
        raise PackageError("密钥长度不正确")
    if len(blob) < HEADER_SIZE or blob[:3] != MAGIC or blob[3] != 1:
        raise PackageError("不是 RCE v1 文件")
    nonce, body = blob[4:HEADER_SIZE], blob[HEADER_SIZE:]
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    except ImportError as exc:  # pragma: no cover
        raise PackageError("解密需要 pip install cryptography") from exc
    try:
        return AESGCM(key).decrypt(nonce, body, None)
    except Exception as exc:
        raise PackageError("解密失败（密钥或文件不正确）") from exc


def open_package(path: Path, key: bytes | None) -> zipfile.ZipFile:
    suffix = path.suffix.lower()
    if suffix == ".rce":
        if key is None:
            raise PackageError("加密包需要 --key-file")
        if not path.is_file():
            raise PackageError("找不到导出包")
        plain = decrypt_rce_to_bytes(path.read_bytes(), key)
        return zipfile.ZipFile(io.BytesIO(plain))
    if suffix == ".zip":
        if not path.is_file():
            raise PackageError("找不到导出包")
        return zipfile.ZipFile(path)
    raise PackageError("只接受 .rce 或 .zip")


def read_manifest(zf: zipfile.ZipFile) -> dict:
    try:
        raw = zf.read("manifest.json")
    except KeyError as exc:
        raise PackageError("缺少 manifest.json") from exc
    try:
        manifest = json.loads(raw.decode("utf-8-sig"))
    except json.JSONDecodeError as exc:
        raise PackageError("manifest.json 不是合法 JSON") from exc
    if not isinstance(manifest, dict):
        raise PackageError("manifest.json 必须是对象")
    return manifest


def assert_schema_v2(manifest: dict) -> None:
    version = manifest.get("schema_version")
    if version != 2 and version != "2":
        raise SchemaError(f"只支持 schema_version=2，当前为 {version!r}")


def safe_member(name: str) -> str:
    parts = [part for part in name.replace("\\", "/").split("/") if part and part != "."]
    if not parts or any(part == ".." for part in parts):
        raise PackageError("导出包路径不合法")
    return "/".join(parts)


def member_bytes(zf: zipfile.ZipFile, name: str) -> bytes | None:
    arc = safe_member(name)
    if arc not in zf.namelist():
        return None
    return zf.read(arc)


def _duplicate_header_names(header: list[str]) -> list[str]:
    seen: set[str] = set()
    duplicates: list[str] = []
    for name in header:
        if name in seen:
            if name not in duplicates:
                duplicates.append(name)
        else:
            seen.add(name)
    return duplicates


def read_csv_table(data: bytes) -> list[list[str]]:
    """按单元格读取。重复表头或行宽不等直接拒绝，不折叠、不补空、不丢掉单元格。"""
    text = data.decode("utf-8-sig")
    rows = [list(row) for row in csv.reader(io.StringIO(text))]
    if not rows:
        return []
    header = rows[0]
    duplicates = _duplicate_header_names(header)
    if duplicates:
        raise PackageError("CSV 表头重复：" + "、".join(duplicates))
    width = len(header)
    for record, raw in enumerate(rows[1:], start=2):
        if len(raw) != width:
            raise PackageError(
                f"CSV 第 {record} 行列数与表头不一致（表头 {width} 列，该行 {len(raw)} 列）"
            )
    return rows


def rows_by_unique_id(rows: list[dict[str, str]], column: str) -> dict[str, dict[str, str]]:
    """同一非空 ID 只保留一行。出现两次就拒绝，不用后一行盖住前一行。"""
    found: dict[str, dict[str, str]] = {}
    for row in rows:
        key = row.get(column, "").strip()
        if not key:
            continue
        if key in found:
            raise PackageError(f"CSV 重复 ID（{column}）：{key}")
        found[key] = row
    return found


def encode_csv_table(rows: list[list[str]]) -> bytes:
    buffer = io.StringIO()
    csv.writer(buffer, lineterminator="\n").writerows(rows)
    return ("\ufeff" + buffer.getvalue()).encode("utf-8")


def read_csv(data: bytes) -> tuple[list[str], list[dict[str, str]]]:
    table = read_csv_table(data)
    if not table:
        return [], []
    header = table[0]
    rows: list[dict[str, str]] = []
    for raw in table[1:]:
        if all(not cell.strip() for cell in raw):
            continue
        rows.append(dict(zip(header, raw)))
    return header, rows


def read_csv_member(zf: zipfile.ZipFile, name: str) -> tuple[list[str], list[dict[str, str]]]:
    blob = member_bytes(zf, name)
    if blob is None:
        return [], []
    return read_csv(blob)


def confine(root: Path, path: Path) -> Path:
    """解析后的路径必须位于 root 内。拒绝盘符、分隔符和 ..。"""
    root_resolved = root.resolve()
    if path.is_absolute():
        try:
            relative = path.resolve().relative_to(root_resolved)
        except ValueError as exc:
            raise PackageError("输出路径超出输出目录") from exc
    else:
        if path.anchor:
            raise PackageError("输出路径不合法")
        relative = path
    parts = relative.parts
    if not parts:
        raise PackageError("输出路径不合法")
    for part in parts:
        if part in {".", ".."} or any(char in part for char in "\\/:") or part.endswith((" ", ".")):
            raise PackageError("输出路径不合法")
    target = root_resolved.joinpath(*parts).resolve()
    if root_resolved != target and root_resolved not in target.parents:
        raise PackageError("输出路径超出输出目录")
    prefix = os.path.normcase(str(root_resolved) + os.sep)
    folded = os.path.normcase(str(target))
    if not folded.startswith(prefix):
        raise PackageError("输出路径超出输出目录")
    return target


def reject_output_collisions(relatives: list[str]) -> None:
    seen: dict[str, str] = {}
    for relative in relatives:
        key = os.path.normcase(relative.replace("\\", "/"))
        previous = seen.get(key)
        if previous is not None:
            raise PackageError(f"输出路径碰撞：{previous} 与 {relative}")
        seen[key] = relative


def assert_outputs_inside(root: Path, relatives: list[str]) -> None:
    reject_output_collisions(relatives)
    for relative in relatives:
        confine(root, Path(relative))


def write_csv(path: Path, header: list[str], rows: list[dict[str, str]], *, root: Path | None = None) -> None:
    if root is not None:
        path = confine(root, path)
    elif any(part == ".." for part in path.parts):
        raise PackageError("输出路径不合法")
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=header, lineterminator="\n", extrasaction="ignore")
        writer.writeheader()
        for row in rows:
            writer.writerow({key: row.get(key, "") for key in header})


def reject_inline_key(argv: list[str]) -> None:
    """命令行上如果带了密钥，拒绝并避免 argparse 把密钥回显到终端。"""
    banned = {"--key", "--key-b64"}
    for arg in argv:
        name = arg.split("=", 1)[0]
        if name in banned:
            raise PackageError("不接受命令行上的密钥，请使用 --key-file")


def ensure_empty_dir(path: Path, *, overwrite: bool = False) -> None:
    if path.exists():
        if not path.is_dir():
            raise PackageError("输出路径不是目录")
        if any(path.iterdir()) and not overwrite:
            raise PackageError("输出目录已存在且非空")
    path.mkdir(parents=True, exist_ok=True)
