package io.airlift.http.server;

import com.google.inject.Binder;
import io.airlift.configuration.AbstractConfigurationAwareModule;
import io.airlift.discovery.client.AnnouncementHttpServerInfo;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.http.server.HttpServerBinder.HttpResourceBinding;
import io.airlift.http.server.spi.HttpServerFactory;
import io.airlift.http.server.tracing.TracingHttpFilter;
import jakarta.annotation.Nullable;

import java.lang.annotation.Annotation;
import java.util.Optional;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.inject.Scopes.SINGLETON;
import static com.google.inject.multibindings.Multibinder.newSetBinder;
import static com.google.inject.multibindings.OptionalBinder.newOptionalBinder;
import static io.airlift.configuration.ConfigBinder.configBinder;
import static io.airlift.http.server.BinderUtils.qualifiedKey;
import static java.util.Objects.requireNonNull;
import static org.weakref.jmx.guice.ExportBinder.newExporter;

/**
 * Provides a fully configured instance of an HTTP server, backed by the selected
 * {@link HttpServerFactory} (Jetty or Netty), ready to use with Guice.
 */
public class HttpServerModule
        extends AbstractConfigurationAwareModule
{
    private final String name;
    private final Optional<Class<? extends Annotation>> qualifier;
    private final @Nullable String configPrefix;

    public HttpServerModule(String name, Optional<Class<? extends Annotation>> qualifier, @Nullable String configPrefix)
    {
        this.name = requireNonNull(name, "name is null");
        this.qualifier = requireNonNull(qualifier, "qualifier is null");
        this.configPrefix = configPrefix;

        if (this.qualifier.isPresent()) {
            checkArgument(this.configPrefix != null, "qualifier is present but configPrefix is null");
        }
    }

    public HttpServerModule(String name, Class<? extends Annotation> qualifier, @Nullable String configPrefix)
    {
        this(name, Optional.of(requireNonNull(qualifier, "qualifier is null")), configPrefix);
    }

    public HttpServerModule()
    {
        this("http-server", Optional.empty(), null);
    }

    @Override
    protected void setup(Binder binder)
    {
        binder.bind(qualifiedKey(qualifier, HttpServer.class))
                .toProvider(new HttpServerProvider(name, qualifier))
                .in(SINGLETON);
        newOptionalBinder(binder, qualifiedKey(qualifier, ClientCertificate.class)).setDefault().toInstance(ClientCertificate.NONE);
        newOptionalBinder(binder, qualifiedKey(qualifier, HttpServerFactory.class));
        newExporter(binder).export(qualifiedKey(qualifier, HttpServer.class)).withGeneratedName();
        newSetBinder(binder, qualifiedKey(qualifier, ServerFeature.class));
        newSetBinder(binder, qualifiedKey(qualifier, HttpFilter.class)).addBinding()
                .to(TracingHttpFilter.class)
                .in(SINGLETON);
        newSetBinder(binder, qualifiedKey(qualifier, HttpResourceBinding.class));
        newOptionalBinder(binder, qualifiedKey(qualifier, HttpHandler.class));
        configBinder(binder).bindConfig(qualifiedKey(qualifier, HttpServerConfig.class), HttpServerConfig.class, configPrefix);
        newOptionalBinder(binder, qualifiedKey(qualifier, HttpConfig.class));
        newOptionalBinder(binder, qualifiedKey(qualifier, HttpsConfig.class));

        binder.bind(qualifiedKey(qualifier, AnnouncementHttpServerInfo.class))
                .toProvider(new AnnouncementHttpServerInfoProvider(qualifier))
                .in(SINGLETON);

        binder.bind(qualifiedKey(qualifier, HttpServerInfo.class))
                .toProvider(new HttpServerInfoProvider(qualifier))
                .in(SINGLETON);

        HttpServerConfig config = buildConfigObject(qualifiedKey(qualifier, HttpServerConfig.class), HttpServerConfig.class, configPrefix);
        if (config.isHttpEnabled()) {
            configBinder(binder).bindConfig(qualifiedKey(qualifier, HttpConfig.class), HttpConfig.class, configPrefix);
        }
        if (config.isHttpsEnabled()) {
            configBinder(binder).bindConfig(qualifiedKey(qualifier, HttpsConfig.class), HttpsConfig.class, configPrefix);
        }
    }
}
