#!/usr/bin/env python3
"""Deterministic CC0 layered sound-effect builder for RustedWarfare-Reforge (UI-P005).

Combines verified CC0 1.0 / Public Domain physical dry recordings (archived privately under
`.scratch/.../evidence/UI-P005-002/raw`, `evidence/UI-P005-003/raw`, and `evidence/UI-P005-R2/raw`) with clean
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
MAX_TOTAL_BYTES = 6 * 1024 * 1024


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
        1, "reforge:events/tank-fire", "tank-fire.wav", "world", 750, 1800, 0.86, 2.0, 22.0,
        ("fs:127845", "fs:441373"),
        "Full tank cannon blast with natural open-field reverberant tail (fs:127845 + fs:441373 onset) + 175->52 Hz chest sub",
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
        6, "reforge:events/cannon-fire", "cannon-fire.wav", "world", 950, 2100, 0.86, 2.0, 26.0,
        ("fs:448002", "fs:441373"),
        "Long-barrel heavy howitzer blast with full valley echo tail (fs:448002 pitched 0.90x + fs:441373 bore punch) + 145->46 Hz sub",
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
        11, "reforge:events/missile-hit", "missile-hit.wav", "world", 550, 1050, 0.85, 2.0, 20.0,
        ("fs:609587", "fs:182429"),
        "Full meaty warhead impact & rolling blast tail (fs:609587 + fs:182429) + 180->50 Hz impact sub",
    ),
    CueSpec(
        12, "reforge:events/plasma-fire", "plasma-fire.wav", "world", 420, 1050, 0.80, 2.0, 18.0,
        ("fs:194312", "fs:214990"),
        "Pure sci-fi plasma/laser pulse blast with ionized descending energy tail (fs:194312 + fs:214990, zero gunpowder)",
    ),
    CueSpec(
        13, "reforge:events/heavy-plasma-fire", "heavy-plasma-fire.wav", "world", 380, 750, 0.84, 2.5, 16.0,
        ("fs:500546", "fs:646831", "fs:214990"),
        "Heavy magnetic-containment plasma cannon discharge (fs:500546 + fs:646831 force-field resonance + pitched fs:214990 beam)",
    ),
    CueSpec(
        14, "reforge:events/lightning-burst", "lightning-burst.wav", "world", 580, 1050, 0.83, 2.0, 18.0,
        ("fs:160421", "fs:396240", "fs:189630"),
        "Sustained high-voltage electrical arc crackle (fs:160421 + fs:396240 welding sparks + fs:189630 snap onset)",
    ),
    CueSpec(
        15, "reforge:events/laser-deflect-charge", "laser-deflect-charge.wav", "world", 180, 380, 0.56, 5.0, 20.0,
        ("fs:560124", "fs:702771"),
        "Clean calm energy shield deflection pulse (tightened fs:560124 + subtle soft fs:702771 shimmer, zero weird pitch bend)",
    ),
    CueSpec(
        16, "reforge:events/point-defense-intercept", "point-defense-intercept.wav", "world", 90, 180, 0.72, 2.0, 10.0,
        ("fs:414888", "fs:214990"),
        "Pure crisp high-frequency point-defense laser snip (fs:414888 + high-band fs:214990 energy zap, zero explosive grit)",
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
        25, "reforge:events/ui-click", "ui-click.wav", "ui", 50, 115, 0.54, 2.0, 10.0,
        ("fs:528561", "fs:478197"),
        "Smooth rounded tactical terminal click (fs:528561 + subtle warm damped body fs:478197, zero harsh plastic spike)",
    ),
    CueSpec(
        26, "reforge:events/ui-queue-add", "ui-queue-add.wav", "ui", 40, 80, 0.50, 2.0, 8.0,
        ("fs:456032", "fs:528561"),
        "Clean background-recessed soft tactile queue add (low-passed fs:456032 + subtle warm fs:528561, zero synth glide)",
    ),
    CueSpec(
        27, "reforge:events/ui-queue-remove", "ui-queue-remove.wav", "ui", 38, 75, 0.46, 2.0, 8.0,
        ("fs:456032", "fs:478197"),
        "Paired darker background queue cancel (softly down-pitched fs:456032 + muted fs:478197, zero synth glide)",
    ),
    CueSpec(
        28, "reforge:events/ui-error", "ui-error.wav", "ui", 130, 185, 0.70, 2.0, 10.0,
        ("fs:669142", "fs:815493"),
        "Restrained low dual-thud mechanical block (double-tapped LPF fs:669142 + fs:815493) + muted 205/162 Hz low pulse",
    ),
    CueSpec(
        29, "reforge:events/alert-warning", "alert-warning.wav", "ui", 320, 720, 0.78, 4.0, 18.0,
        ("fs:582912",),
        "Command-bridge low authoritative tactical dual-pulse warning (fs:582912 low alarm, urgent yet non-piercing)",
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
        32, "reforge:events/ui-modal-open", "ui-modal-open.wav", "ui", 65, 120, 0.52, 2.0, 10.0,
        ("fs:622060", "fs:528561"),
        "Clean soft two-step tactile panel open (subtle fs:622060 lead-in + rounded fs:528561 landing, zero whoosh/glide)",
    ),
    CueSpec(
        33, "reforge:events/ui-modal-close", "ui-modal-close.wav", "ui", 60, 115, 0.48, 2.0, 10.0,
        ("fs:528561", "fs:622060"),
        "Mirrored soft two-step panel close (warmer down-pitched fs:528561 + quiet damped fs:622060 tuck, zero reversal)",
    ),
    CueSpec(
        34, "reforge:events/ui-match-start", "ui-match-start.wav", "ui", 240, 330, 0.78, 2.5, 12.0,
        ("fs:734641", "fs:815493", "fs:321906"),
        "Heavy armored bolt lock (fs:734641 + fs:815493) + tactical radio ready confirm (fs:321906) + chest lock sub",
    ),
    CueSpec(
        35, "reforge:events/ui-match-victory", "ui-match-victory.wav", "ui", 1200, 2500, 0.84, 8.0, 35.0,
        ("fs:336725",),
        "Austere modern military triumphant major brass horn chord resolution (fs:336725 trimmed cleanly with warm clarity)",
    ),
    CueSpec(
        36, "reforge:events/ui-match-defeat", "ui-match-defeat.wav", "ui", 1200, 2600, 0.82, 10.0, 40.0,
        ("fs:725204", "fs:501030"),
        "Somber low military brass defeat impact & fading dark battle horn tail (fs:725204 + fs:501030, symmetrical with #35)",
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
    dur = 1480.0
    out = _buf(dur)
    # Layer A: Full authentic tank cannon shockwave + natural open-field decaying echo tail
    a = highpass(slice_ms(bank.get("fs:127845"), 2.0, dur, rate=1.0), 48.0)
    a = peaking_eq(a, 2200.0, 2.0, 1.0)
    # Gentle tail taper only near the end so open-field reverb breathes naturally
    t_ms = np.arange(len(a), dtype=np.float64) * (1000.0 / SAMPLE_RATE)
    a = a * np.where(t_ms > 920.0, np.exp(-(t_ms - 920.0) / 360.0), 1.0)
    # Layer B: Punchy front muzzle crack transient
    b = highpass(slice_ms(bank.get("fs:441373"), 0.0, 260.0, rate=1.02), 180.0) * exp_decay(int(round(260.0 * SAMPLE_RATE / 1000.0)), 90.0)
    # Layer C: Clean 175 -> 52 Hz chest sub punch
    c = synth_pitch_drop(280.0, 175.0, 52.0, 95.0, 115.0, harm2=0.14)
    place(out, a, 0.0, 0.94)
    place(out, b, 0.0, 0.48)
    place(out, c, 0.0, 0.56)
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
    dur = 1750.0
    out = _buf(dur)
    # Layer A: Long-barrel heavy artillery cannon with full reverberant valley echo tail
    a = highpass(slice_ms(bank.get("fs:448002"), 135.0, dur, rate=0.90), 42.0)
    t_ms = np.arange(len(a), dtype=np.float64) * (1000.0 / SAMPLE_RATE)
    a = a * np.where(t_ms > 1050.0, np.exp(-(t_ms - 1050.0) / 420.0), 1.0)
    # Layer B: Sharp long-barrel bore pressure crack at onset
    b = highpass(slice_ms(bank.get("fs:441373"), 0.0, 380.0, rate=0.86), 110.0) * exp_decay(int(round(380.0 * SAMPLE_RATE / 1000.0)), 145.0)
    # Layer C: Deep bore pressure 145 -> 46 Hz sub
    c = synth_pitch_drop(360.0, 145.0, 46.0, 125.0, 145.0, harm2=0.16)
    place(out, a, 0.0, 0.92)
    place(out, b, 0.0, 0.62)
    place(out, c, 0.0, 0.60)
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
    dur = 860.0
    out = _buf(dur)
    # Layer A: Full meaty warhead blast with natural rolling decay tail
    a = highpass(slice_ms(bank.get("fs:609587"), 0.0, dur, rate=0.98), 52.0)
    t_ms = np.arange(len(a), dtype=np.float64) * (1000.0 / SAMPLE_RATE)
    a = a * np.where(t_ms > 460.0, np.exp(-(t_ms - 460.0) / 230.0), 1.0)
    # Layer B: Real ordnance explosion rumble body
    b = bandpass(slice_ms(bank.get("fs:182429"), 8.0, 780.0, rate=1.04), 80.0, 4800.0) * exp_decay(int(round(780.0 * SAMPLE_RATE / 1000.0)), 320.0)
    # Layer C: 180 -> 50 Hz solid armor impact sub
    c = synth_pitch_drop(280.0, 180.0, 50.0, 95.0, 110.0, harm2=0.15)
    place(out, a, 0.0, 0.90)
    place(out, b, 0.0, 0.54)
    place(out, c, 0.0, 0.58)
    return out


def build_plasma_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 780.0
    out = _buf(dur)
    # Layer A: Pure sci-fi laser/plasma cannon shot with rich descending ionized energy tail (zero gunpowder)
    a = bandpass(slice_ms(bank.get("fs:194312"), 0.0, dur, rate=1.08), 140.0, 9200.0)
    t_ms = np.arange(len(a), dtype=np.float64) * (1000.0 / SAMPLE_RATE)
    a = a * np.where(t_ms > 320.0, np.exp(-(t_ms - 320.0) / 230.0), 1.0)
    # Layer B: Crisp Star-Wars-style sci-fi plasma bolt onset from fs:214990 (2nd crisp bolt at 2200ms)
    b = bandpass(slice_ms(bank.get("fs:214990"), 2200.0, 260.0, rate=1.05), 260.0, 8800.0) * exp_decay(int(round(260.0 * SAMPLE_RATE / 1000.0)), 95.0)
    # Layer C: Smooth descending ionized plasma core sweep (1150 -> 195 Hz)
    c = synth_pitch_drop(260.0, 1150.0, 195.0, 62.0, 88.0, harm2=0.18, attack_ms=2.0)
    place(out, a, 0.0, 0.88)
    place(out, b, 0.0, 0.56)
    place(out, c, 0.0, 0.28)
    return out


def build_heavy_plasma_fire(bank: RawSampleBank) -> np.ndarray:
    dur = 580.0
    out = _buf(dur)
    # Layer A: Heavy sci-fi laser cannon discharge core (fs:500546 main energy beam body, clearly energy not kinetic)
    a = bandpass(slice_ms(bank.get("fs:500546"), 720.0, dur, rate=0.92), 110.0, 7800.0) * exp_decay(len(out), 290.0)
    # Layer B: Deep pitched sci-fi plasma bolt onset (fs:214990 pitched down 0.64x for heavy energy thump)
    b = bandpass(slice_ms(bank.get("fs:214990"), 2200.0, 380.0, rate=0.64), 120.0, 6400.0) * exp_decay(int(round(380.0 * SAMPLE_RATE / 1000.0)), 145.0)
    # Layer C: Sci-fi magnetic force-field impact resonance (fs:646831)
    c = bandpass(slice_ms(bank.get("fs:646831"), 0.0, 520.0, rate=1.18), 140.0, 5200.0) * exp_decay(int(round(520.0 * SAMPLE_RATE / 1000.0)), 190.0)
    # Layer D: Heavy magnetic containment plasma sweep (680 -> 95 Hz) with resonant harmonic
    d = synth_pitch_drop(340.0, 680.0, 95.0, 92.0, 125.0, harm2=0.22, attack_ms=3.0)
    place(out, a, 0.0, 0.72)
    place(out, b, 0.0, 0.82)
    place(out, c, 0.0, 0.48)
    place(out, d, 0.0, 0.42)
    return out


def build_lightning_burst(bank: RawSampleBank) -> np.ndarray:
    dur = 840.0
    out = _buf(dur)
    # Layer A: Real sustained high-voltage electrical shock/arc crackle (fs:160421)
    a = bandpass(slice_ms(bank.get("fs:160421"), 18.0, dur, rate=1.0), 280.0, 11000.0)
    t_ms = np.arange(len(a), dtype=np.float64) * (1000.0 / SAMPLE_RATE)
    a = a * np.where(t_ms > 420.0, np.exp(-(t_ms - 420.0) / 210.0), 1.0)
    # Layer B: Real welding electric sparks sizzling arc tail (fs:396240)
    b = bandpass(slice_ms(bank.get("fs:396240"), 140.0, 780.0, rate=1.08), 1200.0, 11500.0) * exp_decay(int(round(780.0 * SAMPLE_RATE / 1000.0)), 320.0)
    # Layer C: Razor-sharp HV spark onset crack (fs:189630) + brief electromagnetic grounding thump
    s = bandpass(slice_ms(bank.get("fs:189630"), 16.0, 145.0, rate=1.0), 1400.0, 11500.0) * exp_decay(int(round(145.0 * SAMPLE_RATE / 1000.0)), 50.0)
    sub = synth_pitch_drop(160.0, 160.0, 52.0, 55.0, 60.0, harm2=0.14)
    place(out, a, 0.0, 0.88)
    place(out, b, 20.0, 0.52)
    place(out, s, 0.0, 0.68)
    place(out, sub, 0.0, 0.44)
    return out


def build_laser_deflect_charge(bank: RawSampleBank) -> np.ndarray:
    dur = 310.0
    out = _buf(dur)
    # Layer A: Clean, non-invasive sci-fi energy deflection sweep (fs:560124 onset at 115ms, accelerated 2.25x for crisp RTS pacing)
    a = bandpass(slice_ms(bank.get("fs:560124"), 115.0, dur, rate=2.25), 140.0, 5600.0)
    t_ms = np.arange(len(a), dtype=np.float64) * (1000.0 / SAMPLE_RATE)
    a = a * np.where(t_ms > 190.0, np.exp(-(t_ms - 190.0) / 65.0), 1.0)
    # Layer B: Subtle smooth force-field shimmer underneath (fs:702771 softened, zero harshness, zero sine wobble)
    b = bandpass(slice_ms(bank.get("fs:702771"), 260.0, dur, rate=1.15), 240.0, 3200.0) * exp_decay(len(out), 110.0)
    place(out, a, 0.0, 0.94)
    place(out, b, 0.0, 0.22)
    return out


def build_point_defense_intercept(bank: RawSampleBank) -> np.ndarray:
    dur = 130.0
    out = _buf(dur)
    # Layer A: Pure ultra-crisp sci-fi laser snip (fs:414888, zero explosion grit)
    a = bandpass(slice_ms(bank.get("fs:414888"), 0.0, 110.0, rate=1.08), 420.0, 9600.0) * exp_decay(int(round(110.0 * SAMPLE_RATE / 1000.0)), 44.0)
    # Layer B: High-band laser beam deflection zap from fs:214990 (pitched 1.48x for tight point-defense feel)
    b = bandpass(slice_ms(bank.get("fs:214990"), 2200.0, 120.0, rate=1.48), 900.0, 10200.0) * exp_decay(int(round(120.0 * SAMPLE_RATE / 1000.0)), 42.0)
    # Layer C: Clean rapid laser intercept chirp (2400 -> 620 Hz)
    c = synth_pitch_drop(68.0, 2400.0, 620.0, 20.0, 24.0, harm2=0.10, attack_ms=1.5)
    place(out, a, 0.0, 0.76)
    place(out, b, 0.0, 0.68)
    place(out, c, 0.0, 0.28)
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
    dur = 78.0
    out = _buf(dur)
    # Smooth, rounded tactical terminal click (fs:528561 softened + warm low body fs:478197)
    a = bandpass(slice_ms(bank.get("fs:528561"), 0.0, dur, rate=0.92), 160.0, 3400.0) * exp_decay(len(out), 32.0)
    b = bandpass(slice_ms(bank.get("fs:478197"), 2.0, 48.0, rate=0.95), 140.0, 2200.0) * exp_decay(int(round(48.0 * SAMPLE_RATE / 1000.0)), 18.0)
    place(out, a, 0.0, 0.88)
    place(out, b, 0.0, 0.34)
    return out


def build_ui_queue_add(bank: RawSampleBank) -> np.ndarray:
    dur = 54.0
    out = _buf(dur)
    # Clean, natural, background-recessed tactile mechanical tap (zero bright melody, zero weird synth glide)
    tap = bandpass(slice_ms(bank.get("fs:456032"), 178.0, dur, rate=0.94), 150.0, 2500.0) * exp_decay(len(out), 21.0)
    warm = bandpass(slice_ms(bank.get("fs:528561"), 0.0, 46.0, rate=0.88), 140.0, 1800.0) * exp_decay(int(round(46.0 * SAMPLE_RATE / 1000.0)), 18.0)
    place(out, tap, 0.0, 0.88)
    place(out, warm, 2.0, 0.28)
    return out


def build_ui_queue_remove(bank: RawSampleBank) -> np.ndarray:
    dur = 48.0
    out = _buf(dur)
    # Exact same physical switch family as #26, gently darker & softer for natural cancel pairing
    tap = bandpass(slice_ms(bank.get("fs:456032"), 178.0, dur, rate=0.78), 120.0, 1700.0) * exp_decay(len(out), 18.0)
    dark = bandpass(slice_ms(bank.get("fs:478197"), 2.0, 38.0, rate=0.86), 110.0, 1400.0) * exp_decay(int(round(38.0 * SAMPLE_RATE / 1000.0)), 15.0)
    place(out, tap, 0.0, 0.88)
    place(out, dark, 2.0, 0.26)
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
    dur = 540.0
    out = _buf(dur)
    # Authoritative command-bridge low dual-pulse tactical warning (clear two-beat pulse, warm yet unmistakable)
    src = bank.get("fs:582912")
    p1 = bandpass(slice_ms(src, 10.0, 210.0, rate=1.18), 110.0, 2800.0)
    p1 = peaking_eq(p1, 680.0, 3.0, 1.1) * exp_decay(int(round(210.0 * SAMPLE_RATE / 1000.0)), 115.0)
    p2 = bandpass(slice_ms(src, 10.0, 285.0, rate=1.18), 110.0, 2800.0)
    p2 = peaking_eq(p2, 680.0, 3.5, 1.1) * exp_decay(int(round(285.0 * SAMPLE_RATE / 1000.0)), 145.0)
    # Subtle warm command-horn core harmonic reinforcement (311 Hz Eb4 + 466 Hz Bb4, restrained)
    h1 = lowpass(_tone_pip(180.0, 311.13, harm2=0.16, attack_ms=8.0, tau_ms=95.0) + 0.35 * _tone_pip(180.0, 466.16, harm2=0.08, attack_ms=10.0, tau_ms=85.0), 1800.0)
    h2 = lowpass(_tone_pip(240.0, 311.13, harm2=0.16, attack_ms=8.0, tau_ms=125.0) + 0.38 * _tone_pip(240.0, 466.16, harm2=0.08, attack_ms=10.0, tau_ms=115.0), 1800.0)
    place(out, p1, 0.0, 0.88)
    place(out, h1, 6.0, 0.36)
    place(out, p2, 235.0, 0.94)
    place(out, h2, 240.0, 0.40)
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
    dur = 88.0
    out = _buf(dur)
    # Clean, natural two-step soft tactile panel open (same warm family as ui-click, zero whoosh/glide)
    lead = bandpass(slice_ms(bank.get("fs:622060"), 178.0, 32.0, rate=0.95), 200.0, 2800.0) * exp_decay(int(round(32.0 * SAMPLE_RATE / 1000.0)), 13.0)
    land = bandpass(slice_ms(bank.get("fs:528561"), 0.0, 62.0, rate=1.06), 180.0, 3200.0) * exp_decay(int(round(62.0 * SAMPLE_RATE / 1000.0)), 26.0)
    place(out, lead, 0.0, 0.46)
    place(out, land, 26.0, 0.90)
    return out


def build_ui_modal_close(bank: RawSampleBank) -> np.ndarray:
    dur = 82.0
    out = _buf(dur)
    # Mirrored clean two-step soft tactile panel close (warmer landing -> darker quiet tuck, zero reversal)
    lead = bandpass(slice_ms(bank.get("fs:528561"), 0.0, 56.0, rate=0.82), 140.0, 2000.0) * exp_decay(int(round(56.0 * SAMPLE_RATE / 1000.0)), 23.0)
    tuck = bandpass(slice_ms(bank.get("fs:622060"), 178.0, 34.0, rate=0.78), 140.0, 1550.0) * exp_decay(int(round(34.0 * SAMPLE_RATE / 1000.0)), 14.0)
    place(out, lead, 0.0, 0.86)
    place(out, tuck, 24.0, 0.42)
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
    dur = 2150.0
    out = _buf(dur)
    # Modern military triumphant brass horn chord resolution (fs:336725 clean full cadence)
    horn = highpass(slice_ms(bank.get("fs:336725"), 12.0, dur, rate=1.0), 38.0)
    horn = peaking_eq(horn, 2800.0, 1.5, 1.0)
    t_ms = np.arange(len(horn), dtype=np.float64) * (1000.0 / SAMPLE_RATE)
    horn = horn * np.where(t_ms > 1550.0, np.exp(-(t_ms - 1550.0) / 360.0), 1.0)
    place(out, horn, 0.0, 1.0)
    return out


def build_ui_match_defeat(bank: RawSampleBank) -> np.ndarray:
    dur = 2250.0
    out = _buf(dur)
    # Somber low military brass defeat impact (fs:725204) + dark descending battle horn tail (fs:501030)
    hit = highpass(slice_ms(bank.get("fs:725204"), 10.0, dur, rate=1.0), 36.0)
    hit = lowpass(hit, 4600.0)
    t_ms = np.arange(len(hit), dtype=np.float64) * (1000.0 / SAMPLE_RATE)
    hit = hit * np.where(t_ms > 1450.0, np.exp(-(t_ms - 1450.0) / 420.0), 1.0)
    horn = bandpass(slice_ms(bank.get("fs:501030"), 140.0, 1850.0, rate=0.92), 65.0, 2600.0)
    th_ms = np.arange(len(horn), dtype=np.float64) * (1000.0 / SAMPLE_RATE)
    horn = horn * np.clip(th_ms / 240.0, 0.0, 1.0) * np.where(th_ms > 1100.0, np.exp(-(th_ms - 1100.0) / 420.0), 1.0)
    place(out, hit, 0.0, 0.92)
    place(out, horn, 320.0, 0.42)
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
        repo_root / ".scratch" / "开发票据" / "界面专项" / "P005-全仓CC0音效与界面音频收口" / "evidence" / "UI-P005-R2" / "raw",
        repo_root / ".scratch" / "开发票据" / "界面专项" / "P005-全仓CC0音效与界面音频收口" / "evidence" / "UI-P005-002" / "raw",
        repo_root / ".scratch" / "开发票据" / "界面专项" / "P005-全仓CC0音效与界面音频收口" / "evidence" / "UI-P005-003" / "raw",
        repo_root.parent / "RustedWarfare-Reforge" / ".scratch" / "开发票据" / "界面专项" / "P005-全仓CC0音效与界面音频收口" / "evidence" / "UI-P005-R2" / "raw",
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
