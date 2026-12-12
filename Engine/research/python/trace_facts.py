"""Stream a host experiment trace and independently account for movement and passage facts.

Run with a match file, optionally --metrics metrics.jsonl to check the corresponding row.
No game runtime, content loader or JVM is required. Never serve these files to a player.
"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict, deque
import gzip
import hashlib
import json
import math
from pathlib import Path


def xy(point):
    return float.fromhex(point["x"]), float.fromhex(point["y"])


class Direction:
    """Independent segment-plane calculation. Count continuous in-band paths only."""

    def __init__(self, gate, forward):
        self.name, self.forward = gate["id"], forward
        self.axis = 0 if gate["axisX"] else 1
        lo, hi = (float.fromhex(gate[k]) for k in ("entryThreshold", "exitThreshold"))
        self.start, self.end = (lo, hi) if forward else (hi, lo)
        self.span = tuple(float.fromhex(gate[k]) for k in ("minOrtho", "maxOrtho"))
        self.open = {}
        self.exits = []
        self.centers = 0

    def observe(self, key, before, after, step):
        if before is None:
            return
        x, y = before[self.axis], before[1-self.axis]
        u, v = after[self.axis], after[1-self.axis]
        low, high = self.span
        a, b = (p-self.start for p in (x, u))
        sign = 1 if self.end > self.start else -1
        a, b = a*sign, b*sign
        length = abs(self.end-self.start)

        def hits(level):
            if not a < level <= b:
                return False
            side = y + (v-y) * ((level-a)/(b-a))
            return low <= side <= high

        if hits(length/2):
            self.centers += 1
        if hits(0):
            self.open[key] = (step, False)
        if key in self.open:
            entered, turned = self.open[key]
            if hits(length):
                self.exits.append((step, key, entered == step, turned))
                del self.open[key]
            elif b < 0 or not low <= v <= high:
                del self.open[key]
            else:
                self.open[key] = (entered, turned or b < a)

    def summary(self):
        return dict(gate=self.name, forward=self.forward, trips=len(self.exits),
                    unique=len({e[1] for e in self.exits}), open=len(self.open), centers=self.centers,
                    firstStep=str(self.exits[0][0]) if self.exits else None,
                    lastStep=str(self.exits[-1][0]) if self.exits else None,
                    singleStep=sum(e[2] for e in self.exits), withTurn=sum(e[3] for e in self.exits))


def stalled(history, point, active):
    if not active:
        history.clear()
        return False
    result = len(history) == 120 and math.dist(history[0], point) < 12.0
    history.append(point)
    return result


class Facts:
    """Observed task intervals are distinct from submissions and from arrival events."""

    def __init__(self, receipt):
        self.initial = {u["unitId"] for u in receipt["effective"]["scene"]["units"]}
        self.mobile = set(receipt["initialMobileIds"])
        self.profiles = receipt["effective"].get("workProfiles", {})
        self.actor = {}
        self.work = {}
        self.outcomes = []
        self.sides = [Direction(g, forward) for g in receipt["effective"]["gates"] for forward in (True, False)]
        self.previous = {}
        self.windows = defaultdict(lambda: deque(maxlen=120))
        self.leg_windows = defaultdict(lambda: deque(maxlen=120))
        self.active = {}
        self.units = {}
        self.legs = []
        self.commands = []
        self.accepted = {}
        self.scheduled = defaultdict(dict)
        self.unassigned = []
        self.pending = {}
        self.queues = []
        self.arrivals = Counter()
        self.ever = set()
        self.step = -1
        self.legacy = 0
        self.threshold = {50: None, 90: None, 100: None}
        self.passages = []
        self.planning = []
        self.searches = []

    def _close(self, key, end):
        leg = self.active.pop(key, None)
        if leg is not None:
            leg["end"], leg["endStep"] = end, self.step
        self.leg_windows.pop(key, None)

    def _commands(self, row):
        # Immediate results are emitted in submission order. A scheduled acceptance
        # has no immediate publication and can still fail on its execution step.
        immediate = defaultdict(deque)
        for index, item in enumerate(row["submission"]):
            action, result = item["action"], item["admission"]
            scheduled = result.get("queuedForStep")
            event = dict(step=self.step, sequence=index, unit=action.get("unitId"), action=action["actionId"],
                         actor=action["actorPlayerId"], kind=action["@type"].split(".")[-1],
                         target=action.get("target"), atStep=action.get("atStep"), append=action.get("append"),
                         status=result["@type"].split("$")[-1], scheduled=scheduled,
                         error=result.get("error"), published=[])
            self.commands.append(event)
            if event["status"] == "Accepted":
                self.accepted[event["action"]] = event
            if scheduled is None:
                immediate[event["action"]].append((result, event))
            else:
                self.scheduled[int(scheduled)][event["action"]] = event

        due = self.scheduled.pop(self.step, {})
        for index, result in enumerate(row["results"]):
            key = result["actionId"]
            publication = dict(step=self.step, sequence=index, action=key,
                               result=result["@type"].split("$")[-1], error=result.get("error"))
            pending = immediate[key]
            if pending and pending[0][0] == result:
                event = pending.popleft()[1]
            elif not pending and key in due:
                event = due.pop(key)
            else:
                self.unassigned.append(publication)
                continue
            event["published"].append(publication)

    def _queues(self, row):
        """Intervals use observed post-step slots. Missing from a queue does not establish why."""
        observed = {}
        for unit in row["units"]:
            if not unit["alive"]:
                continue
            for slot, task in enumerate(unit["tasks"]):
                key = (unit["id"], task["actionId"])
                queue = self.pending.pop(key, None)
                if queue is None:
                    command = self.accepted.get(key[1], {})
                    queue = dict(unit=key[0], action=key[1], submission=command.get("step"),
                                 sequence=command.get("sequence"), firstHead=None, intervals=[])
                    self.queues.append(queue)
                if slot == 0 and queue["firstHead"] is None:
                    queue["firstHead"] = self.step
                spans = queue["intervals"]
                if not spans or spans[-1]["slot"] != slot or spans[-1]["kind"] != task["kind"]:
                    spans.append(dict(slot=slot, kind=task["kind"], start=self.step))
                spans[-1]["last"] = self.step
                observed[key] = queue
        for (unit, _), queue in self.pending.items():
            status = self.units[unit]["end"]
            if status == "cutoff":
                status = "removed-before-head" if queue["firstHead"] is None else "removed"
            queue.update(end=status, endStep=self.step)
        self.pending = observed

    def _work_range(self, unit, task):
        """Report geometric candidates only. Construction also depends on orientation and preparation."""
        worker = self.profiles.get(unit.get("type"))
        if not worker:
            return None
        if task["kind"] == "BUILD":
            target_type = task.get("buildingTypeId")
            center = task.get("target")
        elif task["kind"] == "CONSTRUCT":
            target = self.actor.get(task.get("targetUnitId") or unit.get("constructionTarget"))
            if not target:
                return None
            target_type = target["type"]
            center = {k: target[k] for k in ("x", "y")}
        else:
            return None
        profile = self.profiles.get(target_type)
        if not center or not profile or (not worker["nativeBay"] and worker["range"] is None):
            return None
        base = 230.0 if worker["nativeBay"] else float.fromhex(worker["range"])
        bonus = float.fromhex(worker["bonus"] or "0") if profile["building"] else 0.0
        reach = base + max(110.0 if profile["water"] else 0.0, bonus) + float.fromhex(task["extraWorkRange"])
        return dict(anchor=center, range=reach.hex(), basis="construction-center",
                    continuingRange=(reach+5.0).hex() if task["kind"] == "CONSTRUCT" else None)

    def _task(self, unit, point, distance, events, sample):
        key = unit["id"]
        task = next(iter(unit["tasks"]), None)
        action = task["actionId"] if task else None
        current = self.active.get(key)
        if current and (action != current["action"] or task["kind"] != current["kind"]):
            if sample.get("origin") == current["action"]:
                current["distance"] += distance
                distance = 0.0
            if current["action"] == action:
                reason = "phase-change"
            elif "movement-cancelled" in events:
                reason = "cancelled"
            elif "movement-arrived" in events and sample.get("origin") == current["action"]:
                reason = "motion-arrived"
            elif action is not None:
                reason = "replaced"
            else:
                reason = "unknown"
            self._close(key, reason)
        if task is None:
            return
        if key not in self.active:
            command = self.accepted.get(action, {})
            leg = dict(unit=key, action=action, kind=task["kind"], start=self.step,
                       submission=command.get("step"), sequence=command.get("sequence"),
                       target=task.get("target"), targetUnit=task.get("targetUnitId"),
                       firstMotion=None, firstRange=None, firstWorking=None, ranges=[],
                       distance=0.0, stalled=0, targetTicks=0)
            self.legs.append(leg)
            self.active[key] = leg
        leg = self.active[key]
        if sample.get("origin") == action and leg["firstMotion"] is None:
            leg["firstMotion"] = self.step
        if self.step > leg["start"] or sample.get("origin") == action:
            leg["distance"] += distance
        active = unit["target"] is not None
        leg["targetTicks"] += int(active)
        leg["stalled"] += int(stalled(self.leg_windows[key], point, active))
        if self.work.get(key, {}).get("working") and leg["firstWorking"] is None:
            leg["firstWorking"] = self.step
        goal = self._work_range(unit, task) or (task.get("motionContract") or {}).get("goal") or {}
        if goal.get("range") is not None and goal.get("anchor"):
            if not leg["ranges"] or leg["ranges"][-1]["goal"] != goal:
                leg["ranges"].append(dict(step=self.step, goal=goal))
            if leg["firstRange"] is None and math.dist(point, xy(goal["anchor"])) <= float.fromhex(goal["range"]):
                leg["firstRange"] = self.step

    def add(self, row):
        if row["step"] != self.step + 1:
            raise ValueError("missing or repeated step")
        self.step = row["step"]
        self._commands(row)
        events = defaultdict(list)
        for event in row["events"]:
            key, kind = event["unitId"], event["kind"]
            events[key].append(kind)
            if kind == "movement-arrived" and key is not None:
                self.arrivals[key] += 1
        motion = {s["unit"]: s for s in row["motion"]}
        self.actor = {u["id"]: u for u in row["units"]}
        self.work = {u["unitId"]: u for u in row.get("work", [])}
        for event in row["events"]:
            if event["kind"] in ("movement-arrived", "movement-cancelled", "unit-died", "construction-completed"):
                unit = event["unitId"]
                self.outcomes.append(dict(step=self.step, unit=unit, kind=event["kind"],
                    observedOrigin=motion.get(unit, {}).get("origin"),
                    arrival=self.actor.get(unit, {}).get("arrival")))
        for stage in row["planning"]:
            for work in stage["slices"]:
                self.planning.append(dict(step=self.step, units=work["unitIds"], reason=work["reason"],
                                          completed=work["completed"], restarted=work["restarted"]))
        for search in row["searches"]:
            self.searches.append({**search, "observed": self.step})
        self.passages.extend(dict(event, step=self.step) for event in row["passages"])
        seen = set()
        self.legacy = 0
        for unit in row["units"]:
            key = unit["id"]
            if key in seen:
                raise ValueError("duplicate unit")
            seen.add(key)
            stat = self.units.setdefault(key, dict(first=self.step, initial=key in self.initial, distance=0.0,
                                                   targetTicks=0, stalled=0, arrivalSteps=[]))
            stat["last"] = self.step
            if not unit["alive"]:
                stat["end"] = "dead"
                self._close(key, "dead")
                continue
            stat["end"] = "cutoff"
            point = xy(unit)
            before = self.previous.get(key)
            distance = math.dist(point, before) if before else 0.0
            stat["distance"] += distance
            for side in self.sides:
                side.observe(key, before, point, self.step)
            self.previous[key] = point
            active = unit["target"] is not None
            if active:
                self.ever.add(key)
                stat["targetTicks"] += 1
            elif key in self.ever:
                self.legacy += 1
            stat["stalled"] += int(stalled(self.windows[key], point, active))
            if "movement-arrived" in events[key]:
                stat["arrivalSteps"].append(self.step)
            self._task(unit, point, distance, events[key], motion.get(key, {}))
        for key in list(self.previous):
            if self.units[key]["end"] == "dead" or key not in seen:
                if key not in seen:
                    status = "dead" if "unit-died" in events[key] else "lost"
                    self.units[key]["end"] = status
                    self._close(key, status)
                del self.previous[key]
                self.windows.pop(key, None)
                for side in self.sides:
                    side.open.pop(key, None)
        self._queues(row)
        for pct, value in self.threshold.items():
            if self.mobile and value is None and self.legacy * 100 >= pct * len(self.mobile):
                self.threshold[pct] = self.step

    def finish(self):
        for queue in self.pending.values():
            queue.update(end="cutoff", endStep=self.step)
        for key in list(self.active):
            self._close(key, "cutoff")
        sides = [s.summary() for s in self.sides]
        counts = {s["gate"]: s["unique"] for s in sides if s["forward"]}
        ratio, flow = None, "not-paired"
        if len(counts) == 2:
            low, high = sorted(counts.values())
            ratio = low/high if high else None
            flow = "observed" if high else "no-flow"
        summary = dict(totalMobileUnits=len(self.mobile), legacyGoalCleared=self.legacy,
                       arrivedByEvent=len(self.arrivals), arrivalEvents=sum(self.arrivals.values()),
                       targetTicks=sum(u["targetTicks"] for u in self.units.values()),
                       stalledTicks=sum(u["stalled"] for u in self.units.values()),
                       passages=sides, gateCrossings=counts, flow=flow, dualLaneFlowRatio=ratio)
        summary.update({f"legacyT{p}Step": v for p, v in self.threshold.items()})
        return dict(throughput=summary, units=self.units, commands=self.commands, legs=self.legs,
                    unassigned=self.unassigned, queues=self.queues,
                    passages=self.passages, planning=self.planning, searches=self.searches, outcomes=self.outcomes)


def recompute(path):
    digest = hashlib.sha256()
    with gzip.open(path, "rb") as stream:
        def line():
            data = stream.readline()
            digest.update(data)
            return json.loads(data)

        header = line()
        if header["format"] != "kinematics-trace/2":
            raise ValueError("unsupported format")
        receipt = header["input"]
        facts = Facts(receipt)
        for _ in range(receipt["effective"]["steps"]):
            facts.add(line())
        footer = json.loads(stream.readline())
        digest.update(footer["finalObservation"].encode("ascii"))
        if footer["count"] != facts.step + 1 or stream.read(1) or digest.hexdigest() != footer["sha256"]:
            raise ValueError("incomplete or altered trace")
    return dict(run=receipt["run"], match=receipt["match"], config=receipt["configLabel"],
                seed=receipt["effective"]["seed"], steps=facts.step+1, source=footer["sha256"],
                finalStateSha256=footer["finalObservation"], **facts.finish())


def check_metrics(report, path):
    from decimal import Decimal, ROUND_HALF_UP
    with path.open(encoding="utf8") as stream:
        batch = [json.loads(line) for line in stream]
    row = batch[report["match"]]
    for name, key in [("experimentId", "run"), ("configLabel", "config"), ("seed", "seed"),
                      ("steps", "steps"), ("finalStateSha256", "finalStateSha256")]:
        if row[name] != report[key]:
            raise ValueError(f"wrong run: {name}")
    expected = dict(report["throughput"])
    if expected["dualLaneFlowRatio"] is not None:
        ratio = Decimal(str(expected["dualLaneFlowRatio"]))
        expected["dualLaneFlowRatio"] = float(ratio.quantize(Decimal("0.000001"), rounding=ROUND_HALF_UP))
    if row["throughput"] != expected:
        raise ValueError(f"throughput mismatch: {expected} vs {row['throughput']}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("trace", type=Path)
    parser.add_argument("--metrics", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    report = recompute(args.trace)
    if args.metrics:
        check_metrics(report, args.metrics)
    with args.out.open("x", encoding="utf8") as stream:
        json.dump(report, stream, ensure_ascii=False, allow_nan=False)
    print(json.dumps(report["throughput"], ensure_ascii=False))


if __name__ == "__main__":
    main()
