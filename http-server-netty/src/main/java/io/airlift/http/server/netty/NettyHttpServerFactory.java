package io.airlift.http.server.netty;

import com.google.inject.Binding;
import com.google.inject.Injector;
import com.google.inject.Key;
import io.airlift.http.server.spi.HttpServerContext;
import io.airlift.http.server.spi.HttpServerFactory;
import io.airlift.http.server.spi.HttpServerInstance;
import io.netty.handler.ssl.SslContext;

import java.lang.annotation.Annotation;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static io.airlift.http.server.spi.GuiceBindingLookup.findOptionalBinding;

public class NettyHttpServerFactory
        implements HttpServerFactory
{
    public static final String NAME = "netty";
    private static final String SERVLET_FILTER_CLASS_NAME = "jakarta.servlet.Filter";

    @Override
    public String getName()
    {
        return NAME;
    }

    @Override
    public HttpServerInstance create(HttpServerContext context)
    {
        rejectServletFilters(context.injector(), context.qualifier());
        Optional<NettyHttpHandlerFactory> handlerFactory = findOptionalBinding(
                context.injector(),
                context.qualifier(),
                NettyHttpHandlerFactory.class);
        Optional<SslContext> sslContext = findOptionalBinding(
                context.injector(),
                context.qualifier(),
                SslContext.class);
        return new NettyHttpServerInstance(context, handlerFactory, sslContext);
    }

    private static void rejectServletFilters(Optional<Injector> injectorOpt, Optional<Class<? extends Annotation>> qualifier)
    {
        if (injectorOpt.isEmpty()) {
            return;
        }
        Injector injector = injectorOpt.orElseThrow();
        Class<? extends Annotation> expectedAnnotation = qualifier.orElse(null);
        for (Map.Entry<Key<?>, Binding<?>> entry : injector.getAllBindings().entrySet()) {
            Key<?> key = entry.getKey();
            if (!Objects.equals(key.getAnnotationType(), expectedAnnotation)) {
                continue;
            }
            if (!(key.getTypeLiteral().getType() instanceof ParameterizedType parameterized)
                    || !Set.class.equals(parameterized.getRawType())
                    || parameterized.getActualTypeArguments().length != 1) {
                continue;
            }
            Type elementType = parameterized.getActualTypeArguments()[0];
            if (SERVLET_FILTER_CLASS_NAME.equals(elementType.getTypeName())) {
                Object bound = entry.getValue().getProvider().get();
                if (bound instanceof Set<?> filters && !filters.isEmpty()) {
                    throw new IllegalStateException(
                            "jakarta.servlet.Filter multibindings are not supported by the Netty HTTP server (%s); migrate to io.airlift.http.server.HttpFilter or configure http-server.implementation=jetty"
                                    .formatted(filters));
                }
            }
        }
    }
}
