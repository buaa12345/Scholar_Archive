"""Export a bounded, read-only MySQL receipt for one catalog page on the import host."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys

from compact_catalog import require, validate_receipt


def fetch(task_id):
    require(re.fullmatch(r"T[A-Za-z0-9_-]{1,90}", task_id), "Invalid task ID")
    counters = ("processedCount", "insertedCount", "acceptedCount", "indexedCount",
                "failedCount", "quarantinedCount")
    projections = ", ".join(f"'{k}',t.payload->'$.{k}'" for k in counters)
    sql = f"""SET SESSION MAX_EXECUTION_TIME=3000;
        START TRANSACTION READ ONLY;
        SELECT JSON_OBJECT('taskId',t.id,'status',t.payload->>'$.status',
            'sourceId',t.payload->>'$.sourceId','checksum',i.payload->>'$.checksum',{projections})
        FROM asap_document t JOIN asap_document i ON i.bucket='imports'
            AND i.id=t.payload->>'$.importMaterialId'
        WHERE t.bucket='tasks' AND t.id='{task_id}' AND t.payload->>'$.taskId'=t.id
            AND i.payload->>'$.sourceId'=t.payload->>'$.sourceId';
        ROLLBACK;"""
    row = subprocess.check_output(
        ["/usr/bin/mysql", "--protocol=SOCKET", "--batch", "--skip-column-names", "--raw",
         "scholar_947_bulk", "-e", sql], text=True, timeout=10)
    require(row.strip(), "Task or matching import missing")
    task = json.loads(row)
    require(task["taskId"] == task_id, "Task ID mismatch")
    return task


def export(manifest_path, task_ids):
    raw = manifest_path.read_bytes()
    manifest = json.loads(raw)
    require(len(manifest["parts"]) == len(task_ids) <= 1, "Expected one task per ready part")
    receipt = dict(manifestSHA256=hashlib.sha256(raw).hexdigest(), page=manifest["page"],
                   tasks=[fetch(t) for t in task_ids])
    validate_receipt(manifest, receipt)
    return receipt


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path, help="Exact manifest.json from the pending page")
    parser.add_argument("--task", action="append", default=[], help="Completed task ID")
    args = parser.parse_args()
    try:
        print(json.dumps(export(args.manifest, args.task)))
    except (ValueError, OSError, KeyError, subprocess.SubprocessError) as error:
        print(f"Receipt unavailable: {type(error).__name__}. Check the task, file digest and index status.",
              file=sys.stderr)
        sys.exit(1)
