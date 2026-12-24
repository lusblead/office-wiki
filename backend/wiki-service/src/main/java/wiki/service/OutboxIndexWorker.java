package wiki.service;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import wiki.storage.sqlite.SqliteWikiStore;

/** Pre-bind recovery plus a bounded service-owned derived-index worker. */
final class OutboxIndexWorker implements AutoCloseable {
    private static final int BATCH_SIZE = 32;
    private final SqliteWikiStore store;
    private final IndexProgressAwaiter indexProgress;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "shared-wiki-outbox-index");
        thread.setDaemon(true);
        return thread;
    });

    OutboxIndexWorker(SqliteWikiStore store) {
        this(store, new IndexProgressAwaiter(IndexProgressAwaiter.DEFAULT_STRONG_SEARCH_WAIT));
    }

    OutboxIndexWorker(SqliteWikiStore store, IndexProgressAwaiter indexProgress) {
        this.store = store;
        this.indexProgress = indexProgress;
    }

    /** Fail startup rather than publish a service that has not recovered interrupted derived work. */
    void recoverBeforeBind() {
        store.outbox().recoverInterruptedClaims();
        drainAllBeforeBind();
        indexProgress.signalProgress();
    }

    void start() {
        executor.scheduleWithFixedDelay(this::drainOnce, 1, 1, TimeUnit.SECONDS);
    }

    /** One scheduled drain; package-visible for service-level progress tests. */
    void drainOnce() {
        try {
            store.outbox().recoverInterruptedClaims();
            if (store.outbox().drainIndexing(BATCH_SIZE) > 0) indexProgress.signalProgress();
        }
        catch (RuntimeException ignored) {
            // The durable event remains pending with attempts/last_error; health exposes backlog.
        }
    }

    private void drainAllBeforeBind() {
        while (store.outbox().backlogCount() > 0) {
            int completed = store.outbox().drainIndexing(BATCH_SIZE);
            if (completed > 0) indexProgress.signalProgress();
            if (completed == 0 && store.outbox().backlogCount() > 0) {
                throw new IllegalStateException("derived-index recovery left retryable outbox work");
            }
        }
    }

    @Override public void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow();
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
