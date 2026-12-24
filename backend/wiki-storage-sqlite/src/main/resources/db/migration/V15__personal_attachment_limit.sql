-- Forward-only bounded enlargement. Rebuild both sides of the composite FK;
-- preserve all rows and restore the original immutable guarantees atomically.
DROP TRIGGER page_attachment_refs_no_update;
DROP TRIGGER page_attachment_refs_no_delete;
DROP TRIGGER page_attachments_no_update;
DROP TRIGGER page_attachments_no_delete;

CREATE TABLE page_attachments_v15 (
  attachment_id TEXT PRIMARY KEY,
  item_id TEXT NOT NULL REFERENCES knowledge_items(item_id),
  file_name TEXT NOT NULL,
  media_type TEXT NOT NULL,
  content_hash TEXT NOT NULL REFERENCES artifact_records(content_hash),
  byte_length INTEGER NOT NULL CHECK (byte_length >= 0 AND byte_length <= 33554432),
  created_at TEXT NOT NULL,
  UNIQUE(item_id, attachment_id)
);
INSERT INTO page_attachments_v15 SELECT * FROM page_attachments;
CREATE TABLE page_revision_attachments_v15 (
  page_id TEXT NOT NULL,
  page_revision INTEGER NOT NULL CHECK (page_revision > 0),
  item_id TEXT NOT NULL,
  attachment_id TEXT NOT NULL,
  PRIMARY KEY(page_id, page_revision, attachment_id),
  FOREIGN KEY(page_id, page_revision) REFERENCES page_revisions(page_id, revision),
  FOREIGN KEY(item_id, attachment_id) REFERENCES page_attachments_v15(item_id, attachment_id)
);
INSERT INTO page_revision_attachments_v15 SELECT * FROM page_revision_attachments;
DROP TABLE page_revision_attachments;
DROP TABLE page_attachments;
ALTER TABLE page_attachments_v15 RENAME TO page_attachments;
ALTER TABLE page_revision_attachments_v15 RENAME TO page_revision_attachments;

CREATE INDEX page_attachment_content ON page_attachments(content_hash);
CREATE INDEX page_attachment_history ON page_revision_attachments(attachment_id);
CREATE TRIGGER page_attachments_no_update BEFORE UPDATE ON page_attachments
BEGIN SELECT RAISE(ABORT, 'page attachment metadata is immutable'); END;
CREATE TRIGGER page_attachments_no_delete BEFORE DELETE ON page_attachments
BEGIN SELECT RAISE(ABORT, 'published page attachment metadata is immutable'); END;
CREATE TRIGGER page_attachment_refs_no_update BEFORE UPDATE ON page_revision_attachments
BEGIN SELECT RAISE(ABORT, 'page attachment version references are immutable'); END;
CREATE TRIGGER page_attachment_refs_no_delete BEFORE DELETE ON page_revision_attachments
BEGIN SELECT RAISE(ABORT, 'page attachment version references are immutable'); END;
