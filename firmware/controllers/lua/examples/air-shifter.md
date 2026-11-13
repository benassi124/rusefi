# air-shifter.lua - setup guide

RPM-based automatic air shifter (upshift only) for the Impact ECU (hd81) on a
Milwaukee-Eight Gen2 (2023.5+) with the analog gear position sensor. Written for
Lima (lts-26lima); every Lua hook it uses also exists on Kansas (lts-25kansas).

The details live here rather than in the script because the hd81 Lua script
field holds only 23,000 characters.

One script covers both 6-speed gearboxes:

- stock 1-N-2-3-4-5-6
- neutral-down N-1-2-3-4-5-6

The script reads the gear position sensor voltage itself (pin 78, Lua aux
analog #1). It turns that voltage into a gear using its **own** voltage windows:
two script curves hold the low and high voltage of each gear's window. Neutral
gets no window, so the same window ladder works for either gearbox.

The ECU's Gear Detection dialog is still needed. The ECU's cut tables look up
their cells by the ECU's Detected Gear, not by these windows (setup steps 3
and 4).

## What it does

1. When auto-shift is armed and RPM reaches the shift RPM for the current gear,
   the shift fires. The shift RPM is the curve value minus `airShiftEarly`.
2. The script requests the ECU shift cut (Shift Torque Reduction) and energizes
   the solenoid in the same Lua tick.
3. The solenoid stays on for the same window as the ECU cut, within about 5 ms.
   So the Shift Torque Reduction Time table sets **both** the cut time and the
   solenoid on-time. When the cut ends the output is switched off; it is also
   switched off on every fault, on disable and at the 0.5 s hard limit.
   Venting the cylinder is the valve's job: use a 3-way (3/2) normally-closed
   solenoid valve with an exhaust port and a spring-return cylinder, so
   de-energizing exhausts the air and returns the shifter. A 2-way valve traps
   the air.
4. The shift counts as landed when the voltage has sat inside the next gear's
   window for 20 ms.
5. The next auto-shift then waits until RPM is 300 below that gear's fire point,
   or until the twist grip is lifted below 20 %.

## Arming

All of these must be true:

- `airShiftEnable` = 1. Use it to switch off for burnouts. All five settings
  apply live, no Burn needed.
- Twist grip (Driver Throttle Intent) >= `airShiftMinApp` %.
- After enabling, or after turning the arm switch on, the twist grip has been
  below 20 % at least once.
- The optional physical arm switch is on, if one is configured
  (`ARM_SWITCH_INPUT` in the script).
- Vehicle speed >= `airShiftMinKph` (0 = no speed check). This stops a shift
  while revving in neutral at a standstill if a gear window is set wrong. It
  does not help when rolling in neutral above that speed. If the speed only
  reaches `airShiftMinKph` while RPM is already above the fire point (clutch
  slip, speed dropout), the shift fires right away - keep gear 1's fire RPM
  well above the launch RPM.
- The gear sensor voltage has been inside the window of gear 1-5 for 50 ms
  (a landing counts after 20 ms).

## Safety

- **Never shifts without the cut.** The cut must be able to happen: Shift Torque
  Reduction enabled, time limit on, RPM / twist grip / coolant at or above the
  Torque Reduction arming values, and no Torque Reduction Button pin assigned.
  If not, auto-shift **skips** that gear until the twist grip drops below 20 %
  or RPM falls 300 below the fire point. Lua gauge 5 then shows 4.
- **Cut not confirmed:** if the ECU does not confirm the cut within 10 ms, the
  solenoid is dropped and auto-shift locks out.
- **Solenoid time limit:** the solenoid is never on longer than `airShiftMaxMs`,
  and never longer than 500 ms whatever the setting says.
- **Shift not landed:** if the voltage has not reached the next gear's window
  within `airShiftMaxMs` of firing (or leaves it again), auto-shift locks out.
  Once it is in the window, the landing counts after 20 ms there. A twist-grip
  lift below 20 % during that wait ends it without a fault.
- **No gear reading:** if the gear sensor input is not set or its reading is
  stale, there is no gear, so there is no shift.
- **Reading lost at the shift point:** if RPM passes the fire point of the last
  known gear while there has been no steady gear reading for more than 50 ms,
  that gear is **skipped** until the twist grip drops below 20 %, RPM falls 300
  below the fire point, or a different gear is read steadily. Lua gauge 5 then
  shows 6. Shorter glitches only delay the shift (by up to ~65 ms).
- **Lockout:** lasts until the twist grip drops below 20 %.

## TunerStudio setup

### 1. Shift Torque Reduction (Flat Shift)

- Enable Shift Torque Reduction = enabled.
- Activation Mode = "Torque Reduction Button", and Torque Reduction Button =
  NONE. The script drives the trigger.
- Torque Reduction Arming APP must be <= `airShiftMinApp`. Otherwise every shift
  made with the grip between the two values is skipped.
- Torque Reduction Arming RPM must be **below** the RPM each gear lands at after
  a shift (e.g. about 4800 after a 7000 rpm 1-2 on the stock box). Otherwise the
  cut and the solenoid end during engagement.

### 2. Limit Torque Reduction Time = yes

If this is not yes, the time table is ignored. Firmware with the restored
TunerStudio field shows it in the Shift Torque Reduction Time table dialog.

On older firmware (all Lima builds up to 2026-10), set it from the console:

```
set limitTorqueReductionTime 1
burnconfig
```

Then reconnect TunerStudio and keep the ECU's values. Loading an older .msq can
set it back to no; the script prints a console warning if it is off.

### 3. Cut tables

This covers the Shift Torque Reduction Time table, Torque Reduction Ignition Cut
Table and Torque Reduction Ignition Retard Table.

Each table has only 2 gear rows on this firmware. For per-gear values:

- Set "X axis" = Gear (detected), with X bins 1 2 3 4 5 6.
- Put the **same** values in both rows.
- Every time cell must be > 0, and every cut % cell must be > 0.
- The retard table is the absolute timing during the cut, not a subtraction.

These tables use the ECU's Detected Gear (step 4), **not** the script's windows.
The ECU re-reads the time cell every 5 ms with the gear it detects at that
moment:

- During an N -> N+1 shift, cell N applies until the ECU detects N+1, then
  cell N+1 applies.
- If cell N+1 is shorter than the time already elapsed, the cut and the
  solenoid end the moment the ECU detects N+1. To get the full cell N time, keep
  cell N+1 >= cell N.
- Neutral (mid 1-2 on the stock box) uses the gear-1 column.
- The cut, and the solenoid with it, also ends if RPM or twist grip fall below
  the arming values.

Choosing the time cells: the time cell is also the solenoid on-time, so it must
be long enough for the shifter to move the drum. Measure it: in a log, time
from fire (Lua gauge 3 changes to 4) to Lua gauge 1 entering the next gear's
window, minus about 20-40 ms for the input filter (gauge 1 is the filtered
reading), then set each cell to at least that plus a margin. Bench-check whether this
shifter still completes a shift if the solenoid drops mid-travel; if it does
not, the cells must cover the whole drum travel.

### 4. Gear Detection (ECU, used by the cut tables)

Pick the Mode ("normal" for stock, "neutral first" for neutral-down) and set the
thresholds. In a log, Detected Gear must match Lua gauge 6 (the script's gear)
on every plateau.

### 5. Gear voltage windows (used by the script)

First check Lua Analog Inputs: ADC #1 = "78 Gear Position" (every IWS hd81 tune
has this; power cycle after changing it). With no reading the script prints a
console warning after a Burn and never shifts.

Two script curves, X = 1..16 (all 16 points, strictly ascending; only gears 1-6
are read):

| Curve | Name | Y value |
|---|---|---|
| Script Curve #1 | `GearVoltLow` | bottom of each gear's window |
| Script Curve #2 | `GearVoltHigh` | top of each gear's window |

- Windows must not touch or overlap, and **neutral must fall outside all of
  them**. After a Burn the script prints console warnings for empty, touching
  or overlapping windows. Leave gaps between windows so a transit reads as
  gear 0.
- Measure **this** bike: log Lua gauge 1 (the gear sensor voltage - the same
  column the IWS gear calibrator reads) while sitting in each gear.
- Set each window to about plateau +/- 0.15 V, narrower where gears sit close
  together.
- **Do not paste the IWS gear calibrator's "Calibration Bounds"** (Lower (Exit)
  / Upper (Entry)) into these curves. Those are the quickshifter gates - the
  gaps **between** gears, the opposite of what these windows need. With them,
  every real gear reads 0 and stock-box neutral reads as gear 1. Use only the
  calibrator's plateau voltages, without the neutral plateau.
- Starting point only - two stock Gen2 bikes measured: 1st 0.51, N 0.91,
  2nd 1.29, 3rd 2.08, 4th 2.87, 5th 3.66, 6th 4.43 V.
- No neutral-down plateaus are on file; log that gearbox before use.
- Check: with the bike in neutral, Lua gauge 6 must read 0. In each gear it
  must match the ECU's Detected Gear (the script prints a console warning
  once per Burn if they disagree for 200 ms outside a shift, or if the ECU
  has no Detected Gear while the script sees a gear).
- The ECU smooths this input (10 Hz low-pass), so the reading enters the next
  window about 10-45 ms after the drum arrives (later for a fast drum move or
  narrow windows), and the landing counts 20 ms after that.
- During a sensor dropout Lua gauge 1 keeps its last value for up to 5 s, then
  logs 0; gauge 6 reads 0.

### 6. Shift RPM curve

Script Curve #6 (no IWS script uses it), Name = `AirShiftRpm`:

- X = 1 2 3 4 5 6 7 8 (all 8 points, strictly ascending).
- Y = RPM to shift **out of** that gear; 0 = never auto-shift out of it. Y for
  6, 7 and 8 is ignored.
- Gear 1's fire RPM must be well above the 2-step RPM plus its overshoot, or the
  bike shifts on the line.

### 7. Lua Script Settings

TunerStudio shows slots 1-6. Slots 1-2 usually hold the unused upstream
leftovers `compReleaseRpm` / `compReleaseDur`, so use slots 2-6 (overwrite
slot 2). Names are not case sensitive and must be 15 characters or fewer. A
name that is missing uses the default.

| Name | Meaning | Default |
|---|---|---|
| `airShiftEnable` | 1 = on, 0 = off | 0 (off) |
| `airShiftMinApp` | twist grip % needed to arm; must be above 20 (the lift threshold) or the script disables itself | 90 |
| `airShiftEarly` | fire this many RPM before the curve value | 0 |
| `airShiftMaxMs` | max ms from fire to new gear seen; also the solenoid limit | 350 |
| `airShiftMinKph` | minimum vehicle speed in km/h (mph x 1.61); 0 = no speed check | 10 |

`airShiftMaxMs` must be:

- at least 50;
- at least 30 ms longer than the longest Shift Torque Reduction Time;
- long enough for the drum travel plus about 50 ms (sensor smoothing plus the
  20 ms steady check).

Otherwise good shifts lock out.

`airShiftMinKph` uses the ECU's Vehicle Speed (km/h). On hd81 Lima that is the
bike's **rear** wheel speed (Lima logs show Vehicle Speed equal to the rear
wheel speed; no VSS setup needed). A burnout or launch wheelspin therefore
reads as moving, so switch auto-shift off with `airShiftEnable` (or the arm
switch) for burnouts. If there is no speed reading after a Burn, the script
prints a console warning; with no reading it never shifts.

### 8. Solenoid output

Lua Script PWM Outputs: output #0 = solenoid.

- **Placeholder:** the output has not been chosen yet (`SOLENOID_CHANNEL` in the
  script).
- The hd81 output list includes an unused "Aux Out Air Shifter" output. Confirm
  its current rating and flyback protection first.
- **Bench check:** during `luareset` or a failed script upload, the pin becomes
  an input with pull-up. Make sure the solenoid stays off then.
- Never reset or upload Lua while riding.

### Solenoid test button

With the engine off, each click of TunerStudio **Lua Buttons -> Lua Button #1**
energizes the solenoid for 150 ms: one click and one cylinder stroke. The
console prints `AirShift: solenoid test pulse` and Lua gauge 3 shows 7 during
the pulse.

- Engine running (RPM above 0) or a shift in progress: the press is ignored
  (`solenoid test ignored - engine must be off`). No shift cut is requested by
  the test, so it must never shift a running gearbox.
- Works with `airShiftEnable` = 0 and before the windows/curves are set up, so
  the wiring can be checked first. A fault lockout stays in place afterwards.
- A bike in gear with air connected will try to shift; test in neutral or with
  the air supply off if you only want to hear the click. "Engine off" means
  RPM 0 only, so it also fires while rolling with the engine off - test only
  with the bike standing.
- Only Lua Buttons #1-#4 work on Lima/Kansas firmware (#5-#10 are shown but not
  counted); change `TEST_TS_BUTTON` in the script to use another of #1-#4.

### Optional handlebar button and arm switch

Set `BUTTON_INPUT` / `ARM_SWITCH_INPUT` at the top of the script to a Lua
digital input slot (0..7 = TS "Lua Digital Inputs" Digital #1..#8). hd81 offers
Aux In Analog1, Aux In Boost/Analog2, Aux In Boost/Analog3, Aux In Flex and
32 Oil Pressure as digital inputs. For a switch to ground, set that input's
"Mode #N" = PULLUP.

The button follows the same rules as auto-shift (including the speed check) but
ignores the RPM curve, and fires one shift per press. A press made during a
shift, or before the new gear has read steadily for 50 ms, is ignored.

## Logging (Lua gauges)

| Gauge | Content |
|---|---|
| 1 | gear sensor voltage (hd81 dashboard label "Gear Lever Sensor"; holds its last value during a dropout) |
| 3 | state |
| 4 | fire RPM for the current gear (0 = no auto-shift) |
| 5 | last fault |
| 6 | the script's gear from the voltage windows (0 = between windows or neutral) |

Gauge 3 state values:

| Value | State |
|---|---|
| 0 | off |
| 1 | not armed |
| 2 | ready |
| 3 | fired, waiting for the cut |
| 4 | shifting (cut + solenoid) |
| 5 | waiting for the new gear |
| 6 | lockout |
| 7 | solenoid test pulse |

Gauge 5 fault values:

| Value | Fault |
|---|---|
| 0 | none |
| 1 | ECU did not confirm the cut (check Activation Mode, Torque Reduction Button = NONE, time cells > 0) |
| 2 | new gear not seen |
| 3 | solenoid hit its time limit |
| 4 | shift skipped because the cut was not armed |
| 5 | new gear not seen after the twist grip rolled off mid-shift (below Torque Reduction Arming APP, which ended the cut) |
| 6 | shift skipped because there was no steady gear reading at the shift point |

## Merging into another script

- Call `airShiftTick()` from that script's `onTick`, and keep a single
  `setTickRate`.
- Keep `startPwm()` as the **last** top-level statement.
- Only one piece of code may call `setTorqueReductionState()`. If another
  feature (e.g. the IWS quickshifter) also wants the cut, make `fire()` /
  `release()` set a shared request flag, then call `setTorqueReductionState()`
  once per tick with the OR of all requests.
- Use a free Lua PWM channel, free gauges and free script curves:
  - the IWS quickshifter uses curves 1-4 and writes the gear voltage to gauge 1
    (keep only one writer);
  - the IWS ACR script uses PWM 0/1 and gauges 3-6.
- There are only 6 script curves and this script needs 3 (AirShiftRpm,
  GearVoltLow, GearVoltHigh). The IWS quickshifter reads curves 1-4 by number,
  so the two do not fit together as-is: a merged script would have to derive
  the gear windows from the quickshifter's gate curves (gear g lies between the
  gate below it and the gate above it) instead of using GearVoltLow/High.
