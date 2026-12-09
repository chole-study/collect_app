#!/usr/bin/env python3
"""合并两份试纸盲评表，计算 Cohen's kappa，并列出不一致的照片。

本工具不接触密钥。不一致清单含对照表里的被试编号，只写文件，不打印到终端。
评分没有变异、分母为零时 kappa 写「不可计算」，不写 1。
"""
from __future__ import annotations

import argparse
import sys
from collections import Counter
from pathlib import Path

from export_pkg import PackageError, read_csv, write_csv
from make_strip_scoring_sheet import SCORE_COLUMNS

MARKS = {"1", "x", "X", "是", "Y", "y", "yes", "√", "✓"}
SHEET_REQUIRED = ["文件名", *SCORE_COLUMNS]
KEY_REQUIRED = ["随机文件名", "被试编号", "日期", "原附件ID", "自判读"]
ISSUE_HEADER = ["随机文件名", "评分A", "评分B", "被试编号", "日期", "原附件ID", "自判读", "原因"]
UNDEFINED = "不可计算"
UNDEFINED_REASON = "零变异，期望一致率为 1，分母为零，kappa 不可计算"


def interpret(row: dict[str, str]) -> str:
    selected: list[str] = []
    dirty = False
    for column in SCORE_COLUMNS:
        raw = row.get(column, "").strip()
        if not raw:
            continue
        if raw == column or raw in MARKS:
            selected.append(column)
        else:
            dirty = True
    if dirty or len(selected) > 1:
        return "无法识别"
    if len(selected) == 1:
        return selected[0]
    return ""


def cohen_kappa(pairs: list[tuple[str, str]]) -> tuple[float | None, float | None, float | None]:
    """返回 (kappa, po, pe)。没有有效样本，或分母为零时，kappa 为 None。"""
    count = len(pairs)
    if count == 0:
        return None, None, None
    observed = sum(left == right for left, right in pairs) / count
    labels = {left for left, _ in pairs} | {right for _, right in pairs}
    expected = 0.0
    for label in labels:
        expected += (sum(left == label for left, _ in pairs) / count) * (
            sum(right == label for _, right in pairs) / count
        )
    if abs(1.0 - expected) < 1e-12:
        return None, observed, expected
    return (observed - expected) / (1.0 - expected), observed, expected


def _read(path: Path) -> tuple[list[str], list[dict[str, str]]]:
    if not path.is_file():
        raise PackageError(f"找不到文件：{path.name}")
    return read_csv(path.read_bytes())


def _ids(rows: list[dict[str, str]], column: str) -> list[str]:
    return [row.get(column, "").strip() for row in rows]


def _validate(header_a: list[str], rows_a: list[dict[str, str]], header_b: list[str], rows_b: list[dict[str, str]], header_key: list[str], key_rows: list[dict[str, str]]) -> None:
    problems: list[str] = []
    for label, header, required in (
        ("评分表_A", header_a, SHEET_REQUIRED),
        ("评分表_B", header_b, SHEET_REQUIRED),
        ("对照表", header_key, KEY_REQUIRED),
    ):
        missing = [column for column in required if column not in header]
        if missing:
            problems.append(f"{label} 缺少列 {', '.join(missing)}")
    ids_a = _ids(rows_a, "文件名")
    ids_b = _ids(rows_b, "文件名")
    ids_key = _ids(key_rows, "随机文件名")
    for label, ids in (("评分表_A", ids_a), ("评分表_B", ids_b), ("对照表", ids_key)):
        empties = sum(1 for item in ids if not item)
        if empties:
            problems.append(f"{label} 有 {empties} 个空 ID")
        duplicates = [item for item, count in Counter(item for item in ids if item).items() if count > 1]
        if duplicates:
            problems.append(f"{label} 重复 ID：{', '.join(duplicates)}")
    set_a = {item for item in ids_a if item}
    set_b = {item for item in ids_b if item}
    set_key = {item for item in ids_key if item}
    if set_a != set_key or set_b != set_key:
        parts = []
        if set_a - set_key:
            parts.append("评分表_A 多出 " + ", ".join(sorted(set_a - set_key)))
        if set_b - set_key:
            parts.append("评分表_B 多出 " + ", ".join(sorted(set_b - set_key)))
        if set_key - set_a:
            parts.append("评分表_A 缺少 " + ", ".join(sorted(set_key - set_a)))
        if set_key - set_b:
            parts.append("评分表_B 缺少 " + ", ".join(sorted(set_key - set_b)))
        problems.append("评分表与对照表不一致：" + "；".join(parts))
    if problems:
        raise PackageError("；".join(problems))


def _issue_reason(score_a: str, score_b: str) -> str:
    reasons: list[str] = []
    if score_a == "" or score_b == "":
        reasons.append("双方未填" if score_a == "" and score_b == "" else "有一方未填")
    if score_a == "无法识别" or score_b == "无法识别":
        reasons.append("双方无法识别" if score_a == "无法识别" and score_b == "无法识别" else "有一方无法识别")
    if score_a in SCORE_COLUMNS and score_b in SCORE_COLUMNS and score_a != score_b:
        reasons.append("评分不一致")
    return "；".join(reasons)


def merge(sheet_a: Path, sheet_b: Path, key_table: Path, output: Path) -> dict[str, str]:
    header_a, rows_a = _read(sheet_a)
    header_b, rows_b = _read(sheet_b)
    header_key, key_rows = _read(key_table)
    _validate(header_a, rows_a, header_b, rows_b, header_key, key_rows)
    by_a = {row.get("文件名", "").strip(): interpret(row) for row in rows_a}
    by_b = {row.get("文件名", "").strip(): interpret(row) for row in rows_b}
    by_key = {row.get("随机文件名", "").strip(): row for row in key_rows}
    names = sorted(set(by_a) & set(by_b) & set(by_key))
    disagreements: list[dict[str, str]] = []
    valid_pairs: list[tuple[str, str]] = []
    for name in names:
        score_a = by_a.get(name, "")
        score_b = by_b.get(name, "")
        if score_a in SCORE_COLUMNS and score_b in SCORE_COLUMNS:
            valid_pairs.append((score_a, score_b))
        reason = _issue_reason(score_a, score_b)
        if not reason:
            continue
        meta = by_key.get(name, {})
        disagreements.append(
            {
                "随机文件名": name,
                "评分A": score_a,
                "评分B": score_b,
                "被试编号": meta.get("被试编号", ""),
                "日期": meta.get("日期", ""),
                "原附件ID": meta.get("原附件ID", ""),
                "自判读": meta.get("自判读", ""),
                "原因": reason,
            }
        )
    kappa, observed, expected = cohen_kappa(valid_pairs)
    undefined = kappa is None and expected is not None and abs(1.0 - expected) < 1e-12
    agreed = sum(left == right for left, right in valid_pairs)
    kappa_text = UNDEFINED if undefined else ("" if kappa is None else f"{kappa:.6f}")
    output.mkdir(parents=True, exist_ok=True)
    root = output.resolve()
    summary = [
        {"指标": "照片数", "值": str(len(names))},
        {"指标": "双方有效", "值": str(len(valid_pairs))},
        {"指标": "一致数", "值": str(agreed)},
        {"指标": "观察一致率", "值": "" if observed is None else f"{observed:.6f}"},
        {"指标": "期望一致率", "值": "" if expected is None else f"{expected:.6f}"},
        {"指标": "cohen_kappa", "值": kappa_text},
        {"指标": "原因", "值": UNDEFINED_REASON if undefined else ""},
    ]
    write_csv(root / "一致性.csv", ["指标", "值"], summary, root=root)
    write_csv(root / "不一致清单.csv", ISSUE_HEADER, disagreements, root=root)
    return {"kappa": kappa_text, "valid": str(len(valid_pairs)), "agree": str(agreed)}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="合并两份试纸盲评并计算 Cohen's kappa。不读取密钥。")
    parser.add_argument("sheet_a", type=Path)
    parser.add_argument("sheet_b", type=Path)
    parser.add_argument("key_table", type=Path)
    parser.add_argument("-o", "--output", type=Path, required=True)
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        result = merge(args.sheet_a, args.sheet_b, args.key_table, args.output)
    except PackageError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    print(f"cohen_kappa={result['kappa'] or 'na'} valid={result['valid']} agree={result['agree']}")
    print(f"output={args.output}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
