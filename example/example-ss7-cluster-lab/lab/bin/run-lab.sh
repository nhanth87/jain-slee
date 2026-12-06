#!/usr/bin/env bash
# Active/active SS7 lab, end to end, recorded:
#   witness + ss7-1 + ss7-2 join the cluster; the MSC (jSS7 map-load client) drives USSD
#   dialogs over ONE M3UA AS loadshared across TWO ASPs (one SCTP association per node):
#     WARMUP    rate climbs linearly to TPS over WARMUP_S (JIT, pools, caches warm up)
#     STEADY    TPS on both nodes for STEADY_S
#     KILL      ss7-1 gets SIGKILL; ss7-2 takes over its SCTP endpoint A (NODE1_HOST:8011)
#     TAKEOVER  ss7-2 alone carries TPS for AFTER_S
#     COOLDOWN  the MSC has started all its dialogs, stops sending and drains in-flight ones
#
# Artifacts in artifacts/<run>/: ss7-cluster.pcapng (all SCTP of this host, M3UA/SCCP/TCAP/MAP
# decodable in Wireshark), lab.mp4 (4 panes, real time), events.log, node/MSC logs and
# the MSC per-second CSV.
#
# env: LAB_HOST or NODE1_HOST/NODE2_HOST/MSC_HOST/WITNESS_HOST (configs/lab.env.example),
#      JSS7_HOME (jSS7 j25 tree, map/load built), TPS (5000), WARMUP_S (30), STEADY_S (60),
#      AFTER_S (60), CAPTURE (1; 0 runs without a pcap — dumpcap needs group wireshark)
set -euo pipefail
LAB="$(cd "$(dirname "$0")/.." && pwd)"
TPS="${TPS:-5000}"
WARMUP_S="${WARMUP_S:-30}"
STEADY_S="${STEADY_S:-60}"
AFTER_S="${AFTER_S:-60}"
CAPTURE="${CAPTURE:-1}"
DRAIN_MS=30000
# Started dialogs: half rate over the linear warm-up, full rate after; the MSC stops
# sending once they are all out — that is the start of the cool-down.
DIALOGS=$(( TPS * WARMUP_S / 2 + TPS * (STEADY_S + AFTER_S + 5) ))
SESSION=ss7lab
RUN="$(date +%Y%m%d-%H%M%S)"
ART="${LAB}/artifacts/${RUN}"
mkdir -p "${ART}"
EVENTS="${ART}/events.log"

event() { printf '%s %s\n' "$(date +%H:%M:%S.%3N)" "$*" | tee -a "${EVENTS}"; }
phase() { printf '%s\n' "$*" > "${ART}/phase.txt"; event "PHASE $*"; }
wait_log() { # file pattern timeout-seconds
  local deadline=$((SECONDS + $3))
  until grep -qE "$2" "$1" 2>/dev/null; do
    (( SECONDS < deadline )) || { event "TIMEOUT waiting for /$2/ in $1"; return 1; }
    sleep 0.5
  done
}

stop_jvm() { # name pid — SIGTERM, wait for the shutdown hook, SIGKILL (and report) if it hangs
  local name="$1" pid="$2" waited=0
  [[ -n "${pid}" ]] && kill -0 "${pid}" 2>/dev/null || return 0
  kill -TERM "${pid}" 2>/dev/null || true
  while kill -0 "${pid}" 2>/dev/null && (( waited < 20 )); do sleep 1; waited=$((waited + 1)); done
  if kill -0 "${pid}" 2>/dev/null; then
    event "BUG: ${name} (pid ${pid}) did not stop within 20s of SIGTERM — killed; see its log"
    kill -KILL "${pid}" 2>/dev/null || true
  fi
}

cleanup() {
  local rc=$?  # the script's own status: the trap's last test must not replace it
  # Stop the JVMs explicitly: a pane killed with its session only gets SIGHUP, and a JVM
  # whose shutdown hook hangs would outlive the lab (2026-12-01: an ss7-1 left spinning).
  stop_jvm ss7-1 "${NODE1_PID:-}"
  stop_jvm ss7-2 "${NODE2_PID:-}"
  stop_jvm msc "${MSC_PID:-}"
  tmux kill-session -t "${SESSION}" 2>/dev/null || true
  stop_jvm witness "${WITNESS_PID:-}"
  [[ -n "${DUMPCAP_PID:-}" ]] && kill -INT "${DUMPCAP_PID}" 2>/dev/null || true
  [[ -n "${RECORDER_PID:-}" ]] && { touch "${ART}/stop"; wait "${RECORDER_PID}" 2>/dev/null || true; }
  exit "${rc}"
}
trap cleanup EXIT

if tmux has-session -t "${SESSION}" 2>/dev/null; then
  echo "error: tmux session ${SESSION} already exists" >&2
  exit 1
fi
rm -rf "${LAB}/run" "${LAB}/logs"
mkdir -p "${LAB}/run" "${LAB}/logs"
source "${LAB}/bin/lab-env.sh"   # validates the addresses, renders run/configs

if [[ "${CAPTURE}" == 1 ]]; then
  CAPTURE_CMD="dumpcap -q -i any -f sctp -w '${ART}/ss7-cluster.pcapng'"
  if [[ -x /usr/bin/dumpcap ]] && /usr/bin/dumpcap -D >/dev/null 2>&1; then
    bash -c "exec ${CAPTURE_CMD}" 2>"${ART}/dumpcap.err" &
  elif getent group wireshark | grep -qw "$(id -un)"; then
    # Member of wireshark, but this login session predates it. sg (shadow) is not on every
    # distribution; newgrp (util-linux) reads the command from stdin and keeps the PID.
    if command -v sg >/dev/null; then
      sg wireshark -c "exec ${CAPTURE_CMD}" 2>"${ART}/dumpcap.err" &
    else
      newgrp wireshark <<< "exec ${CAPTURE_CMD}" 2>"${ART}/dumpcap.err" &
    fi
  else
    echo "error: dumpcap needs group wireshark: sudo usermod -aG wireshark $(id -un) (or CAPTURE=0)" >&2
    exit 1
  fi
  DUMPCAP_PID=$!
  sleep 2
  kill -0 "${DUMPCAP_PID}" 2>/dev/null || { echo "error: capture did not start: $(cat "${ART}/dumpcap.err")" >&2; exit 1; }
fi

tmux new-session -d -s "${SESSION}" -x 200 -y 52 -n lab
tmux set-option -t "${SESSION}" remain-on-exit on
tmux set-option -t "${SESSION}" pane-border-status top
tmux set-option -t "${SESSION}" pane-border-format ' #{pane_title} '
tmux split-window -t "${SESSION}:lab.0" -h
tmux split-window -t "${SESSION}:lab.0" -v
tmux split-window -t "${SESSION}:lab.2" -v
# panes: 0 top-left, 1 bottom-left, 2 top-right, 3 bottom-right
tmux select-pane -t "${SESSION}:lab.0" -T "ss7-1  (ra-jss7, endpoint A ${NODE1_HOST}:8011, OTID [1, 1e9])"
tmux select-pane -t "${SESSION}:lab.2" -T "ss7-2  (ra-jss7, endpoint B ${NODE2_HOST}:8012, OTID [1e9+1, 2e9], standby for A)"
tmux select-pane -t "${SESSION}:lab.1" -T "MSC  (jSS7 map-load USSD client, ${TPS} TPS, 1 AS / 2 ASPs loadshare)"
tmux select-pane -t "${SESSION}:lab.3" -T "kernel SCTP associations (/proc/net/sctp) — who serves each endpoint"

phase "BOOT  witness + ss7-1 + ss7-2 join the cluster"
python3 -I "${LAB}/bin/record-panes.py" "${SESSION}" "${ART}/frames.jsonl" "${ART}/stop" 0.5 &
RECORDER_PID=$!
tmux send-keys -t "${SESSION}:lab.3" "exec python3 -I '${LAB}/bin/sctp-assocs.py'" Enter

"${LAB}/bin/run-witness.sh" > "${LAB}/logs/witness.console" 2>&1 &
WITNESS_PID=$!
event "witness started pid=${WITNESS_PID}"
sleep 3
tmux send-keys -t "${SESSION}:lab.0" "exec '${LAB}/bin/run-node.sh' 1" Enter
tmux send-keys -t "${SESSION}:lab.2" "exec '${LAB}/bin/run-node.sh' 2" Enter
wait_log "${LAB}/logs/ss7-1.log" 'ra-jss7 active' 90
wait_log "${LAB}/logs/ss7-2.log" 'ra-jss7 active' 90
NODE1_PID="$(tmux display -p -t "${SESSION}:lab.0" '#{pane_pid}')"
NODE2_PID="$(tmux display -p -t "${SESSION}:lab.2" '#{pane_pid}')"
event "ss7-1 pid=${NODE1_PID} active; ss7-2 pid=${NODE2_PID} active"
wait_log "${LAB}/logs/ss7-2.log" 'members=3' 30

phase "TRAFFIC  MSC starting: ${DIALOGS} USSD dialogs, warm-up ${WARMUP_S}s to ${TPS} TPS"
tmux send-keys -t "${SESSION}:lab.1" "cd '${LAB}/run' && TPS=${TPS} DIALOGS=${DIALOGS} RAMP_S=${WARMUP_S} DRAIN_MS=${DRAIN_MS} exec '${LAB}/bin/run-msc.sh'" Enter
MSC_PID="$(tmux display -p -t "${SESSION}:lab.1" '#{pane_pid}')"
wait_log "${LAB}/logs/ss7-1.log" 'begins/s=[1-9]' 120
wait_log "${LAB}/logs/ss7-2.log" 'begins/s=[1-9]' 30
event "traffic flowing on both nodes"
phase "WARMUP  rate climbing to ${TPS} TPS over ${WARMUP_S}s"
sleep "${WARMUP_S}"
phase "STEADY  ${TPS} TPS on ss7-1 + ss7-2"
sleep "${STEADY_S}"

phase "KILL  kill -9 ss7-1 (pid ${NODE1_PID})"
kill -9 "${NODE1_PID}"
event "SIGKILL sent to ss7-1 pid=${NODE1_PID}"
if wait_log "${LAB}/logs/ss7-2.log" "took over SCTP endpoint ${NODE1_HOST}:8011" 60; then
  event "ss7-2 took over endpoint ${NODE1_HOST}:8011"
fi
phase "TAKEOVER  ss7-2 serves endpoint A and B — ${TPS} TPS on one node"
sleep "${AFTER_S}"

phase "COOLDOWN  MSC sends its last dialogs, then drains in-flight ones"
deadline=$((SECONDS + 60 + DRAIN_MS / 1000))
while [[ "$(tmux display -p -t "${SESSION}:lab.1" '#{pane_dead}')" != 1 ]] && (( SECONDS < deadline )); do
  sleep 1
done
if [[ "$(tmux display -p -t "${SESSION}:lab.1" '#{pane_dead}')" == 1 ]]; then
  event "MSC finished: all dialogs started and drained"
else
  event "MSC still running after the cool-down window — stopping it"
  kill -TERM "${MSC_PID}" 2>/dev/null || true
  sleep 3
fi
phase "STOP  collecting artifacts"
sleep 2
touch "${ART}/stop"
wait "${RECORDER_PID}" 2>/dev/null || true
RECORDER_PID=
if [[ -n "${DUMPCAP_PID:-}" ]]; then
  kill -INT "${DUMPCAP_PID}" 2>/dev/null || true
  wait "${DUMPCAP_PID}" 2>/dev/null || true
fi
DUMPCAP_PID=
for p in 0 1 2 3; do tmux capture-pane -p -t "${SESSION}:lab.${p}" -S - > "${ART}/pane-${p}.txt" || true; done
stop_jvm ss7-2 "${NODE2_PID}"
stop_jvm ss7-1 "${NODE1_PID}"
stop_jvm msc "${MSC_PID:-}"
tmux kill-session -t "${SESSION}" 2>/dev/null || true
stop_jvm witness "${WITNESS_PID}"
NODE1_PID= NODE2_PID= MSC_PID= WITNESS_PID=
cp -r "${LAB}/logs" "${ART}/logs"
cp "${LAB}"/run/msc/*.csv "${LAB}"/run/msc/*.log "${ART}/" 2>/dev/null || true
event "artifacts in ${ART}"
python3 -I "${LAB}/bin/render-video.py" "${ART}/frames.jsonl" "${ART}/lab.mp4"
echo "${ART}"
