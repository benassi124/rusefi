"""Plain-language explanations: one sentence per cell and a short verdict per cylinder.

Everything a person reads about *why* the analyzer did something comes from here, so the command line, the
report and the desktop app always say the same thing.
"""
from __future__ import annotations

from typing import Dict, List, Optional, Tuple

import numpy as np

from .analyze import (AUTO, DISAGREE, FILL, FLAGGED, FOLLOWS_HAND, FOLLOWS_HELD, FOLLOWS_MORE, FOLLOWS_ONLY, KEEP,
                      MIRROR, NOISY, SHAPE, THIN, TRUSTED, UNVISITED, USE_MEASURED, CylinderResult, Result,
                      change_limits, mode_available)
from .evidence import ELSEWHERE_KEY, ELSEWHERE_TITLE, GATES, POWER_LOAD_KPA
from .settings import Settings
from .tune import CYL_NAME, FRONT, REAR


def _signed(pct: float) -> str:
    """'4.2 % lean' / '3.1 % rich' for a measured correction (positive = the engine ran lean)."""
    if not np.isfinite(pct):
        return "no reading"
    if abs(pct) < 0.25:
        return "on target"
    return f"{abs(pct):.1f} % {'lean' if pct > 0 else 'rich'}"


def _passes(n: int) -> str:
    return "1 pass" if n == 1 else f"{n} passes"


def other_name(cyl: int) -> str:
    return CYL_NAME[FRONT if cyl == REAR else REAR].lower()


def cell_headline(cr: CylinderResult, r: int, c: int) -> str:
    """Three or four words for the cell's state."""
    st = int(cr.status[r, c])
    if st == UNVISITED:
        return "Not visited" if cr.stats.seconds[r, c] <= 0 else "Too little data"
    if st == THIN:
        return "Thin data"
    if st == TRUSTED:
        return "Trusted"
    if st == DISAGREE:
        return "Cylinders disagree"
    if st == NOISY:
        return {"ripple": "Noisy readings", "lean_spikes": "Lean-skewed readings", "passes_disagree": "Passes disagree",
                "lean_out": "Misfire or air at sensor",
                "cycle_swing": "Swings with the cycle"}.get(str(cr.reason[r, c]), "Not trusted")
    return "Does not fit its neighbours"


def _closed_throttle(stats, r: int, c: int) -> str:
    """'84 % of this cell's data was taken coasting with the throttle closed' (empty when the log does not say)."""
    coast = float(np.nan_to_num(stats.coast_share[r, c], nan=0.0))
    idle = float(np.nan_to_num(stats.idle_share[r, c], nan=0.0))
    if coast + idle < 0.5:
        return ""
    if idle >= 3.0 * coast:
        return f"{idle * 100:.0f} % of this cell's data was taken idling"
    if coast >= 3.0 * idle:
        return f"{coast * 100:.0f} % of this cell's data was taken coasting with the throttle closed"
    return f"{(coast + idle) * 100:.0f} % of this cell's data was taken with the throttle closed, idling or coasting"


_CHOICE = {KEEP: "You chose to keep the tune's value", USE_MEASURED: "You chose to use this cell's own readings in full",
           FILL: "You chose to fill this cell from its neighbours",
           MIRROR: "You chose to set this cell from the other cylinder's readings", AUTO: "You chose to follow the analyzer"}
# why a choice has nothing to work with in a cell
_CANNOT = {MIRROR: "the other cylinder has no readings here to set it from",
           USE_MEASURED: "there are no usable readings here", FILL: "this cell of the tune holds no value"}


def _pct(value: float) -> str:
    """A setting in percent as it was set: 30 -> '30', 12.5 -> '12.5'."""
    return f"{value:g}"


def _span(cr: CylinderResult, r: int, c: int) -> str:
    """'corrections of -2.0 to +4.5 %' / 'a correction of +3.0 %' for the believed cells that enclose a noisy cell
    (empty when the cell is not held to them)."""
    if cr.span_low_pct is None or cr.span_high_pct is None:
        return ""
    lo, hi = float(cr.span_low_pct[r, c]), float(cr.span_high_pct[r, c])
    if not (np.isfinite(lo) and np.isfinite(hi)):
        return ""
    if f"{lo:+.1f}" == f"{hi:+.1f}":
        return f"a correction of {hi:+.1f} %"
    return f"corrections of {lo:+.1f} to {hi:+.1f} %"


def _normal_relation(base: float) -> str:
    """'the front's readings imply 15 % less air than the rear's' for the cylinders' relation under power."""
    if not np.isfinite(base):
        return ""
    if abs(base) < 1.0:
        return "under power the two cylinders' readings imply the same air"
    return (f"under power the front cylinder's readings imply {abs(base):.0f} % {'less' if base < 0 else 'more'} air "
            "than the rear's")


def cell_explanation(cr: CylinderResult, r: int, c: int, s: Settings, other: Optional[CylinderResult] = None,
                     override: Optional[Tuple[str, float]] = None) -> List[str]:
    """Sentences for the cell inspector: what was seen, what was decided, what the value becomes.

    ``other`` is the other cylinder's result, when there is one: it lets a disagreement be explained in full.
    ``override`` is the user's (mode, scale) for this cell, when there is one: the user's choice then replaces
    the sentences about what the analyzer would have done."""
    st = int(cr.status[r, c])
    stats = cr.stats
    secs = float(stats.seconds[r, c])
    old, final = float(cr.old[r, c]), float(cr.new[r, c])
    # With one table for both cylinders the sentences about this cylinder's readings speak of the value they
    # alone would give; what the table gets where it follows the other cylinder is said last (finish).
    new = float(cr.own_new[r, c]) if cr.own_new is not None else final
    seen: List[str] = []            # what the log shows, and whether it is believed
    decided: List[str] = []         # what the analyzer does with the cell
    chosen = override is not None and (override[0] != AUTO or override[1] < 1.0)
    meas = float(cr.measured_pct[r, c])

    follows = int(cr.follows_other[r, c]) if cr.follows_other is not None else 0

    def finish() -> List[str]:
        told: List[str] = []
        if follows:
            # one table for both cylinders, and this cell's value is not what this cylinder's readings ask for
            who = other_name(cr.cyl)
            # where a share of the change was chosen here, the value the table follows is named in full; the
            # choice's own sentence then says how much of it is taken
            full = final
            if (chosen and override[0] == AUTO and other is not None and other.own_new is not None
                    and follows in (FOLLOWS_MORE, FOLLOWS_ONLY)):
                full = float(other.own_new[r, c])
            if follows == FOLLOWS_HAND:
                told.append(f"This table fuels the {who} cylinder too, and this cell was set by hand in the "
                            f"{who.capitalize()} view: {final:.1f}.")
            elif follows == FOLLOWS_ONLY:
                told.append(f"This table fuels the {who} cylinder too. This cylinder has no data of its own here, "
                            f"so the table follows the {who} cylinder's readings: {full:.1f}.")
            elif follows == FOLLOWS_HELD:
                far = float(other.stats.lean_share[r, c]) * 100.0 if other is not None else float("nan")
                how = f" for {far:.0f} % of the time spent here" if np.isfinite(far) and far >= 0.5 else ""
                told.append(f"This table fuels the {who} cylinder too, and the {who} cylinder's wideband read far lean "
                            f"here{how}, which may be a misfire. A cell in which one cylinder may be misfiring is not "
                            f"leaned on the other cylinder's readings: {final:.1f}.")
            else:
                told.append(f"This table fuels the {who} cylinder too, and its readings ask for more fuel "
                            f"here. The table follows the cylinder that needs more: {full:.1f}.")
        decided.extend(told)
        if not chosen:
            return seen + decided
        mode, scale = override
        new = final                                 # what the user's choice gave is the table's value
        if not mode_available(cr, r, c, mode):
            # a choice that has nothing to work with changes nothing: say so instead of claiming it was applied
            what = _CHOICE.get(mode, "Your choice").replace("You chose to ", "")
            stays = f"it stays at {old:.1f}" if abs(new - old) < 0.05 else f"{old:.1f} becomes {new:.1f}"
            return seen + decided + [f"You asked to {what}, but {_CANNOT.get(mode, 'that cannot be done here')}: "
                                     f"the analyzer's own value stands ({stays})."]
        part = f", applied at {scale * 100:.0f} %" if scale < 1.0 else ""
        result = f"it stays at {old:.1f}" if abs(new - old) < 0.05 else f"{old:.1f} becomes {new:.1f}"
        # a share alone chooses no value: what the table follows is still said, then how much of it is taken
        out = seen + (told if mode == AUTO else []) + [f"{_CHOICE.get(mode, 'Your choice')}{part}: {result}."]
        limit_up, limit_down = change_limits(s)
        at_limit = old > 0 and (new >= old * np.exp(limit_up) - 0.06 or new <= old * np.exp(-limit_down) + 0.06)
        if mode == USE_MEASURED and bool(cr.limited[r, c]):
            out.append(f"The readings ask for more than the largest change allowed in one go ({_pct(s.max_change_pct)} %), "
                       "so the value stops at that limit. Log again with the new table to close the rest.")
        elif mode in (FILL, MIRROR) and scale >= 1.0 and at_limit:
            out.append(f"It is held to the largest change allowed in one go ({_pct(s.max_change_pct)} %).")
        return out

    if st == UNVISITED:
        blended = abs(new - old) >= 0.05 and not chosen and not follows
        if not (old > 0):
            seen.append("This cell of the tune holds no value, so it is left exactly as it is.")
        elif secs <= 0:
            seen.append("The engine never ran here with usable readings"
                        + ("." if blended or follows else ", so the cell keeps the tune's value."))
        else:
            seen.append(f"Only {secs:.1f} s of usable data (at least {s.min_seconds:.1f} s is needed), so nothing is "
                        "concluded from it.")
        if blended:
            decided.append("Blending into unmeasured cells is switched on, so it takes a share of the corrections "
                           f"measured next to it: {old:.1f} becomes {new:.1f}.")
        return finish()

    ripple = float(stats.ripple[r, c]) * 100.0
    conf = float(cr.confidence[r, c])
    visited = np.isfinite(meas)
    if visited and secs >= 0.05:
        seen.append(f"{secs:.1f} s of usable data in {_passes(int(stats.visits[r, c]))}. The readings say {_signed(meas)}"
                    + (f", steady to within {ripple:.1f} %." if np.isfinite(ripple) else "."))
    elif not visited:
        seen.append(f"Only {secs:.1f} s of usable data (at least {s.min_seconds:.1f} s is needed): too little to say what "
                    "the mixture is.")
    limited = st in (TRUSTED, THIN) and bool(cr.limited[r, c])
    if limited:
        decided.append(f"That is more than the largest change allowed in one go ({_pct(s.max_change_pct)} %), so the "
                       "correction is worked out from that limit. Log again with the new table to close the rest.")
    of_what = "of that limit" if limited else "of the measured correction"
    if st == TRUSTED:
        decided.append(f"Trusted. {conf * 100:.0f} % {of_what} is applied; the rest is held back until "
                       "more passes confirm it.")
    elif st == THIN:
        core = float(stats.core_seconds[r, c]) if stats.core_seconds.shape == stats.seconds.shape else float("inf")
        if secs < s.trust_seconds:
            why = f"less than {s.trust_seconds:g} s of data"
        elif int(stats.visits[r, c]) < 2 and secs < s.single_pass_seconds:
            why = f"one pass shorter than {s.single_pass_seconds:g} s, which nothing has confirmed yet"
        elif core < s.min_seconds:
            why = ("the engine was never at this cell itself for long: its data was taken beside it, between this "
                   "cell and its neighbours, and counts here at a reduced weight")
        else:
            why = "the readings scatter too much for the time spent here"
        part = "half" if abs(s.thin_share - 0.5) < 0.01 else f"{s.thin_share * 100:.0f} %"
        decided.append(f"Believable but thin ({why}): {conf * 100:.0f} % {of_what} is applied, {part} of what a trusted "
                       "cell would get.")
    elif st == NOISY:
        why = str(cr.reason[r, c])
        if why == "lean_out":
            far = float(stats.lean_share[r, c]) * 100.0
            seen.append(f"Not trusted: for {far:.1f} % of the time spent here the wideband read leaner than lambda "
                        f"{s.lambda_max:.2f} (limit {s.lean_share_limit_pct:g} %). That is a misfire or outside air at "
                        "the sensor, not a mixture, and adding fuel for it is how a table grows a hump.")
        elif why == "cycle_swing":
            amp = float(stats.cycle_amp[r, c]) * 100.0
            text = (f"Not trusted: the reading swings by +/-{amp:.1f} % once per engine cycle (limit "
                    f"+/-{s.cycle_swing_limit_pct:.1f} %; under power it is a fraction of a percent). The sensor sees "
                    "exhaust during the pulse and something else between pulses, which is reversion, so the "
                    "average of the reading is not the mixture.")
            where = _closed_throttle(stats, r, c)
            if where:
                text += f" {where}."
            seen.append(text)
        elif why == "ripple":
            a, b = f"{ripple:.1f}", f"{cr.ripple_limit_pct:.1f}"
            if a == b:                      # 5.04 against 5.00 must not read "5.0 % (limit 5.0 %)"
                a, b = f"{ripple:.2f}", f"{cr.ripple_limit_pct:.2f}"
            seen.append(f"Not trusted: the readings jump by {a} % within a second (limit {b} %).")
        elif why == "lean_spikes":
            tail, rich = float(stats.lean_tail[r, c]) * 100.0, float(stats.rich_tail[r, c]) * 100.0
            if tail > s.lean_tail_limit_pct and tail > 3.0 * rich:
                seen.append(f"Not trusted: {tail:.0f} % of the readings are bursts on the lean side of an otherwise tight "
                            f"cluster (against {rich:.0f} % on the rich side), the signature of "
                            "air or unburned charge reaching the sensor.")
            else:
                seen.append(f"Not trusted: the readings spike lean {float(stats.skew[r, c]):.1f} times further than they dip "
                            "rich, the signature of air or unburned charge reaching the sensor.")
        else:
            seen.append(f"Not trusted: separate passes through this cell disagree by "
                        f"{float(stats.visit_spread[r, c]) * 100:.1f} % (limit {s.visit_spread_limit_pct:.1f} %).")
        q20 = float(np.expm1(stats.lnk_q20[r, c]) * 100.0) if visited else float("nan")
        if cr.even_scatter is not None and bool(cr.even_scatter[r, c]):
            seen.append("The readings scatter evenly about their median (no long lean tail, no lean bursts) and the "
                        "engine was under power here, so nothing points to air at the sensor: the cell may take as "
                        "much fuel as that median asks for, at the share its data supports.")
        elif np.isfinite(q20):
            seen.append(f"The rich edge of the readings (one in five is richer) says {_signed(q20)}; contamination "
                        "can only make a reading leaner, so that is the most fuel the cell can need.")
    elif st == DISAGREE:
        split = float(cr.split_pct[r, c])
        base = float(cr.baseline_pct)
        where = _closed_throttle(stats, r, c)
        where = (where[0].upper() + where[1:] + ", where") if where else "This is a cell where"
        normal = _normal_relation(base)
        seen.append(f"Not trusted: measured against the {other_name(cr.cyl)} cylinder's readings, this cylinder's imply "
                    f"{abs(split):.0f} % more air here than the two cylinders normally differ by (limit "
                    f"{s.split_limit_pct:.0f} %)" + (f"; {normal}." if normal else ".")
                    + f" {where} little exhaust flows and a sensor is easily fooled. Air at the sensor and misfire both "
                    "read lean, which makes this cylinder, the one asking for more, the suspect.")
        if other is not None and abs(meas) < 5.0 and abs(float(other.measured_pct[r, c])) < 5.0:
            seen.append(f"Both sensors read close to target here, so the difference is already in the tune: {old:.1f} in "
                        f"this table against {float(other.old[r, c]):.1f} in the {other_name(cr.cyl)} one, which is not "
                        "how the two tables stand to each other under power. A table looks like that after an earlier "
                        "auto-tune answered a false lean reading with fuel.")
    elif st == SHAPE:
        apart = float(cr.misfit_pct[r, c]) if cr.misfit_pct is not None else float("nan")
        how = (f"{abs(apart):.0f} % {'more' if apart > 0 else 'less'} fuel than the readings of the cells around it do"
               if np.isfinite(apart) else "a correction far from what the cells around it read")
        if str(cr.reason[r, c]) == "shape_low_flow":
            # say what is known: the logs may not be able to tell whether the throttle was closed here
            where = ("this is closed-throttle running" if _closed_throttle(stats, r, c) else
                     "the logs cannot tell whether the throttle was closed here, and at a load under "
                     f"{POWER_LOAD_KPA:g} kPa it may have been")
            seen.append(f"Not trusted: its readings ask for {how} (limit {s.shape_limit_pct:.0f} %). Some neighbours "
                        f"read like it, but {where}, where a lean reading shared by a few cells is what air at the "
                        "sensor looks like.")
        else:
            seen.append(f"Not trusted: its readings ask for {how} (limit {s.shape_limit_pct:.0f} %), and no more than "
                        "one of them reads like it.")
    if st in FLAGGED:
        fill = float(cr.filled_ve[r, c])
        mirror = float(cr.mirror_ve[r, c])
        changed = abs(new - old) >= 0.05
        if st == DISAGREE:
            took_out = changed and new < old and meas < 0 and not bool(cr.filled[r, c])
            if took_out:
                tail = f" Mirroring the {other_name(cr.cyl)} cylinder would give {mirror:.1f}." if np.isfinite(mirror) else ""
                decided.append(f"Its own readings ask for less fuel, and a fooled sensor can only err lean, so that much "
                               f"is taken out: {new:.1f}. Fuel is never added to a cell like this.{tail}")
            elif changed and np.isfinite(mirror) and abs(new - mirror) < max(0.11, 0.02 * mirror):
                decided.append(f"Set from the {other_name(cr.cyl)} cylinder's readings: {new:.1f}.")
            elif not changed:
                tail = f" Mirroring the {other_name(cr.cyl)} cylinder would give {mirror:.1f}" if np.isfinite(mirror) else ""
                tail += f"; the neighbour surface {fill:.1f}." if np.isfinite(fill) and tail else ("." if tail else "")
                if np.isfinite(mirror):
                    tail += " Mirror only if you know this sensor is the one being fooled: if it is not, the cylinder goes lean by that much."
                decided.append("Left at the tune's value: neither sensor can be proven right from the log alone." + tail)
        elif not visited and follows:
            pass                                        # the value is the other cylinder's: finish() says so
        elif not visited:
            decided.append("Left at the tune's value: with so little usable data of its own there is nothing to hold "
                           "a fill from the neighbours in check.")
        elif bool(cr.filled[r, c]) and np.isfinite(fill):
            lo, hi = float(cr.fill_lower[r, c]), float(cr.fill_upper[r, c])
            up, down = change_limits(s)
            if old > 0 and (fill >= old * np.exp(up) - 0.06 or fill <= old * np.exp(-down) + 0.06):
                source = ("The surface through the trusted cells passes further from the tune's value than the largest "
                          f"change allowed in one go ({_pct(s.max_change_pct)} %), which stops it at {fill:.1f}.")
            elif bool(cr.fill_inside[r, c]) and st == NOISY and _span(cr, r, c):
                source = (f"The trusted cells on either side got {_span(cr, r, c)}; the smooth surface through them, "
                          f"held to that, gives {fill:.1f}.")
            elif bool(cr.fill_inside[r, c]):
                source = f"The surface through the trusted cells on either side passes at {fill:.1f}."
            else:
                source = ("There are no trusted cells on both sides, so the tune's shape is kept and the cell takes the "
                          f"correction its nearest trusted neighbours got: {fill:.1f}.")
            reads_lean = str(cr.reason[r, c]) in ("cycle_swing", "lean_out", "lean_spikes")
            outside = np.isfinite(lo) and not (lo - 0.05 <= fill <= hi + 0.05)
            suspect_too = cr.also_suspect is not None and bool(cr.also_suspect[r, c])
            if st == NOISY and s.fill_within_readings and suspect_too and fill > old + 0.05 and not changed:
                decided.append(f"{source} That would add fuel, and the cylinder comparison marks this cell as well: its "
                               f"readings imply more air than the {other_name(cr.cyl)} cylinder's allow here. A reading "
                               f"like that errs lean, so the cell stays at {new:.1f}.")
            elif st == NOISY and s.fill_within_readings and reads_lean and fill > old + 0.05 and not changed:
                decided.append(f"{source} That would add fuel, and a reading like this one errs lean, so the cell stays "
                               f"at {new:.1f}.")
            elif st == SHAPE and s.fill_within_readings and outside and not changed:
                decided.append(f"{source} Its own steady readings point the other way, and neither is believed over "
                               f"the other: the cell stays at {new:.1f}.")
            elif st == SHAPE and s.fill_within_readings and outside:
                decided.append(f"{source} That is further than its own readings ask for, so the value stops where "
                               f"they do: {new:.1f}.")
            elif st == NOISY and s.fill_within_readings and outside and fill > hi:
                # the neighbours ask for more fuel than this cell's own readings bear out; which side of the
                # readings capped it is named, because the two are different numbers
                by_median = cr.gain_by_median is not None and bool(cr.gain_by_median[r, c])
                if hi <= old + 0.05 and by_median:
                    decided.append(f"{source} That would add fuel, and this cell's own readings do not ask for more, "
                                   f"so the cell stays at {new:.1f}.")
                elif hi <= old + 0.05:
                    decided.append(f"{source} That would add fuel, and not even the rich edge of this cell's own "
                                   f"readings asks for more, so the cell stays at {new:.1f}.")
                elif by_median:
                    decided.append(f"{source} That is more than this cell's own readings bear out: their median, at the "
                                   f"share its data supports, asks for {hi:.1f}, so the value stops at {new:.1f}.")
                else:
                    decided.append(f"{source} That is more than this cell's own readings bear out: their rich edge asks "
                                   f"for {hi:.1f}, so the value stops at {new:.1f}.")
            elif st == NOISY and s.fill_within_readings and outside:
                # the neighbours ask for less fuel than this cell's own readings bear out
                if lo >= old - 0.05:
                    decided.append(f"{source} That would take fuel out, and this cell's own readings do not ask for "
                                   f"less, so the cell stays at {new:.1f}.")
                else:
                    decided.append(f"{source} That is less than this cell's own readings ask for: their median, at the "
                                   f"share its data supports, asks for {lo:.1f}, so the value stops at {new:.1f}.")
            else:
                decided.append(source)
        elif np.isfinite(fill):
            decided.append(f"Left at the tune's value. The neighbour surface would give {fill:.1f}.")
    return finish()


def cylinder_verdict(cr: CylinderResult) -> Dict[str, object]:
    """Counts and headline numbers for one cylinder."""
    changed = np.abs(cr.new - cr.old) >= 0.05
    flagged = np.isin(cr.status, FLAGGED)
    ch = cr.change_pct
    swing = (cr.status == NOISY) & (cr.reason == "cycle_swing")
    return {
        "trusted": int((cr.status == TRUSTED).sum()), "thin": int((cr.status == THIN).sum()),
        "flagged": int(flagged.sum()), "noisy": int(((cr.status == NOISY) & ~swing).sum()), "swing": int(swing.sum()),
        "disagree": int((cr.status == DISAGREE).sum()), "shape": int((cr.status == SHAPE).sum()),
        "filled": int((cr.filled & flagged).sum()), "unvisited": int((cr.status == UNVISITED).sum()),
        "changed": int(changed.sum()),
        "limited": int((cr.limited & np.isin(cr.status, (TRUSTED, THIN))).sum()),
        "mean_change": float(ch[changed].mean()) if changed.any() else 0.0,
        "max_add": float(ch.max()), "max_remove": float(ch.min()),
        "seconds": cr.samples_seconds,
    }


def verdict_line(cyl: int, cr: CylinderResult, readings_only: bool = False) -> str:
    """One line per cylinder.  ``readings_only``: how its readings were judged, without the table's changes (for
    a table that fuels both cylinders, whose changes are said once)."""
    v = cylinder_verdict(cr)
    if readings_only:
        line = f"{CYL_NAME[cyl]} cylinder's readings"
        sep = ": "
    else:
        line = f"{CYL_NAME[cyl]} cylinder: {v['changed']} cells change"
        if v["changed"]:
            line += f" ({v['max_remove']:+.1f} % to {v['max_add']:+.1f} %)"
        sep = "; "
    parts = [f"{v['trusted']} trusted"]
    if v["thin"]:
        parts.append(f"{v['thin']} thin")
    if v["swing"]:
        parts.append(f"{v['swing']} swinging with the engine cycle")
    if v["noisy"]:
        parts.append(f"{v['noisy']} noisy")
    if v["disagree"]:
        parts.append(f"{v['disagree']} where the cylinders disagree")
    if v["shape"]:
        parts.append(f"{v['shape']} that do not fit")
    if v["limited"]:
        parts.append(f"{v['limited']} at the largest change allowed")
    return line + sep + ", ".join(parts) + "."


def usable_seconds(res: Result) -> Dict[int, float]:
    """Seconds of usable data per cylinder.  They differ when one wideband was out for part of a log."""
    return {cyl: float(cr.samples_seconds) for cyl, cr in res.cylinders.items()}


def usable_text(res: Result) -> str:
    """'284 s usable', or 'rear 0 s, front 8 s usable' when the two cylinders differ."""
    used = usable_seconds(res)
    if not used:
        return "0 s usable"
    lo, hi = min(used.values()), max(used.values())
    if hi - lo <= max(1.0, 0.03 * hi):
        return f"{hi:.0f} s usable"
    return ", ".join(f"{CYL_NAME[cyl].lower()} {v:.0f} s" for cyl, v in used.items()) + " usable"


def summary_lines(res: Result) -> List[str]:
    """The verdict as a handful of lines."""
    lines: List[str] = []
    total = sum(tr.log.duration for tr in res.traces)
    lines.append(f"{len(res.traces)} log(s), {total:.0f} s recorded, {usable_text(res)} for VE analysis.")
    one_table = res.tune.shared_table and len(res.cylinders) >= 2
    if one_table:
        # one table, said once; then how each cylinder's readings were judged against it
        v = cylinder_verdict(res.cylinders[REAR])
        span = f" ({v['max_remove']:+.1f} % to {v['max_add']:+.1f} %)" if v["changed"] else ""
        lines.append(f"VE table (one for both cylinders): {v['changed']} cells change{span}.")
    for cyl, cr in res.cylinders.items():
        lines.append(verdict_line(cyl, cr, readings_only=one_table))
    if any(cylinder_verdict(cr)["limited"] for cr in res.cylinders.values()):
        lines.append(f"Cells at the largest change allowed ({_pct(res.settings.max_change_pct)} %) are not finished: "
                     "log again with the new table.")
    return lines


def gate_breakdown(res: Result, cyl: int) -> List[tuple]:
    """(title, seconds) of where the recorded time went, largest first, 'Used' on top."""
    totals: Dict[str, float] = {}
    for tr in res.traces:
        if cyl not in tr.gate:
            continue
        for key, secs in tr.gate_seconds(cyl).items():
            totals[key] = totals.get(key, 0.0) + secs
    titles = {key: title for _code, key, title in GATES}
    titles[ELSEWHERE_KEY] = ELSEWHERE_TITLE
    # A record stands for the time until the next one, and for no more than three usual steps: what lies in a
    # longer pause between two records was not recorded.  Shown as its own line, so that the lines add up to
    # the seconds the logs span.
    recorded = sum(tr.log.duration for tr in res.traces if cyl in tr.gate)
    pauses = recorded - sum(totals.values())
    rows = [("Used", totals.pop("used", 0.0))]
    rows += sorted(((titles.get(k, k), v) for k, v in totals.items() if v > 0.05), key=lambda kv: -kv[1])
    if pauses > 0.5:
        rows.append(("Pauses between records", pauses))
    return rows
