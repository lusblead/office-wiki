-- S3 derived-index work is at-least-once.  Retry diagnostics are operational metadata only;
-- canonical revisions stay immutable and never depend on successful indexing.
ALTER TABLE outbox_events ADD COLUMN last_error TEXT;
ALTER TABLE outbox_events ADD COLUMN next_attempt_at TEXT;
CREATE INDEX outbox_retry_ready ON outbox_events(state, next_attempt_at, created_at);
