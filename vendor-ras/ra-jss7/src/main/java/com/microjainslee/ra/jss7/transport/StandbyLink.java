/*
 * micro-jainslee 1.2.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.jss7.transport;

import java.util.Objects;

import org.restcomm.protocols.ss7.config.Ss7Config;

/**
 * An SCTP link that belongs to <b>another</b> cluster node and that this node may
 * take over when that node leaves the cluster (ADR 0007, SCTP endpoint failover).
 *
 * <p>The link is wired into the local jSS7 stack at start — SCTP server/association
 * and its M3UA ASP assigned to {@code applicationServer} — but it is <b>not
 * started</b>: nothing binds {@code link.local()} while its owner is alive. When the
 * {@code SctpEndpointFailoverCoordinator} CAS-claims the orphaned endpoint lease, the
 * RA starts it ({@link Ss7Stack#activateStandbyLink(String)}), so the peer's
 * association to that endpoint comes back up on this node.
 *
 * @param link              the owner node's link, verbatim (same local endpoint, same peer)
 * @param applicationServer the local M3UA AS the link's ASP joins; it must exist in
 *                          this node's configuration with the routing context the peer uses
 */
public record StandbyLink(Ss7Config.Link link, String applicationServer) {

    public StandbyLink {
        Objects.requireNonNull(link, "link");
        if (link.name() == null || link.name().isBlank()) {
            throw new IllegalArgumentException("standby link needs a name");
        }
        if (link.local() == null || link.local().isBlank()) {
            throw new IllegalArgumentException("standby link " + link.name() + " needs a local endpoint");
        }
        if (link.peer() == null || link.peer().isBlank()) {
            throw new IllegalArgumentException("standby link " + link.name() + " needs a peer endpoint");
        }
        if (applicationServer == null || applicationServer.isBlank()) {
            throw new IllegalArgumentException("standby link " + link.name() + " needs an application server");
        }
    }

    /** {@code ip:port} the link binds — the key of its endpoint lease. */
    public String endpoint() {
        return link.local();
    }

    public boolean isServer() {
        return "SERVER".equalsIgnoreCase(link.type());
    }

    public String serverName() {
        return link.name() + "-srv";
    }

    public String aspName() {
        return link.name() + "-ASP";
    }
}
