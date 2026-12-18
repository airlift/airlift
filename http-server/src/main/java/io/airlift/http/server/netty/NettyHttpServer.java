package io.airlift.http.server.netty;

import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpsConfig;
import io.airlift.http.server.netty.servlet.NettyServletConfig;
import io.airlift.http.server.netty.servlet.NettyServletContext;
import io.airlift.log.Logger;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.kqueue.KQueue;
import io.netty.channel.kqueue.KQueueIoHandler;
import io.netty.channel.kqueue.KQueueServerSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.unix.UnixChannelOption;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerKeepAliveHandler;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http2.CleartextHttp2ServerUpgradeHandler;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2ServerUpgradeCodec;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.AsciiString;
import io.netty.util.concurrent.GlobalEventExecutor;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.Filter;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static io.airlift.concurrent.Threads.daemonThreadsNamed;
import static java.lang.Math.max;
import static java.lang.Math.toIntExact;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;

public final class NettyHttpServer
{
    private static final int DEFAULT_MAX_HEADER_SIZE = 16 * 1024;
    private static final int DEFAULT_OUTPUT_BUFFER_SIZE = 32 * 1024;

    private static final Logger log = Logger.get(NettyHttpServer.class);

    private final String name;
    private final HttpServerConfig config;
    private final Optional<HttpConfig> httpConfig;
    private final Optional<HttpsConfig> httpsConfig;
    private final InetAddress bindIp;
    private final Optional<NettyHttpHandlerFactory> handlerFactory;
    private final Optional<SslContext> explicitSslContext;
    private final List<Filter> servletFilters;
    private final Optional<Servlet> fallbackServlet;
    private final boolean virtualThreadsEnabled;
    private final boolean legacyUriCompliance;
    private final boolean requestCancellationEnabled;
    private final Integer overrideHttpPort;
    private final Integer overrideHttpsPort;
    private final boolean reuseHttpPort;
    private final boolean reuseHttpsPort;
    private final Runnable closeReservedHttpChannel;
    private final Runnable closeReservedHttpsChannel;
    private final NettyRequestLogger requestLogger;

    private final NettyConnectionStats httpConnectionStats;
    private final NettyConnectionStats httpsConnectionStats;
    private final ServletContext servletContext;
    private final ChannelGroup activeChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final List<Filter> initializedFilters = new ArrayList<>();
    private boolean fallbackServletInitialized;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private ExecutorService workerExecutor;
    private ScheduledExecutorService sslReloadExecutor;
    private ReloadableNettySslContext reloadableSslContext;
    private Channel httpChannel;
    private Channel httpsChannel;
    private NettyRequestChannelHandler httpHandler;
    private NettyRequestChannelHandler httpsHandler;
    private String transportName;
    private int boundHttpPort = -1;
    private int boundHttpsPort = -1;
    private volatile CountDownLatch stoppedLatch = new CountDownLatch(0);

    public NettyHttpServer(
            HttpServerConfig config,
            Optional<HttpConfig> httpConfig,
            Optional<HttpsConfig> httpsConfig,
            ClientCertificate clientCertificate,
            InetAddress bindIp,
            String environment,
            Optional<NettyHttpHandlerFactory> handlerFactory,
            Optional<SslContext> sslContext,
            List<Filter> servletFilters,
            Optional<Servlet> fallbackServlet)
    {
        this("netty",
                config,
                httpConfig,
                httpsConfig,
                clientCertificate,
                bindIp,
                environment,
                handlerFactory,
                sslContext,
                servletFilters,
                fallbackServlet,
                false,
                false,
                true,
                null,
                null,
                false,
                false,
                null,
                null,
                null);
    }

    public NettyHttpServer(
            String name,
            HttpServerConfig config,
            Optional<HttpConfig> httpConfig,
            Optional<HttpsConfig> httpsConfig,
            ClientCertificate clientCertificate,
            InetAddress bindIp,
            String environment,
            Optional<NettyHttpHandlerFactory> handlerFactory,
            Optional<SslContext> sslContext,
            List<Filter> servletFilters,
            Optional<Servlet> fallbackServlet,
            boolean virtualThreadsEnabled,
            boolean legacyUriCompliance,
            boolean requestCancellationEnabled,
            Integer overrideHttpPort,
            Integer overrideHttpsPort,
            boolean reuseHttpPort,
            boolean reuseHttpsPort,
            Runnable closeReservedHttpChannel,
            Runnable closeReservedHttpsChannel,
            NettyRequestLogger requestLogger)
    {
        this.name = requireNonNull(name, "name is null");
        this.config = requireNonNull(config, "config is null");
        this.httpConfig = requireNonNull(httpConfig, "httpConfig is null");
        this.httpsConfig = requireNonNull(httpsConfig, "httpsConfig is null");
        requireNonNull(clientCertificate, "clientCertificate is null");
        this.bindIp = requireNonNull(bindIp, "bindIp is null");
        requireNonNull(environment, "environment is null");
        this.handlerFactory = requireNonNull(handlerFactory, "handlerFactory is null");
        this.explicitSslContext = requireNonNull(sslContext, "sslContext is null");
        this.servletFilters = List.copyOf(requireNonNull(servletFilters, "servletFilters is null"));
        this.fallbackServlet = requireNonNull(fallbackServlet, "fallbackServlet is null");
        this.virtualThreadsEnabled = virtualThreadsEnabled;
        this.legacyUriCompliance = legacyUriCompliance;
        this.requestCancellationEnabled = requestCancellationEnabled;
        this.overrideHttpPort = overrideHttpPort;
        this.overrideHttpsPort = overrideHttpsPort;
        this.reuseHttpPort = reuseHttpPort;
        this.reuseHttpsPort = reuseHttpsPort;
        this.closeReservedHttpChannel = closeReservedHttpChannel;
        this.closeReservedHttpsChannel = closeReservedHttpsChannel;
        this.requestLogger = requestLogger;

        if (!config.isHttpEnabled() && !config.isHttpsEnabled()) {
            throw new IllegalArgumentException("Either HTTP or HTTPS must be enabled");
        }
        if (config.isHttpEnabled() && httpConfig.isEmpty()) {
            throw new IllegalArgumentException("HttpConfig must be present when HTTP is enabled");
        }
        if (config.isHttpsEnabled()) {
            HttpsConfig tlsCfg = httpsConfig.orElseThrow(
                    () -> new IllegalArgumentException("HttpsConfig must be present when HTTPS is enabled"));
            if (sslContext.isEmpty() && tlsCfg.getKeystorePath() == null && tlsCfg.getAutomaticHttpsSharedSecret() == null) {
                throw new IllegalArgumentException(
                        "Keystore path, automatic HTTPS shared secret, or explicit SslContext must be provided when HTTPS is enabled");
            }
        }

        this.httpConnectionStats = config.isHttpEnabled() ? new NettyConnectionStats() : null;
        this.httpsConnectionStats = config.isHttpsEnabled() ? new NettyConnectionStats() : null;
        this.servletContext = NettyServletContext.create(this.name);

        // Validate SSL configuration eagerly during server construction
        if (config.isHttpsEnabled() && explicitSslContext.isEmpty()) {
            HttpsConfig tlsCfg = httpsConfig.orElseThrow();
            this.sslReloadExecutor = newSingleThreadScheduledExecutor(daemonThreadsNamed(name + "-ssl-reloader-%s"));
            this.reloadableSslContext = new ReloadableNettySslContext(
                    tlsCfg,
                    environment,
                    clientCertificate,
                    sslReloadExecutor);
        }
    }

    @PostConstruct
    public synchronized void start()
            throws InterruptedException, ServletException
    {
        if (httpChannel != null || httpsChannel != null) {
            return;
        }
        stoppedLatch = new CountDownLatch(1);
        boolean started = false;
        try {
            for (Filter filter : servletFilters) {
                filter.init(new NettyServletConfig(filter.getClass().getSimpleName(), servletContext));
                initializedFilters.add(filter);
            }
            if (fallbackServlet.isPresent()) {
                Servlet servlet = fallbackServlet.orElseThrow();
                servlet.init(new NettyServletConfig(servlet.getClass().getSimpleName(), servletContext));
                fallbackServletInitialized = true;
            }

            TransportSelection transport = selectTransport();
            this.transportName = transport.name();

            int acceptorThreads = resolveAcceptorThreads();
            int ioThreads = resolveIoThreads();
            this.bossGroup = new MultiThreadIoEventLoopGroup(acceptorThreads, daemonThreadsNamed(name + "-boss-%s"), transport.factory());
            this.workerGroup = new MultiThreadIoEventLoopGroup(ioThreads, daemonThreadsNamed(name + "-io-%s"), transport.factory());

            if (virtualThreadsEnabled) {
                this.workerExecutor = Executors.newThreadPerTaskExecutor(
                        Thread.ofVirtual().name(name + "-vt-", 0).factory());
            }
            else {
                int maxThreads = max(config.getMinThreads(), config.getMaxThreads());
                long keepAliveMs = max(1000L, config.getThreadMaxIdleTime().toMillis());
                ThreadPoolExecutor pool = new ThreadPoolExecutor(
                        maxThreads,
                        maxThreads,
                        keepAliveMs,
                        TimeUnit.MILLISECONDS,
                        new LinkedBlockingQueue<>(),
                        daemonThreadsNamed(name + "-worker-%s"));
                pool.allowCoreThreadTimeOut(true);
                this.workerExecutor = pool;
            }

            int maxContentLength = config.getMaxRequestBodySize() != null
                    ? toIntExact(config.getMaxRequestBodySize().toBytes())
                    : Integer.MAX_VALUE;
            int maxHeaderSize = config.getMaxRequestHeaderSize() != null
                    ? toIntExact(config.getMaxRequestHeaderSize().toBytes())
                    : DEFAULT_MAX_HEADER_SIZE;
            int maxResponseHeaderSize = config.getMaxResponseHeaderSize() != null
                    ? toIntExact(config.getMaxResponseHeaderSize().toBytes())
                    : 0;
            int outputBufferSize = config.getOutputBufferSize() != null
                    ? toIntExact(config.getOutputBufferSize().toBytes())
                    : DEFAULT_OUTPUT_BUFFER_SIZE;
            long idleTimeoutMs = config.getNetworkMaxIdleTime().toMillis();
            long http2StreamIdleTimeoutMs = config.getHttp2StreamIdleTimeout() != null
                    ? config.getHttp2StreamIdleTimeout().toMillis()
                    : 0;
            NettyResponseCompressor compressor = new NettyResponseCompressor(
                    config.isGzipCompressionEnabled(),
                    config.isBrotliCompressionEnabled(),
                    config.isZstdCompressionEnabled());
            Http2Settings http2Settings = buildHttp2Settings(config, maxHeaderSize);

            if (config.isHttpEnabled()) {
                HttpConfig hCfg = httpConfig.orElseThrow();
                NettyHandlerConfig httpHandlerConfig = new NettyHandlerConfig(
                        workerExecutor,
                        false,
                        servletFilters,
                        fallbackServlet,
                        servletContext,
                        config.getProcessForwarded(),
                        config.isShowStackTrace(),
                        legacyUriCompliance,
                        requestCancellationEnabled,
                        maxResponseHeaderSize,
                        outputBufferSize,
                        compressor,
                        requestLogger);
                this.httpHandler = handlerFactory.map(factory -> factory.create(httpHandlerConfig))
                        .orElseGet(() -> new NettyServletHandler(httpHandlerConfig));
                ServerBootstrap httpBootstrap = createBaseBootstrap(transport, hCfg.getAcceptQueueSize())
                        .childHandler(new ChannelInitializer<SocketChannel>()
                        {
                            @Override
                            protected void initChannel(SocketChannel ch)
                            {
                                activeChannels.add(ch);
                                ChannelPipeline pipeline = ch.pipeline();
                                pipeline.addLast("connectionStats", httpConnectionStats);
                                configureIdleHandler(pipeline, idleTimeoutMs);
                                configureCleartextPipeline(pipeline, httpHandler, maxHeaderSize, maxContentLength, http2Settings, http2StreamIdleTimeoutMs);
                            }
                        });
                int bindPort = overrideHttpPort != null ? overrideHttpPort : hCfg.getHttpPort();
                InetSocketAddress bindAddress = new InetSocketAddress(bindIp, bindPort);
                this.httpChannel = bindChannel(httpBootstrap, transport, bindAddress, reuseHttpPort, closeReservedHttpChannel);
                this.boundHttpPort = ((InetSocketAddress) httpChannel.localAddress()).getPort();
                log.info("Netty HTTP server '%s' started on %s (transport=%s, virtualThreads=%s)",
                        name,
                        getHttpUri(),
                        transportName,
                        virtualThreadsEnabled);
            }

            if (config.isHttpsEnabled()) {
                HttpsConfig tlsCfg = httpsConfig.orElseThrow();
                Function<ByteBufAllocator, ChannelHandler> sslHandlerFactory;
                if (explicitSslContext.isPresent()) {
                    SslContext fixed = explicitSslContext.orElseThrow();
                    sslHandlerFactory = fixed::newHandler;
                }
                else {
                    sslHandlerFactory = reloadableSslContext::newSslHandler;
                }

                NettyHandlerConfig httpsHandlerConfig = new NettyHandlerConfig(
                        workerExecutor,
                        true,
                        servletFilters,
                        fallbackServlet,
                        servletContext,
                        config.getProcessForwarded(),
                        config.isShowStackTrace(),
                        legacyUriCompliance,
                        requestCancellationEnabled,
                        maxResponseHeaderSize,
                        outputBufferSize,
                        compressor,
                        requestLogger);
                this.httpsHandler = handlerFactory.map(factory -> factory.create(httpsHandlerConfig))
                        .orElseGet(() -> new NettyServletHandler(httpsHandlerConfig));
                ServerBootstrap httpsBootstrap = createBaseBootstrap(transport, tlsCfg.getAcceptQueueSize())
                        .childHandler(new ChannelInitializer<SocketChannel>()
                        {
                            @Override
                            protected void initChannel(SocketChannel ch)
                            {
                                activeChannels.add(ch);
                                ChannelPipeline pipeline = ch.pipeline();
                                pipeline.addLast("connectionStats", httpsConnectionStats);
                                configureIdleHandler(pipeline, idleTimeoutMs);
                                pipeline.addLast("ssl", sslHandlerFactory.apply(ch.alloc()));
                                pipeline.addLast("alpn", new AlpnNegotiationHandler(httpsHandler, maxHeaderSize, maxContentLength, http2Settings, http2StreamIdleTimeoutMs));
                            }
                        });
                int bindPort = overrideHttpsPort != null ? overrideHttpsPort : tlsCfg.getHttpsPort();
                InetSocketAddress bindAddress = new InetSocketAddress(bindIp, bindPort);
                this.httpsChannel = bindChannel(httpsBootstrap, transport, bindAddress, reuseHttpsPort, closeReservedHttpsChannel);
                this.boundHttpsPort = ((InetSocketAddress) httpsChannel.localAddress()).getPort();
                log.info("Netty HTTPS server '%s' started on %s (transport=%s, openSsl=%s)",
                        name,
                        getHttpsUri(),
                        transportName,
                        OpenSsl.isAvailable());
            }
            started = true;
        }
        finally {
            if (!started) {
                stop();
            }
        }
    }

    private int resolveAcceptorThreads()
    {
        if (httpConfig.isPresent() && httpConfig.orElseThrow().getHttpAcceptorThreads() != null) {
            return httpConfig.orElseThrow().getHttpAcceptorThreads();
        }
        if (httpsConfig.isPresent() && httpsConfig.orElseThrow().getHttpsAcceptorThreads() != null) {
            return httpsConfig.orElseThrow().getHttpsAcceptorThreads();
        }
        return 1;
    }

    private int resolveIoThreads()
    {
        if (httpConfig.isPresent() && httpConfig.orElseThrow().getHttpSelectorThreads() != null) {
            return httpConfig.orElseThrow().getHttpSelectorThreads();
        }
        if (httpsConfig.isPresent() && httpsConfig.orElseThrow().getHttpsSelectorThreads() != null) {
            return httpsConfig.orElseThrow().getHttpsSelectorThreads();
        }
        return 0;
    }

    private static Http2Settings buildHttp2Settings(HttpServerConfig config, int maxHeaderSize)
    {
        Http2Settings settings = new Http2Settings();
        settings.maxConcurrentStreams(config.getHttp2MaxConcurrentStreams());
        settings.initialWindowSize(toIntExact(config.getHttp2InitialStreamReceiveWindowSize().toBytes()));
        settings.maxHeaderListSize(maxHeaderSize);
        return settings;
    }

    private static void configureIdleHandler(ChannelPipeline pipeline, long idleTimeoutMs)
    {
        if (idleTimeoutMs > 0) {
            pipeline.addLast("idleState", new IdleStateHandler(0, 0, idleTimeoutMs, TimeUnit.MILLISECONDS));
            pipeline.addLast("idleClose", new ChannelDuplexHandler()
            {
                @Override
                public void userEventTriggered(ChannelHandlerContext ctx, Object evt)
                        throws Exception
                {
                    if (evt instanceof IdleStateEvent) {
                        ctx.close();
                    }
                    else {
                        super.userEventTriggered(ctx, evt);
                    }
                }
            });
        }
    }

    private ServerBootstrap createBaseBootstrap(TransportSelection transport, int backlog)
    {
        return new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(transport.serverChannelClass())
                .option(ChannelOption.SO_BACKLOG, backlog)
                .option(ChannelOption.SO_REUSEADDR, true)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.SO_KEEPALIVE, true);
    }

    private static Channel bindChannel(
            ServerBootstrap bootstrap,
            TransportSelection transport,
            InetSocketAddress bindAddress,
            boolean reusePort,
            Runnable closeReservedChannel)
            throws InterruptedException
    {
        if (reusePort && closeReservedChannel != null && supportsReusePortHandoff(transport)) {
            setReusePortOption(bootstrap, transport, true);
            try {
                Channel channel = bootstrap.bind(bindAddress).sync().channel();
                closeReservedChannel.run();
                return channel;
            }
            catch (Exception e) {
                if (e instanceof InterruptedException interrupted) {
                    throw interrupted;
                }
                log.debug(e, "SO_REUSEPORT handoff failed for %s; falling back to close-then-bind", bindAddress);
                setReusePortOption(bootstrap, transport, false);
            }
        }
        if (closeReservedChannel != null) {
            closeReservedChannel.run();
        }
        return bootstrap.bind(bindAddress).sync().channel();
    }

    private static boolean supportsReusePortHandoff(TransportSelection transport)
    {
        // Linux epoll cleanly detaches the closed reservation socket from the SO_REUSEPORT group.
        return "epoll".equals(transport.name());
    }

    private static void setReusePortOption(ServerBootstrap bootstrap, TransportSelection transport, boolean enabled)
    {
        if ("epoll".equals(transport.name())) {
            bootstrap.option(UnixChannelOption.SO_REUSEPORT, enabled);
        }
    }

    private static void configureCleartextPipeline(
            ChannelPipeline pipeline,
            NettyRequestChannelHandler requestHandler,
            int maxHeaderSize,
            int maxContentLength,
            Http2Settings http2Settings,
            long http2StreamIdleTimeoutMs)
    {
        HttpServerCodec sourceCodec = new HttpServerCodec(4096, maxHeaderSize, 8192);
        HttpServerUpgradeHandler upgradeHandler = new HttpServerUpgradeHandler(
                sourceCodec,
                protocol -> {
                    if (AsciiString.contentEquals(Http2CodecUtil.HTTP_UPGRADE_PROTOCOL_NAME, protocol)) {
                        return new Http2ServerUpgradeCodec(
                                Http2FrameCodecBuilder.forServer().initialSettings(http2Settings).build(),
                                createHttp2MultiplexHandler(requestHandler, maxContentLength, http2StreamIdleTimeoutMs));
                    }
                    return null;
                },
                maxContentLength);

        CleartextHttp2ServerUpgradeHandler cleartextUpgradeHandler = new CleartextHttp2ServerUpgradeHandler(
                sourceCodec,
                upgradeHandler,
                new ChannelInitializer<Channel>()
                {
                    @Override
                    protected void initChannel(Channel ch)
                    {
                        ch.pipeline().addLast(
                                Http2FrameCodecBuilder.forServer().initialSettings(http2Settings).build(),
                                createHttp2MultiplexHandler(requestHandler, maxContentLength, http2StreamIdleTimeoutMs));
                    }
                });

        pipeline.addLast("h2cUpgrade", cleartextUpgradeHandler);
        pipeline.addLast("keepAlive", new HttpServerKeepAliveHandler());
        pipeline.addLast("aggregator", new HttpObjectAggregator(maxContentLength));
        pipeline.addLast("httpHandler", requestHandler);
    }

    private static void configureHttp1Pipeline(
            ChannelPipeline pipeline,
            NettyRequestChannelHandler requestHandler,
            int maxHeaderSize,
            int maxContentLength)
    {
        pipeline.addLast("httpCodec", new HttpServerCodec(4096, maxHeaderSize, 8192));
        pipeline.addLast("keepAlive", new HttpServerKeepAliveHandler());
        pipeline.addLast("aggregator", new HttpObjectAggregator(maxContentLength));
        pipeline.addLast("httpHandler", requestHandler);
    }

    private static Http2MultiplexHandler createHttp2MultiplexHandler(
            NettyRequestChannelHandler requestHandler,
            int maxContentLength,
            long http2StreamIdleTimeoutMs)
    {
        return new Http2MultiplexHandler(new ChannelInitializer<Channel>()
        {
            @Override
            protected void initChannel(Channel ch)
            {
                ChannelPipeline streamPipeline = ch.pipeline();
                configureIdleHandler(streamPipeline, http2StreamIdleTimeoutMs);
                streamPipeline.addLast("h2ToHttp", new Http2StreamFrameToHttpObjectCodec(true));
                streamPipeline.addLast("aggregator", new HttpObjectAggregator(maxContentLength));
                streamPipeline.addLast("httpHandler", requestHandler);
            }
        });
    }

    private static final class AlpnNegotiationHandler
            extends ApplicationProtocolNegotiationHandler
    {
        private final NettyRequestChannelHandler requestHandler;
        private final int maxHeaderSize;
        private final int maxContentLength;
        private final Http2Settings http2Settings;
        private final long http2StreamIdleTimeoutMs;

        AlpnNegotiationHandler(
                NettyRequestChannelHandler requestHandler,
                int maxHeaderSize,
                int maxContentLength,
                Http2Settings http2Settings,
                long http2StreamIdleTimeoutMs)
        {
            super(ApplicationProtocolNames.HTTP_1_1);
            this.requestHandler = requestHandler;
            this.maxHeaderSize = maxHeaderSize;
            this.maxContentLength = maxContentLength;
            this.http2Settings = http2Settings;
            this.http2StreamIdleTimeoutMs = http2StreamIdleTimeoutMs;
        }

        @Override
        protected void configurePipeline(ChannelHandlerContext ctx, String protocol)
        {
            if (ApplicationProtocolNames.HTTP_2.equals(protocol)) {
                ctx.pipeline().addLast(
                        Http2FrameCodecBuilder.forServer().initialSettings(http2Settings).build(),
                        createHttp2MultiplexHandler(requestHandler, maxContentLength, http2StreamIdleTimeoutMs));
                return;
            }
            if (ApplicationProtocolNames.HTTP_1_1.equals(protocol)) {
                configureHttp1Pipeline(ctx.pipeline(), requestHandler, maxHeaderSize, maxContentLength);
                return;
            }
            throw new IllegalStateException("Unsupported ALPN protocol: " + protocol);
        }
    }

    @PreDestroy
    public synchronized void stop()
    {
        long configuredStopMs = config.getStopTimeout().toMillis();
        long eventLoopTimeoutMs = max(1000L, configuredStopMs);
        try {
            if (httpChannel != null) {
                httpChannel.close().syncUninterruptibly();
                httpChannel = null;
            }
            if (httpsChannel != null) {
                httpsChannel.close().syncUninterruptibly();
                httpsChannel = null;
            }
            boundHttpPort = -1;
            boundHttpsPort = -1;
            if (httpHandler != null) {
                httpHandler.beginShutdown();
            }
            if (httpsHandler != null) {
                httpsHandler.beginShutdown();
            }
            if (configuredStopMs > 0) {
                long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(configuredStopMs);
                if (httpHandler != null) {
                    httpHandler.awaitInFlight(deadlineNanos);
                }
                if (httpsHandler != null) {
                    httpsHandler.awaitInFlight(deadlineNanos);
                }
            }
            httpHandler = null;
            httpsHandler = null;
            activeChannels.close().syncUninterruptibly();
            for (Filter filter : initializedFilters) {
                try {
                    filter.destroy();
                }
                catch (RuntimeException e) {
                    log.warn(e, "Error destroying servlet filter %s", filter.getClass().getName());
                }
            }
            initializedFilters.clear();
            if (fallbackServletInitialized) {
                fallbackServlet.ifPresent(servlet -> {
                    try {
                        servlet.destroy();
                    }
                    catch (RuntimeException e) {
                        log.warn(e, "Error destroying fallback servlet %s", servlet.getClass().getName());
                    }
                });
                fallbackServletInitialized = false;
            }
        }
        finally {
            if (sslReloadExecutor != null) {
                sslReloadExecutor.shutdownNow();
                sslReloadExecutor = null;
            }
            if (workerExecutor != null) {
                if (configuredStopMs <= 0) {
                    workerExecutor.shutdownNow();
                }
                else {
                    workerExecutor.shutdown();
                    try {
                        if (!workerExecutor.awaitTermination(configuredStopMs, TimeUnit.MILLISECONDS)) {
                            workerExecutor.shutdownNow();
                        }
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        workerExecutor.shutdownNow();
                    }
                }
                workerExecutor = null;
            }
            if (bossGroup != null) {
                bossGroup.shutdownGracefully(0, eventLoopTimeoutMs, TimeUnit.MILLISECONDS).syncUninterruptibly();
                bossGroup = null;
            }
            if (workerGroup != null) {
                workerGroup.shutdownGracefully(0, eventLoopTimeoutMs, TimeUnit.MILLISECONDS).syncUninterruptibly();
                workerGroup = null;
            }
            stoppedLatch.countDown();
        }
    }

    public void join()
            throws InterruptedException
    {
        stoppedLatch.await();
    }

    public int getPort()
    {
        return boundHttpPort;
    }

    public int getHttpsPort()
    {
        return boundHttpsPort;
    }

    public String getTransportName()
    {
        return transportName;
    }

    public NettyConnectionStats getHttpConnectionStats()
    {
        return httpConnectionStats;
    }

    public NettyConnectionStats getHttpsConnectionStats()
    {
        return httpsConnectionStats;
    }

    public List<X509Certificate> getCertificates()
    {
        return reloadableSslContext == null ? List.of() : reloadableSslContext.getCertificates();
    }

    public Long getDaysUntilCertificateExpiration()
    {
        return reloadableSslContext == null ? null : reloadableSslContext.getDaysUntilCertificateExpiration();
    }

    public URI getHttpUri()
    {
        if (boundHttpPort < 0) {
            throw new IllegalStateException("HTTP listener is not started");
        }
        return buildUri("http", resolveHost(), boundHttpPort);
    }

    public URI getHttpsUri()
    {
        if (boundHttpsPort < 0) {
            throw new IllegalStateException("HTTPS listener is not started");
        }
        return buildUri("https", resolveHost(), boundHttpsPort);
    }

    private static URI buildUri(String scheme, String host, int port)
    {
        try {
            return new URI(scheme, null, host, port, null, null, null);
        }
        catch (URISyntaxException e) {
            throw new IllegalStateException("Invalid server URI", e);
        }
    }

    private String resolveHost()
    {
        String host = bindIp.getHostAddress();
        if ("0.0.0.0".equals(host) || "::".equals(host)) {
            return "127.0.0.1";
        }
        return host;
    }

    private static TransportSelection selectTransport()
    {
        if (KQueue.isAvailable()) {
            return new TransportSelection("kqueue", KQueueIoHandler.newFactory(), KQueueServerSocketChannel.class);
        }
        if (Epoll.isAvailable()) {
            return new TransportSelection("epoll", EpollIoHandler.newFactory(), EpollServerSocketChannel.class);
        }
        return new TransportSelection("nio", NioIoHandler.newFactory(), NioServerSocketChannel.class);
    }

    private record TransportSelection(String name, IoHandlerFactory factory, Class<? extends ServerChannel> serverChannelClass) {}
}
