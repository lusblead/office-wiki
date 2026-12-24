-- SOURCE revisions live in source_artifacts, not revision_records. Preserve the
-- original mixed-operation ordinal while giving each receipt member its real FK.
CREATE TABLE proposal_commit_sources_v2 (
  receipt_id TEXT NOT NULL REFERENCES proposal_commit_receipts_v2(receipt_id),
  ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
  source_id TEXT NOT NULL,
  revision INTEGER NOT NULL CHECK (revision > 0),
  content_hash TEXT NOT NULL,
  PRIMARY KEY(receipt_id, ordinal),
  FOREIGN KEY(source_id, revision) REFERENCES source_artifacts(source_id, revision)
);

-- Enforce one mixed ordinal even if a future writer bypasses the repository.
CREATE TRIGGER proposal_commit_sources_ordinal_insert
BEFORE INSERT ON proposal_commit_sources_v2
WHEN EXISTS (SELECT 1 FROM proposal_commit_revisions_v2
             WHERE receipt_id=NEW.receipt_id AND ordinal=NEW.ordinal)
BEGIN SELECT RAISE(ABORT, 'duplicate mixed receipt ordinal'); END;
CREATE TRIGGER proposal_commit_revisions_ordinal_insert
BEFORE INSERT ON proposal_commit_revisions_v2
WHEN EXISTS (SELECT 1 FROM proposal_commit_sources_v2
             WHERE receipt_id=NEW.receipt_id AND ordinal=NEW.ordinal)
BEGIN SELECT RAISE(ABORT, 'duplicate mixed receipt ordinal'); END;

-- The before Head belongs to its historical commit, not this publication.
-- Existing receipts did not retain this number, so leave their value unknown.
ALTER TABLE proposal_commit_heads_v2 ADD COLUMN before_commit_seq INTEGER;
ALTER TABLE proposal_commit_heads_v2 ADD COLUMN after_commit_seq INTEGER;
