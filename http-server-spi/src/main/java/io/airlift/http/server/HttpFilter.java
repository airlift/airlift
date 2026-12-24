package io.airlift.http.server;

import java.io.IOException;

@FunctionalInterface
public interface HttpFilter
{
    void filter(HttpRequest request, HttpResponse response, HttpHandler next)
            throws IOException;
}
