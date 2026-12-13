"""Resumable host samples with managed machine-wide locks and task lifecycle.

From Engine/research/python after :research:writeWorkerClasspath:

python -B -m rwre_client.batch plan /tmp/march.json --steps 240 --seeds 11 23
python -B -m rwre_client.batch run /tmp/march.json /tmp/results
python -B -m rwre_client.batch status /tmp/results
python -B -m rwre_client.batch cancel /tmp/results
python -B -m rwre_client.batch resources

Repeat run to resume. Use --retry KEY for a failed sample, --only KEY with a
fresh destination for independent replay, or --formal for an exclusive window.
"""
from __future__ import annotations

import argparse
from collections import Counter
from contextlib import contextmanager
import gzip
import hashlib
import itertools
import json
import math
import os
from pathlib import Path
import tempfile
import time
import uuid

from .client import RwreResearchClient
from . import locks
from trace_facts import check_metrics, recompute

TASKS_DIR_NAME = ".rwre_tasks"
DEFAULT_LOCK_WAIT_SECONDS = 1800.0


class OutputDirectoryLockedError(ValueError):
    """Raised immediately when another active process already owns the target output directory."""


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
    try:
        os.link(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def _atomic_write_json(path: Path, obj):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".tmp-", suffix=".json", delete=False) as out:
        content = json.dumps(obj, sort_keys=True, allow_nan=False, indent=2).encode("utf-8") + b"\n"
        out.write(content)
        out.flush()
        os.fsync(out.fileno())
    temp = Path(out.name)
    try:
        for _ in range(25):
            try:
                os.replace(temp, path)
                return content
            except PermissionError:
                time.sleep(0.02)
        os.replace(temp, path)
        return content
    finally:
        temp.unlink(missing_ok=True)


def read_record(path):
    data = json.loads(path.read_bytes())
    if not isinstance(data, dict) or data.pop("checksum", None) != _key(data):
        raise ValueError(f"Invalid record: {path}")
    return data


def _validate_task_id(task_id: str) -> str:
    if not isinstance(task_id, str) or not task_id.strip():
        raise ValueError("task_id must be a non-empty string")
    if task_id.casefold() == "latest":
        raise ValueError("task_id is reserved for the latest task pointer")
    if any(ch in task_id for ch in ("/", "\\", "..")) or Path(task_id).name != task_id:
        raise ValueError(f"Invalid task_id: {task_id!r}")
    return task_id


@contextmanager
def _exclusive(root: Path):
    root = Path(root).resolve()
    try:
        root.mkdir(parents=True)
        created = True
    except FileExistsError:
        created = False
    lock_path = root / "batch.lock"
    with lock_path.open("a+b") as stream:
        try:
            if os.name == "nt":
                import msvcrt

                stream.seek(0)
                msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl

                fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            raise OutputDirectoryLockedError(
                "Output directory is already locked by another active batch"
            ) from exc
        # A POSIX waiter can still hold an open descriptor for a retired lock.
        if not os.path.samefile(stream.fileno(), lock_path):
            raise OutputDirectoryLockedError("Output directory lock changed")
        state = {"created": created and set(root.iterdir()) == {lock_path}, "discard": False}
        try:
            yield state
        finally:
            if state["discard"] and created:
                try:
                    # Retire only our empty lock. On Windows an open successor
                    # handle prevents deletion; POSIX retires before unlock.
                    original = os.fstat(stream.fileno())
                    if os.name == "nt":
                        stream.close()
                    if (original.st_size == 0 and os.path.samestat(original, lock_path.stat())
                            and set(root.iterdir()) == {lock_path}):
                        lock_path.unlink()
                        root.rmdir()
                except OSError:
                    pass  # Never remove a populated or contested directory.


def _describe(requests):
    samples = []
    seen = set()
    with RwreResearchClient(samples=True) as host:
        for request in requests:
            req = dict(request)  # The caller may mutate and yield the same object again.
            if set(req) != {"scene", "configuration", "steps", "round", "seed"} or any(
                type(req[k]) is not int for k in ("steps", "round", "seed")
            ):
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


def plan(
    path,
    requests,
    *,
    formal: bool = False,
    wait_seconds: float = DEFAULT_LOCK_WAIT_SECONDS,
    lock_dir=None,
    expected_domain_id=None,
):
    wait_val = float(wait_seconds)
    if not math.isfinite(wait_val) or wait_val < 0:
        raise ValueError("wait_seconds must be finite and non-negative")
    # Materialize generator outside lock only if cheap? No: validate lazily inside lock to keep
    # identical error ordering while protecting JVM startup & auto-build under host heavy lock.
    with locks.managed_heavy_resources(
        formal=formal,
        wait_seconds=0.0 if formal else wait_val,
        lock_dir=lock_dir,
        expected_domain_id=expected_domain_id,
    ):
        samples = _describe(requests)
    _write(Path(path), dict(format="march/1", samples=samples))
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
    if (
        manifest["matchInputs"] != [sample["input"]]
        or response["input"] != sample["input"]
        or header["input"] != sample["input"]
    ):
        raise ValueError("Executed inputs differ from plan")
    facts = recompute(trace)
    check_metrics(facts, directory / "metrics.jsonl")
    return dict(
        status="complete",
        final=facts["finalStateSha256"],
        files=_artifacts(directory),
        calls=response["calls"],
        submissions=len(facts["commands"]),
        published=sum(len(c["published"]) for c in facts["commands"]),
    )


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


def _classify_attempt_status_light(entry):
    raw = entry.get("status")
    if raw == "failed":
        if entry.get("timedOut") is True or entry.get("reason") == "timeout":
            return "timeout"
        err = entry.get("error")
        if isinstance(err, str) and err.startswith(("TimeoutError:", "TimeoutExpired:")):
            return "timeout"
    return str(raw)


def _task_paths(root: Path, task_id: str):
    tasks_dir = root / TASKS_DIR_NAME
    return tasks_dir, tasks_dir / f"{task_id}.json", tasks_dir / f"{task_id}.cancel", tasks_dir / "latest.json"


def run_task(
    path,
    root,
    *,
    retry=frozenset(),
    only=None,
    formal: bool = False,
    wait_seconds: float = DEFAULT_LOCK_WAIT_SECONDS,
    task_id=None,
    lock_dir=None,
    expected_domain_id=None,
):
    """Execute or resume a bound batch under output + host locks with full task lifecycle receipts."""
    plan_path = Path(path)
    dest = Path(root).resolve()
    wait_val = float(wait_seconds)
    if not math.isfinite(wait_val) or wait_val < 0:
        raise ValueError("wait_seconds must be finite and non-negative")
    effective_wait = 0.0 if formal else wait_val

    # Step 1: Pure offline plan validation before creating destination or acquiring locks.
    document = read_record(plan_path)
    if document.get("format") != "march/1" or not isinstance(document.get("samples"), list) or not document["samples"]:
        raise ValueError("Plan conflicts with current build or resolved inputs")
    samples = document["samples"]
    keys = [s["key"] for s in samples]
    if only is not None and only not in keys:
        raise ValueError("Unknown sample")
    plan_key = _key(document)

    tid = _validate_task_id(task_id) if task_id is not None else uuid.uuid4().hex
    lock_timeout_cls, lock_cancelled_cls = locks.get_lock_exceptions()

    cleanup_created_dest = False
    task_record = {
        "schemaVersion": 1,
        "taskId": tid,
        "planKey": plan_key,
        "mode": "formal" if formal else "functional",
        "waitSeconds": effective_wait,
        "only": only,
        "retry": sorted(set(retry)),
        "status": "queued",
        "reason": None,
        "requestedUnix": time.time(),
        "requestedMonotonic": time.monotonic(),
        "lockAcquiredUnix": None,
        "lockAcquiredMonotonic": None,
        "executionStartedUnix": None,
        "executionStartedMonotonic": None,
        "executionEndedUnix": None,
        "executionEndedMonotonic": None,
        "releasedUnix": None,
        "releasedMonotonic": None,
        "finishedUnix": None,
        "finishedMonotonic": None,
        "selectedCount": 1 if only is not None else len(samples),
        "executedAttempts": 0,
        "skippedCompleteCount": 0,
        "completedCount": 0,
        "failedCount": 0,
        "interruptedCount": 0,
        "notRunCount": 0,
    }

    # Step 2: Lock the output before waiting for the host or starting a JVM.
    with _exclusive(dest) as directory:
        try:
            binding = dest / "plan.json"
            if binding.exists() and read_record(binding) != document:
                raise ValueError("Destination belongs to another plan")
            if not binding.exists() and (dest / "samples").exists():
                raise ValueError("Destination belongs to another plan")

            tasks_dir, task_file, cancel_file, latest_file = _task_paths(dest, tid)
            if task_file.exists():
                raise ValueError(f"Task id already exists: {tid}")

            published = {}

            def save_task():
                published[task_file] = _atomic_write_json(task_file, task_record)
                published[latest_file] = _atomic_write_json(
                    latest_file, {"taskId": tid, "status": task_record["status"]}
                )

            def is_cancel_requested():
                return cancel_file.is_file()

            task_record["status"] = "waiting_resource"
            save_task()

            results = []
            lock_acquired = False
            try:
                # Step 3: Acquire host heavy / formal lock before _describe / auto-build / execution.
                with locks.managed_heavy_resources(
                    formal=formal,
                    wait_seconds=effective_wait,
                    cancel_check=is_cancel_requested,
                    lock_dir=lock_dir,
                    expected_domain_id=expected_domain_id,
                ):
                    lock_acquired = True
                    task_record["lockAcquiredUnix"] = time.time()
                    task_record["lockAcquiredMonotonic"] = time.monotonic()
                    task_record["status"] = "running"
                    save_task()

                    if _describe(s["request"] for s in samples) != samples:
                        if directory["created"] and not binding.exists():
                            cleanup_created_dest = True
                        raise ValueError("Plan conflicts with current build or resolved inputs")

                    if not binding.exists() and not (dest / "samples").exists():
                        _write(binding, document)
                    if read_record(binding) != document:
                        raise ValueError("Destination belongs to another plan")

                    base = dest / "samples"
                    base.mkdir(exist_ok=True)
                    folders = [base / f"{n:06d}" for n in range(len(samples))]
                    if set(base.iterdir()).difference(folders):
                        raise ValueError("Unexpected samples")

                    histories = [_history(folder, key) for folder, key in zip(folders, keys)]
                    failed = {k for k, h in zip(keys, histories) if h and h[-1]["status"] == "failed"}
                    if not set(retry) <= failed or (only is not None and set(retry) - {only}):
                        raise ValueError("Retry must name a selected failed sample")

                    task_record["executionStartedUnix"] = time.time()
                    task_record["executionStartedMonotonic"] = time.monotonic()
                    save_task()

                    cancelled_at_boundary = False
                    for folder, sample, history in zip(folders, samples, histories):
                        key = sample["key"]
                        if only is not None and only != key:
                            continue
                        already_complete = bool(history and history[-1]["status"] == "complete")
                        if already_complete:
                            task_record["skippedCompleteCount"] += 1
                            last = history[-1]
                            results.append(
                                dict(
                                    key=key,
                                    status=last["status"],
                                    final=last.get("final"),
                                    request=sample["request"],
                                    folder=folder.relative_to(dest).as_posix(),
                                    attempts=history,
                                )
                            )
                            continue

                        if is_cancel_requested():
                            cancelled_at_boundary = True
                            task_record["status"] = "cancel_requested"
                            task_record["reason"] = "cancelled_at_sample_boundary"
                            save_task()
                            break

                        needs_run = (not history) or (history[-1]["status"] == "interrupted") or (key in retry)
                        if needs_run:
                            history.append(_attempt(folder, sample, len(history) + 1))
                            task_record["executedAttempts"] += 1

                        last = history[-1]
                        results.append(
                            dict(
                                key=key,
                                status=last["status"],
                                final=last.get("final"),
                                request=sample["request"],
                                folder=folder.relative_to(dest).as_posix(),
                                attempts=history,
                            )
                        )
                        if is_cancel_requested():
                            # Stop at sample boundary before claiming the next sample.
                            cancelled_at_boundary = True
                            task_record["status"] = "cancel_requested"
                            task_record["reason"] = "cancelled_at_sample_boundary"
                            save_task()
                            break

                    # Recompute counts purely from selected sample ledger histories (never a second ledger).
                    selected_statuses = []
                    for sample, history in zip(samples, histories):
                        if only is not None and only != sample["key"]:
                            continue
                        selected_statuses.append(history[-1]["status"] if history else "not-run")
                    counts = Counter(selected_statuses)
                    task_record["completedCount"] = counts.get("complete", 0)
                    task_record["failedCount"] = counts.get("failed", 0)
                    task_record["interruptedCount"] = counts.get("interrupted", 0)
                    task_record["notRunCount"] = counts.get("not-run", 0)

                    if cancelled_at_boundary:
                        task_record["status"] = "cancelled"
                        task_record["reason"] = "cancelled_at_sample_boundary"
                    elif all(st == "complete" for st in selected_statuses):
                        task_record["status"] = "completed"
                        task_record["reason"] = None
                    else:
                        task_record["status"] = "failed"
                        task_record["reason"] = "sample_failed"
                    task_record["executionEndedUnix"] = time.time()
                    task_record["executionEndedMonotonic"] = time.monotonic()
            except lock_cancelled_cls:
                task_record["status"] = "cancelled"
                task_record["reason"] = "cancelled_while_waiting"
            except lock_timeout_cls as exc:
                task_record["status"] = "failed"
                task_record["reason"] = f"lock_timeout: {exc}"
                raise
            except BaseException as exc:
                task_record["status"] = "failed"
                task_record["reason"] = f"{type(exc).__name__}: {exc}"
                raise
            finally:
                if lock_acquired:
                    task_record["releasedUnix"] = time.time()
                    task_record["releasedMonotonic"] = time.monotonic()
                task_record["finishedUnix"] = time.time()
                task_record["finishedMonotonic"] = time.monotonic()
                if not cleanup_created_dest:
                    save_task()
            return {"task": task_record, "results": results}
        finally:
            if cleanup_created_dest:
                # Check the exact records we published while still holding batch.lock.
                try:
                    for item, content in published.items():
                        if item.read_bytes() == content:
                            item.unlink()
                    tasks_dir.rmdir()
                    directory["discard"] = True
                except OSError:
                    pass  # Preserve concurrent cancellation and any unrelated files.


def run(
    path,
    root,
    *,
    retry=frozenset(),
    only=None,
    formal: bool = False,
    wait_seconds: float = DEFAULT_LOCK_WAIT_SECONDS,
    task_id=None,
    lock_dir=None,
    expected_domain_id=None,
):
    """Check the entire ledger before starting any work. A success is terminal."""
    outcome = run_task(
        path,
        root,
        retry=retry,
        only=only,
        formal=formal,
        wait_seconds=wait_seconds,
        task_id=task_id,
        lock_dir=lock_dir,
        expected_domain_id=expected_domain_id,
    )
    return outcome["results"]


def request_cancel(root, *, task_id=None):
    """Cooperatively request cancellation for a task in `root` without touching other directories."""
    dest = Path(root).resolve()
    tasks_dir = dest / TASKS_DIR_NAME
    if not tasks_dir.is_dir():
        raise ValueError("No managed task records found in destination")
    if task_id is None:
        latest_file = tasks_dir / "latest.json"
        if not latest_file.is_file():
            raise ValueError("No latest task pointer found in destination")
        latest = json.loads(latest_file.read_text(encoding="utf-8"))
        tid = _validate_task_id(latest.get("taskId", ""))
    else:
        tid = _validate_task_id(task_id)

    task_file = tasks_dir / f"{tid}.json"
    if not task_file.is_file():
        raise ValueError(f"Unknown task_id: {tid}")
    current = json.loads(task_file.read_text(encoding="utf-8"))
    if current.get("status") in ("completed", "failed", "cancelled"):
        return {
            "taskId": tid,
            "cancelRequested": False,
            "alreadyTerminal": True,
            "status": current.get("status"),
        }

    cancel_file = tasks_dir / f"{tid}.cancel"
    _atomic_write_json(cancel_file, {"taskId": tid, "requestedUnix": time.time()})
    return {
        "taskId": tid,
        "cancelRequested": True,
        "alreadyTerminal": False,
        "status": current.get("status"),
    }


def read_status(root, *, task_id=None):
    """100% read-only task & sample ledger status query (zero locks, zero JVM, zero file writes)."""
    from . import index as index_mod

    dest = Path(root).resolve()
    if not dest.is_dir():
        raise FileNotFoundError("Batch destination directory does not exist")

    live_writer = index_mod._probe_batch_lock_active(dest)

    # Read task metadata if present (strictly read-only).
    tasks_dir = dest / TASKS_DIR_NAME
    task_info = None
    cancel_requested = False
    if tasks_dir.is_dir():
        tid = None
        if task_id is not None:
            tid = _validate_task_id(task_id)
        else:
            latest_file = tasks_dir / "latest.json"
            if latest_file.is_file():
                try:
                    latest_doc = json.loads(latest_file.read_text(encoding="utf-8"))
                    if isinstance(latest_doc, dict) and isinstance(latest_doc.get("taskId"), str):
                        tid = _validate_task_id(latest_doc["taskId"])
                except (OSError, ValueError):
                    tid = None
        if tid is not None:
            task_file = tasks_dir / f"{tid}.json"
            if not task_file.is_file():
                raise ValueError(f"Unknown task_id: {tid}")
            task_info = json.loads(task_file.read_text(encoding="utf-8"))
            cancel_requested = (tasks_dir / f"{tid}.cancel").is_file()

    # Lightweight read-only scan of plan.json and start.json/end.json (no full trace hashing).
    plan_file = dest / "plan.json"
    ledger_summary = None
    if plan_file.is_file():
        plan_doc = read_record(plan_file)
        samples = plan_doc.get("samples", [])
        samples_base = dest / "samples"
        status_counts: Counter = Counter()
        total_attempts = 0
        sample_rows = []
        for idx, sample in enumerate(samples):
            key = sample["key"]
            folder = samples_base / f"{idx:06d}"
            children = sorted(folder.iterdir(), key=lambda p: p.name) if folder.is_dir() else []
            history = []
            for a_idx, a_dir in enumerate(children, 1):
                if not a_dir.is_dir():
                    history.append("invalid")
                    continue
                end_p = a_dir / "end.json"
                if not end_p.exists():
                    is_live_now = live_writer or index_mod._probe_batch_lock_active(dest)
                    if is_live_now:
                        live_writer = True
                    history.append("in_progress" if (is_live_now and a_idx == len(children)) else "interrupted")
                else:
                    try:
                        entry = read_record(end_p)
                        history.append(_classify_attempt_status_light(entry))
                    except (OSError, ValueError):
                        history.append("invalid")
            total_attempts += len(history)
            terminal = history[-1] if history else "not-run"
            status_counts[terminal] += 1
            sample_rows.append(
                {
                    "slotIndex": idx,
                    "key": key,
                    "scene": sample["request"]["scene"],
                    "configuration": sample["request"]["configuration"],
                    "seed": sample["request"]["seed"],
                    "round": sample["request"]["round"],
                    "status": terminal,
                    "attemptCount": len(history),
                    "history": history,
                }
            )
        ledger_summary = {
            "planKey": _key(plan_doc),
            "format": plan_doc.get("format"),
            "sampleCount": len(samples),
            "attemptCount": total_attempts,
            "statusCounts": dict(sorted(status_counts.items())),
            "samples": sample_rows,
        }

    return {
        "schemaVersion": 1,
        "liveWriterDetected": live_writer,
        "cancelRequested": cancel_requested,
        "task": task_info,
        "ledger": ledger_summary,
    }


def read_resources(*, lock_dir=None):
    """100% read-only sanitized host lock availability report."""
    return locks.inspect_host_resources(lock_dir=lock_dir)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)

    create = commands.add_parser("plan")
    create.add_argument("path", type=Path)
    create.add_argument("--steps", type=int, required=True)
    create.add_argument("--seeds", type=int, nargs="+", required=True)
    create.add_argument("--scenes", nargs="+", default=["open", "coast", "gates"])
    create.add_argument("--configurations", nargs="+", default=["default", "delegate", "soft"])
    create.add_argument("--rounds", type=int, default=1)
    create.add_argument("--formal", action="store_true")
    create.add_argument("--lock-wait-seconds", type=float, default=DEFAULT_LOCK_WAIT_SECONDS)

    execute = commands.add_parser("run")
    execute.add_argument("path", type=Path)
    execute.add_argument("destination", type=Path)
    execute.add_argument("--only")
    execute.add_argument("--retry", action="append", default=[])
    execute.add_argument("--formal", action="store_true")
    execute.add_argument("--lock-wait-seconds", type=float, default=DEFAULT_LOCK_WAIT_SECONDS)
    execute.add_argument("--task-id", default=None)

    cancel_cmd = commands.add_parser("cancel")
    cancel_cmd.add_argument("destination", type=Path)
    cancel_cmd.add_argument("--task-id", default=None)

    status_cmd = commands.add_parser("status")
    status_cmd.add_argument("destination", type=Path)
    status_cmd.add_argument("--task-id", default=None)

    commands.add_parser("resources")

    args = parser.parse_args(argv)
    if args.command == "run":
        outcome = run_task(
            args.path,
            args.destination,
            only=args.only,
            retry=set(args.retry),
            formal=args.formal,
            wait_seconds=args.lock_wait_seconds,
            task_id=args.task_id,
        )
        print(json.dumps(outcome["results"], indent=2))
        if outcome["task"]["status"] != "completed":
            raise SystemExit(2 if outcome["task"]["status"] == "cancelled" else 1)
    elif args.command == "plan":
        requests = (
            dict(scene=scene, configuration=config, steps=args.steps, seed=seed, round=n)
            for config, scene, seed, n in itertools.product(
                args.configurations, args.scenes, args.seeds, range(args.rounds)
            )
        )
        print(
            json.dumps(
                plan(
                    args.path,
                    requests,
                    formal=args.formal,
                    wait_seconds=args.lock_wait_seconds,
                ),
                indent=2,
            )
        )
    elif args.command == "cancel":
        print(json.dumps(request_cancel(args.destination, task_id=args.task_id), indent=2))
    elif args.command == "status":
        print(json.dumps(read_status(args.destination, task_id=args.task_id), indent=2))
    elif args.command == "resources":
        print(json.dumps(read_resources(), indent=2))


if __name__ == "__main__":
    main()
