package io.airlift.api.binding;

import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

import static io.airlift.api.binding.ApiCancellationValueParamProvider.REQUEST_CANCELLATION_ATTRIBUTE;

public class TestApiCancellationTriggerFilter
        implements HttpFilter
{
    @Override
    public void filter(HttpRequest request, HttpResponse response, HttpHandler next)
            throws IOException
    {
        next.handle(request, response);

        if (request.getRequestUri().endsWith("/cancel")) {
            Object cancellation = request.getAttribute(REQUEST_CANCELLATION_ATTRIBUTE);
            if (!(cancellation instanceof CompletableFuture<?> requestCancellation)) {
                throw new IOException("Expected request cancellation future");
            }
            requestCancellation.cancel(false);
        }
    }
}
