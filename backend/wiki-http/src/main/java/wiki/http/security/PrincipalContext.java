package wiki.http.security;

import wiki.http.application.port.SharedWikiS2Port.AuthorizedPrincipal;

public final class PrincipalContext {
    private static final ThreadLocal<AuthorizedPrincipal> CURRENT = new ThreadLocal<>();
    private PrincipalContext() { }
    public static void set(AuthorizedPrincipal principal) { CURRENT.set(principal); }
    public static AuthorizedPrincipal require() { AuthorizedPrincipal result = CURRENT.get(); if (result == null) throw wiki.http.application.ApiException.authenticationRequired(); return result; }
    public static void clear() { CURRENT.remove(); }
}
