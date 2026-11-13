# Tuning Software Transition: TunerStudio -> the new tuner (rusEFI console)

**Proposed rollout plan - draft for review**

| | |
|---|---|
| Owner | Ben, CEO - Impact Wiring Solutions (IWS) |
| Date | 2026-12-01 (draft v0.1) |
| Applies to | Impact ECU (rusEFI `hd81`): dealers, tuners, end customers, IWS support, race program |
| "The new tuner" | The rusEFI console, built from the IWS `lts-26lima` branch as an Impact-branded (white-label) bundle |
| "TS" | TunerStudio (EFI Analytics) |
| Basis | Review of the `java_console` source in `C:\stuff\rusefi` (branch `lts-26lima`, head `2a474ae309`, console version `20261113`), the IWS engineering report (`docs/report.md`) and `CLAUDE.md` |

---

## 1. Summary

**Recommendation:** run the new tuner alongside TunerStudio for one riding season and move customers over in stages. A tune-integrity test suite, not the calendar, decides each step. TunerStudio support ends after the season, on **November 30, 2027**.

Three facts shape the plan:

1. **The new tuner already does the daily work.** It handles table and curve editing (interpolate, smooth, undo/redo, 3D view), burning, data logs with the tune embedded, Lua editing, firmware updates with tune migration, offline tunes, automatic tune backups, white-label branding and custom tabs.
2. **The gaps that matter are known.** There is no autotune screen. The log viewer is switched off in the code. The tool fetches missing `.ini` files from rusefi.com, which won't have private `hd81` builds unless you publish them there. The launcher and its bundled Java are Windows-only. The update, rollback and wizard defaults point at rusEFI's servers and generic setup. Most of this is configuration work; autotune and log viewing are real product decisions (D3, D4).
3. **Falling back is cheap.** Both tools read the same firmware-generated `.ini`, and the tune lives in the ECU, so any dealer can switch back to TunerStudio in minutes. Only two things are one-way: firmware updates done through the new tuner (Kansas -> Lima tune migration), and features that only exist in the new tuner.

### Timeline at a glance

| Phase | Target dates | Who uses the new tuner | TunerStudio | Gate |
|---|---|---|---|---|
| 0 Readiness | Dec 1, 2026 - Jan 8, 2027 | Engineer, bench only | Official tool | G0 |
| 1a Internal alpha | Jan 11 - Feb 5, 2027 | Ben, engineer, both support reps; IWS bikes | Official tool | G1a |
| 1b Closed pilot (initial launch) | Feb 8 - Mar 19, 2027 | Plus 3-5 pilot dealers, remote-tuning customers and the race team (off-season) | Official; pilots keep it installed | G1 |
| 2A Open beta (opt-in) | Mar 22 - May 14, 2027 | Any customer who opts in | Official default | G2 |
| 2B General availability (GA) | May 17, 2027 | Default for new ECUs and all dealers | Supported; end-of-support date announced | - |
| 2C Fleet migration | May 17 - Sep 30, 2027 | Existing TunerStudio users | Supported | G3 |
| 3 TunerStudio end of support | Nov 30, 2027 | Everyone | Still works, no longer supported | - |

Dates are targets. If a gate isn't met, everything after it moves. Testing is never cut short to hold a date.

---

## 2. Why, and what success looks like

### Goals (proposed - edit to match your reasons)

1. **One tool** for setup, tuning, logging, Lua and firmware updates: one install, one set of instructions, one thing support has to know.
2. **No closed third-party product in the customer's path.** Autotune in TunerStudio needs the paid registered edition (VE Analyze Live), and the built-in log viewer needs Ultra.
3. **Own the roadmap.** Dealer requests can go straight into the tool as custom tabs, such as a guided Gear Window Calibration or Tune Analyze Live for the M8. TunerStudio can't host either. Its own VE Analyze is a poor fit for the M8 anyway: on `hd81` its filters never trigger on throttle-by-wire bikes, and Kansas-line `.ini` files correct the front VE table with the rear trim (bank-aware only from Lima, 2026-09-02).
4. **Less support time.** Standard logs carry the tune inside them, backups happen automatically, firmware updates are guided, and the "which TunerStudio version / which `.ini`" calls go away.

Context: Don Performance, the closest competitor (also rusEFI-based), already tunes through its own dealer app (DON's PC Suite) instead of TunerStudio.

### Non-goals

- Changing the ECU, the tune format or the calibration layout for the tool's sake.
- Moving any existing TunerStudio user before GA.
- Building new features before GA, other than launch blockers. Tune Analyze Live, the Gear Window Calibration tab and similar work go on the post-GA roadmap (Section 14).

### Success metrics

| Metric | How it's measured | Proposed target |
|---|---|---|
| Tune integrity | Round-trip suite T-01 to T-03 | Zero unexplained differences, every release (hard gate) |
| Tool-related support load | Support-queue items tagged "Tuner" per 100 active ECUs | At or below today's TS-related rate by G3 (measure the baseline in Phase 0) |
| Escalations to Ben | Count per week | 2 or fewer per week in 2A; 1 or fewer after GA |
| Pilot completion | Pilot dealers who finish a full tune without falling back to TS | At least 4 of 5 by G1 |
| Adoption | New-ECU activations on the new tuner (add one question to warranty registration) | 90% of new units within 60 days of GA |
| Stability | Crashes and unexplained disconnects per 10 connected hours | No crashes in the last 2 weeks of each phase; every disconnect has a known cause |

---

## 3. Where the new tuner stands today (gap analysis)

This comes from the console source in `C:\stuff\rusefi` on `lts-26lima`. Its Java was back-ported from `lts-26lima-dev` on 2026-10-11, and the console last changed on 2026-11-13. "Present" means the code exists; IWS still has to test it on `hd81`.

| Capability | Status in the new tuner | Needed by | Action |
|---|---|---|---|
| ECU detection; refuses unsupported boards | Present (`board_compatibility`) | Pilot | Limit to Impact hardware (Appendix A) |
| Menus and dialogs built from the `.ini` | Present | Pilot | Check every `hd81` page (T-11) |
| Table and curve editing: +/- delta, interpolate (H, V, selection), smooth, undo/redo, 3D view | Present | Pilot | - |
| Burn to ECU | Present | Pilot | Interrupted-burn test (T-08) |
| Imperial units | Present, through the `.ini`'s `useMetricOnInterface` expressions; units-expression fixes landed in Aug 2026 | Pilot | Check field by field against TS (T-04) |
| Gauges | Present (gauge grid) | GA | Ship an IWS default gauge layout |
| Data logging | Present: Binary Logging (Ctrl+S) embeds the starting tune in the log and saves a dated `.msq` beside it | Pilot | Make it the standard support-log procedure |
| Log viewing | **Off**: the Log Viewer tab is commented out in `ConsoleUI.java` | GA | Decision D4 |
| Autotune (VE Analyze Live) | **Missing**: the `.ini` reader parses the VE Analyze sections, but no screen uses them | GA | Decision D3 |
| `.msq` import/export, Manage Tunes tab, offline tune editing | Present | Pilot | Make IWS parsers accept the console's `.msq` style (empty constants as `<constant name="x"/>`, unquoted text) |
| Compare two tunes | Partial: an offline tune can be compared with the connected ECU; no general diff screen found | Post-GA | Use TS or MegaLogViewer meanwhile |
| Automatic tune backup | Present | Pilot | - |
| Firmware update (OpenBLT) with flash-eligibility checks | Present | Pilot | T-09 |
| Tune migration between firmware lines (e.g., Kansas -> Lima) | Present: AFR/lambda, imperial-units, Kansas -> Lima and other migrators | Pilot | Run over the whole fleet corpus (T-03) |
| Firmware rollback | Present, off by default (`firmware_rollback_enabled=false`) | GA | Decision D10 |
| Lua editor with burn and formatter | Present | Pilot | T-10 |
| Engine sniffer, tooth logging, knock analyzer | Present (the knock tab can be switched off with `show_knock_analyzer_tab`) | GA | - |
| Setup wizard | Present; opens automatically on new boards (`auto_launch_wizard=true`) | Pilot | Decision D6 |
| Auto-update | Present; default source is `https://rusefi.com/build_server` | Pilot | Decision D8 |
| White-label branding | Present (`white_label`, default `rusefi`) | Pilot | Decision D1 |
| Custom tabs | Present (`ConsoleTabProvider` plug-ins) | Post-GA | Gear Window Calibration, Tune Analyze Live |
| AI Troubleshooting tab | Present; shown whenever an ECU is connected, and no property hides it. The user signs in with their own ChatGPT account and the assistant reads ECU data | Pilot | Decision D7 |
| rusEFI Online tab | Commented out | - | Not needed |
| Finding the `.ini` | Looks in the bundle, then the local cache or rusefi.com (by firmware signature), then TunerStudio's cache, then asks the user to pick a file | Pilot | Bundle the `.ini` for every firmware signature in the field (T-14) |
| Platforms | Windows launcher with its own bundled Java (since 2026-11-10); a shell launcher (`rusefi_updater.sh`) exists for other systems, which need their own Java | GA | Decision D5 |

**Bottom line:** only configuration work stands between today's code and a closed pilot. GA depends on decisions D3 (autotune) and D4 (log viewing), and on the integrity suite passing.

---

## 4. Firmware prerequisites

The tool and the firmware ship together in one bundle, so this is also a firmware rollout.

- **Minimum firmware for official support: Lima (`lts-26lima`).** The console code being shipped lives on the Lima branch. Kansas customers either upgrade through the new tuner (backup -> update -> migrate) or stay on TunerStudio until they do.
- **Lima GA happens at or before new-tuner GA (G2).** Pilots run Lima release candidates. The TunerStudio cross-check rule (8.6) is how tool bugs get told apart from firmware bugs.
- **The GA firmware must include:**
    - the USB mass-storage data-phase timeout fix (report, 2026-07-17). Without it, recurring USB disconnects will be blamed on the new tuner.
    - the SD-card bit-channel fix (report, 2026-11-13), compiled and unit-tested. The new tooling analyses these logs, so they have to be right.
- **Keep the `.ini` loadable by TunerStudio until end of support.** Both tools read the same generated file, and console-only syntax would break the fallback. T-16 checks this on every release.
- **Bootloaders:** the field has older OpenBLT bootloaders (`BL06`, `BL07`; current is `BL08`), and `rusefi_update.srec` never rewrites them. Old-bootloader ECUs go into the test matrix, and pilot intake records `show_blt_version`.
- **`.ini` files:** there is one per firmware signature, and the bundle carries every signature in the field (T-14).

---

## 5. Phase 0 - Readiness (Dec 1, 2026 - Jan 8, 2027)

| Workstream | Deliverables | Owner |
|---|---|---|
| Release engineering | Impact-branded bundle (Appendix A) built from a tagged commit; pilot and stable update channels on an IWS server; code-signed launcher; release checklist | Engineer |
| Firmware | Lima RC with both fixes from Section 4; `.ini` set for every field signature; inventory of bootloader versions in the field | Engineer |
| Test assets | A bench rig for each Impact hardware revision. The fleet corpus already on hand from the Tune Analyze work (229 distinct MAP-based `hd81` tunes, 383 logs), staged for automated runs. A golden set of 5-10 tunes: a near-stock 114/117, stage kits, Ben's turbo 128, the race bagger, a Lua quickshifter bike. Round-trip automation for T-01 to T-03 (`ConfigurationImageDiff` in `java_console/io` is a starting point) | Engineer |
| Support readiness | Support playbook v0 (install, connect, log, send); a "Tuner" tag in the support queue; the TS-related contact rate over the last 90 days as a baseline | Support reps |
| Docs | Quick start (install -> connect -> back up -> log -> burn); a one-page "where is it in the new tuner" map for TS users; pilot FAQ | Support reps; Ben reviews |
| Decisions | D1-D11 signed off (Section 11) | Ben |
| Pilot recruiting | 3-5 dealers: a high-volume shop, a dyno shop, a race customer, a remote-tuning customer and one skeptic; an expectations letter | Ben |

This phase runs through the holidays. It holds only if release engineering starts this week. If G0 slips, every later date moves with it.

**Gate G0 (Jan 8):**

- The bundle installs and connects on a clean Windows 10 PC and a clean Windows 11 PC.
- T-01 to T-03 pass on the bench and on the corpus.
- D1-D11 are decided.
- Playbook v0 exists.

---

## 6. Phase 1 - Initial launch (closed)

### 1a Internal alpha (Jan 11 - Feb 5, 2027)

- **Users:** Ben, the engineer and both support reps. Every internal tuning job, support reproduction and remote-tuning job uses the new tuner; TunerStudio is used only to cross-check.
- **Vehicles:** bench rigs, Ben's turbo 128 on the dyno, the `avnt-128` baseline bike, and the race bagger during the off-season if the team agrees.
- **Testing:** levels L1-L4 of the testing protocol (Section 8).
- **Support reps go first.** Each rep runs the pilot onboarding from scratch on a fresh PC and notes everything that slows them down. They will support the pilots, so they need to hit the problems before customers do.

**Gate G1a (Feb 5):**

- No open S1.
- L1-L3 pass on at least two hardware revisions.
- Each rep can install, connect, log, burn and update firmware without help.
- Playbook v1 is written.

### 1b Closed pilot (Feb 8 - Mar 19, 2027) - the initial launch

- **Cohort:** 3-5 pilot dealers, new remote-tuning customers (Ben controls both ends of that workflow) and the race team (off-season only).
- **Onboarding:** a 30-minute kickoff led by a rep, covering the pilot build, the quick start, the known-issues list and how to report an issue (8.6). TunerStudio stays installed.
- **Pilot tasks:** week 1 is scripted:
    - connect and back up the tune
    - change a table and burn it
    - log a ride
    - edit a Lua setting
    - update firmware, on a bench unit or a consenting customer's bike
- **After week 1:** pilots do real work, including at least one full tune per dealer.
- **Cadence:** a rep runs a weekly 30-minute pilot call, and Ben joins every other week. Issues are triaged within 1 business day. An S1 is hotfixed within 48 hours, or the build is pulled.
- **Rules:** if in doubt, finish the job in TunerStudio. Never touch a customer's bike without a saved tune and a confirmed automatic backup.
- **Race program:**
    - Lock the race bike's tool and firmware well before the 2027 opener (proposed: 3 weeks).
    - Use only builds that have passed this protocol.
    - Keep a TunerStudio laptop in the trailer.

**Gate G1 (Mar 19):**

- No open S1, and every S2 has a documented workaround.
- At least 4 of 5 pilots finished a full tune without falling back.
- Support load per pilot is acceptable.
- Pilots would recommend the tool.

---

## 7. Phase 2 - Full-scale deployment

### 2A Open beta (Mar 22 - May 14, 2027)

- **Availability:** an opt-in download on the IWS website, from the stable channel and labelled beta. TunerStudio stays the documented default.
- **Why opt-in:** the spring rush is no time to make a dealer change tools. The natural early adopters are new customers who don't own TunerStudio, and remote-tuning customers.
- **Support:**
    - a weekly open office hour run by the reps
    - a known-issues page updated weekly
    - a weekly review of "Tuner"-tagged contacts
- **Docs:** the manual's tuning chapter rewritten for the new tuner, plus short videos (install, first connect, logging, burn, firmware update).
- **Releases:** at most one stable release every two weeks, and only through the regression suite. S1 fixes have a separate hotfix path.
- **Firmware:** Lima GA ships during 2A if it hasn't already.

**Gate G2 (May 14):**

- Metrics on track.
- No S1 in the last 4 weeks.
- Manual and videos done.
- Lima GA released.
- D3 and D4 carried out.

### 2B General availability (May 17, 2027)

- The new tuner becomes the documented tool on the website, in the manual, in dealer onboarding and on the in-box quick start card (at its next print run).
- New ECUs ship on Lima firmware, with the new tuner as the documented tool.
- The GA notice announces TunerStudio end of support on Nov 30, 2027.
- Support handles the new tuner first; TunerStudio is still supported.

### 2C Fleet migration (May 17 - Sep 30, 2027)

- **Who:** existing dealers and customers on TunerStudio and Kansas firmware.
- **How:** a one-page migration kit: install -> connect (automatic backup) -> update firmware to Lima with tune migration -> check -> one logged ride. Dealers can book an assisted migration with a rep.
- **Order:** dealers go first, highest volume first, since they bring their customers along. End customers move on request or at their next service.
- **Tracking:** the share of the active fleet on Lima and the new tuner.

**Gate G3 (Sep 30):**

- At least 80% of active dealers on the new tuner.
- Tool-related support load at or below the baseline.
- No S1, and no S2 without a workaround.

If G3 passes, confirm the end-of-support date.

### Phase 3 - TunerStudio end of support (Nov 30, 2027)

- **What changes:** support stops troubleshooting TunerStudio-specific problems, the docs drop TunerStudio, and new IWS features exist only in the new tuner.
- **What doesn't:** TunerStudio still connects, because it reads the same `.ini`, so nobody is locked out.
- Reminders go out 90 and 30 days before.

---

## 8. Testing protocol

### 8.1 Principles

- The tool writes calibration into a running engine. Burning a wrong value is the worst possible failure (engine damage, rider safety), so tune integrity is a hard gate on every release.
- Problems are found on the bench and on IWS bikes before customers find them.
- Every release runs the same suite. A build reaches a channel only through the regression suite, and every pull from upstream rusEFI counts as a new release.
- Tool bugs are kept apart from firmware bugs with the TunerStudio cross-check rule (8.6).

### 8.2 Test levels

| Level | Where | What it proves | When |
|---|---|---|---|
| L0 Automated | CI or engineer's PC | Tune I/O, migration, `.ini` handling, log formats | Every build |
| L1 Bench | ECU on a bench harness, each hardware revision, no engine | Connecting, burning, firmware update, robustness | Every release candidate |
| L2 Static vehicle | Key on, engine off | Sensors, outputs and Lua read and act as they do in TS | Each phase; any release touching live data |
| L3 Running / dyno | Ben's turbo 128, the `avnt-128` baseline bike | Live tuning while running, full-rate logging, dyno A/B | Each phase |
| L4 Road / track | Test rides; race bagger in the off-season | Long logs, quickshifter/blip, cruise control, real conditions | Phases 1a and 1b |
| L5 Field | Pilots, open beta | Real dealers, real PCs, real bikes | Phase 1b onward |

### 8.3 Core test cases

| ID | Test | Method | Pass criterion | Level | Blocks release |
|---|---|---|---|---|---|
| T-01 | Tune round-trip integrity | Read the tune with TS -> A.msq. Read it with the new tuner -> B.msq. Burn B from the new tuner and read it back with TS -> C.msq. Compare A, B and C constant by constant, allowing for known format differences, and compare the ECU configuration images | Identical, apart from a written list of expected differences (e.g., `noMsqSave` pages such as LTFT) | L0, L1 | Yes |
| T-02 | Fleet corpus import/export | Import each of the 229 corpus tunes offline, export it, compare values | Every constant identical | L0 | Yes |
| T-03 | Firmware-line migration | Take each Kansas-line tune in the corpus through the new tuner's path (backup -> update -> migrate) and compare with the expected migration. A bench ECU boots with sane values. Start and idle 3 of the tunes on a bike | Matches the expected values; engine behaviour unchanged | L0, L1, L3 | Yes |
| T-04 | Units parity | Check every field whose units depend on `useMetricOnInterface`, in both settings: displayed value and edited result, against TS. Automate the expression checks and hand-check the 50 most-used fields | Same values as TS | L0, L1 | Yes |
| T-05 | Live data parity | Same ECU, same static inputs: capture 60 s in TS and 60 s in the new tuner, with the SD-card log as reference. Compare TPS, pedal, MAP, CLT, IAT, lambda, RPM, gear-sensor voltage and others | Within channel resolution | L2 | Yes |
| T-06 | Logging | Record a 30-minute running log at full rate | No gap longer than 5 record periods; record rate within 10% of TS on the same PC; embedded tune matches the ECU; file opens in MegaLogViewer and the IWS tools (see note) | L3 | Yes |
| T-07 | Connection robustness | Unplug/replug USB, key off/on, ECU reset, laptop sleep, SD card switched between PC and ECU mode, 2-hour connected soak, powered hub, 3 m cable | Reconnects without a restart; no partial burns; no corrupted pages; the cause of every disconnect is visible | L1 | Yes |
| T-08 | Interrupted burn (bench only) | Cut USB mid-burn 20 times, then cut power mid-burn 20 times | ECU always boots with a complete, valid configuration, and the tool says clearly which one; tune restorable from the automatic backup | L1 | Yes |
| T-09 | Firmware update and rollback | Start from every field firmware signature and every bootloader version in the field. Update through the new tuner, record `show_blt_version`, then roll back to the previous LTS | 100% success on the bench; tune backed up and migrated; rollback restores firmware and tune; DFU recovery documented | L1 | Yes |
| T-10 | Lua scripts | Upload and burn each IWS script (blip-and-cut Rev 6, `shifter.lua`, the air shifter), read it back and run it on the bike | Byte-identical read-back; Lua gauges update; script curves and settings editable; on-bike behaviour matches a TS burn | L1, L2, L4 | Yes |
| T-11 | `hd81` pages | Open and edit every `hd81` dialog, table and curve: cruise control, Lua calibrations and script curves, crank sync, knock, secondary VE and blends, the LTFT page. Automate a smoke pass by walking the `.ini` menu tree | All present, with the same limits and units as TS | L0, L1 | Yes |
| T-12 | Offline tuning | Open a tune with no ECU, edit it, then connect | The compare/burn prompt appears, and a firmware-mismatch warning appears when the firmware differs | L1 | No |
| T-13 | Install and update | Clean Windows 10 and 11, standard user without admin rights, common antivirus, no Java installed. Update within a channel and upgrade from the previous pilot build | Installs without a security warning (signed launcher); settings and tunes survive the upgrade | L1, L5 | Yes |
| T-14 | No internet | With empty caches and no network, connect to an ECU on every field signature | The `.ini` is found in the bundle every time | L1 | Yes |
| T-15 | Dyno A/B (confidence run) | Same bike, same day: burn the tune from TS, then from the new tuner, 3 pulls each | Same configuration image; power and AFR within run-to-run spread | L3 | No; it's for showing dealers |
| T-16 | TunerStudio fallback | After working in the new tuner, open the same ECU in TS, read and burn | Works on every release until end of support | L1 | Yes, until Phase 3 |
| T-17 | Support package | A customer follows the doc and sends the log, its dated `.msq` and the tool's log file | Done in under 10 minutes | L5 | No |

The numeric thresholds in T-06 and T-17 are proposals. Set the final numbers in Phase 0 from TunerStudio's own baseline on the same PC.

**Note on T-06:** logs written by the new tuner differ from TunerStudio logs. Fuel-trim channels are stored as % around 100 instead of % around 0, and some channel names differ (e.g., `Fuel: TPS AE (ms or fraction)` vs `Fuel: TPS AE _ms or fraction`). Tune Analyze, the remote-tuning intake and the Gear Position Sensor Calibrator, which reads `.msl` today, must accept both formats or gain an `.mlg` reader.

### 8.4 Test matrix

| Dimension | Values |
|---|---|
| Hardware | Every Impact ECU revision in the field, including the oldest still under warranty |
| Firmware | Latest Kansas, current Lima RC, Lima GA once released |
| Bootloader | Every version found in the field (`BL06`, `BL07`, `BL08`) |
| PC | Windows 10 and 11; one low-end laptop; one shop PC with antivirus |
| Connection | Direct USB, powered hub, 3 m cable |
| SD card | Present, absent |
| Units | Imperial, metric |
| Bikes | A near-stock 114/117, Ben's turbo 128, the race bagger, a Lua quickshifter bike |

Run the full matrix at G0, G1 and G2, and for any release that touches tune I/O or connectivity. Other releases run a smoke subset with one value per row.

### 8.5 Severity and gate rules

| Severity | Definition | Response |
|---|---|---|
| S1 Critical | Wrong value read or burned; tune lost or corrupted; ECU left unbootable; unsafe engine behaviour traced to the tool | Pull the build from its channel within hours; notify affected users; hotfix, then the full suite before re-release |
| S2 Major | Feature broken, but a workaround exists (e.g., do that step in TS) | Fixed before the next gate; workaround on the known-issues page |
| S3 Minor | Cosmetic, wording, convenience | Batched into regular releases |

No gate passes with an open S1, or with an S2 that has no documented workaround.

### 8.6 Triage rules

- Every report includes:
    - tuner version (`CONSOLE_VERSION`)
    - firmware signature
    - bootloader version
    - hardware revision
    - Windows version
    - the log and its dated `.msq`
- **TunerStudio cross-check rule:** before a bug is blamed on the tool, try it in TunerStudio on the same ECU and firmware. If it happens there too, it's a firmware or tune issue. If it doesn't, it's the tool.
- Bug reports go in a private tracker, not in the issues of the public GitHub fork, because they carry customer tunes and details.

### 8.7 Regression and release policy

- Every release is built from a tagged commit, with its `CONSOLE_VERSION` and firmware signature recorded.
- Changes from the upstream rusEFI console come in only through the full L0 + L1 suite. The IWS bundle never follows upstream automatically.
- Any change to tune read/write, migration, burning, `.ini` handling or connectivity runs the full T-01 to T-14 matrix.
- Test evidence goes with the existing `firmware-testing` baselines, e.g., a new `avnt-128-LIMA-NewTuner` folder beside `avnt-128-LIMA-Baseline`.

---

## 9. Rollback plan

| Situation | Rollback | Time |
|---|---|---|
| A dealer hits a blocker | Use TS on the same ECU (same `.ini`; the tune lives in the ECU) | Minutes |
| A bad build reaches a channel | Pull it, republish the previous build to that channel, notify users | Same day |
| A firmware update through the new tuner goes wrong | Firmware rollback to an IWS-hosted LTS build, then restore the automatic tune backup; DFU recovery as the last resort | 15-30 minutes |
| A systemic problem during 2A or 2B | Docs switch back to TS as the default; new-tuner downloads pause; pilots stay on the last good build | 1 day |

Precondition: the TunerStudio fallback test (T-16) passes on every release until Phase 3.

---

## 10. Support, training and communications

### Support and training

- **Reps first:** the support reps are the first users (Phase 1a), so they know the tool before customers call about it.
- **Playbook:** covers install, connect, first backup, the logging procedure (Ctrl+S; tune embedded; dated `.msq`), firmware update and rollback. It also covers the common errors: `.ini` not found, the unsupported-board screen and disconnects.
- **Queue tagging:** every tool-related contact gets a tag (Tuner: install / connect / tuning / logging / firmware / other). That gives the support-load metric and feeds the FAQ. The AI front desk's tech-support triage can also ask which tool the caller uses.
- **Known issues:** a known-issues page and FAQ, updated weekly during 2A.
- **Office hour:** a rep-led office hour every week during 2A and the first month after GA.
- **Content:** 5 short videos, the "where is it" map and the manual chapter.
- **Escalation:** rep -> engineer (S2/S3) -> Ben (S1 and gate decisions only).

### Communications

| When | Audience | Message | Channel |
|---|---|---|---|
| Phase 0 | Pilot candidates | Invitation, what's expected, what they get (early access, a direct line to IWS) | Personal call or email from Ben |
| Start of 2A | All dealers and customers | Open beta available, opt-in; TunerStudio still supported | Email, website |
| GA (May 17) | Everyone | The new tuner is the official tool; TunerStudio end of support Nov 30, 2027; migration kit | Email, website, manual, box insert |
| 90 and 30 days before end of support | Remaining TunerStudio users | Reminder and migration help | Email |

Every message covers three things:

- **What doesn't change:** the ECU, tunes and firmware; TunerStudio keeps working.
- **What gets better.**
- **What's required:** a Windows PC and Lima firmware.

---

## 11. Decisions needed

| # | Decision | Recommendation | Needed by |
|---|---|---|---|
| D1 | Name and branding (`white_label`, default project name, help links) | An Impact-branded name, so customers call IWS about it instead of searching the rusEFI forum | G0 |
| D2 | Minimum firmware for official support | Lima; Kansas users upgrade through the new tuner or stay on TS until they do | G0 |
| D3 | Autotune at GA | Not a GA blocker. At GA, VE correction runs offline through the remote-tuning workflow (Tune Analyze); Tune Analyze Live is the first post-GA feature; TS stays allowed for autotune until then | G0 |
| D4 | Log viewing at GA | MegaLogViewer (documented) plus the IWS tools at GA; finish the built-in log viewer after GA | G0 |
| D5 | macOS support | Windows only at GA, unless the Phase 0 dealer survey shows real Mac use | G0 |
| D6 | Setup wizard | Off for plug-and-play units (`auto_launch_wizard=false`); consider a curated "Impact quick setup" later | G0 |
| D7 | AI Troubleshooting tab | Hide it at GA (needs a small code change). It sends ECU data to OpenAI under the customer's own account, and IWS can't control its answers | G0 |
| D8 | Update channels | IWS-hosted pilot and stable channels, never rusefi.com; auto-update only within a channel | G0 |
| D9 | TunerStudio end-of-support date | Nov 30, 2027, announced at GA | G2 |
| D10 | Firmware rollback | On, pointing at IWS-hosted LTS builds | G1 |
| D11 | Where bug reports live | A private tracker | G0 |

---

## 12. Risks

| Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|
| A wrong value is burned or a tune is corrupted | Low | Critical | T-01 to T-03, T-08 and T-09 as hard gates; automatic backups; S1 stop rule |
| Upstream rusEFI changes bring bugs back | High | High | Tagged builds; full suite on every upstream pull; no automatic upstream follow |
| No autotune sends dealers back to TS | High | Medium | D3; offline Tune Analyze through remote tuning; publish a date for Tune Analyze Live |
| Support load spikes during the spring rush | Medium | High | Opt-in until GA; reps trained first; office hours; known-issues page |
| `.ini` not found for private `hd81` signatures | Medium | High | Every field `.ini` in the bundle; T-14 |
| USB disconnects (mass-storage wedge) blamed on the new tuner | Medium | Medium | Ship the 2026-07 firmware fix; T-07 soak |
| Dealers resist changing tools | High | Medium | TS stays during the transition; "where is it" map; videos; dealers move first and bring their customers |
| Mac users stranded | Low-Medium | Medium | Survey in Phase 0; D5 |
| Unsigned launcher flagged by Windows or antivirus | Medium | Medium | Code-sign the launcher; T-13 |
| Engineering bandwidth (one engineer plus Ben) | High | High | Feature freeze except launch blockers until GA; gates move dates, not scope |
| IWS log tools break on the new tuner's log format | Medium | Medium | T-06; update the parsers before Phase 1b |
| An auto-update ships an untested build | Low | High | IWS-hosted channels; release checklist; never point at rusefi.com |
| A failure on a race weekend | Low | Very high (reputation) | Race-bike freeze before the opener; validated builds only; TS laptop in the trailer |

---

## 13. Roles

| Role | Who | Responsibilities |
|---|---|---|
| Owner | Ben | Decisions D1-D11, go/no-go at each gate, pilot recruiting |
| Release and test engineering | Engineer | Bundle, channels, test automation, fixes, test reports |
| Support and pilot liaison | Both support reps | First users, playbook, pilot calls, office hours, known issues |
| Pilot dealers | 3-5 dealers | Real-world use, weekly feedback |
| Race validation | The #27 race team (off-season, by agreement) | Track and dyno validation before the 2027 season |

Engineering time is the tightest constraint, so nothing gets built before GA except launch blockers.

---

## 14. After GA (dealer-driven roadmap)

1. **Tune Analyze Live for the M8** (proposal of 2026-11-30), as a custom tab.
2. **A Gear Window Calibration tab:** start/stop, the rider holds each gear, the ECU averages each voltage, with an adjustable threshold (default 5%). This replaces typing boundary voltages into the script curves by hand.
3. A built-in log viewer.
4. A tune compare screen.
5. A dealer feature-request form, reviewed monthly.

---

## Appendix A - White-label bundle checklist

| Setting (`shared_io.properties` unless noted) | rusEFI default | Proposed for IWS |
|---|---|---|
| `white_label` | `rusefi` | IWS product name (D1) |
| `board_compatibility` | Other rusEFI boards the bundle may also connect to | Empty, or other Impact hardware only |
| `auto_update_root_url` | `https://rusefi.com/build_server` | IWS update server (D8) |
| `autoupdate_bundle` | `true` | `true`, with pilot and stable channels |
| `firmware_rollback_enabled` | `false` | `true` (D10) |
| `firmware_rollback_root_url` | `https://rusefi.com/build_server/lts` | IWS LTS archive |
| `auto_launch_wizard` | `true` | `false` (D6) |
| `default_project_name` | `rusEFI` | IWS product name |
| `universal_updater_installer_url` | rusEFI Universal Updater | IWS installer, or remove |
| `pinout_base_url`, `show_pinout_tab` | rusefi.com docs, `true` | IWS pinout page, or hide the tab |
| `show_simulator` | `true` | `false` |
| `UPDATE_FW_HELP_URL` | wiki.rusefi.com firmware-update how-to | IWS help page |
| Not a property | - | Every field-signature `.ini` bundled; launcher code-signed; AI tab hidden (code change, D7) |

## Appendix B - Pilot onboarding checklist

- [ ] Expectations agreed: pilot build, TunerStudio stays installed, weekly call, how to report issues
- [ ] PC checked: Windows 10/11, a working USB cable, no admin rights needed
- [ ] Pilot bundle installed; first connect; automatic backup confirmed
- [ ] Recorded: hardware revision, firmware signature, bootloader version (`show_blt_version`)
- [ ] Walkthrough: tables, burn, logging (Ctrl+S), Lua tab, firmware update, rollback
- [ ] Known-issues page and support contact shared

## Appendix C - Sources

- **New tuner capabilities:** source in `C:\stuff\rusefi` (`lts-26lima`):
    - `java_console/ui/.../ConsoleUI.java`: the tabs; Log Viewer and rusEFI Online commented out; the AI tab shown whenever connected
    - `TuningTableView.java`, `TuningToolbarWidget.java`: editing, burn, undo/redo
    - `BinaryLoggingMenu.java`: logging, embedded tune, dated `.msq`
    - `RealIniFileProvider.java`, `SignatureHelper.java`: the `.ini` lookup order and the rusefi.com download
    - `shared_io.properties`, `UiProperties.java`, `Autoupdate.java`: white-label and update settings
    - `inifile/.../VeAnalyzeMap.java`, `VeAnalyzeFilter.java`: parsed, but no screen uses them
    - `io/.../maintenance/migration/`: tune migrators
    - `firmware/bin/prepare_windows_jre.py`: the bundled Windows Java runtime (commit `2a474ae309`, 2026-11-10)
- **IWS engineering report** (`docs/report.md`): 2026-07-17 (mass-storage timeout), 2026-11-13 (SD bit-channel fix; Tune Analyze), 2026-11-30 (Tune Analyze Live proposal)
- **`CLAUDE.md`:** log and tune encoding in the new tuner vs TunerStudio; TunerStudio VE Analyze on `hd81`; the OpenBLT `BLxx` marker
- **TunerStudio editions:** the EFI Analytics product page lists VE Analyze Live in the registered edition and the built-in log viewer in Ultra: https://www.efianalytics.com/register/browseProducts.jsp
