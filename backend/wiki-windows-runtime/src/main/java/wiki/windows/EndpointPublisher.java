package wiki.windows;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.sun.jna.Native;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.Win32Exception;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;

/** Publishes the frozen, secret-free loopback discovery record for one instance. */
public final class EndpointPublisher {
    private static final String ENDPOINT_NAME = "endpoint.json";
    private static final Pattern INSTANCE_ID = Pattern.compile(
        "^[a-z][a-z0-9_]{2,127}$");
    private static final Pattern PUBLISHED_ENDPOINT = Pattern.compile(
        "^\\{\\\"pid\\\":([1-9][0-9]*),\\\"instanceId\\\":\\\"([a-z][a-z0-9_]{2,127})\\\","
            + "\\\"baseUrl\\\":\\\"http://127\\.0\\.0\\.1:([1-9][0-9]{0,4})\\\","
            + "\\\"protocolMin\\\":([1-9][0-9]*),\\\"protocolMax\\\":([1-9][0-9]*),"
            + "\\\"startedAt\\\":\\\"([^\\\"\\\\]+)\\\"\\}$");
    private static final int MAX_ENDPOINT_BYTES = 8192;

    private final Path runtimeDirectory;

    public EndpointPublisher(Path runtimeDirectory) {
        this.runtimeDirectory = Objects.requireNonNull(runtimeDirectory, "runtimeDirectory")
            .toAbsolutePath().normalize();
    }

    public static EndpointPublisher forCurrentUserLocalAppData() {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null || localAppData.isBlank()) {
            throw new IllegalStateException("LOCALAPPDATA is unavailable");
        }
        Path base = Path.of(localAppData).toAbsolutePath().normalize();
        return new EndpointPublisher(base.resolve("SharedKnowledgeWiki").resolve("runtime"));
    }

    public Path publish(String instanceId, String baseUrl, int protocolMin, int protocolMax,
        Instant startedAt) throws IOException {
        DiscoveryEndpoint discovery = new DiscoveryEndpoint(
            ProcessHandle.current().pid(), instanceId, baseUrl, protocolMin, protocolMax, startedAt);
        WindowsPlatform.requireWindows();
        discovery.validate();
        prepareRuntimeDirectory();

        Path endpoint = endpointPath();
        if (Files.exists(endpoint, LinkOption.NOFOLLOW_LINKS)) {
            validateExistingEndpoint(endpoint);
        }
        Path temporary = Files.createTempFile(runtimeDirectory, ENDPOINT_NAME + ".", ".tmp");
        try {
            WindowsAcl.restrictToCurrentUserAndSystem(temporary);
            byte[] content = discovery.toJson().getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
                writeFully(channel, ByteBuffer.wrap(content));
                channel.force(true);
            }
            moveAtomically(temporary, endpoint);
            WindowsAcl.restrictToCurrentUserAndSystem(endpoint);
            return endpoint;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public boolean cleanupOwnedEndpoint(String instanceId) throws IOException {
        WindowsPlatform.requireWindows();
        validateInstanceId(instanceId);
        prepareRuntimeDirectory();
        Path endpoint = endpointPath();
        if (!Files.exists(endpoint, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        validateExistingEndpoint(endpoint);
        WinNT.HANDLE handle = Kernel32.INSTANCE.CreateFile(endpoint.toString(),
            WinNT.GENERIC_READ | WinNT.DELETE,
            WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE | WinNT.FILE_SHARE_DELETE,
            null, WinNT.OPEN_EXISTING, WinNT.FILE_FLAG_OPEN_REPARSE_POINT, null);
        if (handle == null || WinBase.INVALID_HANDLE_VALUE.equals(handle)) {
            throw new Win32Exception(Native.getLastError());
        }
        try {
            rejectReparsePoint(handle);
            String content = readEndpoint(handle);
            if (!isOwnedDiscovery(content, instanceId)) {
                return false;
            }
            markForDeletion(handle);
        } finally {
            Kernel32.INSTANCE.CloseHandle(handle);
        }
        return !Files.exists(endpoint, LinkOption.NOFOLLOW_LINKS);
    }

    /** Removes discovery left by a crashed instance. The caller must already own the per-user mutex. */
    public boolean clearStaleEndpoint() throws IOException {
        WindowsPlatform.requireWindows();
        prepareRuntimeDirectory();
        Path endpoint = endpointPath();
        if (!Files.exists(endpoint, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        validateExistingEndpoint(endpoint);
        WinNT.HANDLE handle = Kernel32.INSTANCE.CreateFile(endpoint.toString(),
            WinNT.DELETE,
            WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE | WinNT.FILE_SHARE_DELETE,
            null, WinNT.OPEN_EXISTING, WinNT.FILE_FLAG_OPEN_REPARSE_POINT, null);
        if (handle == null || WinBase.INVALID_HANDLE_VALUE.equals(handle)) {
            throw new Win32Exception(Native.getLastError());
        }
        try {
            rejectReparsePoint(handle);
            markForDeletion(handle);
        } finally {
            Kernel32.INSTANCE.CloseHandle(handle);
        }
        return !Files.exists(endpoint, LinkOption.NOFOLLOW_LINKS);
    }

    public Path runtimeDirectory() {
        return runtimeDirectory;
    }

    Path endpointPath() {
        return runtimeDirectory.resolve(ENDPOINT_NAME).normalize();
    }

    private void prepareRuntimeDirectory() throws IOException {
        if (Files.exists(runtimeDirectory, LinkOption.NOFOLLOW_LINKS)) {
            WindowsAcl.rejectReparsePoint(runtimeDirectory);
            if (!Files.isDirectory(runtimeDirectory, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Runtime path is not a directory");
            }
        } else {
            Files.createDirectories(runtimeDirectory);
        }
        WindowsAcl.restrictToCurrentUserAndSystem(runtimeDirectory);
    }

    private static void validateExistingEndpoint(Path endpoint) throws IOException {
        WindowsAcl.rejectReparsePoint(endpoint);
        if (!Files.isRegularFile(endpoint, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Endpoint path is not a regular file");
        }
        WindowsAcl.restrictToCurrentUserAndSystem(endpoint);
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            throw new IOException("Endpoint publication requires an atomic replacement", exception);
        }
    }

    private static void writeFully(FileChannel channel, ByteBuffer content) throws IOException {
        while (content.hasRemaining()) {
            channel.write(content);
        }
    }

    private static void validateInstanceId(String instanceId) {
        if (instanceId == null || !INSTANCE_ID.matcher(instanceId).matches()) {
            throw new IllegalArgumentException("Endpoint instance id must be an OpaqueId");
        }
    }

    private static boolean isOwnedDiscovery(String content, String instanceId) {
        Matcher matcher = PUBLISHED_ENDPOINT.matcher(content);
        if (!matcher.matches() || !instanceId.equals(matcher.group(2))) {
            return false;
        }
        try {
            Long.parseLong(matcher.group(1));
            int port = Integer.parseInt(matcher.group(3));
            int protocolMin = Integer.parseInt(matcher.group(4));
            int protocolMax = Integer.parseInt(matcher.group(5));
            Instant.parse(matcher.group(6));
            return port <= 65535 && protocolMin <= protocolMax;
        } catch (NumberFormatException | DateTimeParseException exception) {
            return false;
        }
    }

    private static void rejectReparsePoint(WinNT.HANDLE handle) throws IOException {
        WinBase.FILE_ATTRIBUTE_TAG_INFO attributes = new WinBase.FILE_ATTRIBUTE_TAG_INFO();
        if (!Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, WinBase.FileAttributeTagInfo,
            attributes.getPointer(), new WinDef.DWORD(attributes.size()))) {
            throw new Win32Exception(Native.getLastError());
        }
        attributes.read();
        if ((attributes.FileAttributes & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
            throw new IOException("Endpoint must not be a reparse point");
        }
    }

    private static String readEndpoint(WinNT.HANDLE handle) throws IOException {
        WinBase.FILE_STANDARD_INFO information = new WinBase.FILE_STANDARD_INFO();
        if (!Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, WinBase.FileStandardInfo,
            information.getPointer(), new WinDef.DWORD(information.size()))) {
            throw new Win32Exception(Native.getLastError());
        }
        information.read();
        long size = information.EndOfFile.getValue();
        if (size <= 0 || size > MAX_ENDPOINT_BYTES) {
            throw new IOException("Endpoint discovery size is invalid");
        }
        byte[] bytes = new byte[(int) size];
        int offset = 0;
        while (offset < bytes.length) {
            byte[] chunk = new byte[bytes.length - offset];
            IntByReference read = new IntByReference();
            if (!Kernel32.INSTANCE.ReadFile(handle, chunk, chunk.length, read, null)) {
                throw new Win32Exception(Native.getLastError());
            }
            if (read.getValue() <= 0) {
                throw new IOException("Endpoint discovery was truncated while reading");
            }
            System.arraycopy(chunk, 0, bytes, offset, read.getValue());
            offset += read.getValue();
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void markForDeletion(WinNT.HANDLE handle) {
        WinBase.FILE_DISPOSITION_INFO disposition = new WinBase.FILE_DISPOSITION_INFO(true);
        disposition.write();
        if (!Kernel32.INSTANCE.SetFileInformationByHandle(handle, WinBase.FileDispositionInfo,
            disposition.getPointer(), new WinDef.DWORD(disposition.size()))) {
            throw new Win32Exception(Native.getLastError());
        }
    }

    private record DiscoveryEndpoint(
        long pid,
        String instanceId,
        String baseUrl,
        int protocolMin,
        int protocolMax,
        Instant startedAt
    ) {
        public DiscoveryEndpoint {
            Objects.requireNonNull(instanceId, "instanceId");
            Objects.requireNonNull(baseUrl, "baseUrl");
            Objects.requireNonNull(startedAt, "startedAt");
        }

        private void validate() {
            if (pid <= 0) {
                throw new IllegalArgumentException("Endpoint pid must be positive");
            }
            validateInstanceId(instanceId);
            if (!baseUrl.matches("http://127\\.0\\.0\\.1:[1-9][0-9]{0,4}")) {
                throw new IllegalArgumentException("Endpoint baseUrl must be an IPv4 loopback HTTP URL");
            }
            int port = Integer.parseInt(baseUrl.substring(baseUrl.lastIndexOf(':') + 1));
            if (port > 65535) {
                throw new IllegalArgumentException("Endpoint loopback port is out of range");
            }
            if (protocolMin <= 0 || protocolMax < protocolMin) {
                throw new IllegalArgumentException("Endpoint protocol range is invalid");
            }
        }

        private String toJson() {
            return "{\"pid\":" + pid + ",\"instanceId\":\"" + instanceId
                + "\",\"baseUrl\":\"" + baseUrl + "\",\"protocolMin\":" + protocolMin
                + ",\"protocolMax\":" + protocolMax + ",\"startedAt\":\"" + startedAt + "\"}";
        }
    }
}
