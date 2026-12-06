#!/usr/bin/env bash
# The MSC side: jSS7 map-load USSD client (rate-limited) on one AS over two ASPs,
# one SCTP association to each node. Needs the jSS7 tree (JSS7_HOME) built:
#   cd $JSS7_HOME/map/load && mvn -o compile dependency:build-classpath -Dmdep.outputFile=target/runtime.cp
set -euo pipefail
LAB="$(cd "$(dirname "$0")/.." && pwd)"
source "${LAB}/bin/java25.sh"
source "${LAB}/bin/lab-env.sh"
lab_require_local MSC_HOST
JSS7_HOME="${JSS7_HOME:?set JSS7_HOME to the jSS7 j25 tree}"
LOAD="${JSS7_HOME}/map/load"
CP_FILE="${LOAD}/target/runtime.cp"
[[ -f "${CP_FILE}" ]] || { echo "error: ${CP_FILE} missing — build map/load first (see header)" >&2; exit 1; }
TPS="${TPS:-5000}"
DIALOGS="${DIALOGS:-1500000}"  # RAMP_S: warm-up seconds; DRAIN_MS: cool-down drain bound
mkdir -p "${LAB}/run/msc"
cd "${LAB}/run/msc"
exec "${JAVA}" -Xms2g -Xmx2g -XX:+UseZGC \
  --add-modules jdk.sctp --enable-native-access=ALL-UNNAMED \
  -Djava.net.preferIPv4Stack=true \
  -Dlog4j2.configurationFile="${LOAD}/log4j2-client.xml" \
  -Dss7.load.ndialogs="${DIALOGS}" -Dss7.load.rateLimit="${TPS}" \
  -Dss7.load.rampUp="${RAMP_S:-0}" -Dss7.load.drainTimeoutMs="${DRAIN_MS:-30000}" \
  -cp "${LOAD}/target/classes:$(cat "${CP_FILE}")" \
  org.restcomm.protocols.ss7.map.load.ussd.Client "${LAB}/run/configs/${MSC_CONFIG:-msc-peer.json}"
