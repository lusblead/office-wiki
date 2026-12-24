package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import wiki.core.model.OperationReceipt.CompletionStatus;

/**
 * Fail-closed S2 idempotency receipts. A repeated PENDING claim never grants execution again;
 * startup recovery must resolve it explicitly before the caller may retry the side effect.
 */
public final class OperationRepository {
    private final SqliteWikiStore store;
    private final Clock clock;

    OperationRepository(SqliteWikiStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public ClaimResult claim(OperationKey key, String requestHash) {
        return claimWithPendingResponse(key, requestHash, "null");
    }

    /**
     * Atomically owns a side-effecting operation and persists its typed recovery plan.
     * The plan is intentionally stored in the receipt row so a process death after an
     * external publication can be reconciled without guessing a new operation identity.
     */
    public ClaimResult claimWithPendingResponse(OperationKey key, String requestHash, String pendingResponseJson) {
        if (pendingResponseJson == null || pendingResponseJson.isBlank()) {
            throw new IllegalArgumentException("pendingResponseJson must not be blank");
        }
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                ClaimResult result = claim(connection, key, requestHash, pendingResponseJson);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("operation claim failed", failure);
        }
    }

    public Optional<OperationRecord> find(OperationKey key) {
        try (Connection connection = store.serviceConnection()) {
            return find(connection, key);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("operation receipt read failed", failure);
        }
    }

    /** Claim and record a completed, DB-side-effect-free command in one transaction. */
    public AtomicResult<Void> recordCompletedAtomically(OperationKey key, String requestHash,
                                                        CompletionDraft completion) {
        Objects.requireNonNull(completion, "completion");
        requireCompleted(completion);
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                ClaimResult claim = claim(connection, key, requestHash);
                if (!claim.executionGranted()) {
                    connection.commit();
                    return new AtomicResult<>(claim.disposition(), null, claim.operation());
                }
                OperationRecord completed = complete(connection, key, requestHash, completion.responseJson(),
                        completion.status(), completion.audit());
                connection.commit();
                return new AtomicResult<>(ClaimDisposition.CLAIMED, null, completed, true);
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("atomic operation completion failed", failure);
        }
    }

    /** Lists all unresolved receipts; callers must coordinate typed sagas and never re-execute blindly. */
    public java.util.List<OperationRecord> listPending() {
        String sql = "SELECT vault_id,principal,route,idempotency_key,request_hash,response_json,completion_status,created_at "
                + "FROM operations WHERE completion_status='PENDING' ORDER BY created_at,vault_id,principal,route,idempotency_key";
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = statement.executeQuery()) {
            java.util.List<OperationRecord> records = new java.util.ArrayList<>();
            while (result.next()) {
                OperationKey key = new OperationKey(result.getString(1), result.getString(2), result.getString(3), result.getString(4));
                records.add(new OperationRecord(key, result.getString(5), result.getString(6), result.getString(7), Instant.parse(result.getString(8))));
            }
            return java.util.List.copyOf(records);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("pending operation list failed", failure);
        }
    }

    /** Completes a claimed operation and appends its audit event in the same transaction. */
    public OperationRecord complete(OperationKey key, String requestHash, String responseJson,
                                    CompletionStatus completionStatus, AuditDraft audit) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                OperationRecord completed = complete(connection, key, requestHash, responseJson, completionStatus, audit);
                connection.commit();
                return completed;
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("operation completion failed", failure);
        }
    }

    ClaimResult claim(Connection connection, OperationKey key, String requestHash) throws SQLException {
        return claim(connection, key, requestHash, "null");
    }

    ClaimResult claim(Connection connection, OperationKey key, String requestHash, String pendingResponseJson) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(key, "key");
        requireHash(requestHash);
        if (pendingResponseJson == null || pendingResponseJson.isBlank()) {
            throw new IllegalArgumentException("pendingResponseJson must not be blank");
        }
        int inserted;
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT OR IGNORE INTO operations(vault_id,principal,route,idempotency_key,request_hash,response_json,completion_status,created_at) VALUES(?,?,?,?,?,?,'PENDING',?)")) {
            bindKey(statement, key);
            statement.setString(5, requestHash);
            statement.setString(6, pendingResponseJson);
            statement.setString(7, SqliteWikiStore.now(clock));
            inserted = statement.executeUpdate();
        }
        OperationRecord record = find(connection, key).orElseThrow(() -> new SQLException("operation claim disappeared"));
        requireSameHash(record, requestHash);
        return new ClaimResult(inserted == 1 ? ClaimDisposition.CLAIMED : disposition(record), record);
    }

    OperationRecord complete(Connection connection, OperationKey key, String requestHash, String responseJson,
                             CompletionStatus completionStatus, AuditDraft audit) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        requireHash(requestHash);
        if (responseJson == null || responseJson.isBlank()) throw new IllegalArgumentException("responseJson must not be blank");
        Objects.requireNonNull(completionStatus, "completionStatus");
        Objects.requireNonNull(audit, "audit");
        OperationRecord current = find(connection, key).orElseThrow(() -> new IllegalArgumentException("operation was not claimed"));
        requireSameHash(current, requestHash);
        if (!"PENDING".equals(current.completionStatus())) {
            if (current.completionStatus().equals(completionStatus.name()) && current.responseJson().equals(responseJson)) return current;
            throw new IllegalStateException("operation already completed with a different result");
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE operations SET response_json=?,completion_status=? WHERE vault_id=? AND principal=? AND route=? AND idempotency_key=? AND request_hash=? AND completion_status='PENDING'")) {
            statement.setString(1, responseJson);
            statement.setString(2, completionStatus.name());
            bindKey(statement, 3, key);
            statement.setString(7, requestHash);
            if (statement.executeUpdate() != 1) throw new SQLException("operation completion lost ownership");
        }
        appendAudit(connection, key.principal(), audit);
        return find(connection, key).orElseThrow(() -> new SQLException("completed operation disappeared"));
    }

    void appendAudit(Connection connection, String principal, AuditDraft audit) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO audit_events(audit_id,principal,request_id,operation_id,purpose,object_refs_json,outcome,occurred_at) VALUES(?,?,?,?,?,?,?,?)")) {
            statement.setString(1, audit.auditId());
            statement.setString(2, principal);
            statement.setString(3, audit.requestId());
            statement.setString(4, audit.operationId());
            statement.setString(5, audit.purpose());
            statement.setString(6, audit.objectRefsJson());
            statement.setString(7, audit.outcome());
            statement.setString(8, SqliteWikiStore.now(clock));
            statement.executeUpdate();
        }
    }

    static CompletionDraft requireCompleted(CompletionDraft completion) {
        Objects.requireNonNull(completion, "completion");
        if (completion.status() != CompletionStatus.COMPLETED) {
            throw new IllegalArgumentException("successful business completion must use COMPLETED");
        }
        return completion;
    }

    public Optional<AuditRecord> findAudit(String auditId) {
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT audit_id,principal,request_id,operation_id,purpose,object_refs_json,outcome,occurred_at FROM audit_events WHERE audit_id=?")) {
            statement.setString(1, auditId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.of(new AuditRecord(result.getString(1), result.getString(2), result.getString(3),
                        result.getString(4), result.getString(5), result.getString(6), result.getString(7),
                        Instant.parse(result.getString(8))));
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("audit read failed", failure);
        }
    }

    static Optional<OperationRecord> find(Connection connection, OperationKey key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT request_hash,response_json,completion_status,created_at FROM operations WHERE vault_id=? AND principal=? AND route=? AND idempotency_key=?")) {
            bindKey(statement, key);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.of(new OperationRecord(key, result.getString(1), result.getString(2),
                        result.getString(3), Instant.parse(result.getString(4))));
            }
        }
    }

    private static void bindKey(PreparedStatement statement, OperationKey key) throws SQLException {
        bindKey(statement, 1, key);
    }

    private static void bindKey(PreparedStatement statement, int offset, OperationKey key) throws SQLException {
        statement.setString(offset, key.vaultId());
        statement.setString(offset + 1, key.principal());
        statement.setString(offset + 2, key.route());
        statement.setString(offset + 3, key.idempotencyKey());
    }

    private static void requireHash(String requestHash) {
        if (requestHash == null || !requestHash.startsWith("sha256:") || requestHash.length() <= "sha256:".length()) {
            throw new IllegalArgumentException("requestHash must use sha256:");
        }
    }

    private static void requireSameHash(OperationRecord record, String requestHash) {
        if (!record.requestHash().equals(requestHash)) throw new IdempotencyKeyReusedException();
    }

    private static ClaimDisposition disposition(OperationRecord record) {
        return switch (record.completionStatus()) {
            case "PENDING" -> ClaimDisposition.PENDING;
            case "COMPLETED" -> ClaimDisposition.COMPLETED;
            case "FAILED" -> ClaimDisposition.FAILED;
            default -> throw new StoreNotReadyException("unknown operation completion status");
        };
    }

    static void rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    public enum ClaimDisposition { CLAIMED, PENDING, COMPLETED, FAILED }

    public record OperationKey(String vaultId, String principal, String route, String idempotencyKey) {
        public OperationKey {
            vaultId = required(vaultId, "vaultId");
            principal = required(principal, "principal");
            route = required(route, "route");
            idempotencyKey = required(idempotencyKey, "idempotencyKey");
        }
    }

    public record ClaimResult(ClaimDisposition disposition, OperationRecord operation) {
        public ClaimResult {
            Objects.requireNonNull(disposition, "disposition");
            Objects.requireNonNull(operation, "operation");
        }
        public boolean executionGranted() { return disposition == ClaimDisposition.CLAIMED; }
    }

    public record OperationRecord(OperationKey key, String requestHash, String responseJson,
                                  String completionStatus, Instant createdAt) { }

    public record AtomicResult<T>(ClaimDisposition disposition, T value, OperationRecord operation, boolean executed) {
        public AtomicResult {
            Objects.requireNonNull(disposition, "disposition");
            Objects.requireNonNull(operation, "operation");
            if (executed != (disposition == ClaimDisposition.CLAIMED)) throw new IllegalArgumentException("executed must match CLAIMED");
            if (!executed && value != null) throw new IllegalArgumentException("replay or pending result cannot contain a business value");
        }
        public AtomicResult(ClaimDisposition disposition, T value, OperationRecord operation) {
            this(disposition, value, operation, disposition == ClaimDisposition.CLAIMED);
        }
        public boolean replayed() { return disposition == ClaimDisposition.COMPLETED || disposition == ClaimDisposition.FAILED; }
    }

    public record CompletionDraft(String responseJson, CompletionStatus status, AuditDraft audit) {
        public CompletionDraft {
            if (responseJson == null || responseJson.isBlank()) throw new IllegalArgumentException("responseJson must not be blank");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(audit, "audit");
        }
    }

    @FunctionalInterface
    public interface CompletionFactory<T> extends Function<T, CompletionDraft> { }

    public record AuditDraft(String auditId, String requestId, String operationId, String purpose,
                             String objectRefsJson, String outcome) {
        public AuditDraft {
            auditId = required(auditId, "auditId");
            requestId = required(requestId, "requestId");
            purpose = required(purpose, "purpose");
            objectRefsJson = required(objectRefsJson, "objectRefsJson");
            outcome = required(outcome, "outcome");
        }
    }

    public record AuditRecord(String auditId, String principal, String requestId, String operationId,
                              String purpose, String objectRefsJson, String outcome, Instant occurredAt) { }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
        return value;
    }
}
