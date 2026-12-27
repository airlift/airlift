package io.airlift.http.server.netty;

import com.google.common.collect.ImmutableList;
import io.airlift.http.server.ClassPathResourceFilter;
import io.airlift.http.server.ConnectionStats;
import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerBinder.HttpResourceBinding;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.http.server.spi.HttpServerContext;
import io.airlift.http.server.spi.HttpServerInstance;
import io.airlift.http.server.tracing.TracingHttpFilter;
import io.netty.handler.ssl.SslContext;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.google.common.base.Preconditions.checkArgument;
import static io.airlift.http.server.ServerFeature.LEGACY_URI_COMPLIANCE;
import static io.airlift.http.server.ServerFeature.REQUEST_CANCELLATION;
import static io.airlift.http.server.ServerFeature.VIRTUAL_THREADS;
import static java.util.Objects.requireNonNull;

public class NettyHttpServerInstance
        implements HttpServerInstance
{
    private final String name;
    private final HttpServerInfo httpServerInfo;
    private final NettyHttpServer nettyServer;
    private final HttpRequestLog requestLog;
    private final ConnectionStats httpConnectionStats;
    private final ConnectionStats httpsConnectionStats;
    private final NettyAllocatorStats allocatorStats = new NettyAllocatorStats();

    public NettyHttpServerInstance(
            HttpServerContext context,
            Optional<NettyHttpHandlerFactory> handlerFactory,
            Optional<SslContext> sslContext)
    {
        requireNonNull(context, "context is null");
        requireNonNull(handlerFactory, "handlerFactory is null");
        requireNonNull(sslContext, "sslContext is null");

        this.name = context.name();
        this.httpServerInfo = context.httpServerInfo();

        HttpServerConfig config = context.config();
        validateSupportedConfig(config);
        checkArgument(
                context.handler().isPresent() || handlerFactory.isPresent(),
                "Either HttpHandler or NettyHttpHandlerFactory must be provided");

        boolean virtualThreadsEnabled = context.serverFeatures().contains(VIRTUAL_THREADS);
        if (!virtualThreadsEnabled && config.getMaxThreads() < 2) {
            throw new IllegalStateException("Insufficient configured threads: required=2 < max=%s for %s".formatted(
                    config.getMaxThreads(),
                    name));
        }

        if (config.isLogEnabled()) {
            this.requestLog = new HttpRequestLog(
                    config.getLogPath(),
                    config.getLogHistory(),
                    config.getLogQueueSize(),
                    config.getLogMaxFileSize().toBytes(),
                    config.isLogCompressionEnabled(),
                    config.isLogImmediateFlush());
        }
        else {
            this.requestLog = null;
        }

        ImmutableList.Builder<HttpFilter> activeFilters = ImmutableList.builder();
        for (HttpFilter filter : context.filters()) {
            if (filter instanceof TracingHttpFilter tracingFilter && tracingFilter.isTracingDisabled()) {
                continue;
            }
            activeFilters.add(filter);
        }
        for (HttpResourceBinding resource : context.resources()) {
            activeFilters.add(new ClassPathResourceFilter(resource.getBaseUri(), resource.getClassPathResourceBase(), resource.getWelcomeFiles()));
        }

        Integer httpBindPort = httpServerInfo.getHttpUri() != null ? httpServerInfo.getHttpUri().getPort() : null;
        Integer httpsBindPort = httpServerInfo.getHttpsUri() != null ? httpServerInfo.getHttpsUri().getPort() : null;

        this.nettyServer = new NettyHttpServer(
                name,
                config,
                context.httpConfig(),
                context.httpsConfig(),
                context.clientCertificate(),
                context.nodeInfo().getBindIp(),
                context.nodeInfo().getEnvironment(),
                handlerFactory,
                sslContext,
                activeFilters.build(),
                context.handler(),
                virtualThreadsEnabled,
                context.serverFeatures().contains(LEGACY_URI_COMPLIANCE),
                context.serverFeatures().contains(REQUEST_CANCELLATION),
                httpBindPort,
                httpsBindPort,
                httpServerInfo.isHttpChannelReusePort(),
                httpServerInfo.isHttpsChannelReusePort(),
                httpServerInfo::closeHttpChannel,
                httpServerInfo::closeHttpsChannel,
                requestLog);

        this.httpConnectionStats = nettyServer.getHttpConnectionStats() != null
                ? new ConnectionStats(nettyServer.getHttpConnectionStats())
                : null;
        this.httpsConnectionStats = nettyServer.getHttpsConnectionStats() != null
                ? new ConnectionStats(nettyServer.getHttpsConnectionStats())
                : null;
    }

    private static void validateSupportedConfig(HttpServerConfig config)
    {
        List<String> unsupported = new ArrayList<>();
        if (config.isNotifyRemoteAsyncErrors()) {
            unsupported.add("http-server.notify-remote-async-errors");
        }
        if (config.isTrackMemoryAllocations()) {
            unsupported.add("http-server.track-memory-allocations");
        }
        if (!unsupported.isEmpty()) {
            throw new IllegalArgumentException(
                    "Unsupported HttpServerConfig properties for Netty HTTP server: " + unsupported);
        }
    }

    @Override
    public void start()
            throws Exception
    {
        if (requestLog != null) {
            requestLog.start();
        }
        try {
            nettyServer.start();
        }
        catch (Throwable t) {
            runCleanup(nettyServer::stop, t);
            runCleanup(httpServerInfo::closeHttpChannel, t);
            runCleanup(httpServerInfo::closeHttpsChannel, t);
            if (requestLog != null) {
                runCleanup(requestLog::stop, t);
            }
            throw t;
        }
    }

    private static void runCleanup(Runnable action, Throwable primary)
    {
        try {
            action.run();
        }
        catch (Throwable suppressed) {
            primary.addSuppressed(suppressed);
        }
    }

    @Override
    public void stop()
            throws Exception
    {
        HttpServer.stopServer(
                nettyServer::stop,
                httpServerInfo::closeHttpChannel,
                httpServerInfo::closeHttpsChannel,
                () -> {
                    if (requestLog != null) {
                        requestLog.stop();
                    }
                });
    }

    @Override
    public void join()
            throws InterruptedException
    {
        nettyServer.join();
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
    public Long getDaysUntilCertificateExpiration()
    {
        return nettyServer.getDaysUntilCertificateExpiration();
    }

    @Override
    public Object getBackendManagedObject()
    {
        return new NettyManagedStats(allocatorStats);
    }

    public static final class NettyManagedStats
    {
        private final NettyAllocatorStats allocatorStats;

        private NettyManagedStats(NettyAllocatorStats allocatorStats)
        {
            this.allocatorStats = allocatorStats;
        }

        @Managed
        @Nested
        public NettyAllocatorStats getAllocatorStats()
        {
            return allocatorStats;
        }
    }

    @Override
    public List<X509Certificate> getCertificates()
    {
        return nettyServer.getCertificates();
    }
}
