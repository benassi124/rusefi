# Tune Analyze (proof of concept)

Corrects the rear and front VE tables of an Impact ECU (rusEFI `hd81`, Harley-Davidson Milwaukee-Eight) from
wideband logs. It is the test bench for a "Tune Analyze Live" feature of the tuner: the engine in `ta/` is written
so that analysing a finished log, replaying one as if it were live, and a live stream all go through the same code.

It does what TunerStudio's VE Analyze Live does, and adds the parts that matter on a V-twin whose widebands can be
fooled (air reaching the sensor at low exhaust flow, misfire, "reversion"):

- every wideband reading is lined up with the injection that caused it (engine cycles + sensor lag), instead of
  being credited to whatever cell the engine is in when the reading arrives;
- samples count only when nothing else explains a lambda error: wideband ready, no fuel cut, no acceleration
  enrichment or port wall film in play, warm-up enrichment small, operating point not moving;
- everything is weighted in seconds of data, so a 15 Hz log and a 100 Hz log of the same ride agree;
- reversion is measured, not guessed: every reading is laid over the 720 degree engine cycle, and a cell whose
  reading swings once per cycle sees exhaust during the pulse and something else between pulses. On the
  reference logs that swing is +/-5 to 7 % in closed-throttle cells and a fraction of a percent under power;
- a cell is believed only if its readings are steady. Swinging, noisy, lean-skewed or misfiring cells are flagged
  and set from their trusted neighbours instead, and only as far as the cell's own readings ask as well: a
  flagged cell's readings can hold a change back, they never cause one;
- the two cylinders are compared where a sensor is easily fooled (idle, and coasting with the throttle closed):
  where their widebands imply very different air at the same speed and load there, the one claiming more air is
  the suspect (a fooled sensor reads lean) and its cell is held or mirrored;
- a cell with little data, or with data that was all taken beside it, moves by half, and no cell moves further
  than the largest change you allow in one go, whatever set it;
- every cell carries a plain-language reason, and you can overrule any cell or block of cells.

## Running it

Needs Python 3.10+ with `numpy` and, for the desktop app, `PySide6`. Nothing else.

```bash
python tune_analyze_gui.py "Travis New.msq" "impact log.mlg" "impact log 2.mlg"
```

or start it empty and drop a `.msq` and one or more `.mlg` files on the window. TunerStudio logs that embed the
tune (the registered version writes them) need no `.msq`: the tune is taken out of the log, and "Open tune" takes
such a log as well. A tune that came out of a log is closed with the logs ("Clear logs"), so the next log is
never analysed on the tune of the last one. A tune dropped together with logs starts a new set. When a log
carries a tune of its own that differs from the tune in use, a note says in how many settings (the few are
named) and whether the VE tables are among them; what the ECU learned or what identifies the ECU does not count.

```bash
python tune_analyze.py --tune "Travis New.msq" "impact log.mlg" "impact log 2.mlg" --out results
```

prints the verdict and writes the corrected tune, one paste block per table (TunerStudio layout) and a full text
report. `--full` prints the report, `--set name=value` changes any setting from `ta/settings.py`.

The original tune is never overwritten. A saved tune differs from the original only inside `veTable` and `ve2Table`
(only `veTable` when the tune fuels both cylinders from one table, see below).

## The desktop app

- **Table views**: change in percent, recommended, current, what the readings say, trust (with seconds of data),
  noise, swing (of the reading once per engine cycle), and split (air this cylinder's readings imply against the
  other's).
- **Cell marks**: tick = trusted, tilde = thin data, bang = unsteady readings (swinging with the cycle, or noisy), not-equal = cylinders disagree, diamond = does
  not fit its neighbours. A corner triangle marks a cell you overruled.
- **Inspector** (click a cell, or drag a block): the numbers, the reason in words, the spread of the readings, the
  longest pass through the cell, and what to do with it: follow the analyzer, use the readings, fill from
  neighbours, mirror the other cylinder, or keep the tune's value, each at 0-100 %.
- **Slice**: the selected row or column, tune against recommendation, with what the readings alone would ask for.
- **Cycle**: both cylinders' readings in the selected cell against crank angle. A flat line means one gas all
  through the cycle; a swing is reversion.
- **Replay**: plays the logs back and rebuilds the analysis as it goes, the way the live feature would behave.
- **Data use**: where the recorded time went (used, operating point moving, wideband not ready, also recorded
  in another log, pauses between records, ...).
- **Choices** you make for cells belong to the logs on screen: "Clear logs" drops them and says so (save a
  session to keep them), and a session whose choices lie outside the tune's table opens without them.
- **Notes**: what the analysis found comes first, then what the files are like. The strip under the verdict
  shows the first of them; a click on it opens the whole list.
- **Export**: save the tune under a new name, copy either table for pasting into TunerStudio, save a report or
  the session (files, settings, your overrides). The report lists the cells you set by hand, so a reader can
  tell the analyzer's numbers from yours. A session stores full paths and opens from any folder.

`TUNE_ANALYZE_SCREENSHOT=<folder>` renders the main screens to PNG files and quits (for checking the look).
The window needs about 1,400 x 775 pixels (a 1920 x 1080 screen at up to 125 % scaling). Texts that do not fit
are shortened with an ellipsis and shown whole in their tooltip; nothing is cut without a mark. The mouse wheel
changes a number box or the share slider only while that control has the keyboard, so scrolling a panel never
changes a value on the way.

## How a cell is decided

For the fuel injected at time t the ECU aimed at the target lambda and multiplied the fuel by its closed-loop
trims. If the VE table were right, the wideband would read `target / trim` one transport delay later, so

    K = lambda(t + delay) x trim(t) / target(t)          new VE = old VE x K

`trim` is the short-term trim times the applied long-term trim, of the bank the tune puts the cylinder on;
warm-up and after-start enrichment are divided out as well. Where the log records the fuel actually injected,
that is used to find the applied trim, because it also holds trims the log has no channel for. The reading is
the record nearest to `t + delay`, as logged: a value interpolated between two records would be smoother than
the sensor is, and more so the slower the log.

Every sample weighs the seconds it stands for, taken from the logging rate around it, so a log whose rate
changes half way (TunerStudio polls faster once the engine is off) is weighed the same as one that does not.

K is referred to the tune that was loaded: the log records the VE the ECU used for each injection, so a log taken
while the table was being rewritten (live tuning) still measures the error of the loaded table. Load the tune the
ECU ran all the same. Only part of a measured correction is applied (see 4 below), and the part held back stays
with the loaded table: with a table 10 % away from the one the ECU ran, the recommendation comes out about 1.5 %
away. Older firmware does not record the front cylinder's VE at all; for those logs the front correction is right
only for the table the ECU really ran (the app says so). VE blend tables (`veBlendOutput`) are part of the logged
VE and stay in the tune, so their share is taken out before the logged VE is compared with the table. Whether a
cylinder's logged VE holds the blend is read off how it moves with the blend, whatever tune is loaded (a fit of
the lookup would fail as soon as the loaded tune is not the ECU's), and the app says for which cylinders the
share was taken out. Where the blend never moves in a log, the fit decides if the loaded tune is the ECU's own
table, and otherwise the logged VE is taken to hold the blend, as the public firmware computes it for the rear
cylinder. One case no log can settle: a blend that sits exactly on the VE table's own bins together with a
loaded tune edited on just those bins; the front cylinder may then be judged wrongly, and the note asks to check
the corrections there. No log on file has an acting blend, so all of this is tested on simulated engines only.

Each sample supports the four table nodes around it with the same bilinear weights the ECU uses to read the
table. Per node the analyzer keeps the weighted median of K, its spread, the swing of the reading once per
engine cycle, the short-term ripple, the share of lean bursts, the share of time the sensor read far lean, the
separate passes through the node, and how much of its data was taken at the node itself (with the engine nearer
to it than to any other node) as against beside it. A pass ends when the engine leaves the node for more than
1.5 s; a stretch of unusable data inside one stay does not make it two passes.

This attribution has a limit that the analyzer does not hide: a node gathers seconds from running up to a cell
away, so what its neighbour needs is partly credited to it. Where a node has all its data from beside it, it is
treated as thin (see 4); solving all nodes together instead of one by one would remove the effect and is not
done yet.

The swing comes from the ECU's engine-phase channel (`Sync: TDC Engine Phase`), which gives every record its
place in the 720 degree cycle with tooth resolution. A cosine and a sine of that angle are fitted to the
reading's deviation from its own local mean; because every record carries its own phase this works at any
logging rate, including logs far slower than the engine cycle. A slow log has blind spots, though: where the
time between two records is a whole number of engine cycles the logger meets the same crank angle every time
(at 15.3 records a second, the rate of the reference log while riding, that is near 1850 and 3650 RPM) and the
swing cannot be seen; around those speeds its size is uncertain by a third. The app names the speeds, from the
logging rate of the ride itself (TunerStudio polls faster while the engine is off). Below 8 records a second
the swing cannot be measured at all, and neither can it in a log without the channel or one where the ECU did
not know the engine phase: the check is then skipped for that log, and the app says so for each such log.

1. **Unsteady readings are not believed**: a swing with the engine cycle above the limit (reversion), ripple
   above the noise limit, lean bursts, far-lean time (misfire or air at the sensor: more than 2 % of the time
   spent in the cell with the wideband above lambda 1.6), or passes that disagree with each other.
2. **Cylinders that disagree**: `table x K` is each wideband's claim about the true VE. The normal relation
   between the two claims is taken under power, where exhaust flows and the sensors are least likely fooled.
   The check itself is made only in cells where at least 70 % of the data was taken with the throttle closed,
   idling or coasting: a cell where one cylinder claims more air than the normal relation by the split limit
   is flagged for that cylinder. Under power nothing is flagged, because the two cylinders of a V-twin really do
   breathe differently there; the gap is still shown in the Split view. This catches a table that an earlier
   auto-tune already inflated: both sensors then read on target, and only the comparison shows it. Fuel is
   never added to a flagged cell; fuel its own readings object to is still taken out, because a fooled sensor
   errs lean and the mixture is at least as rich as it reads. With fewer than four cells under power seen by
   both cylinders there is nothing to compare against and no cell is flagged (the app says so, however few
   cells the two have in common); and when the two cylinders seem more than 15 % apart under power, the app
   points at the widebands instead. Every number shown for the comparison ("18 % more air") is measured from
   that normal relation, not from zero, and the text names the relation. A cell that was only visited in logs
   which cannot say whether the throttle was closed is neither held against a sensor nor used for the normal
   relation. When no log at all can say, the lower 40 % by speed x load of the cells both cylinders visited
   stands in for closed-throttle running here (a stand-in; no real log set on file is of this kind).

   A closed throttle is the rider's hand AND the throttle plate: the ECU's `Idle: idling` / `Idle: coasting`
   flags or, failing them, a grip position (`accPedalUnfiltered` or `Throttle pedal position`) below the tune's
   `idlePidDeactivationTpsThreshold`, and in either case a throttle plate (TPS) no more than 3 points above
   where it rests at idle. The plate matters on cruise control: the grip is at rest and the ECU's coasting flag
   is set while the engine pulls (in the real logs the band 3 to 5 points above rest is cruise at light load,
   with the road speed held). The flags are believed where they behave like states and agree with the grip.
   Logs from the SD card written by firmware built before 13 November 2026 record them wrongly (they toggle
   several times a second, or are never set; a logger bug that is fixed in the firmware since): there the
   grip decides, and it also supplies a state the log has no flag for (2025 firmware logs only
   `Idle: coasting`). A grip that never reads closed although the engine idles is not believed. In a log
   without an idle the plate's rest is taken as the 2nd percentile of its position while running. A log with
   neither usable flags nor a usable grip cannot say: a cell that only such logs visited counts as running
   under power from 60 kPa up, a load a closed throttle does not reach (coasting sits at 15 to 35 kPa on these
   engines, idle near 40), and below that as possibly closed-throttle running; one note per such log says so.
   The app says so whenever it is not the flags that decide. Running that neither flag claims, with the hand
   off the grip and the plate at rest, is closed throttle too (the ECU sets no flag while the bike rolls with
   the engine at idle speed). What remains: cruise control with the plate less than 3 points above its rest
   still counts as a closed throttle.
3. **Corrections that stand alone**: a cell whose readings ask for a correction far (9 %) from the median of
   what its measured neighbours read, counted at the share its own data supports. The neighbours' readings are
   compared as read, so the best-measured cell of a region that is off everywhere is no misfit. A reading that
   two or more neighbours share is a feature of the engine or of the tune (a row, a column, a block) and is
   believed. One exception: a LEAN reading shared along closed-throttle cells is what air at the sensors looks
   like, so there the allowance is not made. Know its reach: it catches a lone cell and a stripe one cell wide.
   A lean zone two rows deep, read alike by both sensors and steady, is no misfit to this rule and is answered
   with fuel; such a zone is only caught by the swing test, the noise limit or the cylinder comparison. Where
   no log can tell whether the throttle was closed in a cell, the allowance is made only from 60 kPa up, and
   the text says so. (Until the late check the low end of speed x load among the visited cells stood in: it
   called a fast coast-down "power" in one set of logs, adding 13 % of fuel on air at the sensors, and a
   full-throttle row "closed" in another, leaving a real lean stripe 15 % lean.)
4. **Trusted and thin cells** take a share of their measured correction: `prior^2 / (prior^2 + error^2)`, where
   the error shrinks with seconds of data and with separate passes. A cell is **thin** when it has less than
   1.5 s of data, or was passed only once for less than 2.5 s, or when the engine was never at the cell itself
   for 0.6 s (all its data was taken beside it): it moves by half of what a trusted cell would.
   A measured correction is never taken as larger than the largest change allowed (30 %, the same adding or
   removing fuel); cells that ask for more are marked, and need another log with the new table.
5. **Flagged cells** are filled, provided they have usable readings of their own: a cell flagged for far-lean
   time with next to no usable data keeps the tune's value. Between trusted cells in the cell's own row or
   column the smooth surface through them is used; for a noisy cell it is held to the corrections those cells
   got (no more than the largest, no less than the smallest), because the surface runs through the tune's
   VALUES, and over a dip or a bump of the tune it would move the cell by an unevenness nobody measured. With
   trusted cells on one side only, the tune's shape is kept and the cell takes the correction its nearest
   trusted neighbours got. A cell's own readings always bound its fill:
   - a flagged cell moves only where its neighbours' fill and its own readings point the same way, and by the
     smaller of the two. It gains at most what the RICH EDGE of its readings asks for (one reading in five is
     richer; contamination can only make a reading leaner, so that is the most fuel the cell can need), or what
     their median asks for at the share its data supports where that is less (little data). Where nothing
     points to contamination - the readings scatter evenly about their median, with no long lean tail and no
     lean bursts, and the engine was under power - it gains at most what the MEDIAN asks for, at the share its
     data supports: the rich edge of even scatter lies 0.84 sigma below the median, and a cell held to it stays
     leaner than its neighbours however often it is logged. It loses at most what their MEDIAN asks for, at the
     share its data supports. Readings that are all lean cannot be
     used to take fuel out, readings that straddle the target leave the cell where it is, and the neighbours
     alone never move a cell against its own readings. (Until the final check a noisy cell was forced INTO the
     bracket rich edge to median: with all its readings lean that put fuel in against neighbours asking for
     none, in 392 cells of the real logs, 301 of them at closed throttle.)
   - a cell that swings, misfires or reads in lean bursts is never given more fuel than the tune has, and neither
     is a noisy cell that the cylinder comparison marks as the suspect as well;
   - a cell that does not fit its neighbours has steady readings of its own: the fill may take it as far as
     those ask and never the other way. Where the surface and the cell's own sensor point in opposite
     directions it stays where it is;
   - no fill moves a cell further than the largest change allowed, and that holds for a fill or a mirror
     asked for by hand and for "use the readings" as well (the text says when the limit stopped it).

   Cells flagged by the cylinder comparison are not filled: they keep the tune's value, less any fuel their own
   readings object to, unless you mirror them (per cell, or by default in Settings). "Fill from neighbours"
   and "Mirror other cylinder" in the inspector give exactly the values the inspector names. A choice that has
   nothing to work with in a cell (mirroring where the other cylinder has no readings) is not applied, and the
   text says so instead of claiming it.

The noise limit is the larger of the setting and 2.2 times the ripple of the log's own quietest cells: a log that
is noisy throughout is judged against itself, and a note says which limit was used. With "Blend corrections
into unmeasured neighbours" switched on (off by default), an unmeasured cell takes a share of the corrections
next to it: never more than was measured there and never beyond the largest change.

### One VE table for both cylinders

A tune with `useSecondVeTable` set to "Single Table" fuels the front cylinder from `veTable` too. The front
wideband's readings are then judged against that same table. Where both cylinders have something to say about a
cell (a flagged cell counts: its say is "no more fuel than the tune has"), the table follows the cylinder that
needs MORE fuel: the other one ends up rich there, and no cylinder is leaned on the other one's word. Where
only one of them has any data in a cell, the table follows that one either way, as with one wideband; a
cylinder with no usable data at all in the logs has no say anywhere, and a note says that the table was
corrected from the other one alone. When the two ask for fuel more than 3 % apart, a note says in how many
cells and by how much: the one that needs less runs rich by that difference whatever the table holds, and only
separate tables would let each have its own. A cylinder has a say in a cell where it has usable readings there,
and also where its wideband read far lean most of the time while it reads a mixture elsewhere (usable readings in
at least half of the cells the engine ran in): that may be a misfire, and the table is not leaned there on the
other cylinder's word. A wideband that reads no mixture (a dead input reading free air, with a few stray
readings) has no say in its far-lean cells, and a note says so. A choice stored for a cell counts as "set by
hand" only if it could be applied; and the share slider scales the
change of the shared table, whichever cylinder that change comes from. `ve2Table` is not used by the ECU in that mode and is left exactly
as it is. The verdict speaks of one table and of two sets of readings. The front's readings are
set against the VE the ECU logged for the rear: what such an ECU logs as the front's VE is zero or a lookup of
the table it does not use. In the app the Front view then shows the front cylinder's readings against the one
table and takes no choices; they are made in the Rear view, and "Copy front" is off. (Only 4 of 510 tunes on
file are of this kind, and their logs have no usable front wideband, so the two-sensor case is tested on
simulated engines only.)

## What the logs must contain

Channel names are looked up by role (`ta/channels.py`), most recent firmware first. Needed: RPM, the VE load
axis (`veTableYAxis`, else MAP or TPS), a lambda per cylinder and a target lambda. Used when present: the VE in
use per cylinder, short- and long-term trims, fuel cut code, acceleration enrichment, wall-film correction,
warm-up enrichment, wideband valid flags and pump duty, VVT state, the injected fuel mass, `outputRequestPeriod`
for the time base, `Sync: TDC Engine Phase` for the cycle swing, and `Idle: coasting` / `Idle: idling`, the
grip position and TPS for the share of closed-throttle data. The names of the 2025 firmware lines, of
lts-25kansas / lts-26lima and of master from October 2026 (which renamed eight of these channels) are all known.

When a log has no wideband pump duty (logs from the SD card never have it), no acceleration-enrichment channel
or no usable wall-film channel, the gate that depends on it is off, and the app says so in one note. An
enrichment channel that sits above zero for most of a ride holds something else and is not used.

Log at 50 Hz or faster if you can; a reduced channel set logs faster than all 1,096 channels.

Both kinds of log are read: TunerStudio's, and the ones the ECU writes to its SD card. What the reader takes
care of:

- **Time base.** TunerStudio logs run on `outputRequestPeriod` (the ECU's own time between two requests). SD-card
  logs run on the ECU's `Time` channel: their `outputRequestPeriod` belongs to a laptop that may be polling the
  ECU at the same moment and says nothing about the spacing of the records on the card.
- **End of an SD-card file.** The file is pre-allocated; what follows the last record (zeros, 0xFF, or an older
  recording) is dropped at the first empty record, the first step back of the ECU clock, or the first record
  whose counter does not follow on (an older recording keeps its own count, whatever its clock says). A few
  records lost by the card, with the clock moving on by just that many, do not end the recording.
- **Torn records** (wrong checksum, a few per TunerStudio log) are never used as samples and do not cut the log.
- **The same recording twice** is counted once: a copy under another name, and also a copy that was taken while
  TunerStudio was still writing (it holds the beginning of the finished log).
- **The same ride recorded twice**, by the laptop and by the ECU's SD card: the seconds both logs hold are taken
  from the one that logs more records a second and left out of the other. It is recognised by the ECU's own
  clock together with its serial number, its calendar clock (when it has been set) and its injection counter,
  so two rides on different days that happen to cover the same seconds after key-on are not mixed up. Each
  power-on inside a log is looked at on its own (TunerStudio keeps logging while the key is cycled, the card
  starts a file at each power-on), and where one log has a hole the other's records of that time stay in. A
  calendar clock that was set during the ride is not used. Limits: a log without the `Uptime` channel cannot be
  compared at all, and two short idle-only recordings of one ECU whose calendar clock was never set can be
  taken for one.
- **A wideband that reports exactly 0** has no reading; this is how SD-card logs show a sensor that is not ready.
- **Slow logs.** What counts as a pause follows the logging rate, so a log with three records a second is not
  cut into single records. Below about two records a second a log is of no use for this, and a note says so.
- **Table cells that hold 0** are left as they are, and a front table that was never filled in is left out.
- **Tunes saved in imperial units** have their load bins in psi; they are converted to kPa for the analysis and
  the file is written back with its own bins.
- **Tunes the rusEFI console wrote** (`CurrentTune.msq`): empty constants as `<constant .../>`, text without
  quotes, UTF-8 instead of TunerStudio's Latin-1 (names read right, and the file is still saved byte for byte).
- **A table without a digits attribute** is written back with the decimals its own numbers carry.
- **Bank numbers** (`cylinderBankSelect`) counted from 0, as older firmware wrote them, are read like those
  counted from 1. A bank the firmware has is taken as written, odd as it may look: a real 2025 tune puts the
  rear cylinder on bank 2, and the pulse width in its log confirms that bank 1's trim reached no injector. A
  number that is no bank (the same tune holds 3 for the front) is pointed out: that cylinder's trims are not
  known.
- **A TunerStudio log that carries its tune** can be opened without a `.msq`, and a session saved from it opens
  again; what is saved as the corrected tune is the tune's text, never the log.
- **Data outside the tune's load axis**, as when the tune and the log are not of the same engine setup, is
  pointed out.

## Tests

```bash
python -m pytest tests -q
```

The tests simulate engines whose real VE is known (`tests/synth.py`) and check that the analyzer finds it, that
contaminated cells are caught, and that the files it writes are exact. Four files hold the cases that a review
against some 400 real Impact ECU logs and 240 tunes brought up: `test_field_cases.py` (SD-card clock and file
tails, torn records, copies, tunes with empty cells, the change limit, a dead wideband),
`test_evidence_cases.py` (far-lean time, changing log rates, VE blends, banks, the throttle-step setting),
`test_decision_cases.py` (fills against a cell's own readings, the cylinder comparison without data under
power, explanations after an override) and `test_app_cases.py` (file edge cases and the window). A second
review of the fixed code added `test_review2_formats.py`, `test_review2_evidence.py`,
`test_review2_decisions.py` and `test_review2_app.py`; every test in them names what went wrong before. A final
check of those fixes by four more skeptics added `test_final_check_cases.py`.

## Layout

| Path | What |
|---|---|
| `ta/mlg.py`, `ta/msq.py`, `ta/tune.py` | log reader, tune reader/patcher, table model |
| `ta/rides.py` | recognising one ride that was recorded twice |
| `ta/channels.py`, `ta/settings.py` | channel roles, every tunable number |
| `ta/evidence.py` | per-sample K: delay alignment and gates |
| `ta/cells.py` | per-node statistics |
| `ta/analyze.py`, `ta/surface.py` | decisions, cylinder cross-check, fills |
| `ta/explain.py`, `ta/export.py` | words, files |
| `ta_gui/` | the PySide6 app |
| `tune_analyze.py`, `tune_analyze_gui.py` | command line, desktop app |
