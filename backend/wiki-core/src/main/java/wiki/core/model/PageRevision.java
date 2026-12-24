package wiki.core.model;

import java.util.List;
import java.util.Objects;

public record PageRevision(String pageId, long revision, String title, String body, List<RevisionRef> references, KnowledgeStatuses statuses) {
    public PageRevision { if (pageId == null || pageId.isBlank() || revision < 1 || title == null || title.isBlank() || body == null) throw new IllegalArgumentException("invalid page revision"); references = List.copyOf(references); Objects.requireNonNull(statuses, "statuses"); }
}
