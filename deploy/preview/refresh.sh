#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
umask 022
src=/data/openalex947/speed947/current.json
if [[ -r "$src" ]]; then
 python3 -c 'import json,sys; a=json.load(open(sys.argv[1])); print(json.dumps({"time":a["time"],"total":int(a["total"])}))' "$src" >feed/status.tmp
 mv feed/status.tmp feed/status.json
fi
if [[ -s feed/public.jsonl ]] && (( $(date +%s) - $(stat -c %Y feed/public.jsonl) < 900 )); then exit 0; fi
# A bounded primary key range, using the local socket. No authorization data or private records.
mysql --protocol=SOCKET --default-character-set=utf8mb4 -NBr --quick scholar_947_bulk >feed/next.tmp <<'SQL'
SET SESSION MAX_EXECUTION_TIME=12000;
START TRANSACTION READ ONLY;
SELECT d.payload FROM (SELECT id,payload FROM asap_document FORCE INDEX(PRIMARY) WHERE bucket='achievements' ORDER BY id LIMIT 5000) d
STRAIGHT_JOIN asap_work w ON w.work_id=d.id WHERE w.visible=1 AND w.simulated=0 AND d.payload->>'$.visibility'='PUBLIC' AND COALESCE(d.payload->>'$.isPublic','true')<>'false';
COMMIT;
SQL
test -s feed/next.tmp
mv feed/next.tmp feed/public.jsonl
