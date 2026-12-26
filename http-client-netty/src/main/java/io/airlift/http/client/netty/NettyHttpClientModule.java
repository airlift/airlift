package io.airlift.http.client.netty;

import com.google.inject.Binder;
import com.google.inject.Key;
import com.google.inject.Module;
import io.airlift.http.client.spi.HttpClientFactory;
import io.netty.handler.ssl.SslContext;
import jakarta.annotation.Nullable;

import java.lang.annotation.Annotation;
import java.util.Optional;

import static com.google.inject.multibindings.OptionalBinder.newOptionalBinder;
import static java.util.Objects.requireNonNull;

/**
 * Explicitly selects {@link NettyHttpClientFactory} as the {@link HttpClientFactory}
 * globally or for a specific client qualifier annotation.
 */
public class NettyHttpClientModule
        implements Module
{
    private final Optional<Class<? extends Annotation>> annotation;

    public NettyHttpClientModule()
    {
        this.annotation = Optional.empty();
    }

    public NettyHttpClientModule(@Nullable Class<? extends Annotation> annotation)
    {
        this.annotation = Optional.ofNullable(annotation);
    }

    @Override
    public void configure(Binder binder)
    {
        requireNonNull(binder, "binder is null");
        if (annotation.isPresent()) {
            Class<? extends Annotation> ann = annotation.orElseThrow();
            newOptionalBinder(binder, Key.get(HttpClientFactory.class, ann))
                    .setBinding()
                    .toInstance(new NettyHttpClientFactory());
            newOptionalBinder(binder, Key.get(SslContext.class, ann));
        }
        else {
            newOptionalBinder(binder, HttpClientFactory.class)
                    .setBinding()
                    .toInstance(new NettyHttpClientFactory());
            newOptionalBinder(binder, SslContext.class);
        }
    }
}
