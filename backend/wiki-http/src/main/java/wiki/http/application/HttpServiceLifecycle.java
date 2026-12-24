package wiki.http.application;

import java.util.Objects;
import java.time.Instant;
import wiki.http.application.port.WindowsRuntimeLifecycle;

/** Coordinates the service lifecycle without encoding Windows ACL or mutex behavior in the HTTP module. */
public final class HttpServiceLifecycle {
    private final WindowsRuntimeLifecycle runtime;
    public HttpServiceLifecycle(WindowsRuntimeLifecycle runtime) { this.runtime = Objects.requireNonNull(runtime); }
    public void beforeBind() { runtime.acquireSingleInstance(); runtime.validateDataDirectory(); }
    public void afterBind(String instanceId, String baseUrl, Instant startedAt) {
        runtime.publishDiscovery(instanceId, baseUrl, 1, 1, startedAt);
    }
    public void stop() {
        try { runtime.clearDiscovery(); }
        finally { runtime.close(); }
    }
}
