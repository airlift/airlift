package io.airlift.http.client.jetty;

import com.google.inject.Binder;
import com.google.inject.Key;
import com.google.inject.Module;
import io.airlift.http.client.spi.HttpClientFactory;
import jakarta.annotation.Nullable;
import org.eclipse.jetty.util.ssl.SslContextFactory;

import java.lang.annotation.Annotation;
import java.util.Optional;

import static com.google.inject.multibindings.OptionalBinder.newOptionalBinder;
import static java.util.Objects.requireNonNull;

/**
 * Explicitly selects {@link JettyHttpClientFactory} as the {@link HttpClientFactory}
 * globally or for a specific client qualifier annotation.
 */
public class JettyHttpClientModule
        implements Module
{
    private final Optional<Class<? extends Annotation>> annotation;

    public JettyHttpClientModule()
    {
        this.annotation = Optional.empty();
    }

    public JettyHttpClientModule(@Nullable Class<? extends Annotation> annotation)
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
                    .toInstance(new JettyHttpClientFactory());
            newOptionalBinder(binder, Key.get(SslContextFactory.Client.class, ann));
        }
        else {
            newOptionalBinder(binder, HttpClientFactory.class)
                    .setBinding()
                    .toInstance(new JettyHttpClientFactory());
            newOptionalBinder(binder, SslContextFactory.Client.class);
        }
    }
}
