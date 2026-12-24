package wiki.storage.sqlite;

/** Startup/integrity failure. Callers must not replace the existing database. */
public final class StoreNotReadyException extends RuntimeException {
    public StoreNotReadyException(String message, Throwable cause) { super(message, cause); }
    public StoreNotReadyException(String message) { super(message); }
}
