package wiki.storage.sqlite;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

/**
 * Service-owned canonical SQLite store. It deliberately exposes no filesystem path or JDBC handle
 * to clients. A caller may create a database only when the exact path is absent; all existing
 * files are validated in place and failures remain fail-closed.
 */
public final class SqliteWikiStore implements AutoCloseable {
    private final Path database;
    private final String jdbcUrl;
    private final Clock clock;
    private final ReentrantLock writerLock = new ReentrantLock(true);
    private volatile boolean ready;
    private volatile boolean closing;

    private SqliteWikiStore(Path database, Clock clock) {
        this.database = database;
        this.jdbcUrl = "jdbc:sqlite:" + database.toAbsolutePath();
        this.clock = clock;
    }

    public static SqliteWikiStore open(Path database) { return open(database, Clock.systemUTC()); }

    static SqliteWikiStore open(Path database, Clock clock) {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(clock, "clock");
        boolean existed = Files.exists(database);
        try {
            Path parent = database.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
        } catch (IOException e) {
            throw new StoreNotReadyException("database directory unavailable", e);
        }
        SqliteWikiStore store = new SqliteWikiStore(database, clock);
        try {
            store.migrateAndVerify(existed);
            store.ready = true;
            store.pageLinks().rebuild();
            return store;
        } catch (RuntimeException e) {
            store.ready = false;
            throw e;
        }
    }

    public boolean isReady() { return ready; }
    private void migrateAndVerify(boolean existed) {
        try {
            // Do this before Flyway touches an existing file: Flyway is not an integrity checker,
            // and it must never get a chance to reinterpret corrupt bytes as a new empty schema.
            if (existed) verifyExistingCanonicalDatabaseBeforeFlyway();
            // migrate() validates applied history before running pending migrations. A separate
            // validate() rejects the pending migration itself and would make V1 -> V2 impossible.
            Flyway flyway = Flyway.configure().dataSource(jdbcUrl, null, null).validateOnMigrate(true).load();
            flyway.migrate();
            crashAt("POST_MIGRATE");
            verifyIntegrity();
        } catch (SQLException | FlywayException e) {
            throw new StoreNotReadyException("canonical database failed validation; existing file was preserved", e);
        }
    }

    private void verifyExistingCanonicalDatabaseBeforeFlyway() throws SQLException {
        try {
            if (Files.size(database) == 0) throw new StoreNotReadyException("existing database is empty, not an explicit first-run database");
            byte[] sqliteHeader = "SQLite format 3\000".getBytes(StandardCharsets.US_ASCII);
            byte[] header = new byte[sqliteHeader.length];
            try (var input = Files.newInputStream(database)) {
                if (input.readNBytes(header, 0, header.length) != header.length) throw new StoreNotReadyException("existing database is not SQLite");
            }
            for (int index = 0; index < sqliteHeader.length; index++) {
                if (header[index] != sqliteHeader[index]) throw new StoreNotReadyException("existing database is not SQLite");
            }
        } catch (IOException e) {
            throw new StoreNotReadyException("existing database cannot be inspected", e);
        }
        try (Connection connection = readOnlyConnection(); Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery("PRAGMA quick_check")) {
            if (!result.next() || !"ok".equalsIgnoreCase(result.getString(1))) {
                throw new StoreNotReadyException("SQLite quick_check failed");
            }
        }
        try (Connection connection = readOnlyConnection(); PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name='flyway_schema_history'")) {
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new StoreNotReadyException("existing database has no canonical migration history");
            }
        }
    }

    private Connection readOnlyConnection() throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath().toUri() + "?mode=ro");
    }

    private Connection connection() throws SQLException {
        Connection connection = DriverManager.getConnection(jdbcUrl);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA foreign_keys=ON");
            statement.execute("PRAGMA busy_timeout=3000");
            statement.execute("PRAGMA synchronous=FULL");
            return connection;
        } catch (SQLException failure) {
            try { connection.close(); } catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    private void verifyIntegrity() throws SQLException {
        try (Connection connection = connection(); Statement statement = connection.createStatement()) {
            try (ResultSet result = statement.executeQuery("PRAGMA quick_check")) {
                if (!result.next() || !"ok".equalsIgnoreCase(result.getString(1))) throw new StoreNotReadyException("SQLite quick_check failed");
            }
            try (ResultSet result = statement.executeQuery("PRAGMA foreign_key_check")) {
                if (result.next()) throw new StoreNotReadyException("SQLite foreign_key_check failed");
            }
        }
    }

    Connection serviceConnection() {
        requireReady();
        try { return connection(); } catch (SQLException e) { throw new StoreNotReadyException("canonical database unavailable", e); }
    }

    WriterPermit acquireWriter() {
        requireWritable();
        try {
            writerLock.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new StoreNotReadyException("writer queue wait interrupted", interrupted);
        }
        if (closing || !ready) {
            writerLock.unlock();
            throw new StoreNotReadyException("SERVICE_NOT_READY");
        }
        return new WriterPermit(writerLock);
    }

    public ReadRepository reads() { requireReady(); return new ReadRepository(this, clock); }
    public RegistrationRepository registrations() { requireReady(); return new RegistrationRepository(this, clock); }
    public CanonicalRepository canonical() { requireReady(); return new CanonicalRepository(this, clock); }
    /** Service-only, fixed-scope human Page commands; HTTP must authenticate the local human session. */
    public HumanPageRepository humanPages() { requireReady(); return new HumanPageRepository(this, clock); }
    public SourceMirrorRepository sourceMirrors() { requireReady(); return new SourceMirrorRepository(this, clock); }
    /** Published-body derived links; rebuilding never rewrites canonical history. */
    public PageLinkRepository pageLinks() { requireReady(); return new PageLinkRepository(this); }
    public PageAttachmentRepository pageAttachments() { requireReady(); return new PageAttachmentRepository(this); }
    public HumanImportRepository humanImports() { requireReady(); return new HumanImportRepository(this, clock); }
    public OperationRepository operations() { requireReady(); return new OperationRepository(this, clock); }
    public HealthRepository health() { requireReady(); return new HealthRepository(this, clock); }
    public OutboxRepository outbox() { requireReady(); return new OutboxRepository(this, clock); }
    public SearchRepository search() { requireReady(); return new SearchRepository(this, clock); }
    public ReuseRepository reuse() { requireReady(); return new ReuseRepository(this, clock); }
    /** S4 proposal/review/grant store.  It intentionally owns the only writer transaction. */
    public ProposalRepository proposals() { requireReady(); return new ProposalRepository(this, clock); }
    public ArtifactRepository artifacts() { requireReady(); return new ArtifactRepository(this, database.toAbsolutePath().getParent().resolve("artifacts").resolve("sha256"), clock); }
    /** Administrative, service-only backup entry. It takes the writer queue only for snapshot capture. */
    public BackupManager backups(Path backupsRoot) { requireReady(); return new BackupManager(this, backupsRoot); }
    Path databasePath() { return database.toAbsolutePath(); }
    /** Service lifecycle only; never expose this path over HTTP. */
    public Path databasePathForService() { requireReady(); return database.toAbsolutePath(); }
    <T> T withExclusiveMaintenance(BackupManager.CheckedSupplier<T> action) {
        Objects.requireNonNull(action, "action");
        try (WriterPermit ignored = acquireWriter()) { return action.get(); }
    }
    void requireReady() { if (!ready) throw new StoreNotReadyException("SERVICE_NOT_READY"); }
    private void requireWritable() { if (closing || !ready) throw new StoreNotReadyException("SERVICE_NOT_READY"); }
    boolean isClosing() { return closing; }

    @Override public void close() {
        closing = true;
        writerLock.lock();
        try {
            ready = false;
        } finally {
            writerLock.unlock();
        }
    }

    static final class WriterPermit implements AutoCloseable {
        private final ReentrantLock lock;
        private boolean closed;

        private WriterPermit(ReentrantLock lock) { this.lock = lock; }

        @Override public void close() {
            if (!closed) {
                closed = true;
                lock.unlock();
            }
        }
    }

    static String now(Clock clock) { return Instant.now(clock).truncatedTo(ChronoUnit.MILLIS).toString(); }
    static long nextCommit(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) { statement.executeUpdate("UPDATE store_state SET state_value = CAST(state_value AS INTEGER) + 1 WHERE state_key = 'global_commit_seq'"); }
        try (PreparedStatement statement = connection.prepareStatement("SELECT state_value FROM store_state WHERE state_key = 'global_commit_seq'")) {
            try (ResultSet result = statement.executeQuery()) { if (!result.next()) throw new SQLException("missing global commit sequence"); return result.getLong(1); }
        }
    }
    static long currentCommit(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT state_value FROM store_state WHERE state_key = 'global_commit_seq'")) {
            try (ResultSet result = statement.executeQuery()) { if (!result.next()) throw new SQLException("missing global commit sequence"); return result.getLong(1); }
        }
    }
    /** Test-only subprocess fault injection between Flyway migration and ready/integrity publication. */
    private static void crashAt(String stage) {
        if (stage.equals(System.getProperty("shared-wiki.test.crash.sqlite-open.stage"))) Runtime.getRuntime().halt(77);
    }
}
