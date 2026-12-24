UPDATE registration_requests SET status = 'APPROVED' WHERE status = 'ACTIVE';

CREATE TRIGGER registration_requests_status_insert
BEFORE INSERT ON registration_requests
WHEN NEW.status NOT IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')
BEGIN SELECT RAISE(ABORT, 'invalid registration request status'); END;

CREATE TRIGGER registration_requests_status_update
BEFORE UPDATE OF status ON registration_requests
WHEN NEW.status NOT IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')
BEGIN SELECT RAISE(ABORT, 'invalid registration request status'); END;

-- Triggers only constrain future writes. Re-run every legacy value through the
-- update trigger so an unsupported V1 value aborts this migration atomically.
UPDATE registration_requests SET status = status;

CREATE TABLE credential_operation_plans (
  operation_id TEXT PRIMARY KEY,
  vault_id TEXT NOT NULL,
  principal TEXT NOT NULL,
  route TEXT NOT NULL,
  idempotency_key TEXT NOT NULL,
  request_id TEXT NOT NULL,
  action TEXT NOT NULL CHECK (action IN ('ROTATE', 'REVOKE')),
  reason TEXT NOT NULL,
  credential_id TEXT NOT NULL REFERENCES credentials(credential_id),
  agent_app_id TEXT NOT NULL REFERENCES agent_registrations(agent_app_id),
  prior_credential_epoch INTEGER NOT NULL CHECK (prior_credential_epoch >= 0),
  prior_secret_hash TEXT,
  prior_credential_status TEXT NOT NULL,
  prior_registration_epoch INTEGER NOT NULL CHECK (prior_registration_epoch >= 0),
  prior_registration_status TEXT NOT NULL,
  prior_request_status TEXT NOT NULL,
  registration_fingerprint TEXT NOT NULL,
  prior_policy_fingerprint TEXT NOT NULL,
  proposed_secret_hash TEXT,
  target_credential_epoch INTEGER NOT NULL CHECK (target_credential_epoch > 0),
  phase TEXT NOT NULL CHECK (phase IN ('PENDING', 'COMPLETED', 'FAILED')),
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL,
  FOREIGN KEY(vault_id, principal, route, idempotency_key)
    REFERENCES operations(vault_id, principal, route, idempotency_key),
  CHECK ((action = 'ROTATE' AND proposed_secret_hash IS NOT NULL)
      OR (action = 'REVOKE' AND proposed_secret_hash IS NULL))
);

CREATE UNIQUE INDEX one_pending_plan_per_credential
  ON credential_operation_plans(credential_id) WHERE phase = 'PENDING';

CREATE TABLE credential_operation_plan_policies (
  operation_id TEXT NOT NULL REFERENCES credential_operation_plans(operation_id),
  policy_id TEXT NOT NULL UNIQUE,
  namespace_id TEXT NOT NULL REFERENCES namespaces(namespace_id),
  scopes_json TEXT NOT NULL,
  purposes_json TEXT NOT NULL,
  PRIMARY KEY(operation_id, namespace_id)
);
