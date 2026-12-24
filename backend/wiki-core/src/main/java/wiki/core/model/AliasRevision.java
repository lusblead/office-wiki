package wiki.core.model;

import java.util.Objects;
import wiki.core.ids.ItemId;

public record AliasRevision(String aliasId, long revision, String alias, ItemId targetItemId, String scope) {
    public AliasRevision { if (aliasId == null || aliasId.isBlank() || alias == null || alias.isBlank() || scope == null || scope.isBlank() || revision < 1) throw new IllegalArgumentException("invalid alias revision"); Objects.requireNonNull(targetItemId, "targetItemId"); }
}
