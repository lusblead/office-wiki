package wiki.core.model;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import wiki.core.ids.AuditId;

public record AuditEvent(AuditId auditId, String principal, String action, List<RevisionRef> before, List<RevisionRef> after, String outcome, Instant occurredAt) {
    public AuditEvent { Objects.requireNonNull(auditId, "auditId"); if (principal == null || principal.isBlank() || action == null || action.isBlank() || outcome == null || outcome.isBlank()) throw new IllegalArgumentException("invalid audit event"); before = List.copyOf(before); after = List.copyOf(after); Objects.requireNonNull(occurredAt, "occurredAt"); }
}
