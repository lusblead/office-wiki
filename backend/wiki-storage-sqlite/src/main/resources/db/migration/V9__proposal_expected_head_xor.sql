-- SQLite cannot relax a NOT NULL column in place.  Preserve every V6/V8
-- expectation while rebuilding it with ADR-SWK-014's exact existing-or-absent
-- XOR invariant.
CREATE TABLE proposal_expected_heads_v9 (
  proposal_id TEXT NOT NULL REFERENCES proposals(proposal_id),
  ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
  item_id TEXT NOT NULL,
  branch TEXT NOT NULL,
  expected_head_etag TEXT,
  expected_absent INTEGER NOT NULL DEFAULT 0 CHECK (expected_absent IN (0, 1)),
  PRIMARY KEY(proposal_id, ordinal),
  UNIQUE(proposal_id, item_id, branch),
  CHECK ((expected_absent = 1 AND expected_head_etag IS NULL)
      OR (expected_absent = 0 AND expected_head_etag IS NOT NULL))
);
INSERT INTO proposal_expected_heads_v9(proposal_id,ordinal,item_id,branch,expected_head_etag,expected_absent)
  SELECT proposal_id,ordinal,item_id,branch,expected_head_etag,expected_absent FROM proposal_expected_heads;
DROP TABLE proposal_expected_heads;
ALTER TABLE proposal_expected_heads_v9 RENAME TO proposal_expected_heads;
