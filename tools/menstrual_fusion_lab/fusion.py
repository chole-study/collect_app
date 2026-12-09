"""LOSO fusion on top of the six base predictors.

Weights see only rows from subjects other than the one being scored.
Each row is routed by a temperature regime. Cycle day is not a feature:
on a retrospective T-k slice it equals the label minus k.
"""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np
from scipy.optimize import minimize
from sklearn.ensemble import HistGradientBoostingRegressor
from sklearn.linear_model import HuberRegressor

from menstrual_fusion_lab.models import BASE_MODELS

FUSION_MODELS = ("fusion_bma", "fusion_ridge", "fusion_hgb")
PRIMARY_FUSION = "fusion_ridge"
TEMPERATURE_FAMILIES = (
    "family1_hier_bayes",
    "family2_hsmm",
    "family3_bocpd",
    "family4_harmonic",
    "family5_template",
)
# Regime 0 has not confirmed a rise. Regime 1 is the warm plateau.
# Regime 2 has a premenstrual drop. Weights are fit inside the regime.
REGIME_FAMILIES = {
    0: ("family1_hier_bayes",),
    1: ("family1_hier_bayes", "family4_harmonic", "family5_template"),
    2: ("family2_hsmm", "family3_bocpd", "family4_harmonic", "family5_template"),
}
# Evidence at or below this value keeps the frozen calendar / family-1 anchor.
# Day-14 coverage alone cannot cross it.
_GATE_LO = 0.28
_GATE_SPAN = 0.44


@dataclass
class FusionExample:
    subject_id: str
    elapsed: int
    coverage: float
    preds: dict[str, tuple[float, float]]
    true_length: float | None = None
    evidence: float = 0.0
    regime: int = 0


def evidence_gate(score: float) -> float:
    """0 while temperature evidence is weak, 1 once a rise or drop is clear."""
    return float(np.clip((float(score) - _GATE_LO) / _GATE_SPAN, 0.0, 1.0))


def _matrix(rows: list[FusionExample]) -> np.ndarray:
    """Base predictions and coverage only. No cycle day, no horizon label."""
    columns = []
    for name in BASE_MODELS:
        columns.append(np.array([row.preds[name][0] for row in rows], dtype=float))
        columns.append(np.array([row.preds[name][1] for row in rows], dtype=float))
    columns.append(np.array([row.coverage for row in rows], dtype=float))
    return np.column_stack(columns)


def _mae(rows: list[FusionExample], name: str) -> float:
    if not rows:
        return 9.0
    err = np.array([row.preds[name][0] - float(row.true_length) for row in rows], dtype=float)
    return float(np.mean(np.abs(err)))


def _within2(rows: list[FusionExample], name: str) -> float:
    if not rows:
        return 0.0
    hits = 0
    for row in rows:
        error = abs(float(np.rint(row.preds[name][0])) - float(row.true_length))
        hits += int(error <= 2.0)
    return hits / len(rows)


def _regime_of(row: FusionExample) -> int:
    regime = int(row.regime)
    return regime if regime in REGIME_FAMILIES else 0


def _precision_on(pool: list[FusionExample], names: tuple[str, ...] | list[str]) -> np.ndarray:
    calendar_mae = _mae(pool, "calendar_baseline")
    weights = []
    for name in names:
        err = np.array([row.preds[name][0] - float(row.true_length) for row in pool], dtype=float)
        mae = float(np.mean(np.abs(err))) if len(err) else 9.0
        if mae > calendar_mae + 0.05:
            weights.append(0.0)
            continue
        mse = float(np.mean(err ** 2)) if len(err) else 9.0
        weights.append(1.0 / max(mse, 0.81))
    out = np.asarray(weights, dtype=float)
    if float(out.sum()) <= 0.0:
        out = np.ones(len(names))
    return out / out.sum()


def _convex_on(pool: list[FusionExample], names: tuple[str, ...] | list[str]) -> np.ndarray:
    """Non-negative weights on the families that belong to one regime."""
    if len(names) == 1:
        return np.ones(1, dtype=float)
    uniform = np.full(len(names), 1.0 / len(names))
    if len(pool) < 8 or len({row.subject_id for row in pool}) < 4:
        return uniform
    calendar_mae = _mae(pool, "calendar_baseline")
    active = [name for name in names if _mae(pool, name) <= calendar_mae + 0.05]
    if not active:
        active = list(names)
    design = np.column_stack(
        [np.array([row.preds[name][0] for row in pool], dtype=float) for name in active]
    )
    target = np.array([float(row.true_length) for row in pool], dtype=float)

    def objective(weights: np.ndarray) -> float:
        resid = design @ weights - target
        abs_resid = np.abs(resid)
        loss = np.where(abs_resid <= 1.35, 0.5 * resid * resid, 1.35 * (abs_resid - 0.675))
        return float(np.mean(loss))

    start = np.full(len(active), 1.0 / len(active))
    result = minimize(
        objective,
        start,
        method="SLSQP",
        bounds=[(0.0, 1.0)] * len(active),
        constraints={"type": "eq", "fun": lambda weights: float(np.sum(weights) - 1.0)},
        options={"maxiter": 80, "ftol": 1e-8},
    )
    if not result.success or not np.all(np.isfinite(result.x)):
        return _precision_on(pool, names)
    solved = np.clip(np.asarray(result.x, dtype=float), 0.0, None)
    total = float(solved.sum())
    if total <= 0.0:
        return _precision_on(pool, names)
    solved = solved / total
    weights = np.zeros(len(names), dtype=float)
    for value, name in zip(solved, active):
        weights[list(names).index(name)] = float(value)
    return weights


def _regime_weights(train: list[FusionExample], kind: str) -> dict[int, np.ndarray]:
    fitted: dict[int, np.ndarray] = {}
    for regime, names in REGIME_FAMILIES.items():
        pool = [row for row in train if _regime_of(row) == regime and row.true_length is not None]
        if regime == 0 or len(names) == 1:
            fitted[regime] = np.ones(1, dtype=float)
            continue
        if kind == "bma":
            fitted[regime] = _precision_on(pool, names) if len(pool) >= 8 else np.full(len(names), 1.0 / len(names))
        else:
            fitted[regime] = _convex_on(pool, names)
    return fitted


def _apply_regime(rows: list[FusionExample], weights: dict[int, np.ndarray]) -> np.ndarray:
    out = []
    for row in rows:
        regime = _regime_of(row)
        names = REGIME_FAMILIES[regime]
        pred = 0.0
        for weight, name in zip(weights[regime], names):
            pred += float(weight) * row.preds[name][0]
        out.append(pred)
    return np.asarray(out, dtype=float)


def _standardize(train: np.ndarray, test: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    mu = train.mean(axis=0)
    sd = train.std(axis=0)
    sd[sd < 1e-6] = 1.0
    return (train - mu) / sd, (test - mu) / sd


def _clip(rows: list[FusionExample], values: np.ndarray) -> np.ndarray:
    clipped = []
    for row, value in zip(rows, values):
        clipped.append(float(np.clip(value, row.elapsed + 1.0, 60.0)))
    return np.asarray(clipped, dtype=float)


def _hgb_regime(train: list[FusionExample], test: list[FusionExample], fallback: np.ndarray) -> np.ndarray:
    """Tree inside regimes 1 and 2, using only that regime's family means.

    Regime 0 stays on family 1. The design has no cycle day.
    """
    predictions = fallback.copy()
    for regime in (1, 2):
        names = REGIME_FAMILIES[regime]
        pool = [row for row in train if _regime_of(row) == regime and row.true_length is not None]
        test_index = [index for index, row in enumerate(test) if _regime_of(row) == regime]
        if len(pool) < 18 or len({row.subject_id for row in pool}) < 6 or not test_index:
            continue
        design = np.column_stack(
            [np.array([row.preds[name][0] for row in pool], dtype=float) for name in names]
        )
        query = np.column_stack(
            [np.array([test[index].preds[name][0] for index in test_index], dtype=float) for name in names]
        )
        target = np.array([float(row.true_length) for row in pool], dtype=float)
        design_s, query_s = _standardize(design, query)
        model = HistGradientBoostingRegressor(
            loss="absolute_error",
            learning_rate=0.08,
            max_iter=80,
            max_depth=2,
            min_samples_leaf=12,
            l2_regularization=1.5,
            random_state=7,
        )
        try:
            model.fit(design_s, target)
            raw = np.asarray(model.predict(query_s), dtype=float)
        except Exception:
            try:
                linear = HuberRegressor(epsilon=1.35, alpha=1.2, max_iter=200)
                linear.fit(design_s, target)
                raw = np.asarray(linear.predict(query_s), dtype=float)
            except Exception:
                continue
        if not np.all(np.isfinite(raw)):
            continue
        for index, value in zip(test_index, raw):
            predictions[index] = float(value)
    return predictions


def fit_fusion(train: list[FusionExample], test: list[FusionExample]) -> dict[str, np.ndarray]:
    if not test:
        empty = np.zeros(0, dtype=float)
        return {name: empty for name in FUSION_MODELS}
    if not train:
        anchor_values = np.array([row.preds["family1_hier_bayes"][0] for row in test], dtype=float)
        clipped = _clip(test, anchor_values)
        return {name: clipped.copy() for name in FUSION_MODELS}
    bma = _clip(test, _apply_regime(test, _regime_weights(train, "bma")))
    if len(train) < 18 or len({row.subject_id for row in train}) < 6:
        return {"fusion_bma": bma, "fusion_ridge": bma.copy(), "fusion_hgb": bma.copy()}
    ridge = _clip(test, _apply_regime(test, _regime_weights(train, "ridge")))
    hgb_pred = _clip(test, _hgb_regime(train, test, ridge))
    return {"fusion_bma": bma, "fusion_ridge": ridge, "fusion_hgb": hgb_pred}
