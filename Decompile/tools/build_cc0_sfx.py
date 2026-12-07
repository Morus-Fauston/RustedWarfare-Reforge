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

# Formal UI-P005 §3.1(2) client-local UI, command, alert & settlement specifications (#22 ~ #36)
UI_CUE_SPECS: Tuple[CueSpec, ...] = (
    CueSpec(
        22, "reforge:events/order-move", "order-move.wav", "ui", 70, 105, 0.66, 2.0, 8.0,
        ("fs:456032", "fs:321906"),
        "Tactile PTT micro-click (fs:456032) + clean tactical radio double-tap confirm (fs:321906)",
    ),
    CueSpec(
        23, "reforge:events/order-attack", "order-attack.wav", "ui", 85, 125, 0.72, 2.0, 9.0,
        ("fs:278205", "fs:701326"),
        "Military toggle lock (fs:278205) + Cobra radio fire-control chirp A (fs:701326) + tight lock punch",
    ),
    CueSpec(
        24, "reforge:events/order-attack-alt", "order-attack-alt.wav", "ui", 90, 130, 0.72, 2.0, 9.0,
        ("fs:778444", "fs:701326"),
        "Metallic detent click (fs:778444) + pitch-varied Cobra radio lock chirp B (fs:701326 pitched 0.89x)",
    ),
    CueSpec(
        25, "reforge:events/ui-click", "ui-click.wav", "ui", 30, 48, 0.58, 2.0, 6.0,
        ("fs:456032", "fs:278205"),
        "Precision micro-switch click (fs:456032 softened 3.5-5kHz) + subtle warm chassis body (fs:278205)",
    ),
    CueSpec(
        26, "reforge:events/ui-queue-add", "ui-queue-add.wav", "ui", 55, 80, 0.64, 2.0, 8.0,
        ("fs:278205", "fs:321906"),
        "Micro-mechanical snap-in (fs:278205) + soft upward fifth confirmation cue (fs:321906 + warm D5->A5)",
    ),
    CueSpec(
        27, "reforge:events/ui-queue-remove", "ui-queue-remove.wav", "ui", 55, 80, 0.62, 2.0, 8.0,
        ("fs:778444", "fs:481789"),
        "Metallic detent release (fs:778444 + fs:481789) + soft downward fifth cancel tone (F#5->B4)",
    ),
    CueSpec(
        28, "reforge:events/ui-error", "ui-error.wav", "ui", 130, 185, 0.70, 2.0, 10.0,
        ("fs:669142", "fs:815493"),
        "Restrained low dual-thud mechanical block (double-tapped LPF fs:669142 + fs:815493) + muted 205/162 Hz low pulse",
    ),
    CueSpec(
        29, "reforge:events/alert-warning", "alert-warning.wav", "ui", 300, 420, 0.80, 3.0, 12.0,
        ("fs:612722", "fs:736851"),
        "Tactical radio squelch onset (fs:612722) + metallic sonar accent (fs:736851) + dual-pulse 620/930 Hz radar alert",
    ),
    CueSpec(
        30, "reforge:events/ui-message", "ui-message.wav", "ui", 90, 135, 0.62, 2.0, 10.0,
        ("fs:842282", "fs:612722"),
        "Clean military teletype radio tone (fs:842282 pitched 1.18x) + subtle radio squelch texture (fs:612722)",
    ),
    CueSpec(
        31, "reforge:events/ui-tab-switch", "ui-tab-switch.wav", "ui", 22, 36, 0.48, 2.0, 5.0,
        ("fs:622060",),
        "Ultra-light precision rotary/toggle micro-tick (fs:622060 LPF 4.6kHz, softer & shorter than ui-click)",
    ),
    CueSpec(
        32, "reforge:events/ui-modal-open", "ui-modal-open.wav", "ui", 62, 95, 0.64, 2.0, 9.0,
        ("fs:481789", "fs:278205"),
        "Precision metallic hatch unlock slide (fs:481789 pitched 1.15x + fs:278205) + light upward panel resonance",
    ),
    CueSpec(
        33, "reforge:events/ui-modal-close", "ui-modal-close.wav", "ui", 58, 90, 0.60, 2.0, 9.0,
        ("fs:815493", "fs:481789"),
        "Solid tactical panel latch shut (fs:815493 pitched 1.18x + fs:481789) + damped downward close thud",
    ),
    CueSpec(
        34, "reforge:events/ui-match-start", "ui-match-start.wav", "ui", 240, 330, 0.78, 2.5, 12.0,
        ("fs:734641", "fs:815493", "fs:321906"),
        "Heavy armored bolt lock (fs:734641 + fs:815493) + tactical radio ready confirm (fs:321906) + chest lock sub",
    ),
    CueSpec(
        35, "reforge:events/ui-match-victory", "ui-match-victory.wav", "ui", 560, 760, 0.82, 3.0, 15.0,
        ("fs:736851", "fs:815493"),
        "Austere modern military metallic sonar triumph resonance (fs:736851 + fs:815493 latch) + restrained D4/A4/D5 shimmer",
    ),
    CueSpec(
        36, "reforge:events/ui-match-defeat", "ui-match-defeat.wav", "ui", 560, 760, 0.80, 3.0, 15.0,
        ("fs:207321", "fs:443465"),
        "Industrial reactor spin-down (fs:207321 pitched 2.15x) + tactical terminal power-off (fs:443465) + 165->44 Hz drop",
    ),
)

ALL_CUE_SPECS: Tuple[CueSpec, ...] = WORLD_CUE_SPECS + UI_CUE_SPECS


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
# Client-local UI, tactical command, alert & settlement recipes (#22 ~ #36)
# ---------------------------------------------------------------------------

def _tone_pip(dur_ms: float, freq_hz: float, harm2: float = 0.12, attack_ms: float = 3.0, tau_ms: float = 28.0) -> np.ndarray:
    n = max(1, int(round(dur_ms * SAMPLE_RATE / 1000.0)))
    t = np.arange(n, dtype=np.float64) / SAMPLE_RATE
    t_ms = t * 1000.0
    sig = np.sin(2.0 * math.pi * freq_hz * t) + harm2 * np.sin(4.0 * math.pi * freq_hz * t)
    env = np.exp(-t_ms / max(2.0, tau_ms))
    atk_n = max(1, int(round(attack_ms * SAMPLE_RATE / 1000.0)))
    if atk_n > 1:
        env[:atk_n] *= 0.5 * (1.0 - np.cos(math.pi * np.arange(atk_n, dtype=np.float64) / atk_n))
    return lowpass(sig * env, 4200.0)


def build_order_move(bank: RawSampleBank) -> np.ndarray:
    dur = 86.0
    out = _buf(dur)
    click = bandpass(slice_ms(bank.get("fs:456032"), 178.0, 34.0, rate=1.08), 280.0, 4800.0) * exp_decay(int(round(34.0 * SAMPLE_RATE / 1000.0)), 14.0)
    r1 = bandpass(slice_ms(bank.get("fs:321906"), 4.0, 36.0, rate=1.18), 650.0, 3600.0) * exp_decay(int(round(36.0 * SAMPLE_RATE / 1000.0)), 18.0)
    r2 = bandpass(slice_ms(bank.get("fs:321906"), 4.0, 38.0, rate=1.32), 650.0, 3800.0) * exp_decay(int(round(38.0 * SAMPLE_RATE / 1000.0)), 19.0)
    place(out, click, 0.0, 0.72)
    place(out, r1, 6.0, 0.52)
    place(out, r2, 42.0, 0.44)
    return out


def build_order_attack(bank: RawSampleBank) -> np.ndarray:
    dur = 106.0
    out = _buf(dur)
    sw = bandpass(slice_ms(bank.get("fs:278205"), 28.0, 52.0, rate=1.05), 240.0, 5200.0) * exp_decay(int(round(52.0 * SAMPLE_RATE / 1000.0)), 22.0)
    rad = bandpass(slice_ms(bank.get("fs:701326"), 8.0, 92.0, rate=1.12), 620.0, 4000.0) * exp_decay(int(round(92.0 * SAMPLE_RATE / 1000.0)), 44.0)
    punch = synth_pitch_drop(46.0, 280.0, 138.0, 18.0, 18.0, harm2=0.10)
    place(out, sw, 0.0, 0.80)
    place(out, rad, 10.0, 0.56)
    place(out, punch, 0.0, 0.42)
    return out


def build_order_attack_alt(bank: RawSampleBank) -> np.ndarray:
    dur = 112.0
    out = _buf(dur)
    sw = bandpass(slice_ms(bank.get("fs:778444"), 148.0, 56.0, rate=1.0), 260.0, 4800.0) * exp_decay(int(round(56.0 * SAMPLE_RATE / 1000.0)), 24.0)
    rad = bandpass(slice_ms(bank.get("fs:701326"), 8.0, 96.0, rate=0.89), 560.0, 3800.0) * exp_decay(int(round(96.0 * SAMPLE_RATE / 1000.0)), 48.0)
    punch = synth_pitch_drop(50.0, 248.0, 122.0, 20.0, 20.0, harm2=0.12)
    place(out, sw, 0.0, 0.80)
    place(out, rad, 10.0, 0.58)
    place(out, punch, 0.0, 0.44)
    return out


def build_ui_click(bank: RawSampleBank) -> np.ndarray:
    dur = 38.0
    out = _buf(dur)
    # Crisp micro-switch click with gentle 3.5-5 kHz de-harshing for marathon clicking comfort
    a = bandpass(slice_ms(bank.get("fs:456032"), 178.0, dur, rate=1.02), 220.0, 5200.0)
    a = peaking_eq(a, 4000.0, -3.5, 1.2) * exp_decay(len(out), 15.0)
    b = bandpass(slice_ms(bank.get("fs:278205"), 28.0, 30.0, rate=1.12), 180.0, 2600.0) * exp_decay(int(round(30.0 * SAMPLE_RATE / 1000.0)), 12.0)
    place(out, a, 0.0, 0.88)
    place(out, b, 0.0, 0.36)
    return out


def build_ui_queue_add(bank: RawSampleBank) -> np.ndarray:
    dur = 68.0
    out = _buf(dur)
    snap = bandpass(slice_ms(bank.get("fs:278205"), 28.0, 42.0, rate=1.10), 240.0, 4800.0) * exp_decay(int(round(42.0 * SAMPLE_RATE / 1000.0)), 16.0)
    rad = bandpass(slice_ms(bank.get("fs:321906"), 6.0, 46.0, rate=1.22), 700.0, 3500.0) * exp_decay(int(round(46.0 * SAMPLE_RATE / 1000.0)), 22.0)
    p1 = _tone_pip(28.0, 587.33, harm2=0.08, attack_ms=2.5, tau_ms=18.0)
    p2 = _tone_pip(36.0, 880.00, harm2=0.06, attack_ms=2.5, tau_ms=22.0)
    place(out, snap, 0.0, 0.80)
    place(out, rad, 14.0, 0.34)
    place(out, p1, 6.0, 0.28)
    place(out, p2, 30.0, 0.34)
    return out


def build_ui_queue_remove(bank: RawSampleBank) -> np.ndarray:
    dur = 68.0
    out = _buf(dur)
    det = bandpass(slice_ms(bank.get("fs:778444"), 148.0, 44.0, rate=0.96), 220.0, 4400.0) * exp_decay(int(round(44.0 * SAMPLE_RATE / 1000.0)), 18.0)
    rel = bandpass(slice_ms(bank.get("fs:481789"), 190.0, 44.0, rate=1.08), 260.0, 3800.0) * exp_decay(int(round(44.0 * SAMPLE_RATE / 1000.0)), 18.0)
    p1 = _tone_pip(28.0, 740.00, harm2=0.08, attack_ms=2.5, tau_ms=16.0)
    p2 = _tone_pip(36.0, 493.88, harm2=0.08, attack_ms=2.5, tau_ms=22.0)
    place(out, det, 0.0, 0.74)
    place(out, rel, 12.0, 0.44)
    place(out, p1, 6.0, 0.24)
    place(out, p2, 30.0, 0.32)
    return out


def build_ui_error(bank: RawSampleBank) -> np.ndarray:
    dur = 156.0
    out = _buf(dur)
    # Restrained low mechanical dual-thud block (zero piercing square buzzer!)
    th1 = bandpass(slice_ms(bank.get("fs:669142"), 725.0, 66.0, rate=0.92), 90.0, 1600.0) * exp_decay(int(round(66.0 * SAMPLE_RATE / 1000.0)), 28.0)
    th2 = bandpass(slice_ms(bank.get("fs:669142"), 725.0, 74.0, rate=0.82), 80.0, 1400.0) * exp_decay(int(round(74.0 * SAMPLE_RATE / 1000.0)), 34.0)
    latch = bandpass(slice_ms(bank.get("fs:815493"), 148.0, 42.0, rate=0.86), 140.0, 2200.0) * exp_decay(int(round(42.0 * SAMPLE_RATE / 1000.0)), 18.0)
    t1 = lowpass(_tone_pip(62.0, 205.0, harm2=0.18, attack_ms=3.0, tau_ms=32.0), 680.0)
    t2 = lowpass(_tone_pip(78.0, 162.0, harm2=0.18, attack_ms=3.0, tau_ms=42.0), 620.0)
    place(out, th1, 0.0, 0.76)
    place(out, latch, 0.0, 0.40)
    place(out, t1, 4.0, 0.50)
    place(out, th2, 74.0, 0.78)
    place(out, t2, 76.0, 0.56)
    return out


def build_alert_warning(bank: RawSampleBank) -> np.ndarray:
    dur = 360.0
    out = _buf(dur)
    # High-readability dual-pulse tactical radar warning (urgent yet non-piercing)
    sq = bandpass(slice_ms(bank.get("fs:612722"), 685.0, 110.0, rate=1.0), 800.0, 3600.0) * exp_decay(int(round(110.0 * SAMPLE_RATE / 1000.0)), 45.0)
    ping1 = bandpass(slice_ms(bank.get("fs:736851"), 0.0, 140.0, rate=1.75), 550.0, 3400.0) * exp_decay(int(round(140.0 * SAMPLE_RATE / 1000.0)), 58.0)
    ping2 = bandpass(slice_ms(bank.get("fs:736851"), 0.0, 160.0, rate=1.88), 550.0, 3500.0) * exp_decay(int(round(160.0 * SAMPLE_RATE / 1000.0)), 68.0)
    pulse1 = _tone_pip(135.0, 622.25, harm2=0.14, attack_ms=5.0, tau_ms=64.0) + 0.42 * _tone_pip(135.0, 932.33, harm2=0.06, attack_ms=5.0, tau_ms=58.0)
    pulse2 = _tone_pip(155.0, 622.25, harm2=0.14, attack_ms=5.0, tau_ms=72.0) + 0.46 * _tone_pip(155.0, 932.33, harm2=0.06, attack_ms=5.0, tau_ms=64.0)
    place(out, sq, 0.0, 0.34)
    place(out, ping1, 4.0, 0.58)
    place(out, pulse1, 4.0, 0.52)
    place(out, ping2, 184.0, 0.62)
    place(out, pulse2, 184.0, 0.58)
    return out


def build_ui_message(bank: RawSampleBank) -> np.ndarray:
    dur = 112.0
    out = _buf(dur)
    # Clean military teletype / radio notification cue
    rad = bandpass(slice_ms(bank.get("fs:842282"), 0.0, dur, rate=1.18), 620.0, 3700.0) * exp_decay(len(out), 58.0)
    sq = bandpass(slice_ms(bank.get("fs:612722"), 685.0, 56.0, rate=1.12), 700.0, 3400.0) * exp_decay(int(round(56.0 * SAMPLE_RATE / 1000.0)), 22.0)
    pip = _tone_pip(64.0, 698.46, harm2=0.06, attack_ms=4.0, tau_ms=34.0)
    place(out, rad, 0.0, 0.72)
    place(out, sq, 0.0, 0.32)
    place(out, pip, 26.0, 0.28)
    return out


def build_ui_tab_switch(bank: RawSampleBank) -> np.ndarray:
    dur = 28.0
    out = _buf(dur)
    # Ultra-light, short precision rotary/toggle tick (softer & shorter than ui-click)
    tick = bandpass(slice_ms(bank.get("fs:622060"), 178.0, dur, rate=1.12), 260.0, 4600.0)
    tick = peaking_eq(tick, 3800.0, -4.0, 1.2) * exp_decay(len(out), 10.5)
    place(out, tick, 0.0, 0.90)
    return out


def build_ui_modal_open(bank: RawSampleBank) -> np.ndarray:
    dur = 78.0
    out = _buf(dur)
    # Precision Sony PCM-A10 metallic hatch unlock slide + gentle upward mechanical cue
    latch = bandpass(slice_ms(bank.get("fs:481789"), 158.0, dur, rate=1.16), 240.0, 5400.0) * exp_decay(len(out), 36.0)
    sw = bandpass(slice_ms(bank.get("fs:278205"), 28.0, 42.0, rate=1.22), 300.0, 4200.0) * exp_decay(int(round(42.0 * SAMPLE_RATE / 1000.0)), 16.0)
    rise = lowpass(synth_pitch_rise(68.0, 340.0, 520.0, harm2=0.08, attack_ms=6.0, release_ms=24.0), 2200.0)
    place(out, latch, 0.0, 0.84)
    place(out, sw, 0.0, 0.38)
    place(out, rise, 8.0, 0.26)
    return out


def build_ui_modal_close(bank: RawSampleBank) -> np.ndarray:
    dur = 72.0
    out = _buf(dur)
    # Solid tactical panel latch shut + damped downward settle
    shut = bandpass(slice_ms(bank.get("fs:815493"), 146.0, dur, rate=1.18), 160.0, 4600.0) * exp_decay(len(out), 32.0)
    latch = bandpass(slice_ms(bank.get("fs:481789"), 195.0, 46.0, rate=0.86), 200.0, 3600.0) * exp_decay(int(round(46.0 * SAMPLE_RATE / 1000.0)), 18.0)
    drop = lowpass(synth_pitch_drop(60.0, 360.0, 210.0, 26.0, 24.0, harm2=0.08), 1600.0)
    place(out, shut, 0.0, 0.84)
    place(out, latch, 8.0, 0.42)
    place(out, drop, 4.0, 0.28)
    return out


def build_ui_match_start(bank: RawSampleBank) -> np.ndarray:
    dur = 285.0
    out = _buf(dur)
    # Heavy armored bolt lock + mechanical latch engage + tactical radio ready confirmation
    bolt = highpass(slice_ms(bank.get("fs:734641"), 885.0, 175.0, rate=1.0), 80.0) * exp_decay(int(round(175.0 * SAMPLE_RATE / 1000.0)), 80.0)
    latch = bandpass(slice_ms(bank.get("fs:815493"), 146.0, 95.0, rate=0.92), 180.0, 5200.0) * exp_decay(int(round(95.0 * SAMPLE_RATE / 1000.0)), 42.0)
    rad = bandpass(slice_ms(bank.get("fs:321906"), 2.0, 130.0, rate=1.0), 650.0, 3800.0) * exp_decay(int(round(130.0 * SAMPLE_RATE / 1000.0)), 64.0)
    sub = synth_pitch_drop(160.0, 148.0, 54.0, 58.0, 62.0, harm2=0.14)
    confirm = _tone_pip(140.0, 440.0, harm2=0.10, attack_ms=6.0, tau_ms=68.0) + 0.55 * _tone_pip(140.0, 659.25, harm2=0.06, attack_ms=10.0, tau_ms=62.0)
    place(out, bolt, 0.0, 0.82)
    place(out, latch, 24.0, 0.54)
    place(out, sub, 0.0, 0.56)
    place(out, rad, 118.0, 0.52)
    place(out, confirm, 122.0, 0.34)
    return out


def build_ui_match_victory(bank: RawSampleBank) -> np.ndarray:
    dur = 660.0
    out = _buf(dur)
    # Austere modern military metallic sonar triumph resonance (cold, steel, restrained)
    sonar = highpass(slice_ms(bank.get("fs:736851"), 0.0, dur, rate=1.0), 60.0) * exp_decay(len(out), 290.0)
    latch = bandpass(slice_ms(bank.get("fs:815493"), 146.0, 95.0, rate=0.95), 220.0, 5200.0) * exp_decay(int(round(95.0 * SAMPLE_RATE / 1000.0)), 38.0)
    # Restrained ascending D4 -> A4 + D5 metallic harmonic shimmer (non-cheesy)
    chord_a = _tone_pip(460.0, 293.66, harm2=0.12, attack_ms=10.0, tau_ms=210.0)
    chord_b = _tone_pip(480.0, 440.00, harm2=0.10, attack_ms=12.0, tau_ms=220.0)
    chord_c = _tone_pip(420.0, 587.33, harm2=0.06, attack_ms=16.0, tau_ms=190.0)
    sub = synth_pitch_drop(260.0, 146.83, 73.42, 110.0, 120.0, harm2=0.12)
    place(out, latch, 0.0, 0.42)
    place(out, sonar, 8.0, 0.86)
    place(out, sub, 8.0, 0.38)
    place(out, chord_a, 14.0, 0.30)
    place(out, chord_b, 95.0, 0.36)
    place(out, chord_c, 185.0, 0.28)
    return out


def build_ui_match_defeat(bank: RawSampleBank) -> np.ndarray:
    dur = 660.0
    out = _buf(dur)
    # Heavy industrial reactor spin-down + tactical terminal power-off
    mach = highpass(slice_ms(bank.get("fs:207321"), 0.0, dur, rate=2.15), 42.0)
    mach = lowpass(mach, 3400.0) * exp_decay(len(out), 300.0)
    dev = bandpass(slice_ms(bank.get("fs:443465"), 10.0, dur, rate=1.85), 110.0, 2600.0) * exp_decay(len(out), 270.0)
    drop = synth_pitch_drop(560.0, 165.0, 44.0, 260.0, 240.0, harm2=0.16, attack_ms=8.0)
    place(out, mach, 0.0, 0.82)
    place(out, dev, 12.0, 0.56)
    place(out, drop, 0.0, 0.58)
    return out


UI_BUILDERS: Dict[str, Callable[[RawSampleBank], np.ndarray]] = {
    "order-move.wav": build_order_move,
    "order-attack.wav": build_order_attack,
    "order-attack-alt.wav": build_order_attack_alt,
    "ui-click.wav": build_ui_click,
    "ui-queue-add.wav": build_ui_queue_add,
    "ui-queue-remove.wav": build_ui_queue_remove,
    "ui-error.wav": build_ui_error,
    "alert-warning.wav": build_alert_warning,
    "ui-message.wav": build_ui_message,
    "ui-tab-switch.wav": build_ui_tab_switch,
    "ui-modal-open.wav": build_ui_modal_open,
    "ui-modal-close.wav": build_ui_modal_close,
    "ui-match-start.wav": build_ui_match_start,
    "ui-match-victory.wav": build_ui_match_victory,
    "ui-match-defeat.wav": build_ui_match_defeat,
}

ALL_BUILDERS: Dict[str, Callable[[RawSampleBank], np.ndarray]] = {
    **WORLD_BUILDERS,
    **UI_BUILDERS,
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
        builder = ALL_BUILDERS[spec.filename]
        raw_mix = builder(bank)
        pcm = finalize_pcm16(
            raw_mix,
            target_peak=spec.target_peak,
            fade_in_ms=spec.fade_in_ms,
            fade_out_ms=spec.fade_out_ms,
            sat_drive=1.15 if spec.scope == "world" else 1.06,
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
    ap.add_argument("--scope", choices=("world", "ui", "all"), default="all")
    ap.add_argument("--raw-dir", action="append", default=[], help="Directory containing verified CC0 raw samples")
    ap.add_argument("--out-dir", type=Path, default=None, help="Output directory for compiled WAVs")
    ap.add_argument("--manifest-out", type=Path, default=None, help="Optional JSON manifest output path")
    ap.add_argument("--dry-run", action="store_true", help="Build & verify in memory without writing WAVs")
    ap.add_argument("--verify-only", action="store_true", help="Verify existing WAVs in --out-dir against invariants")
    args = ap.parse_args(argv)

    repo_root = Path(__file__).resolve().parents[2]
    out_dir = args.out_dir or (repo_root / "Engine" / "client" / "src" / "main" / "resources" / "sounds")
    if args.scope == "world":
        specs = WORLD_CUE_SPECS
    elif args.scope == "ui":
        specs = UI_CUE_SPECS
    else:
        specs = ALL_CUE_SPECS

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
