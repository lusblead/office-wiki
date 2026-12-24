package wiki.storage.sqlite;

/** The same scoped idempotency key was presented with a different request hash. */
public final class IdempotencyKeyReusedException extends IllegalStateException {
    public IdempotencyKeyReusedException() {
        super("IDEMPOTENCY_KEY_REUSED");
    }
}
