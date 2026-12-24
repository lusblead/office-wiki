import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import wiki.core.ids.SnapshotId;
import wiki.core.model.*;
import wiki.http.application.ApiException;
import wiki.service.semantic.OfficeSearch;
import wiki.storage.sqlite.*;
import wiki.storage.sqlite.HybridCatalog.View;

/** Offline service-level regression. Pass a scratch directory, never a live wiki DB. */
public class HybridVisibilityTest {
    static final String VAULT = "test-vault", USER = "human:test-owner", TERM = "报销材料";
    static final ObjectMapper JSON = new ObjectMapper();

    static void expect(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    static void rejected(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Expected stale or foreign cursor to fail");
        } catch (ApiException e) {
            expect("CURSOR_INVALID".equals(e.code()), "Unexpected error: " + e.code());
        }
    }

    static String hash(String data) throws Exception {
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(data.getBytes(StandardCharsets.UTF_8)));
    }

    static RevisionRef page(CanonicalRepository db, String ns, String id, int version,
                            CanonicalRepository.SourceRef... sources) throws Exception {
        if (version == 1) db.createItem(id, ns, "PAGE", "page/" + id, "zh-CN");
        String payload = JSON.writeValueAsString(Map.of("title", TERM + id, "body", TERM + version));
        var ref = new RevisionRef(RevisionKind.PAGE, id, version, hash(payload));
        db.addRevision(new CanonicalRepository.RevisionDraft(ref, id, ns, payload,
                USER, "ACTIVE", "APPROVED", "INSUFFICIENT", List.of(sources)));
        expect(db.compareAndSwapHead(id, "main", version == 1 ? null : id + (version-1),
                ref, id + version), "Fixture head change");
        return ref;
    }

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory(Path.of(args[0]), "visibility-");
        var scope = new HumanPageRepository.Scope(VAULT, "ns-a", USER, "test-owner");
        try (var store = SqliteWikiStore.open(root.resolve("data/shared-wiki.db"))) {
            var db = store.canonical();
            for (String ns : List.of("ns-a", "ns-b"))
                db.ensureVaultAndNamespace(VAULT, "test-owner", ns, ns, "PERSONAL");
            db.addSourceRevision(new CanonicalRepository.SourceDraft("src", 1, hash("src"),
                    "urn:test:source", Instant.now(), USER));
            var old = page(db, "ns-a", "edited", 1);
            page(db, "ns-a", "linked", 1, new CanonicalRepository.SourceRef("src", 1));
            page(db, "ns-b", "foreign", 1);
            var snap = store.reads().createSnapshot(VAULT, new SnapshotId("snapshot-one"),
                    Snapshot.Consistency.STRONG, OfficeSearch.PROFILE, Instant.now().plusSeconds(600));
            page(db, "ns-a", "edited", 2);
            store.search().rebuildFts();
            var query = new SearchRepository.SearchQuery(TERM, snap.snapshotId(), List.of("ns-a"),
                    List.of("PAGE"), List.of(), 100, null, snap.consistency());
            var view = View.snapshot(VAULT, query, snap.commitSeq());
            var current = View.current(scope);
            var catalog = new HybridCatalog(store);
            for (var v : List.of(view, current)) {
                expect(catalog.heads(v).size() == 2, "Scoped enumeration");
                expect(catalog.read(v, Set.of("foreign")).isEmpty(), "Cross-namespace projection");
            }
            expect(catalog.read(view, Set.of("edited")).get(0).body().equals(TERM + 1), "Snapshot evidence");
            expect(catalog.read(current, Set.of("edited")).get(0).body().equals(TERM + 2), "Owner evidence");
            try {
                catalog.heads(View.current(new HumanPageRepository.Scope(VAULT, "ns-a", "human:other", "other")));
                throw new AssertionError("Wrong owner accepted");
            } catch (HumanPageRepository.ScopeDeniedException expected) { }
            try (var search = new OfficeSearch(store, scope, root, JSON, Clock.systemUTC(), false)) {
                var hits = store.search().search(query).hits();
                var first = search.agent(view, "alice", hits, () -> {}, 1, null);
                expect(first.degraded() && first.entries().size() == 1 && first.cursor() != null, "Offline paging");
                rejected(() -> search.agent(view, "bob", hits, () -> {}, 1, first.cursor()));
                var second = search.agent(view, "alice", hits, () -> {}, 1, first.cursor());
                expect(second.cursor() == null && second.entries().size() == 1 &&
                        !second.entries().get(0).row().itemId().equals(first.entries().get(0).row().itemId()), "Paging");
                // Revoke after ranking, before the final visibility check.
                rejected(() -> search.agent(view, "alice", hits,
                        () -> db.revokeSource("src", 1, "test", USER), 10, null));
                rejected(() -> search.agent(view, "alice", hits, () -> {}, 1, first.cursor()));
                for (var v : List.of(view, current))
                    expect(catalog.read(v, Set.of("linked")).isEmpty(), "Revoked source");
                db.revokeRevision(old, "test", USER);
                expect(catalog.heads(view).isEmpty(), "Revoked revision in snapshot");
                expect(catalog.heads(current).size() == 1, "Independent current revision");
                expect(search.agent(view, "alice", hits, () -> {}, 10, null).entries().isEmpty(),
                        "Stale lexical candidates exposed revoked pages");
            }
        }
        System.out.println("HybridVisibilityTest PASS");
    }
}
