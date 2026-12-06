/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.jss7.collab;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.ra.jss7.Ss7Address;
import com.microjainslee.ra.jss7.command.Ss7Command;
import com.microjainslee.ra.jss7.transport.Ss7Stack;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.restcomm.protocols.ss7.map.api.MAPApplicationContext;
import org.restcomm.protocols.ss7.map.api.MAPApplicationContextName;
import org.restcomm.protocols.ss7.map.api.MAPApplicationContextVersion;
import org.restcomm.protocols.ss7.map.api.MAPException;
import org.restcomm.protocols.ss7.map.api.MAPParameterFactory;
import org.restcomm.protocols.ss7.map.api.MAPProvider;
import org.restcomm.protocols.ss7.map.api.MAPSmsTpduParameterFactory;
import org.restcomm.protocols.ss7.map.api.MAPDialog;
import org.restcomm.protocols.ss7.map.api.primitives.AddressNature;
import org.restcomm.protocols.ss7.map.api.primitives.AddressString;
import org.restcomm.protocols.ss7.map.api.primitives.IMSI;
import org.restcomm.protocols.ss7.map.api.primitives.ISDNAddressString;
import org.restcomm.protocols.ss7.map.api.primitives.LMSI;
import org.restcomm.protocols.ss7.map.api.primitives.NumberingPlan;
import org.restcomm.protocols.ss7.map.api.service.sms.LocationInfoWithLMSI;
import org.restcomm.protocols.ss7.map.api.service.sms.MAPDialogSms;
import org.restcomm.protocols.ss7.map.api.service.sms.SMDeliveryOutcome;
import org.restcomm.protocols.ss7.map.api.service.sms.SM_RP_DA;
import org.restcomm.protocols.ss7.map.api.service.sms.SM_RP_OA;
import org.restcomm.protocols.ss7.map.api.service.sms.SmsSignalInfo;
import org.restcomm.protocols.ss7.map.api.smstpdu.AbsoluteTimeStamp;
import org.restcomm.protocols.ss7.map.api.smstpdu.AddressField;
import org.restcomm.protocols.ss7.map.api.smstpdu.DataCodingScheme;
import org.restcomm.protocols.ss7.map.api.smstpdu.NumberingPlanIdentification;
import org.restcomm.protocols.ss7.map.api.smstpdu.ProtocolIdentifier;
import org.restcomm.protocols.ss7.map.api.smstpdu.SmsDeliverTpdu;
import org.restcomm.protocols.ss7.map.api.smstpdu.TypeOfNumber;
import org.restcomm.protocols.ss7.map.api.smstpdu.UserData;
import org.restcomm.protocols.ss7.map.api.smstpdu.UserDataHeader;
import org.restcomm.protocols.ss7.sccp.parameter.GlobalTitle;
import org.restcomm.protocols.ss7.sccp.parameter.ParameterFactory;
import org.restcomm.protocols.ss7.sccp.parameter.SccpAddress;
import org.restcomm.protocols.ss7.indicator.NatureOfAddress;
import org.restcomm.protocols.ss7.indicator.RoutingIndicator;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Outbound MAP SMS (SRI-SM + MT-ForwardSM + ReportSM-DeliveryStatus) for OTA SMSC-GW.
 * Keeps correlation dialogId ↔ local MAP dialog id for event republish.
 */
final class MapSmsOutbound {

    private static final Logger LOG = LogManager.getLogger(MapSmsOutbound.class);

    private final MAPProvider provider;
    private final ParameterFactory sccpFactory;
    private final Map<Long, String> localToCorrelation = new ConcurrentHashMap<>();
    /** ADR 0007 M — reverse map so the RA can find the OTID behind an app dialog id. */
    private final Map<String, Long> correlationToLocal = new ConcurrentHashMap<>();

    MapSmsOutbound(MAPProvider provider, Ss7Stack stack) {
        this(provider, stack.sccpProvider() == null
                ? null
                : stack.sccpProvider().getParameterFactory());
    }

    MapSmsOutbound(MAPProvider provider, ParameterFactory sccpFactory) {
        this.provider = provider;
        this.sccpFactory = sccpFactory;
    }

    boolean send(OutboundCommand command) {
        if (provider == null || sccpFactory == null) {
            return false;
        }
        return switch (command) {
            case Ss7Command.MapSendRoutingInfoForSm sri -> {
                sendSri(sri);
                yield true;
            }
            case Ss7Command.MapSendRoutingInfoForSmResponse sriRsp -> {
                replySri(sriRsp);
                yield true;
            }
            case Ss7Command.MapMtForwardSm mt -> {
                sendMt(mt);
                yield true;
            }
            case Ss7Command.MapMoForwardSm mo -> {
                sendMo(mo);
                yield true;
            }
            case Ss7Command.MapReportSMDeliveryStatus report -> {
                sendReportSm(report);
                yield true;
            }
            default -> false;
        };
    }

    /** Rewrite jSS7 local dialog id to SBB correlation id when known. */
    String correlate(Long localDialogId, String fallback) {
        if (localDialogId == null) {
            return fallback;
        }
        String corr = localToCorrelation.get(localDialogId);
        return corr != null ? corr : fallback;
    }

    void forget(Long localDialogId) {
        if (localDialogId != null) {
            String corr = localToCorrelation.remove(localDialogId);
            if (corr != null) {
                correlationToLocal.remove(corr, localDialogId);
            }
        }
    }

    void clearAll() {
        localToCorrelation.clear();
        correlationToLocal.clear();
    }

    /** @return the jSS7 local dialog id (OTID) behind an app correlation id, or {@code null}. */
    Long localIdOf(String correlation) {
        return correlation == null ? null : correlationToLocal.get(correlation.trim());
    }

    /**
     * Answer inbound SRI-SM on an existing MAP SMS dialog (HLR face).
     * {@code dialogId} must be the jSS7 local dialog id decimal string.
     */
    private void replySri(Ss7Command.MapSendRoutingInfoForSmResponse cmd) {
        Long localId = parseLocalId(cmd.dialogId());
        if (localId == null) {
            throw new IllegalArgumentException("Invalid MAP dialog id: " + cmd.dialogId());
        }
        MAPDialog raw = provider.getMAPDialog(localId);
        if (!(raw instanceof MAPDialogSms sms)) {
            throw new IllegalStateException("No SMS MAP dialog for id=" + localId);
        }
        try {
            MAPParameterFactory pf = provider.getMAPParameterFactory();
            IMSI imsi = pf.createIMSI(digits(cmd.imsi()));
            ISDNAddressString msc = pf.createISDNAddressString(
                    AddressNature.international_number, NumberingPlan.ISDN, digits(cmd.mscGt()));
            byte[] lmsiBytes = cmd.lmsi();
            LMSI lmsi = (lmsiBytes != null && lmsiBytes.length > 0)
                    ? pf.createLMSI(lmsiBytes) : null;
            LocationInfoWithLMSI loc = pf.createLocationInfoWithLMSI(
                    msc, lmsi, null, false, null,
                    null, null, null, null, false,
                    null, null, null, null, false, false);
            sms.addSendRoutingInfoForSMResponse(cmd.invokeId(), imsi, loc, null, null, null);
            sms.close(false);
            LOG.debug("[ra-jss7] SRI-SM response localDialog={} invokeId={} imsi={} mscGt={}",
                    localId, cmd.invokeId(), cmd.imsi(), cmd.mscGt());
        } catch (MAPException | RuntimeException e) {
            LOG.error("[ra-jss7] SRI-SM response failed id={}: {}", localId, e.toString());
            throw new IllegalStateException("MAP SRI-SM response failed: " + e.getMessage(), e);
        }
    }

    private void sendSri(Ss7Command.MapSendRoutingInfoForSm cmd) {
        MAPDialogSms dialog = null;
        boolean sent = false;
        try {
            MAPApplicationContext ac = MAPApplicationContext.getInstance(
                    MAPApplicationContextName.shortMsgGatewayContext,
                    mapVersion(cmd.mapVersion()));
            SccpAddress dest = toSccp(cmd.targetAddress());
            SccpAddress orig = toSccp(cmd.localAddress());
            dialog = provider.getMAPServiceSms()
                    .createNewDialog(ac, orig, null, dest, null);
            dialog.setNetworkId(cmd.networkId());
            DialogRoutePin.apply(dialog, cmd.preferredAspName(), cmd.remotePc());
            remember(dialog.getLocalDialogId(), cmd.dialogId());

            MAPParameterFactory pf = provider.getMAPParameterFactory();
            ISDNAddressString msisdn = pf.createISDNAddressString(
                    AddressNature.international_number, NumberingPlan.ISDN, digits(cmd.msisdn()));
            AddressString sc = pf.createAddressString(
                    AddressNature.international_number, NumberingPlan.ISDN,
                    digits(cmd.serviceCentreAddress()));

            dialog.addSendRoutingInfoForSMRequest(
                    msisdn, true, sc, null, false,
                    null, null, null, false, null, false, false, null, null, false);
            dialog.send();
            sent = true;
            LOG.debug("[ra-jss7] SRI-SM sent corr={} localDialog={} msisdn={}",
                    cmd.dialogId(), dialog.getLocalDialogId(), cmd.msisdn());
        } catch (MAPException | RuntimeException e) {
            if (!sent) {
                releaseUnsent(dialog, cmd.dialogId());
            }
            LOG.error("[ra-jss7] SRI-SM failed corr={}: {}", cmd.dialogId(), e.toString());
            throw new IllegalStateException("MAP SRI-SM failed: " + e.getMessage(), e);
        }
    }

    private void sendReportSm(Ss7Command.MapReportSMDeliveryStatus cmd) {
        MAPDialogSms dialog = null;
        boolean sent = false;
        try {
            MAPApplicationContext ac = MAPApplicationContext.getInstance(
                    MAPApplicationContextName.shortMsgGatewayContext,
                    MAPApplicationContextVersion.version3);
            SccpAddress dest = toSccp(cmd.targetAddress());
            SccpAddress orig = toSccp(cmd.localAddress());
            dialog = provider.getMAPServiceSms()
                    .createNewDialog(ac, orig, null, dest, null);
            dialog.setNetworkId(cmd.networkId());
            DialogRoutePin.apply(dialog, cmd.preferredAspName(), cmd.remotePc());
            remember(dialog.getLocalDialogId(), cmd.dialogId());

            MAPParameterFactory pf = provider.getMAPParameterFactory();
            ISDNAddressString msisdn = pf.createISDNAddressString(
                    AddressNature.international_number, NumberingPlan.ISDN, digits(cmd.msisdn()));
            AddressString sc = pf.createAddressString(
                    AddressNature.international_number, NumberingPlan.ISDN,
                    digits(cmd.serviceCentreAddress()));
            SMDeliveryOutcome outcome = parseOutcome(cmd.outcome());

            dialog.addReportSMDeliveryStatusRequest(
                    msisdn, sc, outcome,
                    null, null, false, false,
                    null, null, false, null, null,
                    null, false, null, false,
                    null, null, false, null, null);
            dialog.send();
            sent = true;
            LOG.debug("[ra-jss7] ReportSM-DeliveryStatus sent corr={} localDialog={} msisdn={} outcome={}",
                    cmd.dialogId(), dialog.getLocalDialogId(), cmd.msisdn(), outcome);
        } catch (MAPException | RuntimeException e) {
            if (!sent) {
                releaseUnsent(dialog, cmd.dialogId());
            }
            LOG.error("[ra-jss7] ReportSM-DeliveryStatus failed corr={}: {}",
                    cmd.dialogId(), e.toString());
            throw new IllegalStateException(
                    "MAP ReportSM-DeliveryStatus failed: " + e.getMessage(), e);
        }
    }

    private static SMDeliveryOutcome parseOutcome(String name) {
        if (name == null || name.isBlank()) {
            return SMDeliveryOutcome.absentSubscriber;
        }
        try {
            return SMDeliveryOutcome.valueOf(name.trim());
        } catch (IllegalArgumentException ex) {
            LOG.warn("[ra-jss7] unknown SMDeliveryOutcome '{}' — using absentSubscriber", name);
            return SMDeliveryOutcome.absentSubscriber;
        }
    }

    private void sendMt(Ss7Command.MapMtForwardSm cmd) {
        MAPDialogSms dialog = null;
        boolean sent = false;
        try {
            MAPApplicationContext ac = MAPApplicationContext.getInstance(
                    MAPApplicationContextName.shortMsgMTRelayContext,
                    MAPApplicationContextVersion.version3);
            SccpAddress dest = toSccp(cmd.targetAddress());
            SccpAddress orig = toSccp(cmd.localAddress());
            dialog = provider.getMAPServiceSms()
                    .createNewDialog(ac, orig, null, dest, null);
            dialog.setNetworkId(cmd.networkId());
            DialogRoutePin.apply(dialog, cmd.preferredAspName(), cmd.remotePc());
            remember(dialog.getLocalDialogId(), cmd.dialogId());

            MAPParameterFactory pf = provider.getMAPParameterFactory();
            MAPSmsTpduParameterFactory tpdu = provider.getMAPSmsTpduParameterFactory();

            SM_RP_DA da;
            byte[] lmsiBytes = cmd.lmsi();
            if (lmsiBytes != null && lmsiBytes.length > 0) {
                da = pf.createSM_RP_DA(pf.createLMSI(lmsiBytes));
            } else {
                IMSI imsi = pf.createIMSI(digits(cmd.imsi()));
                da = pf.createSM_RP_DA(imsi);
            }
            AddressString sc = pf.createAddressString(
                    AddressNature.international_number, NumberingPlan.ISDN,
                    digits(cmd.scAddress()));
            SM_RP_OA oa = pf.createSM_RP_OA_ServiceCentreAddressOA(sc);

            SmsSignalInfo si = buildSignalInfo(tpdu, pf, cmd.tpUd(), cmd.dataCoding(),
                    cmd.protocolId(), cmd.udhi(), cmd.udl(), digits(cmd.scAddress()));
            dialog.addMtForwardShortMessageRequest(
                    da, oa, si, false, null, null, null, false, null, null, null, null);
            dialog.send();
            sent = true;
            LOG.debug("[ra-jss7] MT-ForwardSM sent corr={} localDialog={} imsi={} lmsiLen={}",
                    cmd.dialogId(), dialog.getLocalDialogId(), cmd.imsi(),
                    lmsiBytes == null ? 0 : lmsiBytes.length);
        } catch (MAPException | RuntimeException e) {
            if (!sent) {
                releaseUnsent(dialog, cmd.dialogId());
            }
            LOG.error("[ra-jss7] MT-ForwardSM failed corr={}: {}", cmd.dialogId(), e.toString());
            throw new IllegalStateException("MAP MT-ForwardSM failed: " + e.getMessage(), e);
        }
    }

    /**
     * Relay an inbound MO short message onward to an SS7 peer (SS7→SS7 leg).
     * Uses the MO-relay MAP application context and {@code addMoForwardShortMessageRequest},
     * carrying the original SM-RP-TPDU data to {@code targetAddress}.
     */
    private void sendMo(Ss7Command.MapMoForwardSm cmd) {
        MAPDialogSms dialog = null;
        boolean sent = false;
        try {
            MAPApplicationContext ac = MAPApplicationContext.getInstance(
                    MAPApplicationContextName.shortMsgMORelayContext,
                    MAPApplicationContextVersion.version3);
            SccpAddress dest = toSccp(cmd.targetAddress());
            SccpAddress orig = toSccp(cmd.localAddress());
            dialog = provider.getMAPServiceSms()
                    .createNewDialog(ac, orig, null, dest, null);
            dialog.setNetworkId(cmd.networkId());
            DialogRoutePin.apply(dialog, cmd.preferredAspName(), cmd.remotePc());
            remember(dialog.getLocalDialogId(), cmd.dialogId());

            MAPParameterFactory pf = provider.getMAPParameterFactory();
            MAPSmsTpduParameterFactory tpdu = provider.getMAPSmsTpduParameterFactory();

            SM_RP_DA da = pf.createSM_RP_DA(
                    pf.createISDNAddressString(
                            AddressNature.international_number, NumberingPlan.ISDN,
                            digits(cmd.smRpDaMsisdn())));
            SM_RP_OA oa;
            if (!isBlank(cmd.smRpOaServiceCentreAddress())) {
                oa = pf.createSM_RP_OA_ServiceCentreAddressOA(pf.createAddressString(
                        AddressNature.international_number, NumberingPlan.ISDN,
                        digits(cmd.smRpOaServiceCentreAddress())));
            } else {
                oa = pf.createSM_RP_OA_Msisdn(
                        pf.createISDNAddressString(
                                AddressNature.international_number, NumberingPlan.ISDN,
                                digits(cmd.smRpOaMsisdn())));
            }

            SmsSignalInfo si = buildSignalInfo(tpdu, pf, cmd.tpUd(), cmd.dataCoding(),
                    cmd.protocolId(), cmd.udhi(), null, null);
            dialog.addMoForwardShortMessageRequest(
                    da, oa, si, null, null, null, null);
            dialog.send();
            sent = true;
            LOG.debug("[ra-jss7] MO-ForwardSM relayed corr={} localDialog={} da={} oa={}",
                    cmd.dialogId(), dialog.getLocalDialogId(), cmd.smRpDaMsisdn(),
                    isBlank(cmd.smRpOaServiceCentreAddress()) ? cmd.smRpOaMsisdn()
                            : cmd.smRpOaServiceCentreAddress());
        } catch (MAPException | RuntimeException e) {
            if (!sent) {
                releaseUnsent(dialog, cmd.dialogId());
            }
            LOG.error("[ra-jss7] MO-ForwardSM relay failed corr={}: {}", cmd.dialogId(), e.toString());
            throw new IllegalStateException("MAP MO-ForwardSM relay failed: " + e.getMessage(), e);
        }
    }

    /**
     * Discard a dialog whose request never reached the wire. {@code createNewDialog} already
     * registered it in the jSS7 TCAP dialog table, so skipping this holds a {@code maxDialogs}
     * slot until the dialog idle timer expires: during an M3UA flap every retry burns another
     * slot, and {@code createNewDialog} keeps refusing long after the link is back.
     *
     * <p>Only ever call this when {@code send()} did not complete — releasing a dialog that is
     * already on the wire would drop an in-flight SRI/MT. Never lets a release failure mask the
     * original cause.
     */
    private void releaseUnsent(MAPDialogSms dialog, String correlation) {
        if (dialog == null) {
            return;
        }
        Long localId = dialog.getLocalDialogId();
        try {
            dialog.release();
        } catch (Throwable t) {
            LOG.warn("[ra-jss7] release of unsent dialog failed corr={} localDialog={}: {}",
                    correlation, localId, t.toString());
        } finally {
            forget(localId);
        }
    }

    private SmsSignalInfo buildSignalInfo(MAPSmsTpduParameterFactory tpdu,
                                          MAPParameterFactory pf,
                                          byte[] tpUdArg,
                                          int dataCoding,
                                          int protocolId,
                                          boolean udhi,
                                          Integer udl,
                                          String scDigits) throws MAPException {
        byte[] tpUd = tpUdArg == null ? new byte[0] : tpUdArg;
        DataCodingScheme dcs = tpdu.createDataCodingScheme(dataCoding);
        ProtocolIdentifier pid = tpdu.createProtocolIdentifier(protocolId);

        UserData ud;
        if (udl != null) {
            // Exact TP-UDL known (composer packed it): byte pass-through. The String
            // overload below re-encodes from DCS, which double-packs already-packed
            // GSM-7 octets — the handset then decodes garbage.
            ud = tpdu.createUserData(tpUd, dcs, udl, udhi, StandardCharsets.ISO_8859_1);
        } else {
            UserDataHeader udh = null;
            byte[] payload = tpUd;
            if (udhi && tpUd.length > 0) {
                int udhl = tpUd[0] & 0xFF;
                if (udhl > 0 && tpUd.length >= udhl + 1) {
                    // UserDataHeaderImpl expects UDHL-prefixed octets (TS 23.040).
                    // Passing IE body only (without UDHL) mis-parses concat IEI 0x00 as
                    // UDHL=0 → empty header → UDHI cleared on the wire → sim cannot merge.
                    udh = tpdu.createUserDataHeader(Arrays.copyOfRange(tpUd, 0, udhl + 1));
                    payload = Arrays.copyOfRange(tpUd, udhl + 1, tpUd.length);
                }
            }
            // 8-bit binary body as ISO-8859-1 string carrier (jSS7 UserData text path)
            String body = new String(payload, StandardCharsets.ISO_8859_1);
            ud = tpdu.createUserData(body, dcs, udh, StandardCharsets.ISO_8859_1);
        }

        LocalDateTime now = LocalDateTime.now();
        AbsoluteTimeStamp ts = tpdu.createAbsoluteTimeStamp(
                now.getYear() % 100, now.getMonthValue(), now.getDayOfMonth(),
                now.getHour(), now.getMinute(), now.getSecond(), 0);

        // SIM data download (PID 0x7F): the UICC/ME expect a numeric Service Centre
        // address as TP-OA. An alphanumeric OA ("DIGICOM") makes the handset treat the
        // deliver as a normal text and never hand it to the SIM → no PoR is produced.
        // Keep the alphanumeric sender-id only for non-download traffic.
        AddressField oa;
        if (protocolId == 0x7F && scDigits != null && !scDigits.isEmpty()) {
            oa = tpdu.createAddressField(
                    TypeOfNumber.InternationalNumber,
                    NumberingPlanIdentification.ISDNTelephoneNumberingPlan,
                    scDigits);
        } else {
            oa = tpdu.createAddressField(
                    TypeOfNumber.Alphanumeric, NumberingPlanIdentification.Unknown, "DIGICOM");
        }

        SmsDeliverTpdu deliver = tpdu.createSmsDeliverTpdu(
                false, false, false, false, oa, pid, ts, ud);
        return pf.createSmsSignalInfo(deliver, StandardCharsets.ISO_8859_1);
    }

    private void remember(Long localId, String correlation) {
        if (localId != null && correlation != null) {
            localToCorrelation.put(localId, correlation);
            correlationToLocal.put(correlation, localId);
        }
    }

    private SccpAddress toSccp(Ss7Address a) {
        if (a == null) {
            throw new IllegalArgumentException("Ss7Address required");
        }
        NatureOfAddress na = NatureOfAddress.valueOf(a.natureOfAddress());
        if (na == null) {
            na = NatureOfAddress.INTERNATIONAL;
        }
        org.restcomm.protocols.ss7.indicator.NumberingPlan np =
                org.restcomm.protocols.ss7.indicator.NumberingPlan.valueOf(a.numberingPlan());
        if (np == null) {
            np = org.restcomm.protocols.ss7.indicator.NumberingPlan.ISDN_TELEPHONY;
        }
        GlobalTitle gt = sccpFactory.createGlobalTitle(
                a.globalTitle(), a.translationType(), np, null, na);
        int pc = a.pointCode();
        if (pc > 0) {
            return sccpFactory.createSccpAddress(
                    RoutingIndicator.ROUTING_BASED_ON_DPC_AND_SSN, gt, pc, a.subSystemNumber());
        }
        return sccpFactory.createSccpAddress(
                RoutingIndicator.ROUTING_BASED_ON_GLOBAL_TITLE, gt, 0, a.subSystemNumber());
    }

    private static Long parseLocalId(String dialogId) {
        if (dialogId == null || dialogId.isBlank() || "?".equals(dialogId)) {
            return null;
        }
        try {
            return Long.parseLong(dialogId.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static MAPApplicationContextVersion mapVersion(int version) {
        return switch (version) {
            case 2 -> MAPApplicationContextVersion.version2;
            case 3 -> MAPApplicationContextVersion.version3;
            default -> throw new IllegalArgumentException(
                    "MAP version must be 2 or 3, got " + version);
        };
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String digits(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                b.append(c);
            }
        }
        return b.toString();
    }
}
