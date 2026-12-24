package wiki.storage.sqlite;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import wiki.core.model.OperationReceipt.CompletionStatus;
import wiki.core.proposal.ProposalContentHash;

/** Source-native publication. No human scope, unrestricted SQL, or filesystem access is exposed. */
public final class SourceMirrorRepository {
    public static final String SYNC_APP = "app.codex.wiki.sources.sync";
    public static final String ROUTE = "POST /api/wiki/v1/source-mirrors:sync";
    private final SqliteWikiStore store;
    private final Clock clock;
    SourceMirrorRepository(SqliteWikiStore store, Clock clock) { this.store = store; this.clock = clock; }

    public record Access(String vaultId, String namespaceId, String actor, String app, String credential,
                         long credentialEpoch, long policyEpoch, String purpose) { }

    public record Command(String operation, String sourceId, String vaultKey, String relativePath,
                          String itemId, String expectedHeadEtag, String sourceHash, String title,
                          String body, String extractionStatus, PageAttachmentRepository.Attachment attachment,
                          String sourceUpdatedAt, Map<String,Object> derivation) {
        public Command(String operation, String sourceId, String vaultKey, String relativePath,
                       String itemId, String expectedHeadEtag, String sourceHash, String title,
                       String body, String extractionStatus, PageAttachmentRepository.Attachment attachment) {
            this(operation,sourceId,vaultKey,relativePath,itemId,expectedHeadEtag,sourceHash,title,body,extractionStatus,attachment,null,null);
        }
        public Command(String operation, String sourceId, String vaultKey, String relativePath,
                       String itemId, String expectedHeadEtag, String sourceHash, String title,
                       String body, String extractionStatus) {
            this(operation,sourceId,vaultKey,relativePath,itemId,expectedHeadEtag,sourceHash,title,body,extractionStatus,null);
        }
        public Command {
            if (!Set.of("ADOPT", "UPSERT", "REMOVE", "OBSERVE").contains(operation)) throw new IllegalArgumentException("invalid source operation");
            if (sourceId == null || !sourceId.matches("[a-f0-9]{32}") || vaultKey == null || !vaultKey.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException("invalid source identity");
            if (relativePath == null || relativePath.length() > 1024 || relativePath.startsWith("/") || relativePath.contains("\\")
                    || relativePath.contains(":") || relativePath.chars().anyMatch(x -> x < 32)
                    || java.util.Arrays.stream(relativePath.split("/", -1)).anyMatch(x -> x.isEmpty() || x.equals(".") || x.equals("..") || x.startsWith("."))) throw new IllegalArgumentException("unsafe source path");
            if (!sourceId.equals(hash(vaultKey + "\n" + relativePath).substring(7,39))) throw new IllegalArgumentException("source identity hash mismatch");
            if (itemId == null || !(itemId.equals("src-" + sourceId) || itemId.matches("import-[a-f0-9]{32}"))) throw new IllegalArgumentException("source item binding required");
            if (sourceHash == null || !sourceHash.matches("sha256:[a-f0-9]{64}")) throw new IllegalArgumentException("source hash required");
            if (title == null || title.isBlank() || title.length() > 512 || body == null || body.getBytes(StandardCharsets.UTF_8).length > 800_000) throw new IllegalArgumentException("bounded source text required");
            if (!Set.of("MARKDOWN", "TEXT", "PDF_TEXT", "OCR_TEXT", "OCR_REVIEW_REQUIRED", "NO_TEXT_OCR_REQUIRED", "UNSUPPORTED", "FAILED", "TRUNCATED", "REMOVED").contains(extractionStatus)) throw new IllegalArgumentException("extraction status required");
            if (sourceUpdatedAt != null) {
                if(sourceUpdatedAt.length()>40)throw new IllegalArgumentException("source time invalid");
                try {java.time.Instant.parse(sourceUpdatedAt);} catch(java.time.DateTimeException invalid){throw new IllegalArgumentException("source time invalid",invalid);}
            }
            if (derivation != null) {
                derivation=java.util.Collections.unmodifiableMap(new LinkedHashMap<>(derivation));
                if (HumanPageRepository.json(derivation).getBytes(StandardCharsets.UTF_8).length>100_000
                        || !sourceHash.equals(derivation.get("sourceHash")) || !(derivation.get("extractor") instanceof String))
                    throw new IllegalArgumentException("source derivation binding required");
                if (ExplicitFrontmatterTags.EXTRACTOR.equals(derivation.get("extractor"))) {
                    if (!extractionStatus.equals("MARKDOWN")) throw new IllegalArgumentException("source tags require markdown extraction");
                    derivation = ExplicitFrontmatterTags.metadata(derivation);
                }
            }
            if (operation.equals("OBSERVE") && (sourceUpdatedAt==null || !body.isEmpty() || attachment!=null
                    || (derivation!=null && !ExplicitFrontmatterTags.EXTRACTOR.equals(derivation.get("extractor")))))
                throw new IllegalArgumentException("observation is metadata only");
            if (operation.equals("REMOVE") && (!body.isEmpty() || !extractionStatus.equals("REMOVED"))) throw new IllegalArgumentException("remove cannot supply replacement text");
            if (attachment != null && (!operation.equals("UPSERT") || !attachment.itemId().equals(itemId)
                    || !attachment.contentHash().equals(sourceHash) || !attachment.fileName().equals(relativePath.substring(relativePath.lastIndexOf('/')+1)))) throw new IllegalArgumentException("source attachment binding differs");
        }
        Map<String,Object> wire() {
            Map<String,Object> out = new LinkedHashMap<>();
            out.put("operation", operation); out.put("sourceId", sourceId); out.put("vaultKey", vaultKey);
            out.put("relativePath", relativePath); out.put("itemId", itemId); out.put("expectedHeadEtag", expectedHeadEtag);
            out.put("sourceHash", sourceHash); out.put("title", title); out.put("body", body); out.put("extractionStatus", extractionStatus);
            if (attachment != null) out.put("attachment", attachment.confirmationFields());
            // Keep absent fields absent: old original envelopes retain their canonical request hashes.
            if (sourceUpdatedAt != null) out.put("sourceUpdatedAt",sourceUpdatedAt);
            if (derivation != null) out.put("derivation",derivation);
            return out;
        }
    }

    /** Content-addressed staging: repeat uploads are safe; no Page version is published here. */
    public PageAttachmentRepository.Attachment stageAttachment(Access a, String vaultKey, String path,
                                                               String item, String sourceHash, String mediaType, byte[] bytes) {
        String sid=hash(vaultKey+"\n"+path).substring(7,39);
        new Command("UPSERT",sid,vaultKey,path,item,null,sourceHash,"Upload","","UNSUPPORTED");
        if (!sourceHash.equals(hashBytes(bytes))) throw new IllegalArgumentException("source upload hash differs");
        String id="src-att-"+hash(a.namespaceId()+"\n"+item+"\n"+path+"\n"+sourceHash).substring(7);
        try (SqliteWikiStore.WriterPermit ignored=store.acquireWriter(); Connection c=store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                requireAccess(c,a,"wiki.source.sync"); if(!SYNC_APP.equals(a.app())) throw new AccessDenied();
                head(c,a.namespaceId(),item); // rejects existing foreign/revoked items
                var file=store.pageAttachments().stageForImport(id,item,path.substring(path.lastIndexOf('/')+1),mediaType,bytes);
                String descriptor=HumanPageRepository.json(new java.util.TreeMap<>(file.confirmationFields()));
                exec(c,"INSERT OR IGNORE INTO source_mirror_uploads(attachment_id,namespace_id,item_id,descriptor_json,created_at) VALUES(?,?,?,?,?)",id,a.namespaceId(),item,descriptor,SqliteWikiStore.now(clock));
                requireUpload(c,a,file);c.commit();return file;
            } catch(SQLException|RuntimeException failure){OperationRepository.rollback(c,failure);throw failure;}
            finally{c.setAutoCommit(true);}
        } catch(SQLException failure){throw new StoreNotReadyException("source staging unavailable",failure);}
    }

    private static void requireUpload(Connection c,Access a,PageAttachmentRepository.Attachment file)throws SQLException {
        try(var s=c.prepareStatement("SELECT descriptor_json FROM source_mirror_uploads WHERE attachment_id=? AND namespace_id=? AND item_id=?")){
            bind(s,file.id(),a.namespaceId(),file.itemId());try(var r=s.executeQuery()){
                if(!r.next() || !HumanPageRepository.json(new java.util.TreeMap<>(file.confirmationFields())).equals(r.getString(1))) throw new IllegalArgumentException("source upload is not bound to this namespace and item");
            }
        }
    }

    private static String hashBytes(byte[] bytes) {
        try{return "sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }

    /** Authorization, claim, immutable publication, CAS, binding, projections and receipt share one transaction. */
    public String sync(Access access, String commandId, Command command) {
        if (commandId == null || !commandId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")) throw new IllegalArgumentException("invalid source command ID");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                requireAccess(c, access, "wiki.source.sync");
                if (!SYNC_APP.equals(access.app())) throw new AccessDenied();
                var key = new OperationRepository.OperationKey(access.vaultId(), access.actor(), ROUTE, commandId);
                String requestHash = ProposalContentHash.canonicalWireHash(command.wire()).value();
                var claim = store.operations().claim(c, key, requestHash);
                if (!claim.executionGranted()) {
                    if (!"COMPLETED".equals(claim.operation().completionStatus())) throw new StoreNotReadyException("source command is not complete");
                    c.commit(); return claim.operation().responseJson();
                }
                Map<String,Object> result = apply(c, access, command);
                result.put("commandId", commandId);
                String response = HumanPageRepository.json(result);
                store.operations().complete(c, key, requestHash, response, CompletionStatus.COMPLETED,
                        new OperationRepository.AuditDraft("src-audit-" + UUID.randomUUID(), commandId, commandId,
                                "source_sync", HumanPageRepository.json(List.of(Map.of("sourceId", command.sourceId(), "itemId", command.itemId()))), result.get("status").toString()));
                c.commit(); return response;
            } catch (SQLException | RuntimeException failure) { OperationRepository.rollback(c, failure); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("source mirror transaction unavailable", failure); }
    }

    private Map<String,Object> apply(Connection c, Access a, Command d) throws SQLException {
        Mirror mirror = mirror(c, a.namespaceId(), d.sourceId());
        Head head = head(c, a.namespaceId(), d.itemId());
        if (mirror != null && (!mirror.itemId.equals(d.itemId()) || !mirror.vaultKey.equals(d.vaultKey()) || !mirror.path.equals(d.relativePath()))) throw new IllegalArgumentException("source binding changed");
        if (!Objects.equals(head == null ? null : head.etag, d.expectedHeadEtag())
                || (mirror != null && !Objects.equals(mirror.etag, d.expectedHeadEtag()))) return result("ETAG_CONFLICT_NO_OVERWRITE");
        if (d.operation().equals("OBSERVE")) {
            if(mirror==null || head==null || !mirror.state.equals("ACTIVE") || !mirror.sourceHash.equals(d.sourceHash()))
                throw new IllegalArgumentException("observation must match current source binding");
            if (d.derivation()!=null && !mirror.extraction.equals("MARKDOWN")) throw new IllegalArgumentException("source tag observation requires a markdown mirror");
            exec(c,"UPDATE source_mirrors SET source_updated_at=? WHERE namespace_id=? AND source_id=?",d.sourceUpdatedAt(),a.namespaceId(),d.sourceId());
            if (d.derivation()!=null) exec(c,"UPDATE source_mirrors SET extraction_json=? WHERE namespace_id=? AND source_id=?",
                    HumanPageRepository.json(d.derivation()),a.namespaceId(),d.sourceId());
            return receipt("METADATA_OBSERVED",d,head.pageId,head.revision,head.hash,head.etag,0);
        }
        if (d.operation().equals("ADOPT")) {
            if (mirror != null) return result("ALREADY_BOUND");
            if (head == null || !d.itemId().startsWith("import-") || !hash(d.body()).equals(head.bodyHash)) throw new IllegalArgumentException("adoption must prove the exact imported body");
            bindMirror(c, a, d, head.etag, head.bodyHash, "ACTIVE");
            return receipt("ADOPTED", d, head.pageId, head.revision, head.hash, head.etag, 0);
        }
        if (mirror == null && (head != null || !d.itemId().equals("src-" + d.sourceId()) || d.operation().equals("REMOVE"))) throw new IllegalArgumentException("existing import requires explicit adoption");
        String state = d.operation().equals("REMOVE") ? "REMOVED" : "ACTIVE";
        String body = state.equals("REMOVED") ? "来源笔记已删除；Wiki 保留历史修订，可从历史恢复。" : d.body();
        String bodyHash = hash(body);
        if(d.attachment()!=null) {
            requireUpload(c,a,d.attachment());
            if(!body.contains("/ui/api/pages/"+d.itemId()+"/attachments/"+d.attachment().id())) throw new IllegalArgumentException("source attachment download reference is required");
        }
        if (mirror != null && mirror.state.equals(state) && mirror.sourceHash.equals(d.sourceHash())
                && mirror.bodyHash.equals(bodyHash) && head.title.equals(d.title()) && mirror.extraction.equals(d.extractionStatus()))
            return receipt("SOURCE_ALREADY_CURRENT", d, head.pageId, head.revision, head.hash, head.etag, 0);
        String pageId = head == null ? d.itemId() : head.pageId;
        long revision = nextRevision(c, pageId), seq = SqliteWikiStore.nextCommit(c);
        String now = SqliteWikiStore.now(clock);
        Map<String,Object> content = new LinkedHashMap<>();
        content.put("pageId", pageId); content.put("revision", revision); content.put("title", d.title()); content.put("body", body);
        Map<String,Object> source=new LinkedHashMap<>(Map.of("sourceId", d.sourceId(), "vaultId", d.vaultKey(), "relativePath", d.relativePath(),
                "sourceHash", d.sourceHash(), "state", state, "extractionStatus", d.extractionStatus()));
        if(d.sourceUpdatedAt()!=null)source.put("sourceUpdatedAt",d.sourceUpdatedAt());
        if(d.derivation()!=null)source.put("derivation",d.derivation());
        content.put("source",source);
        content.put("references", List.of());
        String contentHash = ProposalContentHash.canonicalWireHash(content).value();
        if (head == null) exec(c, "INSERT INTO knowledge_items(item_id,namespace_id,kind,canonical_key,locale,created_at) VALUES(?,?,'PAGE',?,'zh-CN',?)", d.itemId(), a.namespaceId(), "source/" + d.sourceId(), now);
        exec(c, "INSERT INTO revision_records(kind,revision_id,revision,item_id,namespace_id,content_hash,valid_from_commit_seq,created_at,created_by_principal,lifecycle,review_status,support_status) VALUES('PAGE',?,?,?,?,?,?,?,?,'ACTIVE','UNREVIEWED','INSUFFICIENT')",
                pageId, revision, d.itemId(), a.namespaceId(), contentHash, seq, now, a.actor());
        exec(c, "INSERT INTO page_revisions(kind,page_id,revision,payload_json) VALUES('PAGE',?,?,?)", pageId, revision, HumanPageRepository.json(content));
        if (head != null && exec(c, "UPDATE heads SET valid_to_commit_seq=? WHERE item_id=? AND branch='main' AND head_etag=? AND valid_to_commit_seq IS NULL", seq, d.itemId(), d.expectedHeadEtag()) != 1) throw new StoreNotReadyException("source CAS invariant failed");
        String etag = "source-head-" + seq + "-" + revision + "-" + contentHash.substring(7);
        exec(c, "INSERT INTO heads(item_id,branch,revision_kind,revision_id,revision,content_hash,head_etag,commit_seq,valid_from_commit_seq) VALUES(?,'main','PAGE',?,?,?,?,?,?)", d.itemId(), pageId, revision, contentHash, etag, seq, seq);
        PageLinkRepository.projectHead(c, d.itemId(), "main");
        store.pageAttachments().publishReferences(c,d.itemId(),pageId,revision,body,d.attachment()==null?List.of():List.of(d.attachment()));
        if(d.attachment()!=null) try(var s=c.prepareStatement("SELECT 1 FROM page_revision_attachments WHERE page_id=? AND page_revision=? AND attachment_id=?")) {
            bind(s,pageId,revision,d.attachment().id());try(var r=s.executeQuery()){if(!r.next())throw new IllegalArgumentException("source attachment must be a real Markdown download link");}
        }
        exec(c, "INSERT INTO outbox_events(event_id,event_type,aggregate_kind,aggregate_id,aggregate_revision,payload_json,state,attempts,created_at) VALUES(?,'REINDEX_REVISION','PAGE',?,?,'{}','PENDING',0,?)", "reindex:PAGE:" + pageId + ":" + revision, pageId, revision, now);
        bindMirror(c, a, d, etag, bodyHash, state);
        return receipt(state.equals("REMOVED") ? "SOURCE_REMOVED_HISTORY_RETAINED" : "SYNCED", d, pageId, revision, contentHash, etag, 1);
    }

    private void bindMirror(Connection c, Access a, Command d, String etag, String bodyHash, String state) throws SQLException {
        exec(c, "INSERT INTO source_mirrors(namespace_id,source_id,vault_key,relative_path,item_id,source_hash,body_hash,head_etag,state,extraction_status,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(namespace_id,source_id) DO UPDATE SET source_hash=excluded.source_hash,body_hash=excluded.body_hash,head_etag=excluded.head_etag,state=excluded.state,extraction_status=excluded.extraction_status,updated_at=excluded.updated_at",
                a.namespaceId(), d.sourceId(), d.vaultKey(), d.relativePath(), d.itemId(), d.sourceHash(), bodyHash, etag, state, d.extractionStatus(), SqliteWikiStore.now(clock));
        exec(c,"UPDATE source_mirrors SET source_updated_at=?,extraction_json=? WHERE namespace_id=? AND source_id=?",
                d.sourceUpdatedAt(),d.derivation()==null?null:HumanPageRepository.json(d.derivation()),a.namespaceId(),d.sourceId());
    }

    /** Complete bounded catalog, including native Wiki pages, without semantic guessing or full-body export. */
    public Map<String,Object> overview(Access a, int offset, int limit, String vaultKey, String pathPrefix) {
        if (offset < 0 || offset > 100_000 || limit < 1 || limit > 100 || (pathPrefix != null && pathPrefix.length() > 1024)) throw new IllegalArgumentException("invalid overview bounds");
        try (Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                requireAccess(c, a, "wiki.read");
                String from = " FROM heads h JOIN knowledge_items i ON i.item_id=h.item_id JOIN revision_records r ON r.kind=h.revision_kind AND r.revision_id=h.revision_id AND r.revision=h.revision JOIN page_revisions p ON p.page_id=r.revision_id AND p.revision=r.revision LEFT JOIN source_mirrors m ON m.item_id=i.item_id WHERE i.namespace_id=? AND h.branch='main' AND h.valid_to_commit_seq IS NULL AND r.lifecycle NOT IN ('RETRACTED','TOMBSTONED') AND NOT EXISTS(SELECT 1 FROM revision_revocations rv WHERE rv.revision_kind=r.kind AND rv.revision_id=r.revision_id AND rv.revision=r.revision) AND NOT EXISTS(SELECT 1 FROM revision_sources rs JOIN source_revocations sr ON sr.source_id=rs.source_id AND sr.revision=rs.source_revision WHERE rs.revision_kind=r.kind AND rs.revision_id=r.revision_id AND rs.revision=r.revision)";
                List<Object> params = new ArrayList<>(List.of(a.namespaceId()));
                if (vaultKey != null) { from += " AND m.vault_key=?"; params.add(vaultKey); }
                if (pathPrefix != null) { from += " AND (m.relative_path=? OR substr(m.relative_path,1,length(?)+1)=?||'/')"; params.add(pathPrefix); params.add(pathPrefix); params.add(pathPrefix); }
                long total;
                try (PreparedStatement s = c.prepareStatement("SELECT count(*)" + from)) { bind(s, params.toArray()); try (ResultSet r = s.executeQuery()) { r.next(); total = r.getLong(1); } }
                List<Map<String,Object>> entries = new ArrayList<>();
                try (PreparedStatement s = c.prepareStatement("SELECT i.item_id,r.revision_id,r.revision,r.content_hash,h.head_etag,json_extract(p.payload_json,'$.title'),substr(COALESCE(json_extract(p.payload_json,'$.body'),json_extract(p.payload_json,'$.markdown'),''),1,240),m.source_id,m.vault_key,m.relative_path,m.source_hash,m.state,m.extraction_status,m.head_etag,m.updated_at,m.source_updated_at,m.extraction_json" + from + " ORDER BY i.item_id LIMIT ? OFFSET ?")) {
                    params.add(limit); params.add(offset); bind(s, params.toArray()); s.setQueryTimeout(5);
                    try (ResultSet r = s.executeQuery()) { while (r.next()) {
                        Map<String,Object> item = new LinkedHashMap<>();
                        item.put("itemId", r.getString(1)); item.put("revisionRef", Map.of("kind", "page", "id", r.getString(2), "revision", r.getLong(3), "contentHash", r.getString(4)));
                        item.put("headEtag", r.getString(5)); item.put("title", r.getString(6)); item.put("excerpt", r.getString(7));
                        String[] names = {"sourceId", "vaultId", "relativePath", "sourceHash", "sourceState", "extractionStatus", "mirrorHeadEtag", "lastSyncedAt"};
                        for (int n=0;n<names.length;n++) item.put(names[n], r.getString(n+8));
                        item.put("sourceUpdatedAt",r.getString(16));
                        item.put("derivationJson",r.getString(17));
                        item.put("mirrorState", r.getString(8) == null ? "UNBOUND" : Objects.equals(r.getString(5),r.getString(14)) ? "SYNCED" : "WIKI_HEAD_CHANGED");
                        entries.add(item);
                    } }
                }
                long seq = SqliteWikiStore.currentCommit(c); c.commit();
                return Map.of("entries", entries, "total", total, "offset", offset, "hasMore", offset + entries.size() < total,
                        "nextOffset", offset + entries.size(), "readCommitSeq", seq, "consistency", "LIVE_PAGE_USE_EXACT_REFS", "sourceProtocol", "source-mirror/2",
                        "sourceTagsProtocol", ExplicitFrontmatterTags.EXTRACTOR);
            } catch (SQLException | RuntimeException failure) { OperationRepository.rollback(c, failure); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("source catalog unavailable", failure); }
    }

    private static void requireAccess(Connection c, Access a, String scope) throws SQLException {
        String sql = "SELECT 1 FROM credentials cr JOIN agent_registrations ar ON ar.agent_app_id=cr.agent_app_id JOIN policies p ON p.agent_app_id=cr.agent_app_id JOIN namespaces n ON n.namespace_id=p.namespace_id JOIN vaults v ON v.vault_id=n.vault_id WHERE cr.credential_id=? AND cr.agent_app_id=? AND cr.status='ACTIVE' AND ar.status='ACTIVE' AND cr.credential_epoch=? AND p.status='ACTIVE' AND p.namespace_id=? AND n.lifecycle='ACTIVE' AND v.vault_id=? AND v.lifecycle='ACTIVE' AND v.policy_revision=? AND EXISTS(SELECT 1 FROM policy_scopes ps WHERE ps.policy_id=p.policy_id AND ps.scope=?) AND EXISTS(SELECT 1 FROM policy_purposes pp WHERE pp.policy_id=p.policy_id AND pp.purpose=?)";
        try (PreparedStatement s = c.prepareStatement(sql)) {
            bind(s, a.credential(), a.app(), a.credentialEpoch(), a.namespaceId(), a.vaultId(), a.policyEpoch(), scope, a.purpose());
            try (ResultSet r = s.executeQuery()) { if (!r.next()) throw new AccessDenied(); }
        }
        try(var s=c.prepareStatement("SELECT 1 FROM agent_registrations WHERE agent_app_id=? AND credential_epoch=?")) {
            bind(s,a.app(),a.credentialEpoch());try(var r=s.executeQuery()){if(!r.next())throw new AccessDenied();}
        }
    }

    private Head head(Connection c, String namespace, String item) throws SQLException {
        try (PreparedStatement s=c.prepareStatement("SELECT i.namespace_id,h.revision_id,h.revision,h.content_hash,h.head_etag,json_extract(p.payload_json,'$.title'),COALESCE(json_extract(p.payload_json,'$.body'),json_extract(p.payload_json,'$.markdown')),r.lifecycle,EXISTS(SELECT 1 FROM revision_revocations rv WHERE rv.revision_kind=r.kind AND rv.revision_id=r.revision_id AND rv.revision=r.revision),EXISTS(SELECT 1 FROM revision_sources rs JOIN source_revocations sr ON sr.source_id=rs.source_id AND sr.revision=rs.source_revision WHERE rs.revision_kind=r.kind AND rs.revision_id=r.revision_id AND rs.revision=r.revision) FROM knowledge_items i LEFT JOIN heads h ON h.item_id=i.item_id AND h.branch='main' AND h.valid_to_commit_seq IS NULL LEFT JOIN revision_records r ON r.kind=h.revision_kind AND r.revision_id=h.revision_id AND r.revision=h.revision LEFT JOIN page_revisions p ON p.page_id=r.revision_id AND p.revision=r.revision WHERE i.item_id=?")) {
            bind(s,item); try(ResultSet r=s.executeQuery()) {
                if(!r.next()) return null;
                if(!namespace.equals(r.getString(1)) || r.getString(2)==null || r.getString(7)==null || Set.of("TOMBSTONED","RETRACTED").contains(r.getString(8)) || r.getBoolean(9) || r.getBoolean(10)) throw new AccessDenied();
                return new Head(r.getString(2),r.getLong(3),r.getString(4),r.getString(5),r.getString(6),hash(r.getString(7)));
            }
        }
    }
    private Mirror mirror(Connection c,String ns,String id)throws SQLException {
        try(PreparedStatement s=c.prepareStatement("SELECT item_id,vault_key,relative_path,source_hash,body_hash,head_etag,state,extraction_status FROM source_mirrors WHERE namespace_id=? AND source_id=?")) {
            bind(s,ns,id);try(ResultSet r=s.executeQuery()){return r.next()?new Mirror(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8)):null;}
        }
    }
    private static long nextRevision(Connection c,String id)throws SQLException {try(PreparedStatement s=c.prepareStatement("SELECT coalesce(max(revision),0)+1 FROM revision_records WHERE kind='PAGE' AND revision_id=?")){bind(s,id);try(ResultSet r=s.executeQuery()){r.next();return r.getLong(1);}}}
    private static Map<String,Object> receipt(String status,Command d,String id,long revision,String hash,String etag,int versions){Map<String,Object> out=result(status);out.put("sourceId",d.sourceId());out.put("itemId",d.itemId());out.put("headEtag",etag);out.put("revisionRef",Map.of("kind","page","id",id,"revision",revision,"contentHash",hash));out.put("newVersions",versions);return out;}
    private static Map<String,Object> result(String status){Map<String,Object> out=new LinkedHashMap<>();out.put("status",status);return out;}
    static String hash(String text){try{return "sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));}catch(Exception impossible){throw new IllegalStateException(impossible);}}
    private static int exec(Connection c,String sql,Object... values)throws SQLException{try(PreparedStatement s=c.prepareStatement(sql)){bind(s,values);return s.executeUpdate();}}
    private static void bind(PreparedStatement s,Object... values)throws SQLException{for(int n=0;n<values.length;n++)s.setObject(n+1,values[n]);}
    private record Head(String pageId,long revision,String hash,String etag,String title,String bodyHash){}
    private record Mirror(String itemId,String vaultKey,String path,String sourceHash,String bodyHash,String etag,String state,String extraction){}
    public static final class AccessDenied extends RuntimeException { public AccessDenied(){super("source capability is not currently authorized");} }
}
