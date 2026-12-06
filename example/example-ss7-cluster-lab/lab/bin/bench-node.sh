#!/usr/bin/env bash
# Capacity bench of ONE ss7 node (node 1) driven by the MSC load client — no tmux, no video.
#   LAB_CLUSTER=false  no clustering: the RA + SBB baseline (default)
#   LAB_CLUSTER=true   node 1 in a cluster with the witness (no node 2)
#   EVENT_DELIVERY     SYNC | ASYNC_COMMIT (router delivery mode)
# Usage: TPS=2000 SECONDS_AT_RATE=40 LAB_HOST=<dns> JSS7_HOME=<jss7> bench-node.sh
# Prints the node's stats line every 5 s and, at the end, CPU used per process.
set -euo pipefail
LAB="$(cd "$(dirname "$0")/.." && pwd)"
source "${LAB}/bin/java25.sh"
source "${LAB}/bin/lab-env.sh"
TPS="${TPS:-1000}"
AT_RATE="${SECONDS_AT_RATE:-40}"
RAMP="${RAMP_S:-10}"
export LAB_CLUSTER="${LAB_CLUSTER:-false}" EVENT_DELIVERY="${EVENT_DELIVERY:-SYNC}"
mkdir -p "${LAB}/logs"
: > "${LAB}/logs/ss7-1.log"

pids=()
stop_all() {
  for p in "${pids[@]}"; do kill -TERM "$p" 2>/dev/null || true; done
  for p in "${pids[@]}"; do
    for _ in $(seq 1 20); do kill -0 "$p" 2>/dev/null || break; sleep 1; done
    if kill -0 "$p" 2>/dev/null; then echo "BUG: pid $p did not stop on SIGTERM — killed"; kill -KILL "$p"; fi
  done
}
trap stop_all EXIT

if [[ "${LAB_CLUSTER}" == true ]]; then
  "${LAB}/bin/run-witness.sh" > "${LAB}/logs/witness.console" 2>&1 & pids+=($!)
fi
"${LAB}/bin/run-node.sh" 1 > "${LAB}/logs/ss7-1.console" 2>&1 & NODE=$!; pids+=($NODE)
deadline=$(( SECONDS + 90 ))
until grep -q 'ra-jss7 active' "${LAB}/logs/ss7-1.log" 2>/dev/null; do
  kill -0 "$NODE" 2>/dev/null || { echo "node 1 died:"; grep -m3 'ERROR' "${LAB}/logs/ss7-1.log"; exit 1; }
  (( SECONDS < deadline )) || { echo "node 1 not active within 90 s"; exit 1; }
  sleep 0.5
done

cpu_of() { awk '{r+=$1} END {print r+0}' /proc/"$1"/task/*/schedstat 2>/dev/null || echo 0; }
DIALOGS=$(( TPS * RAMP / 2 + TPS * AT_RATE ))
# One node under test: the MSC's AS has only the link to it. With the lab's two-link
# loadshare AS and node 2 absent, part of the traffic was handed to a dead ASP.
MSC_CONFIG="${MSC_CONFIG:-msc-peer-single.json}" TPS="${TPS}" DIALOGS="${DIALOGS}" RAMP_S="${RAMP}" DRAIN_MS=15000 \
  "${LAB}/bin/run-msc.sh" > "${LAB}/logs/msc.console" 2>&1 & MSC=$!; pids+=($MSC)

sleep "$(( RAMP + 15 ))"                  # warm-up + JIT settling, then measure
n0=$(cpu_of "$NODE"); m0=$(cpu_of "$MSC"); t0=$(date +%s%N)
for _ in $(seq 1 4); do sleep 5; grep 'l.stats' "${LAB}/logs/ss7-1.log" | tail -1 | sed -E 's/.*l.stats //;s/ by-type=.*//'; done
n1=$(cpu_of "$NODE"); m1=$(cpu_of "$MSC"); t1=$(date +%s%N)
wall=$(( t1 - t0 ))
awk -v n=$(( n1 - n0 )) -v m=$(( m1 - m0 )) -v w="$wall" -v tps="$TPS" 'BEGIN {
  printf "CPU over the last %.0f s: ss7-1 %.2f cores (%.0f us per dialog at %d TPS), msc %.2f cores\n",
    w/1e9, n/w, n/w*1e6/tps, tps, m/w }'
vmstat 1 2 | tail -1 | awk '{printf "host: run-queue=%s us=%s sy=%s id=%s\n", $1, $13, $14, $15}'
wait "$MSC" || true
sed -n '/FINAL/,$p' "${LAB}/logs/msc.console" | sed 's/\x1b\[[0-9;]*[A-Za-z]//g' | head -12
