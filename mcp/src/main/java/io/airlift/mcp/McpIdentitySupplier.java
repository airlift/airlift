package io.airlift.mcp;

import io.airlift.http.server.HttpRequest;

public interface McpIdentitySupplier<T>
{
    T get(HttpRequest request);
}
