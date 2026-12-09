#!/usr/bin/env python3
"""从 schema_version=2 的导出包提取睡眠、运动和女性记录。

密钥只从 --key-file 读取，不接受命令行明文密钥，也不打印密钥。
配套采集切片在包内目录是 oura/，提取结果写到 companion/。
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections import defaultdict
from datetime import datetime
from pathlib import Path

from export_pkg import (
    PackageError,
    SchemaError,
    assert_outputs_inside,
    assert_schema_v2,
    confine,
    ensure_empty_dir,
    load_key_file,
    member_bytes,
    open_package,
    encode_csv_table,
    read_csv,
    read_csv_member,
    read_csv_table,
    rows_by_unique_id,
    read_manifest,
    reject_inline_key,
    safe_member,
    write_csv,
)

OWN_HEADERS: dict[str, list[str]] = {
    "hr.csv": ["metric", "ts_utc", "ts_local", "hr_bpm", "value2", "quality", "in_session"],
    "spo2.csv": ["metric", "ts_utc", "ts_local", "spo2_pct", "value2", "quality", "in_session"],
    "hr_1hz.csv": ["metric", "ts_utc", "ts_local", "hr_bpm", "value2", "quality", "in_session"],
    "ibi.csv": ["metric", "ts_utc", "ts_local", "ibi_ms", "amplitude", "quality", "in_session"],
    "skin_temp.csv": ["metric", "ts_utc", "ts_local", "temp_c", "value2", "quality", "in_session"],
    "core_temp.csv": ["metric", "ts_utc", "ts_local", "estimated_core_temp_c", "value2", "quality", "in_session"],
    "motion_features.csv": ["metric", "ts_utc", "ts_local", "value", "value2", "quality", "in_session"],
    "steps.csv": ["metric", "ts_utc", "ts_local", "steps", "value2", "quality", "in_session"],
    "step_counter_snapshots.csv": [
        "ts_utc", "ts_local", "cumulative_steps", "cumulative", "source", "extra_json", "in_session",
    ],
    "wear_events.csv": ["metric", "ts_utc", "ts_local", "wear", "value2", "quality", "in_session"],
    "ring_session_marks.csv": [
        "record_seq", "mark_kind", "ring_ts_utc", "user_ts_utc", "session_kind",
        "ring_session_id", "activity_type_id", "end_reason", "flags",
    ],
    "acc_raw.csv": ["ts_utc", "ts_local", "x", "y", "z", "in_session"],
    "waveform_refs.csv": [
        "kind", "file", "bytes", "record_count", "start_utc", "end_utc",
        "byte_offset_start", "byte_offset_end",
    ],
}

COMPANION_HEADERS: dict[str, list[str]] = {
    "hr_ibi.csv": ["metric", "ts_utc", "ts_local", "value", "amplitude", "quality", "in_session"],
    "temperature.csv": ["metric", "ts_utc", "ts_local", "temp_c", "value2", "quality", "in_session"],
    "motion.csv": ["metric", "ts_utc", "ts_local", "value", "value2", "quality", "in_session"],
    "sleep_stage.csv": ["metric", "ts_utc", "ts_local", "stage", "value2", "quality", "in_session"],
    "steps.csv": ["metric", "ts_utc", "ts_local", "steps", "value2", "quality", "in_session"],
}

DIARY_HEADER = [
    "id", "session_id", "night_local_date", "filled_utc", "bed_time_local", "try_sleep_time_local",
    "sol_min", "awakenings_n", "waso_min", "final_wake_time_local", "out_of_bed_time_local",
    "quality_1to5", "caffeine_pm", "alcohol", "note", "source", "deleted",
]
PERIOD_HEADER = [
    "id", "period_start_local_date", "period_end_local_date", "tz_offset_min", "source", "deleted", "updated_utc", "flow",
]
LH_HEADER = ["日期", "自判读", "附件文件名"]
NOT_TESTED_HEADER = ["id", "local_date", "reason", "source", "deleted"]
EXERCISE_HEADER = ["会话", "开始", "结束", "时长_min", "RPE", "目录版本", "来源", "是否短片段"]

EXTRAS = ("session.json", "slice_manifest.json", "clock_sync.csv", "labels.csv")
INDEX_COLUMNS = (
    "session_id", "kind", "session_dir", "start_utc", "end_utc", "status", "start_local",
    "activity_type_id", "name_zh",
)
_SEGMENT = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,200}$")
_BEDTIME = re.compile(r"^(\d{4}-\d{2}-\d{2})(?:[ T]\d{2}:\d{2}:\d{2}(?:\.\d{1,6})?)?$")
_TYPE_ID = re.compile(r"^[0-9]{1,12}$")


def session_prefix(session_dir: str) -> str:
    return safe_member(session_dir if session_dir.startswith("sessions/") else f"sessions/{session_dir}")


def parse_utc(text: str) -> datetime:
    return datetime.fromisoformat(text.replace("Z", "+00:00"))


def duration_min(start: str, end: str) -> str:
    if not start.strip() or not end.strip():
        return ""
    try:
        seconds = (parse_utc(end) - parse_utc(start)).total_seconds()
    except ValueError as exc:
        raise PackageError("会话起止时间不是 ISO 8601") from exc
    if seconds < 0:
        raise PackageError("会话结束时间早于开始时间")
    return str(int(seconds // 60))


def is_short(flags: str) -> bool:
    parts = [part.strip() for part in flags.replace(",", "|").split("|")]
    return "short_duration" in parts


def _safe_filename(name: str) -> str:
    if not name or name in {".", ".."} or any(char in name for char in "\\/:") or name.endswith((" ", ".")):
        raise PackageError("输出文件名不合法")
    return name


def type_filename(type_id: str, name_zh: str) -> str:
    cleaned = "".join(ch if ch.isalnum() or ch in "._-" or "\u4e00" <= ch <= "\u9fff" else "_" for ch in name_zh.strip())
    cleaned = cleaned.strip("._") or "未命名"
    ident = type_id.strip() or "0"
    if not _TYPE_ID.fullmatch(ident):
        raise PackageError("运动类型 ID 不合法")
    return _safe_filename(f"{ident}_{cleaned}.csv")


def parse_bedtime(value: str) -> str:
    text = value.strip()
    match = _BEDTIME.fullmatch(text)
    if not match:
        raise PackageError("包损坏：睡眠开始本地时间必须是 YYYY-MM-DD")
    date = match.group(1)
    try:
        datetime.strptime(date, "%Y-%m-%d")
    except ValueError as exc:
        raise PackageError("包损坏：睡眠开始本地时间必须是 YYYY-MM-DD") from exc
    return date


def session_directory(session_id: str, raw_dir: str) -> str:
    try:
        directory = safe_member(raw_dir)
    except PackageError as exc:
        raise PackageError(f"包损坏：会话目录不合法 {session_id}") from exc
    parts = directory.split("/")
    if len(parts) != 2 or parts[0] != "sessions" or not _SEGMENT.fullmatch(parts[1]):
        raise PackageError(f"包损坏：会话目录不合法 {session_id}")
    return directory


def waveform_relative(value: str) -> str:
    text = value.strip().replace("\\", "/")
    if not text or text.startswith("/") or ":" in text:
        raise PackageError("包损坏：波形路径不合法")
    parts = text.split("/")
    if any(not _SEGMENT.fullmatch(part) for part in parts):
        raise PackageError("包损坏：波形路径不合法")
    return "/".join(parts)


def _join(parts: list[str]) -> str:
    return "/".join(parts)


def session_folder(kind: str, basename: str, date: str) -> list[str]:
    if kind == "SLEEP":
        return ["sleep", date, basename]
    if kind == "EXERCISE":
        return ["exercise", "segments", basename]
    return ["other", basename]


def session_outputs(folder: list[str], *, diary: bool) -> list[str]:
    rels = [_join(folder + [name]) for name in EXTRAS]
    if diary:
        rels.append(_join(folder + ["sleep_diary.csv"]))
    rels.extend(_join(folder + ["own_ring", name]) for name in OWN_HEADERS)
    rels.extend(_join(folder + ["companion", name]) for name in COMPANION_HEADERS)
    return rels


def output_file(root: Path, *parts: str) -> Path:
    target = confine(root, Path(*parts))
    target.parent.mkdir(parents=True, exist_ok=True)
    return target


def live(row: dict[str, str]) -> bool:
    return row.get("deleted", "").strip().lower() != "true"


def attachment_names(zf) -> dict[str, str]:
    _, rows = read_csv_member(zf, "labels/attachments.csv")
    found: dict[str, str] = {}
    for row in rows_by_unique_id(rows, "attachment_id").values():
        att_id = row.get("attachment_id", "").strip()
        zip_path = row.get("zip_path", "").strip().replace("\\", "/")
        if not att_id or not zip_path:
            continue
        found[att_id] = Path(zip_path).name
    return found


def exercise_row(row: dict[str, str], basename: str, rpe_by_session: dict[str, str]) -> dict[str, str]:
    rpe = row.get("rpe", "").strip() or rpe_by_session.get(row.get("session_id", ""), "")
    return {
        "会话": basename,
        "开始": row.get("start_utc", ""),
        "结束": row.get("end_utc", ""),
        "时长_min": duration_min(row.get("start_utc", ""), row.get("end_utc", "")),
        "RPE": rpe,
        "目录版本": row.get("catalog_version", ""),
        "来源": row.get("source_start", ""),
        "是否短片段": "是" if is_short(row.get("flags", "")) else "否",
    }


def prepare_extract(zf) -> dict:
    manifest = read_manifest(zf)
    assert_schema_v2(manifest)
    index_header, index_rows = read_csv_member(zf, "sessions/index.csv")
    if not index_header and member_bytes(zf, "sessions/index.csv") is None:
        raise PackageError("缺少 sessions/index.csv")
    missing_columns = [name for name in INDEX_COLUMNS if name not in index_header]
    if index_header and missing_columns:
        raise PackageError("包损坏：sessions/index.csv 缺少列 " + ", ".join(missing_columns))

    sessions_field = manifest.get("sessions", [])
    if not isinstance(sessions_field, list):
        raise PackageError("包损坏：manifest.sessions 不是数组")

    manifest_map: dict[str, tuple[str, str]] = {}
    for item in sessions_field:
        if not isinstance(item, dict):
            raise PackageError("包损坏：manifest.sessions 条目不是对象")
        session_id = str(item.get("session_id", "")).strip()
        raw_dir = str(item.get("dir", "")).strip()
        kind = str(item.get("kind", "")).strip().upper()
        if not session_id or not raw_dir:
            raise PackageError("包损坏：manifest.sessions 缺少 session_id 或 dir")
        if session_id in manifest_map:
            raise PackageError(f"包损坏：manifest.sessions 重复 {session_id}")
        manifest_map[session_id] = (session_directory(session_id, raw_dir), kind)

    index_map: dict[str, tuple[str, str, dict[str, str]]] = {}
    for row in index_rows:
        session_id = row.get("session_id", "").strip()
        raw_dir = row.get("session_dir", "").strip()
        kind = row.get("kind", "").strip().upper()
        if not session_id or not raw_dir:
            raise PackageError("包损坏：index 缺少 session_id 或 session_dir")
        if session_id in index_map:
            raise PackageError(f"包损坏：sessions/index.csv 重复 {session_id}")
        index_map[session_id] = (session_directory(session_id, raw_dir), kind, row)

    only_manifest = sorted(set(manifest_map) - set(index_map))
    only_index = sorted(set(index_map) - set(manifest_map))
    mismatched: list[str] = []
    for session_id in sorted(set(manifest_map) & set(index_map)):
        manifest_dir, manifest_kind = manifest_map[session_id]
        index_dir, index_kind, _row = index_map[session_id]
        if manifest_dir != index_dir or not manifest_kind or not index_kind or manifest_kind != index_kind:
            mismatched.append(session_id)
    names = set(zf.namelist())
    missing_dirs = []
    for session_id, (directory, _kind, _row) in index_map.items():
        prefix = directory + "/"
        if not any(name.startswith(prefix) for name in names):
            missing_dirs.append(session_id)
    listed_dirs = {item[0] for item in manifest_map.values()} | {item[0] for item in index_map.values()}
    present_dirs = set()
    for name in names:
        parts = name.split("/")
        if len(parts) < 3 or parts[0] != "sessions" or not _SEGMENT.fullmatch(parts[1]):
            continue
        present_dirs.add("sessions/" + parts[1])
    unlisted = sorted(present_dirs - listed_dirs)
    identity_mismatch = []
    for session_id, (directory, _kind, _row) in index_map.items():
        blob = member_bytes(zf, f"{directory}/session.json")
        if blob is None:
            continue
        try:
            payload = json.loads(blob.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise PackageError(f"包损坏：session.json 无法解析 {session_id}") from exc
        session = payload.get("session") if isinstance(payload, dict) else None
        json_id = str(session.get("session_id", "")).strip() if isinstance(session, dict) else ""
        if json_id != session_id:
            identity_mismatch.append(session_id)
    if only_manifest or only_index or mismatched or missing_dirs or unlisted or identity_mismatch:
        details = []
        if only_manifest:
            details.append("仅 manifest 有 " + ", ".join(only_manifest))
        if only_index:
            details.append("仅 index 有 " + ", ".join(only_index))
        if mismatched:
            details.append("目录或类型不一致 " + ", ".join(mismatched))
        if missing_dirs:
            details.append("目录缺失 " + ", ".join(sorted(missing_dirs)))
        if unlisted:
            details.append("两份清单都没有 " + ", ".join(unlisted))
        if identity_mismatch:
            details.append("session.json 身份不一致 " + ", ".join(identity_mismatch))
        raise PackageError("包损坏：manifest、index 与会话目录不一致：" + "；".join(details))

    warnings: list[str] = []
    bins: list[str] = []
    seen_bins: set[str] = set()
    planned_sessions: list[dict] = []
    paths: list[str] = []
    for session_id, (directory, kind, row) in index_map.items():
        basename = directory.split("/")[-1]
        date = parse_bedtime(row.get("start_local", "")) if kind == "SLEEP" else ""
        folder = session_folder(kind, basename, date)
        paths.extend(session_outputs(folder, diary=kind == "SLEEP"))
        for source_dir, headers in (("own_ring", OWN_HEADERS), ("oura", COMPANION_HEADERS)):
            for filename, _header in headers.items():
                arc = f"{directory}/{source_dir}/{filename}"
                blob = member_bytes(zf, arc)
                if blob is None:
                    warnings.append(f"警告：缺少数据流 {arc}，只写表头")
                    continue
                if source_dir == "own_ring" and filename == "waveform_refs.csv":
                    _header_row, ref_rows = read_csv(blob)
                    for ref in ref_rows:
                        relative = waveform_relative(ref.get("file", ""))
                        if member_bytes(zf, relative) is None:
                            raise PackageError(f"包损坏：波形引用缺失 {relative}")
                        if relative not in seen_bins:
                            seen_bins.add(relative)
                            bins.append(relative)
        planned_sessions.append(
            {"row": row, "kind": kind, "basename": basename, "date": date, "prefix": directory}
        )

    rpe_rows = read_csv_member(zf, "labels/exercise_rpe.csv")[1]
    # session_id 是业务关联键，不是含历史的主键。导出保留软删除 RPE，
    # 唯一性和取值都只看未删除行；没有有效行时 RPE 为空。
    live_rpe_rows = [row for row in rpe_rows if live(row)]
    rows_by_unique_id(live_rpe_rows, "session_id")
    rpe_by_session = {
        row.get("session_id", ""): row.get("rpe", "")
        for row in live_rpe_rows
    }
    grouped: dict[tuple[str, str], list[dict[str, str]]] = defaultdict(list)
    for item in planned_sessions:
        if item["kind"] != "EXERCISE":
            continue
        row = item["row"]
        grouped[(row.get("activity_type_id", "").strip(), row.get("name_zh", "").strip())].append(
            exercise_row(row, item["basename"], rpe_by_session)
        )
    exercise_tables: list[tuple[str, list[dict[str, str]]]] = []
    for key, group_rows in sorted(grouped.items(), key=lambda item: (item[0][0], item[0][1])):
        group_rows.sort(key=lambda item: item["开始"])
        filename = type_filename(key[0], key[1])
        exercise_tables.append((filename, group_rows))
        paths.append(_join(["exercise", "by_type", filename]))
    paths.extend(bins)
    paths.extend(["cycle/period.csv", "cycle/lh_test.csv", "cycle/not_tested.csv"])
    counts = {
        "sleep": sum(item["kind"] == "SLEEP" for item in planned_sessions),
        "exercise": sum(item["kind"] == "EXERCISE" for item in planned_sessions),
        "other": sum(item["kind"] not in {"SLEEP", "EXERCISE"} for item in planned_sessions),
    }
    return {
        "sessions": planned_sessions,
        "exercise_tables": exercise_tables,
        "warnings": warnings,
        "bins": bins,
        "paths": paths,
        "counts": counts,
    }


def canonical_waveform_refs(blob: bytes) -> bytes | None:
    """只改写不规范的 file 单元格。其余单元格保持原值；无需改写时返回 None。"""
    rows = read_csv_table(blob)
    if not rows or "file" not in rows[0]:
        return None
    file_at = rows[0].index("file")
    changed = False
    rewritten = [list(rows[0])]
    for raw in rows[1:]:
        row = list(raw)
        if file_at < len(row) and row[file_at].strip():
            canonical = waveform_relative(row[file_at])
            if canonical != row[file_at]:
                row[file_at] = canonical
                changed = True
        rewritten.append(row)
    if not changed:
        return None
    return encode_csv_table(rewritten)


def copy_streams(zf, prefix: str, root: Path, folder: list[str], source_dir: str, dest_dir: str, headers: dict[str, list[str]]) -> None:
    for filename, header in headers.items():
        blob = member_bytes(zf, f"{prefix}/{source_dir}/{filename}")
        target = output_file(root, *folder, dest_dir, filename)
        if blob is None:
            write_csv(target, header, [], root=root)
            continue
        if filename == "waveform_refs.csv":
            rewritten = canonical_waveform_refs(blob)
            if rewritten is not None:
                target.write_bytes(rewritten)
                continue
        target.write_bytes(blob)


def copy_extras(zf, prefix: str, root: Path, folder: list[str], index_row: dict[str, str]) -> None:
    copied_session = False
    for name in EXTRAS:
        blob = member_bytes(zf, f"{prefix}/{name}")
        if blob is None:
            continue
        output_file(root, *folder, name).write_bytes(blob)
        if name == "session.json":
            copied_session = True
    if not copied_session:
        payload = {"layout_version": 2, "session": index_row}
        target = output_file(root, *folder, "session.json")
        target.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def extract_package(zf, output: Path, *, overwrite: bool = False) -> dict[str, object]:
    prepared = prepare_extract(zf)
    diary_header, diary_rows = read_csv_member(zf, "labels/sleep_diary.csv")
    if not diary_header:
        diary_header = DIARY_HEADER
    names = attachment_names(zf)
    period_header, period_rows = read_csv_member(zf, "labels/period.csv")
    _, lh_rows = read_csv_member(zf, "labels/lh_test.csv")
    not_header, not_rows = read_csv_member(zf, "labels/not_tested.csv")
    assert_outputs_inside(output, prepared["paths"])
    ensure_empty_dir(output, overwrite=overwrite)
    root = output.resolve()
    for item in prepared["sessions"]:
        folder = session_folder(item["kind"], item["basename"], item["date"])
        if item["kind"] == "SLEEP":
            matched = [
                diary for diary in diary_rows
                if diary.get("session_id", "") == item["row"].get("session_id", "") and live(diary)
            ]
            write_csv(output_file(root, *folder, "sleep_diary.csv"), diary_header, matched, root=root)
        copy_extras(zf, item["prefix"], root, folder, item["row"])
        copy_streams(zf, item["prefix"], root, folder, "own_ring", "own_ring", OWN_HEADERS)
        copy_streams(zf, item["prefix"], root, folder, "oura", "companion", COMPANION_HEADERS)
    for filename, rows in prepared["exercise_tables"]:
        write_csv(output_file(root, "exercise", "by_type", filename), EXERCISE_HEADER, rows, root=root)
    for relative in prepared["bins"]:
        blob = member_bytes(zf, relative)
        if blob is None:
            raise PackageError(f"包损坏：波形引用缺失 {relative}")
        output_file(root, *relative.split("/")).write_bytes(blob)

    write_csv(output_file(root, "cycle", "period.csv"), period_header or PERIOD_HEADER, period_rows, root=root)
    lh_out = []
    for row in lh_rows:
        if not live(row):
            continue
        att_id = row.get("attachment_id", "").strip()
        lh_out.append(
            {
                "日期": row.get("local_date", ""),
                "自判读": row.get("self_read", ""),
                "附件文件名": names.get(att_id, f"{att_id}.jpg" if att_id else ""),
            }
        )
    write_csv(output_file(root, "cycle", "lh_test.csv"), LH_HEADER, lh_out, root=root)
    write_csv(output_file(root, "cycle", "not_tested.csv"), not_header or NOT_TESTED_HEADER, not_rows, root=root)
    counts = dict(prepared["counts"])
    counts["lh_test"] = len(lh_out)
    counts["period"] = len(period_rows)
    counts["not_tested"] = len(not_rows)
    counts["warnings"] = prepared["warnings"]
    return counts


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="提取睡眠、运动和女性记录。密钥只从 --key-file 读取，不会打印。"
    )
    parser.add_argument("package", type=Path, help="schema_version=2 的 .rce（或已解密的 .zip）")
    parser.add_argument("--key-file", type=Path, required=True, help="一行 base64url 研究密钥，不会打印")
    parser.add_argument("-o", "--output", type=Path, required=True, help="输出目录（必须不存在或为空）")
    parser.add_argument("--overwrite", action="store_true", help="允许输出目录非空；仍拒绝写出该目录之外")
    return parser


def main(argv: list[str] | None = None) -> int:
    raw = list(sys.argv[1:] if argv is None else argv)
    try:
        reject_inline_key(raw)
    except PackageError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    args = build_parser().parse_args(raw)
    try:
        key = load_key_file(args.key_file)
        with open_package(args.package, key) as zf:
            counts = extract_package(zf, args.output, overwrite=args.overwrite)
    except SchemaError as exc:
        print(str(exc), file=sys.stderr)
        return 2
    except PackageError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    for warning in counts.pop("warnings"):
        print(warning, file=sys.stderr)
    print(
        "schema_version=2 "
        f"sleep={counts['sleep']} exercise={counts['exercise']} other={counts['other']} "
        f"period={counts['period']} lh_test={counts['lh_test']} not_tested={counts['not_tested']}"
    )
    print(f"output={args.output}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
