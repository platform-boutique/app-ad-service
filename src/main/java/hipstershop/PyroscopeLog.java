package hipstershop;

import io.pyroscope.javaagent.api.Logger.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Hands the Pyroscope Java agent's own messages to Log4j2 (agent 0.14.0, {@code PyroscopeAgent.Options.Builder.setLogger}).
 * The agent's default logger prints {@code 2026-12-04 18:14:04.363 [INFO] Profiling started} to stderr, which is not
 * the JSON shape of every other line. Formatting is the agent's own ({@code String.format}); trailing line breaks are cut,
 * a message that is empty after that is dropped.
 */
final class PyroscopeLog implements io.pyroscope.javaagent.api.Logger {

    private static final Logger logger = LogManager.getLogger("io.pyroscope.javaagent");

    @Override
    public void log(Level level, String format, Object... args) {
        String message = render(format, args);
        if (message.isEmpty() || message.startsWith("Config: ")) {   // the config dump is a debug aid and lists every setting
            return;
        }
        logger.log(log4jLevel(level), message);
    }

    static String render(String format, Object... args) {
        String text;
        try {
            text = args == null || args.length == 0 ? String.valueOf(format) : String.format(format, args);
        } catch (RuntimeException e) {   // an argument list that does not fit the format: still one message
            text = String.valueOf(format);
        }
        return text.strip();
    }

    static org.apache.logging.log4j.Level log4jLevel(Level level) {
        switch (level) {
            case DEBUG: return org.apache.logging.log4j.Level.DEBUG;
            case WARN: return org.apache.logging.log4j.Level.WARN;
            case ERROR: return org.apache.logging.log4j.Level.ERROR;
            default: return org.apache.logging.log4j.Level.INFO;
        }
    }
}
