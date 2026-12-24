package wiki.storage.sqlite;

/** FTS is unavailable or behind the requested snapshot; callers must surface this explicitly. */
public final class SearchIndexDegradedException extends IllegalStateException {
    public SearchIndexDegradedException(String message) { super(message); }
}
