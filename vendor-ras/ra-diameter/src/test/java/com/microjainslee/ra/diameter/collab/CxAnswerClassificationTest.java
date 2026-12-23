/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.diameter.collab;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.microjainslee.ra.diameter.DiameterRaConfig;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.avp.DiameterAvpEncoder;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import java.util.List;
import org.jdiameter.api.Avp;
import org.jdiameter.client.api.IMessage;
import org.jdiameter.client.impl.parser.MessageParser;
import org.junit.Test;

/** TS 29.229 §6.2, text lines 1167-1170; TS 29.228 §6.3.1, lines 2414-2415. */
public class CxAnswerClassificationTest {
    private static final long VENDOR_3GPP = 10_415L;

    @Test
    public void experimentalCxCodesRemainAvailableToTheSbb() {
        for (long result : List.of(2001L, 2002L)) {
            IMessage message = answer();
            DiameterAvpEncoder.encode(List.of(DiameterAvp.grouped(297, 0L, true, List.of(
                    DiameterAvp.u32(266, 0L, VENDOR_3GPP, true),
                    DiameterAvp.u32(298, 0L, result, true)))), message.getAvps());

            DiameterAnswerEvent event = (DiameterAnswerEvent) new DiameterEventClassifier().classify(message);

            assertEquals(result, event.resultCode());
            assertFalse("Experimental-Result answer has no base Result-Code", event.avps().containsKey(268));
            var group = event.avpsStructured().stream().filter(avp -> avp.code() == 297).findFirst().orElseThrow();
            assertTrue(group.children().stream().anyMatch(avp -> avp.code() == 298
                    && avp.type() == DiameterAvp.Type.UNSIGNED32 && avp.asUnsigned32() == result));
        }
    }

    @Test
    public void unableToComply5012RemainsABaseResult() {
        IMessage message = answer();
        message.getAvps().addAvp(Avp.RESULT_CODE, 5012L, true);

        DiameterAnswerEvent event = (DiameterAnswerEvent) new DiameterEventClassifier().classify(message);

        assertEquals(5012L, event.resultCode());
        assertEquals("5012", event.avps().get(268));
        assertFalse(event.avps().containsKey(298));
    }

    private static IMessage answer() {
        IMessage message = new MessageParser().createEmptyMessage(300, DiameterRaConfig.APP_CX);
        message.setRequest(false);
        message.getAvps().addAvp(Avp.SESSION_ID, "cx-classifier", true, false, true);
        return message;
    }
}
