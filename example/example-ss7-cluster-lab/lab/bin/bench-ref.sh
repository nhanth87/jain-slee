#!/usr/bin/env bash
# Reference bench: the jSS7 USSD load SERVER (no micro-jainslee) on node 1's address with
# node 1's own SS7 config, driven by the same MSC load client. Same two-step USSD dialog
# as the lab SBB (PUSSR -> USSR -> USS-Response -> PUSS-Response + END). Compare its
# dialogs/s with bench-node.sh at the same TPS: the difference is micro-jainslee + ra-jss7.
# Usage: TPS=2000 SECONDS_AT_RATE=40 LAB_HOST=<dns> JSS7_HOME=<jss7> bench-ref.sh
set -euo pipefail
LAB="$(cd "$(dirname "$0")/.." && pwd)"
source "${LAB}/bin/java25.sh"
source "${LAB}/bin/lab-env.sh"
lab_require_local NODE1_HOST
JSS7_HOME="${JSS7_HOME:?set JSS7_HOME to the jSS7 j25 tree}"
LOAD="${JSS7_HOME}/map/load"
TPS="${TPS:-1000}"
AT_RATE="${SECONDS_AT_RATE:-40}"
RAMP="${RAMP_S:-10}"
WORK="${LAB}/run/ref-server"
rm -rf "${WORK}" && mkdir -p "${WORK}" "${LAB}/logs"
# The load server looks its link up by the fixed name "serverLink": node 1's config with
# that one name changed — same addresses, M3UA AS, SCCP and TCAP settings.
REF_CONFIG="${WORK}/ref-server.json"
sed 's/"linkA"/"serverLink"/g' "${LAB}/run/configs/node-1.json" > "${REF_CONFIG}"

pids=()
stop_all() {
  for p in "${pids[@]}"; do kill -TERM "$p" 2>/dev/null || true; done
  for p in "${pids[@]}"; do
    for _ in $(seq 1 20); do kill -0 "$p" 2>/dev/null || break; sleep 1; done
    kill -0 "$p" 2>/dev/null && { echo "BUG: pid $p did not stop on SIGTERM — killed"; kill -KILL "$p"; }
  done
  return 0
}
trap stop_all EXIT

(cd "${WORK}" && exec "${JAVA}" -Xms1g -Xmx1g -XX:+UseZGC \
  --add-modules jdk.sctp --enable-native-access=ALL-UNNAMED -Djava.net.preferIPv4Stack=true \
  -Dlog4j2.configurationFile="${LOAD}/log4j2-server.xml" \
  -cp "${LOAD}/target/classes:$(cat "${LOAD}/target/runtime.cp")" \
  org.restcomm.protocols.ss7.map.load.ussd.Server "${REF_CONFIG}") \
  > "${LAB}/logs/ref-server.console" 2>&1 & SRV=$!; pids+=($SRV)
sleep 8
kill -0 "$SRV" 2>/dev/null || { echo "reference server died:"; grep -m3 -A2 ERROR "${WORK}/server.log"; exit 1; }

cpu_of() { awk '{r+=$1} END {print r+0}' /proc/"$1"/task/*/schedstat 2>/dev/null || echo 0; }
DIALOGS=$(( TPS * RAMP / 2 + TPS * AT_RATE ))
# One node under test: the MSC's AS has only the link to it. With the lab's two-link
# loadshare AS and node 2 absent, part of the traffic was handed to a dead ASP.
MSC_CONFIG="${MSC_CONFIG:-msc-peer-single.json}" TPS="${TPS}" DIALOGS="${DIALOGS}" RAMP_S="${RAMP}" DRAIN_MS=15000 \
  "${LAB}/bin/run-msc.sh" > "${LAB}/logs/msc.console" 2>&1 & MSC=$!; pids+=($MSC)
sleep "$(( RAMP + 15 ))"
s0=$(cpu_of "$SRV"); m0=$(cpu_of "$MSC"); t0=$(date +%s%N)
sleep 20
s1=$(cpu_of "$SRV"); m1=$(cpu_of "$MSC"); t1=$(date +%s%N)
wait "$MSC" || true
awk -v s=$(( s1 - s0 )) -v m=$(( m1 - m0 )) -v w=$(( t1 - t0 )) -v tps="$TPS" 'BEGIN {
  printf "CPU over 20 s at rate: jss7-server %.2f cores (%.0f us per dialog at %d TPS), msc %.2f cores\n",
    s/w, s/w*1e6/tps, tps, m/w }'
sed -n '/FINAL/,$p' "${LAB}/logs/msc.console" | sed 's/\x1b\[[0-9;]*[A-Za-z]//g' | head -12
