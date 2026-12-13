"""Resumable host samples. From Engine/research/python after :research:writeWorkerClasspath:

python -B -m rwre_client.batch plan /tmp/march.json --steps 240 --seeds 11 23
python -B -m rwre_client.batch run /tmp/march.json /tmp/results
Repeat run to resume. Use --retry KEY for a failed sample, or --only KEY with
a fresh destination for independent replay. Keep the plan and entire result tree.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import gzip
import hashlib
import itertools
import json
import os
from pathlib import Path
import tempfile

from .client import RwreResearchClient
from trace_facts import check_metrics, recompute


def _encode(obj):
    return json.dumps(obj, sort_keys=True, allow_nan=False, separators=(",", ":")).encode()


def _key(obj):
    return hashlib.sha256(_encode(obj)).hexdigest()


def _write(path, obj):
    """Publish once. Interrupted staging files never serve as completion markers."""
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as out:
        out.write(_encode(dict(obj, checksum=_key(obj))) + b"\n")
        out.flush()
        os.fsync(out.fileno())
    temp = Path(out.name)
    os.link(temp, path)
    temp.unlink()


def read_record(path):
    data = json.loads(path.read_bytes())
    if not isinstance(data, dict) or data.pop("checksum", None) != _key(data):
        raise ValueError(f"Invalid record: {path}")
    return data


@contextmanager
def _exclusive(root):
    root.mkdir(parents=True, exist_ok=True)
    with (root / "batch.lock").open("a+b") as stream:
        if os.name == "nt":
            import msvcrt
            stream.seek(0)
            msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield  # closing the handle also releases the lock on process exit


def _describe(requests):
    samples = []
    seen = set()
    with RwreResearchClient(samples=True) as host:
        for request in requests:
            req = dict(request)  # The caller may mutate and yield the same object again.
            if set(req) != {"scene", "configuration", "steps", "round", "seed"} or any(
                    type(req[k]) is not int for k in ("steps", "round", "seed")):
                raise ValueError("Invalid request")
            receipt = host.sample(**req)["input"]
            key = _key(receipt)
            if key in seen:
                raise ValueError(f"Duplicate sample: {key}")
            seen.add(key)
            samples.append(dict(key=key, request=req, input=receipt))
    if not samples:
        raise ValueError("Empty plan")
    return samples


def plan(path, requests):
    samples = _describe(requests)
    _write(path, dict(format="march/1", samples=samples))
    return [dict(key=s["key"], **s["request"]) for s in samples]


def _artifacts(directory):
    hashes = {}
    for name in ("ExperimentManifest.json", "match-0.jsonl.gz", "metrics.jsonl", "summary.csv"):
        with (directory / name).open("rb") as src:
            digest = hashlib.sha256()
            for block in iter(lambda: src.read(1024 * 1024), b""):
                digest.update(block)
            hashes[name] = digest.hexdigest()
    return hashes


def _execute(sample, directory):
    with RwreResearchClient(samples=True, sample_output=directory) as host:
        response = host.sample(**sample["request"])
    manifest = json.loads((directory / "ExperimentManifest.json").read_bytes())
    trace = directory / "match-0.jsonl.gz"
    with gzip.open(trace) as source:
        header = json.loads(source.readline())
    if (manifest["matchInputs"] != [sample["input"]] or response["input"] != sample["input"]
            or header["input"] != sample["input"]):
        raise ValueError("Executed inputs differ from plan")
    facts = recompute(trace)
    check_metrics(facts, directory / "metrics.jsonl")
    return dict(status="complete", final=facts["finalStateSha256"], files=_artifacts(directory),
                calls=response["calls"], submissions=len(facts["commands"]),
                published=sum(len(c["published"]) for c in facts["commands"]))


def _history(folder, key):
    attempts = []
    if not folder.exists():
        return attempts
    for index, path in enumerate(sorted(folder.iterdir()), 1):
        identity = dict(key=key, attempt=index)
        if path.name != f"{index:06d}" or not path.is_dir():
            raise ValueError(f"Unexpected attempt: {path}")
        if attempts and attempts[-1]["status"] == "complete":
            raise ValueError(f"Attempt after success: {path}")
        start = path / "start.json"
        marker = path / "end.json"
        if start.exists() and read_record(start) != identity:
            raise ValueError(f"Attempt conflict: {path}")
        if not marker.exists():
            attempts.append(dict(identity, status="interrupted"))
            continue
        entry = read_record(marker)
        if not start.exists() or any(entry[k] != v for k, v in identity.items()):
            raise ValueError(f"Mismatched marker: {path}")
        if entry["status"] == "complete":
            if entry["files"] != _artifacts(path / "result"):
                raise ValueError(f"Changed artifacts: {path}")
        elif entry["status"] != "failed":
            raise ValueError(f"Unknown status: {path}")
        attempts.append(entry)
    return attempts

def _attempt(folder, sample, number):
    path = folder / f"{number:06d}"
    path.mkdir(parents=True)
    identity = dict(key=sample["key"], attempt=number)
    _write(path / "start.json", identity)
    try:
        result = _execute(sample, path / "result")
    except Exception as exc:
        result = dict(status="failed", error=f"{type(exc).__name__}: {exc}")
    entry = dict(identity, **result)
    _write(path / "end.json", entry)
    return entry


def run(path, root, *, retry=frozenset(), only=None):
    """Check the entire ledger before starting any work. A success is terminal."""
    document = read_record(path)
    samples = document["samples"]
    if document["format"] != "march/1" or _describe(s["request"] for s in samples) != samples:
        raise ValueError("Plan conflicts with current build or resolved inputs")
    keys = [s["key"] for s in samples]
    if only is not None and only not in keys:
        raise ValueError("Unknown sample")
    with _exclusive(root):
        binding = root / "plan.json"
        if not binding.exists() and not (root / "samples").exists():
            _write(binding, document)
        if read_record(binding) != document:
            raise ValueError("Destination belongs to another plan")
        base = root / "samples"
        base.mkdir(exist_ok=True)
        folders = [base / f"{n:06d}" for n in range(len(samples))]
        if set(base.iterdir()).difference(folders):
            raise ValueError("Unexpected samples")
        histories = [_history(folder, key) for folder, key in zip(folders, keys)]
        failed = {k for k, h in zip(keys, histories) if h and h[-1]["status"] == "failed"}
        if not set(retry) <= failed or (only is not None and set(retry) - {only}):
            raise ValueError("Retry must name a selected failed sample")
        results = []
        for folder, sample, history in zip(folders, samples, histories):
            key = sample["key"]
            if only is not None and only != key:
                continue
            if not history or history[-1]["status"] == "interrupted" or key in retry:
                history.append(_attempt(folder, sample, len(history) + 1))
            last = history[-1]
            results.append(dict(key=key, status=last["status"], final=last.get("final"),
                                request=sample["request"], folder=folder.relative_to(root).as_posix(),
                                attempts=history))
        return results


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(required=True)
    create = commands.add_parser("plan")
    create.add_argument("path", type=Path)
    create.add_argument("--steps", type=int, required=True)
    create.add_argument("--seeds", type=int, nargs="+", required=True)
    create.add_argument("--scenes", nargs="+", default=["open", "coast", "gates"])
    create.add_argument("--configurations", nargs="+", default=["default", "delegate", "soft"])
    create.add_argument("--rounds", type=int, default=1)
    execute = commands.add_parser("run")
    execute.add_argument("path", type=Path)
    execute.add_argument("destination", type=Path)
    execute.add_argument("--only")
    execute.add_argument("--retry", action="append", default=[])
    args = parser.parse_args()
    if hasattr(args, "destination"):
        results = run(args.path, args.destination, only=args.only, retry=set(args.retry))
        print(json.dumps(results, indent=2))
        if any(r["status"] != "complete" for r in results):
            raise SystemExit(1)
    else:
        requests = (dict(scene=scene, configuration=config, steps=args.steps, seed=seed, round=n)
                    for config, scene, seed, n in itertools.product(
                        args.configurations, args.scenes, args.seeds, range(args.rounds)))
        print(json.dumps(plan(args.path, requests), indent=2))


if __name__ == "__main__":
    main()
