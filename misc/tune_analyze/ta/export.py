"""Getting results out: a patched .msq, TunerStudio paste blocks, a text report, and the session file."""
from __future__ import annotations

import json
import os
from typing import Dict, List, Optional

import numpy as np

from . import __version__
from .analyze import AUTO, FILL, KEEP, MIRROR, USE_MEASURED, Overrides, Result, mode_available
from .explain import cell_headline, gate_breakdown, summary_lines
from .msq import format_value
from .settings import Settings
from .tune import CYL_NAME, Tune


def paste_block(tune: Tune, cyl: int, values: np.ndarray) -> str:
    """The table as TunerStudio pastes it: highest load row first, tab-separated, a trailing tab per row."""
    return tune.ve[cyl].with_values(values).rounded().to_paste("\r\n")


def save_tune(res: Result, path: str) -> None:
    """Write the tune with the recommended VE tables; every other byte of the file is unchanged."""
    res.tune.with_tables(res.new_tables()).save(path)


def suggested_tune_name(tune_path: str) -> str:
    return os.path.splitext(tune_path)[0] + " - analyzed.msq"       # also when the tune came out of a log


def _grid(values: np.ndarray, rpm: np.ndarray, load: np.ndarray, fmt: str, mask: Optional[np.ndarray] = None) -> List[str]:
    lines = ["      " + "".join(f"{int(v):>7}" for v in rpm)]
    for r in range(len(load) - 1, -1, -1):
        cells = []
        for c in range(len(rpm)):
            v = values[r, c]
            show = np.isfinite(v) and (mask is None or mask[r, c])
            cells.append(f"{fmt.format(v):>7}" if show else f"{'.':>7}")
        lines.append(f"{load[r]:>6g}" + "".join(cells))
    return lines


_BY_HAND = {KEEP: "kept at the tune's value", USE_MEASURED: "set from its own readings",
            FILL: "filled from its neighbours", MIRROR: "set from the other cylinder's readings",
            AUTO: "the analyzer's value"}


def by_hand_lines(res: Result, overrides: Optional[Overrides]) -> List[str]:
    """One line per cell the user overruled, for the report: a reader must be able to tell the analyzer's
    numbers from the ones a person chose."""
    lines: List[str] = []
    rpm, load = res.tune.rpm_bins, res.tune.load_bins
    for (cyl, r, c), (mode, scale) in sorted((overrides or {}).items()):
        cr = res.cylinders.get(cyl)
        if cr is None or not (0 <= r < cr.old.shape[0] and 0 <= c < cr.old.shape[1]):
            continue
        if mode == AUTO and scale >= 1.0:
            continue
        what = _BY_HAND.get(mode, mode)
        if not mode_available(cr, r, c, mode):
            what += " was asked for, but there is nothing here to do it with: the analyzer's value stands"
        elif scale < 1.0:
            what += f", applied at {scale * 100:.0f} %"
        lines.append(f"  {CYL_NAME[cyl]} {rpm[c]:>5g} RPM {load[r]:>4g}: {what}  ({cr.old[r, c]:.1f} -> {cr.new[r, c]:.1f})")
    return lines


def text_report(res: Result, overrides: Optional[Overrides] = None) -> str:
    """Everything the analysis concluded, as plain text.  ``overrides`` are the user's own choices per cell (the
    ones the result was decided with): they are listed, so the report says which numbers are not the analyzer's."""
    tune = res.tune
    rpm, load = tune.rpm_bins, tune.load_bins
    out: List[str] = [f"Tune Analyze {__version__} - Impact ECU", ""]
    out.append(f"Tune: {os.path.basename(tune.path)}  ({tune.facts.get('vehicle') or tune.facts.get('engine')}, "
               f"{tune.shape[0]} x {tune.shape[1]} VE tables on {tune.facts.get('ve_load_axis')})")
    for tr in res.traces:
        out.append(f"Log:  {tr.log.describe()}")
    out.append("")
    out.extend(summary_lines(res))
    if res.notes:
        out.append("")
        out.extend(f"Note: {n}" for n in res.notes)
    by_hand = by_hand_lines(res, overrides)
    if by_hand:
        out += ["", f"Cells set by hand ({len(by_hand)}; the analyzer was overruled here):"] + by_hand
    for cyl, cr in res.cylinders.items():
        name = CYL_NAME[cyl]
        out += ["", "=" * 100, f"{name} cylinder ({tune.ve[cyl].name})", "=" * 100]
        out.append("Where the recorded time went: " + ", ".join(f"{t} {s:.0f} s" for t, s in gate_breakdown(res, cyl)))
        out += ["", "Change in percent (blank = unchanged):"]
        out += _grid(cr.change_pct, rpm, load, "{:+.1f}", np.abs(cr.new - cr.old) >= 0.05)
        out += ["", "Recommended table:"]
        out += _grid(cr.new, rpm, load, "{:.1f}")
        out += ["", "What the readings say, percent (+ lean, - rich):"]
        out += _grid(cr.measured_pct, rpm, load, "{:+.1f}")
        out += ["", "Seconds of usable data:"]
        out += _grid(cr.stats.seconds, rpm, load, "{:.1f}", cr.stats.seconds >= 0.05)
        visited = cr.stats.seconds >= res.settings.min_seconds
        if np.isfinite(cr.stats.cycle_amp).any():
            out += ["", "Swing of the reading once per engine cycle, plus and minus percent (reversion shows here):"]
            out += _grid(cr.stats.cycle_amp * 100.0, rpm, load, "{:.1f}", visited)
        out += ["", "Cells that are not simply 'not visited':"]
        for r in range(tune.shape[0] - 1, -1, -1):
            for c in range(tune.shape[1]):
                if not visited[r, c]:
                    continue
                swing = cr.stats.cycle_amp[r, c] * 100.0
                out.append(f"  {rpm[c]:>5g} RPM {load[r]:>4g}: {cell_headline(cr, r, c):<28} "
                           f"{cr.old[r, c]:6.1f} -> {cr.new[r, c]:6.1f}  ({cr.change_pct[r, c]:+5.1f} %)   "
                           f"readings {cr.measured_pct[r, c]:+5.1f} %, {cr.stats.seconds[r, c]:5.1f} s, "
                           f"noise {cr.stats.ripple[r, c] * 100:4.1f} %"
                           + (f", cycle swing +/-{swing:.1f} %" if np.isfinite(swing) else ""))
    return "\n".join(out) + "\n"


# ---- session ------------------------------------------------------------------------------------------------------------
def session_dict(tune_path: str, log_paths: List[str], s: Settings, overrides: Overrides) -> Dict[str, object]:
    """What a session file holds.  Paths are stored absolute, so the session opens from any folder."""
    def full(p: str) -> str:
        return os.path.abspath(p) if p else p

    return {
        "app": "tune_analyze", "version": __version__, "tune": full(tune_path), "logs": [full(p) for p in log_paths],
        "settings": s.to_dict(),
        "overrides": [{"cyl": int(cy), "row": int(r), "col": int(c), "mode": str(mode), "scale": float(scale)}
                      for (cy, r, c), (mode, scale) in sorted(overrides.items())],
    }


def save_session(path: str, tune_path: str, log_paths: List[str], s: Settings, overrides: Overrides) -> None:
    # the text is made first: a session that cannot be written out must not leave half a file behind
    text = json.dumps(session_dict(tune_path, log_paths, s, overrides), indent=1)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(text)


def load_session(path: str, dropped: Optional[List[str]] = None):
    """(tune path, log paths, Settings, overrides) from a session file.

    Paths are returned absolute: one saved relative (the app was started from the files' folder) is looked for
    next to the session file first.  ``dropped``, when given, receives the names of saved settings that could
    not be used and were left at their defaults."""
    with open(path, "r", encoding="utf-8") as fh:
        d = json.load(fh)
    overrides: Overrides = {(int(o["cyl"]), int(o["row"]), int(o["col"])): (str(o["mode"]), float(o.get("scale", 1.0)))
                            for o in d.get("overrides", [])}
    here = os.path.dirname(os.path.abspath(path))

    def found(p: str) -> str:
        if not p or os.path.isabs(p):
            return p
        beside = os.path.join(here, p)
        return beside if os.path.exists(beside) else os.path.abspath(p)

    return (found(str(d.get("tune", "") or "")), [found(str(p)) for p in d.get("logs", [])],
            Settings.from_dict(d.get("settings", {}), dropped), overrides)
