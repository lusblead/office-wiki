package wiki.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.Base64;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import wiki.http.application.port.SharedWikiS2Port;
import wiki.http.application.port.TokenSecretProvider;
import wiki.http.HttpConfiguration;
import wiki.http.SharedWikiHttpApplication;
import wiki.http.web.ServiceIdentity;
import wiki.storage.sqlite.SqliteWikiStore;
import wiki.storage.sqlite.RegistrationRepository;
import wiki.storage.sqlite.PreBindRestoreManager;
import wiki.windows.CurrentWindowsUser;
import wiki.windows.WindowsAcl;
import wiki.service.semantic.OfficeSearch;

/**
 * The only executable Shared Wiki application. Resource ownership intentionally
 * follows the S2 recovery protocol: Windows ownership, canonical store, HTTP
 * bind, then secret-free discovery publication.
 */
@SpringBootApplication(scanBasePackages = {"wiki.service"})
@ComponentScan(basePackages = "wiki.http.web")
@Import({SharedWikiHttpApplication.class, HttpConfiguration.class})
public class SharedWikiServiceApplication {
    private static final Duration ARTIFACT_ORPHAN_GRACE = Duration.ofHours(24);
    private static final String ADMIN_REQUEST_ID = "reg_shared_wiki_admin";
    private static final String ADMIN_POLICY_ID = "pol_shared_wiki_admin";
    static final String ADMIN_APP_ID = "app.shared.wiki.admin";
    static final String ADMIN_CREDENTIAL_ID = "cred_shared_wiki_admin";
    private static final List<String> ADMIN_SCOPES = List.of("wiki.meta", "wiki.admin", "wiki.read");
    private static final List<String> ADMIN_PURPOSES = List.of("administration");
    @Bean
    ServiceIdentity serviceIdentity(Clock clock) {
        return new ServiceIdentity("srv_" + UUID.randomUUID().toString().replace("-", ""), Instant.now(clock));
    }

    @Bean
    Clock serviceClock() {
        return Clock.systemUTC();
    }

    /**
     * Opens all pre-bind resources atomically from the process perspective. A
     * failed later step closes every earlier resource before Spring can bind a
     * socket, keeping a broken service undiscoverable.
     */
    @Bean(destroyMethod = "close")
    ServiceResources serviceResources(Environment environment, ObjectMapper mapper, Clock serviceClock) {
        validateLoopbackBinding(environment);
        Path dataDirectory = absolutePath(environment, "shared-wiki.data-directory");
        Path runtimeDirectory = absolutePath(environment, "shared-wiki.runtime-directory");
        String databaseFile = required(environment, "shared-wiki.database-file");
        if (databaseFile.contains("/") || databaseFile.contains("\\") || databaseFile.isBlank()) {
            throw new IllegalStateException("shared-wiki.database-file must be a file name");
        }
        String credentialPrefix = required(environment, "shared-wiki.credential-target-prefix");
        boolean testPrefixAllowed = environment.getProperty("shared-wiki.allow-test-credential-prefix", Boolean.class, false);
        PersonalRuntimePolicy.validate(environment, dataDirectory, runtimeDirectory, credentialPrefix, testPrefixAllowed);
        WindowsRuntimeAdapter runtime = new WindowsRuntimeAdapter(dataDirectory, runtimeDirectory);
        SqliteWikiStore store = null;
        CredentialManagerTokenSecretProvider tokenSecrets = null;
        OutboxIndexWorker outboxWorker = null;
        try {
            runtime.acquireSingleInstance();
            runtime.validateDataDirectory();
            PreBindRestoreManager restore = new PreBindRestoreManager(dataDirectory, dataDirectory.resolve("restore-quarantine"), databaseFile);
            CredentialManagerSecretStore bootstrapSecrets = new CredentialManagerSecretStore(credentialPrefix);
            String requestedRestore = environment.getProperty("shared-wiki.restore-backup-id");
            if (requestedRestore != null && !requestedRestore.isBlank()) {
                restore.request(checkedBackup(dataDirectory, requestedRestore));
            }
            boolean restoredDatabase = Files.exists(dataDirectory.resolve(".restore-journal.properties"));
            restore.recoverAndRebuild(activeDatabase -> {
                try (SqliteWikiStore restored = SqliteWikiStore.open(activeDatabase)) {
                    // Reject foreign backups before the journal commits the switch. Never mint
                    // replacement credentials in a restored database.
                    if (!verifyAdministrator(restored, mapper, bootstrapSecrets)) {
                        throw new IllegalStateException("fixed administrator secret is missing");
                    }
                    var index = restored.search().rebuildFts();
                    if (!index.available() || index.indexedThroughCommitSeq() != restored.health().currentCommit()) {
                        throw new IllegalStateException("restored derived index is not current");
                    }
                }
            });
            store = SqliteWikiStore.open(dataDirectory.resolve(databaseFile));
            store.artifacts().collectUnreferencedArtifacts(ARTIFACT_ORPHAN_GRACE);
            String subjectSidHash = CurrentWindowsUser.currentSidHash();
            store.canonical().ensureVaultAndNamespace(
                S2ServiceAdapter.VAULT_ID,
                subjectSidHash,
                S2ServiceAdapter.DEFAULT_NAMESPACE,
                S2ServiceAdapter.DEFAULT_NAMESPACE,
                "PERSONAL");
            ensureFixedAdministrator(store, mapper, bootstrapSecrets);
            Duration strongSearchWait = strongSearchWait(environment);
            IndexProgressAwaiter indexProgress = IndexProgressAwaiter.configured(strongSearchWait);
            S2ServiceAdapter adapter = new S2ServiceAdapter(
                store, mapper, serviceClock, subjectSidHash, bootstrapSecrets, indexProgress);
            adapter.recoverPendingCredentialOperations();
            outboxWorker = new OutboxIndexWorker(store, indexProgress);
            outboxWorker.recoverBeforeBind();
            outboxWorker.start();
            tokenSecrets = new CredentialManagerTokenSecretProvider(credentialPrefix);
            var resources = new ServiceResources(runtime, store, tokenSecrets, adapter, outboxWorker);
            var scope = new wiki.storage.sqlite.HumanPageRepository.Scope(
                    S2ServiceAdapter.VAULT_ID, S2ServiceAdapter.DEFAULT_NAMESPACE, "human:" + subjectSidHash, subjectSidHash);
            resources.search = new OfficeSearch(store, scope, dataDirectory.getParent(), mapper, serviceClock, restoredDatabase);
            adapter.setOfficeSearch(resources.search);
            return resources;
        } catch (RuntimeException failure) {
            closeAfterFailedStart(runtime, store, tokenSecrets, outboxWorker, failure);
            throw failure;
        }
    }

    @Bean
    SharedWikiS2Port sharedWikiS2Port(ServiceResources resources) {
        return resources.adapter();
    }

    @Bean
    TokenSecretProvider tokenSecretProvider(ServiceResources resources) {
        return resources.tokenSecrets();
    }

    @Bean(destroyMethod = "close")
    UiSessions uiSessions(ServiceResources resources, Environment environment, Clock clock) {
        return new UiSessions(clock,
                environment.getProperty("shared-wiki.workbench.enabled", Boolean.class, false),
                environment.getProperty("shared-wiki.workbench.write-enabled", Boolean.class, false));
    }

    @Bean
    OfficeCliController officeCliController(UiSessions sessions, ServiceIdentity identity, Environment environment,
                                             ConfigurableApplicationContext context, ObjectMapper mapper) {
        return new OfficeCliController(sessions, identity,
                environment.getProperty("shared-wiki.cli-headless", Boolean.class, false), context, mapper);
    }

    @Bean
    org.springframework.boot.web.servlet.FilterRegistrationBean<UiSessionFilter> uiBoundary(UiSessions sessions, ObjectMapper mapper) {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(new UiSessionFilter(sessions, mapper));
        registration.setOrder(-250);
        registration.addUrlPatterns("/*");
        return registration;
    }

    @Bean
    wiki.workbench.WorkbenchController workbenchController(ServiceResources resources, UiSessions sessions,
                                                          Environment environment, Clock clock) {
        String owner = CurrentWindowsUser.currentSidHash();
        Path data = absolutePath(environment, "shared-wiki.data-directory");
        Path backups = data.resolve("backups");
        return new wiki.workbench.WorkbenchController(resources.store.humanPages(), resources.store.pageAttachments(),
                new wiki.storage.sqlite.HumanPageRepository.Scope(S2ServiceAdapter.VAULT_ID, S2ServiceAdapter.DEFAULT_NAMESPACE,
                        "human:" + owner, owner), sessions, resources.store.backups(backups), data, backups, clock, resources.search);
    }

    @Bean
    wiki.workbench.WorkbenchPageController workbenchPageController() { return new wiki.workbench.WorkbenchPageController(); }

    @Bean
    wiki.workbench.PortableContentController portableContentController(ServiceResources resources, UiSessions sessions, Clock clock) {
        String owner = CurrentWindowsUser.currentSidHash();
        return new wiki.workbench.PortableContentController(resources.store.humanPages(), resources.store.pageAttachments(), resources.store.humanImports(),
                new wiki.storage.sqlite.HumanPageRepository.Scope(S2ServiceAdapter.VAULT_ID, S2ServiceAdapter.DEFAULT_NAMESPACE, "human:" + owner, owner), sessions, clock, resources.search);
    }

    /** Publishes only after the actual embedded server has selected its random loopback port. */
    @Bean
    ApplicationListener<WebServerInitializedEvent> discoveryPublisher(
            ServiceResources resources, ServiceIdentity identity) {
        return event -> {
            String baseUrl = "http://127.0.0.1:" + event.getWebServer().getPort();
            resources.publishDiscovery(baseUrl, identity);
        };
    }

    private static Path checkedBackup(Path data, String id) {
        if (!id.matches("human-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")) {
            throw new IllegalArgumentException("invalid office backup identifier");
        }
        Path backups = data.resolve("backups");
        Path candidate = backups.resolve(id);
        Path quarantine = data.resolve("restore-quarantine");
        try {
            WindowsAcl.rejectReparsePoint(backups);
            if (Files.exists(quarantine, LinkOption.NOFOLLOW_LINKS)) WindowsAcl.rejectReparsePoint(quarantine);
            try (var files = Files.walk(candidate)) {
                for (var it = files.iterator(); it.hasNext(); ) WindowsAcl.rejectReparsePoint(it.next());
            }
        } catch (IOException failure) {
            throw new IllegalStateException("office backup path unavailable or unsafe", failure);
        }
        return candidate;
    }

    private static void validateLoopbackBinding(Environment environment) {
        if (!"127.0.0.1".equals(environment.getProperty("server.address"))) {
            throw new IllegalStateException("Shared Wiki must bind exactly to 127.0.0.1");
        }
        Integer port = environment.getProperty("server.port", Integer.class, 0);
        if (port == null || port != 0) {
            throw new IllegalStateException("Shared Wiki must bind a random loopback port");
        }
    }

    private static Path absolutePath(Environment environment, String key) {
        Path path = Path.of(required(environment, key));
        if (!path.isAbsolute()) {
            throw new IllegalStateException(key + " must be an absolute path");
        }
        return path.normalize();
    }

    private static String required(Environment environment, String key) {
        String value = environment.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(key + " is required");
        }
        return value;
    }

    private static Duration strongSearchWait(Environment environment) {
        Long value = environment.getProperty("shared-wiki.strong-search-wait-ms", Long.class,
                IndexProgressAwaiter.DEFAULT_STRONG_SEARCH_WAIT.toMillis());
        try {
            return Duration.ofMillis(value);
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("shared-wiki.strong-search-wait-ms must be 1..10000", invalid);
        }
    }

    private static void closeAfterFailedStart(WindowsRuntimeAdapter runtime, SqliteWikiStore store,
                                               CredentialManagerTokenSecretProvider tokenSecrets, OutboxIndexWorker outboxWorker,
                                               RuntimeException failure) {
        if (outboxWorker != null) {
            try { outboxWorker.close(); } catch (RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
        }
        if (store != null) {
            try { store.close(); } catch (RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
        }
        if (tokenSecrets != null) {
            try { tokenSecrets.clear(); } catch (RuntimeException clearFailure) { failure.addSuppressed(clearFailure); }
        }
        try { runtime.clearDiscovery(); } catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
        try { runtime.close(); } catch (RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
    }

    /**
     * The administrator exists only as one fixed DB aggregate plus one SID/app/credential-scoped
     * Credential Manager value. A missing half is an integrity failure, never a reason to mint a
     * replacement administrator. The first creation compensates its freshly-written secret if the
     * atomic database aggregate cannot be committed.
     */
    private static boolean verifyAdministrator(SqliteWikiStore store, ObjectMapper mapper,
                                                  CredentialManagerSecretStore secrets) {
        Optional<byte[]> existing = secrets.read(ADMIN_APP_ID, ADMIN_CREDENTIAL_ID);
        if (existing.isPresent()) {
            byte[] value = existing.get();
            try {
                RegistrationRepository.FixedActiveCredential expected = fixedAdministrator(mapper, hash(value));
                RegistrationRepository.BootstrapInspection inspection = store.registrations().inspectBootstrapState(expected);
                if (inspection.state() != RegistrationRepository.BootstrapState.VERIFIED
                        || !expected.secretHash().equals(inspection.secretHash())) {
                    throw new IllegalStateException("fixed administrator bootstrap state is not verified");
                }
                return true;
            } finally {
                clear(value);
            }
        }
        return false;
    }

    private static void ensureFixedAdministrator(SqliteWikiStore store, ObjectMapper mapper,
                                                  CredentialManagerSecretStore secrets) {
        if (verifyAdministrator(store, mapper, secrets)) return;

        // A deliberately unrelated, valid hash can only produce ABSENT; any existing or partial
        // aggregate rejects before a new Credential Manager secret is written.
        RegistrationRepository.FixedActiveCredential absentProbe = fixedAdministrator(mapper,
            "sha256:" + "0".repeat(64));
        RegistrationRepository.BootstrapInspection inspection = store.registrations().inspectBootstrapState(absentProbe);
        if (inspection.state() != RegistrationRepository.BootstrapState.ABSENT) {
            throw new IllegalStateException("fixed administrator secret is missing");
        }

        byte[] random = new byte[48];
        new SecureRandom().nextBytes(random);
        byte[] generated = Base64.getUrlEncoder().withoutPadding().encodeToString(random)
                .getBytes(StandardCharsets.US_ASCII);
        clear(random);
        boolean secretWritten = false;
        try {
            RegistrationRepository.FixedActiveCredential expected = fixedAdministrator(mapper, hash(generated));
            secrets.write(ADMIN_APP_ID, ADMIN_CREDENTIAL_ID, generated);
            secretWritten = true;
            RegistrationRepository.BootstrapResult result = store.registrations().ensureFixedActiveCredential(expected);
            if (result.disposition() != RegistrationRepository.BootstrapDisposition.CREATED
                    || !expected.secretHash().equals(result.secretHash())) {
                throw new IllegalStateException("fixed administrator bootstrap creation did not verify");
            }
        } catch (RuntimeException failure) {
            if (secretWritten) {
                try { secrets.delete(ADMIN_APP_ID, ADMIN_CREDENTIAL_ID); }
                catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            throw failure;
        } finally {
            clear(generated);
        }
    }

    private static RegistrationRepository.FixedActiveCredential fixedAdministrator(ObjectMapper mapper, String secretHash) {
        try {
            return new RegistrationRepository.FixedActiveCredential(
                ADMIN_REQUEST_ID, ADMIN_POLICY_ID, ADMIN_APP_ID, ADMIN_CREDENTIAL_ID,
                "Shared Knowledge Wiki Local Administrator",
                mapper.writeValueAsString(new java.util.TreeMap<>(Map.of(
                    "role", "local-administrator", "service", "shared-knowledge-wiki"))),
                S2ServiceAdapter.DEFAULT_NAMESPACE, ADMIN_SCOPES, ADMIN_PURPOSES, "LOCAL_ONLY",
                mapper.writeValueAsString(new java.util.TreeMap<>(Map.of(
                    "bootstrap", "local-fixed-admin", "version", 1))), secretHash);
        } catch (Exception failure) {
            throw new IllegalStateException("fixed administrator metadata cannot be encoded", failure);
        }
    }

    private static String hash(byte[] secret) {
        try {
            return "sha256:" + java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret));
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static void clear(byte[] value) {
        if (value != null) {
            java.util.Arrays.fill(value, (byte) 0);
        }
    }

    /** Owns resources for the whole process and establishes the required shutdown order. */
    static final class ServiceResources implements AutoCloseable {
        private final WindowsRuntimeAdapter runtime;
        private final SqliteWikiStore store;
        private final CredentialManagerTokenSecretProvider tokenSecrets;
        private final S2ServiceAdapter adapter;
        private final OutboxIndexWorker outboxWorker;
        private OfficeSearch search;
        private boolean closed;

        ServiceResources(WindowsRuntimeAdapter runtime, SqliteWikiStore store,
                          CredentialManagerTokenSecretProvider tokenSecrets, S2ServiceAdapter adapter, OutboxIndexWorker outboxWorker) {
            this.runtime = Objects.requireNonNull(runtime, "runtime");
            this.store = Objects.requireNonNull(store, "store");
            this.tokenSecrets = Objects.requireNonNull(tokenSecrets, "tokenSecrets");
            this.adapter = Objects.requireNonNull(adapter, "adapter");
            this.outboxWorker = Objects.requireNonNull(outboxWorker, "outboxWorker");
        }

        ServiceResources(WindowsRuntimeAdapter runtime, SqliteWikiStore store,
                         CredentialManagerTokenSecretProvider tokenSecrets, S2ServiceAdapter adapter) {
            this(runtime, store, tokenSecrets, adapter, new OutboxIndexWorker(store));
        }

        S2ServiceAdapter adapter() { return adapter; }
        CredentialManagerTokenSecretProvider tokenSecrets() { return tokenSecrets; }

        synchronized void publishDiscovery(String baseUrl, ServiceIdentity identity) {
            if (closed) {
                throw new IllegalStateException("Shared Wiki resources are closed");
            }
            runtime.publishDiscovery(identity.instanceId(), baseUrl, 1, 1, identity.startedAt());
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            RuntimeException failure = null;
            try { runtime.clearDiscovery(); } catch (RuntimeException error) { failure = error; }
            try { search.close(); } catch (RuntimeException error) { failure = append(failure, error); }
            try { outboxWorker.close(); } catch (RuntimeException error) { failure = append(failure, error); }
            try { adapter.closeCredentialMutationsAndAwait(); } catch (RuntimeException error) { failure = append(failure, error); }
            try { store.close(); } catch (RuntimeException error) { failure = append(failure, error); }
            try { tokenSecrets.clear(); } catch (RuntimeException error) { failure = append(failure, error); }
            try { runtime.close(); } catch (RuntimeException error) { failure = append(failure, error); }
            if (failure != null) {
                throw failure;
            }
        }

        private static RuntimeException append(RuntimeException primary, RuntimeException next) {
            if (primary == null) {
                return next;
            }
            primary.addSuppressed(next);
            return primary;
        }
    }
}
