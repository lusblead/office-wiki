package wiki.windows;

import com.sun.jna.Native;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinError;
import com.sun.jna.platform.win32.WinNT;

import java.util.Objects;
import java.util.Optional;

/** Owns the current user's local Shared Wiki mutex until closed. */
public final class WindowsUserMutex implements AutoCloseable {
    private static final String PREFIX = "Local\\SharedKnowledgeWiki-Office-";

    private final WinNT.HANDLE handle;
    private final String name;
    private boolean closed;

    private WindowsUserMutex(WinNT.HANDLE handle, String name) {
        this.handle = handle;
        this.name = name;
    }

    public static Optional<WindowsUserMutex> tryAcquireForCurrentUser() {
        return tryAcquire(currentUserMutexName());
    }

    public static String currentUserMutexName() {
        return PREFIX + CurrentWindowsUser.currentSidHash();
    }

    static Optional<WindowsUserMutex> tryAcquire(String name) {
        WindowsPlatform.requireWindows();
        Objects.requireNonNull(name, "name");
        if (!name.startsWith("Local\\") || name.length() > 240) {
            throw new IllegalArgumentException("Mutex name must be a bounded Local namespace name");
        }
        WinNT.HANDLE handle = Kernel32.INSTANCE.CreateMutex(null, false, name);
        if (handle == null || WinBase.INVALID_HANDLE_VALUE.equals(handle)) {
            throw new IllegalStateException("Unable to create Shared Wiki mutex: " + Native.getLastError());
        }
        if (Native.getLastError() == WinError.ERROR_ALREADY_EXISTS) {
            Kernel32.INSTANCE.CloseHandle(handle);
            return Optional.empty();
        }
        return Optional.of(new WindowsUserMutex(handle, name));
    }

    public String name() {
        return name;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        Kernel32.INSTANCE.CloseHandle(handle);
    }
}
