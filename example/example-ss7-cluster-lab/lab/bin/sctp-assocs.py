#!/usr/bin/env python3
"""Live view of the lab's SCTP associations, straight from the kernel.

Every second: each association in /proc/net/sctp/assocs whose local or remote port is
a lab endpoint, the process that owns its socket (inode -> /proc/<pid>/fd) and that
process's lab role (ss7-1 / ss7-2 / msc). This is the ground truth the video shows when
node 1 dies: the association to endpoint A (:8011) comes back owned by ss7-2's PID.
"""
import os
import sys
import time

ENDPOINT_PORTS = {8011: "endpoint A (ss7-1) :8011", 8012: "endpoint B (ss7-2) :8012"}
STATE = {"1": "ESTABLISHED", "2": "COOKIE_WAIT", "3": "COOKIE_ECHOED", "4": "ESTABLISHED",
         "5": "SHUTDOWN_PENDING", "6": "SHUTDOWN_SENT", "7": "SHUTDOWN_RECEIVED", "8": "SHUTDOWN_ACK_SENT"}


def socket_owners():
    owners = {}
    for pid in os.listdir("/proc"):
        if not pid.isdigit():
            continue
        try:
            fds = os.listdir(f"/proc/{pid}/fd")
        except OSError:
            continue
        for fd in fds:
            try:
                target = os.readlink(f"/proc/{pid}/fd/{fd}")
            except OSError:
                continue
            if target.startswith("socket:["):
                owners[target[8:-1]] = int(pid)
    return owners


def role(pid, cache={}):
    if pid in cache:
        return cache[pid]
    try:
        cmd = open(f"/proc/{pid}/cmdline", "rb").read().replace(b"\0", b" ").decode(errors="replace")
    except OSError:
        return "?"
    name = "?"
    for token in cmd.split():
        if token.startswith("-Dlab.node.id="):
            name = token.split("=", 1)[1]
    if "map.load.ussd.Client" in cmd:
        name = "msc"
    cache[pid] = name
    return name


def rows():
    out = []
    try:
        lines = open("/proc/net/sctp/assocs").read().splitlines()[1:]
    except OSError as e:
        return [f"cannot read /proc/net/sctp/assocs: {e}"]
    owners = socket_owners()
    for line in lines:
        f = line.split()
        # ASSOC SOCK STY SST ST HBKT ASSOC-ID TX_QUEUE RX_QUEUE UID INODE LPORT RPORT LADDRS <-> RADDRS ...
        try:
            st, inode, lport, rport = f[4], f[10], int(f[11]), int(f[12])
            arrow = f.index("<->")
            laddr, raddr = f[13].lstrip("*"), f[arrow + 1].lstrip("*")
        except (IndexError, ValueError):
            continue
        if lport not in ENDPOINT_PORTS:
            continue  # show the node (server) side only
        pid = owners.get(inode)
        who = role(pid) if pid else "?"
        out.append(f"{ENDPOINT_PORTS[lport]:<28} <- {raddr}:{rport:<5}  {STATE.get(st, st):<11}  "
                   f"served by {who} (pid {pid})")
    return out or ["(no SCTP association on endpoint A :8011 / endpoint B :8012)"]


def main():
    while True:
        lines = rows()
        sys.stdout.write("\x1b[H\x1b[2J")
        sys.stdout.write(time.strftime("%H:%M:%S") + "  SCTP associations (kernel /proc/net/sctp)\n\n")
        sys.stdout.write("\n".join(sorted(lines)) + "\n")
        sys.stdout.flush()
        time.sleep(1)


if __name__ == "__main__":
    main()
