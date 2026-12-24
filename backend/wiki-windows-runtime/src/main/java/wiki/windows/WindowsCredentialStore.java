package wiki.windows;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;
import com.sun.jna.platform.win32.Win32Exception;
import com.sun.jna.platform.win32.WinError;
import com.sun.jna.ptr.PointerByReference;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/** Stores one Generic Credential Manager credential. Values never enter logs. */
public final class WindowsCredentialStore {
    private static final String PRODUCTION_PREFIX = "SharedKnowledgeWiki/";
    private static final String TEST_PREFIX = "SharedKnowledgeWiki.Tests/";
    private static final java.util.regex.Pattern COMPONENT = java.util.regex.Pattern.compile("[A-Za-z0-9._-]{1,80}");
    private static final int CRED_TYPE_GENERIC = 1;
    private static final int CRED_PERSIST_LOCAL_MACHINE = 2;
    private static final CredentialApi API = com.sun.jna.Native.load(
        "Advapi32", CredentialApi.class, W32APIOptions.DEFAULT_OPTIONS);

    private final String targetName;

    private WindowsCredentialStore(String targetName) {
        WindowsPlatform.requireWindows();
        this.targetName = targetName;
    }

    public static WindowsCredentialStore forAgentCredential(String agentAppId, String credentialId) {
        return forAgentCredential(PRODUCTION_PREFIX, agentAppId, credentialId);
    }

    /**
     * Builds a SID/app/credential isolated target below either the production
     * namespace or an explicitly namespaced test namespace. Arbitrary caller
     * prefixes are rejected so configuration cannot escape this product's
     * Credential Manager boundary.
     */
    public static WindowsCredentialStore forAgentCredential(String targetPrefix, String agentAppId, String credentialId) {
        return new WindowsCredentialStore(requireTargetPrefix(targetPrefix) + CurrentWindowsUser.currentSidHash()
            + "/" + requireComponent(agentAppId) + "/" + requireComponent(credentialId));
    }

    public static WindowsCredentialStore isolatedTestTarget(String randomSuffix) {
        return new WindowsCredentialStore(TEST_PREFIX + requireComponent(randomSuffix));
    }

    private static String requireComponent(String value) {
        if (value == null || !COMPONENT.matcher(value).matches()) {
            throw new IllegalArgumentException("Credential target component is invalid");
        }
        return value;
    }

    public static boolean isProductionTargetPrefix(String targetPrefix) {
        return PRODUCTION_PREFIX.equals(targetPrefix);
    }

    private static String requireTargetPrefix(String value) {
        if (PRODUCTION_PREFIX.equals(value)) {
            return value;
        }
        if (value != null && value.matches("^SharedKnowledgeWiki\\.Tests/[A-Za-z0-9._-]{1,80}/$")) {
            return value;
        }
        if (value != null && value.matches("^SharedKnowledgeWiki\\.Personal/[a-z][a-z0-9-]{2,59}/$")) {
            return value;
        }
        throw new IllegalArgumentException("Credential target prefix is not an approved Shared Wiki namespace");
    }

    public void write(byte[] secret) {
        Objects.requireNonNull(secret, "secret");
        if (secret.length == 0) {
            throw new IllegalArgumentException("Credential secret must not be empty");
        }
        Credential credential = new Credential();
        credential.Type = CRED_TYPE_GENERIC;
        credential.TargetName = new WString(targetName);
        credential.Persist = CRED_PERSIST_LOCAL_MACHINE;
        credential.CredentialBlobSize = secret.length;
        Memory blob = new Memory(secret.length);
        credential.CredentialBlob = blob;
        try {
            blob.write(0, secret, 0, secret.length);
            credential.write();
            if (!API.CredWrite(credential, 0)) {
                throw new Win32Exception(com.sun.jna.Native.getLastError());
            }
        } finally {
            blob.clear();
            credential.CredentialBlob = null;
        }
    }

    public Optional<byte[]> read() {
        PointerByReference reference = new PointerByReference();
        if (!API.CredRead(new WString(targetName), CRED_TYPE_GENERIC, 0, reference)) {
            int error = com.sun.jna.Native.getLastError();
            if (error == WinError.ERROR_NOT_FOUND) {
                return Optional.empty();
            }
            throw new Win32Exception(error);
        }
        Pointer pointer = reference.getValue();
        try {
            Credential credential = new Credential(pointer);
            credential.read();
            if (credential.CredentialBlob == null || credential.CredentialBlobSize == 0) {
                return Optional.of(new byte[0]);
            }
            return Optional.of(credential.CredentialBlob.getByteArray(0, credential.CredentialBlobSize));
        } finally {
            API.CredFree(pointer);
        }
    }

    public boolean delete() {
        if (API.CredDelete(new WString(targetName), CRED_TYPE_GENERIC, 0)) {
            return true;
        }
        int error = com.sun.jna.Native.getLastError();
        if (error == WinError.ERROR_NOT_FOUND) {
            return false;
        }
        throw new Win32Exception(error);
    }

    public String targetName() {
        return targetName;
    }

    public static void clear(byte[] secret) {
        if (secret != null) {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private interface CredentialApi extends StdCallLibrary {
        boolean CredWrite(Credential credential, int flags);

        boolean CredRead(WString targetName, int type, int reservedFlag, PointerByReference credential);

        boolean CredDelete(WString targetName, int type, int flags);

        void CredFree(Pointer credential);
    }

    @Structure.FieldOrder({
        "Flags", "Type", "TargetName", "Comment", "LastWritten", "CredentialBlobSize",
        "CredentialBlob", "Persist", "AttributeCount", "Attributes", "TargetAlias", "UserName"
    })
    public static final class Credential extends Structure {
        public int Flags;
        public int Type;
        public WString TargetName;
        public WString Comment;
        public FileTime LastWritten;
        public int CredentialBlobSize;
        public Pointer CredentialBlob;
        public int Persist;
        public int AttributeCount;
        public Pointer Attributes;
        public WString TargetAlias;
        public WString UserName;

        public Credential() {
        }

        public Credential(Pointer pointer) {
            super(pointer);
            read();
        }
    }

    @Structure.FieldOrder({"lowDateTime", "highDateTime"})
    public static final class FileTime extends Structure {
        public int lowDateTime;
        public int highDateTime;
    }
}
