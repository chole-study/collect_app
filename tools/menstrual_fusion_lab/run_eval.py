#!/usr/bin/env python3
"""Round-3 LOSO evaluation for the menstrual fusion lab.

Writes the Round 3 metric tables, the primary fusion prediction table, and
one R5 cluster-bootstrap audit per cohort and horizon. Exits non-zero if any
as-of prediction changes after future temperatures are shifted by +5 C.
Round 1 and Round 2 snapshots are left in place.
"""

from __future__ import annotations

import json
import subprocess
import sys
import warnings
from pathlib import Path

import pandas as pd

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from menstrual_fusion_lab.evaluate import prediction_records, run_study, write_outputs  # noqa: E402
from menstrual_fusion_lab.fusion import PRIMARY_FUSION  # noqa: E402
from menstrual_fusion_lab.load_data import COHORTS, HORIZONS, load_bundle  # noqa: E402

AUDIT_SCRIPT = ROOT / "device_acceptance" / "audit_menstrual_causality.py"


def _audit_slices(table_path: Path, out_dir: Path) -> dict:
    frame = pd.read_csv(table_path)
    summary = {}
    slice_dir = out_dir / "audit_slices"
    slice_dir.mkdir(parents=True, exist_ok=True)
    for cohort, tiers in COHORTS.items():
        summary[cohort] = {}
        for horizon in HORIZONS:
            subset = frame[frame["data_tier"].isin(tiers) & (frame["horizon"] == horizon)]
            slice_path = slice_dir / f"r3_{cohort}_{horizon}.csv"
            subset.to_csv(slice_path, index=False)
            completed = subprocess.run(
                [
                    sys.executable,
                    str(AUDIT_SCRIPT),
                    "--table",
                    str(slice_path),
                    "--n-boot",
                    "2000",
                    "--seed",
                    "20261207",
                ],
                check=False,
                capture_output=True,
                text=True,
            )
            if completed.returncode != 0:
                summary[cohort][horizon] = {
                    "returncode": completed.returncode,
                    "stderr": completed.stderr[-500:],
                }
                continue
            payload = json.loads(completed.stdout)
            bootstrap = payload.get("bootstrap") or {}
            point = (bootstrap.get("point") or {}).get("model") or {}
            calendar = (bootstrap.get("point") or {}).get("calendar_baseline") or {}
            ci = bootstrap.get("ci95") or {}
            delta = ci.get("pm2_minus_calendar") or {}
            summary[cohort][horizon] = {
                "n_scored": payload.get("n_scored"),
                "n_dropped_already_bleeding": payload.get("n_dropped_already_bleeding"),
                "pm2": point.get("pm2"),
                "pm3": point.get("pm3"),
                "mae": point.get("mae"),
                "calendar_pm2": calendar.get("pm2"),
                "calendar_mae": calendar.get("mae"),
                "pm2_minus_calendar": (bootstrap.get("point") or {}).get("pm2_minus_calendar"),
                "mae_minus_calendar": (bootstrap.get("point") or {}).get("mae_minus_calendar"),
                "pm2_ci95": {"low": delta.get("low"), "high": delta.get("high"), "excludes_zero": delta.get("excludes_zero")},
                "mae_ci95": ci.get("mae"),
                "n_subjects": bootstrap.get("n_subjects"),
            }
            print(f"audit {cohort} {horizon} n={payload.get('n_scored')} pm2={point.get('pm2')}", flush=True)
    (out_dir / "audit_r3_bootstrap.json").write_text(
        json.dumps(summary, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    return summary


def main() -> int:
    warnings.filterwarnings("ignore", category=UserWarning)
    bundle = load_bundle()
    study = run_study(bundle, check_leak=True)
    payload = {key: value for key, value in study.items() if key != "rows"}
    payload["primary_fusion"] = PRIMARY_FUSION
    out_dir = Path(__file__).resolve().parent / "results"
    predictions = prediction_records(study["rows"], PRIMARY_FUSION)
    write_outputs(out_dir, payload, study["flat"], study["hard_cases"], predictions)
    leak = study["future_perturbation"]
    print(
        f"subjects={study['profile']['n_subjects']} "
        f"closed={study['profile']['n_closed_cycles']} "
        f"leak_checked={leak['checked']} leak_mismatches={leak['mismatches']}"
    )
    print(f"wrote {out_dir / 'metrics_summary_r3.csv'}")
    print(f"wrote {out_dir / 'best_fusion_predictions_r3.csv'}")
    if leak["mismatches"]:
        print("future perturbation changed predictions", leak["examples"])
        return 1
    _audit_slices(out_dir / "best_fusion_predictions_r3.csv", out_dir)
    print(f"wrote {out_dir / 'audit_r3_bootstrap.json'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
