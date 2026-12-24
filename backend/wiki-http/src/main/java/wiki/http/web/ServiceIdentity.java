package wiki.http.web;

import java.time.Instant;
import java.util.Objects;

/** One process identity shared by discovery and the public metadata endpoint. */
public record ServiceIdentity(String instanceId, Instant startedAt) {
    public ServiceIdentity {
        if (instanceId == null || !instanceId.matches("^[a-z][a-z0-9_]{2,127}$")) {
            throw new IllegalArgumentException("instanceId must be an OpaqueId");
        }
        Objects.requireNonNull(startedAt, "startedAt");
    }
}
