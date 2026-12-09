"""Five causal cycle-onset families plus the frozen calendar baseline.

Personal length priors ignore history outside 21–45 days. The frozen calendar
baseline still uses the raw history. Every public predictor consumes a
``Context`` sliced at the as-of date. Nothing here reads cohort tier, LH,
or the current cycle's next menses date.
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from datetime import date, timedelta

import numpy as np

from menstrual_fusion_lab.load_data import NightSeries

BASE_MODELS = (
    "calendar_baseline",
    "family1_hier_bayes",
    "family2_hsmm",
    "family3_bocpd",
    "family4_harmonic",
    "family5_template",
)
CALENDAR_CENTER = 28.5
LUTEAL_CENTER = 13.8
# Physiological cycle window used by SkipTrack and the formal calendar prior.
# Lengths outside it are treated as missed or double cycles and do not enter
# a personal mean. The frozen calendar baseline does not use this filter.
PHYSIO_LENGTH_MIN = 21.0
PHYSIO_LENGTH_MAX = 45.0


@dataclass(frozen=True)
class Prior:
    mu: float
    scale: float
    n_cycles: int


@dataclass(frozen=True)
class Context:
    cycle_start: date
    as_of: date
    elapsed: int
    history_lengths: tuple[float, ...]
    rel_day: np.ndarray
    temp: np.ndarray
    iqr: np.ndarray
    dominant: np.ndarray
    band: np.ndarray
    prior: Prior
    luteal_mu: float
    luteal_sd: float
    trough_to_menses: float


def population_prior(lengths: list[float]) -> Prior:
    clean = [float(value) for value in lengths if 18.0 <= float(value) <= 60.0]
    if len(clean) < 3:
        return Prior(CALENDAR_CENTER, 3.5, len(clean))
    arr = np.asarray(clean, dtype=float)
    mu = float(np.median(arr))
    mad = float(np.median(np.abs(arr - mu)))
    scale = max(1.4, 1.4826 * mad)
    return Prior(mu, scale, len(clean))


def physiological_lengths(history: tuple[float, ...] | list[float]) -> tuple[float, ...]:
    """Drop cycle lengths outside the 21–45 day physiological window."""
    kept = []
    for value in history:
        length = float(value)
        if PHYSIO_LENGTH_MIN <= length <= PHYSIO_LENGTH_MAX:
            kept.append(length)
    return tuple(kept)


def calendar_length(history: tuple[float, ...] | list[float], center: float = CALENDAR_CENTER) -> tuple[float, float]:
    """Frozen audit calendar: recent cycles shrunk toward 28.5, no as-of update."""
    if not history:
        return center, 4.0
    recent = list(history)[-3:]
    if len(recent) >= 2:
        mu = (float(sum(recent)) + 1.5 * center) / (len(recent) + 1.5)
    else:
        mu = (float(recent[-1]) + 2.0 * center) / 3.0
    if len(history) >= 2:
        scale = float(np.std(np.asarray(history, dtype=float), ddof=1))
    else:
        scale = 3.5
    return float(mu), max(1.2, scale)


def _student_t_weights(xs: np.ndarray, loc: float, scale: float, df: float = 5.0) -> np.ndarray:
    z = (xs - loc) / max(scale, 1e-3)
    logp = -0.5 * (df + 1.0) * np.log1p((z * z) / df)
    logp -= logp.max()
    weights = np.exp(logp)
    total = float(weights.sum())
    if total <= 0.0 or not np.isfinite(total):
        weights = np.ones_like(xs)
        total = float(weights.sum())
    return weights / total


def truncated_student(loc: float, scale: float, lower: float, df: float = 5.0) -> tuple[float, float]:
    """Mean and sd of a discrete Student-t conditioned on length > lower."""
    start = int(math.floor(lower)) + 1
    xs = np.arange(max(16, start), 61, dtype=float)
    if len(xs) == 0:
        return float(lower + 1.0), 1.5
    weights = _student_t_weights(xs, loc, max(scale, 0.8), df=df)
    mean = float(np.dot(weights, xs))
    var = float(np.dot(weights, (xs - mean) ** 2))
    return mean, math.sqrt(max(var, 0.36))


def _slice_nights(series: NightSeries, start: date, as_of: date, lookback_days: int = 180) -> tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    left = start.toordinal() - lookback_days
    right = as_of.toordinal()
    mask = (series.ordinals >= left) & (series.ordinals <= right)
    if not np.any(mask):
        empty = np.zeros(0, dtype=float)
        return empty, empty, empty, empty, empty
    rel = series.ordinals[mask].astype(float) - float(start.toordinal())
    return rel, series.temp[mask], series.iqr[mask], series.dominant[mask], series.band[mask]


def causal_winsor(rel_day: np.ndarray, temp: np.ndarray) -> np.ndarray:
    """Clip one-night spikes to a trailing median ± 2 robust SD.

    The window uses only earlier nights, so a temperature after as-of cannot
    move a night that is still inside the slice. The SD floor keeps a real
    luteal step of about 0.3 C from being treated as a detached spike.
    """
    if len(temp) == 0:
        return temp.copy()
    order = np.argsort(rel_day, kind="mergesort")
    out = np.asarray(temp, dtype=float).copy()
    hist_t: list[float] = []
    hist_y: list[float] = []
    for index in order:
        value = float(temp[index])
        if not np.isfinite(value):
            continue
        if len(hist_y) >= 6:
            t_i = float(rel_day[index])
            window = [y for t, y in zip(hist_t, hist_y) if t_i - 14.0 <= t < t_i]
            if len(window) >= 6:
                sample = np.asarray(window[-9:], dtype=float)
                center = float(np.median(sample))
                mad = float(np.median(np.abs(sample - center)))
                scale = max(1.4826 * mad, 0.18)
                value = float(np.clip(value, center - 2.0 * scale, center + 2.0 * scale))
                out[index] = value
        hist_t.append(float(rel_day[index]))
        hist_y.append(value)
    return out


def causal_evidence(ctx: Context) -> float:
    """Coverage, rise, and premenstrual-drop strength on nights up to as-of.

    Cycle day is not an output. A long flat series stays near the coverage
    term, so the fusion gate does not open just because many days have passed.
    """
    rel, temp = _current_points(ctx)
    if ctx.elapsed < 0 or len(temp) == 0:
        return 0.0
    coverage = float(len(temp) / float(ctx.elapsed + 1))
    early = temp[(rel >= 3.0) & (rel <= 10.0)]
    if len(early) < 2:
        early = temp[: max(1, min(4, len(temp)))]
    base = float(np.median(early))
    late = temp[rel >= 12.0]
    if len(late) < 3:
        rise = 0.0
        drop = 0.0
    else:
        recent = late[-6:]
        lift = float(np.median(recent) - base)
        above = float(np.mean(recent > base + 0.12))
        rise = above * float(np.clip((lift - 0.08) / 0.20, 0.0, 1.0))
        peak = float(np.max(late))
        end = float(np.median(late[-2:]))
        drop = float(np.clip((peak - end - 0.04) / 0.18, 0.0, 1.0)) * rise
    raw = 0.25 * float(np.clip(coverage, 0.0, 1.0)) + 0.50 * rise + 0.25 * drop
    return float(np.clip(raw, 0.0, 1.0))


def causal_regime(ctx: Context) -> int:
    """Temperature-only state. 0 = no rise, 1 = plateau, 2 = premenstrual drop.

    The numeric cycle day is not an input. A drop is judged against the
    plateau that precedes the last two nights, so the fall itself does not
    erase the rise that confirmed it.
    """
    rel, temp = _current_points(ctx)
    if len(temp) < 8:
        return 0
    current = rel >= 0.0
    if int(current.sum()) < 8:
        return 0
    span = float(rel[current].max() - rel[current].min()) + 1.0
    if float(current.sum()) / max(span, 1.0) < 0.45:
        return 0
    early = temp[(rel >= 3.0) & (rel <= 10.0)]
    if len(early) < 2:
        early = temp[: min(4, len(temp))]
    baseline = float(np.median(early))
    late = temp[rel >= 12.0]
    if len(late) < 3:
        return 0
    plateau = late[:-2] if len(late) >= 5 else late
    recent = plateau[-6:]
    lift = float(np.median(recent) - baseline)
    above = float(np.mean(recent > baseline + 0.12))
    rise = above * float(np.clip((lift - 0.08) / 0.20, 0.0, 1.0))
    order = np.sort(late)
    peak = float(np.median(order[-3:])) if len(order) >= 3 else float(np.max(late))
    end = float(np.median(late[-2:]))
    drop = float(np.clip((peak - end - 0.04) / 0.18, 0.0, 1.0))
    if rise >= 0.50 and drop >= 0.50:
        return 2
    if rise >= 0.50:
        return 1
    return 0


def build_context(
    series: NightSeries | None,
    cycle_start: date,
    as_of: date,
    history_lengths: list[float],
    prior: Prior,
    luteal_mu: float,
    luteal_sd: float,
    trough_to_menses: float,
) -> Context:
    if as_of < cycle_start:
        raise ValueError("as_of is before cycle start")
    elapsed = (as_of - cycle_start).days
    if series is None:
        empty = np.zeros(0, dtype=float)
        rel, temp, iqr, dominant, band = empty, empty, empty, empty, empty
    else:
        rel, temp, iqr, dominant, band = _slice_nights(series, cycle_start, as_of)
    finite = np.isfinite(temp)
    rel_f = rel[finite]
    temp_f = causal_winsor(rel_f, temp[finite])
    return Context(
        cycle_start=cycle_start,
        as_of=as_of,
        elapsed=int(elapsed),
        history_lengths=tuple(float(value) for value in history_lengths),
        rel_day=rel_f,
        temp=temp_f,
        iqr=iqr[finite],
        dominant=dominant[finite],
        band=band[finite],
        prior=prior,
        luteal_mu=float(luteal_mu),
        luteal_sd=float(luteal_sd),
        trough_to_menses=float(trough_to_menses),
    )


def _current_points(ctx: Context) -> tuple[np.ndarray, np.ndarray]:
    mask = (ctx.rel_day >= 0.0) & (ctx.rel_day <= float(ctx.elapsed) + 1e-6)
    return ctx.rel_day[mask], ctx.temp[mask]


def _quality_penalty(ctx: Context) -> float:
    """Down-weight a noisy or poorly covered night. 1.0 means clean."""
    _, temp = _current_points(ctx)
    if len(temp) == 0:
        return 0.25
    coverage = len(temp) / float(ctx.elapsed + 1)
    penalty = 1.0
    if coverage < 0.45:
        penalty *= 0.55
    elif coverage < 0.70:
        penalty *= 0.8
    iqr = ctx.iqr[np.isfinite(ctx.iqr)]
    if len(iqr) and float(np.median(iqr)) > 1.05:
        penalty *= 0.75
    dominant = ctx.dominant[np.isfinite(ctx.dominant)]
    if len(dominant) and float(np.median(dominant)) < 0.45:
        penalty *= 0.8
    band = ctx.band[np.isfinite(ctx.band)]
    if len(band) and float(np.median(band)) > 1.4:
        penalty *= 0.85
    return float(np.clip(penalty, 0.2, 1.0))


def family1_hier_bayes(ctx: Context) -> tuple[float, float]:
    """Conditional survival on physiologically filtered history.

    Until the as-of date reaches the 21-day floor, no physiological length
    has been ruled out, so the prediction is the frozen calendar on the raw
    history. After that floor, lengths outside 21–45 days are dropped and
    the mean is E[L | L > elapsed]. One 90-day record then cannot own it.
    """
    raw_loc, raw_scale = calendar_length(ctx.history_lengths)
    if float(ctx.elapsed) + 1.0 < PHYSIO_LENGTH_MIN:
        return float(raw_loc), max(float(raw_scale), 0.9)
    history = physiological_lengths(ctx.history_lengths)
    pop_mu = ctx.prior.mu if ctx.prior.n_cycles else CALENDAR_CENTER
    pop_scale = ctx.prior.scale if ctx.prior.n_cycles else 3.5
    if history:
        loc, scale = calendar_length(history)
        if len(history) >= 3:
            recent_sd = float(np.std(np.asarray(history[-4:], dtype=float), ddof=1))
            scale = max(scale, 0.55 * recent_sd)
    else:
        loc, scale = pop_mu, pop_scale
    mean, sd = truncated_student(loc, max(scale, 1.1), float(ctx.elapsed))
    return mean, max(sd, 0.9)


def _daily_temperature(ctx: Context) -> tuple[np.ndarray, float]:
    daily = np.full(ctx.elapsed + 1, np.nan)
    rel, temp = _current_points(ctx)
    for day, value in zip(rel, temp):
        idx = int(round(float(day)))
        if 0 <= idx <= ctx.elapsed and np.isfinite(value):
            daily[idx] = float(value)
    finite_idx = np.flatnonzero(np.isfinite(daily))
    if len(finite_idx) == 0:
        return daily, float("nan")
    early_idx = finite_idx[(finite_idx >= 2) & (finite_idx <= 9)]
    if len(early_idx) >= 2:
        baseline = float(np.median(daily[early_idx]))
    else:
        baseline = float(np.median(daily[finite_idx[: min(6, len(finite_idx))]]))
    return daily, baseline


def _s2_days_ahead(nights_seen: int) -> float:
    """Days from as-of until menses given a drop that has already lasted this long."""
    weights = ((2, 0.25), (3, 0.50), (4, 0.25))
    num = 0.0
    den = 0.0
    for duration, weight in weights:
        if duration >= nights_seen:
            num += weight * (duration - nights_seen + 1)
            den += weight
    if den <= 0.0:
        return 1.0
    return max(1.0, num / den)


def _context_key(ctx: Context, calendar_mu: float, extra: tuple = ()) -> tuple:
    checksum = 0.0
    if len(ctx.temp):
        checksum = float(np.dot(ctx.temp, np.linspace(1.0, 1.7, len(ctx.temp))))
    return (
        ctx.cycle_start.toordinal(),
        ctx.as_of.toordinal(),
        int(ctx.elapsed),
        round(float(calendar_mu), 2),
        round(float(ctx.luteal_mu), 2),
        round(float(ctx.luteal_sd), 2),
        len(ctx.temp),
        round(checksum, 4),
        extra,
    )


_KERNEL_CACHE: dict[tuple, dict | None] = {}


def _earliest_rise(ctx: Context, calendar_mu: float) -> dict | None:
    """First day in the ovulation window with three nights above the follicular baseline."""
    daily, baseline = _daily_temperature(ctx)
    if not np.isfinite(baseline) or int(np.isfinite(daily).sum()) < 6:
        return None
    lo = max(8, int(math.floor(calendar_mu - 20.0)))
    hi = min(ctx.elapsed - 2, int(math.floor(calendar_mu - 8.0)))
    if hi < lo:
        return None
    for tau in range(lo, hi + 1):
        pre = daily[:tau]
        pre = pre[np.isfinite(pre)]
        post = daily[tau : min(len(daily), tau + 6)]
        post = post[np.isfinite(post)]
        if len(pre) < 3 or len(post) < 3:
            continue
        lift = float(np.median(post) - np.median(pre))
        if lift >= 0.15 and int(np.sum(post > baseline + 0.10)) >= 3:
            return {"tau": int(tau), "lift": lift, "daily": daily, "baseline": float(baseline)}
    return None


def _drop_forecast(ctx: Context, rise: dict | None, luteal: float) -> float | None:
    """Remaining days once the luteal plateau has fallen into the 2–4 day drop state.

    The window opens only in the last four days of the personal luteal prior,
    which is the support of that drop state. A forecast that disagrees with the
    no-rise survival mean by more than those four days is discarded by the caller.
    """
    if rise is None:
        return None
    tau = int(rise["tau"])
    if float(ctx.elapsed) < float(tau) + float(luteal) - 4.0:
        return None
    vals = rise["daily"][tau : ctx.elapsed + 1]
    vals = vals[np.isfinite(vals)]
    if len(vals) < 6:
        return None
    peak = float(np.median(np.sort(vals)[-3:]))
    end = float(np.median(vals[-2:]))
    if peak - end < 0.10:
        return None
    seen = 0
    for value in vals[::-1]:
        if float(value) <= peak - 0.08:
            seen += 1
        else:
            break
    return float(ctx.elapsed) + _s2_days_ahead(max(seen, 1))


def family2_hsmm(ctx: Context, calendar_mu: float) -> tuple[float, float]:
    """Three-state duration model. The drop state is the only one that leaves family 1."""
    cal, cal_sd = family1_hier_bayes(ctx)
    drop = _drop_forecast(ctx, _earliest_rise(ctx, calendar_mu), ctx.luteal_mu)
    if drop is None or abs(drop - cal) > 4.0:
        return cal, cal_sd
    pred = 0.80 * drop + 0.20 * cal
    pred = max(float(ctx.elapsed) + 1.0, min(60.0, pred))
    return float(pred), max(0.8, 0.75 * cal_sd)


def family3_bocpd(ctx: Context, calendar_mu: float) -> tuple[float, float]:
    """Student-t rise in the physiological window, then a drop-state survival update.

    Until the drop is confirmed, the forecast stays on the no-rise truncated
    baseline. A late changepoint plus a full luteal length was biased long.
    """
    cal, cal_sd = family1_hier_bayes(ctx)
    rise = _earliest_rise(ctx, calendar_mu)
    drop = _drop_forecast(ctx, rise, ctx.luteal_mu)
    if rise is None or drop is None or abs(drop - cal) > 4.0:
        return cal, cal_sd
    # Partial trust: the lift moves the Student-t posterior, but not to 1.
    p_shift = float(np.clip(0.50 + float(rise["lift"]), 0.55, 0.85))
    pred = p_shift * drop + (1.0 - p_shift) * cal
    pred = max(float(ctx.elapsed) + 1.0, min(60.0, pred))
    sd = math.sqrt(p_shift * 1.2**2 + (1.0 - p_shift) * cal_sd**2)
    return float(pred), max(sd, 0.7)

def _harmonic_design(t: np.ndarray, period: float, harmonics: int) -> tuple[np.ndarray, np.ndarray]:
    omega = 2.0 * math.pi / period
    cols = [np.ones_like(t), np.cos(omega * t), np.sin(omega * t)]
    dcols = [np.zeros_like(t), -omega * np.sin(omega * t), omega * np.cos(omega * t)]
    pen = [0.0, 0.05, 0.05]
    if harmonics >= 2 and len(t) >= 10:
        cols.extend([np.cos(2.0 * omega * t), np.sin(2.0 * omega * t)])
        dcols.extend([-2.0 * omega * np.sin(2.0 * omega * t), 2.0 * omega * np.cos(2.0 * omega * t)])
        pen.extend([3.0, 3.0])
    return np.column_stack(cols), np.asarray(pen, dtype=float)


def robust_harmonic_fit(t_days: np.ndarray, y_temp: np.ndarray, period_days: float, harmonics: int = 1) -> dict | None:
    mask = np.isfinite(t_days) & np.isfinite(y_temp)
    t = np.asarray(t_days[mask], dtype=float)
    y = np.asarray(y_temp[mask], dtype=float)
    if len(t) < 6 or period_days <= 10.0:
        return None
    med = float(np.median(y))
    mad = float(np.median(np.abs(y - med))) + 1e-6
    weights = np.ones_like(y)
    weights[y < med - max(0.85, 3.5 * mad)] = 0.08
    design, pen = _harmonic_design(t, period_days, harmonics)
    penalty = np.diag(pen)
    beta = np.zeros(design.shape[1])
    beta[0] = med
    delta = 0.22
    for _ in range(4):
        scale = np.sqrt(weights)
        lhs = (design * scale[:, None]).T @ (design * scale[:, None]) + penalty
        rhs = (design * scale[:, None]).T @ (y * scale)
        try:
            beta = np.linalg.solve(lhs, rhs)
        except np.linalg.LinAlgError:
            return None
        resid = y - design @ beta
        abs_r = np.abs(resid)
        weights = np.where(abs_r <= delta, 1.0, delta / np.maximum(abs_r, 1e-6))
        weights = np.where(resid < -0.55, weights * 0.25, weights)
    grid = np.linspace(0.0, float(period_days), int(round(period_days * 4)) + 1)
    harmonics_used = 2 if len(beta) == 5 else 1
    design_g, _ = _harmonic_design(grid, period_days, harmonics_used)
    # Derivative design uses the same columns in the same order.
    omega = 2.0 * math.pi / period_days
    dcols = [np.zeros_like(grid), -omega * np.sin(omega * grid), omega * np.cos(omega * grid)]
    if harmonics_used == 2:
        dcols.extend([-2.0 * omega * np.sin(2.0 * omega * grid), 2.0 * omega * np.cos(2.0 * omega * grid)])
    y_hat = design_g @ beta
    dy_hat = np.column_stack(dcols) @ beta
    lo_t = min(5.0, period_days * 0.22)
    hi_t = max(lo_t + 4.0, period_days - 8.0)
    trough_mask = (grid >= lo_t) & (grid <= hi_t)
    trough_idx = int(np.argmin(np.where(trough_mask, y_hat, np.inf)))
    t_trough = float(grid[trough_idx])
    peak_mask = grid >= min(t_trough + 3.0, period_days - 1.0)
    peak_idx = int(np.argmax(np.where(peak_mask, y_hat, -np.inf)))
    t_peak = float(grid[peak_idx])
    rise_mask = (grid >= t_trough) & (grid <= max(t_trough + 0.5, t_peak))
    up_idx = int(np.argmax(np.where(rise_mask, dy_hat, -np.inf)))
    t_up = float(grid[up_idx])
    y_fit = design @ beta
    ss_res = float(np.sum(weights * (y - y_fit) ** 2))
    y_mean = float(np.sum(weights * y) / max(float(np.sum(weights)), 1e-6))
    ss_tot = float(np.sum(weights * (y - y_mean) ** 2)) + 1e-9
    return {
        "period_days": float(period_days),
        "t_trough": t_trough,
        "t_up": t_up,
        "t_peak": t_peak,
        "amp": float(y_hat[peak_idx] - y_hat[trough_idx]),
        "r2": max(0.0, 1.0 - ss_res / ss_tot),
        "rmse": math.sqrt(ss_res / max(float(np.sum(weights)), 1.0)),
        "beta": beta,
        "harmonics": harmonics,
        "y_hat_end": float(y_hat[min(len(y_hat) - 1, int(round(min(period_days, max(t_days)) * 4)))]) if False else float("nan"),
        "grid": grid,
        "y_hat": y_hat,
        "dy_hat": dy_hat,
    }


def estimate_personal_phase(history: list[tuple[date, date, int]], series: NightSeries | None) -> tuple[float, float, float]:
    """Past-cycle luteal and trough-to-menses estimates. No LH labels."""
    estimates: list[float] = []
    if series is not None:
        for start, nxt, length in history:
            if length < 21 or length > 50:
                continue
            rel, temp, _, _, _ = _slice_nights(series, start, nxt - timedelta(days=1), lookback_days=0)
            finite = np.isfinite(rel) & np.isfinite(temp)
            rel = rel[finite]
            temp = causal_winsor(rel, temp[finite])
            fit = robust_harmonic_fit(rel, temp, float(length), harmonics=2)
            if fit is None or fit["amp"] < 0.20 or fit["r2"] < 0.18:
                continue
            luteal = float(length) - float(fit["t_up"])
            if 9.0 <= luteal <= 18.5:
                estimates.append(luteal)
    if estimates:
        luteal = (float(sum(estimates)) + 2.0 * LUTEAL_CENTER) / (len(estimates) + 2.0)
        sd = float(np.std(estimates, ddof=1)) if len(estimates) >= 2 else 1.3
        sd = float(np.clip(sd, 0.8, 2.2))
    else:
        luteal, sd = LUTEAL_CENTER, 1.4
    return luteal, sd, luteal + 3.2


def _subsample_history(t_days: np.ndarray, y_temp: np.ndarray, limit: int = 120) -> tuple[np.ndarray, np.ndarray]:
    if len(t_days) <= limit:
        return t_days, y_temp
    current = t_days >= -1.0
    cur_idx = np.flatnonzero(current)
    past_idx = np.flatnonzero(~current)
    if len(cur_idx) >= limit:
        keep = cur_idx[-limit:]
        return t_days[keep], y_temp[keep]
    budget = limit - int(len(cur_idx))
    if len(past_idx) > budget:
        pick = np.linspace(0, len(past_idx) - 1, budget).astype(int)
        past_idx = past_idx[pick]
    keep = np.sort(np.concatenate([past_idx, cur_idx]))
    return t_days[keep], y_temp[keep]


def _kernel_landmarks(ctx: Context, period_hint: float) -> dict | None:
    """Causal quasi-periodic biharmonic kernel on nights at or before as-of."""
    if ctx.elapsed < 12 or len(ctx.temp) < 8:
        return None
    t_days, y_temp = _subsample_history(ctx.rel_day, ctx.temp, 120)
    order = np.argsort(t_days, kind="mergesort")
    t_days = np.asarray(t_days[order], dtype=float)
    y_temp = np.asarray(y_temp[order], dtype=float)
    period = float(np.clip(period_hint, 24.0, 36.0))
    baseline = np.empty_like(y_temp)
    for index, stamp in enumerate(t_days):
        nearby = y_temp[np.abs(t_days - stamp) <= 13.0]
        baseline[index] = float(np.median(nearby)) if len(nearby) >= 4 else float(np.median(y_temp))
    mad = float(np.median(np.abs(y_temp - baseline))) + 1e-6
    weights = np.ones_like(y_temp)
    weights[y_temp < baseline - max(0.60, 3.2 * mad)] = 0.05
    weights[y_temp > baseline + max(0.80, 4.0 * mad)] = 0.15
    omega = 2.0 * math.pi / period
    omega2 = 2.0 * omega
    s_drift, l_drift = 0.35, 45.0
    s1, l1 = 1.00, 0.92 * period
    s2, l2 = 0.16, 0.80 * period

    def _kernel(left: np.ndarray, right: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        gap = left[:, None] - right[None, :]
        drift = (s_drift ** 2) * np.exp(-0.5 * (gap / l_drift) ** 2)
        env1 = (s1 ** 2) * np.exp(-0.5 * (gap / l1) ** 2)
        env2 = (s2 ** 2) * np.exp(-0.5 * (gap / l2) ** 2)
        cos1 = np.cos(omega * gap)
        sin1 = np.sin(omega * gap)
        cos2 = np.cos(omega2 * gap)
        sin2 = np.sin(omega2 * gap)
        value = drift + env1 * cos1 + env2 * cos2
        slope = (
            drift * (-gap / (l_drift ** 2))
            + env1 * (-(gap / (l1 ** 2)) * cos1 - omega * sin1)
            + env2 * (-(gap / (l2 ** 2)) * cos2 - omega2 * sin2)
        )
        return value, slope

    gram, _ = _kernel(t_days, t_days)
    delta = 0.20
    alpha = np.zeros_like(y_temp)
    level = float(np.median(y_temp))
    for _ in range(3):
        level = float(np.sum(weights * y_temp) / max(float(np.sum(weights)), 1e-6))
        ridge = 1.0 / np.maximum(weights, 0.02)
        try:
            alpha = np.linalg.solve(gram + np.diag(ridge), y_temp - level)
        except np.linalg.LinAlgError:
            return None
        fitted = level + gram @ alpha
        resid = y_temp - fitted
        abs_resid = np.abs(resid)
        weights = np.where(abs_resid <= delta, 1.0, delta / np.maximum(abs_resid, 1e-6))
        weights = np.where(resid < -0.50, weights * 0.20, weights)
    grid = np.arange(0.0, float(ctx.elapsed) + 0.01, 0.5)
    if len(grid) < 4:
        return None
    cross, cross_slope = _kernel(grid, t_days)
    curve = level + cross @ alpha
    slope = cross_slope @ alpha
    trough_region = (grid >= 5.0) & (grid <= max(8.0, float(ctx.elapsed) - 4.0))
    if not np.any(trough_region):
        trough_region = np.ones(len(grid), dtype=bool)
    t_trough = float(grid[trough_region][int(np.argmin(curve[trough_region]))])
    rise_region = (grid >= t_trough) & (grid <= min(float(ctx.elapsed), t_trough + 14.0))
    if int(np.sum(rise_region)) < 2:
        return None
    t_up = float(grid[rise_region][int(np.argmax(slope[rise_region]))])
    peak_region = (grid >= max(t_up, t_trough)) & (grid <= float(ctx.elapsed))
    if not np.any(peak_region):
        return None
    t_peak = float(grid[peak_region][int(np.argmax(curve[peak_region]))])
    trough_y = float(curve[int(np.argmin(np.abs(grid - t_trough)))])
    peak_y = float(curve[int(np.argmin(np.abs(grid - t_peak)))])
    amp = peak_y - trough_y
    drop = bool(
        t_peak <= float(ctx.elapsed) - 1.5
        and float(slope[-1]) < -0.008
        and (peak_y - float(curve[-1])) >= 0.06
    )
    cur_rel, cur_temp = _current_points(ctx)
    early = cur_temp[(cur_rel >= 4.0) & (cur_rel <= 10.0)]
    after = cur_temp[cur_rel >= t_up - 0.5]
    raw_lift = float(np.median(after) - np.median(early)) if len(after) >= 3 and len(early) >= 2 else 0.0
    confirmed = bool(amp >= 0.16 and raw_lift >= 0.12 and ctx.elapsed >= t_up + 2.0)
    return {
        "t_up": t_up,
        "t_peak": t_peak,
        "amp": float(amp),
        "drop": bool(drop and confirmed),
        "confirmed": confirmed,
    }


def family4_harmonic(ctx: Context, calendar_mu: float) -> tuple[float, float]:
    """Cross-cycle kernel phase lock: steepest rise + luteal, and peak + 5.75 days."""
    cal, cal_sd = family1_hier_bayes(ctx)
    if ctx.elapsed < 12 or len(ctx.temp) < 8:
        return cal, cal_sd
    key = _context_key(ctx, calendar_mu, extra=("kernel",))
    if key not in _KERNEL_CACHE:
        _KERNEL_CACHE[key] = _kernel_landmarks(ctx, calendar_mu)
    marks = _KERNEL_CACHE[key]
    if not marks or not marks["confirmed"]:
        return cal, cal_sd
    from_rise = float(marks["t_up"]) + float(ctx.luteal_mu)
    if marks["drop"]:
        from_peak = float(marks["t_peak"]) + 5.75
        phase = 0.50 * from_rise + 0.50 * from_peak
        conf = 0.70
    else:
        phase = from_rise
        conf = float(np.clip((float(marks["amp"]) - 0.12) / 0.30, 0.40, 0.80))
    conf *= _quality_penalty(ctx)
    pred = (1.0 - conf) * cal + conf * phase
    pred = max(float(ctx.elapsed) + 1.0, min(60.0, pred))
    return float(pred), max(1.0, cal_sd * (1.05 - 0.30 * conf))

def family5_template(ctx: Context, calendar_mu: float) -> tuple[float, float]:
    """Detrended biphasic template match plus shrunk luteal length."""
    rel, temp = _current_points(ctx)
    if len(temp) < 6:
        return family1_hier_bayes(ctx)
    level = float(np.median(temp))
    centered = temp - level
    best_score = float("inf")
    best_pred = calendar_mu
    best_delta = 0.0
    luteal = ctx.luteal_mu
    for ovulation in range(9, min(42, ctx.elapsed + 10)):
        expected = np.where(rel < ovulation, -0.08, 0.22)
        rise = (rel >= ovulation) & (rel < ovulation + 3)
        expected = expected.astype(float)
        expected[rise] = -0.08 + 0.30 * ((rel[rise] - ovulation) / 3.0)
        fall_start = ovulation + luteal - 3.0
        falling = rel >= fall_start
        if np.any(falling):
            expected[falling] = 0.22 - 0.18 * np.clip((rel[falling] - fall_start) / 4.0, 0.0, 1.0)
        resid = centered - expected
        sse = float(np.dot(resid, resid) / len(resid))
        pred = float(ovulation) + luteal
        score = sse + 0.0022 * (pred - calendar_mu) ** 2
        if ovulation > ctx.elapsed:
            score += 0.01 * (ovulation - ctx.elapsed)
        if score < best_score:
            best_score = score
            best_pred = pred
            best_delta = float(np.median(centered[rel >= ovulation])) if np.any(rel >= ovulation) else 0.0
    confirmed = best_delta >= 0.12 and best_pred > ctx.elapsed
    trust = _quality_penalty(ctx) * (0.75 if confirmed else 0.25)
    cal, cal_sd = family1_hier_bayes(ctx)
    # If the matched ovulation is still in the future and the curve is flat, do not pull early.
    if not confirmed and ctx.elapsed >= 20:
        floor = float(ctx.elapsed) + max(10.0, luteal - 2.5)
        best_pred = max(best_pred, min(calendar_mu + 6.0, floor))
    pred = trust * best_pred + (1.0 - trust) * cal
    pred = max(float(ctx.elapsed) + 1.0, pred)
    pred = float(np.clip(pred, calendar_mu - 6.0, calendar_mu + 9.0))
    pred = max(float(ctx.elapsed) + 1.0, pred)
    return pred, max(1.2, cal_sd * (1.15 - 0.4 * trust))


def predict_base(ctx: Context) -> dict[str, tuple[float, float]]:
    calendar_mu, calendar_sd = calendar_length(ctx.history_lengths)
    # Families see the filtered personal prior. The frozen baseline does not.
    prior_mu, _prior_sd = calendar_length(physiological_lengths(ctx.history_lengths))
    out = {
        "calendar_baseline": (calendar_mu, calendar_sd),
        "family1_hier_bayes": family1_hier_bayes(ctx),
        "family2_hsmm": family2_hsmm(ctx, prior_mu),
        "family3_bocpd": family3_bocpd(ctx, prior_mu),
        "family4_harmonic": family4_harmonic(ctx, prior_mu),
        "family5_template": family5_template(ctx, prior_mu),
    }
    clean: dict[str, tuple[float, float]] = {}
    for name, (mu, sd) in out.items():
        mu_f = float(mu)
        sd_f = float(sd)
        if not np.isfinite(mu_f):
            mu_f = calendar_mu
        if not np.isfinite(sd_f) or sd_f <= 0.0:
            sd_f = 3.0
        clean[name] = (mu_f, max(sd_f, 0.6))
    return clean
