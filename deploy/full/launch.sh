#!/bin/bash
# Dedicated web units. No database access, no ingestion service changes.
set -Eeuo pipefail
cd /data/scholar-full-v1
full=scholar-full-v1
old=scholar-ro-3e5a89e
stage=scholar-full-stage-v1
if [[ "${1:-}" == stage || "${1:-}" == publish ]];then
  total=$(python3 -c 'import json;print(int(json.load(open("snapshot.json"))["records"]))')
fi
start_server(){
  local unit=$1 port=$2 bind=$3 dir=$4 heap=$5 mem=$6 classpath=$7
  shift 7
  local cap=()
  if (( port==80 ));then cap=(-p AmbientCapabilities=CAP_NET_BIND_SERVICE -p CapabilityBoundingSet=CAP_NET_BIND_SERVICE);fi
  systemd-run --unit="$unit" --working-directory="$dir" -p DynamicUser=yes -p ProtectSystem=strict -p ProtectHome=yes -p NoNewPrivileges=yes \
    "${cap[@]}" -p MemoryMax="$mem" -p CPUQuota=200% -p Nice=10 -p SuccessExitStatus=143 -p Restart=on-failure -p RestartSec=10 -p PrivateTmp=yes \
    --setenv=ASAP_PORT="$port" --setenv=ASAP_BIND="$bind" --setenv=ASAP_DB_MIGRATE=false --setenv=ASAP_SEED=false \
    /usr/bin/java -Xms96m -Xmx"$heap" -XX:ActiveProcessorCount=2 -XX:+UseG1GC -Dsun.net.httpserver.maxReqTime=10 \
    -Dsun.net.httpserver.maxRspTime=35 -Djdk.httpserver.maxConnections=512 -cp "$classpath" "$@"
}
health(){
  for i in {1..50};do
    if curl -fs --max-time 2 "http://127.0.0.1:$1/healthz" |grep -q "\"records\":$2,";then return 0;fi
    sleep 1
  done
  return 1
}
restore(){
  systemctl disable --now "$full.service" || :
  if ! systemctl is-active --quiet "$old";then
    start_server "$old" 80 0.0.0.0 "/opt/$old" 500m 800M 'app:core.jar:lib/*' asap.Preview
  fi
  health 80 5000
}
case "${1:-}" in
 stage)
  start_server "$stage" 18441 127.0.0.1 "$PWD" 800m 1800M 'classes:lib/*' asap.Archive index snapshot.json
  health 18441 "$total"
  python3 verify.py 18441 ;;
 publish)
  test -f /data/openalex947/speed947/pause.after.batch
  if systemctl is-active --quiet paper947-resume30-v5;then exit 2;fi
  python3 verify.py 18441
  systemctl is-active --quiet "$old"
  test -s "/opt/$old/feed/public.jsonl"
  systemd-analyze verify "$PWD/$full.service"
  if [[ -e /etc/systemd/system/$full.service ]]; then
    cmp "$full.service" "/etc/systemd/system/$full.service"
  else
    install -m644 "$full.service" "/etc/systemd/system/$full.service"
    systemctl daemon-reload
  fi
  trap 'trap - ERR; echo "Publication failed. Restoring preview."; restore; exit 1' ERR
  systemctl stop "$old"
  systemctl start "$full.service"
  health 80 "$total"
  python3 verify.py 80
  systemctl enable "$full.service"
  trap - ERR
  systemctl stop "$stage" ;;
 restore) restore ;;
 *) echo "Usage: bash launch.sh stage|publish|restore";exit 2 ;;
esac
