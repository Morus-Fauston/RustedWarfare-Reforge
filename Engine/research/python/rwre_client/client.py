"""Zero-native-dependency Python JSONL client & optional JPype helper for ResearchWorkerDaemon.

Design invariants (ADR-024 / ENG-P027-009):
- Uses 100% Python standard library (`subprocess`, `json`, `pathlib`, `threading`, `collections`, `atexit`).
- Continuously drains child `stderr` in a bounded daemon thread to prevent OS pipe buffer deadlocks.
- Guarantees zero zombie JVM worker processes & zero `atexit` reference leaks via context manager,
  idempotent `close()` with `atexit.unregister`, decoupled `shutdown` vs process reaping, and
  EOF-driven daemon shutdown.
- Provides `FlatBufferView` validation matching Kotlin `FlatObservationBuffer` (`FloatArray`,
  `IntArray`, `DoubleArray`) and an optional `attach_jpype_env` zero-copy helper when JPype/NumPy
  are installed in the caller's environment.
"""

from __future__ import annotations

import atexit
from collections import deque
from dataclasses import dataclass
import json
import os
from pathlib import Path
import subprocess
import threading
from typing import Any, Deque, Dict, List, Optional, Sequence, Union

from . import locks


WORKER_MAIN_CLASS = "com.rustedwarfare.reforge.research.ResearchWorkerDaemon"


class RwreWorkerError(RuntimeError):
    """Raised when the JSONL worker returns ok=false or terminates unexpectedly."""


@dataclass(frozen=True)
class FlatBufferView:
    """Validated Python view matching Kotlin `FlatObservationBuffer` primitive layout."""

    step_index: int
    simulation_time: float
    player_credits: float
    unit_count: int
    unit_stride: int
    map_width_tiles: int
    map_height_tiles: int
    unit_ids: List[str]
    unit_type_ids: List[str]
    unit_features: List[float]
    terrain_knowledge: List[int]
    scalar_metrics: List[float]

    @classmethod
    def from_dict(cls, payload: Dict[str, Any]) -> "FlatBufferView":
        view = cls(
            step_index=int(payload["stepIndex"]),
            simulation_time=float(payload["simulationTime"]),
            player_credits=float(payload["playerCredits"]),
            unit_count=int(payload["unitCount"]),
            unit_stride=int(payload["unitStride"]),
            map_width_tiles=int(payload["mapWidthTiles"]),
            map_height_tiles=int(payload["mapHeightTiles"]),
            unit_ids=list(payload["unitIds"]),
            unit_type_ids=list(payload["unitTypeIds"]),
            unit_features=[float(v) for v in payload["unitFeatures"]],
            terrain_knowledge=[int(v) for v in payload["terrainKnowledge"]],
            scalar_metrics=[float(v) for v in payload["scalarMetrics"]],
        )
        view.validate_shapes()
        return view

    def validate_shapes(self) -> None:
        if len(self.unit_ids) != self.unit_count or len(self.unit_type_ids) != self.unit_count:
            raise ValueError(
                f"unit_ids/unit_type_ids length mismatch: expected {self.unit_count}, "
                f"got {len(self.unit_ids)}/{len(self.unit_type_ids)}"
            )
        expected_features = self.unit_count * self.unit_stride
        if len(self.unit_features) != expected_features:
            raise ValueError(
                f"unitFeatures length mismatch: expected {expected_features}, got {len(self.unit_features)}"
            )
        expected_cells = self.map_width_tiles * self.map_height_tiles
        if len(self.terrain_knowledge) != expected_cells:
            raise ValueError(
                f"terrainKnowledge length mismatch: expected {expected_cells}, got {len(self.terrain_knowledge)}"
            )
        if len(self.scalar_metrics) != 8:
            raise ValueError(f"scalarMetrics length mismatch: expected 8, got {len(self.scalar_metrics)}")


def _default_repo_root() -> Path:
    # Engine/research/python/rwre_client/client.py -> parents[4] is repo root
    return Path(__file__).resolve().parents[4]


def resolve_worker_classpath(
    repo_root: Optional[Union[str, Path]] = None,
    auto_build: bool = True,
) -> str:
    """Resolves the `:Engine:research` runtime classpath, building it via Gradle if missing."""
    root = Path(repo_root).resolve() if repo_root is not None else _default_repo_root()
    cp_file = root / "Engine" / "research" / "build" / "research-worker.classpath"
    if not cp_file.is_file():
        if not auto_build:
            raise FileNotFoundError(
                f"Worker classpath file not found at {cp_file}. "
                "Run './Engine/gradlew -p Engine :research:writeWorkerClasspath' first."
            )
        wrapper = (
            [str(root / "Engine" / "gradlew.bat")]
            if os.name == "nt"
            else ["sh", str(root / "Engine" / "gradlew")]
        )
        cmd = [*wrapper, "-p", str(root / "Engine"), ":research:writeWorkerClasspath"]
        locks.begin_child_spawn(root)
        build_proc: Optional[subprocess.Popen[str]] = None
        registered_pid: Optional[int] = None
        try:
            build_proc = subprocess.Popen(
                cmd,
                cwd=str(root),
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
        except OSError:
            locks.end_child_spawn(root)
            raise
        registered_pid = build_proc.pid
        locks.register_child(registered_pid, repo_root=root)
        locks.end_child_spawn(root)
        try:
            stdout, stderr = build_proc.communicate()
            returncode = build_proc.returncode
        finally:
            if registered_pid is not None and build_proc is not None and build_proc.poll() is not None:
                locks.unregister_child(registered_pid, repo_root=root)
        if returncode != 0 or not cp_file.is_file():
            raise RwreWorkerError(
                f"Failed to materialize :research worker classpath (exit={returncode}):\n"
                f"{stdout}\n{stderr}"
            )
    return cp_file.read_text(encoding="utf-8").strip()


class RwreResearchClient:
    """Persistent stdin/stdout JSONL client for `ResearchWorkerDaemon`."""

    def __init__(
        self,
        repo_root: Optional[Union[str, Path]] = None,
        classpath: Optional[str] = None,
        java_bin: str = "java",
        jvm_args: Sequence[str] = ("-Xmx512m",),
        auto_build: bool = True,
        *,
        samples: bool = False,
        sample_output: Optional[Path] = None,
    ) -> None:
        self._repo_root = Path(repo_root).resolve() if repo_root is not None else _default_repo_root()
        self._classpath = classpath or resolve_worker_classpath(self._repo_root, auto_build=auto_build)
        cmd = [java_bin, *jvm_args, "-cp", self._classpath, WORKER_MAIN_CLASS]
        self.sample_output = sample_output
        if sample_output is not None and not samples:
            raise ValueError("sample_output requires samples mode")
        if samples:
            cmd.append("--samples")
            if sample_output is not None:
                cmd.append(str(sample_output.resolve()))
        locks.begin_child_spawn(self._repo_root)
        self._registered_child_pid: Optional[int] = None
        try:
            self._proc: Optional[subprocess.Popen[str]] = subprocess.Popen(
                cmd,
                cwd=str(self._repo_root),
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                encoding="utf-8",
                bufsize=1,
            )
        except OSError:
            locks.end_child_spawn(self._repo_root)
            raise
        self._registered_child_pid = self._proc.pid
        locks.register_child(self._registered_child_pid, repo_root=self._repo_root)
        locks.end_child_spawn(self._repo_root)
        self._closed = False
        self._stderr_lines: Deque[str] = deque(maxlen=128)
        self._stderr_lock = threading.Lock()
        self._stderr_thread = threading.Thread(
            target=self._drain_stderr,
            name="rwre-stderr-drain",
            daemon=True,
        )
        self._stderr_thread.start()
        atexit.register(self.close)

    def _drain_stderr(self) -> None:
        proc = self._proc
        if proc is None or proc.stderr is None:
            return
        try:
            for line in proc.stderr:
                with self._stderr_lock:
                    self._stderr_lines.append(line.rstrip("\r\n"))
        except (OSError, ValueError):
            pass

    def stderr_tail(self) -> str:
        with self._stderr_lock:
            return "\n".join(self._stderr_lines)

    @property
    def process(self) -> Optional[subprocess.Popen[str]]:
        return self._proc

    @property
    def is_running(self) -> bool:
        return self._proc is not None and self._proc.poll() is None

    def __enter__(self) -> "RwreResearchClient":
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close()

    def _request(self, payload: Dict[str, Any]) -> Dict[str, Any]:
        if self._closed or self._proc is None:
            raise RwreWorkerError("RwreResearchClient is closed")
        proc = self._proc
        assert proc.stdin is not None and proc.stdout is not None
        if proc.poll() is not None:
            raise RwreWorkerError(
                f"ResearchWorkerDaemon exited prematurely (code={proc.returncode}): {self.stderr_tail()}"
            )
        encoded = json.dumps(payload, separators=(",", ":"), ensure_ascii=False, allow_nan=False)
        try:
            proc.stdin.write(encoded + "\n")
            proc.stdin.flush()
        except (OSError, ValueError) as exc:
            raise RwreWorkerError(
                f"Failed writing to ResearchWorkerDaemon stdin ({exc}): {self.stderr_tail()}"
            ) from exc

        try:
            raw_resp = proc.stdout.readline()
        except (OSError, ValueError) as exc:
            raise RwreWorkerError(
                f"Failed reading from ResearchWorkerDaemon stdout ({exc}): {self.stderr_tail()}"
            ) from exc

        if not raw_resp:
            raise RwreWorkerError(
                f"ResearchWorkerDaemon closed stdout unexpectedly (code={proc.poll()}): {self.stderr_tail()}"
            )
        resp = json.loads(raw_resp)
        if not resp.get("ok", False):
            raise RwreWorkerError(
                f"{resp.get('errorCode', 'error')}: {resp.get('errorMessage', 'unknown error')}"
            )
        return resp

    def sample(self, *, scene: str, configuration: str, seed: int, steps: int, round: int) -> Dict[str, Any]:
        """Describe a built-in host sample, or execute it if started with a new output path."""
        return self._request({"op": "sample", "scene": scene, "configuration": configuration,
                              "seed": seed, "steps": steps, "round": round})

    def ping(self) -> Dict[str, Any]:
        return self._request({"op": "ping"})

    def list_scenarios(self) -> Dict[str, Any]:
        return self._request({"op": "list_scenarios"})

    def reset(
        self,
        scenario_id: str,
        seed: int = 101,
        opponent: Optional[str] = None,
        agent_player_id: str = "p1",
        max_steps: Optional[int] = None,
        include_flat: bool = False,
        config: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        req: Dict[str, Any] = {
            "op": "reset",
            "scenarioId": scenario_id,
            "seed": int(seed),
            "agentPlayerId": agent_player_id,
            "includeFlat": bool(include_flat),
        }
        if opponent is not None:
            req["opponent"] = opponent
        if max_steps is not None:
            req["maxSteps"] = int(max_steps)
        if config is not None:
            req["config"] = config
        return self._request(req)

    def step(
        self,
        frame_skip: int = 1,
        actions: Optional[Sequence[Dict[str, Any]]] = None,
        include_flat: Optional[bool] = None,
    ) -> Dict[str, Any]:
        req: Dict[str, Any] = {
            "op": "step",
            "frameSkip": int(frame_skip),
            "actions": list(actions) if actions else [],
        }
        if include_flat is not None:
            req["includeFlat"] = bool(include_flat)
        return self._request(req)

    def batch_eval(
        self,
        scenario_id: str,
        seeds: Sequence[int],
        steps: int = 120,
        frame_skip: int = 10,
        opponent: Optional[str] = None,
        config: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        req: Dict[str, Any] = {
            "op": "batch_eval",
            "scenarioId": scenario_id,
            "seeds": [int(s) for s in seeds],
            "steps": int(steps),
            "frameSkip": int(frame_skip),
        }
        if opponent is not None:
            req["opponent"] = opponent
        if config is not None:
            req["config"] = config
        return self._request(req)

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        atexit.unregister(self.close)
        proc = self._proc
        if proc is None:
            return
        try:
            # Step 1: Best-effort polite shutdown over stdin (tolerating already-closed stdin).
            if proc.stdin is not None and not proc.stdin.closed:
                if proc.poll() is None:
                    try:
                        proc.stdin.write('{"op":"shutdown"}\n')
                        proc.stdin.flush()
                    except (OSError, ValueError):
                        pass
                try:
                    proc.stdin.close()
                except (OSError, ValueError):
                    pass

            # Step 2: Unconditionally reap child process (wait -> terminate -> kill).
            if proc.poll() is None:
                try:
                    proc.wait(timeout=5.0)
                except subprocess.TimeoutExpired:
                    proc.terminate()
                    try:
                        proc.wait(timeout=3.0)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        proc.wait(timeout=3.0)
            else:
                try:
                    proc.wait(timeout=1.0)
                except subprocess.TimeoutExpired:
                    pass
        finally:
            if self._registered_child_pid is not None and (proc is None or proc.poll() is not None):
                try:
                    locks.unregister_child(self._registered_child_pid, repo_root=self._repo_root)
                except Exception:
                    pass
                self._registered_child_pid = None
            for stream in (proc.stdin, proc.stdout, proc.stderr):
                if stream is not None and not stream.closed:
                    try:
                        stream.close()
                    except (OSError, ValueError):
                        pass
            if self._stderr_thread.is_alive():
                self._stderr_thread.join(timeout=1.0)


def attach_jpype_env(repo_root: Optional[Union[str, Path]] = None) -> Any:
    """Optional in-process zero-copy JPype bridge returning a live Kotlin `ResearchEnvironment`.

    Requires `jpype1` (and optionally `numpy`) to be installed by the caller. Primitive arrays
    exposed on `env.currentFlatObservation()` (`unitFeatures: FloatArray`,
    `terrainKnowledge: IntArray`, `scalarMetrics: DoubleArray`) map directly into `numpy.ndarray`
    without per-element boxing.
    """
    try:
        import jpype  # type: ignore[import-not-found]
    except ImportError as exc:  # pragma: no cover - optional dependency path
        raise ImportError(
            "JPype1 is optional and not installed. Use RwreResearchClient (pure stdlib JSONL) "
            "or install jpype1 to enable in-process zero-copy buffers."
        ) from exc

    cp = resolve_worker_classpath(repo_root=repo_root, auto_build=True)
    if not jpype.isJVMStarted():
        jpype.startJVM(classpath=cp.split(os.pathsep))
    env_cls = jpype.JClass("com.rustedwarfare.reforge.research.ResearchEnvironment")
    return env_cls()
