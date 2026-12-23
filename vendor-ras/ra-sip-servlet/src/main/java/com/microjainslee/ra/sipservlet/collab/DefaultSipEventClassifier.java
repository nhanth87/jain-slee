package com.microjainslee.ra.sipservlet.collab;

import com.microjainslee.ra.sipservlet.events.*;
import com.microjainslee.ra.sipservlet.ims.ImsSipHeaderNames;
import javax.sip.header.*;
import javax.sip.message.Message;
import javax.sip.message.Request;
import javax.sip.message.Response;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Default classifier — inspects SIP method/status and creates typed {@link SipEvent}.
 * <p>Uses only JAIN-SIP API ({@code javax.sip.*}) for header extraction.
 * The only NIST-specific call is {@code StringMsgParser.parseSIPMessage()}
 * in {@code SipServletResourceAdaptor.onRawMessage()}, which returns NIST
 * {@code SIPMessage} — but that class implements {@code javax.sip.message.Message},
 * so all downstream code uses the standard JAIN-SIP interfaces.
 */
public final class DefaultSipEventClassifier implements SipEventClassifier {

    private static final Logger LOG = LogManager.getLogger(DefaultSipEventClassifier.class);

    @Override
    public SipEvent classify(Object msg, String callId) {
        return classify(msg, callId, null, null);
    }

    @Override
    public SipEvent classify(Object msg, String callId, InetSocketAddress peer) {
        return classify(msg, callId, peer, null);
    }

    @Override
    public SipEvent classify(Object msg, String callId, InetSocketAddress peer, String transport) {
        if (msg instanceof Request req) {
            return classifyRequest(req, callId, peer, transport);
        } else if (msg instanceof Response resp) {
            return classifyResponse(resp, callId);
        }
        LOG.warn("Unknown SIP message type: {}", msg.getClass().getName());
        return null;
    }

    private SipEvent classifyRequest(Request req, String callId, InetSocketAddress peer, String transport) {
        String method = req.getMethod();
        if (method == null) return null;
        return switch (method.toUpperCase()) {
            case "INVITE" -> new SipInviteEvent(callId,
                    extractFrom(req), extractTo(req),
                    extractContact(req), extractViaHeaders(req),
                    extractRecordRoute(req), extractRoute(req),
                    extractBody(req), extractContentType(req),
                    extractImsHeaders(req), toTag(req));
            case "BYE"    -> new SipByeEvent(callId);
            case "ACK"    -> new SipAckEvent(callId);
            case "CANCEL" -> new SipCancelEvent(callId);
            case "REGISTER" -> {
                RequestedExpires requested = resolveRegisterExpires(req);
                yield new SipRegisterEvent(callId,
                        extractFrom(req), extractTo(req),
                        extractContact(req),
                        requested.value(),
                        extractAuthorization(req),
                        extractPath(req),
                        peerHost(peer),
                        peerPort(peer),
                        receivedTransport(req, transport),
                        extractOptionTags(req, RequireHeader.NAME),
                        extractOptionTags(req, ProxyRequireHeader.NAME),
                        extractHeaderValues(req, ImsSipHeaderNames.SECURITY_CLIENT),
                        extractHeaderValues(req, ImsSipHeaderNames.SECURITY_VERIFY),
                        extractIntegrityProtected(req),
                        firstHeaderValue(req, ImsSipHeaderNames.P_VISITED_NETWORK_ID),
                        requested.contactExpires(),
                        requested.expiresHeader(),
                        requested.source());
            }
            case "OPTIONS"  -> new SipOptionsEvent(callId);
            case "SUBSCRIBE" -> new SipSubscribeEvent(callId,
                    extractFrom(req), extractTo(req),
                    extractEventType(req), extractExpires(req),
                    extractAccept(req),
                    extractFromTag(req), extractToTag(req),
                    extractBody(req), extractContentType(req));
            case "NOTIFY" -> new SipNotifyEvent(callId,
                    extractFrom(req), extractTo(req),
                    extractEventType(req), extractSubscriptionState(req),
                    extractBody(req),
                    extractFromTag(req), extractToTag(req), extractContentType(req));
            case "REFER" -> new SipReferEvent(callId,
                    extractFrom(req), extractTo(req), extractReferTo(req));
            case "MESSAGE" -> new SipMessageEvent(callId,
                    extractFrom(req), extractTo(req),
                    extractContentType(req), extractBody(req));
            case "INFO"   -> new SipInfoEvent(callId,
                    extractFrom(req), extractTo(req),
                    extractContentType(req), extractBody(req));
            case "UPDATE" -> new SipUpdateEvent(callId,
                    extractFrom(req), extractTo(req), extractBody(req));
            case "PRACK"  -> new SipPrackEvent(callId,
                    extractRackNumber(req), extractRackMethod(req), extractBody(req));
            case "PUBLISH" -> new SipPublishEvent(callId,
                    extractFrom(req), extractEventType(req),
                    extractExpires(req), extractBody(req));
            default -> {
                LOG.debug("Unhandled SIP method: {}", method);
                yield null;
            }
        };
    }

    private SipEvent classifyResponse(Response resp, String callId) {
        return new SipResponseEvent(callId,
                resp.getStatusCode(), resp.getReasonPhrase(),
                extractBody(resp), extractContentType(resp),
                extractCseqMethod(resp),
                extractViaHeaders(resp),
                extractResponseRelayHeaders(resp));
    }

    /** CSeq method of the request being answered (RFC 3261 §20.16). */
    @SuppressWarnings("unchecked")
    private static String toTag(Request req) {
        return req.getHeader(javax.sip.header.ToHeader.NAME) instanceof javax.sip.header.ToHeader to ? to.getTag() : null;
    }

    private String extractCseqMethod(Message msg) {
        CSeqHeader cseq = (CSeqHeader) msg.getHeader(CSeqHeader.NAME);
        return cseq != null && cseq.getMethod() != null ? cseq.getMethod() : "INVITE";
    }

    // --- Header extraction (all javax.sip.* API, no NIST internals) ---

    @SuppressWarnings("unchecked")
    private String extractFrom(Message msg) {
        FromHeader h = (FromHeader) msg.getHeader(FromHeader.NAME);
        return headerUri(h != null ? h.getAddress() : null);
    }

    @SuppressWarnings("unchecked")
    private String extractTo(Message msg) {
        ToHeader h = (ToHeader) msg.getHeader(ToHeader.NAME);
        return headerUri(h != null ? h.getAddress() : null);
    }

    @SuppressWarnings("unchecked")
    private String extractContact(Message msg) {
        ContactHeader h = (ContactHeader) msg.getHeader(ContactHeader.NAME);
        if (h == null) {
            return "";
        }
        // RFC 3261 §10.2.2: the REGISTER-specific Contact value "*" is a wildcard, not a URI.
        // The stack represents it as a URI without an authority, whose toString() throws.
        if ("*".equals(stripHeaderName(h.toString(), ContactHeader.NAME))) {
            return "*";
        }
        return headerUri(h.getAddress());
    }

    /** URI only (sip:…), never the full {@code From: …} header string. */
    private static String headerUri(javax.sip.address.Address address) {
        if (address == null || address.getURI() == null) {
            return "";
        }
        return address.getURI().toString();
    }

    @SuppressWarnings("unchecked")
    private List<String> extractViaHeaders(Message msg) {
        List<String> result = new ArrayList<>();
        ListIterator it = msg.getHeaders(ViaHeader.NAME);
        while (it != null && it.hasNext()) {
            ViaHeader via = (ViaHeader) it.next();
            result.add("SIP/2.0/" + via.getTransport().toUpperCase()
                    + " " + via.getHost() + ":" + via.getPort()
                    + ";branch=" + via.getBranch());
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private List<String> extractRecordRoute(Message msg) {
        List<String> result = new ArrayList<>();
        ListIterator it = msg.getHeaders(RecordRouteHeader.NAME);
        while (it != null && it.hasNext()) {
            // JAIN-SIP header toString() includes the name ("Record-Route: <...>"); SBBs copy
            // these values back into outbound Route/Record-Route headers, where the name
            // would be prefixed again and fail to parse.
            result.add(stripHeaderName(it.next().toString(), RecordRouteHeader.NAME));
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private List<String> extractRoute(Message msg) {
        List<String> result = new ArrayList<>();
        ListIterator it = msg.getHeaders(RouteHeader.NAME);
        while (it != null && it.hasNext()) {
            result.add(stripHeaderName(it.next().toString(), RouteHeader.NAME));
        }
        return result;
    }

    private String extractBody(Message msg) {
        try {
            Object body = msg.getContent();
            if (body instanceof String s) return s;
            if (body instanceof byte[] b) return new String(b);
            return body != null ? body.toString() : "";
        } catch (Exception e) {
            LOG.debug("Failed to extract body content: {}", e.getMessage());
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    private String extractContentType(Message msg) {
        ContentTypeHeader h = (ContentTypeHeader) msg.getHeader(ContentTypeHeader.NAME);
        // Header body only ("application/sdp"), no "Content-Type:" prefix: SBBs feed the value back
        // into outbound commands (SendInfo / SendNotify), whose Content-Type builder expects "type/subtype".
        return h != null ? stripHeaderName(h.toString().trim(), ContentTypeHeader.NAME) : "";
    }

    @SuppressWarnings("unchecked")
    private int extractExpires(Message msg) {
        ExpiresHeader h = (ExpiresHeader) msg.getHeader(ExpiresHeader.NAME);
        if (h != null) {
            try { return h.getExpires(); }
            catch (Exception ignored) { }
        }
        return 3600;
    }

    /**
     * RFC 3261 §10.3 step 7: the requested expiration is the Contact {@code expires} parameter
     * first, then the {@code Expires} header field, then a locally-configured default. Only the
     * first Contact is inspected (the event carries one binding); the raw values are kept so a
     * registrar SBB can still apply its minimum.
     */
    private RequestedExpires resolveRegisterExpires(Request req) {
        Integer contactExpires = null;
        if (req.getHeader(ContactHeader.NAME) instanceof ContactHeader contact && contact.getExpires() >= 0) {
            contactExpires = contact.getExpires();
        }
        Integer expiresHeader = null;
        if (req.getHeader(ExpiresHeader.NAME) instanceof ExpiresHeader h) {
            try { expiresHeader = h.getExpires(); } catch (Exception ignored) { }
        }
        if (contactExpires != null) {
            return new RequestedExpires(contactExpires, contactExpires, expiresHeader,
                    SipRegisterEvent.EXPIRES_FROM_CONTACT);
        }
        if (expiresHeader != null) {
            return new RequestedExpires(expiresHeader, null, expiresHeader,
                    SipRegisterEvent.EXPIRES_FROM_HEADER);
        }
        return new RequestedExpires(DEFAULT_REGISTER_EXPIRES, null, null,
                SipRegisterEvent.EXPIRES_FROM_DEFAULT);
    }

    /** Registrar local default when the UE requested nothing (RFC 3261 §10.3 step 7). */
    private static final int DEFAULT_REGISTER_EXPIRES = 3600;

    private record RequestedExpires(int value, Integer contactExpires, Integer expiresHeader, String source) {
    }

    /** Option tags of every {@code Require} / {@code Proxy-Require} header, in message order. */
    private List<String> extractOptionTags(Message msg, String headerName) {
        List<String> tags = new ArrayList<>();
        ListIterator<?> it = msg.getHeaders(headerName);
        while (it != null && it.hasNext()) {
            Object h = it.next();
            String tag = h instanceof RequireHeader r ? r.getOptionTag()
                    : h instanceof ProxyRequireHeader p ? p.getOptionTag() : null;
            if (tag != null && !tag.isBlank()) {
                tags.add(tag.trim());
            }
        }
        return tags;
    }

    /** Every value of a header, body only (no {@code Name:} prefix), in message order. */
    private List<String> extractHeaderValues(Message msg, String name) {
        List<String> values = new ArrayList<>();
        ListIterator<?> it = msg.getHeaders(name);
        while (it != null && it.hasNext()) {
            Object h = it.next();
            String value = stripHeaderName(h != null ? h.toString() : "", name);
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return values;
    }

    private String firstHeaderValue(Message msg, String name) {
        Header h = msg.getHeader(name);
        if (h == null) {
            return null;
        }
        String value = stripHeaderName(h.toString(), name);
        return value.isEmpty() ? null : value;
    }

    /**
     * RFC 3329 §2.2: {@code integrity-protected} is a parameter of the Authorization header
     * field, delivered as received (TS 24.229 §5.2.2.1 step 4B removes / rewrites it).
     */
    private String extractIntegrityProtected(Message msg) {
        Header h = msg.getHeader(AuthorizationHeader.NAME);
        if (h instanceof javax.sip.header.Parameters parameters) {
            return parameters.getParameter(ImsSipHeaderNames.INTEGRITY_PROTECTED);
        }
        return null;
    }

    private String extractFromTag(Request req) {
        FromHeader h = (FromHeader) req.getHeader(FromHeader.NAME);
        return h != null ? h.getTag() : null;
    }

    private String extractToTag(Request req) {
        ToHeader h = (ToHeader) req.getHeader(ToHeader.NAME);
        return h != null ? h.getTag() : null;
    }

    @SuppressWarnings("unchecked")
    private String extractEventType(Message msg) {
        EventHeader h = (EventHeader) msg.getHeader(EventHeader.NAME);
        return h != null ? h.getEventType() : "";
    }

    private List<String> extractAccept(Message msg) {
        List<String> result = new ArrayList<>();
        ListIterator it = msg.getHeaders("Accept");
        while (it != null && it.hasNext()) {
            // Body only ("application/reginfo+xml"), no "Accept:" prefix: the SBB echoes it into
            // an outbound SUBSCRIBE Accept header (RFC 6665 §3.1.3).
            String value = stripHeaderName(it.next().toString(), "Accept");
            if (!value.isEmpty()) {
                result.add(value);
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private String extractSubscriptionState(Message msg) {
        SubscriptionStateHeader h =
                (SubscriptionStateHeader) msg.getHeader(SubscriptionStateHeader.NAME);
        if (h == null) {
            return "";
        }
        // Header body only ("active;expires=600"), no "Subscription-State:" prefix:
        // the SBB feeds this value back into an outbound NOTIFY (RFC 6665 §4.2.2).
        return stripHeaderName(h.toString(), SubscriptionStateHeader.NAME);
    }

    @SuppressWarnings("unchecked")
    private String extractReferTo(Message msg) {
        ReferToHeader h = (ReferToHeader) msg.getHeader(ReferToHeader.NAME);
        return h != null ? h.toString() : "";
    }

    @SuppressWarnings("unchecked")
    private String extractRackNumber(Message msg) {
        RAckHeader h = (RAckHeader) msg.getHeader(RAckHeader.NAME);
        return h != null ? String.valueOf(h.getRSeqNumber()) : "0";
    }

    @SuppressWarnings("unchecked")
    private String extractRackMethod(Message msg) {
        RAckHeader h = (RAckHeader) msg.getHeader(RAckHeader.NAME);
        return h != null ? h.getMethod() : "INVITE";
    }

    /**
     * Extract whitelist 3GPP/IMS headers (TS 24.229). Values are header-body
     * only (no {@code Name:} prefix) for safe re-injection on {@code SendInvite}.
     */
    @SuppressWarnings("unchecked")
    private Map<String, List<String>> extractImsHeaders(Message msg) {
        LinkedHashMap<String, List<String>> out = new LinkedHashMap<>();
        for (String name : ImsSipHeaderNames.INVITE_PRESERVE) {
            ListIterator it = msg.getHeaders(name);
            if (it == null) {
                continue;
            }
            List<String> values = new ArrayList<>();
            while (it.hasNext()) {
                Object h = it.next();
                String raw = h != null ? h.toString() : "";
                String value = stripHeaderName(raw, name);
                if (!value.isEmpty()) {
                    values.add(value);
                }
            }
            if (!values.isEmpty()) {
                out.put(name, List.copyOf(values));
            }
        }
        return out.isEmpty() ? Map.of() : Map.copyOf(out);
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> extractResponseRelayHeaders(Response resp) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        List<String> names = new ArrayList<>(ImsSipHeaderNames.RESPONSE_RELAY);
        if ("REGISTER".equals(extractCseqMethod(resp))) {
            names.add("Contact"); // the bindings, end to end (RFC 3261 §10.3); elsewhere Contact is the hop's own
        }
        for (String name : names) {
            ListIterator it = resp.getHeaders(name);
            if (it == null) {
                continue;
            }
            List<String> values = new ArrayList<>();
            while (it.hasNext()) {
                Object h = it.next();
                String value = stripHeaderName(h != null ? h.toString() : "", name);
                if (!value.isEmpty()) {
                    values.add(value);
                }
            }
            if (!values.isEmpty()) {
                out.put(name, String.join(",", values));
            }
        }
        return out.isEmpty() ? Map.of() : Map.copyOf(out);
    }

    private static String stripHeaderName(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim();
        String prefix = name + ":";
        if (trimmed.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return trimmed.substring(prefix.length()).trim();
        }
        // Some JAIN toString() forms omit the name
        return trimmed;
    }

    private String extractAuthorization(Message msg) {
        Header h = msg.getHeader(AuthorizationHeader.NAME);
        if (h == null) {
            h = msg.getHeader("Proxy-Authorization");
        }
        if (h == null) {
            return null;
        }
        return stripHeaderName(h.toString(), AuthorizationHeader.NAME);
    }

    private String extractPath(Message msg) {
        Header h = msg.getHeader(ImsSipHeaderNames.PATH);
        return h == null ? null : stripHeaderName(h.toString(), ImsSipHeaderNames.PATH);
    }

    @SuppressWarnings("unchecked")
    private String extractViaTransport(Message msg) {
        ViaHeader via = (ViaHeader) msg.getHeader(ViaHeader.NAME);
        if (via == null || via.getTransport() == null) {
            return null;
        }
        return via.getTransport().toUpperCase();
    }

    private String receivedTransport(Request req, String socketTransport) {
        if (socketTransport != null && !socketTransport.isBlank()) {
            return socketTransport.toUpperCase();
        }
        return extractViaTransport(req);
    }

    private static String peerHost(InetSocketAddress peer) {
        if (peer == null || peer.getAddress() == null) {
            return null;
        }
        return peer.getAddress().getHostAddress();
    }

    private static Integer peerPort(InetSocketAddress peer) {
        if (peer == null) {
            return null;
        }
        int p = peer.getPort();
        return p > 0 ? p : null;
    }
}
