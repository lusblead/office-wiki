package wiki.core.model;

import java.util.Objects;

public record OperationReceipt(String principal, String route, String idempotencyKey, String requestHash, Object firstResponse, CompletionStatus completionStatus) {
    public OperationReceipt { if (principal == null || principal.isBlank() || route == null || route.isBlank() || idempotencyKey == null || idempotencyKey.isBlank() || requestHash == null || !requestHash.startsWith("sha256:")) throw new IllegalArgumentException("invalid operation receipt"); Objects.requireNonNull(firstResponse, "firstResponse"); Objects.requireNonNull(completionStatus, "completionStatus"); }
    public enum CompletionStatus { COMPLETED, FAILED }
}
