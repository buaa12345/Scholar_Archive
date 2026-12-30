#!/usr/bin/env bash
# Run after mvn package and npm ci in web/. Write only to an independent build directory.
set -euo pipefail
cd "$(dirname "$0")/../.."
out=${1:?Pass an absolute staging directory}
[[ "$out" = /* && "$out" != / ]]
mkdir -p "$out"/{lib,classes,web}
cp core/target/asap-core-*.jar "$out/lib/core.jar"
j="$out/lib/lucene-core.jar"
if ! test -f "$j"; then
  curl -fLSs --retry 2 https://repo.maven.apache.org/maven2/org/apache/lucene/lucene-core/9.12.2/lucene-core-9.12.2.jar -o "$j"
fi
echo "3a5426c7082a16adfe39a55502eecf4e69547e62d3dcf292c730e228fbaad2fd  $j" | shasum -a256 -c -
for name in jackson-core jackson-annotations jackson-databind; do
  v=2.21.4
  if [ "$name" = jackson-annotations ];then v=2.21;fi
  cp "$HOME/.m2/repository/com/fasterxml/jackson/core/$name/$v/$name-$v.jar" "$out/lib/"
done
javac --release 17 -cp "$out/lib/*" -d "$out/classes" deploy/full/*.java
(cd web && VITE_READ_ONLY=1 VITE_FULL_INDEX=1 npm run build -- --outDir "$out/web/dist" --emptyOutDir)
cp deploy/full/{launch.sh,verify.py,catalog_counts.py,scholar-full-v1.service} "$out/"
