"""Read constants from a TunerStudio ``.msq`` tune and patch them without disturbing the rest of the file.

The tune is handled as text decoded with latin-1 (a lossless byte mapping) and located with regular expressions
rather than an XML library, so a patched file differs from the original only inside the value text of the
constants that were changed.  Line endings, indentation and attribute order are preserved.

TunerStudio writes array constants as one text line per row and scalars inline::

    <constant cols="24" digits="1" name="veTable" rows="16" units="%">
             48.5 58.4 ...
          </constant>
    <constant digits="1" name="stft_deadband" units="%">0.2</constant>

String constants are quoted.  Numbers are written like Python's ``repr`` of a float rounded to ``digits``.

The rusEFI console writes tunes too (``CurrentTune.msq``).  Its files have plain line feeds, text constants without
quotes, and a constant with no value as an empty tag, ``<constant name="vehicleName"/>``.
"""
from __future__ import annotations

import os
import re
from dataclasses import dataclass
from typing import Dict, Iterable, List, Optional, Union

import numpy as np

# a constant with its value, or an empty tag: the tag must not be taken as the opening of the next constant
_CONST_RE = re.compile(r"<constant\b([^>]*?)(?:/>|>(.*?)</constant>)", re.S)
_ATTR_RE = re.compile(r'(\w+)="([^"]*)"')


class MsqError(Exception):
    """A constant is missing or malformed."""


@dataclass
class Constant:
    name: str
    attrs: Dict[str, str]
    inner: str
    inner_start: int
    inner_end: int
    empty_tag: bool = False         # written as <constant .../>: there is no value text that could be replaced

    @property
    def digits(self) -> Optional[int]:
        d = self.attrs.get("digits")
        return int(d) if d is not None and d.isdigit() else None

    @property
    def write_digits(self) -> int:
        """Decimals to write this constant's numbers with: its digits attribute, or failing that the decimals
        its own numbers carry.  (Writing a table that has no digits attribute in whole numbers would round every
        cell of it, the ones nobody changed included.)"""
        if self.digits is not None:
            return self.digits
        most = 0
        for token in self.inner.split():
            m = re.fullmatch(r"[-+]?\d+\.(\d+)", token)
            if m:
                most = max(most, len(m.group(1)))
        return min(most, 6)

    @property
    def rows(self) -> Optional[int]:
        r = self.attrs.get("rows")
        return int(r) if r else None

    @property
    def cols(self) -> Optional[int]:
        c = self.attrs.get("cols")
        return int(c) if c else None

    @property
    def units(self) -> str:
        return self.attrs.get("units", "")

    @property
    def is_string(self) -> bool:
        s = self.inner.strip()
        return s.startswith('"') and s.endswith('"')

    @property
    def is_array(self) -> bool:
        return self.rows is not None or self.cols is not None

    def value(self) -> Union[float, str, np.ndarray]:
        s = self.inner.strip()
        if self.is_string:
            return s[1:-1]
        toks = s.split()
        if not toks:
            raise MsqError(f"constant {self.name} is empty")
        try:
            nums = [float(t) for t in toks]
        except ValueError:
            return s
        if self.is_array:
            arr = np.asarray(nums, dtype=np.float64)
            if self.rows and self.cols and self.rows * self.cols == arr.size and self.cols > 1:
                arr = arr.reshape(self.rows, self.cols)
            return arr
        return nums[0] if len(nums) == 1 else np.asarray(nums)


def format_value(v: float, digits: Optional[int]) -> str:
    """Format a number the way TunerStudio writes it."""
    d = 0 if digits is None else max(0, digits)
    r = round(float(v), d)
    if r == 0:
        r = 0.0
    s = repr(float(r))
    if "e" in s or "E" in s:
        s = f"{r:.{d}f}"
        if "." not in s:
            s += ".0"
    return s


class Msq:
    """A tune document; ``text`` is the latin-1 decoded file."""

    def __init__(self, text: str, path: str = ""):
        self.text = text
        self.path = path
        self._index: Dict[str, Constant] = {}
        for m in _CONST_RE.finditer(text):
            attrs = dict(_ATTR_RE.findall(m.group(1)))
            name = attrs.get("name")
            if not name:
                continue
            if m.group(2) is None:
                self._index.setdefault(name, Constant(name, attrs, "", m.end(), m.end(), empty_tag=True))
            else:
                self._index.setdefault(name, Constant(name, attrs, m.group(2), m.start(2), m.end(2)))

    @classmethod
    def from_file(cls, path: str) -> "Msq":
        with open(path, "rb") as fh:
            data = fh.read()
        if data.startswith(b"MLVLG"):
            # a datalog can carry a tune inside it, but it is not one: saving it "patched" would write the log
            raise MsqError(f"{os.path.basename(path)} is a datalog, not a tune")
        return cls(data.decode("latin-1"), path)

    def save(self, path: str) -> None:
        with open(path, "wb") as fh:
            fh.write(self.text.encode("latin-1"))

    # ---- access -------------------------------------------------------------------------------------------------
    def names(self) -> List[str]:
        return list(self._index)

    def has(self, name: str) -> bool:
        return name in self._index

    def constant(self, name: str) -> Constant:
        try:
            return self._index[name]
        except KeyError:
            raise MsqError(f"constant {name!r} not found in the tune") from None

    def array(self, name: str) -> np.ndarray:
        v = self.constant(name).value()
        if isinstance(v, str):
            raise MsqError(f"constant {name!r} is text, not numbers")
        return np.atleast_1d(np.asarray(v, dtype=np.float64))

    def number(self, name: str, default: float = float("nan")) -> float:
        """A single number; ``default`` when the constant is missing, empty or text."""
        c = self._index.get(name)
        if c is None or not c.inner.strip():
            return default
        v = c.value()
        if isinstance(v, str):
            return default
        return float(np.asarray(v).ravel()[0])

    def string(self, name: str, default: str = "") -> str:
        """A text constant; ``default`` when it is missing or empty (an empty name is not an error).

        The document is held as latin-1 so that every byte survives a save.  A tune that declares UTF-8 (the
        rusEFI console writes those) has its text turned back into the letters that were meant."""
        c = self._index.get(name)
        if c is None or not c.inner.strip():
            return default
        v = c.value()
        if isinstance(v, str):
            if self.declares_utf8:
                try:
                    return v.encode("latin-1").decode("utf-8")
                except (UnicodeEncodeError, UnicodeDecodeError):
                    return v
            return v
        return format_value(float(np.asarray(v).ravel()[0]), c.digits)

    @property
    def declares_utf8(self) -> bool:
        m = re.match(r'\s*<\?xml[^>]*encoding="([^"]*)"', self.text[:200])
        return bool(m) and m.group(1).strip().lower().replace("-", "") == "utf8"

    @property
    def signature(self) -> Optional[str]:
        m = re.search(r'<versionInfo\b[^>]*\bsignature="([^"]*)"', self.text)
        return m.group(1) if m else None

    @property
    def write_date(self) -> Optional[str]:
        m = re.search(r'\bwriteDate="([^"]*)"', self.text)
        return m.group(1) if m else None

    # ---- patching -----------------------------------------------------------------------------------------------
    def _render_array(self, c: Constant, values: np.ndarray) -> str:
        inner = c.inner
        sep = "\r\n" if "\r\n" in inner else "\n"
        lines = inner.split(sep)
        value_lines = [ln for ln in lines[1:-1] if ln.strip()]
        arr = np.asarray(values, dtype=np.float64)
        rows, cols = c.rows or arr.size, c.cols or 1
        if arr.size != rows * cols:
            raise MsqError(f"constant {c.name}: expected {rows}x{cols} = {rows * cols} values, got {arr.size}")
        if len(lines) < 3 or not value_lines:
            return " ".join(format_value(v, c.write_digits) for v in arr.ravel())
        m = re.match(r"^(\s*)", value_lines[0])
        prefix = m.group(1) if m else ""
        trailing = " " if value_lines[0].endswith(" ") else ""
        flat = arr.ravel()
        out = [""]
        for r in range(rows):
            out.append(prefix + " ".join(format_value(v, c.write_digits) for v in flat[r * cols:(r + 1) * cols]) + trailing)
        out.append(lines[-1])
        return sep.join(out)

    def patched(self, updates: Dict[str, Union[float, str, Iterable[float], np.ndarray]]) -> "Msq":
        """A new tune with the given constants replaced and everything else byte-identical."""
        edits = []
        for name, val in updates.items():
            c = self.constant(name)
            if c.empty_tag:
                raise MsqError(f"constant {name!r} has no value in this tune, so there is nothing to replace")
            if isinstance(val, str):
                new_inner = f'"{val}"'
            elif c.is_array:
                new_inner = self._render_array(c, np.asarray(val, dtype=np.float64))
            else:
                new_inner = format_value(float(np.asarray(val).ravel()[0]), c.write_digits)
            edits.append((c.inner_start, c.inner_end, new_inner))
        edits.sort()
        pieces, pos = [], 0
        for start, end, new in edits:
            pieces.append(self.text[pos:start])
            pieces.append(new)
            pos = end
        pieces.append(self.text[pos:])
        return Msq("".join(pieces), self.path)


def differing_constants(a: Msq, b: Msq) -> List[str]:
    """Names of constants whose text differs between two tunes."""
    out = []
    for n in sorted(set(a.names()) | set(b.names())):
        ca, cb = a._index.get(n), b._index.get(n)
        if ca is None or cb is None or ca.inner != cb.inner:
            out.append(n)
    return out


# What a tune file holds that nobody set: space the firmware keeps free, what the ECU learned or measured by
# itself, and what identifies the ECU the file was read from.  Two files of the same tune differ in these.
_NOT_A_SETTING_START = ("UNALLOCATED_SPACE", "unused", "ltft_table_bank", "device_uid")
_NOT_A_SETTING = frozenset(("hash3", "shortUid", "uidSum", "signature", "hwRevision", "byFirmwareVersion",
                            "highSpeedOffsets"))


def _as_written(text: str) -> str:
    """Text of a constant with what differs between two writers of the same value taken out: line ends, white
    space at the ends of lines and of the whole, the quotes around it."""
    lines = [line.rstrip() for line in text.splitlines()]       # splitlines takes every kind of line end
    return "\n".join(lines).strip().strip('"').strip()


def _same_value(a: Constant, b: Constant) -> bool:
    """Do two constants hold the same value, however each file writes it (10 and 10.0, quoted or not, a script
    with one kind of line end or the other)?"""
    try:
        va, vb = a.value(), b.value()
    except MsqError:                                            # an empty constant has no value to parse
        return _as_written(a.inner) == _as_written(b.inner)
    if isinstance(va, str) or isinstance(vb, str):
        return _as_written(str(va)) == _as_written(str(vb))
    xa, xb = np.asarray(va, dtype=np.float64).ravel(), np.asarray(vb, dtype=np.float64).ravel()
    return xa.shape == xb.shape and bool(np.array_equal(xa, xb, equal_nan=True))


def differing_settings(a: Msq, b: Msq) -> List[str]:
    """Names of the settings in which two tunes differ: what a tuner set differently.  A difference in the
    writing alone does not count, and neither does anything nobody set (see above)."""
    out = []
    for n in differing_constants(a, b):
        if n.startswith(_NOT_A_SETTING_START) or n in _NOT_A_SETTING:
            continue
        if a.has(n) and b.has(n) and _same_value(a.constant(n), b.constant(n)):
            continue
        out.append(n)
    return out
