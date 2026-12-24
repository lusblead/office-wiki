package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import wiki.core.ids.SnapshotId;
import wiki.core.model.RevisionKind;
import wiki.core.model.RevisionRef;
import wiki.core.model.Snapshot;

/**
 * S3 lexical retrieval.  Every result is resolved through the snapshot head and current
 * revocation predicates after an FTS namespace-scoped candidate query.  There is deliberately
 * no LIKE fallback: an unavailable or lagging index is an explicit protocol condition.
 */
public final class SearchRepository {
    private static final String PROFILE = "lexical-relational/1";
    private final SqliteWikiStore store;
    private final Clock clock;

    SearchRepository(SqliteWikiStore store, Clock clock) { this.store = store; this.clock = clock; }

    /** Service-side scoring runs inside the same canonical visibility boundary; never call a provider here. */
    public <T> T withSearchView(SearchQuery query, java.util.function.Function<SearchView, T> materialize) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            Snapshot snapshot = snapshot(c, query.snapshotId());
            validateSnapshot(snapshot, query.consistency());
            IndexState index = indexState(c);
            if (!index.available()) throw new SearchIndexDegradedException("LEXICAL_DEGRADED");
            long lag = Math.max(0, snapshot.commitSeq() - index.indexedThroughCommitSeq());
            if (query.consistency() == Snapshot.Consistency.STRONG && lag > 0) throw new SearchIndexDegradedException("INDEX_BEHIND");
            Map<String, SearchHit> merged = new LinkedHashMap<>();
            if (!query.allowedNamespaces().isEmpty()) {
                exactHits(c, query, snapshot, merged);
                ftsHits(c, query, snapshot, merged);
            }
            List<SearchHit> lexical = new ArrayList<>(merged.values());
            lexical.sort(hitOrder());
            return materialize.apply(new SearchView(List.copyOf(lexical), semanticPages(c, query.allowedNamespaces(),
                    query.kinds(), query.reviewStatuses(), snapshot.commitSeq()), index, lag));
        } catch (SQLException failure) { throw new StoreNotReadyException("search view unavailable", failure); }
    }

    /** Private index maintenance reads current Page heads only; no canonical write or snapshot creation. */
    public List<SemanticPage> currentSemanticPages(Collection<String> namespaces) {
        return withCurrentSemanticPages(namespaces,java.util.function.Function.identity());
    }

    /** Source directory materialization shares the canonical current-revocation boundary. */
    public <T> T withCurrentSemanticPages(Collection<String> namespaces,java.util.function.Function<List<SemanticPage>,T> materialize) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            return materialize.apply(semanticPages(c, namespaces, List.of(), List.of(), SqliteWikiStore.currentCommit(c)));
        } catch (SQLException failure) { throw new StoreNotReadyException("index source unavailable", failure); }
    }

    private List<SemanticPage> semanticPages(Connection c, Collection<String> namespaces, Collection<String> kinds,
                                              Collection<String> reviews, long commit) throws SQLException {
        if (namespaces.isEmpty()) return List.of();
        String sql = hitSelect() + ",p.payload_json,m.vault_key,m.relative_path,m.source_hash,m.body_hash,m.state,m.extraction_status,(m.head_etag=h.head_etag) FROM heads h JOIN knowledge_items i ON i.item_id=h.item_id "
                + "JOIN revision_records rr ON rr.kind=h.revision_kind AND rr.revision_id=h.revision_id AND rr.revision=h.revision "
                + "JOIN page_revisions p ON rr.kind='PAGE' AND p.page_id=rr.revision_id AND p.revision=rr.revision "
                + "LEFT JOIN source_mirrors m ON m.item_id=i.item_id AND m.namespace_id=i.namespace_id "
                + "WHERE h.branch='main' AND " + visibleRevision("i", "h", "rr", placeholders(namespaces.size()))
                + (kinds.isEmpty() ? "" : " AND i.kind IN (" + placeholders(kinds.size()) + ")")
                + (reviews.isEmpty() ? "" : " AND rr.review_status IN (" + placeholders(reviews.size()) + ")")
                + " ORDER BY i.item_id,h.revision_id,h.revision";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int n = 1;
            for (String ns : namespaces) ps.setString(n++, ns);
            for (int i = 0; i < 4; i++) ps.setLong(n++, commit);
            for (String kind : kinds) ps.setString(n++, kind);
            for (String review : reviews) ps.setString(n++, review);
            List<SemanticPage> pages = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) pages.add(new SemanticPage(hit(rs, 2, "SEMANTIC"), rs.getString(10), rs.getString(11)==null?null:new MirrorSource(rs.getString(11),rs.getString(12),rs.getString(13),rs.getString(14),rs.getString(15),rs.getString(16),rs.getBoolean(17))));
            }
            return List.copyOf(pages);
        }
    }

    public record MirrorSource(String vaultId,String relativePath,String sourceHash,String bodyHash,String state,String extractionStatus,boolean exactHead) { }
    public record SemanticPage(SearchHit hit, String payloadJson, MirrorSource source) {
        public SemanticPage(SearchHit hit,String payloadJson) { this(hit,payloadJson,null); }
    }
    public record SearchView(List<SearchHit> lexical, List<SemanticPage> pages, IndexState index, long lag) { }

    /** Owner-only canonical substring projection: no FTS watermark is needed to read this exact snapshot.
     * Agent STRONG search continues to use withSearchView and its mandatory watermark gate.
     */
    public <T> T withOwnerPageView(SearchQuery query, java.util.function.Function<SearchView,T> materialize) {
        try(SqliteWikiStore.WriterPermit ignored=store.acquireWriter();Connection c=store.serviceConnection()) {
            Snapshot snapshot=snapshot(c,query.snapshotId());validateSnapshot(snapshot,query.consistency());
            IndexState index=indexState(c);
            return materialize.apply(new SearchView(List.of(),semanticPages(c,query.allowedNamespaces(),query.kinds(),query.reviewStatuses(),snapshot.commitSeq()),
                    index,Math.max(0,snapshot.commitSeq()-index.indexedThroughCommitSeq())));
        }catch(SQLException failure){throw new StoreNotReadyException("owner canonical search unavailable",failure);}
    }

    public SearchResponse search(SearchQuery query) {
        Objects.requireNonNull(query, "query");
        if (query.allowedNamespaces().isEmpty()) return new SearchResponse(List.of(), indexState(), 0);
        // The writer permit intentionally spans snapshot lookup, current-revocation filtering and
        // result materialisation.  SQLite connections are short lived, but no service-owned write
        // can otherwise interleave exact and FTS queries and return a mixed authorization view.
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection connection = store.serviceConnection()) {
            Snapshot snapshot = snapshot(connection, query.snapshotId());
            validateSnapshot(snapshot, query.consistency());
            IndexState index = indexState(connection);
            if (!index.available()) throw new SearchIndexDegradedException("LEXICAL_DEGRADED");
            long lag = Math.max(0, snapshot.commitSeq() - index.indexedThroughCommitSeq());
            if (query.consistency() == Snapshot.Consistency.STRONG && lag > 0) throw new SearchIndexDegradedException("INDEX_BEHIND");

            Map<String, SearchHit> merged = new LinkedHashMap<>();
            exactHits(connection, query, snapshot, merged);
            ftsHits(connection, query, snapshot, merged);
            List<SearchHit> ordered = new ArrayList<>(merged.values());
            ordered.sort(hitOrder());
            Cursor cursor = Cursor.parse(query.cursor());
            if (cursor != null) ordered.removeIf(hit -> hitCursor(hit).compareTo(cursor.value()) <= 0);
            boolean hasMore = ordered.size() > query.limit();
            if (hasMore) ordered = new ArrayList<>(ordered.subList(0, query.limit()));
            String nextCursor = hasMore ? Cursor.encode(hitCursor(ordered.get(ordered.size() - 1))) : null;
            return new SearchResponse(List.copyOf(ordered), index, lag, nextCursor, hasMore);
        } catch (SQLException failure) {
            if (failure.getMessage() != null && failure.getMessage().contains("fts_documents")) throw new SearchIndexDegradedException("LEXICAL_DEGRADED: " + failure.getMessage());
            throw new StoreNotReadyException("lexical retrieval failed", failure);
        }
    }

    /** Backlinks and forward traversal use the same snapshot and current revocation filtering. */
    public TraversalResult traverse(TraversalQuery query) {
        Objects.requireNonNull(query, "query");
        if (query.maxDepth() < 0 || query.maxDepth() > 2) throw new IllegalArgumentException("maxDepth must be 0..2");
        if (query.allowedNamespaces().isEmpty()) return new TraversalResult(List.of(), List.of());
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection connection = store.serviceConnection()) {
            Snapshot snapshot = snapshot(connection, query.snapshotId());
            validateSnapshot(snapshot, snapshot.consistency());
            long commit = snapshot.commitSeq();
            String startItemId = query.startRef() == null ? query.startItemId()
                    : visibleStartItem(connection, query.startRef(), query.allowedNamespaces(), commit);
            if (startItemId == null || visibleHead(connection, startItemId, query.allowedNamespaces(), commit) == null) {
                throw new IllegalArgumentException("start item is unavailable");
            }
            Set<String> visited = new HashSet<>(); visited.add(startItemId);
            ArrayDeque<Node> queue = new ArrayDeque<>(); queue.add(new Node(startItemId, 0, List.of()));
            List<RelationPath> paths = new ArrayList<>();
            List<RevisionRef> backlinks = new ArrayList<>();
            while (!queue.isEmpty()) {
                Node node = queue.removeFirst();
                if (node.depth() >= query.maxDepth()) continue;
                for (Edge edge : visibleEdges(connection, node.itemId(), query.direction(), query.allowedNamespaces(), query.relationTypes(), commit)) {
                    String next = edge.fromItemId().equals(node.itemId()) ? edge.toItemId() : edge.fromItemId();
                    List<RelationStep> path = new ArrayList<>(node.path()); path.add(new RelationStep(edge.fromItemId(), edge.relationType(), edge.toItemId(), edge.ref(), edge.fromRef(), edge.toRef()));
                    paths.add(new RelationPath(next, List.copyOf(path)));
                    if (query.direction() == Direction.BACKLINKS) backlinks.add(edge.ref());
                    if (visited.add(next)) queue.addLast(new Node(next, node.depth() + 1, List.copyOf(path)));
                }
            }
            paths.sort(Comparator.comparing(RelationPath::targetItemId).thenComparing(p -> p.steps().toString()));
            backlinks.sort(Comparator.comparing(RevisionRef::id).thenComparingLong(RevisionRef::revision));
            Cursor cursor = Cursor.parse(query.cursor());
            if (cursor != null) paths.removeIf(path -> pathCursor(path).compareTo(cursor.value()) <= 0);
            boolean hasMore = paths.size() > query.pageSize();
            if (hasMore) paths = new ArrayList<>(paths.subList(0, query.pageSize()));
            String nextCursor = hasMore ? Cursor.encode(pathCursor(paths.get(paths.size() - 1))) : null;
            return new TraversalResult(List.copyOf(paths), List.copyOf(backlinks), nextCursor, hasMore);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("relation traversal failed", failure);
        }
    }

    private String visibleStartItem(Connection connection, RevisionRef ref, Collection<String> namespaces, long commit) throws SQLException {
        String in = placeholders(namespaces.size());
        String sql = "SELECT rr.item_id FROM revision_records rr JOIN knowledge_items i ON i.item_id=rr.item_id WHERE rr.kind=? AND rr.revision_id=? AND rr.revision=? AND rr.content_hash=? AND i.namespace_id IN (" + in + ") AND rr.valid_from_commit_seq<=? AND (rr.valid_to_commit_seq IS NULL OR rr.valid_to_commit_seq>?) AND " + visibleCurrent("rr");
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int index = 1; ps.setString(index++, ref.kind().name()); ps.setString(index++, ref.id()); ps.setLong(index++, ref.revision()); ps.setString(index++, ref.contentHash());
            for (String namespace : namespaces) ps.setString(index++, namespace); ps.setLong(index++, commit); ps.setLong(index, commit);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
        }
    }

    /** Resolves one exact visible revision to its owning item for HTTP traversal entry points. */
    public String itemIdFor(RevisionRef ref, Collection<String> allowedNamespaces, long snapshotCommitSeq) {
        ReadRepository.RevisionAuthorizationMetadata metadata = store.reads()
                .findVisibleRevisionAuthorizationMetadata(ref.kind(), ref.id(), ref.revision(), allowedNamespaces)
                .filter(value -> value.ref().contentHash().equals(ref.contentHash()))
                .filter(value -> value.visibleAt(snapshotCommitSeq))
                .filter(ReadRepository.RevisionAuthorizationMetadata::currentlyAvailable)
                .orElseThrow(() -> new IllegalArgumentException("revision is unavailable"));
        return metadata.itemId();
    }

    /** Rebuild only uses canonical revision payloads and does not mutate them. */
    public IndexState rebuildFts() {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                RegistrationRepository.execute(c, "DELETE FROM fts_documents");
                try (PreparedStatement ps = c.prepareStatement("SELECT rr.kind,rr.revision_id,rr.revision,rr.item_id,rr.namespace_id,p.payload_json FROM revision_records rr JOIN claim_revisions p ON rr.kind='CLAIM' AND p.claim_id=rr.revision_id AND p.revision=rr.revision UNION ALL SELECT rr.kind,rr.revision_id,rr.revision,rr.item_id,rr.namespace_id,p.payload_json FROM revision_records rr JOIN page_revisions p ON rr.kind='PAGE' AND p.page_id=rr.revision_id AND p.revision=rr.revision UNION ALL SELECT rr.kind,rr.revision_id,rr.revision,rr.item_id,rr.namespace_id,p.payload_json FROM revision_records rr JOIN relation_revisions p ON rr.kind='RELATION' AND p.relation_id=rr.revision_id AND p.revision=rr.revision UNION ALL SELECT rr.kind,rr.revision_id,rr.revision,rr.item_id,rr.namespace_id,p.payload_json FROM revision_records rr JOIN representation_revisions p ON rr.kind='REPRESENTATION' AND p.representation_id=rr.revision_id AND p.revision=rr.revision"); ResultSet rs = ps.executeQuery(); PreparedStatement insert = c.prepareStatement("INSERT INTO fts_documents(kind,revision_id,revision,item_id,namespace_id,content) VALUES(?,?,?,?,?,?)")) {
                    while (rs.next()) { for (int i=1;i<=6;i++) insert.setString(i, rs.getString(i)); insert.addBatch(); }
                    insert.executeBatch();
                }
                crashAt("DOCUMENTS_WRITTEN_BEFORE_WATERMARK");
                long commit = SqliteWikiStore.currentCommit(c);
                RegistrationRepository.execute(c, "UPDATE search_index_state SET state_value=? WHERE state_key='indexed_through_commit_seq'", Long.toString(commit));
                RegistrationRepository.execute(c, "UPDATE search_index_state SET state_value=CAST(state_value AS INTEGER)+1 WHERE state_key='index_revision'");
                c.commit(); return indexState(c);
            } catch (SQLException | RuntimeException failure) { c.rollback(); throw failure; } finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("FTS rebuild failed", failure); }
    }

    /** Incremental derived work. Canonical payloads are immutable; births and watermark share commit ordering. */
    public IndexState appendCommittedFts() {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                IndexState before = indexState(c);
                long target = SqliteWikiStore.currentCommit(c);
                if (!before.available() || before.indexedThroughCommitSeq() < 0 || before.indexedThroughCommitSeq() > target)
                    throw new IllegalStateException("FTS_WATERMARK_INVALID_REBUILD_REQUIRED");
                if (before.indexedThroughCommitSeq() == target) { c.commit(); return before; }
                String sql = "WITH fresh AS (SELECT * FROM revision_records WHERE valid_from_commit_seq>? AND valid_from_commit_seq<=?) "
                        + "SELECT rr.kind,rr.revision_id,rr.revision,rr.item_id,rr.namespace_id,p.payload_json FROM fresh rr JOIN claim_revisions p ON rr.kind='CLAIM' AND p.claim_id=rr.revision_id AND p.revision=rr.revision "
                        + "UNION ALL SELECT rr.kind,rr.revision_id,rr.revision,rr.item_id,rr.namespace_id,p.payload_json FROM fresh rr JOIN page_revisions p ON rr.kind='PAGE' AND p.page_id=rr.revision_id AND p.revision=rr.revision "
                        + "UNION ALL SELECT rr.kind,rr.revision_id,rr.revision,rr.item_id,rr.namespace_id,p.payload_json FROM fresh rr JOIN relation_revisions p ON rr.kind='RELATION' AND p.relation_id=rr.revision_id AND p.revision=rr.revision "
                        + "UNION ALL SELECT rr.kind,rr.revision_id,rr.revision,rr.item_id,rr.namespace_id,p.payload_json FROM fresh rr JOIN representation_revisions p ON rr.kind='REPRESENTATION' AND p.representation_id=rr.revision_id AND p.revision=rr.revision";
                try (PreparedStatement select = c.prepareStatement(sql);
                     PreparedStatement insert = c.prepareStatement("INSERT INTO fts_documents(kind,revision_id,revision,item_id,namespace_id,content) VALUES(?,?,?,?,?,?)")) {
                    select.setLong(1, before.indexedThroughCommitSeq()); select.setLong(2, target);
                    try (ResultSet rows = select.executeQuery()) {
                        while (rows.next()) {
                            for (int i=1;i<=6;i++) insert.setString(i, rows.getString(i));
                            insert.addBatch();
                        }
                    }
                    insert.executeBatch();
                }
                crashAt("DOCUMENTS_WRITTEN_BEFORE_WATERMARK");
                RegistrationRepository.execute(c, "UPDATE search_index_state SET state_value=? WHERE state_key='indexed_through_commit_seq'", Long.toString(target));
                RegistrationRepository.execute(c, "UPDATE search_index_state SET state_value=CAST(state_value AS INTEGER)+1 WHERE state_key='index_revision'");
                c.commit(); return indexState(c);
            } catch (SQLException | RuntimeException failure) { c.rollback(); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("FTS incremental append failed", failure); }
    }

    public int pendingOutboxCount() {
        return store.outbox().backlogCount();
    }
    /** Compatibility operation for S3 tests; each event is individually claimed and acknowledged. */
    public int pendingOutboxCountAfterRebuild() {
        store.outbox().drainIndexing(256);
        return pendingOutboxCount();
    }

    private void exactHits(Connection connection, SearchQuery query, Snapshot snapshot, Map<String, SearchHit> out) throws SQLException {
        String in = placeholders(query.allowedNamespaces().size());
        String sql = hitSelect() + " FROM heads h JOIN knowledge_items i ON i.item_id=h.item_id JOIN revision_records rr ON rr.kind=h.revision_kind AND rr.revision_id=h.revision_id AND rr.revision=h.revision WHERE " + visibleRevision("i", "h", "rr", in) + filterSql(query) + " AND lower(i.canonical_key)=lower(?)";
        addHits(connection, sql, query, snapshot.commitSeq(), 0, "EXACT_CANONICAL_KEY", out, false);
        String alias = hitSelect() + " FROM aliases a JOIN knowledge_items i ON i.item_id=a.item_id JOIN heads h ON h.item_id=i.item_id JOIN revision_records rr ON rr.kind=h.revision_kind AND rr.revision_id=h.revision_id AND rr.revision=h.revision WHERE a.namespace_id IN ("+in+") AND a.valid_from_commit_seq<=? AND (a.valid_to_commit_seq IS NULL OR a.valid_to_commit_seq>?) AND " + visibleRevision("i", "h", "rr", in) + filterSql(query) + " AND lower(a.alias)=lower(?)";
        addHits(connection, alias, query, snapshot.commitSeq(), 1, "EXACT_ALIAS_OR_IDENTIFIER", out, true);
    }

    private void ftsHits(Connection connection, SearchQuery query, Snapshot snapshot, Map<String, SearchHit> out) throws SQLException {
        // FTS5 trigram cannot match one or two characters. Use the snapshot's visible
        // page heads and text fields only. The same ACL, revocation and index gates apply.
        if (query.text().codePointCount(0, query.text().length()) < 3) {
            String sql = hitSelect() + " FROM heads h JOIN knowledge_items i ON i.item_id=h.item_id "
                    + "JOIN revision_records rr ON rr.kind=h.revision_kind AND rr.revision_id=h.revision_id AND rr.revision=h.revision "
                    + "JOIN page_revisions p ON p.kind=rr.kind AND p.page_id=rr.revision_id AND p.revision=rr.revision WHERE "
                    + visibleRevision("i", "h", "rr", placeholders(query.allowedNamespaces().size())) + filterSql(query)
                    + " AND instr(lower(coalesce(json_extract(p.payload_json,'$.title'),'') || char(10) || "
                    + "coalesce((" + HumanPageRepository.BODY_SQL + "),'')),lower(?))>0";
            addHits(connection, sql, query, snapshot.commitSeq(), 2, "FULL_TEXT", out, false);
            return;
        }
        String namespaceExpr = String.join(" OR ", query.allowedNamespaces().stream().map(ns -> "namespace_id : \"" + ns.replace("\"", "\"\"") + "\"").toList());
        String content = query.text().replace("\"", "\"\"");
        String match = "(" + namespaceExpr + ") AND content : \"" + content + "\"";
        // bm25 is deliberately limited to FTS candidate retrieval.  The exposed ordering below is
        // fixed by rank/canonical key/ref, so corpus growth cannot reshuffle a frozen Snapshot.
        String sql=hitSelect()+",bm25(fts_documents) AS candidate_bm25 FROM fts_documents f JOIN heads h ON h.revision_kind=f.kind AND h.revision_id=f.revision_id AND h.revision=CAST(f.revision AS INTEGER) JOIN knowledge_items i ON i.item_id=h.item_id JOIN revision_records rr ON rr.kind=h.revision_kind AND rr.revision_id=h.revision_id AND rr.revision=h.revision WHERE fts_documents MATCH ? AND "+visibleRevision("i", "h", "rr", placeholders(query.allowedNamespaces().size()))+filterSql(query)+" ORDER BY candidate_bm25";
        try(PreparedStatement ps=connection.prepareStatement(sql)) {
            ps.setString(1,match); int n=2; for(String ns:query.allowedNamespaces()) ps.setString(n++,ns); for(int i=0;i<4;i++) ps.setLong(n++,snapshot.commitSeq());
            bindFilters(ps, n, query); try(ResultSet rs=ps.executeQuery()){while(rs.next()) put(out, hit(rs, 2, "FTS_CANDIDATE"));}
        }
    }

    private void addHits(Connection connection, String sql, SearchQuery query, long commit, int rank, String reason, Map<String,SearchHit> out, boolean alias) throws SQLException {
        try(PreparedStatement ps=connection.prepareStatement(sql)) { int n=1; if (alias) { for(String ns:query.allowedNamespaces())ps.setString(n++,ns); for(int i=0;i<2;i++)ps.setLong(n++,commit); } for(String ns:query.allowedNamespaces())ps.setString(n++,ns); for(int i=0;i<4;i++)ps.setLong(n++,commit); n = bindFilters(ps, n, query); ps.setString(n,query.text()); try(ResultSet rs=ps.executeQuery()){while(rs.next())put(out,hit(rs,rank,reason));} }
    }
    private static SearchHit hit(ResultSet rs,int rank,String reason)throws SQLException { RevisionRef ref=new RevisionRef(RevisionKind.valueOf(rs.getString(1)),rs.getString(2),rs.getLong(3),rs.getString(4)); return new SearchHit(ref,rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8),rs.getString(9),rank,List.of(reason)); }
    private static void put(Map<String,SearchHit> map,SearchHit hit){String key=hit.ref().kind()+":"+hit.ref().id()+":"+hit.ref().revision(); SearchHit prior=map.get(key); if(prior==null||hit.rank()<prior.rank())map.put(key,hit);}
    private List<Edge> visibleEdges(Connection connection, String item, Direction dir, Collection<String> namespaces, Collection<String> relationTypes, long commit) throws SQLException {
        String predicate=switch(dir){case BACKLINKS->"e.to_item_id=?";case FORWARD->"e.from_item_id=?";case BOTH->"(e.from_item_id=? OR e.to_item_id=?)";};
        String in=placeholders(namespaces.size());
        String types = relationTypes.isEmpty() ? "" : " AND e.relation_type IN ("+placeholders(relationTypes.size())+")";
        String sql="SELECT e.relation_kind,e.relation_id,e.relation_revision,rr.content_hash,e.from_item_id,e.relation_type,e.to_item_id,fh.revision_kind,fh.revision_id,fh.revision,fh.content_hash,th.revision_kind,th.revision_id,th.revision,th.content_hash FROM relation_edges e JOIN revision_records rr ON rr.kind=e.relation_kind AND rr.revision_id=e.relation_id AND rr.revision=e.relation_revision JOIN knowledge_items from_i ON from_i.item_id=e.from_item_id JOIN knowledge_items to_i ON to_i.item_id=e.to_item_id JOIN heads fh ON fh.item_id=e.from_item_id AND fh.branch='main' JOIN revision_records frr ON frr.kind=fh.revision_kind AND frr.revision_id=fh.revision_id AND frr.revision=fh.revision JOIN heads th ON th.item_id=e.to_item_id AND th.branch='main' JOIN revision_records trr ON trr.kind=th.revision_kind AND trr.revision_id=th.revision_id AND trr.revision=th.revision WHERE "+predicate+" AND from_i.namespace_id IN ("+in+") AND to_i.namespace_id IN ("+in+") AND e.valid_from_commit_seq<=? AND (e.valid_to_commit_seq IS NULL OR e.valid_to_commit_seq>?) AND "+visibleCurrent("rr")+" AND "+visibleHead("fh", "frr")+" AND "+visibleHead("th", "trr")+types;
        try(PreparedStatement ps=connection.prepareStatement(sql)){int n=1;ps.setString(n++,item);if(dir==Direction.BOTH)ps.setString(n++,item);for(String ns:namespaces)ps.setString(n++,ns);for(String ns:namespaces)ps.setString(n++,ns);for (int i=0;i<10;i++) ps.setLong(n++,commit); if(!relationTypes.isEmpty())for(String type:relationTypes)ps.setString(n++,type);try(ResultSet rs=ps.executeQuery()){List<Edge>r=new ArrayList<>();while(rs.next()){RevisionRef relation=new RevisionRef(RevisionKind.valueOf(rs.getString(1)),rs.getString(2),rs.getLong(3),rs.getString(4));RevisionRef from=new RevisionRef(RevisionKind.valueOf(rs.getString(8)),rs.getString(9),rs.getLong(10),rs.getString(11));RevisionRef to=new RevisionRef(RevisionKind.valueOf(rs.getString(12)),rs.getString(13),rs.getLong(14),rs.getString(15));r.add(new Edge(relation,rs.getString(5),rs.getString(6),rs.getString(7),from,to));}return r;}}
    }
    public IndexState indexState(){try(Connection c=store.serviceConnection()){return indexState(c);}catch(SQLException e){return new IndexState(false,0,0,"unavailable");}}
    private IndexState indexState(Connection c)throws SQLException{try(PreparedStatement ps=c.prepareStatement("SELECT state_key,state_value FROM search_index_state")){Map<String,String>m=new HashMap<>();try(ResultSet rs=ps.executeQuery()){while(rs.next())m.put(rs.getString(1),rs.getString(2));}return new IndexState(m.size()==3,Long.parseLong(m.getOrDefault("indexed_through_commit_seq","0")),Long.parseLong(m.getOrDefault("index_revision","0")),m.getOrDefault("index_schema_hash","unavailable"));}}
    private Snapshot snapshot(Connection connection, SnapshotId snapshotId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT commit_seq,index_revision,policy_revision,ranking_profile,consistency,expires_at FROM snapshots WHERE snapshot_id=?")) {
            statement.setString(1, snapshotId.value());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("unknown snapshot");
                return new Snapshot(snapshotId, result.getLong(1), result.getLong(2), result.getLong(3), result.getString(4), Snapshot.Consistency.valueOf(result.getString(5)), Instant.parse(result.getString(6)));
            }
        }
    }
    private void validateSnapshot(Snapshot snapshot, Snapshot.Consistency requested) {
        if (!snapshot.expiresAt().isAfter(Instant.now(clock))) throw new IllegalStateException("SNAPSHOT_EXPIRED");
        if (!PROFILE.equals(snapshot.rankingProfile()) && !"office-hybrid/1".equals(snapshot.rankingProfile())) throw new IllegalArgumentException("unsupported ranking profile");
        if (snapshot.consistency() != requested) throw new IllegalArgumentException("snapshot consistency mismatch");
    }
    private static String hitSelect() { return "SELECT h.revision_kind,h.revision_id,h.revision,h.content_hash,i.item_id,i.canonical_key,i.kind,i.locale,i.namespace_id"; }
    static String visibleRevision(String item, String head, String revision, String namespaces) {
        return item+".namespace_id IN ("+namespaces+") AND "+head+".valid_from_commit_seq<=? AND ("+head+".valid_to_commit_seq IS NULL OR "+head+".valid_to_commit_seq>?) AND "+revision+".valid_from_commit_seq<=? AND ("+revision+".valid_to_commit_seq IS NULL OR "+revision+".valid_to_commit_seq>?) AND "+visibleCurrent(revision);
    }
    private static String visibleCurrent(String revision) { return "NOT EXISTS(SELECT 1 FROM revision_revocations rv WHERE rv.revision_kind="+revision+".kind AND rv.revision_id="+revision+".revision_id AND rv.revision="+revision+".revision) AND NOT EXISTS(SELECT 1 FROM revision_sources rs JOIN source_revocations sr ON sr.source_id=rs.source_id AND sr.revision=rs.source_revision WHERE rs.revision_kind="+revision+".kind AND rs.revision_id="+revision+".revision_id AND rs.revision="+revision+".revision)"; }
    private static String visibleHead(String head, String revision) { return head+".valid_from_commit_seq<=? AND ("+head+".valid_to_commit_seq IS NULL OR "+head+".valid_to_commit_seq>?) AND "+revision+".valid_from_commit_seq<=? AND ("+revision+".valid_to_commit_seq IS NULL OR "+revision+".valid_to_commit_seq>?) AND "+visibleCurrent(revision); }
    private RevisionRef visibleHead(Connection connection, String itemId, Collection<String> namespaces, long commit) throws SQLException {
        String sql = "SELECT h.revision_kind,h.revision_id,h.revision,h.content_hash FROM heads h JOIN revision_records rr ON rr.kind=h.revision_kind AND rr.revision_id=h.revision_id AND rr.revision=h.revision JOIN knowledge_items i ON i.item_id=h.item_id WHERE h.item_id=? AND h.branch='main' AND i.namespace_id IN ("+placeholders(namespaces.size())+") AND "+visibleHead("h", "rr");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1; statement.setString(index++, itemId); for (String namespace : namespaces) statement.setString(index++, namespace); for (int i = 0; i < 4; i++) statement.setLong(index++, commit);
            try (ResultSet result = statement.executeQuery()) { return result.next() ? new RevisionRef(RevisionKind.valueOf(result.getString(1)), result.getString(2), result.getLong(3), result.getString(4)) : null; }
        }
    }
    private static String filterSql(SearchQuery query) { return (query.kinds().isEmpty() ? "" : " AND i.kind IN ("+placeholders(query.kinds().size())+")") + (query.reviewStatuses().isEmpty() ? "" : " AND rr.review_status IN ("+placeholders(query.reviewStatuses().size())+")"); }
    private static int bindFilters(PreparedStatement statement, int start, SearchQuery query) throws SQLException {
        int index = start;
        for (String kind : query.kinds()) statement.setString(index++, kind);
        for (String review : query.reviewStatuses()) statement.setString(index++, review);
        return index;
    }
    /** Test-only subprocess fault injection after derived documents are written and before watermark publication. */
    private static void crashAt(String stage) {
        if (stage.equals(System.getProperty("shared-wiki.test.crash.search-repository.stage"))) {
            Runtime.getRuntime().halt(79);
        }
    }
    private static Comparator<SearchHit> hitOrder() { return Comparator.comparingInt(SearchHit::rank).thenComparing(SearchHit::canonicalKey).thenComparing(SearchHit::itemId).thenComparing(hit -> hit.ref().id()).thenComparingLong(hit -> hit.ref().revision()); }
    private static String hitCursor(SearchHit hit) { return String.format("%02d|%s|%s|%s|%019d", hit.rank(), hit.canonicalKey(), hit.itemId(), hit.ref().id(), hit.ref().revision()); }
    private static String pathCursor(RelationPath path) { return path.targetItemId()+"|"+path.steps(); }
    private static String placeholders(int count){return String.join(",",java.util.Collections.nCopies(count,"?"));}
    public record SearchQuery(String text, SnapshotId snapshotId, Collection<String> allowedNamespaces, Collection<String> kinds, Collection<String> reviewStatuses, int limit, String cursor, Snapshot.Consistency consistency){public SearchQuery{if(text==null||text.isBlank())throw new IllegalArgumentException("text required");allowedNamespaces=List.copyOf(allowedNamespaces);kinds=List.copyOf(kinds);reviewStatuses=List.copyOf(reviewStatuses);if(limit<1)throw new IllegalArgumentException("limit required");Objects.requireNonNull(snapshotId);Objects.requireNonNull(consistency);} public SearchQuery(String text,SnapshotId snapshotId,Collection<String> allowedNamespaces,int limit,Snapshot.Consistency consistency){this(text,snapshotId,allowedNamespaces,List.of(),List.of(),limit,null,consistency);}}
    public record SearchHit(RevisionRef ref,String itemId,String canonicalKey,String itemKind,String locale,String namespaceId,int rank,List<String> matchReasons){public SearchHit{matchReasons=List.copyOf(matchReasons);}}
    public record SearchResponse(List<SearchHit> hits,IndexState indexState,long indexLag,String nextCursor,boolean hasMore){public SearchResponse{hits=List.copyOf(hits);} public SearchResponse(List<SearchHit> hits,IndexState indexState,long indexLag){this(hits,indexState,indexLag,null,false);}}
    public record IndexState(boolean available,long indexedThroughCommitSeq,long indexRevision,String schemaHash){}
    public enum Direction{FORWARD,BACKLINKS,BOTH}
    public record TraversalQuery(String startItemId, RevisionRef startRef, SnapshotId snapshotId, Collection<String> allowedNamespaces, Collection<String> relationTypes, int maxDepth, int pageSize, String cursor, Direction direction) { public TraversalQuery { if (startItemId == null && startRef == null) throw new IllegalArgumentException("start required"); allowedNamespaces=List.copyOf(allowedNamespaces);relationTypes=List.copyOf(relationTypes);if(pageSize<1)throw new IllegalArgumentException("pageSize required");Objects.requireNonNull(direction); } public TraversalQuery(String startItemId,SnapshotId snapshotId,Collection<String> allowedNamespaces,Collection<String> relationTypes,int maxDepth,int pageSize,String cursor,Direction direction){this(startItemId,null,snapshotId,allowedNamespaces,relationTypes,maxDepth,pageSize,cursor,direction);} public TraversalQuery(RevisionRef startRef,SnapshotId snapshotId,Collection<String> allowedNamespaces,Collection<String> relationTypes,int maxDepth,int pageSize,String cursor,Direction direction){this(null,startRef,snapshotId,allowedNamespaces,relationTypes,maxDepth,pageSize,cursor,direction);} public TraversalQuery(String startItemId,SnapshotId snapshotId,Collection<String> allowedNamespaces,int maxDepth,Direction direction){this(startItemId,null,snapshotId,allowedNamespaces,List.of(),maxDepth,Integer.MAX_VALUE,null,direction);}}
    public record RelationStep(String from,String type,String to,RevisionRef relationRef,RevisionRef fromRef,RevisionRef toRef){}
    public record RelationPath(String targetItemId,List<RelationStep> steps){public RelationPath{steps=List.copyOf(steps);}}
    public record TraversalResult(List<RelationPath> paths,List<RevisionRef> backlinks,String nextCursor,boolean hasMore){public TraversalResult{paths=List.copyOf(paths);backlinks=List.copyOf(backlinks);} public TraversalResult(List<RelationPath> paths,List<RevisionRef> backlinks){this(paths,backlinks,null,false);}}
    private record Node(String itemId,int depth,List<RelationStep> path){}
    private record Edge(RevisionRef ref,String fromItemId,String relationType,String toItemId,RevisionRef fromRef,RevisionRef toRef){}
    private record Cursor(String value) { static Cursor parse(String encoded) { if (encoded == null || encoded.isBlank()) return null; try { return new Cursor(new String(Base64.getUrlDecoder().decode(encoded), java.nio.charset.StandardCharsets.UTF_8)); } catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("invalid cursor", invalid); } } static String encode(String value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)); } }
}
