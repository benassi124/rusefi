#!/usr/bin/env python3
"""
Convert a rusEFI SD-card trigger log (.teeth, CSV flavour) into a Saleae Logic 2 capture (.sal).

    python teeth2sal.py re_261026_181324.teeth            -> re_261026_181324.sal
    python teeth2sal.py *.teeth --ecu-time --all

teeth2sal_gui.py is the windowed front end (build_exe.sh packs it into a standalone executable).

Only the CSV .teeth format (sdTriggerLogCsv) is supported: binary .teeth records carry a timestamp relative
to their 250-entry buffer whose start time is not stored, so absolute timing cannot be recovered from them.

Every digital column becomes a Logic 2 channel: Primary, Cam 1-4, Sync, TDC, one channel per Coils/Injectors
bit, ACR. Channels that never go high are skipped unless --all is given. The analog columns (VBatt, ET,
InstantMAP, TPS) are not converted.

The .sal format is undocumented by Saleae and may change between Logic 2 releases. This writer reproduces
what Logic 2.4.48 saves (meta.json version 22, digital bin version 4):
  digital-N.bin: "<SALEAE>", u32 version, u32 type 100, u8 1, f64 sample rate, u64 capture start unix ms,
  f64 fractional ms, u8 0, u8 0, u64 chunk count, then per chunk: u64 begin sample, u64 end sample,
  u8 initial level, u8 0, u64 byte count, run lengths. Each run length is stored as (length - 1) in a
  big-endian varint: first byte has bit 7 = 0, bit 6 = continuation and 6 value bits, following bytes have
  bit 7 = continuation and 7 value bits. Runs alternate level starting from the chunk's initial level.
"""

import argparse
import csv
import datetime
import io
import json
import os
import re
import struct
import sys
import uuid
import zipfile

SAMPLE_RATE = 1_000_000  # .teeth timestamps have microsecond resolution
POST_ROLL_SAMPLES = 1000  # keeps the last edge inside the capture
RUNS_PER_CHUNK = 4096
DEVICE_ID = "1000001"
MAX_CHANNELS = 16  # Logic Pro 16

BIN_VERSION = 4
META_VERSION = 22
DIGITAL_BIN_TYPE = 100
# fixed content of an untriggered capture's trigger-store.bin as saved by Logic 2.4.48
TRIGGER_STORE = b"<SALEAE>" + struct.pack("<II", BIN_VERSION, 103) + b"\x01" + bytes(15)


def read_teeth_csv(path):
    with open(path, "rb") as f:
        head = f.read(16)
    if not head.startswith(b"Time[s]"):
        raise ValueError("not a CSV .teeth file (binary .teeth cannot be converted, enable sdTriggerLogCsv)")
    with open(path, newline="") as f:
        reader = csv.reader(f, skipinitialspace=True)
        header = [h.strip() for h in next(reader)]
        rows = []
        for line in reader:
            if len(line) < len(header):
                # truncated last line of a file that was not closed cleanly
                continue
            rows.append(line)
    return header, rows


def build_channels(header, rows, include_all, log=print):
    col = {name: i for i, name in enumerate(header)}
    times = [float(r[col["Time[s]"]]) for r in rows]

    def bit_column(name):
        i = col[name]
        return [int(r[i]) != 0 for r in rows]

    def mask_bit(name, bit):
        i = col[name]
        return [(int(r[i]) >> bit) & 1 != 0 for r in rows]

    candidates = [("Primary", bit_column("Primary"), True)]
    for n in range(1, 5):
        name = "Cam %d" % n
        if name in col:
            candidates.append((name, bit_column(name), False))
    for name in ("Sync", "TDC"):
        if name in col:
            candidates.append((name, bit_column(name), False))
    for mask, label in (("Coils", "Coil"), ("Injectors", "Injector")):
        if mask in col:
            for bit in range(8):
                candidates.append(("%s %d" % (label, bit + 1), mask_bit(mask, bit), False))
    if "ACR" in col:
        candidates.append(("ACR", bit_column("ACR"), False))

    used = [always or any(levels) for _, levels, always in candidates]
    keep = [u or include_all for u in used]
    # over the Logic Pro 16 limit: drop never-high channels first, then the last used ones
    for drop_used in (False, True):
        for i in range(len(candidates) - 1, -1, -1):
            if sum(keep) <= MAX_CHANNELS:
                break
            if keep[i] and used[i] == drop_used and i > 0:
                keep[i] = False
                if drop_used:
                    log("  warning: more than %d channels, dropping %s" % (MAX_CHANNELS, candidates[i][0]))
    channels = [(name, levels) for (name, levels, _), k in zip(candidates, keep) if k]
    return times, channels


def to_samples(times, t0):
    """Sample index per row; equal or backwards timestamps are nudged forward one sample so no edge is lost."""
    samples = []
    nudged = 0
    prev = -1
    for t in times:
        s = int(round((t - t0) * SAMPLE_RATE))
        if s <= prev:
            s = prev + 1
            nudged += 1
        samples.append(s)
        prev = s
    return samples, nudged


def encode_run(length):
    v = length - 1
    groups = []
    while v >= 64:
        groups.append(v & 0x7F)
        v >>= 7
    out = bytearray([v | (0x40 if groups else 0)])
    for i in range(len(groups) - 1, -1, -1):
        out.append(groups[i] | (0x80 if i > 0 else 0))
    return bytes(out)


def digital_bin(levels, samples, start_sample, end_sample, start_ms, start_frac_ms):
    initial = levels[0]
    # edges: sample index of every level change
    edges = [samples[i] for i in range(1, len(levels)) if levels[i] != levels[i - 1]]
    bounds = [start_sample] + edges + [end_sample]
    runs = [bounds[i + 1] - bounds[i] for i in range(len(bounds) - 1)]

    chunks = []
    level = initial
    pos = start_sample
    for c in range(0, len(runs), RUNS_PER_CHUNK):
        part = runs[c:c + RUNS_PER_CHUNK]
        data = b"".join(encode_run(r) for r in part)
        end = pos + sum(part)
        chunks.append(struct.pack("<QQBBQ", pos, end, int(level), 0, len(data)) + data)
        if len(part) % 2:
            level = not level
        pos = end

    head = b"<SALEAE>" + struct.pack("<IIBdQdBBQ", BIN_VERSION, DIGITAL_BIN_TYPE, 1, float(SAMPLE_RATE),
                                     start_ms, start_frac_ms, 0, 0, len(chunks))
    return head + b"".join(chunks)


def channel_ref(index):
    return {"category": "legacy", "type": "Digital", "deviceChannel": index}


def build_meta(names, start_ms, start_frac_ms, duration_sec, notes):
    capabilities = []
    for i in range(MAX_CHANNELS):
        capabilities.append({"type": "Digital", "index": i, "capability": "Toggleable"})
        capabilities.append({"type": "Analog", "index": i, "capability": "Toggleable"})
    rates = [125000000, 100000000, 50000000, 25000000, 20000000, 12500000, 10000000, 6250000, 5000000,
             4000000, 2500000, 2000000, 1000000]
    data = {
        "renderViewState": {"type": "PanAndZoom", "leftEdgeTimeSec": 0, "timeScaleSeconds": duration_sec},
        "captureStartTime": {"unixTimeMilliseconds": start_ms, "fractionalMilliseconds": start_frac_ms},
        "timingMarkers": {"markers": {}, "pairs": {}},
        "measurements": [],
        "highLevelAnalyzers": [],
        "analyzers": [],
        "rowsSettings": [{"id": str(uuid.uuid4()), "height": 45, "isMarkedHidden": False, "type": "channel",
                          "name": name, "channel": channel_ref(i)} for i, name in enumerate(names)],
        "captureSettings": {
            "bufferSizeMb": 3072,
            "timerModeSettings": {"stopAfterSeconds": duration_sec},
            "commonCaptureSettings": {"trimAfterCapture": False, "trimTimeSeconds": 0},
            "triggerSettings": {
                "eventChannel": channel_ref(0),
                "triggerSourceGeneration": 0,
                "scopeEventType": "Rising",
                "scopeThreshold": 1,
                "scopeHysteresisPercentage": 0.02,
                "digitalEventType": "Rising",
                "digitalLinkedChannels": [],
                "digitalLegacyPostTriggerBufferSeconds": 1,
                "mode": "Auto",
                "holdOffSeconds": 0.001,
                "pulseDuration": {"min": 0.001, "max": 0.01},
                "realTriggerTimeoutViewRatio": 4,
                "minRealTriggerTimeoutSeconds": 1,
                "autoTriggerTimeoutViewRatio": 2,
            },
            "captureMode": "Timer",
            "captureTriggerType": "Signal",
        },
        "legacyDevice": {
            "deviceId": DEVICE_ID,
            "name": "Logic Pro 16",
            "deviceType": "LogicPro16",
            "isSimulation": True,
            "capabilities": {
                "channelCapabilities": capabilities,
                "sampleRateOptions": [{"digital": r} for r in rates],
                "digitalThresholdOptions": [{"description": "1.2 Volts"}, {"description": "1.8 Volts"},
                                            {"description": "3.3+ Volts"}],
                "isPhysicalDevice": False,
            },
        },
        "legacySettings": {
            "enabledChannels": [{"type": "Digital", "index": i} for i in range(len(names))],
            "sampleRate": {"digital": SAMPLE_RATE},
            "digitalThreshold": {"description": "3.3+ Volts"},
            "glitchFilter": {"enabled": False, "channels": []},
        },
        "digitalTriggerTime": -1,
        "name": "Session 0",
        "dataTable": {"columns": {
            "analyzerIdentifier": {"isActive": True, "width": 18, "isDefault": True,
                                   "baseKey": "analyzerIdentifier", "excludeFromSearch": True},
            "frameType": {"isActive": True, "width": 75, "isDefault": True, "baseKey": "frameType",
                          "excludeFromSearch": False},
            "start": {"isActive": True, "width": 110, "isDefault": True, "baseKey": "start",
                      "excludeFromSearch": True},
            "duration": {"isActive": True, "width": 80, "isDefault": True, "baseKey": "duration",
                         "excludeFromSearch": True},
        }},
        "analyzerTrigger": {"settings": {"searchQuery": "", "holdoffSeconds": 0.2}},
        "timeManager": {"t0": {"type": "startOfCapture"}},
        "captureNotes": notes,
    }
    bin_data = [{"dataId": {"value": "%s/digital/%d" % (DEVICE_ID, i)}, "category": "legacy", "type": "Digital",
                 "deviceChannel": i, "file": "./digital-%d.bin" % i} for i in range(len(names))]
    return {"version": META_VERSION, "data": data, "binData": bin_data}


def capture_start_ms(path):
    """Wall-clock start from the re_YYMMDD_HHMMSS file name if present, else the file's modification time."""
    m = re.search(r"(\d{6})_(\d{6})", os.path.basename(path))
    if m:
        try:
            dt = datetime.datetime.strptime(m.group(1) + m.group(2), "%y%m%d%H%M%S")
            return int(dt.timestamp() * 1000)
        except ValueError:
            pass
    return int(os.path.getmtime(path) * 1000)


def convert(src, dst, ecu_time, include_all, log=print):
    header, rows = read_teeth_csv(src)
    if not rows:
        raise ValueError("no events")
    times, channels = build_channels(header, rows, include_all, log)

    first = times[0]
    t0 = 0.0 if ecu_time else first
    samples, nudged = to_samples(times, t0)
    # in ECU-time mode the capture starts at ECU boot with every channel at its first logged level
    start_sample = 0
    end_sample = samples[-1] + POST_ROLL_SAMPLES
    duration_sec = end_sample / SAMPLE_RATE

    start_ms = capture_start_ms(src)
    start_frac_ms = 0.0
    if ecu_time:
        notes = "Converted from %s. Logic time = ECU time (Time[s] column)." % os.path.basename(src)
    else:
        notes = "Converted from %s. Logic t=0 is ECU time %.6f s (Time[s] column)." % (os.path.basename(src), first)

    names = [name for name, _ in channels]
    meta = build_meta(names, start_ms, start_frac_ms, duration_sec, notes)

    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        for i, (name, levels) in enumerate(channels):
            z.writestr("digital-%d.bin" % i, digital_bin(levels, samples, start_sample, end_sample,
                                                         start_ms, start_frac_ms))
        z.writestr("trigger-store.bin", TRIGGER_STORE)
        z.writestr("meta.json", json.dumps(meta, separators=(",", ":")))
    with open(dst, "wb") as f:
        f.write(buf.getvalue())

    log("%s -> %s: %d events, %.3f s, channels: %s" % (src, dst, len(rows), duration_sec, ", ".join(names)))
    if nudged:
        log("  note: %d events shared a timestamp with the previous event and were moved 1 us later" % nudged)


def main():
    parser = argparse.ArgumentParser(description="Convert rusEFI CSV .teeth trigger logs to Saleae Logic 2 .sal")
    parser.add_argument("inputs", nargs="+", help=".teeth files")
    parser.add_argument("-o", "--output", help="output .sal (single input only); default: input name with .sal")
    parser.add_argument("--ecu-time", action="store_true",
                        help="keep ECU time on the Logic time axis (capture starts at ECU boot)")
    parser.add_argument("--all", action="store_true", help="also include channels that never go high")
    args = parser.parse_args()

    if args.output and len(args.inputs) > 1:
        parser.error("--output needs exactly one input")

    failed = 0
    for src in args.inputs:
        dst = args.output or os.path.splitext(src)[0] + ".sal"
        try:
            convert(src, dst, args.ecu_time, args.all)
        except (ValueError, KeyError) as e:
            print("%s: skipped: %s" % (src, e), file=sys.stderr)
            failed += 1
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
