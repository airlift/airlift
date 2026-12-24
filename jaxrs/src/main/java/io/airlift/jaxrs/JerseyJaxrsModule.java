package io.airlift.jaxrs;

import com.google.inject.Binder;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Module;
import com.google.inject.Provider;
import io.airlift.http.server.jetty.JettyServletFactory;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.glassfish.jersey.server.ResourceConfig;
import org.glassfish.jersey.servlet.ServletContainer;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.util.Optional;

import static com.google.inject.Scopes.SINGLETON;
import static com.google.inject.multibindings.OptionalBinder.newOptionalBinder;
import static io.airlift.jaxrs.BinderUtils.qualifiedKey;
import static io.airlift.jaxrs.RemoteAddressFeature.REMOTE_ADDRESS_ATTRIBUTE;
import static java.util.Objects.requireNonNull;

final class JerseyJaxrsModule
        implements Module
{
    private final Optional<Class<? extends Annotation>> qualifier;

    JerseyJaxrsModule(Optional<Class<? extends Annotation>> qualifier)
    {
        this.qualifier = requireNonNull(qualifier, "qualifier is null");
    }

    @Override
    public void configure(Binder binder)
    {
        // Do not bind as Guice SINGLETON so Stage.PRODUCTION does not eagerly initialize Jersey when Netty is active;
        // JaxrsResourceConfigProvider lazily caches its singleton instance on first access.
        binder.bind(qualifiedKey(qualifier, ResourceConfig.class))
                .toProvider(new JaxrsResourceConfigProvider(qualifier));
        newOptionalBinder(binder, qualifiedKey(qualifier, JettyServletFactory.class))
                .setBinding()
                .toProvider(new JerseyServletFactoryProvider(qualifier))
                .in(SINGLETON);
    }

    private static final class JerseyServletFactoryProvider
            implements Provider<JettyServletFactory>
    {
        private final Optional<Class<? extends Annotation>> qualifier;
        private Injector injector;

        private JerseyServletFactoryProvider(Optional<Class<? extends Annotation>> qualifier)
        {
            this.qualifier = qualifier;
        }

        @Inject
        public void setInjector(Injector injector)
        {
            this.injector = injector;
        }

        @Override
        public JettyServletFactory get()
        {
            return () -> new AirliftServletContainer(injector.getInstance(qualifiedKey(qualifier, ResourceConfig.class)));
        }
    }

    private static final class AirliftServletContainer
            extends ServletContainer
    {
        private AirliftServletContainer(ResourceConfig resourceConfig)
        {
            super(resourceConfig);
        }

        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response)
                throws ServletException, IOException
        {
            if (request.getAttribute(REMOTE_ADDRESS_ATTRIBUTE) == null) {
                String remoteAddr = request.getRemoteAddr();
                request.setAttribute(REMOTE_ADDRESS_ATTRIBUTE, (remoteAddr != null) ? RemoteAddress.of(remoteAddr) : RemoteAddress.empty());
            }
            super.service(request, response);
        }
    }
}
