package com.microjainslee.ra.pfcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.Address;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.ra.pfcp.command.PfcpAssociateCommand;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TS 29.244 End Marker support (§5.3.2): SNDEM in PFCPSMReq-Flags (§8.2.31), the new F-TEID
 * in Update Forwarding Parameters (§7.5.4.3), and the EMPU bit of UP Function Features
 * (§8.2.25), each encoded, decoded and exposed in typed form.
 */
class PfcpEndMarkerTest {

    private static final HexFormat HEX = HexFormat.of();

    @Test
    void smReqFlagsSndemGoldenOctets() {
        // §8.2.31: octet 5 bit 1 = DROBU, bit 2 = SNDEM, bit 3 = QAURR.
        assertArrayEquals(new byte[] {0x02},
                PfcpIes.pfcpSmReqFlags(new PfcpSmReqFlags(false, true, false)).value());
        assertArrayEquals(new byte[] {0x03},
                PfcpIes.pfcpSmReqFlags(new PfcpSmReqFlags(true, true, false)).value());
        assertEquals(new PfcpSmReqFlags(false, true, true),
                PfcpIes.parsePfcpSmReqFlags(PfcpIes.pfcpSmReqFlags(new PfcpSmReqFlags(false, true, true))));
    }

    @Test
    void upFunctionFeaturesEmpuGoldenOctets() {
        // §8.2.25: EMPU = octet 6 / bit 1; the value octets are the Supported-Features octets.
        PfcpFunctionFeatures f = new PfcpFunctionFeatures(new byte[] {0x00, 0x01});
        assertTrue(f.endMarkerSupported());
        assertTrue(f.supports(6, 1));
        assertFalse(f.supports(5, 1));
        assertArrayEquals(HEX.parseHex("0001"), PfcpIes.upFunctionFeatures(new byte[] {0x00, 0x01}).value());
    }

    @Test
    void messageExposesFunctionFeatures() {
        PfcpMessage cpMsg = new PfcpMessage(PfcpMessageType.ASSOCIATION_SETUP_REQUEST, 0, 1,
                PfcpCodec.encodeIes(List.of(
                        PfcpIes.nodeId(PfcpNodeId.of("cp.lab")),
                        PfcpIes.recoveryTimeStamp(100),
                        PfcpIes.cpFunctionFeatures(new byte[] {0x01}))));
        assertEquals(new PfcpFunctionFeatures(new byte[] {0x01}), cpMsg.cpFunctionFeatures());
        assertNull(cpMsg.upFunctionFeatures());
    }

    @Test
    void smReqWithSndemCarriesFlagAndNewFteidOnTheWire() throws Exception {
        // §5.3.2: a Session Modification Request switching the downstream F-TEID sets SNDEM.
        List<PfcpIe> ies = List.of(
                PfcpIes.pfcpSmReqFlags(new PfcpSmReqFlags(false, true, false)),
                PfcpIes.updateFar(2, PfcpIe.APPLY_FORW,
                        new PfcpFteid(0xe001, InetAddress.getByName("192.0.2.1"), 0),
                        PfcpIe.INTERFACE_ACCESS));
        PfcpMessage msg = PfcpMessage.sessionModificationRequest(9L, 5, ies);
        assertEquals(new PfcpSmReqFlags(false, true, false), msg.pfcpSmReqFlags());

        PfcpMessage back = PfcpCodec.decode(PfcpCodec.encode(msg));
        assertTrue(back.pfcpSmReqFlags().sendEndMarker());
        PfcpFar far = PfcpIes.parseUpdateFar(back.first(PfcpIe.UPDATE_FAR));
        assertEquals(0xe001, far.remote().teid());
        assertEquals("192.0.2.1", far.remote().address().getHostAddress());
    }

    @Test
    void associationResponseStoresPeerFeaturesNodeIdAndIgnoresRecovery() throws Exception {
        PfcpRaEndpoint ra = new PfcpRaEndpoint();
        List<byte[]> wire = new ArrayList<>();
        ra.setSink((bytes, peer) -> wire.add(bytes));
        ra.setNodeId(PfcpNodeId.of(InetAddress.getByName("127.0.0.1")));
        ra.setRecoverySeconds(100);
        ra.activate(recording(new ArrayList<>()));

        InetSocketAddress up = new InetSocketAddress("192.0.2.20", 8805);
        ra.sendCommand(new PfcpAssociateCommand(up));
        PfcpMessage req = PfcpCodec.decode(wire.get(0));

        ra.receive(PfcpCodec.encode(new PfcpMessage(PfcpMessageType.ASSOCIATION_SETUP_RESPONSE, 0,
                req.sequence(), PfcpCodec.encodeIes(List.of(
                        PfcpIes.nodeId(PfcpNodeId.of(InetAddress.getByName("192.0.2.20"))),
                        PfcpIes.cause(PfcpIe.CAUSE_REQUEST_ACCEPTED),
                        PfcpIes.recoveryTimeStamp(200),
                        PfcpIes.upFunctionFeatures(new byte[] {0x00, 0x01}))))), up);

        assertTrue(ra.peer(up).live());
        // Table 7.4.4.1-2 NOTE: the Recovery Timestamp in an Association Setup Response
        // shall be ignored; peer recovery comes from the Heartbeat Response (Table 7.4.2.2-1).
        assertEquals(-1, ra.peerRecoverySeconds(up));
        ra.receive(PfcpCodec.encode(new PfcpMessage(PfcpMessageType.HEARTBEAT_RESPONSE, 0, 9,
                PfcpCodec.encodeIes(List.of(PfcpIes.recoveryTimeStamp(200))))), up);
        assertEquals(200, ra.peerRecoverySeconds(up));
        assertTrue(ra.peerFeatures(up).endMarkerSupported());
        assertEquals("192.0.2.20", ra.peerNodeId(up).address().getHostAddress());
    }

    @Test
    void associationRequestStoresPeerCpFeatures() throws Exception {
        PfcpRaEndpoint up = new PfcpRaEndpoint();
        up.setNodeId(PfcpNodeId.of(InetAddress.getByName("192.0.2.20")));
        up.activate(recording(new ArrayList<>()));

        InetSocketAddress cp = new InetSocketAddress("192.0.2.14", 8805);
        up.receive(PfcpCodec.encode(new PfcpMessage(PfcpMessageType.ASSOCIATION_SETUP_REQUEST, 0, 7,
                PfcpCodec.encodeIes(List.of(
                        PfcpIes.nodeId(PfcpNodeId.of(InetAddress.getByName("192.0.2.14"))),
                        PfcpIes.recoveryTimeStamp(150),
                        PfcpIes.cpFunctionFeatures(new byte[] {0x01}))))), cp);

        // Table 7.4.4.1-1 NOTE: the Recovery Timestamp in an Association Setup Request
        // shall be ignored, so peer recovery stays unknown (-1) until a Heartbeat Response.
        assertEquals(-1, up.peerRecoverySeconds(cp));
        assertTrue(up.peerFeatures(cp).supports(5, 1), "CP LOAD feature bit");
        assertEquals("192.0.2.14", up.peerNodeId(cp).address().getHostAddress());
    }

    private static RaBootstrapPort recording(List<SleeEvent> events) {
        return new RaBootstrapPort() {
            @Override public ActivityHandle createActivityHandle(String id) { return () -> id; }
            @Override public void fireEvent(SleeEvent event, ActivityHandle handle, Address address) {
                events.add(event);
            }
        };
    }
}
