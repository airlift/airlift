package io.airlift.http.server.netty;

import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;
import io.airlift.http.server.netty.NettyRequestLogger.RequestLogRecord;
import io.airlift.http.server.netty.servlet.NettyHttpServletResponse;
import io.airlift.log.Logger;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpHeadersFactory;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.util.AttributeKey;
import jakarta.servlet.Filter;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletContext;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static java.util.Objects.requireNonNull;

public abstract class NettyRequestChannelHandler
        extends SimpleChannelInboundHandler<FullHttpRequest>
{
    private static final Logger log = Logger.get(NettyRequestChannelHandler.class);
    private static final AttributeKey<Queue<CompletableFuture<Void>>> ACTIVE_CANCELLATIONS =
            AttributeKey.valueOf("airlift.activeCancellations");

    protected static final DefaultHttpHeadersFactory HEADERS_FACTORY = DefaultHttpHeadersFactory.headersFactory();

    protected final Executor workerExecutor;
    protected final boolean secure;
    protected final List<Filter> servletFilters;
    protected final Optional<Servlet> fallbackServlet;
    protected final ServletContext servletContext;
    protected final ProcessForwardedMode processForwarded;
    protected final boolean showStackTrace;
    protected final boolean legacyUriCompliance;
    protected final boolean requestCancellationEnabled;
    protected final int maxResponseHeaderSize;
    protected final int outputBufferSize;
    protected final NettyResponseCompressor compressor;
    protected final NettyRequestLogger requestLogger;

    private final AtomicInteger inFlightRequests = new AtomicInteger();
    private final Object inFlightLock = new Object();
    private volatile boolean shuttingDown;

    protected NettyRequestChannelHandler(NettyHandlerConfig config)
    {
        super(false); // manual ByteBuf release so async/worker dispatch stays zero-copy
        requireNonNull(config, "config is null");
        this.workerExecutor = config.workerExecutor();
        this.secure = config.secure();
        this.servletFilters = config.servletFilters();
        this.fallbackServlet = config.fallbackServlet();
        this.servletContext = config.servletContext();
        this.processForwarded = config.processForwarded();
        this.showStackTrace = config.showStackTrace();
        this.legacyUriCompliance = config.legacyUriCompliance();
        this.requestCancellationEnabled = config.requestCancellationEnabled();
        this.maxResponseHeaderSize = config.maxResponseHeaderSize();
        this.outputBufferSize = config.outputBufferSize();
        this.compressor = config.compressor();
        this.requestLogger = config.requestLogger();
    }

    public void beginShutdown()
    {
        shuttingDown = true;
    }

    protected boolean tryBeginRequest()
    {
        if (shuttingDown) {
            return false;
        }
        inFlightRequests.incrementAndGet();
        if (shuttingDown) {
            endRequest();
            return false;
        }
        return true;
    }

    protected void rejectDuringShutdown(ChannelHandlerContext ctx, FullHttpRequest request, boolean http2)
    {
        HttpVersion version = request.protocolVersion();
        boolean head = io.netty.handler.codec.http.HttpMethod.HEAD.equals(request.method());
        if (request.refCnt() > 0) {
            request.release();
        }
        if (!ctx.channel().isActive() || ctx.executor().isShuttingDown()) {
            return;
        }
        byte[] msg = "Server is shutting down".getBytes(StandardCharsets.UTF_8);
        ByteBuf buf = head ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(msg);
        HttpHeaders headers = HEADERS_FACTORY.newHeaders();
        headers.set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=UTF-8");
        headers.setInt(HttpHeaderNames.CONTENT_LENGTH, msg.length);
        headers.set(HttpHeaderNames.DATE, HttpDateFormatter.currentHttpDate());
        if (!http2) {
            headers.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        }
        FullHttpResponse response = new DefaultFullHttpResponse(version, HttpResponseStatus.SERVICE_UNAVAILABLE, buf, headers, EmptyHttpHeaders.INSTANCE);
        var future = ctx.writeAndFlush(response);
        if (!http2) {
            future.addListener(_ -> ctx.close());
        }
    }

    public void awaitInFlight(long deadlineNanos)
    {
        if (inFlightRequests.get() <= 0) {
            return;
        }
        synchronized (inFlightLock) {
            while (inFlightRequests.get() > 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    return;
                }
                long waitMillis = Math.max(1L, remainingNanos / 1_000_000L);
                try {
                    inFlightLock.wait(Math.min(waitMillis, 50L));
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    protected void endRequest()
    {
        if (inFlightRequests.decrementAndGet() <= 0) {
            synchronized (inFlightLock) {
                inFlightLock.notifyAll();
            }
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx)
            throws Exception
    {
        Queue<CompletableFuture<Void>> active = ctx.channel().attr(ACTIVE_CANCELLATIONS).getAndSet(null);
        if (active != null) {
            for (CompletableFuture<Void> future : active) {
                future.cancel(false);
            }
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause)
    {
        log.debug(cause, "Unhandled Netty channel exception");
        ctx.close();
    }

    protected void handleRejected(
            ChannelHandlerContext ctx,
            FullHttpRequest request,
            HttpVersion protocolVersion,
            boolean http2,
            boolean headRequest,
            RequestLogEntry meta)
    {
        if (request.refCnt() > 0) {
            request.release();
        }
        sendPlainError(ctx, protocolVersion, HttpResponseStatus.SERVICE_UNAVAILABLE, "Service Unavailable", false, http2, headRequest, null, meta, null);
    }

    protected static void submit(Executor executor, Runnable task, Runnable onRejected)
    {
        if (executor == null) {
            task.run();
            return;
        }
        try {
            executor.execute(task);
        }
        catch (RejectedExecutionException e) {
            onRejected.run();
        }
    }

    protected static void markDispatched(RequestLogEntry meta)
    {
        if (meta != null) {
            meta.markDispatched();
        }
    }

    protected static void captureUser(RequestLogEntry meta, Principal principal)
    {
        if (meta != null && principal != null) {
            meta.setUser(principal.getName());
        }
    }

    protected static CompletableFuture<Void> registerCancellation(ChannelHandlerContext ctx)
    {
        CompletableFuture<Void> future = new CompletableFuture<>();
        Queue<CompletableFuture<Void>> active = ctx.channel().attr(ACTIVE_CANCELLATIONS).get();
        if (active == null) {
            Queue<CompletableFuture<Void>> created = new ConcurrentLinkedQueue<>();
            active = ctx.channel().attr(ACTIVE_CANCELLATIONS).setIfAbsent(created);
            if (active == null) {
                active = created;
            }
        }
        active.add(future);
        if (!ctx.channel().isActive()) {
            future.cancel(false);
        }
        return future;
    }

    protected static void settleCancellation(ChannelHandlerContext ctx, CompletableFuture<Void> future, Throwable writeError)
    {
        if (future == null) {
            return;
        }
        if (writeError != null) {
            future.cancel(false);
        }
        else {
            future.complete(null);
        }
        Queue<CompletableFuture<Void>> active = ctx.channel().attr(ACTIVE_CANCELLATIONS).get();
        if (active != null) {
            active.removeIf(entry -> entry == future);
        }
    }

    protected void finishStreamedResponse(
            NettyHttpServletResponse servletResponse,
            RequestLogEntry meta,
            Consumer<Throwable> onWriteComplete)
    {
        AtomicBoolean settled = new AtomicBoolean();
        Consumer<Throwable> settle = writeError -> {
            if (settled.compareAndSet(false, true)) {
                if (meta != null && requestLogger != null) {
                    requestLogger.log(meta.toRecord(servletResponse.getStatus(), servletResponse.getStreamedBytes()));
                }
                if (onWriteComplete != null) {
                    onWriteComplete.accept(writeError);
                }
                endRequest();
            }
        };
        try {
            servletResponse.finishStream(settle);
        }
        catch (Exception e) {
            settle.accept(e);
        }
    }

    protected void finishAndWriteResponse(
            ChannelHandlerContext ctx,
            FullHttpResponse response,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            String acceptEncoding,
            RequestLogEntry meta,
            Consumer<Throwable> onWriteComplete)
    {
        finishAndWriteResponse(ctx, response, keepAlive, http2, headRequest, acceptEncoding, meta, true, onWriteComplete);
    }

    private void finishAndWriteResponse(
            ChannelHandlerContext ctx,
            FullHttpResponse response,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            String acceptEncoding,
            RequestLogEntry meta,
            boolean enforceHeaderLimit,
            Consumer<Throwable> onWriteComplete)
    {
        if (!response.headers().contains(HttpHeaderNames.DATE)) {
            response.headers().set(HttpHeaderNames.DATE, HttpDateFormatter.currentHttpDate());
        }

        if (maxResponseHeaderSize > 0 && estimateHeaderSize(response.headers()) > maxResponseHeaderSize) {
            response.release();
            if (http2 || !enforceHeaderLimit) {
                if (ctx.channel().isActive()) {
                    ctx.close();
                }
                if (onWriteComplete != null) {
                    onWriteComplete.accept(new IOException("Response headers too large"));
                }
                endRequest();
                return;
            }
            sendPlainErrorInternal(
                    ctx,
                    response.protocolVersion(),
                    HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    "Response headers too large",
                    false,
                    false,
                    headRequest,
                    null,
                    meta,
                    false,
                    onWriteComplete);
            return;
        }

        int code = response.status().code();
        boolean bodyless = headRequest || code == 204 || code == 304;
        FullHttpResponse finalResponse;
        if (bodyless) {
            if (response.content().readableBytes() > 0) {
                HttpHeaders hdrs = response.headers();
                if (headRequest && code != 204 && code != 304 && !hdrs.contains(HttpHeaderNames.CONTENT_LENGTH)) {
                    hdrs.setInt(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes());
                }
                finalResponse = new DefaultFullHttpResponse(
                        response.protocolVersion(),
                        response.status(),
                        Unpooled.EMPTY_BUFFER,
                        hdrs,
                        EmptyHttpHeaders.INSTANCE);
                response.release();
            }
            else {
                finalResponse = response;
            }
        }
        else {
            finalResponse = (compressor != null && acceptEncoding != null)
                    ? compressor.compressIfEligible(ctx.alloc(), acceptEncoding, response)
                    : response;
        }

        int statusCode = finalResponse.status().code();
        int bodyBytes = finalResponse.content().readableBytes();
        AtomicBoolean settled = new AtomicBoolean();
        Consumer<Throwable> settle = error -> {
            if (settled.compareAndSet(false, true)) {
                if (meta != null && requestLogger != null) {
                    requestLogger.log(meta.toRecord(statusCode, error == null ? bodyBytes : 0));
                }
                if (onWriteComplete != null) {
                    onWriteComplete.accept(error);
                }
                endRequest();
            }
        };

        writeAndFlush(ctx, finalResponse, keepAlive, http2, settle);
    }

    protected void sendPlainError(
            ChannelHandlerContext ctx,
            HttpVersion version,
            HttpResponseStatus status,
            String message,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            String acceptEncoding,
            RequestLogEntry meta,
            Consumer<Throwable> onWriteComplete)
    {
        sendPlainErrorInternal(ctx, version, status, message, keepAlive, http2, headRequest, acceptEncoding, meta, true, onWriteComplete);
    }

    private void sendPlainErrorInternal(
            ChannelHandlerContext ctx,
            HttpVersion version,
            HttpResponseStatus status,
            String message,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            String acceptEncoding,
            RequestLogEntry meta,
            boolean enforceHeaderLimit,
            Consumer<Throwable> onWriteComplete)
    {
        byte[] msgBytes = message.getBytes(StandardCharsets.UTF_8);
        ByteBuf buf = headRequest ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(msgBytes);
        HttpHeaders headers = HEADERS_FACTORY.newHeaders();
        headers.set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=UTF-8");
        headers.setInt(HttpHeaderNames.CONTENT_LENGTH, msgBytes.length);
        if (!http2) {
            headers.set(HttpHeaderNames.CONNECTION, keepAlive ? HttpHeaderValues.KEEP_ALIVE : HttpHeaderValues.CLOSE);
        }
        finishAndWriteResponse(
                ctx,
                new DefaultFullHttpResponse(version, status, buf, headers, EmptyHttpHeaders.INSTANCE),
                keepAlive,
                http2,
                headRequest,
                acceptEncoding,
                meta,
                enforceHeaderLimit,
                onWriteComplete);
    }

    protected void sendServletInternalError(
            ChannelHandlerContext ctx,
            HttpVersion version,
            Throwable throwable,
            boolean keepAlive,
            boolean http2,
            boolean headRequest,
            String acceptEncoding,
            RequestLogEntry meta,
            Consumer<Throwable> onWriteComplete)
    {
        log.error(throwable, "Unhandled exception while processing request");
        String body;
        if (showStackTrace) {
            StringWriter sw = new StringWriter();
            throwable.printStackTrace(new PrintWriter(sw));
            body = sw.toString();
        }
        else {
            body = "Internal Server Error";
        }
        sendPlainError(ctx, version, HttpResponseStatus.INTERNAL_SERVER_ERROR, body, keepAlive, http2, headRequest, acceptEncoding, meta, onWriteComplete);
    }

    private static void writeAndFlush(
            ChannelHandlerContext ctx,
            FullHttpResponse response,
            boolean keepAlive,
            boolean http2,
            Consumer<Throwable> onSettled)
    {
        if (!ctx.channel().isActive() || ctx.executor().isShuttingDown()) {
            response.release();
            onSettled.accept(new IOException("Channel inactive"));
            return;
        }
        Runnable performWrite = () -> {
            if (!ctx.channel().isActive()) {
                response.release();
                onSettled.accept(new IOException("Channel inactive"));
                return;
            }
            ctx.writeAndFlush(response).addListener(f -> {
                onSettled.accept(f.isSuccess() ? null : f.cause());
                if (!keepAlive && !http2) {
                    ctx.close();
                }
            });
        };
        if (ctx.executor().inEventLoop()) {
            performWrite.run();
        }
        else {
            try {
                ctx.executor().execute(performWrite);
            }
            catch (RejectedExecutionException e) {
                response.release();
                onSettled.accept(e);
            }
        }
    }

    protected static RequestLogEntry captureRequestMeta(ChannelHandlerContext ctx, FullHttpRequest request, boolean http2)
    {
        long nowNanos = System.nanoTime();
        long nowMillis = System.currentTimeMillis();
        InetSocketAddress remote = (InetSocketAddress) (ctx.channel() instanceof Http2StreamChannel
                ? ctx.channel().parent().remoteAddress()
                : ctx.channel().remoteAddress());
        String remoteAddr = remote != null && remote.getAddress() != null
                ? remote.getAddress().getHostAddress()
                : "unknown";
        String protocol = http2 ? "HTTP/2.0" : request.protocolVersion().text();
        return new RequestLogEntry(
                nowMillis,
                nowNanos,
                remoteAddr,
                request.method().name(),
                request.uri(),
                request.headers().get(HttpHeaderNames.USER_AGENT),
                request.content().readableBytes(),
                protocol);
    }

    protected static String findForwardedHeader(HttpHeaders headers)
    {
        for (String name : headers.names()) {
            if (isForwardedHeaderName(name)) {
                return name;
            }
        }
        return null;
    }

    protected static void stripForwardedHeaders(HttpHeaders headers)
    {
        List<String> toRemove = null;
        for (String name : headers.names()) {
            if (isForwardedHeaderName(name)) {
                if (toRemove == null) {
                    toRemove = new ArrayList<>(4);
                }
                toRemove.add(name);
            }
        }
        if (toRemove != null) {
            for (String name : toRemove) {
                headers.remove(name);
            }
        }
    }

    private static boolean isForwardedHeaderName(String name)
    {
        return "Forwarded".equalsIgnoreCase(name)
                || (name.length() > 12 && name.regionMatches(true, 0, "X-Forwarded-", 0, 12));
    }

    protected record ParsedRequestTarget(String rawPath, String rawQuery) {}

    protected static ParsedRequestTarget parseRequestTarget(String uri)
    {
        if (uri == null || uri.isEmpty()) {
            return new ParsedRequestTarget("/", null);
        }
        int pathStart = 0;
        if (uri.charAt(0) != '/' && !"*".equals(uri)) {
            int schemeEnd = uri.indexOf("://");
            if (schemeEnd > 0 && isValidScheme(uri, schemeEnd)) {
                int authorityStart = schemeEnd + 3;
                int slash = uri.indexOf('/', authorityStart);
                int question = uri.indexOf('?', authorityStart);
                if (slash >= 0 && (question < 0 || slash < question)) {
                    pathStart = slash;
                }
                else if (question >= 0) {
                    return new ParsedRequestTarget("/", uri.substring(question + 1));
                }
                else {
                    return new ParsedRequestTarget("/", null);
                }
            }
        }
        int queryIdx = uri.indexOf('?', pathStart);
        String rawPath = queryIdx >= 0 ? uri.substring(pathStart, queryIdx) : (pathStart == 0 ? uri : uri.substring(pathStart));
        String rawQuery = queryIdx >= 0 ? uri.substring(queryIdx + 1) : null;
        return new ParsedRequestTarget(rawPath, rawQuery);
    }

    private static boolean isValidScheme(String uri, int end)
    {
        char first = uri.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z'))) {
            return false;
        }
        for (int i = 1; i < end; i++) {
            char c = uri.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.')) {
                return false;
            }
        }
        return true;
    }

    protected static boolean hasDisallowedEncodedSlash(String rawPath)
    {
        int len = rawPath.length();
        for (int i = 0; i < len - 2; i++) {
            if (rawPath.charAt(i) == '%') {
                char h1 = Character.toLowerCase(rawPath.charAt(i + 1));
                char h2 = Character.toLowerCase(rawPath.charAt(i + 2));
                if ((h1 == '2' && h2 == 'f') || (h1 == '5' && h2 == 'c')) {
                    return true;
                }
            }
        }
        return false;
    }

    protected ForwardedHeaders resolveForwarded(FullHttpRequest request)
    {
        return ForwardedHeaders.resolve(request.headers(), secure, processForwarded);
    }

    protected URI resolveBaseUri(ChannelHandlerContext ctx, FullHttpRequest request)
    {
        ForwardedHeaders forwarded = resolveForwarded(request);
        String scheme = forwarded.scheme();
        String host = forwarded.host();
        if (host != null && !host.isBlank()) {
            return URI.create(scheme + "://" + host + "/");
        }
        InetSocketAddress local = (InetSocketAddress) (ctx.channel() instanceof Http2StreamChannel
                ? ctx.channel().parent().localAddress()
                : ctx.channel().localAddress());
        String localHost = local.getHostString();
        if (localHost.indexOf(':') >= 0 && !localHost.startsWith("[")) {
            localHost = "[" + localHost + "]";
        }
        return URI.create(scheme + "://" + localHost + ":" + local.getPort() + "/");
    }

    private static int estimateHeaderSize(HttpHeaders headers)
    {
        int size = 0;
        for (Map.Entry<String, String> entry : headers) {
            size += entry.getKey().length() + entry.getValue().length() + 4;
        }
        return size;
    }

    protected static final class RequestLogEntry
    {
        private final long timestampMillis;
        private final long beginNanoTime;
        private final String remoteAddr;
        private final String method;
        private final String requestUri;
        private final String userAgent;
        private final long contentBytesRead;
        private final String protocol;
        private volatile long dispatchNanoTime;
        private volatile String user;

        RequestLogEntry(
                long timestampMillis,
                long beginNanoTime,
                String remoteAddr,
                String method,
                String requestUri,
                String userAgent,
                long contentBytesRead,
                String protocol)
        {
            this.timestampMillis = timestampMillis;
            this.beginNanoTime = beginNanoTime;
            this.dispatchNanoTime = beginNanoTime;
            this.remoteAddr = remoteAddr;
            this.method = method;
            this.requestUri = requestUri;
            this.userAgent = userAgent;
            this.contentBytesRead = contentBytesRead;
            this.protocol = protocol;
        }

        void markDispatched()
        {
            this.dispatchNanoTime = System.nanoTime();
        }

        void setUser(String user)
        {
            this.user = user;
        }

        RequestLogRecord toRecord(int responseCode, long contentBytesWritten)
        {
            return new RequestLogRecord(
                    timestampMillis,
                    remoteAddr,
                    method,
                    requestUri,
                    user,
                    userAgent,
                    responseCode,
                    contentBytesRead,
                    contentBytesWritten,
                    beginNanoTime,
                    dispatchNanoTime,
                    protocol);
        }
    }
}
