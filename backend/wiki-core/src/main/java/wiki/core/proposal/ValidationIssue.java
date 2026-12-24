package wiki.core.proposal;

import java.util.Objects;

/** Deterministic validation finding exposed to the proposal author and reviewer. */
public record ValidationIssue(Severity severity, String code, String message, String instancePath, String clientChangeId) {
    public ValidationIssue {
        Objects.requireNonNull(severity, "severity");
        if (code == null || !code.matches("^[A-Z][A-Z0-9_]*$")) throw new IllegalArgumentException("invalid validation code");
        if (message == null || message.isBlank()) throw new IllegalArgumentException("message must not be blank");
        if (instancePath != null && instancePath.isBlank()) throw new IllegalArgumentException("instancePath must not be blank when present");
        if (clientChangeId != null && clientChangeId.isBlank()) throw new IllegalArgumentException("clientChangeId must not be blank when present");
    }

    public enum Severity { ERROR, WARNING }
}
