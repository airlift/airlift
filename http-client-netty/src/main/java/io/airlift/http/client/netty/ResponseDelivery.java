package io.airlift.http.client.netty;

import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ListMultimap;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpStatusListener;
import io.airlift.http.client.Request;
import io.airlift.http.client.ResponseMetadata;
import io.airlift.http.client.ResponseTooLargeException;
import io.airlift.http.client.StreamingResponseHandler;
import io.airlift.http.client.StreamingResponseHandler.BodyConsumer;
import io.airlift.http.client.spi.BufferingResponseHandler;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http2.Http2Headers;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static io.airlift.http.client.HeaderNames.CONTENT_ENCODING;
import static io.airlift.http.client.HeaderNames.CONTENT_LENGTH;
import static io.airlift.http.client.HeaderNames.LOCATION;

/**
 * Handles response header delivery, status listeners, streaming decompression,
 * serialized offloaded {@link BodyConsumer} dispatch with read backpressure, and error routing.
 */
final class ResponseDelivery<T, E extends Exception>
{
    private static final int MAX_REDIRECTS = 10;
    private static final int CONSUMER_QUEUE_HIGH_WATER_BYTES = 2 * 1024 * 1024;
    private static final int CONSUMER_QUEUE_LOW_WATER_BYTES = 512 * 1024;

    private final Request request;
    private final StreamingResponseHandler<T, E> handler;
    private final NettyHttpClient.NettyResponseFuture<T, E> future;
    private final List<HttpStatusListener> statusListeners;
    private final ExecutorService callbackExecutor;
    private final long maxResponseContentLength;
    private final int redirectCount;
    private final boolean gzipCompressionEnabled;
    private final boolean brotliCompressionEnabled;
    private final boolean zstdCompressionEnabled;
    private final boolean offloadBodyConsumer;
    private final NettyRequestAttempt<T, E> attempt;

    private final AtomicLong responseBytesRead = new AtomicLong();
    private final ConcurrentLinkedQueue<QueuedTask> consumerQueue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean consumerDraining = new AtomicBoolean();
    private final AtomicInteger queuedConsumerBytes = new AtomicInteger();
    private final AtomicBoolean queueBackpressurePaused = new AtomicBoolean();
    private final AtomicReference<Throwable> offloadedFailure = new AtomicReference<>();

    private volatile BodyConsumer<T, E> bodyConsumer;
    private volatile NettyResponseDecompressor decompressor;
    private volatile boolean handlerHeadersInvoked;
    private volatile boolean redirecting;
    private volatile String redirectLocation;

    private record QueuedTask(Runnable runnable, int bytes) {}

    ResponseDelivery(
            Request request,
            StreamingResponseHandler<T, E> handler,
            NettyHttpClient.NettyResponseFuture<T, E> future,
            List<HttpStatusListener> statusListeners,
            ExecutorService callbackExecutor,
            long maxResponseContentLength,
            int redirectCount,
            boolean gzipCompressionEnabled,
            boolean brotliCompressionEnabled,
            boolean zstdCompressionEnabled,
            boolean streamingPullMode,
            NettyRequestAttempt<T, E> attempt)
    {
        this.request = request;
        this.handler = handler;
        this.future = future;
        this.statusListeners = statusListeners;
        this.callbackExecutor = callbackExecutor;
        this.maxResponseContentLength = maxResponseContentLength;
        this.redirectCount = redirectCount;
        this.gzipCompressionEnabled = gzipCompressionEnabled;
        this.brotliCompressionEnabled = brotliCompressionEnabled;
        this.zstdCompressionEnabled = zstdCompressionEnabled;
        this.offloadBodyConsumer = !(handler instanceof BufferingResponseHandler<?, ?>)
                && !handler.isNonBlocking()
                && !streamingPullMode;
        this.attempt = attempt;
    }

    long responseBytesRead()
    {
        return responseBytesRead.get();
    }

    boolean isRedirecting()
    {
        return redirecting;
    }

    String redirectLocation()
    {
        return redirectLocation;
    }

    boolean isQueueBackpressurePaused()
    {
        return queueBackpressurePaused.get();
    }

    void closeDecompressor()
    {
        NettyResponseDecompressor dec = this.decompressor;
        if (dec != null) {
            this.decompressor = null;
            dec.close();
        }
    }

    void onHttp1Headers(int code, ListMultimap<HeaderName, String> rawHeaders)
    {
        if (!notifyStatusAndCheckContinue(code)) {
            return;
        }
        if (request.isFollowRedirects() && isRedirectStatus(code) && redirectCount < MAX_REDIRECTS) {
            List<String> locations = rawHeaders.get(LOCATION);
            if (!locations.isEmpty() && !locations.getFirst().isBlank()) {
                this.redirecting = true;
                this.redirectLocation = locations.getFirst();
                return;
            }
        }

        List<String> encodings = rawHeaders.get(CONTENT_ENCODING);
        ListMultimap<HeaderName, String> effectiveHeaders = rawHeaders;
        if (!encodings.isEmpty()) {
            try {
                NettyResponseDecompressor dec = NettyResponseDecompressor.create(
                        encodings.getFirst(),
                        gzipCompressionEnabled,
                        brotliCompressionEnabled,
                        zstdCompressionEnabled);
                if (dec != null) {
                    this.decompressor = dec;
                    ImmutableListMultimap.Builder<HeaderName, String> filtered = ImmutableListMultimap.builder();
                    for (Map.Entry<HeaderName, String> entry : rawHeaders.entries()) {
                        if (!CONTENT_ENCODING.equals(entry.getKey()) && !CONTENT_LENGTH.equals(entry.getKey())) {
                            filtered.put(entry);
                        }
                    }
                    effectiveHeaders = filtered.build();
                }
            }
            catch (IOException e) {
                attempt.failTransport(e);
                return;
            }
        }

        deliverHeaders(new NettyResponseMetadata(attempt.negotiatedVersion(), code, effectiveHeaders));
    }

    void onHttp2Headers(int code, Http2Headers h2Headers)
    {
        if (!notifyStatusAndCheckContinue(code)) {
            return;
        }
        if (request.isFollowRedirects() && isRedirectStatus(code) && redirectCount < MAX_REDIRECTS) {
            CharSequence location = h2Headers.get(HttpHeaderNames.LOCATION);
            if (location != null) {
                String locationStr = location.toString();
                if (!locationStr.isBlank()) {
                    this.redirecting = true;
                    this.redirectLocation = locationStr;
                    return;
                }
            }
        }

        boolean stripEncodingAndLength = false;
        CharSequence encoding = h2Headers.get(HttpHeaderNames.CONTENT_ENCODING);
        if (encoding != null) {
            try {
                NettyResponseDecompressor dec = NettyResponseDecompressor.create(
                        encoding.toString(),
                        gzipCompressionEnabled,
                        brotliCompressionEnabled,
                        zstdCompressionEnabled);
                if (dec != null) {
                    this.decompressor = dec;
                    stripEncodingAndLength = true;
                }
            }
            catch (IOException e) {
                attempt.failTransport(e);
                return;
            }
        }

        deliverHeaders(new Http2ResponseMetadata(code, h2Headers, stripEncodingAndLength));
    }

    private boolean notifyStatusAndCheckContinue(int code)
    {
        if (attempt.isFinished()) {
            return false;
        }
        attempt.onResponseStatusReceived(code);
        for (HttpStatusListener listener : statusListeners) {
            try {
                listener.statusReceived(code);
            }
            catch (Throwable t) {
                attempt.failHandlerDirectly(t);
                return false;
            }
        }
        return true;
    }

    private void deliverHeaders(ResponseMetadata metadata)
    {
        handlerHeadersInvoked = true;
        if (offloadBodyConsumer) {
            enqueueConsumerTask(0, () -> {
                if (attempt.isFailedOrCancelled()) {
                    return;
                }
                try {
                    this.bodyConsumer = handler.handleHeaders(request, metadata);
                }
                catch (Throwable t) {
                    recordOffloadedFailure(t);
                }
            });
            return;
        }
        try {
            this.bodyConsumer = handler.handleHeaders(request, metadata);
        }
        catch (Throwable t) {
            attempt.failHandlerDirectly(t);
        }
    }

    void onResponseData(ByteBuf content)
    {
        if (attempt.isFinished() || !content.isReadable()) {
            return;
        }
        attempt.recordActivity();
        if (redirecting) {
            return;
        }

        NettyResponseDecompressor dec = this.decompressor;
        if (dec != null) {
            try {
                dec.decode(content, this::deliverDecodedChunk);
            }
            catch (ConsumerFailureException e) {
                attempt.failHandlerDirectly(e.getCause());
            }
            catch (Throwable t) {
                attempt.failTransport(t);
            }
            return;
        }

        try {
            deliverRawBuf(content);
        }
        catch (ResponseTooLargeException e) {
            attempt.failTransport(e);
        }
        catch (ConsumerFailureException e) {
            attempt.failHandlerDirectly(e.getCause());
        }
        catch (Throwable t) {
            if (handlerHeadersInvoked && !(t instanceof IOException)) {
                attempt.failHandlerDirectly(t);
            }
            else {
                attempt.failTransport(t);
            }
        }
    }

    void finishDecompression()
            throws Exception
    {
        NettyResponseDecompressor dec = this.decompressor;
        if (!redirecting && dec != null) {
            dec.finish(this::deliverDecodedChunk);
        }
    }

    void completeResponse(int code)
    {
        Runnable completeTask = () -> {
            Throwable asyncError = offloadedFailure.get();
            if (asyncError != null) {
                attempt.endSpanFailure(asyncError);
                future.completeFailure(asyncError);
                return;
            }
            if (future.isCancelled() || attempt.isFailedOrCancelled()) {
                return;
            }
            BodyConsumer<T, E> consumer = this.bodyConsumer;
            if (consumer == null) {
                Throwable err = offloadedFailure.get();
                if (err != null) {
                    attempt.endSpanFailure(err);
                    future.completeFailure(err);
                }
                else {
                    IllegalStateException missing = new IllegalStateException("BodyConsumer was not initialized");
                    attempt.endSpanFailure(missing);
                    future.completeFailure(missing);
                }
                return;
            }
            try {
                T result = consumer.complete();
                attempt.endSpanSuccess(code);
                future.completeValue(result);
            }
            catch (Throwable t) {
                attempt.endSpanFailure(t);
                future.completeFailure(t);
            }
        };

        if (offloadBodyConsumer) {
            enqueueConsumerTask(0, completeTask);
        }
        else if (handler.isNonBlocking()) {
            completeTask.run();
        }
        else {
            callbackExecutor.execute(completeTask);
        }
    }

    private void deliverRawBuf(ByteBuf content)
            throws Exception
    {
        int readable = content.readableBytes();
        if (readable <= 0) {
            return;
        }
        long newTotal = responseBytesRead.addAndGet(readable);
        if (newTotal > maxResponseContentLength) {
            throw new ResponseTooLargeException("Buffering capacity %d exceeded".formatted(maxResponseContentLength));
        }
        if (offloadBodyConsumer) {
            ByteBuf retained = content.retainedSlice();
            enqueueConsumerTask(readable, () -> {
                try {
                    if (attempt.isFailedOrCancelled()) {
                        return;
                    }
                    deliverByteBufToConsumer(retained);
                }
                catch (Throwable t) {
                    recordOffloadedFailure(t);
                }
                finally {
                    retained.release();
                }
            });
            return;
        }
        try {
            deliverByteBufToConsumer(content);
        }
        catch (Throwable t) {
            throw new ConsumerFailureException(t);
        }
    }

    private void deliverByteBufToConsumer(ByteBuf content)
            throws Exception
    {
        BodyConsumer<T, E> consumer = this.bodyConsumer;
        if (content.nioBufferCount() == 1) {
            consumer.accept(content.nioBuffer());
        }
        else {
            for (ByteBuffer nio : content.nioBuffers()) {
                if (nio.hasRemaining()) {
                    consumer.accept(nio);
                }
            }
        }
    }

    private void deliverDecodedChunk(ByteBuffer decoded)
            throws Exception
    {
        int remaining = decoded.remaining();
        if (remaining <= 0) {
            return;
        }
        long newTotal = responseBytesRead.addAndGet(remaining);
        if (newTotal > maxResponseContentLength) {
            throw new ResponseTooLargeException("Buffering capacity %d exceeded".formatted(maxResponseContentLength));
        }
        if (offloadBodyConsumer) {
            byte[] copy = new byte[remaining];
            decoded.get(copy);
            enqueueConsumerTask(remaining, () -> {
                if (attempt.isFailedOrCancelled()) {
                    return;
                }
                try {
                    this.bodyConsumer.accept(ByteBuffer.wrap(copy));
                }
                catch (Throwable t) {
                    recordOffloadedFailure(t);
                }
            });
            return;
        }
        try {
            this.bodyConsumer.accept(decoded);
        }
        catch (Throwable t) {
            throw new ConsumerFailureException(t);
        }
    }

    private void enqueueConsumerTask(int bytes, Runnable task)
    {
        consumerQueue.add(new QueuedTask(task, bytes));
        if (bytes > 0) {
            int buffered = queuedConsumerBytes.addAndGet(bytes);
            if (buffered >= CONSUMER_QUEUE_HIGH_WATER_BYTES && queueBackpressurePaused.compareAndSet(false, true)) {
                attempt.pauseReadsForBackpressure();
            }
        }
        drainConsumerQueue();
    }

    private void drainConsumerQueue()
    {
        if (!consumerDraining.compareAndSet(false, true)) {
            return;
        }
        try {
            callbackExecutor.execute(() -> {
                try {
                    while (true) {
                        QueuedTask task = consumerQueue.poll();
                        if (task == null) {
                            consumerDraining.set(false);
                            if (consumerQueue.isEmpty() || !consumerDraining.compareAndSet(false, true)) {
                                return;
                            }
                            continue;
                        }
                        try {
                            task.runnable().run();
                        }
                        finally {
                            releaseQueuedBytes(task.bytes());
                        }
                    }
                }
                catch (Throwable t) {
                    consumerDraining.set(false);
                    recordOffloadedFailure(t);
                }
            });
        }
        catch (Throwable t) {
            consumerDraining.set(false);
            recordOffloadedFailure(t);
            QueuedTask task;
            while ((task = consumerQueue.poll()) != null) {
                try {
                    task.runnable().run();
                }
                catch (Throwable ignored) {
                }
                finally {
                    releaseQueuedBytes(task.bytes());
                }
            }
        }
    }

    private void releaseQueuedBytes(int bytes)
    {
        if (bytes <= 0) {
            return;
        }
        int remaining = queuedConsumerBytes.addAndGet(-bytes);
        if (remaining <= CONSUMER_QUEUE_LOW_WATER_BYTES && queueBackpressurePaused.compareAndSet(true, false)) {
            attempt.resumeReadsForBackpressure();
        }
    }

    private void recordOffloadedFailure(Throwable cause)
    {
        offloadedFailure.compareAndSet(null, cause);
        attempt.failHandlerDirectly(cause);
    }

    static boolean isRedirectStatus(int status)
    {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    static final class ConsumerFailureException
            extends RuntimeException
    {
        ConsumerFailureException(Throwable cause)
        {
            super(cause);
        }
    }
}
