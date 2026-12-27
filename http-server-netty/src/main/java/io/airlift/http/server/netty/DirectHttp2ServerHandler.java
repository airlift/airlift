package io.airlift.http.server.netty;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpHeadersFactory;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpHeadersFactory;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.AbstractHttp2ConnectionHandlerBuilder;
import io.netty.handler.codec.http2.DefaultHttp2Connection;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2ConnectionAdapter;
import io.netty.handler.codec.http2.Http2ConnectionDecoder;
import io.netty.handler.codec.http2.Http2ConnectionEncoder;
import io.netty.handler.codec.http2.Http2ConnectionHandler;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2EventAdapter;
import io.netty.handler.codec.http2.Http2Exception;
import io.netty.handler.codec.http2.Http2FrameListener;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.flush.FlushConsolidationHandler;
import io.netty.util.AsciiString;
import io.netty.util.collection.IntObjectHashMap;
import io.netty.util.concurrent.ScheduledFuture;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Direct connection-level HTTP/2 server handler that dispatches streams directly to
 * {@link NettyRequestChannelHandler} without per-request {@code Http2StreamChannel},
 * {@code Http2StreamFrameToHttpObjectCodec}, or {@code HttpObjectAggregator} allocations.
 */
public final class DirectHttp2ServerHandler
        extends Http2ConnectionHandler
{
    private static final int DEFAULT_INITIAL_WINDOW_SIZE = 65535;
    private static final AsciiString STATUS_100 = AsciiString.cached("100");
    private static final AsciiString STATUS_400 = AsciiString.cached("400");
    private static final AsciiString STATUS_413 = AsciiString.cached("413");
    private static final AsciiString CONTENT_TYPE_TEXT_PLAIN = AsciiString.cached("text/plain; charset=UTF-8");

    private final NettyRequestChannelHandler requestHandler;
    private final int maxContentLength;
    private final int initialSessionWindowSize;
    private final long streamIdleTimeoutNanos;
    private final int maxEventsPerSecond;
    private final ArrayDeque<Long> eventTimestamps = new ArrayDeque<>();
    private final IntObjectHashMap<PendingBodyRequest> pendingBodies = new IntObjectHashMap<>();
    private final IntObjectHashMap<CompletableFuture<Void>> streamCancellations = new IntObjectHashMap<>();
    private final IntObjectHashMap<StreamWriter> activeWriters = new IntObjectHashMap<>();
    private boolean sessionWindowApplied;

    private DirectHttp2ServerHandler(
            Http2ConnectionDecoder decoder,
            Http2ConnectionEncoder encoder,
            Http2Settings initialSettings,
            NettyRequestChannelHandler requestHandler,
            int maxContentLength,
            int initialSessionWindowSize,
            long streamIdleTimeoutMs,
            int maxEventsPerSecond)
    {
        super(decoder, encoder, initialSettings);
        this.requestHandler = requestHandler;
        this.maxContentLength = maxContentLength;
        this.initialSessionWindowSize = initialSessionWindowSize;
        this.streamIdleTimeoutNanos = streamIdleTimeoutMs > 0 ? TimeUnit.MILLISECONDS.toNanos(streamIdleTimeoutMs) : 0L;
        this.maxEventsPerSecond = maxEventsPerSecond;
        connection().addListener(new Http2ConnectionAdapter()
        {
            @Override
            public void onStreamClosed(Http2Stream stream)
            {
                cleanupStream(stream.id());
            }

            @Override
            public void onStreamRemoved(Http2Stream stream)
            {
                cleanupStream(stream.id());
            }
        });
    }

    private void cleanupStream(int streamId)
    {
        PendingBodyRequest pending = pendingBodies.remove(streamId);
        if (pending != null) {
            pending.release();
        }
        CompletableFuture<Void> cancelFuture = streamCancellations.remove(streamId);
        if (cancelFuture != null) {
            cancelFuture.cancel(false);
        }
        StreamWriter writer = activeWriters.remove(streamId);
        if (writer != null) {
            writer.markClosed();
        }
    }

    static DirectHttp2ServerHandler create(
            Http2Settings settings,
            NettyRequestChannelHandler requestHandler,
            int maxContentLength,
            int initialSessionWindowSize,
            long streamIdleTimeoutMs)
    {
        return create(settings, requestHandler, maxContentLength, initialSessionWindowSize, streamIdleTimeoutMs, 0);
    }

    static DirectHttp2ServerHandler create(
            Http2Settings settings,
            NettyRequestChannelHandler requestHandler,
            int maxContentLength,
            int initialSessionWindowSize,
            long streamIdleTimeoutMs,
            int maxEventsPerSecond)
    {
        return new Builder(settings, requestHandler, maxContentLength, initialSessionWindowSize, streamIdleTimeoutMs, maxEventsPerSecond).build();
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx)
            throws Exception
    {
        super.handlerAdded(ctx);
        if (ctx.channel().isActive()) {
            applySessionReceiveWindow(ctx);
        }
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx)
            throws Exception
    {
        super.channelActive(ctx);
        applySessionReceiveWindow(ctx);
    }

    private void applySessionReceiveWindow(ChannelHandlerContext ctx)
    {
        if (sessionWindowApplied) {
            return;
        }
        sessionWindowApplied = true;
        int delta = initialSessionWindowSize - DEFAULT_INITIAL_WINDOW_SIZE;
        if (delta > 0) {
            try {
                decoder().flowController().incrementWindowSize(connection().connectionStream(), delta);
                ctx.flush();
            }
            catch (Http2Exception e) {
                onError(ctx, false, e);
            }
        }
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt)
            throws Exception
    {
        if (evt instanceof HttpServerUpgradeHandler.UpgradeEvent upgradeEvent) {
            // Remove leftover HTTP/1.1 handlers downstream of the upgraded HTTP/2 codec
            for (String name : new String[] {"keepAlive", "aggregator", "httpHandler"}) {
                if (ctx.pipeline().get(name) != null) {
                    ctx.pipeline().remove(name);
                }
            }
            if (ctx.pipeline().get("h2-flush") == null) {
                ctx.pipeline().addBefore(ctx.name(), "h2-flush", new FlushConsolidationHandler(64, true));
            }
            FullHttpRequest upgradeRequest = upgradeEvent.upgradeRequest().retainedDuplicate();
            upgradeEvent.release();
            StreamWriter writer = new StreamWriter(ctx, 1);
            activeWriters.put(1, writer);
            requestHandler.handleDirectHttp2Request(ctx, upgradeRequest, writer);
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx)
            throws Exception
    {
        if (!pendingBodies.isEmpty()) {
            for (PendingBodyRequest pending : pendingBodies.values()) {
                pending.release();
            }
            pendingBodies.clear();
        }
        if (!streamCancellations.isEmpty()) {
            List<CompletableFuture<Void>> active = new ArrayList<>(streamCancellations.values());
            streamCancellations.clear();
            for (CompletableFuture<Void> future : active) {
                future.cancel(false);
            }
        }
        if (!activeWriters.isEmpty()) {
            List<StreamWriter> writers = new ArrayList<>(activeWriters.values());
            activeWriters.clear();
            for (StreamWriter writer : writers) {
                writer.markClosed();
            }
        }
        super.channelInactive(ctx);
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx)
            throws Exception
    {
        if (!activeWriters.isEmpty()) {
            for (StreamWriter writer : activeWriters.values()) {
                writer.updateFlowControlWritable();
            }
        }
        super.channelWritabilityChanged(ctx);
    }

    private Http2FrameListener createFrameListener()
    {
        return new Http2EventAdapter()
        {
            @Override
            public void onHeadersRead(
                    ChannelHandlerContext ctx,
                    int streamId,
                    Http2Headers headers,
                    int streamDependency,
                    short weight,
                    boolean exclusive,
                    int padding,
                    boolean endOfStream)
            {
                handleHeaders(ctx, streamId, headers, endOfStream);
            }

            @Override
            public void onHeadersRead(
                    ChannelHandlerContext ctx,
                    int streamId,
                    Http2Headers headers,
                    int padding,
                    boolean endOfStream)
            {
                handleHeaders(ctx, streamId, headers, endOfStream);
            }

            private void handleHeaders(ChannelHandlerContext ctx, int streamId, Http2Headers headers, boolean endOfStream)
            {
                // Trailing headers for an existing streaming request body
                PendingBodyRequest existing = pendingBodies.get(streamId);
                if (existing != null) {
                    if (endOfStream) {
                        pendingBodies.remove(streamId);
                        existing.cancelIdleTimer();
                        if (existing.rejected) {
                            existing.release();
                            return;
                        }
                        FullHttpRequest fullRequest = existing.toFullRequest();
                        StreamWriter writer = new StreamWriter(ctx, streamId);
                        activeWriters.put(streamId, writer);
                        requestHandler.handleDirectHttp2Request(ctx, fullRequest, writer);
                    }
                    return;
                }

                CharSequence methodSeq = headers.method();
                CharSequence pathSeq = headers.path();
                if (methodSeq == null || pathSeq == null) {
                    sendSimpleError(ctx, streamId, STATUS_400, "Bad Request");
                    return;
                }

                HttpMethod method = resolveHttpMethod(methodSeq);
                String path = pathSeq.toString();
                HttpHeaders httpHeaders = toHttpHeaders(headers);

                // Check Content-Length against maxContentLength early
                long declaredLength = parseContentLength(httpHeaders);
                if (declaredLength > maxContentLength) {
                    if (!endOfStream) {
                        pendingBodies.put(streamId, PendingBodyRequest.rejected());
                    }
                    sendSimpleError(ctx, streamId, STATUS_413, "Payload Too Large");
                    return;
                }

                if (endOfStream) {
                    FullHttpRequest fullRequest = new DefaultFullHttpRequest(
                            HttpVersion.HTTP_1_1,
                            method,
                            path,
                            Unpooled.EMPTY_BUFFER,
                            httpHeaders,
                            EmptyHttpHeaders.INSTANCE);
                    StreamWriter writer = new StreamWriter(ctx, streamId);
                    activeWriters.put(streamId, writer);
                    requestHandler.handleDirectHttp2Request(ctx, fullRequest, writer);
                    return;
                }

                // Handle Expect: 100-continue before body frames arrive
                String expect = httpHeaders.get(HttpHeaderNames.EXPECT);
                if (expect != null && expect.equalsIgnoreCase("100-continue")) {
                    Http2Headers continueHeaders = new DefaultHttp2Headers(false).status(STATUS_100);
                    encoder().writeHeaders(ctx, streamId, continueHeaders, 0, false, ctx.voidPromise());
                    ctx.flush();
                }

                PendingBodyRequest pending = new PendingBodyRequest(method, path, httpHeaders);
                pendingBodies.put(streamId, pending);
                if (streamIdleTimeoutNanos > 0) {
                    pending.lastActivityNanos = System.nanoTime();
                    scheduleStreamIdleCheck(ctx, streamId, pending, streamIdleTimeoutNanos);
                }
            }

            @Override
            public int onDataRead(ChannelHandlerContext ctx, int streamId, ByteBuf data, int padding, boolean endOfStream)
            {
                int processed = data.readableBytes() + padding;
                PendingBodyRequest pending = endOfStream ? pendingBodies.remove(streamId) : pendingBodies.get(streamId);
                if (pending == null) {
                    return processed;
                }
                if (endOfStream) {
                    pending.cancelIdleTimer();
                }
                else if (streamIdleTimeoutNanos > 0) {
                    pending.lastActivityNanos = System.nanoTime();
                }
                if (pending.rejected) {
                    if (endOfStream) {
                        pending.release();
                    }
                    return processed;
                }
                int readable = data.readableBytes();
                if (readable > 0) {
                    if (pending.readableBytes() + (long) readable > maxContentLength) {
                        pending.release();
                        pending.rejected = true;
                        if (!endOfStream) {
                            pendingBodies.put(streamId, pending);
                        }
                        sendSimpleError(ctx, streamId, STATUS_413, "Payload Too Large");
                        return processed;
                    }
                    pending.append(ctx.alloc(), data);
                }
                if (endOfStream) {
                    FullHttpRequest fullRequest = pending.toFullRequest();
                    StreamWriter writer = new StreamWriter(ctx, streamId);
                    activeWriters.put(streamId, writer);
                    requestHandler.handleDirectHttp2Request(ctx, fullRequest, writer);
                }
                return processed;
            }

            @Override
            public void onRstStreamRead(ChannelHandlerContext ctx, int streamId, long errorCode)
                    throws Http2Exception
            {
                cleanupStream(streamId);
                recordRateLimitedEvent();
            }

            @Override
            public void onWindowUpdateRead(ChannelHandlerContext ctx, int streamId, int windowSizeIncrement)
            {
                StreamWriter writer = activeWriters.get(streamId);
                if (writer != null) {
                    writer.updateFlowControlWritable();
                }
                else if (streamId == 0 && !activeWriters.isEmpty()) {
                    for (StreamWriter active : activeWriters.values()) {
                        active.updateFlowControlWritable();
                    }
                }
            }

            @Override
            public void onPingRead(ChannelHandlerContext ctx, long data)
                    throws Http2Exception
            {
                recordRateLimitedEvent();
            }

            @Override
            public void onPriorityRead(ChannelHandlerContext ctx, int streamId, int streamDependency, short weight, boolean exclusive)
                    throws Http2Exception
            {
                recordRateLimitedEvent();
            }

            @Override
            public void onUnknownFrame(ChannelHandlerContext ctx, byte frameType, int streamId, io.netty.handler.codec.http2.Http2Flags flags, ByteBuf payload)
                    throws Http2Exception
            {
                recordRateLimitedEvent();
            }
        };
    }

    private void recordRateLimitedEvent()
            throws Http2Exception
    {
        if (maxEventsPerSecond <= 0) {
            return;
        }
        long now = System.nanoTime();
        long cutoff = now - TimeUnit.SECONDS.toNanos(1);
        while (!eventTimestamps.isEmpty() && eventTimestamps.peekFirst() < cutoff) {
            eventTimestamps.pollFirst();
        }
        eventTimestamps.addLast(now);
        if (eventTimestamps.size() > maxEventsPerSecond) {
            throw Http2Exception.connectionError(Http2Error.ENHANCE_YOUR_CALM, "HTTP/2 event rate limit exceeded");
        }
    }

    private void scheduleStreamIdleCheck(ChannelHandlerContext ctx, int streamId, PendingBodyRequest pending, long delayNanos)
    {
        pending.idleTimeoutFuture = ctx.executor().schedule(() -> {
            if (pendingBodies.get(streamId) != pending) {
                return;
            }
            long remaining = streamIdleTimeoutNanos - (System.nanoTime() - pending.lastActivityNanos);
            if (remaining > 0) {
                scheduleStreamIdleCheck(ctx, streamId, pending, remaining);
                return;
            }
            pendingBodies.remove(streamId);
            pending.release();
            if (ctx.channel().isActive() && connection().stream(streamId) != null) {
                encoder().writeRstStream(ctx, streamId, Http2Error.CANCEL.code(), ctx.voidPromise());
                flushHttp2(ctx);
            }
        }, Math.max(1L, delayNanos), TimeUnit.NANOSECONDS);
    }

    private void flushHttp2(ChannelHandlerContext ctx)
    {
        flush(ctx);
    }

    private void sendSimpleError(ChannelHandlerContext ctx, int streamId, AsciiString status, String message)
    {
        byte[] bytes = message.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Http2Headers headers = new DefaultHttp2Headers(false)
                .status(status)
                .set(HttpHeaderNames.CONTENT_TYPE, CONTENT_TYPE_TEXT_PLAIN)
                .setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length)
                .set(HttpHeaderNames.DATE, HttpDateFormatter.currentHttpDate());
        encoder().writeHeaders(ctx, streamId, headers, 0, false, ctx.voidPromise());
        encoder().writeData(ctx, streamId, Unpooled.wrappedBuffer(bytes), 0, true, ctx.voidPromise());
        flushHttp2(ctx);
    }

    private static HttpMethod resolveHttpMethod(CharSequence methodSeq)
    {
        if (AsciiString.contentEquals(methodSeq, HttpMethod.GET.asciiName())) {
            return HttpMethod.GET;
        }
        if (AsciiString.contentEquals(methodSeq, HttpMethod.POST.asciiName())) {
            return HttpMethod.POST;
        }
        if (AsciiString.contentEquals(methodSeq, HttpMethod.PUT.asciiName())) {
            return HttpMethod.PUT;
        }
        if (AsciiString.contentEquals(methodSeq, HttpMethod.DELETE.asciiName())) {
            return HttpMethod.DELETE;
        }
        if (AsciiString.contentEquals(methodSeq, HttpMethod.HEAD.asciiName())) {
            return HttpMethod.HEAD;
        }
        if (AsciiString.contentEquals(methodSeq, HttpMethod.OPTIONS.asciiName())) {
            return HttpMethod.OPTIONS;
        }
        if (AsciiString.contentEquals(methodSeq, HttpMethod.PATCH.asciiName())) {
            return HttpMethod.PATCH;
        }
        return HttpMethod.valueOf(methodSeq.toString());
    }

    private static long parseContentLength(HttpHeaders headers)
    {
        String value = headers.get(HttpHeaderNames.CONTENT_LENGTH);
        if (value == null || value.isEmpty()) {
            return -1L;
        }
        try {
            return Long.parseLong(value.trim());
        }
        catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static Http2Headers toHttp2ResponseHeaders(HttpResponseStatus status, HttpHeaders httpHeaders)
    {
        DefaultHttp2Headers h2 = new DefaultHttp2Headers(false);
        h2.status(status.codeAsText());
        var it = httpHeaders.iteratorCharSequence();
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> entry = it.next();
            CharSequence rawName = entry.getKey();
            if (isConnectionSpecificHeader(rawName)) {
                continue;
            }
            CharSequence lowerName = toLowerCaseAscii(rawName);
            h2.add(lowerName, entry.getValue());
        }
        return h2;
    }

    public static boolean isConnectionSpecificHeader(CharSequence name)
    {
        return AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.CONNECTION)
                || AsciiString.contentEqualsIgnoreCase(name, "keep-alive")
                || AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.TRANSFER_ENCODING)
                || AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.UPGRADE)
                || AsciiString.contentEqualsIgnoreCase(name, "proxy-connection");
    }

    public static CharSequence toLowerCaseAscii(CharSequence name)
    {
        if (name instanceof AsciiString ascii) {
            return ascii.toLowerCase();
        }
        String str = name.toString();
        return switch (str) {
            case "Content-Type" -> HttpHeaderNames.CONTENT_TYPE;
            case "Content-Length" -> HttpHeaderNames.CONTENT_LENGTH;
            case "Cache-Control" -> HttpHeaderNames.CACHE_CONTROL;
            case "Content-Encoding" -> HttpHeaderNames.CONTENT_ENCODING;
            case "Vary" -> HttpHeaderNames.VARY;
            case "Location" -> HttpHeaderNames.LOCATION;
            case "ETag" -> HttpHeaderNames.ETAG;
            case "Date" -> HttpHeaderNames.DATE;
            default -> {
                for (int i = 0; i < str.length(); i++) {
                    char c = str.charAt(i);
                    if (c >= 'A' && c <= 'Z') {
                        yield str.toLowerCase(Locale.ROOT);
                    }
                }
                yield str;
            }
        };
    }

    private static final class PendingBodyRequest
    {
        private final HttpMethod method;
        private final String path;
        private final HttpHeaders headers;
        private ByteBuf singleChunk;
        private CompositeByteBuf composite;
        private boolean rejected;
        private long lastActivityNanos;
        private ScheduledFuture<?> idleTimeoutFuture;

        private PendingBodyRequest(HttpMethod method, String path, HttpHeaders headers)
        {
            this.method = method;
            this.path = path;
            this.headers = headers;
        }

        private static PendingBodyRequest rejected()
        {
            PendingBodyRequest req = new PendingBodyRequest(null, null, null);
            req.rejected = true;
            return req;
        }

        private int readableBytes()
        {
            if (composite != null) {
                return composite.readableBytes();
            }
            return singleChunk != null ? singleChunk.readableBytes() : 0;
        }

        private void append(ByteBufAllocator alloc, ByteBuf data)
        {
            ByteBuf retained = data.retainedSlice();
            if (composite != null) {
                composite.addComponent(true, retained);
                return;
            }
            if (singleChunk == null) {
                singleChunk = retained;
                return;
            }
            CompositeByteBuf comp = alloc.compositeBuffer(Integer.MAX_VALUE);
            comp.addComponents(true, singleChunk, retained);
            singleChunk = null;
            composite = comp;
        }

        private FullHttpRequest toFullRequest()
        {
            ByteBuf content;
            if (composite != null) {
                content = composite;
                composite = null;
            }
            else if (singleChunk != null) {
                content = singleChunk;
                singleChunk = null;
            }
            else {
                content = Unpooled.EMPTY_BUFFER;
            }
            return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, path, content, headers, EmptyHttpHeaders.INSTANCE);
        }

        private void cancelIdleTimer()
        {
            ScheduledFuture<?> future = idleTimeoutFuture;
            idleTimeoutFuture = null;
            if (future != null) {
                future.cancel(false);
            }
        }

        private void release()
        {
            cancelIdleTimer();
            if (composite != null && composite.refCnt() > 0) {
                composite.release();
            }
            composite = null;
            if (singleChunk != null && singleChunk.refCnt() > 0) {
                singleChunk.release();
            }
            singleChunk = null;
        }
    }

    private final class StreamWriter
            implements Http2ResponseWriter
    {
        private final ChannelHandlerContext parentCtx;
        private final int streamId;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Object writabilityLock = new Object();
        private volatile boolean flowControlWritable = true;

        private StreamWriter(ChannelHandlerContext parentCtx, int streamId)
        {
            this.parentCtx = parentCtx;
            this.streamId = streamId;
        }

        void markClosed()
        {
            closed.set(true);
            flowControlWritable = false;
            synchronized (writabilityLock) {
                writabilityLock.notifyAll();
            }
        }

        void updateFlowControlWritable()
        {
            boolean writable = computeFlowControlWritable();
            flowControlWritable = writable;
            if (writable) {
                synchronized (writabilityLock) {
                    writabilityLock.notifyAll();
                }
            }
        }

        @Override
        public void awaitWritable()
                throws IOException
        {
            if (parentCtx.executor().inEventLoop()) {
                return;
            }
            synchronized (writabilityLock) {
                while (!closed.get() && parentCtx.channel().isActive() && !flowControlWritable) {
                    try {
                        writabilityLock.wait(50L);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted waiting for HTTP/2 stream writability", e);
                    }
                }
            }
            if (closed.get() || !parentCtx.channel().isActive()) {
                throw new IOException("HTTP/2 stream closed or reset");
            }
        }

        private boolean computeFlowControlWritable()
        {
            if (!parentCtx.channel().isWritable()) {
                return false;
            }
            Http2Stream stream = connection().stream(streamId);
            return stream != null && encoder().flowController().isWritable(stream);
        }

        @Override
        public void writeFullResponse(FullHttpResponse response, Consumer<Throwable> onSettled)
        {
            if (!parentCtx.channel().isActive() || parentCtx.executor().isShuttingDown()) {
                response.release();
                onSettled.accept(new IOException("Channel inactive"));
                return;
            }
            Runnable performWrite = () -> {
                if (!isStreamWritable()) {
                    response.release();
                    onSettled.accept(new IOException("HTTP/2 stream closed"));
                    return;
                }
                Http2Headers h2Headers = toHttp2ResponseHeaders(response.status(), response.headers());
                ByteBuf content = response.content();
                ChannelPromise promise = parentCtx.newPromise();
                promise.addListener(f -> onSettled.accept(f.isSuccess() ? null : f.cause()));
                if (!content.isReadable()) {
                    response.release();
                    encoder().writeHeaders(parentCtx, streamId, h2Headers, 0, true, promise);
                }
                else {
                    encoder().writeHeaders(parentCtx, streamId, h2Headers, 0, false, parentCtx.voidPromise());
                    encoder().writeData(parentCtx, streamId, content, 0, true, promise);
                }
                flushHttp2(parentCtx);
            };
            if (parentCtx.executor().inEventLoop()) {
                performWrite.run();
            }
            else {
                try {
                    parentCtx.executor().execute(performWrite);
                }
                catch (RejectedExecutionException e) {
                    response.release();
                    onSettled.accept(e);
                }
            }
        }

        @Override
        public void writeDirectResponse(Http2Headers h2Headers, ByteBuf content, Consumer<Throwable> onSettled)
        {
            if (!parentCtx.channel().isActive() || parentCtx.executor().isShuttingDown()) {
                if (content.refCnt() > 0) {
                    content.release();
                }
                onSettled.accept(new IOException("Channel inactive"));
                return;
            }
            Runnable performWrite = () -> {
                if (!isStreamWritable()) {
                    if (content.refCnt() > 0) {
                        content.release();
                    }
                    onSettled.accept(new IOException("HTTP/2 stream closed"));
                    return;
                }
                ChannelPromise promise = parentCtx.newPromise();
                promise.addListener(f -> onSettled.accept(f.isSuccess() ? null : f.cause()));
                if (!content.isReadable()) {
                    if (content.refCnt() > 0) {
                        content.release();
                    }
                    encoder().writeHeaders(parentCtx, streamId, h2Headers, 0, true, promise);
                }
                else {
                    encoder().writeHeaders(parentCtx, streamId, h2Headers, 0, false, parentCtx.voidPromise());
                    encoder().writeData(parentCtx, streamId, content, 0, true, promise);
                }
                flushHttp2(parentCtx);
            };
            if (parentCtx.executor().inEventLoop()) {
                performWrite.run();
            }
            else {
                try {
                    parentCtx.executor().execute(performWrite);
                }
                catch (RejectedExecutionException e) {
                    if (content.refCnt() > 0) {
                        content.release();
                    }
                    onSettled.accept(e);
                }
            }
        }

        @Override
        public void writeStreamHeaders(HttpResponseStatus status, HttpHeaders headers)
        {
            Http2Headers h2Headers = toHttp2ResponseHeaders(status, headers);
            Runnable action = () -> {
                if (isStreamWritable()) {
                    encoder().writeHeaders(parentCtx, streamId, h2Headers, 0, false, parentCtx.voidPromise());
                }
            };
            if (parentCtx.executor().inEventLoop()) {
                action.run();
            }
            else {
                parentCtx.executor().execute(action);
            }
        }

        @Override
        public void writeStreamChunk(ByteBuf chunk)
                throws IOException
        {
            if (closed.get() || !parentCtx.channel().isActive()) {
                chunk.release();
                throw new IOException("HTTP/2 stream closed or reset");
            }
            Runnable action = () -> {
                if (!isStreamWritable()) {
                    markClosed();
                    chunk.release();
                    return;
                }
                encoder().writeData(parentCtx, streamId, chunk, 0, false, parentCtx.voidPromise());
                flushHttp2(parentCtx);
                updateFlowControlWritable();
            };
            if (parentCtx.executor().inEventLoop()) {
                action.run();
                if (closed.get()) {
                    throw new IOException("HTTP/2 stream closed or reset");
                }
            }
            else {
                try {
                    parentCtx.executor().execute(action);
                }
                catch (RejectedExecutionException e) {
                    chunk.release();
                    throw new IOException("HTTP/2 stream closed", e);
                }
            }
        }

        @Override
        public void finishStream(Consumer<Throwable> onDone)
        {
            Runnable action = () -> {
                if (!isStreamWritable()) {
                    onDone.accept(new IOException("HTTP/2 stream closed"));
                    return;
                }
                ChannelPromise promise = parentCtx.newPromise();
                promise.addListener(f -> onDone.accept(f.isSuccess() ? null : f.cause()));
                encoder().writeData(parentCtx, streamId, Unpooled.EMPTY_BUFFER, 0, true, promise);
                flushHttp2(parentCtx);
            };
            if (parentCtx.executor().inEventLoop()) {
                action.run();
            }
            else {
                try {
                    parentCtx.executor().execute(action);
                }
                catch (RejectedExecutionException e) {
                    onDone.accept(e);
                }
            }
        }

        @Override
        public CompletableFuture<Void> registerCancellation()
        {
            CompletableFuture<Void> future = new CompletableFuture<>();
            Runnable reg = () -> {
                if (!isStreamWritable()) {
                    future.cancel(false);
                }
                else {
                    streamCancellations.put(streamId, future);
                }
            };
            if (parentCtx.executor().inEventLoop()) {
                reg.run();
            }
            else if (!parentCtx.executor().isShuttingDown()) {
                parentCtx.executor().execute(reg);
            }
            else {
                future.cancel(false);
            }
            return future;
        }

        @Override
        public void settleCancellation(CompletableFuture<Void> future, Throwable writeError)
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
            Runnable remove = () -> streamCancellations.remove(streamId);
            if (parentCtx.executor().inEventLoop()) {
                remove.run();
            }
            else if (!parentCtx.executor().isShuttingDown()) {
                parentCtx.executor().execute(remove);
            }
        }

        @Override
        public boolean isStreamActive()
        {
            return !closed.get() && parentCtx.channel().isActive();
        }

        @Override
        public void resetStream()
        {
            Runnable reset = () -> {
                if (parentCtx.channel().isActive() && connection().stream(streamId) != null) {
                    encoder().writeRstStream(parentCtx, streamId, Http2Error.INTERNAL_ERROR.code(), parentCtx.voidPromise());
                    flushHttp2(parentCtx);
                }
            };
            if (parentCtx.executor().inEventLoop()) {
                reset.run();
            }
            else if (!parentCtx.executor().isShuttingDown()) {
                parentCtx.executor().execute(reset);
            }
        }

        private boolean isStreamWritable()
        {
            if (!parentCtx.channel().isActive()) {
                return false;
            }
            Http2Stream stream = connection().stream(streamId);
            return stream != null && stream.state() != Http2Stream.State.CLOSED && stream.state() != Http2Stream.State.HALF_CLOSED_LOCAL;
        }
    }

    private static final class Builder
            extends AbstractHttp2ConnectionHandlerBuilder<DirectHttp2ServerHandler, Builder>
    {
        private final NettyRequestChannelHandler requestHandler;
        private final int maxContentLength;
        private final int initialSessionWindowSize;
        private final long streamIdleTimeoutMs;
        private final int maxEventsPerSecond;

        private Builder(
                Http2Settings settings,
                NettyRequestChannelHandler requestHandler,
                int maxContentLength,
                int initialSessionWindowSize,
                long streamIdleTimeoutMs,
                int maxEventsPerSecond)
        {
            this.requestHandler = requestHandler;
            this.maxContentLength = maxContentLength;
            this.initialSessionWindowSize = initialSessionWindowSize;
            this.streamIdleTimeoutMs = streamIdleTimeoutMs;
            this.maxEventsPerSecond = maxEventsPerSecond;
            connection(new DefaultHttp2Connection(true));
            initialSettings(settings);
        }

        @Override
        protected DirectHttp2ServerHandler build(
                Http2ConnectionDecoder decoder,
                Http2ConnectionEncoder encoder,
                Http2Settings initialSettings)
        {
            return new DirectHttp2ServerHandler(decoder, encoder, initialSettings, requestHandler, maxContentLength, initialSessionWindowSize, streamIdleTimeoutMs, maxEventsPerSecond);
        }

        @Override
        public DirectHttp2ServerHandler build()
        {
            final DirectHttp2ServerHandler[] holder = new DirectHttp2ServerHandler[1];
            frameListener(new Http2EventAdapter()
            {
                private Http2FrameListener delegate;

                private Http2FrameListener delegate()
                {
                    if (delegate == null) {
                        delegate = holder[0].createFrameListener();
                    }
                    return delegate;
                }

                @Override
                public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int streamDependency, short weight, boolean exclusive, int padding, boolean endOfStream)
                        throws Http2Exception
                {
                    delegate().onHeadersRead(ctx, streamId, headers, streamDependency, weight, exclusive, padding, endOfStream);
                }

                @Override
                public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int padding, boolean endOfStream)
                        throws Http2Exception
                {
                    delegate().onHeadersRead(ctx, streamId, headers, padding, endOfStream);
                }

                @Override
                public int onDataRead(ChannelHandlerContext ctx, int streamId, ByteBuf data, int padding, boolean endOfStream)
                        throws Http2Exception
                {
                    return delegate().onDataRead(ctx, streamId, data, padding, endOfStream);
                }

                @Override
                public void onRstStreamRead(ChannelHandlerContext ctx, int streamId, long errorCode)
                        throws Http2Exception
                {
                    delegate().onRstStreamRead(ctx, streamId, errorCode);
                }

                @Override
                public void onPingRead(ChannelHandlerContext ctx, long data)
                        throws Http2Exception
                {
                    delegate().onPingRead(ctx, data);
                }

                @Override
                public void onPriorityRead(ChannelHandlerContext ctx, int streamId, int streamDependency, short weight, boolean exclusive)
                        throws Http2Exception
                {
                    delegate().onPriorityRead(ctx, streamId, streamDependency, weight, exclusive);
                }

                @Override
                public void onUnknownFrame(ChannelHandlerContext ctx, byte frameType, int streamId, io.netty.handler.codec.http2.Http2Flags flags, ByteBuf payload)
                        throws Http2Exception
                {
                    delegate().onUnknownFrame(ctx, frameType, streamId, flags, payload);
                }

                @Override
                public void onWindowUpdateRead(ChannelHandlerContext ctx, int streamId, int windowSizeIncrement)
                        throws Http2Exception
                {
                    delegate().onWindowUpdateRead(ctx, streamId, windowSizeIncrement);
                }
            });
            DirectHttp2ServerHandler handler = super.build();
            holder[0] = handler;
            return handler;
        }
    }

    private static final HttpHeadersFactory HTTP2_HEADERS_FACTORY = DefaultHttpHeadersFactory.headersFactory().withValidation(false);

    private static HttpHeaders toHttpHeaders(Http2Headers h2)
    {
        HttpHeaders httpHeaders = HTTP2_HEADERS_FACTORY.newHeaders();
        StringBuilder cookies = null;
        for (Map.Entry<CharSequence, CharSequence> entry : h2) {
            CharSequence name = entry.getKey();
            if (name.length() > 0 && name.charAt(0) == ':') {
                continue;
            }
            if (AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.COOKIE)) {
                if (cookies == null) {
                    cookies = new StringBuilder(entry.getValue());
                }
                else {
                    cookies.append("; ").append(entry.getValue());
                }
                continue;
            }
            httpHeaders.add(name, entry.getValue());
        }
        if (cookies != null) {
            httpHeaders.add(HttpHeaderNames.COOKIE, cookies.toString());
        }
        if (!httpHeaders.contains(HttpHeaderNames.HOST)) {
            CharSequence authority = h2.authority();
            if (authority != null) {
                httpHeaders.set(HttpHeaderNames.HOST, authority);
            }
        }
        return httpHeaders;
    }
}
