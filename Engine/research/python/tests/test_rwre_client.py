"""Pure standard-library unittest suite for RwreResearchClient & ResearchWorkerDaemon."""

from __future__ import annotations

from pathlib import Path
import sys
import unittest

PYTHON_ROOT = Path(__file__).resolve().parents[1]
if str(PYTHON_ROOT) not in sys.path:
    sys.path.insert(0, str(PYTHON_ROOT))

from rwre_client import FlatBufferView, RwreResearchClient, RwreWorkerError, resolve_worker_classpath


REPO_ROOT = Path(__file__).resolve().parents[4]


class RwreResearchClientTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.classpath = resolve_worker_classpath(REPO_ROOT, auto_build=True)

    def test_ping_list_reset_three_tier_actions_illegal_stats_and_flat_buffer(self) -> None:
        with RwreResearchClient(repo_root=REPO_ROOT, classpath=self.classpath) as client:
            pong = client.ping()
            self.assertTrue(pong["ok"])
            self.assertEqual(1, pong["protocolVersion"])

            catalog = client.list_scenarios()
            self.assertEqual("RWRE-Bench v1", catalog["suite"])
            scenario_ids = {s["scenarioId"] for s in catalog["scenarios"]}
            self.assertIn("rwre-nav-dual-gate-v1", scenario_ids)
            self.assertIn("rwre-micro-tank-skirmish-v1", scenario_ids)
            self.assertIn("rwre-macro-land-duel-v1", scenario_ids)
            self.assertIn("IDLE", catalog["baselines"])
            self.assertIn("RANDOM_LEGAL", catalog["baselines"])
            self.assertIn("SCRIPTED_RUSH", catalog["baselines"])
            self.assertIn("REFORGE_BASIC_HARD", catalog["baselines"])

            reset_resp = client.reset(
                scenario_id="rwre-macro-land-duel-v1",
                seed=707,
                opponent="IDLE",
                include_flat=True,
            )
            auth0 = reset_resp["authorizedObservation"]
            visible_ids = {u["unitId"] for u in auth0["units"]}
            # Fog isolation: p2's hidden eastern base must NOT appear in p1's authorized observation.
            self.assertIn("p1-cc", visible_ids)
            self.assertNotIn("p2-cc", visible_ids)
            self.assertEqual(5, reset_resp["omniscientMetrics"]["enemyAliveUnits"])

            flat0 = FlatBufferView.from_dict(auth0["flat"])
            self.assertEqual(len(auth0["units"]), flat0.unit_count)
            self.assertEqual(12, flat0.unit_stride)
            self.assertEqual(48, flat0.map_width_tiles)
            self.assertEqual(36, flat0.map_height_tiles)

            # Submit all 3 action tiers + 3 deliberately illegal actions (fog-hidden target, unknown unit, out-of-bounds).
            step_resp = client.step(
                frame_skip=15,
                actions=[
                    # Level 1: Atomic move & produce
                    {"type": "move", "unitId": "p1-tank-1", "targetX": 360.0, "targetY": 340.0},
                    {"type": "produce", "factoryUnitId": "p1-lf", "unitTypeId": "c_tank"},
                    # Level 2: Shared flow-field group move
                    {"type": "group_move", "unitIds": ["p1-tank-1", "p1-tank-2"], "targetX": 420.0, "targetY": 360.0},
                    # Level 3: Global construction blueprint
                    {"type": "place_blueprint", "desiredTypeId": "c_turret_t1", "targetX": 220.0, "targetY": 440.0},
                    # Illegal #1: Attacking fog-hidden enemy ID must be rejected as fog-hidden-target
                    {"type": "attack", "unitId": "p1-tank-1", "targetUnitId": "p2-cc"},
                    # Illegal #2: Out-of-bounds target coordinate
                    {"type": "move", "unitId": "p1-tank-2", "targetX": 99999.0, "targetY": 99999.0},
                    # Illegal #3: Unknown unit ID
                    {"type": "stop", "unitId": "nonexistent-unit"},
                ],
                include_flat=True,
            )
            ill = step_resp["illegalActions"]
            self.assertGreaterEqual(ill["stepAcceptedCount"], 4)
            self.assertEqual(3, ill["stepRejectedCount"])
            self.assertEqual(3, ill["totalRejectedCount"])
            self.assertEqual(1, ill["stepRejectionReasons"].get("fog-hidden-target"))

            auth1 = step_resp["authorizedObservation"]
            self.assertEqual(1, len(auth1["blueprints"]))
            flat1 = FlatBufferView.from_dict(auth1["flat"])
            self.assertEqual(3.0, flat1.scalar_metrics[7])

            proc = client.process
            self.assertIsNotNone(proc)
        # Context exit must cleanly terminate the JVM daemon with zero zombie process left behind.
        assert proc is not None
        self.assertIsNotNone(proc.poll(), "ResearchWorkerDaemon must exit cleanly after context close")

    def test_batch_eval_is_deterministic_across_repeats(self) -> None:
        with RwreResearchClient(repo_root=REPO_ROOT, classpath=self.classpath) as client:
            r1 = client.batch_eval(
                scenario_id="rwre-micro-tank-skirmish-v1",
                seeds=[101, 202],
                steps=80,
                frame_skip=20,
                opponent="SCRIPTED_RUSH",
            )
            r2 = client.batch_eval(
                scenario_id="rwre-micro-tank-skirmish-v1",
                seeds=[101, 202],
                steps=80,
                frame_skip=20,
                opponent="SCRIPTED_RUSH",
            )
            self.assertEqual(2, len(r1["runs"]))
            self.assertEqual(r1["runs"], r2["runs"])

    def test_exception_and_eof_exit_leave_zero_zombie_process(self) -> None:
        proc = None
        with self.assertRaises(RuntimeError):
            with RwreResearchClient(repo_root=REPO_ROOT, classpath=self.classpath) as client:
                proc = client.process
                self.assertTrue(client.is_running)
                client.ping()
                raise RuntimeError("simulated caller crash")
        self.assertIsNotNone(proc)
        assert proc is not None
        self.assertIsNotNone(proc.poll(), "Daemon must exit cleanly even on caller exception")

        # Also test abrupt stdin EOF without explicit shutdown JSON, followed by close() on already-closed stdin.
        raw_client = RwreResearchClient(repo_root=REPO_ROOT, classpath=self.classpath)
        raw_proc = raw_client.process
        assert raw_proc is not None and raw_proc.stdin is not None
        raw_client.ping()
        raw_proc.stdin.close()
        # Calling close() immediately while stdin is already closed MUST NOT raise ValueError and must reap process.
        raw_client.close()
        self.assertIsNotNone(raw_proc.poll(), "Daemon must exit cleanly when close() runs after stdin closed")
        self.assertEqual(0, raw_proc.returncode, "Daemon must exit with code 0 on stdin EOF")

    def test_error_recovery_nan_rejection_and_repeated_open_close_clean(self) -> None:
        with RwreResearchClient(repo_root=REPO_ROOT, classpath=self.classpath) as client:
            client.reset(scenario_id="rwre-macro-land-duel-v1", seed=123, opponent="IDLE", max_steps=1)
            # NaN coordinates must be rejected client-side (strict JSON, allow_nan=False).
            with self.assertRaises(ValueError):
                client.step(
                    frame_skip=1,
                    actions=[{"type": "move", "unitId": "p1-tank-1", "targetX": float("nan"), "targetY": 100.0}],
                )
            # Invalid frame_skip must raise RwreWorkerError and leave daemon healthy for subsequent requests.
            with self.assertRaises(RwreWorkerError):
                client.step(frame_skip=0)
            pong = client.ping()
            self.assertTrue(pong["ok"])

        # Repeatedly open & close clients to verify clean teardown & no atexit leak/error.
        for _ in range(3):
            c = RwreResearchClient(repo_root=REPO_ROOT, classpath=self.classpath)
            p = c.process
            self.assertTrue(c.ping()["ok"])
            c.close()
            c.close()  # idempotent
            assert p is not None
            self.assertIsNotNone(p.poll())


if __name__ == "__main__":
    unittest.main()
