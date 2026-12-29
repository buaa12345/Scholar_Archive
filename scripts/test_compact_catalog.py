"""No networking. Files and receipts in this test are synthetic and isolated."""
import gzip
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import compact_catalog as queue
import catalog_receipt


class CompactTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.work = self.base / "queue"
        self.pilot = self.base / "prior.sha256"
        self.pilot.write_text(queue.digest(b"PATENT\tknown"), encoding="ascii")
        self.fields = queue.DEFAULT_RULES.with_name("catalog-fields.json")
        self.input = self.base / "input.jsonl.gz"

    def row(self, i):
        return dict(type="PATENT", sourceIdentifier=str(i), title="Synthetic", year=2024,
                    patent=dict(jurisdiction="TW", publicationNumber=str(i)), authors=["Test fixture"],
                    subjectCode="G06F", source=dict(name="Test", recordUrl="https://example.org/"),
                    isSimulated=False)

    def submit(self, rows, page="p1"):
        with gzip.open(self.input, "wb") as out:
            for row in rows:
                out.write(queue.encode(row) + b"\n")
        return queue.prepare(self.work, page, self.input, self.fields, queue.DEFAULT_RULES, self.pilot, 128)

    def receipt(self, info):
        return dict(page=info["page"], manifestSHA256=info["manifestSHA256"],
                    tasks=[dict(status="SUCCEEDED", sourceId=p["sourceId"], checksum=p["sha256"], taskId="test",
                                insertedCount=p["rows"], acceptedCount=p["rows"], indexedCount=p["rows"],
                                processedCount=p["rows"], failedCount=0, quarantinedCount=0) for p in info["parts"]])

    def test_plan(self):
        snap = dict(time="test", scope="PUBLIC_REAL", total=13601117,
                    byType=dict(PAPER=13600898, PATENT=100, PROJECT=100, AWARD=19))
        self.assertEqual(queue.plan(snap)["remaining"], 7999781)
        self.assertEqual(queue.plan(snap)["minimumPages"], 1600)
        with self.assertRaises(ValueError):
            queue.plan(dict(snap, scope="CHECKPOINT_ESTIMATE"))

    def test_pending_and_replay(self):
        info = self.submit([self.row(1), self.row(1)])
        self.assertEqual(info["counts"], {"READY": 1, "REPLAY": 1})
        with self.assertRaises(ValueError):
            self.submit([self.row(2)], "p2")
        self.assertEqual(queue.status(self.work)["pending"], info)
        receipt = self.receipt(info)
        for change in (dict(status="RUNNING"), dict(acceptedCount=0), dict(indexedCount=0),
                       dict(checksum="wrong"), dict(sourceId="unknown"), dict(quarantinedCount=1)):
            with self.assertRaises(ValueError):
                queue.release(self.work, dict(receipt, tasks=[dict(receipt["tasks"][0], **change)]))
        queue.release(self.work, receipt)
        self.assertTrue(self.input.exists())
        self.assertFalse((self.work / "pending").exists())
        self.assertEqual(queue.status(self.work)["completedPages"], 1)
        with self.assertRaises(ValueError):
            self.submit([self.row(2)])
        with self.assertRaises(ValueError):
            self.submit([self.row(1), self.row(1)], "p3")

    def test_review_and_pilot(self):
        batch = self.submit([self.row("known"), self.row(2), dict(self.row(2), title="changed")])
        self.assertEqual(batch["counts"], {"PRIOR_BINDING": 1, "SOURCE_CONFLICT": 2})
        with self.assertRaises(ValueError):
            queue.release(self.work, self.receipt(batch))
        root = self.base / "archive"
        queue.release(self.work, self.receipt(batch), root)
        self.assertTrue((root / batch["manifestSHA256"] / "review.jsonl").exists())

    def test_input_and_free_space_limits(self):
        with patch("compact_catalog.shutil.disk_usage", return_value=SimpleNamespace(free=100)):
            with self.assertRaisesRegex(ValueError, "Insufficient"):
                self.submit([self.row(1)])
        with self.assertRaisesRegex(ValueError, "5000"):
            self.submit([self.row(1)] * 5001)
        with self.assertRaisesRegex(ValueError, "8 MiB"):
            self.submit([dict(self.row(1), title="a"*900000)] * 10)
        with self.assertRaisesRegex(ValueError, "one type"):
            self.submit([self.row(1), dict(self.row(2), type="PROJECT")])
        self.assertFalse((self.work / "pending").exists())

    def test_altered_file_kept(self):
        batch = self.submit([self.row(1)])
        part = self.work / "pending" / batch["parts"][0]["file"]
        part.write_bytes(b"[]")
        with self.assertRaises(ValueError):
            queue.release(self.work, self.receipt(batch))
        self.assertTrue(part.exists())
        self.assertEqual(queue.status(self.work)["completedPages"], 0)

    def test_restart_interrupted_cleanup(self):
        batch = self.submit([self.row(1)])
        receipt = self.receipt(batch)
        with patch.object(Path, "unlink", side_effect=OSError("interrupted")):
            with self.assertRaises(OSError):
                queue.release(self.work, receipt)
        queue.release(self.work, receipt)
        self.assertEqual(queue.status(self.work)["lastCompleted"], "p1")

    def test_receipt_export_is_scoped(self):
        info = self.submit([self.row(1)])
        manifest = self.work / "pending" / "manifest.json"
        expected = self.receipt(info)
        task = dict(expected["tasks"][0], taskId="T-test")
        with patch("catalog_receipt.subprocess.check_output", return_value=json.dumps(task)) as mysql:
            with self.assertRaises(ValueError):
                catalog_receipt.export(manifest, ["invalid input"])
            mysql.assert_not_called()
            exported = catalog_receipt.export(manifest, ["T-test"])
            self.assertIn("START TRANSACTION READ ONLY", mysql.call_args.args[0][-1])
            self.assertIn("t.id='T-test'", mysql.call_args.args[0][-1])
            queue.release(self.work, exported)
