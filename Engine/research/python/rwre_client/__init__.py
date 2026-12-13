"""Pure standard-library Python client for RustedWarfare-Reforge :Engine:research (RWRE-Bench v1)."""

from .batch import (
    OutputDirectoryLockedError,
    read_resources,
    read_status,
    request_cancel,
    run_task,
)
from .client import (
    FlatBufferView,
    RwreResearchClient,
    RwreWorkerError,
    attach_jpype_env,
    resolve_worker_classpath,
)
from .index import (
    INDEX_FORMAT,
    INDEX_SCHEMA_VERSION,
    dump_snapshot,
    paired_summary,
    query_summary,
    rebuild_index,
)
from .locks import (
    host_lock_domain_identity,
    inspect_host_resources,
    managed_heavy_resources,
)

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
    "read_resources",
    "read_status",
    "rebuild_index",
    "request_cancel",
    "resolve_worker_classpath",
    "run_task",
]
