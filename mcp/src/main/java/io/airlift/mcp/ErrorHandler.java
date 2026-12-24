package io.airlift.mcp;

import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;

public interface ErrorHandler
{
    void handleException(HttpRequest request, HttpResponse response, Throwable throwable);
}
