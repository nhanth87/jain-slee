#!/usr/bin/env bash
# Directory distribution (Digicom-ET standard) — never a WAR:
#   dist/ss7-cluster-lab/
#     ss7-cluster-lab.jar   thin app jar
#     lib/                  runtime jars
#     bin/                  run-node.sh 1|2, run-witness.sh, run-msc.sh, run-lab.sh
#     configs/              *.json.tmpl (rendered per run from lab.env), lab.env.example, log4j2-node.xml
#     logs/                 empty at package time
set -euo pipefail
EXAMPLE="$(cd "$(dirname "$0")/.." && pwd)"
cd "${EXAMPLE}"
source lab/bin/java25.sh
export JAVA_HOME PATH="${JAVA_HOME}/bin:${PATH}"
mvn -B -ntp -o clean package -DskipTests
DIST="${EXAMPLE}/dist/ss7-cluster-lab"
rm -rf "${DIST}/lib" "${DIST}/bin" "${DIST}/configs" "${DIST}/ss7-cluster-lab.jar"
mkdir -p "${DIST}/lib" "${DIST}/logs"
cp target/example-ss7-cluster-lab.jar "${DIST}/ss7-cluster-lab.jar"
cp target/lib/*.jar "${DIST}/lib/"
cp -r lab/bin lab/configs "${DIST}/"
# The repo does not track file modes (core.fileMode=false): a fresh checkout has no exec bits.
chmod +x "${DIST}"/bin/*.sh "${DIST}"/bin/*.py
echo "dist ready: ${DIST} ($(ls "${DIST}/lib" | wc -l) jars)"
