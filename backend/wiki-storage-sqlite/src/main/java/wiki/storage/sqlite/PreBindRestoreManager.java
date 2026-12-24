package wiki.storage.sqlite;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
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
            BackupManager.BackupDescriptor descriptor = BackupManager.readManifest(backupRoot);
            BackupManager.validateStaging(backupRoot, descriptor);
            Path parent = requireParent(dataRoot);
            staging = parent.resolve(".restore-staging-" + UUID.randomUUID()).toAbsolutePath().normalize();
            Path quarantine = quarantineRoot.resolve(descriptor.backupId() + "-" + UUID.randomUUID());
            copyTree(backupRoot, staging);
            BackupManager.validateStaging(staging, descriptor);
            if (!references(staging.resolve("wiki.db")).equals(descriptor.artifacts())) {
                throw new IOException("restore database artifact closure differs from manifest");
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

    /** Idempotently completes an interrupted switch, then proves restored derived state before bind. */
    public void recoverAndRebuild(Rebuilder rebuilder) {
        Objects.requireNonNull(rebuilder, "rebuilder");
        if (!Files.isRegularFile(journal)) return;
        Journal state = read();
        try {
            switchToCandidate(state);
            write(state.withStage("ACTIVATED"));
            state = state.withStage("ACTIVATED");
            rebuilder.rebuild(dataRoot.resolve(databaseFile));
            write(state.withStage("REBUILT"));
            deleteJournal();
        } catch (Exception failure) {
            try {
                if (hasRollbackRoot(state)) rollbackToQuarantine(state);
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
        // A PREPARED journal may describe a crash between either old-root move.  Complete that
        // move before activation; an existing quarantine root makes every replay idempotent.
        if (Files.exists(activeDatabase) && !Files.exists(oldDatabase)) ArtifactStore.moveAtomically(activeDatabase, oldDatabase);
        if (Files.exists(activeArtifacts) && !Files.exists(oldArtifacts)) ArtifactStore.moveAtomically(activeArtifacts, oldArtifacts);
        forceDirectory(dataRoot);
        forceDirectory(state.quarantine());
        write(state.withStage("OLD_QUARANTINED"));
        crashAt("OLD_QUARANTINED");
        if (!Files.exists(activeDatabase)) ArtifactStore.moveAtomically(stagedDatabase, activeDatabase);
        if (Files.exists(stagedArtifacts) && !Files.exists(activeArtifacts)) ArtifactStore.moveAtomically(stagedArtifacts, activeArtifacts);
        forceDirectory(dataRoot);
        forceDirectory(state.staging());
        if (!Files.isRegularFile(activeDatabase)) throw new IOException("restore did not activate canonical database");
        crashAt("ACTIVATED");
    }

    private void rollbackToQuarantine(Journal state) throws IOException {
        requireManagedPaths(state);
        Path activeDatabase = dataRoot.resolve(databaseFile);
        Path activeArtifacts = dataRoot.resolve("artifacts");
        Path oldDatabase = state.quarantine().resolve(databaseFile);
        Path oldArtifacts = state.quarantine().resolve("artifacts");
        if (Files.exists(activeDatabase)) ArtifactStore.moveAtomically(activeDatabase, dataRoot.resolve(".failed-restore-db-" + UUID.randomUUID()));
        if (Files.exists(activeArtifacts)) ArtifactStore.moveAtomically(activeArtifacts, dataRoot.resolve(".failed-restore-artifacts-" + UUID.randomUUID()));
        if (Files.exists(oldDatabase)) ArtifactStore.moveAtomically(oldDatabase, activeDatabase);
        if (Files.exists(oldArtifacts)) ArtifactStore.moveAtomically(oldArtifacts, activeArtifacts);
        forceDirectory(dataRoot);
        forceDirectory(state.quarantine());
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
        private static final java.util.Set<String> STAGES = java.util.Set.of("PREPARED", "OLD_QUARANTINED", "ACTIVATED", "REBUILT");
        Journal {
            if (!STAGES.contains(stage) || staging == null || quarantine == null || backupId == null || backupId.isBlank()) {
                throw new IllegalArgumentException("invalid restore journal");
            }
        }
        Journal withStage(String next) { return new Journal(next, staging, quarantine, backupId); }
    }
}
