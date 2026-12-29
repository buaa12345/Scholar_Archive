"""One bounded page at a time. No network calls, credentials or production writes."""
import argparse
import gzip
import hashlib
from io import BytesIO
import json
from pathlib import Path
import re
import shutil
import sqlite3
import sys
import tempfile

from prepare_catalog import DEFAULT_RULES, TYPES, distinct_keys, emit, encode, load, parse_rules, resolve

MIB = 1 << 20
MAX_BYTES = 8 * MIB
MAX_ROWS = 5000
TARGET = 8_000_000
DEFAULT_PILOT = Path(__file__).resolve().parents[1] / "reference" / "pilot-keys.sha256"


def require(test, message):
    if not test:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def read_object(path):
    obj = json.loads(path.read_bytes(), object_pairs_hook=distinct_keys)
    require(isinstance(obj, dict), "Expected a JSON object")
    return obj


def plan(counts):
    require(counts.get("scope") == "PUBLIC_REAL", "Use an exact PUBLIC_REAL snapshot")
    kinds = counts.get("byType")
    require(isinstance(kinds, dict) and set(kinds) == set(TYPES) | {"PAPER"}
            and all(type(v) is int and v >= 0 for v in kinds.values())
            and type(counts.get("total")) is int and counts["total"] == sum(kinds.values()),
            "Invalid four-type counts")
    current = sum(kinds[t] for t in TYPES)
    remaining = max(0, TARGET - current)
    return dict(asOf=counts["time"], target=TARGET, nonPaper=current, remaining=remaining,
                minimumPages=(remaining + MAX_ROWS - 1) // MAX_ROWS)


def connect(work):
    work.mkdir(parents=True, exist_ok=True)
    db = sqlite3.connect(work / "progress.sqlite", timeout=2)
    db.execute("""CREATE TABLE IF NOT EXISTS completed(
        seq INTEGER PRIMARY KEY, page TEXT NOT NULL UNIQUE, input_hash TEXT NOT NULL,
        manifest_hash TEXT NOT NULL, receipt TEXT NOT NULL)""")
    db.execute("CREATE INDEX IF NOT EXISTS page_input ON completed(input_hash)")
    db.execute("BEGIN IMMEDIATE")
    return db


def check_space(work, reserve):
    require(reserve >= 128, "Keep at least 128 MiB in reserve")
    require(shutil.disk_usage(work).free >= (reserve + 32) * MIB,
            "Insufficient free space. No batch was accepted.")


def generate(raw, output, fields_path, rules_path, pilot_path):
    require(len(raw) <= MAX_BYTES, "Split the source page at a record boundary (8 MiB limit)")
    require(0 < sum(bool(line.strip()) for line in BytesIO(raw)) <= MAX_ROWS,
            "Supply 1 to 5000 non-empty rows per page")
    fields = json.loads(fields_path.read_bytes())
    require(isinstance(fields, list) and fields and all(isinstance(v, str) for v in fields),
            "Expected verified target field IDs")
    rules = rules_path.read_bytes()
    pilot = set(pilot_path.read_text(encoding="ascii").splitlines())
    require(pilot and all(re.fullmatch("[0-9a-f]{64}", h) for h in pilot), "Invalid pilot key file")
    db = sqlite3.connect(":memory:")
    try:
        checksum = load(db, BytesIO(raw), parse_rules(rules), set(fields) - {"F-OTHER"})
        db.execute("PRAGMA temp_store=MEMORY")
        require(db.execute("SELECT COUNT(DISTINCT kind) FROM rows").fetchone()[0] == 1,
                "Each page must contain exactly one type")
        resolve(db)
        known = [(line,) for line, kind, ext in db.execute("SELECT line, kind, ext FROM rows WHERE reason=''")
                 if digest((kind + "\t" + ext).encode()) in pilot]
        db.executemany("UPDATE rows SET reason='PRIOR_BINDING' WHERE line=?", known)
        result = emit(db, output, MAX_ROWS)
        result.update(inputSHA256=checksum, rulesSHA256=digest(rules), fieldIds=sorted(set(fields)),
                      pilotSHA256=digest(encode(sorted(pilot))))
        return result
    finally:
        db.close()


def prepare(work, page, source, fields, rules, pilot, reserve):
    require(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,119}", page), "Use a stable page ID")
    work.mkdir(parents=True, exist_ok=True)
    check_space(work, reserve)
    db = connect(work)
    try:
        pending = work / "pending"
        require(not pending.exists(), "A page is pending. Reconcile it before reading more input.")
        require(not db.execute("SELECT 1 FROM completed WHERE page=?", (page,)).fetchone(),
                "Page already completed. Inspect status before resuming.")
        if source == "-":
            raw = sys.stdin.buffer.read(MAX_BYTES + 1)
        else:
            open_input = gzip.open if str(source).lower().endswith(".gz") else open
            with open_input(source, "rb") as stream:
                raw = stream.read(MAX_BYTES + 1)
        with tempfile.TemporaryDirectory(dir=work, prefix=".building-") as stage:
            folder = Path(stage) / "page"
            folder.mkdir()
            manifest = generate(raw, folder, fields, rules, pilot)
            require(not db.execute("SELECT 1 FROM completed WHERE input_hash=? LIMIT 1",
                                   (manifest["inputSHA256"],)).fetchone(), "Input page already processed")
            manifest.update(page=page, reviews={name: digest((folder / name).read_bytes())
                            for name in ("review.jsonl", "review-groups.jsonl")})
            data = encode(manifest) + b"\n"
            (folder / "manifest.json").write_bytes(data)
            require(shutil.disk_usage(work).free >= reserve * MIB, "Reserve reached. Retry with a smaller page.")
            folder.rename(pending)
        return dict(page=page, manifestSHA256=digest(data), counts=manifest["counts"], parts=manifest["parts"])
    finally:
        db.close()


def validate_receipt(manifest, receipt):
    require(manifest["page"] == receipt.get("page"), "Page mismatch")
    tasks = receipt.get("tasks")
    parts = manifest["parts"]
    require(isinstance(tasks, list) and len(parts) == len(tasks) <= 1, "One verified task per output file")
    require(sum(part["rows"] for part in parts) == manifest["counts"].get("READY", 0),
            "Ready total differs from file list")
    checked = []
    for part, task in zip(parts, tasks):
        require(isinstance(task, dict) and task.get("status") == "SUCCEEDED"
                and isinstance(task.get("taskId"), str) and 0 < len(task["taskId"].strip()) <= 180
                and task.get("sourceId") == part["sourceId"] and task.get("checksum") == part["sha256"],
                "Task, source or file checksum mismatch")
        required = ("processedCount", "insertedCount", "acceptedCount", "indexedCount",
                    "failedCount", "quarantinedCount")
        require(all(type(task.get(k)) is int and 0 <= task[k] <= part["rows"] for k in required)
                and task["processedCount"] == part["rows"]
                and task["insertedCount"] <= task["acceptedCount"] == task["indexedCount"]
                and task["failedCount"] == task["quarantinedCount"] == 0,
                "Unresolved task or missing index acknowledgement")
        checked.append({k: task[k] for k in ("taskId", "sourceId", "checksum", *required)})
    return checked


def verified_files(pending, manifest, completed):
    refs = dict(manifest["reviews"])
    require(set(refs) == {"review.jsonl", "review-groups.jsonl"}, "Unexpected review file")
    for part in manifest["parts"]:
        name = part["file"]
        require(re.fullmatch(r"(patent|project|award)-[0-9]{6}\.json", name), "Unexpected part name")
        refs[name] = part["sha256"]
    require(not pending.is_symlink() and pending.resolve().parent == pending.parent.resolve(),
            "Unexpected pending directory")
    require(all(p.name in set(refs) | {"manifest.json"} for p in pending.iterdir()),
            "Unexpected file in pending. Keep the page for inspection.")
    for name, expected in refs.items():
        f = pending / name
        if completed and not f.exists():
            continue
        require(not f.is_symlink() and f.is_file() and digest(f.read_bytes()) == expected,
                "Missing or changed file " + name)
    return refs


def archive_reviews(folder, work, manifest, key):
    require(folder is not None, "Supply --review-store on durable storage for unresolved rows")
    dest = folder.resolve() / key
    require(not dest.is_relative_to(work.resolve()), "Keep review evidence outside the disposable queue")
    dest.mkdir(parents=True, exist_ok=True)
    for name in (*manifest["reviews"], "manifest.json"):
        data = (work / "pending" / name).read_bytes()
        output = dest / name
        if not output.exists():
            with output.open("xb") as f:
                f.write(data)
        require(not output.is_symlink() and output.read_bytes() == data, "Review archive failed verification")


def release(work, receipt, review_store=None):
    db = connect(work)
    try:
        pending = work / "pending"
        file = pending / "manifest.json"
        require(file.is_file() and not file.is_symlink(), "No pending manifest. Check status.")
        key = digest(file.read_bytes())
        require(receipt.get("manifestSHA256") == key, "Wrong manifest digest")
        manifest = read_object(file)
        checked = validate_receipt(manifest, receipt)
        page = manifest["page"]
        done = db.execute("SELECT manifest_hash FROM completed WHERE page=?", (page,)).fetchone()
        require(not done or done[0] == key, "Receipt conflicts with an earlier page")
        files = verified_files(pending, manifest, done)
        if not done:
            if (pending / "review.jsonl").stat().st_size:
                archive_reviews(review_store, work, manifest, key)
            summary = dict(tasks=checked, counts=manifest["counts"])
            db.execute("INSERT INTO completed(page,input_hash,manifest_hash,receipt) VALUES(?,?,?,?)",
                       (page, manifest["inputSHA256"], key, encode(summary).decode()))
            # Make recovery possible even if cleanup is interrupted.
            db.commit()
            db.execute("BEGIN IMMEDIATE")
            require(file.is_file() and digest(file.read_bytes()) == key, "Queue changed. Inspect status.")
        for name in files:
            (pending / name).unlink(missing_ok=True)
        file.unlink()
        pending.rmdir()
        return dict(released=page, manifestSHA256=key)
    finally:
        db.close()


def status(work):
    db = connect(work)
    try:
        n = db.execute("SELECT COUNT(*) FROM completed").fetchone()[0]
        last = db.execute("SELECT page FROM completed ORDER BY seq DESC LIMIT 1").fetchone()
        result = dict(freeMiB=shutil.disk_usage(work).free // MIB, completedPages=n,
                      lastCompleted=last[0] if last else None, pending=None)
        folder = work / "pending"
        if folder.exists():
            file = folder / "manifest.json"
            if not file.exists() and not any(folder.iterdir()):
                folder.rmdir()
            else:
                page = read_object(file)
                result["pending"] = dict(page=page["page"], manifestSHA256=digest(file.read_bytes()),
                                         counts=page["counts"], parts=page["parts"])
        return result
    finally:
        db.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    opt = parser.add_subparsers(dest="command", required=True)
    opt.add_parser("plan").add_argument("snapshot", type=Path)
    read = opt.add_parser("prepare")
    read.add_argument("--page", required=True, help="Stable, non-secret source page ID")
    read.add_argument("--input", required=True, help="One mapped JSONL or JSONL.gz page, or - for stdin")
    read.add_argument("--fields", type=Path, required=True)
    read.add_argument("--rules", type=Path, default=DEFAULT_RULES)
    read.add_argument("--pilot", type=Path, default=DEFAULT_PILOT)
    read.add_argument("--reserve-mib", type=int, default=512)
    ack = opt.add_parser("release")
    ack.add_argument("--receipt", type=Path, required=True)
    ack.add_argument("--review-store", type=Path)
    for cmd in (read, ack, opt.add_parser("status")):
        cmd.add_argument("--work", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == "plan":
            output = plan(read_object(args.snapshot))
        elif args.command == "status":
            output = status(args.work)
        elif args.command == "prepare":
            output = prepare(args.work, args.page, args.input, args.fields, args.rules, args.pilot, args.reserve_mib)
        else:
            output = release(args.work, read_object(args.receipt), args.review_store)
        print(json.dumps(output, ensure_ascii=True))
    except (ValueError, OSError, sqlite3.Error, EOFError, KeyError) as error:
        parser.exit(1, f"Stopped: {error}\n")


if __name__ == "__main__":
    main()
