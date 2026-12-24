package wiki.service.semantic;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import java.util.concurrent.Semaphore;
import wiki.http.application.ApiException;
import wiki.service.semantic.HybridRanker.Hit;
import wiki.service.semantic.SemanticIndex.Key;
import wiki.storage.sqlite.HumanPageRepository.Scope;
import wiki.storage.sqlite.HybridCatalog;
import wiki.storage.sqlite.HybridCatalog.Row;
import wiki.storage.sqlite.HybridCatalog.View;
import wiki.storage.sqlite.SearchRepository;
import wiki.storage.sqlite.SqliteWikiStore;
import wiki.windows.WindowsAcl;

/** Shared by the local owner and the snapshot API. A vector is never an access grant. */
public final class OfficeSearch implements AutoCloseable {
    public static final String PROFILE = "office-hybrid/1";
    private final Path root, disabled;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final HybridCatalog catalog;
    private final SearchRepository lexical;
    private final View current;
    private final Pager pager = new Pager();
    // At most two bounded full text projections under the embedded VM's 384 MiB heap.
    private final Semaphore ranking = new Semaphore(2);
    private volatile Engine engine;
    private volatile String inactive;
    private boolean restored;

    private record Engine(LocalEncoder encoder, SemanticIndex index) implements AutoCloseable {
        @Override public void close() {
            try { encoder.close(); } finally { index.close(); }
        }
    }

    public OfficeSearch(SqliteWikiStore store, Scope scope, Path root, ObjectMapper mapper,
                        Clock clock, boolean restored) {
        this.root = root;
        this.mapper = mapper;
        this.clock = clock;
        this.restored = restored;
        disabled = root.resolve("semantic.disabled");
        current = View.current(scope);
        catalog = new HybridCatalog(store);
        lexical = store.search();
        start();
    }

    private static Key key(Row row) {
        return new Key(row.namespace(), row.itemId(), row.revisionId(), row.revision(), row.hash());
    }

    private final SemanticIndex.Source source = new SemanticIndex.Source() {
        public List<Key> heads() { return catalog.heads(current).stream().map(OfficeSearch::key).toList(); }
        public SemanticIndex.Text read(Key expected) {
            for (Row row : catalog.read(current, Set.of(expected.itemId())))
                if (expected.equals(key(row))) return new SemanticIndex.Text(row.title(), row.body());
            return null;
        }
    };

    private synchronized void start() {
        if (engine != null) return;
        if (Files.exists(disabled, LinkOption.NOFOLLOW_LINKS)) { inactive = "DISABLED"; return; }
        Path component = root.resolve("semantic/bge-zh-v1");
        if (!Files.isDirectory(component, LinkOption.NOFOLLOW_LINKS)) { inactive = "NOT_INSTALLED"; return; }
        try {
            WindowsAcl.rejectReparsePoint(component.getParent());
            WindowsAcl.rejectReparsePoint(component);
            Path jar = Path.of(OfficeSearch.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            var encoder = new LocalEncoder(jar.getParent().getParent(), root, mapper);
            var index = new SemanticIndex(root, encoder, source, restored);
            index.start();
            engine = new Engine(encoder, index);
            restored = false;
        } catch (IOException | URISyntaxException | RuntimeException unavailable) {
            inactive = "FAILED"; // Optional component failures must not gate store startup.
        }
    }

    public void wake() {
        Engine e = engine;
        if (e != null) e.index().wake();
    }

    public synchronized Map<String,Object> manage(String action) throws IOException {
        switch (action) {
            case "disable" -> {
                if (!Files.exists(disabled, LinkOption.NOFOLLOW_LINKS)) Files.createFile(disabled);
                inactive = "DISABLED";
                close();
            }
            case "enable" -> {
                if (Files.exists(disabled, LinkOption.NOFOLLOW_LINKS)) {
                    WindowsAcl.rejectReparsePoint(disabled);
                    Files.delete(disabled);
                }
                start();
            }
            case "rebuild", "retry" -> {
                if (engine == null) start();
                if (engine == null) throw ApiException.validation("Install and enable the local model first");
                if (action.equals("rebuild")) engine.index().rebuild(); else engine.index().retry();
            }
            default -> throw ApiException.validation("Invalid index operation");
        }
        return status();
    }

    public Map<String,Object> status() {
        Engine e = engine;
        var state = new LinkedHashMap<String,Object>();
        if (e != null) state.putAll(e.index().status());
        else {
            state.put("semanticState", inactive);
            state.put("degradedReason", "NOT_INSTALLED".equals(inactive) ? "MODEL_MISSING" : inactive);
            state.put("readyPages", 0); state.put("pendingPages", 0); state.put("failedPages", 0);
            state.put("modelProfile", LocalEncoder.PROFILE);
        }
        state.put("fts", lexical.indexState());
        return state;
    }

    public synchronized void close() {
        Engine e = engine;
        engine = null;
        pager.clear();
        if (e != null) e.close();
    }

    public record Entry(Row row, Hit hit, String snippet, Map<String,Object> passage) {}
    public record Results(List<Entry> entries, String cursor, boolean degraded, Map<String,Object> retrieval) {}
    private record Plan(List<Hit> hits, boolean degraded, Map<String,Object> retrieval) {}

    public Results owner(String text, int offset, int limit, String cursor) {
        return run(current, text, "owner:" + current.owner().principal(), offset, limit, cursor,
                List.of(), () -> {});
    }

    public Results agent(View view, String principal, List<SearchRepository.SearchHit> literal, Runnable check, int limit, String cursor) {
        var q = view.agent();
        return run(view, q.text(), principal, 0, limit, cursor, literal, check);
    }

    private Results run(View view, String text, String identity, int offset, int limit, String cursor,
                        List<SearchRepository.SearchHit> literal, Runnable check) {
        if (limit < 1 || limit > 100 || offset < 0 || text == null || text.isBlank() || text.length() > 1000)
            throw ApiException.validation("Invalid hybrid search parameters");
        var a = view.agent();
        Binding binding = new Binding(identity, text, a == null ? null : a.snapshotId().value(),
                a == null ? List.of() : List.copyOf(a.allowedNamespaces()),
                a == null ? List.of() : List.copyOf(a.kinds()), a == null ? List.of() : List.copyOf(a.reviewStatuses()));
        Slice slice;
        if (cursor != null) {
            if (offset != 0) throw ApiException.validation("Cursor and offset cannot be combined");
            slice = pager.resume(cursor, binding);
        } else {
            Plan plan = rank(view, text, literal);
            slice = new Slice(binding, plan, Math.min(offset,plan.hits().size()), clock.instant().plusSeconds(300));
        }
        int end = Math.min(slice.offset() + limit, slice.plan().hits().size());
        List<Hit> window = slice.plan().hits().subList(slice.offset(), end);
        // Project evidence from canonical rows outside the writer permit. Only the
        // immutable IDs and current revocations must be checked under it.
        Map<Key,Hit> selected = new HashMap<>();
        for (Hit hit : window) selected.put(hit.key(),hit);
        Map<Key,Entry> projected = new HashMap<>();
        var ids = window.stream().map(h -> h.key().itemId()).collect(Collectors.toSet());
        for (Entry value : catalog.project(view, ids, row -> {
            Hit hit = selected.get(key(row));
            return hit == null ? null : evidence(row,hit,text);
        })) projected.put(value.hit().key(),value);
        List<Entry> entries = catalog.checkBeforeReturn(() -> {
            check.run();
            Set<Key> visible = catalog.heads(view).stream().map(OfficeSearch::key).collect(Collectors.toSet());
            for (Hit hit : slice.plan().hits()) if (!visible.contains(hit.key())) throw ApiException.cursorInvalid();
            if (projected.size() != window.size()) throw ApiException.cursorInvalid();
            return window.stream().map(h -> projected.get(h.key())).toList();
        });
        String next = end < slice.plan().hits().size()
                ? pager.save(new Slice(binding, slice.plan(), end, slice.expires())) : null;
        return new Results(entries, next, slice.plan().degraded(), slice.plan().retrieval());
    }

    private Plan rank(View view, String query, List<SearchRepository.SearchHit> original) {
        Engine e = engine;
        Map<Key,Hit> literal = new LinkedHashMap<>();
        for (var hit : original) {
            if (!"PAGE".equals(hit.itemKind())) continue;
            var ref = hit.ref();
            Key k = new Key(hit.namespaceId(), hit.itemId(), ref.id(), ref.revision(), ref.contentHash());
            literal.put(k, new Hit(k,3L - hit.rank(),hit.matchReasons(),-1,-1));
        }
        boolean exact = HybridRanker.literalOnly(query);
        String state = e == null ? inactive : (String)e.index().status().get("semanticState");
        String reason = state;
        if (exact) {
            // Never require a healthy model for an ID. Stream candidates and keep every
            // exact match, even when a common one-character term exceeds the RRF window.
            var hits = catalog.literalHits(view, query.strip(), row -> {
                Key k = key(row);
                if (view.agent() != null && !literal.containsKey(k)) return null;
                return HybridRanker.literalHit(query,new HybridRanker.Page(k,row.canonicalKey(),
                        row.title(),row.body(),literal.containsKey(k) ? literal.get(k).reasons() : List.of()));
            });
            hits.sort(Comparator.comparingLong(Hit::score).reversed());
            boolean degraded = e == null || "NOT_INSTALLED".equals(state) || "FAILED".equals(state);
            return new Plan(hits, degraded, details("lexical",state,
                    degraded ? ("NOT_INSTALLED".equals(state) ? "MODEL_MISSING" : state) : "", 0));
        }
        if (e != null && !state.equals("NOT_INSTALLED") && ranking.tryAcquire()) {
            try {
                float[] vector;
                try { vector = e.encoder().query(query); }
                catch (IllegalStateException unavailable) { throw new DenseUnavailable(unavailable); }
                var documents = new ArrayList<HybridRanker.Page>();
                Set<Key> allowed = new HashSet<>();
                for (Row r : catalog.documents(view)) {
                    Key k = key(r);
                    allowed.add(k);
                    documents.add(new HybridRanker.Page(k,r.canonicalKey(),r.title(),r.body(),
                            literal.containsKey(k) ? literal.get(k).reasons() : List.of()));
                }
                Map<Key,SemanticIndex.Match> scores;
                try { scores = e.index().score(vector, allowed); }
                catch (IllegalStateException unavailable) { throw new DenseUnavailable(unavailable); }
                if (engine == e && (!scores.isEmpty() || allowed.isEmpty())) {
                    int missing = allowed.size() - scores.size();
                    return new Plan(HybridRanker.rank(query, documents, scores), missing > 0,
                            details("hybrid",missing > 0 ? "PARTIAL" : "READY",
                                    missing > 0 ? "INDEX_PARTIAL" : "", missing));
                }
                reason = "INDEX_PENDING";
            } catch (HybridCatalog.CorpusLimit tooLarge) {
                reason = "SEMANTIC_INPUT_LIMIT";
            } catch (DenseUnavailable failure) {
                String code = failure.getMessage();
                reason = code != null && code.matches("[A-Z][A-Z0-9_]{1,79}") ? code : "MODEL_UNAVAILABLE";
            } finally { ranking.release(); }
            state = engine == null ? inactive : (String)e.index().status().get("semanticState");
        } else if ("NOT_INSTALLED".equals(state)) reason = "MODEL_MISSING";
        else if (e != null) reason = "HYBRID_BUSY";

        // Retain the legacy literal order and the original read boundary during degraded operation.
        var hits = new ArrayList<Hit>();
        if (view.owner() != null) {
            for (Row row : catalog.ownerLiteral(view.owner(),query))
                hits.add(new Hit(key(row), 1L, List.of("FULL_TEXT"), -1,-1));
        } else {
            Set<Key> visible = catalog.heads(view).stream().map(OfficeSearch::key).collect(Collectors.toSet());
            for (Hit hit : literal.values()) if (visible.contains(hit.key())) hits.add(hit);
        }
        int missing = e == null || view.owner() == null ? 0 : (int)e.index().status().get("pendingPages");
        return new Plan(hits, true, details("lexical",state,reason,missing));
    }

    private static final class DenseUnavailable extends RuntimeException {
        DenseUnavailable(IllegalStateException cause) { super(cause.getMessage(), cause); }
    }

    private static Map<String,Object> details(String effective,String state,String reason,int pending) {
        return Map.of("requestedMode","hybrid","effectiveMode",effective,"semanticState",state,
                "degradedReason",reason,"pendingPages",pending,"modelProfile",LocalEncoder.PROFILE);
    }

    private static Entry evidence(Row row, Hit hit, String query) {
        String value = row.body();
        int start = hit.start(), end = hit.end();
        String field = "body";
        if (start < 0 || end <= start || end > value.length()) {
            start = value.indexOf(query);
            if (start < 0) { value = row.title(); field = "title"; start = 0; end = value.length(); }
            else end = start + query.length();
        }
        int a = Math.max(0, start - 40);
        int b = Math.min(value.length(), Math.min(a + 240, end + 60));
        if (a > 0 && Character.isLowSurrogate(value.charAt(a))) a--;
        if (b < value.length() && Character.isLowSurrogate(value.charAt(b))) b++;
        return new Entry(row.withoutBody(),hit,value.substring(a,b),Map.of("field",field,"startUtf16",a,"endUtf16",b));
    }

    private record Binding(String identity,String query,String snapshot,List<String> namespaces,
                           List<String> kinds,List<String> reviews) {}
    private record Slice(Binding binding,Plan plan,int offset,Instant expires) {}
    // Opaque bounded handles. Keep only ranked references and offsets; re-read text on every page.
    private final class Pager {
        private final LinkedHashMap<String,Slice> pages = new LinkedHashMap<>();
        synchronized Slice resume(String token, Binding expected) {
            Slice slice = pages.get(token);
            if (slice == null || !slice.binding().equals(expected) || !slice.expires().isAfter(clock.instant()))
                throw ApiException.cursorInvalid();
            return slice;
        }
        synchronized String save(Slice slice) {
            pages.values().removeIf(v -> !v.expires().isAfter(clock.instant()));
            int references = slice.plan().hits().size();
            for (Slice existing : pages.values()) references += existing.plan().hits().size();
            while (!pages.isEmpty() && (pages.size() >= 128 || references > 65536)) {
                references -= pages.remove(pages.keySet().iterator().next()).plan().hits().size();
            }
            String token = UUID.randomUUID().toString();
            pages.put(token, slice);
            return token;
        }
        synchronized void clear() { pages.clear(); }
    }
}
