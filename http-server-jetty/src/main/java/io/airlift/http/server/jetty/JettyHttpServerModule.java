package io.airlift.http.server.jetty;

import com.google.inject.Binder;
import io.airlift.configuration.AbstractConfigurationAwareModule;
import io.airlift.http.server.HttpServerModule;
import io.airlift.http.server.spi.HttpServerFactory;
import jakarta.annotation.Nullable;

import java.lang.annotation.Annotation;
import java.util.Optional;

import static com.google.inject.multibindings.OptionalBinder.newOptionalBinder;
import static io.airlift.http.server.BinderUtils.qualifiedKey;
import static java.util.Objects.requireNonNull;

public class JettyHttpServerModule
        extends AbstractConfigurationAwareModule
{
    private final String name;
    private final Optional<Class<? extends Annotation>> qualifier;
    private final @Nullable String configPrefix;

    public JettyHttpServerModule()
    {
        this("http-server", Optional.empty(), null);
    }

    public JettyHttpServerModule(String name, Class<? extends Annotation> qualifier, @Nullable String configPrefix)
    {
        this(name, Optional.of(requireNonNull(qualifier, "qualifier is null")), configPrefix);
    }

    public JettyHttpServerModule(String name, Optional<Class<? extends Annotation>> qualifier, @Nullable String configPrefix)
    {
        this.name = requireNonNull(name, "name is null");
        this.qualifier = requireNonNull(qualifier, "qualifier is null");
        this.configPrefix = configPrefix;
    }

    @Override
    protected void setup(Binder binder)
    {
        install(new HttpServerModule(name, qualifier, configPrefix));
        newOptionalBinder(binder, qualifiedKey(qualifier, HttpServerFactory.class))
                .setBinding()
                .to(JettyHttpServerFactory.class);
    }
}
