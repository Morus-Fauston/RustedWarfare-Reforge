"""Read native two-sided tournament exports without changing their ledgers."""
import csv
import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from rwre_client import index, paired


class TournamentPairTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name) / "source"
        self.root.mkdir()
        self.db = self.root.parent / "pairs.db"
        self.manifest = dict(engineVersion="v1.0.0", gitSha="a" * 40, scenarioId="mirror",
                             seeds=[7], policyName="RoundRobin(red,blue)", stepsPerSeed=20,
                             scenarioSha256="2" * 64, contentSha256="3" * 64, config={})
        self.forward = [0, 7, "p1", "p2", "red", "blue", "red", "outcome", 12, 7, 1, "a" * 64]
        self.reverse = [1, 7, "p1", "p2", "blue", "red", "red", "cutoff", 20, 3, 8, "b" * 64]

    def write(self, rows):
        (self.root / "ExperimentManifest.json").write_text(json.dumps(self.manifest), encoding="utf8")
        (self.root / "standings.csv").write_text("agent_id,games\nred,2\nblue,2\n", encoding="utf8")
        with (self.root / "matches.csv").open("w", newline="", encoding="utf8") as stream:
            stream.write("match_index,seed,seat1_player,seat2_player,seat1_agent,seat2_agent,winner_agent,"
                         "termination,steps_played,seat1_value,seat2_value,final_sha256,scenario_sha256,status\n")
            csv.writer(stream).writerows(
                r if len(r) == 14 else r[:-1] + [self.manifest["scenarioSha256"], r[-1]] for r in rows
            )

    def reconcile(self):
        def hashes():
            return {p: hashlib.sha256(p.read_bytes()).hexdigest() for p in self.root.iterdir()}
        before = hashes()
        result = paired.tournament_pairs([self.root])
        for _ in range(2):
            self.assertEqual(result, index.rebuild_tournament([self.root], self.db))
        self.assertEqual(before, hashes())
        return result

    def test_query_counts_and_filters(self):
        import rwre_client
        failed = self.forward[:6] + [""] * 6 + ["timeout"]
        self.write([failed])
        result = self.reconcile()
        row, = result["rows"]
        self.assertEqual({"forward": 0, "reverse": 1}, row["attempts"])
        self.assertEqual(row["attempts"], row["failedAttempts"])
        self.write([failed, self.forward + ["complete"], self.reverse + ["complete"]])
        self.assertIs(index.rebuild_tournament, rwre_client.rebuild_tournament)
        result = self.reconcile()
        before = self.db.read_bytes()
        self.assertEqual(2, result["rows"][0]["attempts"]["reverse"])
        self.assertEqual(1, result["rows"][0]["failedAttempts"]["reverse"])
        self.assertEqual(result, rwre_client.query_tournament(self.db, map_id="mirror", config="blue",
                                                            git_sha="A"*40, engine_version="v1.0.0"))
        for filters in (dict(config="other"), dict(map_id="missing"), dict(git_sha="b"*40),
                        dict(engine_version="v9.0.0")):
            self.assertEqual([], index.query_tournament(self.db, **filters)["rows"])
        output = subprocess.check_output(
            [sys.executable, "-B", "-W", "error", "-m", "rwre_client.index", "query-tournament",
             "--db", self.db, "--config", "red"], cwd=Path(__file__).resolve().parents[1])
        self.assertEqual(result, json.loads(output))
        self.assertEqual(before, self.db.read_bytes())

    def test_bad_manifest_and_duplicate_seeds(self):
        for bad in (dict(seeds=[7, 7]), dict(policyName=1), dict(engineVersion="one context per match"),
                    dict(config=None), dict(contentSha256="bad")):
            self.write([])
            (self.root / "ExperimentManifest.json").write_text(json.dumps(dict(self.manifest, **bad)), "utf8")
            with self.assertRaises(ValueError):
                paired.tournament_pairs([self.root])
        (self.root / "ExperimentManifest.json").write_text("{}", "utf8")
        with self.assertRaises(ValueError):
            paired.tournament_pairs([self.root])

    def test_module_entry_points_and_package_exports(self):
        from rwre_client import rebuild_index
        self.assertIs(index.rebuild_index, rebuild_index)
        self.write([self.forward + ["complete"]])
        for module, args in (("index", ["rebuild-tournament", self.root, "--db", self.db]),
                             ("paired", ["--tournament", self.root])):
            output = subprocess.check_output(
                [sys.executable, "-B", "-W", "error", "-m", "rwre_client." + module, *args],
                cwd=Path(__file__).resolve().parents[1], timeout=30)
            self.assertEqual(paired.tournament_pairs([self.root]), json.loads(output))

    def test_side_mapping_retry_and_missing(self):
        failed = self.forward[:6] + [""] * 6 + ["failed"]
        self.write([failed, self.reverse + ["complete"]])
        partial = self.reconcile()
        self.assertEqual(1, partial["games"])
        self.assertEqual("incomplete_pair", partial["rows"][0]["status"])
        self.assertIsNone(partial["rows"][0]["reverse"])
        self.write([failed, self.reverse + ["complete"], self.forward + ["complete"]] * 2)
        result = self.reconcile()
        self.assertEqual(2, result["games"])
        self.assertEqual(1, result["paired"])
        row, = result["rows"]
        self.assertEqual(["blue", "red"], row["configPair"])
        self.assertEqual([3, 8], row["forward"]["values"])
        self.assertEqual([1, 7], row["reverse"]["values"])
        self.assertEqual(["loss", "win"], row["reverse"]["outcomes"])
        self.assertEqual(20, row["forward"]["steps"])
        self.write([])
        self.assertEqual("incomplete_pair", self.reconcile()["rows"][0]["status"])

    def test_retry_second_seed_checks_its_own_scenario(self):
        self.manifest["seeds"] = [7, 8]
        second = [2, 8, *self.forward[2:]]
        self.write([self.forward + ["2" * 64, "complete"], second + ["4" * 64, "complete"]])
        first = self.root
        self.root = first.parent / "retry"
        self.root.mkdir()
        self.manifest.update(seeds=[8], scenarioSha256="4" * 64)
        self.write([[0, 8, *self.forward[2:], "4" * 64, "complete"],
                    [1, 8, *self.reverse[2:], "4" * 64, "complete"]])
        report = paired.tournament_pairs([first, self.root])
        self.assertEqual((3, 1), (report["games"], report["paired"]))
        self.assertEqual(report, index.rebuild_tournament([first, self.root], self.db))
        self.manifest["scenarioSha256"] = "5" * 64
        self.write([[1, 8, *self.reverse[2:], "5" * 64, "complete"]])
        with self.assertRaisesRegex(ValueError, "scenario"):
            paired.tournament_pairs([first, self.root])

    def test_reject_ambiguous_results_and_protect_sources(self):
        for i, bad in ((1, 8), (4, "unknown"), (6, "third"), (8, -1), (9, "nan"), (11, "bad")):
            with self.subTest(i=i):
                changed = self.forward.copy()
                changed[i] = bad
                self.write([changed + ["complete"]])
                with self.assertRaises(ValueError):
                    paired.tournament_pairs([self.root])
        self.write([self.forward + ["complete"], self.forward[:-1] + ["d" * 64, "complete"]])
        with self.assertRaisesRegex(ValueError, "Conflicting"):
            paired.tournament_pairs([self.root])
        self.write([self.forward + ["complete"]])
        with self.assertRaises(ValueError):
            index.rebuild_tournament([self.root], self.root / "matches.csv")
