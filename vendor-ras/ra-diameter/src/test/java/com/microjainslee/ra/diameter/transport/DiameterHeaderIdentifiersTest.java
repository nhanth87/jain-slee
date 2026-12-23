/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.diameter.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.microjainslee.ra.diameter.DiameterRaConfig;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.jdiameter.api.Message;
import org.jdiameter.client.api.IMessage;
import org.jdiameter.client.impl.parser.MessageParser;
import org.junit.Test;

/**
 * RFC 6733 section 3, specs/rfc6733.txt:1985-2007 (Hop-by-Hop Identifier) and :2009-2020
 * (End-to-End Identifier): a request's Hop-by-Hop Identifier is unique on a connection at any
 * given time and normally monotonically increasing from a random start; the End-to-End Identifier
 * is unique on each request; an answer carries the same values as its request.
 */
public class DiameterHeaderIdentifiersTest {

    private static final long CX = DiameterRaConfig.APP_CX;

    @Test
    public void outboundRequestsCarryUniqueMonotonicNonZeroHeaderIdentifiers() throws Exception {
        DiameterRaConfig config = new DiameterRaConfig();
        config.setOriginHost("icscf.id.test");
        config.setRealm("id.test");
        CorsacDiameterTransport transport = new CorsacDiameterTransport(config, new Callbacks());

        MessageParser parser = new MessageParser();
        Set<Long> hopByHop = new HashSet<>();
        Set<Long> endToEnd = new HashSet<>();
        long previous = -1L;
        for (int i = 0; i < 64; i++) {
            IMessage built = transport.toJdiameter(new SendDiameterRequest("id-" + i, CX, 300,
                    "hss.id.test", "id.test", Map.of(1, "alice@id.test")));
            Message wire = encode(parser, built);
            long hbh = wire.getHopByHopIdentifier() & 0xffff_ffffL;
            long ete = wire.getEndToEndIdentifier() & 0xffff_ffffL;
            assertNotEquals("RFC 6733 section 3: request Hop-by-Hop must not be 0", 0L, hbh);
            assertNotEquals("RFC 6733 section 3: request End-to-End must not be 0", 0L, ete);
            assertTrue("Hop-by-Hop unique per connection at any given time", hopByHop.add(hbh));
            assertTrue("End-to-End unique per request", endToEnd.add(ete));
            if (previous >= 0 && hbh > previous) {
                assertEquals("monotonically increasing by 1 (modulo 2^32, skipping 0)",
                        (previous + 1L) & 0xffff_ffffL, hbh);
            }
            previous = hbh;
        }
        assertEquals(64, hopByHop.size());
        assertEquals(64, endToEnd.size());
    }

    @Test
    public void answerCopiesRequestHeaderIdentifiersVerbatim() throws Exception {
        sendAndAnswerRoundTrip(0x1234_5678L, 0x9abc_def0L);
        sendAndAnswerRoundTrip(0xffff_ffffL, 1L);
    }

    private static void sendAndAnswerRoundTrip(long hopByHop, long endToEnd) throws Exception {
        DiameterRaConfig config = new DiameterRaConfig();
        config.setOriginHost("hss.id.test");
        config.setRealm("id.test");
        CorsacDiameterTransport transport = new CorsacDiameterTransport(config, new Callbacks());
        MessageParser parser = new MessageParser();
        IMessage answer = transport.toJdiameter(new SendDiameterAnswer("id;1", CX, 300, 5012L,
                hopByHop, endToEnd, Map.of()));
        Message wire = encode(parser, answer);
        assertEquals("RFC 6733 section 3: answer copies request Hop-by-Hop",
                hopByHop, wire.getHopByHopIdentifier() & 0xffff_ffffL);
        assertEquals("RFC 6733 section 3: answer copies request End-to-End",
                endToEnd, wire.getEndToEndIdentifier() & 0xffff_ffffL);
    }

    private static Message encode(MessageParser parser, IMessage message) throws Exception {
        ByteBuffer encoded = parser.encodeMessage(message);
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        return parser.createMessage(CorsacDiameterTransport.framed(bytes));
    }

    private static final class Callbacks implements DiameterTransportCallbacks {
        @Override public void onPeerConnected(String peerId) { }
        @Override public void onPeerDisconnected(String peerId) { }
        @Override public void onMessage(String peerId, org.jdiameter.api.Message msg, MessageReplyWriter writer) { }
    }
}
