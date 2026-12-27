package io.airlift.http.client.netty;

import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.HttpVersion;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoHandler;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.kqueue.KQueue;
import io.netty.channel.kqueue.KQueueIoHandler;
import io.netty.channel.kqueue.KQueueSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.channel.uring.IoUring;
import io.netty.channel.uring.IoUringAdaptiveBufferRingAllocator;
import io.netty.channel.uring.IoUringBufferRingConfig;
import io.netty.channel.uring.IoUringIoHandler;
import io.netty.channel.uring.IoUringIoHandlerConfig;
import io.netty.channel.uring.IoUringSocketChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.ThreadAwareExecutor;

import java.io.Closeable;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.lang.Math.max;
import static java.lang.Math.min;
import static java.util.Objects.requireNonNull;

/**
 * Per-destination Netty connection pool supporting HTTP/1.1 keep-alive, HTTP/2 multiplexing
 * (TLS ALPN h2 + plaintext prior-knowledge h2c), HTTP/HTTPS proxies, and SOCKS4 proxies.
 */
final class NettyConnectionPool
        implements Closeable
{
    static final AttributeKey<Boolean> IS_HTTP2 = AttributeKey.valueOf("airlift.client.isHttp2");
    static final AttributeKey<Boolean> IN_POOL = AttributeKey.valueOf("airlift.client.inPool");

    private final HttpClientConfig config;
    private final EventLoopGroup eventLoopGroup;
    private final ByteBufAllocator allocator;
    private final NettyChannelConnector connector;
    private final int maxConnectionsPerServer;
    private final int h2MaxScaleConnections;
    private final int maxRequestsQueuedPerDestination;

    private final ConcurrentHashMap<DestinationKey, NettyDestinationPool> destinations = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    NettyConnectionPool(
            String name,
            HttpClientConfig config,
            Optional<String> environment,
            Optional<SslContext> customSslContext)
    {
        requireNonNull(name, "name is null");
        this.config = requireNonNull(config, "config is null");
        this.maxConnectionsPerServer = config.getMaxConnectionsPerServer();
        this.maxRequestsQueuedPerDestination = config.getMaxRequestsQueuedPerDestination();

        int ioThreads = max(1, config.getSelectorCount());
        this.h2MaxScaleConnections = min(this.maxConnectionsPerServer, ioThreads);

        IoHandlerFactory ioHandlerFactory;
        Class<? extends SocketChannel> channelClass;
        String requested = System.getProperty("airlift.netty.transport", "auto");
        if ("nio".equalsIgnoreCase(requested)) {
            ioHandlerFactory = NioIoHandler.newFactory();
            channelClass = NioSocketChannel.class;
        }
        else if ("epoll".equalsIgnoreCase(requested) && Epoll.isAvailable()) {
            ioHandlerFactory = EpollIoHandler.newFactory();
            channelClass = EpollSocketChannel.class;
        }
        else if ("io_uring".equalsIgnoreCase(requested) && IoUring.isAvailable()) {
            ioHandlerFactory = createIoUringHandlerFactory();
            channelClass = IoUringSocketChannel.class;
        }
        else if ("kqueue".equalsIgnoreCase(requested) && KQueue.isAvailable()) {
            ioHandlerFactory = KQueueIoHandler.newFactory();
            channelClass = KQueueSocketChannel.class;
        }
        else if (Epoll.isAvailable()) {
            ioHandlerFactory = EpollIoHandler.newFactory();
            channelClass = EpollSocketChannel.class;
        }
        else if (KQueue.isAvailable()) {
            ioHandlerFactory = KQueueIoHandler.newFactory();
            channelClass = KQueueSocketChannel.class;
        }
        else if (IoUring.isAvailable()) {
            ioHandlerFactory = createIoUringHandlerFactory();
            channelClass = IoUringSocketChannel.class;
        }
        else {
            ioHandlerFactory = NioIoHandler.newFactory();
            channelClass = NioSocketChannel.class;
        }

        this.eventLoopGroup = new MultiThreadIoEventLoopGroup(
                ioThreads,
                new DefaultThreadFactory("http-client-" + name + "-io", true),
                ioHandlerFactory);
        this.allocator = PooledByteBufAllocator.DEFAULT;
        this.connector = new NettyChannelConnector(config, eventLoopGroup, channelClass, allocator, environment, customSslContext);
    }

    EventLoopGroup eventLoopGroup()
    {
        return eventLoopGroup;
    }

    ByteBufAllocator allocator()
    {
        return allocator;
    }

    boolean isClosed()
    {
        return closed.get();
    }

    boolean useHttpProxyForPlaintext(URI uri)
    {
        return connector.httpProxy() != null && "http".equalsIgnoreCase(uri.getScheme());
    }

    Optional<String> proxyAuthorizationHeader()
    {
        if (connector.httpProxyUser().isPresent() && connector.httpProxyPassword().isPresent()) {
            String raw = connector.httpProxyUser().orElseThrow() + ":" + connector.httpProxyPassword().orElseThrow();
            return Optional.of("Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.ISO_8859_1)));
        }
        return Optional.empty();
    }

    interface LeaseCallback
    {
        void onLeaseAcquired(ConnectionLease lease);

        void onLeaseFailed(Throwable cause);
    }

    Runnable acquire(URI uri, Optional<HttpVersion> requestedVersion, LeaseCallback callback)
    {
        if (closed.get()) {
            callback.onLeaseFailed(new IllegalStateException("HttpClient is closed"));
            return () -> {};
        }
        String rawScheme = uri.getScheme();
        String scheme = ("https".equals(rawScheme) || "http".equals(rawScheme))
                ? rawScheme
                : rawScheme.toLowerCase(Locale.ENGLISH);
        boolean secure = "https".equals(scheme);
        String host = uri.getHost();
        int port = uri.getPort();
        if (port < 0) {
            port = secure ? 443 : 80;
        }

        boolean http2Preferred;
        if (!secure && connector.httpProxy() != null) {
            http2Preferred = false;
        }
        else if (requestedVersion.isPresent()) {
            http2Preferred = requestedVersion.orElseThrow() == HttpVersion.HTTP_2;
        }
        else {
            http2Preferred = config.isHttp2Enabled();
        }

        DestinationKey key = new DestinationKey(scheme, host, port, http2Preferred);
        NettyDestinationPool pool = destinations.computeIfAbsent(
                key,
                k -> new NettyDestinationPool(k, connector, closed, maxConnectionsPerServer, h2MaxScaleConnections, maxRequestsQueuedPerDestination));
        return pool.acquire(callback);
    }

    int getActiveConnectionsCount()
    {
        int total = 0;
        for (NettyDestinationPool pool : destinations.values()) {
            total += pool.activeCount();
        }
        return total;
    }

    int getIdleConnectionsCount()
    {
        int total = 0;
        for (NettyDestinationPool pool : destinations.values()) {
            total += pool.idleCount();
        }
        return total;
    }

    int getQueuedRequestsCount()
    {
        int total = 0;
        for (NettyDestinationPool pool : destinations.values()) {
            total += pool.queuedCount();
        }
        return total;
    }

    List<Integer> activeConnectionsPerDestination()
    {
        List<Integer> list = new ArrayList<>();
        for (NettyDestinationPool pool : destinations.values()) {
            list.add(pool.activeCount());
        }
        return list;
    }

    List<Integer> idleConnectionsPerDestination()
    {
        List<Integer> list = new ArrayList<>();
        for (NettyDestinationPool pool : destinations.values()) {
            list.add(pool.idleCount());
        }
        return list;
    }

    List<Integer> queuedRequestsPerDestination()
    {
        List<Integer> list = new ArrayList<>();
        for (NettyDestinationPool pool : destinations.values()) {
            list.add(pool.queuedCount());
        }
        return list;
    }

    @Override
    public void close()
    {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (NettyDestinationPool pool : destinations.values()) {
            pool.close();
        }
        destinations.clear();
        eventLoopGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }

    record DestinationKey(String scheme, String host, int port, boolean http2Preferred) {}

    interface ConnectionLease
    {
        Channel channel();

        boolean isHttp2();

        void release(boolean reusable);
    }

    private static IoHandlerFactory createIoUringHandlerFactory()
    {
        if (!IoUring.isRegisterBufferRingSupported()) {
            return IoUringIoHandler.newFactory(new IoUringIoHandlerConfig().setSingleIssuer(true));
        }
        return new IoHandlerFactory()
        {
            @Override
            public IoHandler newHandler(ThreadAwareExecutor ioExecutor)
            {
                IoUringIoHandlerConfig ioConfig = new IoUringIoHandlerConfig()
                        .setSingleIssuer(true)
                        .setBufferRingConfig(IoUringBufferRingConfig.builder()
                                .bufferGroupId(NettyChannelConnector.IO_URING_BUFFER_GROUP_ID)
                                .bufferRingSize((short) 128)
                                .batchSize(16)
                                .batchAllocation(true)
                                .allocator(new IoUringAdaptiveBufferRingAllocator(PooledByteBufAllocator.DEFAULT, 4096, 16 * 1024, 128 * 1024))
                                .build());
                return IoUringIoHandler.newFactory(ioConfig).newHandler(ioExecutor);
            }

            @Override
            public boolean isChangingThreadSupported()
            {
                return false;
            }
        };
    }
}
