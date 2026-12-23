package com.microjainslee.ra.gtpv2c;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.Address;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import com.microjainslee.ra.gtpv2c.event.Gtpv2MessageEvent;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * TS 29.274 Delete Bearer Command (66) and Delete Bearer Failure Indication (67):
 * "messages without explicit response" (Table 6.1-1, clause 4.2.5). Codec + message-type
 * semantics only — the MME/SGW -> SGW-C/PGW-C procedure is EPC-side (w21).
 *
 * <p>Sequences of Command-triggered messages have the most significant bit set (clause 7.6).
 */
class Gtpv2DeleteBearerTest {

    private static final long T3_MS = 40L;
    private Gtpv2RaEndpoint ra;

    @AfterEach
    void tearDown() {
        if (ra != null) {
            ra.deactivate();
        }
    }

    /** §6.1 Table 6.1-1 / §5.4: type 66 decodes to the new type with the header TEID and sequence (old: UNKNOWN). */
    @Test
    void rawDeleteBearerCommandDecodesToType66WithTeidAndSequence() {
        byte[] wire = {
                0x48, 0x42, 0x00, 0x08,          // version 2, T=1, type 66, length 8
                0x00, 0x00, 0x01, 0x23,          // TEID = 0x123
                (byte) 0x80, 0x00, 0x0A, 0x00    // sequence 0x80000A (command: MSB set, §7.6), spare
        };
        Gtpv2Message msg = Gtpv2Codec.decode(wire);
        assertEquals(Gtpv2MessageType.DELETE_BEARER_COMMAND, msg.type());
        assertEquals(0x123, msg.teid());
        assertEquals(0x80_000A, msg.sequence());
    }

    /** §6.1 Table 6.1-1: 66 is Initial, 67 Triggered; both carry a TEID header (T=1, §5.4) but neither is a T3 request/response. */
    @Test
    void deleteBearerTypesCarryTeidButAreNeitherRequestNorResponse() {
        assertTrue(Gtpv2MessageType.DELETE_BEARER_COMMAND.teidInHeader());
        assertTrue(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION.teidInHeader());
        assertFalse(Gtpv2MessageType.DELETE_BEARER_COMMAND.isRequest());
        assertFalse(Gtpv2MessageType.DELETE_BEARER_COMMAND.isResponse());
        assertFalse(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION.isRequest());
        assertFalse(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION.isResponse());
    }

    /** §8.32 Figure 8.32-1: bit 1 PPC, bit 2 VB, bit 3 Vind, bit 4 ASI; bits 5-8 spare = 0. */
    @Test
    void bearerFlagsUseTheSpecBitPositions() {
        assertEquals(0x01, Gtpv2Ies.BEARER_FLAG_PPC);
        assertEquals(0x02, Gtpv2Ies.BEARER_FLAG_VB);
        assertEquals(0x04, Gtpv2Ies.BEARER_FLAG_VIND);
        assertEquals(0x08, Gtpv2Ies.BEARER_FLAG_ASI);
        assertThrows(IllegalArgumentException.class, () -> Gtpv2Ies.bearerFlags(0x10));
    }

    /** Table 7.2.17.1-2: Bearer Context = EBI + Bearer Flags + RAN/NAS Release Cause. */
    @Test
    void deleteBearerCommandRoundTripsWithBearerContext() {
        Gtpv2Ie bc = new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Ies.bearerContext(
                Gtpv2Ies.ebi(5),
                Gtpv2Ies.bearerFlags(Gtpv2Ies.BEARER_FLAG_VB | Gtpv2Ies.BEARER_FLAG_VIND),
                Gtpv2Ies.ranNasCause(1, 0, new byte[] {0x03})));   // S1AP, Radio Network Layer, cause 3
        Gtpv2Ie bc2 = new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Ies.bearerContext(
                Gtpv2Ies.ebi(6), Gtpv2Ies.bearerFlags(Gtpv2Ies.BEARER_FLAG_VB)));
        Gtpv2Message cmd = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, 0x42, 0x80_0007, (byte) 1,
                List.of(bc, bc2));
        byte[] wire = Gtpv2Codec.encode(cmd);
        assertEquals(0x48, wire[0] & 0xff, "Delete Bearer Command must set T=1");
        assertEquals(66, wire[1] & 0xff, "message type octet");
        Gtpv2Message back = Gtpv2Codec.decode(wire);
        assertEquals(Gtpv2MessageType.DELETE_BEARER_COMMAND, back.type());
        assertEquals(0x42, back.teid());
        assertEquals(0x80_0007, back.sequence());
        List<Gtpv2Ie> contexts = back.ies().stream().filter(i -> i.type() == Gtpv2Ie.BEARER_CONTEXT).toList();
        assertEquals(2, contexts.size(), "Bearer Contexts is a list (same type and instance)");
        List<Gtpv2Ie> inner = Gtpv2Ies.decodeGrouped(contexts.get(0).value());
        assertEquals(Gtpv2Ie.EBI, inner.get(0).type());
        assertEquals(5, inner.get(0).value()[0] & 0xff);
        assertEquals(Gtpv2Ie.BEARER_FLAGS, inner.get(1).type());
        assertEquals(0x06, inner.get(1).value()[0] & 0xff, "VB (bit 2) | Vind (bit 3)");
        assertEquals(Gtpv2Ie.RAN_NAS_CAUSE, inner.get(2).type());
        assertArrayEquals(new byte[] {0x10, 0x03}, inner.get(2).value());
        List<Gtpv2Ie> inner2 = Gtpv2Ies.decodeGrouped(contexts.get(1).value());
        assertEquals(6, inner2.get(0).value()[0] & 0xff);
        assertEquals(0x02, inner2.get(1).value()[0] & 0xff, "VB only");
    }

    /** Table 7.2.17.2-1/-2: message Cause + Bearer Context = EBI + Cause for each failed bearer. */
    @Test
    void deleteBearerFailureIndicationRoundTripsWithFailedBearerContext() {
        Gtpv2Ie bc = new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Ies.bearerContext(
                Gtpv2Ies.ebi(6),
                Gtpv2Ies.cause(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND)));
        Gtpv2Message fi = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, 0x42, 0x80_0007, (byte) 1,
                List.of(Gtpv2Ies.cause(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND), bc));
        byte[] wire = Gtpv2Codec.encode(fi);
        assertEquals(0x48, wire[0] & 0xff);
        assertEquals(67, wire[1] & 0xff, "message type octet");
        Gtpv2Message back = Gtpv2Codec.decode(wire);
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, back.type());
        assertEquals(0x42, back.teid());
        assertEquals(0x80_0007, back.sequence());
        assertEquals(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND, back.first(Gtpv2Ie.CAUSE).value()[0] & 0xff);
        List<Gtpv2Ie> inner = Gtpv2Ies.decodeGrouped(back.first(Gtpv2Ie.BEARER_CONTEXT).value());
        assertEquals(Gtpv2Ie.EBI, inner.get(0).type());
        assertEquals(6, inner.get(0).value()[0] & 0xff);
        assertEquals(Gtpv2Ie.CAUSE, inner.get(1).type());
        assertEquals(64, inner.get(1).value()[0] & 0xff, "Context not found");
    }

    /** §7.6: no reply is expected for a Command, so outbound 66 arms no T3/N3 and is never retransmitted. */
    @Test
    void outboundDeleteBearerCommandArmsNoT3AndIsNotRetransmitted() throws Exception {
        ra = new Gtpv2RaEndpoint((byte) 1, T3_MS, 3);
        List<byte[]> sent = Collections.synchronizedList(new ArrayList<>());
        ra.setSink((bytes, peer) -> sent.add(bytes));
        ra.activate(recording(new ArrayList<>()));
        InetSocketAddress peer = new InetSocketAddress("192.0.2.60", 2123);
        Gtpv2Message cmd = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, 0x42, 0x80_0009, (byte) 1, List.of());
        ra.sendCommand(new SendGtpv2Message(cmd, peer));
        assertEquals(1, sent.size());
        assertEquals(0, ra.outstandingCount(), "Command must arm no T3-RESPONSE");
        assertEquals(0, ra.cachedResponses(), "Command must cache no replay");
        Thread.sleep(T3_MS * 3);
        assertEquals(1, sent.size(), "Delete Bearer Command must not be retransmitted");
        assertEquals(0, ra.outstandingCount());
    }

    /** An inbound Command is fired to the SBB and, having no response message, is never answered by the RA. */
    @Test
    void inboundDeleteBearerCommandIsFiredAndNotAnswered() {
        ra = new Gtpv2RaEndpoint((byte) 1);
        List<byte[]> sent = Collections.synchronizedList(new ArrayList<>());
        List<SleeEvent> events = Collections.synchronizedList(new ArrayList<>());
        ra.setSink((bytes, peer) -> sent.add(bytes));
        ra.activate(recording(events));
        InetSocketAddress peer = new InetSocketAddress("192.0.2.61", 2123);
        byte[] wire = {
                0x48, 0x42, 0x00, 0x08,
                0x00, 0x00, 0x01, 0x23,
                (byte) 0x80, 0x00, 0x0A, 0x00
        };
        ra.receive(wire, peer);
        assertEquals(0, sent.size(), "a Command has no response, the RA must not answer");
        assertEquals(1, events.stream().filter(Gtpv2MessageEvent.class::isInstance).count());
        Gtpv2MessageEvent evt = (Gtpv2MessageEvent) events.get(0);
        assertEquals(Gtpv2MessageType.DELETE_BEARER_COMMAND, evt.message().type());
    }

    /**
     * A Failure Indication (67) is Triggered with no reply (§4.2.5), not a Response, so it cancels
     * no T3-RESPONSE even when its sequence matches a Command-triggered Request (§7.6, MSB set).
     */
    @Test
    void inboundFailureIndicationCancelsNoOutstandingRequest() {
        ra = new Gtpv2RaEndpoint((byte) 1, T3_MS, 3);
        List<SleeEvent> events = Collections.synchronizedList(new ArrayList<>());
        ra.setSink((bytes, peer) -> { });
        ra.activate(recording(events));
        InetSocketAddress peer = new InetSocketAddress("192.0.2.62", 2123);
        Gtpv2Message dbr = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_REQUEST, 0, 0x80_002A, (byte) 1,
                List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5})));
        ra.sendCommand(new SendGtpv2Message(dbr, peer));
        assertEquals(1, ra.outstandingCount());
        Gtpv2Message dbfi = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, 0x42, 0x80_002A, (byte) 1,
                List.of(Gtpv2Ies.cause(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Ies.bearerContext(
                                Gtpv2Ies.ebi(5),
                                Gtpv2Ies.cause(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND)))));
        ra.receive(Gtpv2Codec.encode(dbfi), peer);
        assertEquals(1, ra.outstandingCount(), "a Failure Indication must not cancel an outstanding request");
        assertTrue(events.stream().anyMatch(e -> e instanceof Gtpv2MessageEvent m
                && m.message().type() == Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION));
    }

    private static RaBootstrapPort recording(List<SleeEvent> events) {
        return new RaBootstrapPort() {
            @Override
            public ActivityHandle createActivityHandle(String id) {
                return () -> id;
            }

            @Override
            public void fireEvent(SleeEvent event, ActivityHandle handle, Address address) {
                events.add(event);
            }
        };
    }
}
