-- Metadata is source-observed, never inferred from publication or filesystem paths in authored text.
ALTER TABLE source_mirrors ADD COLUMN source_updated_at TEXT;
ALTER TABLE source_mirrors ADD COLUMN extraction_json TEXT;
