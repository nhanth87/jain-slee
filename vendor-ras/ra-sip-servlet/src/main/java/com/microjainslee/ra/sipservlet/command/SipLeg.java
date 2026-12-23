package com.microjainslee.ra.sipservlet.command;

/**
 * Which side of the per-Call-ID relay an in-dialog command targets.
 *
 * <p>{@code FAR} is the outbound trunk (created by {@code SendInvite});
 * {@code NEAR} is the UA that sent the inbound INVITE. Each leg has its own
 * CSeq sequence (RFC 3261 §12.2.2), so the RA never reuses a number from the
 * opposite direction.
 */
public enum SipLeg {
    FAR,
    NEAR
}
