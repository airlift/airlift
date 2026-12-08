package io.airlift.log;

import com.google.common.collect.ImmutableMap;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceId;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.LogRecord;

import static com.google.common.base.Throwables.getStackTraceAsString;
import static io.airlift.json.JsonCodec.jsonCodec;
import static io.airlift.json.JsonCodec.mapJsonCodec;
import static java.time.temporal.ChronoUnit.NANOS;
import static org.assertj.core.api.Assertions.assertThat;

public class TestJsonFormatter
{
    @Test
    public void testMinimalJsonErrorLogLine()
    {
        Instant timestamp = Instant.now();
        String minimalJsonErrorLogLine = (new JsonFormatter(ImmutableMap.of())).minimalJsonErrorLogLine(timestamp, "Test Exception 2");

        assertThat(minimalJsonErrorLogLine).as("Log lines should end with newline").endsWith("\n");

        assertThat(jsonCodec(JsonRecord.class).fromJson(minimalJsonErrorLogLine)).isEqualTo(new JsonRecord(
                timestamp,
                Level.ERROR,
                null,
                null,
                "Test Exception 2",
                (Object[]) null,
                null,
                Context.root(),
                ImmutableMap.of()));
    }

    @Test
    public void testMinimalRecordFormatting()
    {
        LogRecord record = new LogRecord(Level.DEBUG.toJulLevel(), "Testing");
        record.setLoggerName("TestLogger");

        assertThat((new JsonFormatter(ImmutableMap.of())).format(record))
                .matches("\\{\"timestamp\":\".*\",\"level\":\"DEBUG\",\"thread\":\".*\",\"logger\":\"TestLogger\",\"message\":\"Testing\"}\n");
    }

    @Test
    public void testRoundTrip()
    {
        JsonRecord original = new JsonRecord(
                Instant.now(),
                Level.DEBUG,
                "thread-0",
                "TestLogger",
                "Test Log Message",
                List.of(),
                new Exception("Test Exception 1"),
                Context.root(),
                ImmutableMap.of());

        assertThat(jsonCodec(JsonRecord.class).fromJson(jsonCodec(JsonRecord.class).toJson(original))).isEqualTo(new JsonRecord(
                original.getTimestamp(),
                original.getLevel(),
                original.getThread(),
                original.getLoggerName(),
                original.getMessage(),
                List.of(),
                null,
                Context.root(),
                ImmutableMap.of()));
    }

    @Test
    public void testLogFormatting()
    {
        Exception testException = new RuntimeException("Test Exception");
        LogRecord record = new LogRecord(Level.DEBUG.toJulLevel(), "Test Log Message");
        record.setLoggerName("TestLogger");
        record.setThrown(testException);

        String logMessage = (new JsonFormatter(ImmutableMap.of())).format(record);

        Map<String, Object> jsonMap = mapJsonCodec(String.class, Object.class).fromJson(logMessage);
        JsonRecord jsonRecord = jsonCodec(JsonRecord.class).fromJson(logMessage);

        assertThat(logMessage).as("Log lines should end with newline").endsWith("\n");

        assertThat(jsonRecord.getTimestamp().truncatedTo(NANOS)).as("Ensure timestamps between the original LogRecord and Json are equal to the nano").isEqualTo(record.getInstant().truncatedTo(NANOS));

        assertThat(jsonRecord.getThread()).isEqualTo(Thread.currentThread().getName());
        assertThat(jsonRecord.getLevel()).isEqualTo(Level.fromJulLevel(record.getLevel()));
        assertThat(jsonRecord.getLoggerName()).isEqualTo(record.getLoggerName());
        assertThat(jsonRecord.getMessage()).isEqualTo(record.getMessage());

        assertThat(jsonMap.get("throwableClass")).isEqualTo(testException.getClass().getName());
        assertThat(jsonMap.get("throwableMessage")).isEqualTo(testException.getMessage());
        assertThat(jsonMap.get("stackTrace")).isEqualTo(getStackTraceAsString(testException));
    }

    @Test
    public void testLogContext()
    {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();

        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();

        try (tracerProvider) {
            Span span = tracerProvider.get("test")
                    .spanBuilder("test-span")
                    .startSpan();

            String traceId = span.getSpanContext().getTraceId();
            String spanId = span.getSpanContext().getSpanId();
            TraceFlags traceFlags = span.getSpanContext().getTraceFlags();

            assertThat(TraceId.isValid(traceId)).isTrue();
            assertThat(SpanId.isValid(spanId)).isTrue();
            assertThat(traceFlags.isSampled()).isTrue();
            assertThat(traceFlags.isTraceIdRandom()).isTrue();

            LogRecord record = new LogRecord(Level.DEBUG.toJulLevel(), "Test Log Message");

            String logMessage;
            try (var ignored = span.makeCurrent()) {
                logMessage = (new JsonFormatter(ImmutableMap.of())).format(record);
            }
            finally {
                span.end();
            }

            Map<String, Object> jsonMap = mapJsonCodec(String.class, Object.class).fromJson(logMessage);

            assertThat(jsonMap.get("traceId")).isEqualTo(traceId);
            assertThat(jsonMap.get("spanId")).isEqualTo(spanId);
            assertThat(jsonMap.get("traceFlags")).isEqualTo(traceFlags.asHex());
        }
    }

    @Test
    public void testLogAnnotations()
    {
        LogRecord record = new LogRecord(Level.DEBUG.toJulLevel(), "Test Log Message");
        Map<String, String> logAnnotations = ImmutableMap.of("foo", "apple", "bar", "banana");

        String logMessage = (new JsonFormatter(logAnnotations)).format(record);

        Map<String, Object> jsonMap = mapJsonCodec(String.class, Object.class).fromJson(logMessage);
        JsonRecord jsonRecord = jsonCodec(JsonRecord.class).fromJson(logMessage);

        assertThat(jsonRecord.getMessage()).isEqualTo(record.getMessage());
        assertThat(jsonMap.get("annotations")).isEqualTo(logAnnotations);
    }

    @Test
    public void testEmptyAnnotationsOmittedFromJson()
    {
        LogRecord record = new LogRecord(Level.DEBUG.toJulLevel(), "Test Log Message");

        String logMessage = (new JsonFormatter(ImmutableMap.of())).format(record);

        Map<String, Object> jsonMap = mapJsonCodec(String.class, Object.class).fromJson(logMessage);
        assertThat(jsonMap).doesNotContainKey("annotations");
    }

    @Test
    public void testLogBaggage()
    {
        LogRecord record = new LogRecord(Level.DEBUG.toJulLevel(), "Test Log Message");
        Baggage baggage = Baggage.builder()
                .put("orderId", "42")
                .put("tenant", "acme")
                .build();

        String logMessage;
        try (var ignored = baggage.makeCurrent()) {
            logMessage = (new JsonFormatter(ImmutableMap.of())).format(record);
        }

        Map<String, Object> jsonMap = mapJsonCodec(String.class, Object.class).fromJson(logMessage);
        assertThat(jsonMap.get("baggage")).isEqualTo(ImmutableMap.of("orderId", "42", "tenant", "acme"));
    }

    @Test
    public void testLogBaggageInChildThread()
            throws InterruptedException
    {
        LogRecord record = new LogRecord(Level.DEBUG.toJulLevel(), "Test Log Message");
        Baggage baggage = Baggage.builder()
                .put("orderId", "42")
                .build();

        AtomicReference<String> childLogMessage = new AtomicReference<>();
        try (var ignored = baggage.makeCurrent()) {
            // The OpenTelemetry Context (and thus baggage) is not inherited by child threads
            // automatically; wrapping the task makes the child thread run with the current context.
            Runnable child = Context.current().wrap(() -> childLogMessage.set((new JsonFormatter(ImmutableMap.of())).format(record)));
            Thread thread = new Thread(child);
            thread.start();
            thread.join();
        }

        Map<String, Object> jsonMap = mapJsonCodec(String.class, Object.class).fromJson(childLogMessage.get());
        assertThat(jsonMap.get("baggage")).isEqualTo(ImmutableMap.of("orderId", "42"));
    }

    @Test
    public void testEmptyBaggageOmittedFromJson()
    {
        LogRecord record = new LogRecord(Level.DEBUG.toJulLevel(), "Test Log Message");

        String logMessage = (new JsonFormatter(ImmutableMap.of())).format(record);

        Map<String, Object> jsonMap = mapJsonCodec(String.class, Object.class).fromJson(logMessage);
        assertThat(jsonMap).doesNotContainKey("baggage");
    }

    @Test
    public void testNullParameter()
    {
        Object nullToString = new Object()
        {
            @Override
            public String toString()
            {
                return null;
            }
        };
        LogRecord record = new LogRecord(java.util.logging.Level.INFO, "original message");
        record.setParameters(new Object[] {"a", null, nullToString});

        assertThat(new JsonFormatter(ImmutableMap.of()).format(record))
                .contains("\"message\":\"original message\"")
                .contains("\"parameters\":[\"a\",\"null\",null]");
    }

    @Test
    public void testThrowingThrowableFallback()
    {
        JsonFormatter formatter = new JsonFormatter(ImmutableMap.of("env", "prod"));

        LogRecord throwingRecord = new LogRecord(Level.ERROR.toJulLevel(), "original message");
        throwingRecord.setThrown(new RuntimeException()
        {
            @Override
            public String getMessage()
            {
                throw new UnsupportedOperationException("broken getMessage");
            }
        });
        Map<String, Object> fallback = mapJsonCodec(String.class, Object.class).fromJson(formatter.format(throwingRecord));
        assertThat(fallback.get("message")).isEqualTo("broken getMessage");
        assertThat(fallback.get("throwableClass")).isEqualTo(UnsupportedOperationException.class.getName());

        LogRecord selfThrowingRecord = new LogRecord(Level.ERROR.toJulLevel(), "original message");
        selfThrowingRecord.setThrown(new RuntimeException()
        {
            @Override
            public String getMessage()
            {
                throw this;
            }
        });
        JsonRecord minimal = jsonCodec(JsonRecord.class).fromJson(formatter.format(selfThrowingRecord));
        assertThat(minimal.getLevel()).isEqualTo(Level.ERROR);
        assertThat(minimal.getMessage()).isEqualTo("Unable to format log record");
    }
}
