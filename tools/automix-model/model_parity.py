"""Numerical contract checks shared by the model export and conversion tools."""
import numpy as np


def compare_logits(label, expected, actual, *, shape, max_abs, min_sign=1.0, sign_margin=0.0):
    expected = np.asarray(expected)
    actual = np.asarray(actual)
    if expected.shape != shape or actual.shape != shape:
        raise SystemExit(f"{label}: expected shape {shape}, got {expected.shape} and {actual.shape}")
    if not np.isfinite(expected).all() or not np.isfinite(actual).all():
        raise SystemExit(f"{label}: non-finite logits")
    diff = float(np.abs(expected.astype(np.float64) - actual.astype(np.float64)).max())
    # Near-zero logits can legitimately cross the sign boundary after rounding.
    decisive = np.abs(expected) > sign_margin
    sign = ((expected[decisive] > 0) == (actual[decisive] > 0)).mean() if decisive.any() else 1.0
    print(f"{label}: max |diff| = {diff:.3e}, decisive sign agreement = {sign:.5f}")
    if diff > max_abs or sign < min_sign:
        raise SystemExit(f"{label}: logits outside tolerance (max abs {max_abs}; min sign {min_sign})")
