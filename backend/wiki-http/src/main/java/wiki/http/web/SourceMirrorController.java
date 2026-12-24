package wiki.http.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import wiki.http.application.ApiException;
import wiki.http.application.port.SharedWikiS2Port;
import wiki.http.application.port.SourceMirrorPort;
import wiki.http.security.PrincipalContext;

@RestController
@RequestMapping("/api/wiki/v1")
public final class SourceMirrorController {
    private final SharedWikiS2Port service;
    public SourceMirrorController(SharedWikiS2Port service) { this.service = service; }

    @PutMapping(value="/source-mirror-attachments",consumes="application/octet-stream")
    public Map<String,Object> stage(HttpServletRequest request,
            @RequestParam(name="vaultKey") String vaultKey, @RequestParam(name="relativePath") String path,
            @RequestParam(name="itemId") String itemId, @RequestParam(name="sourceHash") String sourceHash,
            @RequestParam(name="mediaType") String mediaType) throws java.io.IOException {
        var principal=PrincipalContext.require();
        if(!principal.scopes().contains("wiki.source.sync") || !principal.principal().agentAppId().value().equals("app.codex.wiki.sources.sync")) throw ApiException.scopeDenied();
        final int max=32*1024*1024;
        if(request.getContentLengthLong()>max) throw ApiException.validation("source attachment exceeds 32 MiB");
        byte[] bytes=request.getInputStream().readNBytes(max+1);
        if(bytes.length>max) throw ApiException.validation("source attachment exceeds 32 MiB");
        return port().stageSourceAttachment(principal,vaultKey,path,itemId,sourceHash,mediaType,bytes);
    }

    @PostMapping("/source-mirrors:sync")
    public Map<String,Object> sync(HttpServletRequest request, @RequestHeader("Idempotency-Key") String id, @RequestBody Map<String,Object> body) {
        var principal = PrincipalContext.require();
        if (!principal.scopes().contains("wiki.source.sync")) throw ApiException.scopeDenied();
        return port().syncSource(new SharedWikiS2Port.CommandContext(id, id), principal, body);
    }

    @GetMapping("/overview")
    public Map<String,Object> overview(@RequestParam(name="offset",defaultValue="0") int offset, @RequestParam(name="limit",defaultValue="50") int limit,
                                      @RequestParam(name="vaultId",required=false) String vaultId, @RequestParam(name="pathPrefix",required=false) String pathPrefix) {
        var principal = PrincipalContext.require();
        if (!principal.scopes().contains("wiki.read")) throw ApiException.scopeDenied();
        return port().sourceOverview(principal, offset, limit, vaultId, pathPrefix);
    }

    @GetMapping("/source-editor-access")
    public Map<String,Object> editorAccess() {
        var principal = PrincipalContext.require();
        if (!principal.scopes().contains("wiki.source.edit") || !principal.principal().agentAppId().value().equals("app.codex.wiki.sources.editor")) throw ApiException.scopeDenied();
        return Map.of("authorized", true, "capability", "wiki.source.edit", "policyEpoch", principal.policyEpoch());
    }

    private SourceMirrorPort port() { if (service instanceof SourceMirrorPort source) return source; throw ApiException.serviceNotReady(); }
}
