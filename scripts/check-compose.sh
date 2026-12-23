#!/usr/bin/env bash
# Only run in a fresh hosted runner. The project owns its network, DB, search data and object volume.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${GITHUB_RUN_ID:?Run with GitHub Actions}"
: "${GITHUB_RUN_ATTEMPT:?Run with GitHub Actions}"
project="asap-ci-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}"
compose=(docker compose -p "$project" -f "target/release-$(git rev-parse HEAD)/deploy/compose.yaml")
trap '"${compose[@]}" down --volumes --remove-orphans' EXIT
"${compose[@]}" up -d --build
for attempt in {1..60}; do
  if curl -fsS --max-time 5 'http://127.0.0.1:4320/api/v1/search/achievements?pageSize=1' 2>/dev/null |
      python3 -c 'import sys,json; assert json.load(sys.stdin)["data"]["total"] >= 5' 2>/dev/null; then
    ASAP_ORIGIN=http://127.0.0.1:4320 node scripts/check-web.mjs
    exit 0
  fi
  sleep 3
done
"${compose[@]}" ps --all
"${compose[@]}" logs --tail=60
exit 1
