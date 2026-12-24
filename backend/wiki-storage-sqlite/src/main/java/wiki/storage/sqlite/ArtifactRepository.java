package wiki.storage.sqlite;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Service-internal durable blob handling; no public ingest surface is exposed in S3. */
public final class ArtifactRepository {
    private final SqliteWikiStore store; private final Path root; private final Clock clock;
    ArtifactRepository(SqliteWikiStore store, Path root, Clock clock) { this.store=store; this.root=root; this.clock=clock; }

    /**
     * Controlled bootstrap/import hook. It writes, fsyncs and re-reads the blob before any
     * canonical reference is committed. A crash before this DB transaction leaves only an
     * unreferenced blob, never an invalid canonical reference.
     */
    public ArtifactRecord attachSourceBlob(String sourceId, long sourceRevision, byte[] bytes) {
        Objects.requireNonNull(bytes,"bytes");
        String hash = hash(bytes); Path finalPath = pathFor(hash); Path staging = null;
        try (SqliteWikiStore.WriterPermit ignored=store.acquireWriter()) {
            Files.createDirectories(finalPath.getParent());
            staging = Files.createTempFile(finalPath.getParent(), ".artifact-", ".tmp");
            Files.write(staging, bytes); force(staging);
            if (!hash.equals(hash(Files.readAllBytes(staging)))) throw new IOException("artifact readback hash mismatch");
            if (Files.exists(finalPath)) {
                if (!hash.equals(hash(Files.readAllBytes(finalPath)))) throw new IOException("existing artifact hash mismatch");
                Files.delete(staging); staging = null;
            } else {
                Files.move(staging, finalPath, StandardCopyOption.ATOMIC_MOVE);
                staging = null;
            }
            if (!hash.equals(hash(Files.readAllBytes(finalPath)))) throw new IOException("artifact final readback hash mismatch");
            crashAt("PUBLISHED_BEFORE_CANONICAL");
            try (Connection c=store.serviceConnection()) {
                c.setAutoCommit(false);
                try {
                    try (PreparedStatement source=c.prepareStatement("SELECT content_hash FROM source_artifacts WHERE source_id=? AND revision=?")) {
                        source.setString(1,sourceId); source.setLong(2,sourceRevision);
                        try(ResultSet rs=source.executeQuery()){
                            if(!rs.next())throw new IllegalArgumentException("source revision absent");
                            if(!hash.equals(rs.getString(1))) throw new IllegalArgumentException("artifact hash does not match immutable source revision");
                        }
                    }
                    RegistrationRepository.execute(c,"INSERT OR IGNORE INTO artifact_records(content_hash,byte_length,created_at) VALUES(?,?,?)",hash,(long)bytes.length,SqliteWikiStore.now(clock));
                    RegistrationRepository.execute(c,"INSERT INTO source_artifact_blobs(source_id,source_revision,content_hash) VALUES(?,?,?)",sourceId,sourceRevision,hash);
                    c.commit(); return new ArtifactRecord(hash,bytes.length,finalPath);
                } catch(SQLException|RuntimeException failure){c.rollback();throw failure;} finally {c.setAutoCommit(true);}
            }
        } catch(IOException|SQLException failure){throw new StoreNotReadyException("artifact persistence failed",failure);
        } finally { if(staging!=null) try{Files.deleteIfExists(staging);}catch(IOException ignored){} }
    }

    /**
     * Deletes only content-addressed blobs that are absent from the canonical reference scan and
     * older than the caller-supplied grace period. The writer permit covers both the scan and
     * deletion; source attachment holds the same permit from publication through DB commit, so a
     * live attachment cannot be collected in the publish-before-reference window.
     */
    public OrphanCollectionResult collectUnreferencedArtifacts(Duration gracePeriod) {
        Objects.requireNonNull(gracePeriod, "gracePeriod");
        if (gracePeriod.isNegative()) throw new IllegalArgumentException("gracePeriod must not be negative");
        Instant cutoff = clock.instant().minus(gracePeriod);
        try (SqliteWikiStore.WriterPermit ignored=store.acquireWriter(); Connection c=store.serviceConnection()) {
            Set<String> referenced = new HashSet<>();
            try (PreparedStatement ps=c.prepareStatement("SELECT DISTINCT content_hash FROM source_artifact_blobs"); ResultSet rs=ps.executeQuery()) {
                while (rs.next()) referenced.add(rs.getString(1));
            }
            try (PreparedStatement ps=c.prepareStatement(referencedArtifactsQuery(c)); ResultSet rs=ps.executeQuery()) {
                while (rs.next()) referenced.add(rs.getString(1));
            }
            if (!Files.isDirectory(root)) return new OrphanCollectionResult(List.of(), 0);
            ArrayList<Path> candidates = new ArrayList<>();
            try (var paths=Files.walk(root)) {
                paths.filter(path -> Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        .sorted().forEach(candidates::add);
            }
            ArrayList<String> deleted = new ArrayList<>();
            int retainedByGrace = 0;
            for (Path candidate : candidates) {
                String candidateHash = canonicalHash(candidate);
                if (candidateHash == null || referenced.contains(candidateHash)) continue;
                Instant modified = Files.getLastModifiedTime(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS).toInstant();
                if (modified.isAfter(cutoff)) { retainedByGrace++; continue; }
                if (Files.deleteIfExists(candidate)) deleted.add(candidateHash);
            }
            return new OrphanCollectionResult(List.copyOf(deleted), retainedByGrace);
        } catch (IOException|SQLException failure) {
            throw new StoreNotReadyException("artifact orphan collection failed", failure);
        }
    }
    /** Narrow read interface used by backup/restore closure verification. */
    public List<ArtifactRecord> referencedSourceArtifacts() {
        try(Connection c=store.serviceConnection();PreparedStatement ps=c.prepareStatement(referencedArtifactsQuery(c))){try(ResultSet rs=ps.executeQuery()){java.util.ArrayList<ArtifactRecord> out=new java.util.ArrayList<>();while(rs.next())out.add(new ArtifactRecord(rs.getString(1),rs.getLong(2),pathFor(rs.getString(1))));return List.copyOf(out);}}catch(SQLException e){throw new StoreNotReadyException("artifact closure unavailable",e);}
    }
    /** Includes every published historical attachment; old backup schemas have source references only. */
    static String referencedArtifactsQuery(Connection c) throws SQLException {
        boolean pageAttachments;
        try (PreparedStatement s=c.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name='page_revision_attachments'"); ResultSet r=s.executeQuery()) {
            pageAttachments=r.next();
        }
        String refs="SELECT content_hash FROM source_artifact_blobs";
        if(pageAttachments) refs+=" UNION SELECT a.content_hash FROM page_attachments a JOIN page_revision_attachments pr ON pr.attachment_id=a.attachment_id AND pr.item_id=a.item_id";
        return "SELECT DISTINCT a.content_hash,a.byte_length FROM artifact_records a JOIN ("+refs+") refs ON refs.content_hash=a.content_hash ORDER BY a.content_hash";
    }
    public boolean referencedClosureIntact() { for(ArtifactRecord a:referencedSourceArtifacts()) { try { if(!Files.isRegularFile(a.path()) || !a.contentHash().equals(hash(Files.readAllBytes(a.path())))) return false; } catch(IOException e){return false;} } return true; }
    private Path pathFor(String hash){String hex=hash.substring("sha256:".length());return root.resolve(hex.substring(0,2)).resolve(hex);}
    private String canonicalHash(Path path) {
        Path relative;
        try { relative = root.relativize(path); }
        catch (IllegalArgumentException outsideRoot) { return null; }
        if (relative.getNameCount() != 2) return null;
        String prefix = relative.getName(0).toString(); String hex = relative.getName(1).toString();
        if (!hex.matches("[0-9a-f]{64}") || !prefix.equals(hex.substring(0, 2))) return null;
        return "sha256:" + hex;
    }
    private static String hash(byte[] bytes){try{return "sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
    private static void force(Path path)throws IOException{try(java.nio.channels.FileChannel c=java.nio.channels.FileChannel.open(path,java.nio.file.StandardOpenOption.WRITE)){c.force(true);}}
    /** Test-only subprocess fault injection; production has no configured stage. */
    private static void crashAt(String stage) {
        if (stage.equals(System.getProperty("shared-wiki.test.crash.artifact-repository.stage"))) Runtime.getRuntime().halt(76);
    }
    public record ArtifactRecord(String contentHash,long byteLength,Path path){}
    public record OrphanCollectionResult(List<String> deletedHashes, int retainedByGrace) {
        public OrphanCollectionResult { deletedHashes = List.copyOf(deletedHashes); }
    }
}
