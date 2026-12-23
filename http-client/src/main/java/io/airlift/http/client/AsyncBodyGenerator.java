package io.airlift.http.client;

import com.google.common.net.MediaType;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.errorprone.annotations.concurrent.GuardedBy;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.google.common.base.Preconditions.checkState;
import static com.google.common.net.MediaType.APPLICATION_BINARY;
import static com.google.common.util.concurrent.Futures.addCallback;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static com.google.common.util.concurrent.MoreExecutors.newSequentialExecutor;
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
    private final String contentType;
    private final Executor executor;
    // hands writes and the close to the sink in call order, and after bind with no lock held while the sink calls back
    private final Executor sinkCalls = newSequentialExecutor(directExecutor());
    private final AtomicBoolean claimed = new AtomicBoolean();
    // Set once, when the body is bound. Until then the body keeps its writes, close, and failure here, and after it
    // the sink judges every call.
    private volatile Sink sink;
    @GuardedBy("this")
    private final List<PendingWrite> pendingWrites = new ArrayList<>();
    @GuardedBy("this")
    private boolean closed;
    @GuardedBy("this")
    private Throwable failure;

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
        this.contentType = requireNonNull(contentType, "contentType is null").toString();
        this.executor = newSequentialExecutor(requireNonNull(executor, "executor is null"));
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
        requireNonNull(buffer, "buffer is null");
        // the sink may consume the buffer it is given, so it gets a slice
        ByteBuffer slice = buffer.slice();
        SettableFuture<Void> future = SettableFuture.create();
        Sink target;
        Throwable cause = null;
        synchronized (this) {
            target = sink;
            if (target == null) {
                if (!closed && failure == null) {
                    pendingWrites.add(new PendingWrite(slice, future));
                    return future;
                }
                // the same failure as a write to a closed sink
                cause = closed ? new IOException("closed") : failure;
            }
        }
        if (target == null) {
            complete(future, cause);
        }
        else {
            sinkCalls.execute(() -> forward(target, slice, future));
        }
        return future;
    }

    /**
     * Ends the body after the queued bytes. Later writes fail.
     */
    @Override
    public void close()
    {
        Sink target;
        synchronized (this) {
            target = sink;
            // a failed body keeps its failure, as a failed sink does
            if (target == null && failure == null) {
                closed = true;
            }
        }
        if (target != null) {
            sinkCalls.execute(() -> close(target));
        }
    }

    /**
     * Fails the request with the cause, aborting its stream, or its connection on HTTP/1.1. A request that is not
     * yet sent fails without being sent. Pending and later writes fail. Later calls have no effect.
     */
    public void fail(Throwable cause)
    {
        requireNonNull(cause, "cause is null");
        Sink target;
        List<PendingWrite> failedWrites = List.of();
        synchronized (this) {
            target = sink;
            if (target == null && failure == null) {
                failure = cause;
                failedWrites = List.copyOf(pendingWrites);
                pendingWrites.clear();
            }
        }
        // a failure is not ordered with the writes, so it reaches the sink at once
        if (target != null) {
            target.fail(cause);
        }
        failedWrites.forEach(write -> complete(write.future(), cause));
    }

    /**
     * For HTTP client implementations. The content type of the body.
     */
    public String contentType()
    {
        return contentType;
    }

    /**
     * For HTTP client implementations. Claims the body for a request, returning false if another request already
     * claimed it. The first request to claim the body owns it.
     */
    public boolean claim()
    {
        return claimed.compareAndSet(false, true);
    }

    /**
     * For HTTP client implementations. Binds the body to the sink of the request that claimed it. The sink takes the
     * queued writes, then the close or failure, in order, and every later call. It may be called only once, after
     * {@link #claim}, and throws {@link IllegalStateException} otherwise.
     */
    public void bind(Sink sink)
    {
        requireNonNull(sink, "sink is null");
        checkState(claimed.get(), "body is not claimed by a request");
        Throwable cause;
        synchronized (this) {
            checkState(this.sink == null, "body is already bound to a request");
            this.sink = sink;
            List<PendingWrite> writes = List.copyOf(pendingWrites);
            pendingWrites.clear();
            boolean closeSink = closed;
            // The first task runs here, ahead of every later write, including one made by a completion on this thread.
            // The sink is not yet sending, so it takes the writes without calling back under the lock.
            sinkCalls.execute(() -> {
                writes.forEach(write -> forward(sink, write.buffer(), write.future()));
                if (closeSink) {
                    close(sink);
                }
            });
            cause = failure;
        }
        if (cause != null) {
            sink.fail(cause);
        }
    }

    // a task that throws would leave its write pending, so the sink's exceptions fail the write or the request
    private void forward(Sink sink, ByteBuffer buffer, SettableFuture<Void> future)
    {
        ListenableFuture<Void> written;
        try {
            written = requireNonNull(sink.write(buffer), "sink returned a null future");
        }
        catch (Throwable t) {
            complete(future, t);
            return;
        }
        // the sink completes its writes in order, and the listener is added before the next write reaches the sink
        addCallback(written, new FutureCallback<>()
        {
            @Override
            public void onSuccess(Void result)
            {
                complete(future, null);
            }

            @Override
            public void onFailure(Throwable cause)
            {
                complete(future, cause);
            }
        }, directExecutor());
    }

    private static void close(Sink sink)
    {
        try {
            sink.close();
        }
        catch (Throwable t) {
            sink.fail(t);
        }
    }

    private void complete(SettableFuture<Void> future, Throwable cause)
    {
        Runnable completion = cause == null ? () -> future.set(null) : () -> future.setException(cause);
        try {
            executor.execute(completion);
        }
        catch (Throwable t) {
            // the executor threw instead of running the completion, so it completes here, on the thread that completed the write
            // (an executor that runs listeners inline may rethrow the cause itself)
            if (cause != null && t != cause) {
                t.addSuppressed(cause);
            }
            future.setException(t);
        }
    }

    /**
     * For HTTP client implementations. Where a bound body sends its bytes. The generator calls {@code write} and
     * {@code close} one at a time, in call order, and {@code fail} at any time, concurrently with them and more than
     * once; the first cause wins. No method may block. Successful writes complete in write order, on any thread, and
     * the generator completes the caller's futures on its executor. A write after close or fail returns a failed
     * future rather than throwing.
     */
    public interface Sink
    {
        /**
         * Writes the remaining bytes of the buffer. The sink may consume the buffer, but must not touch it once the
         * future completes. The future completes when the bytes are written, or fails if they cannot be.
         */
        ListenableFuture<Void> write(ByteBuffer buffer);

        /**
         * Ends the body after the written bytes.
         */
        void close();

        /**
         * Fails the request with the cause.
         */
        void fail(Throwable cause);
    }

    private record PendingWrite(ByteBuffer buffer, SettableFuture<Void> future) {}
}
