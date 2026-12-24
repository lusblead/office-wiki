package wiki.core.reuse;

/** Current resolution of a previous manifest entry; current policy and revocation always win. */
public enum ReuseResolution {
    REUSED_UNCHANGED, REUSED_UPDATED, NEWLY_RETRIEVED, CONFLICTING, UNAVAILABLE
}
