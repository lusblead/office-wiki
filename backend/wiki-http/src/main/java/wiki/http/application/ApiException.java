package wiki.http.application;

import org.springframework.http.HttpStatus;

public final class ApiException extends RuntimeException {
    private final String code;
    private final HttpStatus status;
    private final boolean retryable;

    private ApiException(String code, HttpStatus status, boolean retryable, String message) {
        super(message);
        this.code = code; this.status = status; this.retryable = retryable;
    }
    public String code() { return code; }
    public HttpStatus status() { return status; }
    public boolean retryable() { return retryable; }
    public static ApiException authenticationRequired() { return problem("AUTHENTICATION_REQUIRED", HttpStatus.UNAUTHORIZED, false, "Bearer authentication is required"); }
    public static ApiException tokenExpired() { return problem("TOKEN_EXPIRED", HttpStatus.UNAUTHORIZED, false, "Access token expired"); }
    public static ApiException notFound() { return problem("NOT_FOUND", HttpStatus.NOT_FOUND, false, "The requested resource is unavailable"); }
    public static ApiException scopeDenied() { return problem("SCOPE_DENIED", HttpStatus.FORBIDDEN, false, "The principal lacks the required scope"); }
    public static ApiException namespaceDenied() { return problem("NAMESPACE_DENIED", HttpStatus.FORBIDDEN, false, "The requested namespace is not authorized"); }
    public static ApiException purposeDenied() { return problem("PURPOSE_DENIED", HttpStatus.FORBIDDEN, false, "The credential does not allow the requested purpose"); }
    public static ApiException originDenied() { return problem("EGRESS_DENIED", HttpStatus.FORBIDDEN, false, "Browser Origin requests are not accepted"); }
    public static ApiException policyChanged() { return problem("POLICY_CHANGED", HttpStatus.CONFLICT, false, "Credential or policy metadata changed"); }
    public static ApiException snapshotExpired() { return problem("SNAPSHOT_EXPIRED", HttpStatus.GONE, false, "The logical snapshot expired"); }
    public static ApiException revisionRevoked() { return problem("REVISION_REVOKED", HttpStatus.GONE, false, "The exact revision is no longer available"); }
    public static ApiException sourceUnavailable() { return problem("SOURCE_UNAVAILABLE", HttpStatus.CONFLICT, false, "A required source is no longer available"); }
    public static ApiException idempotencyReused() { return problem("IDEMPOTENCY_KEY_REUSED", HttpStatus.CONFLICT, false, "Idempotency-Key was already used for another request"); }
    public static ApiException serviceNotReady() { return problem("SERVICE_NOT_READY", HttpStatus.SERVICE_UNAVAILABLE, true, "The canonical store is not ready"); }
    public static ApiException indexBehind() { return problem("INDEX_BEHIND", HttpStatus.SERVICE_UNAVAILABLE, true, "The derived search index is unavailable or behind the snapshot"); }
    public static ApiException searchDeadlineExceeded() { return problem("SEARCH_DEADLINE_EXCEEDED", HttpStatus.SERVICE_UNAVAILABLE, true, "Search exceeded its processing deadline; no complete result is available"); }
    public static ApiException searchBusy() { return problem("SEARCH_BUSY", HttpStatus.SERVICE_UNAVAILABLE, true, "Search capacity is occupied; no new search was started"); }
    public static ApiException writeGrantNotActive() { return problem("WRITE_GRANT_NOT_ACTIVE", HttpStatus.CONFLICT, false, "The WriteGrant is not active"); }
    public static ApiException writeGrantMismatch() { return problem("WRITE_GRANT_MISMATCH", HttpStatus.CONFLICT, false, "The WriteGrant does not match this proposal"); }
    public static ApiException headConflict() { return problem("HEAD_CONFLICT", HttpStatus.CONFLICT, false, "The proposal expected Heads no longer match current state"); }
    public static ApiException revisionConflict() { return problem("REVISION_CONFLICT", HttpStatus.CONFLICT, false, "The approved revision plan no longer matches current state"); }
    public static ApiException reviewRequired() { return problem("REVIEW_REQUIRED", HttpStatus.CONFLICT, false, "An independent reviewer is required for this proposal"); }
    public static ApiException cursorInvalid() { return problem("CURSOR_INVALID", HttpStatus.CONFLICT, false, "Search results expired or changed. Start a new search."); }
    public static ApiException validation(String message) { return problem("VALIDATION_FAILED", HttpStatus.UNPROCESSABLE_ENTITY, false, message); }

    private static ApiException problem(String code, HttpStatus status, boolean retryable, String message) {
        return new ApiException(code, status, retryable, message);
    }
}
