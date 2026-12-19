package io.airlift.http.server.netty;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.Date;
import java.util.Locale;

import static java.util.Objects.requireNonNull;

public final class HttpDateFormatter
{
    private static final DateTimeFormatter IMF_FIXDATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter RFC_1123 = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter RFC_850 = new DateTimeFormatterBuilder()
            .appendPattern("EEEE, dd-MMM-")
            .appendValueReduced(ChronoField.YEAR, 2, 2, 1970)
            .appendPattern(" HH:mm:ss 'GMT'")
            .toFormatter(Locale.US)
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter ASCTIME =
            DateTimeFormatter.ofPattern("EEE MMM [ ]d HH:mm:ss yyyy", Locale.US).withZone(ZoneOffset.UTC);

    private static volatile CachedHttpDate cachedHttpDate = new CachedHttpDate(Long.MIN_VALUE, "");

    private record CachedHttpDate(long epochSecond, String formatted) {}

    private HttpDateFormatter() {}

    public static String currentHttpDate()
    {
        long epochSecond = System.currentTimeMillis() / 1000L;
        CachedHttpDate current = cachedHttpDate;
        if (current.epochSecond() == epochSecond) {
            return current.formatted();
        }
        String formatted = IMF_FIXDATE.format(Instant.ofEpochSecond(epochSecond));
        cachedHttpDate = new CachedHttpDate(epochSecond, formatted);
        return formatted;
    }

    public static String format(Date date)
    {
        requireNonNull(date, "date is null");
        return IMF_FIXDATE.format(Instant.ofEpochMilli(date.getTime()));
    }

    public static Date parse(String value)
    {
        requireNonNull(value, "value is null");
        String trimmed = value.trim();
        try {
            return Date.from(ZonedDateTime.parse(trimmed, IMF_FIXDATE).toInstant());
        }
        catch (DateTimeParseException ignored) {
        }
        try {
            return Date.from(ZonedDateTime.parse(trimmed, RFC_1123).toInstant());
        }
        catch (DateTimeParseException ignored) {
        }
        try {
            return Date.from(ZonedDateTime.parse(trimmed, RFC_850).toInstant());
        }
        catch (DateTimeParseException ignored) {
        }
        try {
            return Date.from(LocalDateTime.parse(trimmed, ASCTIME).toInstant(ZoneOffset.UTC));
        }
        catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid HTTP date: " + value, e);
        }
    }
}
