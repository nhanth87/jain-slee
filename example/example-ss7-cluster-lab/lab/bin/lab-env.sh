# Sourced by the lab scripts (LAB must be set). Resolves the component addresses from
# configs/lab.env or the environment — DNS names or IPs configured on an interface,
# never loopback — and renders configs/*.tmpl into run/configs/.
lab_die() { echo "error: $*" >&2; exit 1; }

if [[ -f "${LAB}/configs/lab.env" ]]; then
  # shellcheck disable=SC1091
  source "${LAB}/configs/lab.env"
fi
NODE1_HOST="${NODE1_HOST:-${LAB_HOST:-}}"
NODE2_HOST="${NODE2_HOST:-${LAB_HOST:-}}"
MSC_HOST="${MSC_HOST:-${LAB_HOST:-}}"
WITNESS_HOST="${WITNESS_HOST:-${LAB_HOST:-}}"

lab_resolve() { # var-name -> prints IPv4, dies on unresolvable or loopback
  local var="$1" host="${!1}" ip
  [[ -n "${host}" ]] || lab_die "set LAB_HOST or ${var}: a DNS name or a configured IP (see configs/lab.env.example)"
  ip="$(getent ahostsv4 "${host}" | awk 'NR==1 {print $1}')"
  [[ -n "${ip}" ]] || lab_die "${var}=${host} does not resolve"
  case "${ip}" in
    127.*|0.*) lab_die "${var}=${host} resolves to ${ip} (loopback); use a DNS name or an IP configured on an interface" ;;
  esac
  printf '%s\n' "${ip}"
}

lab_require_local() { # var-name: the component runs here, so its address must be on a local interface
  local var="$1" ip
  ip="$(lab_resolve "${var}")"
  ip -4 -o addr show | awk '{print $4}' | cut -d/ -f1 | grep -qxF "${ip}" \
    || lab_die "${var}=${!var} (${ip}) is not configured on any interface of this host"
}

for v in NODE1_HOST NODE2_HOST MSC_HOST WITNESS_HOST; do lab_resolve "$v" > /dev/null; done
CLUSTER_HOSTS="${NODE1_HOST}[7800],${NODE2_HOST}[7801],${WITNESS_HOST}[7802]"
# M3UA heartbeat (BEAT / BEAT ACK) on every link of the nodes and of the MSC. A side that
# gets no M3UA message for M3UA_HEARTBEAT_MS sends BEAT; after three unanswered ones it
# restarts the association, so the ASP goes down and the AS routes over the other one.
# Without it a link whose packets are dropped (node up, connection blocked) is only found
# by the kernel's SCTP retransmission limit, about a minute with Linux defaults.
M3UA_HEARTBEAT="${M3UA_HEARTBEAT:-false}"
M3UA_HEARTBEAT_MS="${M3UA_HEARTBEAT_MS:-10000}"
export NODE1_HOST NODE2_HOST MSC_HOST WITNESS_HOST CLUSTER_HOSTS M3UA_HEARTBEAT M3UA_HEARTBEAT_MS

RENDERED="${LAB}/run/configs"
mkdir -p "${RENDERED}"
for tmpl in "${LAB}"/configs/*.tmpl; do
  out="${RENDERED}/$(basename "${tmpl}" .tmpl)"
  sed -e "s|\${NODE1_HOST}|${NODE1_HOST}|g" -e "s|\${NODE2_HOST}|${NODE2_HOST}|g" \
      -e "s|\${MSC_HOST}|${MSC_HOST}|g" -e "s|\${WITNESS_HOST}|${WITNESS_HOST}|g" \
      -e "s|\${M3UA_HEARTBEAT}|${M3UA_HEARTBEAT}|g" -e "s|\${M3UA_HEARTBEAT_MS}|${M3UA_HEARTBEAT_MS}|g" \
      "${tmpl}" > "${out}.$$" && mv -f "${out}.$$" "${out}"
done
