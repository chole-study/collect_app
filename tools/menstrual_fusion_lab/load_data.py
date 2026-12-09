"""Load the frozen anonymized cycle manifest and nightly temperatures.

``user_id`` is used only to join the two files and is dropped before return.
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import date, datetime, timedelta
from pathlib import Path

import numpy as np
import pandas as pd

MANIFEST_PATH = Path(
    "/Users/museve/Projects/women_program/outputs/cycle_audit_20261202/anonymized_cycle_manifest.csv"
)
NIGHTS_PATH = Path("/tmp/cycle_audit_20261202/cache_nightly_temperatures.parquet")

TIER_A = "tier_A_high"
TIER_B = "tier_B_usable"
TIER_C = "tier_C_low_coverage"
COHORTS = {
    "tier_A_high": {TIER_A},
    "tier_A+B": {TIER_A, TIER_B},
    "clean_110": {TIER_A, TIER_B, TIER_C},
}
HORIZONS = ("D14", "D19", "D22", "T-10d", "T-7d", "T-5d", "T-3d")


@dataclass(frozen=True)
class Cycle:
    subject_id: str
    cycle_index: int
    start: date
    next_start: date
    length: int
    tier: str
    l3_rate_pct: float
    luteal_length_days: float | None
    ovulation_date: date | None


@dataclass(frozen=True)
class NightSeries:
    ordinals: np.ndarray
    temp: np.ndarray
    iqr: np.ndarray
    dominant: np.ndarray
    band: np.ndarray


@dataclass(frozen=True)
class Bundle:
    cycles: list[Cycle]
    nights: dict[str, NightSeries]
    subjects: list[str]


def _parse_date(value: object) -> date:
    text = str(value)[:10]
    return datetime.strptime(text, "%Y-%m-%d").date()


def _finite(series: pd.Series) -> np.ndarray:
    return pd.to_numeric(series, errors="coerce").to_numpy(dtype=float)


def _col(frame: pd.DataFrame, name: str) -> np.ndarray:
    if name not in frame.columns:
        return np.full(len(frame), np.nan)
    return _finite(frame[name])


def consensus_temperature(frame: pd.DataFrame) -> np.ndarray:
    """Inverse-quality blend of adaptive, formal, and raw nightly temperatures.

    Weights use only the same night's quality fields. A missing blend falls
    back to an eligible VivaLNK night, then the adaptive value. Values outside
    32.5–39.5 C are dropped. This is not a causal filter across nights; the
    rolling 2 SD winsor lives in the as-of slice.
    """
    n = len(frame)
    adap = _col(frame, "adap_temp_c")
    formal = _col(frame, "formal_temp_c")
    raw = _col(frame, "raw_median_c")
    dominant = _col(frame, "adap_dominant_frac")
    iqr = _col(frame, "raw_iqr_c")
    stable = _col(frame, "formal_stable_min")
    viva = _col(frame, "v12_viva_temp_c")
    acc = np.zeros(n, dtype=float)
    wsum = np.zeros(n, dtype=float)

    def _add(values: np.ndarray, weights: np.ndarray) -> None:
        mask = np.isfinite(values) & np.isfinite(weights) & (weights > 0.0)
        acc[mask] += values[mask] * weights[mask]
        wsum[mask] += weights[mask]

    adap_w = np.where(np.isfinite(dominant), np.clip(dominant, 0.30, 1.0), 0.70)
    _add(adap, 1.15 * adap_w)
    formal_w = np.where(np.isfinite(stable), np.clip((stable - 20.0) / 80.0, 0.35, 1.0), 0.75)
    _add(formal, 1.00 * formal_w)
    raw_w = np.where(np.isfinite(iqr), np.clip(0.55 / np.maximum(iqr, 0.20), 0.20, 1.0), 0.45)
    _add(raw, 0.55 * raw_w)
    out = np.full(n, np.nan, dtype=float)
    good = wsum > 0.0
    out[good] = acc[good] / wsum[good]
    if "eligible_l3" in frame.columns:
        eligible = frame["eligible_l3"].to_numpy(dtype=bool)
    else:
        eligible = np.zeros(n, dtype=bool)
    missing = ~np.isfinite(out)
    fallback = np.where(eligible & np.isfinite(viva), viva, adap)
    out[missing] = fallback[missing]
    out[(out < 32.5) | (out > 39.5)] = np.nan
    return out


def representative_temperature(frame: pd.DataFrame) -> np.ndarray:
    """Consensus nightly temperature used by every causal model."""
    return consensus_temperature(frame)


def load_bundle(
    manifest_path: Path = MANIFEST_PATH,
    nights_path: Path = NIGHTS_PATH,
) -> Bundle:
    manifest = pd.read_csv(manifest_path, dtype={"user_id": str, "subject_id": str})
    manifest["user_id"] = manifest["user_id"].str.strip()
    manifest["subject_id"] = manifest["subject_id"].str.strip()
    user_to_subject = (
        manifest.drop_duplicates("user_id").set_index("user_id")["subject_id"].to_dict()
    )
    cycles: list[Cycle] = []
    closed = manifest[manifest["cycle_complete"] == True].copy()  # noqa: E712
    for row in closed.itertuples(index=False):
        start = _parse_date(row.cycle_start)
        nxt = _parse_date(row.next_cycle_start)
        length = (nxt - start).days
        luteal = row.luteal_length_days
        luteal_value = None if pd.isna(luteal) else float(luteal)
        ovulation = None
        raw_ov = getattr(row, "confirmed_ovulation_date", None)
        if bool(row.ovulation_confirmed) and raw_ov is not None and not (isinstance(raw_ov, float) and pd.isna(raw_ov)) and str(raw_ov) not in {"", "nan", "NaT", "None"}:
            ovulation = _parse_date(raw_ov)
        cycles.append(
            Cycle(
                subject_id=str(row.subject_id),
                cycle_index=int(row.cycle_index),
                start=start,
                next_start=nxt,
                length=int(length),
                tier=str(row.data_tier),
                l3_rate_pct=float(row.l3_rate_pct) if pd.notna(row.l3_rate_pct) else float("nan"),
                luteal_length_days=luteal_value,
                ovulation_date=ovulation,
            )
        )
    cycles.sort(key=lambda item: (item.subject_id, item.start, item.cycle_index))

    nights = pd.read_parquet(nights_path)
    nights["user_id"] = nights["user_id"].astype(str).str.strip()
    nights["subject_id"] = nights["user_id"].map(user_to_subject)
    nights = nights[nights["subject_id"].notna()].copy()
    nights["day"] = pd.to_datetime(nights["check_date"]).dt.date
    nights["temp"] = consensus_temperature(nights)
    iqr = _finite(nights["raw_iqr_c"]) if "raw_iqr_c" in nights.columns else np.full(len(nights), np.nan)
    dominant = (
        _finite(nights["adap_dominant_frac"])
        if "adap_dominant_frac" in nights.columns
        else np.full(len(nights), np.nan)
    )
    if "adap_high_c" in nights.columns and "adap_low_c" in nights.columns:
        band = _finite(nights["adap_high_c"]) - _finite(nights["adap_low_c"])
    else:
        band = np.full(len(nights), np.nan)
    nights["iqr"] = iqr
    nights["dominant"] = dominant
    nights["band"] = band

    series: dict[str, NightSeries] = {}
    for subject_id, group in nights.groupby("subject_id", sort=False):
        group = group.sort_values("day")
        # One row per night. If duplicates exist, keep the finite-temperature row.
        group = group.drop_duplicates("day", keep="last")
        ordinals = np.array([day.toordinal() for day in group["day"]], dtype=np.int32)
        series[str(subject_id)] = NightSeries(
            ordinals=ordinals,
            temp=group["temp"].to_numpy(dtype=float),
            iqr=group["iqr"].to_numpy(dtype=float),
            dominant=group["dominant"].to_numpy(dtype=float),
            band=group["band"].to_numpy(dtype=float),
        )
    subjects = sorted({cycle.subject_id for cycle in cycles})
    return Bundle(cycles=cycles, nights=series, subjects=subjects)


def horizon_as_of(cycle: Cycle, horizon: str) -> date | None:
    """Return the as-of date, or None when menses has already started."""
    if horizon.startswith("D"):
        day = int(horizon[1:])
        as_of = cycle.start + timedelta(days=day - 1)
    elif horizon.startswith("T-") and horizon.endswith("d"):
        lead = int(horizon[2:-1])
        as_of = cycle.next_start - timedelta(days=lead)
    else:
        raise ValueError(f"unknown horizon {horizon}")
    if as_of < cycle.start or as_of >= cycle.next_start:
        return None
    return as_of
