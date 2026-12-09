#!/usr/bin/env python3
"""Compare Oura capture metrics: PC analyzer vs App-exported samples CSV (WP2 scaffold)."""
from __future__ import annotations

import argparse
import csv
import json
import sys
from collections import defaultdict
from pathlib import Path


def load_samples_csv(path: Path) -> dict[str, list[float]]:
    by_metric: dict[str, list[float]] = defaultdict(list)
    with path.open(encoding="utf-8-sig", newline="") as f:
        for row in csv.DictReader(f):
            metric = row.get("metric") or row.get("Metric")
            val = row.get("value")
            if metric and val not in (None, ""):
                try:
                    by_metric[metric].append(float(val))
                except ValueError:
                    pass
    return by_metric


def summarize(values: list[float]) -> dict:
    if not values:
        return {"count": 0, "mean": None}
    return {"count": len(values), "mean": sum(values) / len(values)}


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--pc-summary", type=Path, help="JSON from PC analyzer (metric->summary)")
    p.add_argument("--app-samples", type=Path, help="samples_all.csv or metric CSV export")
    p.add_argument("--ring-type", default="OURA")
    args = p.parse_args()
    if not args.pc_summary or not args.app_samples:
        p.print_help()
        return 1
    pc = json.loads(args.pc_summary.read_text(encoding="utf-8"))
    app = load_samples_csv(args.app_samples)
    rows = []
    keys = sorted(set(pc) | set(app))
    for k in keys:
        a = summarize(app.get(k, []))
        b = pc.get(k, {})
        mean_a, mean_b = a.get("mean"), b.get("mean")
        diff = None
        if mean_a is not None and mean_b not in (None, 0):
            diff = abs(mean_a - mean_b) / abs(mean_b)
        rows.append([k, a["count"], b.get("count"), mean_a, mean_b, diff])
    print("metric\tapp_count\tpc_count\tapp_mean\tpc_mean\trel_diff")
    for row in rows:
        print("\t".join("" if x is None else str(x) for x in row))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
