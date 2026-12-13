"""Bridge to the repository's shared machine-wide resource lock protocol (v2).

Reuses `SimulationTest/tools/workflow.py` as the single source of truth so research
batch runners and engine verification scripts contend on the exact same fixed
per-OS-user lock domain without duplicating lock protocols or falling back to
private lock directories.
"""
from __future__ import annotations

from contextlib import contextmanager
import importlib.util
import os
from pathlib import Path
import sys
import threading
from typing import Any, Callable, Dict, List, Optional, Union


_LOAD_LOCK = threading.Lock()
_WORKFLOW_MODULES: Dict[Path, Any] = {}


def default_repo_root() -> Path:
    # Engine/research/python/rwre_client/locks.py -> parents[4] is repo root
    return Path(__file__).resolve().parents[4]


def _load_workflow(repo_root: Optional[Union[str, Path]] = None):
    root = Path(repo_root).resolve() if repo_root is not None else default_repo_root()
    tools_dir = root / "SimulationTest" / "tools"
    workflow_file = (tools_dir / "workflow.py").resolve()
    with _LOAD_LOCK:
        cached = _WORKFLOW_MODULES.get(workflow_file)
        if cached is not None:
            return cached
        if not workflow_file.is_file():
            raise RuntimeError(
                "Shared workflow lock module is missing; refusing to fall back to a private lock domain"
            )
        tools_str = str(tools_dir)
        if tools_str not in sys.path:
            sys.path.insert(0, tools_str)
        existing = sys.modules.get("workflow")
        if existing is not None and Path(getattr(existing, "__file__", "")).resolve() == workflow_file:
            _WORKFLOW_MODULES[workflow_file] = existing
            return existing
        spec = importlib.util.spec_from_file_location("workflow", workflow_file)
        if spec is None or spec.loader is None:
            raise RuntimeError("Unable to load shared workflow lock module")
        module = importlib.util.module_from_spec(spec)
        sys.modules["workflow"] = module
        spec.loader.exec_module(module)
        _WORKFLOW_MODULES[workflow_file] = module
        return module


def _workflow(repo_root: Optional[Union[str, Path]] = None):
    return _load_workflow(repo_root)


def host_lock_domain_identity(
    *,
    repo_root: Optional[Union[str, Path]] = None,
    lock_dir: Optional[Union[str, Path]] = None,
) -> Dict[str, Any]:
    wf = _workflow(repo_root)
    return wf.lock_domain_identity(lock_dir=lock_dir)


def inspect_host_resources(
    *,
    repo_root: Optional[Union[str, Path]] = None,
    lock_dir: Optional[Union[str, Path]] = None,
) -> Dict[str, Any]:
    """100% read-only sanitized resource availability report (zero JVM, zero mutation)."""
    wf = _workflow(repo_root)
    return wf.inspect_resource_status(lock_dir=lock_dir)


def begin_child_spawn(repo_root: Optional[Union[str, Path]] = None) -> None:
    wf = _workflow(repo_root)
    wf.begin_active_child_spawn()


def end_child_spawn(repo_root: Optional[Union[str, Path]] = None) -> None:
    wf = _workflow(repo_root)
    wf.end_active_child_spawn()


def register_child(pid: int, ctime: Optional[int] = None, repo_root: Optional[Union[str, Path]] = None) -> None:
    wf = _workflow(repo_root)
    wf.register_active_child(pid, ctime)


def unregister_child(pid: int, repo_root: Optional[Union[str, Path]] = None) -> None:
    wf = _workflow(repo_root)
    wf.unregister_active_child(pid)


def get_lock_exceptions(repo_root: Optional[Union[str, Path]] = None):
    wf = _workflow(repo_root)
    return wf.LockTimeoutError, wf.LockCancelledError


def _heavy_resource_names(repo_root: Path) -> List[str]:
    return [
        _workflow(repo_root).HOST_HEAVY_LOCK,
        "build:" + str(repo_root / "Engine"),
        "build:" + str(repo_root / "SimulationTest"),
    ]


@contextmanager
def managed_heavy_resources(
    repo_root: Optional[Union[str, Path]] = None,
    *,
    formal: bool = False,
    wait_seconds: float = 1800.0,
    cancel_check: Optional[Callable[[], bool]] = None,
    lock_dir: Optional[Union[str, Path]] = None,
    expected_domain_id: Optional[str] = None,
):
    """Acquire machine-wide heavy/formal locks, preventing same-process re-entrant deadlock."""
    root = Path(repo_root).resolve() if repo_root is not None else default_repo_root()
    wf = _workflow(root)
    names = _heavy_resource_names(root)
    target_dir = Path(lock_dir).resolve() if lock_dir is not None else wf.resolve_lock_directory()
    normalized_names = [
        wf.HOST_HEAVY_LOCK if n.lower() == wf.HOST_HEAVY_LOCK else os.path.normcase(n)
        for n in names
    ]

    # Only the owning thread can nest calls under its own complete lease.
    with wf._ACTIVE_LEASES_LOCK:
        owner = next((
            lease for lease in reversed(wf._ACTIVE_LEASES)
            if lease.directory == target_dir and lease.pid == os.getpid()
            and lease.owner_thread is threading.current_thread()
            and all(lease.owns_resource(name) for name in normalized_names)
        ), None)
    if owner is not None:
        if expected_domain_id is not None and owner.domain_id != expected_domain_id:
            raise ValueError("Lock domain identity mismatch: peer lock roots are not shared")
        if formal and owner.mode != "formal":
            raise ValueError("Cannot acquire formal exclusive window while holding a functional lease")
        if cancel_check is not None and cancel_check():
            raise wf.LockCancelledError("Resource lock wait cancelled")
        yield owner
        return

    effective_wait = 0.0 if formal else float(wait_seconds)
    with wf.resources(
        names,
        formal=bool(formal),
        wait_seconds=effective_wait,
        cancel_check=cancel_check,
        lock_dir=lock_dir,
        expected_domain_id=expected_domain_id,
    ) as lease:
        yield lease
