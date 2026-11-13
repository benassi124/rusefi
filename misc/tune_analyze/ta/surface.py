"""Smooth surfaces over a VE table: filling cells from their neighbours, spreading corrections, checking shape.

All three jobs are one least-squares problem.  Every cell that is an *anchor* pulls the surface towards its value
with a weight; a thin-plate term (second differences, taken with the real RPM and load spacing of the bins) keeps
the surface smooth, and a small membrane term (first differences) stops it from overshooting where there are no
anchors.  Cells with weight 0 are simply carried by their neighbours.

The solve is tiny (one unknown per cell), so it is done exactly with the normal equations and the smoothness
matrix is cached per table geometry.
"""
from __future__ import annotations

from functools import lru_cache
from typing import Optional, Tuple

import numpy as np


def _spacing(bins: np.ndarray) -> np.ndarray:
    """Bin positions in units of the median bin spacing, so both axes weigh alike."""
    b = np.asarray(bins, dtype=np.float64)
    d = np.diff(b)
    med = float(np.median(d)) if d.size else 1.0
    return b / (med if med > 0 else 1.0)


@lru_cache(maxsize=32)
def _penalty(x_key: bytes, y_key: bytes, nr: int, nc: int, tension: float) -> np.ndarray:
    """P^T P of the smoothness operator for one table geometry."""
    x = np.frombuffer(x_key, dtype=np.float64)
    y = np.frombuffer(y_key, dtype=np.float64)
    n = nr * nc
    rows = []

    def idx(r, c):
        return r * nc + c

    def add(entries, scale=1.0):
        row = np.zeros(n)
        for k, v in entries:
            row[k] += v * scale
        rows.append(row)

    for r in range(nr):                         # d2/dx2
        for c in range(1, nc - 1):
            h1, h2 = x[c] - x[c - 1], x[c + 1] - x[c]
            f = 2.0 / (h1 + h2)
            add([(idx(r, c - 1), f / h1), (idx(r, c), -f / h1 - f / h2), (idx(r, c + 1), f / h2)])
    for c in range(nc):                         # d2/dy2
        for r in range(1, nr - 1):
            h1, h2 = y[r] - y[r - 1], y[r + 1] - y[r]
            f = 2.0 / (h1 + h2)
            add([(idx(r - 1, c), f / h1), (idx(r, c), -f / h1 - f / h2), (idx(r + 1, c), f / h2)])
    s2 = np.sqrt(2.0)
    for r in range(nr - 1):                     # d2/dxdy (twice, as in the thin-plate energy)
        for c in range(nc - 1):
            f = s2 / ((x[c + 1] - x[c]) * (y[r + 1] - y[r]))
            add([(idx(r, c), f), (idx(r + 1, c + 1), f), (idx(r + 1, c), -f), (idx(r, c + 1), -f)])
    if tension > 0:
        st = np.sqrt(tension)
        for r in range(nr):
            for c in range(nc - 1):
                add([(idx(r, c), -1.0), (idx(r, c + 1), 1.0)], st / (x[c + 1] - x[c]))
        for c in range(nc):
            for r in range(nr - 1):
                add([(idx(r, c), -1.0), (idx(r + 1, c), 1.0)], st / (y[r + 1] - y[r]))
    p = np.asarray(rows)
    return p.T @ p


def _ptp(shape: Tuple[int, int], rpm_bins: np.ndarray, load_bins: np.ndarray, tension: float) -> np.ndarray:
    x, y = _spacing(rpm_bins), _spacing(load_bins)
    return _penalty(x.tobytes(), y.tobytes(), shape[0], shape[1], float(tension))


def fit_field(values: np.ndarray, weights: np.ndarray, rpm_bins: np.ndarray, load_bins: np.ndarray,
              smooth: float = 1.0, tension: float = 0.08, ridge: float = 0.0) -> np.ndarray:
    """The smooth field through ``values`` under per-cell ``weights`` (any real numbers, e.g. log corrections).

    ``smooth`` scales the smoothness penalty against a weight of 1; ``ridge`` pulls every cell towards zero,
    which is what makes a correction fade out away from the cells that carry it."""
    values = np.asarray(values, dtype=np.float64)
    shape = values.shape
    w = np.maximum(np.asarray(weights, dtype=np.float64).ravel(), 0.0)
    z = np.where(w > 0, values.ravel(), 0.0)
    a = smooth * _ptp(shape, rpm_bins, load_bins, tension)
    a = a + np.diag(w + ridge + 1e-9)
    return np.linalg.solve(a, w * z).reshape(shape)


def fit_surface(values: np.ndarray, weights: np.ndarray, rpm_bins: np.ndarray, load_bins: np.ndarray,
                smooth: float = 1.0, tension: float = 0.08) -> np.ndarray:
    """The smooth surface through a table of positive numbers (fitted on the logarithm)."""
    z = np.log(np.maximum(np.asarray(values, dtype=np.float64), 1e-3))
    centre = float(np.average(z, weights=np.maximum(weights, 0.0))) if np.any(np.asarray(weights) > 0) else float(z.mean())
    return np.exp(fit_field(z - centre, weights, rpm_bins, load_bins, smooth, tension) + centre)


def fill_cells(values: np.ndarray, fill: np.ndarray, anchor_weight: np.ndarray, rpm_bins: np.ndarray,
               load_bins: np.ndarray, tension: float = 0.08) -> np.ndarray:
    """``values`` with the ``fill`` cells replaced by the surface carried by the other cells.

    ``anchor_weight`` (0..1) says how strongly each non-fill cell pulls the surface: 1 for a measured, trusted
    cell, less for a cell that was never measured.  Against the smoothness term every weight above about 0.02
    is close to a fixed point, so in practice the surface passes through all the cells that are not filled and
    the weight only matters for cells given almost none.  Cells outside ``fill`` are returned unchanged."""
    values = np.asarray(values, dtype=np.float64)
    fill = np.asarray(fill, dtype=bool)
    if not fill.any():
        return values.copy()
    w = np.where(fill, 0.0, np.maximum(anchor_weight, 0.0)) * 400.0
    if not (w > 0).any():
        return values.copy()
    surf = fit_surface(values, w, rpm_bins, load_bins, smooth=1.0, tension=tension)
    out = values.copy()
    out[fill] = surf[fill]
    return out


def spread_corrections(log_corr: np.ndarray, weight: np.ndarray, rpm_bins: np.ndarray, load_bins: np.ndarray,
                       reach: float = 1.0) -> np.ndarray:
    """Carry measured log-corrections into the cells around them, fading with distance.

    ``weight`` is > 0 where a correction is known.  ``reach`` is roughly the distance in cells at which a third
    of a lone correction is still applied; 0 returns the corrections untouched (zero elsewhere)."""
    known = weight > 0
    if reach <= 0 or not known.any():
        return np.where(known, log_corr, 0.0)
    ridge = 1.0 / (4.0 * reach ** 4)
    field = fit_field(np.where(known, log_corr, 0.0), np.where(known, 60.0 * np.maximum(weight, 0.05), 0.0),
                      rpm_bins, load_bins, smooth=1.0, tension=0.25, ridge=ridge)
    return np.where(known, log_corr, field)


def shape_residual(values: np.ndarray, rpm_bins: np.ndarray, load_bins: np.ndarray, weights: Optional[np.ndarray] = None,
                   smooth: float = 0.6, tension: float = 0.02, limit_pct: float = 9.0, rounds: int = 4) -> np.ndarray:
    """How far each cell stands out from the smooth surface through the others, in percent (+ = sticks up).

    Robust: cells that stand out more than ``limit_pct`` lose their pull and the surface is refitted, so one bad
    cell does not drag its neighbours into looking bad too."""
    values = np.maximum(np.asarray(values, dtype=np.float64), 1e-3)
    base = np.ones(values.shape) if weights is None else np.asarray(weights, dtype=np.float64).copy()
    w = base.copy()
    res = np.zeros(values.shape)
    for _ in range(max(rounds, 1)):
        surf = fit_surface(values, w, rpm_bins, load_bins, smooth=smooth, tension=tension)
        res = (np.log(values) - np.log(surf)) * 100.0
        new_w = np.where(np.abs(res) > limit_pct, 0.0, base)
        if np.array_equal(new_w, w):
            break
        w = new_w
    return res


def enclosed(cells: np.ndarray, anchors: np.ndarray, rows: int = 2, cols: int = 3) -> np.ndarray:
    """Which of ``cells`` lie between anchors: anchors above and below in the cell's own column (within ``rows``)
    or left and right in its own row (within ``cols``).  Between anchors a surface interpolates; anywhere else it
    would extrapolate, which is a guess about the table's shape rather than a measurement of it.  Anchors that
    sit only diagonally (all in the next row, say, for a cell in the table's top row) do not enclose a cell."""
    nr, nc = cells.shape
    out = np.zeros(cells.shape, dtype=bool)
    for r, c in zip(*np.nonzero(cells)):
        below = anchors[max(r - rows, 0):r, c].any()
        above = anchors[r + 1:r + 1 + rows, c].any()
        left = anchors[r, max(c - cols, 0):c].any()
        right = anchors[r, c + 1:c + 1 + cols].any()
        out[r, c] = (below and above) or (left and right)
    return out


def enclosing_span(field: np.ndarray, anchors: np.ndarray, rows: int = 2, cols: int = 3) -> Tuple[np.ndarray, np.ndarray]:
    """(lowest, highest) value of ``field`` among the anchors that ``enclosed`` looks for around every cell: in
    the cell's own column within ``rows`` and in its own row within ``cols``, the cell itself left out.
    (+inf, -inf) where there are none."""
    nr, nc = field.shape
    low = np.full(field.shape, np.inf)
    high = np.full(field.shape, -np.inf)
    for r in range(nr):
        for c in range(nc):
            column = [(rr, c) for rr in range(max(r - rows, 0), min(r + rows, nr - 1) + 1) if rr != r]
            row = [(r, cc) for cc in range(max(c - cols, 0), min(c + cols, nc - 1) + 1) if cc != c]
            values = [field[p] for p in column + row if anchors[p] and np.isfinite(field[p])]
            if values:
                low[r, c], high[r, c] = min(values), max(values)
    return low, high


def neighbours(field: np.ndarray, known: np.ndarray) -> np.ndarray:
    """The 8-neighbours of every cell as a stack (8, rows, cols); NaN where there is no neighbour or it is not known."""
    nr, nc = field.shape
    padded = np.full((nr + 2, nc + 2), np.nan)
    padded[1:-1, 1:-1] = np.where(known, field, np.nan)
    return np.stack([padded[1 + dr:1 + dr + nr, 1 + dc:1 + dc + nc]
                     for dr in (-1, 0, 1) for dc in (-1, 0, 1) if dr or dc])


def window_extremes(field: np.ndarray, reach: int) -> Tuple[np.ndarray, np.ndarray]:
    """(lowest, highest) value of ``field`` within ``reach`` cells of every cell, the cell itself included."""
    nr, nc = field.shape
    k = max(int(reach), 0)
    lo = np.full((nr + 2 * k, nc + 2 * k), np.inf)
    hi = np.full((nr + 2 * k, nc + 2 * k), -np.inf)
    lo[k:k + nr, k:k + nc] = field
    hi[k:k + nr, k:k + nc] = field
    shifts = [(dr, dc) for dr in range(2 * k + 1) for dc in range(2 * k + 1)]
    low = np.min(np.stack([lo[dr:dr + nr, dc:dc + nc] for dr, dc in shifts]), axis=0)
    high = np.max(np.stack([hi[dr:dr + nr, dc:dc + nc] for dr, dc in shifts]), axis=0)
    return low, high


def neighbour_median(field: np.ndarray, known: np.ndarray, min_neighbours: int = 2) -> np.ndarray:
    """Median of the known 8-neighbours of every cell (NaN with fewer than ``min_neighbours``)."""
    around = neighbours(field, known)
    count = np.isfinite(around).sum(axis=0)
    ordered = np.sort(around, axis=0)                   # NaN sorts last, so the known values come first
    lo = np.take_along_axis(ordered, np.maximum((count - 1) // 2, 0)[None], axis=0)[0]
    hi = np.take_along_axis(ordered, np.maximum(count // 2, 0)[None], axis=0)[0]
    return np.where(count >= max(min_neighbours, 1), 0.5 * (lo + hi), np.nan)
