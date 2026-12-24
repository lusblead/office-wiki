package wiki.core.model;

import java.util.Objects;

/** An immutable, content-addressed reference to one exact revision. */
public record RevisionRef(RevisionKind kind, String id, long revision, String contentHash) {
    public RevisionRef {
        Objects.requireNonNull(kind, "kind");
        if (id == null || id.isBlank()) throw new IllegalArgumentException("id must not be blank");
        if (revision < 1) throw new IllegalArgumentException("revision must be positive");
        if (contentHash == null || !contentHash.startsWith("sha256:")) {
            throw new IllegalArgumentException("contentHash must use sha256:");
        }
    }
}
