package io.airlift.mcp;

import io.airlift.http.server.HttpRequest;

public interface McpIdentityMapper
{
    /**
     * Map the request to an McpIdentity
     */
    McpIdentity map(HttpRequest request);
}
