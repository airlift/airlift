package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;
import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;
import io.airlift.http.server.netty.ForwardedHeaders;
import io.airlift.http.server.netty.Http2ResponseWriter;
import io.airlift.http.server.netty.NettyHandlerConfig;
import io.airlift.http.server.netty.NettyHttpHandler;
import io.airlift.http.server.netty.NettyHttpRequest;
import io.airlift.http.server.netty.NettyHttpResponse;
import io.airlift.http.server.netty.NettyRequestChannelHandler;
import io.airlift.jaxrs.ByteBufferListEntity;
import io.airlift.jaxrs.RemoteAddress;
import io.airlift.jaxrs.RemoteAddressFeature;
import io.airlift.jaxrs.RequestCancellation;
import io.airlift.jaxrs.netty.JaxrsDispatchPipeline.PreMatchAborted;
import io.airlift.jaxrs.netty.JaxrsDispatchPipeline.PreMatchFailed;
import io.airlift.jaxrs.netty.JaxrsDispatchPipeline.PreMatchMatched;
import io.airlift.jaxrs.netty.JaxrsDispatchPipeline.PreMatchNotMatched;
import io.airlift.jaxrs.netty.JaxrsDispatchPipeline.PreMatchResult;
import io.airlift.jaxrs.netty.context.NettyAsyncResponse;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.airlift.jaxrs.netty.context.NettyHttpHeaders;
import io.airlift.jaxrs.netty.context.NettySecurityContext;
import io.airlift.jaxrs.netty.context.NettyUriInfo;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.Matched;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.NotFound;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.RouteMatch;
import io.airlift.jaxrs.netty.routing.ProviderRegistry;
import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker;
import io.airlift.log.Logger;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2StreamChannel;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.Principal;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static io.airlift.jaxrs.netty.JaxrsDispatchPipeline.findMappedExceptionWithContext;
import static io.airlift.jaxrs.netty.JaxrsDispatchPipeline.invokeResource;
import static io.airlift.jaxrs.netty.JaxrsDispatchPipeline.mapExceptionWithContext;
import static io.airlift.jaxrs.netty.JaxrsDispatchPipeline.runPostMatchFilters;
import static io.airlift.jaxrs.netty.JaxrsDispatchPipeline.runPreMatchAndRoute;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.internalServerErrorResponse;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.normalizeResult;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.toRouteErrorResponse;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.unwrapCompletionException;
import static io.airlift.jaxrs.netty.NettyJaxrsResponseWriter.isHttpResponseStatusOrBodyModified;
import static io.airlift.jaxrs.netty.NettyJaxrsResponseWriter.reportFailure;
import static java.util.Objects.requireNonNull;

@Sharable
public final class NettyJaxrsHandler
        extends NettyRequestChannelHandler
{
    private static final Logger log = Logger.get(NettyJaxrsHandler.class);
    private static final java.lang.annotation.Annotation[] EMPTY_ANNOTATIONS = new java.lang.annotation.Annotation[0];

    private final JaxrsRouter router;
    private final ProviderRegistry providers;
    private final DirectJaxrsInvoker directInvoker;
    private final NettyJaxrsResponseWriter responseWriter;

    record RequestState(
            ChannelHandlerContext ctx,
            FullHttpRequest request,
            HttpVersion protocolVersion,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            String acceptEncoding,
            RequestLogEntry requestLogEntry,
            Http2ResponseWriter h2Writer,
            ParsedRequestTarget target) {}

    @FunctionalInterface
    private interface HttpAction
    {
        void run(
                NettyHttpRequest req,
                NettyHttpResponse resp,
                AtomicReference<CompletableFuture<Void>> cancelFutureRef,
                AtomicBoolean headFallback,
                AtomicBoolean asyncHandled)
                throws Exception;
    }

    public NettyJaxrsHandler(JaxrsRouter router, NettyHandlerConfig config)
    {
        super(config);
        this.router = requireNonNull(router, "router is null");
        this.providers = router.getProviders();
        boolean hasCustomByteBufferListWriter = providers.findMessageBodyWriter(
                ByteBufferListEntity.class,
                ByteBufferListEntity.class,
                EMPTY_ANNOTATIONS,
                MediaType.APPLICATION_OCTET_STREAM_TYPE) != null;
        this.directInvoker = new DirectJaxrsInvoker(providers, HEADERS_FACTORY, showStackTrace);
        this.responseWriter = new NettyJaxrsResponseWriter(this, providers, HEADERS_FACTORY, hasCustomByteBufferListWriter, directInvoker);
        this.directInvoker.attachResponseWriter(responseWriter);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request)
    {
        dispatchRequest(ctx, request, ctx.channel() instanceof Http2StreamChannel);
    }

    @Override
    protected void handleDecodedRequest(ChannelHandlerContext ctx, FullHttpRequest request, boolean http2, Http2ResponseWriter h2Writer)
    {
        handleRequest(ctx, request, http2, h2Writer);
    }

    @Override
    public void handleDirectHttp2Request(ChannelHandlerContext ctx, FullHttpRequest request, Http2ResponseWriter h2Writer)
    {
        handleRequest(ctx, request, true, h2Writer);
    }

    private void handleRequest(ChannelHandlerContext ctx, FullHttpRequest request, boolean http2, Http2ResponseWriter h2Writer)
    {
        if (!tryBeginRequest(ctx)) {
            rejectDuringShutdown(ctx, request, http2, h2Writer);
            return;
        }
        ParsedRequestTarget target = parseRequestTarget(request.uri());
        RequestState state = new RequestState(
                ctx,
                request,
                request.protocolVersion(),
                http2 || HttpUtil.isKeepAlive(request),
                http2,
                HttpMethod.HEAD.equals(request.method()),
                (compressor != null && compressor.isAnyEnabled()) ? request.headers().get(HttpHeaderNames.ACCEPT_ENCODING) : null,
                requestLogger == null ? null : captureRequestMeta(ctx, request, http2),
                h2Writer,
                target);

        if (!request.decoderResult().isSuccess()) {
            releaseRequest(request);
            responseWriter.sendPlainError(state, HttpResponseStatus.BAD_REQUEST, "Malformed HTTP request", false, null, null);
            return;
        }

        if (processForwarded == ProcessForwardedMode.REJECT) {
            String offendingHeader = findForwardedHeader(request.headers());
            if (offendingHeader != null) {
                releaseRequest(request);
                responseWriter.sendPlainError(
                        state,
                        HttpResponseStatus.NOT_ACCEPTABLE,
                        "Server configuration does not allow processing of the " + offendingHeader + " header",
                        state.keepAlive(),
                        null,
                        null);
                return;
            }
        }
        else if (processForwarded == ProcessForwardedMode.IGNORE) {
            stripForwardedHeaders(request.headers());
        }

        String rawPath = target.rawPath();
        String rawQuery = target.rawQuery();

        if (NettyUriInfo.hasIllegalUriChars(rawPath) || (rawQuery != null && NettyUriInfo.hasIllegalUriChars(rawQuery))) {
            releaseRequest(request);
            responseWriter.sendPlainError(state, HttpResponseStatus.BAD_REQUEST, "Illegal character in request URI", state.keepAlive(), null, null);
            return;
        }

        if (!legacyUriCompliance && (hasDisallowedEncodedSlash(rawPath) || NettyHttpRequest.hasDisallowedPathSegments(rawPath))) {
            releaseRequest(request);
            responseWriter.sendPlainError(state, HttpResponseStatus.BAD_REQUEST, "Ambiguous URI path encoding", state.keepAlive(), null, null);
            return;
        }

        if (!filters.isEmpty()) {
            dispatchToExecutor(workerExecutor, state, () -> executeThroughFilters(state, rawPath, rawQuery));
            return;
        }

        if (router.isEmpty() && fallbackHandler.isPresent()) {
            dispatchToExecutor(workerExecutor, state, () -> executeFallbackHandler(state, rawPath, rawQuery));
            return;
        }

        try {
            if (providers.getPreMatchingRequestFilters().isEmpty()) {
                RouteMatch routeMatch = router.matchDirect(request.method().name(), rawPath, request.headers(), request.content().isReadable());
                if (routeMatch instanceof Matched matched) {
                    ResourceMethodInvoker invoker = matched.invoker();
                    if (directInvoker.canInvokeDirectly(invoker)) {
                        releaseRequest(request);
                        submit(invoker.isNonBlocking() ? null : workerExecutor,
                                () -> {
                                    markDispatched(state.requestLogEntry());
                                    directInvoker.invokeDirectly(state, matched);
                                },
                                () -> responseWriter.sendPlainError(state, HttpResponseStatus.SERVICE_UNAVAILABLE, "Service Unavailable", false, null, null));
                        return;
                    }
                    Executor targetExecutor = selectExecutor(invoker);
                    dispatchToExecutor(targetExecutor, state, () -> dispatchMatched(state, rawPath, rawQuery, matched));
                    return;
                }

                if (routeMatch instanceof NotFound && fallbackHandler.isPresent()) {
                    dispatchToExecutor(workerExecutor, state, () -> executeFallbackHandler(state, rawPath, rawQuery));
                    return;
                }

                Response routeResponse = toRouteErrorResponse(routeMatch);
                if (providers.getResponseFilters().isEmpty()) {
                    try {
                        directInvoker.writeDirectResponse(state, routeResponse, null, null, null);
                    }
                    finally {
                        releaseRequest(request);
                    }
                    return;
                }

                URI baseUri = resolveBaseUri(ctx, request, target);
                NettyContainerRequestContext requestContext = createRequestContext(state, baseUri, rawPath, rawQuery, Map.of(), null, null);
                dispatchToExecutor(workerExecutor, state, () -> {
                    try {
                        responseWriter.writeJaxrsResponse(state, requestContext, routeResponse, null, null, null);
                    }
                    finally {
                        releaseRequest(request);
                    }
                });
                return;
            }

            URI baseUri = resolveBaseUri(ctx, request, target);
            NettyContainerRequestContext requestContext = createRequestContext(state, baseUri, rawPath, rawQuery, Map.of(), null, null);
            dispatchToExecutor(workerExecutor, state, () -> runWithPreMatchingFilters(state, requestContext, rawPath, rawQuery));
        }
        catch (RuntimeException e) {
            releaseRequest(request);
            responseWriter.sendPlainError(state, HttpResponseStatus.BAD_REQUEST, "Bad Request", false, null, null);
        }
    }

    private Executor selectExecutor(ResourceMethodInvoker invoker)
    {
        if (invoker.isManagedAsync() && providers.getManagedAsyncExecutor() != null) {
            return providers.getManagedAsyncExecutor();
        }
        if (!invoker.isManagedAsync() && invoker.isNonBlocking() && !invoker.requiresHttpExchange()) {
            return null;
        }
        return workerExecutor;
    }

    private void dispatchToExecutor(Executor executor, RequestState state, Runnable action)
    {
        submit(executor,
                () -> {
                    markDispatched(state.requestLogEntry());
                    action.run();
                },
                () -> handleRejected(state.ctx(), state.request(), state.protocolVersion(), state.http2(), state.headRequest(), state.requestLogEntry(), state.h2Writer()));
    }

    private NettyContainerRequestContext createRequestContext(
            RequestState state,
            URI baseUri,
            String rawPath,
            String rawQuery,
            Map<String, String> pathParams,
            ResourceMethodInvoker invoker,
            Principal userPrincipal)
    {
        ForwardedHeaders forwarded = resolveForwarded(state.request());
        boolean effectiveSecure = forwarded.secure();
        NettyContainerRequestContext requestContext = new NettyContainerRequestContext(
                state.request().method().name(),
                new NettyUriInfo(
                        baseUri,
                        rawPath,
                        rawQuery,
                        pathParams,
                        invoker == null ? null : invoker.getPathTemplate().getTemplate(),
                        invoker == null ? null : invoker.getResourceInstance()),
                new NettyHttpHeaders(state.request().headers()),
                state.request().content(),
                new NettySecurityContext(effectiveSecure, userPrincipal));
        String remoteAddr = forwarded.remoteAddr();
        if (remoteAddr == null || remoteAddr.isEmpty()) {
            Channel socketChannel = state.ctx().channel() instanceof Http2StreamChannel
                    ? state.ctx().channel().parent()
                    : state.ctx().channel();
            if (socketChannel != null && socketChannel.remoteAddress() instanceof InetSocketAddress remote) {
                remoteAddr = remote.getAddress() != null ? remote.getAddress().getHostAddress() : remote.getHostString();
            }
        }
        requestContext.setProperty(
                RemoteAddressFeature.REMOTE_ADDRESS_ATTRIBUTE,
                (remoteAddr != null && !remoteAddr.isEmpty()) ? RemoteAddress.of(remoteAddr) : RemoteAddress.empty());
        if (invoker != null) {
            requestContext.setMatchedInvoker(invoker);
        }
        if (secure) {
            NettyHttpRequest.populateTlsAttributes(state.ctx(), requestContext::setProperty);
        }
        return requestContext;
    }

    private void dispatchMatched(RequestState state, String rawPath, String rawQuery, Matched matched)
    {
        NettyContainerRequestContext requestContext;
        try {
            URI baseUri = resolveBaseUri(state.ctx(), state.request(), state.target());
            requestContext = createRequestContext(state, baseUri, rawPath, rawQuery, matched.pathParams(), matched.invoker(), null);
        }
        catch (IllegalArgumentException e) {
            releaseRequest(state.request());
            responseWriter.sendPlainError(state, HttpResponseStatus.BAD_REQUEST, "Bad Request", false, null, null);
            return;
        }
        if (matched.invoker().requiresHttpExchange()) {
            executeMatchedWithHttpExchange(state, requestContext, rawPath, rawQuery, matched);
            return;
        }
        executeMatched(state, requestContext, matched, null, null);
    }

    private void executeMatchedWithHttpExchange(
            RequestState state,
            NettyContainerRequestContext requestContext,
            String rawPath,
            String rawQuery,
            Matched matched)
    {
        CompletableFuture<Void> cancelFuture = requestCancellationEnabled ? registerCancellation(state.ctx(), state.h2Writer()) : null;
        NettyHttpRequest httpRequest = createHttpRequest(state, rawPath, rawQuery, cancelFuture);
        NettyHttpResponse httpResponse = newHttpResponse(state);
        requestContext.setHttpRequest(httpRequest);
        requestContext.setHttpResponse(httpResponse);
        String remoteAddr = httpRequest.getRemoteAddr();
        requestContext.setProperty(
                RemoteAddressFeature.REMOTE_ADDRESS_ATTRIBUTE,
                (remoteAddr != null && !remoteAddr.isEmpty()) ? RemoteAddress.of(remoteAddr) : RemoteAddress.empty());
        try {
            executeMatched(state, requestContext, matched, httpResponse, cancelFuture);
        }
        finally {
            captureUser(state.requestLogEntry(), httpRequest.getUserPrincipal());
            httpResponse.release();
        }
    }

    private void executeThroughFilters(RequestState state, String rawPath, String rawQuery)
    {
        executeHttpPipeline(state, rawPath, rawQuery, (httpReq, httpResp, cancelFutureRef, headFallback, asyncHandled) -> {
            NettyHttpHandler.buildFilterChain(filters, (req, resp) -> executeJaxrsIntoHttpResponse(state, req, resp, cancelFutureRef, headFallback, asyncHandled))
                    .handle(httpReq, httpResp);
        });
    }

    private void executeFallbackHandler(RequestState state, String rawPath, String rawQuery)
    {
        executeHttpPipeline(state, rawPath, rawQuery, (httpReq, httpResp, _, _, _) -> fallbackHandler.orElseThrow().handle(httpReq, httpResp));
    }

    private void executeHttpPipeline(RequestState state, String rawPath, String rawQuery, HttpAction action)
    {
        CompletableFuture<Void> cancelFuture = requestCancellationEnabled ? registerCancellation(state.ctx(), state.h2Writer()) : null;
        AtomicReference<CompletableFuture<Void>> cancelFutureRef = new AtomicReference<>(cancelFuture);
        NettyHttpRequest httpRequest = createHttpRequest(state, rawPath, rawQuery, cancelFuture);
        NettyHttpResponse httpResponse = newHttpResponse(state);
        AtomicBoolean headFallback = new AtomicBoolean();
        AtomicBoolean asyncHandled = new AtomicBoolean();
        try {
            action.run(httpRequest, httpResponse, cancelFutureRef, headFallback, asyncHandled);
            captureUser(state.requestLogEntry(), httpRequest.getUserPrincipal());
            if (!asyncHandled.get()) {
                responseWriter.finishHttpResponse(
                        state,
                        httpResponse,
                        state.headRequest() || headFallback.get(),
                        responseWriter.cancellationSettlingWriteListener(state, cancelFutureRef.get()));
            }
        }
        catch (Throwable t) {
            captureUser(state.requestLogEntry(), httpRequest.getUserPrincipal());
            if (!asyncHandled.get()) {
                Consumer<Throwable> onWriteComplete = responseWriter.cancellationSettlingWriteListener(state, cancelFutureRef.get());
                if (httpResponse.isStreaming()) {
                    failStreamedResponse(httpResponse, t, state.requestLogEntry(), onWriteComplete);
                }
                else {
                    httpResponse.release();
                    directInvoker.writeDirectResponse(state, internalServerErrorResponse(t, showStackTrace, log), null, null, onWriteComplete);
                }
            }
        }
        finally {
            httpResponse.release();
            releaseRequest(state.request());
        }
    }

    private void executeJaxrsIntoHttpResponse(
            RequestState state,
            HttpRequest httpRequest,
            HttpResponse httpResponse,
            AtomicReference<CompletableFuture<Void>> cancelFutureRef,
            AtomicBoolean headFallback,
            AtomicBoolean asyncHandled)
            throws IOException
    {
        if (router.isEmpty() && fallbackHandler.isPresent()) {
            fallbackHandler.orElseThrow().handle(httpRequest, httpResponse);
            return;
        }

        String effectivePath = httpRequest.getRequestUri() == null ? "/" : httpRequest.getRequestUri();
        URI baseUri = resolveBaseUri(state.ctx(), state.request(), state.target());
        NettyHttpHeaders headers;
        ByteBuf bodyBuf;
        if (httpRequest instanceof NettyHttpRequest) {
            headers = new NettyHttpHeaders(state.request().headers());
            bodyBuf = state.request().content();
        }
        else {
            DefaultHttpHeaders copiedHeaders = new DefaultHttpHeaders();
            for (String headerName : httpRequest.getHeaderNames()) {
                for (String value : httpRequest.getHeaders(headerName)) {
                    copiedHeaders.add(headerName, value);
                }
            }
            headers = new NettyHttpHeaders(copiedHeaders);
            InputStream in = httpRequest.getInputStream();
            if (in != null) {
                byte[] bodyBytes = in.readAllBytes();
                bodyBuf = bodyBytes.length == 0 ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(bodyBytes);
            }
            else {
                bodyBuf = Unpooled.EMPTY_BUFFER;
            }
        }

        NettyContainerRequestContext requestContext = new NettyContainerRequestContext(
                httpRequest.getMethod(),
                new NettyUriInfo(baseUri, effectivePath, httpRequest.getQueryString(), Map.of(), null, null),
                headers,
                bodyBuf,
                new NettySecurityContext(httpRequest.isSecure(), httpRequest.getUserPrincipal()));
        requestContext.setHttpRequest(httpRequest);
        requestContext.setHttpResponse(httpResponse);
        String remoteAddr = httpRequest.getRemoteAddr();
        requestContext.setProperty(
                RemoteAddressFeature.REMOTE_ADDRESS_ATTRIBUTE,
                (remoteAddr != null && !remoteAddr.isEmpty()) ? RemoteAddress.of(remoteAddr) : RemoteAddress.empty());

        CompletableFuture<Void> cancellationFuture = cancelFutureRef.get();
        Object cancellationAttr = httpRequest.getAttribute(HttpRequest.REQUEST_CANCELLATION_ATTRIBUTE);
        if (cancellationAttr != null) {
            requestContext.setProperty(HttpRequest.REQUEST_CANCELLATION_ATTRIBUTE, cancellationAttr);
        }
        else if (cancellationFuture != null) {
            requestContext.setProperty(HttpRequest.REQUEST_CANCELLATION_ATTRIBUTE, cancellationFuture);
        }

        PreMatchResult preMatchResult = runPreMatchAndRoute(
                providers,
                router,
                requestContext,
                effectiveUri -> effectiveUri.getRawPath() == null ? "/" : effectiveUri.getRawPath());

        switch (preMatchResult) {
            case PreMatchAborted aborted -> {
                responseWriter.populateHttpResponseFromJaxrs(requestContext, aborted.response(), null, null, httpResponse);
                return;
            }
            case PreMatchFailed failed -> {
                responseWriter.populateHttpResponseFromJaxrs(
                        requestContext,
                        mapExceptionWithContext(providers, requestContext, failed.failure(), showStackTrace, log),
                        null,
                        null,
                        httpResponse);
                return;
            }
            case PreMatchNotMatched notMatched -> {
                if (notMatched.routeMatch() instanceof NotFound && fallbackHandler.isPresent()) {
                    fallbackHandler.orElseThrow().handle(httpRequest, httpResponse);
                    return;
                }
                responseWriter.populateHttpResponseFromJaxrs(requestContext, toRouteErrorResponse(notMatched.routeMatch()), null, null, httpResponse);
                return;
            }
            case PreMatchMatched matchedOutcome -> {
                Matched matched = matchedOutcome.matched();
                headFallback.set(matched.headFallback());
                ResourceMethodInvoker invoker = matched.invoker();

                Optional<Response> aborted;
                try {
                    aborted = runPostMatchFilters(providers, requestContext, invoker);
                }
                catch (Throwable t) {
                    responseWriter.populateHttpResponseFromJaxrs(
                            requestContext,
                            mapExceptionWithContext(providers, requestContext, t, showStackTrace, log),
                            invoker,
                            matched.negotiatedMediaType(),
                            httpResponse);
                    return;
                }
                if (aborted.isPresent()) {
                    responseWriter.populateHttpResponseFromJaxrs(
                            requestContext,
                            aborted.orElseThrow(),
                            invoker,
                            matched.negotiatedMediaType(),
                            httpResponse);
                    return;
                }

                boolean needsCancellation = invoker.requiresCancellation()
                        || invoker.isManagedAsync()
                        || invoker.isSuspended()
                        || invoker.isCompletionStageReturn();
                CompletableFuture<Void> effectiveCancelFuture = cancellationFuture;
                if (effectiveCancelFuture == null && needsCancellation) {
                    effectiveCancelFuture = registerCancellation(state.ctx(), state.h2Writer());
                    cancelFutureRef.set(effectiveCancelFuture);
                    requestContext.setProperty(HttpRequest.REQUEST_CANCELLATION_ATTRIBUTE, effectiveCancelFuture);
                }
                RequestCancellation cancellation = effectiveCancelFuture == null ? null : new RequestCancellation(effectiveCancelFuture, workerExecutor);

                if (invoker.isSuspended()) {
                    asyncHandled.set(true);
                    state.request().retain();
                    try {
                        invokeSuspended(state, requestContext, matched, cancellation, effectiveCancelFuture);
                    }
                    catch (Throwable t) {
                        asyncHandled.set(false);
                        releaseRequest(state.request());
                        throw t;
                    }
                    return;
                }

                if (invoker.isManagedAsync() && providers.getManagedAsyncExecutor() != null) {
                    asyncHandled.set(true);
                    state.request().retain();
                    CompletableFuture<Void> asyncCancelFuture = effectiveCancelFuture;
                    try {
                        providers.getManagedAsyncExecutor().execute(() -> {
                            boolean retainedForStage = false;
                            try {
                                Object result = invokeResource(providers, requestContext, invoker, matched.pathParams(), cancellation, null);
                                if (invoker.isCompletionStageReturn() && result instanceof CompletionStage<?> stage) {
                                    retainedForStage = true;
                                    attachCompletionStage(state, requestContext, matched, stage, asyncCancelFuture);
                                    return;
                                }
                                responseWriter.writeJaxrsResponse(
                                        state,
                                        requestContext,
                                        normalizeResult(result),
                                        invoker,
                                        matched.negotiatedMediaType(),
                                        responseWriter.cancellationSettlingWriteListener(state, asyncCancelFuture));
                            }
                            catch (Throwable t) {
                                responseWriter.writeJaxrsResponse(
                                        state,
                                        requestContext,
                                        mapExceptionWithContext(providers, requestContext, t, showStackTrace, log),
                                        invoker,
                                        matched.negotiatedMediaType(),
                                        responseWriter.cancellationSettlingWriteListener(state, asyncCancelFuture));
                            }
                            finally {
                                if (!retainedForStage) {
                                    releaseRequest(state.request());
                                }
                            }
                        });
                    }
                    catch (Throwable t) {
                        asyncHandled.set(false);
                        releaseRequest(state.request());
                        throw t;
                    }
                    return;
                }

                Object result;
                try {
                    result = invokeResource(providers, requestContext, invoker, matched.pathParams(), cancellation, null);
                }
                catch (Throwable t) {
                    responseWriter.populateHttpResponseFromJaxrs(
                            requestContext,
                            mapExceptionWithContext(providers, requestContext, t, showStackTrace, log),
                            invoker,
                            matched.negotiatedMediaType(),
                            httpResponse);
                    return;
                }

                if (invoker.isCompletionStageReturn() && result instanceof CompletionStage<?> stage) {
                    asyncHandled.set(true);
                    state.request().retain();
                    attachCompletionStage(state, requestContext, matched, stage, effectiveCancelFuture);
                    return;
                }

                if (result == null && isHttpResponseStatusOrBodyModified(httpResponse)) {
                    return;
                }

                responseWriter.populateHttpResponseFromJaxrs(requestContext, normalizeResult(result), invoker, matched.negotiatedMediaType(), httpResponse);
            }
        }
    }

    private void runWithPreMatchingFilters(
            RequestState state,
            NettyContainerRequestContext requestContext,
            String originalPath,
            String originalQuery)
    {
        PreMatchResult preMatchResult = runPreMatchAndRoute(
                providers,
                router,
                requestContext,
                effectiveUri -> effectiveUri.getRawPath() == null ? "/" : effectiveUri.getRawPath());

        switch (preMatchResult) {
            case PreMatchAborted aborted -> {
                try {
                    responseWriter.writeJaxrsResponse(state, requestContext, aborted.response(), null, null, null);
                }
                finally {
                    releaseRequest(state.request());
                }
            }
            case PreMatchFailed failed -> {
                try {
                    responseWriter.writeJaxrsResponse(
                            state,
                            requestContext,
                            mapExceptionWithContext(providers, requestContext, failed.failure(), showStackTrace, log),
                            null,
                            null,
                            null);
                }
                finally {
                    releaseRequest(state.request());
                }
            }
            case PreMatchNotMatched notMatched -> {
                if (notMatched.routeMatch() instanceof NotFound && fallbackHandler.isPresent()) {
                    executeFallbackHandler(state, originalPath, originalQuery);
                    return;
                }
                try {
                    responseWriter.writeJaxrsResponse(state, requestContext, toRouteErrorResponse(notMatched.routeMatch()), null, null, null);
                }
                finally {
                    releaseRequest(state.request());
                }
            }
            case PreMatchMatched matchedOutcome -> {
                Matched matched = matchedOutcome.matched();
                Executor targetExecutor = (matched.invoker().isManagedAsync() && providers.getManagedAsyncExecutor() != null)
                        ? providers.getManagedAsyncExecutor()
                        : null;
                submit(targetExecutor,
                        () -> {
                            if (matched.invoker().requiresHttpExchange()) {
                                executeMatchedWithHttpExchange(state, requestContext, matchedOutcome.matchPath(), matchedOutcome.effectiveUri().getRawQuery(), matched);
                            }
                            else {
                                executeMatched(state, requestContext, matched, null, null);
                            }
                        },
                        () -> handleRejected(state.ctx(), state.request(), state.protocolVersion(), state.http2(), state.headRequest(), state.requestLogEntry(), state.h2Writer()));
            }
        }
    }

    private void executeMatched(
            RequestState state,
            NettyContainerRequestContext requestContext,
            Matched matched,
            NettyHttpResponse httpResponse,
            CompletableFuture<Void> existingCancelFuture)
    {
        ResourceMethodInvoker invoker = matched.invoker();
        CompletableFuture<Void> cancellationFuture = existingCancelFuture != null
                ? existingCancelFuture
                : ((requestCancellationEnabled || invoker.requiresCancellation() || invoker.isManagedAsync() || invoker.isSuspended() || invoker.isCompletionStageReturn())
                           ? registerCancellation(state.ctx(), state.h2Writer())
                           : null);
        if (cancellationFuture != null) {
            requestContext.setProperty(HttpRequest.REQUEST_CANCELLATION_ATTRIBUTE, cancellationFuture);
        }
        RequestCancellation cancellation = cancellationFuture == null ? null : new RequestCancellation(cancellationFuture, workerExecutor);
        Consumer<Throwable> onWriteComplete = responseWriter.cancellationSettlingWriteListener(state, cancellationFuture);
        boolean asyncTransferred = false;
        try {
            Optional<Response> aborted = runPostMatchFilters(providers, requestContext, invoker);
            if (aborted.isPresent()) {
                responseWriter.writeJaxrsResponse(state, requestContext, aborted.orElseThrow(), invoker, matched.negotiatedMediaType(), onWriteComplete);
                return;
            }
            if (invoker.isSuspended()) {
                asyncTransferred = true;
                invokeSuspended(state, requestContext, matched, cancellation, cancellationFuture);
                return;
            }
            Object result = invokeResource(providers, requestContext, invoker, matched.pathParams(), cancellation, null);
            if (invoker.isCompletionStageReturn() && result instanceof CompletionStage<?> stage) {
                asyncTransferred = true;
                attachCompletionStage(state, requestContext, matched, stage, cancellationFuture);
                return;
            }
            if (result == null && httpResponse != null && httpResponse.isStatusOrBodyModified()) {
                responseWriter.finishHttpResponse(state, httpResponse, state.headRequest() || matched.headFallback(), onWriteComplete);
                return;
            }
            responseWriter.writeJaxrsResponse(state, requestContext, normalizeResult(result), invoker, matched.negotiatedMediaType(), onWriteComplete);
        }
        catch (Throwable t) {
            if (httpResponse != null && httpResponse.isStreaming()) {
                failStreamedResponse(httpResponse, t, state.requestLogEntry(), onWriteComplete);
            }
            else {
                responseWriter.writeJaxrsResponse(
                        state,
                        requestContext,
                        mapExceptionWithContext(providers, requestContext, t, showStackTrace, log),
                        invoker,
                        matched.negotiatedMediaType(),
                        onWriteComplete);
            }
        }
        finally {
            if (!asyncTransferred) {
                releaseRequest(state.request());
            }
        }
    }

    private void invokeSuspended(
            RequestState state,
            NettyContainerRequestContext requestContext,
            Matched matched,
            RequestCancellation cancellation,
            CompletableFuture<Void> cancellationFuture)
    {
        AtomicBoolean ownershipClaimed = registerAsyncCancellation(state, cancellationFuture);
        NettyAsyncResponse asyncResponse = new NettyAsyncResponse(
                state.ctx().executor(),
                workerExecutor,
                (result, failure, transportCompleted) -> {
                    if (!ownershipClaimed.compareAndSet(false, true)) {
                        transportCompleted.accept(new IOException("Client disconnected before async response resumed"));
                        return;
                    }
                    try {
                        Response response;
                        Throwable unmappedFailure = null;
                        if (failure != null) {
                            Optional<Response> mapped = findMappedExceptionWithContext(providers, requestContext, failure);
                            if (mapped.isPresent()) {
                                response = mapped.orElseThrow();
                            }
                            else {
                                unmappedFailure = unwrapCompletionException(failure);
                                response = internalServerErrorResponse(unmappedFailure, showStackTrace, log);
                            }
                        }
                        else {
                            response = normalizeResult(result);
                        }
                        Throwable callbackError = unmappedFailure;
                        responseWriter.writeJaxrsResponse(state, requestContext, response, matched.invoker(), matched.negotiatedMediaType(), writeError -> {
                            settleCancellation(state.ctx(), state.h2Writer(), cancellationFuture, writeError);
                            transportCompleted.accept(writeError != null ? writeError : callbackError);
                        });
                    }
                    finally {
                        releaseRequest(state.request());
                    }
                });
        state.request().retain();
        try {
            invokeResource(providers, requestContext, matched.invoker(), matched.pathParams(), cancellation, asyncResponse);
        }
        catch (Throwable t) {
            if (asyncResponse.isSuspended()) {
                asyncResponse.resume(t);
            }
        }
        finally {
            releaseRequest(state.request());
        }
    }

    private void attachCompletionStage(
            RequestState state,
            NettyContainerRequestContext requestContext,
            Matched matched,
            CompletionStage<?> stage,
            CompletableFuture<Void> cancellationFuture)
    {
        AtomicBoolean ownershipClaimed = registerAsyncCancellation(state, cancellationFuture);
        stage.whenComplete((asyncValue, failure) -> {
            if (!ownershipClaimed.compareAndSet(false, true)) {
                return;
            }
            try {
                Response response = failure != null
                        ? mapExceptionWithContext(providers, requestContext, unwrapCompletionException(failure), showStackTrace, log)
                        : normalizeResult(asyncValue);
                responseWriter.writeJaxrsResponse(
                        state,
                        requestContext,
                        response,
                        matched.invoker(),
                        matched.negotiatedMediaType(),
                        responseWriter.cancellationSettlingWriteListener(state, cancellationFuture));
            }
            catch (Throwable t) {
                log.error(t, "Unhandled error completing async JAX-RS response");
                responseWriter.sendPlainError(
                        state,
                        HttpResponseStatus.INTERNAL_SERVER_ERROR,
                        "Internal Server Error",
                        state.keepAlive(),
                        null,
                        reportFailure(responseWriter.cancellationSettlingWriteListener(state, cancellationFuture), t));
            }
            finally {
                releaseRequest(state.request());
            }
        });
    }

    private AtomicBoolean registerAsyncCancellation(RequestState state, CompletableFuture<Void> cancellationFuture)
    {
        AtomicBoolean ownershipClaimed = new AtomicBoolean();
        if (cancellationFuture != null) {
            cancellationFuture.whenComplete((_, _) -> {
                if (cancellationFuture.isCancelled() && ownershipClaimed.compareAndSet(false, true)) {
                    releaseRequest(state.request());
                    endRequest();
                }
            });
        }
        return ownershipClaimed;
    }

    private NettyHttpRequest createHttpRequest(RequestState state, String rawPath, String rawQuery, CompletableFuture<Void> cancelFuture)
    {
        return new NettyHttpRequest(state.ctx(), state.request(), rawPath, rawQuery, secure, state.http2(), cancelFuture, processForwarded);
    }

    NettyHttpResponse newHttpResponse(RequestState state)
    {
        return new NettyHttpResponse(
                state.ctx(),
                state.h2Writer(),
                state.protocolVersion(),
                state.keepAlive(),
                state.http2(),
                state.headRequest(),
                outputBufferSize,
                compressor,
                state.acceptEncoding());
    }

    void recordUser(RequestLogEntry requestLogEntry, Principal principal)
    {
        captureUser(requestLogEntry, principal);
    }

    void completeStreamedResponse(NettyHttpResponse httpResponse, RequestLogEntry requestLogEntry, Consumer<Throwable> onWriteComplete)
    {
        finishStreamedResponse(httpResponse, requestLogEntry, onWriteComplete);
    }

    void failStreamedResponse(NettyHttpResponse httpResponse, Throwable cause, RequestLogEntry requestLogEntry, Consumer<Throwable> onWriteComplete)
    {
        abortStreamedResponse(httpResponse, cause, requestLogEntry, onWriteComplete);
    }

    void emitResponse(RequestState state, FullHttpResponse response, Consumer<Throwable> onWriteComplete)
    {
        finishAndWriteResponse(state.ctx(), response, state.keepAlive(), state.http2(), state.headRequest(), state.acceptEncoding(), state.requestLogEntry(), state.h2Writer(), onWriteComplete);
    }

    void emitHttp2Response(RequestState state, HttpResponseStatus status, Http2Headers headers, ByteBuf content, Consumer<Throwable> onWriteComplete)
    {
        finishAndWriteHttp2Response(state.ctx(), status, headers, content, state.headRequest(), state.acceptEncoding(), state.requestLogEntry(), state.h2Writer(), onWriteComplete);
    }

    void emitPlainError(RequestState state, HttpResponseStatus status, String message, boolean keepAlive, String acceptEncoding, Consumer<Throwable> onWriteComplete)
    {
        sendPlainError(state.ctx(), state.protocolVersion(), status, message, keepAlive, state.http2(), state.headRequest(), acceptEncoding, state.requestLogEntry(), state.h2Writer(), onWriteComplete);
    }

    void settleRequestCancellation(RequestState state, CompletableFuture<Void> cancelFuture, Throwable writeError)
    {
        settleCancellation(state.ctx(), state.h2Writer(), cancelFuture, writeError);
    }

    private static void releaseRequest(FullHttpRequest request)
    {
        if (request.refCnt() > 0) {
            request.release();
        }
    }
}
