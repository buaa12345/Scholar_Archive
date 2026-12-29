#!/bin/bash
set -eu
export COPYFILE_DISABLE=1
base=$(cd "$(dirname "$0")"/../..; pwd)
cd "$base"
out="$base/../stage"
mkdir -p "$out/app" "$out/web" "$out/feed"
cp core/target/asap-core-*.jar "$out/core.jar"
javac --release 17 -cp "$out/core.jar" -d "$out/app" deploy/preview/Preview.java
(cd web && VITE_READ_ONLY=1 npm run build -- --outDir "$out/web/dist" --emptyOutDir)
cp deploy/preview/refresh.sh "$out/"
(cd "$out" && tar -czf ../scholar-ro-3e5a89e.tar.gz core.jar app web/dist refresh.sh)
shasum -a 256 ../scholar-ro-3e5a89e.tar.gz
