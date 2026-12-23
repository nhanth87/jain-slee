package com.microjainslee.ra.sipservlet.events;

import java.util.List;

/**
 * SIP SUBSCRIBE — RFC 6665 event subscription (presence, dialog, reg).
 *
 * <p>The dialog identifiers are the ones a NOTIFY must be correlated to: {@code callId},
 * {@code fromTag} (subscriber), {@code toTag} (notifier; absent on the first SUBSCRIBE),
 * {@code eventType} ({@code Event} header) and {@code expires} (RFC 6665 §3.1.1).
 * {@code body} / {@code contentType} carry a package filter body (RFC 3680 §4.3 for {@code reg}).
 */
public record SipSubscribeEvent(
    String callId,
    String fromUri,
    String toUri,
    String eventType,           // "presence", "dialog", "reg", "refer"
    int expires,
    List<String> acceptHeaders,
    String fromTag,
    String toTag,
    String body,
    String contentType
) implements SipEvent {

    public SipSubscribeEvent {
        acceptHeaders = acceptHeaders == null ? List.of() : List.copyOf(acceptHeaders);
        body = body == null ? "" : body;
        contentType = contentType == null ? "" : contentType;
    }

    /** Pre-correlation constructor: no tags, no body. */
    public SipSubscribeEvent(String callId, String fromUri, String toUri, String eventType,
                             int expires, List<String> acceptHeaders) {
        this(callId, fromUri, toUri, eventType, expires, acceptHeaders, null, null, "", "");
    }

    @Override public String method() { return "SUBSCRIBE"; }
}
