package hipstershop;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.pyroscope.javaagent.api.Logger.Level;
import java.util.List;
import org.junit.jupiter.api.Test;

/** P1-08 F6: the Pyroscope agent's own messages come out as the service's JSON lines. */
class PyroscopeLogTest {

    @Test
    void agentMessages_areJsonLines_withTheMatchingSeverity() throws Exception {
        PyroscopeLog agentLogger = new PyroscopeLog();
        try (LogCapture logs = new LogCapture()) {
            agentLogger.log(Level.INFO, "Profiling started");
            agentLogger.log(Level.WARN, "slow upload (%d ms)", 1500);
            agentLogger.log(Level.ERROR, "Error uploading snapshot: %s", "422 {\"code\":422}\n");   // the agent ends this one with a line break
            agentLogger.log(Level.DEBUG, "below the default level");
            List<JsonNode> lines = logs.lines();
            assertEquals(3, lines.size(), logs.text());
            assertEquals("info", lines.get(0).get("severity").asText());
            assertEquals("Profiling started", lines.get(0).get("message").asText());
            assertEquals("warning", lines.get(1).get("severity").asText());
            assertEquals("slow upload (1500 ms)", lines.get(1).get("message").asText());
            assertEquals("error", lines.get(2).get("severity").asText());
            assertEquals("Error uploading snapshot: 422 {\"code\":422}", lines.get(2).get("message").asText());
            assertEquals("ad-service", lines.get(2).get("service").asText());
        }
    }

    @Test
    void emptyMessages_andTheConfigDump_areDropped() throws Exception {
        PyroscopeLog agentLogger = new PyroscopeLog();
        try (LogCapture logs = new LogCapture()) {
            agentLogger.log(Level.ERROR, "\n");
            agentLogger.log(Level.ERROR, "%s", "  ");
            agentLogger.log(Level.INFO, "Config: %s", "Config{applicationName=x}");
            assertEquals("", logs.text());
        }
    }

    @Test
    void aFormatThatDoesNotFitItsArguments_isStillOneMessage() {
        assertEquals("value %d", PyroscopeLog.render("value %d", "not a number"));
        assertEquals("plain 100%", PyroscopeLog.render("plain 100%"));
    }
}
