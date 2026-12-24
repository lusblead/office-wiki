package wiki.core.model;

import java.util.Objects;

/** Orthogonal status dimensions; deliberately not collapsed into one status field. */
public record KnowledgeStatuses(
        LifecycleStatus lifecycle,
        ReviewStatus review,
        SupportStatus support,
        SourceAvailability source) {
    public KnowledgeStatuses {
        Objects.requireNonNull(lifecycle, "lifecycle");
        Objects.requireNonNull(review, "review");
        Objects.requireNonNull(support, "support");
        Objects.requireNonNull(source, "source");
    }
}
