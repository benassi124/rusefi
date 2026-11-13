# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

rusEFI is an open-source engine control unit firmware for STM32 microcontrollers.

## Session reporting & knowledge capture

After each completed unit of work (a landed feature, a fixed bug, or a finished investigation), and at minimum once per working session:

1. **Append** a dated entry to `docs/report.md` — never rewrite or reorder earlier entries. Cover: what was done, key decisions and why, validation performed (tests run, hardware checks), and open follow-ups. Match the file's existing style: plain ASCII, `-`/`->` instead of dashes/arrows, tables for change inventories.
2. **Fold durable, non-obvious knowledge into this CLAUDE.md**: build/tooling quirks, hardware protocols, architecture invariants, recurring debugging root-causes. Skip anything derivable from the code or git history — CLAUDE.md records what the code cannot say.

## Build Commands

Default to building with 12 threads unless otherwise specified (-j12 etc).

### Building Firmware

Each board+chip combination has its own compile script in `firmware/config/boards/<board>/`:

```bash
# Example: Build for Proteus F7
cd firmware/config/boards/proteus
./compile_proteus_f7.sh
```

Outputs are placed in `firmware/deliver/`:
- `rusefi.bin` - Complete image (bootloader + firmware) for blank ECUs
- `rusefi_update.srec` - Update image for bootloader flashing

### Unit Tests

```bash
cd unit_tests
./test.sh

# Run a specific test
./test.sh TestName
```

`test.sh` is the recommended way to run tests as it automatically handles both the build (`make`) and execution.

#### Code Coverage
Coverage reports are generated using `gcovr` (requires Python 3).

```bash
cd unit_tests
./run_coverage.sh
```

This script:
1. Sets up a local Python virtual environment in `unit_tests/venv/`
2. Installs `gcovr`
3. Builds tests with `COVERAGE=yes`
4. Runs all tests
5. Generates HTML and JSON reports in `unit_tests/coverage_reports/`

Exclusion patterns (e.g., for `googletest` or the `unit_tests` directory itself) are defined in `unit_tests/coverage_common.sh`.

The build system does not track compiler-flag changes, so run `make clean` in `unit_tests/` when switching between coverage and non-coverage builds — otherwise stale objects produce a near-zero (or needlessly instrumented) result.

#### Compiling firmware headers without the generator

A reduced host check of a header change (no make, no Gradle) can use the checked-in live data structs (`firmware/live_data_generated/*_generated.h`), but they include `rusefi_types.h` -> `generated_lookup_meta.h`, which does `#include META_GENERATED_H_OVERRIDE` (`rusefi_generated_<board>.h`, written by the Java config tool, never checked in). A stub header with the numeric `#define`s of `firmware/integration/rusefi_config_shared.txt` is enough for all 45 of those structs, their own `sizeof` static_asserts included (`CAM_INPUTS_COUNT` there is `BANKS_COUNT` x `CAMS_PER_BANK` = 4); pass `-DMETA_GENERATED_H_OVERRIDE='"stub.h"' -DEFI_UNIT_TEST=1 -Iunit_tests` (for `efifeatures.h`). Anything that includes `pch.h`, such as a unit test file, needs the whole generated set and stays out of reach. See the 2026-11-30 report.

Unit tests use Google Test and run on PC, not on the ECU.

#### Troubleshooting test output

`EngineTestHelper::applyTriggerWaveform()` also increments the global configuration version and notifies hardware controllers. Static ETB controllers can retain PID pointers into an earlier test's destroyed configuration when the next test skips throttle initialization (for example, without TPS sensors). A later configuration notification then reads the stale pointer in `Pid::isSame()`, detectable under Valgrind. For tests that only need trigger/cylinder geometry refreshed, use `engine->updateTriggerConfiguration()` directly; tests of global configuration changes still require ETB lifetime isolation. See the MAP sampling tests and the 2026-09-29 report.

Starter tests must explicitly clear `enginePins.starterControl` in setup and cleanup. `EngineTestHelper` resets injector/coil outputs and pin registrations, but an unassigned starter retains its logical output across tests; the next `doStartCranking()` then sees an already-engaged starter and skips new-engagement behavior.

To inspect what a test actually scheduled/executed (events, timings, sniffer/logic traces) call `setUnitTestCreateLogs(true)` (declared in `unit_tests/test-framework/engine_test_helper.h`) before constructing `EngineTestHelper` — typically from `main.cpp` or at the top of an individual test. When enabled, each test writes per-test artifacts (e.g. `unittest_<Suite>_<Name>_trace.json`, logic-data, and engine-sniffer files) into the `unit_tests/test_results/` directory (`TEST_RESULTS_DIR` in `unit_test_logger.h`); the absolute path is printed at process exit by `sayByeBye()`. This is the recommended way to diagnose unexpected scheduler/RPM/injection behavior instead of adding ad-hoc `printf`s.

See also unit_tests/test_results/readme.md for unit tests output.

**Cross-platform requirement**: Unit test code MUST build and run on all supported host platforms — Linux (GCC/Clang), macOS (Clang), and Windows (MSVC and MinGW). Avoid POSIX-only APIs (e.g. `realpath`, `PATH_MAX`, `dirent.h` without guards) unless wrapped in `#ifdef` guards or replaced by portable C++ equivalents. Prefer `std::filesystem` over POSIX path APIs.

### Code Generation

```bash
# Generate configs for a specific board
firmware/gen_config_board.sh <board>

# Generate all board configs
firmware/gen_config.sh

# Generate enum-to-string conversions
firmware/gen_enum_to_string.sh
```

## Architecture

### Directory Structure

- `firmware/config/boards/` - Hardware configuration and defaults for different ECU hardware
- `firmware/config/engines/` - Hardware-agnostic configuration for engines (orthogonal to what ECU you run)
- `firmware/controllers/` - Core control logic
  - `algo/` - Fuel, ignition, and air calculations
  - `actuators/` - Control for engine-asynchronous outputs like electonic throttle, idle, AC, boost, VVT, etc.
  - `engine_cycle/` - Control for engine-synchronous outputs like injection, ignition
  - `sensors/` - Input processing (ADC, thermistors, pressure)
  - `trigger/` - Crank/cam position decoding and sync
  - `can/` - CAN bus communication
  - `lua/` - Runtime scripting
- `firmware/hw_layer/` - Hardware abstraction layer
  - `ports/at32/` (Artery AT32F435) is not used at the moment: both AT32 boards (`at_start_f435`, `m74_9`) are disabled (`meta-info.disabled_env`), so no CI build exercises this port
- `firmware/libfirmware/` - Reusable library code
- `firmware/util/` - Self-contained utilities (no external dependencies)
- `unit_tests/` - Google Test suite
- `simulator/` - Windows/Linux firmware simulator

### Deep Dive AI Guidance
For detailed technical documentation intended for AI assistants, see:
- [Fueling System](docs/AI/fueling_system.md) - Mass-based fueling pipeline (17 stages).
- [Ignition System](docs/AI/ignition_system.md) - Timing calculation and spark scheduling.
- [Engine Protection](docs/AI/protection_system.md) - LimpManager and cut logic.
- [Sensor Framework](docs/AI/sensors_system.md) - Sensor registry, conversion pipeline, redundancy and mocking.
- [Scheduling & Timing](docs/AI/scheduling_system.md) - Microsecond timer, event queue/executor, angle-based scheduling, periodic callback rates (fast 200 Hz / slow 20 Hz) and other fixed-rate loops.
- [Lua Scripting API](docs/AI/lua_scripting.md) - Custom Lua hooks (lua_hooks.cpp and friends) grouped by category, indexing conventions, how to add a hook.
- [SD Card Logging](docs/AI/sd_card_logging.md) - SD thread mode state machine, .mlg/.teeth formats, f_expand pre-allocation.
- [Configuration Storage](docs/AI/configuration_storage.md) - Storage manager, INT_FLASH/MFS/SD backends, double-copy settings write, extra flash pages piggybacked on the settings sector.
- [Hellen Board Mapping](docs/hellen-board-mapping.md) - Connector-pin -> hellen-one module -> STM32 pin mapping chain: meta headers (H144_/MM100_ namespaces), connector YAMLs + PinoutLogic codegen, resistor-based board ID; also how to recover the mapping from module schematic PDFs (pdftotext + Altium hidden-text artifacts).
- [Hardware Re-init & requiresPowerCycle](docs/hardware-reinit-and-power-cycle.md) - How Burn applies settings live (activeConfiguration diff, applyNewHardwareSettings stop/start), and the annotated list of reboot-only settings.
- [Board Configuration Override Hooks](docs/board-configuration-override-hooks.md) - custom_board_DefaultConfiguration vs ConfigOverrides vs fix_configuration vs validateConfig vs OnConfigurationChange: lifecycle timelines and decision guide.
- [Sensor Rate-of-Change Handling](docs/sensor-rate-of-change-filtering.md) - per-sensor inventory of low-pass cutoffs, ExpAverage smoothing, slew limiting and rate-based control inputs; notably there are NO rate-of-change plausibility warnings anywhere.
- [Java Gradle Structure Review](docs/java-gradle-structure-review.md) - Gradle subproject inventory, dependency graph, and known structural issues in `java_console/` + `java_tools/`.
- [Java Connectivity & UI Unit Testing](docs/java-connectivity-ui-unit-testing.md) - Test approach for the console connectivity/flashing/session layer and Swing UI: established fake/seam patterns and a refactoring-cost-ordered test backlog.

### Key Concepts

- **Event-driven execution**: Trigger events from crank/cam sensors drive the main control loop
- **Angle-based scheduling**: Events scheduled by crank angle, not just time
- **Configuration-driven**: Board and engine parameters externalized; firmware adapts via configuration
- **Calibration Compatibility**: Maintaining [compatibility with older tunes](docs/calibration-compatibility.md) when adding new parameters.
- **ChibiOS RTOS**: Real-time operating system foundation
- **Config validate vs fix separation**: `validateConfigOnStartUpOrBurn()` is read-only validation; ALL configuration mutation on startup/burn belongs in `applyDefaultsOrFixAfterBurn()` (returns true if it changed anything). Board-specific fixes go in the `custom_board_fix_configuration` override (same changed-flag contract); `custom_board_validateConfig` must never mutate config.
- **Crank-only phase sync invariants** (see 2026-10-09 report): on the first sync point after a sync loss `onShaftSynchronization()` sets `synchronizationCounter = 0`, but nothing clears `m_hasSynchronizedPhase` there - so any `syncEnginePhase()` call made *before* crank sync (e.g. from a per-edge listener using `triggerStateIndex`, which before sync just counts teeth since decoder reset) silently becomes "first synced revolution = even". Phase is only cleared by `resetState` (first tooth after a >1 s gap), `onTriggerError`, or reconfiguration - not by `setStopSpinning`. When reading logs, wasted spark in the first synced revolutions does not mean "no phase": `getCurrentIgnitionMode()` forces wasted spark while `SPINNING_UP`, which ends at the cycle-RPM sample at counter 2 (counter 4 if a phase shift dropped the sample). On odd-fire engines the `Ignition: Mode` channel always reads individual coils (wasted is remapped), so use `.teeth` coil bits; a `.teeth` row with no bit change at a spark tooth is a spark fired without dwell.
- **Starting-problem log gotchas** (see 2026-10-17 report): SD `.teeth` logs drop blocks of rows at running speed (an exact 30-tooth drop keeps the gap pattern and fakes a revolution-parity flip), the `Sync` column is often stale at file start and the first row is a state row, not a tooth - check the logged `Sync` before calling a hole a sync loss. The decoder cannot detect rotation direction: after a stall/kickback the next "gap" arrives 2*(k_turnaround+1) teeth after the last one and tooth-scheduled sparks/injections keep firing while turning backwards; the over-dwell auto-fire (1.5x dwell, `spark_logic.cpp`) releases the coil before TDC at a near-stall. With `useSeparateAdvanceForCranking = Table`, `crankingTimingAngle` is unused (the `crankingAdvance` table rules).
- **hd81 "Crank Sync" phase detector, as read from its own channels** (see 2026-10-23 report; private source, rule inferred and matched to `crankSyncRatio0`/phase flags on every logged decision): `crankSyncRatio0` = p[k]/p[k-3] of the latest tooth (`crankSyncToothCount` = look-back), recomputed every tooth while the 720-deg `RPM` channel is < `crankSyncRpmThreshold` (re-armed on RPM dips, reset to 0 at engine stop), but the decision is taken only at decoder index 24 (= `crankSyncPosition` 12, the 12th tooth after the gap) with strict `>`. The same check runs BEFORE crank sync at the 12th tooth *event* after decoder reset (the logged index counts 2 per tooth from the first tooth; teeth_tool's `presync_r3_at_12` is one tooth later). A pre-sync firing calls `syncEnginePhase(2,1)`; the counter reset at the first gap makes the result the default parity (first synced revolution = even = cyl-2), which is right exactly when the rest was at k0-4 of the cyl-1-type revolution (all 18 logged cases) and would be wrong for a rest at k3-9 of a cyl-2-type revolution. The rule is one-sided: a cyl-2 revolution never decides anything.
- **M8 32-2 geometry for log reading**: k0 = tooth ending the gap; rear (ECU cyl 1) compression TDC ~k16, front (cyl 2) ~k20 (tune `globalTriggerAngleOffset` 540). The rear compression-slowdown ONSET is not a fixed angle: k10-11 at starter speed on the 121 CVO / Gen 1 130 / Kansas / 125 ci bikes (r3@12 1.3), k13 on the CR557 135 and the 147 (slowest k15-16, r3@12 never > 1.17 on CR557), speed- and kick-dependent on Shawn's 117 (1.06-1.12 on steady ~250 rpm cranks, 1.33-1.42 above 300 rpm or after a wasted-spark combustion kick); on every engine it collapses to 1.03-1.13 above ~500 rpm (4 of 11,539 cyl-1 revs > 1.17) and ~1.02 running, so the fixed-tooth rule gets 0.7-1.7 starter-speed cyl-1 revolutions per crank. Geometry-pinned invariant: the crank RELEASES after the compressing cylinder's TDC, so the curvature of ln(period) centred on the FRONT TDC (teeth 16-17 / 20-21 / 24-25) is positive in every cyl-1 and negative in every cyl-2 revolution below 700 rpm on all bikes; centred on the rear TDC it fails on 70% of starter-speed cyl-2 revs (early bump k15-16). The MAP intake-dip half-fall tooth (k25-26 cyl-1 rev, k22-23 cyl-2 rev) is a cam/ACR-independent witness at all speeds (99.9% of 20,600 running revs at <= 15% TPS). Crank-deceleration witnesses are cranking-speed only (T-Max p19 vs p12 is wrong on 1-13% of revs above 330 rpm when re-armed; Harley's patent switches to MAP above 2500 rpm).
- **MLG channel semantics on hd81 (lts-26lima / master 2026-10)**: `Ignition: Mode` logs the configured mode, so a whole run on wasted spark is invisible there - use `sync: We Know Engine Phase` or the `.teeth` coil bits. `sync: We have sync` stays 1 through a stop; the phase flag does not (cleared by the spin-down trigger error / `resetState`), but `sync: Phase Re Sync Counter` and `sync: phase adjustment` persist to the next start. `Instant MAP sync counter` / `Sync: MAP: prev angle` are mainline `isMapCamSync` running during cranking even in Crank Sync mode (`mapSyncThreshold` 0 in all tunes) - diagnostic only. The 720-deg `RPM` channel lags ~100 ms at the spin-up->running step, which keeps the detector window open a few extra revolutions. `outputChannels.instantMAPValue` is written only under `EFI_TUNER_STUDIO`; a firmware MAP witness must use `SensorType::MapFast`.
- **Per-cylinder fuel/spark reading on hd81 logs** (see 2026-11-04 Falconer report): `Fuel: Last inj pulse width` is written only for cylinder index 0 (rear) - judge the front from `injectionMass 2`. `Spark duration N` is MC33810 SPKDUR for coil N (collector above VPWR+5.5 V after turn-off); healthy hd81 M8s read ~0.35-0.5 ms at WOT with 15-20 % scatter. A fixed 0.26-0.29 ms value with ~3 % scatter that appears above ~85-95 kPa means no normal in-chamber arc (secondary failure or an external low-voltage path); that cylinder's wideband then reads the misfire as lambda 1.5-2.0 (the rusEFI wideband clamps at 2.0). The driver only flags < 0.150 ms, so `ignitorDiagnostic` stays OK. P0351/P0352 as `Warning: last` at key-on is an artifact: `sparkDuration` is 0 until the first spark and SensorChecker runs whenever the key is on. On lts-25kansas the per-cylinder `fuelTrims` tables have no effect - the hd81 override of the weak `getCylinderFuelTrim()` applies ve2Table/veTable. STFT learning pauses (state 6) outside `stft_minAfr`..`stft_maxAfr`; with `stftIgnoreErrorMagnitude` a cell slews at a fixed 0.1/timeConstant per second; the single power cell carries its value between WOT events at different rpm.
- **MLG decoding**: physical value = (raw + transform) * scale (TunerStudio semantics, not raw*scale + transform). Only the STFT/LTFT bank channels and `Ignition: Dwell deviation` carry a transform (`100, -1`), so TS shows STFT as +/- % deviation. TunerStudio `.mlg` files can contain record-counter steps of 0/2/3 between properly aligned type-0 records; walk the blocks instead of rejecting the file.
- **VE auto-correction from hd81 logs** (see 2026-11-13 report; proof of concept in `misc/tune_analyze`, facts measured on lts-26lima / lts-25kansas logs, the board code is private):
  - *Fuel identity* (holds to 0.04 %): `injectionMass N` [g] x 1000 = `Fuel: running` [mg] x STFT N x LTFT N, and for the front additionally x `ve2value` / `Fuel: Rear VE`. The front is fuelled from the rear base, so the rear table cancels out of steady front fuel (the front's AE mass still scales with it). veTable = rear = cyl 1 = bank 1 = wb1, ve2Table = front. `injectionMass` excludes the wall-film term. Deriving the applied trim from that mass ratio also reveals trims a log has no channel for (LTFT on SD-card logs).
  - *Trim channels are stored four ways*: TunerStudio logs of hd81 hold the multiplier shown as % around 0 (scale 100, transform -1); SD-card logs the bare multiplier (units still say %); logs written by the rusEFI console % around 100 (scale 100, transform 0); lts-25jersey `Fuel: Trim bank N` as int16 x 0.01. For float fields the STORED number (value / scale - transform) is the multiplier. `Gego` = 100 x the BANK 1 STFT multiplier (the rear's only while the rear is on bank 1). `LTFT: Bank N` is the applied trim, `LTFT: Total Bank N` a learning tally; the LTFT tables are `noMsqSave` (never in the .msq), and `LTFT loading calibration error` = 1 means learned but NOT applied even with `ltft_correctionEnabled` = yes.
  - *Clock and bad records*: TunerStudio's `Time` is PC arrival time and repeats on 11-14 % of rows; the time base is cumulative `outputRequestPeriod` (ECU microseconds between requests, clamps at 1073 s) or the u16 record timestamp (10 us units). TS logs hold torn records (bad checksum, up to 0.2 %). RPM is garbage at key-off (up to 11,971 with cut code 14), so gate on `Fuel: Cut Code`; that code does NOT flag DFCO (`dfcoActive` or `injectionMass` = 0 does).
  - *Engine phase in every record*: `Sync: TDC Engine Phase` is the position in the 720 deg cycle with tooth resolution (0 = rear firing TDC, front fires at 405), so any channel can be folded on the engine cycle at ANY log rate. Folding lambda shows reversion directly: at closed throttle (`Idle: coasting` = 1, the 15-34 kPa rows) the reading swings once per cycle, rear +/-5-7 %, front +/-3-4 % (the front also once per revolution), under power below 1 %. Its mean there is not the mixture. Folding `Instant MAP` gives the manifold waveform (idle 42 -> 100 kPa, above barometric for ~7 % of the cycle).
  - *Wideband*: lambda reads exactly 0 while invalid (first valid ~18 s after every start), 2.0 is a clamp, the pump saturates near 0.68-0.72 (pump duty >= 99 %), the value refreshes every 10 ms. `wbN WBO: State code` stays 0 while valid and is not a gate; `wbNisValid` is.
  - *TunerStudio VE Analyze on hd81*: the ini filters are inert on these throttle-by-wire bikes (TPS never reads < 1 % running; the dTPS filter watches `Fuel: TPS AE change`, which never nears its limit of 50) and there is no dead-lambda filter or load floor. Kansas-line inis correct the FRONT table with the REAR trim (bank-aware only from lts-26lima 2026-09-02). One logged 5-minute session changed 226 cells by -34..+116 %, the decel cells doubled by lambda-2.0-clamp samples.
  - *Low-RPM VE hump* (peak 1500-1750 rpm at 55-85 kPa, 36 of 39 surveyed tunes): it sits on the MAP sampling window ramp (50 deg up to 1686 rpm, 150 deg from 2571 rpm; the load axis is the MIN of the two cylinders' window means, `mapMinBufferLength` 2) and on cells that are only crossed in tip-ins, which read lean. Riding logs hold no steady data there (0.7 % of running time over 58 logs). VE is only valid for the MAP sampling settings it was logged with.
  - *Closed loop as run != tune file*: STFT time constants measured in the logs were 35 s idle / 3.0 s cruise against 5 / 0.6 s in the .msq; take closed-loop behaviour from the log. Both reference logs also contain one 321 s hole with the ECU running (cause unknown).
  - *SD-card logs are not TunerStudio logs* (see 2026-11-13 report; 131 SD logs checked): the clock is the `Time` channel (ECU uptime, 25 records/s) - `outputRequestPeriod` there belongs to a laptop polling over USB at the same moment (9 of 131 logs; using it counts seconds x1.5 to x2.7); the file is pre-allocated, so zeros or an older recording follow the last record (the older one keeps its own record counter, and its clock may be ahead of the new one's or behind it); there are no LTFT, AE-active or wideband-valid channels (lambda exactly 0 = no reading); bit channels are u8, not u32.
  - *SD-card bit channels of seven owners are garbage in logs written by firmware built before the 2026-11-13 fix (upstream bug; see that day's report)*: a bit log field is "object address + byte offset of its 32-bit bits block + bit number", the offset counted from the first byte of the generated `xxx_s` struct. `log_fields_generated.h` passed the OWNER (e.g. `engine->module<IdleController>().unmock()`) and the bit constructor in `console/binary_mlg_log/mlg_field.h` took its address, but a class with virtual functions keeps its struct behind its vtable pointer(s), 4 bytes each on the ECU. Wrong owners: IdleController (+8; 15 bits read out of the float `baseIdlePosition`: every idle bit equals the same-numbered bit of `idle: base value` in 98.5-99.96 % of SD records, 50 % in TunerStudio logs; `Idle: coasting` / `Idle: idling` are set ~50 % of the time, flip in 6-31 % of records and are both set in 25 %), FanControl1/2 (+4; 10 bits each), BoostController (+4; 11), KnockController (+4; 2), PrimeController (+4; 1), `engine->fuelComputer` (+4; `injectorHwIssue`) and `engine->lambdaMonitor` (+4; 2): 52 of 168 bit channels. Where the bits block starts the struct (fan, boost, prime, lambda monitor) the bits came out of the vtable pointer itself: constant for a firmware build, bits 0 and 1 always clear (`lambdaCurrentlyGood` reads 0 in every such SD log against 100 % in TunerStudio logs; fan flags never change within a file and show impossible combinations). Always right: `outputChannels`, `engineState`, `ignitionState`, `launchController`, `shiftTorqueReductionController`, `triggerCentral`, `dc_motors` (no vtable pointer in front of the struct), `trigger_state_primary` and the ETB entries (already handed over as the struct), and every TunerStudio channel (`live_data.cpp` converts owner to struct pointers properly). The fix: `SdCardFieldsContent.java` emits `static_cast<const xxx_s&>(owner)` for every bit line, and the bit constructor has `static_assert(std::is_standard_layout_v<TValue>)`, so an owner handed over without the cast does not compile. Consequences: tell old logs from new by the firmware version logged, not by the date of the log; a board whose extra LiveData entry names an owner that is neither the struct nor publicly derived from it now stops compiling in `log_fields_generated.h` (make the entry's `constexpr` name the struct); the simulator builds the field list with consteval / constinit like the firmware (the macros in `mlg_field.h` switch on `EFI_UNIT_TEST` only), so build it too after touching this. For closed throttle in old SD logs use `accPedalUnfiltered` < `idlePidDeactivationTpsThreshold` (on TunerStudio logs that matches the real flags on 96 % of closed-throttle records) and require the throttle plate at rest as well, see the cruise-control bullet below.
  - *Tune file variants*: the rusEFI console writes `CurrentTune.msq` with empty constants as `<constant name="x"/>` and unquoted text (a regex that expects `>...</constant>` swallows the next constant); TunerStudio set to imperial units saves `veLoadBins` in psi; `lambdaTable`'s units attribute is an expression naming both units in newer inis, so tell AFR from lambda by the values; a TunerStudio log can carry the whole tune in its info block.
  - *Rear vs front tables across the fleet* (229 distinct MAP-based hd81 tunes): rear over front VE is +3.2 % under power (quartiles 0..+6.3), +5.6 % at idle, 0.0 % on closed-throttle decel; idle relative to power is beyond +25 % in only 2 % of tunes. A 30-50 % rear-over-front gap at idle (the reference tune has one) is an outlier, not M8 physics.
  - *Estimator traps found the hard way*: interpolating lambda between records understates its noise (7 % at 100 records/s, 25 % at 15); a gate window around a far-lean record overcounts far-lean time 5-9x; one global median step as "seconds per sample" breaks when the rate changes inside a log; at 15 records/s a once-per-cycle swing is invisible near 1850 and 3700 rpm (record period = whole engine cycles); the logged VE includes `veBlendOutput N` percent (0 in all 378 logs scanned, bias non-zero on VVT bikes); closed-loop trims follow `cylinderBankSelect`, not the cylinder number.
  - *Closed throttle is the grip AND the plate* (see 2026-11-13 second-review report): on cruise control the grip is at rest while the plate is open, and the ECU's `Idle: coasting` flag follows the grip, so it is set while the engine pulls (TunerStudio log 2026-09-05_16.45.22: 24 s at a steady 92 on the speedo with the plate 3.5-4.4 points above rest and the flag set 100 %; SD ride re_261002_120903: 445 s of cruise at rest + 10..15). The plate rests at 4.5 % TPS (p10 3.5, p90 6.7 over 182 logs). Fuel cut never occurs with the plate more than 3 points above rest; the band +3..+5 is light cruise (road speed held 53-73 % of the time, against 2-6 % below +3). In a log without an idle the 2nd percentile of running TPS finds the rest position; the 10th percentile sits in the cruise.
  - *Telling one ride from another across two recordings*: TunerStudio and SD logs both carry `Uptime` (whole seconds since power-on), `mcuSerial`, `rtcUnixEpochTime` (an RTC that was never set reads about 3.4e8, i.e. 1980; set in 222 of 376 logs), `Fuel: Injection counter` (counts from power-on, not reset at engine stop), `revolutionCounterSinceStart` (reset at engine stop), `engineRunTime` and `distanceTraveled`; the MLG header time stamp of an SD log is 0. `rtcUnixEpochTime - Uptime` is the moment of power-on. Matching on the RPM pattern over the shared uptime alone gave 2 false matches among 9,545 clock-overlapping pairs (logs that start at key-on on different days).
  - *Channel names by firmware line*: master from 2026-10-22 renamed eight channels (`Fuel: TPS AE: Active`, `Fuel Wall: correction`, `WBO1: isValid` / `WBO2: isValid`, `WBO1: Pump duty` / `WBO2: Pump duty`, `VVT: vvtOutput`, `sync: Phase Re-Sync Counter`); `Fuel: TPS AE _ms or fraction` exists from master.2026.10.16 and holds ms in every log seen (console logs spell it `Fuel: TPS AE (ms or fraction)`); 2025 firmware has `Sync: Engine Phase` / `sync: Known Engine Phase`, `Fuel: Trim bank N`, only the `Idle: coasting` flag and no `injectionMass`. SD logs never have wideband pump duty.
  - *A trim channel that moves is not proof that it acts*: `cylinderBankSelect` is stored as raw + 1 (1..2 in the .msq). A master.2025.05.10 hd81 tune holds 2 and 3: the rear ran on bank 2, whose trim stayed 0 behind a dead front sensor, while `Fuel: Trim bank 1` (= `Gego` - 100, driven by the rear sensor) wound to -20 % and reached no injector: `Fuel: Last inj pulse width` = 0.638 ms + 0.244 ms/mg x `Fuel: running`, whatever that trim did. Check pulse width (or `injectionMass`) against the running fuel before crediting a trim to a cylinder; a within-cell regression of lambda on trim cannot tell (it is near zero for a working closed loop too).
  - *Single Table tunes* (`useSecondVeTable`): 4 of 510 two-table tunes, none newer than master.2025.05.10; in their logs `ve2value` reads 0 or a lookup of the unused ve2Table, so it is no witness of what fuels the front.
  - *VE blends in the logged VE*: the public firmware logs the VE after the blend tables (`airmass.cpp` sets `currentVe` after the `veBlends` loop, `status_loop.cpp` copies it to `veValue`); whether hd81's `ve2value` does is not known (private code), and none of 383 logs scanned has an acting blend.
  - *A log's embedded tune against the .msq beside it*: of 70 logs with an embedded tune, 37 equal the tune file in their folder and 5 more differ only in what nobody set: `ltft_table_bank1/2` (learned), ECU identity (`device_uid*`, `hash3`, `shortUid`, `uidSum`, `signature`, `hwRevision`, `byFirmwareVersion`, `highSpeedOffsets`), filler (`UNALLOCATED_SPACE*`, `unused*`) and the line ends of `luaScript` (LF in the log, CRLF in the .msq).
- **SD tooth logger file lifecycle**: a `.teeth` file opens at the key-on priming pulse and rotates on a 3 s idle timeout, which can fall mid-crank: two files whose teeth are 2-13 ms apart are ONE crank (the decoder only resets after > 1 s without a tooth); 4-row files hold only the priming pulse. `Sync` is stale 1 at the first row of a file after a sync loss. InstantMAP in the July 2026 Kansas logs is a 3-tooth sample-and-hold (MAP witness unusable there). Binary (non-`sdTriggerLogCsv`) `.teeth` records hold a us offset from their 250-entry buffer's start time, which is never written, so absolute timing is unrecoverable - use CSV. For Saleae Logic 2 viewing, `misc/tooth_log_converter/teeth2sal.py` writes `.sal` (format notes in its docstring and the 2026-10-27 report); `teeth2sal_gui.py` + `build_exe.sh` give a standalone GUI exe.
- **ACR vs the sync counter**: `harley_acr.cpp` counts `getSynchronizationCounter()` revolutions and `syncEnginePhase()` increments that counter for a 360 shift, so a phase decision taken in an even revolution releases the ACR one revolution early (all three bike-275 cranks that stalled after sync did so on that un-relieved compression). The plain strategy energises the valves 12-50 ms after the first tooth, after the first compression has already loaded the starter (VBatt 6.8-7.8 V, instantaneous 7-50 rpm); that un-relieved first compression is where the large pre-sync ratios come from. "Fancy ACR v2" as logged = plain strategy + 5-25 ms solenoid drop-outs at k1-3 (mechanically ineffective) + earlier release at `acrOffRpmThreshold`.
- **Re-phasing at running speed kills the engine**: the July 2026 "Crank Mode5" dev variant re-decided phase at 1400-4850 rpm from a 1-4% period asymmetry and produced wrong-parity sequential running that stalled within 0.7-6 s (Kansas "dies on decel / dies on dyno"). Any revoke must go back to wasted spark and re-acquire; never flip parity silently. Those July logs also break coil-order references: the coil label records the ECU's wrong belief (e.g. `july5/re_260704_181126`), so exclude them from any coil-referenced accuracy table.
- **RPM gauge freezes after trigger errors** (see 2026-10-27 re-run entry): `onTriggerError()` calls `lastTdcTimer.init()`, so the next engine-cycle start only restarts the timer (`checkIfSpinning` false) and keeps the old RPM. Repeated errors (real noise, or SD-logger holes in a replay) hold the 720-deg `Rpm` sensor far from the truth (945 shown at ~1655 actual). Any detector gated on `Sensor::get(SensorType::Rpm)`, such as a lock limit, should gate on the current revolution's own period instead. Offline replays must model this; otherwise their gauge halves after every hole.
- **Missed first gap during starter ramp**: with the engine decelerating/accelerating across the first gap the ratio can fall below `triggerGapOverrideFrom1` 1.85 (1.838 seen) or the equal-tooth guard 0.75 (0.72 seen), costing a full revolution of sync before any fuel or spark; a rest 1-5 teeth before the gap always needs a second revolution because four prior periods are required.
- **"gap in time" firmwareError** (`assertTimeIsLinear`): `PeriodicSlowController` is a ChibiOS virtual timer running in the system-tick ISR, so thread priorities cannot starve it - only CPU stalls (internal-flash erase when `mcuCanFlashWhileRunning()` is false), kernel-locked sections or ISR storms. Its 5 s grace (`configBurnTimer`) is reset only once at the start of `writeToFlashNowImpl()`, which must cover both settings copies plus `burnExtraFlashPages()`; a slow write can trip it with the engine off.
- **Lua script gotchas** (see 2026-10-19 report): only the `math` library is loaded (`lua.cpp` `loadLibraries`) - no base lib, so no `tostring`/`pairs`/`type`/`pcall`/`string.*`; an error inside `onTick` is printed and the next tick runs again with nothing undone, so put safety releases at the top of `onTick`. Script setting/curve/table names must be <= 15 chars: a name filling the whole char[16] slot is compared via `strEqualCaseInsensitive(const char*, ...)` and scans into the next slot, so `findSetting` silently returns the default. `getOutput()` calls `updateTunerStudioState()` on every call - avoid it every tick. `getAuxAnalog()` is not raw: it is 10 Hz biquad low-passed at 500 Hz and goes nil after a 50 ms timeout, so a voltage step reaches a +/-0.15 V window ~30-45 ms late. `limitTorqueReductionTime` still gates the Shift Torque Reduction time table but has had no upstream TS field since 5c02266e0c (restored in this branch's template).
- **Engine modules**: Engine-asynchronous control logic derives from `EngineModule` and registers in the `type_list` in `firmware/controllers/algo/engine.h`. Before creating a module or making one compile-time optional, search the codebase for `[tag:disable_engine_module]` and read those comments — they document the module lifecycle and the TS-page guard-flag rules (a module that owns a TunerStudio page must have its `EFI_*` flag declared in the board `prepend.txt`, never in `board.mk` or `efifeatures.h`).

#### Generated configuration layout

- `firmware/integration/rusefi_config.txt` defines the parameters stored in persistent configuration (both "configuration", ie which pins do what, and the "calibration" or "tune", like the VE table, timing, etc.). This is the primary input that describes the main `engine_configuration_s` struct and the top-level persistent config layout.
- `firmware/integration/config_page_*.txt` files define additional TunerStudio memory pages, each containing its own struct (e.g. `page2_s`, `page3_s`, `page4_s`). These pages hold data that lives outside the main configuration image — for example, high-speed scatter offsets (`page2_s` / TS page 2), long-term fuel trim tables (`page3_s` / TS page 3), and secondary VE tables with blend controls (`page4_s` / TS page 4). The struct and file numbers match the TunerStudio page numbers.
- A board can append extra fields to `engine_configuration_s` by providing `board_engine_configuration.txt` in its board directory (picked up by `gen_config_common.sh`); e.g. the `can3BaudRate`/`can3RxPin`/`can3TxPin` fields exist only on boards that declare them there, guarded in shared C++ by `#if (EFI_CAN_BUS_COUNT >= 3)` with the count itself raised via the board's `prepend.txt`. Note: adding/renaming these board `.txt` inputs may not trigger config regeneration on the next `make` - `touch firmware/integration/rusefi_config.txt` to force it.
- Both `rusefi_config.txt` and the `config_page_*.txt` files are processed by the Java tool at `java_tools/configuration_definition` to generate several outputs. It is critical that these match, so that each part of the system can communicate and agree about the in-memory config format.
  - C/C++ headers in `firmware/controllers/generated/` — the main config produces `engine_configuration_generated_structures.h`, while each config page produces a corresponding `page_N_generated.h`.
  - Along with `firmware/tunerstudio/tunerstudio.template.ini`, generates the ini file used by TunerStudio to communicate with the ECU. All tuner-adjustable parameters **MUST** appear in these input files to be useful.
- `firmware/integration/LiveData.yaml` defines objects processed by the same tool to be transmitted from the ECU about the current state of the world. For example sensors, output values, and intermediate calculations useful for logging.
- **Sharing string constants between .txt / .ini / Java** (`VariableRegistry`): a quoted `#define NAME "value"` in a definition/prepend `.txt` becomes a `public static final String` in the generated `VariableRegistryValues.java`, and can be referenced as `@@NAME@@` (verbatim, keeps quotes) or `@#NAME#@` (quotes stripped) in the `.txt` struct definitions and `tunerstudio.template.ini`. Use `@#NAME#@` where a bare identifier is needed — struct/bit field names and `{ }` indicator expressions (see `OUTPUT_CHANNEL_SD_*`). Put such defines in `firmware/integration/rusefi_config_shared.txt`: it is the only prepend read by *both* the main config pipeline (`gen_config_common.sh` — template .ini + `VariableRegistryValues.java`) and the LiveData pipeline (`LiveData.yaml` `prepend:` entries — `output_channels.txt` and friends). Comments (the `;text` part) stay templated in generated C headers and are expanded only for TS output, so don't expect `@@...@@` in comments to resolve in `*_generated.h`.

Code generation is integrated into the Makefile for all four delivery units: each firmware board build, unit tests (`unit_tests/`), the simulator (`simulator/`), and the Java tools. Running `make` in any of these automatically regenerates the required configuration headers and INI files — there is no reason to invoke `gen_config_board.sh`, `gen_config.sh`, or `gen_enum_to_string.sh` directly. Do not attempt to commit any generated files.

Do not `git checkout`/revert build-regenerated files (e.g. `firmware/controllers/lua/generated/value_lookup_generated.cpp`) to "clean up" the working tree after a build: some checked-in copies are stale relative to the checked-in config inputs, and the checkout stamps the file newer than its generator inputs, so the next `make` considers it fresh, skips regeneration, and the build fails on missing struct members. Leave them modified (just never commit them); if already reverted, recover with `touch firmware/integration/rusefi_config.txt` or `make clean`. For `firmware/console/binary/generated/log_fields_generated.h` a stale copy no longer compiles at all: the symptom is the static_assert "bit log field: pass the generated live data struct" in `mlg_field.h`, and the recovery is `touch firmware/integration/LiveData.yaml` or deleting `.docsenums-sentinel` in the build directory (`make clean` removes the sentinel in `firmware/` only, not in `unit_tests/` or `simulator/`).

### Compiler Flags

- C99 with GNU extensions for C code
- C++20 for firmware code
- C++17 (minimum) for unit tests and host-side tooling; portable C++17 features such as `std::filesystem`, `std::optional`, `std::string_view` and structured bindings are preferred over platform-specific APIs to keep unit tests cross-platform (Linux/macOS/Windows-MSVC/MinGW)
- No RTTI, no exceptions (`-fno-rtti -fno-exceptions`)
- LTO enabled by default
- Warnings-as-errors differ per compiler: unit tests build under both GCC (Linux/Windows CI) and clang (macOS CI, or `make CC=clang` locally), and each catches things the other silently accepts (e.g. clang's `-Wunused-but-set-variable`/`-Wdynamic-class-memaccess`; GCC 13 and clang 18 both *suppress* `-Wtype-limits`-style tautological-comparison warnings inside template bodies, so a finding reported by one CI compiler may be unreproducible locally). Before declaring a warning fix complete, build unit tests with both: `make -j12` and `make clean && make CC=clang -j12`. GCC-only flags in `firmware/rusefi_rules.mk` must stay behind its `USE_CLANG` guard; `unit_tests/unit_test_rules.mk` sets `USE_CLANG` from clang auto-detection *before* including the shared rules — keep that ordering.

### Build Conditionals

Key preprocessor flags that control compilation. These three are **mutually exclusive** — any given translation unit is compiled in exactly one of these modes:

- `EFI_PROD_CODE=1` - Production firmware build (cross-compiled for STM32, ChibiOS available, real HAL).
- `EFI_SIMULATOR=1` - Desktop simulator build (`simulator/`), ChibiOS available via the simulator port.
- `EFI_UNIT_TEST=1` - Host-side Google Test build under `unit_tests/`. No ChibiOS, no real HAL — runs as a plain native binary on Linux (GCC/Clang), macOS (Clang) and Windows (MSVC and MinGW).

#### Using `EFI_UNIT_TEST` in code

- `#if EFI_UNIT_TEST` — include a host-only path: stub out HAL/ChibiOS/board-specific calls, expose extra accessors for tests, or substitute portable C++ for embedded primitives.
- `#if !EFI_UNIT_TEST` — exclude code that cannot compile on the host (board pin macros, ChibiOS threads/HAL, MCU registers, etc.).
- For three-way splits, combine with `EFI_PROD_CODE` / `EFI_SIMULATOR` rather than negating one flag.
- The flag is set by `unit_tests/Makefile` (and the unit-test CMake/IDE projects). It is **never** set by board `compile_*.sh` scripts or the simulator build.

#### Cross-platform requirement under `EFI_UNIT_TEST`

Any code reachable from a unit-test build (`unit_tests/` itself, plus firmware sources guarded by `#if EFI_UNIT_TEST` or compiled unconditionally into the test binary) **must build on all four host toolchains**: Linux GCC/Clang, macOS Clang, Windows MSVC, Windows MinGW. Prefer portable C++17 (`std::filesystem`, `std::string`, `std::string_view`, `std::optional`, structured bindings) over POSIX-only (`realpath`, `PATH_MAX`, `dirent.h`) or Win32-only APIs. Guard any unavoidable platform-specific call with an explicit `#ifdef`.

#### Relationship to test infrastructure

`EFI_UNIT_TEST` is the *compile-time* gate; the *runtime* test scaffolding it enables lives in `unit_tests/test-framework/` — most notably `EngineTestHelper` and `setUnitTestCreateLogs(true)` (see the "Troubleshooting test output" section above).

## Source Control Hygiene

- **Stage new files immediately**: When you create a new source file (C/C++ headers/sources, Java/Kotlin sources, unit tests, scripts, build files, resources, docs, etc.), run `git add <path>` as part of the same change so it shows up in `git status` / `git diff` and is not lost on the next clean or branch switch.
- Do not stage build artifacts or generated files (see "Do not attempt to commit any generated files" above), IDE-local files, or user-specific configs.

## Coding Style

- Always use curly brackets for `if` statements, even for single-line blocks.
- Reflection is prohibited in Java unit tests — add an explicit `...ForUnitTest`/`...ForTests` seam on the production class or widen a member to package-private instead (see [Java Connectivity & UI Unit Testing](docs/java-connectivity-ui-unit-testing.md)).

## Embedded Code Practices

- **Static allocation only**: Embedded firmware uses only static memory allocation. No heap usage (`new`, `malloc`, `std::vector`, `std::string`, `std::map`, etc.) is permitted in production firmware code. Use fixed-size containers like `cyclic_buffer` from `rusefi/containers/cyclic_buffer.h` instead. Memory is limited and fragmentation must be avoided.
- **Performance matters**: This is a hard real-time application. Fuel and ignition events must fire at precise crank angles. Avoid unnecessary computation in hot paths. Use lower priority threads for expensive computation.
- **No exceptions**: C++ exceptions are disabled. Use return values or error codes for error handling. rusEFI distinguishes three kinds of errors — `warning()` (recoverable runtime), `configError()` (recoverable bad tune) and `firmwareError()` / `criticalError()` (unrecoverable). See the header comment in `firmware/controllers/core/error_handling.h` for when to use which.
- **No RTTI**: `dynamic_cast` and `typeid` are unavailable.
- **Interrupt safety**: Be mindful of code that runs in interrupt context vs. thread context. Use appropriate synchronization primitives.
- **Stack usage**: Keep stack allocations small. Large arrays should be static or global, not local variables.

## Java Version Constants

- When modifying Java code (`java_console/`, `java_tools/`), bump `UiVersion.CONSOLE_VERSION` in `java_tools/version/src/main/java/com/rusefi/UiVersion.java` to the current date in `YYYYMMDD` format as part of the same change (no-op if it already shows today's date).
- `Autoupdate.AUTOUPDATE_VERSION` in `java_console/autoupdate/src/main/java/com/rusefi/autoupdate/Autoupdate.java` is a separate, manually managed version for the updater executable. Bump it (same `YYYYMMDD` format) only when the change affects updater behavior, i.e. code that runs inside `rusefi_autoupdate.exe`.

## MCP Servers

rusEFI provides two MCP (Model Context Protocol) servers for LLM-driven tooling over stdio JSON-RPC:

- **`:mcp_ecu`** (`java_console/mcp_ecu`) — `EcuMcpServer`: connect to an ECU, upload/download Lua scripts, send commands, and capture ECU messages. Entry point: `com.rusefi.mcp.EcuMcpServer`.
- **`:mcp_can`** (`java_console/mcp_can`) — `CanSnifferMcp`: read-only CAN bus sniffing via PCAN hardware (connect, read packets, wait for packet, status). Entry point: `com.rusefi.mcp.CanSnifferMcp`.

## Serial Connectivity

All rusEFI serial connections use the USB CDC (Communications Device Class) profile. Baud rate is irrelevant and never a concern — the USB serial profile handles throughput natively regardless of any baud rate setting in host software or code.

### USB Mass Storage SCSI (known Wireshark false-positive)

When sniffing the ECU's USB link, Wireshark flags the SCSI `Mode Sense(6)` (opcode 0x1a) replies as *"Malformed Packet: SCSI: length of contained item exceeds length of containing item."* This is **not** bad wire data. The reply is a valid but *short* Caching mode page (page code 0x08, `PageLength = 0x0a`) instead of the SBC-2 mandated 0x12; Wireshark's dissector decodes the full 20-byte caching-page layout, overruns the buffer, and raises the exception. Windows accepts the reply and the device works. The response is hardcoded in the ChibiOS-Contrib USB-MSD SCSI target (`os/hal/src/hal_usb_msd.c`, a submodule usually not checked out), used by `firmware/hw_layer/mass_storage/mass_storage_device.cpp`. Treat it as cosmetic unless a host actually rejects it.

### CDC console and MSD share ONE composite USB device — SD mode switch can drop the console link

The USB serial console (CDC) and the SD-card USB mass storage are **interfaces on a single composite `USBD1` device**, not separate devices. The config descriptor is fixed at 3 interfaces — MSD IF0 + CDC-control IF1 + CDC-data IF2 (`firmware/hw_layer/ports/stm32/serial_over_usb/usbcfg.cpp`, `NUM_INTERFACES`/`DESCRIPTOR_SIZE`); MSD is always enumerated whenever `HAL_USE_USB_MSD` is built in. Switching the SD card between PC/MSD and ECU/logging does **not** re-enumerate USB — `attachMsdSdCard`/`deattachMsdSdCard` (`mass_storage_init.cpp`) only hot-swap LUN1's backing block device (real SD card ↔ null device `ND1`) on the already-running MSD controller.

Consequence (observed, `SdEcuPcCycleSandbox`): switching **PC/MSD → ECU** yanks the mounted mass-storage medium out from under the host. Windows' usbstor stack recovers by resetting/re-enumerating the whole composite device; the firmware then takes `USB_EVENT_RESET`/`SUSPEND`, whose handler calls `sduSuspendHookI(&SDU1)` (`usbcfg.cpp`), tearing down the CDC channel. The console link drops host-side (`write failed: wrote 0 but expected 11`, port closes) even though the SD switch itself succeeded firmware-side. So a console-driven SD-mode soak cannot span multiple cycles over one connection — either address it firmware-side (return SCSI "medium not present"/unit-attention for an orderly host eject instead of swapping to a dead LUN) or reconnect the host link after each switch.

**MSD thread wedge → periodic CDC disconnects (confirmed on hardware + USBPcap, 2026-07)**: if the host abandons a mass-storage command mid-data-phase (cancels its IN URB without sending a Bulk-Only Mass Storage Reset — Windows usbstor does exactly this), the MSD thread blocks forever: `lib_scsi` `data_read10` → `scsi_transport_transmit(_wait)` → `usbTransmit`/`usbTransmitWait`, which is `osalThreadSuspendS` with **no timeout** (`firmware/ChibiOS/os/hal/src/hal_usb.c`). The existing `m_botResetPending`/`transportAbandoned()` escape hatch only fires on the class-specific BOT reset request, which Windows does not send in this scenario. A wedged MSD thread never re-arms the bulk-OUT endpoint, so every subsequent CBW NAKs forever; usbstor then resets the whole composite device on a ~20 s timeout cycle, cancelling the CDC IRPs each time — the user-visible symptom is *recurring CDC console/TS disconnects*, with MSD as the hidden culprit. Diagnose with console `sdinfo`: `MSD: executing opcode 0x28 for <huge> ms` = wedged (diagnostics from `MassStorageController::printDiagnostics`). Wire-level signature (USBPcap): all-endpoint `USBD_STATUS_CANCELED` storms, a CBW submit whose IRP survives ~20 s then cancels, no CSW/STALL ever returned.

## OpenBLT Bootloader Version Marker ("BLxx")

The OpenBLT bootloader binary carries no version of its own; rusEFI stamps an ASCII marker (currently `BL08`, historically `BL07`/`BL06` etc.) into the third *reserved* DWORD of the bootloader's vector table, at flash address `0x08000024`. To bump the version, use the `/bump-blt-version` skill (`.claude/skills/bump-blt-version/SKILL.md`) - it walks through both edits and the consistency check. The version is defined in **two places that MUST be bumped together** (both are tagged with the grep marker `search:openblt_version`):

1. `firmware/bin/set_bl_bin_version.sh` - a `printf | dd` that patches the ASCII bytes into the composite `rusefi.bin` (`$(DBIN)`) at offset `0x24`. Invoked from `firmware/bundle.mk` (`.h2d-sentinel` rule) only when `USE_OPENBLT=yes`, *after* hex2dfu has merged bootloader + firmware. So the marker is a post-build patch on the deliverable, not part of the compiled bootloader.
2. `BLT_CURRENT_VERSION` in `firmware/hw_layer/ports/mpu_util.h` - the same four bytes as a little-endian u32 (`0x37304C42` = 'B','L','0','7'), compiled into the **application** firmware.

Why this detects stale bootloaders: `rusefi_update.srec` updates only the application region and never rewrites the bootloader, so the marker at `0x08000024` stays whatever the last *full* `rusefi.bin` flash wrote. The console command `show_blt_version` (`firmware/console/eficonsole.cpp`, `EFI_USE_OPENBLT` only) reads flash via `getOpenBltVersion()` and prints `CURRENT` vs `UNEXPECTED` against `BLT_CURRENT_VERSION` - `UNEXPECTED` means the ECU runs new firmware on an old (or unstamped) bootloader.

Gotchas:
- There is no single source of truth: bumping the script but not the header (or vice versa) makes every ECU report `UNEXPECTED` (or lets stale bootloaders report `CURRENT`). The script's comment acknowledges this.
- A version bump does not change bootloader behavior by itself - it is a manual declaration that the bootloader build has materially changed; bump both places in the same commit as the bootloader change (see history: `BL06` 21e3d069285, `BL07` 438cf802ac8 / PR #9815).
- Only `rusefi.bin` gets stamped. Images produced by other rules (e.g. the `$(BUILDDIR)/rusefi.srec` rule builds from a separately generated `$(DBIN_CRC)`) do not pass through the stamping step.

## Development Notes

- Supported IDE: Visual Studio Code
- Requires Unix-like OS (Linux, macOS, or Windows WSL)
- All PRs must pass CI gates (firmware builds for all boards, unit tests)
- Wiki: https://wiki.rusefi.com/
- Adding a new trigger: `docs/adding-new-trigger.md`
- TunerStudio General Notes: `.junie/ts-readme.md`

See also .junie/guidelines.md file
