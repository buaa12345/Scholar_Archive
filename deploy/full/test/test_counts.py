"""Offline checks using synthetic records and a stubbed MySQL client."""
import io
import json
import sqlite3
import unittest
from contextlib import redirect_stdout
from unittest.mock import patch

import catalog_counts as catalog
from verify import compare_progress


class CatalogCountsTest(unittest.TestCase):
    snapshot = {"records": 3, "asOf": "2026-01-01 10:00:00"}
    checkpoint = {"total": 2, "time": "2026-01-01 10:01:00"}

    def report(self, progress):
        with redirect_stdout(io.StringIO()) as buf:
            compare_progress(progress, self.snapshot)
        return json.loads(buf.getvalue())

    def test_scope_and_estimate(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.execute("CREATE TABLE asap_work(kind TEXT, visible INTEGER, simulated INTEGER)")
        db.executemany("INSERT INTO asap_work VALUES(?,?,?)", [
            ("PAPER", 1, 0), ("PAPER", 1, 0), ("PATENT", 1, 0), ("PROJECT", 1, 0),
            ("AWARD", 1, 0), ("PATENT", 0, 0), ("PROJECT", 1, 1), ("UNKNOWN", 1, 0)])
        for exact in (True, False):
            sql = catalog.grouped_sql(exact)
            rows = db.execute(sql.replace(" FORCE INDEX (ix_summary)", ""))
            rows = list(rows)
            self.assertEqual(len(rows), 4 if exact else 3)
            reply = "2026-01-01 10:02:00\n" + "".join(f"{k}\t{n}\n" for k, n in rows)
            with patch("catalog_counts.subprocess.check_output", return_value=reply) as mysql:
                counts = catalog.count_records(None if exact else self.checkpoint)
            statement = mysql.call_args.args[0][-1]
            self.assertIn("WITH CONSISTENT SNAPSHOT, READ ONLY", statement)
            self.assertIn(sql, statement)
            self.assertEqual(counts["byType"], {"PAPER": 2, "PATENT": 1, "PROJECT": 1, "AWARD": 1})
            self.assertEqual(counts["total"], 5)
            report = self.report(counts)
            self.assertEqual(report["counterDifference"], 2 if exact else None)
            self.assertEqual(report["timestampDifferenceSeconds"], 120)
        self.assertIsNone(self.report(self.checkpoint)["counterDifference"])

    def test_missing_types_and_rejected_counts(self):
        with patch("catalog_counts.subprocess.check_output", return_value="2026-01-01 10:02:00\nPAPER\t0\nPATENT\t0\nPROJECT\t0\nAWARD\t1\n"):
            summary = catalog.count_records()
        self.assertEqual(summary["byType"], {"PAPER": 0, "PATENT": 0, "PROJECT": 0, "AWARD": 1})
        self.assertEqual(self.report(summary)["counterDifference"], -2)
        with self.assertRaises(SystemExit):
            self.report(dict(summary, total=5))
        with self.assertRaises(ValueError):
            catalog.count_records(summary)
        with patch("catalog_counts.subprocess.check_output", return_value="2026-01-01 10:02:00\nPAPER\t2\n"):
            with self.assertRaises(ValueError):
                catalog.count_records(self.checkpoint)
            with self.assertRaises(ValueError):
                catalog.count_records()
