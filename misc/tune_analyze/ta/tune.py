"""The tune as the analyzer sees it: the rear and front VE tables, the lambda target table and a few facts.

Verified on rusEFI hd81 tunes and logs:

* A 2-D constant in the .msq holds one text line per **load row, lowest load first**; columns are RPM bins.  The
  firmware looks tables up with a bilinear interpolation clamped at the bin ends.
* TunerStudio copies and pastes a table **as displayed**: highest load row first, tab-separated, a trailing tab on
  every row, no axis labels.
* ``veTable`` is the rear cylinder (cylinder 1, bank 1) and ``ve2Table`` the front (cylinder 2, bank 2); both use
  ``veRpmBins`` / ``veLoadBins``.  ``ve2Table`` is live when ``useSecondVeTable`` says "Separate Tables".
* ``lambdaTable`` is stored as lambda; with ``useLambdaOnInterface`` off the .msq shows it as lambda x 14.7
  (a fixed 14.7, not the tune's stoichiometric ratio).
"""
from __future__ import annotations

import os
from dataclasses import dataclass, field, replace
from typing import Dict, List, Optional, Tuple

import numpy as np

from .msq import Msq, MsqError, format_value

REAR, FRONT = 1, 2
CYL_NAME = {REAR: "Rear", FRONT: "Front"}
AFR_DISPLAY_STOICH = 14.7


@dataclass
class Table2D:
    """A load x RPM table.  ``values[row, col]`` with rows = load bins low to high, columns = RPM low to high."""

    name: str
    values: np.ndarray
    rpm_bins: np.ndarray
    load_bins: np.ndarray
    title: str = ""
    units: str = "%"
    digits: int = 1
    step: float = 0.1
    load_units: str = "kPa"

    @property
    def shape(self) -> Tuple[int, int]:
        return self.values.shape

    def copy(self) -> "Table2D":
        return replace(self, values=self.values.copy(), rpm_bins=self.rpm_bins.copy(), load_bins=self.load_bins.copy())

    def with_values(self, values: np.ndarray) -> "Table2D":
        return replace(self, values=np.asarray(values, dtype=np.float64).copy())

    def frac_index(self, rpm, load) -> Tuple[np.ndarray, np.ndarray]:
        """Fractional (row, column) position, clamped to the bin range like the firmware lookup."""
        r = np.interp(np.asarray(load, dtype=np.float64), self.load_bins, np.arange(self.load_bins.size))
        c = np.interp(np.asarray(rpm, dtype=np.float64), self.rpm_bins, np.arange(self.rpm_bins.size))
        return r, c

    def interp(self, rpm, load) -> np.ndarray:
        """Bilinear lookup, vectorised, clamped at the ends (what the ECU computes)."""
        r, c = self.frac_index(rpm, load)
        nr, nc = self.values.shape
        r0 = np.clip(np.floor(r).astype(int), 0, max(nr - 2, 0))
        c0 = np.clip(np.floor(c).astype(int), 0, max(nc - 2, 0))
        r1 = np.minimum(r0 + 1, nr - 1)
        c1 = np.minimum(c0 + 1, nc - 1)
        fr = np.clip(r - r0, 0.0, 1.0)
        fc = np.clip(c - c0, 0.0, 1.0)
        v = self.values
        return ((1 - fr) * (1 - fc) * v[r0, c0] + fr * (1 - fc) * v[r1, c0]
                + (1 - fr) * fc * v[r0, c1] + fr * fc * v[r1, c1])

    def rounded(self) -> "Table2D":
        """Values snapped to what the ECU can store."""
        return self.with_values(np.round(self.values / self.step) * self.step + 0.0)

    def to_paste(self, newline: str = "\n") -> str:
        """TunerStudio clipboard layout: highest load row first, tab-separated, trailing tab per row."""
        rows = []
        for r in range(self.values.shape[0] - 1, -1, -1):
            rows.append("\t".join(format_value(v, self.digits) for v in self.values[r]) + "\t")
        return newline.join(rows)


@dataclass
class Tune:
    msq: Msq
    path: str
    ve: Dict[int, Table2D]                  # REAR / FRONT -> table
    target: Optional[Table2D]               # lambda target table in lambda units (None if the tune has none)
    stoich: float
    separate_front: bool                    # the front table is really used by the ECU
    facts: Dict[str, object] = field(default_factory=dict)
    warnings: List[str] = field(default_factory=list)

    @property
    def cylinders(self) -> List[int]:
        return sorted(self.ve)

    @property
    def shared_table(self) -> bool:
        """Both cylinders are fuelled from one VE table: ``ve[FRONT]`` is then that same table (veTable), seen
        from the front cylinder, and ve2Table is neither used by the ECU nor written by this app."""
        return FRONT in self.ve and not self.separate_front

    @property
    def shape(self) -> Tuple[int, int]:
        return self.ve[REAR].shape

    @property
    def rpm_bins(self) -> np.ndarray:
        return self.ve[REAR].rpm_bins

    @property
    def load_bins(self) -> np.ndarray:
        return self.ve[REAR].load_bins

    def with_tables(self, new_values: Dict[int, np.ndarray]) -> Msq:
        """The tune with the given VE tables replaced (values snapped to the storage step); nothing else changes."""
        updates = {}
        for cyl, values in new_values.items():
            if cyl == FRONT and self.shared_table:
                continue                        # one table for both: it is written once, as the rear's
            t = self.ve[cyl]
            if np.shape(values) != t.shape:
                raise MsqError(f"{t.name}: got a {np.shape(values)} table for a {t.shape} constant")
            updates[t.name] = t.with_values(values).rounded().values
        return self.msq.patched(updates)


_TO_KPA = {"psi": 6.894757, "bar": 100.0, "inhg": 3.386389}


def _axis_is_increasing(a: np.ndarray) -> bool:
    return a.size >= 2 and bool(np.all(np.diff(a) > 0))


def _table(msq: Msq, name: str, rpm_name: str, load_name: str, title: str) -> Table2D:
    c = msq.constant(name)
    values = np.atleast_2d(msq.array(name)).astype(np.float64)
    rpm = msq.array(rpm_name).ravel()
    load = msq.array(load_name).ravel()
    if values.shape != (load.size, rpm.size):
        raise MsqError(f"{name} is {values.shape[0]} x {values.shape[1]} but its bins are {load.size} load x {rpm.size} RPM")
    if not _axis_is_increasing(rpm) or not _axis_is_increasing(load):
        raise MsqError(f"{name}: the {rpm_name} / {load_name} bins are not strictly increasing")
    load_units = msq.constant(load_name).units or ""
    factor = _TO_KPA.get(load_units.strip().lower())
    if factor is not None:
        # TunerStudio set to imperial units saves pressures in psi; the ECU and its logs always work in kPa
        load, load_units = load * factor, "kPa"
    return Table2D(name=name, values=values, rpm_bins=rpm, load_bins=load, title=title, units=c.units or "%",
                   digits=c.digits if c.digits is not None else 1, load_units=load_units)


def load_tune(path: str) -> Tune:
    """Read a .msq.  Raises :class:`MsqError` when the VE tables cannot be found or do not fit their bins.

    A TunerStudio log that carries its tune can be given in place of a .msq: the tune inside it is used (and only
    that text is ever written back out, never the log)."""
    with open(path, "rb") as fh:
        head = fh.read(6)
    if head.startswith(b"MLVLG"):
        from .mlg import MlgError, read_mlg

        try:
            log = read_mlg(path)
        except MlgError as e:
            raise MsqError(str(e)) from None
        if not log.embedded_msq:
            raise MsqError(f"{os.path.basename(path)} is a datalog, not a tune, and it carries no tune of its own")
        return tune_from_msq(Msq(log.embedded_msq), path)
    return tune_from_msq(Msq.from_file(path), path)


def _banks(msq: Msq, warnings: List[str]) -> Dict[int, int]:
    """Which closed-loop bank each cylinder is on, counted from 1.  Tunes of older firmware count from 0.

    A bank the firmware has (1 or 2) is taken as written, odd as it may look.  A real tune of May 2025 holds 2
    for the rear cylinder and 3 for the front: the rear really ran on bank 2, whose trim stood at zero behind a
    dead front sensor, while bank 1's trim wound down to -20 % and reached no injector (the rear's pulse width
    in that log follows the base fuel alone).  A number that is no bank (the 3) is said to be one: which trims
    that cylinder ran with is then not known; the trims of its own bank are used for want of better."""
    stored = {c: int(msq.number(f"cylinderBankSelect{c}", c)) for c in (REAR, FRONT)}
    banks = {c: b + 1 for c, b in stored.items()} if min(stored.values()) == 0 else dict(stored)
    for cyl, bank in banks.items():
        if bank not in (1, 2):
            warnings.append(f"cylinderBankSelect puts the {CYL_NAME[cyl].lower()} cylinder on bank {bank}, and the "
                            "firmware has banks 1 and 2 only: which fuel trims that cylinder ran with is not known, "
                            "so its corrections cannot be relied on")
    return banks


def tune_from_msq(msq: Msq, path: str = "") -> Tune:
    warnings: List[str] = []
    if not msq.has("veTable"):
        raise MsqError("the tune has no veTable constant: is this a rusEFI .msq?")
    two = msq.has("ve2Table")
    ve = {REAR: _table(msq, "veTable", "veRpmBins", "veLoadBins", "Rear VE Table" if two else "VE Table")}
    separate = False
    if two:
        ve[FRONT] = _table(msq, "ve2Table", "veRpmBins", "veLoadBins", "Front VE Table")
        mode = msq.string("useSecondVeTable", "Separate Tables")
        separate = mode.strip().lower().startswith("separate")
        if not separate:
            # One table fuels both cylinders.  The front cylinder's readings are evidence about that table too,
            # so the front is analysed against it: its "table" here is veTable, and ve2Table is left alone.
            ve[FRONT] = replace(ve[REAR].copy(), title="VE Table, as it fuels the front cylinder")
            warnings.append(f"useSecondVeTable is \"{mode}\": the ECU fuels both cylinders from one VE table "
                            "(veTable). The front cylinder's readings are judged against that table too, and in "
                            "every cell the table follows the cylinder that needs more fuel; ve2Table is not used "
                            "by the ECU and is left as it is")
        elif not (ve[FRONT].values > 0).any():
            # a tune that never had its front table filled in: there is nothing to correct
            del ve[FRONT]
            separate = False
            warnings.append("the front VE table (ve2Table) is empty, so only the rear table is analysed")
    if (msq.constant("veLoadBins").units or "").strip().lower() in _TO_KPA:
        warnings.append(f"this tune was saved in {msq.constant('veLoadBins').units} (imperial units in TunerStudio): its "
                        "load bins are converted to kPa for the analysis, the file itself is left as it is")
    for cyl, table in ve.items():
        empty = int((~(table.values > 0)).sum())
        if empty:
            warnings.append(f"{empty} cell(s) of the {CYL_NAME[cyl].lower()} VE table hold zero: they are left as they are")
    stoich = msq.number("stoichRatioPrimary", AFR_DISPLAY_STOICH)
    target = None
    if msq.has("lambdaTable") and msq.has("lambdaRpmBins") and msq.has("lambdaLoadBins"):
        try:
            target = _table(msq, "lambdaTable", "lambdaRpmBins", "lambdaLoadBins", "Target lambda")
            # The numbers say what they are (lambda is near 1, AFR above 5).  The units attribute cannot be
            # relied on: newer tunes carry an expression there that names both.
            typical = float(np.nanmedian(target.values))
            if typical > 5.0:
                target = replace(target, values=target.values / AFR_DISPLAY_STOICH, units="lambda", digits=3, step=1 / 147)
            elif not 0.5 < typical < 1.6:
                target = None
                warnings.append("the tune's target table holds no usable values; the logged target lambda is used on its own")
        except MsqError as e:
            warnings.append(f"target table not usable ({e}); the logged target lambda is used on its own")
    override = msq.string("veOverrideMode", "None")
    algo = msq.string("fuelAlgorithm", "")
    if override.strip().lower() not in ("none", ""):
        load_kind = override
    elif "alpha" in algo.lower() or "tps" in algo.lower():
        load_kind = "TPS"
    else:
        load_kind = "MAP"
    facts: Dict[str, object] = {
        "signature": msq.signature, "write_date": msq.write_date,
        "engine": msq.string("engineType"), "vehicle": msq.string("vehicleName"),
        "displacement_ci": msq.number("displacement"), "cylinders": int(msq.number("cylindersCount", 2)),
        "fuel_algorithm": algo, "ve_load_axis": load_kind, "ve_load_units": ve[REAR].load_units,
        "forced_induction": msq.string("isForcedInduction", "no"),
        "closed_loop": msq.string("fuelClosedLoopCorrectionEnabled", ""),
        "ltft_enabled": msq.string("ltft_enabled", ""), "ltft_correction": msq.string("ltft_correctionEnabled", ""),
        "stft_idle_rpm": msq.number("stft_maxIdleRegionRpm"), "stft_overrun_load": msq.number("stft_maxOverrunLoad"),
        "idle_grip_limit": msq.number("idlePidDeactivationTpsThreshold"),
        "stft_power_load": msq.number("stft_minPowerLoad"), "stft_min_clt": msq.number("stft_minClt"),
        "injector_flow": msq.number("injector_flow"), "injector_flow_units": msq.string("injectorFlowAsMassFlow", ""),
        "bank": _banks(msq, warnings),
    }
    return Tune(msq=msq, path=path, ve=ve, target=target, stoich=stoich, separate_front=separate, facts=facts,
                warnings=warnings)
