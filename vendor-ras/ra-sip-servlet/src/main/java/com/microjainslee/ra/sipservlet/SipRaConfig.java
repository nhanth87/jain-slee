package com.microjainslee.ra.sipservlet;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Configuration for SIP-Servlet RA.
 * Mutable so it can be populated incrementally at wiring time.
 */
public final class SipRaConfig {

    // ---- network ----
    private String host = "0.0.0.0";
    private int tcpPort = 5060;
    private int udpPort = 5060;
    private int sctpPort = 0;
    private int tlsPort = 0;

    // ---- Netty tuning ----
    private long nettyBossThreads = 1L;
    private long nettyWorkerThreads = 0L;
    private long nettySoBacklog = 1024L;
    private boolean nettyTcpNoDelay = true;
    private boolean nettySoKeepAlive = true;
    private int nettySoRcvBuf = 262144;
    private int nettySoSndBuf = 262144;

    // ---- client / outbound ----
    private boolean clientEnabled = false;
    private String outboundProxy;

    // ---- DNS ----
    private boolean dnsEnabled = true;
    private long dnsCacheTtlSecs = 300;

    // ---- STUN / ICE ----
    private String stunServer;
    private int stunPort;           // 0 = default 3478
    private boolean iceEnabled = false;
    private long iceKeepAliveSecs = 30;

    // ---- TURN / rtp_redirect (signaling hints; RA does not relay RTP) ----
    private String turnServer;
    private int turnPort;           // 0 = default 3478
    private String turnUsername;
    private String turnCredential;
    /** Prefer relay candidates when gathering (firewall path / rtp_redirect). */
    private boolean preferRelayCandidate = false;

    // ---- legacy (kept for backward compat, no longer drives Disruptor) ----
    private int ringBufferSize = 4096;
    private int virtualThreads = 0;
    private String contactUser = "mjsl";
    private long dialogIdleSecs = 300;
    private long dialogSweepIntervalSecs = 30;
    /** RFC 3261 §17.2.1: the transaction layer answers a new INVITE with 100 Trying. */
    private boolean autoTrying = true;

    /**
     * Option tags this deployment understands (RFC 3261 §8.2.2.3 for {@code Require}, §16.3 item 5
     * for {@code Proxy-Require}). A tag outside this set is answered 420 (Bad Extension) with an
     * {@code Unsupported} header instead of being delivered as an event. Compared
     * case-insensitively.
     */
    private static final List<String> DEFAULT_UNDERSTOOD_OPTION_TAGS = List.of(
            "100rel", "early-session", "eventlist", "gruu", "join", "outbound", "path",
            "precondition", "replaces", "sec-agree", "tdialog", "timer");

    private Set<String> understoodOptionTags = new LinkedHashSet<>(DEFAULT_UNDERSTOOD_OPTION_TAGS);

    // ---- accessors ----

    public String host() { return host; }
    public void setHost(String host) { this.host = host; }

    public int tcpPort() { return tcpPort; }
    public void setTcpPort(int tcpPort) { this.tcpPort = tcpPort; }

    public int udpPort() { return udpPort; }
    public void setUdpPort(int udpPort) { this.udpPort = udpPort; }

    public int sctpPort() { return sctpPort; }
    public void setSctpPort(int sctpPort) { this.sctpPort = sctpPort; }

    public int tlsPort() { return tlsPort; }
    public void setTlsPort(int v) { this.tlsPort = v; }

    public long nettyBossThreads() { return nettyBossThreads; }
    public void setNettyBossThreads(long n) { this.nettyBossThreads = n; }

    public long nettyWorkerThreads() { return nettyWorkerThreads; }
    public void setNettyWorkerThreads(long n) { this.nettyWorkerThreads = n; }

    public long nettySoBacklog() { return nettySoBacklog; }
    public void setNettySoBacklog(long n) { this.nettySoBacklog = n; }

    public boolean nettyTcpNoDelay() { return nettyTcpNoDelay; }
    public void setNettyTcpNoDelay(boolean v) { this.nettyTcpNoDelay = v; }

    public boolean nettySoKeepAlive() { return nettySoKeepAlive; }
    public void setNettySoKeepAlive(boolean v) { this.nettySoKeepAlive = v; }

    public int nettySoRcvBuf() { return nettySoRcvBuf; }
    public void setNettySoRcvBuf(int v) { this.nettySoRcvBuf = v; }

    public int nettySoSndBuf() { return nettySoSndBuf; }
    public void setNettySoSndBuf(int v) { this.nettySoSndBuf = v; }

    public boolean clientEnabled() { return clientEnabled; }
    public void setClientEnabled(boolean v) { this.clientEnabled = v; }

    public String outboundProxy() { return outboundProxy; }
    public void setOutboundProxy(String v) { this.outboundProxy = v; }

    // ---- DNS ----
    public boolean dnsEnabled() { return dnsEnabled; }
    public void setDnsEnabled(boolean v) { this.dnsEnabled = v; }

    public long dnsCacheTtlSecs() { return dnsCacheTtlSecs; }
    public void setDnsCacheTtlSecs(long v) { this.dnsCacheTtlSecs = v; }

    // ---- STUN / ICE ----
    public String stunServer() { return stunServer; }
    public void setStunServer(String v) { this.stunServer = v; }

    public int stunPort() { return stunPort; }
    public void setStunPort(int v) { this.stunPort = v; }

    public boolean iceEnabled() { return iceEnabled; }
    public void setIceEnabled(boolean v) { this.iceEnabled = v; }

    public long iceKeepAliveSecs() { return iceKeepAliveSecs; }
    public void setIceKeepAliveSecs(long v) { this.iceKeepAliveSecs = v; }

    public String turnServer() { return turnServer; }
    public void setTurnServer(String v) { this.turnServer = v; }

    public int turnPort() { return turnPort; }
    public void setTurnPort(int v) { this.turnPort = v; }

    public String turnUsername() { return turnUsername; }
    public void setTurnUsername(String v) { this.turnUsername = v; }

    public String turnCredential() { return turnCredential; }
    public void setTurnCredential(String v) { this.turnCredential = v; }

    public boolean preferRelayCandidate() { return preferRelayCandidate; }
    public void setPreferRelayCandidate(boolean v) { this.preferRelayCandidate = v; }

    /** Alias: rtp_redirect ⇒ prefer TURN relay path for ICE ordering. */
    public void setRtpRedirect(boolean v) { this.preferRelayCandidate = v; }
    public boolean rtpRedirect() { return preferRelayCandidate; }

    public int ringBufferSize() { return ringBufferSize; }
    public void setRingBufferSize(int v) { this.ringBufferSize = v; }

    public int virtualThreads() { return virtualThreads; }
    public void setVirtualThreads(int v) { this.virtualThreads = v; }
    public String contactUser() { return contactUser; }
    public void setContactUser(String v) { this.contactUser = v; }
    public long dialogIdleSecs() { return dialogIdleSecs; }
    public void setDialogIdleSecs(long v) { this.dialogIdleSecs = v; }
    public long dialogSweepIntervalSecs() { return dialogSweepIntervalSecs; }
    public void setDialogSweepIntervalSecs(long v) { this.dialogSweepIntervalSecs = v; }
    public boolean autoTrying() { return autoTrying; }
    public void setAutoTrying(boolean v) { this.autoTrying = v; }

    public Set<String> understoodOptionTags() { return Set.copyOf(understoodOptionTags); }

    /** Replace the understood option-tag set; {@code null} restores the IMS default. */
    public void setUnderstoodOptionTags(Set<String> tags) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (tags == null) {
            out.addAll(DEFAULT_UNDERSTOOD_OPTION_TAGS);
        } else {
            for (String tag : tags) {
                if (tag != null && !tag.isBlank()) {
                    out.add(tag.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        this.understoodOptionTags = out;
    }

    /** RFC 3261 §8.2.2.3: does this deployment understand the option tag? */
    public boolean understandsOptionTag(String tag) {
        return tag != null && understoodOptionTags.contains(tag.trim().toLowerCase(Locale.ROOT));
    }
}
