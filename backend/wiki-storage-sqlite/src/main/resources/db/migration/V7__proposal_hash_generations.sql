-- ADR-SWK-014: approval and grant authority is immutable per proposal hash.
-- V6 remains readable for pre-generation records; all new S4 writes use these
-- generation tables so a rebase can never resurrect an approval for an older
-- reviewed plan.
CREATE TABLE proposal_approval_generations (
  approval_id TEXT PRIMARY KEY,
  proposal_id TEXT NOT NULL REFERENCES proposals(proposal_id),
  reviewer_subject_sid_hash TEXT NOT NULL,
  reviewer_agent_app_id TEXT NOT NULL REFERENCES agent_registrations(agent_app_id),
  reviewer_credential_id TEXT NOT NULL REFERENCES credentials(credential_id),
  approved_proposal_hash TEXT NOT NULL,
  approved_diff_hash TEXT NOT NULL,
  approved_at TEXT NOT NULL,
  UNIQUE(proposal_id, approved_proposal_hash)
);
CREATE TRIGGER proposal_approval_generations_no_update BEFORE UPDATE ON proposal_approval_generations BEGIN SELECT RAISE(ABORT, 'immutable approval'); END;
CREATE TRIGGER proposal_approval_generations_no_delete BEFORE DELETE ON proposal_approval_generations BEGIN SELECT RAISE(ABORT, 'immutable approval'); END;

CREATE TABLE write_grant_generations (
  grant_id TEXT PRIMARY KEY,
  proposal_id TEXT NOT NULL REFERENCES proposals(proposal_id),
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
  CHECK ((status = 'REVOKED' AND revoked_at IS NOT NULL AND revoked_reason IS NOT NULL) OR (status <> 'REVOKED')),
  UNIQUE(proposal_id, approved_proposal_hash)
);
CREATE UNIQUE INDEX write_grant_generations_one_active_current_hash
  ON write_grant_generations(proposal_id, approved_proposal_hash) WHERE status = 'ACTIVE';
CREATE INDEX write_grant_generations_current_lookup
  ON write_grant_generations(proposal_id, approved_proposal_hash, status, expires_at);

-- A receipt must refer to the exact generation that consumed authority.  V6
-- receipt tables retain historical compatibility, while replay for new commits
-- reads this fully normalized, generation-safe set.
CREATE TABLE proposal_commit_receipts_v2 (
  receipt_id TEXT PRIMARY KEY,
  proposal_id TEXT NOT NULL REFERENCES proposals(proposal_id),
  grant_id TEXT NOT NULL UNIQUE REFERENCES write_grant_generations(grant_id),
  proposal_hash TEXT NOT NULL,
  commit_seq INTEGER NOT NULL CHECK (commit_seq > 0),
  audit_id TEXT NOT NULL UNIQUE,
  receipt_json TEXT NOT NULL,
  created_at TEXT NOT NULL,
  UNIQUE(proposal_id, proposal_hash)
);
CREATE TABLE proposal_commit_revisions_v2 (
  receipt_id TEXT NOT NULL REFERENCES proposal_commit_receipts_v2(receipt_id),
  ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
  revision_kind TEXT NOT NULL,
  revision_id TEXT NOT NULL,
  revision INTEGER NOT NULL CHECK (revision > 0),
  content_hash TEXT NOT NULL,
  PRIMARY KEY(receipt_id, ordinal),
  FOREIGN KEY(revision_kind, revision_id, revision) REFERENCES revision_records(kind, revision_id, revision)
);
CREATE TABLE proposal_commit_heads_v2 (
  receipt_id TEXT NOT NULL REFERENCES proposal_commit_receipts_v2(receipt_id),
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
  PRIMARY KEY(receipt_id, ordinal)
);
