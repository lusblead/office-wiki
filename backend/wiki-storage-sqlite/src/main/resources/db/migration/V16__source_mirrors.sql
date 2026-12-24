-- A source mirror is a separately authorized writer, never a synthetic human.
CREATE TABLE source_mirrors (
  namespace_id TEXT NOT NULL REFERENCES namespaces(namespace_id),
  source_id TEXT NOT NULL,
  vault_key TEXT NOT NULL,
  relative_path TEXT NOT NULL,
  item_id TEXT NOT NULL UNIQUE REFERENCES knowledge_items(item_id),
  source_hash TEXT NOT NULL,
  body_hash TEXT NOT NULL,
  head_etag TEXT NOT NULL,
  state TEXT NOT NULL CHECK(state IN ('ACTIVE','REMOVED')),
  extraction_status TEXT NOT NULL,
  updated_at TEXT NOT NULL,
  PRIMARY KEY(namespace_id,source_id),
  UNIQUE(namespace_id,vault_key,relative_path)
);
-- Bounded physical uploads are owned by the source capability's namespace. They
-- are not published or downloadable until a source command commits references.
CREATE TABLE source_mirror_uploads (
    attachment_id TEXT PRIMARY KEY,
    namespace_id TEXT NOT NULL REFERENCES namespaces(namespace_id),
    item_id TEXT NOT NULL,
    descriptor_json TEXT NOT NULL,
    created_at TEXT NOT NULL
);
