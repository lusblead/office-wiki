package wiki.storage.sqlite;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Content-addressed artifact storage. Publishing is deliberately finished before a caller may
 * reference the returned hash from a canonical database transaction.
 */
public final class ArtifactStore {
    private final Path artifactsRoot;
    private final Path stagingRoot;

    public ArtifactStore(Path dataRoot) {
        Objects.requireNonNull(dataRoot, "dataRoot");
        this.artifactsRoot = dataRoot.resolve("artifacts").resolve("sha256");
        this.stagingRoot = dataRoot.resolve("staging");
    }

    /** Writes, forces, rereads and atomically publishes an artifact. */
    public ArtifactRef stageAndPublish(byte[] content) {
        Objects.requireNonNull(content, "content");
        return stageAndPublish(new java.io.ByteArrayInputStream(content));
    }

    /** Writes, forces, rereads and atomically publishes an artifact. The input stream is not closed. */
    public ArtifactRef stageAndPublish(InputStream content) {
        Objects.requireNonNull(content, "content");
        Path staged = null;
        try {
            Files.createDirectories(stagingRoot);
            staged = stagingRoot.resolve("artifact-" + UUID.randomUUID() + ".partial");
            long size = copyAndForce(content, staged);
            crashAt("STAGED");
            String hash = sha256(staged);
            Path destination = pathFor(hash);
            Files.createDirectories(destination.getParent());
            if (Files.exists(destination)) {
                verify(destination, hash, size);
                Files.deleteIfExists(staged);
            } else {
                moveAtomically(staged, destination);
                crashAt("PUBLISHED");
                verify(destination, hash, size);
            }
            return new ArtifactRef(hash, size);
        } catch (IOException failure) {
            if (staged != null) try { Files.deleteIfExists(staged); } catch (IOException suppressed) { failure.addSuppressed(suppressed); }
            throw new StoreNotReadyException("artifact staging or publish failed", failure);
        }
    }

    public void verify(ArtifactRef ref) {
        Objects.requireNonNull(ref, "ref");
        try { verify(pathFor(ref.hash()), ref.hash(), ref.sizeBytes()); }
        catch (IOException failure) { throw new StoreNotReadyException("artifact verification failed", failure); }
    }

    public Path pathFor(String hash) {
        String hex = requireHash(hash);
        return artifactsRoot.resolve(hex.substring(0, 2)).resolve(hex);
    }

    public Path artifactsRoot() { return artifactsRoot; }

    static void verify(Path path, String hash, long expectedSize) throws IOException {
        if (!Files.isRegularFile(path)) throw new IOException("referenced artifact is absent: " + hash);
        if (Files.size(path) != expectedSize) throw new IOException("artifact size mismatch: " + hash);
        if (!hash.equals(sha256(path))) throw new IOException("artifact hash mismatch: " + hash);
    }

    static String sha256(Path path) throws IOException {
        MessageDigest digest = digest();
        try (InputStream input = Files.newInputStream(path)) {
            input.transferTo(new java.io.OutputStream() {
                @Override public void write(int value) { digest.update((byte) value); }
                @Override public void write(byte[] bytes, int offset, int length) { digest.update(bytes, offset, length); }
            });
        }
        return "sha256:" + HexFormat.of().formatHex(digest.digest());
    }

    private static long copyAndForce(InputStream input, Path staged) throws IOException {
        long size = 0;
        try (FileChannel output = FileChannel.open(staged, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[8192];
            for (int read; (read = input.read(buffer)) >= 0;) {
                if (read == 0) continue;
                java.nio.ByteBuffer bytes = java.nio.ByteBuffer.wrap(buffer, 0, read);
                while (bytes.hasRemaining()) output.write(bytes);
                size += read;
            }
            output.force(true);
        }
        return size;
    }

    static void moveAtomically(Path source, Path destination) throws IOException {
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            throw new IOException("atomic artifact publish is unavailable", unsupported);
        }
    }

    static String requireHash(String hash) {
        if (hash == null || !hash.matches("sha256:[0-9a-f]{64}")) throw new IllegalArgumentException("hash must be lowercase sha256");
        return hash.substring("sha256:".length());
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    /** Test-only subprocess fault injection; production has no configured stage. */
    private static void crashAt(String stage) {
        if (stage.equals(System.getProperty("shared-wiki.test.crash.artifact.stage"))) Runtime.getRuntime().halt(71);
    }

    public record ArtifactRef(String hash, long sizeBytes) {
        public ArtifactRef {
            requireHash(hash);
            if (sizeBytes < 0) throw new IllegalArgumentException("sizeBytes must not be negative");
        }
    }
}
