package io.airlift.jaxrs;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Injector;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.http.client.jetty.JettyHttpClient;
import io.airlift.http.server.testing.TestingHttpServer;
import io.airlift.http.server.testing.TestingHttpServerModule;
import io.airlift.json.JsonModule;
import io.airlift.node.testing.TestingNodeModule;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.container.Suspended;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import org.glassfish.jersey.internal.MapPropertiesDelegate;
import org.glassfish.jersey.server.ApplicationHandler;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ContainerResponse;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

import static io.airlift.http.client.HeaderNames.X_FORWARDED_FOR;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static io.airlift.jaxrs.JaxrsBinder.jaxrsBinder;
import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN;
import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN_TYPE;
import static jakarta.ws.rs.core.Response.Status.INTERNAL_SERVER_ERROR;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestRemoteAddress
{
    private static final HeaderName PRE_MATCHING_HEADER = HeaderName.of("X-Pre-Matching-Remote");
    private static final HeaderName REQUEST_FILTER_HEADER = HeaderName.of("X-Request-Filter-Remote");
    private static final HeaderName RESPONSE_FILTER_HEADER = HeaderName.of("X-Response-Filter-Remote");

    @Test
    public void testValueSemantics()
    {
        assertThat(RemoteAddress.of("127.0.0.1").address()).contains("127.0.0.1");
        assertThat(RemoteAddress.of("127.0.0.1")).isEqualTo(RemoteAddress.of("127.0.0.1"));
        assertThat(RemoteAddress.of("127.0.0.1")).hasSameHashCodeAs(RemoteAddress.of("127.0.0.1"));
        assertThat(RemoteAddress.empty().address()).isEmpty();
        assertThat(RemoteAddress.empty()).isSameAs(RemoteAddress.empty());
        assertThatThrownBy(() -> RemoteAddress.of(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    public void testResourceAndFilterInjection()
    {
        withServer(ImmutableMap.of(), (client, baseUri) -> {
            StringResponse response = client.execute(prepareGet().setUri(baseUri.resolve("/remote")).build(), createStringResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getBody()).isEqualTo("127.0.0.1");
            assertThat(response.getHeader(PRE_MATCHING_HEADER)).contains("127.0.0.1");
            assertThat(response.getHeader(REQUEST_FILTER_HEADER)).contains("127.0.0.1");
            assertThat(response.getHeader(RESPONSE_FILTER_HEADER)).contains("127.0.0.1");
        });
    }

    @Test
    public void testExceptionMapperInjection()
    {
        withServer(ImmutableMap.of(), (client, baseUri) -> {
            StringResponse response = client.execute(prepareGet().setUri(baseUri.resolve("/remote/fail")).build(), createStringResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(500);
            assertThat(response.getBody()).isEqualTo("error:127.0.0.1");
            assertThat(response.getHeader(RESPONSE_FILTER_HEADER)).contains("127.0.0.1");
        });
    }

    @Test
    public void testAsyncOffRequestThread()
    {
        withServer(ImmutableMap.of(), (client, baseUri) -> {
            StringResponse response = client.execute(prepareGet().setUri(baseUri.resolve("/remote/async")).build(), createStringResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getBody()).isEqualTo("async:127.0.0.1");
            assertThat(response.getHeader(RESPONSE_FILTER_HEADER)).contains("127.0.0.1");
        });
    }

    @Test
    public void testForwardedAddressAccepted()
    {
        withServer(ImmutableMap.of("http-server.process-forwarded", "ACCEPT"), (client, baseUri) -> {
            for (String forwardedAddress : new String[] {"203.0.113.42", "198.51.100.7"}) {
                StringResponse response = client.execute(
                        prepareGet()
                                .setUri(baseUri.resolve("/remote"))
                                .addHeader(X_FORWARDED_FOR, forwardedAddress)
                                .build(),
                        createStringResponseHandler());

                assertThat(response.getStatusCode()).isEqualTo(200);
                assertThat(response.getBody()).isEqualTo(forwardedAddress);
                assertThat(response.getHeader(PRE_MATCHING_HEADER)).contains(forwardedAddress);
                assertThat(response.getHeader(REQUEST_FILTER_HEADER)).contains(forwardedAddress);
                assertThat(response.getHeader(RESPONSE_FILTER_HEADER)).contains(forwardedAddress);
            }
        });
    }

    @Test
    public void testForwardedAddressIgnored()
    {
        withServer(ImmutableMap.of("http-server.process-forwarded", "IGNORE"), (client, baseUri) -> {
            StringResponse response = client.execute(
                    prepareGet()
                            .setUri(baseUri.resolve("/remote"))
                            .addHeader(X_FORWARDED_FOR, "203.0.113.42")
                            .build(),
                    createStringResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getBody()).isEqualTo("127.0.0.1");
            assertThat(response.getHeader(REQUEST_FILTER_HEADER)).contains("127.0.0.1");
        });
    }

    @Test
    public void testNonServletContainerReturnsEmpty()
            throws Exception
    {
        ResourceConfig config = new JaxrsResourceConfig(ImmutableSet.of(
                new RemoteAddressFeature(),
                new RemoteAddressResource(),
                new RecordingRequestFilter(),
                new RecordingResponseFilter()));
        ApplicationHandler handler = new ApplicationHandler(config);
        try {
            ContainerRequest request = new ContainerRequest(
                    URI.create("http://testing/"),
                    URI.create("http://testing/remote"),
                    "GET",
                    null,
                    new MapPropertiesDelegate(),
                    null);

            ContainerResponse response = handler.apply(request).get(10, SECONDS);

            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getEntity()).isEqualTo("empty");
            assertThat(response.getHeaderString(REQUEST_FILTER_HEADER.toString())).isEqualTo("empty");
            assertThat(response.getHeaderString(RESPONSE_FILTER_HEADER.toString())).isEqualTo("empty");
        }
        finally {
            handler.onShutdown(null);
        }
    }

    private void withServer(Map<String, String> properties, BiConsumer<JettyHttpClient, URI> consumer)
    {
        Injector injector = new Bootstrap(
                binder -> {
                    JaxrsBinder jaxrsBinder = jaxrsBinder(binder);
                    jaxrsBinder.bind(RemoteAddressResource.class);
                    jaxrsBinder.bind(RecordingPreMatchingFilter.class);
                    jaxrsBinder.bind(RecordingRequestFilter.class);
                    jaxrsBinder.bind(RecordingResponseFilter.class);
                    jaxrsBinder.bind(TestExceptionMapper.class);
                },
                new TestingNodeModule(),
                new TestingHttpServerModule(getClass().getName()),
                new JaxrsModule(),
                new JsonModule())
                .doNotInitializeLogging()
                .setRequiredConfigurationProperties(properties)
                .quiet()
                .initialize();
        try (JettyHttpClient client = new JettyHttpClient(new HttpClientConfig())) {
            URI baseUri = injector.getInstance(TestingHttpServer.class).getBaseUrl();
            consumer.accept(client, baseUri);
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
        }
    }

    @Path("/remote")
    public static class RemoteAddressResource
    {
        @GET
        @Produces(TEXT_PLAIN)
        public String get(@Context RemoteAddress remoteAddress)
        {
            return remoteAddress.address().orElse("empty");
        }

        @GET
        @Path("fail")
        @Produces(TEXT_PLAIN)
        public String fail()
        {
            throw new TestFailureException();
        }

        @GET
        @Path("async")
        @Produces(TEXT_PLAIN)
        public void async(@Context RemoteAddress remoteAddress, @Suspended AsyncResponse asyncResponse)
        {
            CompletableFuture.supplyAsync(() -> "async:" + remoteAddress.address().orElse("empty"))
                    .whenComplete((result, failure) -> {
                        if (failure != null) {
                            asyncResponse.resume(failure);
                        }
                        else {
                            asyncResponse.resume(result);
                        }
                    });
        }
    }

    @Provider
    @PreMatching
    public static class RecordingPreMatchingFilter
            implements ContainerRequestFilter
    {
        @Context
        private RemoteAddress remoteAddress;

        @Override
        public void filter(ContainerRequestContext requestContext)
        {
            requestContext.setProperty("pre-matching-remote", remoteAddress.address().orElse("empty"));
        }
    }

    @Provider
    public static class RecordingRequestFilter
            implements ContainerRequestFilter
    {
        @Context
        private RemoteAddress remoteAddress;

        @Override
        public void filter(ContainerRequestContext requestContext)
        {
            requestContext.setProperty("request-filter-remote", remoteAddress.address().orElse("empty"));
        }
    }

    @Provider
    public static class RecordingResponseFilter
            implements ContainerResponseFilter
    {
        @Context
        private RemoteAddress remoteAddress;

        @Override
        public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext)
        {
            Optional.ofNullable(requestContext.getProperty("pre-matching-remote"))
                    .ifPresent(value -> responseContext.getHeaders().putSingle(PRE_MATCHING_HEADER.toString(), value));
            Optional.ofNullable(requestContext.getProperty("request-filter-remote"))
                    .ifPresent(value -> responseContext.getHeaders().putSingle(REQUEST_FILTER_HEADER.toString(), value));
            responseContext.getHeaders().putSingle(RESPONSE_FILTER_HEADER.toString(), remoteAddress.address().orElse("empty"));
        }
    }

    private static class TestFailureException
            extends RuntimeException {}

    @Provider
    public static class TestExceptionMapper
            implements ExceptionMapper<TestFailureException>
    {
        @Context
        private RemoteAddress remoteAddress;

        @Override
        public Response toResponse(TestFailureException exception)
        {
            return Response.status(INTERNAL_SERVER_ERROR)
                    .type(TEXT_PLAIN_TYPE)
                    .entity("error:" + remoteAddress.address().orElse("empty"))
                    .build();
        }
    }
}
