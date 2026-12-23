package com.microjainslee.ra.pfcp;

import java.util.List;
import java.util.Objects;

/**
 * Downlink Data Report within a PFCP Session Report Request (TS 29.244 §7.5.8.2): the PDR
 * ID(s) for which downlink data packets have been received or discarded at the UP function.
 * At least one PDR ID is present. The optional Downlink Data Service Information, DL Data
 * Packets Size and Data Status IEs are not modelled.
 */
public record PfcpDownlinkDataReport(List<Integer> pdrIds) {
    public PfcpDownlinkDataReport {
        pdrIds = List.copyOf(Objects.requireNonNull(pdrIds, "pdrIds"));
        if (pdrIds.isEmpty()) {
            throw new IllegalArgumentException("Downlink Data Report needs at least one PDR ID");
        }
    }
}
