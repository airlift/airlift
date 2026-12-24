package io.airlift.http.server.spi;

import com.google.common.collect.ImmutableSet;
import com.google.inject.Injector;
import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerBinder.HttpResourceBinding;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.http.server.HttpsConfig;
import io.airlift.http.server.ServerFeature;
import io.airlift.node.NodeInfo;

import javax.management.MBeanServer;

import java.lang.annotation.Annotation;
import java.util.Optional;
import java.util.Set;

import static java.util.Objects.requireNonNull;

public record HttpServerContext(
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
        Optional<MBeanServer> mBeanServer,
        Optional<Injector> injector,
        Optional<Class<? extends Annotation>> qualifier)
{
    public HttpServerContext
    {
        requireNonNull(name, "name is null");
        requireNonNull(httpServerInfo, "httpServerInfo is null");
        requireNonNull(nodeInfo, "nodeInfo is null");
        requireNonNull(config, "config is null");
        requireNonNull(httpConfig, "httpConfig is null");
        requireNonNull(httpsConfig, "httpsConfig is null");
        requireNonNull(handler, "handler is null");
        filters = ImmutableSet.copyOf(requireNonNull(filters, "filters is null"));
        resources = ImmutableSet.copyOf(requireNonNull(resources, "resources is null"));
        serverFeatures = ImmutableSet.copyOf(requireNonNull(serverFeatures, "serverFeatures is null"));
        requireNonNull(clientCertificate, "clientCertificate is null");
        requireNonNull(mBeanServer, "mBeanServer is null");
        requireNonNull(injector, "injector is null");
        requireNonNull(qualifier, "qualifier is null");
    }
}
