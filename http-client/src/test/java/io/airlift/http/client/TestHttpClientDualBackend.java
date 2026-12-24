package io.airlift.http.client;

import com.google.inject.BindingAnnotation;
import com.google.inject.Injector;
import com.google.inject.Key;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.jetty.JettyHttpClient;
import io.airlift.http.client.netty.NettyHttpClient;
import io.airlift.http.client.spi.HttpClientFactorySelector;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.util.Map;
import java.util.Optional;

import static io.airlift.http.client.HttpClientBinder.httpClientBinder;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static org.assertj.core.api.Assertions.assertThat;

public class TestHttpClientDualBackend
{
    @Retention(RUNTIME)
    @Target({FIELD, PARAMETER, METHOD})
    @BindingAnnotation
    private @interface ForTest {}

    @Test
    public void testServiceLoaderDiscoversBothBackends()
    {
        assertThat(HttpClientFactorySelector.select(Optional.empty(), null).getName()).isEqualTo("jetty");
        assertThat(HttpClientFactorySelector.select(Optional.empty(), "jetty").getName()).isEqualTo("jetty");
        assertThat(HttpClientFactorySelector.select(Optional.empty(), "netty").getName()).isEqualTo("netty");
    }

    @Test
    public void testBootstrapDefaultIsJetty()
            throws Exception
    {
        Bootstrap app = new Bootstrap(binder -> httpClientBinder(binder).bindHttpClient("test", ForTest.class));
        Injector injector = app.doNotInitializeLogging().quiet().initialize();
        try {
            HttpClient client = injector.getInstance(Key.get(HttpClient.class, ForTest.class));
            assertThat(client).isInstanceOf(JettyHttpClient.class);
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
        }
    }

    @Test
    public void testBootstrapSelectsNetty()
            throws Exception
    {
        Bootstrap app = new Bootstrap(binder -> httpClientBinder(binder).bindHttpClient("test", ForTest.class));
        Injector injector = app
                .setRequiredConfigurationProperties(Map.of("test.http-client.implementation", "netty"))
                .doNotInitializeLogging()
                .quiet()
                .initialize();
        try {
            HttpClient client = injector.getInstance(Key.get(HttpClient.class, ForTest.class));
            assertThat(client).isInstanceOf(NettyHttpClient.class);
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
        }
    }
}
