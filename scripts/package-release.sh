#!/usr/bin/env bash
# Create a clean build context from verified artifacts, never from the developer's runtime.
set -euo pipefail
cd "$(dirname "$0")/.."
build="${CI_BUILD_ROOT:-.}"
revision="$(git rev-parse HEAD)"
out="target/release-$revision"
mkdir -p target
mkdir "$out"
mkdir "$out"/{apps,deploy,deploy/cce}
for name in online search-service crawl-control crawl-executor data-executor; do
  cp "$build/$name/target/asap-$name.jar" "$out/apps/$name.jar"
done
test -s web/dist/index.html
cp -R web/dist "$out/site"
cp deploy/{nginx.conf,compose.yaml} "$out/deploy/"
for file in Backend.Dockerfile Web.Dockerfile; do
  sed 's/^ARG APP_SOURCE=build/ARG APP_SOURCE=packaged/' "deploy/$file" > "$out/deploy/$file"
  grep -q '^ARG APP_SOURCE=packaged' "$out/deploy/$file"
done
# Keep all six image references, including per-job workers, on the same revision.
for file in backend.yaml config.example.yaml namespace.yaml schema-init.yaml web.yaml; do
  sed "s|swr.example.invalid/project/\\(asap-[a-z-]*\\):1.0.0|swr.example.invalid/project/\\1:$revision|g" \
    "deploy/cce/$file" > "$out/deploy/cce/$file"
done
cp deploy/cce/identity.env.example "$out/deploy/cce/"
cp docs/continuous-delivery.md "$out/README.md"
echo "$revision" > "$out/REVISION"
(
  cd "$out"
  docker compose -f deploy/compose.yaml config --quiet
  find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 sha256sum > SHA256SUMS
  sha256sum --check --quiet SHA256SUMS
)
tar -czf "$out.tar.gz" -C "$out" .
echo "Built $out.tar.gz"
