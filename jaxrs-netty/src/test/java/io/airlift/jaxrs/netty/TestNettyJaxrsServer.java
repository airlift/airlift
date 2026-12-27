package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.netty.NettyHttpServer;
import io.airlift.jaxrs.ByteBufferListEntity;
import io.airlift.jaxrs.NonBlocking;
import io.airlift.jaxrs.RequestCancellation;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.Suspended;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestNettyJaxrsServer
{
    private NettyHttpServer server;
    private JsonMapper jsonMapper;
    private HttpClient httpClient;
    private TestCancellationResource cancellationResource;

    public record PersonDto(String name, String email, URI self) {}

    @Path("/v1/person/{id: \\w+}")
    public static class PersonResource
    {
        private final Map<String, PersonDto> store = new ConcurrentHashMap<>();

        @GET
        @Produces(MediaType.APPLICATION_JSON)
        public Response get(@PathParam("id") String id, @Context UriInfo uriInfo)
        {
            PersonDto person = store.get(id);
            if (person == null) {
                return Response.status(Response.Status.NOT_FOUND)
                        .type(MediaType.TEXT_PLAIN_TYPE)
                        .entity("[" + id + "]")
                        .build();
            }
            return Response.ok(new PersonDto(person.name(), person.email(), uriInfo.getRequestUri())).build();
        }

        @PUT
        @Consumes(MediaType.APPLICATION_JSON)
        public Response put(@PathParam("id") String id, PersonDto person)
        {
            boolean added = store.put(id, person) == null;
            if (added) {
                URI location = UriBuilder.fromResource(PersonResource.class).build(id);
                return Response.created(location).build();
            }
            return Response.noContent().build();
        }

        @DELETE
        public Response delete(@PathParam("id") String id)
        {
            if (store.remove(id) == null) {
                return Response.status(Response.Status.NOT_FOUND).build();
            }
            return Response.noContent().build();
        }
    }

    @Path("/v1/features")
    public static class FeaturesResource
    {
        @GET
        @Path("/params")
        @Produces(MediaType.APPLICATION_JSON)
        public Map<String, Object> params(
                @QueryParam("tag") List<String> tags,
                @QueryParam("limit") @DefaultValue("10") int limit,
                @QueryParam("opt") Optional<String> opt,
                @HeaderParam("X-Custom") String customHeader,
                @CookieParam("session") String session)
        {
            return Map.of(
                    "tags", tags,
                    "limit", limit,
                    "opt", opt.orElse("none"),
                    "header", customHeader == null ? "" : customHeader,
                    "cookie", session == null ? "" : session);
        }

        @GET
        @Path("/virtual-thread")
        @Produces(MediaType.TEXT_PLAIN)
        public String virtualThreadInfo()
        {
            return "virtual=" + Thread.currentThread().isVirtual();
        }

        @GET
        @Path("/non-blocking")
        @NonBlocking
        @Produces(MediaType.TEXT_PLAIN)
        public String nonBlockingThreadInfo()
        {
            return "thread=" + Thread.currentThread().getName() + ",virtual=" + Thread.currentThread().isVirtual();
        }

        @GET
        @Path("/async-suspended")
        @Produces(MediaType.TEXT_PLAIN)
        public void asyncSuspended(@Suspended AsyncResponse asyncResponse)
        {
            CompletableFuture.runAsync(() -> asyncResponse.resume("resumed-ok"));
        }

        @GET
        @Path("/async-timeout")
        @Produces(MediaType.TEXT_PLAIN)
        public void asyncTimeout(@Suspended AsyncResponse asyncResponse)
        {
            asyncResponse.setTimeoutHandler(ar -> ar.resume(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .type(MediaType.TEXT_PLAIN_TYPE)
                    .entity("custom-timeout")
                    .build()));
            asyncResponse.setTimeout(50, TimeUnit.MILLISECONDS);
        }

        @GET
        @Path("/completion-stage")
        @Produces(MediaType.APPLICATION_JSON)
        public CompletionStage<Map<String, String>> completionStage()
        {
            return CompletableFuture.supplyAsync(() -> Map.of("mode", "completion-stage"));
        }

        @GET
        @Path("/stream")
        @Produces(MediaType.TEXT_PLAIN)
        public StreamingOutput stream()
        {
            return output -> {
                output.write("chunk1-".getBytes(StandardCharsets.UTF_8));
                output.write("chunk2".getBytes(StandardCharsets.UTF_8));
            };
        }

        @GET
        @Path("/boom")
        @Produces(MediaType.TEXT_PLAIN)
        public String boom()
        {
            throw new CustomDomainException("domain-failure");
        }

        @GET
        @Path("/zero-copy")
        @NonBlocking
        public Response zeroCopy()
        {
            ByteBuffer direct = ByteBuffer.allocateDirect(5);
            direct.put("world".getBytes(StandardCharsets.UTF_8));
            direct.flip();
            ByteBufferListEntity entity = new ByteBufferListEntity(List.of(
                    ByteBuffer.wrap("hello ".getBytes(StandardCharsets.UTF_8)),
                    direct));
            return Response.ok(entity)
                    .type("application/x-trino-pages")
                    .header("Cache-Control", "no-transform")
                    .build();
        }
    }

    @Path("/v1/cancel")
    public static class TestCancellationResource
    {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch cancelled = new CountDownLatch(1);

        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public void waitForCancel(@Suspended AsyncResponse asyncResponse, @Context RequestCancellation cancellation)
        {
            cancellation.onCancel(cancelled::countDown);
            entered.countDown();
            asyncResponse.setTimeout(5, TimeUnit.SECONDS);
        }
    }

    public static class CustomDomainException
            extends RuntimeException
    {
        public CustomDomainException(String message)
        {
            super(message);
        }
    }

    public static class CustomExceptionMapper
            implements ExceptionMapper<CustomDomainException>
    {
        @Override
        public Response toResponse(CustomDomainException exception)
        {
            return Response.status(Response.Status.CONFLICT)
                    .type(MediaType.TEXT_PLAIN_TYPE)
                    .entity("mapped:" + exception.getMessage())
                    .build();
        }
    }

    public static class AuthGuardFilter
            implements ContainerRequestFilter
    {
        @Override
        public void filter(ContainerRequestContext requestContext)
        {
            if ("deny".equals(requestContext.getHeaderString("X-Guard"))) {
                requestContext.abortWith(Response.status(Response.Status.FORBIDDEN)
                        .type(MediaType.TEXT_PLAIN_TYPE)
                        .entity("blocked-by-filter")
                        .build());
            }
        }
    }

    public static class ServerHeaderResponseFilter
            implements ContainerResponseFilter
    {
        @Override
        public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext)
        {
            responseContext.getHeaders().putSingle("X-Powered-By-Prototype", "airlift-netty-jaxrs");
        }
    }

    @BeforeAll
    void setUp()
            throws Exception
    {
        cancellationResource = new TestCancellationResource();
        this.jsonMapper = JsonMapper.builder().build();
        JaxrsRouter router = JaxrsRouter.fromComponents(jsonMapper, List.of(
                new PersonResource(),
                new FeaturesResource(),
                cancellationResource,
                new CustomExceptionMapper(),
                new AuthGuardFilter(),
                new ServerHeaderResponseFilter()));
        this.server = new NettyHttpServer(
                "netty",
                new HttpServerConfig(),
                Optional.of(new HttpConfig().setHttpPort(0)),
                Optional.empty(),
                HttpServer.ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "test",
                Optional.of(config -> new NettyJaxrsHandler(router, config)),
                Optional.empty(),
                List.of(),
                Optional.empty(),
                true,
                false,
                true,
                null,
                null,
                false,
                false,
                null,
                null,
                null);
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
    void testStandaloneRuntimeDelegateWithoutJersey()
    {
        assertThat(RuntimeDelegate.getInstance()).isNotNull();
        assertThat(server.getTransportName()).isIn("kqueue", "epoll", "nio");
    }

    @Test
    void testPersonCrudLifecycle()
            throws Exception
    {
        URI personUri = server.getHttpUri().resolve("/v1/person/alice");

        // Initial GET -> 404
        HttpResponse<String> notFound = httpClient.send(
                HttpRequest.newBuilder(personUri).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(notFound.statusCode()).isEqualTo(404);
        assertThat(notFound.body()).isEqualTo("[alice]");
        assertThat(notFound.headers().firstValue("X-Powered-By-Prototype")).contains("airlift-netty-jaxrs");

        // PUT -> 201 Created with Location from UriBuilder.fromResource
        String payload = jsonMapper.writeValueAsString(new PersonDto("Alice", "alice@example.com", null));
        HttpResponse<String> created = httpClient.send(
                HttpRequest.newBuilder(personUri)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON)
                        .PUT(HttpRequest.BodyPublishers.ofString(payload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(created.headers().firstValue(HttpHeaders.LOCATION)).contains("/v1/person/alice");

        // GET -> 200 OK with JSON entity and self URI
        HttpResponse<String> fetched = httpClient.send(
                HttpRequest.newBuilder(personUri).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(fetched.statusCode()).isEqualTo(200);
        assertThat(fetched.headers().firstValue(HttpHeaders.CONTENT_TYPE)).contains(MediaType.APPLICATION_JSON);
        PersonDto dto = jsonMapper.readValue(fetched.body(), PersonDto.class);
        assertThat(dto.name()).isEqualTo("Alice");
        assertThat(dto.email()).isEqualTo("alice@example.com");
        assertThat(dto.self().getPath()).isEqualTo("/v1/person/alice");

        // HEAD -> 200 OK with Content-Length and empty body
        HttpResponse<String> head = httpClient.send(
                HttpRequest.newBuilder(personUri).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(head.body()).isEmpty();
        assertThat(head.headers().firstValueAsLong(HttpHeaders.CONTENT_LENGTH)).hasValue(fetched.body().getBytes(StandardCharsets.UTF_8).length);

        // Second PUT -> 204 No Content
        HttpResponse<String> updated = httpClient.send(
                HttpRequest.newBuilder(personUri)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON)
                        .PUT(HttpRequest.BodyPublishers.ofString(payload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(updated.statusCode()).isEqualTo(204);

        // DELETE -> 204 then 404
        HttpResponse<String> deleted = httpClient.send(
                HttpRequest.newBuilder(personUri).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(deleted.statusCode()).isEqualTo(204);

        HttpResponse<String> deletedAgain = httpClient.send(
                HttpRequest.newBuilder(personUri).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(deletedAgain.statusCode()).isEqualTo(404);
    }

    @Test
    void testParamsHeadersCookiesAndFilters()
            throws Exception
    {
        URI uri = server.getHttpUri().resolve("/v1/features/params?tag=fast&tag=netty&opt=yes");
        HttpResponse<String> response = httpClient.send(
                HttpRequest.newBuilder(uri)
                        .header("X-Custom", "airlift")
                        .header("Cookie", "session=s123; theme=dark")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        Map<?, ?> body = jsonMapper.readValue(response.body(), Map.class);
        assertThat(body.get("tags")).isEqualTo(List.of("fast", "netty"));
        assertThat(body.get("limit")).isEqualTo(10);
        assertThat(body.get("opt")).isEqualTo("yes");
        assertThat(body.get("header")).isEqualTo("airlift");
        assertThat(body.get("cookie")).isEqualTo("s123");

        // Request filter abortWith
        HttpResponse<String> blocked = httpClient.send(
                HttpRequest.newBuilder(uri).header("X-Guard", "deny").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(blocked.statusCode()).isEqualTo(403);
        assertThat(blocked.body()).isEqualTo("blocked-by-filter");
    }

    @Test
    void testVirtualThreadsVsNonBlockingEventLoop()
            throws Exception
    {
        HttpResponse<String> vtResponse = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/features/virtual-thread")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(vtResponse.statusCode()).isEqualTo(200);
        assertThat(vtResponse.body()).isEqualTo("virtual=true");

        HttpResponse<String> nbResponse = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/features/non-blocking")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(nbResponse.statusCode()).isEqualTo(200);
        assertThat(nbResponse.body()).contains("netty-io-").endsWith(",virtual=false");
    }

    @Test
    void testAsyncStreamingAndExceptionMapper()
            throws Exception
    {
        HttpResponse<String> suspended = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/features/async-suspended")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(suspended.statusCode()).isEqualTo(200);
        assertThat(suspended.body()).isEqualTo("resumed-ok");

        HttpResponse<String> timedOut = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/features/async-timeout")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(timedOut.statusCode()).isEqualTo(503);
        assertThat(timedOut.body()).isEqualTo("custom-timeout");

        HttpResponse<String> stage = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/features/completion-stage")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(stage.statusCode()).isEqualTo(200);
        assertThat(stage.body()).contains("\"completion-stage\"");

        HttpResponse<String> stream = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/features/stream")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(stream.statusCode()).isEqualTo(200);
        assertThat(stream.body()).isEqualTo("chunk1-chunk2");

        HttpResponse<String> mapped = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/features/boom")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(mapped.statusCode()).isEqualTo(409);
        assertThat(mapped.body()).isEqualTo("mapped:domain-failure");

        HttpResponse<String> zeroCopy = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/features/zero-copy")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(zeroCopy.statusCode()).isEqualTo(200);
        assertThat(zeroCopy.body()).isEqualTo("hello world");
        assertThat(zeroCopy.headers().firstValue("Content-Type")).hasValue("application/x-trino-pages");
        assertThat(zeroCopy.headers().firstValue("Content-Length")).hasValue("11");

        HttpResponse<String> zeroCopyHead = httpClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/features/zero-copy"))
                        .method("HEAD", HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(zeroCopyHead.statusCode()).isEqualTo(200);
        assertThat(zeroCopyHead.body()).isEmpty();
        assertThat(zeroCopyHead.headers().firstValue("Content-Length")).hasValue("11");
    }

    @Test
    void testRequestCancellationOnClientDisconnect()
            throws Exception
    {
        try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
            String rawRequest = "GET /v1/cancel HTTP/1.1\r\nHost: localhost\r\n\r\n";
            socket.getOutputStream().write(rawRequest.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            assertThat(cancellationResource.entered.await(5, TimeUnit.SECONDS)).isTrue();
        }
        // Socket is closed; Netty channelInactive should trigger RequestCancellation
        assertThat(cancellationResource.cancelled.await(5, TimeUnit.SECONDS)).isTrue();
    }
}
