package wiki.core.port;

import wiki.core.reuse.ReuseManifest;
import wiki.core.reuse.ContextReuseRequest;

public interface SharedWikiReusePort {
    ReuseManifest createManifest(ReuseManifest request);
    ReuseManifest recordUsage(ReuseManifest request);
    ReuseManifest finalizeManifest(ReuseManifest request);

    /** S3 retrieval only; it cannot create canonical knowledge. */
    wiki.core.context.ContextPack buildContextPack(ContextReuseRequest request);
}
