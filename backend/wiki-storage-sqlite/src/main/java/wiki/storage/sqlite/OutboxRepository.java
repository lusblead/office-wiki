package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Durable, claim-bound work queue for rebuildable derived state.  A claim is intentionally
 * short lived: the transaction only changes the selected event rows.  Derived work runs after
 * that transaction commits, so a process death leaves recoverable PROCESSING rows rather than
 * silently acknowledging a canonical change.
 */
public final class OutboxRepository {
    private static final String INDEX_EVENT = "REINDEX_REVISION";
    private final SqliteWikiStore store;
    private final Clock clock;

    OutboxRepository(SqliteWikiStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /** Startup recovery makes a pre-crash claim eligible again without erasing its attempt count. */
    public int recoverInterruptedClaims() {
        return update("UPDATE outbox_events SET state='PENDING' WHERE state='PROCESSING'");
    }

    /** Atomically claims at most {@code limit} oldest indexing events, and never claims another type. */
    public List<Event> claimNextForIndexing(int limit) {
        if (limit < 1 || limit > 256) throw new IllegalArgumentException("limit must be 1..256");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                List<Event> claimed = new ArrayList<>();
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT event_id,event_type,aggregate_kind,aggregate_id,aggregate_revision,attempts "
                                + "FROM outbox_events WHERE state='PENDING' AND event_type=? "
                                + "AND (next_attempt_at IS NULL OR next_attempt_at<=?) "
                                + "ORDER BY created_at,event_id LIMIT ?")) {
                    select.setString(1, INDEX_EVENT);
                    select.setString(2, SqliteWikiStore.now(clock));
                    select.setInt(3, limit);
                    try (ResultSet rows = select.executeQuery()) {
                        while (rows.next()) {
                            claimed.add(new Event(rows.getString(1), rows.getString(2), rows.getString(3),
                                    rows.getString(4), rows.getLong(5), rows.getInt(6)));
                        }
                    }
                }
                try (PreparedStatement claim = connection.prepareStatement(
                        "UPDATE outbox_events SET state='PROCESSING',last_error=NULL WHERE event_id=? AND state='PENDING'")) {
                    for (Event event : claimed) {
                        claim.setString(1, event.eventId());
                        if (claim.executeUpdate() != 1) throw new SQLException("outbox event was concurrently claimed");
                    }
                }
                connection.commit();
                return List.copyOf(claimed);
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("outbox claim failed", failure);
        }
    }

    /** Only the caller's still-processing claim may be acknowledged. */
    public void complete(String eventId) {
        transition(eventId, "UPDATE outbox_events SET state='COMPLETED',completed_at=?,last_error=NULL,next_attempt_at=NULL WHERE event_id=? AND state='PROCESSING'",
                SqliteWikiStore.now(clock));
    }

    /** A failed derived operation remains visible and retryable; attempts are never reset. */
    public void retry(String eventId, String reason) {
        if (reason == null || reason.isBlank()) reason = "derived-index failure";
        transition(eventId, "UPDATE outbox_events SET state='PENDING',attempts=attempts+1,last_error=?,next_attempt_at=? WHERE event_id=? AND state='PROCESSING'",
                reason, SqliteWikiStore.now(clock));
    }

    public int backlogCount() {
        try (Connection connection = store.serviceConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM outbox_events WHERE state IN ('PENDING','PROCESSING')");
             ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) throw new SQLException("outbox count unavailable");
            return rows.getInt(1);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("outbox unavailable", failure);
        }
    }

    /**
     * A bounded in-process drain. Rebuild is intentionally outside the claim/ack transactions;
     * it may safely index more canonical data, but only the exact claimed event is completed.
     */
    public int drainIndexing(int limit) {
        List<Event> claimed = claimNextForIndexing(limit);
        if (claimed.isEmpty()) return 0;
        try {
            // One incremental canonical append covers the frozen batch. Completion remains per-event so an
            // unrelated event can never be acknowledged by this worker.
            store.search().appendCommittedFts();
            crashAt("REBUILT");
            for (Event event : claimed) complete(event.eventId());
            return claimed.size();
        } catch (RuntimeException failure) {
            for (Event event : claimed) {
                try { retry(event.eventId(), failure.getClass().getSimpleName()); }
                catch (RuntimeException retryFailure) { failure.addSuppressed(retryFailure); }
            }
            throw failure;
        }
    }

    private int update(String sql) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            return statement.executeUpdate();
        } catch (SQLException failure) {
            throw new StoreNotReadyException("outbox recovery failed", failure);
        }
    }

    private void transition(String eventId, String sql, Object... values) {
        Objects.requireNonNull(eventId, "eventId");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            int parameter = 1;
            for (Object value : values) statement.setObject(parameter++, value);
            statement.setString(parameter, eventId);
            if (statement.executeUpdate() != 1) throw new StoreNotReadyException("outbox claim is no longer active");
        } catch (SQLException failure) {
            throw new StoreNotReadyException("outbox transition failed", failure);
        }
    }

    /** Test-only hard-crash seam for the rebuild-before-ack recovery boundary. */
    private static void crashAt(String stage) {
        if (stage.equals(System.getProperty("shared-wiki.test.crash.outbox.stage"))) Runtime.getRuntime().halt(74);
    }

    public record Event(String eventId, String eventType, String aggregateKind, String aggregateId,
                        long aggregateRevision, int attempts) { }
}
