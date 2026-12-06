/*
 * micro-jainslee — example application (example-ss7-cluster-lab)
 */

package com.example.ss7clusterlab;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.SbbAnnotation;
import com.microjainslee.ra.jss7.command.Ss7Command;
import com.microjainslee.ra.jss7.event.Ss7MapEvent;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.restcomm.protocols.ss7.map.api.service.supplementary.ProcessUnstructuredSSRequest;
import org.restcomm.protocols.ss7.map.api.service.supplementary.UnstructuredSSResponse;

/**
 * Two-step USSD menu, one SBB entity per MAP dialog (the RA's activity):
 *
 * <pre>
 *  MSC (jSS7 map-load client)                 this node (ra-jss7 + UssdMenuSbb)
 *   TC-BEGIN    ProcessUnstructuredSS-Req  ──▶  remember invokeId
 *               UnstructuredSS-Req (menu)  ◀──  TC-CONTINUE
 *   TC-CONTINUE UnstructuredSS-Rsp (digit) ──▶  (may arrive on the OTHER node: it is
 *                                               forwarded here by OTID range, ADR 0007 D11)
 *               ProcessUnstructuredSS-Rsp  ◀──  TC-END, with the remembered invokeId
 * </pre>
 *
 * The invoke id lives in the entity: the container keeps one entity per activity
 * for the whole dialog and releases it when the dialog ends.
 */
@SbbAnnotation(name = "UssdMenuSbb", vendor = "com.example.ss7clusterlab", version = "1.0")
public final class UssdMenuSbb implements Sbb, SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(UssdMenuSbb.class);

    private final RaCommandPort ss7;
    private final LabStats stats;
    private final String nodeId;

    private long processUnstructuredInvokeId = -1L;

    public UssdMenuSbb(RaCommandPort ss7, LabStats stats, String nodeId) {
        this.ss7 = ss7;
        this.stats = stats;
        this.nodeId = nodeId;
    }

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        if (!(event instanceof Ss7MapEvent.Service service)) {
            stats.delivered(event.getClass().getSimpleName());
            return;
        }
        stats.delivered("Service:" + service.message().getClass().getSimpleName());
        switch (service.message()) {
            case ProcessUnstructuredSSRequest request -> onMenuRequest(service.dialogId(), request);
            case UnstructuredSSResponse response -> onMenuChoice(service.dialogId(), response);
            default -> { }
        }
    }

    private void onMenuRequest(String dialogId, ProcessUnstructuredSSRequest request) {
        stats.begins.incrementAndGet();
        processUnstructuredInvokeId = request.getInvokeId();
        send(new Ss7Command.MapProcessUnstructuredSsResponse(
                dialogId, request.getInvokeId(), "1. Balance 2. Bundles (" + nodeId + ")", false));
    }

    private void onMenuChoice(String dialogId, UnstructuredSSResponse response) {
        if (processUnstructuredInvokeId < 0) {
            LOG.warn("menu choice on dialog {} without a menu request on this entity", dialogId);
            stats.failures.incrementAndGet();
            return;
        }
        if (send(new Ss7Command.MapProcessUnstructuredSsResponse(
                dialogId, processUnstructuredInvokeId, "Balance 100 ETB (" + nodeId + ")", true))) {
            stats.completed.incrementAndGet();
        }
    }

    private boolean send(Ss7Command command) {
        long start = System.nanoTime();
        try {
            ss7.sendCommand(command);
            stats.sendNanos.add(System.nanoTime() - start);
            stats.sends.increment();
            return true;
        } catch (RuntimeException e) {
            stats.failures.incrementAndGet();
            LOG.warn("send {} on dialog {} failed: {}", command.getClass().getSimpleName(),
                    command.dialogId(), e.toString());
            return false;
        }
    }
}
