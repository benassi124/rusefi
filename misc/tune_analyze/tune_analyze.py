#!/usr/bin/env python3
"""
Tune Analyze for the Impact ECU: correct the rear and front VE tables from wideband logs.

    python tune_analyze.py --tune "Travis New.msq" "impact log.mlg" "impact log 2.mlg"

Prints the verdict, and with --out writes the corrected tune, a paste block per table and a full report.
The desktop app is tune_analyze_gui.py; both use the same engine (the ta package).
"""

import argparse
import difflib
import os
import sys

from ta import __version__
from ta import analyze as A
from ta import export, mlg, tune as tune_mod
from ta.channels import ChannelError
from ta.explain import summary_lines
from ta.msq import Msq, MsqError, differing_settings
from ta.settings import Settings
from ta.tune import CYL_NAME

EMBEDDED = " (embedded tune)"


def parse_args(argv):
    p = argparse.ArgumentParser(description=__doc__.strip().splitlines()[0])
    p.add_argument("logs", nargs="+", help="one or more .mlg logs (TunerStudio or SD card)")
    p.add_argument("--tune", "-t", help="the .msq the ECU was running (default: the tune embedded in the first log)")
    p.add_argument("--out", "-o", help="folder for the corrected tune, paste blocks and report")
    p.add_argument("--set", "-s", action="append", default=[], metavar="NAME=VALUE",
                   help="change a setting, e.g. --set ripple_limit_pct=5 (see ta/settings.py)")
    p.add_argument("--full", action="store_true", help="print the full report instead of the summary")
    p.add_argument("--version", action="version", version=f"tune_analyze {__version__}")
    return p.parse_args(argv)


def apply_sets(s: Settings, pairs):
    """Apply NAME=VALUE pairs to the settings; anything that is not a setting or not a usable value stops here."""
    names = Settings.names()
    for pair in pairs:
        if "=" not in pair:
            raise SystemExit(f"error: --set expects NAME=VALUE, got {pair!r}")
        name, value = (part.strip() for part in pair.split("=", 1))
        if name not in names:
            close = difflib.get_close_matches(name, names, n=1)
            raise SystemExit(f"error: there is no setting called {name!r}" + (f" (did you mean {close[0]}?)" if close else ""))
        if isinstance(getattr(s, name), bool):
            word = value.lower()
            if word not in ("1", "true", "yes", "on", "0", "false", "no", "off"):
                raise SystemExit(f"error: --set {name} takes yes or no, got {value!r}")
            setattr(s, name, word in ("1", "true", "yes", "on"))
        else:
            try:
                setattr(s, name, float(value))
            except ValueError:
                raise SystemExit(f"error: --set {name} takes a number written with a decimal point, got {value!r}") from None
    problems = s.problems()
    if problems:
        raise SystemExit("error: " + "; ".join(problems))
    return s


def other_tune_notes(tn, logs):
    """One note for every log that carries a tune of its own which is not the tune in use: the result, and the
    corrected tune that is written, rest on the tune in use, and the bike may have run the other one."""
    notes = []
    in_use = os.path.basename(tn.path.replace(EMBEDDED, "")) or "the tune"
    for lg in logs:
        if not lg.embedded_msq or os.path.abspath(lg.path) == os.path.abspath(tn.path.replace(EMBEDDED, "")):
            continue
        try:
            names = differing_settings(Msq(lg.embedded_msq), tn.msq)
        except MsqError:
            continue
        if not names:
            continue
        tables = [n for n in names if n in ("veTable", "ve2Table", "veRpmBins", "veLoadBins")]
        other = [n for n in names if n not in tables]
        which = f" ({', '.join(other)})" if 0 < len(other) <= 3 else ""
        where = "the VE tables among them" if tables and other else ("in the VE tables" if tables else "not in the VE tables")
        notes.append(f"{lg.name} carries a tune of its own that differs from the tune in use ({in_use}) in {len(names)} "
                     f"setting{'s' if len(names) != 1 else ''}{which}, {where}; give that log alone, or its tune with "
                     "--tune, if it is the one the bike ran")
    return notes


def write_outputs(res: A.Result, folder: str):
    """The corrected tune, a paste block per table and the report.  Returns the paths written."""
    tn = res.tune
    os.makedirs(folder, exist_ok=True)
    base = os.path.splitext(os.path.basename(tn.path.replace(EMBEDDED, "")))[0].lstrip(". ") or "tune"
    tune_out = os.path.join(folder, base + " - analyzed.msq")
    export.save_tune(res, tune_out)
    written = [tune_out]
    for cyl in res.cylinders:
        if cyl != min(res.cylinders) and tn.shared_table:
            continue                            # one table for both cylinders: one paste block
        p = os.path.join(folder, f"{base} - {CYL_NAME[cyl].lower()} VE paste.txt")
        with open(p, "w", newline="") as fh:
            fh.write(export.paste_block(tn, cyl, res.cylinders[cyl].new))
        written.append(p)
    rep = os.path.join(folder, base + " - report.txt")
    with open(rep, "w", encoding="utf-8") as fh:
        fh.write(export.text_report(res))
    written.append(rep)
    return written


def main(argv=None):
    # Output that is redirected to a file or a pipe is encoded with the Windows code page, which cannot hold
    # every letter a file or vehicle name may have: an unprintable letter becomes "?" instead of a crash.
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(errors="replace")
    args = parse_args(sys.argv[1:] if argv is None else argv)
    s = apply_sets(Settings(), args.set)
    try:
        logs = [mlg.read_mlg(p) for p in args.logs]
        if args.tune:
            tn = tune_mod.load_tune(args.tune)
        else:
            embedded = next((lg for lg in logs if lg.embedded_msq), None)
            if embedded is None:
                raise SystemExit("error: none of the logs carries an embedded tune: pass the .msq with --tune")
            tn = tune_mod.tune_from_msq(Msq(embedded.embedded_msq), embedded.path + EMBEDDED)
        res = A.analyze(tn, logs, s)
        res.notes = other_tune_notes(tn, logs) + res.notes
    except (mlg.MlgError, MsqError, ChannelError, OSError) as e:
        raise SystemExit(f"error: {e}")

    if args.full:
        print(export.text_report(res))
    else:
        for line in summary_lines(res):
            print(line)
        for note in res.notes:
            print("Note:", note)

    if args.out:
        try:
            written = write_outputs(res, args.out)
        except OSError as e:
            raise SystemExit(f"error: nothing more could be written to {args.out!r}: {e.strerror or e}")
        print("\nWrote:")
        for p in written:
            print("  " + p)
    return 0


if __name__ == "__main__":
    sys.exit(main())
