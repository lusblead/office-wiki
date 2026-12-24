package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** Narrow S2 registration/credential/policy persistence for the in-process service adapter. */
public final class RegistrationRepository {
    private final SqliteWikiStore store;
    private final Clock clock;

    RegistrationRepository(SqliteWikiStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public RegistrationRecord submitRegistration(RegistrationDraft draft) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                insertRegistration(connection, draft);
                connection.commit();
                return findRegistration(draft.requestId()).orElseThrow();
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("registration persistence failed", failure);
        }
    }

    private void insertRegistration(Connection connection, RegistrationDraft draft) throws SQLException {
        String timestamp = SqliteWikiStore.now(clock);
        execute(connection, "INSERT INTO agent_registrations(agent_app_id,publisher_name,executable_identity_json,credential_epoch,status,created_at) VALUES(?,?,?,?,?,?)",
                draft.agentAppId(), draft.publisherName(), draft.executableIdentityJson(), 0, "PENDING", timestamp);
        execute(connection, "INSERT INTO registration_requests(request_id,agent_app_id,egress,manifest_json,status,submitted_at,credential_id_placeholder) VALUES(?,?,?,?,?,?,?)",
                draft.requestId(), draft.agentAppId(), draft.egress(), draft.manifestJson(), "PENDING", timestamp, draft.credentialIdPlaceholder());
        insertValues(connection, "registration_requested_scopes", "scope", draft.requestId(), draft.scopes());
        insertValues(connection, "registration_requested_namespaces", "namespace_id", draft.requestId(), draft.namespaces());
        insertValues(connection, "registration_requested_purposes", "purpose", draft.requestId(), draft.purposes());
        execute(connection, "INSERT INTO credentials(credential_id,agent_app_id,credential_epoch,status,created_at) VALUES(?,?,0,'PENDING',?)",
                draft.credentialIdPlaceholder(), draft.agentAppId(), timestamp);
    }

    /** Claim, registration graph insertion, receipt, and audit are one canonical transaction. */
    public OperationRepository.AtomicResult<RegistrationRecord> submitRegistrationAtomically(
            OperationRepository.OperationKey operationKey, String requestHash, RegistrationDraft draft,
            OperationRepository.CompletionFactory<RegistrationRecord> completionFactory) {
        Objects.requireNonNull(draft, "draft");
        OperationRepository operations = new OperationRepository(store, clock);
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                OperationRepository.ClaimResult claim = operations.claim(connection, operationKey, requestHash);
                if (!claim.executionGranted()) {
                    connection.commit();
                    return new OperationRepository.AtomicResult<>(claim.disposition(), null, claim.operation());
                }
                insertRegistration(connection, draft);
                RegistrationRecord record = findRegistration(connection, draft.requestId()).orElseThrow(
                        () -> new SQLException("inserted registration disappeared"));
                OperationRepository.CompletionDraft completion = OperationRepository.requireCompleted(
                        completionFactory.apply(record));
                OperationRepository.OperationRecord completed = operations.complete(connection, operationKey,
                        requestHash, completion.responseJson(), completion.status(), completion.audit());
                connection.commit();
                return new OperationRepository.AtomicResult<>(OperationRepository.ClaimDisposition.CLAIMED, record, completed);
            } catch (SQLException | RuntimeException failure) {
                OperationRepository.rollback(connection, failure);
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("atomic registration persistence failed", failure);
        }
    }

    public Optional<RegistrationRecord> findRegistration(String requestId) {
        return findRegistrationBy("rr.request_id", requestId);
    }

    public Optional<RegistrationRecord> findRegistrationByCredentialId(String credentialId) {
        return findRegistrationBy("rr.credential_id_placeholder", credentialId);
    }

    private Optional<RegistrationRecord> findRegistrationBy(String column, String value) {
        String sql = selectRegistration() + " WHERE " + column + "=?";
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, value);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.of(mapRegistration(connection, result));
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("registration read failed", failure);
        }
    }

    private Optional<RegistrationRecord> findRegistration(Connection connection, String requestId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(selectRegistration() + " WHERE rr.request_id=?")) {
            statement.setString(1, requestId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(mapRegistration(connection, result)) : Optional.empty();
            }
        }
    }

    public List<RegistrationRecord> listRegistrations(String status, int limit) {
        return listRegistrations(status, limit, null).registrations();
    }

    /** Stable keyset pagination ordered by submittedAt and requestId. */
    public RegistrationPage listRegistrations(String status, int limit, String cursor) {
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit must be 1..200");
        RegistrationCursor after = decodeCursor(cursor);
        List<String> conditions = new ArrayList<>();
        if (status != null) conditions.add("rr.status=?");
        if (after != null) conditions.add("(rr.submitted_at>? OR (rr.submitted_at=? AND rr.request_id>?))");
        String sql = selectRegistration()
                + (conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions))
                + " ORDER BY rr.submitted_at,rr.request_id LIMIT ?";
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            if (status != null) statement.setString(index++, status);
            if (after != null) {
                statement.setString(index++, after.submittedAt());
                statement.setString(index++, after.submittedAt());
                statement.setString(index++, after.requestId());
            }
            statement.setInt(index, limit + 1);
            List<RegistrationRecord> records = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) records.add(mapRegistration(connection, result));
            }
            boolean hasNext = records.size() > limit;
            if (hasNext) records.remove(records.size() - 1);
            String nextCursor = hasNext ? encodeCursor(records.get(records.size() - 1)) : null;
            return new RegistrationPage(List.copyOf(records), nextCursor);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("registration list failed", failure);
        }
    }

    public CredentialRecord activateOrRotateCredential(String credentialId, String secretHash) {
        if (secretHash == null || !secretHash.startsWith("sha256:")) throw new IllegalArgumentException("secretHash must use sha256:");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                CredentialRecord current = credentialById(connection, credentialId).orElseThrow(() -> new IllegalArgumentException("unknown credential"));
                CredentialFacts facts = credentialFacts(connection, credentialId);
                requireCredentialActionState(facts, CredentialAction.ROTATE);
                long nextEpoch = Math.max(current.credentialEpoch(), registrationEpoch(connection, current.agentAppId())) + 1;
                String timestamp = SqliteWikiStore.now(clock);
                execute(connection, "UPDATE credentials SET credential_epoch=?,secret_hash=?,status='ACTIVE',rotated_at=?,revoked_at=NULL WHERE credential_id=?",
                        nextEpoch, secretHash, timestamp, credentialId);
                execute(connection, "UPDATE agent_registrations SET credential_epoch=?,status='ACTIVE' WHERE agent_app_id=?", nextEpoch, current.agentAppId());
                execute(connection, "UPDATE registration_requests SET status='APPROVED',decided_at=? WHERE agent_app_id=?", timestamp, current.agentAppId());
                connection.commit();
                return credentialById(connection, credentialId).orElseThrow();
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("credential activation failed", failure);
        }
    }

    public CredentialRecord revokeCredential(String credentialId, String reason) {
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("reason must not be blank");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                CredentialRecord current = credentialById(connection, credentialId).orElseThrow(() -> new IllegalArgumentException("unknown credential"));
                long nextEpoch = Math.max(current.credentialEpoch(), registrationEpoch(connection, current.agentAppId())) + 1;
                long nextPolicyEpoch = incrementActivePolicyVaultRevisions(connection, current.agentAppId());
                execute(connection, "UPDATE credentials SET credential_epoch=?,status='REVOKED',secret_hash=NULL,revoked_at=? WHERE credential_id=?",
                        nextEpoch, SqliteWikiStore.now(clock), credentialId);
                execute(connection, "UPDATE agent_registrations SET credential_epoch=?,status='REVOKED' WHERE agent_app_id=?", nextEpoch, current.agentAppId());
                execute(connection, "UPDATE policies SET status='RETIRED',retired_at=? WHERE agent_app_id=? AND status='ACTIVE'", SqliteWikiStore.now(clock), current.agentAppId());
                connection.commit();
                CredentialRecord revoked = credentialById(connection, credentialId).orElseThrow();
                return new CredentialRecord(revoked.credentialId(), revoked.agentAppId(), revoked.credentialEpoch(), revoked.secretHash(), revoked.status(), revoked.rotatedAt(), revoked.revokedAt(), nextPolicyEpoch);
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("credential revocation failed", failure);
        }
    }

    /** Claim, revocation mutation, receipt, and audit are one canonical transaction. */
    public OperationRepository.AtomicResult<CredentialRecord> revokeCredentialAtomically(
            OperationRepository.OperationKey operationKey, String requestHash, String credentialId, String reason,
            OperationRepository.CompletionFactory<CredentialRecord> completionFactory) {
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("reason must not be blank");
        OperationRepository operations = new OperationRepository(store, clock);
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                OperationRepository.ClaimResult claim = operations.claim(connection, operationKey, requestHash);
                if (!claim.executionGranted()) {
                    connection.commit();
                    return new OperationRepository.AtomicResult<>(claim.disposition(), null, claim.operation());
                }
                CredentialRecord current = credentialById(connection, credentialId).orElseThrow(() -> new IllegalArgumentException("unknown credential"));
                long nextEpoch = Math.max(current.credentialEpoch(), registrationEpoch(connection, current.agentAppId())) + 1;
                long nextPolicyEpoch = incrementActivePolicyVaultRevisions(connection, current.agentAppId());
                String timestamp = SqliteWikiStore.now(clock);
                execute(connection, "UPDATE credentials SET credential_epoch=?,status='REVOKED',secret_hash=NULL,revoked_at=? WHERE credential_id=?",
                        nextEpoch, timestamp, credentialId);
                execute(connection, "UPDATE agent_registrations SET credential_epoch=?,status='REVOKED' WHERE agent_app_id=?", nextEpoch, current.agentAppId());
                execute(connection, "UPDATE policies SET status='RETIRED',retired_at=? WHERE agent_app_id=? AND status='ACTIVE'", timestamp, current.agentAppId());
                CredentialRecord stored = credentialById(connection, credentialId).orElseThrow();
                CredentialRecord revoked = new CredentialRecord(stored.credentialId(), stored.agentAppId(), stored.credentialEpoch(),
                        stored.secretHash(), stored.status(), stored.rotatedAt(), stored.revokedAt(), nextPolicyEpoch);
                OperationRepository.CompletionDraft completion = OperationRepository.requireCompleted(
                        completionFactory.apply(revoked));
                OperationRepository.OperationRecord completed = operations.complete(connection, operationKey, requestHash,
                        completion.responseJson(), completion.status(), completion.audit());
                connection.commit();
                return new OperationRepository.AtomicResult<>(OperationRepository.ClaimDisposition.CLAIMED, revoked, completed);
            } catch (SQLException | RuntimeException failure) {
                OperationRepository.rollback(connection, failure);
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("atomic credential revocation failed", failure);
        }
    }

    public PolicyRecord activatePolicy(String policyId, String agentAppId, String namespaceId, List<String> scopes, List<String> purposes) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                long epoch = incrementVaultPolicyRevision(connection, namespaceId);
                execute(connection, "UPDATE policies SET status='RETIRED',retired_at=? WHERE agent_app_id=? AND namespace_id=? AND status='ACTIVE'",
                        SqliteWikiStore.now(clock), agentAppId, namespaceId);
                execute(connection, "INSERT INTO policies(policy_id,agent_app_id,namespace_id,policy_epoch,status,created_at) VALUES(?,?,?,?,?,?)",
                        policyId, agentAppId, namespaceId, epoch, "ACTIVE", SqliteWikiStore.now(clock));
                insertPolicyValues(connection, "policy_scopes", "scope", policyId, scopes);
                insertPolicyValues(connection, "policy_purposes", "purpose", policyId, purposes);
                connection.commit();
                return new PolicyRecord(policyId, agentAppId, namespaceId, List.copyOf(scopes), List.copyOf(purposes), epoch, "ACTIVE");
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("policy activation failed", failure);
        }
    }

    public Optional<CredentialRecord> findCredential(String credentialId) {
        try (Connection connection = store.serviceConnection()) {
            return credentialById(connection, credentialId);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("credential read failed", failure);
        }
    }

    /**
     * Reads the fixed production bootstrap registration as one fail-closed aggregate. The result
     * never contains the bootstrap secret; only the expected persisted hash may be returned.
     */
    public BootstrapInspection inspectBootstrapState(FixedActiveCredential expected) {
        Objects.requireNonNull(expected, "expected");
        try (Connection connection = store.serviceConnection()) {
            BootstrapState state = inspectBootstrapState(connection, expected);
            return new BootstrapInspection(state, state == BootstrapState.VERIFIED ? expected.secretHash() : null);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("fixed bootstrap state inspection failed", failure);
        }
    }

    /**
     * Creates the fixed production bootstrap registration, credential, and policy atomically only
     * when the whole aggregate is absent. Any partial or divergent state fails closed.
     */
    public BootstrapResult ensureFixedActiveCredential(FixedActiveCredential expected) {
        Objects.requireNonNull(expected, "expected");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                BootstrapState state = inspectBootstrapState(connection, expected);
                if (state == BootstrapState.VERIFIED) {
                    connection.commit();
                    return new BootstrapResult(BootstrapDisposition.VERIFIED, expected.secretHash());
                }

                String timestamp = SqliteWikiStore.now(clock);
                execute(connection, "INSERT INTO agent_registrations(agent_app_id,publisher_name,executable_identity_json,credential_epoch,status,created_at) VALUES(?,?,?,?,?,?)",
                        expected.agentAppId(), expected.publisherName(), expected.executableIdentityJson(), 1, "ACTIVE", timestamp);
                execute(connection, "INSERT INTO registration_requests(request_id,agent_app_id,egress,manifest_json,status,submitted_at,decided_at,credential_id_placeholder) VALUES(?,?,?,?,?,?,?,?)",
                        expected.requestId(), expected.agentAppId(), expected.egress(), expected.manifestJson(), "APPROVED", timestamp, timestamp, expected.credentialId());
                insertValues(connection, "registration_requested_scopes", "scope", expected.requestId(), expected.scopes());
                insertValues(connection, "registration_requested_namespaces", "namespace_id", expected.requestId(), List.of(expected.namespaceId()));
                insertValues(connection, "registration_requested_purposes", "purpose", expected.requestId(), expected.purposes());
                execute(connection, "INSERT INTO credentials(credential_id,agent_app_id,credential_epoch,secret_hash,status,created_at,rotated_at) VALUES(?,?,?,?,?,?,?)",
                        expected.credentialId(), expected.agentAppId(), 1, expected.secretHash(), "ACTIVE", timestamp, timestamp);
                long policyEpoch = incrementVaultPolicyRevision(connection, expected.namespaceId());
                execute(connection, "INSERT INTO policies(policy_id,agent_app_id,namespace_id,policy_epoch,status,created_at) VALUES(?,?,?,?,?,?)",
                        expected.policyId(), expected.agentAppId(), expected.namespaceId(), policyEpoch, "ACTIVE", timestamp);
                insertPolicyValues(connection, "policy_scopes", "scope", expected.policyId(), expected.scopes());
                insertPolicyValues(connection, "policy_purposes", "purpose", expected.policyId(), expected.purposes());

                if (inspectBootstrapState(connection, expected) != BootstrapState.VERIFIED) {
                    throw new SQLException("fixed bootstrap aggregate did not verify after creation");
                }
                connection.commit();
                return new BootstrapResult(BootstrapDisposition.CREATED, expected.secretHash());
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("fixed bootstrap credential persistence failed", failure);
        }
    }

    /**
     * Claims a credential operation and freezes all DB facts needed for later CAS finalization.
     * Preparation never mutates current credential, registration, or policy rows.
     */
    public CredentialPlanResult prepareCredentialOperation(OperationRepository.OperationKey operationKey,
                                                           String requestHash, CredentialOperationDraft draft) {
        Objects.requireNonNull(draft, "draft");
        if (draft.action() == CredentialAction.ROTATE) requireHash(draft.proposedSecretHash());
        if (draft.action() == CredentialAction.REVOKE && draft.proposedSecretHash() != null) {
            throw new IllegalArgumentException("revoke plan must not have a proposedSecretHash");
        }
        OperationRepository operations = new OperationRepository(store, clock);
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                OperationRepository.ClaimResult claim = operations.claim(connection, operationKey, requestHash);
                Optional<CredentialOperationPlan> existing = findCredentialPlan(connection, operationKey);
                if (!claim.executionGranted()) {
                    CredentialOperationPlan plan = existing.orElseThrow(() ->
                            new StoreNotReadyException("credential operation receipt has no typed recovery plan"));
                    requirePlanReplay(plan, draft);
                    connection.commit();
                    return new CredentialPlanResult(claim.disposition(), plan, claim.operation());
                }
                CredentialFacts facts = credentialFacts(connection, draft.credentialId());
                requireCredentialActionState(facts, draft.action());
                RegistrationRecord registration = findRegistration(connection, facts.requestId()).orElseThrow(
                        () -> new SQLException("credential registration disappeared"));
                long targetEpoch = Math.max(facts.credentialEpoch(), facts.registrationEpoch()) + 1;
                String timestamp = SqliteWikiStore.now(clock);
                String policyFingerprint = activePolicyFingerprint(connection, facts.agentAppId());
                execute(connection, "INSERT INTO credential_operation_plans(operation_id,vault_id,principal,route,idempotency_key,request_id,action,reason,credential_id,agent_app_id,prior_credential_epoch,prior_secret_hash,prior_credential_status,prior_registration_epoch,prior_registration_status,prior_request_status,registration_fingerprint,prior_policy_fingerprint,proposed_secret_hash,target_credential_epoch,phase,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        draft.operationId(), operationKey.vaultId(), operationKey.principal(), operationKey.route(), operationKey.idempotencyKey(),
                        draft.requestId(), draft.action().name(), draft.reason(), draft.credentialId(), facts.agentAppId(),
                        facts.credentialEpoch(), facts.secretHash(), facts.credentialStatus(), facts.registrationEpoch(),
                        facts.registrationStatus(), facts.requestStatus(), registrationFingerprint(connection, registration), policyFingerprint,
                        draft.proposedSecretHash(), targetEpoch, "PENDING", timestamp, timestamp);
                if (draft.action() == CredentialAction.ROTATE && policyFingerprint.isEmpty()) {
                    for (PolicyActivationDraft policy : draft.initialPolicies()) {
                        if (!registration.namespaces().contains(policy.namespaceId()))
                            throw new IllegalArgumentException("initial policy namespace was not requested");
                        if (!new TreeSet<>(registration.scopes()).equals(new TreeSet<>(policy.scopes()))
                                || !new TreeSet<>(registration.purposes()).equals(new TreeSet<>(policy.purposes()))) {
                            throw new IllegalArgumentException("initial policy grants must equal the approved request");
                        }
                        execute(connection, "INSERT INTO credential_operation_plan_policies(operation_id,policy_id,namespace_id,scopes_json,purposes_json) VALUES(?,?,?,?,?)",
                                draft.operationId(), policy.policyId(), policy.namespaceId(), encodeValues(policy.scopes()), encodeValues(policy.purposes()));
                    }
                    if (draft.initialPolicies().size() != registration.namespaces().size()) {
                        throw new IllegalArgumentException("initial policy plan must cover every requested namespace");
                    }
                } else if (!draft.initialPolicies().isEmpty()) {
                    throw new IllegalArgumentException("existing policy or revoke plan must not replace policies");
                }
                CredentialOperationPlan plan = findCredentialPlan(connection, operationKey).orElseThrow(
                        () -> new SQLException("credential operation plan disappeared"));
                connection.commit();
                return new CredentialPlanResult(OperationRepository.ClaimDisposition.CLAIMED, plan, claim.operation());
            } catch (SQLException | RuntimeException failure) {
                OperationRepository.rollback(connection, failure);
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("credential operation preparation failed", failure);
        }
    }

    public Optional<CredentialOperationPlan> findCredentialOperationPlan(OperationRepository.OperationKey operationKey) {
        try (Connection connection = store.serviceConnection()) {
            return findCredentialPlan(connection, operationKey);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("credential operation plan read failed", failure);
        }
    }

    public List<CredentialOperationPlan> listPendingCredentialOperationPlans() {
        String sql = credentialPlanSelect() + " WHERE cp.phase='PENDING' ORDER BY cp.created_at,cp.operation_id";
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = statement.executeQuery()) {
            List<CredentialOperationPlan> plans = new ArrayList<>();
            while (result.next()) plans.add(mapCredentialPlan(connection, result));
            return List.copyOf(plans);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("pending credential plan list failed", failure);
        }
    }

    /**
     * Finalizes a prepared operation only after the caller has verified the current external secret
     * hash. Credential, registration, policy, plan, receipt, and audit update atomically.
     */
    public CredentialFinalizeResult finalizeCredentialOperation(
            OperationRepository.OperationKey operationKey, String requestHash, String observedSecretHash,
            OperationRepository.CompletionFactory<CredentialOperationOutcome> completionFactory) {
        OperationRepository operations = new OperationRepository(store, clock);
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                OperationRepository.OperationRecord operation = OperationRepository.find(connection, operationKey)
                        .orElseThrow(() -> new IllegalArgumentException("operation was not prepared"));
                if (!operation.requestHash().equals(requestHash)) throw new IdempotencyKeyReusedException();
                CredentialOperationPlan plan = findCredentialPlan(connection, operationKey).orElseThrow(
                        () -> new IllegalArgumentException("credential operation was not prepared"));
                requireObservedExternalState(plan, observedSecretHash);
                if (!"PENDING".equals(operation.completionStatus())) {
                    if (!operation.completionStatus().equals(plan.phase())) {
                        throw new StoreNotReadyException("credential plan phase does not match its operation receipt");
                    }
                    connection.commit();
                    return new CredentialFinalizeResult(OperationRepository.ClaimDisposition.valueOf(operation.completionStatus()), null, plan, operation);
                }
                if (!"PENDING".equals(plan.phase())) {
                    throw new StoreNotReadyException("pending operation receipt has a non-pending credential plan");
                }
                requirePriorFacts(connection, plan);
                String timestamp = SqliteWikiStore.now(clock);
                long policyEpoch;
                if (plan.action() == CredentialAction.ROTATE) {
                    execute(connection, "UPDATE credentials SET credential_epoch=?,secret_hash=?,status='ACTIVE',rotated_at=?,revoked_at=NULL WHERE credential_id=?",
                            plan.targetCredentialEpoch(), plan.proposedSecretHash(), timestamp, plan.credentialId());
                    execute(connection, "UPDATE agent_registrations SET credential_epoch=?,status='ACTIVE' WHERE agent_app_id=?",
                            plan.targetCredentialEpoch(), plan.agentAppId());
                    execute(connection, "UPDATE registration_requests SET status='APPROVED',decided_at=COALESCE(decided_at,?) WHERE agent_app_id=?",
                            timestamp, plan.agentAppId());
                    policyEpoch = activatePlannedPolicies(connection, plan);
                } else {
                    policyEpoch = incrementActivePolicyVaultRevisions(connection, plan.agentAppId());
                    execute(connection, "UPDATE credentials SET credential_epoch=?,status='REVOKED',secret_hash=NULL,revoked_at=? WHERE credential_id=?",
                            plan.targetCredentialEpoch(), timestamp, plan.credentialId());
                    execute(connection, "UPDATE agent_registrations SET credential_epoch=?,status='REVOKED' WHERE agent_app_id=?",
                            plan.targetCredentialEpoch(), plan.agentAppId());
                    execute(connection, "UPDATE policies SET status='RETIRED',retired_at=? WHERE agent_app_id=? AND status='ACTIVE'",
                            timestamp, plan.agentAppId());
                }
                CredentialRecord credential = credentialById(connection, plan.credentialId()).orElseThrow();
                CredentialOperationOutcome outcome = new CredentialOperationOutcome(plan.operationId(), plan.action(),
                        credential, policyEpoch, Instant.parse(timestamp));
                OperationRepository.CompletionDraft completion = OperationRepository.requireCompleted(
                        completionFactory.apply(outcome));
                OperationRepository.OperationRecord completed = operations.complete(connection, operationKey, requestHash,
                        completion.responseJson(), completion.status(), completion.audit());
                execute(connection, "UPDATE credential_operation_plans SET phase=?,updated_at=? WHERE operation_id=? AND phase='PENDING'",
                        completion.status().name(), timestamp, plan.operationId());
                CredentialOperationPlan finalized = findCredentialPlan(connection, operationKey).orElseThrow();
                connection.commit();
                return new CredentialFinalizeResult(OperationRepository.ClaimDisposition.CLAIMED, outcome, finalized, completed);
            } catch (SQLException | RuntimeException failure) {
                OperationRepository.rollback(connection, failure);
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("credential operation finalization failed", failure);
        }
    }

    /**
     * Resolves a PENDING plan as FAILED only when external state is known to still equal the prior
     * state. Unknown/divergent external state must remain PENDING and fail startup closed.
     */
    public OperationRepository.OperationRecord failCredentialOperationIfExternalUnchanged(
            OperationRepository.OperationKey operationKey, String requestHash, String observedSecretHash,
            boolean externalSecretAbsent, OperationRepository.CompletionDraft failureCompletion) {
        if (failureCompletion.status() != wiki.core.model.OperationReceipt.CompletionStatus.FAILED) {
            throw new IllegalArgumentException("failure completion must use FAILED");
        }
        OperationRepository operations = new OperationRepository(store, clock);
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                CredentialOperationPlan plan = findCredentialPlan(connection, operationKey).orElseThrow(
                        () -> new IllegalArgumentException("credential operation was not prepared"));
                if (!"PENDING".equals(plan.phase())) throw new IllegalStateException("credential operation is not pending");
                boolean unchanged = plan.priorSecretHash() == null ? externalSecretAbsent
                        : Objects.equals(plan.priorSecretHash(), observedSecretHash);
                if (!unchanged) throw new IllegalStateException("external secret state is unknown; operation remains pending");
                requirePriorFacts(connection, plan);
                OperationRepository.OperationRecord failed = operations.complete(connection, operationKey, requestHash,
                        failureCompletion.responseJson(), failureCompletion.status(), failureCompletion.audit());
                execute(connection, "UPDATE credential_operation_plans SET phase='FAILED',updated_at=? WHERE operation_id=? AND phase='PENDING'",
                        SqliteWikiStore.now(clock), plan.operationId());
                connection.commit();
                return failed;
            } catch (SQLException | RuntimeException failure) {
                OperationRepository.rollback(connection, failure);
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("credential operation failure resolution failed", failure);
        }
    }

    private BootstrapState inspectBootstrapState(Connection connection, FixedActiveCredential expected) throws SQLException {
        int registrations = count(connection, "SELECT COUNT(*) FROM agent_registrations WHERE agent_app_id=?", expected.agentAppId());
        int requests = count(connection,
                "SELECT COUNT(*) FROM registration_requests WHERE request_id=? OR agent_app_id=? OR credential_id_placeholder=?",
                expected.requestId(), expected.agentAppId(), expected.credentialId());
        int credentials = count(connection,
                "SELECT COUNT(*) FROM credentials WHERE credential_id=? OR agent_app_id=?",
                expected.credentialId(), expected.agentAppId());
        int policies = count(connection,
                "SELECT COUNT(*) FROM policies WHERE policy_id=? OR agent_app_id=?",
                expected.policyId(), expected.agentAppId());
        if (registrations == 0 && requests == 0 && credentials == 0 && policies == 0) return BootstrapState.ABSENT;
        if (registrations != 1 || requests != 1 || credentials != 1 || policies != 1) throw bootstrapMismatch();

        long registrationEpoch;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT publisher_name,executable_identity_json,credential_epoch,status FROM agent_registrations WHERE agent_app_id=?")) {
            statement.setString(1, expected.agentAppId());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()
                        || !expected.publisherName().equals(result.getString(1))
                        || !expected.executableIdentityJson().equals(result.getString(2))
                        || result.getLong(3) < 1
                        || !"ACTIVE".equals(result.getString(4))) throw bootstrapMismatch();
                registrationEpoch = result.getLong(3);
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT agent_app_id,egress,manifest_json,status,decided_at,credential_id_placeholder FROM registration_requests WHERE request_id=?")) {
            statement.setString(1, expected.requestId());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()
                        || !expected.agentAppId().equals(result.getString(1))
                        || !expected.egress().equals(result.getString(2))
                        || !expected.manifestJson().equals(result.getString(3))
                        || !"APPROVED".equals(result.getString(4))
                        || result.getString(5) == null
                        || !expected.credentialId().equals(result.getString(6))) throw bootstrapMismatch();
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT agent_app_id,credential_epoch,secret_hash,status,rotated_at,revoked_at FROM credentials WHERE credential_id=?")) {
            statement.setString(1, expected.credentialId());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()
                        || !expected.agentAppId().equals(result.getString(1))
                        || result.getLong(2) != registrationEpoch
                        || !expected.secretHash().equals(result.getString(3))
                        || !"ACTIVE".equals(result.getString(4))
                        || result.getString(5) == null
                        || result.getString(6) != null) throw bootstrapMismatch();
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT agent_app_id,namespace_id,status,retired_at FROM policies WHERE policy_id=?")) {
            statement.setString(1, expected.policyId());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()
                        || !expected.agentAppId().equals(result.getString(1))
                        || !expected.namespaceId().equals(result.getString(2))
                        || !"ACTIVE".equals(result.getString(3))
                        || result.getString(4) != null) throw bootstrapMismatch();
            }
        }

        requireExactValues(connection, "registration_requested_scopes", "scope", "request_id", expected.requestId(), expected.scopes());
        requireExactValues(connection, "registration_requested_namespaces", "namespace_id", "request_id", expected.requestId(), List.of(expected.namespaceId()));
        requireExactValues(connection, "registration_requested_purposes", "purpose", "request_id", expected.requestId(), expected.purposes());
        requireExactValues(connection, "policy_scopes", "scope", "policy_id", expected.policyId(), expected.scopes());
        requireExactValues(connection, "policy_purposes", "purpose", "policy_id", expected.policyId(), expected.purposes());
        return BootstrapState.VERIFIED;
    }

    private RegistrationRecord mapRegistration(Connection connection, ResultSet result) throws SQLException {
        String requestId = result.getString(1);
        return new RegistrationRecord(requestId, result.getString(2), result.getString(3), result.getString(4),
                values(connection, "registration_requested_scopes", "scope", requestId),
                values(connection, "registration_requested_namespaces", "namespace_id", requestId),
                values(connection, "registration_requested_purposes", "purpose", requestId),
                result.getString(5), result.getString(6), Instant.parse(result.getString(7)),
                result.getString(8) == null ? null : Instant.parse(result.getString(8)), result.getString(9));
    }

    private Optional<CredentialRecord> credentialById(Connection connection, String credentialId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT credential_id,agent_app_id,credential_epoch,secret_hash,status,rotated_at,revoked_at FROM credentials WHERE credential_id=?")) {
            statement.setString(1, credentialId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.of(new CredentialRecord(result.getString(1), result.getString(2), result.getLong(3), result.getString(4), result.getString(5), instant(result, 6), instant(result, 7), null));
            }
        }
    }

    private CredentialFacts credentialFacts(Connection connection, String credentialId) throws SQLException {
        String sql = "SELECT c.agent_app_id,c.credential_epoch,c.secret_hash,c.status,ar.credential_epoch,ar.status,rr.request_id,rr.status "
                + "FROM credentials c JOIN agent_registrations ar ON ar.agent_app_id=c.agent_app_id "
                + "JOIN registration_requests rr ON rr.agent_app_id=ar.agent_app_id WHERE c.credential_id=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, credentialId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("unknown credential");
                CredentialFacts facts = new CredentialFacts(result.getString(1), result.getLong(2), result.getString(3),
                        result.getString(4), result.getLong(5), result.getString(6), result.getString(7), result.getString(8));
                if (result.next()) throw new StoreNotReadyException("credential registration is not unique");
                return facts;
            }
        }
    }

    private static void requireCredentialActionState(CredentialFacts facts, CredentialAction action) {
        boolean pendingActivation = "PENDING".equals(facts.credentialStatus())
                && "PENDING".equals(facts.registrationStatus()) && "PENDING".equals(facts.requestStatus());
        boolean activeRotation = "ACTIVE".equals(facts.credentialStatus())
                && "ACTIVE".equals(facts.registrationStatus()) && "APPROVED".equals(facts.requestStatus());
        if (action == CredentialAction.ROTATE && !pendingActivation && !activeRotation) {
            throw new IllegalStateException("credential lifecycle does not permit activation or rotation");
        }
        if (action == CredentialAction.REVOKE
                && !"PENDING".equals(facts.credentialStatus()) && !"ACTIVE".equals(facts.credentialStatus())) {
            throw new IllegalStateException("credential lifecycle does not permit revocation");
        }
    }

    private static void requireObservedExternalState(CredentialOperationPlan plan, String observedSecretHash) {
        if (plan.action() == CredentialAction.ROTATE
                && !Objects.equals(plan.proposedSecretHash(), observedSecretHash)) {
            throw new IllegalStateException("observed bootstrap secret hash does not match the proposed hash");
        }
        if (plan.action() == CredentialAction.REVOKE && observedSecretHash != null) {
            throw new IllegalStateException("bootstrap secret still exists after revocation");
        }
    }

    private Optional<CredentialOperationPlan> findCredentialPlan(Connection connection,
                                                                  OperationRepository.OperationKey key) throws SQLException {
        String sql = credentialPlanSelect() + " WHERE cp.vault_id=? AND cp.principal=? AND cp.route=? AND cp.idempotency_key=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key.vaultId());
            statement.setString(2, key.principal());
            statement.setString(3, key.route());
            statement.setString(4, key.idempotencyKey());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(mapCredentialPlan(connection, result)) : Optional.empty();
            }
        }
    }

    private static String credentialPlanSelect() {
        return "SELECT cp.operation_id,cp.vault_id,cp.principal,cp.route,cp.idempotency_key,cp.request_id,cp.action,cp.reason," +
                "cp.credential_id,cp.agent_app_id,cp.prior_credential_epoch,cp.prior_secret_hash,cp.prior_credential_status," +
                "cp.prior_registration_epoch,cp.prior_registration_status,cp.prior_request_status,cp.registration_fingerprint," +
                "cp.prior_policy_fingerprint,cp.proposed_secret_hash,cp.target_credential_epoch,cp.phase,cp.created_at,cp.updated_at " +
                "FROM credential_operation_plans cp";
    }

    private CredentialOperationPlan mapCredentialPlan(Connection connection, ResultSet result) throws SQLException {
        String operationId = result.getString(1);
        List<PolicyActivationDraft> policies = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT policy_id,namespace_id,scopes_json,purposes_json FROM credential_operation_plan_policies WHERE operation_id=? ORDER BY namespace_id")) {
            statement.setString(1, operationId);
            try (ResultSet policyResult = statement.executeQuery()) {
                while (policyResult.next()) policies.add(new PolicyActivationDraft(policyResult.getString(1),
                        policyResult.getString(2), decodeValues(policyResult.getString(3)), decodeValues(policyResult.getString(4))));
            }
        }
        return new CredentialOperationPlan(operationId,
                new OperationRepository.OperationKey(result.getString(2), result.getString(3), result.getString(4), result.getString(5)),
                result.getString(6), CredentialAction.valueOf(result.getString(7)), result.getString(8), result.getString(9), result.getString(10),
                result.getLong(11), result.getString(12), result.getString(13), result.getLong(14), result.getString(15), result.getString(16),
                result.getString(17), result.getString(18), result.getString(19), result.getLong(20), result.getString(21),
                Instant.parse(result.getString(22)), Instant.parse(result.getString(23)), policies);
    }

    private void requirePriorFacts(Connection connection, CredentialOperationPlan plan) throws SQLException {
        CredentialFacts current = credentialFacts(connection, plan.credentialId());
        RegistrationRecord registration = findRegistration(connection, current.requestId()).orElseThrow();
        if (!plan.agentAppId().equals(current.agentAppId())
                || plan.priorCredentialEpoch() != current.credentialEpoch()
                || !Objects.equals(plan.priorSecretHash(), current.secretHash())
                || !plan.priorCredentialStatus().equals(current.credentialStatus())
                || plan.priorRegistrationEpoch() != current.registrationEpoch()
                || !plan.priorRegistrationStatus().equals(current.registrationStatus())
                || !plan.priorRequestStatus().equals(current.requestStatus())
                || !plan.registrationFingerprint().equals(registrationFingerprint(connection, registration))
                || !plan.priorPolicyFingerprint().equals(activePolicyFingerprint(connection, plan.agentAppId()))) {
            throw new IllegalStateException("credential operation prior facts changed after preparation");
        }
    }

    private long activatePlannedPolicies(Connection connection, CredentialOperationPlan plan) throws SQLException {
        if (plan.initialPolicies().isEmpty()) return maxActivePolicyEpoch(connection, plan.agentAppId());
        long maximum = 0;
        for (PolicyActivationDraft policy : plan.initialPolicies()) {
            long epoch = incrementVaultPolicyRevision(connection, policy.namespaceId());
            execute(connection, "INSERT INTO policies(policy_id,agent_app_id,namespace_id,policy_epoch,status,created_at) VALUES(?,?,?,?,?,?)",
                    policy.policyId(), plan.agentAppId(), policy.namespaceId(), epoch, "ACTIVE", SqliteWikiStore.now(clock));
            insertPolicyValues(connection, "policy_scopes", "scope", policy.policyId(), policy.scopes());
            insertPolicyValues(connection, "policy_purposes", "purpose", policy.policyId(), policy.purposes());
            maximum = Math.max(maximum, epoch);
        }
        return maximum;
    }

    private static long maxActivePolicyEpoch(Connection connection, String agentAppId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COALESCE(MAX(v.policy_revision),0) FROM policies p JOIN namespaces n ON n.namespace_id=p.namespace_id " +
                        "JOIN vaults v ON v.vault_id=n.vault_id WHERE p.agent_app_id=? AND p.status='ACTIVE'")) {
            statement.setString(1, agentAppId);
            try (ResultSet result = statement.executeQuery()) { return result.next() ? result.getLong(1) : 0; }
        }
    }

    private String activePolicyFingerprint(Connection connection, String agentAppId) throws SQLException {
        StringBuilder value = new StringBuilder();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT policy_id,namespace_id,policy_epoch FROM policies WHERE agent_app_id=? AND status='ACTIVE' ORDER BY namespace_id,policy_id")) {
            statement.setString(1, agentAppId);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    String policyId = result.getString(1);
                    value.append(policyId).append('|').append(result.getString(2)).append('|').append(result.getLong(3)).append('|')
                            .append(encodeValues(ownerValues(connection, "policy_scopes", "scope", "policy_id", policyId))).append('|')
                            .append(encodeValues(ownerValues(connection, "policy_purposes", "purpose", "policy_id", policyId))).append('\n');
                }
            }
        }
        return value.toString();
    }

    private static String registrationFingerprint(Connection connection, RegistrationRecord registration) throws SQLException {
        String manifest;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT manifest_json FROM registration_requests WHERE request_id=?")) {
            statement.setString(1, registration.requestId());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("registration manifest disappeared");
                manifest = result.getString(1);
            }
        }
        return String.join("\n", registration.requestId(), registration.publisherName(), registration.agentAppId(),
                registration.executableIdentityJson(), encodeValues(registration.scopes()), encodeValues(registration.namespaces()),
                encodeValues(registration.purposes()), registration.egress(), manifest, registration.status(),
                registration.submittedAt().toString(), String.valueOf(registration.decidedAt()), registration.credentialIdPlaceholder());
    }

    private static void requirePlanReplay(CredentialOperationPlan plan, CredentialOperationDraft draft) {
        // OperationKey + requestHash already identify the client command. IDs, proposed secrets,
        // and initial policy IDs are generated per server attempt, so the durable first plan wins.
        if (plan.action() != draft.action() || !plan.reason().equals(draft.reason())
                || !plan.credentialId().equals(draft.credentialId())) {
            throw new IdempotencyKeyReusedException();
        }
    }

    private static String encodeValues(List<String> values) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(String.join("\n", new TreeSet<>(values)).getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> decodeValues(String encoded) {
        if (encoded.isEmpty()) return List.of();
        return List.of(new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8).split("\\n", -1));
    }

    private long registrationEpoch(Connection connection, String appId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT credential_epoch FROM agent_registrations WHERE agent_app_id=?")) {
            statement.setString(1, appId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("missing agent registration");
                return result.getLong(1);
            }
        }
    }

    private long incrementVaultPolicyRevision(Connection connection, String namespaceId) throws SQLException {
        execute(connection, "UPDATE vaults SET policy_revision=policy_revision+1 WHERE vault_id=(SELECT vault_id FROM namespaces WHERE namespace_id=?)", namespaceId);
        try (PreparedStatement statement = connection.prepareStatement("SELECT v.policy_revision FROM vaults v JOIN namespaces n ON n.vault_id=v.vault_id WHERE n.namespace_id=?")) {
            statement.setString(1, namespaceId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("unknown namespace");
                return result.getLong(1);
            }
        }
    }

    private long incrementActivePolicyVaultRevisions(Connection connection, String agentAppId) throws SQLException {
        execute(connection, "UPDATE vaults SET policy_revision=policy_revision+1 WHERE vault_id IN "
                + "(SELECT DISTINCT n.vault_id FROM policies p JOIN namespaces n ON n.namespace_id=p.namespace_id WHERE p.agent_app_id=? AND p.status='ACTIVE')",
                agentAppId);
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COALESCE(MAX(v.policy_revision),0) FROM vaults v JOIN namespaces n ON n.vault_id=v.vault_id "
                        + "JOIN policies p ON p.namespace_id=n.namespace_id WHERE p.agent_app_id=? AND p.status='ACTIVE'")) {
            statement.setString(1, agentAppId);
            try (ResultSet result = statement.executeQuery()) {
            return result.next() ? result.getLong(1) : 0;
            }
        }
    }

    private static String selectRegistration() {
        return "SELECT rr.request_id,ar.publisher_name,ar.agent_app_id,ar.executable_identity_json,rr.egress,rr.status,rr.submitted_at,rr.decided_at,rr.credential_id_placeholder "
                + "FROM registration_requests rr JOIN agent_registrations ar ON ar.agent_app_id=rr.agent_app_id";
    }

    private static String encodeCursor(RegistrationRecord record) {
        String value = record.submittedAt().toString() + "\n" + record.requestId();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static RegistrationCursor decodeCursor(String cursor) {
        if (cursor == null) return null;
        if (cursor.isBlank()) throw new IllegalArgumentException("cursor must not be blank");
        try {
            String value = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int separator = value.indexOf('\n');
            if (separator <= 0 || separator == value.length() - 1) throw new IllegalArgumentException("invalid cursor");
            String submittedAt = Instant.parse(value.substring(0, separator)).toString();
            return new RegistrationCursor(submittedAt, value.substring(separator + 1));
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("invalid cursor", failure);
        }
    }

    private static void insertValues(Connection connection, String table, String column, String requestId, List<String> values) throws SQLException {
        for (String value : values) execute(connection, "INSERT INTO " + table + "(request_id," + column + ") VALUES(?,?)", requestId, value);
    }

    private static void insertPolicyValues(Connection connection, String table, String column, String policyId, List<String> values) throws SQLException {
        for (String value : values) execute(connection, "INSERT INTO " + table + "(policy_id," + column + ") VALUES(?,?)", policyId, value);
    }

    private static List<String> values(Connection connection, String table, String column, String requestId) throws SQLException {
        List<String> values = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT " + column + " FROM " + table + " WHERE request_id=? ORDER BY " + column)) {
            statement.setString(1, requestId);
            try (ResultSet result = statement.executeQuery()) { while (result.next()) values.add(result.getString(1)); }
        }
        return List.copyOf(values);
    }

    private static List<String> ownerValues(Connection connection, String table, String column,
                                            String ownerColumn, String ownerId) throws SQLException {
        List<String> values = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + column + " FROM " + table + " WHERE " + ownerColumn + "=? ORDER BY " + column)) {
            statement.setString(1, ownerId);
            try (ResultSet result = statement.executeQuery()) { while (result.next()) values.add(result.getString(1)); }
        }
        return List.copyOf(values);
    }

    private static int count(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < values.length; index++) statement.setObject(index + 1, values[index]);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("count query returned no row");
                return result.getInt(1);
            }
        }
    }

    private static void requireExactValues(Connection connection, String table, String column, String ownerColumn,
                                           String ownerId, List<String> expected) throws SQLException {
        Set<String> actual = new TreeSet<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + column + " FROM " + table + " WHERE " + ownerColumn + "=?")) {
            statement.setString(1, ownerId);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) actual.add(result.getString(1));
            }
        }
        if (!actual.equals(new TreeSet<>(expected))) throw bootstrapMismatch();
    }

    private static IllegalStateException bootstrapMismatch() {
        return new IllegalStateException("fixed bootstrap state is partial or does not match the expected identity");
    }

    private static void rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    static void execute(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < values.length; index++) statement.setObject(index + 1, values[index]);
            statement.executeUpdate();
        }
    }

    private static Instant instant(ResultSet result, int index) throws SQLException {
        String value = result.getString(index);
        return value == null ? null : Instant.parse(value);
    }

    public record RegistrationDraft(String requestId, String publisherName, String agentAppId, String executableIdentityJson,
                                    List<String> scopes, List<String> namespaces, List<String> purposes,
                                    String egress, String manifestJson, String credentialIdPlaceholder) {
        public RegistrationDraft {
            scopes = List.copyOf(scopes); namespaces = List.copyOf(namespaces); purposes = List.copyOf(purposes);
        }
    }

    public record RegistrationRecord(String requestId, String publisherName, String agentAppId, String executableIdentityJson,
                                     List<String> scopes, List<String> namespaces, List<String> purposes,
                                     String egress, String status, Instant submittedAt, Instant decidedAt, String credentialIdPlaceholder) { }

    public record RegistrationPage(List<RegistrationRecord> registrations, String nextCursor) {
        public RegistrationPage { registrations = List.copyOf(registrations); }
    }

    private record RegistrationCursor(String submittedAt, String requestId) { }

    public record CredentialRecord(String credentialId, String agentAppId, long credentialEpoch, String secretHash,
                                   String status, Instant rotatedAt, Instant revokedAt, Long policyEpoch) { }

    public record PolicyRecord(String policyId, String agentAppId, String namespaceId, List<String> scopes,
                               List<String> purposes, long policyEpoch, String status) { }

    public enum CredentialAction { ROTATE, REVOKE }

    public record PolicyActivationDraft(String policyId, String namespaceId, List<String> scopes, List<String> purposes) {
        public PolicyActivationDraft {
            policyId = required(policyId, "policyId");
            namespaceId = required(namespaceId, "namespaceId");
            scopes = normalizedSet(scopes, "scopes");
            purposes = normalizedSet(purposes, "purposes");
        }
    }

    public record CredentialOperationDraft(String operationId, String requestId, CredentialAction action,
                                           String credentialId, String reason, String proposedSecretHash,
                                           List<PolicyActivationDraft> initialPolicies) {
        public CredentialOperationDraft {
            operationId = required(operationId, "operationId");
            requestId = required(requestId, "requestId");
            Objects.requireNonNull(action, "action");
            credentialId = required(credentialId, "credentialId");
            reason = required(reason, "reason");
            initialPolicies = List.copyOf(initialPolicies);
        }
    }

    public record CredentialOperationPlan(String operationId, OperationRepository.OperationKey operationKey,
                                          String requestId, CredentialAction action, String reason,
                                          String credentialId, String agentAppId, long priorCredentialEpoch,
                                          String priorSecretHash, String priorCredentialStatus,
                                          long priorRegistrationEpoch, String priorRegistrationStatus,
                                          String priorRequestStatus, String registrationFingerprint,
                                          String priorPolicyFingerprint, String proposedSecretHash,
                                          long targetCredentialEpoch, String phase, Instant createdAt,
                                          Instant updatedAt, List<PolicyActivationDraft> initialPolicies) {
        public CredentialOperationPlan { initialPolicies = List.copyOf(initialPolicies); }
    }

    public record CredentialPlanResult(OperationRepository.ClaimDisposition disposition,
                                       CredentialOperationPlan plan, OperationRepository.OperationRecord operation) {
        public CredentialPlanResult {
            Objects.requireNonNull(disposition, "disposition");
            Objects.requireNonNull(operation, "operation");
        }
        public boolean preparedNow() { return disposition == OperationRepository.ClaimDisposition.CLAIMED; }
    }

    public record CredentialOperationOutcome(String operationId, CredentialAction action,
                                             CredentialRecord credential, long policyEpoch, Instant occurredAt) { }

    public record CredentialFinalizeResult(OperationRepository.ClaimDisposition disposition,
                                           CredentialOperationOutcome outcome, CredentialOperationPlan plan,
                                           OperationRepository.OperationRecord operation) {
        public CredentialFinalizeResult {
            Objects.requireNonNull(disposition, "disposition");
            Objects.requireNonNull(plan, "plan");
            Objects.requireNonNull(operation, "operation");
        }
        public boolean finalizedNow() { return disposition == OperationRepository.ClaimDisposition.CLAIMED; }
    }

    private record CredentialFacts(String agentAppId, long credentialEpoch, String secretHash,
                                   String credentialStatus, long registrationEpoch,
                                   String registrationStatus, String requestId, String requestStatus) { }

    public enum BootstrapState { ABSENT, VERIFIED }
    public enum BootstrapDisposition { CREATED, VERIFIED }

    public record FixedActiveCredential(String requestId, String policyId, String agentAppId, String credentialId,
                                        String publisherName, String executableIdentityJson, String namespaceId,
                                        List<String> scopes, List<String> purposes, String egress,
                                        String manifestJson, String secretHash) {
        public FixedActiveCredential {
            requestId = required(requestId, "requestId");
            policyId = required(policyId, "policyId");
            agentAppId = required(agentAppId, "agentAppId");
            credentialId = required(credentialId, "credentialId");
            publisherName = required(publisherName, "publisherName");
            executableIdentityJson = required(executableIdentityJson, "executableIdentityJson");
            namespaceId = required(namespaceId, "namespaceId");
            scopes = normalizedSet(scopes, "scopes");
            purposes = normalizedSet(purposes, "purposes");
            egress = required(egress, "egress");
            manifestJson = required(manifestJson, "manifestJson");
            requireHash(secretHash);
        }
    }

    public record BootstrapInspection(BootstrapState state, String secretHash) {
        public BootstrapInspection { Objects.requireNonNull(state, "state"); }
    }

    public record BootstrapResult(BootstrapDisposition disposition, String secretHash) {
        public BootstrapResult {
            Objects.requireNonNull(disposition, "disposition");
            requireHash(secretHash);
        }
    }

    private static List<String> normalizedSet(List<String> values, String name) {
        Objects.requireNonNull(values, name);
        if (values.isEmpty()) throw new IllegalArgumentException(name + " must not be empty");
        List<String> copy = values.stream().map(value -> required(value, name + " entry")).toList();
        if (new HashSet<>(copy).size() != copy.size()) throw new IllegalArgumentException(name + " must not contain duplicates");
        return List.copyOf(copy);
    }

    private static void requireHash(String hash) {
        if (hash == null || !hash.startsWith("sha256:") || hash.length() <= "sha256:".length()) {
            throw new IllegalArgumentException("secretHash must use sha256:");
        }
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
        return value;
    }
}
