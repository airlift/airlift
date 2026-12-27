package io.airlift.mcp;

import io.airlift.http.server.HttpRequest;

public interface McpMetadataMapper
{
    McpMetadata map(HttpRequest request);
}
