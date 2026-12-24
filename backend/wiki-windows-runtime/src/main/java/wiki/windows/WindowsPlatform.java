package wiki.windows;

final class WindowsPlatform {
    private WindowsPlatform() {
    }

    static void requireWindows() {
        String osName = System.getProperty("os.name", "");
        if (!osName.toLowerCase(java.util.Locale.ROOT).contains("windows")) {
            throw new UnsupportedOperationException("Shared Wiki Windows runtime requires Windows");
        }
    }
}
