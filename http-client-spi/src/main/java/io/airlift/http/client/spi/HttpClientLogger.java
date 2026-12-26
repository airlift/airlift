/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.http.client.spi;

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
            requireNonNull(httpVersion, "httpVersion is null");
        }

        public static RequestInfo from(URI uri, String method, HttpVersion httpVersion, long requestTimestampMillis)
        {
            return new RequestInfo(uri, method, httpVersion, requestTimestampMillis, 0L, 0L, 0L);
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

        public static ResponseInfo from(Optional<Integer> statusCode, long responseSize, long responseBeginTimestamp, long responseCompleteTimestamp)
        {
            return new ResponseInfo(statusCode, Optional.empty(), responseSize, System.currentTimeMillis(), responseBeginTimestamp, responseCompleteTimestamp);
        }

        public static ResponseInfo failed(Optional<Integer> statusCode, Throwable failureCause, long responseSize, long responseBeginTimestamp, long responseCompleteTimestamp)
        {
            return new ResponseInfo(statusCode, Optional.of(requireNonNull(failureCause, "failureCause is null")), responseSize, System.currentTimeMillis(), responseBeginTimestamp, responseCompleteTimestamp);
        }

        public static ResponseInfo failed(Optional<Integer> statusCode, Throwable failureCause)
        {
            return failed(statusCode, failureCause, 0L, 0L, System.nanoTime());
        }
    }
}
