"""Causal boundary, LOSO split, and numeric stability tests."""

from __future__ import annotations

from dataclasses import replace
from datetime import date, timedelta

import numpy as np
import pytest

from menstrual_fusion_lab.evaluate import _history, score_loso
from menstrual_fusion_lab.fusion import FusionExample, evidence_gate, fit_fusion
from menstrual_fusion_lab.load_data import Bundle, Cycle, NightSeries, horizon_as_of
from menstrual_fusion_lab.models import (
    BASE_MODELS,
    Context,
    Prior,
    build_context,
    calendar_length,
    causal_evidence,
    causal_regime,
    family1_hier_bayes,
    family2_hsmm,
    family3_bocpd,
    family4_harmonic,
    predict_base,
    truncated_student,
)


def _cycle(subject: str, index: int, start: date, length: int, tier: str = "tier_A_high") -> Cycle:
    return Cycle(
        subject_id=subject,
        cycle_index=index,
        start=start,
        next_start=start + timedelta(days=length),
        length=length,
        tier=tier,
        l3_rate_pct=80.0,
        luteal_length_days=14.0,
        ovulation_date=start + timedelta(days=14),
    )


def _series(start: date, values: list[float]) -> NightSeries:
    ordinals = np.array([(start + timedelta(days=i)).toordinal() for i in range(len(values))], dtype=np.int32)
    temp = np.asarray(values, dtype=float)
    nan = np.full(len(values), np.nan)
    return NightSeries(ordinals, temp, nan, np.ones(len(values)), nan)


def _context(series: NightSeries, start: date, elapsed: int, history: list[float]) -> Context:
    return build_context(
        series,
        start,
        start + timedelta(days=elapsed),
        history,
        Prior(28.5, 2.5, 20),
        13.8,
        1.2,
        17.0,
    )


def test_truncated_student_moves_forward_after_the_mode() -> None:
    early, _ = truncated_student(29.0, 2.0, 0.0)
    late, late_sd = truncated_student(29.0, 2.0, 34.0)
    assert late > early
    assert late > 34.0
    assert late_sd > 0.0


def test_calendar_baseline_ignores_elapsed_and_stays_finite() -> None:
    mu, sd = calendar_length((30.0, 28.0, 31.0))
    assert 27.0 < mu < 32.0
    assert sd > 0.0
    series = _series(date(2026, 1, 1), [36.2] * 40)
    early = _context(series, date(2026, 1, 1), 13, [30.0, 28.0, 31.0])
    late = _context(series, date(2026, 1, 1), 24, [30.0, 28.0, 31.0])
    assert predict_base(early)["calendar_baseline"] == predict_base(late)["calendar_baseline"]
    assert family1_hier_bayes(late)[0] > family1_hier_bayes(early)[0]


def test_future_temperature_and_missing_nights_do_not_change_predictions() -> None:
    start = date(2026, 3, 1)
    cool = [36.15 + (0.02 if i % 5 == 0 else 0.0) for i in range(14)]
    warm = [36.45] * 20
    values = cool + warm
    series = _series(start, values)
    ctx = _context(series, start, 21, [29.0, 30.0])
    original = predict_base(ctx)
    bumped = series.temp.copy()
    future = series.ordinals > (start + timedelta(days=21)).toordinal()
    bumped[future] = bumped[future] + 5.0
    mutated = NightSeries(series.ordinals, bumped, series.iqr, series.dominant, series.band)
    altered = predict_base(_context(mutated, start, 21, [29.0, 30.0]))
    for name in BASE_MODELS:
        assert altered[name][0] == pytest.approx(original[name][0], abs=1e-8)
        assert np.isfinite(original[name][0])
        assert np.isfinite(original[name][1])
        assert original[name][1] > 0.0


def test_flat_and_step_series_stay_in_range() -> None:
    start = date(2026, 4, 1)
    flat = predict_base(_context(_series(start, [36.3] * 30), start, 22, [28.0, 29.0]))
    step_values = [36.1] * 14 + [36.45] * 16
    step = predict_base(_context(_series(start, step_values), start, 24, [29.0, 28.0]))
    for preds in (flat, step):
        for name in BASE_MODELS:
            assert 16.0 <= preds[name][0] <= 60.0
    # A late flat series must not keep a menses date that already passed.
    assert flat["family3_bocpd"][0] >= 23.0
    assert step["family2_hsmm"][0] >= 25.0


def test_history_is_leave_future_cycles_out() -> None:
    start = date(2026, 1, 1)
    cycles = [
        _cycle("SUBJ_a", 1, start, 28),
        _cycle("SUBJ_a", 2, start + timedelta(days=28), 30),
        _cycle("SUBJ_a", 3, start + timedelta(days=58), 29),
        _cycle("SUBJ_b", 1, start, 40),
    ]
    bundle = Bundle(cycles=cycles, nights={}, subjects=["SUBJ_a", "SUBJ_b"])
    history = _history(bundle, cycles[1])
    assert [item[2] for item in history] == [28]
    assert horizon_as_of(cycles[0], "D22") == start + timedelta(days=21)
    short = _cycle("SUBJ_a", 9, start, 18)
    assert horizon_as_of(short, "D22") is None


def test_loso_fusion_does_not_train_on_the_held_out_subject() -> None:
    start = date(2026, 5, 1)
    cycles = []
    nights = {}
    for s_index, subject in enumerate(("SUBJ_a", "SUBJ_b", "SUBJ_c", "SUBJ_d")):
        for c_index, length in enumerate((28, 30, 27), start=1):
            cycle_start = start + timedelta(days=(c_index - 1) * 32 + s_index)
            cycles.append(_cycle(subject, c_index, cycle_start, length))
        values = []
        for _ in range(3):
            values.extend([36.1] * 13 + [36.42] * 15 + [36.2] * 4)
        nights[subject] = _series(start, values)
    bundle = Bundle(cycles=cycles, nights=nights, subjects=["SUBJ_a", "SUBJ_b", "SUBJ_c", "SUBJ_d"])
    rows = score_loso(bundle)
    held = [row for row in rows if row.subject_id == "SUBJ_a" and row.horizon == "D19"]
    assert held
    for row in held:
        for name in ("fusion_bma", "fusion_ridge", "fusion_hgb"):
            assert name in row.preds
            assert np.isfinite(row.preds[name][0])
    # The fusion fitter itself must accept a train fold that excludes the test id.
    train = [
        FusionExample("SUBJ_b", 18, 0.8, {name: (29.0, 2.0) for name in BASE_MODELS}, 30.0),
        FusionExample("SUBJ_c", 18, 0.8, {name: (28.0, 2.0) for name in BASE_MODELS}, 27.0),
        FusionExample("SUBJ_d", 13, 0.7, {name: (29.0, 2.0) for name in BASE_MODELS}, 28.0),
        FusionExample("SUBJ_b", 13, 0.9, {name: (30.0, 1.5) for name in BASE_MODELS}, 31.0),
        FusionExample("SUBJ_c", 21, 0.6, {name: (27.0, 2.5) for name in BASE_MODELS}, 27.0),
        FusionExample("SUBJ_d", 21, 0.8, {name: (28.0, 2.0) for name in BASE_MODELS}, 29.0),
    ]
    test = [FusionExample("SUBJ_a", 18, 0.8, {name: (29.0, 2.0) for name in BASE_MODELS}, None)]
    fused = fit_fusion(train, test)
    assert set(fused) == {"fusion_bma", "fusion_ridge", "fusion_hgb"}
    assert all(np.isfinite(values[0]) for values in fused.values())
    assert "SUBJ_a" not in {row.subject_id for row in train}


def test_tk_cycle_day_is_not_a_fusion_feature() -> None:
    """A T-3 slice has cycle day = length - 3. Fusion must not copy that offset."""
    subjects = [f"SUBJ_{index}" for index in range(6)]
    train = []
    for index, length in enumerate((26, 27, 28, 29, 30, 31, 32, 33, 34, 26, 28, 30, 27, 29, 31, 32, 33, 34)):
        preds = {name: (28.0, 2.0) for name in BASE_MODELS}
        train.append(
            FusionExample(
                subjects[index % 6],
                elapsed=length - 3,
                coverage=1.0,
                preds=preds,
                true_length=float(length),
            )
        )
    test = [
        FusionExample(
            "SUBJ_held",
            elapsed=10,
            coverage=1.0,
            preds={name: (28.0, 2.0) for name in BASE_MODELS},
            true_length=None,
        )
    ]
    fused = fit_fusion(train, test)
    for name, values in fused.items():
        # The leaked answer on this T-3-shaped row would be elapsed + 3.
        assert abs(float(values[0]) - 13.0) > 4.0


def _pack(calendar: float, family1: float, other: float) -> dict[str, tuple[float, float]]:
    preds = {name: (other, 1.5) for name in BASE_MODELS}
    preds["calendar_baseline"] = (calendar, 1.5)
    preds["family1_hier_bayes"] = (family1, 1.5)
    return preds


def test_three_state_hsmm_shortens_after_a_premenstrual_drop() -> None:
    start = date(2026, 6, 1)
    history = [29.0, 30.0, 28.0]
    flat = family2_hsmm(_context(_series(start, [36.20] * 30), start, 24, history), 29.0)[0]
    drop_values = [36.08] * 13 + [36.42] * 9 + [36.12] * 3
    drop = family2_hsmm(_context(_series(start, drop_values), start, 24, history), 29.0)[0]
    assert flat > 28.0
    assert 25.0 < drop < flat - 1.0


def test_student_t_bocpd_ignores_a_one_night_spike() -> None:
    start = date(2026, 7, 1)
    history = [29.0, 28.0]
    clean_values = [36.10] * 14 + [36.42] * 16
    spiked = list(clean_values)
    spiked[10] = 37.40
    clean = family3_bocpd(_context(_series(start, clean_values), start, 24, history), 29.0)[0]
    noisy = family3_bocpd(_context(_series(start, spiked), start, 24, history), 29.0)[0]
    assert 25.0 <= clean <= 33.0
    assert abs(clean - noisy) < 1.25


def test_cross_cycle_kernel_locks_the_drop_and_ignores_future_nights() -> None:
    start = date(2026, 2, 1)
    origin = start - timedelta(days=28)
    previous = [36.05] * 14 + [36.42] * 10 + [36.10] * 4
    current = [36.05] * 13 + [36.42] * 9 + [36.12] * 3
    history = [28.0, 29.0]
    clean = family4_harmonic(_context(_series(origin, previous + current), start, 24, history), 28.5)
    future = family4_harmonic(
        _context(_series(origin, previous + current + [42.0] * 8), start, 24, history),
        28.5,
    )
    flat = family1_hier_bayes(_context(_series(origin, previous + current), start, 24, history))[0]
    assert clean[0] == pytest.approx(future[0], abs=1e-8)
    assert np.isfinite(clean[1])
    assert 24.0 < clean[0] < flat - 0.8


def test_long_flat_series_does_not_open_the_evidence_gate() -> None:
    start = date(2026, 1, 1)
    early = _context(_series(start, [36.20] * 20), start, 13, [28.0, 29.0])
    late = _context(_series(start, [36.20] * 40), start, 30, [28.0, 29.0])
    assert causal_evidence(early) <= 0.28
    assert evidence_gate(causal_evidence(early)) == 0.0
    assert causal_evidence(late) < 0.40
    assert evidence_gate(causal_evidence(late)) < 0.30


def test_low_evidence_fusion_anchors_the_survival_model() -> None:
    subjects = [f"SUBJ_{index}" for index in range(6)]
    train = []
    for index in range(18):
        train.append(
            FusionExample(
                subjects[index % 6],
                elapsed=13,
                coverage=0.9,
                preds=_pack(30.0, 24.0, 18.0),
                true_length=30.0,
                evidence=0.05,
                regime=0,
            )
        )
    test = [
        FusionExample(
            "SUBJ_held",
            elapsed=13,
            coverage=0.9,
            preds=_pack(30.0, 24.0, 18.0),
            true_length=None,
            evidence=0.05,
            regime=0,
        )
    ]
    fused = fit_fusion(train, test)
    for name in ("fusion_bma", "fusion_ridge", "fusion_hgb"):
        assert fused[name][0] == pytest.approx(24.0, abs=0.05)


def test_high_evidence_fusion_is_a_convex_combination_of_the_families() -> None:
    subjects = [f"SUBJ_{index}" for index in range(6)]
    train = []
    for index in range(18):
        train.append(
            FusionExample(
                subjects[index % 6],
                elapsed=18,
                coverage=0.95,
                preds=_pack(20.0, 32.0, 32.0),
                true_length=32.0,
                evidence=0.95,
                regime=1,
            )
        )
    test = [
        FusionExample(
            "SUBJ_held",
            elapsed=10,
            coverage=0.95,
            preds=_pack(20.0, 32.0, 32.0),
            true_length=None,
            evidence=0.95,
            regime=1,
        )
    ]
    fused = fit_fusion(train, test)
    for name in ("fusion_bma", "fusion_ridge"):
        assert fused[name][0] == pytest.approx(32.0, abs=0.15)
        assert fused[name][0] > 26.0


def test_extreme_history_cycle_does_not_own_the_personal_prior() -> None:
    start = date(2026, 2, 1)
    series = _series(start, [36.2] * 40)
    early = predict_base(_context(series, start, 13, [90.0]))
    assert early["calendar_baseline"][0] > 45.0
    assert early["family1_hier_bayes"][0] == pytest.approx(early["calendar_baseline"][0])
    late = predict_base(_context(series, start, 24, [90.0]))
    assert late["calendar_baseline"][0] > 45.0
    assert late["family1_hier_bayes"][0] < 36.0
    mixed = predict_base(_context(series, start, 24, [90.0, 29.0, 30.0]))
    assert mixed["calendar_baseline"][0] > mixed["family1_hier_bayes"][0] + 3.0
    assert 26.0 < mixed["family1_hier_bayes"][0] < 36.0


def test_regime_follows_temperature_and_ignores_elapsed() -> None:
    start = date(2026, 8, 1)
    history = [29.0, 30.0, 28.0]
    flat = _context(_series(start, [36.20] * 30), start, 24, history)
    rise = _context(_series(start, [36.05] * 14 + [36.40] * 16), start, 24, history)
    drop = _context(_series(start, [36.05] * 13 + [36.42] * 9 + [36.12] * 4), start, 24, history)
    assert causal_regime(flat) == 0
    assert causal_regime(rise) == 1
    assert causal_regime(drop) == 2
    assert causal_regime(replace(drop, elapsed=40)) == causal_regime(drop)
    assert causal_regime(replace(rise, elapsed=40)) == causal_regime(rise)
    assert causal_regime(replace(flat, elapsed=40)) == causal_regime(flat)
    preds = _pack(40.0, 40.0, 28.0)
    preds["family4_harmonic"] = (29.0, 1.0)
    preds["family5_template"] = (29.0, 1.0)
    train = []
    for index in range(18):
        train.append(
            FusionExample(
                f"SUBJ_{index % 6}",
                elapsed=20,
                coverage=0.9,
                preds=preds,
                true_length=28.0,
                evidence=0.9,
                regime=2,
            )
        )
    early = FusionExample("SUBJ_held", 10, 0.9, preds, None, 0.9, 2)
    late = FusionExample("SUBJ_held", 22, 0.9, preds, None, 0.9, 2)
    early_pred = fit_fusion(train, [early])["fusion_ridge"][0]
    late_pred = fit_fusion(train, [late])["fusion_ridge"][0]
    assert early_pred == pytest.approx(late_pred, abs=0.05)
    assert abs(float(early_pred) - 13.0) > 4.0
    assert abs(float(late_pred) - 25.0) > 1.0
    assert 27.0 < float(early_pred) < 30.0
