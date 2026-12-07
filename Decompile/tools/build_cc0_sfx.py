#!/usr/bin/env python3
"""Deterministic CC0 layered sound-effect builder for RustedWarfare-Reforge (UI-P005).

Combines verified CC0 1.0 / Public Domain physical dry recordings (archived privately under
`.scratch/.../evidence/UI-P005-002/raw` and `evidence/UI-P005-003/raw`) with clean
procedural sub-bass / harmonic / transient layers into canonical 44100 Hz mono 16-bit PCM WAVs
meeting all UI-P005 §3.3 acoustic and binary invariants:
  - 44-byte canonical RIFF/WAVE header (PCM16, 1 channel, 44100 Hz, zero extra chunks)
  - 0.35 <= peak <= 0.92
  - |mean| < 0.002 (zero DC offset)
  - |sample[0]| <= 4 and |sample[-1]| <= 4 (anti-click smooth micro-envelopes)
  - Duration within the formal specification window per cue
  - 100% byte-for-byte deterministic across repeated runs
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import struct
import subprocess
import sys
import wave
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Dict, Iterable, List, Optional, Sequence, Tuple

import numpy as np

SAMPLE_RATE = 44100
PEAK_MIN = 0.35
PEAK_MAX = 0.92
MEAN_MAX = 0.002
ENDPOINT_MAX = 4
MAX_TOTAL_BYTES = 2 * 1024 * 1024


@dataclass(frozen=True)
class CueSpec:
    index: int
    event_id: str
    filename: str
    scope: str  # "world" (#1~#21) or "ui" (#22~#36)
    min_ms: int
    max_ms: int
    target_peak: float
    fade_in_ms: float
    fade_out_ms: float
    sources: Tuple[str, ...]
    recipe_summary: str


# Formal UI-P005 §3.1(1) world combat & explosion specifications (#1 ~ #21)
WORLD_CUE_SPECS: Tuple[CueSpec, ...] = (
    CueSpec(
        1, "reforge:events/tank-fire", "tank-fire.wav", "world", 200, 280, 0.85, 2.0, 12.0,
        ("fs:127845", "fs:441373"),
        "Tank cannon muzzle blast (fs:127845 + fs:441373 onset transient) + 180->58 Hz clean chest sub",
    ),
    CueSpec(
        2, "reforge:events/naval-main-fire", "naval-main-fire.wav", "world", 380, 520, 0.88, 2.5, 14.0,
        ("fs:448002", "fs:127845"),
        "Heavy naval cannon shockwave (fs:448002 + pitched fs:127845 breech kick) + 120->36 Hz hull sub",
    ),
    CueSpec(
        3, "reforge:events/naval-missile-fire", "naval-missile-fire.wav", "world", 350, 480, 0.80, 2.5, 14.0,
        ("fs:521377", "fs:184274"),
        "Cold-launch tube thump + rocket ignition (fs:521377) + 1.2-8 kHz solid-fuel booster hiss (fs:184274)",
    ),
    CueSpec(
        4, "reforge:events/nuke-launch", "nuke-launch.wav", "world", 1300, 1800, 0.88, 5.0, 15.0,
        ("fs:184274", "fs:521377"),
        "Heavy silo hydraulic sub tremor + pitched ICBM booster roar (fs:184274 + fs:521377)",
    ),
    CueSpec(
        5, "reforge:events/nuke-explode", "nuke-explode.wav", "world", 2000, 2800, 0.90, 2.0, 15.0,
        ("fs:366088", "fs:760509", "fs:609587"),
        "Sharp flash transient (fs:609587) + seismic impact & thunder collapse (fs:366088 + fs:760509) + 90->26 Hz sub dive",
    ),
    CueSpec(
        6, "reforge:events/cannon-fire", "cannon-fire.wav", "world", 260, 360, 0.84, 2.0, 12.0,
        ("fs:441373", "fs:127845"),
        "Long-barrel howitzer bore blast (fs:441373 pitched 0.88x) + metallic breech recoil (fs:127845) + 155->52 Hz sub",
    ),
    CueSpec(
        7, "reforge:events/gun-fire", "gun-fire.wav", "world", 65, 95, 0.78, 2.0, 7.0,
        ("fs:46655", "fs:632821"),
        "Dry carbine muzzle snap (fs:46655) + crisp mechanical bolt transient (fs:632821), zero tail smear",
    ),
    CueSpec(
        8, "reforge:events/autocannon-fire", "autocannon-fire.wav", "world", 100, 140, 0.82, 2.0, 9.0,
        ("fs:632821", "fs:46655"),
        "Compact 20mm autocannon breech snap (fs:632821 pitched 0.88x + fs:46655 high edge) + 210->85 Hz receiver punch",
    ),
    CueSpec(
        9, "reforge:events/heavy-autocannon-fire", "heavy-autocannon-fire.wav", "world", 150, 210, 0.84, 2.0, 10.0,
        ("fs:854186", "fs:441373"),
        "30/40mm single autocannon shot (fs:854186 first shot + fs:441373 punch) + 175->62 Hz mid-low body",
    ),
    CueSpec(
        10, "reforge:events/flak-cannon-fire", "flak-cannon-fire.wav", "world", 250, 350, 0.82, 2.0, 12.0,
        ("fs:609587", "fs:441373"),
        "Hollow flak airburst puff (LPF fs:441373 + 160->68 Hz thud) + crisp shrapnel scatter (fs:609587 pitched 1.18x)",
    ),
    CueSpec(
        11, "reforge:events/missile-hit", "missile-hit.wav", "world", 180, 250, 0.84, 2.0, 11.0,
        ("fs:609587", "fs:182429"),
        "Compact HEAT warhead detonation (fs:609587 + fs:182429) + 190->58 Hz armor impact punch",
    ),
    CueSpec(
        12, "reforge:events/plasma-fire", "plasma-fire.wav", "world", 150, 210, 0.78, 2.0, 10.0,
        ("fs:752035", "fs:189630"),
        "Focused EM plasma pulse (fs:752035 pitched 1.22x) + HV ionization snap (fs:189630) + smooth resonant decay",
    ),
    CueSpec(
        13, "reforge:events/heavy-plasma-fire", "heavy-plasma-fire.wav", "world", 230, 320, 0.84, 2.5, 12.0,
        ("fs:752035", "fs:151243"),
        "Deep magnetic plasma discharge (fs:752035 pitched 0.84x + fs:151243 beam blast) + 240->52 Hz containment sub",
    ),
    CueSpec(
        14, "reforge:events/lightning-burst", "lightning-burst.wav", "world", 210, 300, 0.82, 2.0, 12.0,
        ("fs:189630", "fs:512471"),
        "Real 2-12 kHz HV arc snap (double-layered fs:189630) + crackling zap texture (fs:512471) + 150->54 Hz EM thump",
    ),
    CueSpec(
        15, "reforge:events/laser-deflect-charge", "laser-deflect-charge.wav", "world", 180, 240, 0.76, 3.0, 10.0,
        ("fs:351807", "fs:151243"),
        "Compact upward capacitor charge (time-compressed fs:351807 + fs:151243 shimmer) + clean harmonic pair",
    ),
    CueSpec(
        16, "reforge:events/point-defense-intercept", "point-defense-intercept.wav", "world", 140, 220, 0.80, 2.0, 10.0,
        ("fs:189630", "fs:609587"),
        "Sharp PD laser intercept snap (fs:189630 pitched 1.22x + fast chirp) + mid-air warhead neutralization pop (fs:609587)",
    ),
    CueSpec(
        17, "reforge:events/unit-explode", "unit-explode.wav", "world", 420, 600, 0.86, 2.0, 14.0,
        ("fs:182429", "fs:703248"),
        "Full ordnance detonation (fs:182429) + metallic armor rupture debris (fs:703248) + 135->38 Hz blast sub",
    ),
    CueSpec(
        18, "reforge:events/unit-explode-small", "unit-explode-small.wav", "world", 280, 380, 0.82, 2.0, 12.0,
        ("fs:182429", "fs:609587"),
        "Compact light-unit breakup blast (fs:182429 pitched 1.28x + fs:609587 crack) + 175->58 Hz tight sub",
    ),
    CueSpec(
        19, "reforge:events/building-explode", "building-explode.wav", "world", 750, 1050, 0.88, 2.5, 15.0,
        ("fs:760509", "fs:182429", "fs:703247"),
        "Foundation blast (fs:760509) + +165ms secondary cook-off (fs:182429) + steel/rubble collapse (fs:703247) + 105->30 Hz sub",
    ),
    CueSpec(
        20, "reforge:events/bug-die", "bug-die.wav", "world", 220, 320, 0.80, 2.0, 12.0,
        ("fs:422623", "fs:144945"),
        "Chitin carapace fracture & crunch (fs:422623 + pitched fs:144945) + dampened 150->48 Hz organic thump",
    ),
    CueSpec(
        21, "reforge:events/bug-attack", "bug-attack.wav", "world", 120, 170, 0.78, 2.0, 8.0,
        ("fs:144945", "fs:422623"),
        "Crisp chitin mandible snap (fs:144945 pitched 1.22x) + high-freq carapace scrape (fs:422623) + quick impact thump",
    ),
)

ALL_CUE_SPECS: Tuple[CueSpec, ...] = WORLD_CUE_SPECS


# ---------------------------------------------------------------------------
# Deterministic audio DSP primitives (pure NumPy float64)
# ---------------------------------------------------------------------------

def _biquad_process(x: np.ndarray, b0: float, b1: float, b2: float, a0: float, a1: float, a2: float) -> np.ndarray:
    """Direct Form II Transposed biquad filter (exact deterministic float64)."""
    nb0 = b0 / a0
    nb1 = b1 / a0
    nb2 = b2 / a0
    na1 = a1 / a0
    na2 = a2 / a0
    out = np.empty_like(x, dtype=np.float64)
    z1 = 0.0
    z2 = 0.0
    for i in range(len(x)):
        xi = float(x[i])
        yi = nb0 * xi + z1
        z1 = nb1 * xi - na1 * yi + z2
        z2 = nb2 * xi - na2 * yi
        out[i] = yi
    return out


def lowpass(x: np.ndarray, cutoff_hz: float, q: float = 0.70710678) -> np.ndarray:
    w0 = 2.0 * math.pi * max(20.0, min(cutoff_hz, SAMPLE_RATE * 0.45)) / SAMPLE_RATE
    cos_w = math.cos(w0)
    alpha = math.sin(w0) / (2.0 * q)
    b0 = (1.0 - cos_w) * 0.5
    b1 = 1.0 - cos_w
    b2 = (1.0 - cos_w) * 0.5
    a0 = 1.0 + alpha
    a1 = -2.0 * cos_w
    a2 = 1.0 - alpha
    return _biquad_process(x, b0, b1, b2, a0, a1, a2)


def highpass(x: np.ndarray, cutoff_hz: float, q: float = 0.70710678) -> np.ndarray:
    w0 = 2.0 * math.pi * max(15.0, min(cutoff_hz, SAMPLE_RATE * 0.45)) / SAMPLE_RATE
    cos_w = math.cos(w0)
    alpha = math.sin(w0) / (2.0 * q)
    b0 = (1.0 + cos_w) * 0.5
    b1 = -(1.0 + cos_w)
    b2 = (1.0 + cos_w) * 0.5
    a0 = 1.0 + alpha
    a1 = -2.0 * cos_w
    a2 = 1.0 - alpha
    return _biquad_process(x, b0, b1, b2, a0, a1, a2)


def bandpass(x: np.ndarray, low_hz: float, high_hz: float) -> np.ndarray:
    return lowpass(highpass(x, low_hz), high_hz)


def peaking_eq(x: np.ndarray, freq_hz: float, gain_db: float, q: float = 1.0) -> np.ndarray:
    if abs(gain_db) < 1e-4:
        return x.copy()
    a_amp = 10.0 ** (gain_db / 40.0)
    w0 = 2.0 * math.pi * max(25.0, min(freq_hz, SAMPLE_RATE * 0.45)) / SAMPLE_RATE
    cos_w = math.cos(w0)
    alpha = math.sin(w0) / (2.0 * q)
    b0 = 1.0 + alpha * a_amp
    b1 = -2.0 * cos_w
    b2 = 1.0 - alpha * a_amp
    a0 = 1.0 + alpha / a_amp
    a1 = -2.0 * cos_w
    a2 = 1.0 - alpha / a_amp
    return _biquad_process(x, b0, b1, b2, a0, a1, a2)


def resample_rate(x: np.ndarray, rate: float) -> np.ndarray:
    """Pitch/speed shift by `rate` (>1 faster/higher, <1 slower/deeper)."""
    if len(x) <= 1 or abs(rate - 1.0) < 1e-6:
        return x.copy()
    out_len = max(1, int(round(len(x) / rate)))
    pos = np.linspace(0.0, len(x) - 1, out_len, dtype=np.float64)
    return np.interp(pos, np.arange(len(x), dtype=np.float64), x)


def slice_ms(x: np.ndarray, start_ms: float, dur_ms: float, rate: float = 1.0) -> np.ndarray:
    """Extract a deterministic window from `x` starting at `start_ms` and resampled by `rate`."""
    out_n = max(1, int(round(dur_ms * SAMPLE_RATE / 1000.0)))
    src_start = max(0, int(round(start_ms * SAMPLE_RATE / 1000.0)))
    src_need = max(2, int(math.ceil(out_n * rate)) + 2)
    seg = x[src_start: src_start + src_need]
    if len(seg) < src_need:
        seg = np.pad(seg, (0, src_need - len(seg)))
    shifted = resample_rate(seg, rate)
    if len(shifted) < out_n:
        shifted = np.pad(shifted, (0, out_n - len(shifted)))
    else:
        shifted = shifted[:out_n]
    peak = float(np.max(np.abs(shifted)))
    if peak > 1e-9:
        shifted = shifted / peak
    return shifted


def exp_decay(n: int, tau_ms: float, start_ms: float = 0.0) -> np.ndarray:
    t_ms = np.arange(n, dtype=np.float64) * (1000.0 / SAMPLE_RATE)
    env = np.where(t_ms >= start_ms, np.exp(-(t_ms - start_ms) / max(1.0, tau_ms)), 1.0)
    return env


def cosine_fade(x: np.ndarray, fade_in_ms: float, fade_out_ms: float) -> np.ndarray:
    y = x.copy()
    n = len(y)
    fi = min(n // 2, max(2, int(round(fade_in_ms * SAMPLE_RATE / 1000.0))))
    fo = min(n // 2, max(2, int(round(fade_out_ms * SAMPLE_RATE / 1000.0))))
    in_curve = 0.5 * (1.0 - np.cos(math.pi * np.arange(fi, dtype=np.float64) / fi))
    out_curve = 0.5 * (1.0 + np.cos(math.pi * np.arange(fo, dtype=np.float64) / (fo - 1)))
    y[:fi] *= in_curve
    y[-fo:] *= out_curve
    y[0] = 0.0
    y[-1] = 0.0
    return y


def synth_pitch_drop(
    dur_ms: float,
    f_start: float,
    f_end: float,
    sweep_ms: float,
    tau_ms: float,
    harm2: float = 0.0,
    attack_ms: float = 2.0,
) -> np.ndarray:
    """Clean exponential pitch-drop sine (plus optional soft 2nd harmonic) for chest punch / sub."""
    n = max(1, int(round(dur_ms * SAMPLE_RATE / 1000.0)))
    t = np.arange(n, dtype=np.float64) / SAMPLE_RATE
    t_ms = t * 1000.0
    k = math.log(max(1.0, f_start) / max(1.0, f_end)) / max(1e-4, sweep_ms / 1000.0)
    # Instantaneous freq f(t) = f_end + (f_start - f_end) * exp(-k * t)
    inst_f = f_end + (f_start - f_end) * np.exp(-k * t)
    phase = 2.0 * math.pi * np.cumsum(inst_f) / SAMPLE_RATE
    wave_sig = np.sin(phase)
    if harm2 > 0.0:
        wave_sig = wave_sig + harm2 * np.sin(2.0 * phase)
    atk_n = max(1, int(round(attack_ms * SAMPLE_RATE / 1000.0)))
    env = np.exp(-t_ms / max(1.0, tau_ms))
    if atk_n > 1:
        env[:atk_n] *= np.linspace(0.0, 1.0, atk_n, dtype=np.float64)
    return wave_sig * env


def synth_pitch_rise(
    dur_ms: float,
    f_start: float,
    f_end: float,
    harm2: float = 0.25,
    attack_ms: float = 10.0,
    release_ms: float = 18.0,
) -> np.ndarray:
    n = max(1, int(round(dur_ms * SAMPLE_RATE / 1000.0)))
    u = np.linspace(0.0, 1.0, n, dtype=np.float64)
    inst_f = f_start * ((f_end / f_start) ** (u ** 1.15))
    phase = 2.0 * math.pi * np.cumsum(inst_f) / SAMPLE_RATE
    sig = np.sin(phase) + harm2 * np.sin(2.0 * phase)
    env = np.sin(math.pi * np.clip(u / max(1e-3, attack_ms / dur_ms), 0.0, 1.0) * 0.5)
    rel_start = max(0.0, 1.0 - release_ms / dur_ms)
    rel_mask = u > rel_start
    env[rel_mask] *= 0.5 * (1.0 + np.cos(math.pi * (u[rel_mask] - rel_start) / max(1e-4, 1.0 - rel_start)))
    return sig * env


def place(buf: np.ndarray, layer: np.ndarray, offset_ms: float = 0.0, gain: float = 1.0) -> None:
    off = int(round(offset_ms * SAMPLE_RATE / 1000.0))
    if off >= len(buf):
        return
    src_start = 0
    if off < 0:
        src_start = -off
        off = 0
    copy_n = min(len(buf) - off, len(layer) - src_start)
    if copy_n > 0:
        buf[off: off + copy_n] += layer[src_start: src_start + copy_n] * gain


def soft_saturate(x: np.ndarray, drive: float = 1.25) -> np.ndarray:
    if drive <= 1.0:
        return x.copy()
    return np.tanh(x * drive) / math.tanh(drive)


def finalize_pcm16(
    x: np.ndarray,
    target_peak: float,
    fade_in_ms: float,
    fade_out_ms: float,
    sat_drive: float = 1.15,
) -> np.ndarray:
    """Enforce zero DC, anti-click micro-envelopes, soft warmth, and peak normalization."""
    y = np.asarray(x, dtype=np.float64)
    # Remove any sub-22Hz DC / subsonic drift
    y = highpass(y, 22.0)
    y = y - float(np.mean(y))
    peak0 = float(np.max(np.abs(y)))
    if peak0 < 1e-9:
        raise ValueError("Rendered sound buffer is silent")
    y = y / peak0
    y = soft_saturate(y, sat_drive)
    y = cosine_fade(y, fade_in_ms, fade_out_ms)
    # Second-pass DC removal on interior while preserving exact zero endpoints
    if len(y) > 4:
        win = np.ones(len(y), dtype=np.float64)
        edge = min(len(y) // 4, int(round(max(fade_in_ms, fade_out_ms) * SAMPLE_RATE / 1000.0)))
        if edge > 1:
            win[:edge] = np.linspace(0.0, 1.0, edge)
            win[-edge:] = np.linspace(1.0, 0.0, edge)
        mean_val = float(np.mean(y))
        win_mean = float(np.mean(win))
        if win_mean > 1e-6:
            y = y - (mean_val / win_mean) * win
    y[0] = 0.0
    y[-1] = 0.0
    peak1 = float(np.max(np.abs(y)))
    y = y * (target_peak / max(peak1, 1e-9))
    pcm = np.clip(np.rint(y * 32767.0), -32767, 32767).astype(np.int16)
    pcm[0] = 0
    pcm[-1] = 0
    return pcm


def encode_canonical_wav(pcm: np.ndarray, sample_rate: int = SAMPLE_RATE) -> bytes:
    """Write a canonical 44-byte RIFF/WAVE mono PCM16 file with zero extra chunks."""
    pcm_le = np.asarray(pcm, dtype="<i2").tobytes()
    data_size = len(pcm_le)
    riff_size = 36 + data_size
    byte_rate = sample_rate * 2
    header = struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        riff_size,
        b"WAVE",
        b"fmt ",
        16,           # fmt chunk size
        1,            # PCM
        1,            # mono
        sample_rate,
        byte_rate,
        2,            # block align
        16,           # bits per sample
        b"data",
        data_size,
    )
    assert len(header) == 44
    return header + pcm_le


def decode_raw_audio(path: Path) -> np.ndarray:
    """Decode a verified CC0 raw file (WAV via stdlib or MP3/FLAC/OGG via ffmpeg s16le) to float64."""
    if path.suffix.lower() == ".wav":
        with wave.open(str(path), "rb") as wf:
            ch = wf.getnchannels()
            sw = wf.getsampwidth()
            sr = wf.getframerate()
            raw = wf.readframes(wf.getnframes())
        if sw == 2:
            arr = np.frombuffer(raw, dtype="<i2").astype(np.float64) / 32768.0
            if ch > 1:
                arr = arr.reshape(-1, ch).mean(axis=1)
            if sr != SAMPLE_RATE:
                arr = resample_rate(arr, sr / float(SAMPLE_RATE))
            return arr
    proc = subprocess.run(
        [
            "ffmpeg", "-v", "error", "-i", str(path),
            "-ac", "1", "-ar", str(SAMPLE_RATE), "-f", "s16le", "pipe:1",
        ],
        capture_output=True,
        check=True,
    )
    return np.frombuffer(proc.stdout, dtype="<i2").astype(np.float64) / 32768.0


class RawSampleBank:
    def __init__(self, raw_dirs: Sequence[Path]):
        self.raw_dirs = [Path(d) for d in raw_dirs]
        self._cache: Dict[str, np.ndarray] = {}

    def get(self, source_key: str) -> np.ndarray:
        if source_key in self._cache:
            return self._cache[source_key]
        if not source_key.startswith("fs:"):
            raise KeyError(f"Unsupported raw sample key: {source_key}")
        sid = source_key.split(":", 1)[1]
        for root in self.raw_dirs:
            if not root.is_dir():
                continue
            matches = sorted(root.glob(f"fs_{sid}_*"))
            if matches:
                samples = decode_raw_audio(matches[0])
                self._cache[source_key] = samples
                return samples
        raise FileNotFoundError(f"Missing CC0 raw sample for {source_key} in {[str(d) for d in self.raw_dirs]}")


# ---------------------------------------------------------------------------
# World combat & explosion layered recipes (#1 ~ #21)
# ---------------------------------------------------------------------------

def _buf(dur_ms: float) -> np.ndarray:
    return np.zeros(max(1, int(round(dur_ms * SAMPLE_RATE / 1000.0))), dtype=np.float64)


def build_tank_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 250.0
    out = _buf(dur)
    # Layer A: Tank cannon shockwave & breech blast
    a = highpass(slice_ms(bank.get("fs:127845"), 2.0, dur, rate=1.0), 105.0)
    a = peaking_eq(a, 2400.0, 2.5, 1.0) * exp_decay(len(a), 115.0)
    # Layer B: Punchy front muzzle crack
    b = highpass(slice_ms(bank.get("fs:441373"), 0.0, 145.0, rate=1.05), 220.0) * exp_decay(int(round(145.0 * SAMPLE_RATE / 1000.0)), 52.0)
    # Layer C: Clean 180 -> 58 Hz chest sub punch
    c = synth_pitch_drop(190.0, 180.0, 58.0, 62.0, 68.0, harm2=0.14)
    place(out, a, 0.0, 0.85)
    place(out, b, 0.0, 0.55)
    place(out, c, 0.0, 0.62)
    return out


def build_naval_main_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 460.0
    out = _buf(dur)
    # Layer A: Massive battleship cannon shockwave (exact boom onset at 150ms in fs:448002)
    a = highpass(slice_ms(bank.get("fs:448002"), 150.0, dur, rate=0.96), 65.0) * exp_decay(len(out), 210.0)
    # Layer B: Heavy turret mechanical breech punch
    b = bandpass(slice_ms(bank.get("fs:127845"), 0.0, 240.0, rate=0.82), 120.0, 4800.0) * exp_decay(int(round(240.0 * SAMPLE_RATE / 1000.0)), 100.0)
    # Layer C: Deep 120 -> 36 Hz hull resonance sub
    c = synth_pitch_drop(410.0, 120.0, 36.0, 130.0, 155.0, harm2=0.18)
    place(out, a, 0.0, 0.88)
    place(out, b, 0.0, 0.48)
    place(out, c, 0.0, 0.72)
    return out


def build_naval_missile_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 420.0
    out = _buf(dur)
    # Layer A: Cold-launch pneumatic pop + rocket motor ignite
    a = highpass(slice_ms(bank.get("fs:521377"), 0.0, dur, rate=1.08), 180.0) * exp_decay(len(out), 230.0)
    # Layer B: Real solid-fuel rocket booster 1.2-8 kHz hiss
    b = bandpass(slice_ms(bank.get("fs:184274"), 4.0, dur, rate=1.05), 1150.0, 8200.0) * exp_decay(len(out), 210.0)
    # Layer C: Cold-launch canister ejection thump
    c = synth_pitch_drop(90.0, 165.0, 68.0, 32.0, 30.0, harm2=0.10)
    place(out, a, 0.0, 0.78)
    place(out, b, 10.0, 0.65)
    place(out, c, 0.0, 0.55)
    return out


def build_nuke_launch(bank: RawSampleBank) -> np.ndarray:
    dur = 1560.0
    out = _buf(dur)
    n = len(out)
    t_ms = np.arange(n, dtype=np.float64) * (1000.0 / SAMPLE_RATE)
    # Layer A: Real military missile launch pitched down for colossal ICBM booster roar
    a = highpass(slice_ms(bank.get("fs:184274"), 0.0, dur, rate=0.76), 55.0)
    swell = np.clip(t_ms / 180.0, 0.25, 1.0) * np.where(t_ms > 950.0, np.exp(-(t_ms - 950.0) / 360.0), 1.0)
    a = a * swell
    # Layer B: Secondary rocket exhaust shimmer
    b = bandpass(slice_ms(bank.get("fs:521377"), 0.0, 1300.0, rate=0.88), 700.0, 7500.0) * exp_decay(int(round(1300.0 * SAMPLE_RATE / 1000.0)), 620.0)
    # Layer C: Heavy silo hydraulic latch + restrained deep sub rumble
    latch = synth_pitch_drop(220.0, 110.0, 38.0, 95.0, 85.0, harm2=0.18)
    roar_sub = synth_pitch_rise(1450.0, 36.0, 62.0, harm2=0.16, attack_ms=160.0, release_ms=360.0)
    place(out, a, 0.0, 0.94)
    place(out, b, 120.0, 0.56)
    place(out, latch, 0.0, 0.55)
    place(out, roar_sub, 40.0, 0.18)
    return out


def build_nuke_explode(bank: RawSampleBank) -> np.ndarray:
    dur = 2480.0
    out = _buf(dur)
    # Layer A: Razor-sharp flash detonation transient
    flash = bandpass(slice_ms(bank.get("fs:609587"), 0.0, 220.0, rate=1.12), 450.0, 9000.0) * exp_decay(int(round(220.0 * SAMPLE_RATE / 1000.0)), 65.0)
    # Layer B: Seismic primary shockwave impact
    impact = highpass(slice_ms(bank.get("fs:366088"), 0.0, dur, rate=0.92), 34.0) * exp_decay(len(out), 950.0)
    # Layer C: Colossal second-stage rolling thunder collapse
    roll = bandpass(slice_ms(bank.get("fs:760509"), 50.0, 2320.0, rate=0.95), 50.0, 4800.0) * exp_decay(int(round(2320.0 * SAMPLE_RATE / 1000.0)), 880.0)
    # Layer D: Clean 90 -> 26 Hz ultra-low shockwave sub dive
    sub = synth_pitch_drop(1650.0, 90.0, 26.0, 320.0, 560.0, harm2=0.16)
    place(out, flash, 0.0, 0.72)
    place(out, impact, 0.0, 0.85)
    place(out, roll, 110.0, 0.62)
    place(out, sub, 0.0, 0.75)
    return out


def build_cannon_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 310.0
    out = _buf(dur)
    # Layer A: Long-barrel howitzer bore pressure blast
    a = highpass(slice_ms(bank.get("fs:441373"), 0.0, dur, rate=0.88), 85.0) * exp_decay(len(out), 150.0)
    # Layer B: Metallic breech recoil & barrel ring
    b = bandpass(slice_ms(bank.get("fs:127845"), 28.0, 270.0, rate=1.06), 340.0, 5200.0) * exp_decay(int(round(270.0 * SAMPLE_RATE / 1000.0)), 110.0)
    # Layer C: Bore pressure 155 -> 52 Hz sub
    c = synth_pitch_drop(235.0, 155.0, 52.0, 82.0, 88.0, harm2=0.16)
    place(out, a, 0.0, 0.86)
    place(out, b, 8.0, 0.50)
    place(out, c, 0.0, 0.65)
    return out


def build_gun_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 82.0
    out = _buf(dur)
    # Layer A: Real dry carbine shot onset (398ms in fs:46655) — ultra-crisp, zero tail smear
    a = highpass(slice_ms(bank.get("fs:46655"), 398.0, dur, rate=1.08), 180.0) * exp_decay(len(out), 32.0)
    # Layer B: Crisp bolt strike transient
    b = bandpass(slice_ms(bank.get("fs:632821"), 0.0, 68.0, rate=1.22), 650.0, 9500.0) * exp_decay(int(round(68.0 * SAMPLE_RATE / 1000.0)), 24.0)
    # Layer C: Micro punch to stay audible at low volume without muddying volleys
    c = synth_pitch_drop(45.0, 260.0, 115.0, 16.0, 15.0, harm2=0.10)
    place(out, a, 0.0, 0.90)
    place(out, b, 0.0, 0.52)
    place(out, c, 0.0, 0.34)
    return out


def build_autocannon_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 122.0
    out = _buf(dur)
    # Layer A: Hard mechanical closure + 20mm crack
    a = highpass(slice_ms(bank.get("fs:632821"), 0.0, dur, rate=0.88), 130.0) * exp_decay(len(out), 52.0)
    # Layer B: Crisp armor-piercing upper snap
    b = bandpass(slice_ms(bank.get("fs:46655"), 398.0, 95.0, rate=0.95), 900.0, 8800.0) * exp_decay(int(round(95.0 * SAMPLE_RATE / 1000.0)), 34.0)
    # Layer C: 210 -> 85 Hz receiver punch
    c = synth_pitch_drop(78.0, 210.0, 85.0, 28.0, 28.0, harm2=0.14)
    place(out, a, 0.0, 0.85)
    place(out, b, 0.0, 0.48)
    place(out, c, 0.0, 0.56)
    return out


def build_heavy_autocannon_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 180.0
    out = _buf(dur)
    # Layer A: Authentic 30/40mm heavy autocannon first shot (0..180ms before 2nd shot at 280ms)
    a = highpass(slice_ms(bank.get("fs:854186"), 0.0, dur, rate=0.96), 95.0) * exp_decay(len(out), 82.0)
    # Layer B: Mid-caliber punchy barrel crack
    b = bandpass(slice_ms(bank.get("fs:441373"), 0.0, 145.0, rate=1.16), 260.0, 6200.0) * exp_decay(int(round(145.0 * SAMPLE_RATE / 1000.0)), 58.0)
    # Layer C: Solid 175 -> 62 Hz mid-low punch (heavier than #8)
    c = synth_pitch_drop(130.0, 175.0, 62.0, 48.0, 48.0, harm2=0.16)
    place(out, a, 0.0, 0.90)
    place(out, b, 0.0, 0.55)
    place(out, c, 0.0, 0.64)
    return out


def build_flak_cannon_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 295.0
    out = _buf(dur)
    # Layer A: Crisp high-altitude airburst + metallic shrapnel scatter
    a = bandpass(slice_ms(bank.get("fs:609587"), 0.0, dur, rate=1.18), 420.0, 9500.0) * exp_decay(len(out), 130.0)
    # Layer B: Hollow muffled flak airburst thump
    b = lowpass(slice_ms(bank.get("fs:441373"), 0.0, 160.0, rate=0.92), 680.0) * exp_decay(int(round(160.0 * SAMPLE_RATE / 1000.0)), 62.0)
    # Layer C: 160 -> 68 Hz hollow airburst punch
    c = synth_pitch_drop(140.0, 160.0, 68.0, 46.0, 48.0, harm2=0.10)
    place(out, a, 0.0, 0.85)
    place(out, b, 0.0, 0.60)
    place(out, c, 0.0, 0.55)
    return out


def build_missile_hit(bank: RawSampleBank) -> np.ndarray:
    dur = 220.0
    out = _buf(dur)
    # Layer A: Compact HEAT warhead blast + sharp shatter
    a = highpass(slice_ms(bank.get("fs:609587"), 0.0, dur, rate=1.06), 140.0) * exp_decay(len(out), 92.0)
    # Layer B: Real ordnance explosion body
    b = bandpass(slice_ms(bank.get("fs:182429"), 15.0, 195.0, rate=1.18), 160.0, 5600.0) * exp_decay(int(round(195.0 * SAMPLE_RATE / 1000.0)), 80.0)
    # Layer C: 190 -> 58 Hz armor impact impulse
    c = synth_pitch_drop(140.0, 190.0, 58.0, 44.0, 50.0, harm2=0.15)
    place(out, a, 0.0, 0.84)
    place(out, b, 0.0, 0.56)
    place(out, c, 0.0, 0.62)
    return out


def build_plasma_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 185.0
    out = _buf(dur)
    # Layer A: Focused electromagnetic pulse body (clean, tight, military)
    a = bandpass(slice_ms(bank.get("fs:752035"), 155.0, dur, rate=1.22), 180.0, 6200.0) * exp_decay(len(out), 72.0)
    # Layer B: Real HV spark ionization crackle at onset + crisp beam edge
    b = bandpass(slice_ms(bank.get("fs:189630"), 18.0, 90.0, rate=1.18), 1400.0, 7400.0) * exp_decay(int(round(90.0 * SAMPLE_RATE / 1000.0)), 28.0)
    # Layer C: Restrained warm energy core pulse (no arcade pew)
    c = synth_pitch_drop(140.0, 460.0, 140.0, 38.0, 48.0, harm2=0.14, attack_ms=2.0)
    place(out, a, 0.0, 0.84)
    place(out, b, 0.0, 0.48)
    place(out, c, 0.0, 0.34)
    return out


def build_heavy_plasma_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 275.0
    out = _buf(dur)
    # Layer A: Deep magnetic plasma jet discharge
    a = bandpass(slice_ms(bank.get("fs:752035"), 145.0, dur, rate=0.84), 80.0, 5200.0) * exp_decay(len(out), 130.0)
    # Layer B: High-energy beam blast burst from fs:151243 (4490ms peak)
    b = bandpass(slice_ms(bank.get("fs:151243"), 4490.0, 250.0, rate=1.05), 240.0, 5800.0) * exp_decay(int(round(250.0 * SAMPLE_RATE / 1000.0)), 110.0)
    # Layer C: Deep magnetic containment 240 -> 52 Hz drop
    c = synth_pitch_drop(220.0, 240.0, 52.0, 80.0, 88.0, harm2=0.18)
    place(out, a, 0.0, 0.80)
    place(out, b, 0.0, 0.56)
    place(out, c, 0.0, 0.62)
    return out


def build_lightning_burst(bank: RawSampleBank) -> np.ndarray:
    dur = 255.0
    out = _buf(dur)
    # Layer A: Real 2-12 kHz HV bug-zapper spark (primary + staggered micro-arc)
    s1 = bandpass(slice_ms(bank.get("fs:189630"), 16.0, 150.0, rate=1.0), 1400.0, 11500.0) * exp_decay(int(round(150.0 * SAMPLE_RATE / 1000.0)), 52.0)
    s2 = bandpass(slice_ms(bank.get("fs:189630"), 16.0, 140.0, rate=0.86), 1200.0, 9800.0) * exp_decay(int(round(140.0 * SAMPLE_RATE / 1000.0)), 58.0)
    # Layer B: Electric arc zap crackle body
    b = bandpass(slice_ms(bank.get("fs:512471"), 6.0, 220.0, rate=1.02), 750.0, 9200.0) * exp_decay(int(round(220.0 * SAMPLE_RATE / 1000.0)), 96.0)
    # Layer C: Short electromagnetic grounding sub thump
    c = synth_pitch_drop(125.0, 155.0, 54.0, 42.0, 46.0, harm2=0.12)
    place(out, s1, 0.0, 0.85)
    place(out, s2, 34.0, 0.52)
    place(out, b, 4.0, 0.64)
    place(out, c, 0.0, 0.54)
    return out


def build_laser_deflect_charge(bank: RawSampleBank) -> np.ndarray:
    dur = 210.0
    out = _buf(dur)
    # Layer A: Restrained crystalline energy turbine ramp from fs:151243 (natural rate, zero slide-whistle)
    a = bandpass(slice_ms(bank.get("fs:151243"), 3850.0, dur, rate=1.35), 650.0, 5800.0)
    # Layer B: Subtle capacitor texture from fs:351807 (mild rate 1.6x, low-mid filtered)
    b = bandpass(slice_ms(bank.get("fs:351807"), 120.0, dur, rate=1.60), 340.0, 3200.0)
    # Layer C: Crisp subtle fifth-interval crystalline lattice lock-in + micro spark tick
    c1 = synth_pitch_rise(dur, 440.0, 587.0, harm2=0.10, attack_ms=16.0, release_ms=34.0)
    c2 = synth_pitch_rise(dur, 660.0, 880.0, harm2=0.06, attack_ms=24.0, release_ms=34.0)
    place(out, a, 0.0, 0.78)
    place(out, b, 0.0, 0.44)
    place(out, c1, 0.0, 0.24)
    place(out, c2, 0.0, 0.16)
    return out


def build_point_defense_intercept(bank: RawSampleBank) -> np.ndarray:
    dur = 175.0
    out = _buf(dur)
    # Layer A: Razor-sharp real HV spark intercept snap (no arcade laser pew!)
    a = bandpass(slice_ms(bank.get("fs:189630"), 16.0, 95.0, rate=1.22), 1200.0, 9000.0) * exp_decay(int(round(95.0 * SAMPLE_RATE / 1000.0)), 28.0)
    # Layer B: Ultra-tight 22ms focused energy beam click
    beam = synth_pitch_drop(26.0, 2100.0, 760.0, 12.0, 10.0, harm2=0.08, attack_ms=1.0)
    # Layer C: Staggered +28ms mid-air warhead neutralization pop & shock snap
    pop = bandpass(slice_ms(bank.get("fs:609587"), 0.0, 142.0, rate=1.32), 420.0, 6200.0) * exp_decay(int(round(142.0 * SAMPLE_RATE / 1000.0)), 48.0)
    thump = synth_pitch_drop(88.0, 195.0, 72.0, 28.0, 30.0, harm2=0.10)
    place(out, a, 0.0, 0.86)
    place(out, beam, 0.0, 0.20)
    place(out, pop, 28.0, 0.82)
    place(out, thump, 28.0, 0.46)
    return out


def build_unit_explode(bank: RawSampleBank) -> np.ndarray:
    dur = 510.0
    out = _buf(dur)
    # Layer A: Full real ordnance blast (US Gov PD/CC0 fs:182429)
    a = highpass(slice_ms(bank.get("fs:182429"), 4.0, dur, rate=1.0), 55.0) * exp_decay(len(out), 230.0)
    # Layer B: Metallic armor tear & debris scatter
    b = bandpass(slice_ms(bank.get("fs:703248"), 90.0, 470.0, rate=1.08), 380.0, 8200.0) * exp_decay(int(round(470.0 * SAMPLE_RATE / 1000.0)), 195.0)
    # Layer C: Rich 135 -> 38 Hz armor detonation sub
    c = synth_pitch_drop(380.0, 135.0, 38.0, 120.0, 150.0, harm2=0.16)
    place(out, a, 0.0, 0.88)
    place(out, b, 24.0, 0.56)
    place(out, c, 0.0, 0.68)
    return out


def build_unit_explode_small(bank: RawSampleBank) -> np.ndarray:
    dur = 325.0
    out = _buf(dur)
    # Layer A: Tighter, faster light-unit blast (noticeably shorter & snappier than #17)
    a = highpass(slice_ms(bank.get("fs:182429"), 8.0, dur, rate=1.28), 95.0) * exp_decay(len(out), 130.0)
    # Layer B: Snappy light-chassis rupture crack
    b = bandpass(slice_ms(bank.get("fs:609587"), 0.0, 240.0, rate=1.22), 340.0, 7800.0) * exp_decay(int(round(240.0 * SAMPLE_RATE / 1000.0)), 95.0)
    # Layer C: 175 -> 58 Hz compact pop-blast sub
    c = synth_pitch_drop(190.0, 175.0, 58.0, 62.0, 66.0, harm2=0.12)
    place(out, a, 0.0, 0.82)
    place(out, b, 0.0, 0.60)
    place(out, c, 0.0, 0.58)
    return out


def build_building_explode(bank: RawSampleBank) -> np.ndarray:
    dur = 920.0
    out = _buf(dur)
    # Layer A: Heavy foundation detonation blast
    a = highpass(slice_ms(bank.get("fs:760509"), 50.0, dur, rate=1.0), 42.0) * exp_decay(len(out), 420.0)
    # Layer B: Staggered +165ms secondary magazine / reactor cook-off detonation
    b = highpass(slice_ms(bank.get("fs:182429"), 4.0, 520.0, rate=0.88), 70.0) * exp_decay(int(round(520.0 * SAMPLE_RATE / 1000.0)), 215.0)
    # Layer C: Heavy steel girder & rubble structural collapse tail
    c = bandpass(slice_ms(bank.get("fs:703247"), 80.0, 840.0, rate=0.96), 210.0, 7400.0) * exp_decay(int(round(840.0 * SAMPLE_RATE / 1000.0)), 370.0)
    # Layer D: Seismic structural drop sub
    d = synth_pitch_drop(640.0, 105.0, 30.0, 195.0, 260.0, harm2=0.18)
    place(out, a, 0.0, 0.85)
    place(out, b, 165.0, 0.66)
    place(out, c, 65.0, 0.72)
    place(out, d, 0.0, 0.70)
    return out


def build_bug_die(bank: RawSampleBank) -> np.ndarray:
    dur = 265.0
    out = _buf(dur)
    # Layer A: Organic chitin shell crunch (main burst at 985ms in fs:422623)
    a = bandpass(slice_ms(bank.get("fs:422623"), 985.0, dur, rate=1.0), 260.0, 7200.0) * exp_decay(len(out), 115.0)
    # Layer B: Sharp dry carapace crack onset (338ms in fs:144945)
    b = bandpass(slice_ms(bank.get("fs:144945"), 338.0, 165.0, rate=0.84), 320.0, 6800.0) * exp_decay(int(round(165.0 * SAMPLE_RATE / 1000.0)), 62.0)
    # Layer C: Dampened organic collapse thump (non-gory, grounded)
    c = lowpass(synth_pitch_drop(190.0, 150.0, 48.0, 70.0, 72.0, harm2=0.14), 280.0)
    place(out, a, 0.0, 0.86)
    place(out, b, 0.0, 0.58)
    place(out, c, 0.0, 0.56)
    return out


def build_bug_attack(bank: RawSampleBank) -> np.ndarray:
    dur = 145.0
    out = _buf(dur)
    # Layer A: Crisp chitin mandible snap
    a = bandpass(slice_ms(bank.get("fs:144945"), 338.0, dur, rate=1.22), 380.0, 8600.0) * exp_decay(len(out), 54.0)
    # Layer B: Fast high-frequency carapace scrape transient
    b = bandpass(slice_ms(bank.get("fs:422623"), 990.0, 120.0, rate=1.35), 1100.0, 8500.0) * exp_decay(int(round(120.0 * SAMPLE_RATE / 1000.0)), 44.0)
    # Layer C: Tight claw strike body
    c = synth_pitch_drop(65.0, 240.0, 95.0, 22.0, 22.0, harm2=0.12)
    place(out, a, 0.0, 0.88)
    place(out, b, 8.0, 0.55)
    place(out, c, 0.0, 0.42)
    return out


WORLD_BUILDERS: Dict[str, Callable[[RawSampleBank], np.ndarray]] = {
    "tank-fire.wav": build_tank_fire,
    "naval-main-fire.wav": build_naval_main_fire,
    "naval-missile-fire.wav": build_naval_missile_fire,
    "nuke-launch.wav": build_nuke_launch,
    "nuke-explode.wav": build_nuke_explode,
    "cannon-fire.wav": build_cannon_fire,
    "gun-fire.wav": build_gun_fire,
    "autocannon-fire.wav": build_autocannon_fire,
    "heavy-autocannon-fire.wav": build_heavy_autocannon_fire,
    "flak-cannon-fire.wav": build_flak_cannon_fire,
    "missile-hit.wav": build_missile_hit,
    "plasma-fire.wav": build_plasma_fire,
    "heavy-plasma-fire.wav": build_heavy_plasma_fire,
    "lightning-burst.wav": build_lightning_burst,
    "laser-deflect-charge.wav": build_laser_deflect_charge,
    "point-defense-intercept.wav": build_point_defense_intercept,
    "unit-explode.wav": build_unit_explode,
    "unit-explode-small.wav": build_unit_explode_small,
    "building-explode.wav": build_building_explode,
    "bug-die.wav": build_bug_die,
    "bug-attack.wav": build_bug_attack,
}


# ---------------------------------------------------------------------------
# Verification & CLI
# ---------------------------------------------------------------------------

def verify_wav_bytes(data: bytes, spec: CueSpec) -> Dict[str, object]:
    if len(data) < 44:
        raise ValueError(f"{spec.filename}: truncated WAV ({len(data)} bytes)")
    riff, riff_sz, wave_tag, fmt_tag, fmt_sz, audio_fmt, ch, sr, byte_rate, block_align, bps, data_tag, data_sz = (
        struct.unpack("<4sI4s4sIHHIIHH4sI", data[:44])
    )
    if (riff, wave_tag, fmt_tag, fmt_sz, audio_fmt, ch, sr, bps, data_tag) != (
        b"RIFF", b"WAVE", b"fmt ", 16, 1, 1, SAMPLE_RATE, 16, b"data"
    ):
        raise ValueError(f"{spec.filename}: non-canonical WAV header")
    if data_sz != len(data) - 44 or riff_sz != len(data) - 8 or byte_rate != SAMPLE_RATE * 2 or block_align != 2:
        raise ValueError(f"{spec.filename}: WAV size fields inconsistent")
    pcm = np.frombuffer(data[44:], dtype="<i2")
    frames = len(pcm)
    dur_ms = round(frames * 1000.0 / SAMPLE_RATE, 2)
    if not (spec.min_ms <= dur_ms <= spec.max_ms):
        raise ValueError(f"{spec.filename}: duration {dur_ms}ms outside [{spec.min_ms}, {spec.max_ms}]ms")
    peak = float(np.max(np.abs(pcm))) / 32768.0
    mean = float(np.mean(pcm)) / 32768.0
    first_s = int(pcm[0])
    last_s = int(pcm[-1])
    if not (PEAK_MIN <= peak <= PEAK_MAX):
        raise ValueError(f"{spec.filename}: peak {peak:.4f} outside [{PEAK_MIN}, {PEAK_MAX}]")
    if abs(mean) >= MEAN_MAX:
        raise ValueError(f"{spec.filename}: DC mean {mean:.6f} exceeds {MEAN_MAX}")
    if abs(first_s) > ENDPOINT_MAX or abs(last_s) > ENDPOINT_MAX:
        raise ValueError(f"{spec.filename}: endpoints ({first_s}, {last_s}) exceed +/-{ENDPOINT_MAX}")
    if not (np.any(pcm > 0) and np.any(pcm < 0)):
        raise ValueError(f"{spec.filename}: waveform does not oscillate across zero")
    sha256 = hashlib.sha256(data).hexdigest()
    return {
        "index": spec.index,
        "eventId": spec.event_id,
        "file": spec.filename,
        "scope": spec.scope,
        "bytes": len(data),
        "frames": frames,
        "sampleRate": sr,
        "channels": ch,
        "durationMs": dur_ms,
        "peak": round(peak, 4),
        "mean": round(mean, 6),
        "firstSample": first_s,
        "lastSample": last_s,
        "sha256": sha256,
        "sources": list(spec.sources),
        "recipe": spec.recipe_summary,
    }


def build_scope(
    specs: Sequence[CueSpec],
    bank: RawSampleBank,
    out_dir: Path,
    dry_run: bool = False,
) -> List[Dict[str, object]]:
    out_dir.mkdir(parents=True, exist_ok=True)
    results: List[Dict[str, object]] = []
    seen_hashes = set()
    for spec in specs:
        builder = WORLD_BUILDERS[spec.filename]
        raw_mix = builder(bank)
        pcm = finalize_pcm16(
            raw_mix,
            target_peak=spec.target_peak,
            fade_in_ms=spec.fade_in_ms,
            fade_out_ms=spec.fade_out_ms,
        )
        wav_bytes = encode_canonical_wav(pcm)
        meta = verify_wav_bytes(wav_bytes, spec)
        if meta["sha256"] in seen_hashes:
            raise ValueError(f"Duplicate SHA-256 detected for {spec.filename}")
        seen_hashes.add(meta["sha256"])
        if not dry_run:
            (out_dir / spec.filename).write_bytes(wav_bytes)
        results.append(meta)
    return results


def default_raw_dirs(repo_root: Path) -> List[Path]:
    # Support both main repo and sibling worktree locating private evidence raw samples
    candidates = [
        repo_root / ".scratch" / "开发票据" / "界面专项" / "P005-全仓CC0音效与界面音频收口" / "evidence" / "UI-P005-002" / "raw",
        repo_root / ".scratch" / "开发票据" / "界面专项" / "P005-全仓CC0音效与界面音频收口" / "evidence" / "UI-P005-003" / "raw",
        repo_root.parent / "RustedWarfare-Reforge" / ".scratch" / "开发票据" / "界面专项" / "P005-全仓CC0音效与界面音频收口" / "evidence" / "UI-P005-002" / "raw",
        repo_root.parent / "RustedWarfare-Reforge" / ".scratch" / "开发票据" / "界面专项" / "P005-全仓CC0音效与界面音频收口" / "evidence" / "UI-P005-003" / "raw",
    ]
    return [p for p in candidates if p.is_dir()]


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="Build deterministic CC0 layered WAV sound effects (UI-P005)")
    ap.add_argument("--scope", choices=("world", "all"), default="world")
    ap.add_argument("--raw-dir", action="append", default=[], help="Directory containing verified CC0 raw samples")
    ap.add_argument("--out-dir", type=Path, default=None, help="Output directory for compiled WAVs")
    ap.add_argument("--manifest-out", type=Path, default=None, help="Optional JSON manifest output path")
    ap.add_argument("--dry-run", action="store_true", help="Build & verify in memory without writing WAVs")
    ap.add_argument("--verify-only", action="store_true", help="Verify existing WAVs in --out-dir against invariants")
    args = ap.parse_args(argv)

    repo_root = Path(__file__).resolve().parents[2]
    out_dir = args.out_dir or (repo_root / "Engine" / "client" / "src" / "main" / "resources" / "sounds")
    specs = WORLD_CUE_SPECS if args.scope == "world" else ALL_CUE_SPECS

    if args.verify_only:
        records = []
        seen = set()
        for spec in specs:
            p = out_dir / spec.filename
            meta = verify_wav_bytes(p.read_bytes(), spec)
            if meta["sha256"] in seen:
                raise ValueError(f"Duplicate SHA-256: {spec.filename}")
            seen.add(meta["sha256"])
            records.append(meta)
        total = sum(int(r["bytes"]) for r in records)
        print(json.dumps({"ok": True, "mode": "verify-only", "count": len(records), "totalBytes": total}, indent=2))
        return 0

    raw_dirs = [Path(d) for d in args.raw_dir] if args.raw_dir else default_raw_dirs(repo_root)
    bank = RawSampleBank(raw_dirs)
    records = build_scope(specs, bank, out_dir, dry_run=args.dry_run)
    total_bytes = sum(int(r["bytes"]) for r in records)
    summary = {
        "ok": True,
        "scope": args.scope,
        "count": len(records),
        "totalBytes": total_bytes,
        "outDir": str(out_dir),
        "records": records,
    }
    if args.manifest_out:
        args.manifest_out.parent.mkdir(parents=True, exist_ok=True)
        args.manifest_out.write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
    print(json.dumps({"ok": True, "scope": args.scope, "count": len(records), "totalBytes": total_bytes}, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
