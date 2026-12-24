package io.airlift.http.server;

import com.google.common.annotations.VisibleForTesting;
import com.google.inject.Injector;
import io.airlift.http.server.HttpServerBinder.HttpResourceBinding;
import io.airlift.http.server.spi.HttpServerContext;
import io.airlift.http.server.spi.HttpServerFactory;
import io.airlift.http.server.spi.HttpServerFactorySelector;
import io.airlift.http.server.spi.HttpServerInstance;
import io.airlift.node.NodeInfo;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.weakref.jmx.Flatten;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import javax.management.MBeanServer;

import java.lang.annotation.Annotation;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static java.util.Objects.requireNonNull;

public class HttpServer
{
    public enum ClientCertificate
    {
        NONE, REQUESTED, REQUIRED
    }

    private final String implementationName;
    private final HttpServerInstance instance;

    public HttpServer(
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
            ClientCertificate clientCertificate,
            Optional<MBeanServer> mBeanServer)
    {
        this(name,
                httpServerInfo,
                nodeInfo,
                config,
                httpConfig,
                httpsConfig,
                Optional.of(requireNonNull(handler, "handler is null")),
                filters,
                resources,
                serverFeatures,
                clientCertificate,
                mBeanServer,
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
    }

    public HttpServer(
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
            Optional<HttpServerFactory> explicitFactory,
            Optional<Injector> injector,
            Optional<Class<? extends Annotation>> qualifier)
    {
        HttpServerFactory factory = HttpServerFactorySelector.select(
                requireNonNull(explicitFactory, "explicitFactory is null"),
                requireNonNull(config, "config is null").getImplementation());
        this.implementationName = factory.getName();
        HttpServerContext context = new HttpServerContext(
                name,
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
                mBeanServer,
                injector,
                qualifier);
        this.instance = requireNonNull(factory.create(context), "HttpServerFactory returned null instance");
    }

    public String getImplementationName()
    {
        return implementationName;
    }

    @PostConstruct
    public void start()
            throws Exception
    {
        instance.start();
    }

    @PreDestroy
    public void stop()
            throws Exception
    {
        instance.stop();
    }

    @VisibleForTesting
    public void join()
            throws InterruptedException
    {
        instance.join();
    }

    @Managed
    @Nested
    public ConnectionStats getHttpConnectionStats()
    {
        return instance.getHttpConnectionStats();
    }

    @Managed
    @Nested
    public ConnectionStats getHttpsConnectionStats()
    {
        return instance.getHttpsConnectionStats();
    }

    @Managed
    public Long getDaysUntilCertificateExpiration()
    {
        return instance.getDaysUntilCertificateExpiration();
    }

    @Managed
    @Flatten
    public Object getBackendManagedObject()
    {
        return instance.getBackendManagedObject();
    }

    @VisibleForTesting
    public List<X509Certificate> getCertificates()
    {
        return instance.getCertificates();
    }

    public static void stopServer(AutoCloseable... cleanupSteps)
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
}
