#!/usr/bin/env python3
"""Unit tests for Decompile/tools/build_cc0_sfx.py (UI-P005)."""
from __future__ import annotations

import math
import sys
import tempfile
import unittest
from pathlib import Path

import numpy as np

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import build_cc0_sfx as sfx  # noqa: E402


def _write_synthetic_raw_wav(path: Path, seed: int, duration_sec: float = 5.0) -> None:
    rng = np.random.default_rng(seed)
    n = int(round(duration_sec * sfx.SAMPLE_RATE))
    t = np.arange(n, dtype=np.float64) / sfx.SAMPLE_RATE
    # Broadband transient + deterministic harmonic material across full timeline
    sig = (
        0.55 * rng.normal(0.0, 0.4, size=n)
        + 0.35 * np.sin(2.0 * math.pi * (140.0 + (seed % 7) * 37.0) * t)
        + 0.25 * np.sin(2.0 * math.pi * (820.0 + (seed % 11) * 95.0) * t)
    )
    peak = float(np.max(np.abs(sig)))
    pcm = np.clip(np.rint((sig / max(peak, 1e-9)) * 28000.0), -32767, 32767).astype(np.int16)
    path.write_bytes(sfx.encode_canonical_wav(pcm))


class BuildCc0SfxTest(unittest.TestCase):
    def test_all_36_cues_are_byte_deterministic_and_pass_all_invariants(self) -> None:
        all_sources = sorted({src for spec in sfx.ALL_CUE_SPECS for src in spec.sources})
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            raw_dir = root / "raw"
            raw_dir.mkdir()
            for idx, src in enumerate(all_sources):
                sid = src.split(":", 1)[1]
                _write_synthetic_raw_wav(raw_dir / f"fs_{sid}_fixture.wav", seed=1000 + idx)

            out_a = root / "out_a"
            out_b = root / "out_b"
            res_a = sfx.build_scope(sfx.ALL_CUE_SPECS, sfx.RawSampleBank([raw_dir]), out_a)
            res_b = sfx.build_scope(sfx.ALL_CUE_SPECS, sfx.RawSampleBank([raw_dir]), out_b)

            self.assertEqual(36, len(res_a))
            self.assertEqual([r["sha256"] for r in res_a], [r["sha256"] for r in res_b])
            self.assertEqual(36, len({r["sha256"] for r in res_a}))
            total_bytes = sum(int(r["bytes"]) for r in res_a)
            self.assertLessEqual(total_bytes, sfx.MAX_TOTAL_BYTES)
            for spec in sfx.ALL_CUE_SPECS:
                bytes_a = (out_a / spec.filename).read_bytes()
                bytes_b = (out_b / spec.filename).read_bytes()
                self.assertEqual(bytes_a, bytes_b, f"Non-deterministic output for {spec.filename}")
                meta = sfx.verify_wav_bytes(bytes_a, spec)
                self.assertGreaterEqual(meta["peak"], sfx.PEAK_MIN)
                self.assertLessEqual(meta["peak"], sfx.PEAK_MAX)
                self.assertLess(abs(meta["mean"]), sfx.MEAN_MAX)
                self.assertLessEqual(abs(meta["firstSample"]), sfx.ENDPOINT_MAX)
                self.assertLessEqual(abs(meta["lastSample"]), sfx.ENDPOINT_MAX)

    def test_verify_wav_bytes_rejects_dc_offset_and_clicking_endpoints(self) -> None:
        spec = sfx.WORLD_CUE_SPECS[0]
        n = int(round(0.24 * sfx.SAMPLE_RATE))
        # High DC bias should fail
        biased = np.full(n, 4000, dtype=np.int16)
        biased[0] = 0
        biased[-1] = 0
        with self.assertRaises(ValueError):
            sfx.verify_wav_bytes(sfx.encode_canonical_wav(biased), spec)
        # Non-zero endpoint should fail
        t = np.arange(n, dtype=np.float64) / sfx.SAMPLE_RATE
        clicking = np.rint(np.sin(2.0 * math.pi * 440.0 * t) * 20000.0).astype(np.int16)
        clicking[0] = 500
        with self.assertRaises(ValueError):
            sfx.verify_wav_bytes(sfx.encode_canonical_wav(clicking), spec)


if __name__ == "__main__":
    unittest.main()
