#!/bin/bash
# Build from the repository after building deploy/full and installing Vue dependencies.
set -euo pipefail
cd "$(dirname "$0")/../.."
index_runtime=${1:?Pass the absolute deploy/full staging directory}
demo_runtime=${2:?Pass an independent absolute demo staging directory}
[[ "$index_runtime" = /* && "$demo_runtime" = /* && "$demo_runtime" != / && "$demo_runtime" != "$index_runtime" ]]
[[ -d "$index_runtime/classes" && -d "$index_runtime/lib" ]]
jdbc="$HOME/.m2/repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar"
if [[ ! -r "$jdbc" ]]; then
    mvn -B -ntp dependency:get -Dartifact=com.mysql:mysql-connector-j:9.7.0 -Dtransitive=false
fi
mkdir -p "$demo_runtime"/{classes,lib,ops,schema,samples}
cp "$jdbc" "$demo_runtime/lib/"
javac --release 17 -cp "$index_runtime/classes:$index_runtime/lib/*" -d "$demo_runtime/classes" deploy/demo/DemoMain.java
(cd web && VITE_FULL_INDEX=1 VITE_WORKFLOW_DEMO=1 VITE_READ_ONLY=0 npm run build -- --outDir "$demo_runtime/web/dist" --emptyOutDir)
cp -R contract "$demo_runtime/"
cp deploy/demo/{create-demo-db.sh,certificate.sh,publish.sh,nginx-http.conf,nginx-tls.conf,scholar-demo-v1.service,scholar-demo-edge.service,scholar-demo-cert.service,scholar-demo-cert.timer} "$demo_runtime/ops/"
cp spring-runtime/src/main/resources/db/migration/{V1__initialize_storage,V4__catalog_relations}.sql "$demo_runtime/schema/"
cp samples/{new-profile-institution-proof,hu-ning-institution-proof}.png "$demo_runtime/samples/"
