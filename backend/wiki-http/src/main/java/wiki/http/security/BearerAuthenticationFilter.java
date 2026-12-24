package wiki.http.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import wiki.http.application.ApiException;
import wiki.http.application.port.SharedWikiS2Port;
import wiki.http.web.ApiDtos;
import wiki.http.web.RequestContext;

/** Authenticates a signed token then forces a current metadata lookup before any controller work. */
public final class BearerAuthenticationFilter extends OncePerRequestFilter {
    private static final Set<String> PUBLIC_GET = Set.of("/live", "/api/wiki/v1/openapi.json");
    private static final Set<String> PUBLIC_POST = Set.of("/api/wiki/v1/auth/token", "/api/wiki/v1/registration-requests");
    private final HmacTokenService tokens;
    private final SharedWikiS2Port service;
    private final ObjectMapper json;

    public BearerAuthenticationFilter(HmacTokenService tokens, SharedWikiS2Port service, ObjectMapper json) {
        this.tokens = tokens;
        this.service = service;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return wiki.http.web.RequestPolicyFilter.verifiedUiRequest(request)
                || ("GET".equals(request.getMethod()) && PUBLIC_GET.contains(request.getRequestURI()))
                || ("POST".equals(request.getMethod()) && PUBLIC_POST.contains(request.getRequestURI()));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain chain) throws ServletException, IOException {
        try {
            String header = request.getHeader("Authorization");
            if (header == null || !header.startsWith("Bearer ") || header.length() == "Bearer ".length()) {
                throw ApiException.authenticationRequired();
            }
            var presented = tokens.verify(header.substring("Bearer ".length()));
            String scope = requiredScope(request);
            if (scope == null) {
                throw ApiException.notFound();
            }
            PrincipalContext.set(service.authorize(presented, scope));
            chain.doFilter(request, response);
        } catch (ApiException failure) {
            writeProblem(response, request, failure);
        } finally {
            PrincipalContext.clear();
        }
    }

    private String requiredScope(HttpServletRequest request) {
        String path = request.getRequestURI();
        if ("/ready".equals(path) || "/api/wiki/v1/meta".equals(path) || "/api/wiki/v1/capabilities".equals(path)) {
            return "wiki.meta";
        }
        if ("POST".equals(request.getMethod()) && ("/api/wiki/v1/admin/cli-session".equals(path)
                || "/api/wiki/v1/admin/stop".equals(path))) return "wiki.admin";
        if ("/api/wiki/v1/admin/registration-requests".equals(path)
                || "/api/wiki/v1/admin/credentials:rotate".equals(path)
                || "/api/wiki/v1/admin/credentials:revoke".equals(path)
                || "/api/wiki/v1/admin/backups".equals(path)
                || "/api/wiki/v1/admin/index:rebuild".equals(path)
                || "/api/wiki/v1/admin/health".equals(path)) return "wiki.admin";
        if ("/api/wiki/v1/search".equals(path)) return "wiki.search";
        if ("/api/wiki/v1/source-mirrors:sync".equals(path) || "/api/wiki/v1/source-mirror-attachments".equals(path)) return "wiki.source.sync";
        if ("/api/wiki/v1/source-editor-access".equals(path)) return "wiki.source.edit";
        if ("/api/wiki/v1/overview".equals(path)) return "wiki.read";
        if ("/api/wiki/v1/source-artifacts".equals(path)) return "wiki.source.ingest";
        if ("/api/wiki/v1/events".equals(path)) return "wiki.read";
        if ("/api/wiki/v1/proposals".equals(path)) return "POST".equals(request.getMethod()) ? "wiki.propose" : null;
        if (path.matches("/api/wiki/v1/proposals/[^/:]+(?:/diff)?")) return "wiki.propose.read";
        if (path.matches("/api/wiki/v1/proposals/[^/]+/write-grant")) return "wiki.commit.approved";
        if (path.matches("/api/wiki/v1/proposals/[^/]+:(?:validate|submit|rebase)")) return "wiki.propose";
        if (path.matches("/api/wiki/v1/proposals/[^/]+:(?:approve|reject)")) return "wiki.review";
        if (path.matches("/api/wiki/v1/proposals/[^/]+:commit")) return "wiki.commit.approved";
        if (path.matches("/api/wiki/v1/proposals/[^/]+/write-grant:revoke")) return "wiki.review";
        if (path.equals("/api/wiki/v1/snapshots")
                || path.equals("/api/wiki/v1/relations:traverse")
                || path.equals("/api/wiki/v1/backlinks:query")
                || path.equals("/api/wiki/v1/context-packs:build")
                || path.equals("/api/wiki/v1/reuse-manifests")
                || path.matches("/api/wiki/v1/reuse-manifests/[^/]+(?:/entries|:finalize)?")
                || path.matches("/api/wiki/v1/snapshots/[^/]+")
                || path.startsWith("/api/wiki/v1/items/")
                || path.startsWith("/api/wiki/v1/pages/")
                || path.startsWith("/api/wiki/v1/claims/")
                || path.startsWith("/api/wiki/v1/representations/")) return "wiki.read";
        return null;
    }

    private void writeProblem(HttpServletResponse response, HttpServletRequest request, ApiException failure) throws IOException {
        response.setStatus(failure.status().value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        Object requestId = request.getAttribute(RequestContext.REQUEST_ID_ATTRIBUTE);
        json.writeValue(response.getOutputStream(), new ApiDtos.ProblemResponse(
                "https://errors.shared-wiki.local/" + failure.code().toLowerCase().replace('_', '-'),
                failure.getMessage(),
                failure.status().value(),
                failure.code(),
                failure.retryable(),
                requestId == null ? null : requestId.toString(),
                Map.of()));
    }
}
