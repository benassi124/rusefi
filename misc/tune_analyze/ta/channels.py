"""Which log channel plays which role.

Channel names changed between firmware lines (lts-25jersey, lts-25kansas, lts-26lima, and rusEFI master from
October 2026, which put most gauges under a group prefix: "WBO1: isValid", "Fuel Wall: correction") and differ
between TunerStudio logs, console logs and on-board SD logs, so the analyzer never hard-codes a name: it asks for a
role and this module finds the channel.  Each role lists exact names first (most recent firmware first) and then
loose patterns as a fallback.
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Sequence

import numpy as np

from .mlg import LogFile
from .tune import FRONT, REAR


@dataclass(frozen=True)
class Role:
    key: str
    title: str
    names: Sequence[str]
    patterns: Sequence[str] = ()
    required: bool = False


ROLES: List[Role] = [
    Role("rpm", "Engine speed", ["RPM"], [r"^rpm$"], required=True),
    Role("load", "VE table load axis", ["veTableYAxis"], [r"^ve ?table ?y.?axis$"]),
    Role("map", "MAP", ["MAP"], [r"^map$"]),
    Role("map_instant", "Instant MAP", ["Instant MAP"], [r"^instant ?map$"]),
    Role("tps", "Throttle position", ["TPS"], [r"^tps$", r"^throttle position"]),
    Role("clt", "Engine temperature", ["CLT"], [r"^clt$", r"^coolant"]),
    Role("iat", "Intake air temperature", ["Intake Air IAT", "IAT"], [r"\biat\b"]),
    Role("vbatt", "Battery voltage", ["VBatt", "Batt V"], [r"^v?batt"]),
    Role("lambda_1", "Rear lambda", ["Rear Lambda", "Lambda"], [r"^rear lambda", r"^lambda ?1?$"]),
    Role("lambda_2", "Front lambda", ["Front Lambda", "Lambda 2"], [r"^front lambda", r"^lambda ?2$"]),
    Role("afr_1", "Rear AFR", ["Rear Cyl Air/Fuel Ratio", "Air/Fuel Ratio", "AFR"], [r"^rear.*air/fuel ratio$"]),
    Role("afr_2", "Front AFR", ["Front Cyl Air/Fuel Ratio", "Air/Fuel Ratio 2", "AFR 2"], [r"^front.*air/fuel ratio$"]),
    Role("target_lambda", "Target lambda", ["Fuel: target lambda"], [r"^(fuel: )?target lambda$"]),
    Role("target_afr", "Target AFR", ["Fuel: target AFR"], [r"^(fuel: )?target afr$"]),
    Role("ve_1", "Rear VE in use", ["Fuel: Rear VE", "Fuel: VE"], [r"^fuel: (rear )?ve$"]),
    Role("ve_2", "Front VE in use", ["ve2value", "Fuel: Front VE"], [r"^ve2 ?value$", r"^fuel: front ve$"]),
    Role("stft_1", "Short-term trim, rear", ["STFT: Bank 1", "Fuel: Trim bank 1"], [r"^stft.*bank ?1"]),
    Role("stft_2", "Short-term trim, front", ["STFT: Bank 2", "Fuel: Trim bank 2"], [r"^stft.*bank ?2"]),
    # the applied long-term trim is "LTFT: Bank N"; "LTFT: Total Bank N" is a learning tally that fuels nothing
    Role("ltft_1", "Long-term trim applied, rear", ["LTFT: Bank 1"], []),
    Role("ltft_2", "Long-term trim applied, front", ["LTFT: Bank 2"], []),
    Role("stft_state", "Closed-loop state", ["STFT: stftCorrectionState", "stftCorrectionState"], []),
    Role("stft_bin", "Closed-loop region", ["STFT: used bin"], []),
    Role("cut_code", "Fuel cut code", ["Fuel: Cut Code"], [r"^fuel: cut"]),
    Role("dfco", "Deceleration fuel cut", ["dfcoActive"], [r"^dfco ?active$"]),
    Role("ae_active", "Acceleration enrichment active", ["Fuel: TPS AE: Active", "Fuel: TPS AE Active"],
         [r"tps ae:? active$", r"tps acceleration.*active"]),
    # the enrichment fuel in ms, zero while there is none.  master calls it "ms or fraction" from 2026-10-16 on
    # (TunerStudio writes the brackets of the console's name as an underscore); lts-25jersey had a third name
    Role("ae_fuel", "Acceleration enrichment fuel",
         ["Fuel: TPS AE _ms or fraction", "Fuel: TPS AE (ms or fraction)", "Fuel: TPS acceleration add fuel ms",
          "Fuel: TPS AE add fuel ms"], [r"tps acceleration add fuel", r"tps ae add fuel", r"tps ae .?ms or fraction"]),
    Role("wall_corr", "Wall-film correction", ["Fuel Wall: correction", "Fuel: wall correction"], [r"^fuel:? wall:? corr"]),
    Role("wb_pump_1", "Rear wideband pump duty", ["WBO1: Pump duty", "wb1WBO: Pump duty"], []),
    Role("wb_pump_2", "Front wideband pump duty", ["WBO2: Pump duty", "wb2WBO: Pump duty"], []),
    Role("clt_corr", "Warm-up enrichment", ["Fuel: CLT correction"], [r"^fuel: clt corr"]),
    Role("post_crank", "After-start enrichment", ["Fuel: Post cranking mult"], [r"^fuel: post.?crank"]),
    Role("inj_mass_1", "Injected mass, rear", ["injectionMass 1"], []),
    Role("inj_mass_2", "Injected mass, front", ["injectionMass 2"], []),
    Role("airmass", "Cylinder air mass", ["Air: Cylinder airmass"], [r"cylinder airmass"]),
    Role("wb_valid_1", "Rear wideband valid", ["WBO1: isValid", "wb1isValid"], []),
    Role("wb_valid_2", "Front wideband valid", ["WBO2: isValid", "wb2isValid"], []),
    Role("vvt", "VVT output", ["VVT: vvtOutput", "vvtOutput"], []),
    Role("speed", "Vehicle speed", ["Vehicle Speed"], [r"^vehicle speed"]),
    Role("gear", "Gear", ["Detected Gear"], [r"detected gear"]),
    Role("idling", "Idling", ["Idle: idling"], []),
    Role("coasting", "Coasting", ["Idle: coasting"], []),
    Role("tps_rate", "Throttle rate", ["tpsRateOfChange"], []),
    # the rider's hand (throttle by wire): what the ECU itself compares with its idle threshold
    Role("pedal", "Grip position", ["Throttle pedal position", "accPedalUnfiltered"], [r"^throttle pedal position"]),
    # position in the 720 degree cycle at the moment of the record (tooth resolution); lets a reading be folded
    # on the engine cycle at any logging rate
    # (firmware of 2025 called the same two channels "Sync: Engine Phase" and "sync: Known Engine Phase": in 49
    # real logs that phase steps by 6 x RPM x seconds from record to record just as the newer one does)
    Role("engine_phase", "Engine phase", ["Sync: TDC Engine Phase", "Sync: Engine Phase"], []),
    Role("phase_known", "Engine phase known", ["sync: We Know Engine Phase", "sync: Known Engine Phase"], []),
    # TunerStudio drops the hyphen of the name; logs from the SD card and the console keep it
    Role("phase_resync", "Phase re-sync counter", ["sync: Phase Re Sync Counter", "sync: Phase Re-Sync Counter"], []),
    Role("baro_mult", "Barometric fuel multiplier", ["Fuel: Barometric pressure mult"], []),
    Role("gego", "Closed-loop correction, rear", ["Gego"], []),
    Role("fuel_running", "Fuel mass before trims", ["Fuel: running"], []),
    # percent the ECU's VE blend tables add on top of the VE table (the logged VE includes them)
    Role("ve_blend_1", "VE blend 1", ["veBlendOutput 1"], []),
    Role("ve_blend_2", "VE blend 2", ["veBlendOutput 2"], []),
    Role("ve_blend_3", "VE blend 3", ["veBlendOutput 3"], []),
    Role("ve_blend_4", "VE blend 4", ["veBlendOutput 4"], []),
]
ROLE_BY_KEY: Dict[str, Role] = {r.key: r for r in ROLES}


def cyl_role(base: str, cyl: int) -> str:
    """Role key of a per-cylinder channel, e.g. cyl_role("lambda", FRONT) -> "lambda_2"."""
    return f"{base}_{1 if cyl == REAR else 2}"


class ChannelError(Exception):
    """A channel the analysis cannot do without is missing."""


@dataclass
class ChannelMap:
    """The channel found for each role in one log."""

    log_name: str
    found: Dict[str, str] = field(default_factory=dict)
    notes: List[str] = field(default_factory=list)

    def has(self, role: str) -> bool:
        return role in self.found

    def name(self, role: str) -> Optional[str]:
        return self.found.get(role)

    def get(self, log: LogFile, role: str, default: Optional[float] = None) -> np.ndarray:
        """The role's channel, or an array filled with ``default`` when it is absent and a default is given."""
        n = self.found.get(role)
        if n is None:
            if default is None:
                raise ChannelError(f"{self.log_name}: no channel for {ROLE_BY_KEY[role].title!r}")
            return np.full(log.n, float(default))
        return log.get(n)


def discover(log: LogFile, overrides: Optional[Dict[str, str]] = None) -> ChannelMap:
    """Match every role against the log's channel names.  ``overrides`` maps a role key to a channel name."""
    cm = ChannelMap(log.name)
    names = log.names
    lower = {n.lower(): n for n in names}
    for role in ROLES:
        if overrides and role.key in overrides:
            if overrides[role.key] in names:
                cm.found[role.key] = overrides[role.key]
                continue
            cm.notes.append(f"override for {role.title} ({overrides[role.key]!r}) is not a channel of this log")
        hit = next((lower[c.lower()] for c in role.names if c.lower() in lower), None)
        if hit is None:
            for pat in role.patterns:
                rx = re.compile(pat, re.I)
                hit = next((n for n in names if rx.search(n)), None)
                if hit is not None:
                    break
        if hit is not None:
            cm.found[role.key] = hit
    return cm
