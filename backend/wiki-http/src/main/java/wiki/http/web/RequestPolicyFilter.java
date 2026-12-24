package wiki.http.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/** Establishes correlation and rejects browser-originated API calls before authentication or body work. */
public final class RequestPolicyFilter extends OncePerRequestFilter {
    public static final String UI_BOUNDARY_VERIFIED = "wiki.ui.boundaryVerified";
    public static boolean verifiedUiRequest(HttpServletRequest request) {
        String path = request.getRequestURI();
        return (path.equals("/ui") || path.startsWith("/ui/"))
                && Boolean.TRUE.equals(request.getAttribute(UI_BOUNDARY_VERIFIED));
    }
    private final ObjectMapper json;
    public RequestPolicyFilter(ObjectMapper json) { this.json = json; }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain chain) throws ServletException, IOException {
        String requestId = request.getHeader("X-Request-Id");
        if (requestId == null || requestId.isBlank()) requestId = "req_" + UUID.randomUUID();
        if (requestId.length() > 512) {
            writeProblem(response, requestId.substring(0, 512), 422, "VALIDATION_FAILED", false, "X-Request-Id exceeds 512 characters");
            return;
        }
        request.setAttribute(RequestContext.REQUEST_ID_ATTRIBUTE, requestId);
        response.setHeader("X-Request-Id", requestId);
        if (request.getHeader("Origin") != null && !verifiedUiRequest(request)) {
            writeProblem(response, requestId, 403, "EGRESS_DENIED", false, "Browser Origin requests are not accepted");
            return;
        }
        chain.doFilter(request, response);
    }

    private void writeProblem(
            HttpServletResponse response,
            String requestId,
            int status,
            String code,
            boolean retryable,
            String title) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), new ApiDtos.ProblemResponse(
                "https://errors.shared-wiki.local/" + code.toLowerCase().replace('_', '-'),
                title,
                status,
                code,
                retryable,
                requestId,
                Map.of()));
    }
}
