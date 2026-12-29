"""Synthetic metadata only. The preparation tool never contacts the production database."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from prepare_catalog import DEFAULT_RULES, prepare


class PreparationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.fields = json.loads(DEFAULT_RULES.with_name("catalog-fields.json").read_bytes())
        self.award = dict(type="AWARD", sourceIdentifier="example-1", title="Test award", year=2025,
                          authors=[{"name": "Synthetic contributor"}], isSimulated=False, fields=["F-OTHER"],
                          source={"name": "Example", "recordUrl": "https://example.org/"},
                          award={"awardName": "TWAS Prize in Chemical Sciences",
                                 "awardingBody": "The World Academy of Sciences (TWAS)"})

    def prepare_rows(self, rows, rules=DEFAULT_RULES):
        path = self.root / "mapped.jsonl"
        path.write_bytes(b"".join(json.dumps(row).encode() + b"\n" for row in rows))
        dest = self.root / "prepared"
        summary = prepare(path, dest, rules, self.fields, 1)
        self.assertEqual(json.loads((dest / "manifest.json").read_bytes()), summary)
        self.assertEqual(len(rows), sum(summary["counts"].values()))
        ready = []
        for part in summary["parts"]:
            data = (dest / part["file"]).read_bytes()
            self.assertEqual(hashlib.sha256(data).hexdigest(), part["sha256"])
            self.assertEqual(part["rows"], 1)
            ready.extend(json.loads(data))
        return summary, ready

    def test_exact_subjects(self):
        rows = []
        for n, name in enumerate(["Chemical Sciences", "Agricultural Sciences", "Earth Sciences"]):
            rows.append(dict(self.award, sourceIdentifier=f"awards-{n}",
                             award=dict(self.award["award"], awardName="TWAS Prize in " + name)))
        rows.append(dict(self.award, sourceIdentifier="preserved", fields=["F0701"]))
        rows.append(dict(self.award, type="PATENT", sourceIdentifier="patent", subjectCode="G06F",
                         patent={"jurisdiction": "TW", "publicationNumber": "001"}))
        rows.append(dict(self.award, type="PROJECT", sourceIdentifier="project", subjectCode="Physics",
                         project={"fundingSource": "National Science Foundation", "projectNumber": "001"}))
        summary, ready = self.prepare_rows(rows + [rows[0]])
        self.assertEqual(summary["counts"], {"READY": 6, "REPLAY": 1})
        self.assertEqual(summary["mapped"], 5)
        by_id = {r["sourceIdentifier"]: r for r in ready}
        self.assertEqual({k: r["fields"][0] for k, r in by_id.items()}, {
            "awards-0": "F0703", "awards-1": "F09", "awards-2": "F07",
            "preserved": "F0701", "patent": "F0812", "project": "F0702"})
        self.assertNotIn("awardNumber", by_id["awards-0"]["award"])
        self.assertEqual(by_id["project"]["project"]["projectNumber"], "001")

    def test_late_conflict_holds_both_sides(self):
        grant = dict(self.award, type="PROJECT", subjectCode="Chemistry",
                     project={"fundingSource": "National Science Foundation", "projectNumber": "0001"})
        other = dict(grant, sourceIdentifier="different", project=dict(grant["project"], projectNumber="00 01"))
        summary, ready = self.prepare_rows([self.award, grant, self.award, other, dict(self.award, title="Changed")])
        self.assertEqual(summary["counts"], {"REPLAY": 1, "NUMBER_CONFLICT": 2, "SOURCE_CONFLICT": 2})
        self.assertEqual(ready, [])

    def test_new_subject_group_and_invalid_input(self):
        row = dict(self.award, award=dict(self.award["award"], awardingBody="Other issuer"))
        summary, ready = self.prepare_rows([row, dict(row, sourceIdentifier="second"),
                                            dict(row, isSimulated=True, sourceIdentifier="sample"),
                                            dict(row, fields=["unknown"], sourceIdentifier="unknown")])
        self.assertEqual(ready, [])
        self.assertEqual(summary["counts"], {"UNMAPPED_SUBJECT": 2, "SOURCE": 1, "FIELD_ID": 1})
        groups = (self.root / "prepared" / "review-groups.jsonl").read_text(encoding="utf-8")
        self.assertEqual(json.loads(groups.splitlines()[0])["rows"], 2)
        self.assertNotIn("Synthetic contributor", groups)

    def test_older_taxonomy_holds_only_unsupported_rows(self):
        self.fields.remove("F0703")
        summary, ready = self.prepare_rows([self.award, dict(self.award, sourceIdentifier="known", fields=["F07"])])
        self.assertEqual(summary["counts"], {"MISSING_FIELD": 1, "READY": 1})
        self.assertEqual(ready[0]["sourceIdentifier"], "known")

    def test_invalid_row_has_no_manifest(self):
        with self.assertRaises(ValueError):
            self.prepare_rows([self.award, {"type": "unknown"}])
        self.assertFalse((self.root / "prepared" / "manifest.json").exists())
