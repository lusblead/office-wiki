package wiki.service.semantic;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import wiki.service.semantic.SemanticIndex.Key;
import wiki.service.semantic.SemanticIndex.Match;
import wiki.windows.WindowsAcl;

/** One private, disposable cache. The canonical file is only stat'ed, never opened here. */
final class SemanticCache {
    private final Path file;
    private volatile String activeBinding;

    SemanticCache(Path root) {
        file = root.resolve("data/semantic/derived.sqlite");
    }

    private void checkPath() throws IOException {
        for (Path p = file; p != null; p = p.getParent()) {
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) WindowsAcl.rejectReparsePoint(p);
        }
    }

    Connection open(boolean reset) throws IOException, SQLException {
        checkPath();
        if (Files.notExists(file.getParent())) {
            Files.createDirectory(file.getParent());
            WindowsAcl.restrictToCurrentUserAndSystem(file.getParent());
        }
        var attrs = Files.readAttributes(file.getParent().getParent().resolve("shared-wiki.db"),
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String binding = MarkdownChunks.hash("schema-1|" + attrs.fileKey() + "|" + attrs.creationTime()
                + "|" + LocalEncoder.PROFILE);
        try {
            return initialize(binding, reset);
        } catch (SQLException corrupt) {
            // A manually requested rebuild must also work if SQLite cannot read its header.
            // Never move a merely busy/locked file or any part of the canonical store.
            if (!reset || (corrupt.getErrorCode() != 11 && corrupt.getErrorCode() != 26)) throw corrupt;
            String quarantine = "invalid-" + UUID.randomUUID();
            for (String suffix : List.of("-journal", "-wal", "-shm", "")) {
                Path part = file.resolveSibling(file.getFileName() + suffix);
                if (Files.exists(part, LinkOption.NOFOLLOW_LINKS)) {
                    WindowsAcl.rejectReparsePoint(part);
                    Files.move(part, file.resolveSibling(quarantine + suffix));
                }
            }
            return initialize(binding, true);
        }
    }

    private Connection initialize(String binding, boolean reset) throws SQLException {
        Connection db = DriverManager.getConnection("jdbc:sqlite:" + file);
        try {
            try (var s = db.createStatement()) {
                s.execute("PRAGMA foreign_keys=ON");
                s.execute("PRAGMA busy_timeout=2000");
                s.execute("CREATE TABLE IF NOT EXISTS binding(id INTEGER PRIMARY KEY, version TEXT NOT NULL)");
                s.execute("""
                        CREATE TABLE IF NOT EXISTS vectors(
                          ns TEXT, hash TEXT, bytes BLOB NOT NULL CHECK(length(bytes)=2048),
                          touched INTEGER NOT NULL, PRIMARY KEY(ns,hash)) WITHOUT ROWID
                        """);
                s.execute("""
                        CREATE TABLE IF NOT EXISTS blocks(
                          ns TEXT, item TEXT, ref TEXT, rev INTEGER, digest TEXT, ord INTEGER,
                          start INTEGER, end INTEGER, hash TEXT,
                          PRIMARY KEY(ns,item,ord), FOREIGN KEY(ns,hash) REFERENCES vectors(ns,hash)) WITHOUT ROWID
                        """);
                s.execute("CREATE INDEX IF NOT EXISTS by_vector ON blocks(ns,hash)");
                try (var rs = s.executeQuery("SELECT version FROM binding WHERE id=1")) {
                    if (!rs.next() || !binding.equals(rs.getString(1))) reset = true;
                }
            }
            if (reset) transaction(db, () -> {
                try (var clear = db.createStatement(); var stmt = db.prepareStatement("INSERT OR REPLACE INTO binding VALUES(1,?)")) {
                    clear.executeUpdate("DELETE FROM blocks");
                    clear.executeUpdate("DELETE FROM vectors");
                    stmt.setString(1, binding);
                    stmt.executeUpdate();
                }
            });
            activeBinding = binding;
            return db;
        } catch (SQLException | RuntimeException failure) {
            db.close();
            throw failure;
        }
    }

    @FunctionalInterface private interface Work { void run() throws SQLException; }
    private static void transaction(Connection db, Work work) throws SQLException {
        db.setAutoCommit(false);
        try {
            work.run();
            db.commit();
        } catch (SQLException | RuntimeException error) {
            db.rollback();
            throw error;
        } finally {
            db.setAutoCommit(true);
        }
    }

    static Set<Key> reconcile(Connection db, Set<Key> current) throws SQLException {
        Set<Key> ready = new HashSet<>();
        Set<Key> obsolete = new HashSet<>();
        try (var s = db.createStatement();
             var r = s.executeQuery("SELECT ns,item,ref,rev,digest FROM blocks WHERE ord=0")) {
            while (r.next()) {
                var k = new Key(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getString(5));
                (current.contains(k) ? ready : obsolete).add(k);
            }
        }
        if (!obsolete.isEmpty()) transaction(db, () -> {
            // Give recently removed passages a short reuse window for revert.
            try (var touch = db.prepareStatement("""
                    UPDATE vectors SET touched=unixepoch()
                    WHERE ns=? AND hash IN (SELECT hash FROM blocks WHERE ns=? AND item=?)
                    """);
                 var drop = db.prepareStatement("DELETE FROM blocks WHERE ns=? AND item=?")) {
                for (Key k : obsolete) {
                    touch.setString(1,k.namespace()); touch.setString(2,k.namespace()); touch.setString(3,k.itemId());
                    touch.executeUpdate();
                    drop.setString(1,k.namespace()); drop.setString(2,k.itemId()); drop.executeUpdate();
                }
            }
        });
        try (var s = db.createStatement()) {
            s.executeUpdate("""
                    DELETE FROM vectors WHERE touched < unixepoch()-86400 AND NOT EXISTS
                       (SELECT 1 FROM blocks WHERE blocks.ns=vectors.ns AND blocks.hash=vectors.hash)
                    """);
        }
        return ready;
    }

    static Set<String> missing(Connection db, String namespace, List<MarkdownChunks.Chunk> chunks) throws SQLException {
        var hashes = new HashSet<String>();
        try (var s = db.prepareStatement("SELECT 1 FROM vectors WHERE ns=? AND hash=?")) {
            s.setString(1,namespace);
            for (var chunk : chunks) {
                s.setString(2,chunk.hash());
                try (var r = s.executeQuery()) {
                    if (!r.next()) hashes.add(chunk.hash());
                }
            }
        }
        return hashes;
    }

    static void store(Connection db, String namespace, List<MarkdownChunks.Chunk> chunks,
                      List<float[]> vectors) throws SQLException {
        if (vectors.size() != chunks.size()) throw new IllegalStateException("INVALID_VECTOR_COUNT");
        transaction(db, () -> {
            try (var s = db.prepareStatement("INSERT INTO vectors VALUES(?,?,?,unixepoch())")) {
                for (int i=0; i<chunks.size(); i++) {
                    float[] vector = vectors.get(i);
                    validate(vector);
                    var bytes = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN);
                    bytes.asFloatBuffer().put(vector);
                    s.setString(1,namespace); s.setString(2,chunks.get(i).hash()); s.setBytes(3,bytes.array());
                    s.addBatch();
                }
                s.executeBatch();
            }
        });
    }

    static void publish(Connection db, Key key, List<MarkdownChunks.Chunk> chunks) throws SQLException {
        transaction(db, () -> {
            try (var s = db.prepareStatement("INSERT INTO blocks VALUES(?,?,?,?,?,?,?,?,?)")) {
                int ordinal=0;
                for (var chunk : chunks) {
                    bindKey(s,key);
                    s.setInt(6,ordinal++); s.setInt(7,chunk.start()); s.setInt(8,chunk.end()); s.setString(9,chunk.hash());
                    s.addBatch();
                }
                s.executeBatch();
            }
        });
    }

    private static void bindKey(PreparedStatement s, Key key) throws SQLException {
        s.setString(1,key.namespace()); s.setString(2,key.itemId()); s.setString(3,key.revisionId());
        s.setLong(4,key.revision()); s.setString(5,key.contentHash());
    }

    private static void validate(float[] vector) {
        double norm = 0;
        for (float f : vector) norm += (double) f * f;
        if (vector.length != 512 || !Double.isFinite(norm) || Math.abs(norm-1) > .002)
            throw new IllegalStateException("INVALID_VECTOR");
    }

    Map<Key,Match> score(float[] query, Set<Key> allowed) throws SQLException, IOException {
        validate(query);
        checkPath();
        Map<Key,Match> result = new HashMap<>();
        try (Connection reader = DriverManager.getConnection("jdbc:sqlite:" + file.toUri() + "?mode=ro")) {
            reader.setAutoCommit(false);
            try (var probe = reader.createStatement();
                 var binding = probe.executeQuery("SELECT version FROM binding WHERE id=1")) {
                if (!binding.next() || !binding.getString(1).equals(activeBinding))
                    throw new SQLException("Index generation changed");
            }
            try (var s = reader.prepareStatement("""
                    SELECT b.start,b.end,v.bytes FROM blocks b
                    JOIN vectors v ON v.ns=b.ns AND v.hash=b.hash
                    WHERE b.ns=? AND b.item=? AND b.ref=? AND b.rev=? AND b.digest=? ORDER BY b.ord
                    """)) {
                float[] vector = new float[512];
                for (var k : allowed) {
                    bindKey(s,k);
                    try (ResultSet rs = s.executeQuery()) {
                        Match best = null;
                        while (rs.next()) {
                            ByteBuffer.wrap(rs.getBytes(3)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vector);
                            validate(vector);
                            double score = 0;
                            for (int i = 0; i < vector.length; i++) score += (double) query[i] * vector[i];
                            if (best == null || score > best.cosine()) best = new Match(score,rs.getInt(1),rs.getInt(2));
                        }
                        if (best != null) result.put(k,best);
                    }
                }
            }
        }
        return result;
    }
}
