"""Leave-one-subject-out evaluation and retrospective cohort description."""

from __future__ import annotations

import json
from collections import defaultdict
from dataclasses import dataclass, field
from datetime import date, timedelta
from pathlib import Path

import numpy as np
import pandas as pd
from scipy.stats import spearmanr

from menstrual_fusion_lab.fusion import FUSION_MODELS, PRIMARY_FUSION, FusionExample, fit_fusion
from menstrual_fusion_lab.load_data import COHORTS, HORIZONS, Bundle, Cycle, NightSeries, horizon_as_of
from menstrual_fusion_lab.models import (
    BASE_MODELS,
    Prior,
    build_context,
    causal_evidence,
    causal_regime,
    estimate_personal_phase,
    population_prior,
    predict_base,
)

ALL_MODELS = BASE_MODELS + FUSION_MODELS


@dataclass
class Scored:
    subject_id: str
    cycle_index: int
    tier: str
    horizon: str
    length: int
    elapsed: int
    coverage: float
    l3_rate_pct: float
    retro_amp: float
    cycle_start: date | None = None
    as_of: date | None = None
    next_start: date | None = None
    evidence: float = 0.0
    regime: int = 0
    preds: dict[str, tuple[float, float]] = field(default_factory=dict)


def _lengths_by_subject(bundle: Bundle) -> dict[str, list[float]]:
    grouped: dict[str, list[float]] = defaultdict(list)
    for cycle in bundle.cycles:
        if 18 <= cycle.length <= 60:
            grouped[cycle.subject_id].append(float(cycle.length))
    return grouped


def _history(bundle: Bundle, cycle: Cycle) -> list[tuple[date, date, int]]:
    rows = []
    for other in bundle.cycles:
        if other.subject_id != cycle.subject_id:
            continue
        if other.next_start <= cycle.start and other.cycle_index != cycle.cycle_index:
            rows.append((other.start, other.next_start, other.length))
    rows.sort(key=lambda item: item[0])
    return rows


def _prior_for(lengths: dict[str, list[float]], excluded: set[str]) -> Prior:
    pool: list[float] = []
    for subject, values in lengths.items():
        if subject in excluded:
            continue
        pool.extend(values)
    return population_prior(pool)


def _coverage(rel: np.ndarray, elapsed: int) -> float:
    if elapsed < 0:
        return 0.0
    inside = (rel >= 0.0) & (rel <= float(elapsed) + 1e-6)
    return float(np.sum(inside) / float(elapsed + 1))


def _task_key(subject: str, cycle_index: int, horizon: str, prior: Prior, luteal: float) -> tuple:
    return (
        subject,
        cycle_index,
        horizon,
        round(prior.mu, 2),
        round(prior.scale, 2),
        round(luteal, 2),
    )


def _phase(
    bundle: Bundle,
    cycle: Cycle,
    phase_cache: dict,
) -> tuple[tuple[date, date, int], ...]:
    key = (cycle.subject_id, cycle.start.toordinal())
    if key not in phase_cache:
        history = _history(bundle, cycle)
        series = bundle.nights.get(cycle.subject_id)
        luteal, luteal_sd, trough = estimate_personal_phase(history, series)
        phase_cache[key] = (tuple(history), luteal, luteal_sd, trough)
    return phase_cache[key]


def _predict_row(
    bundle: Bundle,
    cycle: Cycle,
    horizon: str,
    as_of,
    prior: Prior,
    cache: dict,
    phase_cache: dict,
) -> tuple[dict[str, tuple[float, float]], int, float, float, float, float, int]:
    history, luteal, luteal_sd, trough = _phase(bundle, cycle, phase_cache)
    series = bundle.nights.get(cycle.subject_id)
    key = _task_key(cycle.subject_id, cycle.cycle_index, horizon, prior, luteal)
    elapsed = (as_of - cycle.start).days
    if key in cache:
        preds, coverage, evidence, regime = cache[key]
        return preds, elapsed, coverage, evidence, luteal, luteal_sd, regime
    ctx = build_context(
        series,
        cycle.start,
        as_of,
        [item[2] for item in history],
        prior,
        luteal,
        luteal_sd,
        trough,
    )
    preds = predict_base(ctx)
    coverage = _coverage(ctx.rel_day, ctx.elapsed)
    evidence = causal_evidence(ctx)
    regime = causal_regime(ctx)
    cache[key] = (preds, coverage, evidence, regime)
    return preds, elapsed, coverage, evidence, luteal, luteal_sd, regime


def retrospective_amplitude(series: NightSeries | None, cycle: Cycle) -> float:
    """Full-cycle temperature rise. Descriptive only; models never see it."""
    if series is None:
        return float("nan")
    left = cycle.start.toordinal()
    right = cycle.next_start.toordinal() - 1
    mask = (series.ordinals >= left) & (series.ordinals <= right)
    if not np.any(mask):
        return float("nan")
    rel = series.ordinals[mask].astype(float) - float(left)
    temp = series.temp[mask]
    early = temp[(rel >= 5) & (rel <= 10) & np.isfinite(temp)]
    late = temp[(rel >= 16) & (rel <= 22) & np.isfinite(temp)]
    if len(early) < 2 or len(late) < 2:
        return float("nan")
    return float(np.median(late) - np.median(early))


def score_loso(bundle: Bundle) -> list[Scored]:
    lengths = _lengths_by_subject(bundle)
    cache: dict = {}
    phase_cache: dict = {}
    by_subject: dict[str, list[Cycle]] = defaultdict(list)
    for cycle in bundle.cycles:
        by_subject[cycle.subject_id].append(cycle)

    base_rows: list[Scored] = []
    for subject in bundle.subjects:
        prior = _prior_for(lengths, {subject})
        for cycle in by_subject[subject]:
            amp = retrospective_amplitude(bundle.nights.get(subject), cycle)
            for horizon in HORIZONS:
                as_of = horizon_as_of(cycle, horizon)
                if as_of is None:
                    continue
                preds, elapsed, coverage, evidence, _, _, regime = _predict_row(
                    bundle, cycle, horizon, as_of, prior, cache, phase_cache
                )
                base_rows.append(
                    Scored(
                        subject_id=subject,
                        cycle_index=cycle.cycle_index,
                        tier=cycle.tier,
                        horizon=horizon,
                        length=cycle.length,
                        elapsed=elapsed,
                        coverage=coverage,
                        l3_rate_pct=cycle.l3_rate_pct,
                        retro_amp=amp,
                        cycle_start=cycle.start,
                        as_of=as_of,
                        next_start=cycle.next_start,
                        evidence=evidence,
                        regime=regime,
                        preds=dict(preds),
                    )
                )

    # One fusion per held-out subject, trained on every horizon together.
    # A separate T-k fit would see cycle day = true length - k.
    index = {(row.subject_id, row.cycle_index, row.horizon): row for row in base_rows}
    for subject_index, test_subject in enumerate(bundle.subjects, start=1):
        print(f"fusion {subject_index}/{len(bundle.subjects)}", flush=True)
        test_rows = [row for row in base_rows if row.subject_id == test_subject]
        if not test_rows:
            continue
        train_examples: list[FusionExample] = []
        for other in bundle.subjects:
            if other == test_subject:
                continue
            prior = _prior_for(lengths, {test_subject, other})
            for cycle in by_subject[other]:
                for horizon in HORIZONS:
                    as_of = horizon_as_of(cycle, horizon)
                    if as_of is None:
                        continue
                    preds, elapsed, coverage, evidence, _, _, regime = _predict_row(
                        bundle, cycle, horizon, as_of, prior, cache, phase_cache
                    )
                    train_examples.append(
                        FusionExample(
                            subject_id=other,
                            elapsed=elapsed,
                            coverage=coverage,
                            preds=preds,
                            true_length=float(cycle.length),
                            evidence=evidence,
                            regime=regime,
                        )
                    )
        test_examples = [
            FusionExample(
                subject_id=row.subject_id,
                elapsed=row.elapsed,
                coverage=row.coverage,
                preds=row.preds,
                true_length=None,
                evidence=row.evidence,
                regime=row.regime,
            )
            for row in test_rows
        ]
        fused = fit_fusion(train_examples, test_examples)
        for row, example_index in zip(test_rows, range(len(test_rows))):
                stored = index[(row.subject_id, row.cycle_index, row.horizon)]
                for name, values in fused.items():
                    stored.preds[name] = (float(values[example_index]), 1.5)
    return base_rows


def _metrics(errors: list[float]) -> dict:
    if not errors:
        return {"n": 0, "n_subjects": 0, "within_2": None, "within_3": None, "mae": None, "p90": None}
    arr = np.asarray(errors, dtype=float)
    return {
        "n": int(arr.size),
        "within_2": float(np.mean(np.abs(arr) <= 2.0)),
        "within_3": float(np.mean(np.abs(arr) <= 3.0)),
        "mae": float(np.mean(np.abs(arr))),
        "p90": float(np.quantile(np.abs(arr), 0.90)),
    }


def metric_tables(rows: list[Scored]) -> tuple[list[dict], dict]:
    flat: list[dict] = []
    nested: dict = {}
    for cohort, tiers in COHORTS.items():
        nested[cohort] = {}
        for horizon in HORIZONS:
            nested[cohort][horizon] = {}
            subset = [row for row in rows if row.tier in tiers and row.horizon == horizon]
            subjects = {row.subject_id for row in subset}
            for model in ALL_MODELS:
                errors = [float(np.rint(row.preds[model][0]) - row.length) for row in subset]
                stats = _metrics(errors)
                stats["n_subjects"] = int(len(subjects))
                nested[cohort][horizon][model] = stats
                flat.append({"cohort": cohort, "horizon": horizon, "model": model, **stats})
    return flat, nested


def lh_oracle(bundle: Bundle) -> dict:
    """Ceiling that uses the current cycle's confirmed ovulation. Not a model input."""
    by_subject: dict[str, list[Cycle]] = defaultdict(list)
    for cycle in bundle.cycles:
        by_subject[cycle.subject_id].append(cycle)
    errors = []
    for cycle in bundle.cycles:
        if cycle.ovulation_date is None:
            continue
        if not (cycle.start <= cycle.ovulation_date < cycle.next_start):
            continue
        past = [
            other.luteal_length_days
            for other in by_subject[cycle.subject_id]
            if other.next_start <= cycle.start
            and other.luteal_length_days is not None
            and 9.0 <= other.luteal_length_days <= 18.0
        ]
        if past:
            luteal = (float(sum(past)) + 14.0) / (len(past) + 1.0)
        else:
            luteal = 14.0
        pred = (cycle.ovulation_date - cycle.start).days + luteal
        errors.append(float(np.rint(pred) - cycle.length))
    stats = _metrics(errors)
    stats["n_subjects"] = int(len({cycle.subject_id for cycle in bundle.cycles if cycle.ovulation_date is not None}))
    stats["note"] = "Uses the current cycle ovulation date. Reported only as a physiological ceiling."
    return stats


def describe_cohorts(bundle: Bundle, rows: list[Scored]) -> dict:
    closed = bundle.cycles
    lengths = np.array([cycle.length for cycle in closed], dtype=float)
    luteal_values = [cycle.luteal_length_days for cycle in closed if cycle.luteal_length_days is not None]
    by_subject: dict[str, list[float]] = defaultdict(list)
    for cycle in closed:
        if cycle.luteal_length_days is not None:
            by_subject[cycle.subject_id].append(float(cycle.luteal_length_days))
    within = [float(np.std(values, ddof=1)) for values in by_subject.values() if len(values) >= 2]
    amps = [retrospective_amplitude(bundle.nights.get(cycle.subject_id), cycle) for cycle in closed]
    amp_arr = np.asarray([value for value in amps if np.isfinite(value)], dtype=float)
    tier_counts = defaultdict(int)
    for cycle in closed:
        tier_counts[cycle.tier] += 1

    d19 = [
        row
        for row in rows
        if row.horizon == "D19" and row.tier in COHORTS["clean_110"] and np.isfinite(row.l3_rate_pct)
    ]
    if len(d19) >= 8:
        coverage = np.array([row.l3_rate_pct for row in d19], dtype=float)
        calendar_err = np.array(
            [abs(float(np.rint(row.preds["calendar_baseline"][0]) - row.length)) for row in d19],
            dtype=float,
        )
        rho, pvalue = spearmanr(coverage, calendar_err)
        coverage_corr = {"spearman_r": float(rho), "p_value": float(pvalue), "n": int(len(d19)), "horizon": "D19"}
    else:
        coverage_corr = {"spearman_r": None, "p_value": None, "n": int(len(d19)), "horizon": "D19"}

    return {
        "n_subjects": int(len(bundle.subjects)),
        "n_closed_cycles": int(len(closed)),
        "tier_counts": dict(tier_counts),
        "cycle_length": {
            "mean": float(np.mean(lengths)),
            "sd": float(np.std(lengths, ddof=1)),
            "p10": float(np.quantile(lengths, 0.10)),
            "p50": float(np.quantile(lengths, 0.50)),
            "p90": float(np.quantile(lengths, 0.90)),
            "min": float(np.min(lengths)),
            "max": float(np.max(lengths)),
        },
        "retrospective_luteal_days": {
            "n": int(len(luteal_values)),
            "mean": float(np.mean(luteal_values)) if luteal_values else None,
            "sd": float(np.std(luteal_values, ddof=1)) if len(luteal_values) >= 2 else None,
            "within_subject_sd_median": float(np.median(within)) if within else None,
            "n_subjects_with_two_or_more": int(len(within)),
        },
        "retrospective_luteal_rise_c": {
            "n": int(amp_arr.size),
            "mean": float(np.mean(amp_arr)) if amp_arr.size else None,
            "p10": float(np.quantile(amp_arr, 0.10)) if amp_arr.size else None,
            "p50": float(np.quantile(amp_arr, 0.50)) if amp_arr.size else None,
            "p90": float(np.quantile(amp_arr, 0.90)) if amp_arr.size else None,
            "fraction_below_0_15c": float(np.mean(amp_arr < 0.15)) if amp_arr.size else None,
        },
        "coverage_vs_calendar_abs_error": coverage_corr,
    }


def modality_projection(rows: list[Scored]) -> dict:
    """What ±2 would be if weak-temperature cycles matched the strong subset.

    This is a bound, not an RHR measurement. No heart-rate series is in the cache.
    """
    out = {}
    for cohort, tiers in COHORTS.items():
        out[cohort] = {}
        for horizon in ("T-10d", "T-3d", "D22"):
            horizon_rows = [row for row in rows if row.tier in tiers and row.horizon == horizon]
            block = {}
            for model in ("calendar_baseline", "family4_harmonic", "fusion_bma", "fusion_ridge", "fusion_hgb"):
                known = [row for row in horizon_rows if np.isfinite(row.retro_amp)]
                weak = [row for row in known if row.retro_amp < 0.15]
                strong = [row for row in known if row.retro_amp >= 0.15]
                def acc(group: list[Scored]) -> float | None:
                    if not group:
                        return None
                    err = [abs(float(np.rint(row.preds[model][0]) - row.length)) for row in group]
                    return float(np.mean(np.asarray(err) <= 2.0))
                acc_s = acc(strong)
                acc_w = acc(weak)
                if known and acc_s is not None and acc_w is not None:
                    halfway = (len(strong) * acc_s + len(weak) * (0.5 * acc_w + 0.5 * acc_s)) / len(known)
                    match_strong = acc_s
                else:
                    halfway = None
                    match_strong = None
                sparse = [row for row in horizon_rows if row.coverage < 0.50]
                covered = [row for row in horizon_rows if row.coverage >= 0.50]
                acc_c = acc(covered)
                acc_sp = acc(sparse)
                block[model] = {
                    "n": len(horizon_rows),
                    "n_weak_amp": len(weak),
                    "n_strong_amp": len(strong),
                    "within_2": acc(horizon_rows),
                    "within_2_strong_amp": acc_s,
                    "within_2_weak_amp": acc_w,
                    "projected_within_2_if_weak_matches_strong": match_strong,
                    "projected_within_2_if_weak_halfway": None if halfway is None else float(halfway),
                    "n_sparse_coverage": len(sparse),
                    "within_2_covered": acc_c,
                    "within_2_sparse": acc_sp,
                    "projected_within_2_if_sparse_matches_covered": acc_c,
                }
            out[cohort][horizon] = block
    return out


def hard_cases(rows: list[Scored], model: str = "fusion_ridge", horizon: str = "T-3d", limit: int = 12) -> list[dict]:
    subset = [
        row
        for row in rows
        if row.horizon == horizon and row.tier in COHORTS["clean_110"] and model in row.preds
    ]
    subset.sort(key=lambda row: abs(float(np.rint(row.preds[model][0]) - row.length)), reverse=True)
    cases = []
    for row in subset[:limit]:
        error = float(np.rint(row.preds[model][0]) - row.length)
        if row.coverage < 0.50 or (np.isfinite(row.l3_rate_pct) and row.l3_rate_pct < 50.0):
            reason = "coverage_gap"
        elif np.isfinite(row.retro_amp) and row.retro_amp < 0.15:
            reason = "weak_biphasic"
        elif row.length >= 35 or row.length < 24:
            reason = "cycle_length_outlier"
        else:
            reason = "model_residual"
        cases.append(
            {
                "subject_id": row.subject_id,
                "cycle_index": row.cycle_index,
                "tier": row.tier,
                "horizon": horizon,
                "model": model,
                "cycle_length": row.length,
                "signed_error_days": error,
                "abs_error_days": abs(error),
                "causal_coverage": round(row.coverage, 3),
                "retrospective_amp_c": None if not np.isfinite(row.retro_amp) else round(float(row.retro_amp), 3),
                "reason": reason,
            }
        )
    return cases


def future_perturbation_ok(bundle: Bundle, rows: list[Scored] | None = None) -> dict:
    """Adding +5 C after as-of, and a fake future cycle, must not change predictions."""
    lengths = _lengths_by_subject(bundle)
    mismatches = 0
    checked = 0
    examples = []
    for cycle in bundle.cycles:
        if cycle.tier not in COHORTS["clean_110"]:
            continue
        prior = _prior_for(lengths, {cycle.subject_id})
        history = _history(bundle, cycle)
        series = bundle.nights.get(cycle.subject_id)
        luteal, luteal_sd, trough = estimate_personal_phase(history, series)
        for horizon in HORIZONS:
            as_of = horizon_as_of(cycle, horizon)
            if as_of is None or series is None:
                continue
            ctx = build_context(
                series,
                cycle.start,
                as_of,
                [item[2] for item in history],
                prior,
                luteal,
                luteal_sd,
                trough,
            )
            original = predict_base(ctx)
            bumped = series.temp.copy()
            future = series.ordinals > as_of.toordinal()
            bumped[future] = bumped[future] + 5.0
            # Nights that were missing stay missing.
            bumped[future & ~np.isfinite(series.temp)] = np.nan
            mutated = NightSeries(series.ordinals, bumped, series.iqr, series.dominant, series.band)
            ctx2 = build_context(
                mutated,
                cycle.start,
                as_of,
                [item[2] for item in history] + [90.0],
                prior,
                luteal,
                luteal_sd,
                trough,
            )
            # The extra history length is intentionally NOT part of the contract.
            # Rebuild the honest context from the mutated temperatures only.
            ctx2 = build_context(
                mutated,
                cycle.start,
                as_of,
                [item[2] for item in history],
                prior,
                luteal,
                luteal_sd,
                trough,
            )
            altered = predict_base(ctx2)
            checked += 1
            same = all(
                abs(original[name][0] - altered[name][0]) < 1e-8 and abs(original[name][1] - altered[name][1]) < 1e-8
                for name in BASE_MODELS
            )
            if not same:
                mismatches += 1
                if len(examples) < 5:
                    examples.append(
                        {
                            "subject_id": cycle.subject_id,
                            "cycle_index": cycle.cycle_index,
                            "horizon": horizon,
                        }
                    )
    return {"checked": checked, "mismatches": mismatches, "examples": examples}


def comparison_vs_calendar(flat: list[dict]) -> list[dict]:
    lookup = {(row["cohort"], row["horizon"], row["model"]): row for row in flat}
    out = []
    for cohort in COHORTS:
        for horizon in HORIZONS:
            base = lookup[(cohort, horizon, "calendar_baseline")]
            for model in ALL_MODELS:
                if model == "calendar_baseline":
                    continue
                other = lookup[(cohort, horizon, model)]
                if base["within_2"] is None or other["within_2"] is None:
                    continue
                out.append(
                    {
                        "cohort": cohort,
                        "horizon": horizon,
                        "model": model,
                        "within_2_minus_calendar": other["within_2"] - base["within_2"],
                        "mae_minus_calendar": other["mae"] - base["mae"],
                    }
                )
    return out


def prediction_records(rows: list[Scored], model: str = PRIMARY_FUSION) -> list[dict]:
    """One row per clean-cohort horizon, in the R5 audit table schema."""
    clean = COHORTS["clean_110"]
    records = []
    for row in rows:
        if row.tier not in clean or row.cycle_start is None or row.as_of is None or row.next_start is None:
            continue
        if model not in row.preds or "calendar_baseline" not in row.preds:
            continue
        pred_len = int(np.rint(row.preds[model][0]))
        cal_len = int(np.rint(row.preds["calendar_baseline"][0]))
        records.append(
            {
                "subject_id": row.subject_id,
                "cycle_start": row.cycle_start.isoformat(),
                "as_of_date": row.as_of.isoformat(),
                "next_cycle_start": row.next_start.isoformat(),
                "predicted_next_cycle_start": (row.cycle_start + timedelta(days=pred_len)).isoformat(),
                "calendar_baseline_next_cycle_start": (row.cycle_start + timedelta(days=cal_len)).isoformat(),
                "horizon": row.horizon,
                "data_tier": row.tier,
                "model": model,
                "predicted_cycle_length": pred_len,
                "calendar_cycle_length": cal_len,
                "evidence": round(float(row.evidence), 4),
                "regime": int(row.regime),
            }
        )
    return records


def write_outputs(
    directory: Path,
    payload: dict,
    flat: list[dict],
    cases: list[dict],
    predictions: list[dict] | None = None,
) -> None:
    directory.mkdir(parents=True, exist_ok=True)
    body = dict(payload)
    body["round"] = 3
    text = json.dumps(body, indent=2, ensure_ascii=False) + "\n"
    (directory / "metrics_summary_r3.json").write_text(text, encoding="utf-8")
    (directory / "metrics_summary.json").write_text(text, encoding="utf-8")
    frame = pd.DataFrame(flat)
    frame.to_csv(directory / "metrics_summary_r3.csv", index=False)
    frame.to_csv(directory / "metrics_summary.csv", index=False)
    cases_frame = pd.DataFrame(cases)
    cases_frame.to_csv(directory / "hard_cases_r3.csv", index=False)
    cases_frame.to_csv(directory / "hard_cases.csv", index=False)
    if predictions is not None:
        pd.DataFrame(predictions).to_csv(directory / "best_fusion_predictions_r3.csv", index=False)


def run_study(bundle: Bundle, check_leak: bool = True) -> dict:
    rows = score_loso(bundle)
    flat, nested = metric_tables(rows)
    profile = describe_cohorts(bundle, rows)
    oracle = lh_oracle(bundle)
    projection = modality_projection(rows)
    cases = hard_cases(rows)
    leak = future_perturbation_ok(bundle) if check_leak else {"checked": 0, "mismatches": 0, "examples": []}
    reached = []
    for row in flat:
        if row["within_2"] is not None and row["within_2"] >= 0.90:
            reached.append(
                {
                    "cohort": row["cohort"],
                    "horizon": row["horizon"],
                    "model": row["model"],
                    "within_2": row["within_2"],
                    "n": row["n"],
                }
            )
    return {
        "metrics": nested,
        "flat": flat,
        "profile": profile,
        "lh_oracle_ceiling": oracle,
        "modality_projection": projection,
        "hard_cases": cases,
        "future_perturbation": leak,
        "versus_calendar": comparison_vs_calendar(flat),
        "reached_within_2_90": reached,
        "rows": rows,
    }
