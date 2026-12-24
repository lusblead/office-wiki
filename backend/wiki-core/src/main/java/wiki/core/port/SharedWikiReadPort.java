package wiki.core.port;

import wiki.core.context.ContextPack;
import wiki.core.ids.SnapshotId;
import wiki.core.model.RevisionRef;
import wiki.core.model.Snapshot;

/** Language-neutral read capability; request and response payloads stay transport-neutral. */
public interface SharedWikiReadPort {
    Snapshot openSnapshot(Object request);
    Object search(Object request);
    Object readRevision(RevisionRef ref, SnapshotId snapshotId);
    Object traverse(Object request);
    ContextPack buildContextPack(Object request);
}
