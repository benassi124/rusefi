"""Reading logs and tunes, and writing a tune back."""
import numpy as np
import pytest

import synth
from ta import mlg, tune as tune_mod
from ta.msq import Msq, differing_constants
from ta.tune import FRONT, REAR


def _simple(tmp_path, **kw):
    t = np.arange(0, 2.0, 0.02)
    cols = {name: np.zeros(t.size) for name, *_ in synth.CHANNELS}
    cols["Time"] = t
    cols["RPM"] = np.linspace(1000, 3000, t.size)
    cols["STFT: Bank 1"] = np.full(t.size, -4.0)
    cols["STFT: Bank 2"] = np.full(t.size, 2.5)
    cols["outputRequestPeriod"] = np.full(t.size, 20000.0)
    path = str(tmp_path / "log.mlg")
    synth.write_mlg(path, synth.CHANNELS, cols, t, **kw)
    return path, t, cols


def test_transform_is_added_before_scaling(tmp_path):
    path, _t, cols = _simple(tmp_path)
    log = mlg.read_mlg(path)
    # raw 0.96 with transform -1 and scale 100 is -4 %, not 95
    assert np.allclose(log.get("STFT: Bank 1"), -4.0, atol=1e-3)
    assert np.allclose(log.get("STFT: Bank 2"), 2.5, atol=1e-3)
    assert np.allclose(log.get("RPM"), np.rint(cols["RPM"]))
    assert log.signature == "rusEFI test.hd81"
    assert log.variant == "TunerStudio"


def test_time_base_and_pause(tmp_path):
    t = np.arange(0, 4.0, 0.02)
    cols = {name: np.zeros(t.size) for name, *_ in synth.CHANNELS}
    period = np.full(t.size, 20000.0)
    period[100] = 300e6                      # the ECU saw a five-minute pause before record 100
    cols["outputRequestPeriod"] = period
    cols["Time"] = t                         # the logger's own clock does not show it
    path = str(tmp_path / "pause.mlg")
    synth.write_mlg(path, synth.CHANNELS, cols, t)
    log = mlg.read_mlg(path)
    assert log.segments == [(0, 100), (100, t.size)]
    assert abs(log.rate_hz - 50.0) < 1.0
    assert abs(log.duration - (t.size - 2) * 0.02) < 0.05


def test_onboard_padding_is_dropped(tmp_path):
    for pad_byte in (0xFF, 0x00):
        path, t, _cols = _simple(tmp_path, onboard=True, pad=5000, pad_byte=pad_byte)
        log = mlg.read_mlg(path)
        assert log.variant == "onboard"
        assert log.n == t.size
        assert any("padding" in w for w in log.warnings)


def test_marker_block_is_walked(tmp_path):
    path, t, _cols = _simple(tmp_path, marker_at=40)
    log = mlg.read_mlg(path)
    assert log.n == t.size
    assert log.markers == [(40, "MARK 001")]
    assert (40, t.size) in log.segments


def test_not_a_log(tmp_path):
    p = tmp_path / "x.mlg"
    p.write_bytes(b"hello world, this is not a datalog at all")
    with pytest.raises(mlg.MlgError):
        mlg.read_mlg(str(p))


def test_tune_tables_and_patch(tmp_path):
    rear, front = synth.base_tables()
    text = synth.make_msq(rear, front)
    p = tmp_path / "tune.msq"
    p.write_bytes(text.encode("latin-1"))
    tn = tune_mod.load_tune(str(p))
    assert tn.shape == (len(synth.LOAD_BINS), len(synth.RPM_BINS))
    assert np.allclose(tn.ve[REAR].values, rear) and np.allclose(tn.ve[FRONT].values, front)
    assert tn.separate_front
    # lookup equals the node value on a node and interpolates between nodes
    assert tn.ve[REAR].interp(2000, 40) == pytest.approx(rear[2, 2])
    assert tn.ve[REAR].interp(2250, 40) == pytest.approx((rear[2, 2] + rear[2, 3]) / 2)
    assert tn.ve[REAR].interp(9000, 500) == pytest.approx(rear[-1, -1])

    new_rear = rear.copy()
    new_rear[3, 4] += 7.26
    out = tn.with_tables({REAR: new_rear, FRONT: front})
    assert differing_constants(tn.msq, out) == ["veTable"]
    assert len(out.text) == len(text)
    again = tune_mod.tune_from_msq(Msq(out.text))
    assert again.ve[REAR].values[3, 4] == pytest.approx(round(rear[3, 4] + 7.26, 1))
    # everything outside the one constant is byte-identical
    a, b = text.split("veTable")[0], out.text.split("veTable")[0]
    assert a == b


def test_paste_block_is_top_row_first(tmp_path):
    rear, front = synth.base_tables()
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)))
    lines = tn.ve[REAR].to_paste().split("\n")
    assert len(lines) == len(synth.LOAD_BINS)
    assert lines[0].endswith("\t")
    assert float(lines[0].split("\t")[0]) == pytest.approx(rear[-1, 0])      # highest load row first
    assert float(lines[-1].split("\t")[0]) == pytest.approx(rear[0, 0])
