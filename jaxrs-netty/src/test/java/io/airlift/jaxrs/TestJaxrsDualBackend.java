package io.airlift.jaxrs;

import com.google.inject.Injector;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.http.client.jetty.JettyHttpClient;
import io.airlift.http.client.netty.NettyHttpClient;
import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;
import io.airlift.http.server.testing.TestingHttpServer;
import io.airlift.http.server.testing.TestingHttpServerModule;
import io.airlift.json.JsonModule;
import io.airlift.node.testing.TestingNodeModule;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static com.google.inject.multibindings.Multibinder.newSetBinder;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static io.airlift.jaxrs.JaxrsBinder.jaxrsBinder;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

public class TestJaxrsDualBackend
{
    @ParameterizedTest
    @ValueSource(strings = {"jetty", "netty"})
    public void testJaxrsFeaturesAcrossBackends(String implementation)
            throws Exception
    {
        ProgrammaticHandler programmaticHandler = new ProgrammaticHandler();
        Method programmaticMethod = ProgrammaticHandler.class.getMethod("handle", CustomToken.class);
        ProgrammaticRoute route = ProgrammaticRoute.builder("/programmatic", "GET", programmaticHandler, programmaticMethod)
                .produces(MediaType.TEXT_PLAIN_TYPE)
                .build();

        AtomicReference<String> tracedRoute = new AtomicReference<>();
        ContainerRequestFilter traceProbe = ctx -> {
            tracedRoute.set(ctx.getUriInfo().getMatchedResourceTemplate());
        };
        Injector injector = new Bootstrap(
                new TestingNodeModule(),
                new TestingHttpServerModule("dual-backend-" + implementation),
                new JsonModule(),
                new JaxrsModule(),
                binder -> {
                    jaxrsBinder(binder).bind(DualResource.class);
                    jaxrsBinder(binder).bindInstance(route);
                    jaxrsBinder(binder).bindInstance(new CustomTokenProvider());
                    jaxrsBinder(binder).bindInstance(traceProbe);
                    newSetBinder(binder, HttpFilter.class).addBinding().to(HeaderFilter.class);
                })
                .setRequiredConfigurationProperties(Map.of("http-server.implementation", implementation))
                .doNotInitializeLogging()
                .quiet()
                .initialize();

        try {
            TestingHttpServer server = injector.getInstance(TestingHttpServer.class);
            try (HttpClient client = "jetty".equals(implementation)
                    ? new JettyHttpClient(new HttpClientConfig())
                    : new NettyHttpClient(new HttpClientConfig())) {
                StringResponse hello = client.execute(
                        prepareGet().setUri(server.getBaseUrl().resolve("/dual/hello")).build(),
                        createStringResponseHandler());
                assertThat(hello.getStatusCode()).isEqualTo(200);
                assertThat(hello.getBody()).isEqualTo("hello:/dual/hello");
                assertThat(hello.getHeader(HeaderName.of("X-Filter-Applied"))).contains("yes");

                StringResponse bytes = client.execute(
                        prepareGet().setUri(server.getBaseUrl().resolve("/dual/bytes")).build(),
                        createStringResponseHandler());
                assertThat(bytes.getStatusCode()).isEqualTo(200);
                assertThat(bytes.getBody()).isEqualTo("zero-copy-payload");

                StringResponse prog = client.execute(
                        prepareGet().setUri(server.getBaseUrl().resolve("/programmatic")).addHeader(HeaderName.of("X-Token"), "abc123").build(),
                        createStringResponseHandler());
                assertThat(prog.getStatusCode()).isEqualTo(200);
                assertThat(prog.getBody()).isEqualTo("token=abc123");
                assertThat(tracedRoute.get()).isEqualTo("/programmatic");
            }
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
        }
    }

    @Path("/dual")
    public static class DualResource
    {
        @GET
        @Path("/hello")
        @Produces(MediaType.TEXT_PLAIN)
        public String hello(@Context HttpRequest request)
        {
            return "hello:" + request.getRequestUri();
        }

        @GET
        @Path("/bytes")
        @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public ByteBufferListEntity bytes()
        {
            return new ByteBufferListEntity(List.of(
                    ByteBuffer.wrap("zero-copy-".getBytes(UTF_8)),
                    ByteBuffer.wrap("payload".getBytes(UTF_8))));
        }
    }

    public record CustomToken(String value) {}

    public static class CustomTokenProvider
            implements CustomParameterProvider
    {
        @Override
        public boolean supports(Class<?> rawType, Type genericType, Annotation[] annotations)
        {
            return CustomToken.class.equals(rawType);
        }

        @Override
        public Optional<CustomParameterExtractor> resolve(Parameter parameter)
        {
            if (CustomToken.class.equals(parameter.getType())) {
                return Optional.of(ctx -> new CustomToken(ctx.getHeaderString("X-Token")));
            }
            return Optional.empty();
        }
    }

    public static class ProgrammaticHandler
    {
        public String handle(CustomToken token)
        {
            return "token=" + token.value();
        }
    }

    public static class HeaderFilter
            implements HttpFilter
    {
        @Override
        public void filter(HttpRequest request, HttpResponse response, HttpHandler next)
                throws java.io.IOException
        {
            response.setHeader("X-Filter-Applied", "yes");
            next.handle(request, response);
        }
    }
}
