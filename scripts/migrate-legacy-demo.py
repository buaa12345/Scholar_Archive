"""One-time, offline migration of the Node demo SQLite data into a new Java store.

Does not run the old server, modify source files, publish new records, or start
harvesting. The output is a staging directory, not a live store.
"""

import argparse
import hashlib
import json
import re
import sqlite3
import sys
import unicodedata
from collections import defaultdict
from contextlib import closing
from datetime import datetime, timedelta, timezone
from pathlib import Path


class MigrationError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise MigrationError(message)


def now():
    return datetime.now(timezone(timedelta(hours=8))).strftime("%Y-%m-%d %H:%M:%S")


def sha(data):
    return hashlib.sha256(data if isinstance(data, bytes) else data.encode("utf-8")).hexdigest()


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)


def write_json(path, value):
    with path.open("x", encoding="utf-8", newline="\n") as handle:
        handle.write(json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False))
        handle.write("\n")


def open_readonly(path):
    return sqlite3.connect(path.resolve(strict=True).as_uri() + "?mode=ro", uri=True, timeout=10)


def snapshot(path, output):
    with closing(open_readonly(path)) as source, closing(sqlite3.connect(output)) as copy:
        source.backup(copy)
        require(copy.execute("PRAGMA integrity_check").fetchone() == ("ok",), "Invalid SQLite snapshot")
        require(copy.execute("PRAGMA journal_mode=DELETE").fetchone() == ("delete",), "Could not consolidate snapshot")


def rows(db, table):
    # All call sites pass fixed, known legacy table names.
    return {key: json.loads(doc) for key, doc in db.execute(f'SELECT id, doc FROM "{table}" ORDER BY id')}


def local_lower(value):
    return unicodedata.normalize("NFKC", str(value or "")).strip().lower()


def required_id(value):
    require(isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,149}", value),
            "Invalid identifier for a private object")
    return value


def raw_scope(value):
    return {"types": sorted(set(value["types"])), "fieldIds": sorted(set(value.get("fieldIds", []))),
            "yearFrom": value.get("yearFrom"), "yearTo": value.get("yearTo")}


def scope_key(source_id, scope):
    return sha(canonical({"source": source_id, "scope": scope}))


def java_dedup(record):
    kind = record["type"]
    ext = record[kind.lower()]
    doi = re.sub(r"^https?://(?:dx\.)?doi\.org/", "", local_lower(ext.get("doi")))
    stable = local_lower(ext.get("patentNumber") or ext.get("projectNumber"))
    year = record.get("year") or ext.get("publicationYear") or 0
    lead = local_lower(record["authors"][0]["name"])
    return sha("doi:" + doi if doi else f"{kind}:{stable or (local_lower(record['title']) + '|' + str(year) + '|' + lead)}")


def migrate(db, stage):
    require(not db.execute("PRAGMA foreign_key_check").fetchone(), "Legacy database contains broken foreign keys")
    state = defaultdict(dict)
    time = now()

    for name in ("accounts", "scholars", "institutions", "fields", "portals", "claims", "appeals", "changes",
                 "notifications", "sources", "governance", "rawRecords", "updates", "audit"):
        state[name] = rows(db, name)

    seen_logins = {}
    for key, account in state["accounts"].items():
        require(account.get("accountId") == key and account.get("role") in {"SCHOLAR", "ADMIN"},
                "Invalid legacy account")
        salt, digest = account.pop("salt"), account["passwordHash"]
        require(re.fullmatch(r"[A-Za-z0-9_-]{24}", salt) and re.fullmatch(r"[a-f0-9]{128}", digest),
                "Unsupported legacy password encoding")
        account["passwordHash"] = f"scrypt${salt}${digest}"
        for login in (account["username"], account.get("email")):
            if login:
                simplified = local_lower(login)
                require(login == simplified and seen_logins.setdefault(simplified, key) == key,
                        "Ambiguous or incompatible login across accounts")

    for log in state["audit"].values():
        log.update(actorAccountId=log.get("operatorId"), actorRole=log.get("operatorRole"))
    for key, update in state["updates"].items():
        update.update(updateId=key, operatorId=update.get("actorId"))

    for scholar in state["scholars"].values():
        if "profileDraftVersion" in scholar:
            scholar["draftVersion"] = scholar["profileDraftVersion"]
    valid_portals = set()
    for key, portal in state["portals"].items():
        sid, acct = portal["scholarId"], portal.get("accountId")
        require(portal["portalId"] == key and sid in state["scholars"] and sid not in valid_portals
                and (acct is None or acct in state["accounts"]), "Invalid portal ownership link")
        valid_portals.add(sid)

    for aid, kind, version, visibility, old_key, common in db.execute(
            "SELECT id,type,version,visibility,dedup_key,common FROM achievements ORDER BY id"):
        require(kind in {"PAPER", "PATENT", "PROJECT", "AWARD"} and visibility in {"PUBLIC", "HIDDEN"} and version > 0,
                "Invalid legacy achievement")
        subtype = kind.lower()
        ext = db.execute(f'SELECT doc FROM "{subtype}_detail" WHERE id=?', (aid,)).fetchone()
        authors = [json.loads(item) for item, in db.execute(
            "SELECT doc FROM achievementAuthors WHERE achievement_id=? ORDER BY author_order", (aid,))]
        require(ext and authors, "Achievement lacks corresponding typed data or contributors")
        require(all(not item.get("scholarId") or item["scholarId"] in state["scholars"] for item in authors),
                "Achievement references an unknown scholar")
        record = json.loads(common)
        record.update(achievementId=aid, type=kind, version=version, visibility=visibility, authors=authors)
        for bucket, table, col, attr in (("institutions", "achievementInstitutions", "institution_id", "institutionId"),
                                          ("fields", "achievementFields", "field_id", "fieldId")):
            ids = [item for item, in db.execute(
                f'SELECT {col} FROM "{table}" WHERE achievement_id=? ORDER BY rowid', (aid,))]
            record[bucket] = [{attr: ref, "name": state[bucket][ref]["name"]} for ref in ids]
        record[subtype] = json.loads(ext[0])
        record["_dedup"] = java_dedup(record)
        state["achievements"][aid] = record
        if visibility == "PUBLIC":
            public = {k: record[k] for k in ("achievementId", "type", "title", "year", "authors", "institutions",
                                             "fields", "source", "updatedAt") if k in record}
            public.update(version=version, citationCount=record[subtype].get("citationCount") if kind == "PAPER" else None)
            state["searchIndex"][aid] = public
            state["indexAcks"][aid] = {"achievementId": aid, "version": version, "at": time}

    require(all(key in state["searchIndex"] for key, in db.execute("SELECT id FROM search_index")),
            "Legacy search index included a missing or hidden record")

    raw_items = state["rawRecords"]
    for raw in sorted(raw_items.values(), key=lambda item: (item.get("updatedAt") or "", item.get("acceptedEpoch") or 0)):
        if raw.get("state") == "ACCEPTED" and raw.get("achievementId"):
            aid, sid, external_id = raw["achievementId"], raw["sourceId"], raw["sourceIdentifier"]
            require(aid in state["achievements"] and sid in state["sources"], "Invalid raw-to-achievement link")
            state["sourceIdentity"][sha(sid + "|" + external_id)] = {"achievementId": aid}

    state["legacyOutbox"] = rows(db, "outbox")
    require(all(event.get("status") in {"DONE", "DEAD"} for event in state["legacyOutbox"].values()),
            "Settle pending legacy outbox work before migrating")

    state["tasks"] = rows(db, "tasks")
    for key, task in state["tasks"].items():
        require(task["status"] not in {"RUNNING", "STOPPING"} and not task.get("wantsExecution"),
                "Stop or finish active harvesting before migrating")
        require(task["taskId"] == key and task["sourceId"] in state["sources"], "Invalid task or data source link")
        task["scope"] = raw_scope(task["scope"])
        task.update(requested=False, leaseId="", leaseUntil=0, scopeKey=scope_key(task["sourceId"], task["scope"]),
                    recordVersions=task.get("versions", []), observation=task.get("sourceObservation"),
                    startedEpoch=(task.get("startedEpoch") or 0)//1000, finishedEpoch=(task.get("finishedEpoch") or 0)//1000,
                    retryAfter=(task.get("retryAfterAt") or 0)//1000, next=0)
        raw_ids = task.get("rowIds", [])
        if raw_ids:
            # Node stored normalized rows, not full upstream HTTP response bytes.
            keypath = "raw/" + required_id(key) + "/legacy-" + str(int(task["executionAttempt"]))
            file = stage / "objects" / keypath
            file.parent.mkdir(parents=True, exist_ok=True)
            payload = [dict(raw_items[r]["candidate"], sourceIdentifier=raw_items[r]["sourceIdentifier"],
                            _fingerprint=raw_items[r]["fingerprint"]) for r in raw_ids]
            write_json(file, payload)
            task["rawObject"] = keypath

    for old in rows(db, "watermarks").values():
        scope, sid = raw_scope(old["scope"]), old["sourceId"]
        # The original fingerprints use the old normalization, retained for audit.
        # Java matches future inputs using its current scheme and the sourceIdentity mapping above.
        state["watermarks"][scope_key(sid, scope)] = dict(old, scope=scope, fingerprints=[], updatedAt=time)

    copy_workflows(db, state, stage)

    state["meta"] = {
        "accounts-seeded": {"at": time},
        "seed-catalog": {"at": time},
        "index": {"updated": time},
        "legacy-import": {"convertedAt": time, "format": "node-demo-sqlite-v1"},
    }
    (stage / "store").mkdir()
    write_json(stage / "store/state.json", state)
    return {
        "counts": {key: len(value) for key, value in sorted(state.items()) if key != "meta"},
        "publicAchievements": len(state["searchIndex"]),
        "hiddenAchievements": len(state["achievements"]) - len(state["searchIndex"]),
        "taskStatuses": dict(sorted((key, value["status"]) for key, value in state["tasks"].items())),
        "convertedAt": time,
        "notMigrated": ["old login and refresh sessions", "signing keys", "one-time access, email and OAuth challenges",
                        "rate limits", "idempotency responses", "unused proof tokens"],
    }


def copy_workflows(db, state, stage):
    reviews = rows(db, "reviews")
    require(all(doc.get("reviewSyncStatus") != "PENDING" for doc in reviews.values()),
            "Settle pending reviews before migrating")
    seqs = defaultdict(int)
    for key, doc in sorted(reviews.items(), key=lambda entry: (entry[1].get("reviewedAt") or "", entry[0])):
        target, bucket = (doc["claimId"], "claimReviews") if doc.get("claimId") else (doc["applicationId"], "changeReviews")
        seqs[bucket, target] += 1
        doc.update(reviewerAccountId=doc.get("reviewerId"), sequence=seqs[bucket, target])
        state[bucket][key] = doc

    for change in state["changes"].values():
        change["expectedAchievementVersion"] = change.get("targetVersion")
    for key, proof in rows(db, "proofs").items():
        if proof.get("usedBy"):
            state["proof"][key] = dict(proof, id=key, consumedBy=proof["usedBy"], expires=(proof.get("expires") or 0)//1000)

    for legacy, bucket, prefix in (("materials", "material", "materials"), ("imports", "imports", "imports")):
        for key, doc in rows(db, legacy).items():
            row = db.execute("SELECT data FROM blobs WHERE id=?", (key,)).fetchone()
            require(row is not None and len(row[0]) == doc["size"] and
                    (not doc.get("checksum") or sha(row[0]) == doc["checksum"]), "Missing or corrupted private attachment")
            obj = prefix + "/" + required_id(key)
            dest = stage / "objects" / obj
            dest.parent.mkdir(parents=True, exist_ok=True)
            with dest.open("xb") as handle:
                handle.write(row[0])
            doc["objectKey"] = obj
            if legacy == "materials":
                doc["attachedTo"] = doc.get("claimId") or doc.get("changeId")
            state[bucket][key] = doc


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True, help="active old platform.sqlite, with its WAL if present")
    parser.add_argument("--archive", type=Path, action="append", default=[], help="older SQLite file to back up, not replay")
    parser.add_argument("--backup-dir", type=Path, required=True, help="new private directory for consistent source snapshots")
    parser.add_argument("--stage", type=Path, required=True, help="new private staging directory for the Java datastore")
    args = parser.parse_args()
    try:
        backup, stage = args.backup_dir.resolve(), args.stage.resolve()
        inputs = [p.resolve(strict=True) for p in [args.source, *args.archive]]
        require(backup != stage and backup not in stage.parents and stage not in backup.parents,
                "Backup and staging must be separate")
        require(not backup.exists() and not stage.exists(), "Backup and staging paths must not already exist")
        require(len(set(inputs)) == len(inputs) and all(p.is_file() for p in inputs), "Specify distinct source files")
        backup.mkdir(parents=True)
        for index, path in enumerate(inputs):
            out = backup / ("active.sqlite" if index == 0 else f"archive-{index}.sqlite")
            snapshot(path, out)
        stage.mkdir(parents=True)
        with closing(open_readonly(backup / "active.sqlite")) as db:
            report = migrate(db, stage)
        write_json(stage / "migration-report.json", report)
        print(json.dumps(report, ensure_ascii=False, indent=2))
    except (OSError, sqlite3.Error, ValueError, TypeError, KeyError, MigrationError) as error:
        print(f"Migration failed ({type(error).__name__}). Original data was not modified.", file=sys.stderr)
        if isinstance(error, MigrationError):
            print(str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
