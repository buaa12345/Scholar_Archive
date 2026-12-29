#!/usr/bin/env bash
# Offline data only. Build the two staging packages without starting any deployment units.
set -euo pipefail
cd "$(dirname "$0")/.."
PYTHONPATH=deploy/full python3 -B -m unittest discover -s deploy/full/test -p 'test_*.py'
python3 -B -m unittest discover -s scripts -p 'test_prepare_catalog.py'
stage=$(mktemp -d)
trap 'if [[ -n "${pid:-}" ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" || true; fi; rm -rf -- "$stage"' EXIT
bash deploy/full/build.sh "$stage/full"
bash deploy/demo/build.sh "$stage/full" "$stage/demo"
cp="$stage/full/classes:$stage/full/lib/*"
javac --release 17 -cp "$cp" -d "$stage/full/classes" deploy/full/test/*.java
java -cp "$cp" asap.SourceCheck
java -cp "$cp" asap.MixedCheck "$stage/mixed"
java -Xmx512m -cp "$cp" asap.SearchCheck "$stage/synthetic" build
java -Xmx512m -cp "$cp" asap.SearchCheck "$stage/compact" build compact
node deploy/full/test/burst.mjs "$cp" "$stage/synthetic"
node deploy/full/test/burst.mjs "$cp" "$stage/compact"
fixture=$(cd "$stage" && java -cp "$cp" asap.Fixture)
export ASAP_PORT=25441 ASAP_BIND=127.0.0.1 ASAP_SITE_DIR="$stage/full/web/dist"
java -cp "$cp" asap.Archive "$stage/$fixture" "$stage/$fixture.json" &
pid=$!
for attempt in {1..40}; do
  kill -0 "$pid"
  if curl -fsS --max-time 2 http://127.0.0.1:25441/healthz >/dev/null 2>&1; then
    curl -fsS http://127.0.0.1:25441/assets/archive.svg >/dev/null
    curl -fsS http://127.0.0.1:25441/assets/library.svg >/dev/null
    python3 deploy/full/offline.py
    node web/tests/archive-discovery.mjs
    python3 deploy/full/verify.py 25441 "$stage/$fixture.json"
    curl -fsS http://127.0.0.1:25441/healthz | python3 deploy/full/verify.py --health "$stage/$fixture.json"
    echo '{"total":34,"time":"2026-01-01 10:02:00"}' > "$stage/current.json"
    python3 deploy/full/verify.py --progress "$stage/current.json" "$stage/$fixture.json" |
      python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ingestScope"]=="PAPER" and d["counterDifference"] is None and d["timestampDifferenceSeconds"]==120'
    exit 0
  fi
  sleep 0.5
done
echo 'Local archive failed to start' >&2
exit 1
