package wiki.windows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.EnumSet;
import java.util.List;

import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinNT;

/** Applies an explicit ACL containing only the process-token user and LOCAL SYSTEM. */
public final class WindowsAcl {
    private static final String LOCAL_SYSTEM_SID = "S-1-5-18";

    private WindowsAcl() {
    }

    public static void restrictToCurrentUserAndSystem(Path path) throws IOException {
        WindowsPlatform.requireWindows();
        Path absolute = path.toAbsolutePath().normalize();
        rejectReparsePoint(absolute);
        AclFileAttributeView view = Files.getFileAttributeView(
            absolute, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            throw new IOException("Windows ACL view is unavailable for runtime path");
        }
        String currentSid = CurrentWindowsUser.currentSid();
        UserPrincipalLookupService lookup = absolute.getFileSystem().getUserPrincipalLookupService();
        UserPrincipal currentUser = lookupVerifiedPrincipal(lookup, currentSid);
        UserPrincipal existingOwner = Files.getOwner(absolute, LinkOption.NOFOLLOW_LINKS);
        if (!principalHasSid(existingOwner, currentSid)) {
            throw new IOException("Runtime path is not owned by the current process-token user");
        }
        UserPrincipal system = lookupVerifiedPrincipal(lookup, LOCAL_SYSTEM_SID);
        EnumSet<AclEntryPermission> permissions = EnumSet.allOf(AclEntryPermission.class);
        List<AclEntry> acl = List.of(
            entry(currentUser, permissions, Files.isDirectory(absolute)),
            entry(system, permissions, Files.isDirectory(absolute))
        );
        view.setAcl(acl);
        List<AclEntry> actual = view.getAcl();
        if (actual.size() != 2 || actual.stream().anyMatch(entry -> entry.type() != AclEntryType.ALLOW)
            || countPrincipal(actual, currentSid) != 1 || countPrincipal(actual, LOCAL_SYSTEM_SID) != 1) {
            throw new IOException("Runtime path ACL is not restricted to current user and SYSTEM");
        }
    }

    private static AclEntry entry(UserPrincipal principal, EnumSet<AclEntryPermission> permissions, boolean directory) {
        var builder = AclEntry.newBuilder();
        if (directory) builder.setFlags(java.nio.file.attribute.AclEntryFlag.DIRECTORY_INHERIT,
                java.nio.file.attribute.AclEntryFlag.FILE_INHERIT);
        return builder
            .setType(AclEntryType.ALLOW)
            .setPrincipal(principal)
            .setPermissions(permissions)
            .build();
    }

    private static UserPrincipal lookupVerifiedPrincipal(UserPrincipalLookupService lookup, String sid)
        throws IOException {
        Advapi32Util.Account account;
        try {
            account = Advapi32Util.getAccountBySid(sid);
        } catch (RuntimeException exception) {
            throw new IOException("Unable to resolve Windows SID to an account", exception);
        }
        UserPrincipal principal = lookup.lookupPrincipalByName(account.fqn);
        if (!principalHasSid(principal, sid)) {
            throw new IOException("Resolved Windows account does not match the expected SID");
        }
        return principal;
    }

    private static long countPrincipal(List<AclEntry> entries, String sid) throws IOException {
        long count = 0;
        for (AclEntry entry : entries) {
            if (entry.type() == AclEntryType.ALLOW && principalHasSid(entry.principal(), sid)) {
                count++;
            }
        }
        return count;
    }

    public static void rejectReparsePoint(Path path) throws IOException {
        int attributes = Kernel32.INSTANCE.GetFileAttributes(path.toString());
        if (attributes == WinBase.INVALID_FILE_ATTRIBUTES) {
            throw new IOException("Unable to inspect runtime path attributes");
        }
        if ((attributes & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
            throw new IOException("Runtime path must not be a reparse point");
        }
    }

    static boolean principalHasSid(UserPrincipal principal, String expectedSid) throws IOException {
        try {
            return expectedSid.equalsIgnoreCase(Advapi32Util.getAccountByName(principal.getName()).sidString);
        } catch (RuntimeException exception) {
            throw new IOException("Unable to resolve Windows principal SID", exception);
        }
    }
}
