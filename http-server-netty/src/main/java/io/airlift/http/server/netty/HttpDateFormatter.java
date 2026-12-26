package io.airlift.http.server.netty;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

public final class HttpDateFormatter
{
    private static final DateTimeFormatter IMF_FIXDATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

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
}
