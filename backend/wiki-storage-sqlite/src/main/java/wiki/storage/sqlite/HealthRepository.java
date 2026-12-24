package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

/** S3 health projection exposes derived-index lag rather than silently concealing it. */
public final class HealthRepository {
    private final SqliteWikiStore store;
    private final Clock clock;

    HealthRepository(SqliteWikiStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public HealthProjection inspect() {
        try (Connection connection = store.serviceConnection()) {
            String index = indexStatus(connection);
            long outboxBacklog = outboxBacklog(connection);
            List<String> degraded = "READY".equals(index) && outboxBacklog == 0 ? List.of()
                    : java.util.stream.Stream.of("READY".equals(index) ? null : index,
                            outboxBacklog == 0 ? null : "OUTBOX_BACKLOG")
                    .filter(java.util.Objects::nonNull).toList();
            return new HealthProjection("READY", "OK", schemaVersion(connection), "CURRENT", degraded,
                    index, artifactStatus(connection), pendingOperations(connection),
                    outboxBacklog, SqliteWikiStore.currentCommit(connection), Instant.now(clock));
        } catch (SQLException failure) {
            throw new StoreNotReadyException("health projection unavailable", failure);
        }
    }

    public long currentCommit() {
        try (Connection connection = store.serviceConnection()) {
            return SqliteWikiStore.currentCommit(connection);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("current commit unavailable", failure);
        }
    }

    public String schemaVersion() {
        try (Connection connection = store.serviceConnection()) {
            return schemaVersion(connection);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("schema version unavailable", failure);
        }
    }

    private static String schemaVersion(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT version FROM flyway_schema_history WHERE success=1 AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1");
             ResultSet result = statement.executeQuery()) {
            if (!result.next()) throw new SQLException("missing successful schema migration");
            return result.getString(1);
        }
    }

    private static long pendingOperations(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM operations WHERE completion_status='PENDING'");
             ResultSet result = statement.executeQuery()) {
            if (!result.next()) throw new SQLException("pending operation count unavailable");
            return result.getLong(1);
        }
    }

    private static long outboxBacklog(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM outbox_events WHERE state IN ('PENDING','PROCESSING')");
             ResultSet result = statement.executeQuery()) {
            if (!result.next()) throw new SQLException("outbox backlog unavailable");
            return result.getLong(1);
        }
    }

    private static String indexStatus(Connection connection) {
        try (PreparedStatement state = connection.prepareStatement("SELECT state_value FROM search_index_state WHERE state_key='indexed_through_commit_seq'" );
             ResultSet rows = state.executeQuery()) {
            if (!rows.next()) return "LEXICAL_DEGRADED";
            long indexed = Long.parseLong(rows.getString(1));
            return indexed == SqliteWikiStore.currentCommit(connection) ? "READY" : "INDEX_BEHIND";
        } catch (SQLException | NumberFormatException missing) { return "LEXICAL_DEGRADED"; }
    }
    private static String artifactStatus(Connection connection) {
        try (PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM artifact_records LIMIT 1")) {
            try (ResultSet ignored = statement.executeQuery()) { return "READY"; }
        }
        catch (SQLException missing) { return "UNAVAILABLE"; }
    }

    public record HealthProjection(String status, String canonicalDb, String schemaVersion,
                                   String migrationState, List<String> degradedReasons,
                                   String index, String artifacts, long pendingOperations,
                                   long outboxBacklog, long currentCommit, Instant checkedAt) {
        public HealthProjection { degradedReasons = List.copyOf(degradedReasons); }
    }
}
