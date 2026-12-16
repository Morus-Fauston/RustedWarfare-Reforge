"""Read-only archive guards for obsolete, mislabelled and invalid build identities."""
from pathlib import Path
import sqlite3
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from rwre_client import index, ledgers, query_tournament


class ArchiveSchemaTest(unittest.TestCase):
    def test_wrong_format_or_schema_never_upgrades_on_read(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / "legacy.db"
            for fmt, version in (("rwre-index/1", "1"), ("rwre-tournament/1", "1"), ("unknown", "2")):
                conn = sqlite3.connect(db)
                try:
                    conn.executescript("DROP TABLE IF EXISTS meta; CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);")
                    conn.executemany("INSERT INTO meta VALUES (?,?)", [("format", fmt), ("schema_version", version)])
                    conn.commit()
                finally:
                    conn.close()
                original = db.read_bytes()
                for query in (query_tournament, index.query_summary, index.dump_snapshot):
                    with self.assertRaisesRegex(ValueError, "rebuild"):
                        query(db)
                    self.assertEqual(original, db.read_bytes())

    def test_identity_rejects_lifecycle_labels_and_normalizes_full_commit(self):
        valid = dict(engineVersion="v1.0.0-mod", gitSha="AB" * 20)
        self.assertEqual(("v1.0.0-mod", "ab" * 20), ledgers.manifest_identity(valid))
        for bad in (None, [], {}, dict(valid, gitSha="abcdef00"), dict(valid, engineVersion="1.0"),
                    dict(valid, engineVersion="release"), dict(valid, engineVersion="v1.0.0\n")):
            with self.assertRaises(ValueError):
                ledgers.manifest_identity(bad)


if __name__ == "__main__":
    unittest.main()
