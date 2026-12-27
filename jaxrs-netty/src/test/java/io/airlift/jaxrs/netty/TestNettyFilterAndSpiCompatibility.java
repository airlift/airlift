package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpRequest;
import io.airlift.http.server.HttpResponse;
import io.airlift.http.server.HttpResponseWrapper;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.netty.NettyHttpServer;
import io.airlift.jaxrs.CustomParameterProvider;
import io.airlift.jaxrs.ProgrammaticRoute;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestNettyFilterAndSpiCompatibility
{
    private NettyHttpServer server;
    private HttpClient httpClient;
    private StatusObservingFilter observingFilter;

    public record TenantId(String value) {}

    public static class StatusObservingFilter
            implements HttpFilter
    {
        final AtomicInteger lastObservedStatus = new AtomicInteger(-1);

        @Override
        public void filter(HttpRequest req, HttpResponse res, HttpHandler next)
                throws IOException
        {
            if ("unauthorized".equals(req.getHeader("X-Auth"))) {
                res.setHeader("WWW-Authenticate", "Bearer");
                res.sendError(401, "missing-token");
                return;
            }
            req.setAttribute("airlift.user", "alice");
            HttpResponseWrapper wrapper = new HttpResponseWrapper(res)
            {
                @Override
                public void setStatus(int sc)
                {
                    lastObservedStatus.set(sc);
                    super.setStatus(sc);
                }
            };
            next.handle(req, wrapper);
            wrapper.setHeader("X-Observed-Status", Integer.toString(wrapper.getStatus()));
        }
    }

    public static class LegacyUiHandler
            implements HttpHandler
    {
        @Override
        public void handle(HttpRequest req, HttpResponse resp)
                throws IOException
        {
            resp.setStatus(200);
            resp.setContentType("text/plain; charset=UTF-8");
            resp.getWriter().write("legacy-handler:" + req.getRequestUri() + ":user=" + req.getAttribute("airlift.user"));
        }
    }

    @Path("/v1/compat")
    public static class HttpAwareJaxrsResource
    {
        @GET
        @Path("/request-info")
        @Produces(MediaType.TEXT_PLAIN)
        public String requestInfo(@Context HttpRequest request)
        {
            boolean hasCancelAttr = request.getAttribute(HttpRequest.REQUEST_CANCELLATION_ATTRIBUTE) instanceof CompletableFuture<?>;
            return "user=" + request.getAttribute("airlift.user")
                    + ",param=" + request.getQueryParameter("q")
                    + ",cancel=" + hasCancelAttr;
        }

        @GET
        @Path("/direct-write")
        public void directWrite(@Context HttpResponse response)
                throws IOException
        {
            response.setStatus(202);
            response.setHeader("X-Direct", "yes");
            response.setContentType("text/plain");
            response.getWriter().write("written-via-http-response");
        }
    }

    public static class ProgrammaticController
    {
        public Map<String, String> lookup(@PathParam("item") String item, TenantId tenantId)
        {
            return Map.of("item", item, "tenant", tenantId.value());
        }
    }

    public static class TenantIdParameterProvider
            implements CustomParameterProvider
    {
        @Override
        public boolean supports(Class<?> rawType, java.lang.reflect.Type genericType, java.lang.annotation.Annotation[] annotations)
        {
            return rawType == TenantId.class;
        }

        @Override
        public Optional<CustomParameterExtractor> resolve(java.lang.reflect.Parameter parameter)
        {
            if (parameter.getType() == TenantId.class) {
                return Optional.of(ctx -> new TenantId(
                        Optional.ofNullable(ctx.getHeaderString("X-Tenant")).orElse("default")));
            }
            return Optional.empty();
        }
    }

    @BeforeAll
    void setUp()
            throws Exception
    {
        observingFilter = new StatusObservingFilter();
        ProgrammaticController controller = new ProgrammaticController();
        ProgrammaticRoute route = ProgrammaticRoute.builder(
                        "/v1/programmatic/{item}",
                        "GET",
                        controller,
                        ProgrammaticController.class.getMethod("lookup", String.class, TenantId.class))
                .produces(MediaType.APPLICATION_JSON_TYPE)
                .build();

        JaxrsRouter router = JaxrsRouter.fromComponents(JsonMapper.builder().build(), List.of(
                new HttpAwareJaxrsResource(),
                new TenantIdParameterProvider(),
                route));
        this.server = new NettyHttpServer(
                new HttpServerConfig(),
                Optional.of(new HttpConfig().setHttpPort(0)),
                Optional.empty(),
                HttpServer.ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "test",
                Optional.of(config -> new NettyJaxrsHandler(router, config)),
                Optional.empty(),
                List.of(observingFilter),
                Optional.of(new LegacyUiHandler()));
        this.server.start();
        this.httpClient = HttpClient.newHttpClient();
    }

    @AfterAll
    void tearDown()
    {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void testFilterShortCircuitAndResponseWrapper()
            throws Exception
    {
        // Filter short-circuits before JAX-RS
        java.net.http.HttpResponse<String> unauth = httpClient.send(
                java.net.http.HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/compat/request-info"))
                        .header("X-Auth", "unauthorized")
                        .GET()
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(unauth.statusCode()).isEqualTo(401);
        assertThat(unauth.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        assertThat(unauth.body()).isEqualTo("missing-token");

        // Filter passes through to JAX-RS with @Context HttpRequest + wrapper observes status
        java.net.http.HttpResponse<String> ok = httpClient.send(
                java.net.http.HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/compat/request-info?q=hello"))
                        .GET()
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).isEqualTo("user=alice,param=hello,cancel=true");
        assertThat(ok.headers().firstValue("X-Observed-Status")).contains("200");
        assertThat(observingFilter.lastObservedStatus.get()).isEqualTo(200);
    }

    @Test
    void testDirectHttpResponseWriteAndFallbackHandler()
            throws Exception
    {
        java.net.http.HttpResponse<String> direct = httpClient.send(
                java.net.http.HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/compat/direct-write")).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(direct.statusCode()).isEqualTo(202);
        assertThat(direct.headers().firstValue("X-Direct")).contains("yes");
        assertThat(direct.body()).isEqualTo("written-via-http-response");

        // Unmatched path falls through to fallback HttpHandler (still wrapped by HttpFilter!)
        java.net.http.HttpResponse<String> fallback = httpClient.send(
                java.net.http.HttpRequest.newBuilder(server.getHttpUri().resolve("/legacy/ui")).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(fallback.statusCode()).isEqualTo(200);
        assertThat(fallback.body()).isEqualTo("legacy-handler:/legacy/ui:user=alice");
        assertThat(fallback.headers().firstValue("X-Observed-Status")).contains("200");
    }

    @Test
    void testProgrammaticRouteAndCustomParameterProvider()
            throws Exception
    {
        java.net.http.HttpResponse<String> resp = httpClient.send(
                java.net.http.HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/programmatic/widget-9"))
                        .header("X-Tenant", "acme")
                        .GET()
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("\"item\":\"widget-9\"").contains("\"tenant\":\"acme\"");
    }
}
