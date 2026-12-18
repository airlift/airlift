package io.airlift.http.server.netty;

@FunctionalInterface
public interface NettyRequestLogger
{
    record RequestLogRecord(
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

    void log(RequestLogRecord record);
}
