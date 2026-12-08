package io.airlift.log;

import com.google.common.collect.ImmutableMap;
import io.opentelemetry.api.baggage.Baggage;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.SignStyle;
import java.util.Locale;
import java.util.logging.LogRecord;

import static java.time.temporal.ChronoField.DAY_OF_MONTH;
import static java.time.temporal.ChronoField.HOUR_OF_DAY;
import static java.time.temporal.ChronoField.MILLI_OF_SECOND;
import static java.time.temporal.ChronoField.MINUTE_OF_HOUR;
import static java.time.temporal.ChronoField.MONTH_OF_YEAR;
import static java.time.temporal.ChronoField.SECOND_OF_MINUTE;
import static java.time.temporal.ChronoField.YEAR;
import static org.assertj.core.api.Assertions.assertThat;

public class TestStaticFormatter
{
    @Test
    public void testFormatBaggage()
    {
        LogRecord record = new LogRecord(Level.DEBUG.toJulLevel(), "Test Log Message");
        Baggage baggage = Baggage.builder()
                .put("orderId", "42")
                .put("tenant", "acme")
                .build();

        String logMessage;
        try (var ignored = baggage.makeCurrent()) {
            logMessage = new StaticFormatter().format(record);
        }

        assertThat(logMessage).contains("\tbaggage=");
        assertThat(logMessage).contains("orderId=42");
        assertThat(logMessage).contains("tenant=acme");
    }

    @Test
    public void testNoBaggageOmitsSegment()
    {
        LogRecord record = new LogRecord(Level.DEBUG.toJulLevel(), "Test Log Message");

        String logMessage = new StaticFormatter().format(record);

        assertThat(logMessage).doesNotContain("baggage=");
    }

    @Test
    public void testCachedTimestampAndColoredFormatting()
    {
        DateTimeFormatter referenceFormatter = new DateTimeFormatterBuilder()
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
                .appendValue(MILLI_OF_SECOND, 3)
                .appendOffset("+HHMM", "Z")
                .toFormatter(Locale.US);

        StaticFormatter formatter = new StaticFormatter();
        for (long epochMillis : new long[] {-1L, 0L, 1_700_000_000_005L, 1_700_000_000_999L, 1_700_000_001_042L}) {
            LogRecord record = new LogRecord(Level.INFO.toJulLevel(), "hello");
            record.setInstant(Instant.ofEpochMilli(epochMillis));
            String expected = referenceFormatter.format(ZonedDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault()));
            assertThat(formatter.format(record)).startsWith(expected + "\tINFO\t");
        }

        StaticFormatter coloredFormatter = new StaticFormatter(ImmutableMap.of("env", "prod"), new TerminalColors(true, true));
        LogRecord record = new LogRecord(Level.INFO.toJulLevel(), "colored");
        record.setLoggerName("TestLogger");
        assertThat(coloredFormatter.format(record))
                .contains("\033[32mINFO\033[0m")
                .contains("\033[35mTestLogger\033[0m")
                .contains("\033[32menv=prod\033[0m")
                .endsWith("\tcolored\n");
    }
}
