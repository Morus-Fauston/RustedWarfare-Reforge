"""Synthetic observations, deliberately independent of the game runner."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from trace_facts import Facts


def row(i, task=None, events=(), alive=True, goal=True, pos=0):
    actor = {"id": "a", "alive": alive, "x": float(pos).hex(), "y": 0.0.hex(),
             "target": {} if goal else None, "arrival": None,
             "tasks": [] if not task else [{"actionId": task, "kind": "MOVE", "target": None}]}
    return {"step": i, "units": [actor], "events": [{"unitId": "a", "kind": e} for e in events],
            "motion": [], "submission": [], "searches": [], "planning": [], "passages": [], "results": []}


class FactsTest(unittest.TestCase):
    def facts(self):
        return Facts({"initialMobileIds": ["a"], "effective": {
            "gates": [], "scene": {"units": [{"unitId": "a"}]}}})

    def test_replacement_cancellation_cutoff_and_death_are_not_arrival(self):
        f = self.facts()
        f.add(row(0, "first"))
        f.add(row(1, "second"))
        f.add(row(2, events=["movement-cancelled"], goal=False))
        f.add(row(3, "third"))
        f.add(row(4, alive=False))
        result = f.finish()
        self.assertEqual(["replaced", "cancelled", "dead"], [a["end"] for a in result["legs"]])
        self.assertEqual(0, result["throughput"]["arrivedByEvent"])
        f = self.facts()
        f.add(row(0, "pending"))
        self.assertEqual("cutoff", f.finish()["legs"][0]["end"])

    def test_new_tasks_keep_legacy_window_but_split_order_window(self):
        f = self.facts()
        for i in range(122):
            f.add(row(i, "a" if i < 60 else "b", pos=i % 2))
        result = f.finish()
        self.assertEqual(2, result["throughput"]["stalledTicks"])
        self.assertEqual(0, sum(leg["stalled"] for leg in result["legs"]))
        self.assertEqual(121, result["units"]["a"]["distance"])

    def test_missing_steps_and_duplicates_fail(self):
        f = self.facts()
        f.add(row(0))
        with self.assertRaises(ValueError):
            f.add(row(2))
        with self.assertRaises(ValueError):
            f.add(row(0))

    def test_birth_confirmation_and_disappearance(self):
        f = self.facts()
        f.initial.clear()
        f.mobile.clear()
        f.add(row(0, "go"))
        arrival = row(1, events=["movement-arrived"], goal=False)
        arrival["motion"] = [{"unit": "a", "origin": "go"}]
        f.add(arrival)
        f.add(row(2, "next"))
        death = row(3, events=["unit-died"])
        death["units"].clear()
        f.add(death)
        result = f.finish()
        self.assertFalse(result["units"]["a"]["initial"])
        self.assertEqual(1, result["throughput"]["arrivedByEvent"])
        self.assertEqual(["motion-arrived", "dead"], [leg["end"] for leg in result["legs"]])

    def test_duplicate_ids_scheduling_and_unassigned_results(self):
        f = self.facts()
        r = row(0)
        accepted = {"actionId": "x", "@type": "Result$Accepted"}
        denied = {"actionId": "x", "@type": "Result$Rejected", "error": {"code": "duplicate-action"}}
        action = {"actionId": "x", "unitId": "a", "actorPlayerId": "player", "@type": "MoveAction"}
        r["submission"] = [{"action": action, "admission": accepted},
                           {"action": dict(action, unitId="b"), "admission": denied},
                           {"action": dict(action, actionId="later", atStep="2"),
                            "admission": dict(accepted, actionId="later", queuedForStep="2")}]
        r["results"] = [accepted, denied, dict(accepted, actionId="unseen")]
        f.add(r)
        f.add(row(1))
        delayed = row(2)
        delayed["results"] = [dict(denied, actionId="later", error={"code": "inactive-unit"})]
        f.add(delayed)
        result = f.finish()
        commands = result["commands"]
        self.assertEqual([1, 1, 1], [len(c["published"]) for c in commands])
        self.assertEqual([0, 1], [c["published"][0]["sequence"] for c in commands[:2]])
        self.assertEqual(2, commands[2]["published"][0]["step"])
        self.assertEqual("inactive-unit", commands[2]["published"][0]["error"]["code"])
        self.assertEqual(["unseen"], [p["action"] for p in result["unassigned"]])

    def test_pending_replacement_promotion_and_cutoff(self):
        f = self.facts()
        r = row(0, "first")
        r["units"][0]["tasks"].extend([{"actionId": k, "kind": "MOVE"} for k in ("x", "y")])
        r["submission"] = [{"action": {"actionId": "y", "unitId": "a", "actorPlayerId": "p",
                                      "@type": "MoveAction", "append": True},
                            "admission": {"actionId": "y", "@type": "Result$Accepted"}}]
        f.add(r)
        f.add(row(1, "x"))
        result = f.finish()
        queues = {q["action"]: q for q in result["queues"]}
        self.assertEqual([1, 0], [i["slot"] for i in queues["x"]["intervals"]])
        self.assertEqual(1, queues["x"]["firstHead"])
        self.assertEqual("cutoff", queues["x"]["end"])
        self.assertEqual("removed-before-head", queues["y"]["end"])
        self.assertIsNone(queues["y"]["firstHead"])
        self.assertTrue(result["commands"][0]["append"])
        self.assertEqual(0, queues["y"]["sequence"])

    def test_loss_of_goal_is_not_confirmation(self):
        f = self.facts()
        f.add(row(0, "x"))
        f.add(row(1, goal=False))
        result = f.finish()
        self.assertEqual("unknown", result["legs"][0]["end"])
        self.assertEqual(1, result["throughput"]["legacyGoalCleared"])
        self.assertEqual(0, result["throughput"]["arrivalEvents"])
