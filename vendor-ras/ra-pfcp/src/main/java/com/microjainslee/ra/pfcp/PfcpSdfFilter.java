package com.microjainslee.ra.pfcp;

import java.util.Arrays;
import java.util.Objects;

/**
 * Service Data Flow Filter (TS 29.244 §8.2.5): a single IP flow packet filter. The presence
 * of each optional field is driven by the flag octet of Figure 8.2.5-1; a {@code null}
 * component means the corresponding flag is cleared and the field is absent.
 *
 * <p>The {@code flowDescription} is an opaque octet string (TS 29.212 §5.4.2) and
 * {@code tosTrafficClass} the 2-octet ToS/Traffic Class + Mask pair (TS 29.212 §5.3.15);
 * their internal layout is not reproduced here. {@code securityParameterIndex} (§8.2.5,
 * TS 29.212 §5.3.51) is the 32-bit IPsec SPI, {@code flowLabel} the 20-bit IPv6 flow
 * label (TS 29.212 §5.3.52), and {@code sdfFilterId} the unsigned 32-bit SDF Filter ID
 * used by bidirectional SDF filters (§8.2.5, clause 5.2.1A.3).</p>
 */
public record PfcpSdfFilter(
        byte[] flowDescription,
        byte[] tosTrafficClass,
        Long securityParameterIndex,
        Integer flowLabel,
        Long sdfFilterId) {

    public PfcpSdfFilter {
        if (tosTrafficClass != null && tosTrafficClass.length != 2) {
            throw new IllegalArgumentException("ToS Traffic Class must be 2 octets");
        }
        if (securityParameterIndex != null
                && (securityParameterIndex < 0 || securityParameterIndex > 0xFFFF_FFFFL)) {
            throw new IllegalArgumentException("SPI must be an unsigned 32-bit value");
        }
        if (flowLabel != null && (flowLabel < 0 || flowLabel > 0xF_FFFF)) {
            throw new IllegalArgumentException("Flow Label must be a 20-bit value");
        }
        if (sdfFilterId != null && (sdfFilterId < 0 || sdfFilterId > 0xFFFF_FFFFL)) {
            throw new IllegalArgumentException("SDF Filter ID must be an unsigned 32-bit value");
        }
        flowDescription = flowDescription == null ? null : Arrays.copyOf(flowDescription, flowDescription.length);
        tosTrafficClass = tosTrafficClass == null ? null : Arrays.copyOf(tosTrafficClass, 2);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof PfcpSdfFilter f
                && Arrays.equals(flowDescription, f.flowDescription)
                && Arrays.equals(tosTrafficClass, f.tosTrafficClass)
                && Objects.equals(securityParameterIndex, f.securityParameterIndex)
                && Objects.equals(flowLabel, f.flowLabel)
                && Objects.equals(sdfFilterId, f.sdfFilterId);
    }

    @Override
    public int hashCode() {
        int h = Arrays.hashCode(flowDescription);
        h = 31 * h + Arrays.hashCode(tosTrafficClass);
        h = 31 * h + Objects.hashCode(securityParameterIndex);
        h = 31 * h + Objects.hashCode(flowLabel);
        h = 31 * h + Objects.hashCode(sdfFilterId);
        return h;
    }
}
