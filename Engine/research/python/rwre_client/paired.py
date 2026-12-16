"""Reduce a finished or paused host batch without launching the worker.

python -B -m rwre_client.paired /tmp/results default delegate > /tmp/paired.json
python -B -m rwre_client.paired --tournament reports/easy reports/hard
Keep the source plan and all attempt directories with the output. The sample
key identifies the exact input in plan.json. Only matched successes contribute
to distributions. A missing event at cutoff is censored, never step zero.
"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from copy import deepcopy
import gzip
import json
from pathlib import Path

from . import batch, ledgers
from trace_facts import check_metrics, recompute


CONFIGURATIONS = ("default", "delegate", "soft")
UNITS = "scene coordinates, sim-tick, degrees, IEEE hex strings, decimal int64"
METRICS = {
    "mobileUnits": "units", "arrivedUnits": "units", "arrivalEvents": "events",
    "targetTicks": "unit-steps", "stalledTicks": "unit-steps", "firstArrival": "step",
}
GATE_METRICS = {"forwardTrips": "trips", "reverseTrips": "trips", "firstExit": "step"}


def distribution(values):
    """Nearest rank, including the lower middle for even sized samples."""
    observed = sorted(x for x in values if x is not None)
    n = len(observed)
    result = dict(n=n, censored=len(values) - n)
    for p in (50, 95, 99):
        result[f"p{p}"] = observed[(n * p + 99) // 100 - 1] if n else None
    return result


def _group_identity(sample):
    """Remove only the selected axes after validating the closed march presets."""
    req = sample["request"]
    scene, label = req["scene"], req["configuration"]
    record = deepcopy(sample["input"])
    if sample["key"] != batch._key(record):
        raise ValueError("Sample key does not match input")
    if (label not in CONFIGURATIONS or scene not in ("open", "coast", "gates")
            or any(type(req[k]) is not int for k in ("seed", "round", "steps"))
            or req["round"] < 0 or req["steps"] <= 0):
        raise ValueError("Invalid sample request")
    effective = record["effective"]
    requested = record["requested"]
    delegate = label == "delegate"
    if (record.pop("configLabel") != label or record.pop("run") != f"march/{scene}/{req['round']}"
            or record["match"] != 0 or requested["selection"] != [scene]
            or effective.pop("seed") != req["seed"] or effective["steps"] != req["steps"]
            or effective["scene"]["combat"].pop("worldSeed") != req["seed"]
            or bool(effective["gates"]) != (scene == "gates")
            or effective.pop("policy") != ("custom:delegate" if delegate else "builtin")
            or requested.pop("policy") != ("delegate" if delegate else "builtin")
            or requested["config"] != effective["config"]
            or effective["config"]["enableOrca"] is not (label != "soft")):
        raise ValueError("Sample does not match the declared request")
    if (record["advanceDelta"] != "1 sim-tick"
            or effective["scene"]["time"]["deltaUnit"] != "sim-tick"
            or effective["scene"]["coordinates"]["unit"] != "world-unit"):
        raise ValueError("Unexpected scene units")
    # Scene hashes include the random seed. Compare those hashes within a pair
    # and the complete seed-independent scene across the group.
    record.pop("sceneSha256")
    if delegate:
        record["missing"].remove("callback implementation and private state")
    for spec in (requested, effective):
        del spec["config"]["enableOrca"]
    return batch._key(record)


def _values(report):
    throughput = report["throughput"]
    first = min((e["step"] for e in report["outcomes"]
                 if e["kind"] == "movement-arrived" and e["unit"] is not None), default=None)
    result = dict(mobileUnits=throughput["totalMobileUnits"], arrivedUnits=throughput["arrivedByEvent"],
                  arrivalEvents=throughput["arrivalEvents"], targetTicks=throughput["targetTicks"],
                  stalledTicks=throughput["stalledTicks"], firstArrival=first)
    if throughput["passages"]:
        sides = throughput["passages"]
        times = [int(s["firstStep"]) for s in sides if s["firstStep"] is not None]
        result.update(forwardTrips=sum(s["trips"] for s in sides if s["forward"]),
                      reverseTrips=sum(s["trips"] for s in sides if not s["forward"]),
                      firstExit=min(times, default=None))
    return result


def _status(entry):
    if entry["status"] == "failed" and entry["error"].startswith(("TimeoutError:", "TimeoutExpired:")):
        return "timeout"
    return entry["status"]


def _read_sample(folder, sample):
    history = batch._history(folder, sample["key"])
    statuses = [_status(item) for item in history]
    receipt = sample["input"]
    result = dict(key=sample["key"], request=sample["request"], run=receipt["run"],
                  match=receipt["match"], sceneHash=receipt["sceneSha256"],
                  status=statuses[-1] if statuses else "not-run", history=statuses)
    if result["status"] != "complete":
        return result

    last = history[-1]
    directory = folder / f"{len(history):06d}" / "result"
    trace = directory / "match-0.jsonl.gz"
    with gzip.open(trace) as stream:
        header = json.loads(stream.readline())
    if header["units"] != UNITS:
        raise ValueError(f"Unexpected trace units in {trace}")
    manifest = json.loads((directory / "ExperimentManifest.json").read_bytes())
    if header["input"] != receipt or manifest["matchInputs"] != [receipt]:
        raise ValueError(f"Wrong input in {directory}")
    result["identity"] = ledgers.manifest_identity(manifest, receipt)
    report = recompute(trace)
    check_metrics(report, directory / "metrics.jsonl")
    if report["finalStateSha256"] != last["final"]:
        raise ValueError(f"Wrong final state in {directory}")
    result.update(attempt=len(history), source=report["source"], final=last["final"],
                  environment=header["environment"], values=_values(report))
    return result


def _summary(scene, rows):
    pairs = [row for row in rows if row["paired"]]
    units = METRICS | GATE_METRICS if scene == "gates" else METRICS
    metrics = {}
    for key, unit in units.items():
        left = [p["left"]["values"][key] for p in pairs]
        right = [p["right"]["values"][key] for p in pairs]
        delta = [p["delta"][key] for p in pairs]
        metrics[key] = dict(unit=unit, left=distribution(left), right=distribution(right),
                            delta=distribution(delta))
    counts = {}
    for side in ("left", "right"):
        counts[side] = dict(statuses=Counter(row[side]["status"] for row in rows),
                            attempts=Counter(s for row in rows for s in row[side]["history"]))
    return dict(scene=scene, slots=len(rows), paired=len(pairs), missing=len(rows) - len(pairs),
                counts=counts, metrics=metrics)


def compare(root: Path, left: str, right: str):
    if left == right or {left, right} - set(CONFIGURATIONS):
        raise ValueError("Select two different march configurations")
    if not (root / "plan.json").is_file():
        raise ValueError("Missing bound plan")
    with batch._exclusive(root):
        plan = batch.read_record(root / "plan.json")
        rows = _rows(root / "samples", plan, left, right)
    groups = defaultdict(list)
    for row in rows:
        groups[row["scene"]].append(row)
    factors = []
    if "delegate" in (left, right):
        factors.append("policy")
    if "soft" in (left, right):
        factors.append("enableOrca")
    return dict(format="paired/1", plan=batch._key(plan), left=left, right=right,
                unit="one match per scene, seed, round and side", delta="right minus left",
                factors=factors, quantiles="nearest rank, integer, no rounding",
                cutoff="null for no event, delta censored if either side censored",
                rows=rows, groups=[_summary(scene, items) for scene, items in groups.items()])


def _rows(base, plan, left, right):
    if plan["format"] != "march/1" or not plan["samples"]:
        raise ValueError("Expected a march/1 plan")
    folders = [base / f"{i:06d}" for i in range(len(plan["samples"]))]
    if set(base.iterdir()).difference(folders):
        raise ValueError("Unexpected sample folder")
    slots = defaultdict(dict)
    common, environments = {}, {}
    build = None
    for folder, sample in zip(folders, plan["samples"]):
        identity = _group_identity(sample)
        req = sample["request"]
        scene, config = req["scene"], req["configuration"]
        slot = slots[scene, req["seed"], req["round"]]
        if config in slot:
            raise ValueError("Duplicate sample in pair")
        if common.setdefault(scene, identity) != identity:
            raise ValueError(f"Undeclared input difference in {scene}")
        item = _read_sample(folder, sample)
        if item["status"] == "complete":
            build = ledgers.same_build(build, item.pop("identity"))
            env = item["environment"]
            if environments.setdefault(scene, env) != env:
                raise ValueError(f"Different runtime environments in {scene}")
        slot[config] = item

    rows = []
    for (scene, seed, number), slot in sorted(slots.items()):
        if len({s["sceneHash"] for s in slot.values()}) != 1:
            raise ValueError("Different scenes within pair")
        if left not in slot and right not in slot:
            continue
        a, b = (slot.get(side, dict(status="not-planned", history=[])) for side in (left, right))
        paired = a["status"] == b["status"] == "complete"
        delta = None
        if paired:
            delta = {}
            for metric, x in a["values"].items():
                y = b["values"][metric]
                delta[metric] = None if x is None or y is None else y - x
        rows.append(dict(scene=scene, seed=seed, round=number, left=a, right=b,
                         paired=paired, delta=delta))
    if not rows:
        raise ValueError("Neither configuration is present")
    return rows


def _seat_matrix(rows):
    """Pool numerators within each map and matchup. Retain both raw sides even for incomplete pairs."""
    setups, totals = {}, {}
    for row in rows:
        a, b = row["configPair"]
        for result in (row["forward"], row["reverse"]):
            if result is None:
                continue
            seats = result.get("seats", [None, None])
            if not isinstance(seats, list) or len(seats) != 2:
                raise ValueError("Invalid seat count")
            for i, agent in enumerate((a, b)):
                stats = seats[i]
                setup = ledgers.seat_metrics(stats, result["steps"]) if "seats" in result else None
                if setups.setdefault(agent, setup) != setup:
                    raise ValueError(f"Inconsistent setup for {agent}")
                if setup is None or row["status"] != "complete":
                    continue
                key = (row["mapId"], a, b, agent)
                if key not in totals:
                    totals[key] = dict(mapId=key[0], configPair=[a, b], agent=agent, setup=setup,
                                       wins=0, losses=0, draws=0, games=0, steps=0, income=0, killed=0,
                                       lost=0, engaged=0, fielded=0, reorders=0, times=[])
                counts = totals[key]
                counts[dict(win="wins", loss="losses", draw="draws")[result["outcomes"][i]]] += 1
                counts["games"] += 1
                counts["steps"] += result["steps"]
                for name in ("income", "killed", "lost", "engaged", "fielded", "reorders"):
                    counts[name] += stats[name]
                counts["times"].extend(stats["decisionNs"].values())
    for counts in totals.values():
        times = sorted(counts.pop("times"))
        steps, fielded = counts["steps"], counts["fielded"]
        counts.update(engagementRate=counts["engaged"] / fielded if fielded else None,
                      reordersPerStep=counts["reorders"] / steps if steps else None,
                      decisionNsPerStep=sum(times) / steps if steps else None, decisions=len(times),
                      decisionP95Ns=times[(95 * len(times) - 1) // 100] if times else None)
    return list(totals.values())


def _tournament_summary(build, pairs):
    rows = []
    games = paired = 0
    for scenario, seed, a, b, forward, reverse, first, second in pairs:
        games += int(forward is not None) + int(reverse is not None)
        complete = forward is not None and reverse is not None
        paired += int(complete)
        rows.append(dict(mapId=scenario, seed=seed, configPair=[a, b], forward=forward, reverse=reverse,
                         attempts=dict(forward=first[0], reverse=second[0]),
                         failedAttempts=dict(forward=first[1], reverse=second[1]),
                         status="complete" if complete else "incomplete_pair"))
    return dict(format="tournament-pairs/1", engineVersion=build[0], gitSha=build[1],
                units=dict(steps="simulation steps", values="surviving value"),
                order="outcomes, values and seats follow configPair; players follow physical seats",
                matrix=_seat_matrix(rows),
                games=games, paired=paired, missing=len(rows) - paired, rows=rows)


def tournament_pairs(roots):
    """Read native reports directly. Forward assigns the first sorted policy to seat one."""
    build, slots, attempts = ledgers.read_slots(roots)
    return _tournament_summary(build, (
        (*key[:4], slots[key], slots[(*key[:4], 1)], attempts[key], attempts[(*key[:4], 1)])
        for key in sorted(slots) if key[-1] == 0
    ))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--tournament", action="store_true", help="Read TournamentRunner report directories")
    parser.add_argument("inputs", nargs="+", metavar="INPUT")
    args = parser.parse_args()
    if args.tournament:
        result = tournament_pairs([Path(p) for p in args.inputs])
    elif len(args.inputs) == 3:
        result = compare(Path(args.inputs[0]), *args.inputs[1:])
    else:
        parser.error("Expected ROOT LEFT RIGHT or --tournament REPORT [REPORT ...]")
    print(json.dumps(result, sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
