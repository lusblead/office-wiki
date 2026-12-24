-- Human publishing is a distinct owner command, not an Agent review/grant impersonation.
-- Receipts reference the original canonical revision without duplicating page bodies.
CREATE TABLE human_page_commands (
  vault_id TEXT NOT NULL,
  principal TEXT NOT NULL,
  route TEXT NOT NULL,
  command_id TEXT NOT NULL,
  namespace_id TEXT NOT NULL REFERENCES namespaces(namespace_id),
  item_id TEXT NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('SAVED', 'CONFLICTED')),
  revision_kind TEXT CHECK (revision_kind = 'PAGE'),
  revision_id TEXT,
  revision INTEGER,
  commit_seq INTEGER,
  head_etag TEXT,
  created_at TEXT NOT NULL,
  PRIMARY KEY(vault_id, principal, route, command_id),
  FOREIGN KEY(vault_id, principal, route, command_id)
    REFERENCES operations(vault_id, principal, route, idempotency_key),
  FOREIGN KEY(revision_kind, revision_id, revision)
    REFERENCES revision_records(kind, revision_id, revision),
  CHECK ((status = 'SAVED' AND revision_kind IS NOT NULL AND revision_id IS NOT NULL
           AND revision IS NOT NULL AND commit_seq IS NOT NULL AND head_etag IS NOT NULL)
      OR (status = 'CONFLICTED' AND revision_kind IS NULL AND revision_id IS NULL
           AND revision IS NULL AND commit_seq IS NULL AND head_etag IS NULL))
);

CREATE TRIGGER human_page_commands_no_update
BEFORE UPDATE ON human_page_commands BEGIN SELECT RAISE(ABORT, 'immutable human command receipt'); END;
CREATE TRIGGER human_page_commands_no_delete
BEFORE DELETE ON human_page_commands BEGIN SELECT RAISE(ABORT, 'immutable human command receipt'); END;

CREATE INDEX human_pages_namespace_items ON knowledge_items(namespace_id, item_id);
