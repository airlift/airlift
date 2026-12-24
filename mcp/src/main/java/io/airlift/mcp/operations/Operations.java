package io.airlift.mcp.operations;

import com.google.common.collect.ImmutableMap;
import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;
import io.airlift.mcp.McpIdentity.Authenticated;
import io.airlift.mcp.messages.MessageWriter;
import io.airlift.mcp.model.JsonRpcRequest;
import io.airlift.mcp.model.JsonRpcResponse;
import tools.jackson.databind.json.JsonMapper;

import java.util.Optional;

public interface Operations
{
    void handleRpcRequest(HttpRequest request, HttpResponse response, Authenticated<?> authenticated, JsonRpcRequest<?> rpcRequest);

    void handleRpcNotification(HttpRequest request, HttpResponse response, Authenticated<?> authenticated, JsonRpcRequest<?> rpcRequest);

    void handleRpcResponse(HttpRequest request, HttpResponse response, Authenticated<?> authenticated, JsonRpcResponse<?> rpcResponse);

    void handleRcpDeleteRequest(HttpRequest request, HttpResponse response, Authenticated<?> authenticated);

    void handleRpcGetRequest(HttpRequest request, HttpResponse response, Authenticated<?> authenticated);

    static <T> T convertParams(JsonMapper jsonMapper, JsonRpcRequest<?> rpcRequest, Class<T> clazz)
    {
        Object value = rpcRequest.params().map(v -> (Object) v).orElseGet(ImmutableMap::of);
        return jsonMapper.convertValue(value, clazz);
    }

    static void writeResult(JsonMapper jsonMapper, MessageWriter messageWriter, HttpResponse response, Object requestId, Object result)
    {
        response.setStatus(200);

        JsonRpcResponse<?> rpcResponse = new JsonRpcResponse<>(requestId, Optional.empty(), Optional.of(result));
        messageWriter.write(jsonMapper.writeValueAsString(rpcResponse));
        messageWriter.flush();
    }
}
