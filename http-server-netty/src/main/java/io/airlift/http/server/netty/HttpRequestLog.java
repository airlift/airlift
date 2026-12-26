package io.airlift.http.server.netty;

import io.airlift.http.server.spi.RollingFileLogSupport;
import io.airlift.units.DataSize;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import static io.airlift.units.DataSize.Unit.MEGABYTE;
import static java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

public class HttpRequestLog
{
    public record RequestLogRecord(
            long timestampMillis,
            String remoteAddr,
            String method,
            String requestUri,
            String user,
            String userAgent,
            int responseCode,
            long contentBytesRead,
            long contentBytesWritten,
            long beginNanoTime,
            long dispatchNanoTime,
            String protocol) {}

    private static final DateTimeFormatter ISO_FORMATTER = ISO_OFFSET_DATE_TIME.withZone(ZoneId.systemDefault());
    private static final long BUFFER_SIZE_IN_BYTES = DataSize.of(1, MEGABYTE).toBytes();
    private static final long FLUSH_INTERVAL_NANOS = SECONDS.toNanos(10);

    private final RollingFileLogSupport logSupport;

    public HttpRequestLog(String filename, int maxHistory, int queueSize, long maxFileSizeInBytes, boolean compressionEnabled, boolean immediateFlush)
    {
        this.logSupport = new RollingFileLogSupport(
                filename,
                maxHistory,
                queueSize,
                maxFileSizeInBytes,
                BUFFER_SIZE_IN_BYTES,
                FLUSH_INTERVAL_NANOS,
                compressionEnabled,
                immediateFlush,
                true);
    }

    public void log(RequestLogRecord record)
    {
        long nowNanos = System.nanoTime();
        String line = String.join(
                "\t",
                ISO_FORMATTER.format(Instant.ofEpochMilli(record.timestampMillis())),
                String.valueOf(record.remoteAddr()),
                String.valueOf(record.method()),
                String.valueOf(record.requestUri()),
                String.valueOf(record.user()),
                String.valueOf(record.userAgent()),
                Integer.toString(record.responseCode()),
                Long.toString(record.contentBytesRead()),
                Long.toString(record.contentBytesWritten()),
                formatLatency(Math.max(0L, nowNanos - record.beginNanoTime())),
                String.valueOf(record.protocol()),
                formatLatency(Math.max(0L, record.dispatchNanoTime() - record.beginNanoTime())),
                formatLatency(Math.max(0L, nowNanos - record.dispatchNanoTime())));

        logSupport.append(line);
    }

    public void start()
    {
        logSupport.start();
    }

    public void stop()
    {
        logSupport.stop();
    }

    public int getQueueSize()
    {
        return logSupport.getQueueSize();
    }

    private static String formatLatency(long nanoTime)
    {
        return Long.toString(NANOSECONDS.toMillis(nanoTime));
    }
}
