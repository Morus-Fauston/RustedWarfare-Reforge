"""Offline read-only SQLite derived index for host research batch directories.

Builds and queries a disposable SQLite index purely from on-disk batch ledgers
(`plan.json` and `samples/<slot>/<attempt>/`). Uses only the Python standard
library (`sqlite3`, `json`, `gzip`, `hashlib`) and never launches the JVM
worker, acquires host heavy locks, or mutates any source archive bytes.
"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import gzip
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import tempfile
from typing import Any, Dict, Iterable, List, Mapping, Optional, Sequence, Tuple, Union

from . import batch, ledgers, paired
from trace_facts import check_metrics, recompute

INDEX_FORMAT = "rwre-index/1"
INDEX_SCHEMA_VERSION = 1

_ARTIFACT_NAMES = ("ExperimentManifest.json", "match-0.jsonl.gz", "metrics.jsonl", "summary.csv")
_BUILD_FIELD_PATHS = {
    "gitSha": ("effective", "gitSha"),
    "coreClasses": ("effective", "coreClasses"),
    "researchClasses": ("effective", "researchClasses"),
    "contentSha256": ("contentSha256",),
    "release": ("release",),
}


def _canonical_json(obj: Any) -> str:
    return json.dumps(obj, sort_keys=True, allow_nan=False, separators=(",", ":"))


def _probe_batch_lock_active(root: Path) -> bool:
    """Detect whether another process holds `<root>/batch.lock` without mutating files."""
    lock_path = root / "batch.lock"
    if not lock_path.is_file():
        return False
    if os.name == "nt":
        import ctypes
        from ctypes import wintypes

        class _OVERLAPPED(ctypes.Structure):
            _fields_ = [
                ("Internal", ctypes.c_void_p),
                ("InternalHigh", ctypes.c_void_p),
                ("Offset", wintypes.DWORD),
                ("OffsetHigh", wintypes.DWORD),
                ("hEvent", wintypes.HANDLE),
            ]

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.CreateFileW.argtypes = [
            wintypes.LPCWSTR,
            wintypes.DWORD,
            wintypes.DWORD,
            ctypes.c_void_p,
            wintypes.DWORD,
            wintypes.DWORD,
            wintypes.HANDLE,
        ]
        kernel32.CreateFileW.restype = wintypes.HANDLE
        kernel32.LockFileEx.argtypes = [
            wintypes.HANDLE,
            wintypes.DWORD,
            wintypes.DWORD,
            wintypes.DWORD,
            wintypes.DWORD,
            ctypes.POINTER(_OVERLAPPED),
        ]
        kernel32.LockFileEx.restype = wintypes.BOOL
        kernel32.UnlockFileEx.argtypes = [
            wintypes.HANDLE,
            wintypes.DWORD,
            wintypes.DWORD,
            wintypes.DWORD,
            ctypes.POINTER(_OVERLAPPED),
        ]
        kernel32.UnlockFileEx.restype = wintypes.BOOL
        kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
        kernel32.CloseHandle.restype = wintypes.BOOL

        invalid_handle = ctypes.c_void_p(-1).value
        generic_read = 0x80000000
        share_all = 1 | 2 | 4
        open_existing = 3
        fail_immediately = 1

        handle = kernel32.CreateFileW(str(lock_path), generic_read, share_all, None, open_existing, 0, None)
        if handle == invalid_handle or not handle:
            err = ctypes.get_last_error()
            # ERROR_FILE_NOT_FOUND (2) / ERROR_PATH_NOT_FOUND (3): lock file does not exist.
            if err in (2, 3):
                return False
            # Sharing/lock violation (32/33) or unreadable probe: conservatively treat as active.
            return True
        try:
            ov = _OVERLAPPED()
            ok = kernel32.LockFileEx(handle, fail_immediately, 0, 1, 0, ctypes.byref(ov))
            if ok:
                kernel32.UnlockFileEx(handle, 0, 1, 0, ctypes.byref(ov))
                return False
            err = ctypes.get_last_error()
            return err == 33 or err != 0
        finally:
            kernel32.CloseHandle(handle)

    import fcntl

    try:
        with lock_path.open("rb") as stream:
            try:
                fcntl.flock(stream.fileno(), fcntl.LOCK_SH | fcntl.LOCK_NB)
            except BlockingIOError:
                return True
            else:
                fcntl.flock(stream.fileno(), fcntl.LOCK_UN)
                return False
    except FileNotFoundError:
        return False
    except OSError:
        return True


def _extract_build_identity(receipt: Mapping[str, Any]) -> Dict[str, Any]:
    effective = receipt.get("effective") if isinstance(receipt.get("effective"), Mapping) else {}
    return {
        "gitSha": effective.get("gitSha"),
        "coreClasses": effective.get("coreClasses"),
        "researchClasses": effective.get("researchClasses"),
        "contentSha256": receipt.get("contentSha256"),
        "release": receipt.get("release"),
    }


def _check_build_match(
    build_identity: Mapping[str, Any],
    expected_build: Optional[Mapping[str, Any]],
) -> Tuple[str, Optional[str]]:
    if not expected_build:
        return "unverified", None
    unknown_keys = sorted(set(expected_build) - set(_BUILD_FIELD_PATHS))
    if unknown_keys:
        raise ValueError(f"Unsupported expected build fields: {', '.join(unknown_keys)}")
    mismatches = []
    for key, expected_val in sorted(expected_build.items()):
        actual_val = build_identity.get(key)
        if actual_val != expected_val:
            mismatches.append(f"{key}: expected {expected_val!r}, got {actual_val!r}")
    if mismatches:
        return "mismatch", "Build identity mismatch: " + "; ".join(mismatches)
    return "matched", None


def _classify_attempt_status(entry: Mapping[str, Any]) -> str:
    raw = entry.get("status")
    if raw == "failed":
        if entry.get("timedOut") is True or entry.get("reason") == "timeout":
            return "timeout"
        err = entry.get("error")
        if isinstance(err, str) and err.startswith(("TimeoutError:", "TimeoutExpired:")):
            return "timeout"
        return "failed"
    return str(raw)


def _validate_db_target(db_path: Path, batch_roots: Sequence[Path]) -> Path:
    resolved_db = db_path.resolve()
    if resolved_db.exists() and resolved_db.is_dir():
        raise ValueError(f"Index database path must not be a directory: {resolved_db}")
    for root in batch_roots:
        resolved_root = root.resolve()
        tasks_dir = resolved_root / batch.TASKS_DIR_NAME
        if resolved_db == tasks_dir or tasks_dir in resolved_db.parents:
            raise ValueError(f"Index database path must not overwrite task records: {resolved_db}")
        samples_dir = resolved_root / "samples"
        if resolved_db == samples_dir or samples_dir in resolved_db.parents:
            raise ValueError(f"Index database path must not reside inside samples/: {resolved_db}")
        if resolved_db in (resolved_root / "plan.json", resolved_root / "batch.lock"):
            raise ValueError(f"Index database path must not overwrite batch ledger file: {resolved_db}")
    return resolved_db


def _safe_artifacts(directory: Path) -> Tuple[Optional[Dict[str, str]], Optional[str]]:
    hashes: Dict[str, str] = {}
    for name in _ARTIFACT_NAMES:
        target = directory / name
        if not target.is_file():
            return None, f"Missing required artifact: {name}"
        try:
            with target.open("rb") as src:
                digest = hashlib.sha256()
                for block in iter(lambda: src.read(1024 * 1024), b""):
                    digest.update(block)
                hashes[name] = digest.hexdigest()
        except OSError as exc:
            return None, f"Unreadable artifact {name}: {exc}"
    return hashes, None


def _inspect_complete_attempt(
    attempt_dir: Path,
    entry: Mapping[str, Any],
    receipt: Mapping[str, Any],
) -> Tuple[bool, Optional[str], Optional[Dict[str, Any]]]:
    result_dir = attempt_dir / "result"
    hashes, art_err = _safe_artifacts(result_dir)
    if art_err is not None:
        return False, art_err, None
    if entry.get("files") != hashes:
        return False, f"Changed artifacts in {attempt_dir.name}", None

    trace = result_dir / "match-0.jsonl.gz"
    try:
        with gzip.open(trace, "rb") as stream:
            first_line = stream.readline()
            header = json.loads(first_line)
    except Exception as exc:
        return False, f"Corrupt trace header: {type(exc).__name__}: {exc}", None
    if not isinstance(header, dict):
        return False, "Corrupt trace header: expected JSON object", None

    if header.get("units") != paired.UNITS:
        return False, f"Unexpected trace units: {header.get('units')!r}", None

    try:
        manifest = json.loads((result_dir / "ExperimentManifest.json").read_bytes())
    except Exception as exc:
        return False, f"Corrupt ExperimentManifest.json: {type(exc).__name__}: {exc}", None
    if not isinstance(manifest, dict):
        return False, "Corrupt ExperimentManifest.json: expected JSON object", None

    if header.get("input") != receipt or manifest.get("matchInputs") != [receipt]:
        return False, "Executed inputs differ from plan.json", None

    try:
        identity = ledgers.manifest_identity(manifest, receipt)
    except ValueError as error:
        return False, str(error), None

    try:
        report = recompute(trace)
        check_metrics(report, result_dir / "metrics.jsonl")
    except Exception as exc:
        return False, f"Trace or metrics verification failed: {type(exc).__name__}: {exc}", None

    if report["finalStateSha256"] != entry.get("final"):
        return False, "Final state digest differs from end.json", None

    return True, None, {
        "identity": identity,
        "files": hashes,
        "environment": header.get("environment"),
        "source": report["source"],
        "final": report["finalStateSha256"],
        "values": paired._values(report),
    }


def _scan_sample_attempts(
    folder: Path,
    sample: Mapping[str, Any],
    *,
    batch_root: Path,
    live_writer_state: List[bool],
    build_match_status: str,
    build_mismatch_reason: Optional[str],
    audit: bool,
) -> Tuple[List[Dict[str, Any]], Dict[str, Any]]:
    key = sample["key"]
    receipt = sample["input"]
    attempt_rows: List[Dict[str, Any]] = []
    anomalies: List[str] = []
    seen_complete = False
    valid_complete_payload: Optional[Tuple[int, Dict[str, Any]]] = None

    if folder.exists() and not folder.is_dir():
        msg = f"Sample slot path is not a directory: {folder.name}"
        if not audit:
            raise ValueError(msg)
        anomalies.append(msg)
        children: List[Path] = []
    else:
        children = sorted(folder.iterdir(), key=lambda p: p.name) if folder.is_dir() else []
    total_children = len(children)

    for index, path in enumerate(children, 1):
        expected_name = f"{index:06d}"
        identity = {"key": key, "attempt": index}
        is_last = index == total_children

        if path.name != expected_name or not path.is_dir():
            msg = f"Unexpected attempt entry: {path.name}"
            if not audit:
                raise ValueError(msg)
            anomalies.append(msg)
            attempt_rows.append({
                "attempt_number": index,
                "status": "invalid",
                "raw_status": None,
                "error": msg,
                "artifacts_valid": 0,
                "files_sha256_json": None,
                "final_state_sha256": None,
                "trace_source_sha256": None,
                "calls": None,
                "submissions": None,
                "published": None,
            })
            continue

        if seen_complete:
            msg = f"Attempt after success: {path.name}"
            if not audit:
                raise ValueError(msg)
            anomalies.append(msg)
            attempt_rows.append({
                "attempt_number": index,
                "status": "invalid",
                "raw_status": None,
                "error": msg,
                "artifacts_valid": 0,
                "files_sha256_json": None,
                "final_state_sha256": None,
                "trace_source_sha256": None,
                "calls": None,
                "submissions": None,
                "published": None,
            })
            continue

        start_path = path / "start.json"
        end_path = path / "end.json"

        start_ok = True
        start_error: Optional[str] = None
        if start_path.exists():
            try:
                if batch.read_record(start_path) != identity:
                    start_ok = False
                    start_error = f"Attempt identity conflict in {path.name}/start.json"
            except Exception as exc:
                start_ok = False
                start_error = f"Invalid {path.name}/start.json: {type(exc).__name__}: {exc}"
        elif end_path.exists():
            start_ok = False
            start_error = f"Missing start.json for completed/ended attempt {path.name}"

        if not start_ok:
            if not audit:
                raise ValueError(start_error or f"Invalid start.json in {path.name}")
            anomalies.append(start_error or "invalid start.json")
            attempt_rows.append({
                "attempt_number": index,
                "status": "invalid",
                "raw_status": None,
                "error": start_error,
                "artifacts_valid": 0,
                "files_sha256_json": None,
                "final_state_sha256": None,
                "trace_source_sha256": None,
                "calls": None,
                "submissions": None,
                "published": None,
            })
            continue

        if not end_path.exists():
            # Re-probe batch.lock live on missing end.json to close the mid-scan TOCTOU window.
            is_live_now = _probe_batch_lock_active(batch_root)
            if is_live_now:
                live_writer_state[0] = True
            status = "in_progress" if ((live_writer_state[0] or is_live_now) and is_last) else "interrupted"
            attempt_rows.append({
                "attempt_number": index,
                "status": status,
                "raw_status": status,
                "error": None,
                "artifacts_valid": 0,
                "files_sha256_json": None,
                "final_state_sha256": None,
                "trace_source_sha256": None,
                "calls": None,
                "submissions": None,
                "published": None,
            })
            continue

        try:
            entry = batch.read_record(end_path)
        except Exception as exc:
            msg = f"Invalid {path.name}/end.json: {type(exc).__name__}: {exc}"
            if not audit:
                raise ValueError(msg) from exc
            anomalies.append(msg)
            attempt_rows.append({
                "attempt_number": index,
                "status": "invalid",
                "raw_status": None,
                "error": msg,
                "artifacts_valid": 0,
                "files_sha256_json": None,
                "final_state_sha256": None,
                "trace_source_sha256": None,
                "calls": None,
                "submissions": None,
                "published": None,
            })
            continue

        if any(entry.get(k) != v for k, v in identity.items()):
            msg = f"Mismatched marker identity in {path.name}/end.json"
            if not audit:
                raise ValueError(msg)
            anomalies.append(msg)
            raw_val = entry.get("status")
            attempt_rows.append({
                "attempt_number": index,
                "status": "invalid",
                "raw_status": None if raw_val is None else str(raw_val),
                "error": msg,
                "artifacts_valid": 0,
                "files_sha256_json": None,
                "final_state_sha256": None,
                "trace_source_sha256": None,
                "calls": None,
                "submissions": None,
                "published": None,
            })
            continue

        raw_status = entry.get("status")
        if raw_status == "complete":
            seen_complete = True
            ok, err, verified = _inspect_complete_attempt(path, entry, receipt)
            if not ok or verified is None:
                if not audit:
                    raise ValueError(err or f"Corrupt completed attempt {path.name}")
                anomalies.append(err or "corrupt completed attempt")
                attempt_rows.append({
                    "attempt_number": index,
                    "status": "invalid",
                    "raw_status": "complete",
                    "error": err,
                    "artifacts_valid": 0,
                    "files_sha256_json": _canonical_json(entry.get("files")) if isinstance(entry.get("files"), dict) else None,
                    "final_state_sha256": entry.get("final"),
                    "trace_source_sha256": None,
                    "calls": entry.get("calls"),
                    "submissions": entry.get("submissions"),
                    "published": entry.get("published"),
                })
                continue

            if build_match_status == "mismatch":
                if not audit:
                    raise ValueError(build_mismatch_reason or "Build identity mismatch")
                anomalies.append(build_mismatch_reason or "Build identity mismatch")
                attempt_rows.append({
                    "attempt_number": index,
                    "status": "invalid",
                    "raw_status": "complete",
                    "error": build_mismatch_reason,
                    "artifacts_valid": 1,
                    "files_sha256_json": _canonical_json(verified["files"]),
                    "final_state_sha256": verified["final"],
                    "trace_source_sha256": verified["source"],
                    "calls": entry.get("calls"),
                    "submissions": entry.get("submissions"),
                    "published": entry.get("published"),
                })
                continue

            valid_complete_payload = (index, verified)
            attempt_rows.append({
                "attempt_number": index,
                "status": "complete",
                "raw_status": "complete",
                "error": None,
                "artifacts_valid": 1,
                "files_sha256_json": _canonical_json(verified["files"]),
                "final_state_sha256": verified["final"],
                "trace_source_sha256": verified["source"],
                "calls": entry.get("calls"),
                "submissions": entry.get("submissions"),
                "published": entry.get("published"),
            })
        elif raw_status == "failed":
            classified = _classify_attempt_status(entry)
            attempt_rows.append({
                "attempt_number": index,
                "status": classified,
                "raw_status": "failed",
                "error": entry.get("error"),
                "artifacts_valid": 0,
                "files_sha256_json": None,
                "final_state_sha256": None,
                "trace_source_sha256": None,
                "calls": None,
                "submissions": None,
                "published": None,
            })
        else:
            msg = f"Unknown attempt status in {path.name}: {raw_status!r}"
            if not audit:
                raise ValueError(msg)
            anomalies.append(msg)
            attempt_rows.append({
                "attempt_number": index,
                "status": "invalid",
                "raw_status": None if raw_status is None else str(raw_status),
                "error": msg,
                "artifacts_valid": 0,
                "files_sha256_json": None,
                "final_state_sha256": None,
                "trace_source_sha256": None,
                "calls": None,
                "submissions": None,
                "published": None,
            })

    if build_match_status == "mismatch" and not anomalies:
        if not audit:
            raise ValueError(build_mismatch_reason or "Build identity mismatch")
        anomalies.append(build_mismatch_reason or "Build identity mismatch")

    history = [row["status"] for row in attempt_rows]
    if anomalies:
        effective = {
            "status": "invalid",
            "effective_attempt": None,
            "attempt_count": len(attempt_rows),
            "history_json": _canonical_json(history),
            "build_match_status": build_match_status,
            "environment_json": None,
            "final_state_sha256": None,
            "trace_source_sha256": None,
            "mobile_units": None,
            "arrived_units": None,
            "arrival_events": None,
            "target_ticks": None,
            "stalled_ticks": None,
            "first_arrival": None,
            "forward_trips": None,
            "reverse_trips": None,
            "first_exit": None,
            "anomaly_reason": "; ".join(anomalies),
        }
    elif valid_complete_payload is not None:
        eff_attempt, verified = valid_complete_payload
        vals = verified["values"]
        effective = {
            "identity": verified["identity"],
            "status": "complete",
            "effective_attempt": eff_attempt,
            "attempt_count": len(attempt_rows),
            "history_json": _canonical_json(history),
            "build_match_status": build_match_status,
            "environment_json": _canonical_json(verified["environment"]),
            "final_state_sha256": verified["final"],
            "trace_source_sha256": verified["source"],
            "mobile_units": vals.get("mobileUnits"),
            "arrived_units": vals.get("arrivedUnits"),
            "arrival_events": vals.get("arrivalEvents"),
            "target_ticks": vals.get("targetTicks"),
            "stalled_ticks": vals.get("stalledTicks"),
            "first_arrival": vals.get("firstArrival"),
            "forward_trips": vals.get("forwardTrips"),
            "reverse_trips": vals.get("reverseTrips"),
            "first_exit": vals.get("firstExit"),
            "anomaly_reason": None,
        }
    else:
        terminal_status = history[-1] if history else "not-run"
        effective = {
            "status": terminal_status,
            "effective_attempt": None,
            "attempt_count": len(attempt_rows),
            "history_json": _canonical_json(history),
            "build_match_status": build_match_status,
            "environment_json": None,
            "final_state_sha256": None,
            "trace_source_sha256": None,
            "mobile_units": None,
            "arrived_units": None,
            "arrival_events": None,
            "target_ticks": None,
            "stalled_ticks": None,
            "first_arrival": None,
            "forward_trips": None,
            "reverse_trips": None,
            "first_exit": None,
            "anomaly_reason": None,
        }
    return attempt_rows, effective


def _init_schema(conn: sqlite3.Connection) -> None:
    conn.executescript(
        """
        PRAGMA foreign_keys = ON;
        CREATE TABLE meta (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );
        CREATE TABLE plans (
            batch_id TEXT PRIMARY KEY,
            plan_key TEXT NOT NULL,
            format TEXT NOT NULL,
            sample_count INTEGER NOT NULL,
            schema_version INTEGER NOT NULL,
            build_verification_mode TEXT NOT NULL,
            expected_build_json TEXT,
            live_writer_detected INTEGER NOT NULL,
            anomalies_json TEXT NOT NULL
        );
        CREATE TABLE samples (
            batch_id TEXT NOT NULL,
            sample_key TEXT NOT NULL,
            slot_index INTEGER NOT NULL,
            scene TEXT NOT NULL,
            configuration TEXT NOT NULL,
            seed INTEGER NOT NULL,
            round INTEGER NOT NULL,
            steps INTEGER NOT NULL,
            run_id TEXT NOT NULL,
            match_index INTEGER NOT NULL,
            scene_sha256 TEXT NOT NULL,
            policy TEXT NOT NULL,
            git_sha TEXT,
            engine_version TEXT,
            config_json TEXT NOT NULL,
            build_identity_json TEXT NOT NULL,
            build_match_status TEXT NOT NULL,
            group_identity TEXT,
            group_identity_error TEXT,
            PRIMARY KEY (batch_id, sample_key),
            UNIQUE (batch_id, slot_index),
            FOREIGN KEY (batch_id) REFERENCES plans (batch_id)
        );
        CREATE TABLE attempts (
            batch_id TEXT NOT NULL,
            sample_key TEXT NOT NULL,
            attempt_number INTEGER NOT NULL,
            status TEXT NOT NULL,
            raw_status TEXT,
            error TEXT,
            artifacts_valid INTEGER NOT NULL,
            files_sha256_json TEXT,
            final_state_sha256 TEXT,
            trace_source_sha256 TEXT,
            calls INTEGER,
            submissions INTEGER,
            published INTEGER,
            PRIMARY KEY (batch_id, sample_key, attempt_number),
            FOREIGN KEY (batch_id, sample_key) REFERENCES samples (batch_id, sample_key)
        );
        CREATE TABLE effective_results (
            batch_id TEXT NOT NULL,
            sample_key TEXT NOT NULL,
            status TEXT NOT NULL,
            effective_attempt INTEGER,
            attempt_count INTEGER NOT NULL,
            history_json TEXT NOT NULL,
            build_match_status TEXT NOT NULL,
            environment_json TEXT,
            final_state_sha256 TEXT,
            trace_source_sha256 TEXT,
            mobile_units INTEGER,
            arrived_units INTEGER,
            arrival_events INTEGER,
            target_ticks INTEGER,
            stalled_ticks INTEGER,
            first_arrival INTEGER,
            forward_trips INTEGER,
            reverse_trips INTEGER,
            first_exit INTEGER,
            anomaly_reason TEXT,
            PRIMARY KEY (batch_id, sample_key),
            FOREIGN KEY (batch_id, sample_key) REFERENCES samples (batch_id, sample_key)
        );
        CREATE INDEX idx_samples_dims ON samples (batch_id, scene, configuration, seed, round);
        CREATE INDEX idx_effective_status ON effective_results (batch_id, status);
        """
    )


def rebuild_index(
    batch_roots: Union[Path, str, Sequence[Union[Path, str]]],
    db_path: Union[Path, str],
    *,
    batch_ids: Optional[Sequence[str]] = None,
    expected_build: Optional[Mapping[str, Any]] = None,
    audit: bool = False,
) -> Dict[str, Any]:
    """Rebuild a SQLite index from one or more on-disk batch roots atomically."""
    if isinstance(batch_roots, (str, Path)):
        roots = [Path(batch_roots)]
    else:
        roots = [Path(r) for r in batch_roots]
    if not roots:
        raise ValueError("At least one batch root is required")
    if batch_ids is not None:
        if len(batch_ids) != len(roots):
            raise ValueError("batch_ids length must match batch_roots length")
        if len(set(batch_ids)) != len(batch_ids) or any(not b or not isinstance(b, str) for b in batch_ids):
            raise ValueError("batch_ids must be unique non-empty strings")

    resolved_db = _validate_db_target(Path(db_path), roots)
    resolved_db.parent.mkdir(parents=True, exist_ok=True)

    if expected_build is not None:
        if not isinstance(expected_build, Mapping) or not expected_build:
            raise ValueError("expected_build must be a non-empty mapping")
        unknown = sorted(set(expected_build) - set(_BUILD_FIELD_PATHS))
        if unknown:
            raise ValueError(f"Unsupported expected build fields: {', '.join(unknown)}")

    # Parse and validate all inputs before publishing the database atomically.
    plan_occurrences: Counter[str] = Counter()
    prepared_batches: List[Dict[str, Any]] = []

    build = None
    for idx, root in enumerate(roots):
        plan_file = root / "plan.json"
        if not plan_file.is_file():
            raise ValueError(f"Missing bound plan: {plan_file}")
        plan_doc = batch.read_record(plan_file)
        if plan_doc.get("format") != "march/1" or not isinstance(plan_doc.get("samples"), list) or not plan_doc["samples"]:
            raise ValueError(f"Expected a non-empty march/1 plan: {plan_file}")
        plan_key = batch._key(plan_doc)
        occ = plan_occurrences[plan_key]
        plan_occurrences[plan_key] += 1
        bid = batch_ids[idx] if batch_ids is not None else f"{plan_key}#{occ}"

        live_writer_state = [_probe_batch_lock_active(root)]
        samples_base = root / "samples"
        plan_anomalies: List[str] = []
        expected_folders = {f"{n:06d}" for n in range(len(plan_doc["samples"]))}
        if samples_base.is_dir():
            extras = sorted(p.name for p in samples_base.iterdir() if p.name not in expected_folders)
            if extras:
                msg = f"Unexpected entries in samples/: {', '.join(extras)}"
                if not audit:
                    raise ValueError(msg)
                plan_anomalies.append(msg)
        elif samples_base.exists():
            msg = "samples path is not a directory"
            if not audit:
                raise ValueError(msg)
            plan_anomalies.append(msg)

        sample_entries = []
        seen_keys = set()
        for slot_index, sample in enumerate(plan_doc["samples"]):
            sample_key = sample.get("key")
            receipt = sample.get("input")
            req = sample.get("request")
            if not isinstance(receipt, Mapping) or not isinstance(req, Mapping):
                raise ValueError(f"Malformed sample entry at slot {slot_index}")
            if any(type(req.get(k)) is not int for k in ("seed", "round", "steps")):
                raise ValueError(f"Non-integer seed/round/steps at slot {slot_index}")
            if sample_key != batch._key(receipt):
                raise ValueError(f"Sample key does not match input at slot {slot_index}")
            if sample_key in seen_keys:
                raise ValueError(f"Duplicate sample key in plan: {sample_key}")
            seen_keys.add(sample_key)

            group_identity: Optional[str] = None
            group_identity_error: Optional[str] = None
            try:
                group_identity = paired._group_identity(sample)
            except Exception as exc:
                group_identity_error = f"{type(exc).__name__}: {exc}"

            build_identity = _extract_build_identity(receipt)
            build_match_status, build_mismatch_reason = _check_build_match(build_identity, expected_build)
            folder = samples_base / f"{slot_index:06d}"
            attempt_rows, effective_row = _scan_sample_attempts(
                folder,
                sample,
                batch_root=root,
                live_writer_state=live_writer_state,
                build_match_status=build_match_status,
                build_mismatch_reason=build_mismatch_reason,
                audit=audit,
            )
            identity = effective_row.pop("identity", None)
            if identity:
                build = ledgers.same_build(build, identity)
            eff = receipt.get("effective", {})
            sample_entries.append({
                "sample_row": {
                    "batch_id": bid,
                    "sample_key": sample_key,
                    "slot_index": slot_index,
                    "scene": req["scene"],
                    "configuration": req["configuration"],
                    "seed": req["seed"],
                    "round": req["round"],
                    "steps": req["steps"],
                    "run_id": receipt["run"],
                    "match_index": int(receipt["match"]),
                    "scene_sha256": receipt["sceneSha256"],
                    "policy": str(eff.get("policy", "")),
                    "git_sha": identity[1] if identity else None,
                    "engine_version": identity[0] if identity else None,
                    "config_json": _canonical_json(eff.get("config", {})),
                    "build_identity_json": _canonical_json(build_identity),
                    "build_match_status": build_match_status,
                    "group_identity": group_identity,
                    "group_identity_error": group_identity_error,
                },
                "attempts": attempt_rows,
                "effective": effective_row,
            })

        prepared_batches.append({
            "plan_row": {
                "batch_id": bid,
                "plan_key": plan_key,
                "format": plan_doc["format"],
                "sample_count": len(plan_doc["samples"]),
                "schema_version": INDEX_SCHEMA_VERSION,
                "build_verification_mode": "verified" if expected_build else "unverified",
                "expected_build_json": _canonical_json(dict(expected_build)) if expected_build else None,
                "live_writer_detected": 1 if live_writer_state[0] else 0,
                "anomalies_json": _canonical_json(plan_anomalies),
            },
            "samples": sample_entries,
        })

    tmp_fd, tmp_name = tempfile.mkstemp(dir=resolved_db.parent, prefix=".rwre-index-", suffix=".tmp")
    os.close(tmp_fd)
    tmp_path = Path(tmp_name)
    conn: Optional[sqlite3.Connection] = None
    try:
        conn = sqlite3.connect(str(tmp_path))
        _init_schema(conn)
        conn.executemany(
            "INSERT INTO meta (key, value) VALUES (?, ?)",
            [
                ("format", INDEX_FORMAT),
                ("schema_version", str(INDEX_SCHEMA_VERSION)),
            ],
        )
        for item in prepared_batches:
            p = item["plan_row"]
            conn.execute(
                """
                INSERT INTO plans (
                    batch_id, plan_key, format, sample_count, schema_version,
                    build_verification_mode, expected_build_json, live_writer_detected, anomalies_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    p["batch_id"],
                    p["plan_key"],
                    p["format"],
                    p["sample_count"],
                    p["schema_version"],
                    p["build_verification_mode"],
                    p["expected_build_json"],
                    p["live_writer_detected"],
                    p["anomalies_json"],
                ),
            )
            for s_entry in item["samples"]:
                s = s_entry["sample_row"]
                conn.execute(
                    """
                    INSERT INTO samples (
                        batch_id, sample_key, slot_index, scene, configuration, seed, round, steps,
                        run_id, match_index, scene_sha256, policy, git_sha, engine_version,
                        config_json, build_identity_json, build_match_status,
                        group_identity, group_identity_error
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        s["batch_id"],
                        s["sample_key"],
                        s["slot_index"],
                        s["scene"],
                        s["configuration"],
                        s["seed"],
                        s["round"],
                        s["steps"],
                        s["run_id"],
                        s["match_index"],
                        s["scene_sha256"],
                        s["policy"],
                        s["git_sha"],
                        s["engine_version"],
                        s["config_json"],
                        s["build_identity_json"],
                        s["build_match_status"],
                        s["group_identity"],
                        s["group_identity_error"],
                    ),
                )
                for a in s_entry["attempts"]:
                    conn.execute(
                        """
                        INSERT INTO attempts (
                            batch_id, sample_key, attempt_number, status, raw_status, error,
                            artifacts_valid, files_sha256_json, final_state_sha256,
                            trace_source_sha256, calls, submissions, published
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        (
                            s["batch_id"],
                            s["sample_key"],
                            a["attempt_number"],
                            a["status"],
                            a["raw_status"],
                            a["error"],
                            a["artifacts_valid"],
                            a["files_sha256_json"],
                            a["final_state_sha256"],
                            a["trace_source_sha256"],
                            a["calls"],
                            a["submissions"],
                            a["published"],
                        ),
                    )
                e = s_entry["effective"]
                conn.execute(
                    """
                    INSERT INTO effective_results (
                        batch_id, sample_key, status, effective_attempt, attempt_count, history_json,
                        build_match_status, environment_json, final_state_sha256, trace_source_sha256,
                        mobile_units, arrived_units, arrival_events, target_ticks, stalled_ticks,
                        first_arrival, forward_trips, reverse_trips, first_exit, anomaly_reason
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        s["batch_id"],
                        s["sample_key"],
                        e["status"],
                        e["effective_attempt"],
                        e["attempt_count"],
                        e["history_json"],
                        e["build_match_status"],
                        e["environment_json"],
                        e["final_state_sha256"],
                        e["trace_source_sha256"],
                        e["mobile_units"],
                        e["arrived_units"],
                        e["arrival_events"],
                        e["target_ticks"],
                        e["stalled_ticks"],
                        e["first_arrival"],
                        e["forward_trips"],
                        e["reverse_trips"],
                        e["first_exit"],
                        e["anomaly_reason"],
                    ),
                )
        conn.commit()
        conn.close()
        conn = None
        os.replace(tmp_path, resolved_db)
    except BaseException:
        if conn is not None:
            try:
                conn.close()
            except sqlite3.Error:
                pass
        tmp_path.unlink(missing_ok=True)
        raise

    return query_summary(resolved_db)


def rebuild_tournament(roots, db_path):
    """Atomically rebuild a side-swap database and join its two assignments in SQL."""
    roots = [Path(root).resolve() for root in roots]
    target = Path(db_path).resolve()
    if any(target == root or root in target.parents for root in roots):
        raise ValueError("Tournament index must be outside input reports")
    build, slots = ledgers.read_slots(roots)
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, name = tempfile.mkstemp(dir=target.parent, prefix=".rwre-tournament-")
    os.close(fd)
    try:
        conn = sqlite3.connect(name)
        try:
            conn.execute("""CREATE TABLE matches (
                map_id TEXT, seed INTEGER, config_a TEXT, config_b TEXT, reversed INTEGER,
                engine_version TEXT NOT NULL, git_sha TEXT NOT NULL, result_json TEXT,
                PRIMARY KEY (map_id, seed, config_a, config_b, reversed))""")
            conn.executemany("INSERT INTO matches VALUES (?,?,?,?,?,?,?,?)", (
                (*key, *build, _canonical_json(value) if value is not None else None)
                for key, value in sorted(slots.items())
            ))
            conn.commit()
            pairs = conn.execute("""
                SELECT map_id, seed, config_a, config_b, f.result_json, r.result_json
                FROM matches f JOIN matches r USING (map_id, seed, config_a, config_b)
                WHERE f.reversed=0 AND r.reversed=1 ORDER BY 1,2,3,4
            """)
            report = paired._tournament_summary(build, (
                (m, s, a, b, json.loads(f) if f else None, json.loads(r) if r else None)
                for m, s, a, b, f, r in pairs
            ))
        finally:
            conn.close()
        os.replace(name, target)
        return report
    finally:
        Path(name).unlink(missing_ok=True)


def _connect_readonly(db_path: Union[Path, str]) -> sqlite3.Connection:
    resolved = Path(db_path).resolve()
    if not resolved.is_file():
        raise FileNotFoundError(f"Index database not found: {resolved}")
    conn = sqlite3.connect(f"{resolved.as_uri()}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    return conn


def dump_snapshot(db_path: Union[Path, str]) -> Dict[str, Any]:
    """Export a deterministic canonical snapshot of the full SQLite index."""
    conn = _connect_readonly(db_path)
    try:
        meta = {row["key"]: row["value"] for row in conn.execute("SELECT key, value FROM meta ORDER BY key")}
        plans = [
            dict(row)
            for row in conn.execute(
                """
                SELECT batch_id, plan_key, format, sample_count, schema_version,
                       build_verification_mode, expected_build_json, live_writer_detected, anomalies_json
                FROM plans
                ORDER BY batch_id
                """
            )
        ]
        samples = [
            dict(row)
            for row in conn.execute(
                """
                SELECT batch_id, sample_key, slot_index, scene, configuration, seed, round, steps,
                       run_id, match_index, scene_sha256, policy, git_sha, engine_version,
                       config_json, build_identity_json, build_match_status,
                       group_identity, group_identity_error
                FROM samples
                ORDER BY batch_id, slot_index
                """
            )
        ]
        attempts = [
            dict(row)
            for row in conn.execute(
                """
                SELECT a.batch_id, a.sample_key, a.attempt_number, a.status, a.raw_status, a.error,
                       a.artifacts_valid, a.files_sha256_json, a.final_state_sha256,
                       a.trace_source_sha256, a.calls, a.submissions, a.published
                FROM attempts a
                JOIN samples s ON s.batch_id = a.batch_id AND s.sample_key = a.sample_key
                ORDER BY a.batch_id, s.slot_index, a.attempt_number
                """
            )
        ]
        effective_results = [
            dict(row)
            for row in conn.execute(
                """
                SELECT e.batch_id, e.sample_key, e.status, e.effective_attempt, e.attempt_count,
                       e.history_json, e.build_match_status, e.environment_json,
                       e.final_state_sha256, e.trace_source_sha256,
                       e.mobile_units, e.arrived_units, e.arrival_events, e.target_ticks,
                       e.stalled_ticks, e.first_arrival, e.forward_trips, e.reverse_trips,
                       e.first_exit, e.anomaly_reason
                FROM effective_results e
                JOIN samples s ON s.batch_id = e.batch_id AND s.sample_key = e.sample_key
                ORDER BY e.batch_id, s.slot_index
                """
            )
        ]
        return {
            "meta": meta,
            "plans": plans,
            "samples": samples,
            "attempts": attempts,
            "effective_results": effective_results,
        }
    finally:
        conn.close()


def query_summary(
    db_path: Union[Path, str],
    *,
    batch_id: Optional[str] = None,
    scene: Optional[str] = None,
    configuration: Optional[str] = None,
    status: Optional[str] = None,
) -> Dict[str, Any]:
    """Query indexed batches, filtered samples, attempt counts, and distinct completed trajectories."""
    conn = _connect_readonly(db_path)
    try:
        clauses: List[str] = []
        params: List[Any] = []
        if batch_id is not None:
            clauses.append("s.batch_id = ?")
            params.append(batch_id)
        if scene is not None:
            clauses.append("s.scene = ?")
            params.append(scene)
        if configuration is not None:
            clauses.append("s.configuration = ?")
            params.append(configuration)
        if status is not None:
            clauses.append("e.status = ?")
            params.append(status)
        where = ("WHERE " + " AND ".join(clauses)) if clauses else ""

        rows = [
            dict(r)
            for r in conn.execute(
                f"""
                SELECT s.batch_id, s.sample_key, s.slot_index, s.scene, s.configuration,
                       s.seed, s.round, s.steps, s.policy, s.git_sha, s.engine_version,
                       s.build_match_status,
                       e.status, e.effective_attempt, e.attempt_count, e.history_json,
                       e.final_state_sha256, e.trace_source_sha256,
                       e.mobile_units, e.arrived_units, e.arrival_events,
                       e.target_ticks, e.stalled_ticks, e.first_arrival,
                       e.forward_trips, e.reverse_trips, e.first_exit, e.anomaly_reason
                FROM samples s
                JOIN effective_results e ON e.batch_id = s.batch_id AND e.sample_key = s.sample_key
                {where}
                ORDER BY s.batch_id, s.slot_index
                """,
                params,
            )
        ]

        plan_where = "WHERE batch_id = ?" if batch_id is not None else ""
        plan_params = [batch_id] if batch_id is not None else []
        plans = [
            dict(r)
            for r in conn.execute(
                f"""
                SELECT batch_id, plan_key, format, sample_count, schema_version,
                       build_verification_mode, expected_build_json, live_writer_detected, anomalies_json
                FROM plans
                {plan_where}
                ORDER BY batch_id
                """,
                plan_params,
            )
        ]

        status_counts = Counter(r["status"] for r in rows)
        completed = [r for r in rows if r["status"] == "complete"]
        distinct_traces = len({r["trace_source_sha256"] for r in completed if r["trace_source_sha256"]})
        distinct_finals = len({r["final_state_sha256"] for r in completed if r["final_state_sha256"]})

        attempt_rows = [
            dict(r)
            for r in conn.execute(
                f"""
                SELECT a.batch_id, a.sample_key, a.attempt_number, a.status, a.raw_status,
                       a.error, a.artifacts_valid, a.calls, a.submissions, a.published
                FROM attempts a
                JOIN samples s ON s.batch_id = a.batch_id AND s.sample_key = a.sample_key
                JOIN effective_results e ON e.batch_id = s.batch_id AND e.sample_key = s.sample_key
                {where}
                ORDER BY a.batch_id, s.slot_index, a.attempt_number
                """,
                params,
            )
        ]
        attempt_status_counts = Counter(r["status"] for r in attempt_rows)

        return {
            "format": INDEX_FORMAT,
            "schemaVersion": INDEX_SCHEMA_VERSION,
            "plans": plans,
            "sampleCount": len(rows),
            "statusCounts": dict(sorted(status_counts.items())),
            "attemptCount": len(attempt_rows),
            "attemptStatusCounts": dict(sorted(attempt_status_counts.items())),
            "completeCount": len(completed),
            "distinctCompletedTraces": distinct_traces,
            "distinctCompletedFinalStates": distinct_finals,
            "samples": rows,
            "attempts": attempt_rows,
        }
    finally:
        conn.close()


def paired_summary(
    db_path: Union[Path, str],
    left: str,
    right: str,
    *,
    batch_id: Optional[str] = None,
) -> Dict[str, Any]:
    """Compute a read-only paired reduction directly from SQLite effective_results."""
    if left == right or {left, right} - set(paired.CONFIGURATIONS):
        raise ValueError("Select two different march configurations")
    conn = _connect_readonly(db_path)
    try:
        plan_rows = [
            dict(r)
            for r in conn.execute(
                "SELECT batch_id, plan_key, anomalies_json FROM plans ORDER BY batch_id"
            )
        ]
        if batch_id is None:
            if len(plan_rows) != 1:
                raise ValueError("Database contains multiple batches; specify batch_id")
            target_plan = plan_rows[0]
        else:
            matches = [r for r in plan_rows if r["batch_id"] == batch_id]
            if not matches:
                raise ValueError(f"Unknown batch_id: {batch_id}")
            target_plan = matches[0]
        target_batch = target_plan["batch_id"]
        plan_key = target_plan["plan_key"]
        plan_anomalies = json.loads(target_plan["anomalies_json"])
        if plan_anomalies:
            raise ValueError(f"Batch has plan-level anomalies: {'; '.join(plan_anomalies)}")

        joined = [
            dict(r)
            for r in conn.execute(
                """
                SELECT s.sample_key, s.slot_index, s.scene, s.configuration, s.seed, s.round, s.steps,
                       s.engine_version, s.git_sha, s.run_id, s.match_index, s.scene_sha256, s.group_identity, s.group_identity_error,
                       e.status, e.effective_attempt, e.history_json, e.environment_json,
                       e.final_state_sha256, e.trace_source_sha256,
                       e.mobile_units, e.arrived_units, e.arrival_events, e.target_ticks,
                       e.stalled_ticks, e.first_arrival, e.forward_trips, e.reverse_trips, e.first_exit
                FROM samples s
                JOIN effective_results e ON e.batch_id = s.batch_id AND e.sample_key = s.sample_key
                WHERE s.batch_id = ?
                ORDER BY s.slot_index
                """,
                (target_batch,),
            )
        ]
    finally:
        conn.close()

    slots: Dict[Tuple[str, int, int], Dict[str, Dict[str, Any]]] = defaultdict(dict)
    common: Dict[str, str] = {}
    environments: Dict[str, Any] = {}
    build = None
    for row in joined:
        scene = row["scene"]
        config = row["configuration"]
        if row["group_identity"] is None:
            raise ValueError(row["group_identity_error"] or f"Invalid sample identity in {scene}")
        if common.setdefault(scene, row["group_identity"]) != row["group_identity"]:
            raise ValueError(f"Undeclared input difference in {scene}")
        slot = slots[(scene, row["seed"], row["round"])]
        if config in slot:
            raise ValueError("Duplicate sample in pair")
        item: Dict[str, Any] = {
            "key": row["sample_key"],
            "request": {
                "scene": scene,
                "configuration": config,
                "seed": row["seed"],
                "round": row["round"],
                "steps": row["steps"],
            },
            "run": row["run_id"],
            "match": row["match_index"],
            "sceneHash": row["scene_sha256"],
            "status": row["status"],
            "history": json.loads(row["history_json"]),
        }
        if row["status"] == "complete":
            identity = ledgers.manifest_identity(dict(engineVersion=row["engine_version"], gitSha=row["git_sha"]))
            build = ledgers.same_build(build, identity)
            env = json.loads(row["environment_json"]) if row["environment_json"] else None
            if environments.setdefault(scene, env) != env:
                raise ValueError(f"Different runtime environments in {scene}")
            values: Dict[str, Any] = {
                "mobileUnits": row["mobile_units"],
                "arrivedUnits": row["arrived_units"],
                "arrivalEvents": row["arrival_events"],
                "targetTicks": row["target_ticks"],
                "stalledTicks": row["stalled_ticks"],
                "firstArrival": row["first_arrival"],
            }
            if scene == "gates":
                values.update(
                    forwardTrips=row["forward_trips"],
                    reverseTrips=row["reverse_trips"],
                    firstExit=row["first_exit"],
                )
            item.update(
                attempt=row["effective_attempt"],
                source=row["trace_source_sha256"],
                final=row["final_state_sha256"],
                environment=env,
                values=values,
            )
        slot[config] = item

    rows = []
    for (scene, seed, number), slot in sorted(slots.items()):
        if len({s["sceneHash"] for s in slot.values()}) != 1:
            raise ValueError("Different scenes within pair")
        if left not in slot and right not in slot:
            continue
        a, b = (slot.get(side, {"status": "not-planned", "history": []}) for side in (left, right))
        is_paired = a["status"] == b["status"] == "complete"
        delta = None
        if is_paired:
            delta = {}
            for metric, x in a["values"].items():
                y = b["values"][metric]
                delta[metric] = None if x is None or y is None else y - x
        rows.append({
            "scene": scene,
            "seed": seed,
            "round": number,
            "left": a,
            "right": b,
            "paired": is_paired,
            "delta": delta,
        })
    if not rows:
        raise ValueError("Neither configuration is present")

    groups_map: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
    for row in rows:
        groups_map[row["scene"]].append(row)
    factors = []
    if "delegate" in (left, right):
        factors.append("policy")
    if "soft" in (left, right):
        factors.append("enableOrca")

    return {
        "format": "paired/1",
        "batchId": target_batch,
        "plan": plan_key,
        "left": left,
        "right": right,
        "unit": "one match per scene, seed, round and side",
        "delta": "right minus left",
        "factors": factors,
        "quantiles": "nearest rank, integer, no rounding",
        "cutoff": "null for no event, delta censored if either side censored",
        "rows": rows,
        "groups": [paired._summary(scene, items) for scene, items in groups_map.items()],
    }


def _load_expected_build(args: argparse.Namespace) -> Optional[Dict[str, Any]]:
    expected: Dict[str, Any] = {}
    supplied = False
    if getattr(args, "expected_build", None) is not None:
        supplied = True
        raw = json.loads(Path(args.expected_build).read_text(encoding="utf-8"))
        if not isinstance(raw, dict) or not raw:
            raise ValueError("--expected-build file must contain a non-empty JSON object")
        expected.update(raw)
    git_sha_arg = getattr(args, "expected_git_sha", None)
    if git_sha_arg is not None:
        supplied = True
        if not isinstance(git_sha_arg, str) or not git_sha_arg.strip():
            raise ValueError("--expected-git-sha must be a non-empty string")
        expected["gitSha"] = git_sha_arg.strip()
    if supplied and not expected:
        raise ValueError("Expected build specification must not be empty")
    return expected if supplied else None


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p_rebuild = sub.add_parser("rebuild", help="Build or rebuild an offline SQLite index from batch root(s)")
    p_rebuild.add_argument("roots", nargs="+", type=Path)
    p_rebuild.add_argument("--db", required=True, type=Path)
    p_rebuild.add_argument("--batch-id", dest="batch_ids", action="append", default=None)
    p_rebuild.add_argument("--expected-build", type=Path, default=None)
    p_rebuild.add_argument("--expected-git-sha", default=None)
    p_rebuild.add_argument("--audit", action="store_true", help="Record corrupt attempts as invalid instead of aborting")

    tournament = sub.add_parser("rebuild-tournament", help="Index native round-robin reports")
    tournament.add_argument("roots", nargs="+", type=Path)
    tournament.add_argument("--db", required=True, type=Path)

    p_dump = sub.add_parser("dump", help="Export deterministic normalized snapshot from SQLite index")
    p_dump.add_argument("--db", required=True, type=Path)

    p_query = sub.add_parser("query", help="Query summary and samples from SQLite index (read-only)")
    p_query.add_argument("--db", required=True, type=Path)
    p_query.add_argument("--batch-id", default=None)
    p_query.add_argument("--scene", default=None)
    p_query.add_argument("--configuration", default=None)
    p_query.add_argument("--status", default=None)

    p_paired = sub.add_parser("paired", help="Compute paired reduction from SQLite index (read-only)")
    p_paired.add_argument("--db", required=True, type=Path)
    p_paired.add_argument("left", choices=paired.CONFIGURATIONS)
    p_paired.add_argument("right", choices=paired.CONFIGURATIONS)
    p_paired.add_argument("--batch-id", default=None)

    args = parser.parse_args(argv)
    if args.command == "rebuild":
        expected = _load_expected_build(args)
        out = rebuild_index(
            args.roots,
            args.db,
            batch_ids=args.batch_ids,
            expected_build=expected,
            audit=args.audit,
        )
    elif args.command == "rebuild-tournament":
        out = rebuild_tournament(args.roots, args.db)
    elif args.command == "dump":
        out = dump_snapshot(args.db)
    elif args.command == "query":
        out = query_summary(
            args.db,
            batch_id=args.batch_id,
            scene=args.scene,
            configuration=args.configuration,
            status=args.status,
        )
    else:
        out = paired_summary(args.db, args.left, args.right, batch_id=args.batch_id)

    print(json.dumps(out, sort_keys=True, allow_nan=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
