-- S3 durable Context Pack ownership and its one-to-one draft ReuseManifest link.
-- The draft is created by Context Pack construction and subsequently bound to the
-- caller supplied task fingerprint through the idempotent manifest command.
CREATE TABLE context_packs (
  context_pack_id TEXT PRIMARY KEY,
  manifest_id TEXT NOT NULL UNIQUE REFERENCES reuse_manifests(manifest_id),
  agent_app_id TEXT NOT NULL,
  snapshot_id TEXT NOT NULL REFERENCES snapshots(snapshot_id),
  ranking_profile TEXT NOT NULL,
  truncated INTEGER NOT NULL CHECK (truncated IN (0,1)),
  created_at TEXT NOT NULL
);
CREATE INDEX context_packs_owner_lookup ON context_packs(agent_app_id, context_pack_id);
