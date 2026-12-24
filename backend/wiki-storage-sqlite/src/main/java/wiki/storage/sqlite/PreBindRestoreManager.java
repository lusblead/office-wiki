package wiki.storage.sqlite;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;

/**
 * Service-startup-only restore protocol. It never touches an open SQLite instance: every root
 * switch is journaled before it occurs, then a freshly opened store must rebuild FTS before the
 * caller is allowed to bind HTTP or publish discovery.
 */
public final class PreBindRestoreManager {
    private final Path dataRoot;
    private final Path quarantineRoot;
    private final String databaseFile;
    private final Path journal;

    public PreBindRestoreManager(Path dataRoot, Path quarantineRoot) {
        this(dataRoot, quarantineRoot, "wiki.db");
    }

    public PreBindRestoreManager(Path dataRoot, Path quarantineRoot, String databaseFile) {
        this.dataRoot = Objects.requireNonNull(dataRoot, "dataRoot").toAbsolutePath().normalize();
        this.quarantineRoot = Objects.requireNonNull(quarantineRoot, "quarantineRoot").toAbsolutePath().normalize();
        if (databaseFile == null || databaseFile.isBlank() || databaseFile.contains("/") || databaseFile.contains("\\")) {
            throw new IllegalArgumentException("databaseFile must be a file name");
        }
        this.databaseFile = databaseFile;
        this.journal = this.dataRoot.resolve(".restore-journal.properties");
    }

    /** Materializes a verified request but does not publish a ready service until {@link #recoverAndRebuild} succeeds. */
    public void request(Path backupRoot) {
        Path staging = null;
        try {
            if (Files.exists(journal)) {
                throw new IOException("an unfinished restore journal already exists");
            }
            Path current = dataRoot.resolve(databaseFile);
            requireNoSidecars(current);
            requireNoSidecars(backupRoot.resolve("wiki.db"));
            BackupManager.BackupDescriptor descriptor = BackupManager.readManifest(backupRoot);
            if (!descriptor.backupId().equals(backupRoot.getFileName().toString())) {
                throw new IOException("backup id does not match its directory");
            }
            BackupManager.validateStaging(backupRoot, descriptor);
            Path parent = requireParent(dataRoot);
            staging = parent.resolve(".restore-staging-" + UUID.randomUUID()).toAbsolutePath().normalize();
            Path quarantine = quarantineRoot.resolve(descriptor.backupId() + "-" + UUID.randomUUID());
            copyTree(backupRoot, staging);
            BackupManager.validateStaging(staging, descriptor);
            // Even an empty candidate has a directory whose atomic move marks activation.
            Files.createDirectories(staging.resolve("artifacts"));
            if (!references(staging.resolve("wiki.db")).equals(descriptor.artifacts())) {
                throw new IOException("restore database artifact closure differs from manifest");
            }
            // Local Windows credentials survive a DB rollback. Never orphan a later
            // enrollment, reactivate an older one, or restore different access rights.
            if (!activeBindings(current).equals(activeBindings(staging.resolve("wiki.db")))) {
                throw new IOException("backup credentials do not match the current registrations");
            }
            if (!"wiki.db".equals(databaseFile)) {
                Files.move(staging.resolve("wiki.db"), staging.resolve(databaseFile),
                        StandardCopyOption.ATOMIC_MOVE);
            }
            write(new Journal("PREPARED", staging, quarantine, descriptor.backupId()));
        } catch (Exception failure) {
            if (staging != null) BackupManager.deleteRecursively(staging);
            throw new StoreNotReadyException("restore request rejected before active-root switch", failure);
        }
    }

    private static void requireNoSidecars(Path database) throws IOException {
        for (String suffix : List.of("-wal", "-shm", "-journal")) {
            if (!Files.notExists(database.resolveSibling(database.getFileName() + suffix), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("restore requires a cleanly closed SQLite database");
            }
        }
    }

    private static List<List<String>> activeBindings(Path database) throws java.sql.SQLException {
        // Both inputs are offline and have no pending WAL. Immutable mode avoids
        // creating new sidecars while reading the original database.
        String query = """
                SELECT c.agent_app_id,c.credential_id,c.credential_epoch,c.secret_hash,
                       p.namespace_id,s.scope,u.purpose,v.owner_subject
                FROM credentials c
                JOIN agent_registrations a ON a.agent_app_id=c.agent_app_id
                    AND a.status='ACTIVE' AND a.credential_epoch=c.credential_epoch
                JOIN policies p ON p.agent_app_id=c.agent_app_id AND p.status='ACTIVE'
                JOIN policy_scopes s ON s.policy_id=p.policy_id
                JOIN policy_purposes u ON u.policy_id=p.policy_id
                JOIN namespaces n ON n.namespace_id=p.namespace_id
                JOIN vaults v ON v.vault_id=n.vault_id
                WHERE c.status='ACTIVE'
                ORDER BY c.credential_id,p.namespace_id,s.scope,u.purpose
                """;
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri() + "?mode=ro&immutable=1");
             var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
            var result = new ArrayList<List<String>>();
            while (rows.next()) {
                result.add(List.of(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
                        rows.getString(5), rows.getString(6), rows.getString(7), rows.getString(8)));
            }
            return result;
        }
    }

    /** Idempotently completes an interrupted switch, then proves restored derived state before bind. */
    public void recoverAndRebuild(Rebuilder rebuilder) {
        Objects.requireNonNull(rebuilder, "rebuilder");
        if (!Files.isRegularFile(journal)) return;
        Journal state = read();
        try {
            if (state.stage().equals("ROLLING_BACK")) {
                rollbackToQuarantine(state);
                return;
            }
            switchToCandidate(state);
            write(state.withStage("ACTIVATED"));
            state = state.withStage("ACTIVATED");
            rebuilder.rebuild(dataRoot.resolve(databaseFile));
            write(state.withStage("REBUILT"));
            deleteJournal();
        } catch (Exception failure) {
            try {
                // If the very first rename failed the old database is still active.
                // Cancel PREPARED as well, so a later startup cannot retry a rejected restore.
                if (state.stage().equals("PREPARED") || (!state.stage().equals("ROLLING_BACK") && hasRollbackRoot(state))) {
                    write(state.withStage("ROLLING_BACK"));
                    rollbackToQuarantine(state);
                }
            } catch (Exception rollbackFailure) { failure.addSuppressed(rollbackFailure); }
            throw new StoreNotReadyException("pre-bind restore did not reach verified derived state", failure);
        }
    }

    private void switchToCandidate(Journal state) throws IOException {
        requireManagedPaths(state);
        Path activeDatabase = dataRoot.resolve(databaseFile);
        Path activeArtifacts = dataRoot.resolve("artifacts");
        Path stagedDatabase = state.staging().resolve(databaseFile);
        Path stagedArtifacts = state.staging().resolve("artifacts");
        Path oldDatabase = state.quarantine().resolve(databaseFile);
        Path oldArtifacts = state.quarantine().resolve("artifacts");
        Files.createDirectories(dataRoot);
        Files.createDirectories(state.quarantine());
        if (state.stage().equals("ACTIVATED") || state.stage().equals("REBUILT")) {
            if (!Files.isRegularFile(activeDatabase)) {
                throw new IOException("activated restore journal has no canonical database");
            }
            return;
        }
        // After OLD_QUARANTINED, an active directory is already the candidate, even
        // when there was never an old artifacts directory to put into quarantine.
        if (state.stage().equals("PREPARED")) {
            if (Files.exists(activeDatabase) && !Files.exists(oldDatabase)) ArtifactStore.moveAtomically(activeDatabase, oldDatabase);
            if (Files.exists(activeArtifacts) && !Files.exists(oldArtifacts)) ArtifactStore.moveAtomically(activeArtifacts, oldArtifacts);
            forceDirectory(dataRoot);
            forceDirectory(state.quarantine());
            write(state.withStage("OLD_QUARANTINED"));
            crashAt("OLD_QUARANTINED");
        }
        if (!Files.exists(activeDatabase)) ArtifactStore.moveAtomically(stagedDatabase, activeDatabase);
        if (Files.exists(stagedArtifacts) && !Files.exists(activeArtifacts)) ArtifactStore.moveAtomically(stagedArtifacts, activeArtifacts);
        forceDirectory(dataRoot);
        forceDirectory(state.staging());
        if (!Files.isRegularFile(activeDatabase)) throw new IOException("restore did not activate canonical database");
        crashAt("ACTIVATED");
    }

    private void rollbackToQuarantine(Journal state) throws IOException {
        requireManagedPaths(state);
        for (String name : List.of(databaseFile, "artifacts")) {
            Path active = dataRoot.resolve(name);
            Path staged = state.staging().resolve(name);
            Path old = state.quarantine().resolve(name);
            // An entry still in staging has never replaced its original, or has
            // already been moved back during an earlier rollback attempt.
            if (Files.notExists(staged) && Files.exists(active)) ArtifactStore.moveAtomically(active, staged);
            if (Files.exists(old)) {
                if (!Files.notExists(active)) throw new IOException("restore rollback destination is occupied");
                ArtifactStore.moveAtomically(old, active);
            }
        }
        forceDirectory(dataRoot);
        forceDirectory(state.quarantine());
        forceDirectory(state.staging());
        deleteJournal();
    }

    private void write(Journal state) throws IOException {
        Files.createDirectories(dataRoot);
        Path staged = journal.resolveSibling(".restore-journal-" + UUID.randomUUID() + ".tmp");
        Properties properties = new Properties();
        properties.setProperty("stage", state.stage()); properties.setProperty("staging", state.staging().toString());
        properties.setProperty("quarantine", state.quarantine().toString()); properties.setProperty("backupId", state.backupId());
        try (var output = Files.newOutputStream(staged, StandardOpenOption.CREATE_NEW)) { properties.store(output, "shared wiki pre-bind restore"); }
        try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.WRITE)) { channel.force(true); }
        Files.move(staged, journal, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        forceDirectory(dataRoot);
    }

    private Journal read() {
        try (var input = Files.newInputStream(journal)) {
            Properties properties = new Properties(); properties.load(input);
            Journal state = new Journal(properties.getProperty("stage"), Path.of(properties.getProperty("staging")),
                    Path.of(properties.getProperty("quarantine")), properties.getProperty("backupId"));
            requireManagedPaths(state);
            return state;
        } catch (Exception failure) { throw new StoreNotReadyException("restore journal is invalid", failure); }
    }

    static List<ArtifactStore.ArtifactRef> references(Path database) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
             var statement = connection.prepareStatement(ArtifactRepository.referencedArtifactsQuery(connection)); ResultSet rows = statement.executeQuery()) {
            List<ArtifactStore.ArtifactRef> refs = new ArrayList<>();
            while (rows.next()) refs.add(new ArtifactStore.ArtifactRef(rows.getString(1), rows.getLong(2)));
            return List.copyOf(refs);
        }
    }

    private static void copyTree(Path source, Path destination) throws IOException {
        try (var paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path target = destination.resolve(source.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(target);
                else Files.copy(path, target, StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }

    private static Path requireParent(Path path) { Path parent = path.getParent(); if (parent == null) throw new IllegalArgumentException("dataRoot must have a parent"); return parent; }
    private void requireManagedPaths(Journal state) {
        Path parent = requireParent(dataRoot).toAbsolutePath().normalize();
        Path staging = state.staging().toAbsolutePath().normalize();
        Path quarantine = state.quarantine().toAbsolutePath().normalize();
        if (!staging.getParent().equals(parent) || !staging.getFileName().toString().startsWith(".restore-staging-")) {
            throw new StoreNotReadyException("restore journal staging path is outside the managed root");
        }
        if (!quarantine.startsWith(quarantineRoot) || quarantine.equals(quarantineRoot)) {
            throw new StoreNotReadyException("restore journal quarantine path is outside the managed root");
        }
    }
    private boolean hasRollbackRoot(Journal state) {
        return Files.exists(state.quarantine().resolve(databaseFile))
                || Files.exists(state.quarantine().resolve("artifacts"));
    }
    private void deleteJournal() throws IOException {
        Files.deleteIfExists(journal);
        forceDirectory(dataRoot);
    }
    private static void forceDirectory(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Windows providers may not expose directory handles. Atomic moves and file fsyncs
            // remain the portable guarantee; crash tests prove recovery on the active provider.
        }
    }
    /** Test-only hard-crash seam; production ignores the absent system property. */
    private static void crashAt(String stage) {
        if (stage.equals(System.getProperty("shared-wiki.test.crash.restore.stage"))) Runtime.getRuntime().halt(70);
    }
    @FunctionalInterface public interface Rebuilder { void rebuild(Path activeDatabase) throws Exception; }
    private record Journal(String stage, Path staging, Path quarantine, String backupId) {
        private static final java.util.Set<String> STAGES = java.util.Set.of("PREPARED", "OLD_QUARANTINED", "ACTIVATED", "REBUILT", "ROLLING_BACK");
        Journal {
            if (!STAGES.contains(stage) || staging == null || quarantine == null || backupId == null || backupId.isBlank()) {
                throw new IllegalArgumentException("invalid restore journal");
            }
        }
        Journal withStage(String next) { return new Journal(next, staging, quarantine, backupId); }
    }
}
