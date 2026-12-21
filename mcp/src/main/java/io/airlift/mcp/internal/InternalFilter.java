package io.airlift.mcp.internal;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import io.airlift.log.Logger;
import io.airlift.mcp.ErrorHandler;
import io.airlift.mcp.McpConfig;
import io.airlift.mcp.McpIdentity;
import io.airlift.mcp.McpIdentity.Authenticated;
import io.airlift.mcp.McpIdentityMapper;
import io.airlift.mcp.McpMetadataMapper;
import io.airlift.mcp.model.JsonRpcRequest;
import io.airlift.mcp.model.JsonRpcResponse;
import io.airlift.mcp.operations.Operations;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Set;

import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.net.HttpHeaders.ORIGIN;
import static com.google.common.net.HttpHeaders.WWW_AUTHENTICATE;
import static io.airlift.mcp.McpException.exception;
import static io.airlift.mcp.model.Constants.ACCEPTS_STREAMING_ATTRIBUTE;
import static io.airlift.mcp.model.Constants.MCP_IDENTITY_ATTRIBUTE;
import static io.airlift.mcp.model.Constants.RPC_MESSAGE_ATTRIBUTE;
import static io.airlift.mcp.model.JsonRpcErrorCode.INVALID_PARAMS;
import static io.airlift.mcp.model.JsonRpcErrorCode.INVALID_REQUEST;
import static io.airlift.mcp.model.JsonRpcErrorCode.PARSE_ERROR;
import static jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static jakarta.servlet.http.HttpServletResponse.SC_FORBIDDEN;
import static jakarta.servlet.http.HttpServletResponse.SC_NOT_FOUND;
import static jakarta.servlet.http.HttpServletResponse.SC_UNAUTHORIZED;
import static jakarta.ws.rs.HttpMethod.DELETE;
import static jakarta.ws.rs.HttpMethod.GET;
import static jakarta.ws.rs.HttpMethod.POST;
import static jakarta.ws.rs.core.HttpHeaders.ACCEPT;
import static jakarta.ws.rs.core.MediaType.APPLICATION_JSON;
import static jakarta.ws.rs.core.MediaType.SERVER_SENT_EVENTS;
import static java.lang.Math.toIntExact;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Locale.ROOT;
import static java.util.Objects.requireNonNull;

public class InternalFilter
        extends HttpFilter
{
    private static final Logger log = Logger.get(InternalFilter.class);

    private static final String BODY_READ_ATTRIBUTE = InternalFilter.class.getName() + ".bodyRead";
    private static final Set<String> ALLOWED_HTTP_METHODS = ImmutableSet.of("GET", "POST", "DELETE");

    private final McpMetadataMapper metadata;
    private final McpIdentityMapper identityMapper;
    private final JsonMapper jsonMapper;
    private final ErrorHandler errorHandler;
    private final Operations operations;
    private final int maxRequestSize;
    private final Set<String> allowedOrigins;

    @Inject
    public InternalFilter(
            McpMetadataMapper metadata,
            McpIdentityMapper identityMapper,
            JsonMapper jsonMapper,
            ErrorHandler errorHandler,
            Operations operations,
            McpConfig mcpConfig)
    {
        this.metadata = requireNonNull(metadata, "metadata is null");
        this.identityMapper = requireNonNull(identityMapper, "identityMapper is null");
        this.jsonMapper = requireNonNull(jsonMapper, "jsonMapper is null");
        this.errorHandler = requireNonNull(errorHandler, "errorHandler is null");
        this.operations = requireNonNull(operations, "operations is null");
        maxRequestSize = toIntExact(mcpConfig.getMaxRequestSize().toBytes());
        allowedOrigins = mcpConfig.getAllowedOrigins();
    }

    @VisibleForTesting
    static Set<String> parseAcceptHeader(String header)
    {
        if ((header == null) || header.isBlank()) {
            return ImmutableSet.of();
        }
        return Splitter.on(',')
                .omitEmptyStrings()
                .trimResults()
                .splitToStream(header)
                .map(s -> {
                    int semicolonIndex = s.indexOf(';');
                    return ((semicolonIndex < 0) ? s : s.substring(0, semicolonIndex));
                })
                .filter(s -> !s.isEmpty())
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .collect(toImmutableSet());
    }

    @Override
    protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException
    {
        if (!isMcpRequest(request)) {
            chain.doFilter(request, response);
            return;
        }

        // prevents DNS rebinding when allowed origins are configured, see https://modelcontextprotocol.io/specification/2025-11-25/basic/transports#security-warning
        if (!allowedOrigins.isEmpty()) {
            String origin = request.getHeader(ORIGIN);
            if ((origin != null) && !allowedOrigins.contains(origin)) {
                response.sendError(SC_FORBIDDEN, "Origin is not allowed");
                return;
            }
        }

        McpIdentity identity = identityMapper.map(request);
        try {
            switch (identity) {
                case Authenticated<?> authenticated -> handleMpcRequest(request, response, authenticated);

                case McpIdentity.Unauthenticated unauthenticated -> {
                    response.setContentType(APPLICATION_JSON);
                    response.sendError(SC_UNAUTHORIZED, unauthenticated.message());
                    unauthenticated.authenticateHeaders()
                            .forEach(header -> response.addHeader(WWW_AUTHENTICATE, header));
                }

                case McpIdentity.Unauthorized unauthorized -> {
                    response.setContentType(APPLICATION_JSON);
                    response.sendError(SC_FORBIDDEN, unauthorized.message());
                }

                case McpIdentity.Error error -> throw error.cause();
            }
        }
        catch (Throwable throwable) {
            // the body can only be read once, a second read would continue where the first one stopped
            if (request.getAttribute(BODY_READ_ATTRIBUTE) == null) {
                try {
                    Object message = readBody(request);
                    if (message instanceof JsonRpcRequest<?> rpcRequest) {
                        request.setAttribute(RPC_MESSAGE_ATTRIBUTE, rpcRequest);
                    }
                }
                catch (Exception e) {
                    log.warn(e, "Error reading request body");
                }
            }
            errorHandler.handleException(request, response, throwable);
        }
    }

    private void handleMpcRequest(HttpServletRequest request, HttpServletResponse response, Authenticated<?> authenticated)
            throws Exception
    {
        request.setAttribute(MCP_IDENTITY_ATTRIBUTE, authenticated.identity());

        switch (request.getMethod().toUpperCase(ROOT)) {
            case POST -> handleMcpPostRequest(request, response, authenticated);
            case GET -> operations.handleRpcGetRequest(request, response, authenticated);
            case DELETE -> operations.handleRcpDeleteRequest(request, response, authenticated);
            default -> response.setStatus(SC_NOT_FOUND);
        }
    }

    private void handleMcpPostRequest(HttpServletRequest request, HttpServletResponse response, Authenticated<?> authenticated)
            throws Exception
    {
        checkAcceptHeader(request);

        response.setContentType(APPLICATION_JSON);
        response.setCharacterEncoding(UTF_8.name());

        Object message = readBody(request);
        switch (message) {
            case JsonRpcRequest<?> rpcRequest when (rpcRequest.id() != null) -> {
                request.setAttribute(RPC_MESSAGE_ATTRIBUTE, rpcRequest);
                operations.handleRpcRequest(request, response, authenticated, rpcRequest);
            }

            case JsonRpcRequest<?> rpcRequest -> {
                request.setAttribute(RPC_MESSAGE_ATTRIBUTE, rpcRequest);
                operations.handleRpcNotification(request, response, authenticated, rpcRequest);
            }

            case JsonRpcResponse<?> rpcResponse -> {
                request.setAttribute(RPC_MESSAGE_ATTRIBUTE, rpcResponse);
                operations.handleRpcResponse(request, response, authenticated, rpcResponse);
            }

            default -> throw exception(SC_BAD_REQUEST, "The server accepts either requests or notifications");
        }
    }

    private static void checkAcceptHeader(HttpServletRequest request)
    {
        Set<String> acceptMediaTypes = parseAcceptHeader(request.getHeader(ACCEPT));
        if (!acceptMediaTypes.contains(APPLICATION_JSON)) {
            throw exception(INVALID_PARAMS, "application/json is required in Accept header");
        }
        request.setAttribute(ACCEPTS_STREAMING_ATTRIBUTE, acceptMediaTypes.contains(SERVER_SENT_EVENTS));
    }

    private Object readBody(HttpServletRequest request)
            throws Exception
    {
        request.setAttribute(BODY_READ_ATTRIBUTE, true);
        checkRequestSize(request.getContentLengthLong());
        try (InputStream inputStream = request.getInputStream()) {
            byte[] body = inputStream.readNBytes(maxRequestSize + 1);
            checkRequestSize(body.length);
            return deserializeJsonRpcMessage(new String(body, UTF_8));
        }
    }

    private void checkRequestSize(long size)
    {
        if (size > maxRequestSize) {
            throw exception(INVALID_REQUEST, "Request body exceeds the maximum size of %s bytes".formatted(maxRequestSize));
        }
    }

    private boolean isMcpRequest(HttpServletRequest request)
    {
        if (ALLOWED_HTTP_METHODS.contains(request.getMethod().toUpperCase(ROOT))) {
            return metadata.map(request).uriPath().equals(request.getRequestURI());
        }
        return false;
    }

    private Object deserializeJsonRpcMessage(String json)
    {
        JsonNode tree = jsonMapper.readTree(json);

        if (tree.has("method")) {
            return jsonMapper.treeToValue(tree, JsonRpcRequest.class);
        }

        if (tree.has("result") || tree.has("error")) {
            return jsonMapper.treeToValue(tree, JsonRpcResponse.class);
        }

        throw exception(PARSE_ERROR, "Cannot deserialize JsonRpcMessage: " + json);
    }
}
