package wiki.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import wiki.http.application.port.WindowsRuntimeLifecycle;
import wiki.windows.EndpointPublisher;
import wiki.windows.WindowsAcl;
import wiki.windows.WindowsUserMutex;

/**
 * Windows-only lifecycle adapter.  It deliberately owns no store or HTTP state:
 * it establishes user-scoped ownership and makes discovery publication safe for
 * the already-bound HTTP service.
 */
public final class WindowsRuntimeAdapter implements WindowsRuntimeLifecycle {
    private final Path dataDirectory;
    private final Path runtimeDirectory;
    private final EndpointPublisher endpointPublisher;

    private WindowsUserMutex mutex;
    private String publishedInstanceId;
    private boolean runtimePrepared;
    private boolean closed;

    public WindowsRuntimeAdapter(Path dataDirectory, Path runtimeDirectory) {
        this.dataDirectory = absoluteDirectory(dataDirectory, "dataDirectory");
        this.runtimeDirectory = absoluteDirectory(runtimeDirectory, "runtimeDirectory");
        this.endpointPublisher = new EndpointPublisher(this.runtimeDirectory);
    }

    /** Uses the conventional per-user LocalAppData roots for the executable. */
    public static WindowsRuntimeAdapter forCurrentUserLocalAppData() {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null || localAppData.isBlank()) {
            throw new IllegalStateException("LOCALAPPDATA is unavailable");
        }
        Path root = Path.of(localAppData).toAbsolutePath().normalize().resolve("SharedKnowledgeWiki");
        return new WindowsRuntimeAdapter(root.resolve("data"), root.resolve("runtime"));
    }

    @Override
    public synchronized void acquireSingleInstance() {
        requireOpen();
        if (mutex != null) {
            return;
        }
        Optional<WindowsUserMutex> acquired = WindowsUserMutex.tryAcquireForCurrentUser();
        if (acquired.isEmpty()) {
            throw new IllegalStateException("Shared Wiki is already running for this Windows user");
        }
        mutex = acquired.get();
    }

    /**
     * Runs only after the mutex is held.  The order is intentional: a process
     * which did not obtain ownership must not create directories or disturb the
     * previous instance's discovery file.
     */
    @Override
    public synchronized void validateDataDirectory() {
        requireMutex();
        if (runtimePrepared) {
            return;
        }
        try {
            ensureRestrictedDirectory(dataDirectory);
            ensureRestrictedDirectory(runtimeDirectory);
            endpointPublisher.clearStaleEndpoint();
            runtimePrepared = true;
        } catch (IOException | RuntimeException exception) {
            runtimePrepared = false;
            throw failClosed("Unable to prepare the Shared Wiki Windows runtime", exception);
        }
    }

    @Override
    public synchronized void publishDiscovery(
        String instanceId,
        String baseUrl,
        int protocolMin,
        int protocolMax,
        Instant startedAt
    ) {
        requireMutex();
        if (!runtimePrepared) {
            throw new IllegalStateException("Windows runtime must be prepared before discovery publication");
        }
        try {
            endpointPublisher.publish(instanceId, baseUrl, protocolMin, protocolMax,
                Objects.requireNonNull(startedAt, "startedAt"));
            publishedInstanceId = instanceId;
        } catch (IOException | RuntimeException exception) {
            try {
                endpointPublisher.cleanupOwnedEndpoint(instanceId);
            } catch (IOException | RuntimeException cleanupFailure) {
                exception.addSuppressed(cleanupFailure);
            }
            throw failClosed("Unable to publish Shared Wiki discovery", exception);
        }
    }

    /** Removes only the discovery record whose instance id this adapter published. */
    @Override
    public synchronized void clearDiscovery() {
        if (publishedInstanceId == null) {
            return;
        }
        try {
            endpointPublisher.cleanupOwnedEndpoint(publishedInstanceId);
            publishedInstanceId = null;
        } catch (IOException | RuntimeException exception) {
            throw failClosed("Unable to remove owned Shared Wiki discovery", exception);
        }
    }

    /** Releases the mutex only; managed shutdown must clear owned discovery first. */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (mutex != null) {
            mutex.close();
            mutex = null;
        }
    }

    private static Path absoluteDirectory(Path path, String name) {
        Objects.requireNonNull(path, name);
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException(name + " must be an absolute path");
        }
        return path.normalize();
    }

    private static void ensureRestrictedDirectory(Path directory) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(directory);
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Shared Wiki runtime path is not a directory");
        }
        WindowsAcl.restrictToCurrentUserAndSystem(directory);
    }

    private void requireMutex() {
        requireOpen();
        if (mutex == null) {
            throw new IllegalStateException("Shared Wiki mutex must be acquired before runtime preparation");
        }
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Shared Wiki Windows runtime is closed");
        }
    }

    private static IllegalStateException failClosed(String message, Exception cause) {
        return new IllegalStateException(message, cause);
    }
}
