package io.airlift.http.server;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public final class RequestCancellationServletFilter
        implements Filter
{
    public static final String REQUEST_CANCELLATION_ATTRIBUTE = "io.airlift.request-cancellation";

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException
    {
        Object existing = request.getAttribute(REQUEST_CANCELLATION_ATTRIBUTE);
        if (existing instanceof CompletableFuture<?>) {
            // Already managed by Netty transport channel lifecycle
            chain.doFilter(request, response);
            return;
        }

        CompletableFuture<Void> cancellation = new CompletableFuture<>();
        CancellationCleanup cleanup = new CancellationCleanup(cancellation);
        request.setAttribute(REQUEST_CANCELLATION_ATTRIBUTE, cancellation);

        try {
            chain.doFilter(request, response);
        }
        finally {
            if (request.isAsyncStarted()) {
                try {
                    request.getAsyncContext().addListener(new CancellationAsyncListener(cancellation, cleanup));
                }
                catch (IllegalStateException ignored) {
                    cleanup.run();
                }
            }
            else {
                cleanup.run();
            }
        }
    }

    static class CancellationCleanup
            implements Runnable
    {
        private final CompletableFuture<Void> cancellation;
        private final AtomicBoolean done = new AtomicBoolean();

        CancellationCleanup(CompletableFuture<Void> cancellation)
        {
            this.cancellation = cancellation;
        }

        @Override
        public void run()
        {
            if (!done.compareAndSet(false, true)) {
                return;
            }
            cancellation.complete(null);
        }
    }

    record CancellationAsyncListener(CompletableFuture<Void> cancellation, CancellationCleanup cleanup)
            implements AsyncListener
    {
        @Override
        public void onComplete(AsyncEvent event)
        {
            cleanup.run();
        }

        @Override
        public void onTimeout(AsyncEvent event)
        {
            cancellation.cancel(false);
            cleanup.run();
        }

        @Override
        public void onError(AsyncEvent event)
        {
            cancellation.cancel(false);
            cleanup.run();
        }

        @Override
        public void onStartAsync(AsyncEvent event)
        {
            event.getAsyncContext().addListener(this);
        }
    }
}
