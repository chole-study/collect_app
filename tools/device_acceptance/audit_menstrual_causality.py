#!/usr/bin/env python3
"""Independent menstrual-forecast audit: leakage, truncation, cluster bootstrap.

Prediction table (CSV or JSON list). Dates are ISO YYYY-MM-DD. The scorer
reads the truth column only after a predictor has returned; a callable
predictor is not passed the truth.

    subject_id
    cycle_start
    as_of_date
    next_cycle_start                         truth, scoring only
    predicted_next_cycle_start               required unless a predictor is supplied
    calendar_baseline_next_cycle_start       optional paired baseline

``--self-test`` builds a synthetic cohort and does not read subject files.
``--audit`` reads the frozen anonymized manifest and nightly-temperature
cache, writes aggregate JSON only, and refuses the file if a long digit
string (identifier-like) appears in that JSON.
"""
from __future__ import annotations

import argparse
import csv
import datetime as dt
import json
import math
import sys
from collections import defaultdict
from typing import Callable, Iterable, Mapping, Sequence

try:
    import numpy as np
except ModuleNotFoundError:  # pragma: no cover - scoring still runs; bootstrap asks for numpy
    np = None

DATE_FMT = "%Y-%m-%d"
POP_LUTEAL = 14.0
POP_CYCLE = 28.5
LUTEAL_PRIOR_MIN = 9
LUTEAL_PRIOR_MAX = 18
CYCLE_PRIOR_MIN = 21
CYCLE_PRIOR_MAX = 45
Z_95 = 1.959963984540054
Z_80 = 0.8416212335729143
Z_95_ONE_SIDED = 1.6448536269514722


def parse_date(value: object) -> dt.date | None:
    if value is None:
        return None
    text = str(value).strip()
    if not text or text.lower() in {"nan", "none", "nat"}:
        return None
    return dt.date.fromisoformat(text[:10])


def iso(day: dt.date) -> str:
    return day.isoformat()


def add_days(day: dt.date, n: float) -> dt.date:
    return day + dt.timedelta(days=int(round(n)))


def load_table(path: str) -> list[dict]:
    if path.endswith(".json"):
        with open(path, encoding="utf-8") as handle:
            payload = json.load(handle)
        if isinstance(payload, dict):
            payload = payload.get("rows") or payload.get("predictions") or []
        return [dict(row) for row in payload]
    with open(path, newline="", encoding="utf-8") as handle:
        return [dict(row) for row in csv.DictReader(handle)]


def valid_cutoff(row: Mapping) -> bool:
    as_of = parse_date(row.get("as_of_date"))
    nxt = parse_date(row.get("next_cycle_start"))
    if as_of is None or nxt is None:
        return False
    return as_of < nxt


def apply_truncation(rows: Sequence[Mapping]) -> tuple[list[dict], int]:
    """Drop rows whose cutoff is on or after the next menses (already bleeding)."""
    kept = [dict(row) for row in rows if valid_cutoff(row)]
    return kept, len(rows) - len(kept)


def abs_error_days(row: Mapping, prediction_field: str) -> int | None:
    pred = parse_date(row.get(prediction_field))
    truth = parse_date(row.get("next_cycle_start"))
    if pred is None or truth is None:
        return None
    return abs((pred - truth).days)


def point_metrics(rows: Sequence[Mapping], prediction_field: str) -> dict:
    errors = []
    for row in rows:
        err = abs_error_days(row, prediction_field)
        if err is None:
            continue
        errors.append(err)
    n = len(errors)
    if n == 0:
        return {"n": 0, "pm2": None, "pm3": None, "mae": None}
    pm2 = sum(err <= 2 for err in errors) / n
    pm3 = sum(err <= 3 for err in errors) / n
    mae = sum(errors) / n
    return {"n": n, "pm2": pm2, "pm3": pm3, "mae": mae}


def paired_deltas(rows: Sequence[Mapping]) -> dict:
    model = point_metrics(rows, "predicted_next_cycle_start")
    base = point_metrics(rows, "calendar_baseline_next_cycle_start")
    out = {"model": model, "calendar_baseline": base}
    if model["n"] and base["n"] and model["n"] == base["n"]:
        out["pm2_minus_calendar"] = model["pm2"] - base["pm2"]
        out["pm3_minus_calendar"] = model["pm3"] - base["pm3"]
        out["mae_minus_calendar"] = model["mae"] - base["mae"]
    else:
        out["pm2_minus_calendar"] = None
        out["pm3_minus_calendar"] = None
        out["mae_minus_calendar"] = None
    return out


def _group_subjects(rows: Sequence[Mapping]) -> dict[str, list[dict]]:
    grouped: dict[str, list[dict]] = defaultdict(list)
    for row in rows:
        grouped[str(row.get("subject_id") or "")].append(dict(row))
    return grouped


def cluster_bootstrap_ci(
    rows: Sequence[Mapping],
    n_boot: int = 2000,
    seed: int = 20261207,
    alpha: float = 0.05,
) -> dict:
    """Subject-cluster bootstrap. Each draw resamples subjects with replacement."""
    grouped = _group_subjects(rows)
    labels = [key for key in grouped if key]
    if np is None:
        raise RuntimeError("cluster bootstrap requires numpy")
    if not labels:
        raise ValueError("cluster bootstrap needs subject_id")
    point = paired_deltas(rows)
    rng = np.random.default_rng(seed)
    keys = (
        "pm2",
        "pm3",
        "mae",
        "pm2_minus_calendar",
        "pm3_minus_calendar",
        "mae_minus_calendar",
    )
    draws = {key: [] for key in keys}
    index = np.arange(len(labels))
    for _ in range(n_boot):
        chosen = rng.choice(index, size=len(labels), replace=True)
        sample: list[dict] = []
        for slot in chosen:
            sample.extend(grouped[labels[int(slot)]])
        stats = paired_deltas(sample)
        model = stats["model"]
        draws["pm2"].append(model["pm2"])
        draws["pm3"].append(model["pm3"])
        draws["mae"].append(model["mae"])
        draws["pm2_minus_calendar"].append(stats["pm2_minus_calendar"])
        draws["pm3_minus_calendar"].append(stats["pm3_minus_calendar"])
        draws["mae_minus_calendar"].append(stats["mae_minus_calendar"])
    lo_q = 100.0 * (alpha / 2.0)
    hi_q = 100.0 * (1.0 - alpha / 2.0)
    intervals = {}
    for key, values in draws.items():
        clean = [float(v) for v in values if v is not None and not (isinstance(v, float) and math.isnan(v))]
        if not clean:
            intervals[key] = None
            continue
        lo, hi = np.percentile(clean, [lo_q, hi_q])
        intervals[key] = {
            "low": float(lo),
            "high": float(hi),
            "excludes_zero": bool(lo > 0.0 or hi < 0.0),
        }
    return {
        "method": "subject_cluster_bootstrap_percentile",
        "n_boot": n_boot,
        "n_subjects": len(labels),
        "seed": seed,
        "alpha": alpha,
        "point": point,
        "ci95": intervals,
    }


def _call_predictor(predictor: Callable, row: Mapping, frame: Mapping) -> dt.date:
    as_of = parse_date(row["as_of_date"])
    if as_of is None:
        raise ValueError("as_of_date required")
    # The row still carries next_cycle_start. A causal predictor must ignore it.
    # The injection check changes that field and any temperature after as_of.
    return predictor(dict(row), as_of, frame)


def future_injection_check(predictor: Callable, row: Mapping, frame: Mapping) -> dict:
    """Mutate temperatures after as_of and a future menses date. Causal output stays put."""
    as_of = parse_date(row["as_of_date"])
    if as_of is None:
        raise ValueError("as_of_date required")
    base = _call_predictor(predictor, row, frame)
    temps = []
    for item in frame.get("temperatures") or []:
        copied = dict(item)
        day = parse_date(copied.get("date"))
        if day is not None and day > as_of and copied.get("temp_c") is not None:
            copied["temp_c"] = float(copied["temp_c"]) + 5.0
        temps.append(copied)
    future_periods = []
    for item in frame.get("period_starts") or []:
        day = parse_date(item)
        if day is not None and day > as_of:
            day = day + dt.timedelta(days=9)
        future_periods.append(iso(day) if day is not None else item)
    mutated_row = dict(row)
    nxt = parse_date(row.get("next_cycle_start"))
    if nxt is not None:
        mutated_row["next_cycle_start"] = iso(nxt + dt.timedelta(days=9))
    temp_frame = dict(frame)
    temp_frame["temperatures"] = temps
    period_frame = dict(frame)
    period_frame["period_starts"] = future_periods
    both = dict(frame)
    both["temperatures"] = temps
    both["period_starts"] = future_periods
    after_temp = _call_predictor(predictor, row, temp_frame)
    after_period = _call_predictor(predictor, mutated_row, period_frame)
    after_both = _call_predictor(predictor, mutated_row, both)
    unchanged = base == after_temp == after_period == after_both
    return {
        "unchanged": unchanged,
        "base": iso(base),
        "after_future_temp": iso(after_temp),
        "after_future_menses": iso(after_period),
        "after_both": iso(after_both),
    }


def attach_predictions(rows: Sequence[Mapping], predictor: Callable, frames: Mapping[str, Mapping]) -> list[dict]:
    out = []
    for row in rows:
        frame = frames.get(str(row.get("subject_id")), {})
        pred = _call_predictor(predictor, row, frame)
        copied = dict(row)
        copied["predicted_next_cycle_start"] = iso(pred)
        out.append(copied)
    return out


def score_table(rows: Sequence[Mapping], n_boot: int = 2000, seed: int = 20261207) -> dict:
    kept, dropped = apply_truncation(rows)
    return {
        "n_input": len(rows),
        "n_dropped_already_bleeding": dropped,
        "n_scored": len(kept),
        "bootstrap": cluster_bootstrap_ci(kept, n_boot=n_boot, seed=seed) if kept else None,
    }


def causal_calendar(row: Mapping, as_of: dt.date, frame: Mapping) -> dt.date:
    """Median length of cycles that ended on or before as_of. Ignores future temps and menses."""
    start = parse_date(row.get("cycle_start"))
    if start is None:
        raise ValueError("cycle_start required")
    lengths = []
    for item in frame.get("closed_cycles") or []:
        end = parse_date(item.get("next_cycle_start"))
        clen = item.get("cycle_length_days")
        if end is None or clen is None:
            continue
        if end <= as_of and end <= start:
            lengths.append(int(clen))
    if not lengths:
        return add_days(start, POP_CYCLE)
    lengths.sort()
    mid = lengths[len(lengths) // 2]
    return add_days(start, mid)


def leaky_future_temp(row: Mapping, as_of: dt.date, frame: Mapping) -> dt.date:
    del as_of
    start = parse_date(row["cycle_start"])
    last = None
    for item in frame.get("temperatures") or []:
        if item.get("temp_c") is None:
            continue
        last = float(item["temp_c"])
    shift = round(last) if last is not None else 28
    return add_days(start, shift)


def leaky_future_menses(row: Mapping, as_of: dt.date, frame: Mapping) -> dt.date:
    del as_of, frame
    nxt = parse_date(row.get("next_cycle_start"))
    if nxt is None:
        raise ValueError("leaky predictor expected a truth date")
    return nxt


def _synthetic_cohort() -> tuple[list[dict], dict]:
    subjects = [f"SYN{i:02d}" for i in range(1, 9)]
    rows = []
    frames = {}
    for sid in subjects:
        origin = dt.date(2026, 1, 1)
        closed = []
        temps = []
        for cycle in range(6):
            start = origin + dt.timedelta(days=28 * cycle)
            nxt = start + dt.timedelta(days=28)
            closed.append({"next_cycle_start": iso(nxt), "cycle_length_days": 28})
            for offset in range(28):
                day = start + dt.timedelta(days=offset)
                temp = 36.4 if offset < 14 else 36.7
                temps.append({"date": iso(day), "temp_c": temp})
            if cycle == 0:
                continue
            as_of = start + dt.timedelta(days=19)
            rows.append(
                {
                    "subject_id": sid,
                    "cycle_start": iso(start),
                    "as_of_date": iso(as_of),
                    "next_cycle_start": iso(nxt),
                    "calendar_baseline_next_cycle_start": iso(add_days(start, 33)),
                }
            )
        # Already-bleeding row: must be dropped, and it would dominate MAE if kept.
        bleed_start = origin + dt.timedelta(days=28 * 6)
        rows.append(
            {
                "subject_id": sid,
                "cycle_start": iso(bleed_start),
                "as_of_date": iso(bleed_start + dt.timedelta(days=1)),
                "next_cycle_start": iso(bleed_start),
                "predicted_next_cycle_start": iso(bleed_start + dt.timedelta(days=40)),
                "calendar_baseline_next_cycle_start": iso(bleed_start + dt.timedelta(days=40)),
            }
        )
        for decoy in range(6):
            decoy_start = origin + dt.timedelta(days=28 * 6 + 50 * decoy)
            closed.append({"next_cycle_start": iso(decoy_start + dt.timedelta(days=50)), "cycle_length_days": 50})
        frames[sid] = {
            "closed_cycles": closed,
            "temperatures": temps,
            "period_starts": [item["next_cycle_start"] for item in closed],
        }
    return rows, frames


def run_self_test() -> dict:
    rows, frames = _synthetic_cohort()
    causal_rows = attach_predictions(rows, causal_calendar, frames)
    leak_temp_rows = attach_predictions(rows, leaky_future_temp, frames)
    leak_menses_rows = attach_predictions(rows, leaky_future_menses, frames)
    causal_probe = future_injection_check(causal_calendar, causal_rows[0], frames[causal_rows[0]["subject_id"]])
    temp_probe = future_injection_check(leaky_future_temp, leak_temp_rows[0], frames[leak_temp_rows[0]["subject_id"]])
    menses_probe = future_injection_check(leaky_future_menses, leak_menses_rows[0], frames[leak_menses_rows[0]["subject_id"]])
    scored = score_table(causal_rows, n_boot=400, seed=7)
    kept, dropped = apply_truncation(causal_rows)
    naive = point_metrics(causal_rows, "predicted_next_cycle_start")
    truncated = point_metrics(kept, "predicted_next_cycle_start")
    ci = scored["bootstrap"]["ci95"]
    checks = {
        "causal_unchanged": causal_probe["unchanged"] is True,
        "future_temp_leak_caught": temp_probe["unchanged"] is False,
        "future_menses_leak_caught": menses_probe["unchanged"] is False,
        "bleeding_rows_dropped": dropped == 8 and scored["n_dropped_already_bleeding"] == 8,
        "truncation_changes_mae": naive["mae"] > truncated["mae"] and truncated["mae"] == 0.0,
        "causal_pm2_perfect": truncated["pm2"] == 1.0 and truncated["n"] == 40,
        "paired_pm2_ci_excludes_zero": bool(ci["pm2_minus_calendar"]["excludes_zero"] and ci["pm2_minus_calendar"]["low"] > 0),
        "mae_ci_covers_zero_error": ci["mae"]["low"] <= 0.0 <= ci["mae"]["high"],
    }
    return {"passed": all(checks.values()), "checks": checks, "causal_probe": causal_probe, "score_n": scored["n_scored"]}


def _as_float(value: object) -> float | None:
    if value is None:
        return None
    text = str(value).strip()
    if not text or text.lower() == "nan":
        return None
    return float(text)


def _truthy(value: object) -> bool:
    return str(value).strip().lower() in {"1", "true", "yes", "y"}


def load_manifest(path: str) -> list[dict]:
    with open(path, newline="", encoding="utf-8") as handle:
        rows = list(csv.DictReader(handle))
    for row in rows:
        row["subject_id"] = str(row.get("subject_id") or "")
        row["user_id"] = str(row.get("user_id") or "").strip()
    return rows


def cohort_mask(row: Mapping, name: str) -> bool:
    if not _truthy(row.get("cycle_complete")):
        return False
    tier = str(row.get("data_tier") or "")
    if name == "closed_124":
        return True
    if name == "clean_110":
        return tier in {"tier_A_high", "tier_B_usable", "tier_C_low_coverage"}
    if name == "tier_A+B":
        return tier in {"tier_A_high", "tier_B_usable"}
    if name == "tier_A_high":
        return tier == "tier_A_high"
    if name == "tier_D":
        return tier == "tier_D_label_suspect"
    raise KeyError(name)


def _summarize_numbers(values: Sequence[float]) -> dict:
    if not values:
        return {"n": 0}
    arr = np.asarray(values, dtype=float)
    return {
        "n": int(arr.size),
        "mean": float(arr.mean()),
        "std": float(arr.std(ddof=1)) if arr.size > 1 else 0.0,
        "min": float(arr.min()),
        "p25": float(np.percentile(arr, 25)),
        "p50": float(np.percentile(arr, 50)),
        "p75": float(np.percentile(arr, 75)),
        "p90": float(np.percentile(arr, 90)),
        "max": float(arr.max()),
    }


def within_subject_sd(rows: Sequence[Mapping], field: str) -> dict:
    grouped: dict[str, list[float]] = defaultdict(list)
    for row in rows:
        value = _as_float(row.get(field))
        if value is None:
            continue
        grouped[str(row["subject_id"])].append(value)
    sds = []
    for samples in grouped.values():
        if len(samples) < 2:
            continue
        sds.append(float(np.std(np.asarray(samples, dtype=float), ddof=1)))
    summary = _summarize_numbers(sds)
    summary["n_subjects_with_2plus"] = summary.pop("n") if "n" in summary else 0
    summary["n_subjects_seen"] = len(grouped)
    return summary


def _runs(missing: Sequence[bool]) -> list[int]:
    lengths = []
    current = 0
    for flag in missing:
        if flag:
            current += 1
        elif current:
            lengths.append(current)
            current = 0
    if current:
        lengths.append(current)
    return lengths


def _hist(lengths: Sequence[int]) -> dict:
    bins = {"1": 0, "2": 0, "3": 0, "4_7": 0, "8_14": 0, "15_plus": 0}
    for n in lengths:
        if n <= 1:
            bins["1"] += 1
        elif n == 2:
            bins["2"] += 1
        elif n == 3:
            bins["3"] += 1
        elif n <= 7:
            bins["4_7"] += 1
        elif n <= 14:
            bins["8_14"] += 1
        else:
            bins["15_plus"] += 1
    return {"n_gaps": len(lengths), "bins": bins, **_summarize_numbers([float(n) for n in lengths])}


def load_l3_nights(parquet_path: str) -> dict[str, set[dt.date]]:
    import pandas as pd

    frame = pd.read_parquet(parquet_path, columns=["user_id", "check_date", "eligible_l3"])
    covered: dict[str, set[dt.date]] = defaultdict(set)
    spans: dict[str, list[dt.date]] = defaultdict(list)
    for uid, day, flag in zip(frame["user_id"].astype(str), frame["check_date"].astype(str), frame["eligible_l3"].tolist()):
        parsed = parse_date(day)
        if parsed is None:
            continue
        spans[uid].append(parsed)
        if bool(flag):
            covered[uid].add(parsed)
    return {"covered": covered, "spans": {uid: (min(days), max(days)) for uid, days in spans.items() if days}}


def missing_segment_report(rows: Sequence[Mapping], nights: dict) -> dict:
    covered = nights["covered"]
    spans = nights["spans"]
    in_span: list[int] = []
    all_nights: list[int] = []
    rate_abs_diff = []
    nights_in_span = 0
    covered_in_span = 0
    for row in rows:
        start = parse_date(row.get("cycle_start"))
        nxt = parse_date(row.get("next_cycle_start"))
        uid = str(row.get("user_id") or "")
        if start is None or nxt is None or nxt <= start:
            continue
        span = spans.get(uid)
        user_covered = covered.get(uid, set())
        missing_all = []
        missing_span = []
        span_n = 0
        span_hit = 0
        day = start
        while day < nxt:
            hit = day in user_covered
            missing_all.append(not hit)
            if span is not None and span[0] <= day <= span[1]:
                missing_span.append(not hit)
                span_n += 1
                span_hit += int(hit)
            day += dt.timedelta(days=1)
        all_nights.extend(_runs(missing_all))
        in_span.extend(_runs(missing_span))
        nights_in_span += span_n
        covered_in_span += span_hit
        manifest_rate = _as_float(row.get("l3_rate_pct"))
        length = _as_float(row.get("cycle_length_days"))
        if manifest_rate is not None and length and span_n == int(length):
            recomputed = 100.0 * span_hit / span_n
            rate_abs_diff.append(abs(recomputed - manifest_rate))
    return {
        "definition": "A night in [cycle_start, next_cycle_start) is missing when that user has no eligible_l3 night on that date. in_observed_span keeps nights inside the user's min/max cache date.",
        "in_observed_span": _hist(in_span),
        "full_calendar_including_outside_cache": _hist(all_nights),
        "nights_in_observed_span": nights_in_span,
        "l3_nights_in_observed_span": covered_in_span,
        "l3_rate_vs_manifest_mae_pp": float(np.mean(rate_abs_diff)) if rate_abs_diff else None,
        "l3_rate_compared_cycles": len(rate_abs_diff),
    }


def confirmed_ovulation(row: Mapping) -> bool:
    return _truthy(row.get("ovulation_confirmed")) and parse_date(row.get("confirmed_ovulation_date")) is not None


def luteal_days(row: Mapping) -> int | None:
    ov = parse_date(row.get("confirmed_ovulation_date"))
    nxt = parse_date(row.get("next_cycle_start"))
    if ov is None or nxt is None:
        return None
    return (nxt - ov).days


def ovulation_cycle_day(row: Mapping) -> int | None:
    ov = parse_date(row.get("confirmed_ovulation_date"))
    start = parse_date(row.get("cycle_start"))
    if ov is None or start is None:
        return None
    return (ov - start).days


def prior_luteal_lengths(history: Sequence[Mapping], cycle_start: dt.date) -> list[int]:
    vals = []
    for row in history:
        nxt = parse_date(row.get("next_cycle_start"))
        if nxt is None or nxt > cycle_start:
            continue
        length = _as_float(row.get("cycle_length_days"))
        if length is None or not (CYCLE_PRIOR_MIN <= length <= CYCLE_PRIOR_MAX):
            continue
        if not confirmed_ovulation(row):
            continue
        ld = luteal_days(row)
        if ld is None or not (LUTEAL_PRIOR_MIN <= ld <= LUTEAL_PRIOR_MAX):
            continue
        vals.append(ld)
    return vals


def shrunk_luteal(priors: Sequence[int]) -> float:
    return (float(sum(priors)) + POP_LUTEAL) / (len(priors) + 1.0)


def prior_cycle_lengths(history: Sequence[Mapping], cycle_start: dt.date) -> list[int]:
    vals = []
    for row in history:
        nxt = parse_date(row.get("next_cycle_start"))
        length = _as_float(row.get("cycle_length_days"))
        if nxt is None or length is None or nxt > cycle_start:
            continue
        if CYCLE_PRIOR_MIN <= length <= CYCLE_PRIOR_MAX:
            vals.append(int(length))
    return vals


def shrunk_cycle_length(priors: Sequence[int]) -> float:
    if not priors:
        return POP_CYCLE
    if len(priors) == 1:
        return (priors[-1] + 2.0 * POP_CYCLE) / 3.0
    recent = list(priors[-3:])
    return (float(sum(recent)) + 1.5 * POP_CYCLE) / (len(recent) + 1.5)


def ceiling_rows(rows: Sequence[Mapping], history_rows: Sequence[Mapping] | None = None) -> list[dict]:
    by_subject: dict[str, list[dict]] = defaultdict(list)
    for row in history_rows if history_rows is not None else rows:
        if _truthy(row.get("cycle_complete")):
            by_subject[str(row["subject_id"])].append(row)
    for samples in by_subject.values():
        samples.sort(key=lambda item: parse_date(item.get("cycle_start")) or dt.date.min)
    scored = []
    for row in rows:
        if not confirmed_ovulation(row):
            continue
        start = parse_date(row.get("cycle_start"))
        nxt = parse_date(row.get("next_cycle_start"))
        if start is None or nxt is None:
            continue
        ov_day = ovulation_cycle_day(row)
        if ov_day is None:
            continue
        history = by_subject[str(row["subject_id"])]
        luteal_hat = shrunk_luteal(prior_luteal_lengths(history, start))
        fixed_len = ov_day + 14
        personal_len = int(round(ov_day + luteal_hat))
        calendar_len = shrunk_cycle_length(prior_cycle_lengths(history, start))
        # as_of is the ovulation date itself: the oracle is allowed to know it.
        # It is not a deployable causal forecast.
        scored.append(
            {
                "subject_id": row["subject_id"],
                "cycle_start": iso(start),
                "as_of_date": iso(parse_date(row["confirmed_ovulation_date"])),
                "next_cycle_start": iso(nxt),
                "predicted_next_cycle_start": iso(add_days(start, personal_len)),
                "fixed14_next_cycle_start": iso(add_days(start, fixed_len)),
                "calendar_baseline_next_cycle_start": iso(add_days(start, calendar_len)),
                "n_prior_luteal": len(prior_luteal_lengths(history, start)),
                "luteal_hat": luteal_hat,
                "abs_err_personal": abs((add_days(start, personal_len) - nxt).days),
                "abs_err_fixed14": abs((add_days(start, fixed_len) - nxt).days),
            }
        )
    return scored


def _metrics_from_field(rows: Sequence[Mapping], field: str) -> dict:
    copied = []
    for row in rows:
        item = dict(row)
        item["predicted_next_cycle_start"] = row[field]
        copied.append(item)
    return point_metrics(copied, "predicted_next_cycle_start")


def ceiling_block(rows: Sequence[Mapping], history_rows: Sequence[Mapping], n_boot: int, seed: int) -> dict:
    built = ceiling_rows(rows, history_rows)
    fixed = []
    personal = []
    for row in built:
        fixed.append({**row, "predicted_next_cycle_start": row["fixed14_next_cycle_start"]})
        personal.append(row)
    return {
        "n_with_confirmed_ovulation": len(built),
        "n_with_prior_luteal": sum(1 for row in built if row["n_prior_luteal"] > 0),
        "formula": {
            "fixed14": "next = ovulation_date + 14d; error = |14 - luteal_days| when dates are consistent",
            "personal_shrink": "luteal_hat = (sum(prior luteal 9-18d from cycles ended on/before this start, cycle length 21-45) + 14) / (n+1); next = cycle_start + round(ov_day + luteal_hat)",
            "calendar_baseline": "recent-3 cycle-length shrinkage toward 28.5 with strength 1.5; one prior uses (last + 2*28.5)/3; none uses 28.5",
            "note": "This ceiling is an oracle. It may read the current cycle's confirmed ovulation date. It is not a causal production predictor.",
        },
        "fixed14": {
            "point": paired_deltas(fixed),
            "bootstrap": cluster_bootstrap_ci(fixed, n_boot=n_boot, seed=seed),
        },
        "personal_shrink": {
            "point": paired_deltas(personal),
            "bootstrap": cluster_bootstrap_ci(personal, n_boot=n_boot, seed=seed),
        },
    }


def lh_distribution(rows: Sequence[Mapping]) -> dict:
    confirmed = [row for row in rows if confirmed_ovulation(row)]
    luteal_hist: dict[str, int] = defaultdict(int)
    day_hist: dict[str, int] = defaultdict(int)
    sources: dict[str, int] = defaultdict(int)
    confidence: dict[str, int] = defaultdict(int)
    lh_only_luteal: dict[str, int] = defaultdict(int)
    for row in confirmed:
        ld = luteal_days(row)
        od = ovulation_cycle_day(row)
        if ld is not None:
            luteal_hist[str(ld)] += 1
        if od is not None:
            day_hist[str(od)] += 1
        source = str(row.get("ovulation_confirmation_source") or "unknown")
        sources[source] += 1
        confidence[str(row.get("ovulation_confirmation_confidence") or "unknown")] += 1
        if source in {"lh_positive", "lh_image"} and ld is not None:
            lh_only_luteal[str(ld)] += 1
    return {
        "n_confirmed_ovulation": len(confirmed),
        "n_lh_strip_or_image": sum(sources[k] for k in ("lh_positive", "lh_image")),
        "by_source": dict(sources),
        "by_confidence": dict(confidence),
        "luteal_length_days": dict(sorted(luteal_hist.items(), key=lambda kv: int(kv[0]))),
        "ovulation_cycle_day": dict(sorted(day_hist.items(), key=lambda kv: int(kv[0]))),
        "lh_strip_or_image_luteal_length_days": dict(sorted(lh_only_luteal.items(), key=lambda kv: int(kv[0]))),
    }


def icc_oneway(groups: Sequence[Sequence[float]]) -> dict:
    usable = [list(g) for g in groups if g]
    k = len(usable)
    n_i = [len(g) for g in usable]
    n_total = sum(n_i)
    if k < 2 or n_total <= k:
        return {"icc": None, "k": k, "n": n_total}
    grand = sum(sum(g) for g in usable) / n_total
    ssb = sum(len(g) * ((sum(g) / len(g)) - grand) ** 2 for g in usable)
    ssw = 0.0
    for g in usable:
        mean = sum(g) / len(g)
        ssw += sum((x - mean) ** 2 for x in g)
    msb = ssb / (k - 1)
    msw = ssw / (n_total - k)
    m0 = (n_total - sum(n * n for n in n_i) / n_total) / (k - 1)
    if msb + (m0 - 1) * msw == 0:
        icc = None
    else:
        icc = (msb - msw) / (msb + (m0 - 1) * msw)
    return {"icc": None if icc is None else float(icc), "msb": float(msb), "msw": float(msw), "m0": float(m0), "k": k, "n": n_total}


def n_for_proportion_ci(p: float, half_width: float, z: float = Z_95) -> float:
    return (z ** 2) * p * (1.0 - p) / (half_width ** 2)


def n_for_one_sided_power(p0: float, p1: float, power: float = 0.80) -> float:
    z_b = Z_80 if abs(power - 0.80) < 1e-9 else _z_from_power(power)
    se0 = math.sqrt(p0 * (1.0 - p0))
    se1 = math.sqrt(p1 * (1.0 - p1))
    return (Z_95_ONE_SIDED * se0 + z_b * se1) ** 2 / (p1 - p0) ** 2


def _z_from_power(power: float) -> float:
    # Beasley-Springer style is unnecessary here; only 80% and 90% are used.
    if abs(power - 0.90) < 1e-9:
        return 1.2815515655446004
    return Z_80


def inflate(n_indep: float, icc: float, cycles_per_person: int) -> dict:
    icc_used = max(0.0, icc)
    deff = 1.0 + (cycles_per_person - 1) * icc_used
    cycles = int(math.ceil(n_indep * deff))
    people = int(math.ceil(cycles / cycles_per_person))
    return {
        "cycles_per_person": cycles_per_person,
        "icc_used": icc_used,
        "design_effect": deff,
        "cycles": cycles,
        "people": people,
    }


def power_plan(
    clean_rows: Sequence[Mapping],
    calendar_pm2: float | None,
    endpoint_groups: Sequence[Sequence[float]] | None = None,
) -> dict:
    by_subject: dict[str, list[float]] = defaultdict(list)
    for row in clean_rows:
        length = _as_float(row.get("cycle_length_days"))
        if length is None:
            continue
        by_subject[str(row["subject_id"])].append(length)
    icc_length = icc_oneway(list(by_subject.values()))
    icc_endpoint = icc_oneway(list(endpoint_groups) if endpoint_groups else [])
    # The ±2-day rate is a binary endpoint. Its within-subject ICC, not the
    # ICC of cycle length, is the design effect for that rate.
    icc = icc_endpoint if icc_endpoint.get("icc") is not None else icc_length
    icc_value = 0.0 if icc.get("icc") is None else max(0.0, float(icc["icc"]))
    ci_n = n_for_proportion_ci(0.90, 0.05)
    lift_n = n_for_one_sided_power(0.85, 0.90, 0.80)
    plans = {}
    if calendar_pm2 is not None and 0.0 < calendar_pm2 < 0.90:
        plans["detect_5pp_over_observed_calendar"] = n_for_one_sided_power(calendar_pm2, min(0.99, calendar_pm2 + 0.05), 0.80)
    def pack(n_indep: float) -> dict:
        return {
            "independent_cycles": int(math.ceil(n_indep)),
            "cluster_m4": inflate(n_indep, icc_value, 4),
            "cluster_m6": inflate(n_indep, icc_value, 6),
        }
    return {
        "icc_cycle_length_clean": icc_length,
        "icc_pm2_personal_shrink_clean": icc_endpoint,
        "assumptions": {
            "ci": "normal approximation, two-sided 95% CI half-width 0.05 at p=0.90",
            "power": "one-sided alpha 0.05, 80% power, normal two-proportion-style one-sample test of a ±2-day rate",
            "clustering": "design effect 1+(m-1)*ICC using the within-subject ICC of the personal-shrink ±2-day hit on clean_110 confirmed-ovulation cycles; ICC floored at 0. Cycle-length ICC is reported separately and is not the design effect.",
        },
        "ci_90pct_pm5pp": pack(ci_n),
        "power80_85_to_90": pack(lift_n),
        "extra": {name: pack(n) for name, n in plans.items()},
    }


def _json_safe(value):
    if isinstance(value, dict):
        return {str(k): _json_safe(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_json_safe(v) for v in value]
    if np is not None and isinstance(value, np.floating):
        value = float(value)
    elif np is not None and isinstance(value, np.integer):
        return int(value)
    elif np is not None and isinstance(value, np.bool_):
        return bool(value)
    if isinstance(value, float):
        if math.isnan(value) or math.isinf(value):
            return None
        return round(value, 6)
    return value


def assert_no_long_digits(payload: str) -> None:
    import re
    if re.search(r"\d{11,}", payload):
        raise RuntimeError("audit JSON contains an identifier-like digit run and was not written")


def run_audit(manifest_path: str, parquet_path: str, n_boot: int, seed: int) -> dict:
    rows = load_manifest(manifest_path)
    closed = [row for row in rows if cohort_mask(row, "closed_124")]
    cohorts = {}
    for name in ("closed_124", "clean_110", "tier_A+B", "tier_A_high", "tier_D"):
        subset = [row for row in rows if cohort_mask(row, name)]
        cohorts[name] = {
            "cycles": len(subset),
            "subjects": len({row["subject_id"] for row in subset}),
        }
    nights = load_l3_nights(parquet_path)
    clean = [row for row in rows if cohort_mask(row, "clean_110")]
    tier_a = [row for row in rows if cohort_mask(row, "tier_A_high")]
    tier_ab = [row for row in rows if cohort_mask(row, "tier_A+B")]
    ceilings = {
        "tier_A_high": ceiling_block(tier_a, closed, n_boot=n_boot, seed=seed),
        "tier_A+B": ceiling_block(tier_ab, closed, n_boot=n_boot, seed=seed + 1),
        "clean_110": ceiling_block(clean, closed, n_boot=n_boot, seed=seed + 2),
    }
    calendar_pm2 = ceilings["clean_110"]["personal_shrink"]["point"]["calendar_baseline"]["pm2"]
    endpoint_by_subject: dict[str, list[float]] = defaultdict(list)
    for row in ceiling_rows(clean, closed):
        endpoint_by_subject[str(row["subject_id"])].append(1.0 if row["abs_err_personal"] <= 2 else 0.0)
    summary = {
        "source_manifest": manifest_path,
        "source_temperatures": parquet_path,
        "definitions": {
            "closed": "cycle_complete true",
            "clean_110": "closed and data_tier in tier_A_high, tier_B_usable, tier_C_low_coverage (excludes tier_D_label_suspect)",
            "tier_A+B": "closed and data_tier in tier_A_high, tier_B_usable",
            "tier_A_high": "closed and data_tier == tier_A_high",
            "confirmed_ovulation": "ovulation_confirmed true and confirmed_ovulation_date present; includes manual and LH-strip sources",
        },
        "counts": {
            "manifest_rows": len(rows),
            "manifest_subjects": len({row["subject_id"] for row in rows}),
            "cohorts": cohorts,
            "closed_tier_counts": _tier_counts(closed),
        },
        "within_subject_sd": {
            "clean_110_cycle_length": within_subject_sd(clean, "cycle_length_days"),
            "clean_110_luteal": within_subject_sd([row for row in clean if confirmed_ovulation(row)], "luteal_length_days"),
            "tier_A_high_cycle_length": within_subject_sd(tier_a, "cycle_length_days"),
            "tier_A_high_luteal": within_subject_sd(tier_a, "luteal_length_days"),
            "tier_A+B_cycle_length": within_subject_sd(tier_ab, "cycle_length_days"),
            "tier_A+B_luteal": within_subject_sd([row for row in tier_ab if confirmed_ovulation(row)], "luteal_length_days"),
        },
        "missing_segments": {
            "clean_110": missing_segment_report(clean, nights),
            "tier_A+B": missing_segment_report(tier_ab, nights),
            "tier_A_high": missing_segment_report(tier_a, nights),
        },
        "confirmed_ovulation": {
            "closed_124": lh_distribution(closed),
            "clean_110": lh_distribution(clean),
            "tier_A+B": lh_distribution(tier_ab),
            "tier_A_high": lh_distribution(tier_a),
        },
        "ceilings": ceilings,
        "power": power_plan(clean, calendar_pm2, list(endpoint_by_subject.values())),
    }
    return _json_safe(summary)


def _tier_counts(rows: Sequence[Mapping]) -> dict:
    counts: dict[str, int] = defaultdict(int)
    for row in rows:
        counts[str(row.get("data_tier") or "unknown")] += 1
    return dict(counts)


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Menstrual causality and cluster-bootstrap audit")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--audit", action="store_true")
    parser.add_argument(
        "--manifest",
        default="/Users/museve/Projects/women_program/outputs/cycle_audit_20261202/anonymized_cycle_manifest.csv",
    )
    parser.add_argument(
        "--temperatures",
        default="/tmp/cycle_audit_20261202/cache_nightly_temperatures.parquet",
    )
    parser.add_argument("--out", default="")
    parser.add_argument("--n-boot", type=int, default=2000)
    parser.add_argument("--seed", type=int, default=20261207)
    parser.add_argument("--table", default="", help="Score an existing prediction CSV/JSON")
    args = parser.parse_args(argv)
    if args.self_test:
        result = run_self_test()
        print(json.dumps(result["checks"], sort_keys=True))
        print("self_test=" + ("PASS" if result["passed"] else "FAIL"))
        if not result["passed"]:
            return 1
    if args.audit:
        summary = run_audit(args.manifest, args.temperatures, args.n_boot, args.seed)
        text = json.dumps(summary, ensure_ascii=False, indent=2, sort_keys=True)
        assert_no_long_digits(text)
        if args.out:
            with open(args.out, "w", encoding="utf-8") as handle:
                handle.write(text)
                handle.write("\n")
            print("wrote", args.out)
        else:
            print(text)
    if args.table:
        table_rows = load_table(args.table)
        scored = score_table(table_rows, n_boot=args.n_boot, seed=args.seed)
        print(json.dumps(_json_safe(scored), ensure_ascii=False, indent=2))
    if not (args.self_test or args.audit or args.table):
        parser.print_help()
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
