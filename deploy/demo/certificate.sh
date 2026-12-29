#!/bin/bash
set -euo pipefail
cd /data/scholar-demo-v1
export PYTHONPATH=/data/scholar-demo-v1/bin/certbot
paths=(--config-dir "$PWD/private/acme-config" --work-dir "$PWD/private/acme-work" --logs-dir "$PWD/private/acme-logs")
case "${1:-}" in
  issue)
    exec /usr/bin/python3 "$PWD/bin/certbot/bin/certbot" "${paths[@]}" certonly --non-interactive --agree-tos --register-unsafely-without-email \
      --webroot --webroot-path "$PWD/acme" --preferred-profile shortlived --ip-address 120.46.130.134 ;;
  renew)
    exec /usr/bin/python3 "$PWD/bin/certbot/bin/certbot" "${paths[@]}" renew --non-interactive --deploy-hook '/usr/bin/systemctl reload scholar-demo-edge.service' ;;
  *) exit 2 ;;
esac
