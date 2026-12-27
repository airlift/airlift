package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.netty.NettyHttpServer;
import io.airlift.jaxrs.JaxRsJsonMapper;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.jaxrs.netty.routing.PathTemplate;
import io.airlift.jaxrs.netty.routing.ProviderRegistry;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.ext.Provider;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestNettyJaxrsFixes
{
    public record MessageDto(String text) {}

    @Path("/v1/fixes")
    public static class FixesResource
    {
        @GET
        @Path("/json")
        @Produces(MediaType.APPLICATION_JSON)
        public MessageDto json()
        {
            return new MessageDto("hello");
        }

        @GET
        @Path("/principal")
        @Produces(MediaType.TEXT_PLAIN)
        public String principal(@Context SecurityContext securityContext)
        {
            Principal principal = securityContext.getUserPrincipal();
            return principal == null ? "none" : principal.getName();
        }

        @GET
        @Path("/void")
        public void empty() {}

        @GET
        @Path("/param/{id}")
        @Produces(MediaType.TEXT_PLAIN)
        public String param(@PathParam("id") String id)
        {
            return "id:" + id;
        }
    }

    @Provider
    public static class TagResponseFilter
            implements ContainerResponseFilter
    {
        @Override
        public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext)
        {
            responseContext.getHeaders().putSingle("X-Response-Filter", "ran");
        }
    }

    @Path("/v1/bad")
    public static class UnsupportedContextResource
    {
        @Context
        private String unsupported;

        @GET
        public String get()
        {
            return unsupported;
        }
    }

    @Test
    void testAcceptCharsetAndWildcardAndNosniff()
            throws Exception
    {
        JsonMapper jsonMapper = JsonMapper.builder().build();
        ProviderRegistry providers = new ProviderRegistry(
                jsonMapper,
                List.of(),
                List.of(new TagResponseFilter()),
                List.of(),
                List.of(new JaxRsJsonMapper(jsonMapper)),
                List.of(new JaxRsJsonMapper(jsonMapper)));
        assertThat(providers.hasNoCustomWriters()).isTrue();
        assertThat(providers.hasBuiltInJsonMapper()).isTrue();

        JaxrsRouter router = new JaxrsRouter(List.of(new FixesResource()), providers);
        NettyHttpServer server = startServer(router, List.of());
        try {
            HttpClient client = HttpClient.newHttpClient();

            HttpResponse<String> charsetResp = client.send(
                    HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/fixes/json"))
                            .header("Accept", "application/json;charset=utf-8")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(charsetResp.statusCode()).isEqualTo(200);
            assertThat(charsetResp.headers().firstValue("content-type")).contains("application/json");
            assertThat(charsetResp.headers().firstValue("x-content-type-options")).contains("nosniff");
            assertThat(charsetResp.body()).isEqualTo("{\"text\":\"hello\"}");

            // Bare "*" Accept header (non-standard client shorthand for "*/*")
            HttpResponse<String> wildcardResp = client.send(
                    HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/fixes/json"))
                            .header("Accept", "*")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(wildcardResp.statusCode()).isEqualTo(200);
        }
        finally {
            server.stop();
        }
    }

    @Test
    void testHttpFilterPrincipalAndVoidHeaderPreserves204AndRunsResponseFilters()
            throws Exception
    {
        HttpFilter authAndHeaderFilter = (request, response, next) -> {
            request.setUserPrincipal(() -> "alice");
            response.setHeader("X-Http-Filter", "set");
            next.handle(request, response);
        };
        JsonMapper jsonMapper = JsonMapper.builder().build();
        ProviderRegistry providers = new ProviderRegistry(
                jsonMapper,
                List.of(),
                List.of(new TagResponseFilter()),
                List.of(),
                List.of(),
                List.of());
        JaxrsRouter router = new JaxrsRouter(List.of(new FixesResource()), providers);
        NettyHttpServer server = startServer(router, List.of(authAndHeaderFilter));
        try {
            HttpClient client = HttpClient.newHttpClient();

            HttpResponse<String> principalResp = client.send(
                    HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/fixes/principal")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(principalResp.statusCode()).isEqualTo(200);
            assertThat(principalResp.body()).isEqualTo("alice");

            HttpResponse<String> voidResp = client.send(
                    HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/fixes/void")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(voidResp.statusCode()).isEqualTo(204);
            assertThat(voidResp.headers().firstValue("x-http-filter")).contains("set");
            assertThat(voidResp.headers().firstValue("x-response-filter")).contains("ran");
        }
        finally {
            server.stop();
        }
    }

    @Test
    void testIllegalUriCharsMalformedPercentAndDotTraversalReturn400()
            throws Exception
    {
        JaxrsRouter router = JaxrsRouter.fromComponents(JsonMapper.builder().build(), List.of(new FixesResource()));
        NettyHttpServer server = startServer(router, List.of());
        try {
            int port = server.getHttpUri().getPort();
            for (String rawPath : List.of("/v1/fixes/param/{bad}", "/v1/fixes/param/a|b", "/v1/fixes/param/%ZZ", "/v1/fixes/../secret")) {
                try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
                    OutputStream out = socket.getOutputStream();
                    out.write(("GET " + rawPath + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    String resp = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                    assertThat(resp).as("rawPath=%s", rawPath).startsWith("HTTP/1.1 400 ");
                }
            }
        }
        finally {
            server.stop();
        }
    }

    @Test
    void testUnsupportedContextFieldFailsStartup()
    {
        assertThatThrownBy(() -> JaxrsRouter.fromComponents(JsonMapper.builder().build(), List.of(new UnsupportedContextResource())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Context");
    }

    @Test
    void testPathTemplateSortsByParamCountBeforeCustomRegexCount()
    {
        // Same literalChars (0), more params (2 > 1) must sort before fewer params with a custom regex (1 == 1)
        PathTemplate twoParams = PathTemplate.parse("/", "/{a}/{b}");
        PathTemplate oneRegexParam = PathTemplate.parse("/", "/{id: \\d+}");
        assertThat(twoParams.compareTo(oneRegexParam)).isNegative();
        assertThat(oneRegexParam.compareTo(twoParams)).isPositive();
    }

    private static NettyHttpServer startServer(JaxrsRouter router, List<HttpFilter> filters)
            throws Exception
    {
        NettyHttpServer server = new NettyHttpServer(
                new HttpServerConfig().setHttpEnabled(true),
                Optional.of(new HttpConfig().setHttpPort(0)),
                Optional.empty(),
                HttpServer.ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "fixes-test",
                Optional.of(cfg -> new NettyJaxrsHandler(router, cfg)),
                Optional.empty(),
                filters,
                Optional.empty());
        server.start();
        return server;
    }
}
