/*
 * micro-jainslee 1.2.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.jss7.cluster;

/** Link lifecycle, called on the endpoint takeover executor. */
public interface SctpEndpointBinder {
    void activate(String endpointKey, long generation) throws Exception;

    /** Return only once the local endpoint is down. Must also clean up partial activation. */
    void deactivate(String endpointKey) throws Exception;

    /** Peer-facing readiness, not just local ASP/association start. Called by status readers. */
    boolean isServing(String endpointKey);
}
