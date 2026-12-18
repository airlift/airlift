/*
 * Copyright 2010 Proofpoint, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.http.server;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import io.airlift.http.server.HttpServerBinder.HttpResourceBinding;
import io.airlift.http.server.netty.NettyHttpHandlerFactory;
import io.airlift.http.server.netty.NettyHttpServer;
import io.airlift.http.server.tracing.TracingServletFilter;
import io.airlift.node.NodeInfo;
import io.netty.handler.ssl.SslContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.Filter;
import jakarta.servlet.Servlet;
import org.weakref.jmx.MBeanExporter;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import javax.management.MBeanServer;
import javax.management.ObjectName;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.google.common.base.Preconditions.checkArgument;
import static io.airlift.http.server.ServerFeature.LEGACY_URI_COMPLIANCE;
import static io.airlift.http.server.ServerFeature.REQUEST_CANCELLATION;
import static io.airlift.http.server.ServerFeature.VIRTUAL_THREADS;
import static java.util.Objects.requireNonNull;

public class HttpServer
{
    public enum ClientCertificate
    {
        NONE, REQUESTED, REQUIRED
    }

    private final String name;
    private final HttpServerInfo httpServerInfo;
    private final NettyHttpServer nettyServer;
    private final HttpRequestLog requestLog;
    private final ConnectionStats httpConnectionStats;
    private final ConnectionStats httpsConnectionStats;
    private final Optional<MBeanServer> mBeanServer;
    private volatile ObjectName exportedMBeanName;

    public HttpServer(
            String name,
            HttpServerInfo httpServerInfo,
            NodeInfo nodeInfo,
            HttpServerConfig config,
            Optional<HttpConfig> httpConfig,
            Optional<HttpsConfig> httpsConfig,
            Servlet servlet,
            Set<Filter> filters,
            Set<HttpResourceBinding> resources,
            Set<ServerFeature> serverFeatures,
            ClientCertificate clientCertificate,
            Optional<MBeanServer> mBeanServer,
            Optional<SslContext> sslContext)
    {
        this(name,
                httpServerInfo,
                nodeInfo,
                config,
                httpConfig,
                httpsConfig,
                Optional.of(requireNonNull(servlet, "servlet is null")),
                Optional.empty(),
                filters,
                resources,
                serverFeatures,
                clientCertificate,
                mBeanServer,
                sslContext);
    }

    public HttpServer(
            String name,
            HttpServerInfo httpServerInfo,
            NodeInfo nodeInfo,
            HttpServerConfig config,
            Optional<HttpConfig> httpConfig,
            Optional<HttpsConfig> httpsConfig,
            Optional<Servlet> servlet,
            Optional<NettyHttpHandlerFactory> handlerFactory,
            Set<Filter> filters,
            Set<HttpResourceBinding> resources,
            Set<ServerFeature> serverFeatures,
            ClientCertificate clientCertificate,
            Optional<MBeanServer> mBeanServer,
            Optional<SslContext> sslContext)
    {
        this.name = requireNonNull(name, "name is null");
        this.httpServerInfo = requireNonNull(httpServerInfo, "httpServerInfo is null");
        requireNonNull(nodeInfo, "nodeInfo is null");
        requireNonNull(config, "config is null");
        requireNonNull(httpConfig, "httpConfig is null");
        requireNonNull(httpsConfig, "httpsConfig is null");
        requireNonNull(servlet, "servlet is null");
        requireNonNull(handlerFactory, "handlerFactory is null");
        requireNonNull(filters, "filters is null");
        requireNonNull(resources, "resources is null");
        requireNonNull(serverFeatures, "serverFeatures is null");
        requireNonNull(clientCertificate, "clientCertificate is null");
        this.mBeanServer = requireNonNull(mBeanServer, "mBeanServer is null");
        requireNonNull(sslContext, "sslContext is null");

        checkArgument(servlet.isPresent() || handlerFactory.isPresent(), "Either Servlet or NettyHttpHandlerFactory must be provided");

        boolean virtualThreadsEnabled = serverFeatures.contains(VIRTUAL_THREADS);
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

        ImmutableList.Builder<Filter> activeFilters = ImmutableList.builder();
        for (Filter filter : filters) {
            // Skip no-op TracingServletFilter so pure JAX-RS endpoints stay on Netty's zero-allocation fast path
            if (filter instanceof TracingServletFilter tracingFilter && tracingFilter.isTracingDisabled()) {
                continue;
            }
            activeFilters.add(filter);
        }
        for (HttpResourceBinding resource : resources) {
            activeFilters.add(new ClassPathResourceFilter(resource.getBaseUri(), resource.getClassPathResourceBase(), resource.getWelcomeFiles()));
        }

        Integer httpBindPort = httpServerInfo.getHttpUri() != null ? httpServerInfo.getHttpUri().getPort() : null;
        Integer httpsBindPort = httpServerInfo.getHttpsUri() != null ? httpServerInfo.getHttpsUri().getPort() : null;

        this.nettyServer = new NettyHttpServer(
                name,
                config,
                httpConfig,
                httpsConfig,
                clientCertificate,
                nodeInfo.getBindIp(),
                nodeInfo.getEnvironment(),
                handlerFactory,
                sslContext,
                activeFilters.build(),
                servlet,
                virtualThreadsEnabled,
                serverFeatures.contains(LEGACY_URI_COMPLIANCE),
                serverFeatures.contains(REQUEST_CANCELLATION),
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

    @PostConstruct
    public void start()
            throws Exception
    {
        if (requestLog != null) {
            requestLog.start();
        }
        nettyServer.start();
        registerMBean();
    }

    @PreDestroy
    public void stop()
            throws Exception
    {
        stopServer(
                this::unregisterMBean,
                nettyServer::stop,
                httpServerInfo::closeHttpChannel,
                httpServerInfo::closeHttpsChannel,
                () -> {
                    if (requestLog != null) {
                        requestLog.stop();
                    }
                });
    }

    @VisibleForTesting
    static void stopServer(AutoCloseable... cleanupSteps)
            throws Exception
    {
        Exception failure = null;
        for (AutoCloseable step : cleanupSteps) {
            if (step == null) {
                continue;
            }
            try {
                step.close();
            }
            catch (Exception e) {
                if (failure == null) {
                    failure = e;
                }
                else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    @VisibleForTesting
    void join()
            throws InterruptedException
    {
        nettyServer.join();
    }

    @Managed
    @Nested
    public ConnectionStats getHttpConnectionStats()
    {
        return httpConnectionStats;
    }

    @Managed
    @Nested
    public ConnectionStats getHttpsConnectionStats()
    {
        return httpsConnectionStats;
    }

    @Managed
    public Long getDaysUntilCertificateExpiration()
    {
        return nettyServer.getDaysUntilCertificateExpiration();
    }

    @VisibleForTesting
    List<X509Certificate> getCertificates()
    {
        return nettyServer.getCertificates();
    }

    private void registerMBean()
    {
        if (mBeanServer.isEmpty() || exportedMBeanName != null) {
            return;
        }
        try {
            ObjectName objectName = new ObjectName("io.airlift.http.server:name=" + ObjectName.quote(name) + ",type=NettyHttpServer");
            MBeanServer server = mBeanServer.orElseThrow();
            if (!server.isRegistered(objectName)) {
                new MBeanExporter(server).export(objectName.getCanonicalName(), this);
                exportedMBeanName = objectName;
            }
        }
        catch (Exception ignored) {
            // Avoid failing startup if already exported by Guice ExportBinder
        }
    }

    private void unregisterMBean()
    {
        ObjectName objectName = exportedMBeanName;
        exportedMBeanName = null;
        if (objectName != null && mBeanServer.isPresent()) {
            MBeanServer server = mBeanServer.orElseThrow();
            if (server.isRegistered(objectName)) {
                new MBeanExporter(server).unexport(objectName.getCanonicalName());
            }
        }
    }
}
