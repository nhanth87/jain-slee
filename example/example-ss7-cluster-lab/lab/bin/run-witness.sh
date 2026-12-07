#!/usr/bin/env bash
# Third cluster member: votes on ra-jss7 leases, runs no RA (ADR 0007 D12).
set -euo pipefail
LAB="$(cd "$(dirname "$0")/.." && pwd)"
source "${LAB}/bin/java25.sh"
source "${LAB}/bin/lab-env.sh"
lab_require_local WITNESS_HOST
mkdir -p "${LAB}/run/witness" "${LAB}/logs"
cd "${LAB}/run/witness"
exec "${JAVA}" -Xms256m -Xmx256m \
  -Djava.net.preferIPv4Stack=true \
  -Djava.util.logging.manager=org.apache.logging.log4j.jul.LogManager \
  -Dorg.jboss.logging.provider=log4j2 \
  -Dlog4j2.configurationFile="${LAB}/configs/log4j2-node.xml" \
  -Dlab.log.dir="${LAB}/logs" -Dlab.node.id=witness-1 \
  -Dmicrojainslee.container.cluster-node-id=witness-1 \
  -Dmicrojainslee.container.cluster-stack=tcp \
  -Dmicrojainslee.container.cluster-initial-hosts="${CLUSTER_HOSTS}" \
  -Dmicrojainslee.witness.ra-names=ra-jss7 \
  -Djgroups.bind.address="${WITNESS_HOST}" -Djgroups.tcp.port=7802 \
  -cp "${LAB}/ss7-cluster-lab.jar:${LAB}/lib/*" \
  com.microjainslee.cluster.ClusterWitness
