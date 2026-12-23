/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.diameter.command;

import com.microjainslee.ra.diameter.DiameterRaConfig;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Send a Diameter answer back to the peer.
 *
 * <p>{@code avps} = legacy flat {@code avpCode → string}; {@code avpsStructured}
 * = full typed/grouped/vendor AVP tree (required for S6a/Cx/Gx/Rx grouped and
 * vendor-10415 AVPs). Both are merged on encode.</p>
 *
 * <p>{@code resultCode} {@code 0} = no Result-Code AVP: the outcome is an
 * Experimental-Result carried in {@code avpsStructured} (3GPP Cx / S6a codes).</p>
 */
public record SendDiameterAnswer(
    String sessionId,
    long applicationId,
    int commandCode,
    long resultCode,
    long hopByHopId,
    long endToEndId,
    Map<Integer, String> avps,
    List<DiameterAvp> avpsStructured
) implements DiameterCommand {

    /** DIAMETER_SUCCESS (2001). */
    public static final long SUCCESS = 2001;

    public SendDiameterAnswer(String sessionId, long applicationId, int commandCode,
                              long resultCode, long hopByHopId, long endToEndId,
                              Map<Integer, String> avps) {
        this(sessionId, applicationId, commandCode, resultCode, hopByHopId, endToEndId,
                avps, List.of());
    }

    /**
     * Generic success. Cx UAA (300) uses Experimental-Result 2001 per TS 29.229 §6.2/§6.2.1.1
     * (text lines 1167-1182).
     */
    public static SendDiameterAnswer ok(String sessionId, long appId, int cmdCode,
                                          long hbh, long ete, Map<Integer, String> avps) {
        // TS 29.229 §6.1.2 (UAA format, text line 823) / §6.2: 300's 2001 is experimental.
        if (appId == DiameterRaConfig.APP_CX && cmdCode == 300) {
            validateNoCxResult(avps, List.of());
            return cxExperimentalResult(sessionId, appId, cmdCode, hbh, ete, SUCCESS, avps, List.of());
        }
        return new SendDiameterAnswer(sessionId, appId, cmdCode, SUCCESS, hbh, ete, avps);
    }

    /**
     * Generic success. Cx UAA (300) uses Experimental-Result 2001 per TS 29.229 §6.2/§6.2.1.1
     * (text lines 1167-1182).
     */
    public static SendDiameterAnswer ok(String sessionId, long appId, int cmdCode,
                                         long hbh, long ete, List<DiameterAvp> avps) {
        // TS 29.229 §6.1.2 (UAA format, text line 823) / §6.2: 300's 2001 is experimental.
        if (appId == DiameterRaConfig.APP_CX && cmdCode == 300) {
            validateNoCxResult(Map.of(), avps);
            return cxExperimentalResult(sessionId, appId, cmdCode, hbh, ete, SUCCESS, Map.of(), avps);
        }
        return new SendDiameterAnswer(sessionId, appId, cmdCode, SUCCESS, hbh, ete,
                Map.of(), avps);
    }

    private static SendDiameterAnswer cxExperimentalResult(String sessionId, long appId, int cmdCode,
                                                            long hbh, long ete, long resultCode,
                                                            Map<Integer, String> avps, List<DiameterAvp> structured) {
        List<DiameterAvp> resultAvps = new ArrayList<>(structured == null ? List.of() : structured);
        resultAvps.add(DiameterAvp.grouped(297, 0L, true, List.of(
                DiameterAvp.u32(266, 0L, 10_415L, true),
                DiameterAvp.u32(298, 0L, resultCode, true))));
        return new SendDiameterAnswer(sessionId, appId, cmdCode, 0L, hbh, ete, avps, resultAvps);
    }

    private static void validateNoCxResult(Map<Integer, String> avps, List<DiameterAvp> structured) {
        boolean flatResult = avps != null && (avps.containsKey(268) || avps.containsKey(297) || avps.containsKey(298));
        boolean structuredResult = structured != null
                && structured.stream().anyMatch(avp -> avp.code() == 268 || avp.code() == 297 || avp.code() == 298);
        if (flatResult || structuredResult) {
            throw new IllegalArgumentException("Cx ok() supplies its own Experimental-Result");
        }
    }

    /**
     * Cx 2001-2005/5001-5011 are Experimental-Result per TS 29.229 §6.2/§6.4.2
     * (text lines 1167-1170/2300-2301); 5012 remains base per TS 29.228 §6.3.1
     * (lines 2414-2415) and RFC 6733 §7.1 (lines 5239-5242).
     */
    public static SendDiameterAnswer error(String sessionId, long appId, int cmdCode,
                                            long hbh, long ete, long resultCode) {
        if (appId == DiameterRaConfig.APP_CX && isCxExperimentalResult(resultCode)) {
            return cxExperimentalResult(sessionId, appId, cmdCode, hbh, ete, resultCode, Map.of(), List.of());
        }
        return new SendDiameterAnswer(sessionId, appId, cmdCode, resultCode, hbh, ete, Map.of());
    }

    private static boolean isCxExperimentalResult(long resultCode) {
        return resultCode >= 2001L && resultCode <= 2005L
                || resultCode >= 5001L && resultCode <= 5011L;
    }
}
