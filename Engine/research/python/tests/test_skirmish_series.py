"""Paired policy results are reproducible independently of timing noise."""
import csv
import json
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from rwre_client import paired, tournament_index


class SkirmishSeriesTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name) / "matches"
        self.db = self.root.parent / "series.sqlite"
        self.root.mkdir()
        self.manifest = dict(engineVersion="v1.2.3", gitSha="e" * 40, scenarioId="crossing",
                             seeds=[7], policyName="RoundRobin(red,blue)", stepsPerSeed=20,
                             scenarioSha256="2" * 64, contentSha256="3" * 64, config={})
        self.red = dict(setup=dict(controller="basic", personality="BALANCED", difficulty="NORMAL", cohorts=True),
                        income=90, killed=1, lost=2, engaged=3, fielded=4, reorders=2, decisionNs={"1": 10, "7": 20})
        self.blue = dict(self.red, income=10, killed=2, lost=1, engaged=2, reorders=1,
                         setup=dict(self.red["setup"], cohorts=False), decisionNs={"2": 30})

    def write(self, *rows, steps=10):
        (self.root / "ExperimentManifest.json").write_text(json.dumps(self.manifest), encoding="utf8")
        (self.root / "standings.csv").write_text("agent_id\nred\nblue\n", encoding="utf8")
        with (self.root / "matches.csv").open("w", newline="", encoding="utf8") as file:
            file.write("match_index,seed,seat1_player,seat2_player,seat1_agent,seat2_agent,winner_agent,"
                       "termination,steps_played,seat1_value,seat2_value,final_sha256,scenario_sha256,"
                       "seat1_stats,seat2_stats,status\n")
            for index, red, status in rows:
                order = ["red", "blue"]
                stats = [red, self.blue]
                if index:
                    order.reverse()
                    stats.reverse()
                csv.writer(file).writerow([index, 7, "p1", "p2", *order, "DRAW" if index else "red", "outcome",
                                           steps, 12, 11, "b" * 64, "2" * 64, *map(json.dumps, stats), status])

    def test_retry_missing_reverse_and_pooled_numerators(self):
        self.write((0, self.red, "complete"), (1, self.red, "failed"))
        partial = paired.tournament_pairs([self.root])
        self.assertEqual(1, partial["missing"])
        self.assertEqual([], partial["matrix"])
        self.write((0, self.red, "complete"), (1, self.red, "failed"),
                   (0, dict(self.red, decisionNs={"1": 50, "7": 60}), "complete"), (1, self.red, "complete"))
        raw = paired.tournament_pairs([self.root])
        self.assertEqual(raw, tournament_index.rebuild_tournament([self.root], self.db))
        self.assertEqual(raw, tournament_index.query_tournament(self.db, config="red"))
        self.assertEqual(2, raw["games"])
        row, = raw["rows"]
        self.assertEqual(1, row["failedAttempts"]["forward"])
        self.assertEqual([10, 90], [stats["income"] for stats in row["reverse"]["seats"]])
        summary = {s["agent"]: s for s in raw["matrix"]}
        self.assertEqual((1, 0, 1), tuple(summary["red"][k] for k in ("wins", "losses", "draws")))
        self.assertEqual(180, summary["red"]["income"])
        self.assertEqual(4, summary["blue"]["killed"])
        self.assertEqual(0.75, summary["red"]["engagementRate"])
        self.assertEqual(0.2, summary["red"]["reordersPerStep"])
        self.assertEqual(3.0, summary["red"]["decisionNsPerStep"])
        self.assertEqual(20, summary["red"]["decisionP95Ns"])
        with sqlite3.connect(self.db) as conn:
            self.addCleanup(conn.close)
            conn.execute("DELETE FROM matches WHERE reversed=0")
        with self.assertRaises(ValueError):
            tournament_index.query_tournament(self.db)

    def test_continuous_controller_beyond_default_csv_field_limit(self):
        self.manifest["stepsPerSeed"] = 14400
        record = dict(self.red, decisionNs={str(i): 900001 for i in range(14400)})
        self.write((0, record, "complete"), (1, record, "complete"), steps=14400)
        previous = csv.field_size_limit()
        report = paired.tournament_pairs([self.root])
        self.assertEqual(previous, csv.field_size_limit())
        self.assertEqual(28800, report["matrix"][1]["decisions"])

    def test_measured_cutoffs_cannot_turn_values_into_wins_or_report_premature_draws(self):
        for winner, termination in (("red", "step-limit-value"), ("red", "step-limit-draw"), ("DRAW", "step-limit-draw")):
            self.write((0, self.red, "complete"))
            ledger = self.root / "matches.csv"
            text = ledger.read_text(encoding="utf8").replace(",red,outcome,", f",{winner},{termination},")
            ledger.write_text(text, encoding="utf8")
            with self.assertRaises(ValueError):
                paired.tournament_pairs([self.root])

    def test_conflicting_retries_seat_drift_and_invalid_counts(self):
        for key, value in (("engaged", 5), ("decisionNs", {"10": 1}), ("income", -10), ("lost", True),
                           ("decisionNs", {"1": -1}), ("setup", dict(self.red["setup"], difficulty="HARD"))):
            with self.subTest(key=key):
                self.write((0, self.red, "complete"), (1, dict(self.red, **{key: value}), "complete"))
                with self.assertRaises(ValueError):
                    paired.tournament_pairs([self.root])
        for change in (dict(income=95), dict(decisionNs={"2": 80})):
            self.write((0, self.red, "complete"), (0, dict(self.red, **change), "complete"))
            with self.assertRaises(ValueError):
                paired.tournament_pairs([self.root])
