"""Operator-only public catalog counts. No web requests or application credentials."""
import json
import subprocess
import sys
from datetime import datetime
from pathlib import Path

KINDS = ("PAPER", "PATENT", "PROJECT", "AWARD")


def grouped_sql(include_papers):
    kinds = KINDS if include_papers else KINDS[1:]
    # Equality on all three leading index columns avoids grouping millions of rows.
    return " UNION ALL ".join(
        f"SELECT '{kind}', COUNT(*) FROM asap_work FORCE INDEX (ix_summary) "
        f"WHERE visible=1 AND simulated=0 AND kind='{kind}'" for kind in kinds)


def count_records(checkpoint=None):
    """Without a checkpoint all counts come from one consistent MySQL read view."""
    if checkpoint is not None:
        if (checkpoint.get("scope", "PAPER") != "PAPER" or
                type(checkpoint.get("total")) is not int or checkpoint["total"] < 0):
            raise ValueError("Expected a paper checkpoint")
        datetime.strptime(checkpoint["time"], "%Y-%m-%d %H:%M:%S")
    limit = 180 if checkpoint is None else 10
    query = (
        f"SET SESSION MAX_EXECUTION_TIME={limit * 1000}; SET TRANSACTION ISOLATION LEVEL REPEATABLE READ; "
        "START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY; "
        "SELECT DATE_FORMAT(UTC_TIMESTAMP()+INTERVAL 8 HOUR,'%Y-%m-%d %H:%i:%s'); "
        + grouped_sql(checkpoint is None) + "; COMMIT;"
    )
    output = subprocess.check_output(
        ["/usr/bin/mysql", "--protocol=SOCKET", "--batch", "--skip-column-names", "--raw",
         "--quick", "scholar_947_bulk", "-e", query], text=True, timeout=limit + 5)
    stamp, *rows = output.splitlines()
    datetime.strptime(stamp, "%Y-%m-%d %H:%M:%S")
    counts = dict.fromkeys(KINDS, 0)
    seen = set()
    if checkpoint is not None:
        counts["PAPER"] = checkpoint["total"]
        seen.add("PAPER")
    for row in rows:
        kind, number = row.split("\t")
        if kind not in counts or kind in seen or not number.isdecimal():
            raise ValueError("Invalid grouped counts")
        counts[kind] = int(number)
        seen.add(kind)
    if seen != set(KINDS):
        raise ValueError("Incomplete catalog counts")
    result = {"scope": "PUBLIC_REAL", "time": stamp, "total": sum(counts.values()), "byType": counts}
    if checkpoint is not None:
        result.update(scope="CHECKPOINT_ESTIMATE", paperTime=checkpoint["time"])
    return result


if __name__ == "__main__":
    if sys.argv[1:] and not (len(sys.argv) == 3 and sys.argv[1] == "--estimate"):
        raise SystemExit("Usage: catalog_counts.py [--estimate current.json]")
    paper = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8")) if len(sys.argv) == 3 else None
    print(json.dumps(count_records(paper)))
