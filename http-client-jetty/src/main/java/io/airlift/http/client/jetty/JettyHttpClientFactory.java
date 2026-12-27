package io.airlift.http.client.jetty;

import io.airlift.http.client.HttpClient;
import io.airlift.http.client.spi.HttpClientContext;
import io.airlift.http.client.spi.HttpClientFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;

import java.util.Optional;

import static io.airlift.http.client.spi.GuiceBindingLookup.findOptionalBinding;

public class JettyHttpClientFactory
        implements HttpClientFactory
{
    public static final String NAME = "jetty";

    @Override
    public String getName()
    {
        return NAME;
    }

    @Override
    public HttpClient create(HttpClientContext context)
    {
        Optional<SslContextFactory.Client> sslContextFactory = findOptionalBinding(
                context.injector(),
                context.annotation(),
                SslContextFactory.Client.class);
        return new JettyHttpClient(
                context.name(),
                context.config(),
                context.filters(),
                context.openTelemetry(),
                context.tracer(),
                context.environment(),
                sslContextFactory,
                context.httpStatusListeners());
    }
}
