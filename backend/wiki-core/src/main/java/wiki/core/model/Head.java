package wiki.core.model;

import java.util.Objects;
import wiki.core.ids.ItemId;

public record Head(ItemId itemId, String branch, RevisionRef revision, String headEtag, long commitSeq) {
    public Head { Objects.requireNonNull(itemId, "itemId"); if (branch == null || branch.isBlank() || headEtag == null || headEtag.isBlank() || commitSeq < 0) throw new IllegalArgumentException("invalid head"); Objects.requireNonNull(revision, "revision"); }
}
