package io.airlift.log;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableMap;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Context;
import jakarta.annotation.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.io.SegmentedStringWriter;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.util.BufferRecycler;
import tools.jackson.core.util.JsonRecyclerPools;

import java.io.StringWriter;
import java.time.Instant;
import java.util.Map;
import java.util.logging.Formatter;
import java.util.logging.LogRecord;

import static java.util.Objects.requireNonNull;

public class JsonFormatter
        extends Formatter
{
    private static final Object[] EMPTY_ARRAY = new Object[0];
    private static final JsonFactory JSON_FACTORY = JsonFactory.builder()
            .recyclerPool(JsonRecyclerPools.sharedHybridPool())
            .build();

    private final Map<String, String> logAnnotations;

    public JsonFormatter(Map<String, String> logAnnotations)
    {
        this.logAnnotations = ImmutableMap.copyOf(requireNonNull(logAnnotations, "logAnnotations is null"));
    }

    @Override
    public String format(LogRecord record)
    {
        Instant timestamp = record.getInstant();
        Level level = Level.fromJulLevel(record.getLevel());
        String thread = Thread.currentThread().getName();
        String loggerName = record.getLoggerName();
        Context context = Context.current();

        try {
            return render(timestamp, level, thread, loggerName, record.getMessage(), record.getParameters(), record.getThrown(), context);
        }
        catch (RuntimeException outer) {
            try {
                return render(timestamp, level, thread, loggerName, outer.getMessage(), EMPTY_ARRAY, outer, context);
            }
            catch (RuntimeException ignored) {
                return minimalJsonErrorLogLine(timestamp, "Unable to format log record");
            }
        }
    }

    private String render(
            Instant timestamp,
            Level level,
            @Nullable String thread,
            @Nullable String loggerName,
            @Nullable String message,
            @Nullable Object[] parameters,
            @Nullable Throwable throwable,
            @Nullable Context context)
    {
        BufferRecycler bufferRecycler = JSON_FACTORY._getBufferRecycler();
        try {
            SegmentedStringWriter writer = new SegmentedStringWriter(bufferRecycler);
            try (JsonGenerator generator = JSON_FACTORY.createGenerator(ObjectWriteContext.empty(), writer)) {
                writeRecord(generator, timestamp, level, thread, loggerName, message, parameters, throwable, context);
            }
            return writer.getAndClear();
        }
        finally {
            bufferRecycler.releaseToPool();
        }
    }

    private void writeRecord(
            JsonGenerator generator,
            Instant timestamp,
            Level level,
            @Nullable String thread,
            @Nullable String loggerName,
            @Nullable String message,
            @Nullable Object[] parameters,
            @Nullable Throwable throwable,
            @Nullable Context context)
    {
        generator.writeStartObject();
        generator.writeStringProperty("timestamp", timestamp.toString());
        generator.writeStringProperty("level", level.name());
        if (thread != null) {
            generator.writeStringProperty("thread", thread);
        }
        if (loggerName != null) {
            generator.writeStringProperty("logger", loggerName);
        }
        if (message != null) {
            generator.writeStringProperty("message", message);
        }
        if (parameters != null && parameters.length > 0) {
            generator.writeArrayPropertyStart("parameters");
            for (Object parameter : parameters) {
                String value = String.valueOf(parameter);
                if (value == null) {
                    generator.writeNull();
                }
                else {
                    generator.writeString(value);
                }
            }
            generator.writeEndArray();
        }
        if (throwable != null) {
            generator.writeStringProperty("throwableClass", throwable.getClass().getName());
            String throwableMessage = throwable.getMessage();
            if (throwableMessage != null) {
                generator.writeStringProperty("throwableMessage", throwableMessage);
            }
            generator.writeStringProperty("stackTrace", Throwables.getStackTraceAsString(throwable));
        }
        if (context != null) {
            SpanContext spanContext = Span.fromContext(context).getSpanContext();
            if (spanContext != null && spanContext.isValid()) {
                generator.writeStringProperty("traceId", spanContext.getTraceId());
                generator.writeStringProperty("spanId", spanContext.getSpanId());
                generator.writeStringProperty("traceFlags", spanContext.getTraceFlags().asHex());
            }
        }
        if (!logAnnotations.isEmpty()) {
            generator.writeObjectPropertyStart("annotations");
            logAnnotations.forEach(generator::writeStringProperty);
            generator.writeEndObject();
        }
        if (context != null) {
            Baggage baggage = Baggage.fromContext(context);
            if (!baggage.isEmpty()) {
                generator.writeObjectPropertyStart("baggage");
                baggage.forEach((key, entry) -> generator.writeStringProperty(key, entry.getValue()));
                generator.writeEndObject();
            }
        }
        generator.writeEndObject();
        generator.writeRaw('\n');
    }

    /**
     * Creates a minimalistic log line using JsonGenerator and avoiding the codecs and object mapper so that at least we get a json parseable log line
     */
    @VisibleForTesting
    String minimalJsonErrorLogLine(Instant timestamp, @Nullable String message)
    {
        // Emit a log line that is at least json parseable and indicates things are broken
        StringWriter stringWriter = new StringWriter();
        try (JsonGenerator jsonGenerator = JSON_FACTORY.createGenerator(ObjectWriteContext.empty(), stringWriter)) {
            jsonGenerator.writeStartObject();
            jsonGenerator.writeStringProperty("timestamp", timestamp.toString());
            jsonGenerator.writeStringProperty("message", message);
            jsonGenerator.writeStringProperty("level", Level.ERROR.name());
            jsonGenerator.writeEndObject();
        }
        catch (JacksonException e) {
            // We're using a StringWriter, so all of the operations should be in-memory, and there shouldn't be a way to throw an IOException, but just in case...
            throw new RuntimeException("Unable to generate json logs", e);
        }
        return stringWriter.append("\n").toString();
    }
}
