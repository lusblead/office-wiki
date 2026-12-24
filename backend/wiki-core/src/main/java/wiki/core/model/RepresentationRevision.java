package wiki.core.model;

import java.util.List;
import java.util.Objects;
import wiki.core.ids.ItemId;

public record RepresentationRevision(String representationId, long revision, ItemId itemId, String mediaType, String schemaVersion, String artifactHash, List<RevisionRef> derivedFrom, KnowledgeStatuses statuses) {
    public RepresentationRevision { if (representationId == null || representationId.isBlank() || revision < 1 || mediaType == null || mediaType.isBlank() || schemaVersion == null || schemaVersion.isBlank() || artifactHash == null || !artifactHash.startsWith("sha256:")) throw new IllegalArgumentException("invalid representation revision"); Objects.requireNonNull(itemId, "itemId"); derivedFrom = List.copyOf(derivedFrom); Objects.requireNonNull(statuses, "statuses"); }
}
