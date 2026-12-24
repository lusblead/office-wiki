package wiki.http.web;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import wiki.http.application.port.SharedWikiS2Port;
import wiki.http.security.PrincipalContext;

@RestController
public final class OperationalController {
    private final SharedWikiS2Port service;
    public OperationalController(SharedWikiS2Port service) { this.service = service; }
    @GetMapping("/live") public ApiDtos.LiveResponse live() { return new ApiDtos.LiveResponse(true); }
    @GetMapping("/ready") public ApiDtos.ReadyResponse ready() { requireScope("wiki.meta"); var health = service.health(); boolean ready = "READY".equals(health.status()); return new ApiDtos.ReadyResponse(ready, health.status(), health.schemaVersion(), health.migrationState(), health.degradedReasons()); }
    @GetMapping("/api/wiki/v1/admin/health") public ApiDtos.AdminHealthResponse health() { requireScope("wiki.admin"); var value = service.health(); return new ApiDtos.AdminHealthResponse(value.status(), value.canonicalDb(), value.index(), value.artifacts(), Map.of("checkpointAgeSeconds", 0), value.pendingOperations(), value.outboxBacklog(), value.diskFreeBytes(), value.degradedReasons(), value.checkedAt()); }
    private void requireScope(String scope) { if (!PrincipalContext.require().scopes().contains(scope)) throw wiki.http.application.ApiException.scopeDenied(); }
}
