package io.airlift.jaxrs;

import com.google.inject.Binder;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Module;
import com.google.inject.Provider;
import io.airlift.http.server.netty.NettyHttpHandlerFactory;
import io.airlift.jaxrs.netty.NettyJaxrsHandler;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;

import java.lang.annotation.Annotation;
import java.util.Optional;

import static com.google.inject.Scopes.SINGLETON;
import static com.google.inject.multibindings.OptionalBinder.newOptionalBinder;
import static io.airlift.jaxrs.BinderUtils.qualifiedKey;
import static java.util.Objects.requireNonNull;

final class NettyJaxrsModule
        implements Module
{
    private final Optional<Class<? extends Annotation>> qualifier;

    NettyJaxrsModule(Optional<Class<? extends Annotation>> qualifier)
    {
        this.qualifier = requireNonNull(qualifier, "qualifier is null");
    }

    @Override
    public void configure(Binder binder)
    {
        // Do not bind as Guice SINGLETON so Stage.PRODUCTION does not eagerly initialize Netty JaxrsRouter when Jetty is active;
        // JaxrsRouterProvider lazily caches its singleton instance on first access.
        binder.bind(qualifiedKey(qualifier, JaxrsRouter.class))
                .toProvider(new JaxrsRouterProvider(qualifier));
        newOptionalBinder(binder, qualifiedKey(qualifier, NettyHttpHandlerFactory.class))
                .setBinding()
                .toProvider(new NettyJaxrsHandlerFactoryProvider(qualifier))
                .in(SINGLETON);
    }

    private static final class NettyJaxrsHandlerFactoryProvider
            implements Provider<NettyHttpHandlerFactory>
    {
        private final Optional<Class<? extends Annotation>> qualifier;
        private Injector injector;

        private NettyJaxrsHandlerFactoryProvider(Optional<Class<? extends Annotation>> qualifier)
        {
            this.qualifier = qualifier;
        }

        @Inject
        public void setInjector(Injector injector)
        {
            this.injector = injector;
        }

        @Override
        public NettyHttpHandlerFactory get()
        {
            return config -> new NettyJaxrsHandler(injector.getInstance(qualifiedKey(qualifier, JaxrsRouter.class)), config);
        }
    }
}
