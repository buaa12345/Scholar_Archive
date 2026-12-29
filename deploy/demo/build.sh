#!/bin/bash
# Build from the repository after building deploy/full and installing Vue dependencies.
set -euo pipefail
cd "$(dirname "$0")/../.."
index_runtime=${1:?Pass the absolute deploy/full staging directory}
demo_runtime=${2:?Pass an independent absolute demo staging directory}
[[ "$index_runtime" = /* && "$demo_runtime" = /* && "$demo_runtime" != / && "$demo_runtime" != "$index_runtime" ]]
[[ -d "$index_runtime/classes" && -d "$index_runtime/lib" ]]
mkdir -p "$demo_runtime"/{classes,lib,ops,schema,samples}
# Use the same resolved dependencies as the packaged online service.
python3 - "$demo_runtime/lib" <<'PY'
from pathlib import Path
from zipfile import ZipFile
import sys
with ZipFile("online/target/asap-online.jar") as app:
    for lib in ("mysql-connector-j", "HikariCP", "slf4j-api", "esdk-obs-java-bundle"):
        [entry] = [name for name in app.namelist() if name.startswith("BOOT-INF/lib/"+lib+"-") and name.endswith(".jar")]
        (Path(sys.argv[1])/(lib+".jar")).write_bytes(app.read(entry))
PY
javac --release 17 -cp "$index_runtime/classes:$index_runtime/lib/*:$demo_runtime/lib/*" -d "$demo_runtime/classes" \
    spring-runtime/src/main/java/asap/spring/ObsObjects.java deploy/demo/DemoMain.java
(cd web && VITE_FULL_INDEX=1 VITE_WORKFLOW_DEMO=1 VITE_READ_ONLY=0 npm run build -- --outDir "$demo_runtime/web/dist" --emptyOutDir)
cp -R contract "$demo_runtime/"
cp deploy/demo/{create-demo-db.sh,certificate.sh,publish.sh,nginx-http.conf,nginx-tls.conf,scholar-demo-v1.service,scholar-demo-edge.service,scholar-demo-cert.service,scholar-demo-cert.timer} "$demo_runtime/ops/"
cp spring-runtime/src/main/resources/db/migration/{V1__initialize_storage,V4__catalog_relations}.sql "$demo_runtime/schema/"
cp samples/{new-profile-institution-proof,hu-ning-institution-proof}.png "$demo_runtime/samples/"
