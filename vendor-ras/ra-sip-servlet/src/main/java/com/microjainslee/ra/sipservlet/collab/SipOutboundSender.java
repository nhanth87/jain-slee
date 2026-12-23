package com.microjainslee.ra.sipservlet.collab;

import com.microjainslee.ra.sipservlet.command.SipOutboundCommand;

/**
 * Sends an outbound SIP command onto the wire.
 * Injected at wiring time to decouple the RA from its transport stack.
 */
@FunctionalInterface
public interface SipOutboundSender {
    /**
     * Send the given command via the appropriate transport.
     *
     * @return {@code true} when the command was executed (put on the wire), {@code false} when the RA could
     *         not execute it and rejected it — the caller surfaces that rejection to the SBB instead of
     *         silently dropping the command.
     */
    boolean send(SipOutboundCommand cmd);
}
