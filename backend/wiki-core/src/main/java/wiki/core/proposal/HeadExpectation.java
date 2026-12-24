package wiki.core.proposal;

import java.util.Objects;
import wiki.core.ids.ItemId;

/**
 * Compare-and-swap expectation for one item's named branch.
 *
 * <p>The wire contract defaults an omitted branch to {@value #DEFAULT_BRANCH},
 * but its canonical profile hashes the complete accepted wire object. This type
 * preserves whether the member was omitted: the two-argument constructor records
 * no wire member, whereas the three-argument constructor records an explicit
 * member (including an explicit {@code "main"}).</p>
 */
public final class HeadExpectation {
    public static final String DEFAULT_BRANCH = "main";

    private final ItemId itemId;
    /** Nullable only when the wire member was omitted. */
    private final String branch;
    private final String headEtag;
    private final boolean expectedAbsent;

    public HeadExpectation(ItemId itemId, String headEtag) {
        this(itemId, null, headEtag, false);
    }

    public HeadExpectation(ItemId itemId, String branch, String headEtag) {
        this(itemId, requirePresentBranch(branch), headEtag, false);
    }

    private HeadExpectation(ItemId itemId, String branch, String headEtag, boolean expectedAbsent) {
        this.itemId = Objects.requireNonNull(itemId, "itemId");
        this.branch = branch;
        if (expectedAbsent == (headEtag != null)) {
            throw new IllegalArgumentException("exactly one of headEtag or expectedAbsent must be present");
        }
        if (!expectedAbsent && headEtag.isBlank()) throw new IllegalArgumentException("headEtag must not be blank");
        this.headEtag = headEtag;
        this.expectedAbsent = expectedAbsent;
    }

    /** An expectation that the named branch has no current head. */
    public static HeadExpectation expectedAbsent(ItemId itemId) {
        return new HeadExpectation(itemId, null, null, true);
    }

    /** An expectation that the named branch has no current head. */
    public static HeadExpectation expectedAbsent(ItemId itemId, String branch) {
        return new HeadExpectation(itemId, requirePresentBranch(branch), null, true);
    }

    private static String requirePresentBranch(String branch) {
        if (branch == null || branch.isBlank()) throw new IllegalArgumentException("branch must not be blank when present");
        return branch;
    }

    public ItemId itemId() { return itemId; }
    public String branch() { return branch; }
    public String headEtag() { return headEtag; }
    public boolean expectedAbsent() { return expectedAbsent; }

    /** Returns the branch used by CAS semantics after applying the wire default. */
    public String effectiveBranch() {
        return branch == null ? DEFAULT_BRANCH : branch;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof HeadExpectation that)) return false;
        return itemId.equals(that.itemId) && Objects.equals(branch, that.branch)
                && Objects.equals(headEtag, that.headEtag) && expectedAbsent == that.expectedAbsent;
    }

    @Override
    public int hashCode() {
        return Objects.hash(itemId, branch, headEtag, expectedAbsent);
    }

    @Override
    public String toString() {
        return "HeadExpectation[itemId=" + itemId + ", branch=" + branch + ", headEtag=" + headEtag
                + ", expectedAbsent=" + expectedAbsent + "]";
    }
}
