"""Pure standard-library Python client for RustedWarfare-Reforge :Engine:research (RWRE-Bench v1)."""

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

__all__ = [
    "FlatBufferView",
    "INDEX_FORMAT",
    "INDEX_SCHEMA_VERSION",
    "RwreResearchClient",
    "RwreWorkerError",
    "attach_jpype_env",
    "dump_snapshot",
    "paired_summary",
    "query_summary",
    "rebuild_index",
    "resolve_worker_classpath",
]
