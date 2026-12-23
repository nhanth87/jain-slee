/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.diameter.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.microjainslee.ra.diameter.DiameterRaConfig;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import org.jdiameter.api.Avp;
import org.jdiameter.client.api.IMessage;
import org.jdiameter.client.impl.parser.MessageParser;
import org.junit.Test;

/**
 * TS 29.229 §6.2, text lines 1167-1170, and §6.4.2, lines 2300-2301:
 * Cx result values are Experimental-Result; 5012 is outside its assigned range.
 */
public class CxAnswerResultEncodingTest {
    private static final long CX = DiameterRaConfig.APP_CX;
    private static final long VENDOR_3GPP = 10_415L;

    @Test
    public void firstAndSubsequentRegistrationAreExperimentalOnlyOnEncodedMessage() throws Exception {
        for (long result : List.of(2001L, 2002L)) {
            IMessage wire = encode(new SendDiameterAnswer("cx;registration", CX, 300, 0L,
                    7L, 8L, Map.of(), List.of(experimentalResult(result))));

            assertNull("Cx result must not also be a base Result-Code", wire.getAvps().getAvp(268));
            Avp experimental = wire.getAvps().getAvp(297);
            assertNotNull("Experimental-Result group preserved by wire encoding", experimental);
            AvpSetAssertions.assertExperimentalResult(experimental, result);
        }
    }

    @Test
    public void cxOkFactoriesConstructExperimentalFirstRegistration() throws Exception {
        List<SendDiameterAnswer> answers = List.of(
                SendDiameterAnswer.ok("cx;map", CX, 300, 11L, 12L, Map.of(602, "sip:scscf.cx.test")),
                SendDiameterAnswer.ok("cx;structured", CX, 300, 13L, 14L,
                        List.of(DiameterAvp.utf8(602, VENDOR_3GPP, "sip:scscf.cx.test", true))));

        for (SendDiameterAnswer answer : answers) {
            assertEquals(0L, answer.resultCode());
            IMessage wire = encode(answer);
            assertNull("Cx ok() does not emit a base Result-Code", wire.getAvps().getAvp(268));
            Avp experimental = wire.getAvps().getAvp(297);
            assertNotNull("Cx ok() emits Experimental-Result", experimental);
            AvpSetAssertions.assertExperimentalResult(experimental, 2001L);
        }
    }

    @Test
    public void cxExperimentalErrorFactoryWrapsTableCodes() throws Exception {
        for (long result : List.of(5001L, 5002L, 5003L, 5004L, 5005L)) {
            SendDiameterAnswer answer = SendDiameterAnswer.error("cx;error", CX, 303, 15L, 16L, result);
            assertEquals(0L, answer.resultCode());
            IMessage wire = encode(answer);
            assertNull("Cx error is not a base Result-Code", wire.getAvps().getAvp(268));
            Avp experimental = wire.getAvps().getAvp(297);
            assertNotNull("Cx error is Experimental-Result", experimental);
            AvpSetAssertions.assertExperimentalResult(experimental, result);
        }
    }

    /** TS 29.228 §6.3.1 text lines 2406/2412: MAA success is base DIAMETER_SUCCESS. */
    @Test
    public void cxMultimediaAuthSuccessUsesBaseResultCode() throws Exception {
        IMessage wire = encode(SendDiameterAnswer.ok("cx;maa", CX, 303, 17L, 18L, Map.of()));

        assertEquals(2001L, wire.getAvps().getAvp(268).getUnsigned32());
        assertNull("MAA base success does not add Experimental-Result", wire.getAvps().getAvp(297));
    }

    /** TS 29.228 §6.3.1 lines 2414-2415 + RFC 6733 §7.1 lines 5239-5242: Unable-To-Comply is base 5012. */
    @Test
    public void unableToComplyUsesOnlyTheBaseResultCode() throws Exception {
        IMessage wire = encode(SendDiameterAnswer.error("cx;exception", CX, 303, 9L, 10L, 5012L));

        Avp result = wire.getAvps().getAvp(268);
        assertNotNull("base Result-Code is present", result);
        assertEquals(5012L, result.getUnsigned32());
        assertNull("base 5012 is not wrapped as Experimental-Result", wire.getAvps().getAvp(297));
    }

    /**
     * RFC 6733 section 7.1.5: an AVP with an unrecognized value is answered with base
     * Result-Code 5004 (DIAMETER_INVALID_AVP_VALUE) and Failed-AVP (279) containing the
     * offending AVP. TS 29.229 section 6.2.2.4's roaming 5004 stays Experimental-Result
     * (pinned by cxExperimentalErrorFactoryWrapsTableCodes); the container distinguishes.
     */
    @Test
    public void base5004WithFailedAvpEncodesOnWire() throws Exception {
        SendDiameterAnswer answer = new SendDiameterAnswer("cx;invalid-avp", CX, 301, 5004L,
                23L, 24L, Map.of(), List.of(DiameterAvp.grouped(279, 0L, true, List.of(
                        DiameterAvp.utf8(614, VENDOR_3GPP, "not-a-number", true)))));
        IMessage wire = encode(answer);

        assertEquals(5004L, wire.getAvps().getAvp(268).getUnsigned32());
        assertNull("base 5004 is not wrapped as Experimental-Result", wire.getAvps().getAvp(297));
        Avp failed = wire.getAvps().getAvp(279);
        assertNotNull("Failed-AVP group preserved by wire encoding", failed);
        assertEquals("not-a-number", failed.getGrouped().getAvp(614).getUTF8String());
    }

    @Test(expected = IllegalArgumentException.class)
    public void bareBase5004WithoutFailedAvpIsRejected() throws Exception {
        encode(new SendDiameterAnswer("cx;bare5004", CX, 301, 5004L,
                25L, 26L, Map.of()));
    }

    @Test(expected = IllegalArgumentException.class)
    public void directUaaCannotEncodeCxFirstRegistrationAsBaseResultCode() throws Exception {
        encode(new SendDiameterAnswer("cx;invalid", CX, 300, 2001L, 19L, 20L, Map.of()));
    }

    @Test(expected = IllegalArgumentException.class)
    public void cxAnswerWithZeroResultRequiresExperimentalResultGroup() throws Exception {
        encode(new SendDiameterAnswer("cx;missing", CX, 300, 0L, 21L, 22L, Map.of()));
    }

    private static DiameterAvp experimentalResult(long code) {
        return DiameterAvp.grouped(297, 0L, true, List.of(
                DiameterAvp.u32(266, 0L, VENDOR_3GPP, true),
                DiameterAvp.u32(298, 0L, code, true)));
    }

    private static IMessage encode(SendDiameterAnswer answer) throws Exception {
        DiameterRaConfig config = new DiameterRaConfig();
        config.setOriginHost("hss.cx.test");
        config.setRealm("cx.test");
        CorsacDiameterTransport transport = new CorsacDiameterTransport(config, new Callbacks());
        IMessage message = transport.toJdiameter(answer);
        MessageParser parser = new MessageParser();
        ByteBuffer encoded = parser.encodeMessage(message);
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        return parser.createMessage(CorsacDiameterTransport.framed(bytes));
    }

    private static final class AvpSetAssertions {
        private AvpSetAssertions() {}

        static void assertExperimentalResult(Avp group, long expectedCode) throws Exception {
            var children = group.getGrouped();
            assertEquals(10415L, children.getAvp(266).getUnsigned32());
            assertEquals(expectedCode, children.getAvp(298).getUnsigned32());
        }
    }

    private static final class Callbacks implements DiameterTransportCallbacks {
        @Override public void onPeerConnected(String peerId) { }
        @Override public void onPeerDisconnected(String peerId) { }
        @Override public void onMessage(String peerId, org.jdiameter.api.Message msg, MessageReplyWriter writer) { }
    }
}
