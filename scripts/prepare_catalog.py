"""Offline preparation of authorized, already mapped non-paper metadata."""
import argparse
from collections import Counter
import hashlib
from io import BytesIO
import json
from pathlib import Path
import sqlite3
import tempfile
import unicodedata
from urllib.parse import urlsplit

DEFAULT_RULES = Path(__file__).with_name("catalog-subjects.json")
TYPES = {
    "PATENT": ("jurisdiction", "publicationNumber"),
    "PROJECT": ("fundingSource", "projectNumber"),
    "AWARD": ("awardingBody", "awardNumber"),
}
MAX_PART = 16 * 1024 * 1024
MAX_ROW = 1024 * 1024


def encode(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True, allow_nan=False).encode()


def text(value):
    return " ".join(unicodedata.normalize("NFKC", value).lower().split()) if isinstance(value, str) else ""


def distinct_keys(items):
    result = {}
    for key, value in items:
        if key in result:
            raise ValueError("Duplicate JSON key")
        result[key] = value
    return result


def parse_rules(data):
    mappings = {}
    for kind, sources in json.loads(data, object_pairs_hook=distinct_keys).items():
        for issuer, subjects in sources.items():
            for subject, field in subjects.items():
                key = (kind, text(issuer), text(subject))
                if kind not in TYPES or not all(key) or key in mappings or not text(field) or field == "F-OTHER":
                    raise ValueError(f"Invalid rule for {key}")
                mappings[key] = field
    return mappings


def inspect(row, mappings, fields):
    kind = row.get("type")
    if not isinstance(kind, str) or kind not in TYPES:
        raise ValueError("Unsupported type")
    typed = row.get(kind.lower())
    if not isinstance(typed, dict):
        typed = {}
    issuer_key, number_key = TYPES[kind]
    issuer = text(typed.get(issuer_key))
    number = typed.get(number_key)
    if kind == "PATENT" and number is None:
        number = typed.get("patentNumber")
    identifier = "".join(text(number).split())
    # Keep the source id case-sensitive, as in the application binding.
    external = row.get("sourceIdentifier")
    external = external.strip() if isinstance(external, str) else ""
    strong = encode([issuer, identifier]) if issuer and identifier else None
    subject = text(row.get("subjectCode") if kind != "AWARD" else typed.get("awardName"))
    authors, source = row.get("authors"), row.get("source")
    reason = ""
    mapped = False
    if not external or len(external.encode("utf-16-le")) > 480 or any(c in external for c in "<>\r\n\t") or "  " in external:
        reason = "SOURCE_ID"
    elif not issuer or len(issuer) > 200 or not identifier and (kind != "AWARD" or number is not None):
        reason = "IDENTIFIER"
    elif (row.get("isSimulated") is not False or not isinstance(source, dict)
          or not text(source.get("name")) or source.get("name") == "课程模拟数据"):
        reason = "SOURCE"
    elif not text(row.get("title")) or not isinstance(authors, list) or not authors or not all(
        text(person.get("name") if isinstance(person, dict) else person) for person in authors
    ):
        reason = "METADATA"
    elif type(row.get("year")) is not int or not 1000 <= row["year"] <= 2100:
        reason = "YEAR"
    else:
        try:
            link = urlsplit(source.get("recordUrl") or "")
            if link.scheme != "https" or not link.hostname or link.username is not None:
                reason = "SOURCE_URL"
        except (ValueError, TypeError, AttributeError):
            reason = "SOURCE_URL"
    if not reason:
        supplied = row.get("fields")
        if supplied in (None, [], ["F-OTHER"]):
            field = mappings.get((kind, issuer, subject))
            if field in fields:
                row["fields"] = [field]
                mapped = True
            else:
                reason = "MISSING_FIELD" if field else "UNMAPPED_SUBJECT"
        elif not isinstance(supplied, list) or any(not isinstance(f, str) or f not in fields for f in supplied):
            reason = "FIELD_ID"
    group = encode([issuer, subject]).decode() if reason in ("UNMAPPED_SUBJECT", "MISSING_FIELD") else ""
    return kind, external or None, strong, reason, group, mapped


def load(db, path, mappings, fields):
    db.executescript("""
        PRAGMA cache_size=-32768;
        PRAGMA temp_store=FILE;
        CREATE TABLE rows(line INTEGER PRIMARY KEY, kind TEXT, ext TEXT, strong BLOB,
                          reason TEXT, grp TEXT, mapped INTEGER, payload BLOB, fingerprint BLOB);
    """)
    digest = hashlib.sha256()
    with (path if isinstance(path, BytesIO) else path.open("rb")) as source:
        for line, raw in enumerate(iter(lambda: source.readline(MAX_ROW + 1), b""), 1):
            digest.update(raw)
            if len(raw) > MAX_ROW:
                raise ValueError(f"Line {line} exceeds 1 MiB")
            if not raw.strip():
                continue
            try:
                row = json.loads(raw, object_pairs_hook=distinct_keys, parse_constant=reject_number)
                if not isinstance(row, dict):
                    raise ValueError("Expected an object")
                key = inspect(row, mappings, fields)
                payload = encode(row)
            except (ValueError, RecursionError) as exc:
                raise ValueError(f"Invalid JSONL or type at line {line}") from exc
            db.execute("INSERT INTO rows VALUES(?,?,?,?,?,?,?,?,?)",
                       (line, *key, payload, hashlib.sha256(payload).digest()))
            if line % 10000 == 0:
                db.commit()
    db.commit()
    return digest.hexdigest()


def reject_number(_):
    raise ValueError("Non-finite number")


def resolve(db):
    # Resolve only exact, normalized repeats. A late conflict holds the entire group.
    db.executescript("""
        CREATE INDEX replay ON rows(kind, ext, fingerprint);
        CREATE TABLE keep AS SELECT MIN(line) AS id FROM rows WHERE ext IS NOT NULL GROUP BY kind, ext, fingerprint;
        CREATE UNIQUE INDEX keep_id ON keep(id);
        UPDATE rows SET reason='REPLAY', grp='', payload=NULL
          WHERE ext IS NOT NULL AND line NOT IN (SELECT id FROM keep);
        DROP TABLE keep;
        DROP INDEX replay;
    """)
    for key, reason in (("ext", "SOURCE_CONFLICT"), ("strong", "NUMBER_CONFLICT")):
        db.executescript(f"""
            CREATE INDEX grouping ON rows(kind,{key}) WHERE reason!='REPLAY' AND {key} IS NOT NULL;
            CREATE TABLE conflicts AS SELECT kind,{key},MIN(line) AS first_line FROM rows
                WHERE reason!='REPLAY' AND {key} IS NOT NULL GROUP BY kind,{key} HAVING COUNT(*)>1;
            CREATE UNIQUE INDEX clash ON conflicts(kind,{key});
            UPDATE rows SET reason='{reason}',grp=CAST(c.first_line AS TEXT) FROM conflicts c
                WHERE rows.kind=c.kind AND rows.{key}=c.{key} AND rows.reason NOT IN ('REPLAY','SOURCE_CONFLICT');
            DROP TABLE conflicts;
            DROP INDEX grouping;
        """)


def emit(db, dest, batch_size):
    counts, parts = Counter(), []
    mapped = 0
    batches = {kind: [] for kind in TYPES}
    sizes = Counter()

    def flush(kind):
        payload = b"[" + b",".join(batches[kind]) + b"]\n"
        name = f"{kind.lower()}-{len(parts)+1:06d}.json"
        (dest / name).write_bytes(payload)
        parts.append(dict(file=name, rows=len(batches[kind]), sourceId=f"DS-{kind}-FILE",
                          sha256=hashlib.sha256(payload).hexdigest()))
        batches[kind].clear()
        sizes[kind] = 0

    with (dest / "review.jsonl").open("wb") as issues:
        for line, kind, reason, group, added, payload in db.execute(
                "SELECT line,kind,reason,grp,mapped,payload FROM rows ORDER BY line"):
            counts[reason or "READY"] += 1
            if reason:
                if reason != "REPLAY":
                    issues.write(encode(dict(line=line, type=kind, reason=reason, group=group)) + b"\n")
                continue
            mapped += added
            if len(batches[kind]) >= batch_size or sizes[kind] + len(payload) + 3 > MAX_PART:
                flush(kind)
            batches[kind].append(payload)
            sizes[kind] += len(payload) + 1
    for kind in TYPES:
        if batches[kind]:
            flush(kind)
    with (dest / "review-groups.jsonl").open("wb") as groups:
        for kind, reason, group, n, first in db.execute("""
            SELECT kind,reason,grp,COUNT(*),MIN(line) FROM rows WHERE reason NOT IN ('REPLAY','')
            GROUP BY kind,reason,grp ORDER BY COUNT(*) DESC, MIN(line)"""):
            groups.write(encode(dict(type=kind, reason=reason, group=group, rows=n, firstLine=first)) + b"\n")
    return dict(rows=sum(counts.values()), counts=counts, mapped=mapped, parts=parts)

def prepare(path, dest, rules, fields, batch_size=5000):
    if not 1 <= batch_size <= 10000:
        raise ValueError("Batch size must be between 1 and 10000")
    rule_bytes = rules.read_bytes()
    fields = set(fields) - {"F-OTHER"}
    mappings = parse_rules(rule_bytes)
    dest.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(dir=dest) as scratch:
        db = sqlite3.connect(Path(scratch) / "stage.sqlite")
        try:
            source_hash = load(db, path, mappings, fields)
            resolve(db)
            manifest = emit(db, dest, batch_size)
        finally:
            db.close()
    manifest.update(inputSHA256=source_hash, rulesSHA256=hashlib.sha256(rule_bytes).hexdigest(),
                    fieldIds=sorted(fields))
    tmp = dest / "manifest.tmp"
    tmp.write_bytes(encode(manifest) + b"\n")
    tmp.rename(dest / "manifest.json")
    return manifest


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path, help="UTF-8 JSON Lines in the authorized import schema")
    parser.add_argument("output", type=Path, help="New private output directory")
    parser.add_argument("--rules", type=Path, default=DEFAULT_RULES)
    parser.add_argument("--fields", required=True, type=Path, help="JSON array of supported field IDs on the target")
    parser.add_argument("--batch-size", type=int, default=5000)
    args = parser.parse_args()
    supported = json.loads(args.fields.read_bytes())
    if not isinstance(supported, list) or not all(isinstance(item, str) for item in supported):
        parser.error("Expected an array of field IDs")
    result = prepare(args.input, args.output, args.rules, supported, args.batch_size)
    print(json.dumps({k: result[k] for k in ("rows", "counts", "mapped")}))
