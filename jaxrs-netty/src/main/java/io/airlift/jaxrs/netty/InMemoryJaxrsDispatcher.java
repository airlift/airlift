package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpRequest;
import io.airlift.jaxrs.RequestCancellation;
import io.airlift.jaxrs.netty.JaxrsDispatchPipeline.PreMatchAborted;
import io.airlift.jaxrs.netty.JaxrsDispatchPipeline.PreMatchFailed;
import io.airlift.jaxrs.netty.JaxrsDispatchPipeline.PreMatchMatched;
import io.airlift.jaxrs.netty.JaxrsDispatchPipeline.PreMatchNotMatched;
import io.airlift.jaxrs.netty.JaxrsDispatchPipeline.PreMatchResult;
import io.airlift.jaxrs.netty.JaxrsEntitySerializer.PreparedResponse;
import io.airlift.jaxrs.netty.context.NettyAsyncResponse;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.airlift.jaxrs.netty.context.NettyHttpHeaders;
import io.airlift.jaxrs.netty.context.NettySecurityContext;
import io.airlift.jaxrs.netty.context.NettyUriInfo;
import io.airlift.jaxrs.netty.routing.JaxrsContextRegistry;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.Matched;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static io.airlift.jaxrs.netty.JaxrsDispatchPipeline.findMappedExceptionWithContext;
import static io.airlift.jaxrs.netty.JaxrsDispatchPipeline.invokeResource;
import static io.airlift.jaxrs.netty.JaxrsDispatchPipeline.runPostMatchFilters;
import static io.airlift.jaxrs.netty.JaxrsDispatchPipeline.runPreMatchAndRoute;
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
        boolean headRequest = "HEAD".equalsIgnoreCase(method);
        boolean secure = "https".equalsIgnoreCase(requestUri.getScheme());
        String rawPath = requestUri.getRawPath() == null ? "/" : requestUri.getRawPath();
        NettyHttpHeaders headers = new NettyHttpHeaders(nettyHeaders);
        NettyContainerRequestContext requestContext = new NettyContainerRequestContext(
                method,
                new NettyUriInfo(baseUri, stripBasePath(baseUri, rawPath), requestUri.getRawQuery(), Map.of(), null, null),
                headers,
                bodyBuf,
                new NettySecurityContext(secure));

        CompletableFuture<Void> cancellationFuture = new CompletableFuture<>();
        requestContext.setProperty(HttpRequest.REQUEST_CANCELLATION_ATTRIBUTE, cancellationFuture);
        AtomicReference<Consumer<Throwable>> asyncCompletion = new AtomicReference<>();

        try {
            PreMatchResult preMatchResult = runPreMatchAndRoute(
                    providers,
                    router,
                    requestContext,
                    effectiveUri -> stripBasePath(
                            requestContext.getUriInfo().getBaseUri(),
                            effectiveUri.getRawPath() == null ? "/" : effectiveUri.getRawPath()));

            return switch (preMatchResult) {
                case PreMatchAborted aborted -> serializeResponse(requestContext, aborted.response(), null, null, headRequest);
                case PreMatchFailed failed -> serializeResponse(requestContext, mapOrRethrow(requestContext, failed.failure()), null, null, headRequest);
                case PreMatchNotMatched notMatched -> serializeResponse(requestContext, JaxrsEntitySerializer.toRouteErrorResponse(notMatched.routeMatch()), null, null, headRequest);
                case PreMatchMatched matchedOutcome -> {
                    Matched matched = matchedOutcome.matched();
                    ResourceMethodInvoker invoker = matched.invoker();

                    Optional<Response> aborted;
                    try {
                        aborted = runPostMatchFilters(providers, requestContext, invoker);
                    }
                    catch (Throwable t) {
                        yield serializeResponse(requestContext, mapOrRethrow(requestContext, t), invoker, matched.negotiatedMediaType(), headRequest);
                    }
                    if (aborted.isPresent()) {
                        yield serializeResponse(requestContext, aborted.orElseThrow(), invoker, matched.negotiatedMediaType(), headRequest);
                    }

                    RequestCancellation cancellation = new RequestCancellation(cancellationFuture);
                    Response response;
                    try {
                        response = JaxrsEntitySerializer.normalizeResult(invoke(invoker, requestContext, matched.pathParams(), cancellation, asyncCompletion));
                    }
                    catch (Throwable t) {
                        response = mapOrRethrow(requestContext, t);
                    }
                    try {
                        DispatchResult result = serializeResponse(requestContext, response, invoker, matched.negotiatedMediaType(), headRequest);
                        notifyAsyncCompletion(asyncCompletion, null);
                        yield result;
                    }
                    catch (Throwable t) {
                        notifyAsyncCompletion(asyncCompletion, t);
                        throw t;
                    }
                }
            };
        }
        finally {
            cancellationFuture.complete(null);
            if (bodyBuf.refCnt() > 0 && bodyBuf != Unpooled.EMPTY_BUFFER) {
                bodyBuf.release();
            }
        }
    }

    private static void notifyAsyncCompletion(AtomicReference<Consumer<Throwable>> asyncCompletion, Throwable outcome)
    {
        Consumer<Throwable> callback = asyncCompletion.getAndSet(null);
        if (callback != null) {
            callback.accept(outcome);
        }
    }

    private Object invoke(
            ResourceMethodInvoker invoker,
            NettyContainerRequestContext requestContext,
            Map<String, String> pathParams,
            RequestCancellation cancellation,
            AtomicReference<Consumer<Throwable>> asyncCompletion)
            throws Throwable
    {
        if (invoker.isSuspended()) {
            CompletableFuture<Object> asyncFuture = new CompletableFuture<>();
            NettyAsyncResponse asyncResponse = new NettyAsyncResponse(GlobalEventExecutor.INSTANCE, (result, failure, transportCompleted) -> {
                asyncCompletion.set(transportCompleted);
                if (failure != null) {
                    asyncFuture.completeExceptionally(failure);
                }
                else {
                    asyncFuture.complete(result);
                }
            });
            try {
                invokeResource(providers, requestContext, invoker, pathParams, cancellation, asyncResponse);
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

        Object result = invokeResource(providers, requestContext, invoker, pathParams, cancellation, null);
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

    private String stripBasePath(URI effectiveBaseUri, String rawPath)
    {
        String prefix = basePathPrefix;
        if (!this.baseUri.equals(effectiveBaseUri)) {
            String rawBasePath = effectiveBaseUri.getRawPath();
            if (rawBasePath == null || rawBasePath.isEmpty() || "/".equals(rawBasePath)) {
                prefix = "";
            }
            else {
                prefix = rawBasePath.endsWith("/") ? rawBasePath.substring(0, rawBasePath.length() - 1) : rawBasePath;
            }
        }
        if (!prefix.isEmpty() && rawPath.startsWith(prefix)) {
            String stripped = rawPath.substring(prefix.length());
            return stripped.isEmpty() ? "/" : stripped;
        }
        return rawPath;
    }

    private Response mapOrRethrow(NettyContainerRequestContext requestContext, Throwable throwable)
            throws Exception
    {
        Optional<Response> mapped = findMappedExceptionWithContext(providers, requestContext, throwable);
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
            MediaType negotiatedMediaType,
            boolean headRequest)
            throws IOException
    {
        ByteArrayOutputStream baseStream = new ByteArrayOutputStream();
        try (JaxrsContextRegistry.Scope _ = JaxrsContextRegistry.push(requestContext, providers)) {
            PreparedResponse prepared = JaxrsEntitySerializer.prepareResponse(providers, requestContext, response, invoker, negotiatedMediaType, baseStream);

            int statusCode = prepared.responseContext().getStatus();
            boolean bodyless = headRequest || statusCode == 204 || statusCode == 304;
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
}
