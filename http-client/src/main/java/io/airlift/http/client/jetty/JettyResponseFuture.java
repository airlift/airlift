package io.airlift.http.client.jetty;

import com.google.common.util.concurrent.AbstractFuture;
import io.airlift.http.client.AsyncBodyGenerator;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.Request;
import io.airlift.http.client.RequestStats;
import io.airlift.http.client.StreamingResponseHandler;
import io.airlift.http.client.StreamingResponseHandler.BodyConsumer;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.semconv.HttpAttributes;
import io.opentelemetry.semconv.NetworkAttributes;
import io.opentelemetry.semconv.incubating.HttpIncubatingAttributes;
import org.eclipse.jetty.client.Response;

import java.nio.channels.AsynchronousCloseException;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import static com.google.common.base.MoreObjects.toStringHelper;
import static io.airlift.http.client.jetty.JettyHttpClient.EXCEPTION_ESCAPED;
import static io.airlift.http.client.jetty.JettyHttpClient.getHttpVersion;
import static java.util.Objects.requireNonNull;

class JettyResponseFuture<T, E extends Exception>
        extends AbstractFuture<T>
        implements HttpClient.HttpResponseFuture<T>
{
    private enum JettyAsyncHttpState
    {
        WAITING_FOR_CONNECTION,
        PROCESSING_RESPONSE,
        DONE,
        FAILED,
        CANCELED,
    }

    private final long requestStart = System.nanoTime();
    // whichever of the response, a failure, or the client closing comes first claims the future by moving it out of
    // WAITING_FOR_CONNECTION, unless it was cancelled
    private final AtomicReference<JettyAsyncHttpState> state = new AtomicReference<>(JettyAsyncHttpState.WAITING_FOR_CONNECTION);
    private final Request request;
    private final org.eclipse.jetty.client.Request jettyRequest;
    private final LongSupplier requestSize;
    private final StreamingResponseHandler<T, E> responseHandler;
    private final Span span;
    private final RequestStats stats;
    private final boolean recordRequestComplete;
    private final Set<JettyResponseFuture<?, ?>> pendingResponses;

    JettyResponseFuture(
            Request request,
            org.eclipse.jetty.client.Request jettyRequest,
            LongSupplier requestSize,
            StreamingResponseHandler<T, E> responseHandler,
            Span span,
            RequestStats stats,
            boolean recordRequestComplete,
            Set<JettyResponseFuture<?, ?>> pendingResponses)
    {
        this.request = requireNonNull(request, "request is null");
        this.jettyRequest = requireNonNull(jettyRequest, "jettyRequest is null");
        this.requestSize = requireNonNull(requestSize, "requestSize is null");
        this.responseHandler = requireNonNull(responseHandler, "responseHandler is null");
        this.span = requireNonNull(span, "span is null");
        this.stats = requireNonNull(stats, "stats is null");
        this.recordRequestComplete = recordRequestComplete;
        this.pendingResponses = requireNonNull(pendingResponses, "pendingResponses is null");
    }

    @Override
    public String getState()
    {
        return state.get().toString();
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning)
    {
        try {
            span.setStatus(StatusCode.ERROR, "cancelled");
            stats.recordRequestCanceled();
            state.set(JettyAsyncHttpState.CANCELED);
            jettyRequest.abort(RequestCancelledException.INSTANCE);
            return super.cancel(mayInterruptIfRunning);
        }
        catch (Throwable e) {
            setException(e);
            return true;
        }
        finally {
            span.end();
        }
    }

    BodyConsumer<T, E> headersReceived(Response response)
            throws E
    {
        return requireNonNull(responseHandler.handleHeaders(request, new JettyResponseMetadata(response)), "body consumer is null");
    }

    void completed(Response response, BodyConsumer<T, E> consumer, long bytesReceived)
    {
        if (!state.compareAndSet(JettyAsyncHttpState.WAITING_FOR_CONNECTION, JettyAsyncHttpState.PROCESSING_RESPONSE)) {
            return;
        }

        setResponseAttributes(response);

        T value;
        try {
            value = processResponse(response, consumer, bytesReceived);
        }
        catch (Throwable e) {
            // this will be an instance of E from the response handler or an Error
            storeException(e);
            return;
        }
        state.set(JettyAsyncHttpState.DONE);
        set(value);

        span.setStatus(StatusCode.OK);
        span.end();
    }

    private T processResponse(Response response, BodyConsumer<T, E> consumer, long bytesReceived)
            throws E
    {
        // this time will not include the data fetching portion of the response,
        // since the response is fully received at this point
        long responseStart = System.nanoTime();

        try {
            return consumer.complete();
        }
        finally {
            recordResponseBody(response, bytesReceived, responseStart);
        }
    }

    void handlerFailed(Response response, Throwable failure, long bytesReceived)
    {
        if (!state.compareAndSet(JettyAsyncHttpState.WAITING_FOR_CONNECTION, JettyAsyncHttpState.PROCESSING_RESPONSE)) {
            return;
        }

        setResponseAttributes(response);
        recordResponseBody(response, bytesReceived, System.nanoTime());
        storeException(failure);
    }

    private void setResponseAttributes(Response response)
    {
        span.setAttribute(HttpAttributes.HTTP_RESPONSE_STATUS_CODE, response.getStatus());
        // negotiated http version
        span.setAttribute(NetworkAttributes.NETWORK_PROTOCOL_NAME, "HTTP"); // https://osi-model.com/application-layer/
        span.setAttribute(NetworkAttributes.NETWORK_PROTOCOL_VERSION, getHttpVersion(response.getVersion()));

        if (request.getBodyGenerator() != null) {
            span.setAttribute(HttpIncubatingAttributes.HTTP_REQUEST_SIZE, requestSize.getAsLong());
        }
    }

    private void recordResponseBody(Response response, long bytesReceived, long responseStart)
    {
        span.setAttribute(HttpIncubatingAttributes.HTTP_RESPONSE_BODY_SIZE, bytesReceived);
        if (recordRequestComplete) {
            JettyHttpClient.recordRequestComplete(stats, request, requestSize.getAsLong(), requestStart, response.getStatus(), bytesReceived, responseStart);
        }
    }

    void failed(Throwable throwable)
    {
        if (!state.compareAndSet(JettyAsyncHttpState.WAITING_FOR_CONNECTION, JettyAsyncHttpState.PROCESSING_RESPONSE)) {
            return;
        }
        fail(throwable);
    }

    private void fail(Throwable throwable)
    {
        stats.recordRequestFailed();

        // Jetty fails the body when it aborts the exchange; failing it here as well keeps the rule local
        // for a failure that reaches the handler without that, even when the handler recovers from it
        if (request.getBodyGenerator() instanceof AsyncBodyGenerator generator) {
            generator.fail(throwable);
        }

        // give handler a chance to rewrite the exception or return a value instead
        if (throwable instanceof Exception) {
            try {
                T value = responseHandler.handleException(request, (Exception) throwable);
                // handler returned a value, store it in the future
                state.set(JettyAsyncHttpState.DONE);
                set(value);

                // the request failed, even though the handler recovered
                span.setStatus(StatusCode.ERROR, throwable.getMessage());
                span.end();
                return;
            }
            catch (Throwable newThrowable) {
                throwable = newThrowable;
            }
        }

        // at this point "throwable" will either be an instance of E
        // from the response handler or not an instance of Exception
        storeException(throwable);
    }

    // The client closed without completing the exchange, so its completion may have been dropped. Aborting the
    // request releases the request content of an exchange Jetty still holds. The future is claimed first, so a
    // completion the abort runs inline cannot run the response handler on the closing thread.
    void clientClosed()
    {
        if (!state.compareAndSet(JettyAsyncHttpState.WAITING_FOR_CONNECTION, JettyAsyncHttpState.PROCESSING_RESPONSE)) {
            return;
        }
        AsynchronousCloseException cause = new AsynchronousCloseException();
        try {
            var _ = jettyRequest.abort(cause);
        }
        catch (RuntimeException e) {
            cause.addSuppressed(e);
        }
        finally {
            fail(cause);
        }
    }

    @Override
    protected void afterDone()
    {
        pendingResponses.remove(this);
    }

    private void storeException(Throwable throwable)
    {
        if (throwable instanceof CancellationException) {
            state.set(JettyAsyncHttpState.CANCELED);
        }
        else {
            state.set(JettyAsyncHttpState.FAILED);
        }

        if (throwable == null) {
            throwable = new Throwable("Throwable is null");
        }

        setException(throwable);

        span.setStatus(StatusCode.ERROR, throwable.getMessage());
        span.recordException(throwable, Attributes.of(EXCEPTION_ESCAPED, true));
        span.end();
    }

    @Override
    public String toString()
    {
        return toStringHelper(this)
                .add("requestStart", requestStart)
                .add("state", state)
                .add("request", request)
                .toString();
    }
}
