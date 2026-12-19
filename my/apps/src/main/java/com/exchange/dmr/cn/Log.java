package com.exchange.dmr.cn;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Global application logger. Never pass secrets, request bodies or tokens.
 */
public final class Log {
    private static final Logger LOGGER = Logger.getLogger("com.exchange.dmr.cn");
    private static volatile boolean enabled = Boolean.parseBoolean(System.getenv().getOrDefault("APP_LOG_ENABLED", "true"));

    static {
        String dir = System.getenv("APP_LOG_DIR");
        if (dir != null && !dir.isBlank()) try {
            var path = java.nio.file.Files.createDirectories(java.nio.file.Path.of(dir));
            var handler = new java.util.logging.FileHandler(path.resolve("personal-%g.log").toString(), 8 * 1024 * 1024, 7, true);
            handler.setFormatter(new java.util.logging.SimpleFormatter());
            LOGGER.addHandler(handler);
        } catch (Exception ignored) {
            LOGGER.warning("File log unavailable");
        }
    }

    private Log() {
    }

    public static void setEnabled(boolean value) {
        enabled = value;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    private static void write(Level level, String message) {
        if (enabled)
            LOGGER.log(level, message.replaceAll("(?i)(bearer |(?:token|password|secret|api[_-]?key)[=:] *)[^ ,;]+", "$1***").replace('\r', ' ').replace('\n', ' '));
    }

    public static void info(String message) {
        write(Level.INFO, message);
    }

    public static void warn(String message) {
        write(Level.WARNING, message);
    }

    public static void error(String message) {
        write(Level.SEVERE, message);
    }

    public static void error(String message, Throwable e) {
        write(Level.SEVERE, message + " [" + e.getClass().getSimpleName() + "]");
    }

    public static void debug(String message) {
        write(Level.FINE, message);
    }
}
