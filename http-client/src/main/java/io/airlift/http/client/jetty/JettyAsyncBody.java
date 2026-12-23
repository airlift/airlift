package io.airlift.http.client.jetty;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.airlift.http.client.AsyncBodyGenerator;
import org.eclipse.jetty.client.AsyncRequestContent;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.util.Callback;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Objects.requireNonNull;

/**
 * The Jetty request content behind an {@link AsyncBodyGenerator}, and the request it is bound to.
 */
final class JettyAsyncBody
        implements AsyncBodyGenerator.Sink
{
    private static final Object EXCHANGE_COMPLETED = new Object();

    private final AsyncRequestContent content;
    // Empty until the request is sent or the body fails. Then the sent request, until its exchange completes or the body
    // aborts it, or the failure that aborts the request once it is sent. The body does not keep a request it is done with.
    private final AtomicReference<Object> exchange = new AtomicReference<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    JettyAsyncBody(String contentType)
    {
        this.content = new AsyncRequestContent(requireNonNull(contentType, "contentType is null"));
    }

    @Override
    public ListenableFuture<Void> write(ByteBuffer buffer)
    {
        SettableFuture<Void> future = SettableFuture.create();
        content.write(buffer, new Callback()
        {
            @Override
            public void succeeded()
            {
                // Jetty also releases a write that was in flight when the request failed, after reporting the failure
                Throwable cause = failure.get();
                if (cause == null) {
                    future.set(null);
                }
                else {
                    future.setException(cause);
                }
            }

            @Override
            public void failed(Throwable cause)
            {
                future.setException(cause);
            }
        });
        return future;
    }

    @Override
    public void close()
    {
        content.close();
    }

    @Override
    public void fail(Throwable cause)
    {
        requireNonNull(cause, "cause is null");
        failure.compareAndSet(null, cause);
        content.fail(cause);
        // a request stalled on flow control does not read its body, so it learns of the failure only when aborted
        Object previous = exchange.getAndUpdate(current -> switch (current) {
            case null -> cause;
            // the abort ends the exchange, even if Jetty then drops its completion
            case Request _ -> EXCHANGE_COMPLETED;
            default -> current;
        });
        if (previous instanceof Request sent) {
            var _ = sent.abort(cause);
        }
    }

    Request.Content bind(Request request)
    {
        requireNonNull(request, "request is null");
        request.onRequestFailure((_, cause) -> failure.compareAndSet(null, cause));
        request.onComplete(_ -> exchange.set(EXCHANGE_COMPLETED));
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
        if (exchange.compareAndExchange(null, request) instanceof Throwable cause) {
            var _ = request.abort(cause);
        }
    }
}
