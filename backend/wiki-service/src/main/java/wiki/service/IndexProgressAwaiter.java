package wiki.service;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import wiki.storage.sqlite.SearchRepository;

/**
 * Service-owned notification point for derived-index progress.  It never owns a
 * SQLite connection or writer permit: callers re-check the durable watermark
 * before and after each notification.
 */
final class IndexProgressAwaiter {
    static final Duration DEFAULT_STRONG_SEARCH_WAIT = Duration.ofSeconds(3);
    static final Duration MAX_STRONG_SEARCH_WAIT = Duration.ofSeconds(10);

    private final Duration timeout;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition progress = lock.newCondition();

    IndexProgressAwaiter(Duration timeout) {
        this.timeout = validate(timeout);
    }

    static IndexProgressAwaiter configured(Duration timeout) {
        return new IndexProgressAwaiter(timeout);
    }

    boolean await(SearchRepository search, long targetCommitSeq) {
        Objects.requireNonNull(search, "search");
        if (current(search, targetCommitSeq)) return true;

        long remaining = timeout.toNanos();
        lock.lock();
        try {
            while (!current(search, targetCommitSeq)) {
                if (remaining <= 0) return false;
                try {
                    remaining = progress.awaitNanos(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Called only after a rebuild/drain has durably advanced its watermark. */
    void signalProgress() {
        lock.lock();
        try {
            progress.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private static boolean current(SearchRepository search, long targetCommitSeq) {
        SearchRepository.IndexState state = search.indexState();
        return state.available() && state.indexedThroughCommitSeq() >= targetCommitSeq;
    }

    private static Duration validate(Duration value) {
        if (value == null || value.isNegative() || value.isZero() || value.compareTo(MAX_STRONG_SEARCH_WAIT) > 0) {
            throw new IllegalArgumentException("strong search wait must be 1ms..10s");
        }
        return value;
    }
}
