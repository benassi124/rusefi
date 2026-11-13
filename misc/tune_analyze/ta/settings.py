"""Every number the analyzer can be told.  Defaults are the values validated on real Impact ECU logs."""
from __future__ import annotations

import math
from dataclasses import asdict, dataclass, fields
from typing import Dict, List, Optional


@dataclass
class Settings:
    # ---- which samples count ------------------------------------------------------------------------------------
    min_rpm: float = 500.0              # below this the engine is not running
    lambda_min: float = 0.70            # below this the wideband pump is saturated and the reading flat-lines
    lambda_max: float = 1.60            # above this the reading is a misfire or free air, not a mixture
    wall_film_limit_pct: float = 2.0    # skip samples whose wall-film correction exceeds this share of the fuel
    max_enrichment_pct: float = 3.0     # warm-up + after-start enrichment tolerated (and compensated)
    min_clt: float = 60.0               # used only when the log has no enrichment channels
    cut_recovery_s: float = 2.0         # ignore this long after a fuel cut ends
    accel_recovery_s: float = 0.5       # ignore this long after acceleration enrichment ends
    wideband_settle_s: float = 3.0      # ignore this long after a wideband comes back from a long outage
    wideband_outage_s: float = 1.5      # an invalid stretch longer than this counts as an outage (warm-up)
    wideband_blip_s: float = 0.3        # ignore this long around a short invalid blip
    skip_overrun: bool = False          # drop closed-throttle coasting: grip (or the ECU's flag) and throttle plate
                                        # at rest above idle speed; where a log cannot tell, load below the
                                        # tune's STFT overrun limit stands in

    # ---- steady state -------------------------------------------------------------------------------------------
    # RPM is the loosest of the three: the reading is credited to where the engine was at the injection, so a
    # pull does not smear cells, and on the reference logs an RPM limit bought no accuracy while it threw away
    # most of the high-load data (above 80 kPa RPM moves 300 to 500 in half a second).
    steady_rpm: float = 300.0           # RPM may move this much (peak to peak) across the sample's window
    steady_rpm_pct: float = 20.0        # ... or this percentage of RPM, whichever is larger (pulls are welcome)
    steady_load: float = 4.0            # load axis units (kPa or % TPS) peak to peak
    steady_load_pct: float = 5.0        # ... or this percentage of the load, whichever is larger (boost)
    steady_tps: float = 1.5             # throttle may move this much (% of travel, peak to peak) ...
    steady_tps_s: float = 0.5           # ... over this long before the injection: a moving throttle reads lean
    steady_pre_s: float = 0.35          # the operating point must have been steady this long before the injection
    steady_post_s: float = 0.10         # and this long after the lambda sample
    step_load: float = 10.0             # a load change larger than this is a throttle step (tip-in or tip-out)
    step_settle_s: float = 0.8          # ignore this long after a throttle step while the port wall film settles

    # ---- sensor delay: injection -> wideband reading ---------------------------------------------------------------
    # The one clean fuel step in the reference logs (closed loop switching on at 3145 RPM, 37 kPa) showed half the
    # response after 63-90 ms and 90 % after about 100 ms; a fit over both logs agrees (0.10-0.20 s at 3300 RPM,
    # 0.2-0.3 s at idle).  Under the steady-state gate the exact value hardly matters (0.3-0.6 % per cell).
    delay_cycles: float = 1.5           # engine cycles (720 deg) from injection to the gas reaching the sensor
    delay_lag_s: float = 0.05           # sensor + controller + logging lag

    # ---- how much a cell is moved --------------------------------------------------------------------------------
    prior_sigma_pct: float = 6.0        # how wrong an unmeasured cell is believed to be (1 sigma)
    systematic_sigma_pct: float = 3.0   # pass-to-pass error that more samples in one pass cannot average out
    corr_time_s: float = 0.30           # samples closer than this are not independent
    min_seconds: float = 0.6            # less data than this: the cell counts as not visited
    trust_seconds: float = 1.5          # less data than this: thin, however steady it reads
    single_pass_seconds: float = 2.5    # one pass alone must last this long to be trusted (a steady hold)
    thin_share: float = 0.5             # a thin cell moves by this fraction of what a trusted one would
    max_change_pct: float = 30.0        # a measured correction is never larger than this

    # ---- trust ----------------------------------------------------------------------------------------------------
    # A reading that swings once per engine cycle means gas of changing composition passes the sensor between
    # exhaust pulses (reversion).  Measured on the reference logs: +/-5 to 7 % in closed-throttle cells on the
    # rear cylinder, +/-3 to 4 % on the front, +/-0 to 1 % under power.  Needs the engine-phase channel.
    cycle_swing_limit_pct: float = 2.0  # once-per-cycle lambda swing (amplitude, half of peak to peak) above this
    cycle_swing_min_ratio: float = 6.0  # ... and at least this many times what noise alone would show
    # 5.0 since readings are taken as logged; while they were interpolated between records the noise came out
    # 7 % low at 100 records a second and a quarter low at 15, and the limit was 4.5.
    ripple_limit_pct: float = 5.0       # short-term lambda ripple above this: "noisy / jumpy" ...
    # ... and above this multiple of the ripple of the log's own quietest cells.  A log that is noisy throughout is
    # judged against itself: the limit in use is then higher than the one set (a note in the result says so).
    ripple_vs_clean: float = 2.2
    skew_limit: float = 2.2             # lean tail this many times longer than the rich tail: "lean spikes"
    skew_min_ripple_pct: float = 2.5    # skew only counts when there is at least this much ripple
    lean_tail_limit_pct: float = 12.0   # this share of readings in lean bursts (and few rich ones): "lean spikes"
    visit_spread_limit_pct: float = 7.0  # passes through the cell disagree by more than this
    shape_limit_pct: float = 9.0        # a correction may not differ from its measured neighbours' by more than this
    lean_share_limit_pct: float = 2.0   # this share of a cell's time spent reading far lean: misfire or air at the sensor
    cross_check: bool = True            # compare the air the two cylinders' readings imply
    split_limit_pct: float = 12.0       # cylinders implying air further apart than this (beyond normal): one is fooled
    disagree_mirror: bool = False       # set a suspect cell from the other cylinder's readings (off: keep the tune)

    # ---- fill and blend ---------------------------------------------------------------------------------------------
    fill_flagged: bool = True           # replace flagged cells with the surface through trusted neighbours
    fill_within_readings: bool = True   # ... but only as far as the cell's own readings ask as well: up to their
                                        # rich edge, down to their median, never across the tune's value
    blend_reach: float = 0.0            # carry corrections into unmeasured neighbours (cells of reach; 0 = off)
    fill_reach: float = 1.5             # how far a trusted correction carries into flagged cells it does not enclose
    fill_tension: float = 0.08          # 0 = pure thin plate (follows slopes), larger = flatter (membrane)
    unvisited_anchor_weight: float = 0.15  # pull of unmeasured cells on the fill (above ~0.02 they act as fixed points)

    def to_dict(self) -> Dict[str, object]:
        return asdict(self)

    @classmethod
    def names(cls) -> List[str]:
        return [f.name for f in fields(cls)]

    @classmethod
    def from_dict(cls, d: Dict[str, object], dropped: Optional[List[str]] = None) -> "Settings":
        """Settings from a saved session.  A value that cannot be used is dropped and the default stands for
        that one setting; every other value is kept.  ``dropped``, when given, receives the names left out, so
        the caller can say that the session was not loaded exactly as it was saved."""
        defaults = cls()
        out = cls()
        for name in cls.names():
            if name not in d:
                continue
            value, default = d[name], getattr(defaults, name)
            if isinstance(default, bool):
                usable = isinstance(value, bool)
            else:
                usable = isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)
                value = float(value) if usable else value
            if usable:
                before = getattr(out, name)
                setattr(out, name, value)
                if out.problems():
                    setattr(out, name, before)
                    usable = False
            if not usable and dropped is not None:
                dropped.append(name)
        return out

    def problems(self) -> List[str]:
        """What is wrong with these values, in words.  Empty when the analyzer can work with them."""
        out: List[str] = []
        for name in self.names():
            value = getattr(self, name)
            if isinstance(value, bool):
                continue
            if not isinstance(value, (int, float)) or not math.isfinite(value):
                out.append(f"{name} must be a number")
            elif value < 0:
                out.append(f"{name} cannot be negative")
            elif value == 0 and name in _MUST_BE_POSITIVE:
                out.append(f"{name} must be more than zero")
        if not out:
            if self.lambda_min >= self.lambda_max:
                out.append("lambda_min must be below lambda_max")
            if self.max_change_pct > 95:
                out.append("max_change_pct cannot be more than 95")
            if self.thin_share > 1:
                out.append("thin_share cannot be more than 1")
        return out


_MUST_BE_POSITIVE = ("lambda_min", "lambda_max", "prior_sigma_pct", "corr_time_s", "max_change_pct", "split_limit_pct",
                     "shape_limit_pct", "ripple_limit_pct", "ripple_vs_clean", "visit_spread_limit_pct",
                     "cycle_swing_limit_pct", "steady_rpm", "steady_load")
