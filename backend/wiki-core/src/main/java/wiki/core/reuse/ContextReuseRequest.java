package wiki.core.reuse;

import java.util.List;
import java.util.Objects;
import wiki.core.ids.AgentAppId;
import wiki.core.ids.SnapshotId;

/** Typed S3 input; adapters must authorize namespace selectors before invoking it. */
public record ContextReuseRequest(String query, SnapshotId snapshotId, AgentAppId agentAppId, List<String> namespaceSelectors,
                                  List<String> priorManifestIds, List<String> include, int maxItems, int maxUtf8Bytes) {
    public ContextReuseRequest {
        if (query == null || query.isBlank()) throw new IllegalArgumentException("query must not be blank");
        Objects.requireNonNull(snapshotId, "snapshotId");
        Objects.requireNonNull(agentAppId, "agentAppId");
        namespaceSelectors = List.copyOf(Objects.requireNonNull(namespaceSelectors, "namespaceSelectors"));
        priorManifestIds = List.copyOf(Objects.requireNonNull(priorManifestIds, "priorManifestIds"));
        include = List.copyOf(Objects.requireNonNull(include, "include"));
        if (maxItems < 1 || maxUtf8Bytes < 1) throw new IllegalArgumentException("budget must be positive");
    }

    /** Compatibility constructor for internal callers that do not yet request a representation subset. */
    public ContextReuseRequest(String query, SnapshotId snapshotId, AgentAppId agentAppId, List<String> namespaceSelectors,
                               List<String> priorManifestIds, int maxItems, int maxUtf8Bytes) {
        this(query, snapshotId, agentAppId, namespaceSelectors, priorManifestIds, List.of(), maxItems, maxUtf8Bytes);
    }
}
