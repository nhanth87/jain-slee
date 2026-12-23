package com.microjainslee.ra.pfcp;

import java.util.List;
import java.util.Objects;

/**
 * Error Indication Report within a PFCP Session Report Request (TS 29.244 §7.5.8.4): the
 * remote F-TEID(s) of the GTP-U bearer(s) for which an Error Indication was received at
 * the UP function. At least one remote F-TEID is present.
 */
public record PfcpErrorIndicationReport(List<PfcpFteid> remoteFteids) {
    public PfcpErrorIndicationReport {
        remoteFteids = List.copyOf(Objects.requireNonNull(remoteFteids, "remoteFteids"));
        if (remoteFteids.isEmpty()) {
            throw new IllegalArgumentException("Error Indication Report needs at least one remote F-TEID");
        }
    }
}
