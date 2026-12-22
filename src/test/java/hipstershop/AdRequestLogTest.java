package hipstershop;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.opentelemetry.api.OpenTelemetry;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** P1-08 F2: what the visitor typed into the search box (the context keys) never reaches the logs. */
class AdRequestLogTest {

    private static final String TYPED_EMAIL = "jane.doe@example.com";
    private static final String TYPED_WORDS = "zz-private-search-words";

    @Test
    void contextKeys_areNeverLogged_onlyTheirNumber() throws Exception {
        try (LogCapture logs = new LogCapture()) {
            call(stub -> {
                stub.getAds(AdRequest.newBuilder().addContextKeys(TYPED_EMAIL).addContextKeys(TYPED_WORDS).addContextKeys("kitchen").build());
                stub.getAds(AdRequest.getDefaultInstance());
            });
            assertFalse(logs.text().contains("jane.doe"), logs.text());
            assertFalse(logs.text().contains(TYPED_WORDS), logs.text());
            assertFalse(logs.text().contains("context_keys="), logs.text());
            List<JsonNode> lines = logs.lines();
            assertEquals(4, lines.size(), logs.text());
            assertEquals("Received ad request (3 context keys)", lines.get(0).get("message").asText());
            assertTrue(lines.get(1).get("message").asText().matches("Served 2 ads \\(\\[kitchen-\\d+, kitchen-\\d+\\]\\) for 3 context keys"),
                lines.get(1).get("message").asText());
            assertEquals("Received ad request (0 context keys)", lines.get(2).get("message").asText());
        }
    }

    @Test
    void unknownAdId_isNotLogged() throws Exception {
        try (LogCapture logs = new LogCapture()) {
            call(stub -> {
                try {
                    stub.recordClick(RecordClickRequest.newBuilder().setAdId(TYPED_EMAIL).build());
                    fail("an unknown ad id must be refused");
                } catch (StatusRuntimeException expected) {
                    assertEquals(io.grpc.Status.Code.NOT_FOUND, expected.getStatus().getCode());
                }
            });
            assertFalse(logs.text().contains("jane.doe"), logs.text());
        }
    }

    private interface Calls {
        void run(AdServiceGrpc.AdServiceBlockingStub stub) throws Exception;
    }

    private static void call(Calls calls) throws Exception {
        String name = InProcessServerBuilder.generateName();
        Server server = InProcessServerBuilder.forName(name)
            .addService(new AdServiceImpl(new Metrics(OpenTelemetry.noop()))).directExecutor().build().start();
        ManagedChannel channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        try {
            calls.run(AdServiceGrpc.newBlockingStub(channel));
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
