#!/bin/bash
set -Eeuo pipefail
cd /data/scholar-demo-v1
IP=120.46.130.134
wait_ready() {
    for i in {1..20}; do
        if curl -fsS --max-time 3 "$1" > /dev/null 2>&1; then return 0; fi
        sleep 1
    done
    return 1
}
restore() {
    systemctl disable --now scholar-demo-cert.timer || true
    systemctl disable --now scholar-demo-edge.service || true
    systemctl enable --now scholar-full-v1.service
}
if [[ "${1:-}" == restore ]]; then restore; exit 0; fi
wait_ready http://127.0.0.1:18442/readyz
systemctl is-active --quiet scholar-full-v1
PYTHONPATH="$PWD/bin/certbot" /usr/bin/python3 bin/certbot/bin/certbot --version
install -d -m755 edge acme acme/.well-known acme/.well-known/acme-challenge
install -m644 ops/nginx-http.conf edge/nginx.conf
install -m644 /dev/null edge/tls.conf
install -m644 ops/{scholar-demo-edge.service,scholar-demo-cert.service,scholar-demo-cert.timer} /etc/systemd/system/
systemctl daemon-reload
trap 'trap - ERR; echo "HTTPS cutover failed. Restoring the original read-only site."; restore; exit 1' ERR
systemctl stop scholar-full-v1.service
systemctl start scholar-demo-edge.service
timeout 90 /bin/bash ops/certificate.sh issue
install -m644 ops/nginx-tls.conf edge/tls.conf
systemctl reload scholar-demo-edge.service
for i in {1..20}; do
    if curl --noproxy '*' -fsS --max-time 3 --resolve "$IP:443:127.0.0.1" "https://$IP/readyz" | grep -q FULL_DEMO; then
        break
    fi
    sleep 1
done
curl --noproxy '*' -fsS --max-time 4 --resolve "$IP:443:127.0.0.1" "https://$IP/healthz" | grep -q '"records":10643341'
systemctl enable scholar-demo-v1.service scholar-demo-edge.service
systemctl enable --now scholar-demo-cert.timer
systemctl disable scholar-full-v1.service
trap - ERR
echo 'HTTPS full workflow is ready.'
