package io.airlift.log;

import com.google.common.base.Joiner;
import com.google.common.collect.ImmutableMap;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.context.Context;
import jakarta.annotation.Nullable;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.SignStyle;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Formatter;
import java.util.logging.LogRecord;

import static io.airlift.log.TerminalColors.Color.BRIGHT_BLACK;
import static io.airlift.log.TerminalColors.Color.CYAN;
import static io.airlift.log.TerminalColors.Color.PURPLE;
import static io.airlift.log.TerminalColors.Color.RED;
import static java.time.temporal.ChronoField.DAY_OF_MONTH;
import static java.time.temporal.ChronoField.HOUR_OF_DAY;
import static java.time.temporal.ChronoField.MINUTE_OF_HOUR;
import static java.time.temporal.ChronoField.MONTH_OF_YEAR;
import static java.time.temporal.ChronoField.SECOND_OF_MINUTE;
import static java.time.temporal.ChronoField.YEAR;
import static java.util.Arrays.deepToString;
import static java.util.Objects.requireNonNull;

class StaticFormatter
        extends Formatter
{
    private static final ZoneId SYSTEM_ZONE = ZoneId.systemDefault().normalized();
    private static final DateTimeFormatter PREFIX_FORMATTER = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendValue(YEAR, 4, 10, SignStyle.EXCEEDS_PAD)
            .appendLiteral('-')
            .appendValue(MONTH_OF_YEAR, 2)
            .appendLiteral('-')
            .appendValue(DAY_OF_MONTH, 2)
            .appendLiteral('T')
            .appendValue(HOUR_OF_DAY, 2)
            .appendLiteral(':')
            .appendValue(MINUTE_OF_HOUR, 2)
            .appendLiteral(':')
            .appendValue(SECOND_OF_MINUTE, 2)
            .appendLiteral('.')
            .toFormatter(Locale.US);
    private static final DateTimeFormatter OFFSET_FORMATTER = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendOffset("+HHMM", "Z")
            .toFormatter(Locale.US);

    private final String annotations;
    private final TerminalColors colors;
    @Nullable
    private volatile CachedSecond cachedSecond;

    public StaticFormatter()
    {
        this(ImmutableMap.of(), false);
    }

    public StaticFormatter(Map<String, String> logAnnotations, boolean interactive)
    {
        this(logAnnotations, new TerminalColors(interactive));
    }

    StaticFormatter(Map<String, String> logAnnotations, TerminalColors colors)
    {
        requireNonNull(logAnnotations, "logAnnotations is null");
        // annotations are fixed for the lifetime of the formatter, so join them once instead of on every record
        this.annotations = Joiner.on(",").withKeyValueSeparator("=").join(logAnnotations);
        this.colors = requireNonNull(colors, "colors is null");
    }

    @Override
    @SuppressWarnings("NonSynchronizedMethodOverridesSynchronizedMethod")
    public String formatMessage(LogRecord record)
    {
        return format(record);
    }

    @Override
    public String format(LogRecord record)
    {
        Level level = Level.fromJulLevel(record.getLevel());

        StringBuilder builder = new StringBuilder(256)
                .append(colors.colored(formatTimestamp(record.getMillis()), BRIGHT_BLACK))
                .append('\t')
                .append(colors.colored(level.name(), level))
                .append('\t')
                .append(colors.colored(Thread.currentThread().getName(), CYAN))
                .append('\t')
                .append(colors.colored(record.getLoggerName(), PURPLE));

        if (!annotations.isEmpty()) {
            builder.append('\t')
                    .append(colors.colored(annotations, level));
        }

        Baggage baggage = Baggage.fromContext(Context.current());
        if (!baggage.isEmpty()) {
            builder.append('\t')
                    .append(colors.colored(formatBaggage(baggage), level));
        }

        // the message is left uncolored so it keeps the terminal's default foreground color
        builder.append('\t')
                .append(record.getMessage());

        if (record.getParameters() != null && record.getParameters().length != 0) {
            builder.append(" parameters=").append(deepToString(record.getParameters()));
        }

        if (record.getThrown() != null) {
            StringWriter stackTrace = new StringWriter();
            record.getThrown().printStackTrace(colors.coloredWriter(new PrintWriter(stackTrace), RED));
            builder.append('\n');
            builder.append(stackTrace.getBuffer());
            builder.append('\n');
        }

        builder.append('\n');
        return builder.toString();
    }

    private String formatTimestamp(long epochMillis)
    {
        long epochSecond = Math.floorDiv(epochMillis, 1000L);
        int millis = Math.floorMod(epochMillis, 1000);
        CachedSecond second = cachedSecond;
        if (second == null || second.epochSecond() != epochSecond) {
            ZonedDateTime dateTime = ZonedDateTime.ofInstant(Instant.ofEpochSecond(epochSecond), SYSTEM_ZONE);
            second = new CachedSecond(
                    epochSecond,
                    PREFIX_FORMATTER.format(dateTime),
                    OFFSET_FORMATTER.format(dateTime));
            cachedSecond = second;
        }
        return second.prefix()
                + ((char) ('0' + millis / 100))
                + ((char) ('0' + (millis / 10) % 10))
                + ((char) ('0' + millis % 10))
                + second.offset();
    }

    private static String formatBaggage(Baggage baggage)
    {
        StringBuilder builder = new StringBuilder("baggage=");
        int startLength = builder.length();
        baggage.forEach((key, entry) -> {
            if (builder.length() > startLength) {
                builder.append(',');
            }
            builder.append(key).append('=').append(entry.getValue());
        });
        return builder.toString();
    }

    private record CachedSecond(long epochSecond, String prefix, String offset) {}
}
