package wiki.storage.sqlite;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Image;
import org.commonmark.node.Link;
import wiki.storage.sqlite.HumanPageRepository.Scope;

/** Fixed-scope human attachment staging and immutable published Page-version references. */
public final class PageAttachmentRepository {
    public static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final String COLUMNS = "attachment_id,item_id,file_name,media_type,content_hash,byte_length";
    private final SqliteWikiStore store;
    private final ArtifactStore artifacts;

    PageAttachmentRepository(SqliteWikiStore store) {
        this.store = store;
        this.artifacts = new ArtifactStore(store.databasePath().getParent());
    }

    public record Attachment(String id, String itemId, String fileName, String mediaType, String contentHash, long byteLength) {
        public Attachment {
            identity(id); identity(itemId);
            fileName = normalizeFileName(fileName); mediaType = normalizeMediaType(mediaType);
            ArtifactStore.requireHash(contentHash);
            if (byteLength < 0 || byteLength > MAX_BYTES) throw new IllegalArgumentException("attachment exceeds 32 MiB");
        }
        public Map<String, Object> confirmationFields() {
            return Map.of("id", id, "itemId", itemId, "fileName", fileName, "mediaType", mediaType,
                    "contentHash", contentHash, "byteLength", byteLength);
        }
    }
    public record Download(Attachment attachment, byte[] bytes) {
        public Download { bytes = bytes.clone(); }
        @Override public byte[] bytes() { return bytes.clone(); }
    }

    /** Physical staging only. HTTP retains the resulting metadata in its session-owned expiring map. */
    public Attachment stage(Scope scope, String existingItemId, String fileName, String mediaType, byte[] bytes) {
        Objects.requireNonNull(scope); validateUpload(fileName, mediaType, bytes); identity(existingItemId);
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                HumanPageRepository.requireScope(c, scope);
                store.humanPages().readInside(c, scope, existingItemId, null, null).orElseThrow(HumanPageRepository.PageUnavailableException::new);
                Attachment staged = stageBytes(UUID.randomUUID().toString(), existingItemId, fileName, mediaType, bytes);
                c.commit(); return staged;
            } catch (SQLException | RuntimeException failure) {
                OperationRepository.rollback(c, failure); throw failure;
            } finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("attachment staging authorization unavailable", failure); }
    }

    /** Prechecked import only: its caller owns exact new identities and current scope; not an HTTP API. */
    Attachment stageForImport(String attachmentId, String newItemId, String fileName, String mediaType, byte[] bytes) {
        identity(attachmentId); identity(newItemId); validateUpload(fileName, mediaType, bytes);
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter()) {
            return stageBytes(attachmentId, newItemId, fileName, mediaType, bytes);
        }
    }

    private Attachment stageBytes(String id, String itemId, String name, String type, byte[] bytes) {
        ArtifactStore.ArtifactRef physical = artifacts.stageAndPublish(bytes);
        return new Attachment(id, itemId, name, type, physical.hash(), physical.sizeBytes());
    }

    public List<Attachment> previewReferences(Scope scope, String itemId, String body, List<Attachment> staged) {
        identity(itemId); Objects.requireNonNull(scope); Objects.requireNonNull(staged);
        return inRead(scope, c -> {
            if (itemExists(c, itemId)) store.humanPages().readInside(c, scope, itemId, null, null)
                    .orElseThrow(HumanPageRepository.PageUnavailableException::new);
            return resolveReferences(c, itemId, body, staged);
        });
    }

    public List<Attachment> list(Scope scope, String itemId, Long revision) {
        identity(itemId); positiveRevision(revision);
        return inRead(scope, c -> listInside(c, scope, itemId, revision));
    }

    public Download read(Scope scope, String itemId, String attachmentId, Long revision) {
        identity(itemId); identity(attachmentId); positiveRevision(revision);
        return inRead(scope, c -> {
            Attachment attachment = listInside(c, scope, itemId, revision).stream().filter(a -> a.id().equals(attachmentId))
                    .findFirst().orElseThrow(HumanPageRepository.PageUnavailableException::new);
            try (var input = Files.newInputStream(artifacts.pathFor(attachment.contentHash()))) {
                byte[] bytes = input.readNBytes(MAX_BYTES + 1);
                if (bytes.length != attachment.byteLength() || !attachment.contentHash().equals(hash(bytes))) {
                    throw new StoreNotReadyException("referenced attachment length or hash differs");
                }
                return new Download(attachment, bytes);
            } catch (IOException failure) { throw new StoreNotReadyException("referenced attachment bytes unavailable", failure); }
        });
    }

    List<Attachment> listInside(Connection c, Scope scope, String itemId, Long revision) throws SQLException {
        var page = store.humanPages().readInside(c, scope, itemId, revision, null)
                .orElseThrow(HumanPageRepository.PageUnavailableException::new);
        String sql = "SELECT DISTINCT a.attachment_id,a.item_id,a.file_name,a.media_type,a.content_hash,a.byte_length "
                + "FROM page_revision_attachments pr JOIN page_attachments a ON a.attachment_id=pr.attachment_id AND a.item_id=pr.item_id "
                + "JOIN heads h ON h.revision_kind='PAGE' AND h.revision_id=pr.page_id AND h.revision=pr.page_revision "
                + "WHERE h.item_id=? AND h.branch='main' AND h.head_etag=? AND a.item_id=? ORDER BY a.file_name,a.attachment_id";
        try (PreparedStatement s = c.prepareStatement(sql)) {
            s.setQueryTimeout(3); bind(s, itemId, page.headEtag(), itemId);
            try (ResultSet r = s.executeQuery()) {
                List<Attachment> result = new ArrayList<>(); while (r.next()) result.add(attachment(r)); return List.copyOf(result);
            }
        }
    }

    /** Called only by the authenticated human publisher inside the owning Page transaction. */
    void publishReferences(Connection c, String itemId, String pageId, long revision, String body,
                           List<Attachment> staged) throws SQLException {
        if (c.getAutoCommit()) throw new SQLException("attachment publication requires the Page transaction");
        for (Attachment attachment : resolveReferences(c, itemId, body, staged)) {
            execute(c, "INSERT OR IGNORE INTO artifact_records(content_hash,byte_length,created_at) VALUES(?,?,?)",
                    attachment.contentHash(), attachment.byteLength(), Instant.now().toString());
            try (PreparedStatement s = c.prepareStatement("SELECT byte_length FROM artifact_records WHERE content_hash=?")) {
                s.setString(1, attachment.contentHash()); try (ResultSet r = s.executeQuery()) {
                    if (!r.next() || r.getLong(1) != attachment.byteLength()) throw new StoreNotReadyException("artifact metadata length differs");
                }
            }
            if (existing(c, attachment.id()) == null) execute(c,
                    "INSERT INTO page_attachments(attachment_id,item_id,file_name,media_type,content_hash,byte_length,created_at) VALUES(?,?,?,?,?,?,?)",
                    attachment.id(), itemId, attachment.fileName(), attachment.mediaType(), attachment.contentHash(), attachment.byteLength(), Instant.now().toString());
            execute(c, "INSERT INTO page_revision_attachments(page_id,page_revision,item_id,attachment_id) VALUES(?,?,?,?)",
                    pageId, revision, itemId, attachment.id());
        }
    }

    /** Existing authorized Agent/canonical publication: preserve registered same-item assets, never stage new ones. */
    void projectHead(Connection c, String itemId, String branch) throws SQLException {
        if (!"main".equals(branch)) return;
        if (c.getAutoCommit()) throw new SQLException("attachment projection requires the Page publication transaction");
        String sql = "SELECT h.revision_id,h.revision,CASE WHEN json_valid(p.payload_json) "
                + "THEN CASE WHEN json_type(p.payload_json,'$.body')='text' THEN json_extract(p.payload_json,'$.body') END END "
                + "FROM heads h JOIN revision_records r ON r.kind=h.revision_kind AND r.revision_id=h.revision_id "
                + "AND r.revision=h.revision AND r.content_hash=h.content_hash AND r.item_id=h.item_id "
                + "JOIN page_revisions p ON p.kind=r.kind AND p.page_id=r.revision_id AND p.revision=r.revision "
                + "WHERE h.item_id=? AND h.branch='main' AND h.valid_to_commit_seq IS NULL AND h.revision_kind='PAGE'";
        try {
            String pageId, body; long revision;
            try (PreparedStatement s = c.prepareStatement(sql)) {
                s.setQueryTimeout(3); s.setString(1, itemId);
                try (ResultSet r = s.executeQuery()) {
                    if (!r.next()) return;
                    pageId = r.getString(1); revision = r.getLong(2); body = r.getString(3);
                }
            }
            for (Attachment attachment : resolveReferences(c, itemId, body, List.of())) {
                execute(c, "INSERT OR IGNORE INTO page_revision_attachments(page_id,page_revision,item_id,attachment_id) VALUES(?,?,?,?)",
                        pageId, revision, itemId, attachment.id());
            }
        } catch (RuntimeException failure) {
            // Canonical CAS owns rollback for SQLExceptions; do not leak a parser/blob failure past that boundary.
            throw new SQLException("registered attachment projection failed", failure);
        }
    }

    private List<Attachment> resolveReferences(Connection c, String itemId, String body, List<Attachment> staged) throws SQLException {
        Map<String, Attachment> approved = new LinkedHashMap<>();
        for (Attachment attachment : staged) {
            if (!itemId.equals(attachment.itemId()) || approved.putIfAbsent(attachment.id(), attachment) != null) {
                throw new IllegalArgumentException("attachment confirmation contains an invalid or duplicate page identity");
            }
        }
        List<Attachment> result = new ArrayList<>();
        for (AttachmentLink reference : bodyReferences(body)) {
            if (!itemId.equals(reference.itemId())) throw new IllegalArgumentException("cross-page attachment references are not supported");
            Attachment prior = existing(c, reference.attachmentId()), candidate = approved.get(reference.attachmentId());
            if (prior != null && !itemId.equals(prior.itemId())) throw new IllegalArgumentException("attachment is unavailable for this Page");
            if (candidate != null && prior != null && !candidate.equals(prior)) throw new IllegalArgumentException("immutable attachment metadata differs");
            Attachment chosen = candidate != null ? candidate : prior;
            if (chosen == null) throw new IllegalArgumentException("attachment reference lacks confirmed staging");
            artifacts.verify(new ArtifactStore.ArtifactRef(chosen.contentHash(), chosen.byteLength()));
            result.add(chosen);
        }
        return List.copyOf(result);
    }

    private static List<AttachmentLink> bodyReferences(String body) {
        if (body == null || body.isEmpty()) return List.of();
        var links = new LinkedHashSet<AttachmentLink>();
        MarkdownPageLinks.parserBuilder().build().parse(body).accept(new AbstractVisitor() {
            @Override public void visit(Image image) { }
            @Override public void visit(Link link) {
                String destination = link.getDestination();
                if (!destination.startsWith("/ui/api/pages/") || !destination.contains("/attachments/")) return;
                try {
                    URI uri = new URI(destination);
                    String[] path = uri.getRawPath().split("/", -1);
                    String fragment=uri.getRawFragment();
                    // Page hints never change the immutable attachment identity or authorize another revision.
                    boolean pageHint=fragment==null || fragment.matches("page=([1-9]|[1-9][0-9]|1[0-9]{2}|200)");
                    if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getRawQuery() != null || !pageHint
                            || path.length != 7 || !"".equals(path[0]) || !"ui".equals(path[1]) || !"api".equals(path[2])
                            || !"pages".equals(path[3]) || !"attachments".equals(path[5])) throw new IllegalArgumentException("invalid stable attachment URL");
                    String page = MarkdownPageLinks.target("#page/" + path[4]).orElseThrow(() -> new IllegalArgumentException("invalid attachment Page identity"));
                    String id = MarkdownPageLinks.target("#page/" + path[6]).orElseThrow(() -> new IllegalArgumentException("invalid attachment identity"));
                    links.add(new AttachmentLink(page, id));
                } catch (URISyntaxException failure) { throw new IllegalArgumentException("invalid stable attachment URL", failure); }
            }
        });
        return List.copyOf(links);
    }

    private static Attachment existing(Connection c, String id) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS + " FROM page_attachments WHERE attachment_id=?")) {
            s.setString(1, id); try (ResultSet r = s.executeQuery()) { return r.next() ? attachment(r) : null; }
        }
    }
    private static Attachment attachment(ResultSet r) throws SQLException {
        return new Attachment(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getLong(6));
    }
    private static boolean itemExists(Connection c, String id) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM knowledge_items WHERE item_id=?")) {
            s.setString(1, id); try (ResultSet r = s.executeQuery()) { return r.next(); }
        }
    }
    private <T> T inRead(Scope scope, ReadWork<T> work) {
        Objects.requireNonNull(scope);
        try (Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try { HumanPageRepository.requireScope(c, scope); T value = work.run(c); c.commit(); return value; }
            catch (SQLException | RuntimeException failure) { OperationRepository.rollback(c, failure); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("Page attachment read unavailable", failure); }
    }
    private static void validateUpload(String name, String type, byte[] bytes) {
        normalizeFileName(name); normalizeMediaType(type); Objects.requireNonNull(bytes);
        if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("attachment exceeds 32 MiB");
    }
    private static String normalizeFileName(String value) {
        if (value == null) throw new IllegalArgumentException("attachment filename required");
        String name = Normalizer.normalize(value, Normalizer.Form.NFC);
        if (name.isBlank() || name.length() > 255 || ".".equals(name) || "..".equals(name)
                || name.endsWith(".") || name.endsWith(" ")) throw new IllegalArgumentException("invalid attachment filename");
        for (int i = 0; i < name.length(); i++) if (Character.isISOControl(name.charAt(i)) || "<>:\"/\\|?*".indexOf(name.charAt(i)) >= 0) {
            throw new IllegalArgumentException("attachment filename must be a safe single filename");
        }
        String stem = name.split("\\.", 2)[0].toUpperCase(Locale.ROOT);
        if (stem.matches("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]")) throw new IllegalArgumentException("reserved attachment filename");
        return name;
    }
    private static String normalizeMediaType(String value) {
        String type = value == null || value.isBlank() ? "application/octet-stream" : value.toLowerCase(Locale.ROOT);
        if (type.length() > 127 || !type.matches("[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*")) {
            throw new IllegalArgumentException("invalid attachment media type");
        }
        return type;
    }
    private static void identity(String value) {
        if (value == null || value.isBlank() || value.length() > 160) throw new IllegalArgumentException("invalid attachment identity");
        for (int i = 0; i < value.length(); i++) if (Character.isISOControl(value.charAt(i)) || "/\\?#%".indexOf(value.charAt(i)) >= 0) {
            throw new IllegalArgumentException("invalid attachment identity");
        }
    }
    private static void positiveRevision(Long revision) { if (revision != null && revision < 1) throw new IllegalArgumentException("revision must be positive"); }
    private static String hash(byte[] bytes) {
        try { return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }
    private static void execute(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) { bind(s, values); s.executeUpdate(); }
    }
    private static void bind(PreparedStatement s, Object... values) throws SQLException { for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]); }
    private record AttachmentLink(String itemId, String attachmentId) { }
    @FunctionalInterface private interface ReadWork<T> { T run(Connection c) throws SQLException; }
}
