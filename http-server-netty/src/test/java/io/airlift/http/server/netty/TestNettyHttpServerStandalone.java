package io.airlift.http.server.netty;

import com.google.inject.Injector;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.testing.TestingHttpServer;
import io.airlift.http.server.testing.TestingHttpServerModule;
import io.airlift.node.testing.TestingNodeModule;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static com.google.inject.multibindings.Multibinder.newSetBinder;
import static org.assertj.core.api.Assertions.assertThat;

public class TestNettyHttpServerStandalone
{
    @Test
    public void testAutoSelectsNettyWithoutJettyOnClasspath()
            throws Exception
    {
        Injector injector = new Bootstrap(
                new TestingNodeModule(),
                new TestingHttpServerModule("netty-standalone"),
                binder -> {
                    binder.bind(HttpHandler.class).toInstance((request, response) -> {
                        response.setContentType("text/plain");
                        response.getWriter().write("netty:" + request.getPath());
                    });
                    newSetBinder(binder, HttpFilter.class).addBinding().toInstance((request, response, next) -> {
                        response.setHeader("X-Standalone", "netty");
                        next.handle(request, response);
                    });
                })
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        try {
            TestingHttpServer server = injector.getInstance(TestingHttpServer.class);
            assertThat(server.getImplementationName()).isEqualTo("netty");

            try (HttpClient client = HttpClient.newHttpClient()) {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(server.getBaseUrl().resolve("/hello")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.body()).isEqualTo("netty:/hello");
                assertThat(response.headers().firstValue("X-Standalone")).contains("netty");
            }
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
        }
    }
}
