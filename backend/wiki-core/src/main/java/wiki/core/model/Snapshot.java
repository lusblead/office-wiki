package wiki.core.model;

import java.time.Instant;
import java.util.Objects;
import wiki.core.ids.SnapshotId;

/** Logical read snapshot, never a database transaction handle. */
public record Snapshot(
        SnapshotId snapshotId,
        long commitSeq,
        long indexRevision,
        long policyRevision,
        String rankingProfile,
        Consistency consistency,
        Instant expiresAt) {
    public Snapshot {
        Objects.requireNonNull(snapshotId, "snapshotId");
        if (commitSeq < 0 || indexRevision < 0 || policyRevision < 0) throw new IllegalArgumentException("revisions must be non-negative");
        if (rankingProfile == null || rankingProfile.isBlank()) throw new IllegalArgumentException("rankingProfile must not be blank");
        Objects.requireNonNull(consistency, "consistency");
        Objects.requireNonNull(expiresAt, "expiresAt");
    }

    public enum Consistency { EVENTUAL, STRONG }
}
