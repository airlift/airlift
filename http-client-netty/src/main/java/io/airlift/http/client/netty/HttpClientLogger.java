package io.airlift.http.client.netty;

import io.airlift.http.client.HttpVersion;

import java.net.URI;
import java.util.Optional;

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.Objects.requireNonNull;

public interface HttpClientLogger
{
    void log(RequestInfo requestInfo, ResponseInfo responseInfo);

    void close();

    int getQueueSize();

    record RequestInfo(
            URI uri,
            String method,
            HttpVersion httpVersion,
            long requestTimestampMillis,
            long requestCreatedTimestamp,
            long requestBeginTimestamp,
            long requestEndTimestamp)
    {
        public RequestInfo
        {
            requireNonNull(method, "method is null");
            requireNonNull(httpVersion, "httpVersion is null");
        }
    }

    record ResponseInfo(
            Optional<Integer> statusCode,
            Optional<Throwable> failureCause,
            long responseSize,
            long responseTimestampMillis,
            long responseBeginTimestamp,
            long responseCompleteTimestamp)
    {
        public ResponseInfo
        {
            requireNonNull(statusCode, "statusCode is null");
            requireNonNull(failureCause, "failureCause is null");
            checkArgument(responseSize >= 0, "responseSize is negative");
        }

        public static ResponseInfo succeeded(int statusCode, long responseSize, long responseBeginTimestamp, long responseCompleteTimestamp)
        {
            return new ResponseInfo(Optional.of(statusCode), Optional.empty(), responseSize, System.currentTimeMillis(), responseBeginTimestamp, responseCompleteTimestamp);
        }

        public static ResponseInfo failed(Optional<Integer> statusCode, Throwable failureCause, long responseSize, long responseBeginTimestamp, long responseCompleteTimestamp)
        {
            return new ResponseInfo(statusCode, Optional.of(requireNonNull(failureCause, "failureCause is null")), responseSize, System.currentTimeMillis(), responseBeginTimestamp, responseCompleteTimestamp);
        }
    }
}
