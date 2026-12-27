package io.airlift.http.client.netty;

import com.google.common.collect.ListMultimap;
import io.airlift.http.client.BodyGenerator;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HeaderNames;
import io.airlift.http.client.HttpStatusListener;
import io.airlift.http.client.HttpVersion;
import io.airlift.http.client.Request;
import io.airlift.http.client.RequestStats;
import io.airlift.http.client.StreamingBodyGenerator;
import io.airlift.http.client.StreamingResponseHandler;
import io.airlift.http.client.netty.NettyConnectionPool.ConnectionLease;
import io.airlift.http.client.spi.HttpClientLogger;
import io.airlift.http.client.spi.HttpClientLogger.RequestInfo;
import io.airlift.http.client.spi.HttpClientLogger.ResponseInfo;
import io.airlift.http.client.spi.RequestCancelledException;
import io.airlift.units.Duration;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.codec.DecoderResultProvider;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.util.AsciiString;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ScheduledFuture;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.semconv.HttpAttributes;
import io.opentelemetry.semconv.NetworkAttributes;
import io.opentelemetry.semconv.incubating.HttpIncubatingAttributes;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static io.airlift.http.client.HeaderNames.AUTHORIZATION;
import static io.airlift.http.client.HeaderNames.CONTENT_LENGTH;
import static io.airlift.http.client.HeaderNames.CONTENT_TYPE;
import static io.airlift.http.client.HeaderNames.COOKIE;
import static io.airlift.http.client.HeaderNames.HOST;
import static io.airlift.http.client.ResponseHandlerUtils.sanitizeUri;
import static java.lang.Math.max;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

/**
 * Coordinates the lifecycle of a single HTTP request attempt: connection lease acquisition,
 * timers, redirects, tracing, stats/logging, HTTP/1.1 or HTTP/2 exchange dispatch, and cleanup.
 */
final class NettyRequestAttempt<T, E extends Exception>
        implements NettyConnectionPool.LeaseCallback
{
    enum AttemptState
    {
        CREATED,
        WAITING_FOR_CONNECTION,
        DONE,
        FAILED,
        CANCELED,
    }

    private final NettyHttpClient client;
    private final NettyConnectionPool connectionPool;
    private final ExecutorService callbackExecutor;
    private final RequestStats stats;
    private final HttpClientLogger requestLogger;
    private final Request originalRequest;
    private final Request request;
    private final StreamingResponseHandler<T, E> handler;
    private final NettyHttpClient.NettyResponseFuture<T, E> future;
    private final long maxResponseContentLength;
    private final int redirectCount;
    private final long createdNanos;
    private final long requestTimestampMillis;
    private final Span span;
    private final long requestTimeoutMillis;
    private final long idleTimeoutMillis;
    private final long idleTimeoutNanos;
    private final AtomicReference<Runnable> pauseReadRef;
    private final AtomicReference<Runnable> resumeReadRef;
    private final Http1ExchangeWriter h1Writer;
    private final Http2ExchangeWriter h2Writer;
    private final ResponseDelivery<T, E> delivery;

    private final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicBoolean failedOrCancelled = new AtomicBoolean();
    private final AtomicLong requestBytesWritten = new AtomicLong();

    private volatile Runnable cancelLeaseWaiter = () -> {};
    private volatile ConnectionLease lease;
    private volatile Channel activeIoChannel;
    private volatile HttpVersion negotiatedVersion = HttpVersion.HTTP_1;
    private volatile ScheduledFuture<?> requestTimeoutFuture;
    private volatile ScheduledFuture<?> idleTimeoutFuture;
    private volatile long lastActivityNanos;
    private volatile long requestBeginNanos;
    private volatile long requestEndNanos;
    private volatile long responseBeginNanos;
    private volatile Integer statusCode;
    private volatile boolean h1KeepAlive = true;
    private volatile Http1ResponseListener activeH1Listener;
    private volatile DirectHttp2ClientHandler activeH2Handler;
    private volatile int activeH2StreamId = -1;
    private volatile boolean streamingReadPaused;
    private volatile boolean h2ReadPaused;

    NettyRequestAttempt(
            NettyHttpClient client,
            NettyConnectionPool connectionPool,
            ExecutorService callbackExecutor,
            RequestStats stats,
            HttpClientLogger requestLogger,
            List<HttpStatusListener> statusListeners,
            String acceptEncodingHeader,
            AsciiString acceptEncodingAscii,
            boolean gzipCompressionEnabled,
            boolean brotliCompressionEnabled,
            boolean zstdCompressionEnabled,
            Request originalRequest,
            Request request,
            StreamingResponseHandler<T, E> handler,
            NettyHttpClient.NettyResponseFuture<T, E> future,
            long maxResponseContentLength,
            int redirectCount,
            long createdNanos,
            long requestTimestampMillis,
            Span span,
            Duration requestTimeout,
            Duration idleTimeout,
            AtomicReference<Runnable> pauseReadRef,
            AtomicReference<Runnable> resumeReadRef)
    {
        this.client = client;
        this.connectionPool = connectionPool;
        this.callbackExecutor = callbackExecutor;
        this.stats = stats;
        this.requestLogger = requestLogger;
        this.originalRequest = originalRequest;
        this.request = request;
        this.handler = handler;
        this.future = future;
        this.maxResponseContentLength = maxResponseContentLength;
        this.redirectCount = redirectCount;
        this.createdNanos = createdNanos;
        this.requestTimestampMillis = requestTimestampMillis;
        this.span = span;
        this.requestTimeoutMillis = requestTimeout != null ? requestTimeout.toMillis() : 0L;
        this.idleTimeoutMillis = idleTimeout != null ? idleTimeout.toMillis() : 0L;
        this.idleTimeoutNanos = MILLISECONDS.toNanos(this.idleTimeoutMillis);
        this.pauseReadRef = pauseReadRef;
        this.resumeReadRef = resumeReadRef;
        this.h1Writer = new Http1ExchangeWriter(request, connectionPool, callbackExecutor, acceptEncodingHeader, this);
        this.h2Writer = new Http2ExchangeWriter(request, callbackExecutor, acceptEncodingAscii, this);
        this.delivery = new ResponseDelivery<>(
                request,
                handler,
                future,
                statusListeners,
                callbackExecutor,
                maxResponseContentLength,
                redirectCount,
                gzipCompressionEnabled,
                brotliCompressionEnabled,
                zstdCompressionEnabled,
                pauseReadRef != null,
                this);
    }

    boolean isFinished()
    {
        return finished.get();
    }

    boolean isFailedOrCancelled()
    {
        return failedOrCancelled.get();
    }

    boolean hasReceivedStatus()
    {
        return statusCode != null;
    }

    HttpVersion negotiatedVersion()
    {
        return negotiatedVersion;
    }

    boolean isExpectContinue()
    {
        String expect = request.getHeader(HeaderNames.EXPECT);
        return expect != null && expect.equalsIgnoreCase("100-continue") && request.getBodyGenerator() != null;
    }

    void start()
    {
        client.registerAttempt(this);
        future.setState(AttemptState.WAITING_FOR_CONNECTION);
        if (requestTimeoutMillis > 0) {
            requestTimeoutFuture = connectionPool.eventLoopGroup().next().schedule(
                    () -> failTransport(new TimeoutException("Total request timeout %dms exceeded for %s"
                            .formatted(requestTimeoutMillis, sanitizeUri(request.getUri())))),
                    requestTimeoutMillis,
                    MILLISECONDS);
        }
        this.cancelLeaseWaiter = connectionPool.acquire(request.getUri(), request.getHttpVersion(), this);
        if (finished.get() || future.isCancelled()) {
            cancelLeaseWaiter.run();
        }
    }

    @Override
    public void onLeaseAcquired(ConnectionLease acquired)
    {
        if (finished.get() || future.isCancelled()) {
            acquired.release(true);
            return;
        }
        this.lease = acquired;
        this.negotiatedVersion = acquired.isHttp2() ? HttpVersion.HTTP_2 : HttpVersion.HTTP_1;
        if (acquired.isHttp2()) {
            sendOverHttp2(acquired);
        }
        else {
            sendOverHttp1(acquired);
        }
    }

    @Override
    public void onLeaseFailed(Throwable err)
    {
        Throwable cause = unwrap(err);
        if (cause instanceof ConnectTimeoutException) {
            cause = new SocketTimeoutException(cause.getMessage());
        }
        failTransport(cause);
    }

    void onH2StreamOpened(Channel parent, DirectHttp2ClientHandler h2Handler, int streamId)
    {
        this.activeH2StreamId = streamId;
        if (pauseReadRef != null) {
            pauseReadRef.set(() -> {
                streamingReadPaused = true;
                h2ReadPaused = true;
            });
        }
        if (resumeReadRef != null) {
            resumeReadRef.set(() -> {
                streamingReadPaused = false;
                h2ReadPaused = delivery.isQueueBackpressurePaused();
                if (!h2ReadPaused) {
                    recordActivity();
                    parent.eventLoop().execute(() -> h2Handler.resumeStream(streamId));
                }
            });
        }
    }

    void onResponseStatusReceived(int code)
    {
        h1Writer.cancelExpectContinue();
        h2Writer.cancelExpectContinue();
        long now = System.nanoTime();
        this.statusCode = code;
        this.responseBeginNanos = now;
        recordActivity(now);
    }

    void recordRequestSendComplete(Future<? super Void> writeFuture, long bytes)
    {
        requestBytesWritten.set(bytes);
        requestEndNanos = System.nanoTime();
        if (!writeFuture.isSuccess() && !finished.get()) {
            failTransport(writeFuture.cause());
        }
    }

    void pauseReadsForBackpressure()
    {
        Channel channel = this.activeIoChannel;
        if (channel == null || finished.get()) {
            return;
        }
        if (negotiatedVersion == HttpVersion.HTTP_2) {
            h2ReadPaused = true;
        }
        else {
            channel.eventLoop().execute(() -> channel.config().setAutoRead(false));
        }
    }

    void resumeReadsForBackpressure()
    {
        Channel channel = this.activeIoChannel;
        if (channel == null || finished.get() || streamingReadPaused) {
            return;
        }
        recordActivity();
        if (negotiatedVersion == HttpVersion.HTTP_2) {
            h2ReadPaused = false;
            DirectHttp2ClientHandler h2Handler = this.activeH2Handler;
            int streamId = this.activeH2StreamId;
            if (h2Handler != null && streamId > 0) {
                channel.eventLoop().execute(() -> h2Handler.resumeStream(streamId));
            }
        }
        else {
            channel.eventLoop().execute(() -> {
                channel.config().setAutoRead(true);
                channel.read();
            });
        }
    }

    void recordActivity()
    {
        if (idleTimeoutMillis > 0) {
            lastActivityNanos = System.nanoTime();
        }
    }

    void recordActivity(long nowNanos)
    {
        if (idleTimeoutMillis > 0) {
            lastActivityNanos = nowNanos;
        }
    }

    private void startIdleTimer(Channel channel, long nowNanos)
    {
        if (idleTimeoutMillis <= 0 || finished.get()) {
            return;
        }
        ScheduledFuture<?> prev = idleTimeoutFuture;
        if (prev != null) {
            prev.cancel(false);
        }
        lastActivityNanos = nowNanos;
        scheduleIdleCheck(channel, idleTimeoutNanos);
    }

    private void scheduleIdleCheck(Channel channel, long delayNanos)
    {
        if (finished.get()) {
            return;
        }
        ScheduledFuture<?> scheduled = channel.eventLoop().schedule(
                () -> checkIdleTimeout(channel),
                max(1L, delayNanos),
                NANOSECONDS);
        idleTimeoutFuture = scheduled;
        if (finished.get()) {
            scheduled.cancel(false);
        }
    }

    private void checkIdleTimeout(Channel channel)
    {
        if (finished.get()) {
            return;
        }
        if (streamingReadPaused || delivery.isQueueBackpressurePaused()) {
            lastActivityNanos = System.nanoTime();
            scheduleIdleCheck(channel, idleTimeoutNanos);
            return;
        }
        long elapsedNanos = System.nanoTime() - lastActivityNanos;
        long remainingNanos = idleTimeoutNanos - elapsedNanos;
        if (remainingNanos <= 0) {
            failTransport(new TimeoutException("Idle timeout %dms exceeded for %s"
                    .formatted(idleTimeoutMillis, sanitizeUri(request.getUri()))));
            return;
        }
        scheduleIdleCheck(channel, remainingNanos);
    }

    private void sendOverHttp1(ConnectionLease h1Lease)
    {
        Channel channel = h1Lease.channel();
        this.activeIoChannel = channel;
        wireHttp1Backpressure(channel);
        channel.eventLoop().execute(() -> {
            if (finished.get() || future.isCancelled()) {
                h1Lease.release(true);
                return;
            }
            if (!channel.isActive()) {
                h1Lease.release(false);
                failTransport(new IOException("Connection closed before sending request"));
                return;
            }

            Http1ResponseRouter router = channel.pipeline().get(Http1ResponseRouter.class);
            if (router == null) {
                h1Lease.release(false);
                failTransport(new IOException("Missing HTTP/1.1 response router"));
                return;
            }
            Http1ResponseListener listener = new Http1ResponseListener();
            this.activeH1Listener = listener;
            router.attach(listener);

            long now = System.nanoTime();
            this.requestBeginNanos = now;
            startIdleTimer(channel, now);

            try {
                h1Writer.writeRequest(channel);
            }
            catch (Throwable t) {
                failTransport(t);
            }
        });
    }

    private void wireHttp1Backpressure(Channel channel)
    {
        if (pauseReadRef != null) {
            pauseReadRef.set(() -> {
                streamingReadPaused = true;
                channel.eventLoop().execute(() -> channel.config().setAutoRead(false));
            });
        }
        if (resumeReadRef != null) {
            resumeReadRef.set(() -> {
                streamingReadPaused = false;
                if (!delivery.isQueueBackpressurePaused()) {
                    recordActivity();
                    channel.eventLoop().execute(() -> {
                        channel.config().setAutoRead(true);
                        channel.read();
                    });
                }
            });
        }
    }

    private void sendOverHttp2(ConnectionLease h2Lease)
    {
        Channel parent = h2Lease.channel();
        DirectHttp2ClientHandler h2Handler = parent.pipeline().get(DirectHttp2ClientHandler.class);
        if (h2Handler == null || !parent.isActive()) {
            failTransport(new IOException("HTTP/2 connection is not active"));
            return;
        }
        Runnable openAndSend = () -> {
            if (finished.get() || future.isCancelled()) {
                h2Lease.release(true);
                return;
            }
            if (!parent.isActive()) {
                failTransport(new IOException("HTTP/2 connection closed"));
                return;
            }
            this.activeIoChannel = parent;
            this.activeH2Handler = h2Handler;
            long now = System.nanoTime();
            this.requestBeginNanos = now;
            startIdleTimer(parent, now);

            try {
                h2Writer.writeRequest(parent, h2Handler, new DirectHttp2StreamListener());
            }
            catch (Throwable t) {
                failTransport(t);
            }
        };
        if (parent.eventLoop().inEventLoop()) {
            openAndSend.run();
        }
        else {
            parent.eventLoop().execute(openAndSend);
        }
    }

    private void onResponseComplete(boolean connectionReusable)
    {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        client.unregisterAttempt(this);
        cancelTimers();
        h1Writer.cancelExpectContinue();
        h2Writer.cancelExpectContinue();
        h2Writer.signalClosed();

        boolean reusable = connectionReusable;
        if (negotiatedVersion == HttpVersion.HTTP_2) {
            if (!h2Writer.isRequestBodyComplete()) {
                resetActiveH2Stream();
            }
        }
        else if (!h1Writer.isRequestBodyComplete()) {
            reusable = false;
        }

        try {
            delivery.finishDecompression();
        }
        catch (Throwable t) {
            delivery.closeDecompressor();
            releaseConnection(false);
            finishWithTransportFailure(t, false);
            return;
        }
        finally {
            delivery.closeDecompressor();
        }

        releaseConnection(reusable);

        if (delivery.isRedirecting()) {
            int code = statusCode != null ? statusCode : 302;
            endSpanSuccess(code);
            try {
                boolean consumed = negotiatedVersion == HttpVersion.HTTP_2
                        ? h2Writer.isStreamingBodyConsumed()
                        : h1Writer.isStreamingBodyConsumed();
                Request redirected = buildRedirectRequest(request, code, delivery.redirectLocation(), consumed);
                client.startAttempt(
                        originalRequest,
                        redirected,
                        handler,
                        future,
                        maxResponseContentLength,
                        redirectCount + 1,
                        pauseReadRef,
                        resumeReadRef);
            }
            catch (Throwable t) {
                finishWithTransportFailure(t, false);
            }
            return;
        }

        long completeNanos = System.nanoTime();
        int code = statusCode != null ? statusCode : 200;
        recordStatsAndLogSuccess(code, completeNanos);
        delivery.completeResponse(code);
    }

    void failTransport(Throwable cause)
    {
        failTransport(cause, negotiatedVersion == HttpVersion.HTTP_2 && isH2ConnectionActive());
    }

    private void failTransport(Throwable cause, boolean h2ConnectionReusable)
    {
        failedOrCancelled.set(true);
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        client.unregisterAttempt(this);
        cancelLeaseWaiter.run();
        cancelTimers();
        h1Writer.cancelExpectContinue();
        h2Writer.cancelExpectContinue();
        h2Writer.signalClosed();
        delivery.closeDecompressor();
        abortActiveIo();
        releaseConnection(h2ConnectionReusable);
        finishWithTransportFailure(cause, false);
    }

    void failImmediatelyOnClose(Throwable cause)
    {
        failedOrCancelled.set(true);
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        cancelLeaseWaiter.run();
        cancelTimers();
        h1Writer.cancelExpectContinue();
        h2Writer.cancelExpectContinue();
        h2Writer.signalClosed();
        delivery.closeDecompressor();
        abortActiveIo();
        releaseConnection(false);
        finishWithTransportFailure(cause, true);
    }

    private void finishWithTransportFailure(Throwable cause, boolean runInline)
    {
        long completeNanos = System.nanoTime();
        stats.recordRequestFailed();
        requestLogger.log(
                new RequestInfo(
                        request.getUri(),
                        request.getMethod(),
                        negotiatedVersion,
                        requestTimestampMillis,
                        createdNanos,
                        requestBeginNanos != 0 ? requestBeginNanos : createdNanos,
                        requestEndNanos != 0 ? requestEndNanos : completeNanos),
                ResponseInfo.failed(Optional.ofNullable(statusCode), cause, delivery.responseBytesRead(), responseBeginNanos, completeNanos));
        endSpanFailure(cause);

        Exception exception = cause instanceof Exception ex ? ex : new RuntimeException(cause);
        Runnable notify = () -> {
            try {
                T fallback = handler.handleException(request, exception);
                future.completeValue(fallback);
            }
            catch (Throwable t) {
                future.completeFailure(t);
            }
        };
        if (runInline) {
            notify.run();
        }
        else {
            callbackExecutor.execute(notify);
        }
    }

    void failHandlerDirectly(Throwable cause)
    {
        failedOrCancelled.set(true);
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        client.unregisterAttempt(this);
        cancelLeaseWaiter.run();
        cancelTimers();
        h1Writer.cancelExpectContinue();
        h2Writer.cancelExpectContinue();
        h2Writer.signalClosed();
        delivery.closeDecompressor();
        abortActiveIo();
        releaseConnection(negotiatedVersion == HttpVersion.HTTP_2 && isH2ConnectionActive());
        endSpanFailure(cause);
        future.completeFailure(cause);
    }

    void cancel()
    {
        failedOrCancelled.set(true);
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        client.unregisterAttempt(this);
        cancelLeaseWaiter.run();
        cancelTimers();
        h1Writer.cancelExpectContinue();
        h2Writer.cancelExpectContinue();
        h2Writer.signalClosed();
        delivery.closeDecompressor();
        abortActiveIo();
        releaseConnection(negotiatedVersion == HttpVersion.HTTP_2 && isH2ConnectionActive());
        stats.recordRequestCanceled();
        endSpanFailure(new RequestCancelledException());
    }

    private boolean isH2ConnectionActive()
    {
        Channel ch = activeIoChannel;
        return ch != null && ch.isActive();
    }

    private void resetActiveH2Stream()
    {
        DirectHttp2ClientHandler h2Handler = this.activeH2Handler;
        int streamId = this.activeH2StreamId;
        Channel ch = activeIoChannel;
        if (h2Handler != null && streamId > 0) {
            this.activeH2Handler = null;
            this.activeH2StreamId = -1;
            if (ch != null && ch.isActive()) {
                if (ch.eventLoop().inEventLoop()) {
                    h2Handler.resetStream(streamId, Http2Error.CANCEL.code());
                }
                else {
                    ch.eventLoop().execute(() -> h2Handler.resetStream(streamId, Http2Error.CANCEL.code()));
                }
            }
        }
    }

    private void abortActiveIo()
    {
        if (negotiatedVersion == HttpVersion.HTTP_2) {
            resetActiveH2Stream();
            return;
        }
        Channel ch = activeIoChannel;
        if (ch != null && ch.isActive()) {
            ch.close();
        }
    }

    private void releaseConnection(boolean reusable)
    {
        ConnectionLease currentLease = this.lease;
        if (currentLease != null) {
            this.lease = null;
            Http1ResponseListener listener = this.activeH1Listener;
            this.activeH1Listener = null;
            if (!currentLease.isHttp2() && listener != null) {
                Channel ch = currentLease.channel();
                Http1ResponseRouter router = ch.pipeline().get(Http1ResponseRouter.class);
                if (router != null) {
                    router.detach(listener);
                }
            }
            currentLease.release(reusable);
        }
    }

    private void cancelTimers()
    {
        ScheduledFuture<?> rt = requestTimeoutFuture;
        if (rt != null) {
            rt.cancel(false);
        }
        ScheduledFuture<?> it = idleTimeoutFuture;
        if (it != null) {
            it.cancel(false);
        }
    }

    private void recordStatsAndLogSuccess(int code, long completeNanos)
    {
        long reqEnd = requestEndNanos != 0 ? requestEndNanos : completeNanos;
        long reqBegin = requestBeginNanos != 0 ? requestBeginNanos : createdNanos;
        long respBegin = responseBeginNanos != 0 ? responseBeginNanos : reqEnd;
        stats.recordResponseReceived(
                request.getMethod(),
                code,
                requestBytesWritten.get(),
                delivery.responseBytesRead(),
                new Duration(max(0L, reqEnd - createdNanos), NANOSECONDS),
                new Duration(max(0L, completeNanos - respBegin), NANOSECONDS));
        requestLogger.log(
                new RequestInfo(request.getUri(), request.getMethod(), negotiatedVersion, requestTimestampMillis, createdNanos, reqBegin, reqEnd),
                ResponseInfo.succeeded(code, delivery.responseBytesRead(), respBegin, completeNanos));
    }

    void endSpanSuccess(int code)
    {
        if (span != null) {
            span.setAttribute(HttpAttributes.HTTP_RESPONSE_STATUS_CODE, (long) code);
            span.setAttribute(NetworkAttributes.NETWORK_PROTOCOL_VERSION, negotiatedVersion == HttpVersion.HTTP_2 ? "2.0" : "1.1");
            span.setAttribute(HttpIncubatingAttributes.HTTP_RESPONSE_BODY_SIZE, delivery.responseBytesRead());
            if (code >= 400) {
                span.setStatus(StatusCode.ERROR);
            }
            span.end();
        }
    }

    void endSpanFailure(Throwable cause)
    {
        if (span != null) {
            span.setStatus(StatusCode.ERROR, cause.getMessage());
            span.recordException(cause, Attributes.of(NettyHttpClient.EXCEPTION_ESCAPED, true));
            span.end();
        }
    }

    private final class Http1ResponseListener
            implements Http1ResponseRouter.Http1ResponseListener
    {
        private boolean receivedHeaders;

        @Override
        public void onMessage(Object msg)
        {
            try {
                if (msg instanceof DecoderResultProvider decoderResultProvider
                        && !decoderResultProvider.decoderResult().isSuccess()) {
                    failTransport(decoderResultProvider.decoderResult().cause(), false);
                    return;
                }
                if (msg instanceof HttpResponse httpResponse) {
                    int code = httpResponse.status().code();
                    if (code == 100) {
                        h1Writer.triggerPendingBodySend();
                        return;
                    }
                    if (code >= 100 && code < 200 && code != 101) {
                        return;
                    }
                    receivedHeaders = true;
                    h1KeepAlive = HttpUtil.isKeepAlive(httpResponse);
                    ListMultimap<HeaderName, String> headers = NettyResponseMetadata.toHeadersMap(httpResponse.headers());
                    delivery.onHttp1Headers(code, headers);
                }
                if (msg instanceof HttpContent httpContent && receivedHeaders) {
                    delivery.onResponseData(httpContent.content());
                    if (msg instanceof LastHttpContent) {
                        onResponseComplete(h1KeepAlive);
                    }
                }
            }
            finally {
                ReferenceCountUtil.release(msg);
            }
        }

        @Override
        public void onChannelInactive()
        {
            if (!finished.get()) {
                failTransport(new EOFException("Connection closed before response completed"), false);
            }
        }

        @Override
        public void onExceptionCaught(Throwable cause)
        {
            failTransport(cause, false);
        }
    }

    private final class DirectHttp2StreamListener
            implements DirectHttp2ClientHandler.StreamListener
    {
        @Override
        public void onHeaders(Http2Headers h2Headers, boolean endStream)
        {
            CharSequence statusSeq = h2Headers.status();
            if (statusSeq != null) {
                int code = Integer.parseInt(statusSeq.toString());
                if (code == 100) {
                    h2Writer.triggerPendingBodySend();
                    return;
                }
                if (code >= 100 && code < 200) {
                    return;
                }
                delivery.onHttp2Headers(code, h2Headers);
            }
            if (endStream) {
                onResponseComplete(true);
            }
        }

        @Override
        public void onData(ByteBuf data, boolean endStream)
        {
            delivery.onResponseData(data);
            if (endStream) {
                onResponseComplete(true);
            }
        }

        @Override
        public void onReset(long errorCode)
        {
            h2Writer.signalClosed();
            failTransport(new IOException("HTTP/2 stream reset by peer: errorCode=" + errorCode), isH2ConnectionActive());
        }

        @Override
        public void onChannelClosed(Throwable cause)
        {
            h2Writer.signalClosed();
            if (!finished.get()) {
                failTransport(cause, false);
            }
        }

        @Override
        public boolean isReadPaused()
        {
            return h2ReadPaused;
        }

        @Override
        public void onWritabilityChanged(boolean writable)
        {
            h2Writer.onStreamWritabilityChanged(writable);
        }
    }

    static Request buildRedirectRequest(Request original, int status, String location, boolean streamingBodyConsumed)
            throws IOException
    {
        URI targetUri = original.getUri().resolve(location);
        String scheme = targetUri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) || targetUri.getHost() == null) {
            throw new IOException("Invalid redirect Location URI: " + location);
        }

        String method = original.getMethod();
        BodyGenerator body = original.getBodyGenerator();

        if (status == 303 && !"GET".equals(method) && !"HEAD".equals(method)) {
            method = "GET";
            body = null;
        }
        else if ((status == 301 || status == 302) && "POST".equals(method)) {
            method = "GET";
            body = null;
        }
        else if ((status == 307 || status == 308) && body instanceof StreamingBodyGenerator && streamingBodyConsumed) {
            throw new IOException("Cannot follow redirect with non-repeatable streaming request body");
        }

        boolean crossOrigin = !sameOrigin(original.getUri(), targetUri);
        Request.Builder builder = Request.builder()
                .setUri(targetUri)
                .setMethod(method)
                .setBodyGenerator(body)
                .setSpanBuilder(original.getSpanBuilder().orElse(null))
                .setFollowRedirects(original.isFollowRedirects())
                .setVersion(original.getHttpVersion().orElse(null));
        original.getRequestTimeout().ifPresent(builder::setRequestTimeout);
        original.getIdleTimeout().ifPresent(builder::setIdleTimeout);
        original.getMaxResponseContentLength().ifPresent(builder::setMaxResponseContentLength);
        for (Map.Entry<HeaderName, String> entry : original.getHeaders().entries()) {
            HeaderName name = entry.getKey();
            if (HOST.equals(name)) {
                continue;
            }
            if (body == null && (CONTENT_LENGTH.equals(name) || CONTENT_TYPE.equals(name))) {
                continue;
            }
            if (crossOrigin && (AUTHORIZATION.equals(name) || COOKIE.equals(name))) {
                continue;
            }
            builder.addHeader(name, entry.getValue());
        }
        return builder.build();
    }

    private static boolean sameOrigin(URI a, URI b)
    {
        int portA = a.getPort() < 0 ? ("https".equalsIgnoreCase(a.getScheme()) ? 443 : 80) : a.getPort();
        int portB = b.getPort() < 0 ? ("https".equalsIgnoreCase(b.getScheme()) ? 443 : 80) : b.getPort();
        return a.getScheme().equalsIgnoreCase(b.getScheme())
                && a.getHost().equalsIgnoreCase(b.getHost())
                && portA == portB;
    }

    static String hostHeaderValue(URI uri)
    {
        String host = uri.getHost();
        int port = uri.getPort();
        if (port < 0) {
            return host;
        }
        boolean defaultPort = ("http".equalsIgnoreCase(uri.getScheme()) && port == 80)
                || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443);
        return defaultPort ? host : host + ":" + port;
    }

    static String buildHttp1RequestTarget(URI uri, boolean absoluteForm)
    {
        if (absoluteForm) {
            return uri.toASCIIString();
        }
        String rawPath = uri.getRawPath();
        if (rawPath == null || rawPath.isEmpty()) {
            rawPath = "/";
        }
        String rawQuery = uri.getRawQuery();
        return rawQuery != null ? rawPath + "?" + rawQuery : rawPath;
    }

    static boolean methodUsuallyHasBody(String method)
    {
        return "POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method);
    }

    private static Throwable unwrap(Throwable t)
    {
        while (t instanceof CompletionException && t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }
}
