package io.airlift.http.server.netty;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http2.Http2Headers;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Direct HTTP/2 stream response sink bound to a single stream ID on the parent connection,
 * avoiding per-request {@code Http2StreamChannel} and pipeline allocations.
 */
public interface Http2ResponseWriter
{
    void writeFullResponse(FullHttpResponse response, Consumer<Throwable> onSettled);

    void writeDirectResponse(Http2Headers headers, ByteBuf content, Consumer<Throwable> onSettled);

    void writeStreamHeaders(HttpResponseStatus status, HttpHeaders headers);

    void writeStreamChunk(ByteBuf chunk)
            throws IOException;

    void finishStream(Consumer<Throwable> onDone);

    CompletableFuture<Void> registerCancellation();

    void settleCancellation(CompletableFuture<Void> future, Throwable writeError);

    boolean isStreamActive();

    void resetStream();

    default void awaitWritable()
            throws IOException
    {}
}
