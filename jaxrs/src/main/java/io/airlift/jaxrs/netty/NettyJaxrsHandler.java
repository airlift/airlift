package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;
import io.airlift.http.server.netty.NettyHandlerConfig;
import io.airlift.http.server.netty.NettyRequestChannelHandler;
import io.airlift.http.server.netty.servlet.NettyFilterChain;
import io.airlift.http.server.netty.servlet.NettyHttpServletRequest;
import io.airlift.http.server.netty.servlet.NettyHttpServletResponse;
import io.airlift.jaxrs.netty.JaxrsEntitySerializer.PreparedResponse;
import io.airlift.jaxrs.netty.context.NettyAsyncResponse;
import io.airlift.jaxrs.netty.context.NettyContainerRequestContext;
import io.airlift.jaxrs.netty.context.NettyContainerResponseContext;
import io.airlift.jaxrs.netty.context.NettyHttpHeaders;
import io.airlift.jaxrs.netty.context.NettySecurityContext;
import io.airlift.jaxrs.netty.context.NettyUriInfo;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.Matched;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.NotFound;
import io.airlift.jaxrs.netty.routing.JaxrsRouter.RouteMatch;
import io.airlift.jaxrs.netty.routing.ProviderRegistry;
import io.airlift.jaxrs.netty.routing.ResourceMethodInvoker;
import io.airlift.jaxrs.netty.runtime.HeaderUtil;
import io.airlift.log.Logger;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2StreamChannel;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.ServletResponseWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.findMappedExceptionResponse;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.internalServerErrorResponse;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.mapException;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.normalizeResult;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.prepareResponse;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.resolveMediaType;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.runRequestFilters;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.toRouteErrorResponse;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.unwrapCompletionException;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.writeBuiltInEntity;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.writeEntityThroughInterceptors;
import static io.airlift.jaxrs.netty.JaxrsEntitySerializer.writeJsonEntity;
import static java.util.Objects.requireNonNull;

@Sharable
public final class NettyJaxrsHandler
        extends NettyRequestChannelHandler
{
    private static final Logger log = Logger.get(NettyJaxrsHandler.class);

    private final JaxrsRouter router;
    private final ProviderRegistry providers;

    private record RequestState(
            ChannelHandlerContext ctx,
            FullHttpRequest request,
            HttpVersion protocolVersion,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            String acceptEncoding,
            RequestLogEntry meta) {}

    @FunctionalInterface
    private interface ServletAction
    {
        boolean run(NettyHttpServletRequest req, NettyHttpServletResponse resp, CompletableFuture<Void> cancelFuture, AtomicBoolean headFallback)
                throws Exception;
    }

    public NettyJaxrsHandler(JaxrsRouter router, NettyHandlerConfig config)
    {
        super(config);
        this.router = requireNonNull(router, "router is null");
        this.providers = router.getProviders();
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request)
    {
        boolean http2 = ctx.channel() instanceof Http2StreamChannel;
        if (!tryBeginRequest()) {
            rejectDuringShutdown(ctx, request, http2);
            return;
        }
        RequestState state = new RequestState(
                ctx,
                request,
                request.protocolVersion(),
                http2 || HttpUtil.isKeepAlive(request),
                http2,
                HttpMethod.HEAD.equals(request.method()),
                (compressor != null && compressor.isAnyEnabled()) ? request.headers().get(HttpHeaderNames.ACCEPT_ENCODING) : null,
                requestLogger == null ? null : captureRequestMeta(ctx, request, http2));

        if (!request.decoderResult().isSuccess()) {
            releaseRequest(request);
            sendPlainError(state, HttpResponseStatus.BAD_REQUEST, "Malformed HTTP request", false, null, null);
            return;
        }

        if (processForwarded == ProcessForwardedMode.REJECT) {
            String offendingHeader = findForwardedHeader(request.headers());
            if (offendingHeader != null) {
                releaseRequest(request);
                sendPlainError(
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

        ParsedRequestTarget target = parseRequestTarget(request.uri());
        String rawPath = target.rawPath();
        String rawQuery = target.rawQuery();

        if (!legacyUriCompliance && hasDisallowedEncodedSlash(rawPath)) {
            releaseRequest(request);
            sendPlainError(state, HttpResponseStatus.BAD_REQUEST, "Ambiguous URI path encoding", state.keepAlive(), null, null);
            return;
        }

        if (!servletFilters.isEmpty()) {
            dispatchToExecutor(workerExecutor, state, () -> executeThroughServletFilters(state, rawPath, rawQuery));
            return;
        }

        if (router.isEmpty() && fallbackServlet.isPresent()) {
            dispatchToExecutor(workerExecutor, state, () -> executeFallbackServlet(state, rawPath, rawQuery));
            return;
        }

        try {
            if (providers.getPreMatchingRequestFilters().isEmpty()) {
                RouteMatch routeMatch = router.matchFast(request.method().name(), rawPath, request.headers(), request.content().isReadable());
                if (routeMatch instanceof Matched matched) {
                    ResourceMethodInvoker invoker = matched.invoker();
                    if (canUseUltraFastPath(invoker)) {
                        releaseRequest(request);
                        submit(invoker.isNonBlocking() ? null : workerExecutor,
                                () -> {
                                    markDispatched(state.meta());
                                    executeUltraFast(state, matched);
                                },
                                () -> sendPlainError(state, HttpResponseStatus.SERVICE_UNAVAILABLE, "Service Unavailable", false, null, null));
                        return;
                    }
                    Executor targetExecutor = (invoker.isManagedAsync() && providers.getManagedAsyncExecutor() != null)
                            ? providers.getManagedAsyncExecutor()
                            : ((!invoker.isManagedAsync() && invoker.isNonBlocking() && !invoker.requiresServlet()) ? null : workerExecutor);
                    dispatchToExecutor(targetExecutor, state, () -> dispatchMatched(state, rawPath, rawQuery, matched));
                    return;
                }

                if (routeMatch instanceof NotFound && fallbackServlet.isPresent()) {
                    dispatchToExecutor(workerExecutor, state, () -> executeFallbackServlet(state, rawPath, rawQuery));
                    return;
                }

                Response routeResponse = toRouteErrorResponse(routeMatch);
                try {
                    if (providers.getResponseFilters().isEmpty()) {
                        writeResponseFast(state, routeResponse, null, null, null);
                    }
                    else {
                        NettyContainerRequestContext requestContext = createRequestContext(state, resolveBaseUri(ctx, request), rawPath, rawQuery, Map.of(), null);
                        writeJaxrsResponse(state, requestContext, routeResponse, null, null, null);
                    }
                }
                finally {
                    releaseRequest(request);
                }
                return;
            }

            URI baseUri = resolveBaseUri(ctx, request);
            NettyContainerRequestContext requestContext = createRequestContext(state, baseUri, rawPath, rawQuery, Map.of(), null);
            dispatchToExecutor(workerExecutor, state, () -> runWithPreMatchingFilters(state, requestContext, baseUri, rawPath, rawQuery));
        }
        catch (RuntimeException e) {
            releaseRequest(request);
            sendPlainError(state, HttpResponseStatus.BAD_REQUEST, "Bad Request", false, null, null);
        }
    }

    private void dispatchToExecutor(Executor executor, RequestState state, Runnable action)
    {
        submit(executor,
                () -> {
                    markDispatched(state.meta());
                    action.run();
                },
                () -> handleRejected(state.ctx(), state.request(), state.protocolVersion(), state.http2(), state.headRequest(), state.meta()));
    }

    private NettyContainerRequestContext createRequestContext(
            RequestState state,
            URI baseUri,
            String rawPath,
            String rawQuery,
            Map<String, String> pathParams,
            ResourceMethodInvoker invoker)
    {
        boolean effectiveSecure = resolveForwarded(state.request()).secure();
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
                new NettySecurityContext(effectiveSecure));
        if (invoker != null) {
            requestContext.setMatchedInvoker(invoker);
        }
        if (secure) {
            NettyHttpServletRequest.populateTlsAttributes(state.ctx(), requestContext::setProperty);
        }
        return requestContext;
    }

    private void dispatchMatched(RequestState state, String rawPath, String rawQuery, Matched matched)
    {
        NettyContainerRequestContext requestContext;
        try {
            URI baseUri = resolveBaseUri(state.ctx(), state.request());
            requestContext = createRequestContext(state, baseUri, rawPath, rawQuery, matched.pathParams(), matched.invoker());
        }
        catch (IllegalArgumentException e) {
            releaseRequest(state.request());
            sendPlainError(state, HttpResponseStatus.BAD_REQUEST, "Bad Request", false, null, null);
            return;
        }
        if (matched.invoker().requiresServlet()) {
            executeMatchedWithServlet(state, requestContext, rawPath, rawQuery, matched);
            return;
        }
        executeMatched(state, requestContext, matched, null, null);
    }

    private void executeMatchedWithServlet(
            RequestState state,
            NettyContainerRequestContext requestContext,
            String rawPath,
            String rawQuery,
            Matched matched)
    {
        CompletableFuture<Void> cancelFuture = requestCancellationEnabled ? registerCancellation(state.ctx()) : null;
        NettyHttpServletRequest servletRequest = createServletRequest(state, rawPath, rawQuery, cancelFuture);
        NettyHttpServletResponse servletResponse = createServletResponse(state);
        requestContext.setServletRequest(servletRequest);
        requestContext.setServletResponse(servletResponse);
        try {
            executeMatched(state, requestContext, matched, servletResponse, cancelFuture);
        }
        finally {
            captureUser(state.meta(), servletRequest.getUserPrincipal());
            servletResponse.release();
        }
    }

    private void executeThroughServletFilters(RequestState state, String rawPath, String rawQuery)
    {
        executeServletPipeline(state, rawPath, rawQuery, (servletReq, servletResp, cancelFuture, headFallback) -> {
            AtomicBoolean asyncHandled = new AtomicBoolean();
            NettyFilterChain chain = new NettyFilterChain(servletFilters, (req, resp) -> {
                if (executeJaxrsIntoServletResponse(state, (HttpServletRequest) req, (HttpServletResponse) resp, cancelFuture, headFallback)) {
                    asyncHandled.set(true);
                }
            });
            chain.doFilter(servletReq, servletResp);
            return asyncHandled.get();
        });
    }

    private void executeFallbackServlet(RequestState state, String rawPath, String rawQuery)
    {
        executeServletPipeline(state, rawPath, rawQuery, (servletReq, servletResp, _, _) -> {
            fallbackServlet.orElseThrow().service(servletReq, servletResp);
            return false;
        });
    }

    private void executeServletPipeline(RequestState state, String rawPath, String rawQuery, ServletAction action)
    {
        CompletableFuture<Void> cancelFuture = requestCancellationEnabled ? registerCancellation(state.ctx()) : null;
        NettyHttpServletRequest servletRequest = createServletRequest(state, rawPath, rawQuery, cancelFuture);
        NettyHttpServletResponse servletResponse = createServletResponse(state);
        AtomicBoolean headFallback = new AtomicBoolean();
        boolean asyncHandled = false;
        try {
            asyncHandled = action.run(servletRequest, servletResponse, cancelFuture, headFallback);
            captureUser(state.meta(), servletRequest.getUserPrincipal());
            if (!asyncHandled) {
                finishServletResponse(state, servletResponse, state.headRequest() || headFallback.get(), settleCancel(state, cancelFuture));
            }
        }
        catch (Throwable t) {
            captureUser(state.meta(), servletRequest.getUserPrincipal());
            if (!asyncHandled) {
                Consumer<Throwable> settle = settleCancel(state, cancelFuture);
                if (servletResponse.isStreamed()) {
                    finishStreamedResponse(servletResponse, state.meta(), settle);
                }
                else {
                    servletResponse.release();
                    writeResponseFast(state, internalServerErrorResponse(t, showStackTrace, log), null, null, settle);
                }
            }
        }
        finally {
            servletResponse.release();
            releaseRequest(state.request());
        }
    }

    private boolean executeJaxrsIntoServletResponse(
            RequestState state,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse,
            CompletableFuture<Void> cancellationFuture,
            AtomicBoolean headFallback)
            throws IOException, ServletException
    {
        if (router.isEmpty() && fallbackServlet.isPresent()) {
            fallbackServlet.orElseThrow().service(servletRequest, servletResponse);
            return false;
        }

        String effectivePath = servletRequest.getRequestURI() == null ? "/" : servletRequest.getRequestURI();
        URI baseUri = resolveBaseUri(state.ctx(), state.request());
        NettyHttpHeaders headers = new NettyHttpHeaders(state.request().headers());
        NettyContainerRequestContext requestContext = new NettyContainerRequestContext(
                servletRequest.getMethod(),
                new NettyUriInfo(baseUri, effectivePath, servletRequest.getQueryString(), Map.of(), null, null),
                headers,
                state.request().content(),
                new NettySecurityContext(servletRequest.isSecure()));
        requestContext.setServletRequest(servletRequest);
        requestContext.setServletResponse(servletResponse);
        Object cancellationAttr = servletRequest.getAttribute(NettyHttpServletRequest.REQUEST_CANCELLATION_ATTRIBUTE);
        if (cancellationAttr != null) {
            requestContext.setProperty(NettyHttpServletRequest.REQUEST_CANCELLATION_ATTRIBUTE, cancellationAttr);
        }
        else if (cancellationFuture != null) {
            requestContext.setProperty(NettyHttpServletRequest.REQUEST_CANCELLATION_ATTRIBUTE, cancellationFuture);
        }

        try {
            if (runRequestFilters(providers.getPreMatchingRequestFilters(), requestContext)) {
                populateServletResponseFromJaxrs(requestContext, requestContext.getAbortedResponse(), null, null, servletResponse);
                return false;
            }
        }
        catch (Throwable t) {
            populateServletResponseFromJaxrs(requestContext, mapException(providers, t, showStackTrace, log), null, null, servletResponse);
            return false;
        }

        URI effectiveUri = requestContext.getUriInfo().getRequestUri();
        String matchPath = effectiveUri.getRawPath() == null ? "/" : effectiveUri.getRawPath();
        RouteMatch routeMatch;
        try {
            routeMatch = router.match(
                    requestContext.getMethod(),
                    matchPath,
                    headers.getMediaType(),
                    headers.getAcceptableMediaTypes(),
                    requestContext.hasEntity());
        }
        catch (IllegalArgumentException e) {
            servletResponse.sendError(HttpResponseStatus.BAD_REQUEST.code(), "Bad Request");
            return false;
        }

        if (!(routeMatch instanceof Matched matched)) {
            if (routeMatch instanceof NotFound && fallbackServlet.isPresent()) {
                fallbackServlet.orElseThrow().service(servletRequest, servletResponse);
                return false;
            }
            populateServletResponseFromJaxrs(requestContext, toRouteErrorResponse(routeMatch), null, null, servletResponse);
            return false;
        }

        headFallback.set(matched.headFallback());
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
            if (runRequestFilters(invoker.getRequestFilters(), requestContext)) {
                populateServletResponseFromJaxrs(requestContext, requestContext.getAbortedResponse(), invoker, matched.negotiatedMediaType(), servletResponse);
                return false;
            }
        }
        catch (Throwable t) {
            populateServletResponseFromJaxrs(requestContext, mapException(providers, t, showStackTrace, log), invoker, matched.negotiatedMediaType(), servletResponse);
            return false;
        }

        CompletableFuture<Void> effectiveCancelFuture = cancellationFuture != null ? cancellationFuture : registerCancellation(state.ctx());
        RequestCancellation cancellation = new RequestCancellation(effectiveCancelFuture);

        if (invoker.isSuspended()) {
            state.request().retain();
            invokeSuspended(state, requestContext, matched, cancellation, effectiveCancelFuture);
            return true;
        }

        if (invoker.isManagedAsync() && providers.getManagedAsyncExecutor() != null) {
            state.request().retain();
            try {
                providers.getManagedAsyncExecutor().execute(() -> {
                    boolean retainedForStage = false;
                    try {
                        Object result = invoker.invoke(requestContext, matched.pathParams(), cancellation, null);
                        if (invoker.isCompletionStageReturn() && result instanceof CompletionStage<?> stage) {
                            retainedForStage = true;
                            attachCompletionStage(state, requestContext, matched, stage, effectiveCancelFuture);
                            return;
                        }
                        writeJaxrsResponse(state, requestContext, normalizeResult(result), invoker, matched.negotiatedMediaType(), settleCancel(state, effectiveCancelFuture));
                    }
                    catch (Throwable t) {
                        writeJaxrsResponse(state, requestContext, mapException(providers, t, showStackTrace, log), invoker, matched.negotiatedMediaType(), settleCancel(state, effectiveCancelFuture));
                    }
                    finally {
                        if (!retainedForStage) {
                            releaseRequest(state.request());
                        }
                    }
                });
            }
            catch (Throwable t) {
                releaseRequest(state.request());
                throw t;
            }
            return true;
        }

        Object result;
        try {
            result = invoker.invoke(requestContext, matched.pathParams(), cancellation, null);
        }
        catch (Throwable t) {
            populateServletResponseFromJaxrs(requestContext, mapException(providers, t, showStackTrace, log), invoker, matched.negotiatedMediaType(), servletResponse);
            return false;
        }

        if (invoker.isCompletionStageReturn() && result instanceof CompletionStage<?> stage) {
            state.request().retain();
            attachCompletionStage(state, requestContext, matched, stage, effectiveCancelFuture);
            return true;
        }

        if (result == null && isServletResponseModified(servletResponse)) {
            return false;
        }

        populateServletResponseFromJaxrs(requestContext, normalizeResult(result), invoker, matched.negotiatedMediaType(), servletResponse);
        return false;
    }

    private void populateServletResponseFromJaxrs(
            NettyContainerRequestContext requestContext,
            Response response,
            ResourceMethodInvoker invoker,
            MediaType negotiatedMediaType,
            HttpServletResponse servletResponse)
            throws IOException
    {
        OutputStream baseStream = servletResponse.getOutputStream();
        PreparedResponse prepared = prepareResponse(providers, requestContext, response, invoker, negotiatedMediaType, baseStream);
        NettyContainerResponseContext responseContext = prepared.responseContext();

        servletResponse.setStatus(responseContext.getStatus());
        copyHeadersToServletResponse(responseContext, servletResponse);

        if (prepared.entity() != null) {
            Runnable syncHeaders = prepared.writerInterceptors().isEmpty()
                    ? null
                    : () -> copyHeadersToServletResponse(responseContext, servletResponse);
            HeaderSyncOutputStream targetStream = new HeaderSyncOutputStream(prepared.entityStream(), syncHeaders);
            try {
                writeEntityThroughInterceptors(
                        providers,
                        prepared.entity(),
                        requestContext,
                        responseContext,
                        invoker,
                        prepared.effectiveMediaType(),
                        targetStream,
                        prepared.writerInterceptors(),
                        prepared.streamReplacedByFilter());
                if (syncHeaders != null && !servletResponse.isCommitted()) {
                    syncHeaders.run();
                }
            }
            catch (Throwable t) {
                log.debug(t, "Error writing response entity");
                if (targetStream.hasWrittenBytes() || servletResponse.isCommitted()) {
                    try {
                        targetStream.flush();
                    }
                    catch (IOException ignored) {
                    }
                    return;
                }
                if (t instanceof IOException ioe) {
                    throw ioe;
                }
                if (t instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException(t);
            }
        }
    }

    private boolean canUseUltraFastPath(ResourceMethodInvoker invoker)
    {
        return providers.getPreMatchingRequestFilters().isEmpty()
                && !invoker.hasMethodProviders()
                && providers.hasNoCustomWriters()
                && !invoker.requiresRequestContext()
                && !invoker.requiresCancellation()
                && !invoker.requiresServlet()
                && !invoker.isSuspended()
                && !invoker.isManagedAsync()
                && !invoker.isCompletionStageReturn();
    }

    private void executeUltraFast(RequestState state, Matched matched)
    {
        ResourceMethodInvoker invoker = matched.invoker();
        MediaType negotiated = matched.negotiatedMediaType();
        try {
            Object result = invoker.invoke(null, matched.pathParams(), null, null);
            if (result == null) {
                HttpHeaders headers = HEADERS_FACTORY.newHeaders();
                addConnectionHeader(headers, state);
                finishAndWrite(state, new DefaultFullHttpResponse(state.protocolVersion(), HttpResponseStatus.NO_CONTENT, Unpooled.EMPTY_BUFFER, headers, EmptyHttpHeaders.INSTANCE), null);
                return;
            }
            if (result instanceof Response response) {
                writeResponseFast(state, response, invoker, negotiated, null);
                return;
            }
            if ((result instanceof StreamingOutput || result instanceof InputStream) && !state.headRequest()) {
                writeResponseFast(state, Response.ok(result).build(), invoker, negotiated, null);
                return;
            }

            ByteBuf content = serializeFastEntity(state, invoker, result);
            int contentLength = content.readableBytes();
            if (state.headRequest()) {
                content.release();
                content = Unpooled.EMPTY_BUFFER;
            }
            MediaType effectiveType = resolveMediaType(null, invoker, negotiated, result);
            HttpHeaders headers = HEADERS_FACTORY.newHeaders();
            headers.set(HttpHeaderNames.CONTENT_TYPE, HeaderUtil.mediaTypeToString(effectiveType));
            headers.setInt(HttpHeaderNames.CONTENT_LENGTH, contentLength);
            addConnectionHeader(headers, state);
            finishAndWrite(state, new DefaultFullHttpResponse(state.protocolVersion(), HttpResponseStatus.OK, content, headers, EmptyHttpHeaders.INSTANCE), null);
        }
        catch (Throwable t) {
            writeResponseFast(state, mapException(providers, t, showStackTrace, log), invoker, negotiated, null);
        }
    }

    private ByteBuf serializeFastEntity(RequestState state, ResourceMethodInvoker invoker, Object entity)
            throws IOException
    {
        ByteBuf zeroCopy = toZeroCopyByteBuf(entity);
        if (zeroCopy != null) {
            return zeroCopy;
        }
        ByteBuf buffer = state.ctx().alloc().buffer(256);
        boolean success = false;
        try {
            try (OutputStream out = new ByteBufOutputStream(buffer)) {
                if (!writeBuiltInEntity(entity, out)) {
                    writeJsonEntity(providers, invoker, entity, out);
                }
            }
            success = true;
            return buffer;
        }
        finally {
            if (!success && buffer.refCnt() > 0) {
                buffer.release();
            }
        }
    }

    private void writeResponseFast(
            RequestState state,
            Response response,
            ResourceMethodInvoker invoker,
            MediaType negotiatedMediaType,
            Consumer<Throwable> onWriteComplete)
    {
        Object entity = response.getEntity();
        MediaType effectiveMediaType = resolveMediaType(response.getMediaType(), invoker, negotiatedMediaType, entity);

        if ((entity instanceof StreamingOutput || entity instanceof InputStream) && !state.headRequest()) {
            writeStreamingEntity(state, response.getStatus(), response.getMetadata(), effectiveMediaType, entity, onWriteComplete);
            return;
        }

        ByteBuf content = Unpooled.EMPTY_BUFFER;
        int contentLength = 0;
        if (entity != null) {
            try {
                ByteBuf serialized = serializeFastEntity(state, invoker, entity);
                contentLength = serialized.readableBytes();
                if (state.headRequest()) {
                    serialized.release();
                }
                else {
                    content = serialized;
                }
            }
            catch (Throwable t) {
                log.error(t, "Error serializing response entity");
                sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Error writing response", state.keepAlive(), null, onWriteComplete);
                return;
            }
        }

        HttpHeaders headers = buildNettyHeaders(response.getMetadata(), response.getStatus(), contentLength, state);
        if (effectiveMediaType != null
                && !headers.contains(HttpHeaderNames.CONTENT_TYPE)
                && JaxrsEntitySerializer.shouldEmitContentType(entity, state.headRequest(), response.getStatus(), invoker, negotiatedMediaType)) {
            headers.set(HttpHeaderNames.CONTENT_TYPE, HeaderUtil.mediaTypeToString(effectiveMediaType));
        }
        finishAndWrite(state, new DefaultFullHttpResponse(state.protocolVersion(), HttpResponseStatus.valueOf(response.getStatus()), content, headers, EmptyHttpHeaders.INSTANCE), onWriteComplete);
    }

    private void writeStreamingEntity(
            RequestState state,
            int statusCode,
            Map<String, List<Object>> metadata,
            MediaType effectiveMediaType,
            Object entity,
            Consumer<Throwable> onWriteComplete)
    {
        NettyHttpServletResponse streamResponse = createServletResponse(state);
        streamResponse.setStatus(statusCode);
        for (Map.Entry<String, List<Object>> entry : metadata.entrySet()) {
            for (Object val : entry.getValue()) {
                if (val != null) {
                    streamResponse.addHeader(entry.getKey(), HeaderUtil.toHeaderString(val));
                }
            }
        }
        if (effectiveMediaType != null && !streamResponse.containsHeader(HttpHeaderNames.CONTENT_TYPE.toString())) {
            streamResponse.setHeader(HttpHeaderNames.CONTENT_TYPE.toString(), HeaderUtil.mediaTypeToString(effectiveMediaType));
        }
        try {
            writeBuiltInEntity(entity, streamResponse.getOutputStream());
            finishServletResponse(state, streamResponse, state.headRequest(), onWriteComplete);
        }
        catch (Throwable t) {
            log.error(t, "Error streaming response entity");
            Consumer<Throwable> reportFailure = reportFailure(onWriteComplete, t);
            if (streamResponse.isStreamed()) {
                finishStreamedResponse(streamResponse, state.meta(), reportFailure);
            }
            else {
                streamResponse.release();
                sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Error writing response", state.keepAlive(), null, reportFailure);
            }
        }
        finally {
            streamResponse.release();
        }
    }

    private void runWithPreMatchingFilters(
            RequestState state,
            NettyContainerRequestContext requestContext,
            URI baseUri,
            String originalPath,
            String originalQuery)
    {
        try {
            if (runRequestFilters(providers.getPreMatchingRequestFilters(), requestContext)) {
                try {
                    writeJaxrsResponse(state, requestContext, requestContext.getAbortedResponse(), null, null, null);
                }
                finally {
                    releaseRequest(state.request());
                }
                return;
            }
        }
        catch (Throwable t) {
            try {
                writeJaxrsResponse(state, requestContext, mapException(providers, t, showStackTrace, log), null, null, null);
            }
            finally {
                releaseRequest(state.request());
            }
            return;
        }

        URI effectiveUri;
        String rawPath;
        RouteMatch routeMatch;
        try {
            effectiveUri = requestContext.getUriInfo().getRequestUri();
            rawPath = effectiveUri.getRawPath() == null ? "/" : effectiveUri.getRawPath();
            NettyHttpHeaders headers = requestContext.getNettyHttpHeaders();
            routeMatch = router.match(
                    requestContext.getMethod(),
                    rawPath,
                    headers.getMediaType(),
                    headers.getAcceptableMediaTypes(),
                    requestContext.hasEntity());
        }
        catch (RuntimeException e) {
            releaseRequest(state.request());
            sendPlainError(state, HttpResponseStatus.BAD_REQUEST, "Bad Request", false, null, null);
            return;
        }

        if (routeMatch instanceof Matched matched) {
            requestContext.setMatchedInvoker(matched.invoker());
            requestContext.setUriInfo(new NettyUriInfo(
                    baseUri,
                    rawPath,
                    effectiveUri.getRawQuery(),
                    matched.pathParams(),
                    matched.invoker().getPathTemplate().getTemplate(),
                    matched.invoker().getResourceInstance()));
            Executor targetExecutor = (matched.invoker().isManagedAsync() && providers.getManagedAsyncExecutor() != null)
                    ? providers.getManagedAsyncExecutor()
                    : null;
            submit(targetExecutor,
                    () -> {
                        if (matched.invoker().requiresServlet()) {
                            executeMatchedWithServlet(state, requestContext, rawPath, effectiveUri.getRawQuery(), matched);
                        }
                        else {
                            executeMatched(state, requestContext, matched, null, null);
                        }
                    },
                    () -> handleRejected(state.ctx(), state.request(), state.protocolVersion(), state.http2(), state.headRequest(), state.meta()));
        }
        else if (routeMatch instanceof NotFound && fallbackServlet.isPresent()) {
            executeFallbackServlet(state, originalPath, originalQuery);
        }
        else {
            try {
                writeJaxrsResponse(state, requestContext, toRouteErrorResponse(routeMatch), null, null, null);
            }
            finally {
                releaseRequest(state.request());
            }
        }
    }

    private void executeMatched(
            RequestState state,
            NettyContainerRequestContext requestContext,
            Matched matched,
            NettyHttpServletResponse servletResponse,
            CompletableFuture<Void> existingCancelFuture)
    {
        ResourceMethodInvoker invoker = matched.invoker();
        CompletableFuture<Void> cancellationFuture = existingCancelFuture != null
                ? existingCancelFuture
                : ((requestCancellationEnabled || invoker.requiresCancellation() || invoker.isManagedAsync() || invoker.isSuspended() || invoker.isCompletionStageReturn())
                           ? registerCancellation(state.ctx())
                           : null);
        if (cancellationFuture != null) {
            requestContext.setProperty(NettyHttpServletRequest.REQUEST_CANCELLATION_ATTRIBUTE, cancellationFuture);
        }
        RequestCancellation cancellation = cancellationFuture == null ? null : new RequestCancellation(cancellationFuture);
        Consumer<Throwable> settle = settleCancel(state, cancellationFuture);
        boolean asyncTransferred = false;
        try {
            if (runRequestFilters(invoker.getRequestFilters(), requestContext)) {
                writeJaxrsResponse(state, requestContext, requestContext.getAbortedResponse(), invoker, matched.negotiatedMediaType(), settle);
                return;
            }
            if (invoker.isSuspended()) {
                asyncTransferred = true;
                invokeSuspended(state, requestContext, matched, cancellation, cancellationFuture);
                return;
            }
            Object result = invoker.invoke(requestContext, matched.pathParams(), cancellation, null);
            if (invoker.isCompletionStageReturn() && result instanceof CompletionStage<?> stage) {
                asyncTransferred = true;
                attachCompletionStage(state, requestContext, matched, stage, cancellationFuture);
                return;
            }
            if (result == null && servletResponse != null && servletResponse.isModified()) {
                finishServletResponse(state, servletResponse, state.headRequest() || matched.headFallback(), settle);
                return;
            }
            writeJaxrsResponse(state, requestContext, normalizeResult(result), invoker, matched.negotiatedMediaType(), settle);
        }
        catch (Throwable t) {
            if (servletResponse != null && servletResponse.isStreamed()) {
                finishStreamedResponse(servletResponse, state.meta(), settle);
            }
            else {
                writeJaxrsResponse(state, requestContext, mapException(providers, t, showStackTrace, log), invoker, matched.negotiatedMediaType(), settle);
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
        NettyAsyncResponse asyncResponse = new NettyAsyncResponse(state.ctx().executor(), (result, failure, transportCompleted) -> {
            if (!ownershipClaimed.compareAndSet(false, true)) {
                transportCompleted.accept(new IOException("Client disconnected before async response resumed"));
                return;
            }
            try {
                Response response;
                Throwable unmappedFailure = null;
                if (failure != null) {
                    Optional<Response> mapped = findMappedExceptionResponse(providers, failure);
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
                writeJaxrsResponse(state, requestContext, response, matched.invoker(), matched.negotiatedMediaType(), writeError -> {
                    settleCancellation(state.ctx(), cancellationFuture, writeError);
                    transportCompleted.accept(writeError != null ? writeError : callbackError);
                });
            }
            finally {
                releaseRequest(state.request());
            }
        });
        try {
            matched.invoker().invoke(requestContext, matched.pathParams(), cancellation, asyncResponse);
        }
        catch (Throwable t) {
            if (asyncResponse.isSuspended()) {
                asyncResponse.resume(t);
            }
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
                        ? mapException(providers, unwrapCompletionException(failure), showStackTrace, log)
                        : normalizeResult(asyncValue);
                writeJaxrsResponse(state, requestContext, response, matched.invoker(), matched.negotiatedMediaType(), settleCancel(state, cancellationFuture));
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

    private void writeJaxrsResponse(
            RequestState state,
            NettyContainerRequestContext requestContext,
            Response response,
            ResourceMethodInvoker invoker,
            MediaType negotiatedMediaType,
            Consumer<Throwable> onWriteComplete)
    {
        if (requestContext.getSecurityContext() != null) {
            captureUser(state.meta(), requestContext.getSecurityContext().getUserPrincipal());
        }

        ByteBuf buffer = state.ctx().alloc().buffer(256);
        OutputStream baseStream = new ByteBufOutputStream(buffer);
        PreparedResponse prepared;
        try {
            prepared = prepareResponse(providers, requestContext, response, invoker, negotiatedMediaType, baseStream);
        }
        catch (Throwable t) {
            buffer.release();
            log.error(t, "Error executing ContainerResponseFilter");
            sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Internal Server Error", state.keepAlive(), null, reportFailure(onWriteComplete, t));
            return;
        }

        NettyContainerResponseContext responseContext = prepared.responseContext();
        Object entity = prepared.entity();

        if ((entity instanceof StreamingOutput || entity instanceof InputStream)
                && !prepared.streamReplacedByFilter()
                && prepared.writerInterceptors().isEmpty()
                && !state.headRequest()) {
            buffer.release();
            writeStreamingEntity(state, responseContext.getStatus(), responseContext.getHeaders(), prepared.effectiveMediaType(), entity, onWriteComplete);
            return;
        }

        ByteBuf content = Unpooled.EMPTY_BUFFER;
        int contentLength = 0;
        boolean bufferOwnedByResponse = false;

        if (entity != null) {
            try {
                boolean canZeroCopy = !prepared.streamReplacedByFilter()
                        && prepared.writerInterceptors().isEmpty()
                        && (entity instanceof ByteBufferListEntity || entity instanceof ByteBuffer)
                        && providers.findSpecificMessageBodyWriter(
                        entity.getClass(),
                        responseContext.getEntityType() != null ? responseContext.getEntityType() : entity.getClass(),
                        responseContext.getEntityAnnotations(),
                        prepared.effectiveMediaType() == null ? MediaType.APPLICATION_OCTET_STREAM_TYPE : prepared.effectiveMediaType()) == null;
                ByteBuf zeroCopy = canZeroCopy ? toZeroCopyByteBuf(entity) : null;
                if (zeroCopy != null) {
                    contentLength = zeroCopy.readableBytes();
                    if (state.headRequest()) {
                        zeroCopy.release();
                    }
                    else {
                        content = zeroCopy;
                    }
                }
                else {
                    writeEntityThroughInterceptors(
                            providers,
                            entity,
                            requestContext,
                            responseContext,
                            invoker,
                            prepared.effectiveMediaType(),
                            prepared.entityStream(),
                            prepared.writerInterceptors(),
                            prepared.streamReplacedByFilter());
                    contentLength = buffer.readableBytes();
                    if (!state.headRequest()) {
                        content = buffer;
                        bufferOwnedByResponse = true;
                    }
                }
            }
            catch (Throwable t) {
                log.error(t, "Error serializing response entity");
                if (buffer.readableBytes() > 0) {
                    contentLength = buffer.readableBytes();
                    if (!state.headRequest()) {
                        content = buffer;
                        bufferOwnedByResponse = true;
                    }
                }
                else {
                    if (buffer.refCnt() > 0) {
                        buffer.release();
                    }
                    sendPlainError(state, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Error writing response", state.keepAlive(), null, reportFailure(onWriteComplete, t));
                    return;
                }
            }
            finally {
                if (!bufferOwnedByResponse && buffer.refCnt() > 0) {
                    buffer.release();
                }
            }
        }
        else {
            buffer.release();
        }

        HttpHeaders headers = buildNettyHeaders(responseContext.getHeaders(), responseContext.getStatus(), contentLength, state);
        finishAndWrite(state, new DefaultFullHttpResponse(state.protocolVersion(), HttpResponseStatus.valueOf(responseContext.getStatus()), content, headers, EmptyHttpHeaders.INSTANCE), onWriteComplete);
    }

    private NettyHttpServletRequest createServletRequest(RequestState state, String rawPath, String rawQuery, CompletableFuture<Void> cancelFuture)
    {
        return new NettyHttpServletRequest(state.ctx(), state.request(), rawPath, rawQuery, secure, state.http2(), cancelFuture, processForwarded, servletContext);
    }

    private NettyHttpServletResponse createServletResponse(RequestState state)
    {
        return new NettyHttpServletResponse(state.ctx(), state.protocolVersion(), state.keepAlive(), state.http2(), state.headRequest(), outputBufferSize, maxResponseHeaderSize);
    }

    private void finishServletResponse(RequestState state, NettyHttpServletResponse servletResponse, boolean suppressBody, Consumer<Throwable> settle)
    {
        if (servletResponse.isStreamed()) {
            finishStreamedResponse(servletResponse, state.meta(), settle);
        }
        else {
            FullHttpResponse nettyResponse = servletResponse.toFullHttpResponse(state.protocolVersion(), state.keepAlive(), state.http2(), suppressBody);
            finishAndWrite(state, nettyResponse, settle);
        }
    }

    private void finishAndWrite(RequestState state, FullHttpResponse response, Consumer<Throwable> onWriteComplete)
    {
        finishAndWriteResponse(state.ctx(), response, state.keepAlive(), state.http2(), state.headRequest(), state.acceptEncoding(), state.meta(), onWriteComplete);
    }

    private void sendPlainError(RequestState state, HttpResponseStatus status, String message, boolean keepAlive, String acceptEncoding, Consumer<Throwable> onWriteComplete)
    {
        sendPlainError(state.ctx(), state.protocolVersion(), status, message, keepAlive, state.http2(), state.headRequest(), acceptEncoding, state.meta(), onWriteComplete);
    }

    private static Consumer<Throwable> settleCancel(RequestState state, CompletableFuture<Void> cancelFuture)
    {
        return err -> settleCancellation(state.ctx(), cancelFuture, err);
    }

    private static Consumer<Throwable> reportFailure(Consumer<Throwable> onWriteComplete, Throwable failure)
    {
        return onWriteComplete == null ? null : writeErr -> onWriteComplete.accept(writeErr != null ? writeErr : failure);
    }

    private static HttpHeaders buildNettyHeaders(Map<String, List<Object>> metadata, int statusCode, int contentLength, RequestState state)
    {
        HttpHeaders headers = HEADERS_FACTORY.newHeaders();
        for (Map.Entry<String, List<Object>> entry : metadata.entrySet()) {
            for (Object val : entry.getValue()) {
                if (val != null) {
                    headers.add(entry.getKey(), HeaderUtil.toHeaderString(val));
                }
            }
        }
        if (statusCode != 204 && statusCode != 304 && !headers.contains(HttpHeaderNames.CONTENT_LENGTH)) {
            headers.setInt(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        }
        addConnectionHeader(headers, state);
        return headers;
    }

    private static void addConnectionHeader(HttpHeaders headers, RequestState state)
    {
        if (!state.http2()) {
            headers.set(HttpHeaderNames.CONNECTION, state.keepAlive() ? HttpHeaderValues.KEEP_ALIVE : HttpHeaderValues.CLOSE);
        }
    }

    private static boolean isServletResponseModified(ServletResponse response)
    {
        if (response.isCommitted()) {
            return true;
        }
        ServletResponse current = response;
        while (current instanceof ServletResponseWrapper wrapper && !(current instanceof NettyHttpServletResponse)) {
            current = wrapper.getResponse();
        }
        return current instanceof NettyHttpServletResponse nettyResp && nettyResp.isModified();
    }

    private static void copyHeadersToServletResponse(NettyContainerResponseContext responseContext, HttpServletResponse servletResponse)
    {
        if (servletResponse.isCommitted()) {
            return;
        }
        for (Map.Entry<String, List<Object>> entry : responseContext.getHeaders().entrySet()) {
            boolean first = true;
            for (Object val : entry.getValue()) {
                if (val != null) {
                    String headerVal = HeaderUtil.toHeaderString(val);
                    if (first) {
                        servletResponse.setHeader(entry.getKey(), headerVal);
                        first = false;
                    }
                    else {
                        servletResponse.addHeader(entry.getKey(), headerVal);
                    }
                }
            }
        }
    }

    private static ByteBuf toZeroCopyByteBuf(Object entity)
    {
        if (entity instanceof ByteBufferListEntity bufferList) {
            List<ByteBuffer> buffers = bufferList.buffers();
            return buffers.isEmpty() ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(buffers.toArray(ByteBuffer[]::new));
        }
        if (entity instanceof ByteBuffer buffer) {
            return buffer.hasRemaining() ? Unpooled.wrappedBuffer(buffer) : Unpooled.EMPTY_BUFFER;
        }
        return null;
    }

    private static void releaseRequest(FullHttpRequest request)
    {
        if (request.refCnt() > 0) {
            request.release();
        }
    }

    private static final class HeaderSyncOutputStream
            extends OutputStream
    {
        private final OutputStream delegate;
        private final Runnable syncHeaders;
        private boolean synced;
        private boolean wroteBytes;

        HeaderSyncOutputStream(OutputStream delegate, Runnable syncHeaders)
        {
            this.delegate = delegate;
            this.syncHeaders = syncHeaders;
        }

        boolean hasWrittenBytes()
        {
            return wroteBytes;
        }

        private void ensureSynced()
        {
            if (!synced) {
                synced = true;
                if (syncHeaders != null) {
                    syncHeaders.run();
                }
            }
        }

        @Override
        public void write(int b)
                throws IOException
        {
            ensureSynced();
            wroteBytes = true;
            delegate.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len)
                throws IOException
        {
            ensureSynced();
            if (len > 0) {
                wroteBytes = true;
            }
            delegate.write(b, off, len);
        }

        @Override
        public void flush()
                throws IOException
        {
            ensureSynced();
            delegate.flush();
        }

        @Override
        public void close()
                throws IOException
        {
            ensureSynced();
            delegate.close();
        }
    }
}
