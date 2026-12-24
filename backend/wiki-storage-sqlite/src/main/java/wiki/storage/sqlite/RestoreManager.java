package wiki.storage.sqlite;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/** Restores only a fully validated backup, atomically switches each active durable root, and retains old data. */
public final class RestoreManager {
    private final Path dataRoot;
    private final Path quarantineRoot;
    private final BackupManager.MaintenanceCoordinator coordinator;
    private final Runnable rebuildDerivedState;

    public RestoreManager(Path dataRoot, Path quarantineRoot, BackupManager.MaintenanceCoordinator coordinator,
                          Runnable rebuildDerivedState) {
        this.dataRoot = Objects.requireNonNull(dataRoot, "dataRoot");
        this.quarantineRoot = Objects.requireNonNull(quarantineRoot, "quarantineRoot");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.rebuildDerivedState = Objects.requireNonNull(rebuildDerivedState, "rebuildDerivedState");
    }

    /**
     * Validates the immutable backup twice: before the maintenance window and after copying to the
     * same-parent staging root. The catalog is evaluated against the staged SQLite file.
     */
    public RestoreResult restore(Path backupRoot, Function<Path, ? extends Collection<ArtifactStore.ArtifactRef>> stagedCatalog) {
        Objects.requireNonNull(backupRoot, "backupRoot");
        Objects.requireNonNull(stagedCatalog, "stagedCatalog");
        BackupManager.BackupDescriptor descriptor;
        try {
            descriptor = BackupManager.readManifest(backupRoot);
            BackupManager.validateStaging(backupRoot, descriptor);
        } catch (Exception failure) {
            throw new StoreNotReadyException("backup rejected before restore", failure);
        }
        return coordinator.exclusively(() -> switchRoots(backupRoot, descriptor, stagedCatalog));
    }

    private RestoreResult switchRoots(Path backupRoot, BackupManager.BackupDescriptor descriptor,
                                      Function<Path, ? extends Collection<ArtifactStore.ArtifactRef>> stagedCatalog) {
        Path parent = dataRoot.toAbsolutePath().getParent();
        if (parent == null) throw new IllegalArgumentException("dataRoot must have a parent");
        Path staging = parent.resolve(".restore-staging-" + UUID.randomUUID());
        Path quarantine = quarantineRoot.resolve(descriptor.backupId() + "-" + UUID.randomUUID());
        Path activeDatabase = dataRoot.resolve("wiki.db");
        Path activeArtifacts = dataRoot.resolve("artifacts");
        Path stagedDatabase = staging.resolve("wiki.db");
        Path stagedArtifacts = staging.resolve("artifacts");
        Path quarantinedDatabase = quarantine.resolve("wiki.db");
        Path quarantinedArtifacts = quarantine.resolve("artifacts");
        boolean oldDatabaseMoved = false;
        boolean oldArtifactsMoved = false;
        try {
            copyTree(backupRoot, staging);
            BackupManager.validateStaging(staging, descriptor);
            Collection<ArtifactStore.ArtifactRef> actual = BackupManager.canonicalReferences(stagedCatalog.apply(staging.resolve("wiki.db")));
            if (!actual.equals(descriptor.artifacts())) throw new IOException("staged database artifact closure differs from backup manifest");
            for (ArtifactStore.ArtifactRef ref : actual) ArtifactStore.verify(staging.resolve(BackupManager.artifactRelative(ref)), ref.hash(), ref.sizeBytes());
            Files.createDirectories(quarantineRoot);
            Files.createDirectories(quarantine);
            if (Files.exists(activeDatabase)) { ArtifactStore.moveAtomically(activeDatabase, quarantinedDatabase); oldDatabaseMoved = true; }
            if (Files.exists(activeArtifacts)) { ArtifactStore.moveAtomically(activeArtifacts, quarantinedArtifacts); oldArtifactsMoved = true; }
            try {
                ArtifactStore.moveAtomically(stagedDatabase, activeDatabase);
                if (Files.exists(stagedArtifacts)) ArtifactStore.moveAtomically(stagedArtifacts, activeArtifacts);
            } catch (IOException switchFailure) {
                rollbackSwitch(activeDatabase, activeArtifacts, quarantinedDatabase, quarantinedArtifacts,
                        oldDatabaseMoved, oldArtifactsMoved, switchFailure);
                throw switchFailure;
            }
            rebuildDerivedState.run();
            BackupManager.deleteRecursively(staging);
            return new RestoreResult(descriptor.backupId(), (oldDatabaseMoved || oldArtifactsMoved) ? quarantine : null, descriptor);
        } catch (Exception failure) {
            BackupManager.deleteRecursively(staging);
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new StoreNotReadyException("restore failed without publishing partial data", failure);
        }
    }

    private static void rollbackSwitch(Path activeDatabase, Path activeArtifacts, Path quarantinedDatabase,
                                       Path quarantinedArtifacts, boolean oldDatabaseMoved, boolean oldArtifactsMoved,
                                       IOException switchFailure) {
        try {
            if (Files.exists(activeDatabase)) ArtifactStore.moveAtomically(activeDatabase, activeDatabase.resolveSibling(".failed-restore-db-" + UUID.randomUUID()));
            if (Files.exists(activeArtifacts)) ArtifactStore.moveAtomically(activeArtifacts, activeArtifacts.resolveSibling(".failed-restore-artifacts-" + UUID.randomUUID()));
            if (oldDatabaseMoved) ArtifactStore.moveAtomically(quarantinedDatabase, activeDatabase);
            if (oldArtifactsMoved) ArtifactStore.moveAtomically(quarantinedArtifacts, activeArtifacts);
        } catch (IOException rollbackFailure) {
            switchFailure.addSuppressed(rollbackFailure);
        }
    }

    private static void copyTree(Path source, Path destination) throws IOException {
        try (var paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path target = destination.resolve(source.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(target);
                else Files.copy(path, target);
            }
        }
    }

    public record RestoreResult(String backupId, Path quarantinedDataRoot, BackupManager.BackupDescriptor descriptor) { }
}
