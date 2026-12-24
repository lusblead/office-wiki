-- S4 proposal lifecycle.  Proposal payloads are append-only by hash; the only
-- mutable records are lifecycle state and single-use grant state.  Canonical
-- revisions and Heads remain in the V1 tables and are published with these
-- records in one SQLite transaction.
CREATE TABLE proposals (
  proposal_id TEXT PRIMARY KEY,
  vault_id TEXT NOT NULL REFERENCES vaults(vault_id),
  namespace_id TEXT NOT NULL REFERENCES namespaces(namespace_id),
  base_snapshot_id TEXT NOT NULL REFERENCES snapshots(snapshot_id),
  creator_subject_sid_hash TEXT NOT NULL,
  creator_agent_app_id TEXT NOT NULL REFERENCES agent_registrations(agent_app_id),
  creator_credential_id TEXT NOT NULL REFERENCES credentials(credential_id),
  purpose TEXT NOT NULL,
  proposal_json TEXT NOT NULL,
  proposal_hash TEXT NOT NULL,
  expected_heads_hash TEXT NOT NULL,
  diff_json TEXT,
  diff_hash TEXT,
  validation_json TEXT,
  validation_status TEXT NOT NULL CHECK (validation_status IN ('NOT_VALIDATED','VALID','INVALID')),
  status TEXT NOT NULL CHECK (status IN ('DRAFT','VALIDATING','VALIDATED','VALIDATION_FAILED','SUBMITTED','APPROVED','REJECTED','NEEDS_CHANGES','COMMITTING','COMMITTED','CONFLICTED','REBASED','ABANDONED')),
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL
);
CREATE INDEX proposals_namespace_status ON proposals(namespace_id,status,created_at);

CREATE TABLE proposal_expected_heads (
  proposal_id TEXT NOT NULL REFERENCES proposals(proposal_id),
  ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
  item_id TEXT NOT NULL,
  branch TEXT NOT NULL,
  expected_head_etag TEXT NOT NULL,
  PRIMARY KEY(proposal_id,ordinal),
  UNIQUE(proposal_id,item_id,branch)
);

CREATE TABLE proposal_changes (
  proposal_id TEXT NOT NULL REFERENCES proposals(proposal_id),
  ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
  operation TEXT NOT NULL,
  client_change_id TEXT NOT NULL,
  payload_json TEXT NOT NULL,
  PRIMARY KEY(proposal_id,ordinal),
  UNIQUE(proposal_id,client_change_id)
);

CREATE TABLE proposal_approvals (
  approval_id TEXT PRIMARY KEY,
  proposal_id TEXT NOT NULL UNIQUE REFERENCES proposals(proposal_id),
  reviewer_subject_sid_hash TEXT NOT NULL,
  reviewer_agent_app_id TEXT NOT NULL REFERENCES agent_registrations(agent_app_id),
  reviewer_credential_id TEXT NOT NULL REFERENCES credentials(credential_id),
  approved_proposal_hash TEXT NOT NULL,
  approved_diff_hash TEXT NOT NULL,
  approved_at TEXT NOT NULL
);
CREATE TRIGGER proposal_approvals_no_update BEFORE UPDATE ON proposal_approvals BEGIN SELECT RAISE(ABORT, 'immutable approval'); END;
CREATE TRIGGER proposal_approvals_no_delete BEFORE DELETE ON proposal_approvals BEGIN SELECT RAISE(ABORT, 'immutable approval'); END;

CREATE TABLE write_grants (
  grant_id TEXT PRIMARY KEY,
  proposal_id TEXT NOT NULL UNIQUE REFERENCES proposals(proposal_id),
  approved_proposal_hash TEXT NOT NULL,
  expected_heads_hash TEXT NOT NULL,
  namespace_id TEXT NOT NULL REFERENCES namespaces(namespace_id),
  grantee_subject_sid_hash TEXT NOT NULL,
  grantee_agent_app_id TEXT NOT NULL REFERENCES agent_registrations(agent_app_id),
  grantee_credential_id TEXT NOT NULL REFERENCES credentials(credential_id),
  allowed_operations_json TEXT NOT NULL,
  policy_epoch INTEGER NOT NULL CHECK (policy_epoch >= 0),
  max_uses INTEGER NOT NULL CHECK (max_uses = 1),
  expires_at TEXT NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('ACTIVE','CONSUMED','REVOKED','EXPIRED')),
  issued_at TEXT NOT NULL,
  consumed_at TEXT,
  revoked_at TEXT,
  revoked_reason TEXT,
  CHECK ((status = 'CONSUMED' AND consumed_at IS NOT NULL) OR (status <> 'CONSUMED')),
  CHECK ((status = 'REVOKED' AND revoked_at IS NOT NULL AND revoked_reason IS NOT NULL) OR (status <> 'REVOKED'))
);
CREATE INDEX write_grants_active_lookup ON write_grants(proposal_id,status,expires_at);

CREATE TABLE proposal_commit_receipts (
  receipt_id TEXT PRIMARY KEY,
  proposal_id TEXT NOT NULL UNIQUE REFERENCES proposals(proposal_id),
  grant_id TEXT NOT NULL UNIQUE REFERENCES write_grants(grant_id),
  proposal_hash TEXT NOT NULL,
  commit_seq INTEGER NOT NULL CHECK (commit_seq > 0),
  audit_id TEXT NOT NULL UNIQUE,
  receipt_json TEXT NOT NULL,
  created_at TEXT NOT NULL
);
CREATE TABLE proposal_commit_revisions (
  receipt_id TEXT NOT NULL REFERENCES proposal_commit_receipts(receipt_id),
  ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
  revision_kind TEXT NOT NULL,
  revision_id TEXT NOT NULL,
  revision INTEGER NOT NULL CHECK (revision > 0),
  content_hash TEXT NOT NULL,
  PRIMARY KEY(receipt_id,ordinal),
  FOREIGN KEY(revision_kind,revision_id,revision) REFERENCES revision_records(kind,revision_id,revision)
);
CREATE TABLE proposal_commit_heads (
  receipt_id TEXT NOT NULL REFERENCES proposal_commit_receipts(receipt_id),
  ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
  item_id TEXT NOT NULL,
  branch TEXT NOT NULL,
  before_revision_kind TEXT,
  before_revision_id TEXT,
  before_revision INTEGER,
  before_content_hash TEXT,
  before_head_etag TEXT,
  after_revision_kind TEXT NOT NULL,
  after_revision_id TEXT NOT NULL,
  after_revision INTEGER NOT NULL CHECK (after_revision > 0),
  after_content_hash TEXT NOT NULL,
  after_head_etag TEXT NOT NULL,
  PRIMARY KEY(receipt_id,ordinal)
);
