package io.airlift.http.client;

import com.google.common.net.MediaType;
import com.google.common.util.concurrent.ListenableFuture;
import io.airlift.http.client.jetty.JettyAsyncBody;

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.util.concurrent.Executor;

import static com.google.common.net.MediaType.APPLICATION_BINARY;
import static java.util.Objects.requireNonNull;

/**
 * A request body that is written while the request is in flight, without blocking any thread.
 * It suits a full-duplex HTTP/2 stream, where an idle body must not hold up other streams on the connection.
 * It is for {@link HttpClient#executeAsync} only; the synchronous {@code execute} and {@code executeStreaming}
 * reject it.
 * <p>
 * {@link #write} may be called from any thread, before or after the request is sent. Write futures complete
 * on the executor given here, never on the client's threads, and successful writes complete in write order.
 * As with any {@link ListenableFuture}, a listener added with a direct executor after completion runs on the
 * thread that adds it. If the executor throws instead of running a completion, the future fails with that
 * exception on the thread that completed the write. A direct executor defeats the purpose. When the request
 * fails, including when its response completes while the body is still open, every pending and later write
 * fails, in no guaranteed order. A generator is used for one request only.
 * <p>
 * The request and idle timeouts still apply. By default the client fails a request after five minutes, or after
 * one minute with nothing sent or received. A long-lived stream sets its own timeouts with
 * {@link Request.Builder#setRequestTimeout} and {@link Request.Builder#setIdleTimeout}. Over HTTP/2 the client also
 * closes a connection that is idle for {@link HttpClientConfig#setIdleTimeout}, whatever its requests set, and an
 * airlift server resets a stream that is idle for 15 seconds.
 */
public final class AsyncBodyGenerator
        implements BodyGenerator, Closeable
{
    private final JettyAsyncBody body;

    public static AsyncBodyGenerator asyncBodyGenerator(Executor executor)
    {
        return new AsyncBodyGenerator(APPLICATION_BINARY, executor);
    }

    public static AsyncBodyGenerator asyncBodyGenerator(MediaType contentType, Executor executor)
    {
        return new AsyncBodyGenerator(contentType, executor);
    }

    private AsyncBodyGenerator(MediaType contentType, Executor executor)
    {
        this.body = new JettyAsyncBody(requireNonNull(contentType, "contentType is null").toString(), executor);
    }

    /**
     * Queues the remaining bytes of the buffer, without blocking. The future succeeds once the bytes are written
     * to the stream, and fails if the body was closed or failed, or the request failed before the bytes were
     * written. The buffer belongs to the client until the write completes, and its position is left unchanged.
     * Cancelling the future neither takes back the write nor releases the buffer. Successful writes complete in
     * write order; when the body fails, pending writes fail in no guaranteed order. Queued writes have no limit,
     * so a caller that does not wait for earlier futures keeps every buffer in memory.
     */
    public ListenableFuture<Void> write(ByteBuffer buffer)
    {
        return body.write(buffer);
    }

    /**
     * Ends the body after the queued bytes. Later writes fail.
     */
    @Override
    public void close()
    {
        body.close();
    }

    /**
     * Fails the request with the cause, aborting its stream, or its connection on HTTP/1.1. A request that is not
     * yet sent fails without being sent. Pending and later writes fail. Later calls have no effect.
     */
    public void fail(Throwable cause)
    {
        body.fail(cause);
    }

    /**
     * For use by the HTTP client only.
     */
    public JettyAsyncBody body()
    {
        return body;
    }
}
