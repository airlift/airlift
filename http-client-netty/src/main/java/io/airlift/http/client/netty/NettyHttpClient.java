package io.airlift.http.client.netty;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.AbstractFuture;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.HttpRequestFilter;
import io.airlift.http.client.HttpStatusListener;
import io.airlift.http.client.Request;
import io.airlift.http.client.RequestStats;
import io.airlift.http.client.ResponseHandler;
import io.airlift.http.client.ResponseMetadata;
import io.airlift.http.client.StreamingResponse;
import io.airlift.http.client.StreamingResponseHandler;
import io.airlift.http.client.netty.NettyRequestAttempt.AttemptState;
import io.airlift.http.client.spi.BufferingResponseHandler;
import io.airlift.http.client.spi.CachedDistribution;
import io.airlift.http.client.spi.DefaultHttpClientLogger;
import io.airlift.http.client.spi.FailedHttpResponseFuture;
import io.airlift.http.client.spi.HttpClientLogger;
import io.airlift.http.client.spi.NoopLogger;
import io.airlift.log.Logger;
import io.airlift.stats.Distribution;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import io.netty.handler.ssl.SslContext;
import io.netty.util.AsciiString;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.semconv.HttpAttributes;
import io.opentelemetry.semconv.ServerAttributes;
import io.opentelemetry.semconv.UrlAttributes;
import jakarta.annotation.PreDestroy;
import org.weakref.jmx.Flatten;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.google.common.base.MoreObjects.toStringHelper;
import static io.airlift.concurrent.Threads.daemonThreadsNamed;
import static io.airlift.http.client.ResponseHandlerUtils.propagate;
import static io.airlift.http.client.ResponseHandlerUtils.sanitizeUri;
import static io.opentelemetry.api.common.AttributeKey.stringKey;
import static java.lang.Math.max;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.SECONDS;

public class NettyHttpClient
        implements HttpClient
{
    private static final Logger log = Logger.get(NettyHttpClient.class);

    static final AttributeKey<Boolean> EXCEPTION_ESCAPED = AttributeKey.booleanKey("exception.escaped");
    private static final AttributeKey<String> CLIENT_NAME = stringKey("airlift.http.client_name");

    private static final AtomicLong NAME_COUNTER = new AtomicLong();
    private static final OpenTelemetry NOOP_OPEN_TELEMETRY = OpenTelemetry.noop();
    private static final Tracer NOOP_TRACER = TracerProvider.noop().get("noop");

    private final String name;
    private final NettyConnectionPool connectionPool;
    private final ExecutorService callbackExecutor;
    private final DataSize defaultMaxResponseContentLength;
    private final Duration defaultRequestTimeout;
    private final Duration defaultIdleTimeout;
    private final boolean gzipCompressionEnabled;
    private final boolean brotliCompressionEnabled;
    private final boolean zstdCompressionEnabled;
    private final String acceptEncodingHeader;
    private final AsciiString acceptEncodingAscii;
    private final List<HttpRequestFilter> requestFilters;
    private final List<HttpStatusListener> statusListeners;
    private final TextMapPropagator propagator;
    private final Tracer tracer;
    private final boolean tracingActive;
    private final HttpClientLogger requestLogger;
    private final RequestStats stats = new RequestStats();
    private final Set<NettyRequestAttempt<?, ?>> activeAttempts = ConcurrentHashMap.newKeySet();
    private final CachedDistribution activeConnectionsPerDestination;
    private final CachedDistribution idleConnectionsPerDestination;
    private final CachedDistribution queuedRequestsPerDestination;

    public NettyHttpClient()
    {
        this(new HttpClientConfig());
    }

    public NettyHttpClient(HttpClientConfig config)
    {
        this(uniqueName(), config);
    }

    public NettyHttpClient(String name, HttpClientConfig config)
    {
        this(name, config, ImmutableList.of());
    }

    public NettyHttpClient(
            String name,
            HttpClientConfig config,
            Iterable<? extends HttpRequestFilter> requestFilters)
    {
        this(name, config, requestFilters, Optional.empty(), Optional.empty());
    }

    public NettyHttpClient(
            String name,
            HttpClientConfig config,
            Iterable<? extends HttpRequestFilter> requestFilters,
            Iterable<? extends HttpStatusListener> httpStatusListeners)
    {
        this(name, config, requestFilters, NOOP_OPEN_TELEMETRY, NOOP_TRACER, Optional.empty(), Optional.empty(), httpStatusListeners);
    }

    public NettyHttpClient(
            String name,
            HttpClientConfig config,
            Iterable<? extends HttpRequestFilter> requestFilters,
            Optional<String> environment,
            Optional<SslContext> sslContext)
    {
        this(name, config, requestFilters, NOOP_OPEN_TELEMETRY, NOOP_TRACER, environment, sslContext, ImmutableList.of());
    }

    public NettyHttpClient(
            String name,
            HttpClientConfig config,
            Iterable<? extends HttpRequestFilter> requestFilters,
            OpenTelemetry openTelemetry,
            Tracer tracer,
            Optional<String> environment,
            Optional<SslContext> sslContext)
    {
        this(name, config, requestFilters, openTelemetry, tracer, environment, sslContext, ImmutableList.of());
    }

    public NettyHttpClient(
            String name,
            HttpClientConfig config,
            Iterable<? extends HttpRequestFilter> requestFilters,
            OpenTelemetry openTelemetry,
            Tracer tracer,
            Optional<String> environment,
            Optional<SslContext> sslContext,
            Iterable<? extends HttpStatusListener> httpStatusListeners)
    {
        this.name = requireNonNull(name, "name is null");
        requireNonNull(config, "config is null");
        NettyHttpClientFactory.validateSupportedConfig(config);
        requireNonNull(requestFilters, "requestFilters is null");
        requireNonNull(openTelemetry, "openTelemetry is null");
        this.tracer = requireNonNull(tracer, "tracer is null");
        this.propagator = openTelemetry.getPropagators().getTextMapPropagator();
        this.tracingActive = tracer != NOOP_TRACER || !propagator.fields().isEmpty();
        requireNonNull(environment, "environment is null");
        requireNonNull(sslContext, "sslContext is null");
        requireNonNull(httpStatusListeners, "httpStatusListeners is null");

        this.defaultMaxResponseContentLength = config.getMaxResponseContentLength();
        this.defaultRequestTimeout = config.getRequestTimeout();
        this.defaultIdleTimeout = config.getIdleTimeout();
        this.gzipCompressionEnabled = config.isGzipCompressionEnabled();
        this.brotliCompressionEnabled = config.isBrotliCompressionEnabled();
        this.zstdCompressionEnabled = config.isZstdCompressionEnabled();
        this.acceptEncodingHeader = NettyResponseDecompressor.buildAcceptEncodingHeader(
                gzipCompressionEnabled, brotliCompressionEnabled, zstdCompressionEnabled);
        this.acceptEncodingAscii = acceptEncodingHeader.isEmpty() ? null : AsciiString.cached(acceptEncodingHeader);
        this.requestFilters = ImmutableList.copyOf(requestFilters);
        this.statusListeners = ImmutableList.copyOf(httpStatusListeners);

        this.connectionPool = new NettyConnectionPool(name, config, environment, sslContext);
        this.activeConnectionsPerDestination = distributionOf(connectionPool::activeConnectionsPerDestination);
        this.idleConnectionsPerDestination = distributionOf(connectionPool::idleConnectionsPerDestination);
        this.queuedRequestsPerDestination = distributionOf(connectionPool::queuedRequestsPerDestination);

        if (config.isUseVirtualThreads()) {
            this.callbackExecutor = Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("http-client-" + name + "-vt-", 0).factory());
        }
        else {
            int maxThreads = max(2, config.getMaxThreads());
            int minThreads = Math.min(max(2, config.getMinThreads()), maxThreads);
            ScalingTaskQueue queue = new ScalingTaskQueue(maxThreads);
            ThreadPoolExecutor pool = new ThreadPoolExecutor(
                    minThreads,
                    maxThreads,
                    60L,
                    SECONDS,
                    queue,
                    daemonThreadsNamed("http-client-" + name + "-worker-%s"),
                    (runnable, executor) -> {
                        if (executor.isShutdown()) {
                            throw new RejectedExecutionException("HttpClient callback executor is closed");
                        }
                        queue.forceOffer(runnable);
                    });
            queue.setExecutor(pool);
            pool.allowCoreThreadTimeOut(true);
            this.callbackExecutor = pool;
        }

        if (config.isLogEnabled()) {
            String filename = Path.of(config.getLogPath(), name + "-http-client.log").toString();
            this.requestLogger = new DefaultHttpClientLogger(
                    filename,
                    config.getLogHistory(),
                    config.getLogQueueSize(),
                    config.getLogBufferSize(),
                    config.getLogFlushInterval(),
                    config.getLogMaxFileSize().toBytes(),
                    config.isLogCompressionEnabled(),
                    true);
        }
        else {
            this.requestLogger = new NoopLogger();
        }
    }

    private static CachedDistribution distributionOf(Supplier<List<Integer>> valuesSupplier)
    {
        return new CachedDistribution(() -> {
            Distribution distribution = new Distribution();
            for (int value : valuesSupplier.get()) {
                distribution.add(value);
            }
            return distribution;
        });
    }

    private static String uniqueName()
    {
        return "netty-" + NAME_COUNTER.incrementAndGet();
    }

    void registerAttempt(NettyRequestAttempt<?, ?> attempt)
    {
        activeAttempts.add(attempt);
    }

    void unregisterAttempt(NettyRequestAttempt<?, ?> attempt)
    {
        activeAttempts.remove(attempt);
    }

    @Override
    public <T, E extends Exception> T execute(Request request, ResponseHandler<T, E> responseHandler)
            throws E
    {
        long start = System.nanoTime();
        HttpResponseFuture<T> future = executeAsync(request, responseHandler);
        try {
            return future.get();
        }
        catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            try {
                return responseHandler.handleException(request, e);
            }
            finally {
                stats.recordRequestCanceled();
            }
        }
        catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Error err) {
                throw err;
            }
            @SuppressWarnings("unchecked")
            E typed = (E) cause;
            throw typed;
        }
        catch (CancellationException e) {
            return responseHandler.handleException(request, e);
        }
        finally {
            if (start == 0) {
                log.debug("Request started at 0");
            }
        }
    }

    @Override
    public <T, E extends Exception> HttpResponseFuture<T> executeAsync(Request request, ResponseHandler<T, E> responseHandler)
    {
        requireNonNull(request, "request is null");
        requireNonNull(responseHandler, "responseHandler is null");
        return executeAsync(request, new BufferingResponseHandler<>(responseHandler));
    }

    @Override
    public <T, E extends Exception> HttpResponseFuture<T> executeAsync(Request request, StreamingResponseHandler<T, E> responseHandler)
    {
        requireNonNull(request, "request is null");
        requireNonNull(responseHandler, "responseHandler is null");

        if (connectionPool.isClosed()) {
            return failedThroughHandler(request, responseHandler, new RejectedExecutionException("HttpClient is closed"));
        }

        Request filteredRequest;
        try {
            filteredRequest = applyFilters(request);
        }
        catch (RuntimeException e) {
            return new FailedHttpResponseFuture<>(e);
        }

        long maxContentLength = filteredRequest.getMaxResponseContentLength()
                .orElse(defaultMaxResponseContentLength)
                .toBytes();

        NettyResponseFuture<T, E> future = new NettyResponseFuture<>(filteredRequest);
        startAttempt(filteredRequest, filteredRequest, responseHandler, future, maxContentLength, 0, null, null);
        return future;
    }

    @Override
    public StreamingResponse executeStreaming(Request request)
    {
        requireNonNull(request, "request is null");
        if (connectionPool.isClosed()) {
            throw new RejectedExecutionException("HttpClient is closed");
        }

        Request filteredRequest = applyFilters(request);
        CompletableFuture<StreamingResponse> headersReady = new CompletableFuture<>();
        AtomicReference<NettyStreamingResponse> streamingRef = new AtomicReference<>();
        AtomicReference<Runnable> cancelRef = new AtomicReference<>(() -> {});
        AtomicReference<Runnable> pauseRef = new AtomicReference<>(() -> {});
        AtomicReference<Runnable> resumeRef = new AtomicReference<>(() -> {});

        StreamingResponseHandler<Void, IOException> adapter = new StreamingResponseHandler<>()
        {
            @Override
            public Void handleException(Request req, Exception exception)
                    throws IOException
            {
                NettyStreamingResponse streamingResponse = streamingRef.get();
                if (streamingResponse != null) {
                    streamingResponse.onError(exception);
                }
                else {
                    headersReady.completeExceptionally(exception);
                }
                throw exception instanceof IOException ioe ? ioe : new IOException(exception);
            }

            @Override
            public BodyConsumer<Void, IOException> handleHeaders(Request req, ResponseMetadata response)
            {
                NettyStreamingResponse streamingResponse = new NettyStreamingResponse(
                        response,
                        () -> cancelRef.get().run(),
                        () -> pauseRef.get().run(),
                        () -> resumeRef.get().run());
                streamingRef.set(streamingResponse);
                headersReady.complete(streamingResponse);
                return new BodyConsumer<>()
                {
                    @Override
                    public void accept(ByteBuffer content)
                    {
                        streamingResponse.onData(content);
                    }

                    @Override
                    public Void complete()
                    {
                        streamingResponse.onComplete();
                        return null;
                    }
                };
            }
        };

        NettyResponseFuture<Void, IOException> future = new NettyResponseFuture<>(filteredRequest);
        cancelRef.set(() -> future.cancel(true));
        startAttempt(filteredRequest, filteredRequest, adapter, future, Long.MAX_VALUE, 0, pauseRef, resumeRef);

        try {
            return headersReady.get();
        }
        catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw propagate(filteredRequest, e);
        }
        catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof UncheckedIOException uio) {
                throw uio;
            }
            throw propagate(filteredRequest, cause);
        }
    }

    private <T, E extends Exception> HttpResponseFuture<T> failedThroughHandler(
            Request request,
            StreamingResponseHandler<T, E> handler,
            Exception exception)
    {
        try {
            T fallback = handler.handleException(request, exception);
            NettyResponseFuture<T, E> future = new NettyResponseFuture<>(request);
            future.completeValue(fallback);
            return future;
        }
        catch (Throwable t) {
            return new FailedHttpResponseFuture<>(t);
        }
    }

    private Request applyFilters(Request request)
    {
        Request current = request;
        for (HttpRequestFilter filter : requestFilters) {
            current = filter.filterRequest(current);
        }
        return current;
    }

    <T, E extends Exception> void startAttempt(
            Request originalRequest,
            Request currentRequest,
            StreamingResponseHandler<T, E> handler,
            NettyResponseFuture<T, E> future,
            long maxResponseContentLength,
            int redirectCount,
            AtomicReference<Runnable> pauseReadRef,
            AtomicReference<Runnable> resumeReadRef)
    {
        if (future.isCancelled()) {
            return;
        }

        long createdNanos = System.nanoTime();
        long requestTimestampMillis = System.currentTimeMillis();

        Span span = null;
        Request wiredRequest = currentRequest;
        if (tracingActive || currentRequest.getSpanBuilder().isPresent()) {
            SpanBuilder spanBuilder = currentRequest.getSpanBuilder()
                    .orElseGet(() -> tracer.spanBuilder(currentRequest.getMethod()));
            URI uri = currentRequest.getUri();
            int port = uri.getPort();
            if (port < 0) {
                port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
            }
            span = spanBuilder
                    .setSpanKind(SpanKind.CLIENT)
                    .setAttribute(HttpAttributes.HTTP_REQUEST_METHOD, currentRequest.getMethod())
                    .setAttribute(UrlAttributes.URL_FULL, sanitizeUri(uri).toString())
                    .setAttribute(ServerAttributes.SERVER_ADDRESS, uri.getHost())
                    .setAttribute(ServerAttributes.SERVER_PORT, (long) port)
                    .setAttribute(CLIENT_NAME, name)
                    .startSpan();

            if (!propagator.fields().isEmpty()) {
                Request.Builder builder = Request.Builder.fromRequest(currentRequest);
                Context spanContext = Context.current().with(span);
                propagator.inject(spanContext, builder, (carrier, key, value) -> {
                    if (carrier != null && key != null && value != null) {
                        carrier.setHeader(HeaderName.of(key), value);
                    }
                });
                wiredRequest = builder.build();
            }
        }

        Duration reqTimeout = wiredRequest.getRequestTimeout().orElse(defaultRequestTimeout);
        Duration idlTimeout = wiredRequest.getIdleTimeout().orElse(defaultIdleTimeout);

        NettyRequestAttempt<T, E> attempt = new NettyRequestAttempt<>(
                this,
                connectionPool,
                callbackExecutor,
                stats,
                requestLogger,
                statusListeners,
                acceptEncodingHeader,
                acceptEncodingAscii,
                gzipCompressionEnabled,
                brotliCompressionEnabled,
                zstdCompressionEnabled,
                originalRequest,
                wiredRequest,
                handler,
                future,
                maxResponseContentLength,
                redirectCount,
                createdNanos,
                requestTimestampMillis,
                span,
                reqTimeout,
                idlTimeout,
                pauseReadRef,
                resumeReadRef);

        future.setActiveAttempt(attempt);
        attempt.start();
    }

    static final class NettyResponseFuture<T, E extends Exception>
            extends AbstractFuture<T>
            implements HttpResponseFuture<T>
    {
        private final Request request;
        private volatile AttemptState state = AttemptState.CREATED;
        private volatile NettyRequestAttempt<T, E> activeAttempt;

        NettyResponseFuture(Request request)
        {
            this.request = request;
        }

        void setActiveAttempt(NettyRequestAttempt<T, E> attempt)
        {
            this.activeAttempt = attempt;
        }

        void setState(AttemptState state)
        {
            this.state = state;
        }

        boolean completeValue(T value)
        {
            this.state = AttemptState.DONE;
            return set(value);
        }

        void completeFailure(Throwable cause)
        {
            this.state = AttemptState.FAILED;
            setException(cause);
        }

        @Override
        protected void interruptTask()
        {
            NettyRequestAttempt<T, E> attempt = this.activeAttempt;
            if (attempt != null) {
                attempt.cancel();
            }
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning)
        {
            boolean cancelled = super.cancel(mayInterruptIfRunning);
            if (cancelled) {
                this.state = AttemptState.CANCELED;
                NettyRequestAttempt<T, E> attempt = this.activeAttempt;
                if (attempt != null) {
                    attempt.cancel();
                }
            }
            return cancelled;
        }

        @Override
        public String getState()
        {
            return state.name();
        }

        @Override
        public String toString()
        {
            return toStringHelper(this)
                    .add("request", request)
                    .add("state", state)
                    .toString();
        }
    }

    private static final class ScalingTaskQueue
            extends LinkedBlockingQueue<Runnable>
    {
        private final int maxThreads;
        private volatile ThreadPoolExecutor executor;

        private ScalingTaskQueue(int maxThreads)
        {
            this.maxThreads = maxThreads;
        }

        void setExecutor(ThreadPoolExecutor executor)
        {
            this.executor = executor;
        }

        @Override
        public boolean offer(Runnable task)
        {
            ThreadPoolExecutor exec = this.executor;
            if (exec != null && exec.getPoolSize() < maxThreads) {
                return false;
            }
            return super.offer(task);
        }

        void forceOffer(Runnable task)
        {
            super.offer(task);
        }
    }

    @Override
    @Managed
    @Flatten
    public RequestStats getStats()
    {
        return stats;
    }

    public List<HttpRequestFilter> getRequestFilters()
    {
        return requestFilters;
    }

    public List<HttpStatusListener> getStatusListeners()
    {
        return statusListeners;
    }

    public long getRequestTimeoutMillis()
    {
        return defaultRequestTimeout.toMillis();
    }

    @Managed
    public String getName()
    {
        return name;
    }

    @Managed
    public int getActiveConnectionsCount()
    {
        return connectionPool.getActiveConnectionsCount();
    }

    @Managed
    public int getIdleConnectionsCount()
    {
        return connectionPool.getIdleConnectionsCount();
    }

    @Managed
    public int getQueuedRequestsCount()
    {
        return connectionPool.getQueuedRequestsCount();
    }

    @Managed
    @Nested
    public CachedDistribution getActiveConnectionsPerDestination()
    {
        return activeConnectionsPerDestination;
    }

    @Managed
    @Nested
    public CachedDistribution getIdleConnectionsPerDestination()
    {
        return idleConnectionsPerDestination;
    }

    @Managed
    @Nested
    public CachedDistribution getQueuedRequestsPerDestination()
    {
        return queuedRequestsPerDestination;
    }

    @Managed
    public int getLoggerQueueSize()
    {
        return requestLogger.getQueueSize();
    }

    @PreDestroy
    @Override
    public void close()
    {
        connectionPool.close();
        List<NettyRequestAttempt<?, ?>> remaining = List.copyOf(activeAttempts);
        activeAttempts.clear();
        RejectedExecutionException closedException = new RejectedExecutionException("HttpClient is closed");
        for (NettyRequestAttempt<?, ?> attempt : remaining) {
            attempt.failImmediatelyOnClose(closedException);
        }
        callbackExecutor.shutdownNow();
        requestLogger.close();
    }

    @Override
    public boolean isClosed()
    {
        return connectionPool.isClosed();
    }

    @Override
    public String toString()
    {
        return toStringHelper(this)
                .add("name", name)
                .add("activeConnections", getActiveConnectionsCount())
                .add("idleConnections", getIdleConnectionsCount())
                .toString();
    }
}
