package io.airlift.http.server.jetty;

import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import io.airlift.http.server.spi.HttpServerContext;
import io.airlift.http.server.spi.HttpServerFactory;
import io.airlift.http.server.spi.HttpServerInstance;
import jakarta.servlet.Filter;
import jakarta.servlet.Servlet;
import org.eclipse.jetty.util.ssl.SslContextFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.Annotation;
import java.util.Optional;
import java.util.Set;

import static io.airlift.http.server.BinderUtils.qualifiedKey;
import static io.airlift.http.server.spi.GuiceBindingLookup.findOptionalBinding;

public class JettyHttpServerFactory
        implements HttpServerFactory
{
    public static final String NAME = "jetty";

    @Override
    public String getName()
    {
        return NAME;
    }

    @Override
    public HttpServerInstance create(HttpServerContext context)
    {
        Optional<JettyServletFactory> servletFactory = findOptionalBinding(
                context.injector(),
                context.qualifier(),
                JettyServletFactory.class);
        Optional<SslContextFactory.Server> sslContextFactory = findOptionalBinding(
                context.injector(),
                context.qualifier(),
                SslContextFactory.Server.class);
        Set<Filter> servletFilters = findServletFilters(context.injector(), context.qualifier());

        Servlet servlet;
        if (servletFactory.isPresent()) {
            servlet = servletFactory.orElseThrow().createServlet();
        }
        else if (context.handler().isPresent()) {
            servlet = new HttpHandlerServlet(context.handler().orElseThrow());
        }
        else {
            throw new IllegalArgumentException("Either HttpHandler or JettyServletFactory (e.g., via JaxrsModule) must be provided");
        }

        try {
            return new JettyHttpServer(context, servlet, sslContextFactory, servletFilters);
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Set<Filter> findServletFilters(Optional<Injector> injectorOpt, Optional<Class<? extends Annotation>> qualifier)
    {
        if (injectorOpt.isEmpty()) {
            return Set.of();
        }
        Injector injector = injectorOpt.orElseThrow();
        Key<Set<Filter>> key = qualifiedKey(qualifier, new TypeLiteral<Set<Filter>>() {});
        if (injector.getExistingBinding(key) != null) {
            return injector.getInstance(key);
        }
        return Set.of();
    }
}
