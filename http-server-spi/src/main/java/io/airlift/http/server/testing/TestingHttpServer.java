package io.airlift.http.server.testing;

import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.google.inject.Injector;
import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerBinder.HttpResourceBinding;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.http.server.HttpsConfig;
import io.airlift.http.server.ServerFeature;
import io.airlift.http.server.spi.HttpServerFactory;
import io.airlift.node.NodeInfo;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.net.URI;
import java.util.Optional;
import java.util.Set;

public class TestingHttpServer
        extends HttpServer
{
    private final HttpServerInfo httpServerInfo;

    public TestingHttpServer(
            String name,
            HttpServerInfo httpServerInfo,
            NodeInfo nodeInfo,
            HttpServerConfig config,
            HttpHandler handler)
            throws IOException
    {
        this(name, httpServerInfo, nodeInfo, config, handler, ServerFeature.builder().build());
    }

    public TestingHttpServer(
            String name,
            HttpServerInfo httpServerInfo,
            NodeInfo nodeInfo,
            HttpServerConfig config,
            HttpHandler handler,
            Set<ServerFeature> serverFeatures)
            throws IOException
    {
        this(name,
                httpServerInfo,
                nodeInfo,
                config,
                Optional.of(new HttpConfig()),
                Optional.empty(),
                handler,
                ImmutableSet.of(),
                ImmutableSet.of(),
                serverFeatures,
                ClientCertificate.NONE);
    }

    public TestingHttpServer(
            String name,
            HttpServerInfo httpServerInfo,
            NodeInfo nodeInfo,
            HttpServerConfig config,
            Optional<HttpConfig> httpConfig,
            Optional<HttpsConfig> httpsConfig,
            HttpHandler handler,
            Set<HttpFilter> filters,
            Set<HttpResourceBinding> resources,
            Set<ServerFeature> serverFeatures,
            ClientCertificate clientCertificate)
            throws IOException
    {
        this(name,
                httpServerInfo,
                nodeInfo,
                config,
                httpConfig,
                httpsConfig,
                Optional.of(handler),
                filters,
                resources,
                serverFeatures,
                clientCertificate,
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
    }

    @Inject
    public TestingHttpServer(
            @ForTestingServer String name,
            HttpServerInfo httpServerInfo,
            NodeInfo nodeInfo,
            HttpServerConfig config,
            Optional<HttpConfig> httpConfig,
            Optional<HttpsConfig> httpsConfig,
            Optional<HttpHandler> handler,
            Set<HttpFilter> filters,
            Set<HttpResourceBinding> resources,
            Set<ServerFeature> serverFeatures,
            ClientCertificate clientCertificate,
            Optional<HttpServerFactory> explicitFactory,
            Injector injector)
            throws IOException
    {
        this(name,
                httpServerInfo,
                nodeInfo,
                config,
                httpConfig,
                httpsConfig,
                handler,
                filters,
                resources,
                serverFeatures,
                clientCertificate,
                explicitFactory,
                Optional.of(injector),
                Optional.empty());
    }

    public TestingHttpServer(
            String name,
            HttpServerInfo httpServerInfo,
            NodeInfo nodeInfo,
            HttpServerConfig config,
            Optional<HttpConfig> httpConfig,
            Optional<HttpsConfig> httpsConfig,
            Optional<HttpHandler> handler,
            Set<HttpFilter> filters,
            Set<HttpResourceBinding> resources,
            Set<ServerFeature> serverFeatures,
            ClientCertificate clientCertificate,
            Optional<HttpServerFactory> explicitFactory,
            Optional<Injector> injector,
            Optional<Class<? extends Annotation>> qualifier)
            throws IOException
    {
        super(name,
                httpServerInfo,
                nodeInfo,
                config.setLogEnabled(false),
                httpConfig,
                httpsConfig,
                handler,
                ImmutableSet.copyOf(filters),
                ImmutableSet.copyOf(resources),
                serverFeatures,
                clientCertificate,
                Optional.empty(),
                explicitFactory,
                injector,
                qualifier);
        this.httpServerInfo = httpServerInfo;
    }

    public URI getBaseUrl()
    {
        return httpServerInfo.getHttpUri();
    }

    public int getPort()
    {
        return httpServerInfo.getHttpUri().getPort();
    }

    public HttpServerInfo getHttpServerInfo()
    {
        return httpServerInfo;
    }
}
