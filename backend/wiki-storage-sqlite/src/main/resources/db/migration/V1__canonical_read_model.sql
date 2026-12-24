CREATE TABLE vaults (
  vault_id TEXT PRIMARY KEY,
  owner_subject TEXT NOT NULL,
  policy_revision INTEGER NOT NULL CHECK (policy_revision >= 0),
  lifecycle TEXT NOT NULL,
  created_at TEXT NOT NULL
);

CREATE TABLE namespaces (
  namespace_id TEXT PRIMARY KEY,
  vault_id TEXT NOT NULL REFERENCES vaults(vault_id),
  canonical_name TEXT NOT NULL UNIQUE,
  classification TEXT NOT NULL,
  lifecycle TEXT NOT NULL DEFAULT 'ACTIVE'
);

CREATE TABLE agent_registrations (
  agent_app_id TEXT PRIMARY KEY,
  publisher_name TEXT NOT NULL,
  executable_identity_json TEXT NOT NULL,
  credential_epoch INTEGER NOT NULL CHECK (credential_epoch >= 0),
  status TEXT NOT NULL,
  created_at TEXT NOT NULL
);

CREATE TABLE registration_requests (
  request_id TEXT PRIMARY KEY,
  agent_app_id TEXT NOT NULL UNIQUE REFERENCES agent_registrations(agent_app_id),
  egress TEXT NOT NULL,
  manifest_json TEXT NOT NULL,
  status TEXT NOT NULL,
  submitted_at TEXT NOT NULL,
  decided_at TEXT,
  credential_id_placeholder TEXT NOT NULL UNIQUE
);

CREATE TABLE registration_requested_scopes (
  request_id TEXT NOT NULL REFERENCES registration_requests(request_id),
  scope TEXT NOT NULL,
  PRIMARY KEY(request_id, scope)
);

CREATE TABLE registration_requested_namespaces (
  request_id TEXT NOT NULL REFERENCES registration_requests(request_id),
  namespace_id TEXT NOT NULL REFERENCES namespaces(namespace_id),
  PRIMARY KEY(request_id, namespace_id)
);

CREATE TABLE registration_requested_purposes (
  request_id TEXT NOT NULL REFERENCES registration_requests(request_id),
  purpose TEXT NOT NULL,
  PRIMARY KEY(request_id, purpose)
);

CREATE TABLE credentials (
  credential_id TEXT PRIMARY KEY,
  agent_app_id TEXT NOT NULL REFERENCES agent_registrations(agent_app_id),
  credential_epoch INTEGER NOT NULL CHECK (credential_epoch >= 0),
  secret_hash TEXT,
  status TEXT NOT NULL,
  created_at TEXT NOT NULL,
  rotated_at TEXT,
  revoked_at TEXT
);

CREATE UNIQUE INDEX one_active_credential_per_agent
  ON credentials(agent_app_id) WHERE status = 'ACTIVE';

CREATE TABLE policies (
  policy_id TEXT PRIMARY KEY,
  agent_app_id TEXT NOT NULL REFERENCES agent_registrations(agent_app_id),
  namespace_id TEXT NOT NULL REFERENCES namespaces(namespace_id),
  policy_epoch INTEGER NOT NULL CHECK (policy_epoch >= 0),
  status TEXT NOT NULL,
  created_at TEXT NOT NULL,
  retired_at TEXT
);

CREATE UNIQUE INDEX one_active_policy_per_agent_namespace
  ON policies(agent_app_id, namespace_id) WHERE status = 'ACTIVE';

CREATE TABLE policy_scopes (
  policy_id TEXT NOT NULL REFERENCES policies(policy_id),
  scope TEXT NOT NULL,
  PRIMARY KEY(policy_id, scope)
);

CREATE TABLE policy_purposes (
  policy_id TEXT NOT NULL REFERENCES policies(policy_id),
  purpose TEXT NOT NULL,
  PRIMARY KEY(policy_id, purpose)
);

CREATE TABLE source_artifacts (
  source_id TEXT NOT NULL,
  revision INTEGER NOT NULL CHECK (revision > 0),
  content_hash TEXT NOT NULL,
  uri TEXT NOT NULL,
  fetched_at TEXT NOT NULL,
  availability TEXT NOT NULL,
  valid_from_commit_seq INTEGER NOT NULL,
  valid_to_commit_seq INTEGER,
  created_by_principal TEXT NOT NULL,
  PRIMARY KEY(source_id, revision)
);

CREATE TABLE source_revocations (
  source_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  reason TEXT NOT NULL,
  revoked_at TEXT NOT NULL,
  revoked_by_principal TEXT NOT NULL,
  PRIMARY KEY(source_id, revision),
  FOREIGN KEY(source_id, revision) REFERENCES source_artifacts(source_id, revision)
);

CREATE TABLE knowledge_items (
  item_id TEXT PRIMARY KEY,
  namespace_id TEXT NOT NULL REFERENCES namespaces(namespace_id),
  kind TEXT NOT NULL,
  canonical_key TEXT NOT NULL,
  locale TEXT NOT NULL,
  created_at TEXT NOT NULL,
  UNIQUE(namespace_id, canonical_key, locale)
);

CREATE TABLE revision_records (
  kind TEXT NOT NULL,
  revision_id TEXT NOT NULL,
  revision INTEGER NOT NULL CHECK (revision > 0),
  item_id TEXT NOT NULL REFERENCES knowledge_items(item_id),
  namespace_id TEXT NOT NULL REFERENCES namespaces(namespace_id),
  content_hash TEXT NOT NULL,
  valid_from_commit_seq INTEGER NOT NULL,
  valid_to_commit_seq INTEGER,
  created_at TEXT NOT NULL,
  created_by_principal TEXT NOT NULL,
  lifecycle TEXT NOT NULL,
  review_status TEXT NOT NULL,
  support_status TEXT NOT NULL,
  PRIMARY KEY(kind, revision_id, revision)
);

CREATE TABLE claim_revisions (
  kind TEXT NOT NULL DEFAULT 'CLAIM' CHECK (kind = 'CLAIM'),
  claim_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  payload_json TEXT NOT NULL,
  PRIMARY KEY(claim_id, revision),
  FOREIGN KEY(kind, claim_id, revision) REFERENCES revision_records(kind, revision_id, revision)
);

CREATE TABLE page_revisions (
  kind TEXT NOT NULL DEFAULT 'PAGE' CHECK (kind = 'PAGE'),
  page_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  payload_json TEXT NOT NULL,
  PRIMARY KEY(page_id, revision),
  FOREIGN KEY(kind, page_id, revision) REFERENCES revision_records(kind, revision_id, revision)
);

CREATE TABLE relation_revisions (
  kind TEXT NOT NULL DEFAULT 'RELATION' CHECK (kind = 'RELATION'),
  relation_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  payload_json TEXT NOT NULL,
  PRIMARY KEY(relation_id, revision),
  FOREIGN KEY(kind, relation_id, revision) REFERENCES revision_records(kind, revision_id, revision)
);

CREATE TABLE representation_revisions (
  kind TEXT NOT NULL DEFAULT 'REPRESENTATION' CHECK (kind = 'REPRESENTATION'),
  representation_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  payload_json TEXT NOT NULL,
  PRIMARY KEY(representation_id, revision),
  FOREIGN KEY(kind, representation_id, revision) REFERENCES revision_records(kind, revision_id, revision)
);

CREATE TABLE revision_sources (
  revision_kind TEXT NOT NULL,
  revision_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  source_id TEXT NOT NULL,
  source_revision INTEGER NOT NULL,
  PRIMARY KEY(revision_kind, revision_id, revision, source_id, source_revision),
  FOREIGN KEY(revision_kind, revision_id, revision) REFERENCES revision_records(kind, revision_id, revision),
  FOREIGN KEY(source_id, source_revision) REFERENCES source_artifacts(source_id, revision)
);

CREATE TABLE revision_revocations (
  revision_kind TEXT NOT NULL,
  revision_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  reason TEXT NOT NULL,
  revoked_at TEXT NOT NULL,
  revoked_by_principal TEXT NOT NULL,
  PRIMARY KEY(revision_kind, revision_id, revision),
  FOREIGN KEY(revision_kind, revision_id, revision) REFERENCES revision_records(kind, revision_id, revision)
);

CREATE TABLE heads (
  item_id TEXT NOT NULL REFERENCES knowledge_items(item_id),
  branch TEXT NOT NULL,
  revision_kind TEXT NOT NULL,
  revision_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  content_hash TEXT NOT NULL,
  head_etag TEXT NOT NULL,
  commit_seq INTEGER NOT NULL,
  valid_from_commit_seq INTEGER NOT NULL,
  valid_to_commit_seq INTEGER,
  PRIMARY KEY(item_id, branch, valid_from_commit_seq),
  FOREIGN KEY(revision_kind, revision_id, revision)
    REFERENCES revision_records(kind, revision_id, revision)
);

CREATE UNIQUE INDEX heads_current_unique
  ON heads(item_id, branch) WHERE valid_to_commit_seq IS NULL;

CREATE TABLE snapshots (
  snapshot_id TEXT PRIMARY KEY,
  vault_id TEXT NOT NULL REFERENCES vaults(vault_id),
  commit_seq INTEGER NOT NULL,
  index_revision INTEGER NOT NULL,
  policy_revision INTEGER NOT NULL,
  ranking_profile TEXT NOT NULL,
  consistency TEXT NOT NULL,
  expires_at TEXT NOT NULL,
  created_at TEXT NOT NULL
);

CREATE TABLE operations (
  vault_id TEXT NOT NULL,
  principal TEXT NOT NULL,
  route TEXT NOT NULL,
  idempotency_key TEXT NOT NULL,
  request_hash TEXT NOT NULL,
  response_json TEXT NOT NULL,
  completion_status TEXT NOT NULL,
  created_at TEXT NOT NULL,
  PRIMARY KEY(vault_id, principal, route, idempotency_key)
);

CREATE TABLE audit_events (
  audit_id TEXT PRIMARY KEY,
  principal TEXT NOT NULL,
  request_id TEXT NOT NULL,
  operation_id TEXT,
  purpose TEXT NOT NULL,
  object_refs_json TEXT NOT NULL,
  outcome TEXT NOT NULL,
  occurred_at TEXT NOT NULL
);

CREATE TABLE store_state (
  state_key TEXT PRIMARY KEY,
  state_value TEXT NOT NULL
);

INSERT INTO store_state(state_key, state_value) VALUES ('global_commit_seq', '0');

CREATE TRIGGER revision_records_no_update
BEFORE UPDATE ON revision_records BEGIN SELECT RAISE(ABORT, 'immutable revision'); END;
CREATE TRIGGER revision_records_no_delete
BEFORE DELETE ON revision_records BEGIN SELECT RAISE(ABORT, 'immutable revision'); END;
CREATE TRIGGER source_artifacts_no_update
BEFORE UPDATE ON source_artifacts BEGIN SELECT RAISE(ABORT, 'immutable source revision'); END;
CREATE TRIGGER source_artifacts_no_delete
BEFORE DELETE ON source_artifacts BEGIN SELECT RAISE(ABORT, 'immutable source revision'); END;
CREATE TRIGGER source_revocations_no_update
BEFORE UPDATE ON source_revocations BEGIN SELECT RAISE(ABORT, 'append-only source revocation'); END;
CREATE TRIGGER source_revocations_no_delete
BEFORE DELETE ON source_revocations BEGIN SELECT RAISE(ABORT, 'append-only source revocation'); END;
CREATE TRIGGER revision_revocations_no_update
BEFORE UPDATE ON revision_revocations BEGIN SELECT RAISE(ABORT, 'append-only revision revocation'); END;
CREATE TRIGGER revision_revocations_no_delete
BEFORE DELETE ON revision_revocations BEGIN SELECT RAISE(ABORT, 'append-only revision revocation'); END;
