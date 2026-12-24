package wiki.service.semantic;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single consumer of immutable page revisions. A wakeup is a hint, never an acknowledgement
 * of a canonical outbox event. The actual queue is the difference between visible heads and
 * atomically published page keys. This also catches head moves that allocate no new revision.
 */
public final class SemanticIndex implements AutoCloseable {
    public record Key(String namespace, String itemId, String revisionId, long revision, String contentHash) {}
    public record Text(String title, String body) {}
    public record Match(double cosine, int start, int end) {}
    public interface Source {
        List<Key> heads();
        /** Exact, still-current visible revision, or null if it no longer qualifies. */
        Text read(Key key);
    }

    private record Progress(String state, int ready, int pending, int failed, String reason) {}
    private final SemanticCache cache;
    private final LocalEncoder encoder;
    private final Source source;
    private final Thread worker = new Thread(this::run, "office-semantic-index");
    private final AtomicLong encoded = new AtomicLong(), reused = new AtomicLong();
    private volatile Progress progress = new Progress("INDEXING", 0, 0, 0, "");
    private volatile String lastSuccessAt = "";
    private volatile boolean closed, usable;
    private boolean signalled = true, retry;
    private volatile long generation;
    private long initializedGeneration;
    private final Set<Key> rejected = new HashSet<>(); // worker-owned; retry clears deterministic page failures

    public SemanticIndex(Path root, LocalEncoder encoder, Source source, boolean restored) {
        cache = new SemanticCache(root);
        this.encoder = encoder;
        this.source = source;
        if (restored) generation++;
        worker.setDaemon(true);
    }

    public void start() { worker.start(); }

    public synchronized void wake() {
        signalled = true;
        notifyAll();
    }

    public synchronized void rebuild() {
        usable = false;
        generation++;
        progress = new Progress("INDEXING", 0, 0, 0, "");
        retry();
    }

    public synchronized void retry() {
        retry = true;
        wake();
    }

    public synchronized Map<String,Object> status() {
        Progress p = progress;
        String state = signalled ? "INDEXING" : p.state();
        String reason = p.reason();
        if (!encoder.installed()) { state = "NOT_INSTALLED"; reason = "MODEL_MISSING"; }
        else if ("FAILED".equals(encoder.state())) { state = "FAILED"; reason = encoder.failure(); }
        if (closed) state = "CLOSED";
        return Map.of("semanticState", state, "modelProfile", LocalEncoder.PROFILE,
                "readyPages", p.ready(), "pendingPages", p.pending(), "failedPages", p.failed(),
                "encodedChunks", encoded.get(), "reusedChunks", reused.get(), "lastSuccessAt", lastSuccessAt,
                "degradedReason", reason, "encoderState", encoder.state());
    }

    /** Filter in SQL by full authorized revision before scoring, never score a global top-K. */
    public Map<Key,Match> score(float[] query, Set<Key> allowed) {
        long gen = generation;
        if (closed || !usable || allowed.isEmpty() || !encoder.installed()) return Map.of();
        try {
            Map<Key,Match> matches = cache.score(query, allowed);
            return gen == generation && usable && !closed ? matches : Map.of();
        } catch (IOException | SQLException | RuntimeException e) {
            usable = false;
            wake();
            throw new IllegalStateException("SEMANTIC_INDEX_UNAVAILABLE");
        }
    }

    private void run() {
        int delays = 0;
        while (!closed) {
            long gen;
            synchronized (this) {
                if (!signalled) {
                    try {
                        // Recheck metadata periodically even if a wakeup was missed.
                        wait(delays == 0 ? 15_000L : 1000L << Math.min(6, delays));
                    } catch (InterruptedException e) { return; }
                }
                if (closed) return;
                if (retry) {
                    rejected.clear();
                    encoder.retry();
                    retry = false;
                    delays = 0;
                }
                if (signalled) {
                    // Do not briefly report the previous READY value while reading fresh heads.
                    var previous = progress;
                    progress = new Progress("INDEXING", previous.ready(), previous.pending(), previous.failed(), "INDEXING");
                    signalled = false;
                }
                gen = generation;
            }
            try {
                if (!encoder.installed()) {
                    usable = false;
                    progress = new Progress("NOT_INSTALLED", 0, 0, 0, "MODEL_MISSING");
                    continue;
                }
                reconcile(gen);
                delays = 0;
            } catch (IOException | SQLException | RuntimeException e) {
                if (closed || gen != generation) continue;
                String code = encoder.failure();
                if (code == null || code.isBlank()) {
                    usable = false;
                    code = "SEMANTIC_INDEX_UNAVAILABLE";
                }
                var p = progress;
                progress = new Progress("FAILED", p.ready(), p.pending(), p.failed(), code);
                delays = Math.min(delays + 1, 6);
            }
        }
    }

    private void reconcile(long gen) throws IOException, SQLException {
        List<Key> keys = source.heads();
        if (closed || generation != gen) return;
        var current = new HashSet<>(keys);
        rejected.retainAll(current);
        try (Connection db = cache.open(initializedGeneration != gen)) {
            initializedGeneration = gen;
            var ready = SemanticCache.reconcile(db, current);
            synchronized (this) {
                if (closed || generation != gen) return;
                usable = true;
            }
            report(current.size(), ready.size());
            for (Key key : keys) {
                if (closed || generation != gen) return;
                if (ready.contains(key) || rejected.contains(key)) continue;
                Text text = source.read(key);
                if (text == null) continue;
                try {
                    var chunks = MarkdownChunks.split(text);
                    if (!encodeMissing(db, key, chunks, gen)) return;
                    if (closed || generation != gen) return;
                    // No write permit was held while parsing, looking up vectors or encoding.
                    if (source.read(key) == null) continue;
                    SemanticCache.publish(db, key, chunks);
                    ready.add(key);
                } catch (IllegalArgumentException | IllegalStateException badPage) {
                    if (!"TOO_MANY_CHUNKS".equals(badPage.getMessage())
                            && !"INPUT_TOO_LONG".equals(badPage.getMessage())) throw badPage;
                    rejected.add(key);
                }
                report(current.size(), ready.size());
            }
        }
    }

    private void report(int total, int ready) {
        int failed = rejected.size(), pending = total - ready - failed;
        String state = pending > 0 ? (ready == 0 ? "INDEXING" : "PARTIAL")
                : failed == 0 ? "READY" : (ready == 0 ? "FAILED" : "PARTIAL");
        if ("READY".equals(state)) lastSuccessAt = Instant.now().toString();
        progress = new Progress(state,ready,pending,failed,failed > 0 ? "PAGE_LIMIT" : pending > 0 ? "INDEXING" : "");
    }

    private boolean encodeMissing(Connection db, Key key, List<MarkdownChunks.Chunk> chunks, long gen)
            throws SQLException {
        var missing = SemanticCache.missing(db, key.namespace(), chunks);
        var work = new ArrayList<MarkdownChunks.Chunk>();
        for (var chunk : chunks) if (missing.remove(chunk.hash())) work.add(chunk);
        reused.addAndGet(chunks.size() - work.size());
        for (int i = 0; i < work.size(); i += 8) {
            if (closed || generation != gen) return false;
            var batch = work.subList(i, Math.min(work.size(), i + 8));
            var values = encoder.documents(batch.stream().map(MarkdownChunks.Chunk::input).toList());
            if (closed || generation != gen) return false;
            SemanticCache.store(db,key.namespace(),batch,values);
            encoded.addAndGet(batch.size());
        }
        return true;
    }

    @Override public void close() {
        closed = true;
        worker.interrupt();
        try { worker.join(5000); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
