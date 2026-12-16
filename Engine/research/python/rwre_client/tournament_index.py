"""Atomic publication and read-only reduction of scheduled tournament assignments."""
import json
import os
from pathlib import Path
import sqlite3
import tempfile

from . import ledgers, paired

INDEX_SCHEMA_VERSION = 2
FORMAT = "rwre-tournament/1"


def check_metadata(conn, expected):
    meta = dict(conn.execute("SELECT key, value FROM meta"))
    if meta.get("format") != expected or meta.get("schema_version") != str(INDEX_SCHEMA_VERSION):
        raise ValueError("Incompatible index, rebuild from original inputs")
    return meta


def _report(conn, build, engine_version=None, git_sha=None, map_id=None, config=None):
    pairs = conn.execute("""
        SELECT map_id, seed, config_a, config_b, f.result_json, r.result_json,
               f.attempts, f.failed_attempts, r.attempts, r.failed_attempts
        FROM matches f JOIN matches r USING (map_id, seed, config_a, config_b)
        WHERE f.reversed=0 AND r.reversed=1
          AND (:ver IS NULL OR f.engine_version=:ver)
          AND (:sha IS NULL OR f.git_sha=:sha)
          AND (:map IS NULL OR map_id=:map)
          AND (:cfg IS NULL OR :cfg IN (config_a, config_b))
        ORDER BY 1,2,3,4
    """, dict(ver=engine_version, sha=git_sha.lower() if git_sha is not None else None, map=map_id, cfg=config))
    return paired._tournament_summary(build, (
        (m, s, a, b, json.loads(f) if f else None, json.loads(r) if r else None, (n, nf), (k, kf))
        for m, s, a, b, f, r, n, nf, k, kf in pairs
    ))


def query_tournament(db_path, *, engine_version=None, git_sha=None, map_id=None, config=None):
    """Filter by either configuration without breaking the seat pairing."""
    conn = sqlite3.connect(Path(db_path).resolve().as_uri() + "?mode=ro", uri=True)
    try:
        meta = check_metadata(conn, FORMAT)
        build = ledgers.manifest_identity(dict(engineVersion=meta.get("engine_version"), gitSha=meta.get("git_sha")))
        if conn.execute("SELECT 1 FROM matches WHERE engine_version<>? OR git_sha<>? LIMIT 1", build).fetchone():
            raise ValueError("Mixed tournament builds, rebuild from original inputs")
        if conn.execute("""
                SELECT 1 FROM matches GROUP BY map_id, seed, config_a, config_b
                HAVING count(*)<>2 OR min(reversed)<>0 OR max(reversed)<>1 LIMIT 1
        """).fetchone():
            raise ValueError("Corrupt schedule, rebuild from original inputs")
        return _report(conn, build, engine_version, git_sha, map_id, config)
    except sqlite3.DatabaseError as exc:
        raise ValueError("Invalid tournament database, rebuild from original inputs") from exc
    finally:
        conn.close()


def rebuild_tournament(roots, db_path):
    """Atomically rebuild a side-swap database and join its two assignments in SQL."""
    roots = [Path(root).resolve() for root in roots]
    target = Path(db_path).resolve()
    if any(target == root or root in target.parents for root in roots):
        raise ValueError("Tournament index must be outside input reports")
    build, slots, attempts = ledgers.read_slots(roots)
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, name = tempfile.mkstemp(dir=target.parent, prefix=".rwre-tournament-")
    os.close(fd)
    try:
        conn = sqlite3.connect(name)
        try:
            conn.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            conn.executemany("INSERT INTO meta VALUES (?, ?)", [
                ("format", FORMAT), ("schema_version", str(INDEX_SCHEMA_VERSION)),
                ("engine_version", build[0]), ("git_sha", build[1]),
            ])
            conn.execute("""CREATE TABLE matches (
                map_id TEXT, seed INTEGER, config_a TEXT, config_b TEXT, reversed INTEGER,
                engine_version TEXT NOT NULL, git_sha TEXT NOT NULL, result_json TEXT,
                attempts INTEGER NOT NULL, failed_attempts INTEGER NOT NULL,
                PRIMARY KEY (map_id, seed, config_a, config_b, reversed))""")
            conn.executemany("INSERT INTO matches VALUES (?,?,?,?,?,?,?,?,?,?)", (
                (*key, *build, json.dumps(value, sort_keys=True) if value is not None else None, *attempts[key])
                for key, value in sorted(slots.items())
            ))
            conn.commit()
            report = _report(conn, build)
        finally:
            conn.close()
        os.replace(name, target)
        return report
    finally:
        Path(name).unlink(missing_ok=True)
