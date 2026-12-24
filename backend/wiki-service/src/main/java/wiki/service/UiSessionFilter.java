package wiki.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ReadListener;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Map;
import org.springframework.web.filter.OncePerRequestFilter;
import wiki.http.web.RequestPolicyFilter;

/** Exact /ui namespace only. The legacy Agent filters skip only a request proven by this boundary. */
public final class UiSessionFilter extends OncePerRequestFilter {
    private final UiSessions sessions;
    private final ObjectMapper json;
    public UiSessionFilter(UiSessions sessions, ObjectMapper json) { this.sessions = sessions; this.json = json; }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                             FilterChain chain) throws IOException, ServletException {
        String path = request.getRequestURI();
        if (!(path.equals("/ui") || path.startsWith("/ui/"))) { chain.doFilter(request, response); return; }
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'; object-src 'none'");
        if (!sessions.enabled()) { reject(response, 404, "WORKBENCH_DISABLED", "工作台尚未启用"); return; }
        String origin = "http://127.0.0.1:" + request.getLocalPort();
        if (!"127.0.0.1".equals(request.getRemoteAddr())
                || !singleHeader(request, "Host", "127.0.0.1:" + request.getLocalPort())
                || path.contains("%") || path.contains(";") || path.contains("\\") || path.contains("//")
                || java.util.Arrays.stream(path.split("/", -1)).anyMatch(segment -> segment.equals(".") || segment.equals(".."))
                || (request.getHeader("Origin") != null && !singleHeader(request, "Origin", origin))
                || "cross-site".equals(request.getHeader("Sec-Fetch-Site"))) {
            reject(response, 403, "ORIGIN_DENIED", "仅允许本机同源工作台请求"); return;
        }
        boolean post = "POST".equals(request.getMethod());
        if (!(post || "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))) {
            reject(response, 405, "METHOD_DENIED", "不支持此操作"); return;
        }
        boolean upload = post && path.matches("/ui/api/pages/[A-Za-z0-9_.:-]{1,160}/uploads");
        boolean zipImport = post && path.equals("/ui/api/imports/preflight/zip");
        String requiredType = upload ? "application/octet-stream" : zipImport ? "application/zip" : "application/json";
        String suppliedType = request.getContentType() == null ? "" : request.getContentType().split(";", 2)[0].strip().toLowerCase(java.util.Locale.ROOT);
        long maximum = upload ? 32L * 1024 * 1024 : zipImport ? 52L * 1024 * 1024 : 1_048_576L;
        if (post && (!singleHeader(request, "Origin", origin) || !requiredType.equals(suppliedType))) {
            reject(response, 403, "ORIGIN_DENIED", "写操作需要同源且匹配路由的内容类型"); return;
        }
        if (request.getContentLengthLong() > maximum) { reject(response, 413, "REQUEST_TOO_LARGE", "请求内容超过此操作的大小限制"); return; }
        if (path.startsWith("/ui/api/") && !(post && path.equals("/ui/api/session/exchange"))) {
            UiSessions.Session session = null;
            int matching = 0;
            if (request.getCookies() != null) for (Cookie cookie : request.getCookies()) {
                if (UiSessions.COOKIE.equals(cookie.getName())) { matching++; session = sessions.find(cookie.getValue()); }
            }
            if (matching != 1 || session == null) { reject(response, 401, "SESSION_REQUIRED", "请在 Office Wiki 窗口打开工作台"); return; }
            if (post && !constantEqual(session.csrfToken(), request.getHeader("X-CSRF-Token"))) {
                reject(response, 403, "CSRF_DENIED", "会话校验失败，请刷新页面"); return;
            }
            request.setAttribute(UiSessions.ATTRIBUTE, session);
        } else if (post && !path.equals("/ui/api/session/exchange")) {
            reject(response, 404, "NOT_FOUND", "操作不存在"); return;
        }
        request.setAttribute(RequestPolicyFilter.UI_BOUNDARY_VERIFIED, Boolean.TRUE);
        chain.doFilter(post ? new LimitedRequest(request, maximum) : request, response);
    }

    private static boolean singleHeader(HttpServletRequest request, String name, String expected) {
        var values = Collections.list(request.getHeaders(name));
        return values.size() == 1 && expected.equals(values.get(0));
    }
    private static boolean constantEqual(String expected, String actual) {
        return actual != null && actual.length() <= 128 && MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), actual.getBytes(StandardCharsets.US_ASCII));
    }
    private void reject(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status); response.setContentType("application/problem+json;charset=UTF-8");
        json.writeValue(response.getOutputStream(), Map.of("status", status, "code", code, "message", message, "title", message));
    }

    /** Includes chunked requests: Content-Length is not trusted as the only bound. */
    private static final class LimitedRequest extends HttpServletRequestWrapper {
        private ServletInputStream input;
        private final long maximum;
        LimitedRequest(HttpServletRequest request, long maximum) { super(request); this.maximum = maximum; }
        @Override public ServletInputStream getInputStream() throws IOException {
            if (input == null) {
                ServletInputStream delegate = super.getInputStream();
                input = new ServletInputStream() {
                    private long count;
                    @Override public int read() throws IOException {
                        int value = delegate.read();
                        if (value >= 0 && ++count > maximum) throw new RequestTooLargeException();
                        return value;
                    }
                    @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
                        if (length == 0) return 0;
                        int read = delegate.read(bytes, offset, (int) Math.min(length, maximum - count + 1));
                        if (read > 0 && (count += read) > maximum) throw new RequestTooLargeException();
                        return read;
                    }
                    @Override public void close() throws IOException { delegate.close(); }
                    @Override public boolean isFinished() { return delegate.isFinished(); }
                    @Override public boolean isReady() { return delegate.isReady(); }
                    @Override public void setReadListener(ReadListener listener) { delegate.setReadListener(listener); }
                };
            }
            return input;
        }
        @Override public java.io.BufferedReader getReader() throws IOException {
            return new java.io.BufferedReader(new java.io.InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
    public static final class RequestTooLargeException extends IOException {
        public RequestTooLargeException() { super("workbench request exceeds route limit"); }
    }
    public static boolean exceedsLimit(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) if (cause instanceof RequestTooLargeException) return true;
        return false;
    }
}

