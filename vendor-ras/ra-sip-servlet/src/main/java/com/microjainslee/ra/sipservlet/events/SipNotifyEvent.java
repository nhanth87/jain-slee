package com.microjainslee.ra.sipservlet.events;

/**
 * SIP NOTIFY — RFC 6665 event notification.
 *
 * <p>{@code subscriptionState} is the Subscription-State header value without the header name
 * (e.g. {@code active;expires=600}, {@code terminated;reason=timeout}); RFC 6665 §4.2.2 requires it
 * on every NOTIFY. {@code fromTag} / {@code toTag} are the dialog tags the notification belongs to,
 * and {@code contentType} describes the body ({@code application/reginfo+xml} for {@code reg},
 * RFC 3680 §4.5).
 */
public record SipNotifyEvent(
    String callId,
    String fromUri,
    String toUri,
    String eventType,
    String subscriptionState,   // "active", "pending", "terminated;reason=..."
    String body,                // application/reginfo+xml, application/dialog-info+xml, etc.
    String fromTag,
    String toTag,
    String contentType
) implements SipEvent {

    public SipNotifyEvent {
        subscriptionState = subscriptionState == null ? "" : subscriptionState;
        body = body == null ? "" : body;
        contentType = contentType == null ? "" : contentType;
    }

    /** Pre-correlation constructor: no tags, no content type. */
    public SipNotifyEvent(String callId, String fromUri, String toUri, String eventType,
                          String subscriptionState, String body) {
        this(callId, fromUri, toUri, eventType, subscriptionState, body, null, null, "");
    }

    @Override public String method() { return "NOTIFY"; }
}
