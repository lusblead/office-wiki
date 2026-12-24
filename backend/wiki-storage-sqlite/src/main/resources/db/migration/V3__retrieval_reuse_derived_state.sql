-- S3: all canonical references remain in the V1 tables.  FTS is intentionally
-- derived state and may be dropped and rebuilt without changing those records.
CREATE TABLE aliases (
  alias TEXT NOT NULL,
  alias_kind TEXT NOT NULL CHECK (alias_kind IN ('ALIAS','IDENTIFIER')),
  item_id TEXT NOT NULL REFERENCES knowledge_items(item_id),
  namespace_id TEXT NOT NULL REFERENCES namespaces(namespace_id),
  locale TEXT NOT NULL,
  valid_from_commit_seq INTEGER NOT NULL,
  valid_to_commit_seq INTEGER,
  PRIMARY KEY(alias, alias_kind, item_id, valid_from_commit_seq)
);
CREATE INDEX aliases_visible_lookup ON aliases(namespace_id, locale, alias, valid_from_commit_seq, valid_to_commit_seq);

CREATE TABLE relation_edges (
  relation_kind TEXT NOT NULL,
  relation_id TEXT NOT NULL,
  relation_revision INTEGER NOT NULL,
  from_item_id TEXT NOT NULL REFERENCES knowledge_items(item_id),
  relation_type TEXT NOT NULL,
  to_item_id TEXT NOT NULL REFERENCES knowledge_items(item_id),
  valid_from_commit_seq INTEGER NOT NULL,
  valid_to_commit_seq INTEGER,
  PRIMARY KEY(relation_kind, relation_id, relation_revision, from_item_id, relation_type, to_item_id),
  FOREIGN KEY(relation_kind, relation_id, relation_revision) REFERENCES revision_records(kind, revision_id, revision)
);
CREATE INDEX relation_edges_from_visible ON relation_edges(from_item_id, valid_from_commit_seq, valid_to_commit_seq);
CREATE INDEX relation_edges_to_visible ON relation_edges(to_item_id, valid_from_commit_seq, valid_to_commit_seq);

CREATE VIRTUAL TABLE fts_documents USING fts5(
  kind UNINDEXED, revision_id UNINDEXED, revision UNINDEXED, item_id UNINDEXED,
  namespace_id, content, tokenize='trigram'
);
CREATE TABLE search_index_state (
  state_key TEXT PRIMARY KEY,
  state_value TEXT NOT NULL
);
INSERT INTO search_index_state(state_key,state_value) VALUES
 ('indexed_through_commit_seq','0'),('index_revision','0'),('index_schema_hash','sha256:fts5-trigram-v1');

CREATE TABLE outbox_events (
  event_id TEXT PRIMARY KEY,
  event_type TEXT NOT NULL CHECK (event_type IN ('REINDEX_REVISION','REBUILD_FTS')),
  aggregate_kind TEXT NOT NULL,
  aggregate_id TEXT NOT NULL,
  aggregate_revision INTEGER NOT NULL,
  payload_json TEXT NOT NULL,
  state TEXT NOT NULL CHECK (state IN ('PENDING','PROCESSING','COMPLETED')),
  attempts INTEGER NOT NULL DEFAULT 0,
  created_at TEXT NOT NULL,
  completed_at TEXT
);
CREATE INDEX outbox_pending ON outbox_events(state, created_at);

CREATE TABLE artifact_records (
  content_hash TEXT PRIMARY KEY,
  byte_length INTEGER NOT NULL CHECK (byte_length >= 0),
  created_at TEXT NOT NULL
);
-- Only this explicit canonical reference makes a blob part of a recoverable backup closure.
CREATE TABLE source_artifact_blobs (
  source_id TEXT NOT NULL,
  source_revision INTEGER NOT NULL,
  content_hash TEXT NOT NULL REFERENCES artifact_records(content_hash),
  PRIMARY KEY(source_id, source_revision),
  FOREIGN KEY(source_id, source_revision) REFERENCES source_artifacts(source_id, revision)
);

CREATE TABLE reuse_manifests (
  manifest_id TEXT PRIMARY KEY,
  task_fingerprint TEXT NOT NULL,
  agent_app_id TEXT NOT NULL,
  snapshot_id TEXT NOT NULL REFERENCES snapshots(snapshot_id),
  output_hash TEXT,
  status TEXT NOT NULL CHECK (status IN ('DRAFT','FINALIZED')),
  created_at TEXT NOT NULL,
  finalized_at TEXT
);
CREATE TABLE reuse_manifest_entries (
  manifest_id TEXT NOT NULL REFERENCES reuse_manifests(manifest_id),
  ordinal INTEGER NOT NULL,
  revision_kind TEXT NOT NULL,
  revision_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  content_hash TEXT NOT NULL,
  usage TEXT NOT NULL CHECK (usage IN ('SUPPORTED_OUTPUT','BACKGROUND','CONTRADICTED','NOT_USED')),
  section_key TEXT,
  quoted INTEGER NOT NULL CHECK (quoted IN (0,1)),
  PRIMARY KEY(manifest_id, ordinal),
  FOREIGN KEY(revision_kind, revision_id, revision) REFERENCES revision_records(kind, revision_id, revision)
);
