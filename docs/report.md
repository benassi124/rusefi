# Work Report

## 2026-07-14 - Investigation: "Malformed Packet: packet length" in USB.pcapng

What was done:
- Analyzed USB.pcapng (USBPcap capture of the rusEFI ECU USB link, device address 7)
  using tshark to explain the "malformed packet" warnings.

Findings:
- Protocol hierarchy: 84926 frames, mostly USB mass storage (usbms/scsi) plus 2 CDC
  (usbcom) control frames. 23 SCSI frames + 1 URB frame flagged _ws.malformed.
- The 23 usbms malformed frames are ALL the same case: the device reply to
  SCSI Mode Sense(6) (opcode 0x1a). Wireshark message: "SCSI: length of contained
  item exceeds length of containing item".
- Root cause is a Wireshark dissector strictness issue, NOT bad wire data. The 16-byte
  reply is self-consistent:
      0f 00 00 00  08 0a 00 00 00 00 00 00 00 00 00 00
  Mode Data Length=15 (=total-1), Caching mode page (0x08) with PageLength=0x0a=10.
  SBC-2 mandates the Caching page be 0x12=18 long (20-byte page); rusEFI emits a valid
  but non-standard SHORT caching page. Wireshark decodes the full 20-byte layout, reads
  past the 16-byte buffer, and raises the exception. Windows accepts it -> device works.
- Response is hardcoded in ChibiOS-Contrib USB-MSD SCSI target (os/hal/src/hal_usb_msd.c,
  submodule not checked out locally), driven by
  firmware/hw_layer/mass_storage/mass_storage_device.cpp.
- Frames 27759-27772 "USBPcap did not recognize URB Function code" are a USBPcap capture-
  driver limitation, unrelated to rusEFI traffic.

Decisions:
- Classified as cosmetic; no code change made. Not a functional defect.

Validation:
- tshark -z io,phs, per-frame -V dissection, and raw -x hex confirmed the byte layout
  and that all 23 malformed frames share the Mode Sense(6) cause.

Open follow-ups:
- Optional cleanup if the warning ever matters: set the Caching mode page length to 0x12
  and pad the page to the full 20 bytes, or drop the caching page from the Mode Sense
  reply. Lives upstream in ChibiOS-Contrib hal_usb_msd.c.

## 2026-07-14 - SD ECU<->PC switch soak sandbox + USB CDC link-drop investigation

What was done:
- Created a headless soak sandbox SdEcuPcCycleSandbox in the :ui test subproject
  (java_console/ui/src/test/java/com/rusefi/SdEcuPcCycleSandbox.java), modeled on the
  purple-gateway SdPcToEcuSwitchSandbox. It cycles the SD card ECU/logging <-> PC/MSD 10
  times, 20s dwell per mode, confirming each switch via the sd_present / sd_logging_internal
  / sd_msd output channels, and reports a pass/fail tally. Added Gradle task :ui:runSdCycle.
- Initialized two uninitialized git submodules required by the Java build:
  java_console/peak-can-basic (missing peak.can.basic.* -> :ecu_io compile fail) and
  java_console/luaformatter (missing neoe.formatter.lua -> :ui compile fail).

Result of the run (COM149, purple-gateway fw, USB-powered only / no +12V):
- Cycle 1 fully succeeded BOTH directions. PC/MSD->ECU no longer hits FR_DISK_ERR: firmware
  logged "SD: switched from PC/MSD to ECU/logging" and opened log file re_10.mlg; status bits
  confirmed sd_logging_internal=1.
- ~1.5s after the ECU switch the host CDC serial link dropped:
  "output channels: executeCommand failed: java.io.IOException: write failed: wrote 0 but
  expected 11", COM149 closed. Never recovered, so cycle 2's first command got no response and
  the soak aborted at 1/20. Sandbox behaved correctly - it detected and reported the drop.

Root cause (investigated, code-evidenced):
- CDC console and USB mass storage are interfaces on ONE composite USB device (USBD1). The
  config descriptor is fixed at 3 interfaces - MSD IF0 + CDC-control IF1 + CDC-data IF2, 98
  bytes (usbcfg.cpp DESCRIPTOR_SIZE/NUM_INTERFACES). MSD is always present in the enumerated
  descriptor whenever HAL_USE_USB_MSD is built in.
- The SD mode switch does NOT re-enumerate or reconfigure USB. attachMsdSdCard /
  deattachMsdSdCard (mass_storage_init.cpp) merely hot-swap LUN1's backing block device
  between the real SD card and the null device ND1 on the already-running MSD controller.
- Causal chain: PC/MSD->ECU calls deattachMsdSdCard() which swaps LUN1 (SD card -> ND1) while
  Windows still has that mass-storage volume mounted -> the medium vanishes under the mounted
  volume -> the Windows usbstor stack resets/re-enumerates the whole composite device to
  recover -> firmware gets USB_EVENT_RESET/SUSPEND, whose handler calls sduSuspendHookI(&SDU1)
  (usbcfg.cpp:446), tearing down the CDC channel -> host CDC write returns 0, COM149 drops.
- It is host-side (write wrote 0 = port handle invalidated), not a firmware stall: the switch
  completed cleanly, logging started, and the device kept emitting messages up to the drop.

Remediation directions (not implemented - investigation only):
- Don't swap the MSD LUN to a dead null device under a mounted volume. Instead present a stable
  medium or return SCSI "not ready / medium not present" (unit attention) so Windows performs an
  orderly media-eject rather than treating it as a device fault and resetting the port.
- Or signal proper SCSI medium-removal / unit-attention before switching so the host dismounts
  cleanly.
- Host-side, for a true 10x soak: reconnect LinkManager after each switch (treat the CDC drop
  as expected re-enumeration). The current sandbox intentionally reports it instead.
- The existing USB.pcapng capture can confirm the host-issued bus reset around a mode switch.

Validation:
- ./gradlew :ui:compileTestJava BUILD SUCCESSFUL after submodule init.
- ./gradlew :ui:runSdCycle exercised against real hardware; full log captured.

Open follow-ups:
- Decide remediation approach (firmware SCSI media-eject vs host-side reconnect).
- Consider gating: the soak cannot complete 10 cycles over one connection until the CDC drop is
  addressed.

## 2026-07-14 - SD indicator/output-channel name reuse between SdEcuPcCycleSandbox and .ini

What was done:
- Removed the duplicated magic strings sd_present / sd_logging_internal / sd_msd that existed
  independently in output_channels.txt (bit field names), tunerstudio.template.ini (6 indicator
  expressions) and SdEcuPcCycleSandbox.java (SensorCentral lookups). They now flow from a single
  source of truth via the existing code generation.

Change inventory:
| File                                                        | Change                                                          |
|-------------------------------------------------------------|-----------------------------------------------------------------|
| firmware/integration/rusefi_config_shared.txt               | new OUTPUT_CHANNEL_SD_PRESENT / _SD_LOGGING_INTERNAL / _SD_MSD quoted defines |
| firmware/console/binary/output_channels.txt                 | the 3 SD bit fields renamed to @#OUTPUT_CHANNEL_SD_...#@ references |
| firmware/tunerstudio/tunerstudio.template.ini               | 6 indicator lines reference @#OUTPUT_CHANNEL_SD_...#@           |
| java_tools/.../ReaderStateImpl.java (config_definition_base)| handleBitLine now applies variable substitution to the bit name (comment stays templated, matching plain-field parsing) |
| java_tools/.../ConfigFieldParserTest.java                   | new testBitNameViaVariableReference                             |
| java_console/.../SdEcuPcCycleSandbox.java                   | uses VariableRegistryValues.OUTPUT_CHANNEL_SD_* constants       |
| java_tools/version/.../UiVersion.java                       | CONSOLE_VERSION -> 20260714                                     |

Key decisions and why:
- Constants live in rusefi_config_shared.txt because it is prepended by BOTH pipelines that need
  them: gen_config_common.sh (template .ini + VariableRegistryValues.java) and the LiveData.yaml
  output_channels entry (LiveDataProcessor parsing output_channels.txt).
- Used the existing @#NAME#@ quote-stripping substitution (same as TS_HELLO_COMMAND usages) so the
  quoted define yields a bare identifier in struct field names and { } indicator expressions while
  generating a proper Java String constant.
- handleBitLine substitution was narrowed to the name part only: applying it to the whole line
  expanded @@...@@ comment templates at parse time, which changed engine_state_generated.h
  (clutchDownState comment). The narrowed version keeps every generated artifact byte-identical.
- Did not resurrect the deleted generated TsOutputs.java (removed in #6711); defines + existing
  VariableRegistryValues generation is the sanctioned mechanism.

Validation:
- ./gradlew :config_definition:test :config_definition_base:test green including the new test.
- gen_live_documentation.sh + gen_config_board.sh f407-discovery: all generated outputs
  (output_channels_generated.h, live_data_fragments.ini, data_logs.ini, board .ini indicator
  lines) byte-identical to committed state; only VariableRegistryValues.java gains the 3 new
  String constants. Board-generated .h/.ini signature/date churn reverted (CI regenerates).
- ./gradlew :ui:compileTestJava BUILD SUCCESSFUL with the sandbox on the generated constants.

Open follow-ups:
- Other magic output-channel names shared between java_console and .ini (e.g. sd_error,
  sd_formating, sd_active_wr/rd) could adopt the same pattern when java code starts using them.

---

## 2026-07-14 - N52 preset: bake in TPS/PPS calibration from reference tune

What: Ported TPS + PPS calibration out of the "super N52" TunerStudio tune (CurrentTune.msq)
into the `bmwN52()` engine preset in `firmware/config/engines/bmw.cpp`, so a fresh N52 selection
ships with the real throttle-body/pedal calibration instead of raw defaults.

| Field(s)                                                   | Source (msq, volts) | Stored as |
|------------------------------------------------------------|---------------------|-----------|
| tpsMin / tpsMax                                            | 4.545 / 0.58        | 10-bit ADC via convertVoltageTo10bitADC |
| tps1SecondaryMin / tps1SecondaryMax                       | 0.75 / 4.72         | 10-bit ADC via convertVoltageTo10bitADC |
| throttlePedalUpVoltage / throttlePedalWOTVoltage          | 0.625 / 2.230       | float volts (verbatim) |
| throttlePedalSecondaryUpVoltage / ...WOTVoltage           | 0.947 / 4.197       | float volts (verbatim) |

Key decisions:
- Used shared helpers setTPS1Calibration()/setPPSCalibration() (defaults.h), matching subaru.cpp.
- TPS stored as 10-bit ADC counts (not volts): wrapped msq volts in convertVoltageTo10bitADC
  (= volts*200). PPS stored as float volts, copied through directly. This units split is the main
  porting hazard and is now documented.
- Skipped tps2* fields: msq had them at defaults (0/5, 5/0); N52 runs a single dual-sensor throttle.
- Added #include "defaults.h"; convertVoltageTo10bitADC comes transitively via pch.h.

Docs: new docs/AI/engine_presets.md documents the canned-tune/preset process end to end
(enum -> engine_type_impl.cpp dispatch -> config/engines setup fn), the TPS-vs-PPS units gotcha,
and a step-by-step msq->preset porting recipe.

Validation: static review only - mirrors the established subaru.cpp calibration pattern; all
referenced helpers are declared in the included headers. No generated files touched (presets are
plain code, no gen_config step).

Open follow-ups:
- Confirm on hardware that a defaults-reset N52 reads plausible TPS
---

## 2026-07-14 - N52 preset: bake in TPS/PPS calibration from reference tune

What: Ported TPS + PPS calibration out of the "super N52" TunerStudio tune (CurrentTune.msq)
into the bmwN52() engine preset in firmware/config/engines/bmw.cpp, so a fresh N52 selection
ships with the real throttle-body/pedal calibration instead of raw defaults.

| Field(s)                                           | Source (msq, volts) | Stored as |
|----------------------------------------------------|---------------------|-----------|
| tpsMin / tpsMax                                     | 4.545 / 0.58        | 10-bit ADC via convertVoltageTo10bitADC |
| tps1SecondaryMin / tps1SecondaryMax                | 0.75 / 4.72         | 10-bit ADC via convertVoltageTo10bitADC |
| throttlePedalUpVoltage / throttlePedalWOTVoltage   | 0.625 / 2.230       | float volts (verbatim) |
| throttlePedalSecondaryUpVoltage / ...WOTVoltage    | 0.947 / 4.197       | float volts (verbatim) |

Key decisions:
- Used shared helpers setTPS1Calibration()/setPPSCalibration() (defaults.h), matching subaru.cpp.
- TPS stored as 10-bit ADC counts (not volts): wrapped msq volts in convertVoltageTo10bitADC
  (-> volts*200). PPS stored as float volts, copied through directly. This units split is the
  main porting hazard and is now documented.
- Skipped tps2* fields: msq had them at defaults (0/5, 5/0); N52 runs a single dual-sensor throttle.
- Added #include "defaults.h"; convertVoltageTo10bitADC comes transitively via pch.h.

Docs: new docs/AI/engine_presets.md documents the canned-tune/preset process end to end
(enum -> engine_type_impl.cpp dispatch -> config/engines setup fn), the TPS-vs-PPS units gotcha,
and a step-by-step msq->preset porting recipe.

Validation: static review only - mirrors the established subaru.cpp calibration pattern; all
referenced helpers are declared in the included headers. No generated files touched (presets are
plain code, no gen_config step).

Open follow-ups:
- Confirm on hardware that a defaults-reset N52 reads plausible TPS%/pedal% before user tuning.
---

## 2026-07-15 - SD card logging: overview doc + code comments (f_expand logic)

What: Documented the SD card logging subsystem and annotated its three core source files.

| File | Change |
|-------------------------------------------------------|--------------------------------------------|
| docs/AI/sd_card_logging.md (new)                       | End-to-end overview: SD thread mode state machine (IDLE/ECU/PC/UNMOUNT/FORMAT, all transitions via IDLE), .mlg vs .teeth loggers, FileBufferedWriter path, f_expand pre-allocation, file naming, status channels, console commands |
| firmware/hw_layer/mmc_card.cpp                         | Expanded LOGGER_MAX_FILE_SIZE, f_expand and f_truncate comments; doc pointer in file header |
| firmware/console/binary_mlg_log/binary_mlg_logging.cpp | File-header overview (MLG v2 layout, who owns file lifecycle); comments on writeFileHeader/writeSdBlock/writeSdLogLine/resetFileLogging |
| firmware/console/binary/tooth_logger.cpp               | Comment on freeBuffers/filledBuffers multi-buffering (BigBuffer, interrupt producers -> TS/SD consumers); ToothLoggerWriter() contract incl. 3s idle timeout -> new file |
| CLAUDE.md                                              | Added sd_card_logging.md to Deep Dive AI Guidance list |

Key facts captured (the f_expand logic in particular):
- sdLoggerCreateFile() pre-allocates each log file to 32Mb with f_expand(fd, size, opt=1)
  (allocate-now, contiguous; FF_USE_EXPAND=1 in firmware/ext/FatFS/ffconf.h). All FAT
  updates happen up-front, so writes inside the pre-allocated area never touch FAT
  structures -> sudden power loss loses buffered data but not the filesystem.
- f_expand failure (fragmented card) is deliberately non-fatal: FatFS falls back to
  cluster-by-cluster growth, logging works without the corruption protection.
- sdLoggerCloseFile() f_truncate()s back to actual size; a power-lossed file stays 32Mb
  with trailing garbage.
- Both loggers share sdLoggerCreateFile() (so .teeth files are pre-allocated too) but
  only sdLoggerMlg() enforces the 32Mb rollover cap.

Validation: comment/doc-only changes, no code touched; facts verified against source
(mmc_card.cpp, file_writer.h, ffconf.h FF_USE_EXPAND=1, tooth_logger.cpp, sd_log_trigger.h).

Open follow-ups: none.

## 2026-07-15 - Lua scripting API: categorized hook inventory doc

What: Reviewed every custom Lua method registered around lua_hooks.cpp and documented
them in a new docs/AI/lua_scripting.md, grouped into 11 categories.

| File | Change |
|-------------------------------|--------------------------------------------------------|
| docs/AI/lua_scripting.md (new) | Full inventory of Lua hooks by category: input reads, virtual sensors, virtual switches, closed-loop trims, cut/disable controls, PWM/DAC outputs, CAN, config/calibration access, state queries, luaaa helper classes, framework/test hooks; plus registration-site map, indexing conventions, build-flag gating, and an "adding a new hook" recipe |
| CLAUDE.md | Added lua_scripting.md to the Deep Dive AI Guidance list |

Key decisions / findings:
- Registration is spread over four files: lua_hooks.cpp (bulk + luaaa classes),
  lua_hooks_util.cpp (print/interpolate/find*/mcu_standby), lua.cpp (setTickRate,
  onTick dispatch), lua_can_rx.cpp (onCanRx dispatch, global_can_data workaround).
  lua_hooks_ext.cpp is an empty extension point; boardConfigureLuaHooks() is a weak
  board hook with no in-tree overrides.
- Documented the mixed indexing convention explicitly: 1-based (HUMAN_OFFSET) for
  TS-facing entities (CAN bus, curves, tables, TS buttons, gauges), 0-based for
  sensor indices, PWM channels, aux digital inputs, vin().
- Documented flash-saving exclusions (#if !defined(STM32F4) group) and the
  DISABLE_LUA_* / WITH_LUA_* opt-out macros.
- setTickRate code clamps 1..2000 Hz while its comment says 1..200 - doc records
  the code behavior (comment discrepancy left in source, not a functional issue).

Validation: doc-only change; every listed hook, guard macro and constant
(LUA_PWM_COUNT=8, LUA_GAUGE_COUNT=8, LUA_DIGITAL_INPUT_COUNT=8, LUA_BUTTON_COUNT=10,
CMD_BURNCONFIG="burnconfig") verified against source via grep/read of the four
registration files, lua_pid.h and rusefi_config.txt.

Open follow-ups:
- lua.cpp setTickRate comment ("Limit to 1..200 hz") disagrees with clampF(1, x, 2000).
- lua_hooks.cpp has a commented-out hasCriticalReportFile hook referencing issue #7291.

## 2026-07-17 - loss-of-cdc.pcapng analysis: one-shot composite reset from pre-capture MSD wedge

What: Analyzed loss-of-cdc.pcapng (repo root, USBPcap, 24.6 s, captured 2026-07-17
12:25 - i.e. the day AFTER the #9860 fix series landed) against the recent
mass_storage changes. Goal: confirm/refute whether the CDC drop mechanism from
issue #9860 is still present.

Devices in capture: address 21 = the ECU (VID 0483:5740, composite MSD+CDC),
address 22 = PEAK PCAN-USB adapter (19.9k of the 22k packets - unrelated noise).

Timeline (t = seconds from capture start):
- t=0..10.8: ZERO MSD traffic from the ECU. A healthy medium-less device gets
  ~1 Hz Test Unit Ready polls (visible later in this same capture), so at capture
  start usbstor already had one command in flight that never completed - the MSD
  side was already wedged/stuck before the capture began.
- t=7.79: host opens the COM port (GET/SET LINE CODING burst); CDC request/reply
  traffic (TS-style 7/11-byte commands, 1024-byte replies) runs cleanly for 3 s.
- t=10.847: usbstor ~20 s give-up timer fires -> all-endpoint cancel storm on the
  ECU: 10 URBs with USBD_STATUS_CANCELED (0xc0010000) - MSD bulk-IN 0x81 (the
  stuck data/CSW read, pending since before capture start), CDC data 0x82/0x02,
  CDC interrupt 0x83, plus control. This is the loss-of-CDC moment.
- t=10.883: host immediately retries line coding - those control URBs are
  canceled too (device still resetting).
- t=11.03..11.05: MSD recovers: Test Unit Ready on LUN0 and LUN1 -> Check
  Condition -> Request Sense (Good) -> Mode Sense(6) (the known-cosmetic
  "malformed" short caching page). Both LUNs report medium-not-present.
- t=11.28: CDC port re-opens at USB level (line coding OK) but NO data traffic
  follows - the app-level session was dead, host serial layer sat in its ~10 s
  timeout.
- t=12..24.5: clean steady state: 1 Hz TUR polls per LUN, no stalls, no babble,
  no further cancels or resets.
- t=20.79: app fully reconnects (line coding + control line state), TS-style
  traffic resumes. Total user-visible CDC outage: ~10 s (10.85 -> 20.79).

Reading vs the 2026-07-16 fix series (298162eb075..68e7d77c042, all in
firmware/hw_layer/mass_storage/):
- 298162eb0/8a515546c (MSD diag #9838): sdinfo diagnostics incl. per-opcode
  in-flight timer.
- e1feee380 (isCommandAbandoned #9861): 10 s data-phase timeouts on all SCSI
  transfers + CSW via msdUsb*Timeout helpers -> wedged thread self-recovers,
  re-arms bulk-OUT.
- 12b613c59 (#9864): LUN detach now synchronizes with in-flight command
  (m_lunMutex held around scsiExecCmd+CSW) -> kills the SPI double-waiter
  deadlock from the SD mode switch.
- 04331c28f (#9866) + 68e7d77c0 (uaefi): medium-less data-IN commands answered
  with ZLP instead of STALL -> no EP0 clear-halt round-trip near CDC traffic.
The capture is consistent with the fixes WORKING as designed for the recurring
part: exactly ONE reset (the tail of a wedge that began ~9 s before capture,
matching usbstor's ~20 s timer), then 13.5 s of clean behavior with no repeat
reset - the old signature was a reset every ~20 s.

Remaining gap (why one reset still happens): the firmware 10 s data-phase
timeout releases the MSD *thread*, but leaves the *host's* pending IN URB
hanging - firmware just returns to CBW wait and never completes/STALLs the
IN transfer the host is still waiting on. usbstor therefore still escalates to
a full composite reset once, taking CDC down with it. A full fix would complete
the host's data phase on timeout (e.g. STALL the IN endpoint so the host gets
an immediate error -> clear-halt -> CSW path) instead of leaving the URB
pending. Caveat: cannot verify from the capture which firmware build was
flashed or which opcode wedged (the CBW predates the capture); console sdinfo
counters (data-phase timeouts / no-data ZLPs) on the connected unit would
distinguish "fixed firmware, host-side URB gap" from "stale firmware".

Validation: tshark 3.6.2 field-level analysis (usb.usbd_status, endpoints,
SCSI dissection); code cross-checked at HEAD (mass_storage_device.cpp timeout/
ZLP/mutex mechanisms present).

Open follow-ups:
- On data-phase timeout, also complete the host-visible transfer (STALL data-IN
  or arm+flush) so usbstor never needs its 20 s reset - would remove the single
  remaining CDC drop.
- Confirm via sdinfo on hardware whether the flashed build has the 07-16 fixes
  and whether data-phase timeout counters tick.

## 2026-07-17 - MSD data-phase timeout: close the command host-side (stall + phase-error CSW)

What: Implemented the follow-up from the loss-of-cdc.pcapng analysis (previous
entry). Before this change, a data-phase timeout only freed the MSD *thread*
(e1feee380 #9861); the *host's* pending URB was left hanging and the CSW was
skipped, so usbstor still escalated to one full composite-device reset per
wedge - taking the CDC console down for ~10 s each time.

| File | Change |
|----------------------------------------------------|----------------------------------------|
| firmware/hw_layer/mass_storage/mass_storage_device.cpp | ThreadTask: split the abandoned-command check. BOT reset still skips the CSW (host is not expecting one). Data-phase timeout now STALLs the data endpoint in the CBW's direction (usbStallTransmitI/usbStallReceiveI) and then sends a CSW with CSW_STATUS_PHASE_ERROR and honest residue. sendCsw() now returns whether the host read the CSW; sdinfo prints "N data-phase timeouts (M closed by CSW)" |
| firmware/hw_layer/mass_storage/mass_storage_device.h | sendCsw() -> bool; new m_timeoutCswDeliveredCount counter |

Key decisions and why:
- STALL is the BOT-sanctioned "cannot complete this data phase" signal: a host
  still waiting on its data URB completes it with an error immediately (well
  before usbstor's ~20 s give-up), does a clear-halt on this one endpoint, and
  collects the CSW - recovery stays class-level on the MSD interface, the CDC
  endpoints never notice. A host that already canceled its URBs ignores the
  stall and resets anyway - no worse than before.
- Arming the CSW while the endpoint is still stalled is the exact sequence the
  pre-ZLP medium-less path used (04331c28f), already validated on Windows
  hardware (STALL -> clear-halt -> CSW observed on the wire).
- CSW_STATUS_PHASE_ERROR rather than FAILED: after a broken data phase the
  transport has genuinely lost sync; phase error makes the host run Bulk-Only
  Reset Recovery (class request + clear both halts), fully resynchronizing
  data toggles without any port-level reset. The existing onBulkOnlyResetIsr
  path handles that request.
- Safe to stall: all three msdUsb*Timeout helpers clear the endpoint's
  active flag on timeout, so usbStall*I (which refuses while a transfer is
  active) always takes effect by the time ThreadTask runs the recovery.
- The no-data-ZLP timeout path intentionally keeps its plain 'continue': a
  host that will not even take a zero-length packet is gone from the data
  phase entirely; its next action is a new CBW (accepted normally) or a reset.

Validation: uaefi firmware build (see below). No unit-test coverage exists for
this path (EFI_PROD_CODE + HAL_USE_USB_MSD only). Hardware validation plan:
reproduce the wedge (host abandons a command mid-data-phase), then check
1. sdinfo shows "closed by CSW" ticking together with data-phase timeouts,
2. a capture shows STALL -> clear-halt -> CSW(phase error) -> BOT reset
   instead of the all-endpoint cancel storm,
3. the CDC console stays connected across the event.

Open follow-ups:
- Wedges *below* the USB layer (e.g. blkRead stuck on a dying SD card) are
  still uncovered: no timeout wraps lib_scsi's block-device calls, so such a
  wedge never reaches the new recovery path (lib_scsi is in ChibiOS-Contrib).
- The loss-of-cdc.pcapng pre-capture wedge could not be attributed (stale
  firmware vs blkRead wedge); confirm the flashed build via sdinfo counters.

## 2026-08-01 - Decouple VE Analyze from the STFT display scale

What: Restored zero-based STFT presentation without changing the 100-based
correction contract required by TunerStudio VE Analyze. PR #9657 changed the
STFT translation from -1.0 to -100; under TunerStudio's `(raw + translate) *
scale` conversion, a neutral raw multiplier of 1.0 became -9900 percent. The
derived `100 + stftCorrection1` channel then supplied -9800 instead of 100 to
VE Analyze, causing it to remove fuel.

| File | Change |
|----------------------------------------------------|----------------------------------------|
| firmware/controllers/algo/engine_state.txt | Restore STFT display metadata to scale 100, translation -1.0, so raw 0.9/1.0/1.1 displays as -10/0/+10 percent |
| firmware/tunerstudio/tunerstudio.template.ini | Feed `egoCorrectionForVeAnalyze` directly from `Gego`, the existing 100-neutral STFT output channel |
| java_tools/configuration_definition/src/test/java/com/rusefi/test/VeAnalyzeCorrectionTest.java | Regression coverage for zero-neutral display and independence of the VE Analyze channel |
| java_tools/version/src/main/java/com/rusefi/UiVersion.java | Bump console version to 20260801 as required for Java changes |

Key decisions and why:
- Reused `Gego` instead of adding another live-data field. `status_loop.cpp`
  already publishes it as `100 * stftCorrection[0]`, so this avoids output
  layout churn and keeps the machine-facing 100-neutral contract explicit.
- Kept the user-facing `stftCorrection` channels zero-neutral and independent
  from AutoTune. Gauge scale or translation changes can no longer alter the
  correction consumed by VE Analyze.
- No persistent calibration field or generated file is part of the change, so
  existing tunes require no migration.
- LTFT behavior is intentionally unchanged in this unit of work. Stored LTFT
  correction still affects delivered fuel without being represented in the VE
  Analyze correction channel; that requires a separate policy change and test.

Validation:
- Regression test first failed on the old code: raw 0.9 displayed as -9910
  instead of -10, and VE Analyze still referenced the visual STFT channel.
- The same test passes after the fix.
- `gradlew.bat :config_definition:test` passes.
- Clean uaefi `make -B -j12 ini` generation passes. The generated INI contains
  `stftCorrection1/2` with `100.0, -1.0`, keeps `Gego` at scale 0.01, and emits
  `egoCorrectionForVeAnalyze = { Gego }`; both VE Analyze and WUE Analyze use
  that alias.

Open follow-ups:
- Define and test the LTFT policy during AutoTune (disable application, require
  applying/resetting learned trims, or introduce an explicit tuning session).
- Decide how a future bank-2-aware VE Analyze correction should select/combine
  STFT banks; this change preserves the existing bank-1 behavior.

## 2026-10-09 - Investigation: intermittent crank-decel phase sync on an M8 V-twin (hd81, 32-2 crank-only)

What: Analysed why a Milwaukee-Eight on hd81 firmware (lts-26lima 2026.09.28)
sometimes reaches `sync: We Know Engine Phase = 1` during startup and
sometimes not. Inputs: 11 SD-card `.teeth` CSV crank attempts, one 65 s
TunerStudio MLG with 4 attempts, and the tune. The board phase detector
(vvtMode 29 / VVT_CUSTOM_1, `crankSync*` fields) is private, so its rule was
reverse-engineered from the logs. Investigation only - no code changed.

Findings (verified by independent workflow agents + adversarial critic):

| Item | Result |
|------|--------|
| Wheel | 32-2 (30 teeth/rev), not 36-2 |
| Geometry | cyl-1 TDC at tooth ~16, cyl-2 TDC at tooth ~20 of alternating revs (both revs contain a compression) |
| Inferred rule | at decoder index 24 (tooth 12) if p[k]/p[k-3] > ~1.17 -> syncEnginePhase(2,1); ratio frozen once RPM channel >= 1000 |
| Wrong-phase revs | 0 of 668 sequential revs; failure mode is "never decides" -> wasted spark |
| Fires | only when cyl-1 compression is entered coasting at ~350-500 rpm (13/13); starter-driven 258-274 rpm gives 1.055-1.122 (0/6); >=518 rpm gives 1.08-1.17 (0/5) |
| Never phased | B re-crank, C, MLG start 4 (tooth-12 ratio 1.1678 vs 1.17) |
| Latent bug | detector also evaluates BEFORE crank sync (index 24 = 12th tooth since decoder reset); first sync then sets synchronizationCounter=0 (trigger_decoder.cpp onShaftSynchronization) while m_hasSynchronizedPhase survives -> phase = "first synced rev is even", right only by engine rest position (MLG 1/2, SD E) |

Key decisions and why:
- Ground truth per revolution from compression slowdown location, cross-checked
  with MAP-minimum location (659/660 agree), combustion speed-up and
  injector/TDC-mark parity.
- Coil pattern in revs 0-1 does not show phase: getCurrentIgnitionMode forces
  wasted spark while SPINNING_UP, which ends at the cycle RPM sample at counter
  2 (counter 4 if a phase shift dropped the sample). A `.teeth` row with no
  bit change at a spark tooth is a spark without dwell.

Recommendations given to the user:
- Firmware: do not let the detector decide before crank sync (or clear the flag
  on first sync); replace the absolute tooth-12 threshold with a relative
  consecutive-revolution comparison (sum p[14..16] vs p[19..21]), commit on
  agreement, keep checking at low rpm and drop to wasted spark on contradiction
  instead of flipping parity.
- Tune-only stopgap: crankSyncThreshold 1.17 -> ~1.09 (P=12, n=3) decided 12/12
  in-sample with margin only +0.024..0.039 / -0.031; avoid n=5 (toothDurations[5]
  never updated with gapTrackingLength=4) and avoid moving P to 14+ with the
  current firmware (pre-sync mis-phase risk).

Validation: offline log analysis only (Python in session scratchpad). No unit
test, bench or road validation performed.

Open follow-ups:
- Confirm against the hd81 detector source: one-shot vs continuous evaluation,
  meaning of crankSyncFreq, toothCount semantics for n != 3, which hook runs pre-sync.
- Cold-start / low-battery tooth logs (both sessions were warm: CLT 34-51 C).
- Collapsed/missing dwell on the first sparks after first combustion (A, F, H, I, K).

## 2026-10-17 - Investigation: "intermittent sync" on a second M8 (bike 275, hd81, 32-2 crank-only)

What: Same analysis as the 2026-10-09 entry on a second Milwaukee-Eight 121
running the same hd81 build (lts-26lima 2026.09.28): 259 SD `.teeth` CSV files
(Oct 11-17, ~2.15 M teeth, 36 crank events, ET 17-85 C), two TunerStudio MLGs,
the tune and one saved firmware-error report. Investigation only - no code
changed. Verified by 6 workflow agents + adversarial critic.

| Item | Result |
|------|--------|
| Wrong-phase running | 0 of 58,617 sequential revs (all sessions) and 0 of 2,865 in crank windows; labels from revolution alternation + crank-decel + InstantMAP half-fall tooth agree in 11,186/11,186 chains |
| Phase decided | 35/36 crank events; 9 pre-sync (all correct by rest position only), rest synced rev0-rev2 |
| Never phased | #33 only: cyl-1 tooth-12 ratio 1.151 vs 1.17 (pre-sync check landed on TDC k16, 1.130); ran 20 s on wasted spark, rear knock window starved |
| Why it phases more often than the 2026-10-09 bike | early compression bump ~3 teeth before TDC at starter speed (r12 median 1.30 vs 1.065) |
| Rider-visible failures | 5/36 failed cranks, all Oct 13 (#13 #14 #16 #17 #19): one combustion, starter already released (VBatt ~11.8 V), next full compression stalls; 3 proven reverse-rotation kickbacks driven by a spark at the stall (over-dwell auto-fire or reverse edge read as a forward tooth); 4 early-pressure cyl-1 compressions follow spin-up-forced wasted sparks at cyl-1 overlap TDC (intake backfire, MAP saturates ~117.6 kPa) |
| Crank sync | 11 decoder errors in 2.15 M teeth: 7 at shutdown, 4 inside failed cranks, 0 while running |
| Firmware error | "gap in time ... gap=878mS" 229 s after shutdown; inferred internal-flash erase stall (STM32F7, 1500 KB layout, mcuCanFlashWhileRunning false) outside the single 5 s configBurnTimer window of writeToFlashNowImpl; unrelated to the cranks; LTFT excluded (record not in internal flash, STFT never active) |

Key decisions and why:
- Thresholds are bike-specific: safe crankSyncThreshold window at P12/n3 is
  (1.126, 1.151) here vs < ~1.12 on the 2026-10-09 bike - disjoint. 1.09 (the
  earlier stopgap) locks event #10 360 deg out on this bike. Recommended keeping
  1.17 until the private detector is shown to re-evaluate rather than latch.
- Pair-differential detector re-validated on both bikes with window 13-15 vs
  19-21 (W1): 0 wrong pairs in 26,083 pairs < 1300 rpm, min margin < 600 rpm
  0.239 across both bikes; the earlier 14-16 window flips single-rev sign on
  starter-speed double-bump cyl-2 revs (pair X still correct).

Validation: offline log analysis only (Python in session scratchpad); emulator
reproduced all 35 logged Sync transitions within 2 ms and 1121/1123 injector
parities. No unit test, bench or road validation.

Open follow-ups:
- Bench test whether the hd81 detector latches or re-evaluates (decides whether
  any threshold change is safe).
- Starter release ~100 ms after first combustion: rider or BCM cut from the
  overshooting spin-up RPM sent on CAN?
- Possible double injection pulse during spin-up (turnInjectionPinLow ->
  event->update() re-arms with instant RPM 1.8-2.7x too high) - needs a unit test.
- Kickback guard: inhibit new dwell starts after a non-gap tooth > ~2x the
  previous one (forward max 1.84, turnarounds 2.12-18.3).
- Confirm the flash-stall cause from the ECU console log / bench burn repro.

## 2026-10-19 - Air shifter Lua script for an M8 Gen2 drag bike (hd81) + restore "Limit Torque Reduction Time" TS field

What: RPM-based automatic air shifter (upshift only) as a Lua script for a
customer drag bike (Milwaukee-Eight Gen2, hd81, Lima, no other Lua on the
bike). Per-gear shift RPM comes from a script curve; at the fire point the
script raises the built-in Shift Torque Reduction request and energizes the
solenoid in the same tick, holds the solenoid exactly while the ECU cut is
active (so the per-gear Torque Reduction time table is also the solenoid
on-time) and re-arms on the next Detected Gear. One script covers the stock
1-N-2 and the neutral-down N-1-2 6-speed (the hd81 Gear Detection dialog
already has "normal" / "neutral first" modes). Output pin is a placeholder
(Lua PWM channel 0); the owner has not picked the output yet.

| File | Change |
|------|--------|
| firmware/controllers/lua/examples/air-shifter.lua | new script, setup notes in the header |
| firmware/controllers/lua/examples/readme.md | index entry |
| firmware/tunerstudio/tunerstudio.template.ini | restore `Limit Torque Reduction Time` field in torqueReductionTimeDialog |

Key decisions (all made by the owner through Q&A, nothing assumed):
- Gear = ECU Detected Gear (board gear-sensor logic); fire = curve RPM minus a
  fixed "early" offset; arming = TS enable + twist grip % (optional arm
  switch and handlebar button in the script, both off by default).
- Never shift without the cut: pre-check the Torque Reduction arming values
  live, fire together, drop the solenoid if the ECU does not confirm the cut
  within 10 ms. Cut not armed at the shift point -> skip that gear until a lift
  below 20 % or an RPM drop of 300.
- Shift not landed within airShiftMaxMs -> lockout until twist grip < 20 %;
  after a landing the next auto-shift needs RPM 300 below the new fire point.
- `limitTorqueReductionTime` gates the time table but has had no TS field since
  5c02266e0c (Apr 2025, still so on upstream master); Lima baseline tunes have
  it "no". Owner chose: console `set limitTorqueReductionTime 1` + `burnconfig`
  on the bike now, and the TS field restored in this branch.

Findings worth keeping:
- `findSetting` / `findCurveIndex` names that fill the whole 16-char slot never
  match reliably: `getSettingIndexByName` passes the char[16] slot through
  `strEqualCaseInsensitive(const char*, const char*)`, so `efiStrlen` scans up
  to 100 chars into the next slot. The first draft's `airShiftEarlyRpm` (16)
  silently fell back to its default; renamed `airShiftEarly`.
- hd81 Torque Reduction time/cut/retard tables are [6x2] (2 gear rows); per-gear
  values need X axis = Gear (detected). The time cell is re-read every 5 ms with
  the live gear, so cell N+1 applies as soon as N+1 is detected.
- getOutput() calls updateTunerStudioState() every call; the script only polls
  it while a shift is in progress.

Validation: no Lua runtime or compiler on this PC, so: luac 5.5 (MaxxECU MTune)
syntax + bytecode global scan (only rusEFI hooks + math, startPwm is the last
top-level call); LuaJIT (OBS lua51.dll via Python ctypes) running the script
unmodified in a sandbox with rusEFI hook mocks, a 200 Hz
ShiftTorqueReductionController model and a bike/gearbox model: 81 scenarios,
78 pass, 3 differ from v1-era expectations by owner decision (arm switch needs
a lift; mid-shift roll-off to 40 % locks out, now fault 5). Two adversarial
review rounds against firmware source. No bench, dyno or road test.

Open follow-ups:
- Pick the solenoid output; confirm "Aux Out Air Shifter" (C8) current rating
  and flyback protection; bench-check the pin stays off during luareset / a
  failed script upload (pin becomes input with pull-up).
- On the bike: set limitTorqueReductionTime, verify Detected Gear 1-6 in both
  gearbox modes, then a first logged pass (Lua gauges 3-5).
- Firmware: bound the name compare in getSettingIndexByName / getCurveIndexByName
  to the slot size; upstream the restored TS field (or drop the hidden bit).
- Owner may revisit: mid-shift partial roll-off currently locks out (fault 5).

## 2026-10-19 - Air shifter: own gear-voltage windows, speed guard, sensor-gap skip

What: Owner asked for the air shifter to read the gear position sensor voltage
directly instead of the ECU's Detected Gear. The script now maps
getAuxAnalog(0) (pin 78) to a gear with two script curves (GearVoltLow /
GearVoltHigh = low and high volts per gear, neutral has no window), uses that
gear for the shift RPM lookup and the landing check, and logs volts / script
gear on Lua gauges 1 / 6. The ECU cut tables still use the ECU's Detected
Gear (owner choice), so two gear calibrations must agree.

| File | Change |
|------|--------|
| firmware/controllers/lua/examples/air-shifter.lua | voltage windows, speed guard, gap skip, diagnostics; long header moved out |
| firmware/controllers/lua/examples/air-shifter.md | new setup guide (script was 22 KB of the 23000-char hd81 Lua field; now 18 KB) |
| firmware/controllers/lua/examples/readme.md | index entry updated |

Owner decisions this round:
- Windows = low + high voltage per gear (not plateau +/- tolerance, not
  boundaries); cut tables keep X axis = Gear (detected).
- Neutral guard = vehicle speed >= airShiftMinKph (default 10 km/h, 0 = off).
  Chosen over requiring ECU-gear agreement or a neutral window.
- Reading lost while RPM passes the fire point -> skip that gear (fault 6).
- Speed only reaching airShiftMinKph above the fire point -> shift right away.

Implementation notes / why:
- Fire needs the window gear steady 50 ms (landing 20 ms): the 10 Hz input
  filter stretches a 10 ms spike past 20 ms, which fired as the wrong gear.
- A "gap" needs > 50 ms without a steady gear, so one-tick glitches only delay
  the shift (literal per-tick gap rule skipped whole gears on noise).
- Mismatch warning (script gear vs Detected Gear) times the disagreement
  (200 ms, both steady, outside a shift); the first version fired on every
  neutral -> gear because the ECU thresholds switch before the script window.
- airShiftMinApp must be > 20 (lift threshold) or the script disables; below
  that, lockouts/skips released while still armed and printed every tick.
- airShiftMaxMs default 250 -> 350 for the input filter lag.
- State/fault codes moved into two tables: airShiftTick had 66 upvalues, over
  LuaJIT's 60 used by the test harness (firmware Lua 5.4 allows 255).

Facts established:
- getAuxAnalog: biquad low-pass 10 Hz at SLOW_ADC_RATE 500 Hz (Q 0.54), 50 ms
  timeout (init_aux.cpp, adc_subscription.cpp). Window entry lags the drum by
  ~10-45 ms; landing confirmed 115-213 ms after fire in simulation.
- hd81 Lima Vehicle Speed = rear wheel speed (Lima logs); a burnout reads as
  moving. All IWS tunes have the VSS pin NONE and CAN VSS off.
- hd81 Lua digital inputs: Aux In Analog1, Aux In Boost/Analog2, Aux In
  Boost/Analog3, Aux In Flex, 32 Oil Pressure.

Validation: LuaJIT harness with a port of the firmware biquad, voltage/drum
model for both gearboxes, rear-wheel speed model: 254 scenarios, 239 pass. The
15 others were checked one by one: old expectations superseded by the changes
above (glitch delay now <= ~55 ms, dropout now skips, minApp 0 now disabled,
new warning texts, warning at ~220 ms) except one real trade-off: a 10-19 ms
short to 0 V on the sensor wire in 2nd at the shift point is stretched by the
filter into a > 50 ms gap and skips the gear (owner's dropout rule). luac 5.5
syntax/globals clean, startPwm last, 18.6 KB with CRLF. No bench or bike test.

Open follow-ups:
- Log this bike in every gear and in neutral (Lua gauge 1) to set the windows;
  no neutral-down plateaus on file yet.
- Measure fire-to-new-window time to set the Torque Reduction time cells;
  bench-check whether the shifter completes if the solenoid drops mid-travel.
- Solenoid output still a placeholder (see previous entry).

## 2026-10-23 - Investigation: why crank-only engine phase is intermittent across M8 bikes (hd81 "Crank Sync"), and how OEM does it

What: Root-cause analysis of intermittent engine-phase acquisition on crank-only
(32-2, no cam) Milwaukee-Eight V-twins running the hd81 "Crank Sync" detector
(vvtMode 29, private source), across every tooth log and MLG on file:
8 bikes / sessions, 69 real cranks, ~21,000 labelled running revolutions
(wasserman 125 ci boring+fancy ACR, CR557 135 ci "intermittent phase", 147 ci
"random hard starting", Gen 1 130 ci, Shawn's 117 "random no phase", bike 275
121 CVO, Kansas dev bikes, plus the 121 VVT cam bike and the older Bosch-quick-
start and known-good CR515 MLGs as references). Investigation only - no firmware
changed. Verified by 9 per-bike/audit workflow agents, a 3-lens design panel
with judge, and 3 adversarial refuters per key claim (see verification below).

Tools (kept, not in git): C:/stuff/hd-iws-customer-support/logs/various-trigger-logs/
_phase-analysis-2026-10-23/tools (teeth_tool.py decoder emulator + labeller,
mlg_crank_events.py, mlg2.py marker-tolerant MLG reader, detector_bench*.py,
attempt_table.py, extract_msq.py) and /out (CONTEXT.md, research_oem.md,
phase1_results.json, per-bike tables).

Findings (facts from the logs; the private detector rule is inferred and was
confirmed tooth-for-tooth against its own crankSyncRatio0 / phase channels):

| Item | Result |
|------|--------|
| What the detector computes | r3 = p[k]/p[k-3] of the latest tooth, every tooth while the 720-deg RPM channel < 1000 (re-armed on RPM dips, not latched); decision only at decoder index 24 (tooth 12 after the gap) with strict > threshold -> "this is the cyl-1 (rear) revolution". Also evaluated pre-crank-sync at the 12th tooth event after decoder reset; that parity shift is discarded by the counter reset at the first gap |
| Outcome of 69 cranks | 53 phased (21 of them by a pre-sync "decision"), 16 never phased: 7 real runs on wasted spark (CR557 x2, Shawn 117 x2, bike 275 #33, Kansas x2) and 9 cranks that stalled / kicked back before a decision |
| Wrong phase while running (current firmware) | 0 revolutions in ~21,000 sequential revs on all bikes (coil parity vs compression location vs MAP dip, three independent witnesses); every apparent case was an SD-logger dropout. Failure mode = "never decides", not "wrong phase" |
| Wrong phase while running (July "Crank Mode5" dev firmware, Kansas) | 3 teeth-confirmed + 2 MLG-inferred wrong re-phasings at 1400-4850 rpm, each stalling the engine within 0.7-6 s = the July "dies on decel / dies on dyno" complaint |
| Why the ratio at tooth 12 is bike-specific | cyl-1 TDC is at tooth ~16. Tooth 12 is 45 deg BTDC, where the slowdown has barely begun on engines whose compression hump starts late: starter-speed cyl-1 r3@12 median 1.09 (CR557, never > 1.13 in any revolution), 1.12 (147), 1.12 (125 ci), 1.13 (Shawn 117) vs 1.25 (Gen 1 130), 1.31 (bike 275), 1.35 (Kansas); the slowest tooth sits at k15-16 on the first group and k13-14 on the second; the same engines show p15/p12 of 1.2-1.3, i.e. the signal exists two teeth later |
| Why it is intermittent on one bike | the hump collapses with speed: cyl-1 r3@12 ~1.3 below 400 rpm, 1.05-1.14 at 400-700 rpm, 1.03 at 700-1000 rpm, 1.02 running; 36 of 69 cranks were above 500 rpm by the 3rd synced revolution, so the rule gets 1-3 starter-speed revolutions, of which only the cyl-1 ones count, with margins of 0.01-0.04 on the problem bikes; cyl-2 revolutions reach 1.12 (bike 275) to 1.15 (Kansas), so the fixed threshold cannot be lowered below ~1.15 fleet-wide and even 1.10 misses slow cranks (< 300 rpm give 1.05-1.07) |
| Pre-sync decisions | real (flag, resync counter and 360 adjustment rise 0.13-0.22 s before the first gap); they set the phase flag but the parity is the default (first synced rev = cyl-2). Correct in all logged cases only because the engine rested in a cyl-1-type position; in ~1/3 of cranks the first synced rev was physically cyl-1, so a pre-sync decision in such a crank would start sequential 360 deg out (crank-no-start) - latent, not yet observed |
| ACR | plain strategy: valves energised 12-50 ms after the first tooth (first compression effectively un-relieved -> starter near-stall, VBatt 6.8-7.8 V, the big pre-sync ratios); phase decisions happen with the ACR open on every bike; the ACR-open hump is still 1.2-1.5x. Side effect: a rev-0 decision's 360 shift increments the sync counter, so harley_acr.cpp releases the ACR one revolution early - all 3 bike-275 failed cranks that reached sync stalled on that un-relieved rev-1 compression. "Fancy ACR v2" as logged = plain strategy + 5-25 ms solenoid drop-outs at k1-3 (mechanically ineffective) + earlier release (RPM > acrOffRpmThreshold) |
| Independent witnesses that separate the two revolutions on every bike | MAP intake-dip half-fall tooth k25-26 (cyl-1 rev) vs k22-23 (cyl-2 rev): 100% at starter speed and 99.9% of 20,600 running revs (1000-3000 rpm) on 7 bikes; post-TDC acceleration p19/p12 < 1 vs > 1.15 (T-Max style) and the window ratio (p13..15)/(p19..21) at cranking speed: 69/69 cranks decided on the first or second synced revolution with 0 wrong; combustion kick after the wasted spark (which coil's spark is followed by the speed gain) 11/11 on Gen 1 |
| How OEM does it (Harley patent US6499341, Delphi era) | crank only below ~2500 rpm: P1 = time over teeth 1-3, P2 = teeth 3-5 (both before any TDC), P3 = teeth 7-9 (between the two TDCs); P2-P1 > T -> rear compression, else P3-P2 > T -> front compression, P2-P3 > T -> rear just past TDC; T = 8 ms; decided in the FIRST revolution after the gap, retried every revolution, works to 60 rpm. Above 2500 rpm MAP at tooth 28 over 3 revolutions (median vs mean, 5 kPa). T-Max (aftermarket) likewise compares fixed teeth within the revolution (k10/k12 at k15, p19 vs p12 at k19) and acquires only below ~913 rpm |
| Other current-firmware defects seen | first gap missed when the engine decelerates/accelerates across it (gap ratio 1.84 < 1.85, equal-tooth guard 0.72 < 0.75) -> one revolution of sync lost in 4 cranks; the 720-deg RPM channel lags ~100 ms at the spin-up->running step; cyl-1 spark missing in the first >800 rpm revolution after going sequential (5/6 wasserman, 16 revs on bike 275); doubled inj2 pulse in the first sequential cycle; "Ignition: Mode" logs the configured mode so wasted-spark runs are invisible in it |

Key decisions and why:
- Ground truth per revolution = compression-slowdown location with alternation
  across chains of complete, non-dropout revolutions, cross-checked by the MAP
  half-fall tooth (99.9-100%), the coil parity at running speed and the
  acceleration location; an independent audit agent re-derived labels from MAP
  alone and found 6 wrong chain labels in 22,600 revs, all 1-3-rev chains at
  ~2000 rpm wedged between logger dropouts, none in the cranking band.
- Detector rule taken from the firmware's own channels (crankSyncRatio0 matches
  p[k]/p[k-3] to 4 decimals; flag rises 0.7-3.7 ms after the k12 tooth) rather
  than from the private source, which is not available in this checkout.
- Harley patent tooth numbers mapped to this wheel by TDC (patent tooth 6 =
  rear TDC = our k16, so k = tooth + 10): the OEM windows are k11-13 vs k13-15,
  i.e. the last 45 deg before TDC where the slowdown is steepest, versus the
  hd81 rule's k9 -> k12 which is 45-80 deg BTDC.

Validation: offline log analysis only (Python, emulated 32-2 decoder matched
the ECU Sync edges and all logged phase decisions; MLG/teeth aligned to <4 ms on
the same-session pairs). No unit test, bench or bike validation.

Verification (3-lens design panel + judge, then 3 adversarial refuters per
claim with distinct lenses; every number re-derived from the raw files by the
refuters, 21 verdicts):
- "Never phased = the rule itself": factual core confirmed in all 7 never-phased
  runs (no evaluated revolution of either parity, and no pre-sync tooth, ever
  exceeded the threshold in force: cyl-1 maxima 1.034, 1.056, 1.122, 1.121,
  1.151 vs 1.17; no decode error, sync loss or dropout in any decision window).
  Corrections adopted: the Shawn teeth session ran the original 1.17 tune (not
  1.10); fancy re_10 is a logger file split of a crank that phased; "never"
  counts that include aborted cranks and file splits overstate it (7 real runs).
- "0 wrong phase while running": confirmed for the current detector (0 of
  20,655 labelled single-coil revs; 7 apparent cases are 1-3-rev label chains
  between logger dropouts where MAP sides with the ECU) and FALSE for the July
  Kansas Mode5 firmware (3 teeth-confirmed wrong-parity runs, 165 revs, each
  ending in a stall). 0/50 decisions is an observation (95% bound ~6%), not a
  guarantee.
- "Pre-sync decisions are luck": refuted - they are systematic. 18-19 of 61-65
  cranks (7 of 26 MLG starts) fire at the 12th tooth after decoder reset; all
  came from rests at k0-4 of the cyl-1-type revolution, where that tooth sits
  on the rear compression hump, which implies the first synced revolution is
  cyl-2 = the default parity. The ratio cannot tell the rear hump from the
  front one: a rest at k3-9 of a cyl-2-type revolution (2 exposures, none
  fired) would commit the wrong parity. The discarded counter shift is
  parity-neutral; the risk is the rule, not the discard.
- "Bike-dependent ratio": overstated as grouped. Only CR557 and the 147 are
  late-onset engines (onset k13, slowest k15-16, p15/p12 1.2-1.3, CR557 never
  > 1.17); the 125 ci bike reads 1.29-1.38 (plain ACR) / 1.12-1.26 (fancy) and
  the Shawn 117 is bimodal on one day (1.06-1.12 on steady ~250 rpm cranks,
  1.33-1.42 above 300 rpm or after a wasted-spark combustion kick). Order of
  influence: combustion kick in the previous revolution, engine speed and ACR
  state (every bike reads 1.03-1.07 at 700-1000 rpm; above 500 rpm only 4 of
  11,539 cyl-1 revs exceed 1.17), then the engine. The window is 0.7-1.7 cyl-1
  revolutions below 400 rpm per crank; the first revolution above 500 rpm is
  rev 2 in 33 of 72 cranks.
- "Relative statistics are zero-wrong": true for FIRST decisions (T-Max p19 vs
  p12 and the window ratio: 69/69 at <= 538 rpm; consecutive-rev differential
  67/69, two one-rev stubs cannot), NOT per revolution: T-Max is wrong on 4-11
  of ~400 revs at 330-883 rpm (43 without the 1.15 deadband) and on 13% at
  1200-1500 rpm, so any crank-deceleration witness must be a one-shot at
  starter speed or carry a +-20% margin and never re-arm. MAP half-fall tooth:
  ~99.9% per revolution at 1000-2500 rpm and <= 15% TPS, 174/174 at 2500-3000,
  untested above 3000 rpm / larger throttle; the Kansas MAP trace is a 3-tooth
  sample-and-hold and unusable.
- Harley patent text verified (US6499341 / US6588259); the production Delphi
  calibration is not shown by any file (inference). Mapped windows k11-13,
  k13-15, k17-19 (tune offset 540 = TDC 16 teeth after the sync tooth, sparks
  at k16.0). The absolute 8 ms test of the patent is negative in cyl-1 revs of
  the early-onset bikes with the ACR open (b275 -0.6 ms), so copy its
  structure, not its numbers.
- Design panel: the physics lens found the geometry-pinned invariant (the crank
  RELEASES after the compressing cylinder's TDC: the curvature of ln(period)
  centred on the FRONT TDC tooth k20 is positive in every cyl-1 and negative in
  every cyl-2 revolution below 700 rpm on all 9 groups, 288 revs, independent
  of onset, ACR, cam, double hump and light-off; centring it on the rear TDC
  fails on 70% of starter-speed cyl-2 revs). The signal-processing lens made it
  the 2-tooth-averaged statistic C and added verification/revocation and a
  health-gated MAP fallback; the firmware lens supplied the hook, the three
  core fixes and the replay-test plan. The judge recomputed every headline
  number.

Recommended design (judge synthesis, offline-verified: 72/72 cranks, 0 wrong,
71 decided at tooth 25 of the FIRST synced revolution at 202-538 rpm; the
never-phased complaints decide at rev 0 with C = -0.62/-0.70 (CR557), -0.25
(Shawn), -0.42 (bike 275 #33), +0.80 (fancy); 0 contradictions in 10,734
verified running revolutions):
- Hook inside the decodeResult branch of handleShaftSignal (next to
  decodeMapCam) so evaluation before crank sync is structurally impossible;
  new mainline sync mode VVT_CRANK_DECEL_V_TWIN, hd81 maps vvtMode 29 onto it.
- Geometry derived from tdcPosition()/timing_offset_cylinder: kRear = 16,
  kF = kRear + 4 = 20 (assert the 45-deg spacing).
- Per synced revolution, at k25: C = 0.5(ln p16 + ln p17) - (ln p20 + ln p21)
  + 0.5(ln p24 + ln p25) (log-free form R = sqrt(p16 p17 p24 p25)/(p20 p21)).
  Trust gates: any tooth > 30 ms, revolution rpm < 150 or max period > 4x the
  k3-8 median discard the revolution; a decoder error clears everything.
- Stage 2, revolution rpm <= 700 (own period sum, not the lagging 720-deg RPM
  channel): C > +0.20 -> cyl-1 revolution, C < -0.12 -> cyl-2 (margins 0.10
  above the worst cyl-2 value +0.100 and 0.10 below the cyl-1 minimum). Stage
  3, 700-1500 rpm: consecutive-revolution dC with |dC| > 0.10 (two consistent
  votes above 1000). Stage 4, any rpm: MAP in the 3-revolution form of the
  patent at k23 (|dev| > 5 kPa, outer samples closer than the deviation),
  per-revolution health gate (swing >= 15 kPa, one downward mid-level
  crossing, 5 healthy revs), reject revolutions with MAP > baro + 8 kPa (ACR
  pressure pulses), two consistent votes to acquire.
- Commit via syncEnginePhaseAndReport(2, parity) with the parity derived from
  currentEngineDecodedPhase (parityFor), never a hard-coded remainder.
- Continuous verification (crank statistic below 1500 rpm, MAP at any speed):
  2 consecutive confident contradictions -> resetHasFullSync (wasted spark) and
  fresh acquisition; never a silent parity flip (the Mode5 lesson).
- Core fixes independent of the detector: (1) clear phase on the first crank
  sync in onShaftSynchronized; (2) HarleyAcr counts revolutions shift-free
  (synchronizationCounter - phaseShiftCount) so a rev-0 decision no longer
  releases the ACR a revolution early; (3) hold the ACR while unphased and rpm
  < cranking.rpm, change its state only at k0-3; (4) opt-in flags to allow
  sequential during SPINNING_UP once phased and IM_SIMULTANEOUS fuel while
  unphased; (5) LiveData: C, dC, MAP dev/health, decision rule/rev/rpm,
  conflict/contradiction/revoke counters; make "Ignition: Mode" log the actual
  state.
- Validation: replay unit tests over every .teeth log in this study
  (EngineCsvReader precedent in test_hd_cranking.cpp), asserting phase within
  the first synced revolution and never wrong, including the bike-275 kickback
  cranks, the gen1 stall-bound revolution (C = +0.100, the tightest case) and
  the Kansas stalls; bench with a trigger emulator incl. reverse rotation; bike
  order CR557 135 (never phased 2/3), Shawn 117, the 147, then the good bikes.
- Tune-only until then: no single crankSyncThreshold is safe fleet-wide - cyl-2
  revolutions reach 1.125 on bike 275 and 1.149 on Kansas at starter speed, so
  1.15 is the lowest zero-false-positive value across the data and bike 275 locks
  360 deg out at 1.09-1.10 (its own safe window is 1.126-1.151); per bike, 1.10
  rescues the 1.11-1.17 cases on the 147 / Shawn's 117 / the 125 ci but not CR557
  or steady sub-300 rpm cranks; do not move crankSyncPosition on this firmware
  (cyl-2 early bump k15-16, pre-sync path); acrRevolutions >= 3; a healthy
  battery raises the ratio. Nothing in the tune fixes CR557.
Weakest points the owner should know: label circularity (C shares teeth with
the labelling score; MAP and coil parity are the independent support), small
samples on five bikes, no sub-186 rpm or kick-start cranks in the data, the
gen1 stall-bound revolution (margin 0.10), reverse rotation under 30 ms per
tooth not covered, the private hd81 source never read.

Open follow-ups:
- Owner context still needed: cam specs per bike (intake closing), whether the
  Kansas teeth logs are the 121 or the 117, what "Fancy ACR v2" is meant to do
  in firmware vs what the logs show, whether the private detector source can be
  shared to confirm the inferred rule, and the history of the "Sync by MAP" and
  "Mode5/Mode6" variants.
- Everything in the game plan below is unvalidated on hardware.

## 2026-10-24 - Research: Harley-Davidson and Delphi electronics / engine-control patent list (US, filed 2000-2026)

What was done: built an annotated list of every Harley-Davidson (incl. LiveWire EV,
Buell) and Delphi (incl. Delco Electronics) US patent family filed since 2000-01-01
with electronics or engine-control content, one-line summary per family. Not a code
change; background for the M8 phase-detection work (2026-10-09/17/23 entries).
Deliverable: C:\stuff\Ben-Business-and-TO-DO\Patents\HD_Delphi_electronics_patents_2000-2026.xlsx

| Sheet | Families |
|---|---|
| Harley-Davidson (electronics / control content) | 71 |
| Delphi - engine management | 936 |
| Delphi - other electronics | 3016 |
| Reviewed - excluded (mechanical / unrelated) | 2309 |
| HD design patents for electrical items | 32 |

Key decisions and why:
- Source = USPTO Patent Public Search API (ppubs.uspto.gov, anonymous session from
  POST /api/users/me/session, family-grouped search, per-document abstracts). Google
  Patents xhr blocks scripted and bulk use (503 "automated queries" for curl, the
  in-app browser and WebFetch after ~100 requests); Espacenet refuses scripted use
  under its fair-use policy. PPUBS throttles at ~0.4 documents/s (HTTP 429 above
  that), so 5035 abstracts took ~4 h with adaptive pacing. PPUBS starts requiring a
  USPTO login on 2026-11-07.
- US filings only; family = USPTO familyIdentifierCur; listed number = US grant when
  the family has one. Enumeration counts matched USPTO's reported family counts for
  every query; 21 families of unrelated "Delphi ..." companies dropped.
- Scope rule: electrical/electronic content or control logic at the inventive point,
  plus a component rule (sensors, coils, solenoid/piezo actuators, connectors, circuits,
  electronic housings are in even when the patent is about packaging/materials).
  ~2000 Delphi families with only mechanical CPC codes were triaged from title + CPC;
  the 682 that could involve electronics got abstracts, 1297 were excluded unfetched.
- Summaries written per 100-family chunk by one agent, independently verified by a
  second (422 corrections over verify + harmonize + per-topic consistency passes).

Validation: 0 fetch errors, every fetched family summarized, no duplicate numbers,
all categories from the fixed list; spot checks of US6499341B1 (HD crank/MAP phase),
US11047323B2, US6640621B2 and the Delphi engine-position set.

Open follow-ups: foreign-only families (no US member, e.g. Delphi Diesel EP/GB filings)
are not listed; Aptiv-branded filings after 2017 are not included; summaries are
AI-written from abstracts. Delphi crank-only/phase patents worth reading for the M8
work: US6679108B2 (phase on crank-only engines by induced misfire), US7360406B2 and
US8091411B2 (rest position / reverse rotation), US6453733B1 and US6359439B1 (cylinder
identification without cam), US7499793B2 (spurious tooth rejection).

## 2026-10-24 - Bike 275 fix suggestions write-up + correction to the cross-bike 1.10 threshold note

What: Wrote a per-bike fix plan for bike 275 (M8 121, hd81) next to its logs
(`Downloads/275 trigger logs intermittend sync/275_fix_suggestions.md`),
combining the 2026-10-17 bike-275 study with the 2026-10-23 cross-bike game
plan. No code changed.

Key decisions and why:
- Correction: the 2026-10-23 entry says crankSyncThreshold 1.10 has zero cyl-2
  false positives on all bikes. Bike 275's own data contradicts that: ten
  starter-speed first (cyl-2) revolutions read r3@12 1.100-1.125, and #10 has a
  cyl-2 revolution at 806 rpm reading 1.104 with no later true trigger before the
  RPM gate closes -> 360 deg locked out at 1.09-1.10 in the 2026-10-17 emulation.
  Bike-275 safe window at P12/n3 remains (1.126, 1.151); kept 1.17 as the advice
  until the private detector is shown to re-evaluate rather than latch.
- Firmware detector recommendation for this bike now follows the 2026-10-23
  front-TDC curvature design (supersedes the 13-15 vs 19-21 pair window).
- Priority order for this bike is starting, not phase: starter dropout ~100 ms
  after first firing, acrRevolutions 2 -> 4, cranking dwell 5 -> 4 ms (shorter
  over-dwell auto-fire at a stall), kickback/stall guard on dwell start,
  sequential during spin-up once phased, shift-free ACR count, one injection
  pulse per cycle.

Validation: none new (write-up of existing offline results; threshold numbers
re-checked against the 2026-10-17 per-revolution data).

Open follow-ups: reconcile the 1.10 claim with whatever gate model the
2026-10-23 tooling used (its out/ agent folders are empty on disk); bike tests
per the plan's section 4.

## 2026-10-27 - Review: Vitor's "pairwise" Crank Sync proposal vs the "crank-sync-mode-3" template-SSE write-up

What: Compared two crank-only M8 phase strategies, by reading only. A:
`hd-iws-customer-support/Crank  Possible Sync Phase Strategy (Vitor)/` (Explanation.md,
firmware-proposal/README.md, HANDOFF.md, crank_pairwise_phase.cpp). B:
`Downloads/crank-sync-mode-3.md` (60-tooth omega template, two-hypothesis SSE, EMA). No
code changed.

| Point | Vitor pairwise (A) | Template SSE (B) |
|-------|--------------------|------------------|
| Signal | where the compression slowdown sits: p[14] vs p[20] in one rev | whole-cycle omega shape, mainly rev-to-rev mean-omega asymmetry from combustion |
| Works in | cranking (median ratio 1.89 vs 0.88 < 500 rpm); lock only <= 1000 rpm | running >= ~1 krpm; says phase must stay Unknown while cranking |
| Decision | tooth 20 of synced rev 2 (two revs must read opposite) | after template seed + 3 agreeing 720-deg cycles (>= ~8 revs) |
| Cylinder identity | absolute (rear vs front from geometry) | arbitrary label; doc says A/B needs a cam |
| Revoke | 3 contradictions -> wasted spark, re-learn | flip phase + diagnostic |
| Second check | MAP 3-rev vote at k23 (patent form) | none (F2 misfire tiebreaker not wired) |
| Evidence | 322 logs, 129 referenced cranks, 112 right / 0 wrong (today 96 / 0) | 12 Saleae captures, no phase reference (self-consistency only) |

Key findings and why:
- B's geometry is wrong for gap-defined revolutions: every revolution has both TDCs
  (rear ~k16, front ~k20); only which one is on compression alternates. Its "close rev
  holds both TDCs / quiet rev holds neither" premise and the F2b close-dip pair follow
  from that error, so F2b failing to show up is expected.
- B's "no phase information while cranking" contradicts the logs: the compression slowdown
  is largest while cranking (A: 0/150 cranking revs wrong; 2026-10-23 curvature: 72/72).
  Its F1 feature needs combustion, so it flips sign on a misfire, and its "flip phase"
  revoke breaks the never-flip-silently rule (July 2026 Mode5 stalls).
- A agrees with earlier findings: rear-TDC windows fail on early-bump cyl-2 revs (the
  2026-10-23 70% figure), and its MAP vote is the same k23 3-rev form, 5 kPa, outer-sample
  gate as the 2026-10-23 stage 4. Its p[14]/p[20] is the 2026-10-17 pair-differential idea
  (13-15 vs 19-21), now with an alternation requirement rather than a magnitude threshold.
- Checked A's open "check" items against lts-26lima (fw-iws may differ):
  `getCurrentIgnitionMode()` forces wasted spark while `isSpinningUp()` even with phase
  known (engine_math.cpp); `syncEnginePhase()` increments the sync counter on a shift, which
  drops the cycle-RPM sample and stretches spin-up, and also advances the ACR rev count
  (harley_acr.cpp). That explains A's open question about `re_261026_202136` (injectors
  sequential, ignition wasted for 3 revs) and breaks A's "first spark at the next TDC"
  requirement unless spin-up stops forcing wasted spark once phased.
  `PrimaryTriggerDecoder::onTriggerError()` calls `resetHasFullSync()`, so a tooth-count
  error does clear phase (A's questions 1-2).

Validation: none. Read the documents and the rule source; firmware claims checked against
this tree only. A's numbers were not re-run.

Open follow-ups: A still needs the spin-up/ACR counter fixes (same as the 2026-10-23 core
fixes) before its timing claims can hold on a bike. Compare A (rev 2, threshold-free) with
the 2026-10-23 curvature rule (rev 1, fixed +0.20/-0.12) on the same log set.

## 2026-10-27 - Tool: .teeth -> Saleae Logic 2 .sal converter (misc/tooth_log_converter/teeth2sal.py)

Ben asked how to convert a rusEFI .teeth trigger log to a Logic 2 .sal. Nothing in the tree did
it: the Java console only writes Logic 1 `.logicdata` (LogicdataStreamFile), which Logic 2 cannot
open, and Logic 2 has no CSV/VCD import. Wrote a stdlib-only Python converter.

| File | Change |
|------|--------|
| misc/tooth_log_converter/teeth2sal.py | new: CSV .teeth -> .sal (Primary, Cam 1-4, Sync, TDC, per-bit Coils/Injectors, ACR; 1 MHz) |
| misc/tooth_log_converter/readme.md | usage section |

Key findings and why:
- .sal = zip of meta.json + digital-N.bin per channel (+ trigger-store.bin in 2.4.48). The
  digital bin is "<SALEAE>", u32 version (2 in 2024 captures, 4 in 2.4.48), u32 100, u8 1,
  f64 sample rate, u64 start unix ms, f64 fractional ms, 2 zero bytes, u64 chunk count; per chunk
  u64 begin/end sample, u8 initial level, u8 0, u64 byte count, then run lengths as big-endian
  varints of (length - 1) (first byte: bit 6 = more, 6 value bits; then 7 bits + bit 7 = more),
  levels alternating. Decoding checked against all 1881 chunks of the repo's unit-test .sal files.
- Writer targets meta.json v22 with a simulated Logic Pro 16 device (16 channels) - the template
  came from Logic 2.4.48 itself via the automation API (simulation device, saved capture).
- Binary .teeth cannot be converted: records hold a us offset from their 250-entry buffer's
  startTime, which is not written to the file (tooth_logger_buffer.cpp). Only CSV .teeth.
- Events with the same us timestamp as the previous one are moved 1 us later so no edge
  (e.g. a coil on/off pair) disappears; the converter reports how many.

Validation: Logic 2.4.48 automation API (logic2-automation in a scratch venv) loaded the output for 3 bikes
(117-rs528-cam re_261026_181324, 147ci re_261016_131442, shawn-117 re_10), relative and
--ecu-time modes; export_raw_data_csv matched every expected edge on every channel to the us
and the channel names. Not checked by eye in the GUI.

Open follow-ups: analog columns (VBatt/ET/InstantMAP/TPS) would need the analog-N.bin
format, not decoded. A new Logic 2 release may change the format; re-run the round trip then.

## 2026-10-27 - teeth2sal: tkinter GUI + standalone executable

Ben asked to turn the .teeth -> .sal converter into an executable Python app with a GUI.

| File | Change |
|------|--------|
| misc/tooth_log_converter/teeth2sal_gui.py | new: tkinter front end (file list, add folder recursive, output beside/folder, options, progress, log, open in Logic 2 / open folder) |
| misc/tooth_log_converter/build_exe.sh | new: PyInstaller --onefile --windowed build in build/venv -> dist/teeth2sal.exe |
| misc/tooth_log_converter/teeth2sal.py | convert()/build_channels() take a log callback (GUI captures messages; windowed exe has no stdout) |
| misc/tooth_log_converter/.gitignore | build/, dist/, *.sal, __pycache__/ |
| misc/tooth_log_converter/readme.md | GUI / exe section |

Key decisions and why:
- tkinter + PyInstaller: stdlib only at run time (same as Ben's other tools), single 12.8 MB exe, no
  Python needed on the target PC.
- Paths passed on the command line (= files dropped onto the exe icon) are converted immediately with
  default options - drag-and-drop without a tkinter DnD extension, and it made the frozen exe testable.
- Conversion runs in a worker thread; it reports to the window only through a queue polled with after().
- Same output name from two input folders (output-folder mode) gets a _2 suffix instead of overwriting.
- List shows "name (folder)" and the log shows base names, because long Windows paths hid the file name.
- Process is made DPI-aware on Windows so text is not blurry on scaled displays.

Validation: GUI driven in-process (tkinter + Pillow screenshot): 4 inputs from 2 folders incl. a bogus
file -> 3 converted, 1 skipped with the CSV message, duplicate name saved as _2, digital bins byte-identical
to the CLI output (already round-tripped through Logic 2.4.48 earlier today). Built dist/teeth2sal.exe,
launched it with two .teeth paths: both .sal written in 1.9 s, bins identical to CLI, window screenshot
checked, exit code 0 on WM_CLOSE. Open-in-Logic / open-folder buttons not clicked (they use os.startfile;
.sal is associated with Logic 2 on this PC). Not tested on macOS/Linux.

Open follow-ups: none required; optional app icon, code signing if it goes to customers.

## 2026-10-27 - Independent re-run of Vitor's pairwise Crank Sync numbers

What: Re-ran Vitor's replay results from scratch. His harness could not run here: the study
modules it imports (`decoder_port.py`, `study_tools.py`, `run_new_logs.py`) and
`replay_phase_tests.py` are not on this PC, and there is no C++ compiler. Instead:
- Python port of `crank_pairwise_phase.cpp`, line for line; it passes all 30 of his Google
  Test cases.
- Own closed-loop harness: a 32-2 decoder with the sync counter as in lts-26lima
  `trigger_decoder.cpp` (a wrong-count gap drops sync and calls onTriggerError; the counter
  restarts at 0 at the next gap). It includes his lock hand-off and the RPM gauge as in
  `rpm_calculator.cpp`. Labels use the `logs/teeth-analysis/extract_features.py` logic.
- His 129 cranks were matched to local files by sha256 (112, after CRLF -> LF) or by unique
  name (17 dev 10-26).
- His `crank_ratios.py` / `map_votes.py` ran unchanged on the study's `features.npz`, plus a
  rebuilt `map-teeth.npz`.

Scripts are in the session scratchpad `rerun/` folder (not saved to a repo).

| Check | Re-run | Vitor |
|-------|--------|-------|
| RPM gauge model vs fw-iws decoder RPM in features.npz | 99.6% of 1.07 M teeth within 1% | - |
| Cranks, pairwise 5% (right/wrong/unscorable/miss) | 116/0/11/2, same outcome 123/129, lock time within 1 ms 123/125 | 112/0/13/4 |
| Cranks, today's 12/9 > 1.17 | 97/0/19/13, same outcome 122/129 | 96/0/13/20 |
| Cranks, fault 21/29 without / with MAP | 1/104/13/11 / 3/54/14/58 | 1/102/14/12 / 3/47/14/65 |
| Engine logs >= 1000 rpm, pairwise 5%: labelled / seq right / wrong | 54,305 / 10,649 / 7 | 54,300 / 10,648 / 7 |
| Every lock, pairwise 5%: locks / right / wrong | 319 / 266 / 1 | 298 / 241 / 0 |
| Fault test wrong-phase revs without -> with MAP; median run | 5,349 -> 889; 31 -> 2 | 4,566 -> 867; 29 -> 2 |
| p14/p20 medians <500 / 500-1000 / 1000-1800 / 1800+ (his script) | 1.90/0.85, 1.12/0.90, 1.05/0.94, 1.02/0.99 | 1.89/0.88, 1.09/0.91, 1.04/0.94, 1.02/0.99 |
| MAP vote at k23 (his script), wrong | 3 of 27,236, all at logger holes | 3 of 32,748 |
| First spark after the lock, dev 10-26 (his classification) | identical on 16/17 | - |
| Start revolutions < 500 rpm read wrong | 0 of 240 | 0 of 150 |

Key findings and why:
- The headline claims hold: 0 wrong first locks, 2-4 misses vs 13-20 for today's rule, MAP
  check neutral on acquisition and a large cut in wrong-phase running in the fault test.
- The 1 wrong lock (`re_261017_152844` 87.9 s, bike 275) sits in a logger-hole stretch where
  the reference labels themselves stop alternating. It got past the 1000 rpm limit because the
  RPM gauge read 945 at ~1,655 rpm actual: after onTriggerError the firmware skips the next
  engine-cycle RPM sample (lastTdcTimer.init), so repeated trigger errors freeze the gauge.
  A lock gate on the current revolution's own period would close this; the 2026-10-23 design
  already gates on the revolution's own rpm.
- His script finds 5 wrong-way opposite pairs < 1000 rpm on the full study set (he reported 0).
  All 5 are in one July 2026 log (`july5/re_260704_181126`). There the coil reference is
  wrong: the ECU ran one coil per revolution, the ratio contradicted it on all 22 revolutions,
  and the engine stalled - the Mode5 wrong-phase signature. The rule was right there.
- Single-revolution misreads while running are bike-dependent: 4.8% on bike 275's Oct 25 logs
  and 7.9% on the Gen 1 130 at >= 1000 rpm. His feature-request figure was 1.3%. The design
  does not rely on them (locking is capped at 1000 rpm; the monitor compares neighbours,
  99.5-99.9% right).
- The remaining crank differences are scoring or stall edge cases, none right-vs-wrong except
  the MAP fault test. There, 8 first wrong locks that his MAP veto refused went through in
  mine, likely from MAP-sample timing or chain-break differences.

Validation: as tabulated. Not re-run: the 232-combination threshold sweep in Explanation.md
(script missing) and his C++ build (no compiler; the rule was validated as a Python port).
34 MAP-eligible fw-iws test-resource captures are not on this PC.

Open follow-ups: suggest to Vitor gating the lock on the revolution's own rpm. Exclude or
relabel the July Mode5 logs in any coil-referenced table.

## 2026-11-04 - Air shifter: M8 quick setup guide with starting values

What: Shareable one-page setup guide for air-shifter.lua on a Gen2 M8 (Claude doc
"Air Shifter Setup - Milwaukee-Eight", https://claude.ai/artifact/QqXPCAUNFjveyfsj5WnHMR).
Seven steps with starting values, a first-ride checklist and a gauge-5 fault table; the
full reference stays in firmware/controllers/lua/examples/air-shifter.md.

Starting values and where they come from:

| Item | Start | Source |
|------|-------|--------|
| TR arming RPM / APP / min temp | 3000 / 50 % / 30 C | IWS quickshifter tunes (2500-3500, 20-50 %), race tune |
| TR time cells | 100 ms flat | judgment; flat avoids the next-gear-cell early end; foot QS cuts 103-146 ms |
| TR cut % | 85 85 80 75 75 75 | THORNDIKE 121 turbo tune |
| Timing during cut | 10 10 10 5 5 5 deg | IWS race tune (absolute timing) |
| ECU Gear Detection, stock | 0.40 / 0.80 / 1.20 / 2.00 / 2.70 / 3.50 / 4.15 V | 142 IWS tunes |
| ECU Gear Detection, neutral-down | 0.75 / 1.10 / 1.50 / 2.30 / 3.50 / 4.45 / 4.55 V | one customer box (reference image) |
| Script windows, stock | plateau +/- ~0.15 V inside the ECU bands | plateaus from two Gen2 bikes |
| Shift RPM | rev limit - 300, refined on the dyno | landing factors 0.70 / 0.73 / 0.83 / 0.85 / 0.82 from Gen1 tune gear ratios (rounded) |
| Lua settings | enable 1, minApp 90, early 100, maxMs 350, minKph 10 | script defaults / judgment |

Validation: values cross-checked against the script and the facts verified in the
2026-10-19 entries; no bench or bike test.

Open follow-ups: replace the neutral-down thresholds and windows with logged values;
confirm the time cells from the first logged air shifts.

## 2026-11-04 - Investigation: Falconer SE135 "front goes crazy lean at WOT in 5th, injector PW drops"

What: Ben's customer log `falconer-cuttingout/2026-11-04_13.35.21.mlg` (51.6 s, 100 Hz,
lts-25kansas.2026.09.13.hd81) and `CurrentTune.msq` (identical to the tune embedded in the
log). Bike: SE135 (4.31 in bore, NA, max MAP 100 kPa). High load occurs only in 5th gear:
pull 1 23.6-25.8 s (2520-3210 rpm), event 3 30.9-31.7 s (2100-2380 rpm, TPS 45-77 %),
pull 2 38.5-39.2 s (3660-3850 rpm). Checked by a 5-agent workflow: misfire refuter, trims/PW
refuter, 33-hypothesis alternatives hunt, web research (M8 ignition, MC33810 datasheet,
LSU 4.9), tune review.

| Question | Answer | Key evidence |
|----------|--------|--------------|
| Why the front reads lambda 1.5-2.0 | Front cylinder misfires (or nearly) whenever charge density is high; the wideband reads the unburned O2 | `Spark duration 2` sits at 0.262-0.294 ms (CV 2.8 %) in 100 % of samples > 95 kPa, none anywhere in 0.294-0.388; rear 0.29-0.66 ms, median 0.447; healthy hd81 M8 (Brooks 143) front/rear 0.486/0.434 ms at the same load |
| Lean follows spark, not fuel | yes | lambda tracks the floor with 30-40 ms lag (kappa 0.88-0.94); pull 2: spark 0.41 -> 0.27 ms at 38.49 s, front lambda 0.79 -> 2.0 in 45 ms at constant 125-129 mg; exits back to 0.69-0.83 within 20-60 ms |
| Front really makes no torque | yes | crank speed 5.0 +/- 0.5 % lower entering the rear spark than the front spark during the floor (normally +0.1..+0.8 %); 5th-gear pull at 328 rpm/s vs 476-495 at 68 kPa |
| Is the front short of fuel | no | commanded front mass 6-23 % above the rear; injector logic duty matches; cut codes 0; front read 0.74-0.80 at 88-95 kPa with a normal spark |
| What "PW drops" is | the rear injector | `Fuel: Last inj pulse width` is written only for cylinder index 0; 15.55 -> 11.95 ms = STFT1 -2.67 ms + rear VE -1.16 ms + LTFT +0.17 ms; the largest drop is AE decay 19.3 -> 13.6 ms at 23.8-24.0 s |
| Why front STFT did nothing | learning paused | front AFR > `stft_maxAfr` 20 -> state 6; front STFT frozen at +0.3 % |
| Per-cylinder fuelTrims | no effect on this firmware | (m2/bank2)/(m1/bank1) = ve2value/Rear VE, median log error 0.0003; fuelTrims2 holds -13..-21 % at 84-100 kPa |
| Event 3 rear lean (1.3-2.0, normal rear spark) | real fuelling problem | VE notch 85-89 at 2000-2250 rpm / 95-100 kPa (107-118 at 2500-2750) + power-cell STFT -15 % carried from 3200 rpm + AE ending at 31.08 s |
| Knock retard 2.4-2.95 deg | false knock | all 39 knock counts are the front channel (incl. closed-throttle coast); front sensor 2-7 dB louder than rear everywhere; shared `knockBaseNoise` |

Key findings and why:
- SPKDUR floor = no normal in-chamber arc. Per the MC33810 datasheet SPKDUR ends when the
  collector falls below VPWR+5.5 V; a no-breakdown ring-down or an external low-burn-voltage
  path (tower-to-tower, lead-to-lead, flashover) both give a short, repeatable pulse. The
  driver flags only < 0.150 ms, so `ignitorDiagnostic` stayed OK. Onset/exit has hysteresis
  (on at instant MAP ~91-102, off below ~80 kPa) and starts at lower MAP where timing is
  latest (6-7 deg).
- M8 has two plugs per cylinder from one coil half (4 HV towers, 3-pin Front/12V/Rear
  connector); series firing through the head is inferred, not documented. Plug HD 6R10,
  gap 0.031-0.035 in (2017 manual, via forum quote). SE135 is 10.7:1 or 11.6:1 depending on
  build, so voltage demand is at the top of the M8 range.
- `Warning: last` 352 at log start is a key-on artefact: `sparkDuration` is 0 before the first
  spark and SensorChecker runs whenever the key is on, so it is not evidence.
- My first decoder computed raw*scale + transform; MLG is (raw + transform)*scale. Only
  STFT/LTFT and dwell deviation are affected (1 point). KnockTune's `mlg.py` has the same
  formula (its "STFT centred on 99" was this).
- Other tune notes: rear VE at 3000-3750 rpm / 95-100 kPa is 10-23 % rich (rear pegged 0.65 at
  3700 rpm, the source of the -16 % power-cell STFT); power cell +/-20 %, 0.5 s, fixed-rate;
  `ltft_timeConstant3` 1 s with a +/-8-12 % sawtooth stored in the 95 kPa LTFT row; idle so rich
  both STFT sit at the -10 % clamp; WOT timing 5-10 deg at 1750-2750 rpm; the Lua script has a
  stray `" "..toHexString(arr[index])` fragment at line 14, so the gear-position torque-reduction
  script never loads (tick counter 0).

Validation: every number above was reproduced by at least two independent analyses (mine plus
workflow agents); chart of both pulls sent to Ben. No hardware check yet; tune not modified.

Open follow-ups: Ben to inspect/swap front plugs, leads, boots and coil half, then re-log a
5th-gear roll-on from ~2200 rpm (pass: `Spark duration 2` >= ~0.35 ms above 95 kPa and front
lambda tracking the rear). After that: knock threshold / front knock sensor, STFT power cell,
VE notch and rich 3000-3750 rpm rear cells, zero the dead fuelTrims tables, Lua script fix.
Possible firmware work: suppress the key-on P0351/P0352 artefact and flag short SPKDUR at load.

## 2026-11-04 - Air shifter: solenoid test button; release-after-shift confirmed

What: Added a solenoid test to air-shifter.lua and documented how the air is released
after a shift.

| File | Change |
|------|--------|
| firmware/controllers/lua/examples/air-shifter.lua | handleTest(): TS Lua Button #1, engine off only, one 150 ms pulse, gauge 3 = 7 |
| firmware/controllers/lua/examples/air-shifter.md | "Solenoid test button" section, valve/venting note, state 7, glitch delay ~65 ms |
| Claude doc "Air Shifter Setup - Milwaukee-Eight" | test step in Step 1, checklist item, venting note |

Owner decisions: trigger = TunerStudio Lua Buttons -> Lua Button #1; engine off only
(RPM < 1); one 150 ms pulse, no cut requested; NO minimum solenoid-off time between
shifts (auto-shifts are 0.8-1.0 s apart at WOT in simulation; the optional handlebar
button can re-fire 24 ms after a release, BUTTON_INPUT is nil by default).

Findings:
- Release: release() sets the solenoid output to 0 within one Lua tick (0-4.9 ms) of the
  ECU cut ending, and on every fault, disable and the 0.5 s hard limit. Venting is the
  valve's job: a 3-way (3/2) NC valve with exhaust and a spring-return cylinder.
- TS shows Lua Buttons #1-#10 but bench_test.cpp handleBenchCategory() counts only
  LUA_COMMAND_1..4 (Lima and Kansas): buttons #5-#10 do nothing.
- The built-in "Lua Out #N" test fires 4 ms pulses (doRunBenchTestLuaOutput), too short to
  confirm a solenoid, hence the script-driven test.
- While testing, the hard limit is TEST_PULSE_S + 50 ms, so a Lua error mid-pulse still
  ends it at ~200 ms; a test started while disabled or locked out returns to that state.

Validation: luac 5.5 syntax/globals clean (getTsButtonCount is the one new global),
airShiftTick 56 upvalues, 19.9 KB (20.4 KB CRLF). Rebuilt LuaJIT harness (the 2026-10-19
v5 harness was lost with its scratchpad): 148/148 scenarios incl. a 62-scenario regression
identical to the previous version and 300-run fuzz with 0 invariant violations. No bench
or bike test.

Open follow-ups: confirm the bike's valve is a 3-way with exhaust; bench-measure vent +
return time if the handlebar button is ever enabled.

## 2026-11-04 - Air shifter: first ride log, no shift fired (investigation)

What: Customer log 2026-11-04_19.45.38.mlg (+ CurrentTune.msq, both in
Downloads\airshift\) - air shifter never fired. The tune's script is byte-identical to
the repo air-shifter.lua; solenoid on luaOutputPins1 = Aux Out Boost1 (boost control
disabled, boostControlPin NONE - no conflict).

Root cause: airShiftMinApp = 15. readSettings() requires minApp > LIFT_APP (20), so the
script was OFF the whole ride: Lua gauge 3 = 1 (idle) until t = 83.9 s with the engine
off, then 0 for the rest of the log (the setting is read live, no Burn needed). The only
signal was a one-time console print ("DISABLED - airShiftMinApp must be above 20").
Missed shift points: 3rd gear at 240.4 s (55 % grip) and 268.6 s (WOT, run on to
6524 rpm). The ECU side was ready: isRpm/isAppConditionSatisfied = 1, CLT 61-72 C.

Second problem (would have broken it once enabled): GearVoltLow/High windows are
centred on the points BETWEEN gears, not on the gears. Logged plateaus (stock 6-speed):
1st 0.482, N 0.879, 2nd 1.269, 3rd 2.047, 4th 2.849 V (5th/6th not reached). Tune
windows 0.576-1.221 / 1.367-2.051 / 2.197-2.839 / 2.979-3.607 / 3.748-4.408 / 5.2-5.2
read N as 1st, 3rd as 2nd, 2nd and 4th as no gear, and gear 6 is empty. Also
airShiftMinKph = 0 (neutral guard off - with N read as 1st a free rev could fire).

Replay (tune script unmodified in LuaJIT, inputs = logged rpm/grip/CLT/speed/ECU gear and
Lua gauge 1 volts, ECU cut port with 100 ms cell):
| Case | Result |
|------|--------|
| tune as-is | OFF all 279 s, prints the minApp DISABLED line - matches the log |
| minApp 50, tune windows | fires at 3901 / 3884 rpm in 3rd as "gear 2", landing wanted in window 3 -> fault 2 lockout each time |
| minApp 50, windows on plateaus +/-0.15 V, minKph 10 | fires at 3901 / 3884 rpm as gear 3, cut confirms in 5 ms, solenoid off with the cut |
(The log has no real air shift, so every replayed fire ends in fault 2 - expected.)

Recommended tune values: GearVoltLow/High at X = 1..6: 0.33-0.63, 1.12-1.42,
1.90-2.20, 2.70-3.00, 3.51-3.81, 4.28-4.58 (5th/6th from the guide until logged);
airShiftMinApp > 20 (50 for part-throttle testing, 90 racing); airShiftMinKph 10;
airShiftMaxMs 350 until a logged shift shows the drum time. Fire point is
4000 - 150 = 3850 rpm in gears 1-5 (testing value?).

Open follow-ups: make a settings-disabled script visible in the log (owner to decide);
log 5th/6th plateaus; first logged real shift to confirm landing time.
Tools: scratchpad airshift-log (mlgread.py block-walking MLG reader, replay.lua +
run_replay.py).

## 2026-11-04 - Air shifter: customer fix guide for the first ride log

What: Wrote `C:\Users\impac\Downloads\airshift\air-shifter-fix.md` (next to the log, not in
the repo): the two tune problems from the previous entry, the change order, pre-ride
checks, a first test-ride plan and a gauge/fault troubleshooting table.

Correction to the previous entry: the bike runs **Kansas** firmware, not Lima - tune and
.mlg signature `rusEFI lts-25kansas.2026.08.02.hd81.1976225537`. On Kansas (template at
c7cff21645) the Shift Torque Reduction dialogs sit directly under Advanced (no "Torque
Control" group, that is Lima-only) and there is NO TunerStudio field for
limitTorqueReductionTime (console get/set only). The Lua / Lua Calibrations menus,
Lua Button #1 and getTsButtonCount work there (the log shows full script ticks).

Key decisions in the guide:
- Change order: windows first, then airShiftMinKph, airShiftMinApp LAST - airShiftEnable
  is already 1, so raising minApp above 20 makes the shifter live immediately (settings
  apply on the TS write, not on Burn).
- First test ride with Script Curve #6 X = 1 set to 0: with a 3,850 rpm 1st-gear fire
  point the 1-2 shift would fire the moment the rear wheel reads 10 km/h (~760 rpm in
  1st) with a slipping clutch. Burnouts: speed = rear wheel, so set airShiftEnable 0.
- Solenoid test with the air supply OFF - neutral does not stop a stroke (stock 1-N-2 box
  goes toward 2nd).

Validation: workflow fact-check (4 checkers: script behaviour, log numbers, tune values
+ TS menu paths against the Kansas template, reader/safety critic; one skeptic per
reported problem): 26 reported, 22 confirmed and applied, 4 refuted. Log re-check: every
steady in-gear sample sits inside the new +/-0.15 V windows and no shift transit enters a
wrong window; pull-2 peak is 6,537 rpm (earlier entry said 6,524); the fire RPM was edited
live in the log (gauge 4: 4,250 -> 2,050 at 164.5 s -> 3,850 at 253.2 s).

Open follow-ups: the guide's 5th/6th windows are estimates; script-side visibility of a
settings-disabled state still awaits the owner's decision.

## 2026-11-05 - Air shifter: handoff bundle for moving to another PC

What: `C:\Users\impac\Downloads\air-shifter-handoff\` (+ `air-shifter-handoff.zip`, 9.6 MB):
HANDOFF.md, `repo/air-shifter-work.patch` (git diff HEAD of the 6 touched files) + plain
copies, a separate patch for the other session's uncommitted misc/tooth_log_converter work,
the customer log zip + fix guide, the sim harness and log-replay tools (out of the session
scratchpad, which gets wiped), and the Claude memory notes.

Validation: both patches `git apply --check` against a temporary index of HEAD (e22f87a029);
a gap-check agent also applied it to upstream tip e2fecff7ae. The harness run from the bundle
gives 148/148. The gap check found 11 problems, all fixed. The worst: the commit recipe would
have swept the other session's staged teeth2sal files into the commit (now
`git commit -- <paths>`). Also fixed in the customer fix guide: gauge 5 resets to 0 when a
shift lands, it does not "stay".

Nothing committed or pushed (owner's call).

## 2026-11-13 - Tune Analyze: proposal + Python proof of concept for VE auto-correction on the Impact ECU

Request (owner, 2026-11-12): look at TunerStudio's "tune analyze live", propose the same
feature for the new tuner, specific to the Impact ECU on Milwaukee-Eight engines (separate
front and rear VE tables, "reversion is a huge issue"), build a Python app with a
professional GUI that takes Impact ECU logs plus the tune so the idea can be validated, and
give 15-20 improvement suggestions. No firmware or Java code was changed.

What exists now:

| Item | Where |
|------|-------|
| Proposal (TunerStudio comparison, ECU facts, method, reversion, front vs rear, tuner integration, 20 suggestions, 14 decisions, phases) | Claude doc https://claude.ai/artifact/HQaqttgtjNQ1yZNj2eGu3H |
| Engine: log reader, tune reader/patcher, per-sample evidence, per-cell statistics, decisions, fills, explanations, exports | `misc/tune_analyze/ta/` |
| Desktop app (PySide6): table views, cell inspector, slice / cycle / replay / data-use panels, settings, export, sessions | `misc/tune_analyze/ta_gui/`, `tune_analyze_gui.py` |
| Command line | `misc/tune_analyze/tune_analyze.py` |
| Tests: synthetic engines of known truth + cases taken from real files | `misc/tune_analyze/tests/` |
| How it works, what the logs must contain | `misc/tune_analyze/readme.md` |

Method in one paragraph: for the fuel injected at time t, K = lambda(t + delay) x trim(t) x
enrichment(t) / target(t), referred to the loaded tune through the logged VE; new VE = old x
K. A sample counts only when nothing else explains a lambda error (gates: engine stopped,
wideband not ready, fuel cut, acceleration enrichment / wall film, warm-up, operating point
or throttle moving, sensor saturated, far-lean reading). Everything is weighed in seconds of
data. Per table node: median K, noise, lean bursts, far-lean time, passes, and the swing of
the reading once per engine cycle (from `Sync: TDC Engine Phase`), which is the measured
signature of reversion. A cell is believed only if its readings are steady; flagged cells
are filled from trusted neighbours inside what their own readings allow.

Key decisions and why:

| Decision | Why |
|----------|-----|
| Recognise reversion by the once-per-cycle swing of lambda, not by a load/RPM zone | measured on the reference logs: +/-5 to 7 % rear and +/-3 to 4 % front at closed throttle, under 1.2 % under power; works at any log rate because every record carries its engine phase |
| Reading = the record nearest to t + delay, as logged | interpolating between records understated noise by 7 % at 100 records/s and 25 % at 15 |
| Seconds per sample from the local logging rate (rolling median of 9 steps) | TunerStudio polls faster with the engine off; one global median cut the weight of the ride to 23 % |
| Thin data: under 1.5 s, or one pass under 2.5 s, moves by half | before, 27 % of "trusted" cells in 8 real sets had under 1 s or a single pass |
| Cylinder comparison only in cells with >= 70 % closed-throttle data; normal relation from cells under power; no verdict with fewer than 4 such cells | under power the tables of real tunes differ by more than any sensible limit (79 % of 238 tunes had > 10 % of riding cells beyond 12 %); a baseline taken from closed-throttle cells blamed the healthy cylinder |
| A "cylinders disagree" cell never gains fuel but may lose it | a fooled sensor errs lean, so the mixture is at least as rich as it reads |
| A "does not fit its neighbours" cell is moved toward the surface only as far as its own steady readings ask | the unbounded fill moved real cells up to 36 % against their own readings |
| Largest change is the same percent both ways (30 %), fills included, and cells that hit it are reported | the log-space clip gave +30 / -23.1 % and said nothing |
| Far-lean time is the share of ALL time in the cell with lambda > 1.6; limit 2 % | the gate window around each far-lean record overcounted 5-9x (1.3 % true read as 12 %) |
| Closed throttle from the ECU's idle flags, else grip position < `idlePidDeactivationTpsThreshold` | the flags are noise in SD-card logs (see below); the grip rule matches good flags on 96 % of closed-throttle records |
| Tune is patched as text, only inside `veTable` / `ve2Table` | the saved file stays byte-identical elsewhere; the original is never overwritten |

Validation:
- `python -m pytest tests -q` in `misc/tune_analyze`: 99 passed (synthetic engines with a
  known answer at 15 and 100 records/s, contamination cases, file edge cases, the window
  driven off screen).
- Reference set (`Travis New.msq`, `impact log.mlg` 15 records/s, `impact log 2.mlg` 101
  records/s, 686 s recorded): usable 283 s rear / 272 s front. Rear: 38 cells change
  (-12.6 to +0.1 %), 2 trusted, 13 thin, 15 swinging with the cycle, 7 noisy, 7 cylinders
  disagree. Front: 41 cells change (-11.6 to +2.7 %), 12 trusted, 16 thin, 7 swinging, 6
  noisy. Swing in the flagged cells 2.4-7.0 % rear, 2.2-4.8 % front; powered cells <= 1.2 %.
- Kansas dyno session of 2026-08-16 (`firmware-testing/lts-26kansas`, before/after tunes of
  one TunerStudio VE Analyze run): TunerStudio changed 226 rear cells by -34..+116 %; the
  analyzer uses 43 of 295 s and changes 14 rear cells, all downward (largest -21.4 %).
- Three regression sweeps of the command line over 409 distinct logs found on this PC, each
  with its own tune (383 analysed, 26 refused with a clear message): no crash, no
  non-finite or non-positive recommendation; logs up to 1.2 GB in about 3 s at 1.5 GB peak.
- Review. A first multi-agent review died when usage credits ran out, before any reviewer
  reported. Their scratch folders held the scripts and outputs they had produced, and
  reading those recovered the defects below; all are fixed and covered by tests. A second
  review of the fixed code (four reviewers writing findings to disk as they go, then a
  skeptic re-running each finding) was started after that.

Defects recovered from the first review and fixed (grouped):

| Layer | Defect -> fix |
|-------|---------------|
| Log reader | SD-card logs timed by `outputRequestPeriod` (a polling laptop's clock) -> ECU `Time` channel; pre-allocated SD tails (zeros, older data) kept as records -> dropped; many torn records cut a log into edge-only pieces -> forward-filled, never used as samples; file ending inside its header raised struct.error -> clean error; logs under 4 records/s were all "pauses" -> pause threshold follows the rate; the same recording under two names counted twice -> fingerprint |
| Tune reader | `<constant name="x"/>` swallowed the next constant (2,724 constants lost across the fleet's files; of those the app reads only `vehicleName`, for display); empty `vehicleName` refused the tune; all-zero `ve2Table` and zero cells gave NaN; psi load bins put every sample on the top row; target table divided by 14.7 because its units attribute named both units; a .mlg given as the tune was parsed as one and "saved" as a 200 MB file |
| Channels | loose patterns bound `veBlendYAxis 1` as the load axis and `Ign: CLT correction` (degrees) as a fuel multiplier -> anchored |
| Evidence | lambda exactly 0 labelled "too rich"; far-lean share 5-9x too high; one global seconds-per-sample; interpolated readings (noise understated); VE blends counted as table error; trims not following `cylinderBankSelect`; `step_load` setting without effect below 12 kPa |
| Decisions | "thin" unreachable; clip +30 / -23.1 % and unreported; cylinder comparison flagging cells under power and taking its baseline from contaminated cells; suspect cells held even when reading rich; "does not fit" cells filled against their own readings; fills beyond the largest change; shape test comparing thinned corrections |
| Words and app | explanations ignoring the user's override; "Fill" and "Mirror" giving other values than the inspector named; usable seconds taken from the rear only; selection surviving a tune of another size (IndexError on every later action); session with a missing log loading silently; Export disabled in an empty window although it holds "Open session"; Enter in Settings toggling "Advanced"; exports during a replay taking the full result while the screen showed a prefix; window minimum 1,576 px -> 1,379 px |
| Command line | traceback on `--set x=4,5`, methods accepted as settings, `--out` on an existing file |

Findings outside the app:
- Firmware bug (upstream code, not touched): SD-card logs record garbage for the bit
  channels of engine modules. `console/binary_mlg_log/mlg_field.h` stores the address of the
  whole object and adds the bits-block offset; `IdleController` keeps `idle_state_s` behind
  two vtable pointers, so the bits come out of the float `baseIdlePosition`. Proof on two SD
  logs: every idle bit channel equals the same-numbered bit of `idle: base value` in
  98.5-99.96 % of records (about 50 % in a TunerStudio log). `Idle: coasting` and
  `Idle: idling` are therefore useless in SD logs. Other polymorphic owners in
  `log_fields_generated.h` (boost, fans, knock, launch, prime, lambda monitor) are suspect.
- Rear vs front tables across 229 distinct MAP-based tunes: rear over front +3.2 % under
  power, +5.6 % at idle, 0.0 % on decel; idle relative to power beyond +25 % in 2 % of tunes.
  The reference tune's rear idle cells sit 28-51 % above the front.
- TunerStudio VE Analyze facts and the other log-reading knowledge are in CLAUDE.md
  ("VE auto-correction from hd81 logs").

Open follow-ups:
- The proposal document still carries the numbers and rule descriptions from before the
  review (first paragraph, reversion section, app section, front-vs-rear section). It can only
  be edited through the Claude Docs connector, which was not attached to this session.
- Owner decisions not yet taken: the 14 in the proposal, plus the defaults introduced by the
  review (thin 1.5 s / 2.5 s / half, closed-throttle share 70 %, split limit 12 %, noise
  limit 5.0 %, far-lean limit 2 %).
- Not verified: nothing was run on an engine; the swing signature is measured on one bike
  (two logs); the grip-position rule for SD logs was checked on two SD logs; the app was
  looked at on one screen (2560 x 1600 at 150 %).
- SD-logger bit-channel bug: worth its own fix and unit test in firmware.

Nothing committed or pushed (owner's call). `misc/tune_analyze` is staged.

## 2026-11-13 - Tune Analyze: second review, final check, and what they changed

Continues the entry above (same request, same day). The proof of concept in
`misc/tune_analyze` was reviewed a second time and then checked once more after the fixes.
No firmware or Java code was touched by this part.

How the work ran:

| Step | Who | Result |
|------|-----|--------|
| Second review of the fixed code | 4 reviewers (files, evidence, decisions, app), findings written to disk; one skeptic re-ran each finding | 43 findings: 38 confirmed, 3 refuted, 2 left as judgement calls |
| Fixes, files and decisions layers | lead | 47 tests, each failing on the unfixed code apart from 5 control cases |
| Fixes, evidence layer and desktop app | 2 fix agents on private copies, each re-run by an independent checker | 4 evidence items, 20 app items; merged without conflict (disjoint files) |
| Final check of the merged code | 4 skeptics re-ran all 43 and attacked the new rules | 38 fixed, 4 partly, 1 unchanged (the refuted one); 33 new points: 3 critical, 11 major, 19 minor |
| Second opinions on the final check | 12 planned, 3 ran (all three confirmed), 9 died: "out of usage credits" | the rest judged by the lead, each fix re-run with the skeptic's own script |
| Fixes after the final check | lead | 24 of the 33 fixed, 15 more tests; 9 left open (below) |

What changed in behaviour (the rules a tuner will notice):

| Area | Before -> now |
|------|---------------|
| Flagged cell, fill | clipped INTO the bracket rich edge..median of its own readings -> moves only where the neighbours' fill and its own readings point the same way, by the smaller of the two: gains at most what the rich edge asks, loses at most what the median asks (at its confidence share), never crosses the tune's value |
| Noisy cell that the cylinder comparison also marks | got fuel up to its rich edge -> never gains fuel |
| "Does not fit its neighbours" | compared thinned corrections, flagged rows/columns/blocks -> compares readings; a reading shared by 2+ neighbours is believed, except a lean stripe one cell wide at closed throttle |
| Thin data | under 1.5 s, or one pass under 2.5 s -> also when the engine was never at the node itself for 0.6 s (all data taken beside it) |
| Closed throttle | ECU flags, else grip -> grip (or believed flag) AND throttle plate within 3 points of its rest; running that neither flag claims with grip and plate at rest counts too |
| Passes | a gap in usable data started a new pass -> a pass ends when the ENGINE left the node for more than 1.5 s |
| Largest change (30 %) | fills, mirrors by hand and blending could exceed it -> nothing does |
| One VE table for both cylinders ("Single Table") | table corrected from the rear wideband alone -> each cylinder judged against the one table; where both have readings the table follows the one needing more fuel, where one has, that one; ve2Table untouched; Front view read-only |
| Same recording | identical files only -> also a copy of the beginning (taken while TunerStudio was still writing) |
| Same ride in two recordings (laptop + SD) | counted twice -> counted once: ECU clock (`Uptime`) plus serial, calendar clock (if set and constant), injection counter; per power-on inside a log; only the seconds both hold |
| VE blends | taken out only when the loaded table matched the ECU's to 0.5 VE -> decided by how the logged VE moves with the blend; tables 1 to 4 |
| App | "Clear logs" kept choices and a tune taken from a log; "Show the full result" did not redraw; notes cut after three; share slider keyboard steps not applied -> all fixed (20 + 6 items) |

Key decisions and why:

| Decision | Why |
|----------|-----|
| A flagged cell's readings only hold a fill back | the old bracket put fuel into 392 real cells (301 at closed throttle) whose readings were all lean and noisy, against neighbours asking for none, and took 4-7 % out of honest-but-rough cells on a table bump; the owner's own complaint is false-lean readings at low flow |
| Plate margin 3 points, rest = median TPS at idle or 2nd percentile | fuel cut never occurs with the plate more than 3 above rest (0 of 77 s); the band +3..+5 is light cruise (road speed held 53-73 % of the time); the 10th percentile sits in the cruise on all four real cruise-only logs |
| Blend decided from the slope with the table part fitted out | the plain slope falls below 0.5 as soon as the loaded tune was edited on the blended columns |
| Bank numbers taken as written when they are 1 or 2 | the May 2025 tune that holds 2 and 3 really ran its rear on bank 2: pulse width = 0.638 ms + 0.244 ms/mg x running fuel whatever bank 1's trim did (a first "fix" to own-bank trims was reverted on that evidence) |
| "Clear logs" drops cell choices | a left-over "Use the readings" put +8 % on a reversion reading of the next ride |
| Not changed, left to the owner | a lean zone two rows deep at closed throttle read alike and steadily by both sensors is answered with fuel (nothing in a log tells it from a tune that is lean there); a pair of like-reading cells still counts as standing alone |

Validation:
- `python -m pytest tests -q` in `misc/tune_analyze`: 251 passed (99 before this entry; 152
  new). Of the second review's 130 new tests, 121 fail on the code the review looked at; the
  others are control cases (7) or need functions that code does not have.
- Reference set (`Travis New.msq` + the two impact logs): usable 283 s rear / 272 s front.
  Rear: 24 cells change (-6.2 to +0.1 %), 2 trusted, 13 thin, 15 swinging, 7 noisy, 7
  cylinders disagree. Front: 35 cells change (-10.2 to +2.7 %), 11 trusted, 17 thin, 7
  swinging, 6 noisy. (Before the final check's fill rule: rear 38 cells, -12.6 %.)
- Kansas dyno session of 2026-08-16: TunerStudio changed 226 rear cells by -34..+116 %; the
  analyzer changes 14 rear cells, all downward, largest -10.7 % (was -21.4 %).
- Sweeps of the command line over the 409 distinct logs, each with its own tune, after the
  merge (sweep7) and after the fill rule (sweep8): 383 analysed, 26 refused with a clear
  message, no crash, no non-finite value; statuses identical between the two, 875 fewer
  flagged cells move.
- Same-ride check on real data: 378 logs with an ECU clock (380 power-ons, 2 logs span more
  than one), 72,003 pairs of power-ons, 9,744 with clocks overlapping by 20 s or more: 1
  match, the known partial copy.
- The skeptics' own scripts for the two critical findings, re-run on the fixed code: fuel
  added on the false-lean jumpy reading +0.0 % (was up to +15.2 %); the honest rough cell on a
  bump stays at 79.5 (was -3.9 to -6.8 %).
- Review notes for the owner (what changed against the proposal, open decisions, what was not
  checked): https://claude.ai/artifact/KNUdDkxnajaGQxDXx2k1Xr

Findings outside the app:
- Cruise control: the grip is at rest and `Idle: coasting` is set while the engine pulls (one
  TunerStudio log: 24 s at steady road speed, flag 100 %).
- `black-117\2025.05.10-nice-AFR-and-start\perfect2.mlg`: tune with `cylinderBankSelect` 2
  and 3; bank 1's trim winds to -20 % and reaches no injector, bank 2's stays 0 behind a dead
  front sensor. That rear cylinder ran without closed loop.
- The SD-logger bit-channel bug reaches further than the idle flags (see the next entry).
- Durable log-reading facts are in CLAUDE.md ("VE auto-correction from hd81 logs").

Open follow-ups:
- 9 points of the final check are not fixed: two limits of the same-ride check (no `Uptime`
  channel; two short idle-only recordings with an unset calendar clock can be merged), the
  reach of the closed-throttle lean exception and the pair rule (owner's call, above), the
  wording of a fill carried from one side, a pass split at the edge of a stretch recorded
  twice, a few leftover phrases, blending into a cell where the wideband was pegged rich
  (blending is off by default), and the status mark covering the sign of five-character
  numbers at the smallest window size.
- Not independently reviewed: everything fixed after the final check (the second-opinion
  agents died for lack of credits).
- Still not done: any run on an engine; a swing measurement on a second bike; a real laptop
  + SD pair of one ride; a single-table tune with two working widebands; an acting VE blend.
- Question for whoever has the hd81 source: is `ve2value` computed after the VE blend tables?
- Solving all table nodes jointly would remove the neighbour-attribution effect that
  "data taken beside a cell is thin" only softens.
- The proposal document itself is still the pre-review text; the review-notes page above is
  the current statement.

Nothing committed or pushed (owner's call). `misc/tune_analyze` is staged.

## 2026-11-13 - SD-card log: bit channels of seven owners were read from the wrong address (fix, not yet compiled)

Request (owner, 2026-11-13, from the follow-up of the Tune Analyze work): "Fix SD-log bit
channels read from wrong address".

Root cause. A bit has no address, so `MLG::Entries::Field` (`mlg_field.h`) describes a bit
channel as "object address + byte offset of the 32-bit bits block + bit number". The offset
comes from the code generator and is counted from the first byte of the generated live data
struct (`idle_state_s`, `fan_control_s`, ...). The generated list
(`log_fields_generated.h`) passed the OWNER object and the constructor took its address. A
class with virtual functions keeps its struct behind its vtable pointer(s) (4 bytes each on
the ECU), so for such owners every bit was read 4 or 8 bytes early. TunerStudio's path
(`live_data.cpp`, `getLiveData<T>`) converts owner to struct pointers and was always right.

| Owner (LiveData.yaml expression) | Class shape | Struct at (ECU) | Bit channels read wrong |
|----------------------------------|-------------|-----------------|-------------------------|
| `engine->module<IdleController>().unmock()` | `IIdleController, EngineModule, idle_state_s` | +8 | 15 |
| `*engine->module<FanControl1>()`, `FanControl2` | `EngineModule, fan_control_s` | +4 | 10 + 10 |
| `*engine->module<BoostController>()` | `EngineModule, boost_control_s, ClosedLoopController<>` | +4 | 11 |
| `*engine->module<KnockController>()` | `EngineModule, knock_controller_s` | +4 | 2 |
| `*engine->module<PrimeController>()` | `EngineModule, prime_injection_s` | +4 | 1 |
| `engine->fuelComputer` | `IFuelComputer : fuel_computer_s`, virtual functions | +4 | 1 (`injectorHwIssue`) |
| `engine->lambdaMonitor` | `LambdaMonitorBase : lambda_monitor_s`, virtual functions | +4 | 2 |

52 of the 168 bit channels. Always right: `outputChannels`, `engineState`, `ignitionState`,
`launchController`, `shiftTorqueReductionController`, `triggerCentral`, `dc_motors` (no
vtable pointer in front of the struct; 108 bits) and `trigger_state_primary` / ETB (already
handed over as the struct; 8 bits). The earlier report entry named "launch" among the
suspects: it is not affected. Scalar channels are addressed through the member itself and
were never affected.

Evidence on real logs (4 SD-card logs against 4 TunerStudio logs, `sdbits_real.py`):
`lambdaCurrentlyGood` is set in 0.0 % of SD records and 100.0 % of TunerStudio records (the
bits block starts the struct, so the SD logger read bits 0 and 1 of a vtable pointer, which
are clear); the nine fan1 flags never change within an SD file and show impossible
combinations ("Engine stopped" 100 % while running), a different constant per firmware
build; idle flags ~50 % set with thousands of flips (bits of the float `idle: base value`).

Change inventory (working tree, nothing committed):

| File | Change |
|------|--------|
| `java_tools/configuration_definition_base/.../output/SdCardFieldsContent.java` | a bit line hands over the struct: `{static_cast<const idle_state_s&>(owner), 12, 3, ...}` (`getBitOwner`; struct name = `structure.getName()` of the entry's top-level struct; `*owner` for `isPtr` entries) |
| `firmware/console/binary_mlg_log/mlg_field.h` | bit constructor: `static_assert(std::is_standard_layout_v<TValue>)` with a comment on the contract; `#include <type_traits>` |
| `unit_tests/tests/binary_log/test_bit_logger_field.cpp` | `BitLoggerField.bitOfStructBehindVtablePointers` (a struct behind two vtable pointers, real `idle_state_s`); `BinaryLogBitFields.bitsOfEngineModulesAreReadFromTheirOwnStruct` (flips 11 real bits of lambda monitor, fuel computer, fan 1/2, knock, prime, boost plus two control bits and reads each back through the real generated list); static_asserts that the guard refuses every real vtable owner (IdleController included) and accepts the structs |
| `java_tools/configuration_definition/.../SdCardFieldsGeneratorTest.java` | expectations updated; new `bitOfPointerOwner` |
| `java_tools/configuration_definition_base/.../LiveDataProcessorTest.java` | expectations updated |
| `java_tools/version/.../UiVersion.java` | `CONSOLE_VERSION` 20261113 (rule for Java changes) |
| `docs/AI/sd_card_logging.md`, `CLAUDE.md`, `misc/tune_analyze/readme.md` | how a field finds its value; which channels of which firmware builds are garbage; stale generated header symptom and recovery |
| `firmware/console/binary/generated/log_fields_generated.h` | NOT touched (generated; the build rewrites it: 168 bit lines change, nothing else) |

Key decisions and why:

| Decision | Why |
|----------|-----|
| Fix in the generator (cast to the struct), not by computing a base offset in `mlg_field.h` | the compiler does the base-class adjustment, as it already does in `live_data.cpp`; works under consteval / constinit because it is a non-virtual derived-to-base reference conversion |
| `static_assert(is_standard_layout)` on the bit constructor | for a standard-layout type, and only for one, offsets from the object's first byte are the offsets of its data struct; an owner handed over without the cast now stops the compiler instead of logging garbage |
| Checked-in generated header left alone | repo rule; `.docsenums-sentinel` depends on the generator jar and `$(OBJS)` on the sentinel, so every build regenerates before compiling |

Validation - what could and could not be done on this PC:
- No C or C++ compiler, no make, no WSL, no Gradle cache: the firmware, the simulator, the
  C++ unit tests and the Java tests were NOT built or run.
- The mechanism was checked with a reduced generic model (`fw_check/model.cpp` in the
  session scratchpad) on a public compile service: x86-64 GCC 13.2 / 14.2, Clang 19, MSVC
  latest, MinGW GCC 14.3 (compiled and run), bare-metal ARM GCC 14.2 for Cortex-M7 (compiled;
  addresses read from the assembly). With the cast: consteval + constinit compiles, 0 of 20
  bit reads wrong, ARM field addresses move by +8 / +4 / +4 / +0 / +0 for the five owner
  shapes. Without cast and guard: 6 of 20 wrong. Without cast, with guard: does not compile
  (GCC, ARM GCC, MSVC). The unit-test flavour (addresses against a null engine pointer,
  corrected when read) reads right on all five compilers.
- Independent review by four readers (C++ call sites, Java generator, C++ tests, same defect
  elsewhere): all "sound", no breaking finding. One re-implemented the generator in Python:
  it reproduces the checked-in field list byte for byte in the old form and, in the new
  form, exactly the 168 expected bit lines; all Java tests are predicted to pass, the new one
  line by line. All 18 owner expressions were checked against their class declarations
  (public, unambiguous, non-virtual bases); all 45 generated structs are standard-layout; no
  other reader of live data (TunerStudio fragments, Lua lookup, CAN, unit-test logger, Java
  console) has the defect.

Open follow-ups:
- Build and run on a machine with a toolchain: one firmware board, the SIMULATOR (it builds
  the field list with consteval / constinit like the firmware; the macros switch on
  `EFI_UNIT_TEST` only) and `unit_tests` (`./test.sh BitLoggerField`,
  `./test.sh BinaryLogBitFields`), plus the Java tests of `configuration_definition` and
  `configuration_definition_base`.
- hd81 (private board code, not on this PC): if one of its extra LiveData entries names a
  bit owner that is neither the struct nor publicly derived from it, the build now stops in
  `log_fields_generated.h` on the `static_cast`; make that entry's `constexpr` name the struct.
- A stale checked-in `log_fields_generated.h` with a fresh sentinel no longer compiles
  (recovery in CLAUDE.md, generated-files paragraph).
- SD logs written by firmware built before this fix keep their garbage: tools must go by the
  firmware version in the log. Tune Analyze already distrusts such flags (it checks them
  against grip and throttle plate).

Nothing committed or pushed (owner's call).

## 2026-11-13 - SD-card bit fix: the Java side compiled and run on this PC after all (C++ side still not)

Follow-up to the entry above, which says the Java tests were not built or run. They now have been, without
Gradle and without downloading anything.

How. The JDK that is installed (25.0.4) has `javac`. With `-sourcepath` over the source roots of the modules the
generator needs (`configuration_definition_base` main + testFixtures + test, `configuration_definition` main +
test, `inifile`, `enum_to_string`, `enum_generator`, `logging`, `logging-api`, `shared_io`, `version`,
`trigger-image`, `msq-file`) it compiles exactly the classes the two tests reach: 198 classes, no error. Classes
went to the session scratchpad (`fw_check/java`), never into the repository. The libraries that are not on this
PC were replaced by hand-written stand-ins:

| Library | Stand-in |
|---------|----------|
| JUnit (`@Test`, `Assertions`, `Executable`) | same meaning, AssertionError on failure; a 40-line runner calls every `@Test` method on a fresh instance |
| JetBrains annotations, jsr305 | empty annotations |
| exp4j, json-simple, java-diff-utils | throw an Error when CALLED (an Error, so no `catch (Exception e)` can swallow it); the runs never hit one, so the generator path does not use them |
| SnakeYAML | a real parser for the subset `LiveData.yaml` uses (one top-level key, a block sequence of flat mappings, plain / quoted scalars, true / false, one-line flow sequences); anything else stops the run |

Results:

| Run | Outcome |
|-----|---------|
| changed generator + changed tests (`SdCardFieldsGeneratorTest`, `LiveDataProcessorTest`) | 7 of 7 pass (`bitOfPointerOwner` included) |
| generator of HEAD + tests of HEAD (control: is the harness faithful?) | 6 of 6 pass |
| generator of HEAD + changed tests (control: do the tests notice?) | 4 fail, each on its bit lines only (`{test->reference, 4, 0, ...}` where `{static_cast<const output_channels_s&>(test->reference), 4, 0, ...}` is expected); the 3 tests without bits pass |
| generator of HEAD over the real `firmware/integration/LiveData.yaml` (39 entries; all writes kept in memory) | `log_fields_generated.h` equal to the checked-in file, 0 differing lines: the harness, YAML stand-in included, reproduces the build |
| changed generator over the same input | 877 lines, 168 changed, all 168 are bit lines now starting `{static_cast<const xxx_s&>(owner), ...`; byte for byte the header the review had predicted (same SHA-1 e18286ce...) |

The 168 bit lines by struct and owner, as the real generator writes them: output_channels_s 64,
engine_state_s 20, idle_state_s 15, launch_control_state_s 14, boost_control_s 11, fan_control_s 10 + 10,
shift_torque_reduction_state_s 7, electronic_throttle_s 3 + 3, knock_controller_s 2, lambda_monitor_s 2,
trigger_state_primary_s 2 (its owner expression is itself a `static_cast<trigger_state_primary_s&>(...)`, so
the line holds a cast of a cast: harmless), dc_motors_s 1, fuel_computer_s 1, ignition_state_s 1,
prime_injection_s 1, trigger_central_s 1.

`git status` before and after the runs is identical: nothing in the repository was written.

Still open, unchanged: no C or C++ compiler and no make on this PC (a search of the whole disk for g++, clang++,
cl, arm-none-eabi-g++, zig, tcc, make, ninja and cmake found none), so `mlg_field.h`, the new unit tests in
`test_bit_logger_field.cpp`, a firmware board and the simulator have NOT been compiled. That first build needs
a machine with a toolchain, or the tools downloaded here (the owner's call).

(Added 2026-11-30, when this entry was appended late - it sat in a session scratchpad: the disk search missed a
Zig 0.16 toolchain with clang 21 inside Nuitka's pip download cache. A reduced C++ check made with it is in the
2026-11-30 entry below; the full unit-test build is still open.)

## 2026-11-30 - Tune Analyze Live: one-page algorithm proposal for the M8

Request (owner): a one-page proposal of how the Tune Analyze replacement would work, which algorithms it would
use and why, for the fastest and most accurate tuning of odd-fire Milwaukee-Eight V-twins.

Delivered as a Claude doc: https://claude.ai/artifact/3iVVrLZ8AZV7mabKYKFy4P ("Tune Analyze Live for the M8").

How it was made: a draft from the proof of concept's rules and the M8 facts on file, then two independent
reviewers before publishing - a fact-check against CLAUDE.md, this report and the proof-of-concept code (17
corrections: e.g. swing numbers are from one bike, "per logged sample" not "per injection", the fit uses the
once-per-cycle AND once-per-revolution harmonics, from 8 records/s up) and a red team on the algorithms (13
edits). Design changes the red team brought in, all adopted:

| Draft | Proposal as published | Why |
|-------|-----------------------|-----|
| per-cell one-sided contamination model fitted by EM | robust (Huber) reweighting against the joint solve's own prediction, lean side only at closed throttle | 5-10 independent readings per cell: enough for a centre, not for a centre plus a tail |
| thin-plate prior on the VE, front/rear ratio kept smooth | unknowns = corrections to the tune under a smooth prior; a common correction + each cylinder's own; safety rules as bounds inside the solve | unmeasured features (hump, torque peak) stay as tuned; the cross-check keeps its signal |
| recursive information-form live update | keep every sample, re-solve every second; estimate the true VE (logged VE x K) | a burn changes the engine, not the estimate; a cell flagged later is re-solved; one long hold never makes a cell trusted |
| delay fitted by cross-correlating injected-mass steps | fixed delay kept; per-bike SETTLE TIME after throttle steps | injectionMass excludes wall film; the delay moves cells only 0.3-0.6 % under the steady gate, the film settle time is what feeds the hump |
| correction x confidence | the solve's estimate (no second shrink); closed-throttle cells gain only with the owner's OK; WOT cells lose at most 5 % per burn until a tailpipe check; learned LTFT reset at each burn | conf^2 otherwise; a swing test misses reversion at higher rpm (sensor lag); head-pipe back-pressure can read rich of true at WOT |
| "pulse lambda" firmware channel | cycle swing computed in the ECU from every 10 ms wideband frame, logged | the sensor lag leaves most of the bias in a phase-timed sample; the in-ECU swing makes no log rate blind |

Open: nothing was built for stages 2, 5, 6, 8; the proposal's numbers for the new rules (5 % WOT limit,
2-3 s holds) are design choices, not measurements.

Note on where things were: on 2026-11-29 GitHub Desktop stashed all uncommitted work before pulling upstream
(stash@{0}, 61 files incl. misc/tune_analyze, the SD bit-channel fix, this report's 2026-11-13 entries). This
entry waited until the stash was restored (next entry).

## 2026-12-01 - Tuner rollout plan: TunerStudio -> the new tuner (rusEFI console)

Request (owner): a proposed rollout plan, as a .md file, for making the rusEFI tuner/console the official tuning
software instead of TunerStudio - initial launch, testing protocol and full-scale deployment.

Delivered: `rusefi-tuner-rollout-plan.md`, sent in chat and saved to the "rusefi" Claude Project as
`claude/rusefi-tuner-rollout-plan.md`. Nothing else in the repository was changed.

How it was made: a gap analysis of the console source on this branch (head 2a474ae309, CONSOLE_VERSION
20261113) against what Impact dealers use TunerStudio for, plus this report and CLAUDE.md. Findings the plan
rests on (read from source, not run on hardware):

| Finding | Where |
|---------|-------|
| Log Viewer tab and rusEFI Online tab are commented out | java_console/ui/.../ConsoleUI.java |
| No autotune screen: the .ini reader parses the VE Analyze sections, nothing under ui/ uses them | java_console/inifile/.../VeAnalyzeMap.java, VeAnalyzeFilter.java |
| AI Troubleshooting tab (ChatGPT sign-in) is added whenever the console is not offline or in log-viewer mode; no property hides it | ConsoleUI.java, ui/llm/ |
| .ini lookup: bundle -> cache or rusefi.com download by signature -> TunerStudio cache -> manual pick | RealIniFileProvider.java, SignatureHelper.java |
| Defaults point at rusEFI: auto_update_root_url, firmware_rollback_root_url (rollback off), auto_launch_wizard=true, white_label "rusefi" | shared_io.properties, UiProperties.java, ConnectionAndMeta.java |
| Custom tabs load through ConsoleTabProvider (ServiceLoader) | ConsoleUI.java, addCustomTabs |
| Launcher and bundled JRE are Windows-only | firmware/bin/prepare_windows_jre.py (2a474ae309) |

Key proposals (owner to decide - D1-D11 in the plan): run both tools side by side for one riding season; closed
pilot 2027-02-08 -> 2027-03-19; opt-in open beta through the spring rush; GA 2027-05-17; TunerStudio end of
support 2027-11-30; Lima as the minimum firmware; autotune not a GA blocker (Tune Analyze Live first after GA);
the AI tab and the auto-launching wizard off in the Impact bundle; IWS-hosted update and rollback channels.

Validation: every source claim re-read in the files above; dates checked with a calendar script; the markdown
rendered (15 tables, column counts consistent). No build or hardware test was run.

Open: the baseline TunerStudio-related support rate (needed for the plan's support metric) is not measured yet;
whether hd81 .ini files are published on rusefi.com is unconfirmed (the plan assumes not).

## 2026-12-01 - Tuner rollout plan v0.2: autotune made a launch blocker

Request (owner): make the autotune screen and the autotune algorithm launch blockers - "the Harley market needs
this to thrive".

Delivered: `rusefi-tuner-rollout-plan.md` v0.2, sent in chat and saved over `claude/rusefi-tuner-rollout-plan.md`
in the "rusefi" Claude Project. No code or firmware changed.

| Item | v0.1 | v0.2 |
|------|------|------|
| D3 autotune at GA | not a GA blocker | decided: GA blocker; v1 = rear + front VE, live and log modes, review-and-apply under the proposal's safety rules |
| GA | 2027-05-17 | 2027-08-09 |
| TunerStudio end of support | 2027-11-30 | 2028-02-29 |
| Autotune track | post-GA roadmap | AT-0 spec -> AT-1 stages 2/5/6/8 in Python -> AT-2 engine proof -> AT-3 Java port + screen (overlaps AT-2) -> AT-4 proof in the tuner -> AT-5 dealer pilot -> AT-6 open beta |
| Acceptance | - | A-1..A-9: held-out 1 sigma check, dyno accuracy vs an independent wideband, speed, bad-data rejection, bike coverage, Java = Python, front/rear tables, live performance, dealer usability |
| Tests | T-01..T-17 | + T-18..T-26 (autotune) |
| Decisions | D1-D11 | + D12 second developer, D13 open Tune Analyze decisions and targets, D14 in-ECU swing channel / full-cycle MAP mode |

Key decisions and why: "launch" read as GA - the closed pilot still starts 2027-02-08 without autotune, so the
rest of the tool is proven while autotune is built; the Java port overlaps the engine proof (about six weeks
saved, some rework risk); the dates assume a second developer for the port and the screen.

Validation: the autotune facts re-checked against the Tune Analyze Live proposal (stages 1, 3, 4, 7, 9 built; 2,
5, 6, 8 new; never run on an engine) and the two 2026-11-13 entries; dates checked with a calendar script; the
markdown rendered (18 tables, column counts consistent).

Open: the acceptance targets are proposals until AT-0; whether Lima logs carry every channel the engine needs,
under the names it expects, is unconfirmed.
