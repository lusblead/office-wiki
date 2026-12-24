package wiki.storage.sqlite;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.Function;
import wiki.storage.sqlite.HumanPageRepository.Scope;
import wiki.storage.sqlite.SearchRepository.SearchQuery;

/** Page visibility is always projected from the canonical DB, never the embedding cache. */
public final class HybridCatalog {
    private final SqliteWikiStore store;
    public HybridCatalog(SqliteWikiStore store) { this.store = Objects.requireNonNull(store); }

    public record View(Scope owner, String vault, SearchQuery agent, long commit) {
        public static View current(Scope scope) { return new View(scope, scope.vaultId(), null, -1); }
        public static View snapshot(String vault, SearchQuery query, long commit) {
            return new View(null, vault, Objects.requireNonNull(query), commit);
        }
    }
    public record Row(String namespace, String itemId, String revisionId, long revision, String hash,
                      String canonicalKey, String locale, String etag, String updatedAt, String title, String body) {
        public Row withoutBody() {
            return new Row(namespace,itemId,revisionId,revision,hash,canonicalKey,locale,etag,updatedAt,title,null);
        }
    }

    public List<Row> heads(View view) { return select(view, Set.of(), null); }
    public List<Row> ownerLiteral(Scope owner, String literal) {
        return select(View.current(owner), Set.of(), literal);
    }
    public List<Row> documents(View view) { return select(view, null, null); }
    public List<Row> read(View view, Set<String> ids) {
        return ids.isEmpty() ? List.of() : select(view, ids, null);
    }
    public <T> List<T> project(View view, Set<String> ids, Function<Row,T> mapper) {
        return ids.isEmpty() ? List.of() : select(view, ids, null, mapper, false);
    }
    public <T> List<T> literalHits(View view, String query, Function<Row,T> mapper) {
        return select(view, null, view.owner() == null ? null : query, mapper, false);
    }
    public <T> T checkBeforeReturn(Supplier<T> action) {
        try (var permit = store.acquireWriter()) { return action.get(); }
    }

    // A null selection reads the full text for lexical scoring. An empty selection
    // is the lightweight ID/revision projection used by the incremental worker.
    private List<Row> select(View view, Set<String> ids, String literal) {
        return select(view, ids, literal, Function.identity(), true);
    }

    private <T> List<T> select(View view, Set<String> ids, String literal, Function<Row,T> mapper, boolean retainText) {
        boolean bodies = ids == null || !ids.isEmpty();
        var sql = new StringBuilder("SELECT i.namespace_id,i.item_id,r.revision_id,r.revision,r.content_hash,"
                + "i.canonical_key,i.locale,h.head_etag,r.created_at");
        if (bodies) sql.append(",json_extract(p.payload_json,'$.title'),").append(HumanPageRepository.BODY_SQL);
        sql.append(HumanPageRepository.FROM).append(" WHERE ");
        List<Object> args = new ArrayList<>();
        if (view.owner() != null) {
            var scope = view.owner();
            sql.append(HumanPageRepository.SCOPE).append(" AND h.valid_to_commit_seq IS NULL");
            Collections.addAll(args, scope.vaultId(), scope.namespaceId(), scope.ownerSubject());
        } else {
            SearchQuery q = view.agent();
            if (q.allowedNamespaces().isEmpty() || (!q.kinds().isEmpty() && !q.kinds().contains("PAGE"))) return List.of();
            sql.append("v.vault_id=? AND v.lifecycle='ACTIVE' AND n.lifecycle='ACTIVE' AND h.branch='main' ")
                    .append("AND i.kind='PAGE' AND r.kind='PAGE' AND r.lifecycle NOT IN ('RETRACTED','TOMBSTONED') AND ")
                    .append(SearchRepository.visibleRevision("i","h","r",placeholders(q.allowedNamespaces().size())));
            args.add(view.vault()); args.addAll(q.allowedNamespaces());
            for (int j = 0; j < 4; j++) args.add(view.commit());
            if (!q.reviewStatuses().isEmpty()) {
                sql.append(" AND r.review_status IN (").append(placeholders(q.reviewStatuses().size())).append(")");
                args.addAll(q.reviewStatuses());
            }
        }
        if (ids != null && !ids.isEmpty()) {
            sql.append(" AND i.item_id IN (").append(placeholders(ids.size())).append(")");
            args.addAll(ids);
        }
        if (literal != null) {
            sql.append(" AND ").append(HumanPageRepository.LITERAL);
            String pattern = HumanPageRepository.pattern(literal);
            Collections.addAll(args, pattern, pattern, pattern);
        }
        sql.append(" ORDER BY h.commit_seq DESC,i.item_id");
        try (var c = store.serviceConnection()) {
            c.setAutoCommit(false);
            if (view.owner() != null) HumanPageRepository.requireScope(c, view.owner());
            List<T> found = new ArrayList<>();
            try (var s = c.prepareStatement(sql.toString())) {
                for (int i = 0; i < args.size(); i++) s.setObject(i+1,args.get(i));
                try (var r = s.executeQuery()) {
                    long chars = 0;
                    while (r.next()) {
                        String title = bodies ? r.getString(10) : null;
                        String body = bodies ? r.getString(11) : null;
                        if (bodies && (title == null || body == null)) continue;
                        // Bound the transient term-scoring input under the bundled VM's heap budget.
                        if (retainText && ids == null && (chars += title.length() + body.length()) > 16_000_000)
                            throw new CorpusLimit();
                        Row row = new Row(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),
                                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),title,body);
                        T value = mapper.apply(row);
                        if (value != null) found.add(value);
                    }
                }
            }
            c.commit();
            return found;
        } catch (SQLException failure) { throw new StoreNotReadyException("canonical projection unavailable",failure); }
    }

    public static final class CorpusLimit extends RuntimeException {}
    private static String placeholders(int count) { return String.join(",",Collections.nCopies(count,"?")); }
}
