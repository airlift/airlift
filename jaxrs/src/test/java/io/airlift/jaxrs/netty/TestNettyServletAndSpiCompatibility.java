package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.netty.NettyHttpServer;
import io.airlift.http.server.netty.servlet.NettyHttpServletRequest;
import io.airlift.jaxrs.netty.routing.CustomParameterProvider;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.jaxrs.netty.routing.ProgrammaticRoute;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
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
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestNettyServletAndSpiCompatibility
{
    private NettyHttpServer server;
    private HttpClient httpClient;
    private StatusObservingFilter observingFilter;

    public record TenantId(String value) {}

    public static class StatusObservingFilter
            extends HttpFilter
    {
        final AtomicInteger lastObservedStatus = new AtomicInteger(-1);
        volatile boolean initialized;
        volatile boolean destroyed;

        @Override
        public void init()
        {
            initialized = true;
        }

        @Override
        public void destroy()
        {
            destroyed = true;
        }

        @Override
        protected void doFilter(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws IOException, ServletException
        {
            if ("unauthorized".equals(req.getHeader("X-Auth"))) {
                res.setHeader("WWW-Authenticate", "Bearer");
                res.sendError(HttpServletResponse.SC_UNAUTHORIZED, "missing-token");
                return;
            }
            req.setAttribute("airlift.user", "alice");
            HttpServletResponseWrapper wrapper = new HttpServletResponseWrapper(res)
            {
                @Override
                public void setStatus(int sc)
                {
                    lastObservedStatus.set(sc);
                    super.setStatus(sc);
                }
            };
            chain.doFilter(req, wrapper);
            wrapper.setHeader("X-Observed-Status", Integer.toString(wrapper.getStatus()));
        }
    }

    public static class LegacyUiServlet
            extends HttpServlet
    {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                throws IOException
        {
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentType("text/plain; charset=UTF-8");
            resp.getWriter().write("legacy-servlet:" + req.getRequestURI() + ":user=" + req.getAttribute("airlift.user"));
        }
    }

    @Path("/v1/compat")
    public static class ServletAwareJaxrsResource
    {
        @GET
        @Path("/request-info")
        @Produces(MediaType.TEXT_PLAIN)
        public String requestInfo(@Context HttpServletRequest request)
        {
            boolean hasCancelAttr = request.getAttribute(NettyHttpServletRequest.REQUEST_CANCELLATION_ATTRIBUTE) instanceof CompletableFuture<?>;
            return "user=" + request.getAttribute("airlift.user")
                    + ",param=" + request.getParameter("q")
                    + ",cancel=" + hasCancelAttr;
        }

        @GET
        @Path("/direct-write")
        public void directWrite(@Context HttpServletResponse response)
                throws IOException
        {
            response.setStatus(HttpServletResponse.SC_ACCEPTED);
            response.setHeader("X-Direct", "yes");
            response.setContentType("text/plain");
            response.getWriter().write("written-via-servlet-response");
        }
    }

    /**
     * Plain POJO with NO @Path / @GET annotations, wired via ProgrammaticRoute + CustomParameterProvider
     * (the pattern used by io.airlift.api).
     */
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
        public Optional<io.airlift.jaxrs.netty.routing.ParameterExtractor> resolve(java.lang.reflect.Parameter parameter)
        {
            if (parameter.getType() == TenantId.class) {
                return Optional.of((ctx, _, _, _) -> new TenantId(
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
                new ServletAwareJaxrsResource(),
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
                Optional.of(new LegacyUiServlet()));
        this.server.start();
        this.httpClient = HttpClient.newHttpClient();
    }

    @AfterAll
    void tearDown()
    {
        if (server != null) {
            server.stop();
        }
        assertThat(observingFilter.destroyed).isTrue();
    }

    @Test
    void testServletFilterShortCircuitAndResponseWrapper()
            throws Exception
    {
        assertThat(observingFilter.initialized).isTrue();

        // Filter short-circuits before JAX-RS
        HttpResponse<String> unauth = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/compat/request-info"))
                        .header("X-Auth", "unauthorized")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unauth.statusCode()).isEqualTo(401);
        assertThat(unauth.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        assertThat(unauth.body()).isEqualTo("missing-token");

        // Filter passes through to JAX-RS with @Context HttpServletRequest + wrapper observes status
        HttpResponse<String> ok = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/compat/request-info?q=hello"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).isEqualTo("user=alice,param=hello,cancel=true");
        assertThat(ok.headers().firstValue("X-Observed-Status")).contains("200");
        assertThat(observingFilter.lastObservedStatus.get()).isEqualTo(200);
    }

    @Test
    void testDirectHttpServletResponseWriteAndFallbackServlet()
            throws Exception
    {
        HttpResponse<String> direct = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/compat/direct-write")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(direct.statusCode()).isEqualTo(202);
        assertThat(direct.headers().firstValue("X-Direct")).contains("yes");
        assertThat(direct.body()).isEqualTo("written-via-servlet-response");

        // Unmatched path falls through to fallback Servlet (still wrapped by Filter!)
        HttpResponse<String> fallback = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/legacy/ui")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(fallback.statusCode()).isEqualTo(200);
        assertThat(fallback.body()).isEqualTo("legacy-servlet:/legacy/ui:user=alice");
        assertThat(fallback.headers().firstValue("X-Observed-Status")).contains("200");
    }

    @Test
    void testProgrammaticRouteAndCustomParameterProvider()
            throws Exception
    {
        HttpResponse<String> resp = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/programmatic/widget-9"))
                        .header("X-Tenant", "acme")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("\"item\":\"widget-9\"").contains("\"tenant\":\"acme\"");
    }
}
