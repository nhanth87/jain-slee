package com.microjainslee.ra.pfcp;

import java.util.Arrays;
import java.util.Objects;

/**
 * UP Function Features / CP Function Features bitmask (TS 29.244 §8.2.25 / §8.2.58).
 * The value octets are the Supported-Features octets that follow the TLV header (octet 5
 * onwards); each bit set indicates the corresponding feature is supported. Spare bits are
 * ignored by the receiver.
 */
public record PfcpFunctionFeatures(byte[] value) {
    public PfcpFunctionFeatures {
        value = Objects.requireNonNull(value, "value").clone();
    }

    /** True when the given octet/bit is set. Octet and bit are numbered as in the spec tables
     *  (e.g. EMPU is octet 6 / bit 1, §8.2.25 Table 8.2.25-1). */
    public boolean supports(int octet, int bit) {
        int idx = octet - 5;
        if (idx < 0 || idx >= value.length) {
            return false;
        }
        return (value[idx] & (1 << (bit - 1))) != 0;
    }

    /** EMPU (§8.2.25 Table 8.2.25-1, octet 6 / bit 1): the UP function can send End Marker packets. */
    public boolean endMarkerSupported() {
        return supports(6, 1);
    }

    @Override
    public byte[] value() {
        return value.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof PfcpFunctionFeatures other && Arrays.equals(value, other.value);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(value);
    }
}
