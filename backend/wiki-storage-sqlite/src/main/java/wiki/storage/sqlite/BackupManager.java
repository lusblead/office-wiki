package wiki.storage.sqlite;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.function.Supplier;
import org.sqlite.SQLiteConnection;

/** Creates a verified, content-addressed backup without copying an active SQLite/WAL file. */
public final class BackupManager {
    public static final String FORMAT_VERSION = "shared-wiki-backup/1";
    private final Path dataRoot;
    private final Path database;
    private final ArtifactStore artifacts;
    private final Path backupsRoot;
    private final MaintenanceCoordinator coordinator;
    private final String protocolVersion;
    private final SqliteWikiStore store;
    private final Runnable beforeArtifactCopy;

    public BackupManager(Path dataRoot, Path backupsRoot, MaintenanceCoordinator coordinator) {
        this(dataRoot, backupsRoot, coordinator, "shared-wiki-api/1");
    }

    public BackupManager(Path dataRoot, Path backupsRoot, MaintenanceCoordinator coordinator, String protocolVersion) {
        this(dataRoot, backupsRoot, coordinator, protocolVersion, () -> { });
    }

    BackupManager(Path dataRoot, Path backupsRoot, MaintenanceCoordinator coordinator, String protocolVersion,
                  Runnable beforeArtifactCopy) {
        this.dataRoot = Objects.requireNonNull(dataRoot, "dataRoot");
        this.database = dataRoot.resolve("wiki.db");
        this.artifacts = new ArtifactStore(dataRoot);
        this.backupsRoot = Objects.requireNonNull(backupsRoot, "backupsRoot");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.protocolVersion = require(protocolVersion, "protocolVersion");
        this.store = null;
        this.beforeArtifactCopy = Objects.requireNonNull(beforeArtifactCopy, "beforeArtifactCopy");
    }

    BackupManager(SqliteWikiStore store, Path backupsRoot) {
        this.dataRoot = store.databasePath().getParent();
        this.database = store.databasePath();
        this.artifacts = new ArtifactStore(dataRoot);
        this.backupsRoot = Objects.requireNonNull(backupsRoot, "backupsRoot");
        this.coordinator = new MaintenanceCoordinator() {
            @Override public <T> T exclusively(CheckedSupplier<T> action) {
                return store.withExclusiveMaintenance(action);
            }
        };
        this.protocolVersion = "shared-wiki-api/1";
        this.store = Objects.requireNonNull(store, "store");
        this.beforeArtifactCopy = () -> { };
    }

    /** Production entry: snapshot source and all historical Page-attachment references; defer artifact I/O. */
    public BackupDescriptor create(String backupId) {
        if (store == null) throw new IllegalStateException("a reference catalog is required for standalone BackupManager");
        return create(backupId, () -> store.artifacts().referencedSourceArtifacts().stream()
                .map(record -> new ArtifactStore.ArtifactRef(record.contentHash(), record.byteLength())).toList());
    }

    /**
     * Recovers a planned service backup without inventing a second destination. A
     * published directory is accepted only after its manifest and every captured
     * file verify; an incomplete or foreign directory remains fail-closed.
     */
    public BackupDescriptor ensurePublished(String backupId) {
        requireId(backupId);
        Path published = publishedPath(backupId);
        if (!Files.exists(published)) return create(backupId);
        try {
            if (!Files.isDirectory(published)) throw new IOException("published backup path is not a directory");
            BackupDescriptor descriptor = readManifest(published);
            if (!backupId.equals(descriptor.backupId())) throw new IOException("published backup id does not match recovery plan");
            validateStaging(published, descriptor);
            return descriptor;
        } catch (Exception failure) {
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new StoreNotReadyException("published backup cannot be proven recoverable", failure);
        }
    }

    /** The catalog is evaluated while writers are paused, so DB and artifact closure share one cut. */
    public BackupDescriptor create(String backupId, Supplier<? extends Collection<ArtifactStore.ArtifactRef>> catalog) {
        requireId(backupId);
        Objects.requireNonNull(catalog, "catalog");
        Path staging = backupsRoot.resolve(".staging-" + backupId + "-" + UUID.randomUUID());
        try {
            if (Files.exists(publishedPath(backupId))) throw new IllegalArgumentException("backupId already exists");
            Files.createDirectories(staging);
            CapturedBackup captured = coordinator.exclusively(() -> capture(staging, backupId, catalog.get()));
            return publishCaptured(staging, captured);
        } catch (Exception failure) {
            deleteRecursively(staging);
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new StoreNotReadyException("backup failed before publication", failure);
        }
    }

    private CapturedBackup capture(Path staging, String backupId, Collection<ArtifactStore.ArtifactRef> referenced) {
        try {
            Path dbCopy = staging.resolve("wiki.db");
            onlineBackup(dbCopy);
            List<ArtifactStore.ArtifactRef> ordered = canonicalReferences(referenced);
            return new CapturedBackup(backupId, dbCopy, ordered);
        } catch (Exception failure) {
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new StoreNotReadyException("backup snapshot capture failed", failure);
        }
    }

    private BackupDescriptor publishCaptured(Path staging, CapturedBackup captured) {
        Path published = publishedPath(captured.backupId());
        try {
            Files.createDirectories(staging.resolve("artifacts"));
            for (ArtifactStore.ArtifactRef ref : captured.referenced()) {
                beforeArtifactCopy.run();
                artifacts.verify(ref);
                Path relative = artifactRelative(ref);
                Path copy = staging.resolve(relative);
                Files.createDirectories(copy.getParent());
                Files.copy(artifacts.pathFor(ref.hash()), copy, StandardCopyOption.COPY_ATTRIBUTES);
                force(copy);
                ArtifactStore.verify(copy, ref.hash(), ref.sizeBytes());
                crashAt("ARTIFACT_COPIED");
            }
            BackupDescriptor descriptor = new BackupDescriptor(captured.backupId(), Instant.now(), schemaVersion(captured.databaseCopy()), protocolVersion,
                    ArtifactStore.sha256(captured.databaseCopy()), Files.size(captured.databaseCopy()), captured.referenced());
            writeManifest(staging, descriptor);
            validateStaging(staging, descriptor);
            crashAt("VERIFIED_STAGING");
            Files.createDirectories(backupsRoot);
            ArtifactStore.moveAtomically(staging, published);
            crashAt("PUBLISHED");
            return descriptor;
        } catch (Exception failure) {
            deleteRecursively(staging);
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new StoreNotReadyException("backup failed before publication", failure);
        }
    }

    private void onlineBackup(Path destination) throws Exception {
        if (!Files.isRegularFile(database)) throw new IOException("canonical database is absent");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath())) {
            int rc = ((SQLiteConnection) connection).getDatabase().backup("main", destination.toAbsolutePath().toString(), null);
            if (rc != 0) throw new IOException("sqlite online backup returned " + rc);
        }
    }

    static void validateStaging(Path root, BackupDescriptor descriptor) throws Exception {
        verifyManifestHash(root);
        Path db = root.resolve("wiki.db");
        ArtifactStore.verify(db, descriptor.databaseHash(), descriptor.databaseSizeBytes());
        verifyDatabase(db);
        for (ArtifactStore.ArtifactRef ref : descriptor.artifacts()) {
            ArtifactStore.verify(root.resolve(artifactRelative(ref)), ref.hash(), ref.sizeBytes());
        }
        BackupDescriptor parsed = readManifest(root);
        if (!parsed.equals(descriptor)) throw new IOException("backup manifest does not describe staged files");
    }

    static void verifyDatabase(Path db) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath()); Statement statement = connection.createStatement()) {
            if (!"ok".equalsIgnoreCase(scalar(statement, "PRAGMA integrity_check"))) throw new IOException("backup integrity_check failed");
            try (ResultSet foreignKeys = statement.executeQuery("PRAGMA foreign_key_check")) {
                if (foreignKeys.next()) throw new IOException("backup foreign_key_check failed");
            }
        }
    }

    static BackupDescriptor readManifest(Path root) throws IOException {
        verifyManifestHash(root);
        Properties properties = new Properties();
        try (var input = Files.newInputStream(root.resolve("manifest.properties"))) { properties.load(input); }
        if (!FORMAT_VERSION.equals(properties.getProperty("format"))) throw new IOException("unsupported backup manifest format");
        String id = properties.getProperty("backup.id");
        Instant created = Instant.parse(properties.getProperty("created.at"));
        String schema = properties.getProperty("schema.version");
        String protocol = properties.getProperty("protocol.version");
        String dbHash = properties.getProperty("database.hash");
        long dbSize = Long.parseLong(properties.getProperty("database.size"));
        int count = Integer.parseInt(properties.getProperty("artifacts.count"));
        List<ArtifactStore.ArtifactRef> artifacts = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            String prefix = "artifact." + index + ".";
            artifacts.add(new ArtifactStore.ArtifactRef(properties.getProperty(prefix + "hash"), Long.parseLong(properties.getProperty(prefix + "size"))));
        }
        return new BackupDescriptor(id, created, schema, protocol, dbHash, dbSize, canonicalReferences(artifacts));
    }

    private static void writeManifest(Path root, BackupDescriptor descriptor) throws IOException {
        Properties properties = new Properties();
        properties.setProperty("format", FORMAT_VERSION);
        properties.setProperty("backup.id", descriptor.backupId());
        properties.setProperty("created.at", descriptor.createdAt().toString());
        properties.setProperty("schema.version", descriptor.schemaVersion());
        properties.setProperty("protocol.version", descriptor.protocolVersion());
        properties.setProperty("database.hash", descriptor.databaseHash());
        properties.setProperty("database.size", Long.toString(descriptor.databaseSizeBytes()));
        properties.setProperty("artifacts.count", Integer.toString(descriptor.artifacts().size()));
        for (int index = 0; index < descriptor.artifacts().size(); index++) {
            ArtifactStore.ArtifactRef ref = descriptor.artifacts().get(index);
            String prefix = "artifact." + index + ".";
            properties.setProperty(prefix + "hash", ref.hash());
            properties.setProperty(prefix + "size", Long.toString(ref.sizeBytes()));
            properties.setProperty(prefix + "path", artifactRelative(ref).toString().replace('\\', '/'));
        }
        Path manifest = root.resolve("manifest.properties");
        try (var output = Files.newOutputStream(manifest)) { properties.store(output, "shared wiki verified backup"); }
        try (FileChannel channel = FileChannel.open(manifest, StandardOpenOption.WRITE)) { channel.force(true); }
        Path digest = root.resolve("manifest.sha256");
        Files.writeString(digest, ArtifactStore.sha256(manifest) + System.lineSeparator());
        force(digest);
    }

    private static void force(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) { channel.force(true); }
    }

    private static void verifyManifestHash(Path root) throws IOException {
        Path manifest = root.resolve("manifest.properties");
        Path digest = root.resolve("manifest.sha256");
        if (!Files.isRegularFile(manifest) || !Files.isRegularFile(digest)) throw new IOException("backup manifest or its hash is absent");
        String expected = Files.readString(digest).trim();
        if (!ArtifactStore.sha256(manifest).equals(expected)) throw new IOException("backup manifest hash mismatch");
    }

    private static String schemaVersion(Path db) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath()); Statement statement = connection.createStatement()) {
            try (ResultSet tables = statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='flyway_schema_history'")) {
                if (!tables.next()) return "unversioned-test-db";
            }
            // Flyway version is TEXT: MAX(version) incorrectly reports 9 after V10/V11.
            // This store uses ordered forward-only migrations, so the last successful
            // versioned migration is the schema version captured by this backup.
            return scalar(statement, "SELECT COALESCE((SELECT version FROM flyway_schema_history "
                    + "WHERE success=1 AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1), '0')");
        }
    }

    private static String scalar(Statement statement, String sql) throws Exception {
        try (ResultSet result = statement.executeQuery(sql)) {
            if (!result.next()) throw new IOException("empty SQLite scalar result");
            return result.getString(1);
        }
    }

    static List<ArtifactStore.ArtifactRef> canonicalReferences(Collection<ArtifactStore.ArtifactRef> refs) {
        if (refs == null) throw new IllegalArgumentException("referenced artifacts are required");
        return refs.stream().sorted(Comparator.comparing(ArtifactStore.ArtifactRef::hash)).distinct().toList();
    }

    static Path artifactRelative(ArtifactStore.ArtifactRef ref) {
        String hex = ArtifactStore.requireHash(ref.hash());
        return Path.of("artifacts", "sha256", hex.substring(0, 2), hex);
    }

    static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (var walk = Files.walk(root)) { walk.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException ignored) { } }); }
        catch (IOException ignored) { }
    }

    private static void requireId(String value) { if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) throw new IllegalArgumentException("invalid backupId"); }
    private Path publishedPath(String backupId) {
        Path root = backupsRoot.toAbsolutePath().normalize();
        Path published = root.resolve(backupId).normalize();
        if (!published.startsWith(root) || !published.getParent().equals(root)) {
            throw new IllegalArgumentException("backupId escapes backups root");
        }
        return published;
    }
    private static String require(String value, String name) { if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank"); return value; }
    /** Test-only child-JVM crash seam; no production property enables it. */
    private static void crashAt(String stage) { if (stage.equals(System.getProperty("shared-wiki.test.crash.backup.stage"))) Runtime.getRuntime().halt(72); }

    public record BackupDescriptor(String backupId, Instant createdAt, String schemaVersion, String protocolVersion,
                                   String databaseHash, long databaseSizeBytes, List<ArtifactStore.ArtifactRef> artifacts) {
        public BackupDescriptor { requireId(backupId); Objects.requireNonNull(createdAt); require(schemaVersion, "schemaVersion"); require(protocolVersion, "protocolVersion"); ArtifactStore.requireHash(databaseHash); if (databaseSizeBytes < 0) throw new IllegalArgumentException("databaseSizeBytes"); artifacts = List.copyOf(artifacts); }
    }

    private record CapturedBackup(String backupId, Path databaseCopy, List<ArtifactStore.ArtifactRef> referenced) { }

    @FunctionalInterface public interface MaintenanceCoordinator { <T> T exclusively(CheckedSupplier<T> action); }
    @FunctionalInterface public interface CheckedSupplier<T> { T get(); }
}
