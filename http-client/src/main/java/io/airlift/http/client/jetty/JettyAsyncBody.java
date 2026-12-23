package io.airlift.http.client.jetty;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.airlift.http.client.AsyncBodyGenerator;
import org.eclipse.jetty.client.AsyncRequestContent;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.util.Callback;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.google.common.base.Preconditions.checkState;
import static com.google.common.util.concurrent.MoreExecutors.newSequentialExecutor;
import static io.airlift.concurrent.MoreFutures.addSuccessCallback;
import static java.util.Objects.requireNonNull;

/**
 * The Jetty request content behind an {@link AsyncBodyGenerator}, and the request it is bound to.
 */
public final class JettyAsyncBody
{
    private final AsyncRequestContent content;
    private final Executor executor;
    private final AtomicBoolean claimed = new AtomicBoolean();
    private final AtomicBoolean bound = new AtomicBoolean();
    private final SettableFuture<Request> sentRequest = SettableFuture.create();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    public JettyAsyncBody(String contentType, Executor executor)
    {
        this.content = new AsyncRequestContent(requireNonNull(contentType, "contentType is null"));
        this.executor = newSequentialExecutor(requireNonNull(executor, "executor is null"));
    }

    public ListenableFuture<Void> write(ByteBuffer buffer)
    {
        requireNonNull(buffer, "buffer is null");
        SettableFuture<Void> future = SettableFuture.create();
        // Jetty clears the buffer it is given, so it gets a slice
        content.write(buffer.slice(), new Callback()
        {
            @Override
            public void succeeded()
            {
                // Jetty also releases a write that was in flight when the request failed, after reporting the failure
                complete(future, failure.get());
            }

            @Override
            public void failed(Throwable cause)
            {
                complete(future, cause);
            }
        });
        return future;
    }

    public void close()
    {
        content.close();
    }

    public void fail(Throwable cause)
    {
        requireNonNull(cause, "cause is null");
        failure.compareAndSet(null, cause);
        content.fail(cause);
        // a request stalled on flow control does not read its body, so it learns of the failure only when aborted
        addSuccessCallback(sentRequest, sent -> {
            var _ = sent.abort(cause);
        });
    }

    // the first request to claim the body owns it, so a later one fails before it starts
    boolean claim()
    {
        return claimed.compareAndSet(false, true);
    }

    Request.Content bind(Request request)
    {
        requireNonNull(request, "request is null");
        checkState(claimed.get(), "body is not claimed by a request");
        checkState(bound.compareAndSet(false, true), "body is already bound to a request");
        request.onRequestFailure((_, cause) -> failure.compareAndSet(null, cause));
        // the exchange ends only when the request does, and a server may complete the response without resetting the stream
        request.onResponseSuccess(_ -> {
            // a closed body is still sent in full, which ends the request
            if (!content.isClosed()) {
                var _ = request.fail(new IOException("Response completed before the request body ended"));
            }
        });
        // a body failed before it is bound fails the request before it is sent
        Throwable cause = failure.get();
        if (cause != null) {
            var _ = request.abort(cause);
        }
        return content;
    }

    // Jetty loses the completion of a request aborted while it is being sent, so an abort waits for this call
    void sent(Request request)
    {
        sentRequest.set(request);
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
}
