package wiki.core.model;

import java.time.Instant;
import java.util.Objects;
import wiki.core.ids.SourceId;

public record SourceArtifact(SourceId sourceId, long revision, String contentHash, String uri, Instant fetchedAt, SourceAvailability availability) {
    public SourceArtifact { Objects.requireNonNull(sourceId, "sourceId"); if (revision < 1 || contentHash == null || !contentHash.startsWith("sha256:") || uri == null || uri.isBlank()) throw new IllegalArgumentException("invalid source artifact identity"); Objects.requireNonNull(fetchedAt, "fetchedAt"); Objects.requireNonNull(availability, "availability"); }
}
