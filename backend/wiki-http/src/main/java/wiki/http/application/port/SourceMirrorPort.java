package wiki.http.application.port;

import java.util.Map;

/** Explicitly scoped source lifecycle commands; no human impersonation or arbitrary file route. */
public interface SourceMirrorPort {
    Map<String,Object> stageSourceAttachment(SharedWikiS2Port.AuthorizedPrincipal principal, String vaultKey, String path, String itemId, String sourceHash, String mediaType, byte[] bytes);
    Map<String,Object> syncSource(SharedWikiS2Port.CommandContext command, SharedWikiS2Port.AuthorizedPrincipal principal, Map<String,Object> body);
    Map<String,Object> sourceOverview(SharedWikiS2Port.AuthorizedPrincipal principal, int offset, int limit, String vaultId, String pathPrefix);
}
