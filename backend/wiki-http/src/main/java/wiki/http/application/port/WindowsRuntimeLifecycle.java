package wiki.http.application.port;

import java.time.Instant;

/** S2 lifecycle seam for the Windows runtime module. The adapter alone owns discovery ACLs and atomic publication. */
public interface WindowsRuntimeLifecycle {
    void acquireSingleInstance();
    void validateDataDirectory();
    void publishDiscovery(String instanceId, String baseUrl, int protocolMin, int protocolMax, Instant startedAt);
    void clearDiscovery();
    void close();
}
