package io.airlift.http.server;

import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Provider;
import com.google.inject.TypeLiteral;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerBinder.HttpResourceBinding;
import io.airlift.http.server.spi.HttpServerFactory;
import io.airlift.node.NodeInfo;

import javax.management.MBeanServer;

import java.lang.annotation.Annotation;
import java.util.Optional;
import java.util.Set;

import static com.google.common.base.Throwables.throwIfUnchecked;
import static io.airlift.http.server.BinderUtils.qualifiedKey;
import static java.util.Objects.requireNonNull;

public class HttpServerProvider
        implements Provider<HttpServer>
{
    private final String name;
    private final Optional<Class<? extends Annotation>> qualifier;

    private Injector injector;
    private Optional<MBeanServer> mBeanServer = Optional.empty();

    public HttpServerProvider(String name, Optional<Class<? extends Annotation>> qualifier)
    {
        this.name = requireNonNull(name, "name is null");
        this.qualifier = requireNonNull(qualifier, "qualifier is null");
    }

    @Inject(optional = true)
    public void setMBeanServer(MBeanServer mBeanServer)
    {
        this.mBeanServer = Optional.of(requireNonNull(mBeanServer, "mBeanServer is null"));
    }

    @Inject
    public void setInjector(Injector injector)
    {
        this.injector = requireNonNull(injector, "injector is null");
    }

    @Override
    public HttpServer get()
    {
        try {
            HttpServer httpServer = new HttpServer(
                    name,
                    injector.getInstance(qualifiedKey(qualifier, HttpServerInfo.class)),
                    injector.getInstance(NodeInfo.class),
                    injector.getInstance(qualifiedKey(qualifier, HttpServerConfig.class)),
                    injector.getInstance(qualifiedKey(qualifier, new TypeLiteral<Optional<HttpConfig>>() {})),
                    injector.getInstance(qualifiedKey(qualifier, new TypeLiteral<Optional<HttpsConfig>>() {})),
                    injector.getInstance(qualifiedKey(qualifier, new TypeLiteral<Optional<HttpHandler>>() {})),
                    injector.getInstance(qualifiedKey(qualifier, new TypeLiteral<Set<HttpFilter>>() {})),
                    injector.getInstance(qualifiedKey(qualifier, new TypeLiteral<Set<HttpResourceBinding>>() {})),
                    injector.getInstance(qualifiedKey(qualifier, new TypeLiteral<Set<ServerFeature>>() {})),
                    injector.getInstance(qualifiedKey(qualifier, ClientCertificate.class)),
                    mBeanServer,
                    injector.getInstance(qualifiedKey(qualifier, new TypeLiteral<Optional<HttpServerFactory>>() {})),
                    Optional.of(injector),
                    qualifier);
            httpServer.start();
            return httpServer;
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
        catch (Exception e) {
            throwIfUnchecked(e);
            throw new RuntimeException(e);
        }
    }
}
