package wiki.service;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/** Browser approval and local administrator authentication are independent session issuers. */
public final class UiSessions implements AutoCloseable {
    public static final String COOKIE = "OFFICE_WIKI_HUMAN";
    public static final String ATTRIBUTE = "wiki.ui.humanSession";
    private static final Duration SESSION_LIFETIME = Duration.ofHours(8);
    private final Clock clock;
    private final boolean enabled;
    private final boolean writeEnabled;
    private final Map<String, Session> sessions = new HashMap<>();
    public UiSessions(Clock clock, boolean enabled, boolean writeEnabled) {
        this.clock = clock;
        this.enabled = enabled;
        this.writeEnabled = enabled && writeEnabled;
    }

    public boolean enabled() { return enabled; }
    public boolean writeEnabled() { return writeEnabled; }

    public Session approveBrowser(String request) {
        if (!enabled || request == null || !request.matches("pair-[0-9]{6}")
                || !OfficeWiki.approve(request.substring(5))) return null;
        return beginSession(SESSION_LIFETIME, false);
    }

    Session beginCliSession() {
        return enabled ? beginSession(Duration.ofMinutes(5), true) : null;
    }

    private synchronized Session beginSession(Duration lifetime, boolean cli) {
        prune();
        if (sessions.size() >= 8) return null;
        Session session = new Session(random(), random(), clock.instant().plus(lifetime), cli);
        sessions.put(session.id(), session);
        return session;
    }

    public synchronized Session find(String id) {
        prune();
        return id == null ? null : sessions.get(id);
    }

    public synchronized void revoke(String id) { sessions.remove(id); }

    private void prune() {
        sessions.values().removeIf(session -> !clock.instant().isBefore(session.expiresAt()));
    }

    @Override public synchronized void close() { sessions.clear(); }

    static String random() {
        byte[] bytes = new byte[32]; new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public record Session(String id, String csrfToken, Instant expiresAt, boolean cli) {
        @Override public String toString() { return "HumanSession[redacted]"; }
    }
}

