package io.airlift.http.client.jetty;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Throwables;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ListMultimap;
import com.google.common.net.HostAndPort;
import com.google.common.primitives.Ints;
import io.airlift.http.client.BodyGenerator;
import io.airlift.http.client.ByteBufferBodyGenerator;
import io.airlift.http.client.FileBodyGenerator;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.HttpRequestFilter;
import io.airlift.http.client.HttpStatusListener;
import io.airlift.http.client.Request;
import io.airlift.http.client.RequestStats;
import io.airlift.http.client.ResponseHandler;
import io.airlift.http.client.ResponseTooLargeException;
import io.airlift.http.client.StaticBodyGenerator;
import io.airlift.http.client.StreamingBodyGenerator;
import io.airlift.http.client.StreamingResponse;
import io.airlift.http.client.StreamingResponseHandler;
import io.airlift.http.client.jetty.HttpClientLogger.RequestInfo;
import io.airlift.http.client.jetty.HttpClientLogger.ResponseInfo;
import io.airlift.log.Logger;
import io.airlift.security.pem.PemReader;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.semconv.HttpAttributes;
import io.opentelemetry.semconv.NetworkAttributes;
import io.opentelemetry.semconv.ServerAttributes;
import io.opentelemetry.semconv.UrlAttributes;
import io.opentelemetry.semconv.incubating.HttpIncubatingAttributes;
import jakarta.annotation.PreDestroy;
import jdk.net.ExtendedSocketOptions;
import org.eclipse.jetty.client.AbstractConnectionPool;
import org.eclipse.jetty.client.BasicAuthentication.BasicResult;
import org.eclipse.jetty.client.ByteBufferRequestContent;
import org.eclipse.jetty.client.BytesRequestContent;
import org.eclipse.jetty.client.Connection;
import org.eclipse.jetty.client.ContentDecoder;
import org.eclipse.jetty.client.Destination;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.HttpClientTransport;
import org.eclipse.jetty.client.HttpProxy;
import org.eclipse.jetty.client.InputStreamRequestContent;
import org.eclipse.jetty.client.InputStreamResponseListener;
import org.eclipse.jetty.client.Origin.Address;
import org.eclipse.jetty.client.PathRequestContent;
import org.eclipse.jetty.client.Response;
import org.eclipse.jetty.client.Result;
import org.eclipse.jetty.client.Socks4Proxy;
import org.eclipse.jetty.client.transport.HttpClientConnectionFactory;
import org.eclipse.jetty.client.transport.HttpClientTransportDynamic;
import org.eclipse.jetty.client.transport.HttpDestination;
import org.eclipse.jetty.client.transport.HttpExchange;
import org.eclipse.jetty.client.transport.HttpRequest;
import org.eclipse.jetty.client.transport.internal.HttpConnectionOverHTTP;
import org.eclipse.jetty.compression.Compression;
import org.eclipse.jetty.compression.client.CompressionContentDecoderFactory;
import org.eclipse.jetty.http.HttpCookieStore;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http2.HTTP2Session;
import org.eclipse.jetty.http2.client.HTTP2Client;
import org.eclipse.jetty.http2.client.transport.ClientConnectionFactoryOverHTTP2;
import org.eclipse.jetty.http2.client.transport.internal.HttpConnectionOverHTTP2;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.ClientConnectionFactory;
import org.eclipse.jetty.io.ClientConnector;
import org.eclipse.jetty.io.ConnectionStatistics;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.util.IO;
import org.eclipse.jetty.util.component.LifeCycle;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.MonitoredQueuedThreadPool;
import org.eclipse.jetty.util.thread.ScheduledExecutorScheduler;
import org.eclipse.jetty.util.thread.Scheduler;
import org.eclipse.jetty.util.thread.VirtualThreadPool;
import org.weakref.jmx.Flatten;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLEngine;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.NetworkChannel;
import java.nio.channels.SelectableChannel;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Queue;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.google.common.base.MoreObjects.toStringHelper;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Throwables.getCausalChain;
import static com.google.common.base.Throwables.throwIfUnchecked;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.net.InetAddresses.isInetAddress;
import static io.airlift.http.client.ResponseHandlerUtils.propagate;
import static io.airlift.http.client.ResponseHandlerUtils.sanitizeUri;
import static io.airlift.node.AddressToHostname.tryDecodeHostnameToAddress;
import static io.airlift.security.mtls.AutomaticMtls.addClientTrust;
import static io.opentelemetry.api.common.AttributeKey.stringKey;
import static java.lang.Math.max;
import static java.lang.Math.toIntExact;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.jetty.client.ConnectionPoolAccessor.getActiveConnections;
import static org.eclipse.jetty.client.ConnectionPoolAccessor.getConnections;
import static org.eclipse.jetty.client.HttpClient.normalizePort;
import static org.eclipse.jetty.http.HttpHeader.PROXY_AUTHORIZATION;

public class JettyHttpClient
        implements io.airlift.http.client.HttpClient
{
    private static final Logger log = Logger.get(JettyHttpClient.class);

    // This attribute will be deprecated in OTEL soon
    static final AttributeKey<Boolean> EXCEPTION_ESCAPED = AttributeKey.booleanKey("exception.escaped");

    private static final String STATS_KEY = "airlift_stats";
    private static final String RESET_EPOCH_KEY = "airlift_reset_epoch";

    private static final AtomicLong NAME_COUNTER = new AtomicLong();

    private static final OpenTelemetry NOOP_OPEN_TELEMETRY = OpenTelemetry.noop();
    private static final Tracer NOOP_TRACER = TracerProvider.noop().get("noop");

    private static final AttributeKey<String> CLIENT_NAME = stringKey("airlift.http.client_name");

    // Jetty's default pool limit, which keeps TLS packet buffers pooled
    private static final int MIN_POOLED_BUFFER_SIZE = 64 * 1024;

    // BrotliDecoderSource copies decoded output through the pool. A chunk can span the whole
    // Brotli window (up to 24 bits, RFC 7932 section 9.1), independently of the network buffer size.
    private static final int MAX_BROTLI_BUFFER_SIZE = 16 * 1024 * 1024;

    private final HttpClient httpClient;
    private final DataSize maxResponseContentLength;
    private final Duration requestTimeout;
    private final Duration idleTimeout;
    private final boolean recordRequestComplete;
    private final boolean logEnabled;
    private final boolean resetConnectionsOnFailure;
    // source of unique even epoch values: replacement entries are created from it and settled
    // entries are moved to fresh values from it after each reset, so every epoch a callback can
    // observe is unique and a stale pre-eviction epoch can never match a replacement entry
    private final AtomicLong resetEpochBase = new AtomicLong(2);
    // leave headroom for large origin sets and retain idle epochs beyond the default request timeout
    private final LoadingCache<OriginKey, AtomicLong> resetEpochs = CacheBuilder.newBuilder()
            .maximumSize(10_000)
            .expireAfterAccess(java.time.Duration.ofMinutes(10))
            .build(CacheLoader.<OriginKey, AtomicLong>from(_ -> new AtomicLong(resetEpochBase.getAndAdd(2))));
    private final MonitoredQueuedThreadPoolMBean monitoredQueuedThreadPoolMBean;
    private final ConnectionStats connectionStats;
    private final RequestStats stats = new RequestStats();
    private final AtomicLong resetCount = new AtomicLong();
    private final CachedDistribution queuedRequestsPerDestination;
    private final CachedDistribution activeConnectionsPerDestination;
    private final CachedDistribution idleConnectionsPerDestination;

    private final CachedDistribution currentQueuedTime;
    private final CachedDistribution currentRequestTime;
    private final CachedDistribution currentRequestSendTime;
    private final CachedDistribution currentResponseWaitTime;
    private final CachedDistribution currentResponseProcessTime;

    private final List<HttpRequestFilter> requestFilters;
    private final HttpStatusListeners httpStatusListeners;
    private final String name;
    private final TextMapPropagator propagator;
    private final Tracer tracer;

    private final HttpClientLogger requestLogger;
    private final JettyClientDiagnostics clientDiagnostics;
    private final ByteBufferPool.Sized sizedByteBufferPool;

    public JettyHttpClient()
    {
        this(new HttpClientConfig());
    }

    public JettyHttpClient(HttpClientConfig config)
    {
        this(uniqueName(), config);
    }

    public JettyHttpClient(String name, HttpClientConfig config)
    {
        this(name, config, ImmutableList.of());
    }

    public JettyHttpClient(
            String name,
            HttpClientConfig config,
            Iterable<? extends HttpRequestFilter> requestFilters)
    {
        this(name, config, requestFilters, Optional.empty(), Optional.empty());
    }

    public JettyHttpClient(
            String name,
            HttpClientConfig config,
            Iterable<? extends HttpRequestFilter> requestFilters,
            Iterable<? extends HttpStatusListener> httpStatusListeners)
    {
        this(name, config, requestFilters, NOOP_OPEN_TELEMETRY, NOOP_TRACER, Optional.empty(), Optional.empty(), httpStatusListeners);
    }

    public JettyHttpClient(
            String name,
            HttpClientConfig config,
            Iterable<? extends HttpRequestFilter> requestFilters,
            Optional<String> environment,
            Optional<SslContextFactory.Client> maybeSslContextFactory)
    {
        this(name, config, requestFilters, NOOP_OPEN_TELEMETRY, NOOP_TRACER, environment, maybeSslContextFactory);
    }

    public JettyHttpClient(
            String name,
            HttpClientConfig config,
            Iterable<? extends HttpRequestFilter> requestFilters,
            OpenTelemetry openTelemetry,
            Tracer tracer,
            Optional<String> environment,
            Optional<SslContextFactory.Client> maybeSslContextFactory)
    {
        this(name, config, requestFilters, openTelemetry, tracer, environment, maybeSslContextFactory, ImmutableList.of());
    }

    public JettyHttpClient(
            String name,
            HttpClientConfig config,
            Iterable<? extends HttpRequestFilter> requestFilters,
            OpenTelemetry openTelemetry,
            Tracer tracer,
            Optional<String> environment,
            Optional<SslContextFactory.Client> maybeSslContextFactory,
            Iterable<? extends HttpStatusListener> httpStatusListeners)
    {
        this.name = requireNonNull(name, "name is null");
        this.propagator = openTelemetry.getPropagators().getTextMapPropagator();
        this.tracer = requireNonNull(tracer, "tracer is null");

        requireNonNull(config, "config is null");
        requireNonNull(requestFilters, "requestFilters is null");
        requireNonNull(httpStatusListeners, "httpStatusListeners is null");

        maxResponseContentLength = config.getMaxResponseContentLength();
        requestTimeout = config.getRequestTimeout();
        idleTimeout = config.getIdleTimeout();
        recordRequestComplete = config.getRecordRequestComplete();
        resetConnectionsOnFailure = config.isResetConnectionsOnFailure();

        SslContextFactory.Client sslContextFactory = maybeSslContextFactory.orElseGet(() -> getSslContextFactory(config, environment));

        ClientConnector connector = new ClientConnector()
        {
            @Override
            protected void configure(SelectableChannel selectable)
                    throws IOException
            {
                super.configure(selectable);
                if (config.getTcpKeepAliveIdleTime().isPresent()) {
                    setKeepAlive(selectable, config.getTcpKeepAliveIdleTime().orElseThrow());
                }
            }
        };

        connector.setSelectors(config.getSelectorCount());
        connector.setSslContextFactory(sslContextFactory);

        httpClient = new HttpClient(getClientTransport(connector, config));
        httpClient.setName("http-client-" + name);

        // request and response buffer size
        httpClient.setRequestBufferSize(toIntExact(config.getRequestBufferSize().toBytes()));
        httpClient.setResponseBufferSize(toIntExact(config.getResponseBufferSize().toBytes()));
        httpClient.setMaxRequestHeadersSize(toIntExact(config.getMaxRequestHeaderSize().toBytes()));
        httpClient.setMaxResponseHeadersSize(toIntExact(config.getMaxResponseHeaderSize().toBytes()));

        httpClient.setMaxConnectionsPerDestination(config.getMaxConnectionsPerServer());
        httpClient.setMaxRequestsQueuedPerDestination(config.getMaxRequestsQueuedPerDestination());
        httpClient.setDestinationIdleTimeout(config.getDestinationIdleTimeout().toMillis());

        // disable cookies
        httpClient.setHttpCookieStore(new HttpCookieStore.Empty());

        // remove default user agent
        httpClient.setUserAgentField(null);

        // timeouts
        httpClient.setIdleTimeout(idleTimeout.toMillis());
        httpClient.setConnectTimeout(config.getConnectTimeout().toMillis());
        httpClient.setAddressResolutionTimeout(config.getConnectTimeout().toMillis());

        httpClient.setConnectBlocking(config.isConnectBlocking());

        HostAndPort socksProxy = config.getSocksProxy();
        if (socksProxy != null) {
            httpClient.getProxyConfiguration().addProxy(new Socks4Proxy(socksProxy.getHost(), socksProxy.getPortOrDefault(1080)));
        }
        HostAndPort httpProxy = config.getHttpProxy();
        if (httpProxy != null) {
            Address proxyAddress = new Address(httpProxy.getHost(), httpProxy.getPortOrDefault(8080));
            HttpProxy proxy = new HttpProxy(proxyAddress, config.isSecureProxy());
            httpClient.getProxyConfiguration().addProxy(proxy);
            if (config.getHttpProxyUser().isPresent() && config.getHttpProxyPassword().isPresent()) {
                httpClient.getAuthenticationStore().addAuthenticationResult(
                        new BasicResult(proxy.getURI(), PROXY_AUTHORIZATION, config.getHttpProxyUser().orElseThrow(), config.getHttpProxyPassword().orElseThrow()));
            }
        }

        ByteBufferPool byteBufferPool = createByteBufferPool(maxPooledBufferSize(config), config);
        this.sizedByteBufferPool = new ByteBufferPool.Sized(byteBufferPool, false, toIntExact(config.getResponseBufferSize().toBytes()));
        httpClient.setByteBufferPool(byteBufferPool);

        httpClient.setExecutor(createExecutor(name, config.getMinThreads(), config.getMaxThreads(), config.isUseVirtualThreads()));
        httpClient.setScheduler(createScheduler(name, config.getTimeoutConcurrency(), config.getTimeoutThreads()));
        httpClient.setStrictEventOrdering(config.isStrictEventOrdering());

        JettyAsyncSocketAddressResolver resolver = new JettyAsyncSocketAddressResolver(
                httpClient.getExecutor(),
                httpClient.getScheduler(),
                config.getConnectTimeout().toMillis());
        httpClient.setSocketAddressResolver((host, port, context, promise) -> {
            Optional<InetAddress> inetAddress = tryDecodeHostnameToAddress(host);
            if (inetAddress.isPresent()) {
                promise.succeeded(ImmutableList.of(new InetSocketAddress(inetAddress.orElseThrow(), port)));
                return;
            }
            resolver.resolve(host, port, context, promise);
        });

        // track connection statistics
        ConnectionStatistics connectionStats = new ConnectionStatistics();
        httpClient.addBean(connectionStats);
        this.connectionStats = new ConnectionStats(connectionStats);

        // configure logging
        this.logEnabled = config.isLogEnabled();
        if (logEnabled) {
            String logFilePath = Path.of(config.getLogPath(), "%s-http-client.log".formatted(name)).toAbsolutePath().toString();
            requestLogger = new DefaultHttpClientLogger(
                    logFilePath,
                    config.getLogHistory(),
                    config.getLogQueueSize(),
                    config.getLogBufferSize(),
                    config.getLogFlushInterval(),
                    config.getLogMaxFileSize().toBytes(),
                    config.isLogCompressionEnabled());
        }
        else {
            requestLogger = new NoopLogger();
        }

        // Registering decoder factories before start prevents Jetty from service-loading (and starting) all available codecs
        boolean decodersConfigured = configureContentDecoders(config);
        ContentDecoder.Factory placeholder = null;
        if (!decodersConfigured) {
            // Jetty service-loads and starts every codec when no decoder factory is registered. A placeholder
            // prevents that and is removed right after start, before any request can use it.
            placeholder = new ContentDecoder.Factory("placeholder")
            {
                @Override
                public Content.Source newDecoderContentSource(Content.Source contentSource)
                {
                    throw new UnsupportedOperationException();
                }
            };
            httpClient.getContentDecoderFactories().put(placeholder);
        }

        if (resetConnectionsOnFailure) {
            // Request attributes and request-local listeners are not copied to redirect requests.
            // A client-wide queued listener stamps every actual request, including each redirect.
            httpClient.getRequestListeners().addQueuedListener(request ->
                    request.attribute(RESET_EPOCH_KEY, currentEpoch(request.getURI())));
        }

        try {
            httpClient.start();

            if (placeholder != null) {
                httpClient.getContentDecoderFactories().clear();
                httpClient.getContentDecoderFactories().removeBean(placeholder);
            }
        }
        catch (Exception e) {
            // the constructor fails, so close() will never be called
            close();
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throwIfUnchecked(e);
            throw new RuntimeException(e);
        }

        this.clientDiagnostics = new JettyClientDiagnostics();

        this.requestFilters = ImmutableList.copyOf(requestFilters);
        this.httpStatusListeners = new HttpStatusListeners(ImmutableList.copyOf(httpStatusListeners));

        this.monitoredQueuedThreadPoolMBean = new MonitoredQueuedThreadPoolMBean((MonitoredQueuedThreadPool) httpClient.getExecutor());

        this.activeConnectionsPerDestination = new ConnectionPoolDistribution(
                httpClient,
                (distribution, connectionPool) -> distribution.add(connectionPool.getActiveConnectionCount()));

        this.idleConnectionsPerDestination = new ConnectionPoolDistribution(
                httpClient,
                (distribution, connectionPool) -> distribution.add(connectionPool.getIdleConnectionCount()));

        this.queuedRequestsPerDestination = new DestinationDistribution(
                httpClient,
                (distribution, destination) -> distribution.add(destination.getHttpExchanges().size()));

        this.currentQueuedTime = new RequestDistribution(httpClient, (distribution, listener, now) -> {
            long started = listener.getRequestStarted();
            if (started == 0) {
                started = now;
            }
            distribution.add(NANOSECONDS.toMillis(started - listener.getCreated()));
        });

        this.currentRequestTime = new RequestDistribution(httpClient, (distribution, listener, now) -> {
            long started = listener.getRequestStarted();
            if (started == 0) {
                return;
            }
            long finished = listener.getResponseFinished();
            if (finished == 0) {
                finished = now;
            }
            distribution.add(NANOSECONDS.toMillis(finished - started));
        });

        this.currentRequestSendTime = new RequestDistribution(httpClient, (distribution, listener, now) -> {
            long started = listener.getRequestStarted();
            if (started == 0) {
                return;
            }
            long requestSent = listener.getRequestFinished();
            if (requestSent == 0) {
                requestSent = now;
            }
            distribution.add(NANOSECONDS.toMillis(requestSent - started));
        });

        this.currentResponseWaitTime = new RequestDistribution(httpClient, (distribution, listener, now) -> {
            long requestSent = listener.getRequestFinished();
            if (requestSent == 0) {
                return;
            }
            long responseStarted = listener.getResponseStarted();
            if (responseStarted == 0) {
                responseStarted = now;
            }
            distribution.add(NANOSECONDS.toMillis(responseStarted - requestSent));
        });

        this.currentResponseProcessTime = new RequestDistribution(httpClient, (distribution, listener, now) -> {
            long responseStarted = listener.getResponseStarted();
            if (responseStarted == 0) {
                return;
            }
            long finished = listener.getResponseFinished();
            if (finished == 0) {
                finished = now;
            }
            distribution.add(NANOSECONDS.toMillis(finished - responseStarted));
        });
    }

    private boolean configureContentDecoders(HttpClientConfig config)
    {
        // Only providers of enabled codecs are instantiated, since their constructors may load native libraries
        ImmutableMap.Builder<String, String> builder = ImmutableMap.builder();
        if (config.isGzipCompressionEnabled()) {
            builder.put("org.eclipse.jetty.compression.gzip.GzipCompression", "gzip");
        }
        if (config.isBrotliCompressionEnabled()) {
            builder.put("org.eclipse.jetty.compression.brotli.BrotliCompression", "br");
        }
        if (config.isZstdCompressionEnabled()) {
            builder.put("org.eclipse.jetty.compression.zstandard.ZstandardCompression", "zstd");
        }

        Map<String, String> enabledProviders = builder.buildOrThrow();
        if (enabledProviders.isEmpty()) {
            return false;
        }

        ImmutableSet.Builder<String> loadedEncodingsBuilder = ImmutableSet.builderWithExpectedSize(enabledProviders.size());
        Iterator<ServiceLoader.Provider<Compression>> providers = ServiceLoader.load(Compression.class, JettyHttpClient.class.getClassLoader())
                .stream()
                .iterator();
        while (providers.hasNext()) {
            try {
                ServiceLoader.Provider<Compression> provider = providers.next();
                String providerName = provider.type().getName();
                if (!enabledProviders.containsKey(providerName)) {
                    continue;
                }
                Compression compression = provider.get();
                compression.setByteBufferPool(httpClient.getByteBufferPool());
                CompressionContentDecoderFactory factory = new CompressionContentDecoderFactory(compression);
                httpClient.getContentDecoderFactories().put(factory);
                loadedEncodingsBuilder.add(enabledProviders.get(providerName));
            }
            catch (ServiceConfigurationError e) {
                log.error(e, "Error loading http client compression providers");
            }
        }

        Set<String> loadedEncodings = loadedEncodingsBuilder.build();
        for (String encoding : enabledProviders.values()) {
            if (!loadedEncodings.contains(encoding)) {
                log.error("Http client compression '%s' is enabled but could not be loaded", encoding);
            }
        }
        return !loadedEncodings.isEmpty();
    }

    // Response bodies are copied out of pooled buffers. The pool holds network and decoder buffers.
    @VisibleForTesting
    static int maxPooledBufferSize(HttpClientConfig config)
    {
        return Stream.of(
                        config.getRequestBufferSize(),
                        config.getResponseBufferSize(),
                        config.getMaxRequestHeaderSize(),
                        config.getMaxResponseHeaderSize(),
                        config.getHttp2InputBufferSize())
                .mapToInt(size -> toIntExact(size.toBytes()))
                .reduce(config.isBrotliCompressionEnabled() ? MAX_BROTLI_BUFFER_SIZE : MIN_POOLED_BUFFER_SIZE, Math::max);
    }

    private ByteBufferPool createByteBufferPool(int maxBufferSize, HttpClientConfig config)
    {
        long maxHeapMemory = config.getMaxHeapMemory().toBytes();
        long maxOffHeapMemory = config.getMaxDirectMemory().toBytes();

        ArrayByteBufferPool pool = config.isTrackMemoryAllocations() ?
                new ArrayByteBufferPool.Tracking(
                        0,
                        maxBufferSize,
                        Integer.MAX_VALUE,
                        maxHeapMemory,
                        maxOffHeapMemory) :
                new ArrayByteBufferPool.Quadratic(
                        0,
                        maxBufferSize,
                        Integer.MAX_VALUE,
                        maxHeapMemory,
                        maxOffHeapMemory);
        pool.setStatisticsEnabled(true);
        return pool;
    }

    private HttpClientTransport getClientTransport(ClientConnector connector, HttpClientConfig config)
    {
        ImmutableList.Builder<ClientConnectionFactory.Info> protocols = ImmutableList.builder();
        if (config.isHttp2Enabled()) {
            HTTP2Client client = new HTTP2Client(connector);
            client.setInitialSessionRecvWindow(toIntExact(config.getHttp2InitialSessionReceiveWindowSize().toBytes()));
            client.setInitialStreamRecvWindow(toIntExact(config.getHttp2InitialStreamReceiveWindowSize().toBytes()));
            client.setInputBufferSize(toIntExact(config.getHttp2InputBufferSize().toBytes()));
            client.setMaxFrameSize(toIntExact(config.getHttp2MaxFrameSize().toBytes()));
            client.setStreamIdleTimeout(idleTimeout.toMillis());
            client.setSelectors(config.getSelectorCount());
            protocols.add(new ClientConnectionFactoryOverHTTP2.HTTP2(client));
        }

        protocols.add(HttpClientConnectionFactory.HTTP11);

        // The order of the protocols indicates the client's preference.
        // The first is the most preferred, the last is the least preferred, but
        // the protocol version to use can be explicitly specified in the request.
        return new HttpClientTransportDynamic(connector, protocols.build().toArray(new ClientConnectionFactory.Info[0]));
    }

    private static void setKeepAlive(SelectableChannel selectable, Duration tcpKeepAliveIdleTime)
            throws IOException
    {
        if (selectable instanceof NetworkChannel channel) {
            channel.setOption(StandardSocketOptions.SO_KEEPALIVE, true);
            channel.setOption(ExtendedSocketOptions.TCP_KEEPIDLE, toIntExact(tcpKeepAliveIdleTime.roundTo(SECONDS)));
        }
        else {
            throw new IOException("Not a NetworkChannel. Cannot enable keep alive for %s".formatted(selectable.getClass()));
        }
    }

    private static SslContextFactory.Client getSslContextFactory(HttpClientConfig config, Optional<String> environment)
    {
        SslContextFactory.Client sslContextFactory = new SslContextFactory.Client();
        sslContextFactory.setSNIProvider(JettyHttpClient::getSniServerNames);
        sslContextFactory.setEndpointIdentificationAlgorithm(config.isVerifyHostname() ? "HTTPS" : null);

        String keyStorePassword = requireNonNullElse(config.getKeyStorePassword(), "");
        KeyStore keyStore = null;
        if (config.getKeyStorePath() != null) {
            keyStore = loadKeyStore(config.getKeyStorePath(), config.getKeyStorePassword());
            sslContextFactory.setKeyStore(keyStore);
            sslContextFactory.setKeyStorePassword(keyStorePassword);
        }

        if (config.getTrustStorePath() != null || config.getAutomaticHttpsSharedSecret() != null) {
            KeyStore trustStore = loadTrustStore(config.getTrustStorePath(), config.getTrustStorePassword());
            if (config.getAutomaticHttpsSharedSecret() != null) {
                addClientTrust(config.getAutomaticHttpsSharedSecret(), trustStore, environment
                        .orElseThrow(() -> new IllegalArgumentException("Environment must be provided when automatic HTTPS is enabled")));
            }
            sslContextFactory.setTrustStore(trustStore);
            sslContextFactory.setTrustStorePassword("");
        }
        else if (keyStore != null) {
            // Backwards compatibility for with Jetty's internal behavior
            sslContextFactory.setTrustStore(keyStore);
            sslContextFactory.setTrustStorePassword(keyStorePassword);
        }

        sslContextFactory.setSecureRandomAlgorithm(config.getSecureRandomAlgorithm());
        List<String> includedCipherSuites = config.getHttpsIncludedCipherSuites();
        List<String> excludedCipherSuites = config.getHttpsExcludedCipherSuites();
        sslContextFactory.setIncludeCipherSuites(includedCipherSuites.toArray(new String[0]));
        sslContextFactory.setExcludeCipherSuites(excludedCipherSuites.toArray(new String[0]));

        return sslContextFactory;
    }

    private static List<SNIServerName> getSniServerNames(SSLEngine sslEngine, List<SNIServerName> serverNames)
    {
        // work around the JDK TLS implementation not allowing single label domains
        if (serverNames.isEmpty()) {
            String host = sslEngine.getPeerHost();
            if (host != null && !isInetAddress(host) && !host.contains(".")) {
                try {
                    return List.of(new SNIHostName(host));
                }
                catch (IllegalArgumentException ignored) {
                }
            }
        }
        return serverNames;
    }

    private static KeyStore loadKeyStore(String keystorePath, String keystorePassword)
    {
        requireNonNull(keystorePath, "keystorePath is null");
        try {
            File keyStoreFile = new File(keystorePath);
            if (PemReader.isPem(keyStoreFile)) {
                return PemReader.loadKeyStore(keyStoreFile, keyStoreFile, Optional.ofNullable(keystorePassword), true);
            }
        }
        catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException("Error loading PEM key store: " + keystorePath, e);
        }

        try (InputStream in = new FileInputStream(keystorePath)) {
            KeyStore keyStore = KeyStore.getInstance("JKS");
            keyStore.load(in, keystorePassword.toCharArray());
            return keyStore;
        }
        catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException("Error loading Java key store: " + keystorePath, e);
        }
    }

    private static KeyStore loadTrustStore(String truststorePath, String truststorePassword)
    {
        if (truststorePath == null) {
            try {
                KeyStore keyStore = KeyStore.getInstance("JKS");
                keyStore.load(null, new char[0]);
                return keyStore;
            }
            catch (GeneralSecurityException | IOException e) {
                throw new RuntimeException(e);
            }
        }

        try {
            File keyStoreFile = new File(truststorePath);
            if (PemReader.isPem(keyStoreFile)) {
                return PemReader.loadTrustStore(keyStoreFile);
            }
        }
        catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException("Error loading PEM trust store: " + truststorePath, e);
        }

        try (InputStream in = new FileInputStream(truststorePath)) {
            KeyStore keyStore = KeyStore.getInstance("JKS");
            keyStore.load(in, truststorePassword == null ? null : truststorePassword.toCharArray());
            return keyStore;
        }
        catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException("Error loading Java trust store: " + truststorePath, e);
        }
    }

    private static MonitoredQueuedThreadPool createExecutor(String name, int minThreads, int maxThreads, boolean useVirtualThreads)
    {
        try {
            MonitoredQueuedThreadPool pool = new MonitoredQueuedThreadPool(maxThreads, minThreads, 60000, null);
            pool.setName("http-client-" + name);
            pool.setDaemon(true);
            pool.start();
            pool.setStopTimeout(2000);
            pool.setDetailedDump(true);

            if (useVirtualThreads) {
                VirtualThreadPool virtualExecutor = new VirtualThreadPool();
                virtualExecutor.setMaxConcurrentTasks(maxThreads);
                virtualExecutor.setName("http-client-" + name + "#v");
                virtualExecutor.setDetailedDump(true);
                pool.setVirtualThreadsExecutor(virtualExecutor);
            }
            return pool;
        }
        catch (Exception e) {
            throwIfUnchecked(e);
            throw new RuntimeException(e);
        }
    }

    private static Scheduler createScheduler(String name, int timeoutConcurrency, int timeoutThreads)
    {
        Scheduler scheduler;
        String threadName = "http-client-" + name + "-scheduler";
        if ((timeoutConcurrency == 1) && (timeoutThreads == 1)) {
            scheduler = new ScheduledExecutorScheduler(threadName, true);
        }
        else {
            checkArgument(timeoutConcurrency >= 1, "timeoutConcurrency must be at least one");
            int threads = max(1, timeoutThreads / timeoutConcurrency);
            scheduler = new ConcurrentScheduler(timeoutConcurrency, threads, threadName);
        }

        try {
            scheduler.start();
        }
        catch (Exception e) {
            throwIfUnchecked(e);
            throw new RuntimeException(e);
        }

        return scheduler;
    }

    @Override
    public <T, E extends Exception> T execute(Request request, ResponseHandler<T, E> responseHandler)
            throws E
    {
        request = applyRequestFilters(request);

        Span span = startSpan(request);
        request = injectTracing(request, span);

        try {
            InternalResponse<T> internalResponse = internalExecute(request, OptionalLong.of(getMaxResponseContentLength(request).toBytes()), responseHandler::handleException, span);
            return switch (internalResponse) {
                case InternalExceptionResponse(T exceptionResponse) -> exceptionResponse;
                case InternalStandardResponse(JettyResponse jettyResponse, Runnable completionHandler) -> {
                    try {
                        yield responseHandler.handle(request, jettyResponse);
                    }
                    finally {
                        completionHandler.run();
                    }
                }
            };
        }
        catch (Throwable t) {
            span.setStatus(StatusCode.ERROR, t.getMessage());
            span.recordException(t, Attributes.of(EXCEPTION_ESCAPED, true));
            throw t;
        }
        finally {
            span.end();
        }
    }

    @Override
    public StreamingResponse executeStreaming(Request request)
    {
        request = applyRequestFilters(request);

        Span span = startSpan(request);
        request = injectTracing(request, span);

        ExceptionHandler<StreamingResponse, RuntimeException> exceptionHandler = (r, exception) -> {
            try {
                span.setStatus(StatusCode.ERROR, exception.getMessage());
                span.recordException(exception, Attributes.of(EXCEPTION_ESCAPED, true));

                throw propagate(r, exception);
            }
            finally {
                span.end();
            }
        };

        return switch (internalExecute(request, OptionalLong.empty(), exceptionHandler, span)) {
            case InternalExceptionResponse(StreamingResponse exceptionResponse) -> exceptionResponse;
            case InternalStandardResponse(JettyResponse jettyResponse, Runnable completionHandler) -> new StreamingResponse()
            {
                @Override
                public io.airlift.http.client.HttpVersion getHttpVersion()
                {
                    return jettyResponse.getHttpVersion();
                }

                @Override
                public int getStatusCode()
                {
                    return jettyResponse.getStatusCode();
                }

                @Override
                public ListMultimap<HeaderName, String> getHeaders()
                {
                    return jettyResponse.getHeaders();
                }

                @Override
                public Content getContent()
                {
                    return jettyResponse.getContent();
                }

                @Override
                public InputStream getInputStream()
                {
                    return jettyResponse.getInputStream();
                }

                @Override
                public long getBytesRead()
                {
                    return jettyResponse.getBytesRead();
                }

                @Override
                public void close()
                {
                    try {
                        completionHandler.run();
                    }
                    finally {
                        span.end();
                    }
                }
            };
        };
    }

    @FunctionalInterface
    private interface ExceptionHandler<T, E extends Exception>
    {
        T handleException(Request request, Exception exception)
                throws E;
    }

    @SuppressWarnings("unused")
    private sealed interface InternalResponse<T> {}

    private record InternalExceptionResponse<T>(T exceptionResponse)
            implements InternalResponse<T>
    {
        private InternalExceptionResponse
        {
            requireNonNull(exceptionResponse, "exceptionResponse is null");
        }
    }

    private record InternalStandardResponse<T>(JettyResponse jettyResponse, Runnable completionHandler)
            implements InternalResponse<T>
    {
        private InternalStandardResponse
        {
            requireNonNull(jettyResponse, "jettyResponse is null");
            requireNonNull(completionHandler, "completionHandler is null");
        }
    }

    private <T, E extends Exception> InternalResponse<T> internalExecute(Request request, OptionalLong maxResponseContentLength, ExceptionHandler<T, E> exceptionHandler, Span span)
            throws E
    {
        long requestStart = System.nanoTime();

        // create jetty request and response listener
        RequestContext context = buildRequestContext(request);
        long requestEpoch = currentEpoch(request.getUri());

        InputStreamResponseListener listener = new InputStreamResponseListener();
        // fire the request
        context.request().send(listener);

        // wait for response to begin
        Response response;
        try {
            response = listener.get(httpClient.getIdleTimeout(), MILLISECONDS);
        }
        catch (InterruptedException e) {
            stats.recordRequestFailed();
            requestLogger.log(context.info(), ResponseInfo.failed(Optional.empty(), Optional.of(e)));
            context.request().abort(e);
            IO.close(listener);
            Thread.currentThread().interrupt();
            return new InternalExceptionResponse<>(exceptionHandler.handleException(request, e));
        }
        catch (TimeoutException e) {
            stats.recordRequestFailed();
            requestLogger.log(context.info(), ResponseInfo.failed(Optional.empty(), Optional.of(e)));
            context.request().abort(e);
            IO.close(listener);
            resetConnectionsOnFailure(request.getUri(), lastRequest(context.request()), requestEpoch, e);
            return new InternalExceptionResponse<>(exceptionHandler.handleException(request, e));
        }
        catch (ExecutionException e) {
            stats.recordRequestFailed();
            requestLogger.log(context.info(), ResponseInfo.failed(Optional.empty(), Optional.of(e)));
            IO.close(listener);
            Throwable cause = e.getCause();
            resetConnectionsOnFailure(request.getUri(), lastRequest(context.request()), requestEpoch, cause);
            if (cause instanceof Exception) {
                return new InternalExceptionResponse<>(exceptionHandler.handleException(request, (Exception) cause));
            }
            return new InternalExceptionResponse<>(exceptionHandler.handleException(request, new RuntimeException(cause)));
        }

        // record attributes
        span.setAttribute(HttpAttributes.HTTP_RESPONSE_STATUS_CODE, response.getStatus());

        // negotiated http version
        span.setAttribute(NetworkAttributes.NETWORK_PROTOCOL_NAME, "HTTP"); // https://osi-model.com/application-layer/
        span.setAttribute(NetworkAttributes.NETWORK_PROTOCOL_VERSION, getHttpVersion(response.getVersion()));

        if (request.getBodyGenerator() != null) {
            span.setAttribute(HttpIncubatingAttributes.HTTP_REQUEST_BODY_SIZE, context.sizeListener().getBytes());
        }

        // process response
        long responseStart = System.nanoTime();

        try {
            InputStream inputStream = new TransportFailureInputStream(
                    listener.getInputStream(),
                    failure -> resetConnectionsOnFailure(request.getUri(), response.getRequest(), requestEpoch, failure));
            if (maxResponseContentLength.isPresent()) {
                inputStream = new ThrowingLimitingInputStream(inputStream, maxResponseContentLength.orElseThrow());
            }
            JettyResponse jettyResponse = new JettyResponse(new JettyResponseMetadata(response), inputStream);
            Runnable completionHandler = buildCompletionHandler(request, listener, span, jettyResponse, context.sizeListener(), requestStart, responseStart);
            return new InternalStandardResponse<>(jettyResponse, completionHandler);
        }
        catch (Throwable e) {
            Runnable completionHandler = buildCompletionHandler(request, listener, span, null, context.sizeListener(), requestStart, responseStart);
            try {
                throw propagate(request, e);
            }
            finally {
                completionHandler.run();
            }
        }
    }

    private Runnable buildCompletionHandler(Request request, InputStreamResponseListener listener, Span span, JettyResponse jettyResponse, RequestSizeListener requestSize, long requestStart, long responseStart)
    {
        return () -> {
            IO.close(listener);
            if (jettyResponse != null) {
                try {
                    jettyResponse.getInputStream().close();
                }
                catch (IOException ignored) {
                    // ignore errors closing the stream
                }
                span.setAttribute(HttpIncubatingAttributes.HTTP_RESPONSE_BODY_SIZE, jettyResponse.getBytesRead());
            }
            if (recordRequestComplete) {
                recordRequestComplete(stats, request, requestSize.getBytes(), requestStart, jettyResponse, responseStart);
            }
        };
    }

    static String getHttpVersion(HttpVersion version)
    {
        // According to the RFCs:
        return switch (version) {
            case HTTP_0_9 -> "0.9"; // https://datatracker.ietf.org/doc/html/rfc1945
            case HTTP_1_0 -> "1.0"; // https://datatracker.ietf.org/doc/html/rfc1945
            case HTTP_1_1 -> "1.1"; // https://datatracker.ietf.org/doc/html/rfc2616
            case HTTP_2 -> "2"; // https://datatracker.ietf.org/doc/html/rfc9113
            case HTTP_3 -> "3"; // https://datatracker.ietf.org/doc/html/rfc9114
        };
    }

    @Override
    public <T, E extends Exception> HttpResponseFuture<T> executeAsync(Request request, ResponseHandler<T, E> responseHandler)
    {
        return executeAsync(request, new BufferingResponseHandler<>(responseHandler));
    }

    @Override
    public <T, E extends Exception> HttpResponseFuture<T> executeAsync(Request request, StreamingResponseHandler<T, E> responseHandler)
    {
        requireNonNull(request, "request is null");
        requireNonNull(responseHandler, "responseHandler is null");

        try {
            request = applyRequestFilters(request);
        }
        catch (RuntimeException e) {
            startSpan(request)
                    .setStatus(StatusCode.ERROR, e.getMessage())
                    .recordException(e, Attributes.of(EXCEPTION_ESCAPED, true))
                    .end();
            return new FailedHttpResponseFuture<>(e);
        }

        Span span = startSpan(request);
        request = injectTracing(request, span);

        RequestContext jettyRequest = buildRequestContext(request);

        DataSize maxResponseContentLength = getMaxResponseContentLength(request);
        URI initialUri = request.getUri();
        long initialRequestEpoch = currentEpoch(initialUri);
        JettyResponseFuture<T, E> future = new JettyResponseFuture<>(
                request,
                jettyRequest.request(),
                jettyRequest.sizeListener()::getBytes,
                responseHandler,
                span,
                stats,
                recordRequestComplete,
                (failedRequest, failure) -> resetConnectionsOnFailure(initialUri, failedRequest, initialRequestEpoch, failure));
        JettyResponseListener<T, E> listener = new JettyResponseListener<>(jettyRequest.request(), future, Ints.saturatedCast(maxResponseContentLength.toBytes()));

        try {
            return listener.send();
        }
        catch (RuntimeException e) {
            if (!(e instanceof RejectedExecutionException)) {
                e = new RejectedExecutionException(e);
            }
            // normally this is a rejected execution exception because the client has been closed
            requestLogger.log(jettyRequest.info(), ResponseInfo.failed(Optional.empty(), Optional.of(e)));
            future.failed(jettyRequest.request(), e);
            return future;
        }
    }

    private Request applyRequestFilters(Request request)
    {
        for (HttpRequestFilter requestFilter : requestFilters) {
            request = requestFilter.filterRequest(request);
        }
        return request;
    }

    private Span startSpan(Request request)
    {
        if (!tracer.isEnabled() && request.getSpanBuilder().isEmpty()) {
            // the span a noop tracer would return, without building its name and attributes
            return Span.wrap(Span.current().getSpanContext());
        }

        int port = normalizePort(request.getUri().getScheme(), request.getUri().getPort());
        return request.getSpanBuilder()
                .orElseGet(() -> tracer.spanBuilder(name + " " + request.getMethod()))
                .setSpanKind(SpanKind.CLIENT)
                .setAttribute(CLIENT_NAME, name)
                .setAttribute(UrlAttributes.URL_FULL, sanitizeUri(request.getUri()).toString())
                .setAttribute(HttpAttributes.HTTP_REQUEST_METHOD, request.getMethod())
                .setAttribute(ServerAttributes.SERVER_ADDRESS, request.getUri().getHost())
                .setAttribute(ServerAttributes.SERVER_PORT, (long) port)
                .startSpan();
    }

    @SuppressWarnings("DataFlowIssue")
    private Request injectTracing(Request request, Span span)
    {
        // a propagator that injects no headers (e.g. noop telemetry) does not need the request rebuilt
        if (propagator.fields().isEmpty()) {
            return request;
        }
        Context context = Context.current().with(span);
        Request.Builder builder = Request.Builder.fromRequest(request);
        propagator.inject(context, builder, (carrier, headerName, value) -> carrier.addHeader(HeaderName.of(headerName), value));
        return builder.build();
    }

    private RequestContext buildRequestContext(Request finalRequest)
    {
        long requestTime = System.currentTimeMillis();
        HttpRequest jettyRequest = (HttpRequest) httpClient.newRequest(finalRequest.getUri());
        finalRequest.getHttpVersion().ifPresent(version -> {
            switch (version) {
                case HTTP_1 -> jettyRequest.version(HttpVersion.HTTP_1_1);
                case HTTP_2 -> jettyRequest.version(HttpVersion.HTTP_2);
                case HTTP_3 -> jettyRequest.version(HttpVersion.HTTP_3);
            }
        });

        jettyRequest.method(finalRequest.getMethod());
        jettyRequest.headers(headers -> finalRequest.getHeaders().forEach(((headerName, values) -> headers.add(headerName.toString(), values))));
        BodyGenerator bodyGenerator = finalRequest.getBodyGenerator();
        if (bodyGenerator != null) {
            switch (bodyGenerator) {
                case StaticBodyGenerator generator -> jettyRequest.body(new BytesRequestContent(generator.getBody()));
                case ByteBufferBodyGenerator generator -> jettyRequest.body(new ByteBufferRequestContent(generator.getByteBuffers()));
                case FileBodyGenerator generator -> jettyRequest.body(new PathRequestContent(generator.getContentType().toString(), generator.getPath(), sizedByteBufferPool));
                case StreamingBodyGenerator generator -> jettyRequest.body(new InputStreamRequestContent(generator.contentType(), generator.source(), sizedByteBufferPool));
            }
        }

        jettyRequest.followRedirects(finalRequest.isFollowRedirects());

        // timeouts
        jettyRequest.timeout(finalRequest.getRequestTimeout().orElse(requestTimeout).toMillis(), MILLISECONDS);
        jettyRequest.idleTimeout(finalRequest.getIdleTimeout().orElse(idleTimeout).toMillis(), MILLISECONDS);

        // Add stats collecting listener
        // Response listeners here take no content events, so Jetty runs response handlers off the thread reading the HTTP/2 connection
        JettyRequestListener requestListener = new JettyRequestListener(finalRequest.getUri());
        jettyRequest.onRequestListener(requestListener);
        jettyRequest.onResponseBegin(requestListener);
        jettyRequest.onComplete(requestListener);
        jettyRequest.attribute(STATS_KEY, requestListener);

        // Add diagnostics listener
        jettyRequest.onComplete(new DiagnosticListener());

        // Add http status listeners
        jettyRequest.onResponseBegin(httpStatusListeners);

        // Add log listener
        if (logEnabled) {
            HttpClientLoggingListener httpClientLoggingListener = new HttpClientLoggingListener(jettyRequest, requestTime, requestLogger);
            jettyRequest.onRequestListener(httpClientLoggingListener);
            jettyRequest.onResponseBegin(httpClientLoggingListener);
            jettyRequest.onComplete(httpClientLoggingListener);
        }

        // Add request size listener
        RequestSizeListener requestSizeListener = new RequestSizeListener();
        jettyRequest.onRequestContent(requestSizeListener);

        return new RequestContext(jettyRequest, RequestInfo.from(jettyRequest, requestTime), requestSizeListener, requestTime);
    }

    private record RequestContext(HttpRequest request, RequestInfo info, RequestSizeListener sizeListener, long timestamp) {}

    private boolean shouldBeDiagnosed(Result result)
    {
        return Throwables.getCausalChain(result.getFailure()).stream()
                .anyMatch(e ->
                        e instanceof TimeoutException ||
                                e instanceof RejectedExecutionException ||
                                e instanceof InterruptedException ||
                                e instanceof IllegalArgumentException ||
                                e instanceof IllegalStateException);
    }

    private DataSize getMaxResponseContentLength(Request request)
    {
        return request.getMaxResponseContentLength()
                .map(value -> {
                    checkArgument(
                            value.compareTo(this.maxResponseContentLength) <= 0,
                            "Request's maxResponseContentLength (%s) must be less than or equal to maxResponseContentLength (%s)",
                            value,
                            this.maxResponseContentLength);
                    return value;
                })
                .orElse(this.maxResponseContentLength);
    }

    public List<HttpRequestFilter> getRequestFilters()
    {
        return requestFilters;
    }

    public List<HttpStatusListener> getStatusListeners()
    {
        return httpStatusListeners.httpStatusListeners();
    }

    public long getRequestTimeoutMillis()
    {
        return requestTimeout.toMillis();
    }

    @VisibleForTesting
    public boolean isResetConnectionsOnFailure()
    {
        return resetConnectionsOnFailure;
    }

    @Managed
    public long getResetConnectionCount()
    {
        return resetCount.get();
    }

    @Override
    @Managed
    @Flatten
    public RequestStats getStats()
    {
        return stats;
    }

    private static org.eclipse.jetty.client.Request lastRequest(HttpRequest initialRequest)
    {
        HttpExchange lastExchange = initialRequest.getConversation().getExchanges().peekLast();
        return lastExchange == null ? initialRequest : lastExchange.getRequest();
    }

    private long currentEpoch(URI uri)
    {
        if (!resetConnectionsOnFailure) {
            return 0;
        }
        try {
            return resetEpochs.getUnchecked(OriginKey.from(uri)).get();
        }
        catch (RuntimeException e) {
            log.debug(e, "Failed to resolve reset epoch for %s", uri);
            return 0;
        }
    }

    private void resetConnectionsOnFailure(URI initialUri, org.eclipse.jetty.client.Request failedRequest, long initialRequestEpoch, Throwable failure)
    {
        // must never throw: this runs on the failure path of sync and async requests,
        // an exception here would replace the original failure or hang the future
        try {
            doResetConnectionsOnFailure(initialUri, failedRequest, initialRequestEpoch, failure);
        }
        catch (Throwable t) {
            log.warn(t, "Unexpected error while resetting connections after transport failure");
        }
    }

    private void doResetConnectionsOnFailure(URI initialUri, org.eclipse.jetty.client.Request failedRequest, long initialRequestEpoch, Throwable failure)
    {
        if (!resetConnectionsOnFailure || isClosed() || !isTransportFailure(failure)) {
            return;
        }

        URI failedUri = failedRequest.getURI();
        OriginKey failedOrigin = OriginKey.from(failedUri);
        OriginKey initialOrigin = OriginKey.from(initialUri);
        Long failedRequestEpoch = (Long) failedRequest.getAttributes().get(RESET_EPOCH_KEY);
        long expectedEpoch;
        if (failedRequestEpoch != null) {
            expectedEpoch = failedRequestEpoch;
        }
        else if (failedOrigin.equals(initialOrigin)) {
            // A failure can happen before the initial request is queued.
            expectedEpoch = initialRequestEpoch;
        }
        else {
            // Never adopt a redirected origin's current epoch at failure time: another
            // failure may already have reset it and created replacement connections.
            return;
        }
        AtomicLong epoch = resetEpochs.getUnchecked(failedOrigin);

        // Epochs are even when idle and odd while a reset is in progress. Only the first
        // failure of an idle epoch may reset: a stale callback fails the CAS before any
        // connection is touched, and a request that started while a reset was in progress
        // carries an odd epoch and is rejected by the parity check, so neither can close
        // freshly rebuilt connections.
        if ((expectedEpoch & 1L) != 0L || !epoch.compareAndSet(expectedEpoch, expectedEpoch + 1)) {
            return;
        }

        ConnectionResetResult result;
        long settledEpoch;
        try {
            result = resetConnections(failedOrigin);
        }
        catch (Throwable t) {
            result = new ConnectionResetResult(0, t);
        }
        finally {
            // settle to a fresh value from the shared base: replacement entries created after
            // an eviction are also taken from this base, so settled epochs are unique and a
            // callback holding a pre-eviction epoch can never match a replacement entry
            settledEpoch = resetEpochBase.getAndAdd(2);
            epoch.set(settledEpoch);
        }
        if (result.failure() != null) {
            log.warn(result.failure(), "Failed to reset connections to %s after transport failure", failedOrigin);
            if (failure != null && failure != result.failure()) {
                failure.addSuppressed(result.failure());
            }
        }
        if (result.closedCount() > 0) {
            resetCount.incrementAndGet();
            List<Throwable> causes = getCausalChain(failure);
            log.info("Closed %s connections to %s after transport failure %s, epoch %s",
                    result.closedCount(),
                    failedOrigin,
                    causes.get(causes.size() - 1).getClass().getName(),
                    settledEpoch);
        }
        else {
            log.debug("No connections to close for %s after transport failure, epoch %s", failedOrigin, settledEpoch);
        }
    }

    @VisibleForTesting
    static boolean isTransportFailure(Throwable failure)
    {
        if (failure == null) {
            return false;
        }
        List<Throwable> causes = getCausalChain(failure);
        if (causes.stream().anyMatch(cause -> cause instanceof CancellationException
                || cause instanceof RequestCancelledException
                || cause instanceof InterruptedException
                // InputStreamResponseListener converts an interrupted body read to this exact type.
                || cause.getClass() == InterruptedIOException.class
                || cause instanceof RejectedExecutionException
                || cause instanceof ResponseTooLargeException
                || cause instanceof Error)) {
            return false;
        }
        return causes.stream().anyMatch(cause -> cause instanceof IOException || cause instanceof TimeoutException);
    }

    private ConnectionResetResult resetConnections(OriginKey origin)
    {
        List<HttpDestination> destinations = httpClient.getDestinations().stream()
                .filter(HttpDestination.class::isInstance)
                .map(HttpDestination.class::cast)
                .filter(destination -> origin.matches(destination))
                .collect(toImmutableList());

        int closedCount = 0;
        Throwable closeFailure = null;
        for (HttpDestination destination : destinations) {
            if (!(destination.getConnectionPool() instanceof AbstractConnectionPool pool)) {
                continue;
            }
            Set<Connection> connections = getConnections(pool).stream()
                    .collect(Collectors.toCollection(() -> Collections.newSetFromMap(new IdentityHashMap<>())));
            for (Connection connection : connections) {
                try {
                    pool.remove(connection);
                }
                catch (Throwable t) {
                    if (closeFailure == null) {
                        closeFailure = t;
                    }
                }
                try {
                    IO.close(connection);
                }
                catch (Throwable t) {
                    if (closeFailure == null) {
                        closeFailure = t;
                    }
                }
                if (connection instanceof HttpConnectionOverHTTP2 http2Connection
                        && http2Connection.getSession() instanceof HTTP2Session session) {
                    try {
                        IO.close(session.getEndPoint());
                    }
                    catch (Throwable t) {
                        if (closeFailure == null) {
                            closeFailure = t;
                        }
                    }
                }
                closedCount++;
            }
        }
        return new ConnectionResetResult(closedCount, closeFailure);
    }

    private record OriginKey(String scheme, String host, int port)
    {
        private static OriginKey from(URI uri)
        {
            requireNonNull(uri, "uri is null");
            String scheme = requireNonNull(uri.getScheme(), "uri scheme is null");
            String host = requireNonNull(uri.getHost(), "uri host is null");
            return new OriginKey(scheme.toLowerCase(Locale.ROOT), host.toLowerCase(Locale.ROOT), normalizePort(scheme, uri.getPort()));
        }

        private boolean matches(HttpDestination destination)
        {
            return scheme.equals(destination.getOrigin().getScheme().toLowerCase(Locale.ROOT))
                    && host.equals(destination.getOrigin().getAddress().getHost().toLowerCase(Locale.ROOT))
                    && port == destination.getOrigin().getAddress().getPort();
        }

        @Override
        public String toString()
        {
            return scheme + "://" + host + ":" + port;
        }
    }

    private record ConnectionResetResult(int closedCount, Throwable failure) {}

    @Managed
    @Nested
    public MonitoredQueuedThreadPoolMBean getThreadPool()
    {
        return monitoredQueuedThreadPoolMBean;
    }

    @Managed
    @Nested
    public ConnectionStats getConnectionStats()
    {
        return connectionStats;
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
    @Nested
    public CachedDistribution getCurrentQueuedTime()
    {
        return currentQueuedTime;
    }

    @Managed
    @Nested
    public CachedDistribution getCurrentRequestTime()
    {
        return currentRequestTime;
    }

    @Managed
    @Nested
    public CachedDistribution getCurrentRequestSendTime()
    {
        return currentRequestSendTime;
    }

    @Managed
    @Nested
    public CachedDistribution getCurrentResponseWaitTime()
    {
        return currentResponseWaitTime;
    }

    @Managed
    @Nested
    public CachedDistribution getCurrentResponseProcessTime()
    {
        return currentResponseProcessTime;
    }

    @Managed
    public String getLeakedBuffers()
    {
        if (httpClient.getByteBufferPool() instanceof ArrayByteBufferPool.Tracking tracking) {
            return tracking.dumpLeaks();
        }
        return "n/a";
    }

    @Managed
    public String dump()
    {
        return httpClient.dump();
    }

    @Managed
    public void dumpStdErr()
    {
        httpClient.dumpStdErr();
    }

    @Managed
    public String dumpAllDestinations()
    {
        return "URI\tqueued\trequest\twait\tresponse\n" +
                httpClient.getDestinations().stream()
                        .map(JettyHttpClient::dumpDestination)
                        .collect(Collectors.joining("\n"));
    }

    @Managed
    public int getLoggerQueueSize()
    {
        return requestLogger.getQueueSize();
    }

    private static String dumpDestination(Destination destination)
    {
        long now = System.nanoTime();
        return getRequestListenersForDestination(destination).stream()
                .map(listener -> dumpRequest(now, listener))
                .sorted()
                .collect(Collectors.joining("\n"));
    }

    static List<JettyRequestListener> getRequestListenersForDestination(Destination destination)
    {
        return getRequestForDestination(destination).stream()
                .map(request -> request.getAttributes().get(STATS_KEY))
                .map(JettyRequestListener.class::cast)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    private static List<org.eclipse.jetty.client.Request> getRequestForDestination(Destination destination)
    {
        HttpDestination httpDestination = (HttpDestination) destination;
        Queue<HttpExchange> httpExchanges = httpDestination.getHttpExchanges();

        List<org.eclipse.jetty.client.Request> requests = httpExchanges.stream()
                .map(HttpExchange::getRequest)
                .collect(Collectors.toList());

        getActiveConnections((AbstractConnectionPool) httpDestination.getConnectionPool()).stream()
                .filter(HttpConnectionOverHTTP.class::isInstance)
                .map(HttpConnectionOverHTTP.class::cast)
                .map(connection -> connection.getHttpChannel().getHttpExchange())
                .filter(Objects::nonNull)
                .forEach(exchange -> requests.add(exchange.getRequest()));

        return requests.stream()
                .filter(Objects::nonNull)
                .collect(toImmutableList());
    }

    private static String dumpRequest(long now, JettyRequestListener listener)
    {
        long created = listener.getCreated();
        long requestStarted = listener.getRequestStarted();
        if (requestStarted == 0) {
            requestStarted = now;
        }
        long requestFinished = listener.getRequestFinished();
        if (requestFinished == 0) {
            requestFinished = now;
        }
        long responseStarted = listener.getResponseStarted();
        if (responseStarted == 0) {
            responseStarted = now;
        }
        long finished = listener.getResponseFinished();
        if (finished == 0) {
            finished = now;
        }
        return "%s\t%.1f\t%.1f\t%.1f\t%.1f".formatted(
                listener.getUri(),
                nanosToMillis(requestStarted - created),
                nanosToMillis(requestFinished - requestStarted),
                nanosToMillis(responseStarted - requestFinished),
                nanosToMillis(finished - responseStarted));
    }

    private static double nanosToMillis(long nanos)
    {
        return new Duration(nanos, NANOSECONDS).getValue(MILLISECONDS);
    }

    @PreDestroy
    @Override
    public void close()
    {
        // client must be destroyed before the pools or
        // you will create a several second busy wait loop
        closeQuietly(httpClient);
        closeQuietly((LifeCycle) httpClient.getExecutor());
        closeQuietly(httpClient.getScheduler());
        requestLogger.close();
    }

    @Override
    public boolean isClosed()
    {
        return !httpClient.isRunning();
    }

    @Override
    public String toString()
    {
        return toStringHelper(this)
                .addValue(name)
                .toString();
    }

    private static void closeQuietly(LifeCycle service)
    {
        try {
            if (service != null) {
                service.stop();
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        catch (Exception ignored) {
        }
    }

    private static String uniqueName()
    {
        return "anonymous" + NAME_COUNTER.incrementAndGet();
    }

    static void recordRequestComplete(RequestStats requestStats, Request request, long requestBytes, long requestStart, JettyResponse response, long responseStart)
    {
        if (response == null) {
            return;
        }
        recordRequestComplete(requestStats, request, requestBytes, requestStart, response.getStatusCode(), response.getBytesRead(), responseStart);
    }

    static void recordRequestComplete(RequestStats requestStats, Request request, long requestBytes, long requestStart, int statusCode, long responseBytes, long responseStart)
    {
        Duration responseProcessingTime = Duration.nanosSince(responseStart);
        Duration requestProcessingTime = new Duration(responseStart - requestStart, NANOSECONDS);

        requestStats.recordResponseReceived(
                request.getMethod(),
                statusCode,
                requestBytes,
                responseBytes,
                requestProcessingTime,
                responseProcessingTime);
    }

    private static class RequestSizeListener
            implements org.eclipse.jetty.client.Request.ContentListener
    {
        private long bytes;

        @Override
        public void onContent(org.eclipse.jetty.client.Request request, ByteBuffer content)
        {
            bytes += content.remaining();
        }

        public long getBytes()
        {
            return bytes;
        }
    }

    private record HttpStatusListeners(List<HttpStatusListener> httpStatusListeners)
            implements Response.BeginListener
    {
        private HttpStatusListeners
        {
            httpStatusListeners = ImmutableList.copyOf(httpStatusListeners);
        }

        @Override
        public void onBegin(Response response)
        {
            httpStatusListeners.forEach(listener -> {
                try {
                    listener.statusReceived(response.getStatus());
                }
                catch (Exception e) {
                    response.abort(e);
                }
            });
        }
    }

    private class DiagnosticListener
            implements Response.CompleteListener
    {
        @Override
        public void onComplete(Result result)
        {
            if (result.isFailed() && shouldBeDiagnosed(result)) {
                clientDiagnostics.logDiagnosticsInfo(httpClient);
            }
        }
    }
}
