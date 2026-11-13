"""Reader for MLG binary datalogs ("MLVLG": TunerStudio, MegaLogViewer and the rusEFI SD-card logger).

Layout (everything big-endian), checked against real Impact ECU logs:

Header, format 2 (24 bytes)::

    char[6] "MLVLG\\0"   u16 format version   u32 unix timestamp   u32 infoDataStart
    u32 dataBeginIndex   u16 recordLength (payload bytes)   u16 numFields

Format 1 is the same with a 16-bit infoDataStart (22 bytes) and 55-byte field records without a category.

Field record, format 2 (89 bytes)::

    u8 type (0..7 = u8 i8 u16 i16 u32 i32 i64 f32; 10..12 = u8/u16/u32 bit fields)
    char[34] name   char[10] units   u8 display style   f32 scale   f32 transform   i8 digits   char[34] category

Blocks from dataBeginIndex on::

    data   : u8 0, u8 counter, u16 timestamp (10 us units, wraps), payload, u8 crc (sum of the payload bytes)
    marker : u8 1, u8 counter, u16 timestamp, char[50] text

Physical value = (raw + transform) * scale.  That is TunerStudio's definition; raw * scale + transform is wrong
and only shows up on the handful of channels that carry a transform (the STFT / LTFT banks, dwell deviation).

Two writers produce these files:

* TunerStudio: an info section between the field table and the data (firmware signature, capture date and, in
  the full version, the tune as .msq XML).  The record counter can step by 0, 2 or 3 between records that are
  nevertheless properly aligned, so blocks are walked by their type byte and never rejected on the counter.
* rusEFI on-board SD logger: infoDataStart = 0, and the file is preallocated and padded with 0xFF or 0x00 after
  the last record.  The padding and a possibly half-written last record are dropped.
"""
from __future__ import annotations

import os
import re
import struct
import zlib
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple

import numpy as np

MAGIC = b"MLVLG"
_HEADER_V2 = struct.Struct(">6sHIIIHH")
_HEADER_V1 = struct.Struct(">6sHIHIHH")
_FIELD_V2 = struct.Struct(">B34s10sBffb34s")
_FIELD_V1 = struct.Struct(">B34s10sBffb")
_BITFIELD_V2 = struct.Struct(">B34s10sBBIB3s34s")
_MARKER_BYTES = 54
_FRAME_BYTES = 5            # block type, counter, u16 timestamp ... crc
ECU_PERIOD_CHANNEL = "outputRequestPeriod"      # microseconds the ECU saw between two output requests

_TYPE_NUMPY = {0: ">u1", 1: ">i1", 2: ">u2", 3: ">i2", 4: ">u4", 5: ">i4", 6: ">i8", 7: ">f4",
               10: ">u1", 11: ">u2", 12: ">u4"}
_TYPE_NAME = {0: "u8", 1: "i8", 2: "u16", 3: "i16", 4: "u32", 5: "i32", 6: "i64", 7: "f32",
              10: "bits8", 11: "bits16", 12: "bits32"}


class MlgError(Exception):
    """The file is not a datalog this reader understands."""


def _cstr(raw: bytes) -> str:
    return raw.split(b"\0", 1)[0].decode("latin-1").strip()


@dataclass(frozen=True)
class Field:
    """One channel of the log."""

    index: int
    type: int
    name: str
    units: str
    scale: float
    transform: float
    digits: int
    category: str = ""

    @property
    def type_name(self) -> str:
        return _TYPE_NAME.get(self.type, f"type{self.type}")

    @property
    def is_float(self) -> bool:
        return self.type == 7

    @property
    def resolution(self) -> Optional[float]:
        """Smallest step in physical units, None for float channels."""
        if self.is_float or self.scale == 0:
            return None
        return abs(self.scale)


@dataclass
class LogFile:
    """A decoded datalog.  Channels are converted to float64 on first use and cached."""

    path: str
    fields: List[Field]
    records: np.ndarray                 # structured array, one element per data record
    variant: str                        # "TunerStudio" or "onboard"
    format_version: int
    info_text: str = ""
    signature: Optional[str] = None
    capture_date: Optional[str] = None
    embedded_msq: Optional[str] = None
    markers: List[Tuple[int, str]] = field(default_factory=list)      # (record index, text)
    warnings: List[str] = field(default_factory=list)
    torn: List[int] = field(default_factory=list)                    # records with a wrong checksum
    _by_name: Dict[str, Field] = field(default_factory=dict, repr=False)
    _cache: Dict[str, np.ndarray] = field(default_factory=dict, repr=False)
    _time: Optional[np.ndarray] = field(default=None, repr=False)
    _segments: Optional[List[Tuple[int, int]]] = field(default=None, repr=False)
    _fingerprint: Optional[Tuple[int, int, int]] = field(default=None, repr=False)
    # records that another log, loaded with this one, holds as well (the same minutes of the same ride): they
    # are counted there and left out here.  Set by ``analyze.unique_logs`` for the logs that are analysed together.
    elsewhere: Optional[np.ndarray] = field(default=None, repr=False)

    # ---- channels ---------------------------------------------------------------------------------------------
    @property
    def name(self) -> str:
        return os.path.basename(self.path)

    @property
    def n(self) -> int:
        return int(self.records.shape[0])

    @property
    def names(self) -> List[str]:
        return [f.name for f in self.fields]

    def has(self, name: str) -> bool:
        return name in self._by_name

    def field_of(self, name: str) -> Field:
        try:
            return self._by_name[name]
        except KeyError:
            raise KeyError(f"{self.name}: no channel named {name!r}") from None

    def get(self, name: str) -> np.ndarray:
        """Channel in physical units, float64, one value per record."""
        col = self._cache.get(name)
        if col is None:
            f = self.field_of(name)
            col = self.records[f"f{f.index}"].astype(np.float64)
            if f.transform != 0.0:
                col = col + f.transform
            if f.scale != 1.0:
                col = col * f.scale
            self._cache[name] = col
        return col

    def units(self, name: str) -> str:
        return self.field_of(name).units

    def drop_cache(self) -> None:
        self._cache.clear()

    # ---- time -------------------------------------------------------------------------------------------------
    @property
    def time(self) -> np.ndarray:
        """Seconds since the first record, strictly increasing, one per record.

        Best source: the ECU's own "outputRequestPeriod" channel.  Without it the 16-bit record timestamps give
        the fine timing (10 us resolution); they wrap every 0.655 s and cannot see a logging pause, so the log's
        "Time" channel is used for pauses alone.  "Time" is not a good clock by itself: in TunerStudio logs it
        repeats on 10-15 % of rows although those rows carry fresh data."""
        if self._time is None:
            ticks = self.records["ts"].astype(np.int64)
            dt = (np.diff(ticks) % 65536) * 1e-5
            dt = np.maximum(dt, 1e-5)
            pauses = set()
            # A log the ECU wrote to its SD card carries the ECU's own clock in "Time" (uptime in ms), and that
            # is the time base.  Its "outputRequestPeriod" belongs to whoever polls the ECU over USB at the same
            # moment (a laptop with TunerStudio) and has nothing to do with the spacing of the SD records.
            if self.variant == "onboard" and self.has("Time") and self.n > 2:
                clock = np.diff(self.get("Time"))
                fine = np.isfinite(clock) & (clock > 0) & (clock <= 0.6)
                if float(np.mean(fine)) > 0.8:
                    typical = float(np.median(clock[fine]))
                    jump = np.isfinite(clock) & ((clock > 0.6) | (clock < 0))
                    dt = np.where(fine, clock, typical)
                    dt = np.where(jump, np.maximum(np.abs(np.where(jump, clock, 0.0)), 1.0), dt)
                    self._pauses = sorted((np.flatnonzero(jump) + 1).tolist())
                    self._time = np.concatenate([[0.0], np.cumsum(dt)])
                    return self._time
            # what counts as a pause depends on the logging rate: a log with three records a second has 0.3 s
            # between any two of them
            slow = 4.0 * float(np.median(dt)) if dt.size else 0.0
            if self.has("Time") and self.n > 1:
                coarse = np.diff(self.get("Time"))
                jump = np.isfinite(coarse) & ((coarse > max(0.6, slow)) | (coarse < -0.6))
                dt[jump] = np.maximum(np.abs(coarse[jump]), 1.0)
                pauses.update((np.flatnonzero(jump) + 1).tolist())
            # rusEFI logs how long the ECU waited between two output requests.  That is the spacing of the data
            # itself, and it shows a pause on the very record where the data jumps - the logger's own time stamps
            # show it one or two records late.
            if self.has(ECU_PERIOD_CHANNEL) and self.n > 2:
                period = self.get(ECU_PERIOD_CHANNEL)[1:] * 1e-6
                med = float(np.median(period))
                if med > 0 and 0.5 < med / float(np.median(dt)) < 2.0:
                    gap = period > max(0.25, slow)
                    pauses.update((np.flatnonzero(gap) + 1).tolist())
                    dt = np.where(gap, np.maximum(dt, 1.0), np.maximum(period, 1e-5))
            self._pauses: List[int] = sorted(pauses)
            self._time = np.concatenate([[0.0], np.cumsum(dt)])
        return self._time

    @property
    def median_dt(self) -> float:
        t = self.time
        if t.size < 3:
            return 0.0
        d = np.diff(t)
        d = d[(d > 0) & np.isfinite(d)]
        return float(np.median(d)) if d.size else 0.0

    @property
    def rate_hz(self) -> float:
        dt = self.median_dt
        return 1.0 / dt if dt > 0 else 0.0

    @property
    def segments(self) -> List[Tuple[int, int]]:
        """Runs of records [start, stop) with no logging pause, time step-back or marker inside."""
        if self._segments is None:
            t = self.time
            n = t.size
            if n == 0:
                self._segments = []
                return self._segments
            dt = np.diff(t)
            gap = max(0.45, 8.0 * self.median_dt)
            breaks = set((np.flatnonzero(dt > gap) + 1).tolist())
            breaks.update(getattr(self, "_pauses", []))
            breaks.update(i for i, _ in self.markers if 0 < i < n)
            # A torn record does not break a segment: its values were replaced by its neighbour's when the file
            # was read and it is never used as a sample (see ``torn``).  Breaking here would cut a log with many
            # torn records into pieces too short to analyse.
            edges = [0] + sorted(breaks) + [n]
            self._segments = [(a, b) for a, b in zip(edges[:-1], edges[1:]) if b > a]
        return self._segments

    @property
    def fingerprint(self) -> Tuple[int, int, int]:
        """Identifies the recorded data itself, whatever the file is called (a copy of a log is the same log)."""
        if self._fingerprint is None:
            data = np.ascontiguousarray(self.records).view(np.uint8)
            self._fingerprint = (self.n, len(self.fields), zlib.crc32(data))
        return self._fingerprint

    @property
    def duration(self) -> float:
        """Seconds of data actually recorded (pauses excluded)."""
        t = self.time
        return float(sum(t[b - 1] - t[a] for a, b in self.segments)) if t.size else 0.0

    def describe(self) -> str:
        return (f"{self.name}: {self.variant} log, {self.n} records at {self.rate_hz:.0f} Hz, {self.duration:.0f} s, "
                f"{len(self.fields)} channels, firmware {self.signature or 'unknown'}")


def same_recording(a: LogFile, b: LogFile) -> Optional[str]:
    """How two logs repeat each other: "same", "first_in_second" (``a`` is the beginning of ``b``),
    "second_in_first", or None when they are different recordings.

    A copy of a log that was made while TunerStudio was still writing it holds the first part of the finished
    file, record for record.  Its last record or two may be cut or torn, so those are not compared."""
    if a is b:
        return "same"
    if a.records.dtype != b.records.dtype or a.names != b.names:
        return None
    if a.fingerprint == b.fingerprint:
        return "same"
    short, long_ = (a, b) if a.n <= b.n else (b, a)
    m = short.n - 2
    if m < 20:
        return None
    width = short.records.dtype.itemsize
    head_s = np.ascontiguousarray(short.records[:16]).view(np.uint8)
    head_l = np.ascontiguousarray(long_.records[:16]).view(np.uint8)
    if not np.array_equal(head_s, head_l):
        return None
    step = max(1, (1 << 24) // width)           # compare in blocks of about 16 MB
    for at in range(0, m, step):
        end = min(at + step, m)
        if not np.array_equal(np.ascontiguousarray(short.records[at:end]).view(np.uint8),
                              np.ascontiguousarray(long_.records[at:end]).view(np.uint8)):
            return None
    return "first_in_second" if short is a else "second_in_first"


# ---- parsing ------------------------------------------------------------------------------------------------------
def _parse_info(info: bytes) -> Tuple[str, Optional[str], Optional[str], Optional[str]]:
    text = info.decode("latin-1")
    xml_at = text.find("<?xml")
    if xml_at < 0:
        xml_at = text.find("<msq")
    head = text if xml_at < 0 else text[:xml_at]
    sig = re.search(r'"([^"\r\n]*rusEFI[^"\r\n]*)"', head)
    date = re.search(r"Capture Date: ([^\",\r\n]*)", head)
    msq = None
    if xml_at >= 0:
        end = text.find("</msq>", xml_at)
        if end >= 0:
            msq = text[xml_at:end + len("</msq>")]
    return (head.replace("\0", "").strip(), sig.group(1).strip() if sig else None,
            date.group(1).strip() if date else None, msq)


def _read_fields(raw: bytes, offset: int, count: int, version: int, path: str) -> Tuple[List[Field], int]:
    size = _FIELD_V2.size if version >= 2 else _FIELD_V1.size
    fields: List[Field] = []
    seen: Dict[str, int] = {}
    for i in range(count):
        if offset + size > len(raw):
            raise MlgError(f"{path}: the channel table is cut short at channel {i}")
        ftype = raw[offset]
        if ftype not in _TYPE_NUMPY:
            raise MlgError(f"{path}: channel {i} has an unknown type code {ftype}")
        if version >= 2 and ftype >= 10:
            _t, name, units, _style, _bstyle, _names_idx, _bits, _pad, cat = _BITFIELD_V2.unpack_from(raw, offset)
            scale, transform, digits = 1.0, 0.0, 0
        elif version >= 2:
            _t, name, units, _style, scale, transform, digits, cat = _FIELD_V2.unpack_from(raw, offset)
        else:
            _t, name, units, _style, scale, transform, digits = _FIELD_V1.unpack_from(raw, offset)
            cat = b""
        label = _cstr(name)
        k = seen.get(label, 0) + 1
        seen[label] = k
        if k > 1:
            label = f"{label} ({k})"
        fields.append(Field(i, ftype, label, _cstr(units), float(scale), float(transform), int(digits), _cstr(cat)))
        offset += size
    return fields, offset


def _is_filler(chunk: np.ndarray) -> bool:
    return chunk.size == 0 or bool(np.all(chunk == 0) or np.all(chunk == 0xFF))


def _walk_blocks(raw: bytes, begin: int, stride: int) -> Tuple[List[Tuple[int, int]], List[Tuple[int, str]], int]:
    """Runs of data records as (byte offset, record count), the markers, and the offset where the walk stopped."""
    view = np.frombuffer(raw, dtype=np.uint8)
    runs: List[Tuple[int, int]] = []
    markers: List[Tuple[int, str]] = []
    pos = begin
    total = 0
    n = len(raw)
    while pos + stride <= n:
        avail = (n - pos) // stride
        types = view[pos:pos + avail * stride:stride]
        bad = np.flatnonzero(types != 0)
        count = int(bad[0]) if bad.size else avail
        if count:
            runs.append((pos, count))
            total += count
            pos += count * stride
        if not bad.size:
            break
        if view[pos] == 1 and pos + _MARKER_BYTES <= n:
            markers.append((total, _cstr(raw[pos + 4:pos + _MARKER_BYTES])))
            pos += _MARKER_BYTES
            continue
        break
    return runs, markers, pos


def read_mlg(path: str) -> LogFile:
    """Read a datalog.  Raises :class:`MlgError` when the file does not match the documented layout."""
    # read into a buffer that can be written to: the few torn records of a large log are then repaired in place
    # instead of copying a recording that may be over a gigabyte
    raw = bytearray(os.path.getsize(path))
    with open(path, "rb") as fh:
        got = fh.readinto(raw)
    if got != len(raw):
        del raw[got:]
    if len(raw) < _HEADER_V1.size or not raw.startswith(MAGIC):
        raise MlgError(f"{path}: not an MLG datalog (it does not start with 'MLVLG')")
    version = struct.unpack_from(">H", raw, 6)[0]
    if len(raw) < (_HEADER_V2.size if version >= 2 else _HEADER_V1.size):
        raise MlgError(f"{path}: the file ends inside its header")
    if version >= 2:
        _magic, version, _stamp, info_start, data_begin, rec_len, n_fields = _HEADER_V2.unpack_from(raw, 0)
        table_at = _HEADER_V2.size
    else:
        _magic, version, _stamp, info_start, data_begin, rec_len, n_fields = _HEADER_V1.unpack_from(raw, 0)
        table_at = _HEADER_V1.size
    fields, table_end = _read_fields(raw, table_at, n_fields, version, path)
    payload = sum(np.dtype(_TYPE_NUMPY[f.type]).itemsize for f in fields)
    if payload != rec_len:
        raise MlgError(f"{path}: the channels add up to {payload} bytes but the header says {rec_len} per record")
    if not (table_end <= data_begin <= len(raw)):
        raise MlgError(f"{path}: the header points outside the file (data at {data_begin}, size {len(raw)})")

    warnings: List[str] = []
    if info_start == 0:
        variant = "onboard"
        info = b""
    else:
        variant = "TunerStudio"
        if not (table_end <= info_start <= data_begin):
            raise MlgError(f"{path}: inconsistent header offsets (info {info_start}, data {data_begin})")
        info = raw[info_start:data_begin]
    info_text, signature, capture_date, msq = _parse_info(info)

    stride = rec_len + _FRAME_BYTES
    runs, markers, stopped = _walk_blocks(raw, data_begin, stride)
    dtype = np.dtype([("blk", ">u1"), ("cnt", ">u1"), ("ts", ">u2")]
                     + [(f"f{f.index}", _TYPE_NUMPY[f.type]) for f in fields] + [("crc", ">u1")])
    assert dtype.itemsize == stride
    if not runs:
        raise MlgError(f"{path}: no data records")
    if len(runs) == 1:
        records = np.frombuffer(raw, dtype=dtype, count=runs[0][1], offset=runs[0][0])
    else:
        records = np.concatenate([np.frombuffer(raw, dtype=dtype, count=c, offset=o) for o, c in runs])

    # The ECU pre-allocates its SD files, so after the last record it wrote the file holds zeros, 0xFF or what an
    # older recording left there.  A record with nothing in it, the ECU clock running backwards, or a record
    # counter that does not follow on is the end.  The counter is the surest sign: an older recording keeps its
    # own count, while its clock may just as well be ahead of the new one as behind it.
    if variant == "onboard":
        as_bytes = records.view(np.uint8).reshape(records.shape[0], stride)
        end = records.shape[0]
        blank = ~as_bytes[:, 4:-1].any(axis=1)
        if blank.any():
            end = int(np.argmax(blank))
        clock = next((f for f in fields if f.name == "Time"), None)
        seconds = None
        if clock is not None and end > 1:
            seconds = (records[f"f{clock.index}"][:end].astype(np.float64) + clock.transform) * clock.scale
            back = np.flatnonzero(np.diff(seconds) < -0.5)
            if back.size:
                end = int(back[0]) + 1
        if end > 2:
            count = np.diff(records["cnt"][:end].astype(np.int32)) % 256
            odd = np.flatnonzero(count != 1)
            if odd.size and seconds is not None:
                # a few records lost by the logger are no end of the recording: the clock then moved on by just
                # that many records
                step = np.diff(seconds[:end])
                usual = step[np.isfinite(step) & (step > 0) & (step <= 0.6)]
                typical = float(np.median(usual)) if usual.size else 0.0
                lost = count[odd].astype(np.float64)
                fits = (typical > 0) & (lost >= 2) & (lost <= 20) & (np.abs(step[odd] - lost * typical) <= 0.5 * typical + 0.01)
                odd = odd[~fits]
            if odd.size:
                end = min(end, int(odd[0]) + 1)
        if end < records.shape[0]:
            warnings.append(f"{records.shape[0] - end} record(s) after the end of the recording were ignored "
                            "(padding, or older data left in the pre-allocated file)")
            records = records[:end]
        if records.shape[0] == 0:
            raise MlgError(f"{path}: no data records")

    # preallocated on-board files: drop the padding (all 0x00 looks like data records) and a torn last record
    as_bytes = records.view(np.uint8).reshape(records.shape[0], stride)
    keep = records.shape[0]
    while keep > 0 and _is_filler(as_bytes[keep - 1]):
        keep -= 1
    dropped = records.shape[0] - keep
    if dropped:
        if keep > 0:
            last = as_bytes[keep - 1]
            if (int(last[4:-1].sum()) & 0xFF) != int(last[-1]):
                keep -= 1
                dropped += 1
        warnings.append(f"{dropped} padding or incomplete record(s) after the last written record were ignored")
        records = records[:keep]
    if records.shape[0] == 0:
        raise MlgError(f"{path}: no data records")
    tail = np.frombuffer(raw, dtype=np.uint8, offset=stopped)
    if tail.size >= stride and _is_filler(tail) and not dropped:
        warnings.append(f"{tail.size} bytes of padding after the last written record were ignored")
    if tail.size and not _is_filler(tail) and tail.size >= stride:
        warnings.append(f"reading stopped {tail.size} bytes before the end of the file at a block of unknown type "
                        f"{int(tail[0])}; the records before it were used")
    elif 0 < tail.size < stride and not _is_filler(tail):
        warnings.append(f"{tail.size} trailing bytes after the last complete record were ignored (truncated log?)")
    # A record whose checksum does not match is torn: the logger mixed two samples in it.  TunerStudio writes a
    # few of these per log; they are kept in place (so indices and timing stay intact) but belong to no segment.
    as_bytes = records.view(np.uint8).reshape(records.shape[0], stride)
    crc_ok = (as_bytes[:, 4:-1].sum(axis=1, dtype=np.uint32) & 0xFF) == as_bytes[:, -1]
    torn: List[int] = []
    if not crc_ok.all():
        if np.mean(~crc_ok) < 0.2:
            torn = np.flatnonzero(~crc_ok).tolist()
            warnings.append(f"{len(torn)} torn record(s) with a wrong checksum were skipped")
            # The torn records stay in place so that indices and timing hold, but carry the values of the last
            # good record before them: nothing downstream then meets a garbage number in a window it scans.
            good = np.flatnonzero(crc_ok)
            if good.size:
                if not records.flags.writeable:
                    records = records.copy()
                as_bytes = records.view(np.uint8).reshape(records.shape[0], stride)
                at = np.searchsorted(good, torn, side="right") - 1
                source = good[np.maximum(at, 0)]
                as_bytes[torn, 4:-1] = as_bytes[source, 4:-1]
        else:
            warnings.append("this log carries no usable record checksums; records could not be verified")
    steps = np.diff(records["cnt"].astype(np.int32)) % 256
    odd = int(np.count_nonzero(steps != 1))
    if odd and odd > max(3, 0.01 * steps.size):
        warnings.append(f"the record counter skips or repeats {odd} times: the logger dropped data, timing may have holes")

    log = LogFile(path=path, fields=fields, records=records, variant=variant, format_version=version,
                  info_text=info_text, signature=signature, capture_date=capture_date, embedded_msq=msq,
                  markers=markers, warnings=warnings, torn=torn)
    log._by_name = {f.name: f for f in fields}
    if log.has("Time") and log.n > 5:
        # Below two records a second nothing can be told about which reading belongs to which moment, and the
        # 16-bit record time stamps (which wrap every 0.655 s) no longer give the spacing either.
        step = np.diff(log.get("Time"))
        step = step[np.isfinite(step) & (step > 0)]
        if step.size and float(np.median(step)) > 0.5:
            warnings.append(f"this log holds fewer than two records a second (one every {float(np.median(step)):.1f} s): "
                            "that is too slow to tell which reading belongs to which moment, and it is of no use here")
    return log
