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
package io.airlift.http.client.jetty;

import io.airlift.http.client.HttpVersion;
import io.airlift.http.client.spi.HttpClientLogger;
import io.airlift.http.client.spi.HttpClientLogger.RequestInfo;
import io.airlift.http.client.spi.HttpClientLogger.ResponseInfo;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.Response;
import org.eclipse.jetty.client.Result;
import org.eclipse.jetty.client.transport.HttpRequest;

import java.util.Optional;
import java.util.function.LongSupplier;

import static java.util.Objects.requireNonNull;

class HttpClientLoggingListener
        implements Request.Listener,
                   Response.BeginListener,
                   Response.CompleteListener
{
    private final HttpClientLogger logger;
    private final long requestTimestampMillis;
    private final HttpRequest request;
    private LongSupplier responseSize = () -> 0;
    private final long requestCreatedTimestamp = System.nanoTime();
    private long requestBeginTimestamp;
    private long requestEndTimestamp;
    private long responseBeginTimestamp;
    private long responseCompleteTimestamp;

    HttpClientLoggingListener(HttpRequest request, long requestTimestampMillis, HttpClientLogger logger)
    {
        this.request = requireNonNull(request, "request is null");
        this.requestTimestampMillis = requestTimestampMillis;
        this.logger = requireNonNull(logger, "logger is null");
    }

    /**
     * Must be called before the request is sent. The supplier is read when the exchange completes,
     * so it has to be backed by the listener that the response content is delivered to.
     */
    void setResponseSize(LongSupplier responseSize)
    {
        this.responseSize = requireNonNull(responseSize, "responseSize is null");
    }

    @Override
    public void onBegin(Request request)
    {
        requestBeginTimestamp = System.nanoTime();
    }

    @Override
    public void onFailure(Request request, Throwable failure)
    {
        requestEndTimestamp = System.nanoTime();
    }

    @Override
    public void onSuccess(Request request)
    {
        requestEndTimestamp = System.nanoTime();
    }

    @Override
    public void onBegin(Response response)
    {
        responseBeginTimestamp = System.nanoTime();
    }

    @Override
    public void onComplete(Result result)
    {
        responseCompleteTimestamp = System.nanoTime();
        logRequestResponse(result);
    }

    static HttpVersion toHttpVersion(org.eclipse.jetty.http.HttpVersion version)
    {
        return switch (version) {
            case HTTP_2 -> HttpVersion.HTTP_2;
            case HTTP_3 -> HttpVersion.HTTP_3;
            default -> HttpVersion.HTTP_1;
        };
    }

    private void logRequestResponse(Result result)
    {
        RequestInfo requestInfo = new RequestInfo(
                request.getURI(),
                request.getMethod(),
                toHttpVersion(request.getVersion()),
                requestTimestampMillis,
                requestCreatedTimestamp,
                requestBeginTimestamp,
                requestEndTimestamp);
        Throwable throwable = result.getFailure();
        long responseSize = this.responseSize.getAsLong();
        Optional<Integer> statusCode = Optional.ofNullable(result.getResponse()).map(Response::getStatus);
        ResponseInfo responseInfo;
        if (throwable != null) {
            responseInfo = ResponseInfo.failed(statusCode, throwable, responseSize, responseBeginTimestamp, responseCompleteTimestamp);
        }
        else {
            responseInfo = ResponseInfo.from(statusCode, responseSize, responseBeginTimestamp, responseCompleteTimestamp);
        }
        logger.log(requestInfo, responseInfo);
    }
}
