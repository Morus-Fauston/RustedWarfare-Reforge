"""Pure standard-library Python client for RustedWarfare-Reforge :Engine:research (RWRE-Bench v1)."""

from .client import (
    FlatBufferView,
    RwreResearchClient,
    RwreWorkerError,
    attach_jpype_env,
    resolve_worker_classpath,
)
from .locks import (
    host_lock_domain_identity,
    inspect_host_resources,
    managed_heavy_resources,
)


def __getattr__(name):
    # Keep package exports without preloading executable modules under python -m.
    if name in {"INDEX_FORMAT", "INDEX_SCHEMA_VERSION", "dump_snapshot",
                "paired_summary", "query_summary", "rebuild_index", "rebuild_tournament", "query_tournament"}:
        from . import index
        return getattr(index, name)
    if name in {"OutputDirectoryLockedError", "read_resources", "read_status", "request_cancel", "run_task"}:
        from . import batch
        return getattr(batch, name)
    raise AttributeError(name)


__all__ = [
    "FlatBufferView",
    "INDEX_FORMAT",
    "INDEX_SCHEMA_VERSION",
    "OutputDirectoryLockedError",
    "RwreResearchClient",
    "RwreWorkerError",
    "attach_jpype_env",
    "dump_snapshot",
    "host_lock_domain_identity",
    "inspect_host_resources",
    "managed_heavy_resources",
    "paired_summary",
    "query_summary",
    "query_tournament",
    "rebuild_tournament",
    "read_resources",
    "read_status",
    "rebuild_index",
    "request_cancel",
    "resolve_worker_classpath",
    "run_task",
]
