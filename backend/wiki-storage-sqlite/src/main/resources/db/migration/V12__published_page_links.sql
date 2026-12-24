-- Rebuildable current-main Page projection, not authoritative RelationRevision data.
-- Unknown target IDs are retained until readable Pages exist; access is checked on every read.
CREATE TABLE page_links (
  source_item_id TEXT NOT NULL REFERENCES knowledge_items(item_id),
  target_item_id TEXT NOT NULL,
  source_revision_id TEXT NOT NULL,
  source_revision INTEGER NOT NULL CHECK (source_revision > 0),
  source_content_hash TEXT NOT NULL,
  PRIMARY KEY(source_item_id, target_item_id),
  FOREIGN KEY(source_revision_id, source_revision) REFERENCES page_revisions(page_id, revision)
);

CREATE INDEX page_links_by_target ON page_links(target_item_id, source_item_id);
