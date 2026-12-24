package wiki.workbench;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import wiki.service.UiSessions;
import wiki.storage.sqlite.BackupManager;
import wiki.storage.sqlite.HumanPageRepository;
import wiki.storage.sqlite.HumanPageRepository.PageView;
import wiki.storage.sqlite.HumanPageRepository.SaveCommand;
import wiki.storage.sqlite.HumanPageRepository.SaveReceipt;
import wiki.storage.sqlite.PageAttachmentRepository;
import wiki.storage.sqlite.PageAttachmentRepository.Attachment;

/** Human-only adapter. Scope comes from service bootstrap, never from browser input. */
@RestController
@RequestMapping("/ui/api")
public final class WorkbenchController {
    private final HumanPageRepository pages;
    private final PageAttachmentRepository attachments;
    private final HumanPageRepository.Scope scope;
    private final UiSessions sessions;
    private final BackupManager backups;
    private final Path dataDirectory;
    private final Path backupsDirectory;
    private final Clock clock;
    private final wiki.service.semantic.OfficeSearch office;

    private final Map<String, Preview> previews = new HashMap<>();
    private final Map<String, Upload> uploads = new HashMap<>();
    private static final String RESTORE = "完整备份包含 SQLite 版本、权限记录及被引用的附件，不包含 Windows 凭据管理器中的密钥。仅在同一 Windows 用户及原凭据仍可用的配置下恢复服务。先停止服务，再恢复到新的隔离目录，验证版本与正文后才决定切换；不要覆盖运行中的原库。单页 Markdown 导出不含历史和权限。";

    public WorkbenchController(HumanPageRepository pages, PageAttachmentRepository attachments, HumanPageRepository.Scope scope,
                               UiSessions sessions, BackupManager backups, Path dataDirectory,
                               Path backupsDirectory, Clock clock, wiki.service.semantic.OfficeSearch office) {
        this.office = office;
        this.pages = pages; this.attachments = attachments; this.scope = scope; this.sessions = sessions; this.backups = backups;
        this.dataDirectory = dataDirectory; this.backupsDirectory = backupsDirectory; this.clock = clock;
    }

    @PostMapping("/session/exchange")
    public Map<String, Object> exchange(@RequestBody TicketInput input, HttpServletRequest request, HttpServletResponse response) {
        UiSessions.Session session = sessions.approveBrowser(input.ticket());
        if (session == null) throw problem(401, "连接未确认。请在 Office Wiki 中重新打开工作台。");
        response.addHeader(HttpHeaders.SET_COOKIE, cookie(session.id(), Duration.ofHours(8)));
        return sessionView(session);
    }

    @GetMapping("/session")
    public Map<String, Object> session(HttpServletRequest request) { return sessionView(human(request)); }

    @PostMapping("/session/logout")
    public Map<String, Object> logout(HttpServletRequest request, HttpServletResponse response) {
        UiSessions.Session session = human(request);
        sessions.revoke(session.id());
        synchronized (previews) { previews.values().removeIf(preview -> preview.sessionId().equals(session.id())); }
        synchronized (uploads) { uploads.values().removeIf(upload -> upload.sessionId().equals(session.id())); }
        response.addHeader(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO));
        return Map.of("status", "REVOKED");
    }

    @GetMapping("/pages")
    public Map<String, Object> pages(@RequestParam(name = "offset", defaultValue = "0") int offset,
                                     @RequestParam(name = "limit", defaultValue = "40") int limit) {
        validatePage(offset, limit);
        List<PageView> found = pages.list(scope, offset, limit);
        return Map.of("items", found, "hasMore", found.size() == limit);
    }

    @GetMapping("/overview")
    public Map<String, Object> overview(@RequestParam(name = "offset", defaultValue = "0") int offset,
                                       @RequestParam(name = "limit", defaultValue = "100") int limit,
                                       @RequestParam(name = "vaultId", required = false) String vaultId,
                                       @RequestParam(name = "pathPrefix", required = false) String pathPrefix,
                                       @RequestParam(name = "tag", required = false) String tag,
                                       HttpServletRequest request) {
        human(request); validatePage(offset, limit);
        return pages.overview(scope, offset, limit, vaultId, pathPrefix, tag);
    }

    @GetMapping("/pages/{itemId}/context")
    public Map<String, Object> context(@PathVariable("itemId") String itemId,
                                      @RequestParam(name = "revision", required = false) Long revision,
                                      HttpServletRequest request) {
        human(request);
        return pages.context(scope, itemId, revision);
    }

    /** Read only this instance's bounded health projection, never profiles, job logs or credential files. */
    @GetMapping("/health")
    public Map<String, Object> health(HttpServletRequest request) {
        human(request);
        pages.list(scope, 0, 1); // Namespace/owner revocation must also hide job metadata.
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "UNAVAILABLE");
        result.put("suggestedAction", "本实例尚无可读取的巡航状态；请检查本机巡航配置。");
        try {
            Path parent = dataDirectory.toAbsolutePath().normalize().getParent();
            if (parent == null) return result;
            Path directory = parent.resolve("source-sync"), file = directory.resolve("health.json");
            if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(file)
                    || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 65_536) return result;
            byte[] bytes;
            try (var input = Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) { bytes = input.readNBytes(65_537); }
            if (bytes.length > 65_536) return result;
            var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(bytes);
            if (node == null || !node.isObject() || !"wiki-cruise/1".equals(node.path("format").asText())) return result;
            for (String field : List.of("status", "failureCode", "resultStatus")) copyHealthCode(node, result, field);
            for (String field : List.of("lastAttemptAt", "lastSuccessfulAt", "nextPlannedAt", "plannedFor", "finishedAt")) copyHealthTime(node, result, field);
            copyHealthCount(node, result, "pendingCount");
            if (node.path("delaySeconds").isNumber() && node.path("delaySeconds").asDouble() >= 0) result.put("delaySeconds", node.path("delaySeconds").asDouble());
            var last = node.path("lastResult");
            if (last.isObject()) {
                Map<String, Object> safeLast = new LinkedHashMap<>();
                for (String field : List.of("resultStatus", "failureCode")) copyHealthCode(last, safeLast, field);
                for (String field : List.of("pendingCount", "extractionGaps")) copyHealthCount(last, safeLast, field);
                copyHealthTime(last, safeLast, "finishedAt");
                result.put("lastResult", safeLast);
            }
            String state = Objects.toString(result.get("status"));
            result.put("suggestedAction", result.get("failureCode") != null ? "检查服务、来源及原命令恢复状态；不要删除状态或修改凭据。"
                    : result.get("pendingCount") instanceof Number pending && pending.longValue() > 0 ? "查看待处理同步、冲突或 OCR；不要自动覆盖人工修改。"
                    : "COMPLETED".equals(state) || "ALREADY_COMPLETED_SLOT".equals(state) ? "无需操作。" : "查看最近结果；未完成时等待下一次有界巡航或检查本机条件。");
            result.put("timezone", "Asia/Shanghai");
            return result;
        } catch (java.io.IOException | IllegalArgumentException unavailable) { return result; }
    }

    private static void copyHealthCode(com.fasterxml.jackson.databind.JsonNode input, Map<String, Object> output, String field) {
        String value = input.path(field).asText("");
        if (value.matches("[A-Z][A-Z0-9_]{0,79}")) output.put(field, value);
    }
    private static void copyHealthTime(com.fasterxml.jackson.databind.JsonNode input, Map<String, Object> output, String field) {
        if (!input.path(field).isTextual()) return;
        try { output.put(field, java.time.OffsetDateTime.parse(input.path(field).textValue()).toString()); }
        catch (java.time.format.DateTimeParseException invalid) { /* Do not expose arbitrary text as a timestamp. */ }
    }
    private static void copyHealthCount(com.fasterxml.jackson.databind.JsonNode input, Map<String, Object> output, String field) {
        if (input.path(field).isIntegralNumber() && input.path(field).canConvertToLong() && input.path(field).asLong() >= 0) output.put(field, input.path(field).asLong());
    }

    @GetMapping("/pages/{itemId}")
    public PageView page(@PathVariable("itemId") String itemId, @RequestParam(name = "revision", required = false) Long revision) {
        return pages.read(scope, itemId, revision).orElseThrow(() -> problem(404, "页面不存在或不可读取"));
    }

    @GetMapping("/pages/{itemId}/versions")
    public Map<String, Object> versions(@PathVariable("itemId") String itemId) { return Map.of("items", pages.versions(scope, itemId)); }

    @GetMapping("/pages/{itemId}/backlinks")
    public Map<String, Object> backlinks(@PathVariable("itemId") String itemId,
                                         @RequestParam(name = "offset", defaultValue = "0") int offset,
                                         @RequestParam(name = "limit", defaultValue = "40") int limit) {
        validatePage(offset, limit);
        var found = pages.backlinks(scope, itemId, offset, limit + 1);
        return Map.of("items", found.subList(0, Math.min(found.size(), limit)), "hasMore", found.size() > limit);
    }

    @GetMapping("/index/status")
    public Map<String,Object> indexStatus(HttpServletRequest request) {
        if (!human(request).cli()) throw problem(403,"仅限本机 CLI 查询索引状态");
        return office.status();
    }

    @PostMapping("/index/{operation}")
    public Map<String,Object> manageIndex(@PathVariable("operation") String operation, HttpServletRequest request)
            throws java.io.IOException {
        if (!human(request).cli() || !sessions.writeEnabled()) throw problem(403,"仅限本机 CLI 管理语义索引");
        return office.manage(operation);
    }

    @GetMapping("/search")
    public Map<String, Object> search(@RequestParam("q") String q, @RequestParam(name = "offset", defaultValue = "0") int offset,
                                      @RequestParam(name = "limit", defaultValue = "40") int limit,
                                      @RequestParam(name = "mode", required = false) String mode,
                                      @RequestParam(name = "snapshotId", required = false) String snapshotId,
                                      @RequestParam(name = "cursor", required = false) String cursor,
                                      @RequestParam(name = "keywords", required = false) List<String> keywords,
                                      @RequestParam(name = "vaultId", required = false) String vaultId,
                                      @RequestParam(name = "pathPrefix", required = false) String pathPrefix,
                                      @RequestParam(name = "profile", required = false) String profile,
                                      @RequestParam(name = "foldDuplicates", required = false) Boolean foldDuplicates) {
        validatePage(offset, limit);
        if (q.isBlank()) return Map.of("items", List.of(), "hasMore", false);
        if (q.length()>128) throw problem(422,"搜索词最多128个字符");
        if (keywords != null || vaultId != null || pathPrefix != null || profile != null
                || foldDuplicates != null || snapshotId != null) throw problem(422, "不支持的检索选项");
        if ("hybrid".equalsIgnoreCase(mode)) {
            var result = office.owner(q, offset, limit, cursor);
            var entries = result.entries().stream().map(entry -> {
                var row = entry.row();
                return Map.ofEntries(Map.entry("itemId",row.itemId()), Map.entry("key",row.canonicalKey()),
                        Map.entry("title",row.title()), Map.entry("revision",row.revision()),
                        Map.entry("headEtag",row.etag()), Map.entry("contentHash",row.hash()),
                        Map.entry("updatedAt",row.updatedAt()), Map.entry("snippet",entry.snippet()),
                        Map.entry("passage",entry.passage()), Map.entry("score",entry.hit().score()),
                        Map.entry("matchReasons",entry.hit().reasons()));
            }).toList();
            Map<String,Object> out = new LinkedHashMap<>();
            out.put("items",entries); out.put("hasMore",result.cursor()!=null); out.put("cursor",result.cursor());
            out.put("retrieval",result.retrieval()); out.put("degraded",result.degraded());
            return out;
        }
        if ((mode != null && !"lexical".equalsIgnoreCase(mode)) || cursor != null)
            throw problem(422, "检索模式必须是 lexical 或 hybrid；游标仅用于混合检索");
        List<PageView> found = pages.search(scope, q, offset, limit);
        Pattern literalQuery = Pattern.compile(Pattern.quote(q), Pattern.CASE_INSENSITIVE);
        return Map.of("items", found.stream().map(page -> new SearchHit(page.itemId(), page.key(), page.title(), page.body(),
                page.revision(), page.headEtag(), page.contentHash(), page.updatedAt(), searchSnippet(page, literalQuery))).toList(),
                "hasMore", found.size() == limit);
    }

    @GetMapping("/search/sources")
    public Map<String,Object> searchSources() { return Map.of(); }

    @PostMapping(value = "/pages/{itemId}/uploads", consumes = "application/octet-stream")
    public Map<String, Object> upload(@PathVariable("itemId") String itemId, @RequestParam("fileName") String fileName,
                                      @RequestHeader(name = "X-File-Type", required = false) String mediaType,
                                      @RequestBody(required = false) byte[] bytes, HttpServletRequest request) {
        UiSessions.Session session = human(request);
        if (!sessions.writeEnabled()) throw problem(503, "写入门禁尚未开放");
        synchronized (uploads) {
            uploads.values().removeIf(value -> !clock.instant().isBefore(value.expiresAt()) || sessions.find(value.sessionId()) == null);
            if (uploads.size() >= 256) throw problem(429, "暂存附件过多，请稍后重试");
            Attachment attachment = attachments.stage(scope, itemId, fileName, mediaType, bytes == null ? new byte[0] : bytes);
            String id = UUID.randomUUID().toString();
            Instant expires = clock.instant().plus(Duration.ofMinutes(10));
            uploads.put(id, new Upload(session.id(), attachment, expires));
            return Map.of("uploadId", id, "attachment", attachment, "href", attachmentHref(attachment, null), "expiresAt", expires.toString());
        }
    }

    @GetMapping("/pages/{itemId}/attachments")
    public Map<String, Object> attachments(@PathVariable("itemId") String itemId,
                                            @RequestParam(name = "revision", required = false) Long revision) {
        PageView exact = page(itemId, revision);
        return Map.of("items", attachments.list(scope, itemId, exact.revision()).stream().map(attachment -> {
            Map<String, Object> result = new LinkedHashMap<>(attachment.confirmationFields());
            result.put("href", attachmentHref(attachment, exact.revision())); return result;
        }).toList());
    }

    @GetMapping("/pages/{itemId}/attachments/{attachmentId}")
    public ResponseEntity<byte[]> attachment(@PathVariable("itemId") String itemId, @PathVariable("attachmentId") String attachmentId,
                                              @RequestParam(name = "revision", required = false) Long revision) {
        var download = attachments.read(scope, itemId, attachmentId, revision);
        // Always a download: even declared HTML/SVG can never become an active same-origin document.
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/octet-stream")
                .header(HttpHeaders.CONTENT_DISPOSITION, org.springframework.http.ContentDisposition.attachment()
                        .filename(download.attachment().fileName(), StandardCharsets.UTF_8).build().toString())
                .header("X-Content-SHA256", download.attachment().contentHash()).body(download.bytes());
    }

    /** Only receives already-authorized published pages; output is text, never highlight HTML. */
    private static String searchSnippet(PageView page, Pattern query) {
        for (String source : List.of(page.body(), page.title(), page.key())) {
            var match = query.matcher(source);
            if (!match.find()) continue;
            int total = source.codePointCount(0, source.length());
            int hit = source.codePointCount(0, match.start());
            int hitLength = source.codePointCount(match.start(), match.end());
            int start = Math.max(0, hit - Math.min(40, Math.max(0, 160 - hitLength)));
            int end = Math.min(total, start + 160);
            String excerpt = source.substring(source.offsetByCodePoints(0, start), source.offsetByCodePoints(0, end)).replaceAll("\\s+", " ").strip();
            return (start > 0 ? "…" : "") + excerpt + (end < total ? "…" : "");
        }
        // Defensive fallback for a future search implementation with different match semantics.
        int end = page.body().offsetByCodePoints(0, Math.min(160, page.body().codePointCount(0, page.body().length())));
        return page.body().substring(0, end).replaceAll("\\s+", " ").strip() + (end < page.body().length() ? "…" : "");
    }

    @PostMapping("/previews")
    public PreviewView preview(@RequestBody PreviewInput input, HttpServletRequest request) {
        UiSessions.Session session = human(request);
        validateInput(input);
        // Verify even a new page's fixed scope before storing a preview.
        pages.list(scope, 0, 1);
        synchronized (previews) {
            previews.values().removeIf(value -> !clock.instant().isBefore(value.expiresAt()));
            for (Preview existing : previews.values()) {
                if (existing.sessionId().equals(session.id()) && existing.command().commandId().equals(input.commandId())) {
                    if (!existing.input().equals(input)) throw problem(409, "同一命令不能换用其他正文或版本");
                    if (existing.before() != null) page(existing.before().itemId(), existing.before().revision());
                    return existing.view();
                }
            }
            if (previews.size() >= 256) {
                // Reclaim only commands with a durable result; genuinely pending or unknown
                // previews keep their identity. Older completed clients use the receipt route.
                previews.values().removeIf(value -> pages.receipt(scope, value.command().commandId()).isPresent());
            }
            if (previews.size() >= 256) throw problem(429, "待确认变更过多，请稍后重试");
            String itemId = input.itemId() == null ? UUID.randomUUID().toString() : input.itemId();
            PageView before = input.itemId() == null ? null : page(itemId, null);
            if (!Objects.equals(before == null ? null : before.headEtag(), input.expectedHeadEtag())) {
                throw problem(409, "页面已有新版本，请保留草稿并重新比较");
            }
            List<Attachment> staged = new ArrayList<>();
            synchronized (uploads) {
                for (String id : input.uploadIds()) {
                    Upload upload = uploads.get(id);
                    if (upload == null || !upload.sessionId().equals(session.id()) || !clock.instant().isBefore(upload.expiresAt())) {
                        throw problem(410, "暂存附件已过期或来自其他会话，请保留草稿并重新上传附件");
                    }
                    if (!upload.attachment().itemId().equals(itemId)) throw problem(422, "暂存附件不属于当前页面");
                    staged.add(upload.attachment());
                }
            }
            List<Attachment> referenced = attachments.previewReferences(scope, itemId, input.body(), staged);
            SaveCommand unsigned = new SaveCommand(input.commandId(), itemId, input.expectedHeadEtag(), input.title(), input.body(), "", referenced);
            SaveCommand command = new SaveCommand(unsigned.commandId(), unsigned.itemId(), unsigned.expectedHeadEtag(), unsigned.title(), unsigned.body(), HumanPageRepository.targetHash(unsigned), referenced);
            String previewId = UUID.randomUUID().toString();
            Preview preview = new Preview(previewId, session.id(), input, command, before, clock.instant().plus(Duration.ofMinutes(10)));
            previews.put(previewId, preview);
            return preview.view();
        }
    }

    @PostMapping("/commits")
    public ResponseEntity<Map<String, Object>> commit(@RequestBody CommitInput input, HttpServletRequest request) {
        UiSessions.Session session = human(request);
        if (!sessions.writeEnabled()) throw problem(503, "写入门禁尚未开放，草稿仍保留在本机");
        Preview preview;
        synchronized (previews) { preview = previews.get(input.previewId()); }
        if (preview == null || !preview.sessionId().equals(session.id()) || !clock.instant().isBefore(preview.expiresAt())
                || !preview.command().commandId().equals(input.commandId()) || !preview.command().targetHash().equals(input.targetHash())) {
            throw problem(409, "确认内容与显示的变更不一致或已过期，请重新查看变更");
        }
        SaveReceipt saved = pages.save(scope, preview.command());
        if ("SAVED".equals(saved.status())) office.wake();
        return receiptResponse(saved);
    }

    @GetMapping("/receipts/{commandId}")
    public ResponseEntity<Map<String, Object>> receipt(@PathVariable("commandId") String commandId) {
        return receiptResponse(pages.receipt(scope, commandId).orElseThrow(() -> problem(404, "尚未找到此命令的持久化结果；请保留原命令与草稿")));
    }

    @GetMapping("/pages/{itemId}/export")
    public ResponseEntity<byte[]> export(@PathVariable("itemId") String itemId, @RequestParam(name = "revision", required = false) Long revision) {
        PageView page = page(itemId, revision);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"page-" + safeId(page.itemId()) + "-v" + page.revision() + ".md\"")
                .header(HttpHeaders.CONTENT_TYPE, "text/markdown;charset=UTF-8").body(page.body().getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/backups")
    public Map<String, Object> backups() throws java.io.IOException {
        pages.list(scope, 0, 1);
        List<Map<String, Object>> items = new ArrayList<>();
        if (Files.isDirectory(backupsDirectory)) try (var paths = Files.list(backupsDirectory)) {
            for (Path path : paths.filter(Files::isDirectory).sorted(java.util.Comparator.reverseOrder()).limit(100).toList()) {
                if (!path.getFileName().toString().matches("human-[A-Za-z0-9-]+")) continue;
                Path manifest = path.resolve("manifest.properties");
                if (!Files.isRegularFile(manifest)) continue;
                Properties metadata = new Properties();
                try (var stream = Files.newInputStream(manifest)) { metadata.load(stream); }
                items.add(Map.of("backupId", metadata.getProperty("backup.id", path.getFileName().toString()),
                        "status", "AVAILABLE", "createdAt", metadata.getProperty("created.at", ""), "path", path.toString()));
            }
        }
        return Map.of("items", items, "restoreInstructions", RESTORE);
    }

    @PostMapping("/backups")
    public synchronized Map<String, Object> createBackup() {
        pages.list(scope, 0, 1);
        String id = "human-" + UUID.randomUUID();
        var backup = backups.create(id);
        return Map.of("backupId", id, "status", "VERIFIED", "createdAt", backup.createdAt().toString(),
                "verifiedAt", clock.instant().toString(), "path", backupsDirectory.resolve(id).toString(), "restoreInstructions", RESTORE);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> invalid(IllegalArgumentException failure) {
        return ResponseEntity.unprocessableEntity().body(Map.of("code", "INVALID_INPUT", "message", "输入无效或超出允许范围"));
    }

    @ExceptionHandler(wiki.http.application.ApiException.class)
    public ResponseEntity<Map<String,Object>> searchProblem(wiki.http.application.ApiException failure) {
        return ResponseEntity.status(failure.status()).body(Map.of("status",failure.status().value(),"code",failure.code(),
                "message","CURSOR_INVALID".equals(failure.code())?"游标已失效，请重新搜索。":failure.status().value()==422?"搜索条件、范围或游标无效，请检查后重新搜索。":"搜索暂未完成，请核对会话及快照后重试。"));
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, Object>> failure(RuntimeException failure) {
        if (wiki.service.UiSessionFilter.exceedsLimit(failure)) return ResponseEntity.status(413).body(Map.of("code", "REQUEST_TOO_LARGE", "message", "请求内容超过此操作的大小限制"));
        if (failure instanceof org.springframework.http.converter.HttpMessageNotReadableException) return ResponseEntity.unprocessableEntity().body(Map.of("code", "INVALID_INPUT", "message", "请求正文格式无效"));
        if (failure instanceof ResponseStatusException status) return ResponseEntity.status(status.getStatusCode()).body(Map.of("message", Objects.toString(status.getReason(), "操作失败"), "status", status.getStatusCode().value()));
        String type = failure.getClass().getSimpleName();
        int status = switch (type) {
            case "ScopeDeniedException" -> 403;
            case "PageUnavailableException" -> 404;
            case "InvalidTargetHashException", "IdempotencyKeyReusedException" -> 409;
            default -> 503;
        };
        return ResponseEntity.status(status).body(Map.of("status", status, "code", type, "message", status == 409 ? "命令或版本冲突，请保留草稿并重新核对" : "操作未完成，请保留草稿并检查服务状态"));
    }

    private Map<String, Object> sessionView(UiSessions.Session session) {
        return Map.of("csrfToken", session.csrfToken(), "expiresAt", session.expiresAt().toString(),
                "scope", Map.of("namespaceId", scope.namespaceId(), "label", "我的知识库"),
                "dataDirectory", dataDirectory.toString(), "writeEnabled", sessions.writeEnabled());
    }
    private static UiSessions.Session human(HttpServletRequest request) {
        if (!(request.getAttribute(UiSessions.ATTRIBUTE) instanceof UiSessions.Session session)) throw problem(401, "需要有效的人类会话");
        return session;
    }
    private static String cookie(String id, Duration maxAge) {
        // HTTP is deliberately loopback-only; Secure cookies require an HTTPS deployment.
        return ResponseCookie.from(UiSessions.COOKIE, id).httpOnly(true).sameSite("Strict").path("/ui/").maxAge(maxAge).build().toString();
    }
    private static ResponseEntity<Map<String, Object>> receiptResponse(SaveReceipt receipt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("commandId", receipt.commandId()); body.put("status", "SAVED".equals(receipt.status()) ? "COMPLETED" : receipt.status());
        body.put("page", receipt.page()); body.put("message", receipt.message());
        return ResponseEntity.status("SAVED".equals(receipt.status()) ? 200 : "CONFLICTED".equals(receipt.status()) ? 409 : 202).body(body);
    }
    private static void validateInput(PreviewInput input) {
        if (input.commandId() == null || !input.commandId().matches("[A-Za-z0-9_-]{8,80}")
                || input.title() == null || input.title().isBlank() || input.title().length() > 512
                || input.body() == null || input.body().length() > 500_000
                || (input.itemId() != null && !input.itemId().matches("[A-Za-z0-9_.:-]{1,160}"))
                || (input.itemId() == null && input.expectedHeadEtag() != null)
                || input.uploadIds().size() > 100 || new java.util.HashSet<>(input.uploadIds()).size() != input.uploadIds().size()
                || (input.itemId() == null && !input.uploadIds().isEmpty())) throw problem(422, "标题、正文、页面标识、附件或命令标识无效");
    }
    private static void validatePage(int offset, int limit) {
        if (offset < 0 || offset > 100_000 || limit < 1 || limit > 100) throw problem(422, "分页超出允许范围");
    }
    private static String safeId(String id) { return id.replaceAll("[^A-Za-z0-9_-]", "_"); }
    private static ResponseStatusException problem(int status, String message) { return new ResponseStatusException(HttpStatus.valueOf(status), message); }
    public record TicketInput(String ticket) { }
    public record PreviewInput(String commandId, String itemId, String expectedHeadEtag, String title, String body, List<String> uploadIds) {
        public PreviewInput(String commandId, String itemId, String expectedHeadEtag, String title, String body) { this(commandId, itemId, expectedHeadEtag, title, body, List.of()); }
        public PreviewInput { uploadIds = uploadIds == null ? List.of() : List.copyOf(uploadIds); }
    }
    public record CommitInput(String previewId, String commandId, String targetHash) { }
    public record After(String title, String body, List<Attachment> attachments) { }
    public record SearchHit(String itemId, String key, String title, String body, long revision,
                            String headEtag, String contentHash, String updatedAt, String snippet,Map<String,Object> source,List<Map<String,Object>> sources) {
        public SearchHit(String itemId,String key,String title,String body,long revision,String headEtag,String contentHash,String updatedAt,String snippet) {
            this(itemId,key,title,body,revision,headEtag,contentHash,updatedAt,snippet,Map.of(),List.of());
        }
    }
    public record PreviewView(String previewId, String commandId, String itemId, String targetHash, PageView before, After after, String expiresAt) { }
    private record Preview(String id, String sessionId, PreviewInput input, SaveCommand command, PageView before, Instant expiresAt) {
        PreviewView view() { return new PreviewView(id, command.commandId(), command.itemId(), command.targetHash(), before, new After(command.title(), command.body(), command.attachments()), expiresAt.toString()); }
    }
    private record Upload(String sessionId, Attachment attachment, Instant expiresAt) { }
    static String attachmentHref(Attachment attachment, Long revision) {
        return "/ui/api/pages/" + attachment.itemId() + "/attachments/" + attachment.id() + (revision == null ? "" : "?revision=" + revision);
    }
}

