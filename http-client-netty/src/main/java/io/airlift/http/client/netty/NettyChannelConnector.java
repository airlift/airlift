package io.airlift.http.client.netty;

import com.google.common.net.HostAndPort;
import com.google.common.net.InetAddresses;
import com.google.common.primitives.Ints;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.netty.NettyConnectionPool.ConnectionLease;
import io.airlift.http.client.netty.NettyConnectionPool.DestinationKey;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.AdaptiveRecvByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.kqueue.KQueueSocketChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.SocketProtocolFamily;
import io.netty.channel.uring.IoUring;
import io.netty.channel.uring.IoUringChannelOption;
import io.netty.channel.uring.IoUringSocketChannel;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.flush.FlushConsolidationHandler;
import io.netty.handler.proxy.HttpProxyHandler;
import io.netty.handler.proxy.ProxyConnectionEvent;
import io.netty.handler.proxy.Socks4ProxyHandler;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.resolver.DefaultAddressResolverGroup;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static io.airlift.node.AddressToHostname.tryDecodeHostnameToAddress;
import static java.lang.Math.max;
import static java.lang.Math.min;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * Creates Netty client channels and configures transport options, TLS, HTTP/SOCKS proxies,
 * ALPN negotiation, HTTP/1.1 codec with reusable {@link Http1ResponseRouter}, and HTTP/2 codec.
 */
final class NettyChannelConnector
{
    static final short IO_URING_BUFFER_GROUP_ID = 0;

    private static final int RCVBUF_MIN = 64;
    private static final int RCVBUF_INITIAL = 16 * 1024;
    private static final int RCVBUF_MAX = 256 * 1024;
    private static final int IO_URING_SEND_ZC_THRESHOLD = 64 * 1024;
    private static final int FLUSH_CONSOLIDATION_EXPLICIT_FLUSH_AFTER_FLUSHES = 64;

    interface ConnectCallback
    {
        void onHttp1Ready(Channel channel, CompletableFuture<ConnectionLease> result);

        void onHttp2Ready(Channel channel, CompletableFuture<ConnectionLease> result);

        void onConnectFailure(Channel channel, Throwable cause, CompletableFuture<ConnectionLease> result);

        void onIdleOrInactiveH1(Channel channel);
    }

    private final HttpClientConfig config;
    private final EventLoopGroup eventLoopGroup;
    private final Class<? extends SocketChannel> channelClass;
    private final ByteBufAllocator allocator;
    private final Optional<String> environment;
    private final Object sslInitLock = new Object();
    private volatile SslContext sslContextH1;
    private volatile SslContext sslContextH2;
    private final int connectTimeoutMillis;
    private final long idleTimeoutMillis;
    private final int maxResponseHeaderSize;
    private final int responseBufferSize;
    private final int http2InitialSessionReceiveWindowSize;
    private final int http2InitialStreamReceiveWindowSize;
    private final int http2MaxFrameSize;
    private final boolean verifyHostname;
    private final HostAndPort httpProxy;
    private final boolean secureProxy;
    private final Optional<String> httpProxyUser;
    private final Optional<String> httpProxyPassword;
    private final HostAndPort socksProxy;
    private final Optional<Integer> tcpKeepAliveIdleSeconds;

    NettyChannelConnector(
            HttpClientConfig config,
            EventLoopGroup eventLoopGroup,
            Class<? extends SocketChannel> channelClass,
            ByteBufAllocator allocator,
            Optional<String> environment,
            Optional<SslContext> customSslContext)
    {
        this.config = requireNonNull(config, "config is null");
        this.eventLoopGroup = requireNonNull(eventLoopGroup, "eventLoopGroup is null");
        this.channelClass = requireNonNull(channelClass, "channelClass is null");
        this.allocator = requireNonNull(allocator, "allocator is null");
        this.environment = requireNonNull(environment, "environment is null");
        this.connectTimeoutMillis = Ints.saturatedCast(max(1L, config.getConnectTimeout().toMillis()));
        this.idleTimeoutMillis = max(0L, config.getIdleTimeout().toMillis());
        this.maxResponseHeaderSize = Ints.saturatedCast(config.getMaxResponseHeaderSize().toBytes());
        this.responseBufferSize = Ints.saturatedCast(config.getResponseBufferSize().toBytes());
        this.http2InitialSessionReceiveWindowSize = Ints.saturatedCast(config.getHttp2InitialSessionReceiveWindowSize().toBytes());
        this.http2InitialStreamReceiveWindowSize = Ints.saturatedCast(config.getHttp2InitialStreamReceiveWindowSize().toBytes());
        this.http2MaxFrameSize = Ints.saturatedCast(config.getHttp2MaxFrameSize().toBytes());
        this.verifyHostname = config.isVerifyHostname();
        this.httpProxy = config.getHttpProxy();
        this.secureProxy = config.isSecureProxy();
        this.httpProxyUser = config.getHttpProxyUser();
        this.httpProxyPassword = config.getHttpProxyPassword();
        this.socksProxy = config.getSocksProxy();
        this.tcpKeepAliveIdleSeconds = config.getTcpKeepAliveIdleTime()
                .map(d -> Ints.saturatedCast(max(1L, d.roundTo(SECONDS))));

        if (customSslContext.isPresent()) {
            SslContext custom = customSslContext.orElseThrow();
            this.sslContextH1 = custom;
            this.sslContextH2 = custom;
        }
        else if (hasExplicitSslConfig(config)) {
            this.sslContextH1 = NettyClientSslContextFactory.createSslContext(config, environment, false);
            this.sslContextH2 = NettyClientSslContextFactory.createSslContext(config, environment, true);
        }
    }

    long idleTimeoutMillis()
    {
        return idleTimeoutMillis;
    }

    HostAndPort httpProxy()
    {
        return httpProxy;
    }

    Optional<String> httpProxyUser()
    {
        return httpProxyUser;
    }

    Optional<String> httpProxyPassword()
    {
        return httpProxyPassword;
    }

    void connect(DestinationKey key, CompletableFuture<ConnectionLease> result, ConnectCallback callback)
    {
        boolean secure = "https".equals(key.scheme());
        boolean useDirectHttpProxy = !secure && httpProxy != null;
        boolean useConnectProxy = secure && httpProxy != null;

        InetSocketAddress connectAddress = useDirectHttpProxy
                ? resolveAddress(httpProxy.getHost(), httpProxy.getPort())
                : resolveAddress(key.host(), key.port());

        InetSocketAddress proxyAddress = null;
        if (socksProxy != null) {
            proxyAddress = resolveAddress(socksProxy.getHost(), socksProxy.getPort());
        }
        else if (useConnectProxy) {
            proxyAddress = resolveAddress(httpProxy.getHost(), httpProxy.getPort());
        }

        if (proxyAddress != null && proxyAddress.isUnresolved()) {
            InetSocketAddress unresolvedProxy = proxyAddress;
            DefaultAddressResolverGroup.INSTANCE.getResolver(eventLoopGroup.next())
                    .resolve(unresolvedProxy)
                    .addListener(future -> {
                        if (!future.isSuccess()) {
                            callback.onConnectFailure(null, future.cause(), result);
                            return;
                        }
                        doConnect(key, secure, useDirectHttpProxy, useConnectProxy, connectAddress, (InetSocketAddress) future.getNow(), result, callback);
                    });
            return;
        }

        doConnect(key, secure, useDirectHttpProxy, useConnectProxy, connectAddress, proxyAddress, result, callback);
    }

    private void doConnect(
            DestinationKey key,
            boolean secure,
            boolean useDirectHttpProxy,
            boolean useConnectProxy,
            InetSocketAddress connectAddress,
            InetSocketAddress resolvedProxyAddress,
            CompletableFuture<ConnectionLease> result,
            ConnectCallback callback)
    {
        Bootstrap bootstrap = new Bootstrap()
                .group(eventLoopGroup)
                .option(ChannelOption.ALLOCATOR, allocator)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.RECVBUF_ALLOCATOR, new AdaptiveRecvByteBufAllocator(RCVBUF_MIN, RCVBUF_INITIAL, RCVBUF_MAX));
        configureChannelFactory(bootstrap, resolvedProxyAddress != null ? resolvedProxyAddress : connectAddress);

        if (channelClass == IoUringSocketChannel.class) {
            if (IoUring.isRegisterBufferRingSupported()) {
                bootstrap.option(IoUringChannelOption.IO_URING_BUFFER_GROUP_ID, IO_URING_BUFFER_GROUP_ID);
            }
            if (!secure && !(useDirectHttpProxy && secureProxy)) {
                bootstrap.option(IoUringChannelOption.IO_URING_WRITE_ZERO_COPY_THRESHOLD, IO_URING_SEND_ZC_THRESHOLD);
            }
            if (tcpKeepAliveIdleSeconds.isPresent()) {
                bootstrap.option(IoUringChannelOption.TCP_KEEPIDLE, tcpKeepAliveIdleSeconds.orElseThrow());
            }
        }
        else if (channelClass == EpollSocketChannel.class && tcpKeepAliveIdleSeconds.isPresent()) {
            bootstrap.option(EpollChannelOption.TCP_KEEPIDLE, tcpKeepAliveIdleSeconds.orElseThrow());
        }

        bootstrap.handler(new ChannelInitializer<SocketChannel>()
        {
            @Override
            protected void initChannel(SocketChannel ch)
            {
                ChannelPipeline pipeline = ch.pipeline();
                SslHandler targetSslHandler = addProxyAndSslHandlers(pipeline, key, secure, useDirectHttpProxy, useConnectProxy, resolvedProxyAddress);
                if (secure && key.http2Preferred()) {
                    pipeline.addLast("alpn", new ApplicationProtocolNegotiationHandler(ApplicationProtocolNames.HTTP_1_1)
                    {
                        @Override
                        protected void configurePipeline(ChannelHandlerContext ctx, String protocol)
                        {
                            if (ApplicationProtocolNames.HTTP_2.equals(protocol)) {
                                installHttp2Codec(ctx.channel().pipeline());
                                callback.onHttp2Ready(ctx.channel(), result);
                            }
                            else {
                                installHttp1Handlers(ctx.channel().pipeline(), callback::onIdleOrInactiveH1);
                                callback.onHttp1Ready(ctx.channel(), result);
                            }
                        }

                        @Override
                        protected void handshakeFailure(ChannelHandlerContext ctx, Throwable cause)
                        {
                            callback.onConnectFailure(ctx.channel(), cause, result);
                        }

                        @Override
                        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause)
                        {
                            callback.onConnectFailure(ctx.channel(), cause, result);
                        }
                    });
                }
                else if (!secure && key.http2Preferred()) {
                    installHttp2Codec(pipeline);
                    pipeline.addLast("connect-ready", new ChannelInboundHandlerAdapter()
                    {
                        @Override
                        public void channelActive(ChannelHandlerContext ctx)
                                throws Exception
                        {
                            ctx.pipeline().remove(this);
                            callback.onHttp2Ready(ctx.channel(), result);
                            super.channelActive(ctx);
                        }

                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt)
                                throws Exception
                        {
                            if (evt instanceof ProxyConnectionEvent) {
                                ctx.pipeline().remove(this);
                                callback.onHttp2Ready(ctx.channel(), result);
                            }
                            super.userEventTriggered(ctx, evt);
                        }

                        @Override
                        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause)
                        {
                            callback.onConnectFailure(ctx.channel(), cause, result);
                        }
                    });
                }
                else {
                    installHttp1Handlers(pipeline, callback::onIdleOrInactiveH1);
                    if (targetSslHandler != null) {
                        targetSslHandler.handshakeFuture().addListener(f -> {
                            if (f.isSuccess()) {
                                callback.onHttp1Ready(ch, result);
                            }
                            else {
                                callback.onConnectFailure(ch, f.cause(), result);
                            }
                        });
                        pipeline.addLast("connect-err", new ChannelInboundHandlerAdapter()
                        {
                            @Override
                            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause)
                            {
                                if (!result.isDone()) {
                                    callback.onConnectFailure(ctx.channel(), cause, result);
                                }
                                else {
                                    ctx.fireExceptionCaught(cause);
                                }
                            }
                        });
                    }
                    else if (socksProxy != null) {
                        pipeline.addLast("proxy-ready", new ChannelInboundHandlerAdapter()
                        {
                            @Override
                            public void userEventTriggered(ChannelHandlerContext ctx, Object evt)
                                    throws Exception
                            {
                                if (evt instanceof ProxyConnectionEvent) {
                                    ctx.pipeline().remove(this);
                                    callback.onHttp1Ready(ctx.channel(), result);
                                }
                                super.userEventTriggered(ctx, evt);
                            }

                            @Override
                            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause)
                            {
                                callback.onConnectFailure(ctx.channel(), cause, result);
                            }
                        });
                    }
                }
            }
        });

        ChannelFuture connectFuture = bootstrap.connect(connectAddress);
        connectFuture.addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                callback.onConnectFailure(future.channel(), future.cause(), result);
                return;
            }
            Channel ch = future.channel();
            if (!secure && !(useDirectHttpProxy && secureProxy) && !key.http2Preferred() && socksProxy == null) {
                callback.onHttp1Ready(ch, result);
            }
            if (!secure && key.http2Preferred() && socksProxy == null && ch.pipeline().get("connect-ready") != null) {
                ch.pipeline().remove("connect-ready");
                callback.onHttp2Ready(ch, result);
            }
        });
    }

    private SslHandler addProxyAndSslHandlers(
            ChannelPipeline pipeline,
            DestinationKey key,
            boolean secure,
            boolean useDirectHttpProxy,
            boolean useConnectProxy,
            InetSocketAddress resolvedProxyAddress)
    {
        SslHandler targetSslHandler = null;
        long effectiveHandshakeTimeout = idleTimeoutMillis > 0
                ? min(connectTimeoutMillis, idleTimeoutMillis)
                : connectTimeoutMillis;
        if (socksProxy != null) {
            pipeline.addLast("socks-proxy", new Socks4ProxyHandler(resolvedProxyAddress));
        }
        else if (useConnectProxy) {
            if (secureProxy) {
                SslHandler proxySsl = NettyClientSslContextFactory.createSslHandler(
                        getSslContextH1(), allocator, httpProxy.getHost(), httpProxy.getPort(), verifyHostname);
                proxySsl.setHandshakeTimeoutMillis(effectiveHandshakeTimeout);
                pipeline.addLast("proxy-ssl", proxySsl);
            }
            HttpProxyHandler proxyHandler = (httpProxyUser.isPresent() && httpProxyPassword.isPresent())
                    ? new HttpProxyHandler(resolvedProxyAddress, httpProxyUser.orElseThrow(), httpProxyPassword.orElseThrow())
                    : new HttpProxyHandler(resolvedProxyAddress);
            proxyHandler.setConnectTimeoutMillis(effectiveHandshakeTimeout);
            pipeline.addLast("http-proxy", proxyHandler);
        }
        else if (useDirectHttpProxy && secureProxy) {
            SslHandler proxySsl = NettyClientSslContextFactory.createSslHandler(
                    getSslContextH1(), allocator, httpProxy.getHost(), httpProxy.getPort(), verifyHostname);
            proxySsl.setHandshakeTimeoutMillis(effectiveHandshakeTimeout);
            pipeline.addLast("proxy-ssl", proxySsl);
            targetSslHandler = proxySsl;
        }

        if (secure) {
            SslContext sslCtx = key.http2Preferred() ? getSslContextH2() : getSslContextH1();
            SslHandler sslHandler = NettyClientSslContextFactory.createSslHandler(
                    sslCtx, allocator, key.host(), key.port(), verifyHostname);
            sslHandler.setHandshakeTimeoutMillis(effectiveHandshakeTimeout);
            pipeline.addLast("ssl", sslHandler);
            targetSslHandler = sslHandler;
        }
        return targetSslHandler;
    }

    private void installHttp2Codec(ChannelPipeline pipeline)
    {
        Http2Settings settings = new Http2Settings()
                .initialWindowSize(http2InitialStreamReceiveWindowSize)
                .maxFrameSize(http2MaxFrameSize)
                .maxHeaderListSize(maxResponseHeaderSize)
                .pushEnabled(false);
        pipeline.addLast("h2-flush", new FlushConsolidationHandler(FLUSH_CONSOLIDATION_EXPLICIT_FLUSH_AFTER_FLUSHES, true));
        pipeline.addLast("h2-direct", DirectHttp2ClientHandler.create(settings, http2InitialSessionReceiveWindowSize));
    }

    private void installHttp1Handlers(ChannelPipeline pipeline, Consumer<Channel> onIdleOrInactive)
    {
        if (idleTimeoutMillis > 0) {
            pipeline.addFirst("pool-idle-timer", new IdleStateHandler(0, 0, idleTimeoutMillis, MILLISECONDS));
        }
        pipeline.addLast("http1-codec", new HttpClientCodec(4096, maxResponseHeaderSize, max(8192, responseBufferSize)));
        pipeline.addLast("http1-router", new Http1ResponseRouter());
        if (idleTimeoutMillis > 0) {
            pipeline.addLast("pool-idle", new IdlePoolEvictor(onIdleOrInactive));
        }
    }

    private void configureChannelFactory(Bootstrap bootstrap, InetSocketAddress address)
    {
        InetAddress inet = address.getAddress();
        if (inet != null && channelClass == KQueueSocketChannel.class) {
            SocketProtocolFamily family = inet instanceof Inet6Address ? SocketProtocolFamily.INET6 : SocketProtocolFamily.INET;
            bootstrap.channelFactory(() -> new KQueueSocketChannel(family));
            return;
        }
        if (inet != null && channelClass == EpollSocketChannel.class) {
            SocketProtocolFamily family = inet instanceof Inet6Address ? SocketProtocolFamily.INET6 : SocketProtocolFamily.INET;
            bootstrap.channelFactory(() -> new EpollSocketChannel(family));
            return;
        }
        bootstrap.channel(channelClass);
    }

    static InetSocketAddress resolveAddress(String host, int port)
    {
        Optional<InetAddress> decoded = tryDecodeHostnameToAddress(host);
        if (decoded.isPresent()) {
            return new InetSocketAddress(decoded.orElseThrow(), port);
        }
        String candidate = (host.startsWith("[") && host.endsWith("]")) ? host.substring(1, host.length() - 1) : host;
        if (InetAddresses.isInetAddress(candidate)) {
            return new InetSocketAddress(InetAddress.ofLiteral(candidate), port);
        }
        return InetSocketAddress.createUnresolved(host, port);
    }

    private static boolean hasExplicitSslConfig(HttpClientConfig config)
    {
        return config.getKeyStorePath() != null
                || config.getTrustStorePath() != null
                || config.getAutomaticHttpsSharedSecret() != null
                || config.getSecureRandomAlgorithm() != null
                || !config.getHttpsIncludedCipherSuites().isEmpty();
    }

    private SslContext getSslContextH1()
    {
        SslContext ctx = sslContextH1;
        if (ctx != null) {
            return ctx;
        }
        synchronized (sslInitLock) {
            ctx = sslContextH1;
            if (ctx == null) {
                ctx = NettyClientSslContextFactory.createSslContext(config, environment, false);
                sslContextH1 = ctx;
            }
            return ctx;
        }
    }

    private SslContext getSslContextH2()
    {
        SslContext ctx = sslContextH2;
        if (ctx != null) {
            return ctx;
        }
        synchronized (sslInitLock) {
            ctx = sslContextH2;
            if (ctx == null) {
                ctx = NettyClientSslContextFactory.createSslContext(config, environment, true);
                sslContextH2 = ctx;
            }
            return ctx;
        }
    }

    private static final class IdlePoolEvictor
            extends ChannelInboundHandlerAdapter
    {
        private final Consumer<Channel> onIdleOrInactive;

        private IdlePoolEvictor(Consumer<Channel> onIdleOrInactive)
        {
            this.onIdleOrInactive = onIdleOrInactive;
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt)
                throws Exception
        {
            if (evt instanceof IdleStateEvent idle && idle.state() == IdleState.ALL_IDLE) {
                if (Boolean.TRUE.equals(ctx.channel().attr(NettyConnectionPool.IN_POOL).get())) {
                    onIdleOrInactive.accept(ctx.channel());
                }
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx)
                throws Exception
        {
            if (Boolean.TRUE.equals(ctx.channel().attr(NettyConnectionPool.IN_POOL).get())) {
                onIdleOrInactive.accept(ctx.channel());
            }
            super.channelInactive(ctx);
        }
    }
}
