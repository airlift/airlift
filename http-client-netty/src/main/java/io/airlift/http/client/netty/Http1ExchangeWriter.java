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
import io.netty.channel.ChannelFuture;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ScheduledFuture;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * Writes HTTP/1.1 request headers and body frames (static, byte-buffer, file, and streaming)
 * including {@code Expect: 100-continue} handling and upload backpressure.
 */
final class Http1ExchangeWriter
{
    private static final int STREAM_CHUNK_SIZE = 32 * 1024;
    private static final long EXPECT_CONTINUE_TIMEOUT_MILLIS = 1000L;

    private final Request request;
    private final NettyConnectionPool connectionPool;
    private final ExecutorService callbackExecutor;
    private final String acceptEncodingHeader;
    private final NettyRequestAttempt<?, ?> attempt;

    private final AtomicBoolean bodyStarted = new AtomicBoolean();
    private volatile Runnable pendingBodySender;
    private volatile ScheduledFuture<?> expectContinueFuture;
    private volatile boolean requestBodyComplete;
    private volatile boolean streamingBodyConsumed;

    Http1ExchangeWriter(
            Request request,
            NettyConnectionPool connectionPool,
            ExecutorService callbackExecutor,
            String acceptEncodingHeader,
            NettyRequestAttempt<?, ?> attempt)
    {
        this.request = request;
        this.connectionPool = connectionPool;
        this.callbackExecutor = callbackExecutor;
        this.acceptEncodingHeader = acceptEncodingHeader;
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

    void writeRequest(Channel channel)
            throws IOException
    {
        String target = NettyRequestAttempt.buildHttp1RequestTarget(
                request.getUri(),
                connectionPool.useHttpProxyForPlaintext(request.getUri()));
        DefaultHttpRequest nettyRequest = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1,
                HttpMethod.valueOf(request.getMethod()),
                target);
        populateHeaders(nettyRequest.headers());
        writeBody(channel, nettyRequest);
    }

    private void populateHeaders(HttpHeaders out)
    {
        boolean hasHost = false;
        boolean hasAcceptEncoding = false;
        for (Map.Entry<HeaderName, String> entry : request.getHeaders().entries()) {
            String key = entry.getKey().toString();
            if ("host".equals(key)) {
                hasHost = true;
            }
            else if ("accept-encoding".equals(key)) {
                hasAcceptEncoding = true;
            }
            out.add(key, entry.getValue());
        }
        if (!hasHost) {
            out.set(HttpHeaderNames.HOST, NettyRequestAttempt.hostHeaderValue(request.getUri()));
        }
        if (!hasAcceptEncoding && !acceptEncodingHeader.isEmpty()) {
            out.set(HttpHeaderNames.ACCEPT_ENCODING, acceptEncodingHeader);
        }
        if (connectionPool.useHttpProxyForPlaintext(request.getUri())) {
            connectionPool.proxyAuthorizationHeader().ifPresent(auth -> out.set(HttpHeaderNames.PROXY_AUTHORIZATION, auth));
        }
    }

    private void writeBody(Channel channel, DefaultHttpRequest nettyRequest)
            throws IOException
    {
        BodyGenerator body = request.getBodyGenerator();
        if (body == null) {
            if (NettyRequestAttempt.methodUsuallyHasBody(request.getMethod())
                    && !nettyRequest.headers().contains(HttpHeaderNames.CONTENT_LENGTH)) {
                nettyRequest.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
            }
            requestBodyComplete = true;
            channel.write(nettyRequest);
            channel.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT)
                    .addListener(f -> onSendComplete(f, 0));
            return;
        }

        boolean expectContinue = attempt.isExpectContinue();
        switch (body) {
            case StaticBodyGenerator staticBody -> {
                byte[] bytes = staticBody.getBody();
                nettyRequest.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
                Runnable sendBody = () -> {
                    requestBodyComplete = true;
                    channel.writeAndFlush(new DefaultLastHttpContent(Unpooled.wrappedBuffer(bytes)))
                            .addListener(f -> onSendComplete(f, bytes.length));
                };
                sendOrAwaitContinue(channel, nettyRequest, expectContinue, sendBody);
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
                nettyRequest.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, finalLength);
                Runnable sendBody = () -> {
                    requestBodyComplete = true;
                    channel.writeAndFlush(new DefaultLastHttpContent(Unpooled.wrappedBuffer(duplicates)))
                            .addListener(f -> onSendComplete(f, finalLength));
                };
                sendOrAwaitContinue(channel, nettyRequest, expectContinue, sendBody);
            }
            case FileBodyGenerator fileBody -> {
                Path path = fileBody.getPath();
                long size = Files.size(path);
                nettyRequest.headers().set(HttpHeaderNames.CONTENT_LENGTH, size);
                channel.writeAndFlush(nettyRequest);
                Runnable sendBody = () -> callbackExecutor.execute(() -> streamFile(channel, path));
                awaitContinueOrRun(channel, expectContinue, sendBody);
            }
            case StreamingBodyGenerator streamingBody -> {
                if (!nettyRequest.headers().contains(HttpHeaderNames.CONTENT_TYPE) && streamingBody.contentType() != null) {
                    nettyRequest.headers().set(HttpHeaderNames.CONTENT_TYPE, streamingBody.contentType());
                }
                if (!nettyRequest.headers().contains(HttpHeaderNames.CONTENT_LENGTH)) {
                    nettyRequest.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
                }
                channel.writeAndFlush(nettyRequest);
                Runnable sendBody = () -> callbackExecutor.execute(() -> streamInput(channel, streamingBody.source()));
                awaitContinueOrRun(channel, expectContinue, sendBody);
            }
        }
    }

    private void sendOrAwaitContinue(Channel channel, DefaultHttpRequest nettyRequest, boolean expectContinue, Runnable sendBody)
    {
        if (expectContinue) {
            pendingBodySender = sendBody;
            channel.writeAndFlush(nettyRequest);
            scheduleExpectContinueFallback(channel);
        }
        else {
            channel.write(nettyRequest);
            sendBody.run();
        }
    }

    private void awaitContinueOrRun(Channel channel, boolean expectContinue, Runnable sendBody)
    {
        if (expectContinue) {
            pendingBodySender = sendBody;
            scheduleExpectContinueFallback(channel);
        }
        else {
            sendBody.run();
        }
    }

    private void scheduleExpectContinueFallback(Channel channel)
    {
        expectContinueFuture = channel.eventLoop().schedule(() -> {
            if (!attempt.isFinished() && !attempt.hasReceivedStatus()) {
                triggerPendingBodySend();
            }
        }, EXPECT_CONTINUE_TIMEOUT_MILLIS, MILLISECONDS);
    }

    private void streamFile(Channel channel, Path path)
    {
        try (InputStream in = Files.newInputStream(path)) {
            streamInputInternal(channel, in, false);
        }
        catch (Throwable t) {
            if (!attempt.isFinished()) {
                attempt.failTransport(t);
            }
        }
    }

    private void streamInput(Channel channel, InputStream source)
    {
        streamingBodyConsumed = true;
        try (InputStream in = source) {
            streamInputInternal(channel, in, true);
        }
        catch (Throwable t) {
            if (!attempt.isFinished()) {
                attempt.failTransport(t);
            }
        }
    }

    private void streamInputInternal(Channel channel, InputStream in, boolean checkFinishedBeforeFinal)
            throws IOException
    {
        long total = 0;
        while (!attempt.isFinished() && channel.isActive()) {
            ByteBuf chunk = channel.alloc().buffer(STREAM_CHUNK_SIZE);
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
            writeWithBackpressure(channel, new DefaultHttpContent(chunk));
        }
        if (checkFinishedBeforeFinal && attempt.isFinished()) {
            return;
        }
        if (!attempt.isFinished() && channel.isActive()) {
            requestBodyComplete = true;
            long finalTotal = total;
            channel.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT)
                    .addListener(f -> onSendComplete(f, finalTotal));
        }
    }

    private void writeWithBackpressure(Channel channel, Object frame)
            throws IOException
    {
        attempt.recordActivity();
        ChannelFuture writeFuture = channel.writeAndFlush(frame);
        if (!channel.isWritable()) {
            try {
                writeFuture.sync();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while writing request body", e);
            }
        }
    }

    private void onSendComplete(Future<? super Void> writeFuture, long bytes)
    {
        attempt.recordRequestSendComplete(writeFuture, bytes);
    }
}
