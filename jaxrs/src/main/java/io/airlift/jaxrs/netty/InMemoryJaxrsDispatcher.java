package io.airlift.jaxrs.netty;

import io.airlift.http.server.netty.servlet.NettyHttpServletRequest;
import io.airlift.jaxrs.netty.JaxrsEntitySerializer.PreparedResponse;
import io.airlift.jaxrs.netty.context.NettyAsyncResponse;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.airlift.jaxrs.netty.context.NettyHttpHeaders;
import io.airlift.jaxrs.netty.context.NettySecurityContext;
import io.airlift.jaxrs.netty.context.NettyUriInfo;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.Matched;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.RouteMatch;
import io.airlift.jaxrs.netty.routing.ProviderRegistry;
import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker;
import io.airlift.jaxrs.netty.runtime.HeaderUtil;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.util.concurrent.GlobalEventExecutor;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;

import static java.util.Objects.requireNonNull;

public final class InMemoryJaxrsDispatcher
{
    public record DispatchResult(int statusCode, Map<String, List<String>> headers, byte[] body) {}

    private final URI baseUri;
    private final String basePathPrefix;
    private final JaxrsRouter router;
    private final ProviderRegistry providers;

    public InMemoryJaxrsDispatcher(URI baseUri, Collection<Object> components)
    {
        this(baseUri, JsonMapper.builder().build(), components);
    }

    public InMemoryJaxrsDispatcher(URI baseUri, JsonMapper jsonMapper, Collection<Object> components)
    {
        this.baseUri = requireNonNull(baseUri, "baseUri is null");
        String rawBasePath = baseUri.getRawPath();
        if (rawBasePath == null || rawBasePath.isEmpty() || "/".equals(rawBasePath)) {
            this.basePathPrefix = "";
        }
        else {
            this.basePathPrefix = rawBasePath.endsWith("/") ? rawBasePath.substring(0, rawBasePath.length() - 1) : rawBasePath;
        }
        this.router = JaxrsRouter.fromComponents(requireNonNull(jsonMapper, "jsonMapper is null"), requireNonNull(components, "components is null"));
        this.providers = router.getProviders();
    }

    public DispatchResult dispatch(String method, URI requestUri, Map<String, List<String>> requestHeaders, byte[] body)
            throws Exception
    {
        requireNonNull(method, "method is null");
        requireNonNull(requestUri, "requestUri is null");

        HttpHeaders nettyHeaders = new DefaultHttpHeaders();
        if (requestHeaders != null) {
            for (Map.Entry<String, List<String>> entry : requestHeaders.entrySet()) {
                for (String value : entry.getValue()) {
                    nettyHeaders.add(entry.getKey(), value);
                }
            }
        }

        ByteBuf bodyBuf = (body == null || body.length == 0) ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(body);
        boolean secure = "https".equalsIgnoreCase(requestUri.getScheme());
        String rawPath = requestUri.getRawPath() == null ? "/" : requestUri.getRawPath();
        NettyHttpHeaders headers = new NettyHttpHeaders(nettyHeaders);
        NettyContainerRequestContext requestContext = new NettyContainerRequestContext(
                method,
                new NettyUriInfo(baseUri, stripBasePath(rawPath), requestUri.getRawQuery(), Map.of(), null, null),
                headers,
                bodyBuf,
                new NettySecurityContext(secure));

        CompletableFuture<Void> cancellationFuture = new CompletableFuture<>();
        requestContext.setProperty(NettyHttpServletRequest.REQUEST_CANCELLATION_ATTRIBUTE, cancellationFuture);

        try {
            try {
                if (JaxrsEntitySerializer.runRequestFilters(providers.getPreMatchingRequestFilters(), requestContext)) {
                    return serializeResponse(requestContext, requestContext.getAbortedResponse(), null, null);
                }
            }
            catch (Throwable t) {
                return serializeResponse(requestContext, mapOrRethrow(t), null, null);
            }

            URI effectiveUri = requestContext.getUriInfo().getRequestUri();
            String matchPath = stripBasePath(effectiveUri.getRawPath() == null ? "/" : effectiveUri.getRawPath());
            RouteMatch routeMatch = router.match(
                    requestContext.getMethod(),
                    matchPath,
                    headers.getMediaType(),
                    headers.getAcceptableMediaTypes(),
                    requestContext.hasEntity());

            if (!(routeMatch instanceof Matched matched)) {
                return serializeResponse(requestContext, JaxrsEntitySerializer.toRouteErrorResponse(routeMatch), null, null);
            }

            ResourceMethodInvoker invoker = matched.invoker();
            requestContext.setMatchedInvoker(invoker);
            requestContext.setUriInfo(new NettyUriInfo(
                    baseUri,
                    matchPath,
                    effectiveUri.getRawQuery(),
                    matched.pathParams(),
                    invoker.getPathTemplate().getTemplate(),
                    invoker.getResourceInstance()));

            try {
                if (JaxrsEntitySerializer.runRequestFilters(invoker.getRequestFilters(), requestContext)) {
                    return serializeResponse(requestContext, requestContext.getAbortedResponse(), invoker, matched.negotiatedMediaType());
                }
            }
            catch (Throwable t) {
                return serializeResponse(requestContext, mapOrRethrow(t), invoker, matched.negotiatedMediaType());
            }

            RequestCancellation cancellation = new RequestCancellation(cancellationFuture);
            Response response;
            try {
                response = JaxrsEntitySerializer.normalizeResult(invoke(invoker, requestContext, matched.pathParams(), cancellation));
            }
            catch (Throwable t) {
                response = mapOrRethrow(t);
            }
            return serializeResponse(requestContext, response, invoker, matched.negotiatedMediaType());
        }
        finally {
            cancellationFuture.complete(null);
            if (bodyBuf.refCnt() > 0 && bodyBuf != Unpooled.EMPTY_BUFFER) {
                bodyBuf.release();
            }
        }
    }

    private Object invoke(
            ResourceMethodInvoker invoker,
            NettyContainerRequestContext requestContext,
            Map<String, String> pathParams,
            RequestCancellation cancellation)
            throws Throwable
    {
        if (invoker.isSuspended()) {
            CompletableFuture<Object> asyncFuture = new CompletableFuture<>();
            NettyAsyncResponse asyncResponse = new NettyAsyncResponse(GlobalEventExecutor.INSTANCE, (result, failure) -> {
                if (failure != null) {
                    asyncFuture.completeExceptionally(failure);
                }
                else {
                    asyncFuture.complete(result);
                }
            });
            try {
                invoker.invoke(requestContext, pathParams, cancellation, asyncResponse);
            }
            catch (Throwable t) {
                if (asyncResponse.isSuspended()) {
                    asyncResponse.resume(t);
                }
                throw t;
            }
            try {
                return asyncFuture.get();
            }
            catch (ExecutionException e) {
                throw e.getCause();
            }
        }

        Object result = invoker.invoke(requestContext, pathParams, cancellation, null);
        if (invoker.isCompletionStageReturn() && result instanceof CompletionStage<?> stage) {
            try {
                return stage.toCompletableFuture().get();
            }
            catch (ExecutionException e) {
                throw e.getCause();
            }
        }
        return result;
    }

    private String stripBasePath(String rawPath)
    {
        if (!basePathPrefix.isEmpty() && rawPath.startsWith(basePathPrefix)) {
            String stripped = rawPath.substring(basePathPrefix.length());
            return stripped.isEmpty() ? "/" : stripped;
        }
        return rawPath;
    }

    private Response mapOrRethrow(Throwable throwable)
            throws Exception
    {
        Optional<Response> mapped = JaxrsEntitySerializer.findMappedExceptionResponse(providers, throwable);
        if (mapped.isPresent()) {
            return mapped.orElseThrow();
        }
        Throwable unwrapped = JaxrsEntitySerializer.unwrapCompletionException(throwable);
        if (unwrapped instanceof Exception e) {
            throw e;
        }
        if (unwrapped instanceof Error err) {
            throw err;
        }
        throw new RuntimeException(unwrapped);
    }

    private DispatchResult serializeResponse(
            NettyContainerRequestContext requestContext,
            Response response,
            ResourceMethodInvoker invoker,
            MediaType negotiatedMediaType)
            throws IOException
    {
        ByteArrayOutputStream baseStream = new ByteArrayOutputStream();
        PreparedResponse prepared = JaxrsEntitySerializer.prepareResponse(providers, requestContext, response, invoker, negotiatedMediaType, baseStream);

        int statusCode = prepared.responseContext().getStatus();
        boolean bodyless = "HEAD".equalsIgnoreCase(requestContext.getMethod()) || statusCode == 204 || statusCode == 304;
        byte[] bodyBytes = new byte[0];
        if (prepared.entity() != null) {
            JaxrsEntitySerializer.writeEntityThroughInterceptors(
                    providers,
                    prepared.entity(),
                    requestContext,
                    prepared.responseContext(),
                    invoker,
                    prepared.effectiveMediaType(),
                    prepared.entityStream(),
                    prepared.writerInterceptors(),
                    prepared.streamReplacedByFilter());
            if (!bodyless) {
                bodyBytes = baseStream.toByteArray();
            }
        }

        Map<String, List<String>> responseHeaders = new LinkedHashMap<>();
        for (Map.Entry<String, List<Object>> entry : prepared.responseContext().getHeaders().entrySet()) {
            List<String> values = new ArrayList<>(entry.getValue().size());
            for (Object val : entry.getValue()) {
                if (val != null) {
                    values.add(HeaderUtil.toHeaderString(val));
                }
            }
            if (!values.isEmpty()) {
                responseHeaders.put(entry.getKey(), values);
            }
        }
        return new DispatchResult(statusCode, responseHeaders, bodyBytes);
    }
}
