package hipstershop;

import static org.junit.jupiter.api.Assertions.*;

import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;

/**
 * OB-7 / I-23: with {@code OTEL_LOGS_EXPORTER=none} no log record leaves the process, while traces and metrics still do.
 * A fake collector (a plain gRPC server for the three OTLP Export calls) counts what the real exporters built by
 * {@link Telemetry#create} send; the stdout line is not touched by the switch (see {@link LogShapeTest}).
 */
class LogPushSwitchTest {

    private static final MethodDescriptor.Marshaller<byte[]> BYTES = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(byte[] value) {
            return new ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }
    };

    /** Counts the Export requests per OTLP signal; every one is answered with an empty (successful) response. */
    private static final class FakeCollector implements AutoCloseable {
        final AtomicInteger traces = new AtomicInteger();
        final AtomicInteger metrics = new AtomicInteger();
        final AtomicInteger logs = new AtomicInteger();
        final AtomicInteger logBytes = new AtomicInteger();
        final Server server;

        FakeCollector() throws Exception {
            server = ServerBuilder.forPort(0)
                .addService(service("trace", traces, null))
                .addService(service("metrics", metrics, null))
                .addService(service("logs", logs, logBytes))
                .build().start();
        }

        private static ServerServiceDefinition service(String signal, AtomicInteger count, AtomicInteger bytes) {
            String name = "opentelemetry.proto.collector." + signal + ".v1." + Character.toUpperCase(signal.charAt(0))
                + signal.substring(1) + "Service";
            MethodDescriptor<byte[], byte[]> export = MethodDescriptor.<byte[], byte[]>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY).setFullMethodName(name + "/Export")
                .setRequestMarshaller(BYTES).setResponseMarshaller(BYTES).build();
            return ServerServiceDefinition.builder(name)
                .addMethod(export, ServerCalls.<byte[], byte[]>asyncUnaryCall((request, observer) -> {
                    count.incrementAndGet();
                    if (bytes != null) {
                        bytes.addAndGet(request.length);
                    }
                    observer.onNext(new byte[0]);
                    observer.onCompleted();
                })).build();
        }

        String endpoint() {
            return "http://127.0.0.1:" + server.getPort();
        }

        @Override
        public void close() {
            server.shutdownNow();
        }
    }

    /** Starts the SDK as the service does, makes one span, one log line and one metric collection, flushes, stops. */
    private static void runService(Map<String, String> env) {
        OpenTelemetrySdk sdk = Telemetry.create(env, false);
        try {
            sdk.getTracer("t").spanBuilder("GetAds").startSpan().end();
            sdk.getMeter("t").counterBuilder("test.calls").build().add(1);   // a reader with nothing collected exports nothing
            LogManager.getLogger("hipstershop.LogPushSwitchTest").info("a line that the push switch decides about");
            sdk.getSdkTracerProvider().forceFlush().join(10, TimeUnit.SECONDS);
            sdk.getSdkMeterProvider().forceFlush().join(10, TimeUnit.SECONDS);
            sdk.getSdkLoggerProvider().forceFlush().join(10, TimeUnit.SECONDS);
        } finally {
            Telemetry.shutdown(sdk, Duration.ofSeconds(10));
        }
    }

    private static Map<String, String> env(String endpoint, String logsExporter) {
        Map<String, String> env = new HashMap<>();
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", endpoint);
        if (logsExporter != null) {
            env.put("OTEL_LOGS_EXPORTER", logsExporter);
        }
        return env;
    }

    @Test
    void none_pushesNoLogRecord_butTracesAndMetricsStillArrive() throws Exception {
        try (FakeCollector collector = new FakeCollector()) {
            runService(env(collector.endpoint(), "none"));
            assertTrue(collector.traces.get() >= 1, "traces are still pushed");
            assertTrue(collector.metrics.get() >= 1, "metrics are still pushed");
            assertEquals(0, collector.logs.get(), "no log export request with OTEL_LOGS_EXPORTER=none");
        }
    }

    @Test
    void none_isTrimmedAndCaseInsensitive() throws Exception {
        try (FakeCollector collector = new FakeCollector()) {
            runService(env(collector.endpoint(), " None "));
            assertEquals(0, collector.logs.get());
        }
    }

    @Test
    void unsetOrOtlp_pushTheLogs() throws Exception {
        for (String value : new String[] {null, "", "otlp", "OTLP"}) {
            try (FakeCollector collector = new FakeCollector()) {
                runService(env(collector.endpoint(), value));
                assertTrue(collector.logs.get() >= 1, "logs pushed with OTEL_LOGS_EXPORTER=" + value);
                assertTrue(collector.logBytes.get() > 0);
                assertTrue(collector.traces.get() >= 1 && collector.metrics.get() >= 1);
            }
        }
    }

    @Test
    void anotherValue_isReportedAndPushes() throws Exception {
        try (FakeCollector collector = new FakeCollector(); LogCapture console = new LogCapture()) {
            runService(env(collector.endpoint(), "console"));
            assertTrue(collector.logs.get() >= 1, "an unsupported value pushes, as if unset");
            assertTrue(console.text().contains("OTEL_LOGS_EXPORTER=\\\"console\\\" is not supported"), console.text());
        }
    }
}
