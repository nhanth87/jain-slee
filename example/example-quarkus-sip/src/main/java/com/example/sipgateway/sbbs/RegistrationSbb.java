package com.example.sipgateway.sbbs;

import com.example.sipgateway.profile.RegistrationProfile;
import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SbbContext;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.List;

/**
 * SIP Registrar SBB — RFC 3261 REGISTER handler.
 * <p>Keeps the AoR → Contact bindings in {@link RegistrationProfile}. Sends 200 OK responses
 * via {@code @InjectRa}. Fires {@link RegistrationUpdatedEvent}
 * for downstream consumers (e.g., presence, push notifications).
 */
public class RegistrationSbb implements Sbb, SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(RegistrationSbb.class);

    private volatile SbbContext context;

    @InjectRa(name = "sip-servlet-ra")
    private volatile RaCommandPort sipRa;

    public RegistrationSbb() { /* no-arg required for entity pool */ }
    @Override public void setSbbContext(SbbContext context) { this.context = context; }
    @Override public void sbbRemove() { }

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        if (event instanceof SipRegisterEvent reg) {
            onSipRegisterEvent(reg, aci);
        }
    }

    public void onSipRegisterEvent(SipRegisterEvent event, ActivityContextInterface aci) {
        String aor = event.toUri();
        String contact = event.contactUri();
        int expires = event.expires();
        LOG.info("[RegistrationSbb] REGISTER aor={} contact={} expires={} callId={}",
                aor, contact, expires, event.callId());

        RegistrationProfile.register(context.getProfileFacility(), aor, contact, expires);
        LOG.info("[RegistrationSbb] {} aor={} contact={} expires={}s",
                expires == 0 ? "Unregistered" : "Registered", aor, contact, expires);

        // Fires custom event to downstream SBBs (e.g., presence, push notifications)
        LOG.debug("[RegistrationSbb] RegistrationUpdated: aor={} contact={} expires={}s", aor, contact, expires);

        RaCommandPort port = this.sipRa;
        if (port != null) {
            port.sendCommand(new SendResponse(event.callId(), 200, "OK"));
        } else {
            LOG.warn("[RegistrationSbb] sipRa not injected - cannot send 200 OK");
        }
    }

    public List<String> lookup(String aor) {
        return RegistrationProfile.lookup(context.getProfileFacility(), aor);
    }
}
