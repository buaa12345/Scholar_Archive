"""Validate a staged release against its source manifest. No database access."""
import json
from pathlib import Path
import re
import sys
from datetime import datetime
import urllib.parse
import urllib.request

from catalog_counts import KINDS

def require(condition, message):
    if not condition:
        raise SystemExit(message)

def check_health(h, expected):
    require(h.get("status") == "UP" and h.get("readOnly") is True and h.get("scope") == "FULL",
            "Not a healthy full archive")
    require(h.get("records") == expected["records"] and h.get("asOf") == expected["asOf"],
            "Index size or timestamp differs from the staged source")
    require(h.get("dataVersion", "").startswith(f'full-{expected["records"]}-'), "Unknown snapshot version")

def timestamp(value):
    return datetime.strptime(value, "%Y-%m-%d %H:%M:%S")

def compare_progress(progress, expected):
    # Legacy current.json tracks paper ingestion alone. Only compare equivalent scopes.
    require(type(progress.get("total")) is int and progress["total"] >= 0, "Invalid import counter")
    scope = progress.get("scope", "PAPER")
    require(scope in ("PAPER", "PUBLIC_REAL", "CHECKPOINT_ESTIMATE"), "Unknown counter scope")
    report = {"ingestCounter": progress["total"], "ingestAsOf": progress["time"], "ingestScope": scope,
              "indexedRecords": expected["records"], "snapshotAsOf": expected["asOf"],
              "counterDifference": None,
              "timestampDifferenceSeconds": int((timestamp(progress["time"]) - timestamp(expected["asOf"])).total_seconds())}
    if scope != "PAPER":
        counts = progress.get("byType")
        require(isinstance(counts, dict) and set(counts) == set(KINDS) and
                all(type(n) is int and n >= 0 for n in counts.values()) and
                sum(counts.values()) == progress["total"], "Invalid catalog breakdown")
        report["byType"] = counts
        if scope == "PUBLIC_REAL":
            report["counterDifference"] = progress["total"] - expected["records"]
        else:
            timestamp(progress["paperTime"])
            report["paperTime"] = progress["paperTime"]
    print(json.dumps(report))

def verify(port, expected):
    origin = f"http://127.0.0.1:{int(port)}"
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def read(path):
        with client.open(origin + path, timeout=25) as response:
            require(response.status == 200, path)
            return response.read()

    def api(path):
        obj = json.loads(read('/api/v1/' + path))
        require(obj.get('code') == 0, path)
        return obj['data']

    h = json.loads(read('/healthz'))
    check_health(h, expected)
    assets = re.findall(r'(?:href|src)="(/[^"]+)"', read('/').decode())
    require(any(path.endswith('.js') for path in assets), "Missing portal bundle")
    for asset in assets:
        require(len(read(asset)) > 200, asset)
    stats = api('stats/dashboard')
    require(stats['dataVersion'] == h['dataVersion'] and stats['asOf'] == h['asOf'], "Mixed snapshots")
    require(stats['achievementCount'] == h['records'] ==
            sum(x['count'] for x in stats['byYear']) + stats['undatedCount'], "Year totals differ")
    require(stats['paperCitationCount'] == expected['citations'], "Citation total differs from source")
    counts = {entry["type"]: entry["count"] for entry in stats["byType"]}
    require(len(stats["byType"]) == len(KINDS) and set(counts) == set(KINDS)
            and sum(counts.values()) == h["records"], "Type totals differ")
    if "byType" in expected:
        require(counts == expected["byType"], "SQL and public statistics differ by type")
    if stats.get("paperCoverage") is not None:
        require(stats["paperCoverage"]["total"] == counts["PAPER"], "Incorrect paper denominator")
    for entry in stats['byType']:
        kind = entry['type']
        require(kind in KINDS, "Unknown type")
        result = api('search/achievements?pageSize=1&types=' + kind)
        require(result['total'] == entry['count'], kind + " count differs")
        filtered = api('stats/dashboard?types=' + kind)
        require(filtered['achievementCount'] == entry['count'] and
                filtered['dataVersion'] == h['dataVersion'], kind + " dashboard scope differs")
        if kind != "PAPER":
            require(filtered['paperCitationCount'] == 0, "Non-paper records have paper citations")
        if entry['count']:
            row = result['list'][0]
            detail = api('achievements/' + urllib.parse.quote(row['achievementId'], safe=''))
            require(row['type'] == detail['type'] == kind and kind.lower() in detail, kind + " detail mismatch")
    require(sum(x['count'] for x in stats['sources']) == h['records'], "Source totals differ")
    for order in ('relevance', 'citations_desc', 'year_desc'):
        results = api('search/achievements?pageSize=2&sort=' + order)
        require(results['total'] == h['records'] and results['dataUpdatedAt'] == h['asOf'], order)
        rows = results['list']
        require(len(rows) == min(2, h['records']), "Missing results")
        if order == 'year_desc':
            years = [r.get('year') or 0 for r in rows]
            require(years == sorted(years, reverse=True), "Year ordering incorrect")
        if order == 'citations_desc' and rows:
            first = rows[0]
            detail = api('achievements/' + urllib.parse.quote(first['achievementId'], safe=''))
            require(first['achievementId'] == detail['achievementId'] and
                    first.get('citationCount') == detail.get('paper', {}).get('citationCount'), "Detail mismatch")
    print('PASS verified portal, index, statistics, ordering and detail', h['dataVersion'])

if __name__ == '__main__':
    progress_mode = sys.argv[1:2] == ['--progress']
    if len(sys.argv) not in ((3, 4) if progress_mode else (2, 3)):
        raise SystemExit("Usage: verify.py PORT|--health [snapshot.json] or --progress current.json [snapshot.json]")
    options = sys.argv[3:] if progress_mode else sys.argv[2:]
    manifest = Path(options[0] if options else "snapshot.json")
    expected = json.loads(manifest.read_text(encoding='utf-8'))
    require(type(expected['records']) is int and expected['records'] > 0 and
            type(expected['citations']) is int and expected['citations'] >= 0 and
            re.fullmatch(r'\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}', expected['asOf']), "Invalid manifest")
    timestamp(expected["asOf"])
    if progress_mode:
        compare_progress(json.loads(Path(sys.argv[2]).read_text(encoding='utf-8')), expected)
    elif sys.argv[1] == '--health':
        check_health(json.load(sys.stdin), expected)
    else:
        verify(sys.argv[1], expected)
