package wiki.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import wiki.core.proposal.PrincipalPurpose;
import wiki.http.application.ApiException;
import wiki.http.security.PrincipalContext;
import wiki.http.web.ServiceIdentity;

/** Loopback-only owner commands. Agent API filters reject browser Origin and enforce wiki.admin. */
@RestController
@RequestMapping(value = "/api/wiki/v1/admin", consumes = MediaType.APPLICATION_JSON_VALUE)
public final class OfficeCliController {
    private final UiSessions sessions;
    private final ServiceIdentity identity;
    private final boolean headless;
    private final ConfigurableApplicationContext context;
    private final ObjectMapper mapper;

    OfficeCliController(UiSessions sessions, ServiceIdentity identity, boolean headless,
                        ConfigurableApplicationContext context, ObjectMapper mapper) {
        this.sessions = sessions;
        this.identity = identity;
        this.headless = headless;
        this.context = context;
        this.mapper = mapper;
    }

    public record Target(String instanceId) {}

    @PostMapping("/cli-session")
    public Map<String, Object> session(@RequestBody Target target, HttpServletResponse response) {
        if (!verifyOwner(target, response)) return Map.of("code", "INSTANCE_MISMATCH");
        var session = sessions.beginCliSession();
        if (session == null) throw ApiException.serviceNotReady();
        return Map.of("sessionId", session.id(), "csrfToken", session.csrfToken(),
                "instanceId", identity.instanceId(), "headless", headless);
    }

    @PostMapping("/stop")
    public Map<String, Object> stop(@RequestBody Target target, HttpServletResponse response) throws IOException {
        if (!verifyOwner(target, response)) return Map.of("code", "INSTANCE_MISMATCH");
        if (!headless) {
            response.setStatus(409);
            return Map.of("code", "GUI_INSTANCE_RUNNING");
        }
        byte[] ack = mapper.writeValueAsBytes(Map.of("status", "STOPPING", "instanceId", identity.instanceId()));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setContentLength(ack.length);
        response.getOutputStream().write(ack);
        response.flushBuffer();
        // Graceful shutdown waits for requests to finish, so never run it on the request thread.
        var shutdown = new Thread(context::close, "office-cli-shutdown");
        shutdown.setDaemon(false);
        shutdown.start();
        return null;
    }

    private boolean verifyOwner(Target target, HttpServletResponse response) {
        var auth = PrincipalContext.require();
        var actor = auth.principal();
        if (!auth.scopes().contains("wiki.admin")
                || !SharedWikiServiceApplication.ADMIN_APP_ID.equals(actor.agentAppId().value())
                || !SharedWikiServiceApplication.ADMIN_CREDENTIAL_ID.equals(actor.credentialId().value())
                || actor.purpose() != PrincipalPurpose.ADMINISTRATION) throw ApiException.scopeDenied();
        response.setHeader("Cache-Control", "no-store");
        if (identity.instanceId().equals(target.instanceId())) return true;
        response.setStatus(409);
        return false;
    }
}
