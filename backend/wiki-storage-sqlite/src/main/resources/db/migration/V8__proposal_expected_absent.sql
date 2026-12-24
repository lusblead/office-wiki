-- ADR-SWK-014: an expectation may explicitly require an absent current head.
ALTER TABLE proposal_expected_heads ADD COLUMN expected_absent INTEGER NOT NULL DEFAULT 0
  CHECK (expected_absent IN (0, 1));
