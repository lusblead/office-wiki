package wiki.windows;

import com.sun.jna.Native;
import com.sun.jna.platform.win32.Advapi32;
import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.Win32Exception;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Resolves stable, non-secret identifiers from the current process token. */
public final class CurrentWindowsUser {
    private CurrentWindowsUser() {
    }

    public static String currentSid() {
        WindowsPlatform.requireWindows();
        WinNT.HANDLEByReference token = new WinNT.HANDLEByReference();
        if (!Advapi32.INSTANCE.OpenProcessToken(
            Kernel32.INSTANCE.GetCurrentProcess(), WinNT.TOKEN_QUERY, token)) {
            throw new Win32Exception(Native.getLastError());
        }
        try {
            IntByReference required = new IntByReference();
            Advapi32.INSTANCE.GetTokenInformation(
                token.getValue(), WinNT.TOKEN_INFORMATION_CLASS.TokenUser, null, 0, required);
            if (required.getValue() <= 0) {
                throw new Win32Exception(Native.getLastError());
            }
            WinNT.TOKEN_USER tokenUser = new WinNT.TOKEN_USER(required.getValue());
            if (!Advapi32.INSTANCE.GetTokenInformation(token.getValue(),
                WinNT.TOKEN_INFORMATION_CLASS.TokenUser, tokenUser, required.getValue(), required)) {
                throw new Win32Exception(Native.getLastError());
            }
            tokenUser.read();
            String sid = Advapi32Util.convertSidToStringSid(tokenUser.User.Sid);
            if (sid == null || sid.isBlank()) {
                throw new IllegalStateException("Current Windows token SID is unavailable");
            }
            return sid;
        } finally {
            Kernel32.INSTANCE.CloseHandle(token.getValue());
        }
    }

    public static String currentSidHash() {
        return sha256Hex(currentSid());
    }

    static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte valueByte : digest) {
                result.append(String.format("%02x", valueByte));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
