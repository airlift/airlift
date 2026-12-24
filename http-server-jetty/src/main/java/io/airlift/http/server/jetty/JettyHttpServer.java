package io.airlift.http.server.jetty;

import com.google.common.collect.ImmutableList;
import io.airlift.http.server.ClassPathResourceFilter;
import io.airlift.http.server.ConnectionStats;
import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerBinder.HttpResourceBinding;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.http.server.HttpsConfig;
import io.airlift.http.server.ServerFeature;
import io.airlift.http.server.spi.HttpServerContext;
import io.airlift.http.server.spi.HttpServerInstance;
import io.airlift.log.Logger;
import io.airlift.node.NodeInfo;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import jakarta.servlet.Filter;
import jakarta.servlet.Servlet;
import org.eclipse.jetty.alpn.server.ALPNServerConnectionFactory;
import org.eclipse.jetty.compression.brotli.BrotliCompression;
import org.eclipse.jetty.compression.gzip.GzipCompression;
import org.eclipse.jetty.compression.server.CompressionConfig;
import org.eclipse.jetty.compression.server.CompressionHandler;
import org.eclipse.jetty.compression.zstandard.ZstandardCompression;
import org.eclipse.jetty.ee11.servlet.FilterHolder;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.http.HttpException;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.UriCompliance;
import org.eclipse.jetty.http2.server.AuthorityCustomizer;
import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory;
import org.eclipse.jetty.http2.server.HTTP2ServerConnectionFactory;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.ConnectionStatistics;
import org.eclipse.jetty.io.RateControl;
import org.eclipse.jetty.io.WindowRateControl;
import org.eclipse.jetty.jmx.MBeanContainer;
import org.eclipse.jetty.server.ConnectionFactory;
import org.eclipse.jetty.server.ForwardedRequestCustomizer;
import org.eclipse.jetty.server.HostHeaderCustomizer;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.server.handler.ErrorHandler;
import org.eclipse.jetty.server.handler.GracefulHandler;
import org.eclipse.jetty.server.handler.SizeLimitHandler;
import org.eclipse.jetty.server.handler.StatisticsHandler;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.MonitoredQueuedThreadPool;
import org.eclipse.jetty.util.thread.ScheduledExecutorScheduler;
import org.eclipse.jetty.util.thread.VirtualThreadPool;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import javax.management.MBeanServer;

import java.io.IOException;
import java.nio.channels.ServerSocketChannel;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Throwables.getCausalChain;
import static com.google.common.base.Throwables.throwIfInstanceOf;
import static com.google.common.base.Throwables.throwIfUnchecked;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.airlift.concurrent.Threads.daemonThreadsNamed;
import static io.airlift.http.server.ServerFeature.CASE_SENSITIVE_HEADER_CACHE;
import static io.airlift.http.server.ServerFeature.LEGACY_URI_COMPLIANCE;
import static io.airlift.http.server.ServerFeature.REQUEST_CANCELLATION;
import static io.airlift.http.server.ServerFeature.VIRTUAL_THREADS;
import static java.lang.Math.max;
import static java.lang.Math.toIntExact;
import static java.time.temporal.ChronoUnit.DAYS;
import static java.util.Collections.list;
import static java.util.Comparator.naturalOrder;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.eclipse.jetty.http.MimeTypes.Type.TEXT_PLAIN;
import static org.eclipse.jetty.http.UriCompliance.Violation.AMBIGUOUS_PATH_ENCODING;
import static org.eclipse.jetty.http.UriCompliance.Violation.AMBIGUOUS_PATH_SEPARATOR;
import static org.eclipse.jetty.http.UriCompliance.Violation.SUSPICIOUS_PATH_CHARACTERS;

public class JettyHttpServer
        implements HttpServerInstance
{
    private static final Logger log = Logger.get(JettyHttpServer.class);

    private final Server server;
    private final MonitoredQueuedThreadPoolMBean monitoredQueuedThreadPoolMBean;
    private ConnectionStats httpConnectionStats;
    private ConnectionStats httpsConnectionStats;
    private ScheduledExecutorService scheduledExecutorService;
    private Optional<SslContextFactory.Server> sslContextFactory;

    public JettyHttpServer(
            HttpServerContext context,
            Servlet servlet,
            Optional<SslContextFactory.Server> maybeSslContextFactory)
            throws IOException
    {
        this(context, servlet, maybeSslContextFactory, Set.of());
    }

    public JettyHttpServer(
            HttpServerContext context,
            Servlet servlet,
            Optional<SslContextFactory.Server> maybeSslContextFactory,
            Set<Filter> servletFilters)
            throws IOException
    {
        requireNonNull(context, "context is null");
        requireNonNull(servlet, "servlet is null");
        requireNonNull(maybeSslContextFactory, "maybeSslContextFactory is null");

        String name = context.name();
        HttpServerInfo httpServerInfo = context.httpServerInfo();
        NodeInfo nodeInfo = context.nodeInfo();
        HttpServerConfig config = context.config();
        Optional<HttpConfig> maybeHttpConfig = context.httpConfig();
        Optional<HttpsConfig> maybeHttpsConfig = context.httpsConfig();
        Set<HttpFilter> filters = context.filters();
        Set<HttpResourceBinding> resources = context.resources();
        Set<ServerFeature> serverFeatures = context.serverFeatures();
        ClientCertificate clientCertificate = context.clientCertificate();
        Optional<MBeanServer> mBeanServer = context.mBeanServer();

        checkArgument(config.isHttpEnabled() || config.isHttpsEnabled(), "either HTTP or HTTPS must be enabled");

        HttpConfig httpConfig = config.isHttpEnabled()
                ? maybeHttpConfig.orElseThrow(() -> new IllegalArgumentException("httpConfig must be present when HTTP is enabled"))
                : null;
        HttpsConfig httpsConfig = config.isHttpsEnabled()
                ? maybeHttpsConfig.orElseThrow(() -> new IllegalArgumentException("httpsConfig must be present when HTTPS is enabled"))
                : null;

        MonitoredQueuedThreadPool threadPool = new MonitoredQueuedThreadPool(config.getMaxThreads());
        threadPool.setMinThreads(config.getMinThreads());
        threadPool.setIdleTimeout(toIntExact(config.getThreadMaxIdleTime().toMillis()));
        threadPool.setName(name + "-worker");
        threadPool.setDetailedDump(true);
        if (serverFeatures.contains(VIRTUAL_THREADS)) {
            VirtualThreadPool virtualExecutor = new VirtualThreadPool();
            virtualExecutor.setMaxConcurrentTasks(0);
            virtualExecutor.setName(name + "-worker#v");
            virtualExecutor.setDetailedDump(true);
            log.info("Virtual threads support is enabled");
            threadPool.setVirtualThreadsExecutor(virtualExecutor);
        }

        int maxBufferSize = toIntExact(max(
                max(toSafeBytes(config.getMaxRequestHeaderSize()).orElse(8192),
                        toSafeBytes(config.getMaxResponseHeaderSize()).orElse(8192)),
                toSafeBytes(config.getOutputBufferSize()).orElse(32768)));

        server = new Server(threadPool, new ScheduledExecutorScheduler(name + "-scheduler", false), createByteBufferPool(maxBufferSize, config));
        server.setName(name);
        server.setStopAtShutdown(false);
        server.setStopTimeout(config.getStopTimeout().toMillis());

        this.monitoredQueuedThreadPoolMBean = new MonitoredQueuedThreadPoolMBean(threadPool);

        boolean showStackTrace = config.isShowStackTrace();
        this.sslContextFactory = maybeSslContextFactory;

        if (mBeanServer.isPresent()) {
            server.addBean(new MBeanContainer(mBeanServer.orElseThrow()));
        }

        HttpConfiguration baseHttpConfiguration = new HttpConfiguration();
        baseHttpConfiguration.setSendServerVersion(false);
        baseHttpConfiguration.setSendXPoweredBy(false);
        baseHttpConfiguration.setNotifyRemoteAsyncErrors(config.isNotifyRemoteAsyncErrors());

        baseHttpConfiguration.addCustomizer(switch (config.getProcessForwarded()) {
            case REJECT -> new RejectForwardedRequestCustomizer();
            case ACCEPT -> new ForwardedRequestCustomizer();
            case IGNORE -> new IgnoreForwardedRequestCustomizer();
        });

        baseHttpConfiguration.addCustomizer(new AuthorityCustomizer());
        baseHttpConfiguration.addCustomizer(new HostHeaderCustomizer());

        if (config.getMaxRequestHeaderSize() != null) {
            baseHttpConfiguration.setRequestHeaderSize(toIntExact(config.getMaxRequestHeaderSize().toBytes()));
        }
        if (config.getMaxResponseHeaderSize() != null) {
            baseHttpConfiguration.setMaxResponseHeaderSize(toIntExact(config.getMaxResponseHeaderSize().toBytes()));
        }
        if (config.getOutputBufferSize() != null) {
            baseHttpConfiguration.setOutputBufferSize(toIntExact(config.getOutputBufferSize().toBytes()));
        }

        baseHttpConfiguration.setHeaderCacheCaseSensitive(serverFeatures.contains(CASE_SENSITIVE_HEADER_CACHE));

        if (serverFeatures.contains(LEGACY_URI_COMPLIANCE)) {
            UriCompliance uriCompliance = UriCompliance.from(EnumSet.of(AMBIGUOUS_PATH_SEPARATOR, AMBIGUOUS_PATH_ENCODING, SUSPICIOUS_PATH_CHARACTERS));
            baseHttpConfiguration.setUriCompliance(uriCompliance);
        }

        if (config.isHttpEnabled()) {
            HttpConfiguration httpConfiguration = new HttpConfiguration(baseHttpConfiguration);
            if (config.isHttpsEnabled()) {
                httpConfiguration.setSecureScheme("https");
                httpConfiguration.setSecurePort(httpServerInfo.getHttpsUri().getPort());
            }

            Integer acceptors = httpConfig.getHttpAcceptorThreads();
            Integer selectors = httpConfig.getHttpSelectorThreads();
            ServerConnector httpConnector = createServerConnector(
                    httpServerInfo.getHttpChannel(),
                    server,
                    null,
                    requireNonNullElse(acceptors, -1),
                    requireNonNullElse(selectors, -1),
                    insecureFactories(config, httpConfiguration));
            httpConnector.setName("http");
            httpConnector.setPort(httpServerInfo.getHttpUri().getPort());
            httpConnector.setIdleTimeout(config.getNetworkMaxIdleTime().toMillis());
            httpConnector.setHost(nodeInfo.getBindIp().getHostAddress());
            httpConnector.setAcceptQueueSize(httpConfig.getAcceptQueueSize());

            ConnectionStatistics connectionStats = new ConnectionStatistics();
            httpConnector.addBean(connectionStats);
            this.httpConnectionStats = new ConnectionStats(new JettyConnectionStatsSource(connectionStats));
            server.addConnector(httpConnector);
        }

        if (config.isHttpsEnabled()) {
            HttpConfiguration httpsConfiguration = new HttpConfiguration(baseHttpConfiguration);
            setSecureRequestCustomizer(httpsConfiguration);

            this.sslContextFactory = Optional.of(this.sslContextFactory.orElseGet(() -> createReloadingSslContextFactory(name, httpsConfig, clientCertificate, nodeInfo.getEnvironment())));
            Integer acceptors = httpsConfig.getHttpsAcceptorThreads();
            Integer selectors = httpsConfig.getHttpsSelectorThreads();
            ServerConnector httpsConnector = createServerConnector(
                    httpServerInfo.getHttpsChannel(),
                    server,
                    null,
                    requireNonNullElse(acceptors, -1),
                    requireNonNullElse(selectors, -1),
                    secureFactories(config, httpsConfiguration, sslContextFactory.orElseThrow()));
            httpsConnector.setName("https");
            httpsConnector.setPort(httpServerInfo.getHttpsUri().getPort());
            httpsConnector.setIdleTimeout(config.getNetworkMaxIdleTime().toMillis());
            httpsConnector.setHost(nodeInfo.getBindIp().getHostAddress());
            httpsConnector.setAcceptQueueSize(httpsConfig.getAcceptQueueSize());

            ConnectionStatistics connectionStats = new ConnectionStatistics();
            httpsConnector.addBean(connectionStats);
            this.httpsConnectionStats = new ConnectionStats(new JettyConnectionStatsSource(connectionStats));
            server.addConnector(httpsConnector);
        }

        StatisticsHandler statsHandler = new StatisticsHandler();

        Set<String> connectorNames = new HashSet<>();
        if (config.isHttpEnabled()) {
            connectorNames.add("http");
        }
        if (config.isHttpsEnabled()) {
            connectorNames.add("https");
        }
        ServletContextHandler servletContext = createServletContext(
                servlet,
                resources,
                filters,
                servletFilters,
                connectorNames,
                showStackTrace,
                serverFeatures.contains(LEGACY_URI_COMPLIANCE),
                serverFeatures.contains(REQUEST_CANCELLATION));

        if (config.isGzipCompressionEnabled() || config.isBrotliCompressionEnabled() || config.isZstdCompressionEnabled()) {
            CompressionHandler compressionHandler = new CompressionHandler();

            if (config.isGzipCompressionEnabled()) {
                try {
                    compressionHandler.putCompression(new GzipCompression());
                }
                catch (Throwable t) {
                    log.error(t, "Error loading gzip http server compression");
                }
            }

            if (config.isBrotliCompressionEnabled()) {
                try {
                    compressionHandler.putCompression(new BrotliCompression());
                }
                catch (Throwable t) {
                    log.error(t, "Error loading brotli http server compression");
                }
            }

            if (config.isZstdCompressionEnabled()) {
                try {
                    compressionHandler.putCompression(new ZstandardCompression());
                }
                catch (Throwable t) {
                    log.error(t, "Error loading zstd http server compression");
                }
            }

            CompressionConfig compressionConfig = CompressionConfig.builder()
                    .defaults()
                    .build();

            compressionHandler.putConfiguration("/*", compressionConfig);
            compressionHandler.setHandler(servletContext);

            statsHandler.setHandler(compressionHandler);
        }
        else {
            statsHandler.setHandler(servletContext);
        }

        if (config.isLogEnabled()) {
            server.setRequestLog(new JettyRequestLog(
                    config.getLogPath(),
                    config.getLogHistory(),
                    config.getLogQueueSize(),
                    config.getLogMaxFileSize().toBytes(),
                    config.isLogCompressionEnabled(),
                    config.isLogImmediateFlush()));
        }
        if (config.getMaxRequestBodySize() != null) {
            SizeLimitHandler sizeLimitHandler = new SizeLimitHandler(config.getMaxRequestBodySize().toBytes(), -1L);
            sizeLimitHandler.setHandler(statsHandler);
            server.setHandler(new GracefulHandler(sizeLimitHandler));
        }
        else {
            server.setHandler(new GracefulHandler(statsHandler));
        }
        ErrorHandler errorHandler = createErrorHandler(showStackTrace);
        errorHandler.setDefaultResponseMimeType(TEXT_PLAIN.asString());
        server.setErrorHandler(errorHandler);
    }

    private static ErrorHandler createErrorHandler(boolean showStackTrace)
    {
        ErrorHandler errorHandler = new ErrorHandler()
        {
            @Override
            protected void generateResponse(Request request, Response response, int code, String message, Throwable cause, Callback callback)
                    throws IOException
            {
                // Jetty uses Throwable.toString() as the message, except for HttpException, which has a reason meant for the client
                if (!showStackTrace && cause != null && getCausalChain(cause).stream().noneMatch(HttpException.class::isInstance)) {
                    message = HttpStatus.getMessage(code);
                }
                super.generateResponse(request, response, code, message, cause, callback);
            }
        };
        errorHandler.setShowMessageInTitle(showStackTrace);
        errorHandler.setShowStacks(showStackTrace);
        return errorHandler;
    }

    private ByteBufferPool createByteBufferPool(int maxBufferSize, HttpServerConfig config)
    {
        long maxHeapMemory = config.getMaxHeapMemory().map(DataSize::toBytes).orElse(0L);
        long maxOffHeapMemory = config.getMaxDirectMemory().map(DataSize::toBytes).orElse(0L);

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

    private ConnectionFactory[] insecureFactories(HttpServerConfig config, HttpConfiguration httpConfiguration)
    {
        HttpConnectionFactory http1 = new HttpConnectionFactory(httpConfiguration);
        HTTP2CServerConnectionFactory http2c = new HTTP2CServerConnectionFactory(httpConfiguration);
        http2c.setInitialSessionRecvWindow(toIntExact(config.getHttp2InitialSessionReceiveWindowSize().toBytes()));
        http2c.setInitialStreamRecvWindow(toIntExact(config.getHttp2InitialStreamReceiveWindowSize().toBytes()));
        http2c.setMaxConcurrentStreams(config.getHttp2MaxConcurrentStreams());
        http2c.setInputBufferSize(toIntExact(config.getHttp2InputBufferSize().toBytes()));
        http2c.setStreamIdleTimeout(config.getHttp2StreamIdleTimeout().toMillis());
        http2c.setRateControlFactory(createRateControlFactory(config));

        return new ConnectionFactory[] {http1, http2c};
    }

    private ConnectionFactory[] secureFactories(HttpServerConfig config, HttpConfiguration httpsConfiguration, SslContextFactory.Server ssl)
    {
        ConnectionFactory http1 = new HttpConnectionFactory(httpsConfiguration);
        ALPNServerConnectionFactory alpn = new ALPNServerConnectionFactory();
        alpn.setDefaultProtocol(http1.getProtocol());

        SslConnectionFactory tls = new SslConnectionFactory(ssl, alpn.getProtocol());

        HTTP2ServerConnectionFactory http2 = new HTTP2ServerConnectionFactory(httpsConfiguration);
        http2.setInitialSessionRecvWindow(toIntExact(config.getHttp2InitialSessionReceiveWindowSize().toBytes()));
        http2.setInitialStreamRecvWindow(toIntExact(config.getHttp2InitialStreamReceiveWindowSize().toBytes()));
        http2.setMaxConcurrentStreams(config.getHttp2MaxConcurrentStreams());
        http2.setInputBufferSize(toIntExact(config.getHttp2InputBufferSize().toBytes()));
        http2.setStreamIdleTimeout(config.getHttp2StreamIdleTimeout().toMillis());
        http2.setRateControlFactory(createRateControlFactory(config));

        return new ConnectionFactory[] {tls, alpn, http2, http1};
    }

    private static RateControl.Factory createRateControlFactory(HttpServerConfig config)
    {
        Integer maxEventsPerSecond = config.getHttp2MaxEventsPerSecond();
        if (maxEventsPerSecond == null) {
            return new RateControl.Factory() {}; // no rate control
        }
        return new WindowRateControl.Factory(maxEventsPerSecond);
    }

    private static void setSecureRequestCustomizer(HttpConfiguration configuration)
    {
        configuration.setCustomizers(ImmutableList.<HttpConfiguration.Customizer>builder()
                .add(new SecureRequestCustomizer(false))
                .addAll(configuration.getCustomizers())
                .build());
    }

    private static ServletContextHandler createServletContext(
            Servlet servlet,
            Set<HttpResourceBinding> resources,
            Set<HttpFilter> filters,
            Set<Filter> servletFilters,
            Set<String> connectorNames,
            boolean showStackTrace,
            boolean enableLegacyUriCompliance,
            boolean requestCancellationEnabled)
    {
        ServletContextHandler context = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
        context.setErrorHandler(createErrorHandler(showStackTrace));

        if (enableLegacyUriCompliance) {
            context.getServletHandler().setDecodeAmbiguousURIs(true);
        }
        if (requestCancellationEnabled) {
            context.addFilter(new FilterHolder(new RequestCancellationServletFilter()), "/*", null);
        }

        for (Filter filter : servletFilters) {
            context.addFilter(new FilterHolder(filter), "/*", null);
        }

        for (HttpFilter filter : filters) {
            context.addFilter(new FilterHolder(new HttpFilterServletFilter(filter)), "/*", null);
        }

        for (HttpResourceBinding resource : resources) {
            ClassPathResourceFilter filter = new ClassPathResourceFilter(
                    resource.getBaseUri(),
                    resource.getClassPathResourceBase(),
                    resource.getWelcomeFiles());
            context.addFilter(new FilterHolder(new HttpFilterServletFilter(filter)), filter.getBaseUri() + "/*", null);
        }

        ServletHolder servletHolder = new ServletHolder(servlet);
        context.addServlet(servletHolder, "/*");

        List<String> virtualHosts = connectorNames.stream()
                .map(connectorName -> "@" + connectorName)
                .collect(toImmutableList());

        context.setVirtualHosts(virtualHosts);
        return context;
    }

    @Override
    public List<X509Certificate> getCertificates()
    {
        ImmutableList.Builder<X509Certificate> certificates = ImmutableList.builder();
        this.sslContextFactory.ifPresent(factory -> {
            try {
                KeyStore keystore = factory.getKeyStore();
                if (keystore == null) {
                    return;
                }
                for (String alias : list(keystore.aliases())) {
                    Certificate certificate = keystore.getCertificate(alias);
                    if (certificate instanceof X509Certificate x509) {
                        certificates.add(x509);
                    }
                }
            }
            catch (Exception e) {
                log.error(e, "Error reading certificates");
            }
        });
        return certificates.build();
    }

    @Override
    public Long getDaysUntilCertificateExpiration()
    {
        return getCertificates().stream()
                .map(X509Certificate::getNotAfter)
                .min(naturalOrder())
                .map(date -> ZonedDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault()))
                .map(date -> ZonedDateTime.now(ZoneId.systemDefault()).until(date, DAYS))
                .orElse(null);
    }

    @Override
    public ConnectionStats getHttpConnectionStats()
    {
        return httpConnectionStats;
    }

    @Override
    public ConnectionStats getHttpsConnectionStats()
    {
        return httpsConnectionStats;
    }

    @Override
    public Object getBackendManagedObject()
    {
        return new JettyManagedStats(this);
    }

    public static final class JettyManagedStats
    {
        private final JettyHttpServer server;

        private JettyManagedStats(JettyHttpServer server)
        {
            this.server = server;
        }

        @Managed
        @Nested
        public MonitoredQueuedThreadPoolMBean getServerThreadPool()
        {
            return server.getServerThreadPool();
        }

        @Managed
        public String getLeakedBuffers()
        {
            return server.getLeakedBuffers();
        }
    }

    public MonitoredQueuedThreadPoolMBean getServerThreadPool()
    {
        return monitoredQueuedThreadPoolMBean;
    }

    public String getLeakedBuffers()
    {
        if (server.getByteBufferPool() instanceof ArrayByteBufferPool.Tracking tracking) {
            return tracking.dumpLeaks();
        }
        return "n/a";
    }

    @Override
    public void start()
            throws Exception
    {
        server.start();
        checkState(server.isStarted(), "server is not started");
    }

    @Override
    public void stop()
            throws Exception
    {
        long activeRequests = server.getHandlers().stream()
                .filter(GracefulHandler.class::isInstance)
                .map(GracefulHandler.class::cast)
                .findFirst()
                .map(GracefulHandler::getCurrentRequestCount)
                .orElse(0L);

        log.debug("Server %s stopping in %s, %d active requests to complete", server.getName(), Duration.succinctDuration(server.getStopTimeout(), MILLISECONDS), activeRequests);

        stopServer(server, scheduledExecutorService);

        log.info("Server %s shutdown complete", server.getName());
    }

    static void stopServer(Server server, ScheduledExecutorService scheduledExecutorService)
            throws Exception
    {
        Throwable failure = null;
        try {
            server.stop();
        }
        catch (Throwable stopFailure) {
            failure = stopFailure;
        }
        try {
            server.destroy();
        }
        catch (Throwable destroyFailure) {
            failure = addFailure(failure, destroyFailure);
        }
        try {
            if (scheduledExecutorService != null) {
                scheduledExecutorService.shutdown();
            }
        }
        catch (Throwable shutdownFailure) {
            failure = addFailure(failure, shutdownFailure);
        }

        if (failure != null) {
            throwIfInstanceOf(failure, Exception.class);
            throwIfUnchecked(failure);
            throw new RuntimeException(failure);
        }
    }

    private static Throwable addFailure(Throwable failure, Throwable newFailure)
    {
        if (failure == null) {
            return newFailure;
        }
        if (failure != newFailure) {
            failure.addSuppressed(newFailure);
        }
        return failure;
    }

    @Override
    public void join()
            throws InterruptedException
    {
        server.join();
    }

    private SslContextFactory.Server createReloadingSslContextFactory(String name, HttpsConfig config, ClientCertificate clientCertificate, String environment)
    {
        if (scheduledExecutorService == null) {
            scheduledExecutorService = newSingleThreadScheduledExecutor(daemonThreadsNamed(name + "-ssl-reloader"));
        }

        return new ReloadableSslContextFactoryProvider(config, scheduledExecutorService, clientCertificate, environment).getSslContextFactory();
    }

    private static ServerConnector createServerConnector(
            ServerSocketChannel channel,
            Server server,
            Executor executor,
            int acceptors,
            int selectors,
            ConnectionFactory... factories)
            throws IOException
    {
        ServerConnector connector = new ServerConnector(server, executor, null, null, acceptors, selectors, factories);
        connector.open(channel);
        return connector;
    }

    private static OptionalLong toSafeBytes(DataSize dataSize)
    {
        if (dataSize == null) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(dataSize.toBytes());
    }
}
