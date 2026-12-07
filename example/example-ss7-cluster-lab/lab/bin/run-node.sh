#!/usr/bin/env bash
# Start SS7 node 1 or 2 (micro-jainslee + ra-jss7, cluster member ss7-<n>).
#   REPLICATION_DELAY_MS  write-behind window of the dialog state (default 100; 0 = every dialog)
#   OVERLOAD_CONTROL      refuse new dialogs while the node is behind (default true)
set -euo pipefail
N="${1:?usage: run-node.sh 1|2}"
LAB="$(cd "$(dirname "$0")/.." && pwd)"
source "${LAB}/bin/java25.sh"
source "${LAB}/bin/lab-env.sh"
HOST_VAR="NODE${N}_HOST"
lab_require_local "${HOST_VAR}"
WORK="${LAB}/run/node-${N}"
mkdir -p "${WORK}" "${LAB}/logs"
# jSS7 persists SCTP/M3UA/SCCP state to user.dir: one working directory per node.
cd "${WORK}"
exec "${JAVA}" -Xms1g -Xmx1g -XX:+UseZGC \
  --add-modules jdk.sctp --enable-native-access=ALL-UNNAMED \
  -Djava.net.preferIPv4Stack=true \
  -Djava.util.logging.manager=org.apache.logging.log4j.jul.LogManager \
  -Dorg.jboss.logging.provider=log4j2 \
  -Dlog4j2.configurationFile="${LAB}/configs/log4j2-node.xml" \
  -Dlab.log.dir="${LAB}/logs" \
  -Dlab.node.id="ss7-${N}" \
  -Dlab.event.delivery="${EVENT_DELIVERY:-SYNC}" \
  -Dlab.cluster="${LAB_CLUSTER:-true}" \
  -Dlab.replication.delay.ms="${REPLICATION_DELAY_MS:-100}" \
  -Dlab.overload.control="${OVERLOAD_CONTROL:-true}" \
  -Dlab.cluster.hosts="${CLUSTER_HOSTS}" \
  -Djgroups.bind.address="${!HOST_VAR}" -Djgroups.tcp.port=$((7799 + N)) \
  -Dlab.ss7.config="${LAB}/run/configs/node-${N}.json" \
  -Dlab.ss7.standby="${LAB}/run/configs/node-${N}-standby.json" \
  -cp "${LAB}/ss7-cluster-lab.jar:${LAB}/lib/*" \
  com.example.ss7clusterlab.ClusterLabNode
