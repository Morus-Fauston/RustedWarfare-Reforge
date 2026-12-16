"""Validate manifest identities and read TournamentRunner.writeAll ledgers. Slot identity excludes attempts and wall time."""
import csv
import itertools
import json
import math
import re
import threading


_csv_lock = threading.Lock()


def manifest_identity(manifest, receipt=None):
    """Only the executed manifest identifies the build. Release describes context lifetime."""
    if not isinstance(manifest, dict):
        raise ValueError("Invalid experiment manifest")
    version, sha = manifest.get("engineVersion"), manifest.get("gitSha")
    if not isinstance(version, str) or not re.fullmatch(r"v?(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}(?:-[0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?", version):
        raise ValueError("Missing or invalid engineVersion in ExperimentManifest.json")
    if not isinstance(sha, str) or not re.fullmatch(r"[0-9a-fA-F]{40}", sha):
        raise ValueError("Expected full 40-digit gitSha in ExperimentManifest.json")
    sha = sha.lower()
    if receipt is not None and sha != str(receipt["effective"].get("gitSha")).lower():
        raise ValueError("Manifest gitSha differs from executed input")
    return version, sha


def same_build(previous, current):
    if previous is not None and previous != current:
        raise ValueError("Mixed engineVersion or gitSha across samples")
    return current


def _read(path, required):
    with path.open(encoding="utf8", newline="") as stream:
        reader = csv.DictReader(stream, strict=True)
        fields = reader.fieldnames or []
        if len(set(fields)) != len(fields) or not set(required).issubset(fields):
            raise ValueError(f"Invalid columns in {path}")
        # Per-step timings for continuous controllers may exceed the default 128 KiB.
        # Restore the process-wide setting before handing a row back to the caller.
        size = path.stat().st_size
        while True:
            with _csv_lock:
                previous = csv.field_size_limit()
                try:
                    csv.field_size_limit(max(size, previous))
                    row = next(reader, None)
                finally:
                    csv.field_size_limit(previous)
            if row is None:
                return
            if None in row or None in row.values():
                raise ValueError(f"Truncated or extra fields in {path}")
            yield row


def seat_metrics(stats, steps):
    if not isinstance(stats, dict):
        raise ValueError("Invalid tournament seat")
    setup = stats.get("setup")
    if (not isinstance(setup, dict) or type(setup.get("cohorts")) is not bool
            or any(not isinstance(setup.get(k), str) or not setup[k].strip()
                   for k in ("controller", "personality", "difficulty"))):
        raise ValueError("Invalid seat configuration")
    credit = stats.get("income")
    if (type(credit) not in (float, int) or not math.isfinite(credit) or credit < 0
            or any(type(stats.get(k)) is not int or stats[k] < 0
                   for k in ("killed", "lost", "fielded", "engaged", "reorders"))
            or stats["engaged"] > stats["fielded"]):
        raise ValueError("Invalid tournament counters")
    times = stats.get("decisionNs")
    if (not isinstance(times, dict) or any(not re.fullmatch("0|[1-9][0-9]*", k) or int(k) >= steps
                                           or type(v) is not int or v < 0 for k, v in times.items())):
        raise ValueError("Invalid decision times")
    return setup


def _unique(items):
    data = dict(items)
    if len(data) != len(items):
        raise ValueError("Duplicate result key")
    return data


def _facts(result):
    if "seats" not in result:
        return result
    return dict(result, seats=[dict(s, decisionNs=sorted(s["decisionNs"])) for s in result["seats"]])


def _result(row, agents, limit):
    status = row.get("status", "complete")
    if status in ("failed", "timeout", "interrupted"):
        return None
    if status != "complete":
        raise ValueError("Unknown tournament status")
    winner = row["winner_agent"]
    steps = int(row["steps_played"])
    values = [float(row["seat1_value"]), float(row["seat2_value"])]
    if (winner not in (*agents, "DRAW") or not all(map(math.isfinite, values))
            or not 0 <= steps <= limit or not row["termination"]
            or not re.fullmatch("[0-9a-fA-F]{64}", row["final_sha256"])):
        raise ValueError("Invalid tournament result")
    outcomes = ["draw" if winner == "DRAW" else "win" if winner == agent else "loss" for agent in agents]
    if agents[0] > agents[1]:
        outcomes.reverse()
        values.reverse()
    result = dict(outcomes=outcomes, values=values, steps=steps, termination=row["termination"],
                  final=row["final_sha256"].lower(), players=[row["seat1_player"], row["seat2_player"]])
    columns = ("seat1_stats", "seat2_stats")
    if any(k in row for k in columns):
        if row["termination"] == "step-limit-value" or (
                row["termination"] == "step-limit-draw" and (winner != "DRAW" or steps != limit)):
            raise ValueError("Invalid measured cutoff")
        if not all(k in row for k in columns):
            raise ValueError("Missing seat metrics")
        result["seats"] = [json.loads(row[k], object_pairs_hook=_unique) for k in columns]
        for stats in result["seats"]:
            seat_metrics(stats, steps)
        if agents[0] > agents[1]:
            result["seats"].reverse()
    return result


def _check_scene(scenes, scenario, seed, digest):
    digest = digest.lower() if isinstance(digest, str) else digest
    if (not isinstance(digest, str) or not re.fullmatch("[0-9a-fA-F]{64}", digest)
            or scenes.setdefault((scenario, seed), digest) != digest):
        raise ValueError(f"Incompatible scenario digest for {scenario} seed {seed}")


def read_slots(roots):
    """Recover both sides from the declared schedule, even if both are missing."""
    build = None
    attempts = {}
    slots, maps, seats, scenes = {}, {}, {}, {}
    for root in roots:
        doc = json.loads((root / "ExperimentManifest.json").read_bytes())
        build = same_build(build, manifest_identity(doc))
        if not all(k in doc for k in ("scenarioId", "seeds", "stepsPerSeed", "policyName", "scenarioSha256",
                                      "contentSha256", "config")) or not isinstance(doc["config"], dict):
            raise ValueError("Missing or invalid tournament metadata")
        if not isinstance(doc["contentSha256"], str) or not re.fullmatch("[a-fA-F0-9]{64}", doc["contentSha256"]):
            raise ValueError("Invalid content digest")
        scenario, seeds, limit = doc["scenarioId"], doc["seeds"], doc["stepsPerSeed"]
        order = doc["policyName"]
        ids = [r["agent_id"] for r in _read(root / "standings.csv", ["agent_id"])]
        if (not isinstance(scenario, str) or not scenario or type(limit) is not int or limit <= 0
                or not isinstance(seeds, list) or not seeds or any(type(s) is not int for s in seeds)
                or len(seeds) != len(set(seeds)) or not isinstance(order, str)
                or len(ids) < 2 or len(ids) != len(set(ids)) or any(not a or a == "DRAW" or "," in a for a in ids)
                or not order.startswith("RoundRobin(") or not order.endswith(")")):
            raise ValueError("Invalid round-robin schedule")
        agents = order[len("RoundRobin("):-1].split(",")
        if sorted(agents) != sorted(ids):
            raise ValueError("Standings differ from declared policies")
        # The manifest hashes its first seed only. A retry can start at a different seed.
        _check_scene(scenes, scenario, seeds[0], doc["scenarioSha256"])
        fingerprint = (doc["contentSha256"].lower(), doc["config"], limit)
        if maps.setdefault(scenario, fingerprint) != fingerprint:
            raise ValueError("Incompatible scenario or configuration")
        schedule = []
        for seed in seeds:
            for a, b in itertools.combinations(agents, 2):
                for first, second in ((a, b), (b, a)):
                    schedule.append((seed, first, second))
                    key = scenario, seed, min(a, b), max(a, b), int(first > second)
                    slots.setdefault(key, None)
                    attempts.setdefault(key, [0, 0])
        required = ("match_index seed seat1_player seat2_player seat1_agent seat2_agent winner_agent "
                    "termination steps_played seat1_value seat2_value final_sha256 scenario_sha256").split()
        for row in _read(root / "matches.csv", required):
            seed, i = int(row["seed"]), int(row["match_index"])
            a, b = row["seat1_agent"], row["seat2_agent"]
            players = row["seat1_player"], row["seat2_player"]
            if (not 0 <= i < len(schedule) or schedule[i] != (seed, a, b) or not all(players)
                    or players[0] == players[1] or seats.setdefault(scenario, players) != players):
                raise ValueError("Seat assignment differs from schedule")
            result = _result(row, (a, b), limit)
            if result is not None or row["scenario_sha256"]:
                _check_scene(scenes, scenario, seed, row["scenario_sha256"])
            key = scenario, seed, min(a, b), max(a, b), int(a > b)
            attempts[key][0] += 1
            attempts[key][1] += int(result is None)
            if result is not None:
                if slots[key] is not None and _facts(slots[key]) != _facts(result):
                    raise ValueError(f"Conflicting successful retries for {key}")
                if slots[key] is None:
                    slots[key] = result
    if not slots:
        raise ValueError("No tournament inputs")
    return build, slots, attempts
