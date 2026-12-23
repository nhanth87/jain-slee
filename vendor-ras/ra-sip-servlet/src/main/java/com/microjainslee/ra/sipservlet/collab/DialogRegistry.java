/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.collab;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.ra.sipservlet.command.SipLeg;
import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.message.SIPRequest;
import gov.nist.javax.sip.message.SIPResponse;
import gov.nist.javax.sip.parser.StringMsgParser;

import javax.sip.address.URI;
import javax.sip.header.ContactHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.RSeqHeader;
import javax.sip.header.RecordRouteHeader;
import javax.sip.header.ToHeader;
import javax.sip.message.Request;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-Call-ID dialog state for the outbound path and idle sweeper.
 *
 * <p>Two peers for SIP-edge / trunk hops (not a full B2BUA SM):
 * <ul>
 *   <li>{@code peer} — reply path (UA); updated only on inbound <em>requests</em></li>
 *   <li>{@code remotePeer} — far trunk (e.g. FreeSWITCH); set when {@code SendInvite} is sent</li>
 * </ul>
 * Inbound <em>responses</em> must not overwrite {@code peer}, or 200 INVITE would
 * be sent back to the trunk instead of the UA.
 */
public final class DialogRegistry {

    /** Mutable per-dialog state. */
    public static final class Dialog {
        public final String callId;
        public final ActivityHandle handle;
        private volatile SIPRequest lastRequest;
        private volatile SIPResponse lastResponse;
        /** UA / reply peer — where SendResponse goes. */
        private volatile InetSocketAddress peer;
        private volatile String transport;
        /** Far trunk peer — where SendBye / SendAck toward callee go. */
        private volatile InetSocketAddress remotePeer;
        private volatile String remoteTransport;
        private volatile long lastActivityMillis;
        private final AtomicLong cseq = new AtomicLong();
        /** RFC 3261 §13.2.2.4 — 2xx (CSeq/To-tag) already passed up for this dialog. */
        private final java.util.Set<String> invite2xxSeen = ConcurrentHashMap.newKeySet();
        /** Last ACK sent for a 2xx, so a retransmitted 2xx is answered by the RA. */
        private volatile SentMessage ackFor2xx;
        private volatile String ackFor2xxKey;

        /**
         * The latest request received per method, with where it came from. A response answers one of
         * these, never just "the last request": a PRACK or UPDATE can arrive while the INVITE is pending.
         */
        private final Map<String, Inbound> inbound = new ConcurrentHashMap<>();
        private volatile String lastAnsweredMethod;

        // Near leg: the UA that sent the first INVITE. We are the UAS of that dialog.
        private volatile SIPRequest nearRequest;
        private volatile List<String> nearRouteSet = List.of();
        private volatile SIPResponse nearInvite2xx;
        private volatile boolean nearAcked;
        /** Our sequence toward the UA: empty at first, then +1 per request, independent of the UA's (§12.1.1, §12.2.1.1). */
        private final AtomicLong nearCseq = new AtomicLong();
        /**
         * Our To-tag toward the UA — the local tag of the near-leg dialog ID (§12.1.1, "the local tag component
         * of the dialog ID MUST be set to the tag in the To field in the response"). Generated lazily, stable per
         * dialog, and restored from portable meta after failover so the near dialog keeps the same tag (P1-9).
         */
        private volatile String nearLocalTag;

        // Far leg: the dialog created by our INVITE. We are its UAC, with our own CSeq sequence (RFC 3261 §12.2.1.1).
        private final AtomicLong farCseq = new AtomicLong();
        private volatile SIPRequest farInvite;
        private volatile SIPResponse farDialogResponse;
        private volatile URI farTarget;
        private volatile List<String> farRouteSet = List.of();
        private volatile SIPResponse farInvite2xx;
        private volatile boolean farAcked;
        /** Reliable provisional responses by RSeq (RFC 3262 §4). */
        private final Map<Long, SIPResponse> reliableProvisionals = new ConcurrentHashMap<>();
        /** Last RSeq processed per (CSeq number, To tag). */
        private final Map<String, Long> lastRseq = new java.util.HashMap<>();
        private volatile boolean farProvisionalReceived;
        private volatile boolean farFinalReceived;
        private volatile boolean cancelPending;

        Dialog(String callId, ActivityHandle handle) {
            this.callId = callId;
            this.handle = handle;
            this.lastActivityMillis = System.currentTimeMillis();
        }

        public SIPRequest lastRequest() { return lastRequest; }
        public SIPResponse lastResponse() { return lastResponse; }
        public InetSocketAddress peer() { return peer; }
        public String transport() { return transport; }
        public InetSocketAddress remotePeer() { return remotePeer; }
        public String remoteTransport() {
            return remoteTransport != null ? remoteTransport : transport;
        }
        public long lastActivityMillis() { return lastActivityMillis; }
        public long cseq() { return cseq.get(); }

        public long nextCseq() {
            return cseq.incrementAndGet();
        }

        void touchActivity() {
            this.lastActivityMillis = System.currentTimeMillis();
        }

        /**
         * First copy of a 2xx to our INVITE (true) or a retransmission (false). Over UDP
         * the UAS retransmits 2xx until our ACK arrives (§13.3.1.4); only the first copy
         * is an event for the SBB.
         */
        public boolean firstInvite2xx(SIPResponse resp) {
            return invite2xxSeen.add(invite2xxKey(resp));
        }

        /** ACK already sent for this 2xx, or {@code null}. */
        public SentMessage ackFor(SIPResponse resp) {
            String key = invite2xxKey(resp);
            return key.equals(ackFor2xxKey) ? ackFor2xx : null;
        }

        void recordAck(SIPResponse acked, SentMessage ack) {
            if (acked == nearInvite2xx) {
                nearAcked = true;
            } else {
                farAcked = true;
            }
            this.ackFor2xx = ack;
            this.ackFor2xxKey = invite2xxKey(acked);
        }

        private static String invite2xxKey(SIPResponse resp) {
            long seq = resp.getCSeq() != null ? resp.getCSeq().getSeqNumber() : -1L;
            String tag = resp.getToTag();
            return seq + "|" + (tag == null ? "" : tag);
        }

        void setReplyPeer(InetSocketAddress peer, String transport) {
            this.peer = peer;
            this.transport = transport;
            touchActivity();
        }

        void setRemotePeer(InetSocketAddress peer, String transport) {
            this.remotePeer = peer;
            this.remoteTransport = transport;
            touchActivity();
        }

        void seedCseq(long value) {
            if (value > 0) {
                cseq.updateAndGet(cur -> Math.max(cur, value));
            }
        }

        void seedLastRequest(SIPRequest request) {
            if (request != null) {
                this.lastRequest = request;
                noteRequest(request, peer, transport, SipLeg.NEAR);
            }
        }

        void seedLastResponse(SIPResponse response) {
            if (response != null) {
                this.lastResponse = response;
                noteResponse(response);
                farAcked = true;
                touchActivity();
            }
        }

        // ── which leg ────────────────────────────────────────────────

        /** A request from the far leg (§12.1.2): From = far's tag, To = our far tag. Anything else is the UA's side. */
        SipLeg legOf(SIPRequest req) {
            String farRemote = farRemoteTag();
            String farLocal = farLocalTag();
            if (farRemote != null && farLocal != null
                    && farRemote.equals(req.getFromTag()) && farLocal.equals(req.getToTag())) {
                return SipLeg.FAR;
            }
            // A near-leg in-dialog request, or an initial request from the caller, is NEAR.
            return SipLeg.NEAR;
        }

        /**
         * RFC 3261 §12.2.2: a request with a To tag is an in-dialog request only when Call-ID <em>and both tags</em>
         * match one of this dialog's legs (local + remote, from the correct leg). A request with no To tag is an
         * initial request — it never matches an existing dialog, it opens a new one (§12.1.2).
         *
         * <p>A tag that is not known yet (local tag not generated / remote tag not seen) is not treated as a
         * mismatch on that axis; a tag that IS known and differs is a mismatch.</p>
         */
        public boolean matchesNoDialog(SIPRequest req) {
            String toTag = req.getToTag();
            if (toTag == null) {
                return false;
            }
            String fromTag = req.getFromTag();
            String farLocal = farLocalTag();
            String farRemote = farRemoteTag();
            boolean farLocalMatches = farLocal == null || farLocal.equals(toTag);
            boolean farRemoteMatches = farRemote == null || farRemote.equals(fromTag);
            if (farLocal != null && farLocal.equals(toTag) && farRemoteMatches) {
                // To-tag identifies the far leg; accept when remote tag matches (or not yet established).
                if (farRemote == null || farRemote.equals(fromTag)) {
                    return false;
                }
            }
            String nearLocal = nearLocalTagValue();
            String nearRemote = nearRemoteTag();
            boolean nearLocalKnown = nearLocal != null;
            boolean nearRemoteKnown = nearRemote != null;
            boolean nearLocalOk = !nearLocalKnown || nearLocal.equals(toTag);
            boolean nearRemoteOk = !nearRemoteKnown || nearRemote.equals(fromTag);
            if (nearLocalOk && nearRemoteOk) {
                // Matches near leg (any unknown tag axis is treated as not-yet-established, not a mismatch).
                // But only if at least one tag actually identifies this dialog.
                if (nearLocalKnown || nearRemoteKnown) {
                    return false;
                }
            }
            // If far side was a candidate by toTag but remote mismatched, fall through to near check above.
            // No leg matched.
            return true;
        }

        /**
         * Which leg a response belongs to, or {@code null} when its dialog ID (Call-ID + From tag + To tag,
         * §12) matches neither leg. A response matches a dialog when its tag pair equals that dialog's local/remote
         * tag pair (RFC 3261 §12.2.1.2 / §12.1.2). Either orientation is accepted because a response echoes the
         * request's From/To: for a request we sent (UAC role) From=local,To=remote; for a request we received (UAS
         * role) From=remote,To=local.
         */
        public SipLeg legOf(SIPResponse resp) {
            if (resp.getCSeq() != null && Request.REGISTER.equals(resp.getCSeq().getMethod())) {
                // RFC 3261 §10.2 (rfc3261.txt:3168): "A REGISTER request does not establish a dialog."
                // A REGISTER response belongs to a transaction, not a dialog: outbound REGISTERs are
                // far-leg transactions that mint a fresh From tag per transaction
                // (NettySipOutboundSender.sendRegister), so there are no dialog tags to match.
                // Classify it FAR (the leg the REGISTER was sent on), as before the §12 hardening.
                return SipLeg.FAR;
            }
            String fromTag = resp.getFromTag();
            String toTag = resp.getToTag();
            String farLocal = farLocalTag();
            String farRemote = farRemoteTag();
            if (farLocal != null && farLocal.equals(fromTag)) {
                // UAC-side response to our far request: From=farLocal, To=farRemote (or first response establishes it).
                if (farRemote == null || (toTag != null && farRemote.equals(toTag))) {
                    return SipLeg.FAR;
                }
                // From matches the far leg but To is a foreign tag — a forked/stale response (§12.2.1.2).
                return null;
            }
            if (farRemote != null && farRemote.equals(fromTag)) {
                // UAS-side response on the far leg (echoed From=farRemote, To=farLocal).
                if (farLocal != null && farLocal.equals(toTag)) {
                    return SipLeg.FAR;
                }
                if (farLocal != null) {
                    return null;
                }
            }
            String nearLocal = nearLocalTagValue();
            String nearRemote = nearRemoteTag();
            if (nearRemote != null && nearRemote.equals(fromTag)) {
                // UAS-side response to a request received from UA: From=nearRemote, To=nearLocal.
                if (nearLocal != null && nearLocal.equals(toTag)) {
                    return SipLeg.NEAR;
                }
                if (nearLocal != null) {
                    return null;
                }
            }
            if (nearLocal != null && nearLocal.equals(fromTag)) {
                // UAC-side response to a request we sent to UA: From=nearLocal, To=nearRemote.
                if (nearRemote != null && nearRemote.equals(toTag)) {
                    return SipLeg.NEAR;
                }
                if (nearRemote != null) {
                    return null;
                }
            }
            return null;
        }

        // ── inbound requests ─────────────────────────────────────────

        void noteRequest(SIPRequest req, InetSocketAddress from, String via, SipLeg leg) {
            if (!Request.ACK.equals(req.getMethod())) {
                inbound.put(req.getMethod(), new Inbound(req, from, via, leg));
            }
            boolean target = Request.INVITE.equals(req.getMethod()) || Request.UPDATE.equals(req.getMethod());
            if (leg == SipLeg.NEAR) {
                setReplyPeer(from, via);
                // Contact of INVITE / UPDATE refreshes the remote target (§12.2); other requests have none.
                if (nearRequest == null || target) {
                    if (nearRequest == null || !Request.INVITE.equals(nearRequest.getMethod())) {
                        // §12.1.1: the UAS takes the Record-Route list in the order of the request.
                        nearRouteSet = recordRoutes(req);
                    }
                    nearRequest = req;
                }
            } else {
                touchActivity();
                if (target) {
                    refreshFarTarget(req);
                }
            }
        }

        /**
         * The request a response answers: the pending one of {@code method}, or, without a method, the
         * last request if it is still unanswered, else the pending INVITE.
         */
        public Inbound requestToAnswer(String method) {
            if (method != null && !method.isBlank()) {
                return inbound.get(method);
            }
            Inbound last = lastRequest == null ? null : inbound.get(lastRequest.getMethod());
            if (last != null && !last.answered()) {
                return last;
            }
            Inbound invite = inbound.get(Request.INVITE);
            return invite != null && !invite.answered() ? invite : last;
        }

        public Inbound inbound(String method) { return inbound.get(method); }

        void noteAnswered(Inbound in, int status) {
            if (status >= 200) {
                in.answered = true;
                lastAnsweredMethod = in.request().getMethod();
            }
        }

        /** Method of the last request that got its final answer, or {@code null}. */
        public String lastAnsweredMethod() { return lastAnsweredMethod; }

        /** RFC 3261 §9.2: the INVITE this CANCEL names (same branch and CSeq number), answered or not; else null. */
        public Inbound inviteNamedBy(SIPRequest cancel) {
            Inbound invite = inbound.get(Request.INVITE);
            if (cancel == null || invite == null
                    || cancel.getTopmostVia() == null || invite.request().getTopmostVia() == null
                    || cancel.getCSeq() == null || invite.request().getCSeq() == null) {
                return null;
            }
            String branch = invite.request().getTopmostVia().getBranch();
            return branch != null && branch.equals(cancel.getTopmostVia().getBranch())
                    && cancel.getCSeq().getSeqNumber() == invite.request().getCSeq().getSeqNumber() ? invite : null;
        }

        public SIPRequest nearRequest() { return nearRequest; }
        public List<String> nearRouteSet() { return nearRouteSet; }

        /**
         * The near-leg local tag (§12.1.1): our To-tag toward the UA. Generated on first use and cached, so
         * the outbound sender and the portable exporter agree on one tag per dialog.
         */
        public String nearLocalTag() {
            String t = nearLocalTag;
            if (t == null) {
                synchronized (this) {
                    t = nearLocalTag;
                    if (t == null) {
                        t = newTag();
                        nearLocalTag = t;
                    }
                }
            }
            return t;
        }

        /** The near local tag if already known, without generating one (for matching). */
        public String nearLocalTagValue() {
            return nearLocalTag;
        }

        void seedNearLocalTag(String tag) {
            if (tag != null && !tag.isBlank()) {
                nearLocalTag = tag;
            }
        }

        /** Near-leg remote tag (§12.1.1): the tag in the From field of the request (the UA's tag). */
        public String nearRemoteTag() {
            SIPRequest n = nearRequest;
            return n == null ? null : n.getFromTag();
        }

        /** Far-leg local tag (§12.1.2): the tag in the From field of our far INVITE. */
        public String farLocalTag() {
            SIPRequest f = farInvite;
            return f == null ? null : f.getFromTag();
        }

        /** Far-leg remote tag (§12.1.2): the tag in the To field of the far response. */
        public String farRemoteTag() {
            SIPResponse r = farDialogResponse;
            return r == null ? null : r.getToTag();
        }

        private static String newTag() {
            return Long.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextLong() & 0x7fffffffffffffffL);
        }

        /** True once this dialog has any per-call state (a near INVITE or a far INVITE) — i.e. it is not brand new. */
        public boolean hasEstablishedState() {
            return nearRequest != null || farInvite != null;
        }

        /**
         * RFC 3261 §12.2.1.2: a response whose dialog identifier does not match is a stale/forked response and
         * must not complete or corrupt this dialog's transaction. Positive-proof only: returns true when a known
         * tag axis proves mismatch; unknown tag axes are treated as not-yet-established (not a mismatch).
         *
         * <p>Either tag orientation is accepted per leg (request we sent: From=local,To=remote; request we
         * received: From=remote,To=local) because both are the same dialog identifier.</p>
         */
        public boolean isMismatchedDialogResponse(SIPResponse resp) {
            if (resp.getCSeq() != null && Request.REGISTER.equals(resp.getCSeq().getMethod())) {
                // RFC 3261 §10.2 (rfc3261.txt:3168): a REGISTER request does not establish a dialog,
                // so §12.2.1.2 dialog-ID matching does not apply to its responses; they are matched
                // by transaction (§17.1.3). Discarding them on tag mismatch drops the REGISTER 200
                // at every relay hop (P1-59: far REGISTERs carry a fresh From tag per transaction).
                return false;
            }
            String fromTag = resp.getFromTag();
            String toTag = resp.getToTag();
            if (toTag == null) {
                return false;
            }
            String farLocal = farLocalTag();
            String farRemote = farRemoteTag();
            boolean farLocalKnown = farLocal != null;
            boolean farRemoteKnown = farRemote != null;

            if (farLocalKnown && farLocal.equals(fromTag)) {
                return farRemoteKnown && !farRemote.equals(toTag);
            }
            if (farRemoteKnown && farRemote.equals(fromTag)) {
                return farLocalKnown && !farLocal.equals(toTag);
            }

            String nearLocal = nearLocalTagValue();
            String nearRemote = nearRemoteTag();
            boolean nearLocalKnown = nearLocal != null;
            boolean nearRemoteKnown = nearRemote != null;

            if (nearRemoteKnown && nearRemote.equals(fromTag)) {
                return nearLocalKnown && !nearLocal.equals(toTag);
            }
            if (nearLocalKnown && nearLocal.equals(fromTag)) {
                return nearRemoteKnown && !nearRemote.equals(toTag);
            }

            // From-tag matches no known leg tag at all. If both legs already have at least one identifying
            // tag, the response belongs to no known dialog leg.
            boolean farHasId = farLocalKnown || farRemoteKnown;
            boolean nearHasId = nearLocalKnown || nearRemoteKnown;
            if (farHasId && nearHasId) {
                return true;
            }
            if (farLocalKnown && farRemoteKnown) {
                return true;
            }
            if (nearLocalKnown && nearRemoteKnown) {
                return true;
            }
            return false;
        }

        // ── far leg ──────────────────────────────────────────────────

        public long nextNearCseq() { return nearCseq.incrementAndGet(); }
        public long nextFarCseq() { return farCseq.incrementAndGet(); }
        public long farCseq() { return farCseq.get(); }

        void seedFarCseq(long value) {
            farCseq.updateAndGet(cur -> Math.max(cur, value));
        }

        /** After a failover the exact numbers are lost; the highest of both legs keeps each one increasing. */
        void seedCseqs(long highest) {
            seedFarCseq(highest);
            nearCseq.updateAndGet(cur -> Math.max(cur, highest));
        }

        long highestCseq() {
            return Math.max(cseq.get(), Math.max(farCseq.get(), nearCseq.get()));
        }

        /** The INVITE about to go out on the far leg; CANCEL copies its branch, Request-URI and CSeq (§9.1). */
        void recordFarInvite(SIPRequest invite) {
            farProvisionalReceived = false;
            farFinalReceived = false;
            cancelPending = false;
            reliableProvisionals.clear();
            farInvite = invite;
            if (invite.getCSeq() != null) {
                seedFarCseq(invite.getCSeq().getSeqNumber());
            }
        }

        public SIPRequest farInvite() { return farInvite; }
        /** The response that defines the far dialog (tags, target): the latest 2xx, else the latest 1xx with a tag. */
        public SIPResponse farDialogResponse() { return farDialogResponse; }
        public boolean farConfirmed() { return farInvite2xx != null; }
        public URI farTarget() { return farTarget; }
        public List<String> farRouteSet() { return farRouteSet; }
        public boolean farProvisionalReceived() { return farProvisionalReceived; }
        public boolean farFinalReceived() { return farFinalReceived; }
        public boolean cancelPending() { return cancelPending; }
        void setCancelPending(boolean value) { this.cancelPending = value; }

        /**
         * RFC 3262 §4: a reliable provisional is processed only when it is the first one or its RSeq is exactly one
         * higher than the last one processed. A repeated RSeq is a retransmission, a gap is out of order; both are
         * discarded (the sender retransmits until the PRACK).
         */
        public boolean acceptReliable(SIPResponse resp) {
            if (resp.getStatusCode() <= 100 || resp.getStatusCode() >= 200 || resp.getCSeq() == null
                    || !Request.INVITE.equals(resp.getCSeq().getMethod())
                    || !(resp.getHeader(RSeqHeader.NAME) instanceof RSeqHeader rseq) || !requires100rel(resp)) {
                return true;
            }
            String key = resp.getCSeq().getSeqNumber() + "|" + resp.getToTag();
            long number = rseq.getSequenceNumber();
            synchronized (lastRseq) {
                Long last = lastRseq.get(key);
                if (last != null && number != last + 1) {
                    return false;
                }
                lastRseq.put(key, number);
                return true;
            }
        }

        private static boolean requires100rel(SIPResponse resp) {
            java.util.ListIterator<?> it = resp.getHeaders(javax.sip.header.RequireHeader.NAME);
            while (it != null && it.hasNext()) {
                if (it.next() instanceof javax.sip.header.RequireHeader r && "100rel".equalsIgnoreCase(r.getOptionTag())) {
                    return true;
                }
            }
            return false;
        }

        /** The reliable provisional with this RSeq, or the newest one when {@code rseq} is null. */
        public SIPResponse reliableProvisional(Long rseq) {
            if (rseq != null) {
                return reliableProvisionals.get(rseq);
            }
            return reliableProvisionals.entrySet().stream().max(Map.Entry.comparingByKey())
                    .map(Map.Entry::getValue).orElse(null);
        }

        /** The 2xx to INVITE that still needs our ACK, far leg first; else the last one (a repeated ACK). */
        public SIPResponse invite2xxToAck() {
            if (farInvite2xx != null && !farAcked) {
                return farInvite2xx;
            }
            return nearInvite2xx != null && !nearAcked ? nearInvite2xx : farInvite2xx;
        }

        /** Our ACK for {@code resp} went out. @return the leg it belongs to */
        SipLeg ackLeg(SIPResponse resp) {
            return resp == nearInvite2xx ? SipLeg.NEAR : SipLeg.FAR;
        }

        void noteResponse(SIPResponse resp) {
            if (resp.getCSeq() == null) {
                return;
            }
            int status = resp.getStatusCode();
            boolean invite = Request.INVITE.equals(resp.getCSeq().getMethod());
            SipLeg leg = legOf(resp);
            if (leg == null) {
                // The response's dialog ID matches neither leg — a forked or stale response (§12.2.1.2,
                // §17.1.3). It must not complete any transaction or overwrite dialog state.
                return;
            }
            if (leg == SipLeg.NEAR) {
                if (invite && status / 100 == 2) {
                    nearInvite2xx = resp;
                    nearAcked = false;
                }
                return;
            }
            if (invite && status < 200) {
                farProvisionalReceived = true;
                if (resp.getHeader(RSeqHeader.NAME) instanceof RSeqHeader rseq) {
                    reliableProvisionals.put((long) rseq.getSequenceNumber(), resp);
                }
            }
            if (invite && status >= 200) {
                farFinalReceived = true;
            }
            if (invite && status / 100 == 2) {
                farInvite2xx = resp;
                farAcked = false;
            }
            boolean establishes = invite && status > 100 && status < 300 && resp.getToTag() != null;
            if (establishes && (status >= 200 || farInvite2xx == null)) {
                if (farInvite2xx == null || farDialogResponse == null || farDialogResponse.getStatusCode() < 200) {
                    // §12.1.2: the UAC takes the Record-Route list of the response in reverse; fixed once confirmed.
                    List<String> routes = new ArrayList<>(recordRoutes(resp));
                    java.util.Collections.reverse(routes);
                    farRouteSet = List.copyOf(routes);
                }
                farDialogResponse = resp;
            }
            if (status < 300 && (establishes || Request.UPDATE.equals(resp.getCSeq().getMethod()))) {
                refreshFarTarget(resp);
            }
        }

        private void refreshFarTarget(SIPMessage msg) {
            if (msg.getHeader(ContactHeader.NAME) instanceof ContactHeader c
                    && c.getAddress() != null && c.getAddress().getURI() != null) {
                farTarget = (URI) c.getAddress().getURI().clone();
            }
        }

        /** Record-Route values ({@code <uri>;params}, no header name) in message order. */
        static List<String> recordRoutes(SIPMessage msg) {
            List<String> out = new ArrayList<>();
            java.util.ListIterator<?> it = msg.getHeaders(RecordRouteHeader.NAME);
            while (it != null && it.hasNext()) {
                if (it.next() instanceof gov.nist.javax.sip.header.SIPHeader h) {
                    out.add(h.getValue().trim());
                }
            }
            return List.copyOf(out);
        }
    }

    /** A request received from one leg, with the address its response goes back to. */
    public static final class Inbound {
        private final SIPRequest request;
        private final InetSocketAddress peer;
        private final String transport;
        private final SipLeg leg;
        private volatile boolean answered;

        Inbound(SIPRequest request, InetSocketAddress peer, String transport, SipLeg leg) {
            this.request = request;
            this.peer = peer;
            this.transport = transport;
            this.leg = leg;
        }

        public SIPRequest request() { return request; }
        public InetSocketAddress peer() { return peer; }
        public String transport() { return transport; }
        public SipLeg leg() { return leg; }
        /** A final response went out. */
        public boolean answered() { return answered; }
    }

    /**
     * Portable DialogRegistry meta for ISPN / sticky session-meta (ADR 0002)
     * and Elisa {@code DialogCheckpoint} dual-write.
     *
     * <p>Peers + cseq + dialog URI/tag essentials (not full NIST stack objects).
     * {@link DialogRegistry#restorePortable} rebuilds synthetic {@code lastRequest}
     * / far-leg {@code lastResponse} when URI+tag fields are present so lab
     * SendResponse/SendBye can resume after S-CSCF failover (not Clearwater Chronos).
     */
    public record PortableDialogMeta(
            String callId,
            String peerHost,
            int peerPort,
            String transport,
            String remotePeerHost,
            int remotePeerPort,
            String remoteTransport,
            long cseq,
            String fromUri,
            String fromTag,
            String toUri,
            String toTag,
            String contactUri,
            String remoteContactUri,
            String method,
            String farFromUri,
            String farFromTag,
            String nearLocalTag
    ) implements java.io.Serializable {
        private static final long serialVersionUID = 3L;

        /** Compat ctor — peers + cseq only (pre-wire-essentials). */
        public PortableDialogMeta(
                String callId,
                String peerHost,
                int peerPort,
                String transport,
                String remotePeerHost,
                int remotePeerPort,
                String remoteTransport,
                long cseq) {
            this(callId, peerHost, peerPort, transport, remotePeerHost, remotePeerPort,
                    remoteTransport, cseq, null, null, null, null, null, null, null, null, null, null);
        }

        public boolean hasWireEssentials() {
            return fromUri != null && !fromUri.isBlank() && fromTag != null && !fromTag.isBlank();
        }

        public boolean hasFarWireEssentials() {
            String fTag = farFromTag != null ? farFromTag : fromTag;
            return remoteContactUri != null && !remoteContactUri.isBlank()
                    && toTag != null && !toTag.isBlank()
                    && fTag != null && !fTag.isBlank();
        }

        public Map<String, String> toAttrs() {
            Map<String, String> attrs = new java.util.LinkedHashMap<>();
            if (peerHost != null && peerPort > 0) {
                attrs.put("peer", peerHost + ":" + peerPort);
                attrs.put("peerHost", peerHost);
                attrs.put("peerPort", Integer.toString(peerPort));
            }
            if (transport != null) {
                attrs.put("transport", transport);
            }
            if (remotePeerHost != null && remotePeerPort > 0) {
                attrs.put("remotePeer", remotePeerHost + ":" + remotePeerPort);
                attrs.put("remotePeerHost", remotePeerHost);
                attrs.put("remotePeerPort", Integer.toString(remotePeerPort));
            }
            if (remoteTransport != null) {
                attrs.put("remoteTransport", remoteTransport);
            }
            if (cseq > 0) {
                attrs.put("cseq", Long.toString(cseq));
            }
            putIfPresent(attrs, "fromUri", fromUri);
            putIfPresent(attrs, "fromTag", fromTag);
            putIfPresent(attrs, "toUri", toUri);
            putIfPresent(attrs, "toTag", toTag);
            putIfPresent(attrs, "contactUri", contactUri);
            putIfPresent(attrs, "remoteContactUri", remoteContactUri);
            putIfPresent(attrs, "method", method);
            putIfPresent(attrs, "farFromUri", farFromUri);
            putIfPresent(attrs, "farFromTag", farFromTag);
            putIfPresent(attrs, "nearLocalTag", nearLocalTag);
            return attrs;
        }

        private static void putIfPresent(Map<String, String> attrs, String key, String value) {
            if (value != null && !value.isBlank()) {
                attrs.put(key, value);
            }
        }

        public static PortableDialogMeta fromAttrs(String callId, Map<String, String> attrs) {
            if (callId == null || attrs == null || attrs.isEmpty()) {
                return null;
            }
            String peerHost = attrs.get("peerHost");
            int peerPort = parsePort(attrs.get("peerPort"), 0);
            if ((peerHost == null || peerPort <= 0) && attrs.get("peer") != null) {
                HostPort hp = parseHostPort(attrs.get("peer"));
                peerHost = hp.host;
                peerPort = hp.port;
            }
            String remoteHost = attrs.get("remotePeerHost");
            int remotePort = parsePort(attrs.get("remotePeerPort"), 0);
            if ((remoteHost == null || remotePort <= 0) && attrs.get("remotePeer") != null) {
                HostPort hp = parseHostPort(attrs.get("remotePeer"));
                remoteHost = hp.host;
                remotePort = hp.port;
            }
            long cseq = 0L;
            try {
                String c = attrs.get("cseq");
                if (c != null) {
                    cseq = Long.parseLong(c.trim());
                }
            } catch (NumberFormatException ignored) {
                cseq = 0L;
            }
            String fromUri = attrs.get("fromUri");
            String fromTag = attrs.get("fromTag");
            if (peerHost == null && remoteHost == null && (fromUri == null || fromUri.isBlank())) {
                return null;
            }
            return new PortableDialogMeta(
                    callId,
                    peerHost,
                    peerPort,
                    attrs.get("transport"),
                    remoteHost,
                    remotePort,
                    attrs.getOrDefault("remoteTransport", attrs.get("transport")),
                    cseq,
                    fromUri,
                    fromTag,
                    attrs.get("toUri"),
                    attrs.get("toTag"),
                    attrs.get("contactUri"),
                    attrs.get("remoteContactUri"),
                    attrs.get("method"),
                    attrs.get("farFromUri"),
                    attrs.get("farFromTag"),
                    attrs.get("nearLocalTag"));
        }

        private static int parsePort(String s, int def) {
            if (s == null || s.isBlank()) {
                return def;
            }
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                return def;
            }
        }

        private static HostPort parseHostPort(String s) {
            if (s == null || s.isBlank()) {
                return new HostPort(null, 0);
            }
            int colon = s.lastIndexOf(':');
            if (colon <= 0 || colon >= s.length() - 1) {
                return new HostPort(s, 0);
            }
            try {
                return new HostPort(s.substring(0, colon), Integer.parseInt(s.substring(colon + 1)));
            } catch (NumberFormatException e) {
                return new HostPort(s, 0);
            }
        }

        private record HostPort(String host, int port) {}
    }

    private final Map<String, Dialog> dialogs = new ConcurrentHashMap<>();

    /** Bytes put on the wire for a message, with where they went (for retransmission). */
    public record SentMessage(byte[] wire, InetSocketAddress peer, String transport) {}

    /**
     * RFC 3261 §17.2 server transaction: created by the first copy of a request, answered
     * by the last response sent for it. Lives for Timer J / H (64·T1 = 32 s) after creation
     * so request retransmissions are absorbed (and re-answered) here, never fired as new
     * events — the dialog itself may already be gone (BYE retransmitted after the 200).
     */
    public static final class ServerTransaction {
        private final long createdMillis = System.currentTimeMillis();
        private volatile SentMessage lastResponse;

        public SentMessage lastResponse() {
            return lastResponse;
        }
    }

    /** Timer J / H — 64 × T1 (500 ms). */
    public static final long SERVER_TX_LINGER_MILLIS = 32_000L;

    private final Map<String, ServerTransaction> serverTransactions = new ConcurrentHashMap<>();

    /** Transaction key: Call-ID, top Via branch, CSeq number and method (§17.2.3). */
    public static String serverTxKey(SIPRequest req) {
        String branch = req.getTopmostVia() != null ? req.getTopmostVia().getBranch() : null;
        long seq = req.getCSeq() != null ? req.getCSeq().getSeqNumber() : -1L;
        String callId = req.getCallId() != null ? req.getCallId().getCallId() : "";
        return callId + "|" + (branch == null ? "" : branch) + "|" + seq + "|" + req.getMethod();
    }

    /**
     * Start the server transaction for {@code req}.
     *
     * @return {@code null} for a new transaction, or the existing one when {@code req}
     *         is a retransmission
     */
    public ServerTransaction beginServerTransaction(SIPRequest req) {
        ServerTransaction fresh = new ServerTransaction();
        ServerTransaction existing = serverTransactions.putIfAbsent(serverTxKey(req), fresh);
        return existing;
    }

    /**
     * RFC 3261 §17.2.1: the ACK of a final non-2xx has the branch of its INVITE and belongs to that server
     * transaction. (The ACK of a 2xx is a transaction of its own, with a new branch, and is the TU's business.)
     */
    public boolean acksNon2xx(SIPRequest ack) {
        String key = serverTxKey(ack);
        ServerTransaction tx = serverTransactions.get(
                key.substring(0, key.length() - Request.ACK.length()) + Request.INVITE);
        SentMessage last = tx == null ? null : tx.lastResponse;
        // "SIP/2.0 4xx": the class digit of the status line.
        return last != null && last.wire().length > 8 && last.wire()[8] >= '3';
    }

    /** Remember the latest response sent on {@code req}'s server transaction. */
    public void recordServerResponse(SIPRequest req, SentMessage response) {
        ServerTransaction tx = serverTransactions.get(serverTxKey(req));
        if (tx != null) {
            tx.lastResponse = response;
        }
    }

    /** Drop server transactions past Timer J / H. */
    public int sweepServerTransactions(long nowMillis) {
        int before = serverTransactions.size();
        serverTransactions.values().removeIf(tx -> nowMillis - tx.createdMillis > SERVER_TX_LINGER_MILLIS);
        return before - serverTransactions.size();
    }

    public int serverTransactionCount() {
        return serverTransactions.size();
    }

    /** Record the ACK sent for a 2xx on {@code callId}'s dialog. */
    public void recordAck(String callId, SIPResponse acked, SentMessage ack) {
        Dialog d = dialogs.get(callId);
        if (d != null && acked != null) {
            d.recordAck(acked, ack);
        }
    }

    /** Create-or-update the dialog for an inbound message. */
    public Dialog recordInbound(String callId, ActivityHandle handle, Object sipMessage,
                                InetSocketAddress peer, String transport) {
        Dialog dialog = dialogs.get(callId);
        if (dialog != null && sipMessage instanceof SIPRequest req
                && isNewInitialInvite(req, dialog)) {
            // RFC 3261 §12: a new initial INVITE (a transaction the layer has not seen — §17.2.3 — with no To
            // tag) that reuses a Call-ID already owned by a stale/ended dialog opens a NEW dialog. Every piece of
            // far-leg state (tags, route set, remote target, CSeq) from the old dialog is discarded so it can never
            // answer the new call.
            dialog = new Dialog(callId, handle);
            dialogs.put(callId, dialog);
        } else if (dialog == null) {
            dialog = dialogs.computeIfAbsent(callId, id -> new Dialog(id, handle));
        }
        if (sipMessage instanceof SIPRequest req) {
            dialog.lastRequest = req;
            long cseq = req.getCSeq() != null ? req.getCSeq().getSeqNumber() : 0L;
            dialog.cseq.updateAndGet(cur -> Math.max(cur, cseq));
            // Only requests of the UA's leg update the reply peer. A request or a response
            // from the trunk must not steal the path back to the UA.
            dialog.noteRequest(req, peer, transport, dialog.legOf(req));
        } else if (sipMessage instanceof SIPResponse resp) {
            // RFC 3261 §12 / §12.2.1.2: a response whose dialog ID (Call-ID + both tags) does not match
            // either leg must not complete or overwrite dialog state. The adaptor also discards it before
            // recordInbound(), but keep this defensive so no future caller can poison state.
            if (dialog.hasEstablishedState() && dialog.isMismatchedDialogResponse(resp)) {
                return dialog;
            }
            dialog.lastResponse = resp;
            dialog.noteResponse(resp);
            dialog.touchActivity();
        }
        return dialog;
    }

    /**
     * RFC 3261 §12: a dialog is identified by Call-ID + local tag + remote tag. An INVITE with no To tag is an
     * initial request that opens a fresh dialog; when a dialog already exists for that Call-ID (a reused Call-ID
     * after BYE/termination), the old state must be discarded, never matched.
     *
     * <p>A request with a To tag is never "new" here — it is an in-dialog request and is matched (or rejected)
     * by the tag check, not by replacement.</p>
     */
    private static boolean isNewInitialInvite(SIPRequest req, Dialog existing) {
        if (!Request.INVITE.equals(req.getMethod()) || req.getToTag() != null || !existing.hasEstablishedState()) {
            return false;
        }
        // Do not replace a dialog that is mid-teardown with an unanswered inbound BYE — the SBB still needs
        // to answer that BYE. A genuinely new call reusing the Call-ID after termination will not have an
        // unanswered BYE pending on the old dialog.
        Inbound bye = existing.inbound(Request.BYE);
        return bye == null || bye.answered();
    }

    /** Record far-leg peer after outbound INVITE (trunk). */
    public void recordRemotePeer(String callId, InetSocketAddress peer, String transport) {        Dialog dialog = dialogs.get(callId);
        if (dialog != null && peer != null) {
            dialog.setRemotePeer(peer, transport);
        }
    }

    public Dialog find(String callId) {
        return dialogs.get(callId);
    }

    public boolean contains(String callId) {
        return callId != null && dialogs.containsKey(callId);
    }

    /** Export portable meta for ISPN sticky session-meta / failover priming. */
    public PortableDialogMeta exportPortable(String callId) {
        Dialog d = find(callId);
        if (d == null) {
            return null;
        }
        InetSocketAddress peer = d.peer();
        InetSocketAddress remote = d.remotePeer();
        String fromUri = null;
        String fromTag = null;
        String toUri = null;
        String toTag = null;
        String contactUri = null;
        String method = null;
        SIPRequest lastReq = d.lastRequest();
        if (lastReq != null && d.legOf(lastReq) == SipLeg.FAR && d.nearRequest() != null) {
            lastReq = d.nearRequest();
        }
        if (lastReq != null) {
            method = lastReq.getMethod();
            FromHeader from = (FromHeader) lastReq.getHeader(FromHeader.NAME);
            ToHeader to = (ToHeader) lastReq.getHeader(ToHeader.NAME);
            ContactHeader contact = (ContactHeader) lastReq.getHeader(ContactHeader.NAME);
            if (from != null && from.getAddress() != null) {
                fromUri = from.getAddress().getURI().toString();
                fromTag = from.getTag();
            }
            if (to != null && to.getAddress() != null) {
                toUri = to.getAddress().getURI().toString();
                toTag = to.getTag();
            }
            if (contact != null && contact.getAddress() != null) {
                contactUri = contact.getAddress().getURI().toString();
            }
        }
        String remoteContactUri = null;
        String farFromUri = null;
        String farFromTag = null;
        String farToTag = null;
        SIPResponse lastResp = d.farDialogResponse() != null ? d.farDialogResponse() : d.lastResponse();
        if (lastResp != null) {
            ContactHeader rc = (ContactHeader) lastResp.getHeader(ContactHeader.NAME);
            if (rc != null && rc.getAddress() != null) {
                remoteContactUri = rc.getAddress().getURI().toString();
            }
            FromHeader respFrom = (FromHeader) lastResp.getHeader(FromHeader.NAME);
            if (respFrom != null && respFrom.getAddress() != null) {
                farFromUri = respFrom.getAddress().getURI().toString();
                farFromTag = respFrom.getTag();
            }
            ToHeader respTo = (ToHeader) lastResp.getHeader(ToHeader.NAME);
            if (respTo != null && respTo.getTag() != null) {
                farToTag = respTo.getTag();
            }
        }
        String exportToTag = farToTag != null ? farToTag : toTag;
        // P1-9: the near-leg local tag (our To-tag toward the UA) is exported in its own slot, never overwritten
        // by the far response To tag. {@code toTag} above is the far-leg remote tag (far's To tag).
        String nearLocalTag = d.nearLocalTagValue();
        return new PortableDialogMeta(
                callId,
                hostOf(peer),
                peer != null ? peer.getPort() : 0,
                d.transport(),
                hostOf(remote),
                remote != null ? remote.getPort() : 0,
                d.remoteTransport(),
                d.highestCseq(),
                fromUri,
                fromTag,
                toUri,
                exportToTag,
                contactUri,
                remoteContactUri,
                method != null ? method : Request.INVITE,
                farFromUri,
                farFromTag,
                nearLocalTag);
    }

    private static String hostOf(InetSocketAddress addr) {
        if (addr == null) {
            return null;
        }
        if (addr.getAddress() != null) {
            return addr.getAddress().getHostAddress();
        }
        String host = addr.getHostString();
        return host == null || host.isBlank() ? null : host;
    }

    /**
     * Restore peers + cseq from portable meta; when URI/tag essentials are present,
     * rebuild synthetic lastRequest (and far lastResponse) for lab SendResponse/SendBye.
     * Live wire objects are never overwritten if already present.
     */
    public Dialog restorePortable(PortableDialogMeta meta, ActivityHandle handle) {
        if (meta == null || meta.callId() == null || meta.callId().isBlank()) {
            return null;
        }
        ActivityHandle h = handle != null ? handle : () -> meta.callId();
        Dialog dialog = dialogs.computeIfAbsent(meta.callId(), id -> new Dialog(id, h));
        if (meta.peerHost() != null && meta.peerPort() > 0) {
            dialog.setReplyPeer(new InetSocketAddress(meta.peerHost(), meta.peerPort()), meta.transport());
        }
        if (meta.remotePeerHost() != null && meta.remotePeerPort() > 0) {
            dialog.setRemotePeer(
                    new InetSocketAddress(meta.remotePeerHost(), meta.remotePeerPort()),
                    meta.remoteTransport() != null ? meta.remoteTransport() : meta.transport());
        }
        dialog.seedCseq(meta.cseq());
        dialog.seedCseqs(meta.cseq());
        dialog.seedNearLocalTag(meta.nearLocalTag());
        seedWireFromPortable(dialog, meta);
        return dialog;
    }

    /**
     * Lab-grade synthetic wire rebuild for mid-dialog Send* after failover.
     * Not a full NIST dialog SM — enough for SendResponse from INVITE and
     * SendBye toward UA / far trunk when tags+contacts were checkpointed.
     */
    void seedWireFromPortable(Dialog dialog, PortableDialogMeta meta) {
        if (dialog == null || meta == null) {
            return;
        }
        try {
            if (dialog.lastRequest() == null && meta.hasWireEssentials()) {
                SIPRequest req = buildSyntheticRequest(meta);
                if (req != null) {
                    dialog.seedLastRequest(req);
                }
            }
            if (dialog.lastResponse() == null && meta.hasFarWireEssentials()) {
                SIPResponse resp = buildSyntheticFarResponse(meta);
                if (resp != null) {
                    dialog.seedLastResponse(resp);
                }
            }
        } catch (Exception ignored) {
            // Best-effort; inbound wire after failover remains the honest fallback.
        }
    }

    private static SIPRequest buildSyntheticRequest(PortableDialogMeta meta) throws Exception {
        String method = meta.method() != null && !meta.method().isBlank() ? meta.method() : Request.INVITE;
        long cseq = meta.cseq() > 0 ? meta.cseq() : 1L;
        String contact = bareUri(meta.contactUri() != null ? meta.contactUri() : meta.fromUri());
        String fromUri = bareUri(meta.fromUri());
        String toUri = bareUri(meta.toUri() != null ? meta.toUri() : "sip:unknown@invalid");
        String transport = meta.transport() != null ? meta.transport() : "UDP";
        String peerHost = meta.peerHost() != null ? meta.peerHost() : "127.0.0.1";
        int peerPort = meta.peerPort() > 0 ? meta.peerPort() : 5060;
        String fromTag = meta.fromTag() != null ? ";tag=" + meta.fromTag() : "";
        // The near-leg local tag (our To-tag toward the UA, §12.1.1) is the To tag this synthetic near
        // request carries so SendBye/re-INVITE reverse it back into our From tag; the far remote tag lives
        // in {@code toTag} and must not leak into the near request's To (P1-9).
        String toTag = meta.nearLocalTag() != null ? ";tag=" + meta.nearLocalTag() : "";
        String raw = method + " " + contact + " SIP/2.0\r\n"
                + "Via: SIP/2.0/" + transport + " " + peerHost + ":" + peerPort
                + ";branch=z9hG4bK-ha-restore\r\n"
                + "From: <" + fromUri + ">" + fromTag + "\r\n"
                + "To: <" + toUri + ">" + toTag + "\r\n"
                + "Call-ID: " + meta.callId() + "\r\n"
                + "CSeq: " + cseq + " " + method + "\r\n"
                + "Contact: <" + contact + ">\r\n"
                + "Max-Forwards: 70\r\n"
                + "Content-Length: 0\r\n\r\n";
        SIPMessage msg = new StringMsgParser().parseSIPMessage(
                raw.getBytes(StandardCharsets.US_ASCII), true, false, null);
        return msg instanceof SIPRequest req ? req : null;
    }

    private static SIPResponse buildSyntheticFarResponse(PortableDialogMeta meta) throws Exception {
        // Far UAC INVITE 200: From=local UAC tag toward trunk, To=remote with toTag.
        String fromUri = bareUri(meta.farFromUri() != null ? meta.farFromUri() : meta.fromUri());
        String fromTag = meta.farFromTag() != null ? meta.farFromTag() : meta.fromTag();
        String toUri = bareUri(meta.toUri() != null ? meta.toUri() : meta.remoteContactUri());
        String remoteContact = bareUri(meta.remoteContactUri());
        String transport = meta.remoteTransport() != null ? meta.remoteTransport()
                : (meta.transport() != null ? meta.transport() : "UDP");
        String host = meta.remotePeerHost() != null ? meta.remotePeerHost() : "127.0.0.1";
        int port = meta.remotePeerPort() > 0 ? meta.remotePeerPort() : 5060;
        long cseq = meta.cseq() > 0 ? meta.cseq() : 1L;
        String raw = "SIP/2.0 200 OK\r\n"
                + "Via: SIP/2.0/" + transport + " " + host + ":" + port
                + ";branch=z9hG4bK-ha-far\r\n"
                + "From: <" + fromUri + ">;tag=" + fromTag + "\r\n"
                + "To: <" + toUri + ">;tag=" + meta.toTag() + "\r\n"
                + "Call-ID: " + meta.callId() + "\r\n"
                + "CSeq: " + cseq + " INVITE\r\n"
                + "Contact: <" + remoteContact + ">\r\n"
                + "Content-Length: 0\r\n\r\n";
        SIPMessage msg = new StringMsgParser().parseSIPMessage(
                raw.getBytes(StandardCharsets.US_ASCII), true, false, null);
        return msg instanceof SIPResponse resp ? resp : null;
    }

    private static String bareUri(String uri) {
        if (uri == null) {
            return "sip:unknown@invalid";
        }
        String s = uri.trim();
        if (s.startsWith("<") && s.endsWith(">") && s.length() > 2) {
            s = s.substring(1, s.length() - 1);
        }
        int semi = s.indexOf(';');
        if (semi > 0) {
            s = s.substring(0, semi);
        }
        return s;
    }

    public Dialog remove(String callId) {
        return dialogs.remove(callId);
    }

    public int size() {
        return dialogs.size();
    }

    public void clear() {
        dialogs.clear();
    }

    /** Remove and return every dialog idle for longer than {@code idleMillis}. */
    public List<Dialog> expireIdle(long idleMillis) {
        long cutoff = System.currentTimeMillis() - idleMillis;
        List<Dialog> expired = new ArrayList<>();
        for (Map.Entry<String, Dialog> entry : dialogs.entrySet()) {
            if (entry.getValue().lastActivityMillis < cutoff) {
                Dialog removed = dialogs.remove(entry.getKey());
                if (removed != null) {
                    expired.add(removed);
                }
            }
        }
        return expired;
    }
}
