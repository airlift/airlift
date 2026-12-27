package io.airlift.http.server;

import com.google.inject.BindingAnnotation;
import com.google.inject.Injector;
import com.google.inject.Key;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.http.client.jetty.JettyHttpClient;
import io.airlift.http.client.jetty.JettyHttpClientModule;
import io.airlift.http.client.netty.NettyHttpClient;
import io.airlift.http.client.netty.NettyHttpClientModule;
import io.airlift.http.server.jetty.JettyHttpServerModule;
import io.airlift.http.server.jetty.TestingJettyHttpServerModule;
import io.airlift.http.server.netty.NettyHttpServerModule;
import io.airlift.http.server.netty.TestingNettyHttpServerModule;
import io.airlift.http.server.testing.TestingHttpServer;
import io.airlift.http.server.testing.TestingHttpServerModule;
import io.airlift.node.testing.TestingNodeModule;
import io.airlift.tracing.TracingModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.annotation.Retention;
import java.util.Map;

import static io.airlift.http.client.HttpClientBinder.httpClientBinder;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static org.assertj.core.api.Assertions.assertThat;

public class TestHttpServerDualBackend
{
    @Test
    public void testDefaultsToJettyWhenBothPresent()
    {
        Injector injector = new Bootstrap(
                new TestingNodeModule(),
                new TestingHttpServerModule("default-backend"),
                binder -> {
                    binder.bind(HttpHandler.class).to(DummyHandler.class);
                    httpClientBinder(binder).bindHttpClient("test", TestClient.class);
                })
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        try {
            TestingHttpServer server = injector.getInstance(TestingHttpServer.class);
            HttpClient client = injector.getInstance(Key.get(HttpClient.class, TestClient.class));
            assertThat(server.getImplementationName()).isEqualTo("jetty");
            assertThat(client).isInstanceOf(JettyHttpClient.class);
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "jetty, jetty",
            "jetty, netty",
            "netty, jetty",
            "netty, netty",
    })
    public void testConfigPropertySelection(String serverImpl, String clientImpl)
    {
        Injector injector = new Bootstrap(
                new TestingNodeModule(),
                new TestingHttpServerModule("config-" + serverImpl + "-" + clientImpl),
                binder -> {
                    binder.bind(HttpHandler.class).toInstance((request, response) -> {
                        response.setContentType("text/plain");
                        response.getWriter().write("ok:" + serverImpl + ":" + request.getRequestUri());
                    });
                    httpClientBinder(binder).bindHttpClient("test", TestClient.class);
                })
                .setRequiredConfigurationProperties(Map.of(
                        "http-server.implementation", serverImpl,
                        "test.http-client.implementation", clientImpl))
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        try {
            TestingHttpServer server = injector.getInstance(TestingHttpServer.class);
            HttpClient client = injector.getInstance(Key.get(HttpClient.class, TestClient.class));

            assertThat(server.getImplementationName()).isEqualTo(serverImpl);
            assertThat(client).isInstanceOf("jetty".equals(clientImpl) ? JettyHttpClient.class : NettyHttpClient.class);

            StringResponse response = client.execute(
                    prepareGet().setUri(server.getBaseUrl().resolve("/ping")).build(),
                    createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getBody()).isEqualTo("ok:" + serverImpl + ":/ping");
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
        }
    }

    @Test
    public void testExplicitModulesOverrideDefault()
    {
        Injector nettyInjector = new Bootstrap(
                new TestingNodeModule(),
                new TestingNettyHttpServerModule("explicit-netty"),
                new NettyHttpClientModule(),
                binder -> {
                    binder.bind(HttpHandler.class).to(DummyHandler.class);
                    httpClientBinder(binder).bindHttpClient("test", TestClient.class);
                })
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        try {
            assertThat(nettyInjector.getInstance(TestingHttpServer.class).getImplementationName()).isEqualTo("netty");
            assertThat(nettyInjector.getInstance(Key.get(HttpClient.class, TestClient.class))).isInstanceOf(NettyHttpClient.class);
        }
        finally {
            nettyInjector.getInstance(LifeCycleManager.class).stop();
        }

        Injector jettyInjector = new Bootstrap(
                new TestingNodeModule(),
                new TestingJettyHttpServerModule("explicit-jetty"),
                new JettyHttpClientModule(),
                binder -> {
                    binder.bind(HttpHandler.class).to(DummyHandler.class);
                    httpClientBinder(binder).bindHttpClient("test", TestClient.class);
                })
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        try {
            assertThat(jettyInjector.getInstance(TestingHttpServer.class).getImplementationName()).isEqualTo("jetty");
            assertThat(jettyInjector.getInstance(Key.get(HttpClient.class, TestClient.class))).isInstanceOf(JettyHttpClient.class);
        }
        finally {
            jettyInjector.getInstance(LifeCycleManager.class).stop();
        }
    }

    @Test
    public void testExplicitProductionModules()
    {
        Injector nettyInjector = new Bootstrap(
                new TestingNodeModule(),
                new TracingModule("test", "1.0"),
                new NettyHttpServerModule(),
                binder -> binder.bind(HttpHandler.class).to(DummyHandler.class))
                .setRequiredConfigurationProperties(Map.of(
                        "http-server.http.port", "0",
                        "http-server.log.enabled", "false"))
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        try {
            assertThat(nettyInjector.getInstance(HttpServer.class).getImplementationName()).isEqualTo("netty");
        }
        finally {
            nettyInjector.getInstance(LifeCycleManager.class).stop();
        }

        Injector jettyInjector = new Bootstrap(
                new TestingNodeModule(),
                new TracingModule("test", "1.0"),
                new JettyHttpServerModule(),
                binder -> binder.bind(HttpHandler.class).to(DummyHandler.class))
                .setRequiredConfigurationProperties(Map.of(
                        "http-server.http.port", "0",
                        "http-server.log.enabled", "false"))
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        try {
            assertThat(jettyInjector.getInstance(HttpServer.class).getImplementationName()).isEqualTo("jetty");
        }
        finally {
            jettyInjector.getInstance(LifeCycleManager.class).stop();
        }
    }

    @BindingAnnotation
    @Retention(RUNTIME)
    private @interface TestClient {}
}
