package wiki.workbench;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import wiki.core.proposal.ProposalContentHash;
import wiki.service.UiSessionFilter;
import wiki.service.UiSessions;
import wiki.storage.sqlite.HumanImportRepository;
import wiki.storage.sqlite.HumanPageRepository;
import wiki.storage.sqlite.HumanPageRepository.PageView;
import wiki.storage.sqlite.HumanPageRepository.SaveCommand;
import wiki.storage.sqlite.HumanPageRepository.Scope;
import wiki.storage.sqlite.MarkdownPageLinks;
import wiki.storage.sqlite.PageAttachmentRepository;
import wiki.storage.sqlite.PageAttachmentRepository.Attachment;

/** Human-only portable content. A preview grants no general-purpose file or namespace authority. */
@RestController
@RequestMapping("/ui/api")
public final class PortableContentController {
    private final HumanPageRepository pages;
    private final PageAttachmentRepository attachments;
    private final HumanImportRepository imports;
    private final wiki.service.semantic.OfficeSearch search;
    private final Scope scope;
    private final UiSessions sessions;
    private final Clock clock;
    private final Map<String, Pending> pending = new HashMap<>();

    public PortableContentController(HumanPageRepository pages, PageAttachmentRepository attachments,
                                     HumanImportRepository imports, Scope scope, UiSessions sessions, Clock clock, wiki.service.semantic.OfficeSearch search) {
        this.search = search;
        this.pages = pages; this.attachments = attachments; this.imports = imports;
        this.scope = scope; this.sessions = sessions; this.clock = clock;
    }

    @PostMapping(value = "/imports/preflight/zip", consumes = "application/zip")
    public PreflightView zip(@RequestParam("commandId") String commandId,
                              @RequestParam(name = "skipConflicts", defaultValue = "false") boolean skipConflicts,
                              @RequestBody byte[] bytes, HttpServletRequest request) {
        validateCommand(commandId);
        if (bytes.length > PortableArchive.MAX_ARCHIVE) throw problem(413, "ZIP输入超过52MiB");
        String hash = inputHash(commandId, skipConflicts, "zip", PortableArchive.hash(bytes));
        return prepare(human(request), commandId, skipConflicts, hash, () -> PortableArchive.read(bytes));
    }

    @PostMapping("/imports/preflight/markdown")
    public PreflightView markdown(@RequestBody MarkdownInput input, HttpServletRequest request) {
        validateCommand(input.commandId());
        if (input.files() == null || input.files().isEmpty() || input.files().size() > 100
                || input.files().stream().anyMatch(file -> file == null || file.name() == null || file.body() == null)) throw problem(422, "请选择1至100个有效UTF-8 Markdown文件");
        String hash = inputHash(input.commandId(), input.skipConflicts(), "markdown", input.files().stream()
                .map(file -> Map.of("name", file.name(), "body", file.body())).toList());
        return prepare(human(request), input.commandId(), input.skipConflicts(), hash, () -> PortableArchive.markdown(input.files()));
    }

    private synchronized PreflightView prepare(UiSessions.Session session, String commandId, boolean skip,
                                                String inputHash, Supplier<PortableArchive.Bundle> source) {
        if (!sessions.writeEnabled()) throw problem(503, "写入门禁尚未开放");
        Set<String> currentTitles = imports.visibleTitles(scope);
        pending.values().removeIf(value -> !clock.instant().isBefore(value.expiresAt()) || sessions.find(value.sessionId()) == null);
        for (Pending prior : pending.values()) {
            if (prior.sessionId().equals(session.id()) && prior.view().commandId().equals(commandId)) {
                if (!prior.inputHash().equals(inputHash)) throw problem(409, "同一命令不能换用其他文件或跳过策略");
                return prior.view();
            }
        }
        if (imports.receipt(scope, commandId).isPresent()) throw problem(409, "该导入命令已完成，请查询原批次收据");
        if (pending.size() >= 4) throw problem(429, "待确认导入过多，请稍后重试");
        PortableArchive.Bundle bundle = source.get();
        List<Conflict> conflicts = new ArrayList<>(); List<PortableArchive.Page> selected = new ArrayList<>();
        Set<String> names = new HashSet<>(currentTitles);
        for (var page : bundle.pages()) {
            if (!names.add(HumanImportRepository.normalizedTitle(page.title()))) conflicts.add(new Conflict(page.path(), page.title(), "当前主题或本批次已有同名页；不会覆盖"));
            else selected.add(page);
        }
        Map<String, String> byPath = new LinkedHashMap<>(), bySource = new LinkedHashMap<>();
        for (var page : selected) {
            String id = identity(commandId, "page/" + page.path());
            byPath.put(page.path(), id); bySource.put(page.sourceItemId(), id);
        }
        Set<String> warnings = new LinkedHashSet<>(bundle.warnings());
        List<PagePreview> views = new ArrayList<>(); List<HumanImportRepository.ImportPage> commands = new ArrayList<>();
        long logicalBytes = 0; int attachmentCount = 0;
        for (var page : selected) {
            String itemId = byPath.get(page.path()); Map<String, Attachment> assets = new LinkedHashMap<>();
            for (var asset : page.assets()) {
                if (assets.containsKey(asset.path())) throw problem(422, "同页附件路径重复");
                Attachment staged = imports.stageAttachment(scope, identity(commandId, "attachment/" + page.path() + "/" + asset.sourceId()),
                        itemId, asset.fileName(), asset.mediaType(), asset.bytes());
                assets.put(asset.path(), staged);
            }
            String body = MarkdownTransfer.rewrite(page.body(), href -> {
                String stableTarget = MarkdownPageLinks.target(href).orElse(null);
                if (stableTarget != null) {
                    String mapped = bySource.get(stableTarget);
                    if (mapped != null) return "#page/" + mapped;
                    warnings.add(page.path() + "：未导入的内部页面链接已保留标签并禁用跳转"); return "#";
                }
                String target = PortableArchive.resolve(page.path(), href);
                if (target != null && byPath.containsKey(target)) {
                    if (href.contains("#")) warnings.add(page.path() + "：页面内标题锚点未迁移，链接落到目标页");
                    return "#page/" + byPath.get(target);
                }
                if (target != null && assets.containsKey(target)) return WorkbenchController.attachmentHref(assets.get(target), null);
                if (isLocalFileLink(href)) {
                    warnings.add(page.path() + "：未携带、已跳过或不支持的本地链接已禁用跳转"); return "#";
                }
                return null;
            });
            List<Attachment> referenced = attachments.previewReferences(scope, itemId, body, List.copyOf(assets.values()));
            logicalBytes += body.getBytes(StandardCharsets.UTF_8).length;
            for (var attachment : referenced) logicalBytes += attachment.byteLength();
            if (logicalBytes > PortableArchive.MAX_TOTAL) throw problem(422, "按页面引用计的导入内容超过50MiB；请拆分批次");
            attachmentCount += referenced.size();
            SaveCommand unsigned = new SaveCommand(identity(commandId, "command/" + page.path()), itemId, null, page.title(), body, "", referenced);
            SaveCommand command = new SaveCommand(unsigned.commandId(), itemId, null, page.title(), body, HumanPageRepository.targetHash(unsigned), referenced);
            commands.add(new HumanImportRepository.ImportPage(page.path(), command));
            views.add(new PagePreview(page.path(), itemId, page.title(), body, page.sourceItemId(), page.revision(), referenced));
        }
        boolean canCommit = !commands.isEmpty() && (conflicts.isEmpty() || skip);
        List<String> skipped = skip ? conflicts.stream().map(Conflict::path).toList() : List.of();
        HumanImportRepository.Batch batch = null; String targetHash = inputHash;
        if (canCommit) {
            var unsigned = new HumanImportRepository.Batch(commandId, commands, skipped, "");
            targetHash = HumanImportRepository.targetHash(unsigned);
            batch = new HumanImportRepository.Batch(commandId, commands, skipped, targetHash);
        }
        String id = UUID.randomUUID().toString(); Instant expires = clock.instant().plus(Duration.ofMinutes(10));
        PreflightView view = new PreflightView(id, commandId, targetHash, expires.toString(), scope.namespaceId(), views.size(),
                attachmentCount, bundle.totalBytes(), List.copyOf(views), List.copyOf(conflicts), skipped, List.copyOf(warnings), canCommit);
        pending.put(id, new Pending(session.id(), inputHash, expires, view, batch));
        return view;
    }

    @PostMapping("/imports/commits")
    public HumanImportRepository.Receipt commit(@RequestBody CommitInput input, HttpServletRequest request) {
        UiSessions.Session session = human(request); validateCommand(input.commandId());
        if (!sessions.writeEnabled()) throw problem(503, "写入门禁尚未开放");
        if (input.targetHash() == null || !input.targetHash().matches("sha256:[0-9a-f]{64}")) throw problem(422, "批次确认hash无效");
        // An expired/lost in-memory preview cannot hide a previously committed durable receipt.
        var completed = imports.receipt(scope, input.commandId(), input.targetHash());
        if (completed.isPresent()) { releasePending(session.id(), input.commandId()); return completed.get(); }
        Pending preview;
        synchronized (this) { preview = pending.get(input.previewId()); }
        if (preview == null || !preview.sessionId().equals(session.id()) || !clock.instant().isBefore(preview.expiresAt())) throw problem(410, "预检已过期或服务已重启；原命令尚无持久结果，请重新预检");
        if (preview.batch() == null || !preview.view().canCommit() || !input.commandId().equals(preview.batch().commandId())
                || !input.targetHash().equals(preview.batch().targetHash())) throw problem(409, "确认内容或冲突策略与显示的批次不一致");
        var receipt = imports.commit(scope, preview.batch());
        search.wake();
        releasePending(session.id(), input.commandId());
        return receipt;
    }

    @PostMapping("/imports/previews/{previewId}/cancel")
    public synchronized Map<String, String> cancel(@PathVariable("previewId") String previewId, HttpServletRequest request) {
        UiSessions.Session session = human(request);
        Pending preview = pending.get(previewId);
        if (preview != null && preview.sessionId().equals(session.id())) pending.remove(previewId);
        // Only a session-owned temporary preview is released; no published data or durable receipt is deleted.
        return Map.of("status", "CANCELLED");
    }

    private synchronized void releasePending(String sessionId, String commandId) {
        pending.values().removeIf(value -> value.sessionId().equals(sessionId) && value.view().commandId().equals(commandId));
    }

    @GetMapping("/imports/receipts/{commandId}")
    public HumanImportRepository.Receipt receipt(@PathVariable("commandId") String commandId) {
        validateCommand(commandId);
        return imports.receipt(scope, commandId).orElseThrow(() -> problem(404, "尚未找到该批次收据；不要自动换用新命令重复导入"));
    }

    @PostMapping("/exports")
    public ResponseEntity<byte[]> export(@RequestBody ExportInput input, HttpServletRequest request) {
        human(request);
        if (input.pages() == null || input.pages().isEmpty() || input.pages().size() > 100) throw problem(422, "请选择1至100页及其确切版本");
        Map<String, PageView> selected = new LinkedHashMap<>(); Map<String, String> paths = new LinkedHashMap<>(); int ordinal = 1;
        for (Selection selection : input.pages()) {
            if (selection == null || selection.revision() == null || selection.revision() < 1 || selected.containsKey(selection.itemId())) throw problem(422, "页面选择重复或未固定版本");
            PageView page = pages.read(scope, selection.itemId(), selection.revision()).orElseThrow(HumanPageRepository.PageUnavailableException::new);
            selected.put(page.itemId(), page); paths.put(page.itemId(), "pages/page-" + String.format(java.util.Locale.ROOT, "%03d", ordinal++) + ".md");
        }
        List<PortableArchive.Page> exported = new ArrayList<>(); List<String> warnings = new ArrayList<>(); long total = 0;
        for (PageView page : selected.values()) {
            List<PortableArchive.Asset> assets = new ArrayList<>(); Map<String, String> attachmentLinks = new HashMap<>();
            String pagePath = paths.get(page.itemId()); int assetOrdinal = 1;
            for (Attachment attachment : attachments.list(scope, page.itemId(), page.revision())) {
                var download = attachments.read(scope, page.itemId(), attachment.id(), page.revision());
                String assetPath = "attachments/" + pagePath.substring(6, pagePath.length() - 3) + "-" + assetOrdinal++ + ".bin";
                assets.add(new PortableArchive.Asset(attachment.id(), assetPath, attachment.fileName(), attachment.mediaType(), download.bytes()));
                attachmentLinks.put(WorkbenchController.attachmentHref(attachment, null), "../" + assetPath);
                total += attachment.byteLength();
                if (total > PortableArchive.MAX_TOTAL) throw problem(422, "所选内容超过50MiB，请减少选择");
            }
            String body = MarkdownTransfer.rewrite(page.body(), href -> {
                if (attachmentLinks.containsKey(href)) return attachmentLinks.get(href);
                String target = MarkdownPageLinks.target(href).orElse(null);
                if (target == null) return null;
                if (paths.containsKey(target)) return paths.get(target).substring(6);
                warnings.add(pagePath + "：未选择的内部页面链接已保留标签并禁用跳转"); return "#";
            });
            total += body.getBytes(StandardCharsets.UTF_8).length;
            if (total > PortableArchive.MAX_TOTAL) throw problem(422, "所选内容超过50MiB，请减少选择");
            exported.add(new PortableArchive.Page(pagePath, page.itemId(), page.revision(), page.title(), body, List.copyOf(assets)));
        }
        byte[] archive = PortableArchive.write(exported, List.copyOf(new LinkedHashSet<>(warnings)));
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/zip")
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"wiki-content.zip\"")
                .header("X-Content-SHA256", PortableArchive.hash(archive)).body(archive);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> invalid(IllegalArgumentException failure) {
        return ResponseEntity.unprocessableEntity().body(Map.of("code", "INVALID_CONTENT", "message", Objects.toString(failure.getMessage(), "内容包无效")));
    }
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, Object>> failure(RuntimeException failure) {
        if (UiSessionFilter.exceedsLimit(failure)) return ResponseEntity.status(413).body(Map.of("code", "REQUEST_TOO_LARGE", "message", "请求内容超过此操作的大小限制"));
        if (failure instanceof org.springframework.http.converter.HttpMessageNotReadableException) return ResponseEntity.unprocessableEntity().body(Map.of("code", "INVALID_CONTENT", "message", "请求正文格式无效"));
        if (failure instanceof ResponseStatusException status) return ResponseEntity.status(status.getStatusCode()).body(Map.of("status", status.getStatusCode().value(), "message", Objects.toString(status.getReason(), "操作未完成")));
        int status = failure instanceof HumanPageRepository.ScopeDeniedException ? 403 : failure instanceof HumanPageRepository.PageUnavailableException ? 404
                : failure instanceof HumanImportRepository.BatchConflictException || failure instanceof HumanPageRepository.InvalidTargetHashException
                || failure.getClass().getSimpleName().equals("IdempotencyKeyReusedException") ? 409 : 503;
        return ResponseEntity.status(status).body(Map.of("status", status, "code", failure.getClass().getSimpleName(), "message",
                status == 409 ? "批次目标、权限或命令已改变；未发布新批次，请保留原命令并核对收据" : "操作未完成；请保留原文件和批次命令，检查权限或服务状态"));
    }
    private static boolean isLocalFileLink(String href) {
        if (href == null || href.isEmpty() || href.startsWith("#")) return false;
        try { java.net.URI uri = new java.net.URI(href); return !uri.isAbsolute() && uri.getRawAuthority() == null; }
        catch (java.net.URISyntaxException failure) { return true; }
    }
    private static String inputHash(String command, boolean skip, String format, Object content) {
        return ProposalContentHash.canonicalWireHash(Map.of("commandId", command, "skipConflicts", skip, "format", format, "content", content)).value();
    }
    private String identity(String command, String path) {
        return "import-" + PortableArchive.hash((scope.vaultId() + "\n" + scope.namespaceId() + "\n" + scope.principal() + "\n" + command + "\n" + path).getBytes(StandardCharsets.UTF_8)).substring(7, 39);
    }
    private static void validateCommand(String command) { if (command == null || !command.matches("[A-Za-z0-9_-]{8,80}")) throw problem(422, "导入命令标识无效"); }
    private static UiSessions.Session human(HttpServletRequest request) {
        if (!(request.getAttribute(UiSessions.ATTRIBUTE) instanceof UiSessions.Session session)) throw problem(401, "需要有效的人类会话"); return session;
    }
    private static ResponseStatusException problem(int code, String message) { return new ResponseStatusException(HttpStatus.valueOf(code), message); }
    public record MarkdownInput(String commandId, boolean skipConflicts, List<PortableArchive.MarkdownFile> files) { }
    public record CommitInput(String previewId, String commandId, String targetHash) { }
    public record Selection(String itemId, Long revision) { }
    public record ExportInput(List<Selection> pages) { }
    public record Conflict(String path, String title, String reason) { }
    public record PagePreview(String path, String itemId, String title, String body, String sourceItemId, Long sourceRevision, List<Attachment> attachments) { }
    public record PreflightView(String previewId, String commandId, String targetHash, String expiresAt, String namespaceId,
                                int pageCount, int attachmentCount, long totalBytes, List<PagePreview> pages,
                                List<Conflict> conflicts, List<String> skippedPaths, List<String> warnings, boolean canCommit) { }
    private record Pending(String sessionId, String inputHash, Instant expiresAt, PreflightView view, HumanImportRepository.Batch batch) { }
}
