package io.airlift.http.client.netty;

import io.airlift.http.client.BodyGenerator;
import io.airlift.http.client.ByteBufferBodyGenerator;
import io.airlift.http.client.FileBodyGenerator;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.Request;
import io.airlift.http.client.StaticBodyGenerator;
import io.airlift.http.client.StreamingBodyGenerator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.util.AsciiString;
import io.netty.util.concurrent.ScheduledFuture;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static java.lang.Math.max;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * Writes HTTP/2 request headers and body frames (static, byte-buffer, file, and streaming)
 * with {@code Expect: 100-continue} support and HTTP/2 stream flow-control upload backpressure.
 */
final class Http2ExchangeWriter
{
    private static final int STREAM_CHUNK_SIZE = 32 * 1024;
    private static final long MIN_MAX_IN_FLIGHT_DATA_BYTES = 64L * 1024L;
    private static final long EXPECT_CONTINUE_TIMEOUT_MILLIS = 1000L;

    private static final AsciiString SCHEME_HTTP = AsciiString.cached("http");
    private static final AsciiString SCHEME_HTTPS = AsciiString.cached("https");
    private static final AsciiString METHOD_GET = AsciiString.cached("GET");
    private static final AsciiString METHOD_POST = AsciiString.cached("POST");
    private static final AsciiString METHOD_PUT = AsciiString.cached("PUT");
    private static final AsciiString METHOD_DELETE = AsciiString.cached("DELETE");
    private static final AsciiString METHOD_HEAD = AsciiString.cached("HEAD");

    private static final Set<String> FORBIDDEN_H2_HEADERS = Set.of(
            "connection",
            "keep-alive",
            "proxy-connection",
            "transfer-encoding",
            "upgrade",
            "host");

    private final Request request;
    private final ExecutorService callbackExecutor;
    private final AsciiString acceptEncodingAscii;
    private final NettyRequestAttempt<?, ?> attempt;

    private final Object writabilityLock = new Object();
    private final AtomicLong inFlightDataBytes = new AtomicLong();
    private final AtomicBoolean bodyStarted = new AtomicBoolean();
    private boolean streamWritable = true;
    private volatile long maxInFlightDataBytes = MIN_MAX_IN_FLIGHT_DATA_BYTES;
    private volatile Runnable pendingBodySender;
    private volatile ScheduledFuture<?> expectContinueFuture;
    private volatile boolean requestBodyComplete;
    private volatile boolean streamingBodyConsumed;

    Http2ExchangeWriter(
            Request request,
            ExecutorService callbackExecutor,
            AsciiString acceptEncodingAscii,
            NettyRequestAttempt<?, ?> attempt)
    {
        this.request = request;
        this.callbackExecutor = callbackExecutor;
        this.acceptEncodingAscii = acceptEncodingAscii;
        this.attempt = attempt;
    }

    boolean isRequestBodyComplete()
    {
        return requestBodyComplete;
    }

    boolean isStreamingBodyConsumed()
    {
        return streamingBodyConsumed;
    }

    void onStreamWritabilityChanged(boolean writable)
    {
        synchronized (writabilityLock) {
            this.streamWritable = writable;
            writabilityLock.notifyAll();
        }
    }

    void signalClosed()
    {
        synchronized (writabilityLock) {
            this.streamWritable = false;
            writabilityLock.notifyAll();
        }
    }

    void cancelExpectContinue()
    {
        ScheduledFuture<?> future = expectContinueFuture;
        if (future != null) {
            future.cancel(false);
        }
        bodyStarted.set(true);
        pendingBodySender = null;
    }

    void triggerPendingBodySend()
    {
        ScheduledFuture<?> future = expectContinueFuture;
        if (future != null) {
            future.cancel(false);
        }
        Runnable sender = pendingBodySender;
        if (sender != null && bodyStarted.compareAndSet(false, true)) {
            pendingBodySender = null;
            sender.run();
        }
    }

    void writeRequest(Channel parent, DirectHttp2ClientHandler h2Handler, DirectHttp2ClientHandler.StreamListener listener)
            throws IOException
    {
        Http2Headers headers = buildHeaders();
        BodyGenerator body = request.getBodyGenerator();
        if (body == null) {
            ChannelPromise headersPromise = parent.newPromise();
            requestBodyComplete = true;
            int streamId = openStreamAndWire(parent, h2Handler, headers, true, listener, headersPromise);
            if (streamId < 0) {
                return;
            }
            headersPromise.addListener(f -> attempt.recordRequestSendComplete(f, 0));
            return;
        }

        boolean expectContinue = attempt.isExpectContinue();
        switch (body) {
            case StaticBodyGenerator staticBody -> {
                byte[] bytes = staticBody.getBody();
                headers.setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
                int streamId = openStreamAndWire(parent, h2Handler, headers, false, listener, parent.newPromise());
                if (streamId < 0) {
                    return;
                }
                Runnable sendBody = () -> {
                    requestBodyComplete = true;
                    ChannelPromise dataPromise = parent.newPromise();
                    h2Handler.writeData(streamId, Unpooled.wrappedBuffer(bytes), true, dataPromise);
                    dataPromise.addListener(f -> attempt.recordRequestSendComplete(f, bytes.length));
                };
                sendOrAwaitContinue(parent, h2Handler, expectContinue, sendBody);
            }
            case ByteBufferBodyGenerator bufferBody -> {
                ByteBuffer[] source = bufferBody.getByteBuffers();
                ByteBuffer[] duplicates = new ByteBuffer[source.length];
                int totalLength = 0;
                for (int i = 0; i < source.length; i++) {
                    duplicates[i] = source[i].duplicate();
                    totalLength += duplicates[i].remaining();
                }
                int finalLength = totalLength;
                headers.setInt(HttpHeaderNames.CONTENT_LENGTH, finalLength);
                int streamId = openStreamAndWire(parent, h2Handler, headers, false, listener, parent.newPromise());
                if (streamId < 0) {
                    return;
                }
                Runnable sendBody = () -> {
                    requestBodyComplete = true;
                    ChannelPromise dataPromise = parent.newPromise();
                    h2Handler.writeData(streamId, Unpooled.wrappedBuffer(duplicates), true, dataPromise);
                    dataPromise.addListener(f -> attempt.recordRequestSendComplete(f, finalLength));
                };
                sendOrAwaitContinue(parent, h2Handler, expectContinue, sendBody);
            }
            case FileBodyGenerator fileBody -> {
                Path path = fileBody.getPath();
                long size = Files.size(path);
                headers.setLong(HttpHeaderNames.CONTENT_LENGTH, size);
                int streamId = openStreamAndWire(parent, h2Handler, headers, false, listener, parent.newPromise());
                if (streamId < 0) {
                    return;
                }
                h2Handler.flushConnection();
                Runnable sendBody = () -> callbackExecutor.execute(() -> streamFile(parent, h2Handler, streamId, path));
                awaitContinueOrRun(parent, expectContinue, sendBody);
            }
            case StreamingBodyGenerator streamingBody -> {
                if (!headers.contains(HttpHeaderNames.CONTENT_TYPE) && streamingBody.contentType() != null) {
                    headers.set(HttpHeaderNames.CONTENT_TYPE, streamingBody.contentType());
                }
                int streamId = openStreamAndWire(parent, h2Handler, headers, false, listener, parent.newPromise());
                if (streamId < 0) {
                    return;
                }
                h2Handler.flushConnection();
                Runnable sendBody = () -> callbackExecutor.execute(() -> streamInput(parent, h2Handler, streamId, streamingBody.source()));
                awaitContinueOrRun(parent, expectContinue, sendBody);
            }
        }
    }

    private int openStreamAndWire(
            Channel parent,
            DirectHttp2ClientHandler h2Handler,
            Http2Headers headers,
            boolean endStream,
            DirectHttp2ClientHandler.StreamListener listener,
            ChannelPromise headersPromise)
    {
        int streamId = h2Handler.openStream(headers, endStream, listener, headersPromise);
        if (streamId < 0) {
            attempt.failTransport(new IOException("Unable to open HTTP/2 stream"));
            return -1;
        }
        this.maxInFlightDataBytes = max(MIN_MAX_IN_FLIGHT_DATA_BYTES, h2Handler.remoteInitialWindowSize());
        attempt.onH2StreamOpened(parent, h2Handler, streamId);
        return streamId;
    }

    private void sendOrAwaitContinue(
            Channel parent,
            DirectHttp2ClientHandler h2Handler,
            boolean expectContinue,
            Runnable sendBody)
    {
        if (expectContinue) {
            h2Handler.flushConnection();
            pendingBodySender = sendBody;
            scheduleExpectContinueFallback(parent);
        }
        else {
            sendBody.run();
        }
    }

    private void awaitContinueOrRun(Channel parent, boolean expectContinue, Runnable sendBody)
    {
        if (expectContinue) {
            pendingBodySender = sendBody;
            scheduleExpectContinueFallback(parent);
        }
        else {
            sendBody.run();
        }
    }

    private void scheduleExpectContinueFallback(Channel parent)
    {
        expectContinueFuture = parent.eventLoop().schedule(() -> {
            if (!attempt.isFinished() && !attempt.hasReceivedStatus()) {
                triggerPendingBodySend();
            }
        }, EXPECT_CONTINUE_TIMEOUT_MILLIS, MILLISECONDS);
    }

    private void streamFile(Channel parent, DirectHttp2ClientHandler h2Handler, int streamId, Path path)
    {
        try (InputStream in = Files.newInputStream(path)) {
            streamInputInternal(parent, h2Handler, streamId, in, false);
        }
        catch (Throwable t) {
            if (!attempt.isFinished()) {
                attempt.failTransport(t);
            }
        }
    }

    private void streamInput(Channel parent, DirectHttp2ClientHandler h2Handler, int streamId, InputStream source)
    {
        streamingBodyConsumed = true;
        try (InputStream in = source) {
            streamInputInternal(parent, h2Handler, streamId, in, true);
        }
        catch (Throwable t) {
            if (!attempt.isFinished()) {
                attempt.failTransport(t);
            }
        }
    }

    private void streamInputInternal(
            Channel parent,
            DirectHttp2ClientHandler h2Handler,
            int streamId,
            InputStream in,
            boolean checkFinishedBeforeFinal)
            throws IOException
    {
        long total = 0;
        while (!attempt.isFinished() && parent.isActive()) {
            if (!awaitFlowControlCapacity(parent)) {
                return;
            }
            ByteBuf chunk = parent.alloc().buffer(STREAM_CHUNK_SIZE);
            int read;
            try {
                read = chunk.writeBytes(in, STREAM_CHUNK_SIZE);
            }
            catch (Throwable t) {
                chunk.release();
                throw t;
            }
            if (read < 0) {
                chunk.release();
                break;
            }
            if (read == 0) {
                chunk.release();
                continue;
            }
            total += read;
            writeDataWithBackpressure(parent, h2Handler, streamId, chunk, read);
        }
        if (checkFinishedBeforeFinal && attempt.isFinished()) {
            return;
        }
        if (!attempt.isFinished() && parent.isActive()) {
            requestBodyComplete = true;
            long finalTotal = total;
            ChannelPromise endPromise = parent.newPromise();
            endPromise.addListener(f -> attempt.recordRequestSendComplete(f, finalTotal));
            parent.eventLoop().execute(() -> {
                if (attempt.isFinished()) {
                    endPromise.trySuccess();
                    return;
                }
                h2Handler.writeData(streamId, Unpooled.EMPTY_BUFFER, true, endPromise);
            });
        }
    }

    private boolean awaitFlowControlCapacity(Channel parent)
            throws IOException
    {
        synchronized (writabilityLock) {
            while (!attempt.isFinished() && parent.isActive()
                    && (!streamWritable || inFlightDataBytes.get() >= maxInFlightDataBytes)) {
                try {
                    writabilityLock.wait(50);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for HTTP/2 stream flow control window", e);
                }
            }
            return !attempt.isFinished() && parent.isActive();
        }
    }

    private void writeDataWithBackpressure(
            Channel parent,
            DirectHttp2ClientHandler h2Handler,
            int streamId,
            ByteBuf chunk,
            int chunkSize)
    {
        attempt.recordActivity();
        inFlightDataBytes.addAndGet(chunkSize);
        ChannelPromise dataPromise = parent.newPromise();
        dataPromise.addListener(_ -> {
            inFlightDataBytes.addAndGet(-chunkSize);
            synchronized (writabilityLock) {
                writabilityLock.notifyAll();
            }
        });
        parent.eventLoop().execute(() -> {
            if (attempt.isFinished()) {
                chunk.release();
                dataPromise.trySuccess();
                return;
            }
            h2Handler.writeData(streamId, chunk, false, dataPromise);
        });
    }

    private Http2Headers buildHeaders()
    {
        URI uri = request.getUri();
        DefaultHttp2Headers headers = new DefaultHttp2Headers(false);
        headers.method(toMethodAscii(request.getMethod()));
        headers.scheme(toSchemeAscii(uri.getScheme()));
        headers.authority(NettyRequestAttempt.hostHeaderValue(uri));
        headers.path(NettyRequestAttempt.buildHttp1RequestTarget(uri, false));

        boolean hasAcceptEncoding = false;
        for (Map.Entry<HeaderName, String> entry : request.getHeaders().entries()) {
            String key = entry.getKey().toString();
            if (FORBIDDEN_H2_HEADERS.contains(key)) {
                if ("host".equals(key)) {
                    headers.authority(entry.getValue());
                }
                continue;
            }
            if ("accept-encoding".equals(key)) {
                hasAcceptEncoding = true;
            }
            headers.add(key, entry.getValue());
        }
        if (!hasAcceptEncoding && acceptEncodingAscii != null) {
            headers.set(HttpHeaderNames.ACCEPT_ENCODING, acceptEncodingAscii);
        }
        return headers;
    }

    private static CharSequence toMethodAscii(String method)
    {
        return switch (method) {
            case "GET" -> METHOD_GET;
            case "POST" -> METHOD_POST;
            case "PUT" -> METHOD_PUT;
            case "DELETE" -> METHOD_DELETE;
            case "HEAD" -> METHOD_HEAD;
            default -> method;
        };
    }

    private static CharSequence toSchemeAscii(String scheme)
    {
        if ("https".equals(scheme)) {
            return SCHEME_HTTPS;
        }
        if ("http".equals(scheme)) {
            return SCHEME_HTTP;
        }
        String lower = scheme.toLowerCase(Locale.ENGLISH);
        if ("https".equals(lower)) {
            return SCHEME_HTTPS;
        }
        if ("http".equals(lower)) {
            return SCHEME_HTTP;
        }
        return lower;
    }
}
