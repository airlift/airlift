package io.airlift.http.server.netty;

import com.google.inject.Binder;
import io.airlift.configuration.AbstractConfigurationAwareModule;
import io.airlift.http.server.spi.HttpServerFactory;
import io.airlift.http.server.testing.TestingHttpServerModule;
import jakarta.annotation.Nullable;

import java.lang.annotation.Annotation;
import java.util.Optional;

import static com.google.inject.multibindings.OptionalBinder.newOptionalBinder;
import static io.airlift.http.server.BinderUtils.qualifiedKey;
import static java.util.Objects.requireNonNull;

public class TestingNettyHttpServerModule
        extends AbstractConfigurationAwareModule
{
    private final String name;
    private final int httpPort;
    private final Optional<Class<? extends Annotation>> qualifier;
    private final @Nullable String configPrefix;

    public TestingNettyHttpServerModule(String name)
    {
        this(name, 0, Optional.empty(), null);
    }

    public TestingNettyHttpServerModule(String name, int httpPort)
    {
        this(name, httpPort, Optional.empty(), null);
    }

    public TestingNettyHttpServerModule(String name, int httpPort, Class<? extends Annotation> qualifier, String configPrefix)
    {
        this(name, httpPort, Optional.of(requireNonNull(qualifier, "qualifier is null")), requireNonNull(configPrefix, "configPrefix is null"));
    }

    private TestingNettyHttpServerModule(String name, int httpPort, Optional<Class<? extends Annotation>> qualifier, @Nullable String configPrefix)
    {
        this.name = requireNonNull(name, "name is null");
        this.httpPort = httpPort;
        this.qualifier = requireNonNull(qualifier, "qualifier is null");
        this.configPrefix = configPrefix;
    }

    @Override
    protected void setup(Binder binder)
    {
        if (qualifier.isPresent()) {
            install(new TestingHttpServerModule(name, httpPort, qualifier.orElseThrow(), requireNonNull(configPrefix)));
        }
        else {
            install(new TestingHttpServerModule(name, httpPort));
        }
        newOptionalBinder(binder, qualifiedKey(qualifier, HttpServerFactory.class))
                .setBinding()
                .to(NettyHttpServerFactory.class);
    }
}
