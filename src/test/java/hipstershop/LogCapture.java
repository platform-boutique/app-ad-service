package hipstershop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.appender.OutputStreamAppender;
import org.apache.logging.log4j.core.config.Configuration;

/** Writes what the real STDOUT appender of log4j2.xml would write into a buffer, for the length of a try block. */
final class LogCapture implements AutoCloseable {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final Configuration config;
    private final Appender appender;

    LogCapture() {
        LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
        config = ctx.getConfiguration();
        AbstractAppender stdout = (AbstractAppender) config.getAppender("STDOUT");
        appender = OutputStreamAppender.newBuilder().setName("capture-" + System.nanoTime()).setTarget(out)
            .setLayout(stdout.getLayout()).setImmediateFlush(true).build();
        appender.start();
        config.getRootLogger().addAppender(appender, Level.ALL, null);
        ctx.updateLoggers();
    }

    /** Everything written so far, as the console would show it. */
    String text() {
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Every line parsed as one JSON object: a line that is not one fails the test. */
    List<JsonNode> lines() throws Exception {
        List<JsonNode> nodes = new ArrayList<>();
        ObjectMapper json = new ObjectMapper();
        for (String line : text().split("\n")) {
            if (!line.isEmpty()) {
                nodes.add(json.readTree(line));
            }
        }
        return nodes;
    }

    @Override
    public void close() {
        config.getRootLogger().removeAppender(appender.getName());
        appender.stop();
    }
}
