package io.airlift.http.client;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Multiset;
import com.google.common.util.concurrent.ListenableFuture;
import io.airlift.http.client.FullJsonResponseHandler.JsonResponse;
import io.airlift.http.client.HttpClient.HttpResponseFuture;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.http.client.jetty.JettyHttpClient;
import io.airlift.json.JsonCodec;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.client.HttpResponseException;
import org.eclipse.jetty.http.HttpHeaderValue;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.google.common.base.Throwables.getStackTraceAsString;
import static com.google.common.base.Throwables.throwIfInstanceOf;
import static com.google.common.base.Throwables.throwIfUnchecked;
import static com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly;
import static io.airlift.http.client.FullJsonResponseHandler.createFullJsonResponseHandler;
import static io.airlift.http.client.HeaderNames.AUTHORIZATION;
import static io.airlift.http.client.HeaderNames.CONTENT_LENGTH;
import static io.airlift.http.client.HeaderNames.CONTENT_TYPE;
import static io.airlift.http.client.HeaderNames.LOCATION;
import static io.airlift.http.client.HeaderNames.USER_AGENT;
import static io.airlift.http.client.Request.Builder.fromRequest;
import static io.airlift.http.client.Request.Builder.prepareDelete;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.Request.Builder.preparePost;
import static io.airlift.http.client.Request.Builder.preparePut;
import static io.airlift.http.client.Request.Builder.prepareQuery;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static io.airlift.http.client.StreamingBodyGenerator.streamingBodyGenerator;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static io.airlift.json.JsonCodec.mapJsonCodec;
import static io.airlift.units.DataSize.Unit.BYTE;
import static io.airlift.units.Duration.nanosSince;
import static java.lang.Thread.currentThread;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.parallel.ExecutionMode.CONCURRENT;

@Execution(CONCURRENT)
public abstract class AbstractHttpClientTest
{
    private static final HeaderName FOO_HEADER = HeaderName.of("foo");
    private static final HeaderName DUPE_HEADER = HeaderName.of("dupe");
    private static final HeaderName X_CUSTOM_FILTER_HEADER = HeaderName.of("x-custom-filter");
    private static final HeaderName X_TEST_HEADER = HeaderName.of("X-Test");
    private static final HeaderName REMOTE_PORT_HEADER = HeaderName.of("RemotePort");

    private static final int DEFAULT_MIN_GZIP_SIZE = 32; // org.eclipse.jetty.compression.gzip.GzipCompression.DEFAULT_MIN_GZIP_SIZE
    private static final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public static final String LARGE_CONTENT = IntStream.range(0, 10_000_000).mapToObj(_ -> "hello").collect(Collectors.joining());
    protected final Optional<String> keystore;

    protected AbstractHttpClientTest()
    {
        this.keystore = Optional.empty();
    }

    protected AbstractHttpClientTest(String keystore)
    {
        this.keystore = Optional.ofNullable(keystore);
    }

    protected abstract HttpClientConfig createClientConfig();

    public abstract Optional<StreamingResponse> executeStreamingRequest(CloseableTestHttpServer server, Request request)
            throws Exception;

    public abstract <T, E extends Exception> T executeRequest(CloseableTestHttpServer server, Request request, ResponseHandler<T, E> responseHandler)
            throws Exception;

    public abstract <T, E extends Exception> T executeRequest(CloseableTestHttpServer server, HttpClientConfig config, Request request, ResponseHandler<T, E> responseHandler)
            throws Exception;

    public <T, E extends Exception> T executeRequest(JettyHttpClient client, Request request, ResponseHandler<T, E> responseHandler)
            throws E
    {
        return client.execute(request, responseHandler);
    }

    // Returns the config of a client that reaches the servers through the proxy of this test variant, if it has one
    protected HttpClientConfig proxyConfig(HttpClientConfig config)
            throws Exception
    {
        return config;
    }

    // Whether the requests of this variant travel through a proxy, which is the one opening the connections to the servers
    protected boolean isProxied()
    {
        return false;
    }

    protected static Request upgradeRequest(Request request, HttpVersion version)
    {
        return fromRequest(request)
                .setVersion(version)
                .build();
    }

    @Disabled("This takes over a minute to run")
    @Test
    public void test100kGets()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            URI uri = server.baseURI().resolve("/road/to/nowhere?query");
            Request request = prepareGet()
                    .setUri(uri)
                    .addHeader(FOO_HEADER, "bar")
                    .addHeader(DUPE_HEADER, "first")
                    .addHeader(DUPE_HEADER, "second")
                    .build();

            for (int i = 0; i < 100_000; i++) {
                try {
                    int statusCode = executeRequest(server, request, createStatusResponseHandler()).getStatusCode();
                    assertThat(statusCode).isEqualTo(200);
                }
                catch (Exception e) {
                    throw new Exception("Error on request " + i, e);
                }
            }
        }
    }

    @Test
    @Timeout(5)
    public void testConnectTimeout()
            throws Exception
    {
        try (BackloggedServer server = new BackloggedServer()) {
            HttpClientConfig config = createClientConfig();
            config.setConnectTimeout(new Duration(5, MILLISECONDS));
            config.setIdleTimeout(new Duration(2, SECONDS));

            Request request = prepareGet()
                    .setUri(new URI(getScheme(), null, "localhost", server.getPort(), "/", null, null))
                    .build();

            long start = System.nanoTime();
            try (JettyHttpClient client = new JettyHttpClient(config)) {
                client.execute(request, new CaptureExceptionResponseHandler());
                fail("expected exception");
            }
            catch (CapturedException e) {
                Throwable t = e.getCause();
                if (!(isConnectTimeout(t) || (t instanceof ClosedChannelException) || (t instanceof TimeoutException))) {
                    fail("unexpected exception: [%s]".formatted(getStackTraceAsString(t)));
                }
                Duration maxDuration = config.getConnectTimeout();
                maxDuration = new Duration(maxDuration.toMillis() + 300, MILLISECONDS);
                assertThat(nanosSince(start)).isLessThan(maxDuration);
            }
        }
    }

    @Test
    public void testConnectionRefused()
            throws Exception
    {
        int port = findUnusedPort();

        HttpClientConfig config = createClientConfig();
        config.setConnectTimeout(new Duration(5, SECONDS));

        Request request = prepareGet()
                .setUri(new URI(getScheme(), null, "localhost", port, "/", null, null))
                .build();

        assertThatThrownBy(() -> executeExceptionRequest(config, request))
                .isInstanceOfAny(ConnectException.class, IOException.class, HttpResponseException.class);
    }

    @Test
    public void testConnectionRefusedWithDefaultingResponseExceptionHandler()
            throws Exception
    {
        int port = findUnusedPort();

        HttpClientConfig config = createClientConfig();
        config.setConnectTimeout(new Duration(5, MILLISECONDS));

        Request request = prepareGet()
                .setUri(new URI(getScheme(), null, "localhost", port, "/", null, null))
                .build();

        Object expected = new Object();

        try (JettyHttpClient client = new JettyHttpClient("test", config)) {
            assertThat(client.execute(request, new DefaultOnExceptionResponseHandler(expected))).isEqualTo(expected);
        }
    }

    @Test
    @Timeout(10)
    public void testUnresolvableHost()
    {
        String invalidHost = "nonexistent.invalid";
        assertUnknownHost(invalidHost);

        HttpClientConfig config = createClientConfig();
        config.setConnectTimeout(new Duration(5, SECONDS));

        Request request = prepareGet()
                .setUri(URI.create("http://" + invalidHost))
                .build();

        assertThatThrownBy(() -> executeExceptionRequest(config, request))
                .isInstanceOfAny(UnknownHostException.class, UnresolvedAddressException.class, IOException.class);
    }

    @Test
    public void testBadPort()
            throws Exception
    {
        HttpClientConfig config = createClientConfig();

        Request request = prepareGet()
                .setUri(new URI(getScheme(), null, "localhost", 70_000, "/", null, null))
                .build();

        assertThatThrownBy(() -> executeExceptionRequest(config, request))
                .isInstanceOf(RuntimeException.class)
                .hasMessageMatching(".*port out of range.*");
    }

    @Test
    public void testDeleteMethod()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            URI uri = server.baseURI().resolve("/road/to/nowhere");
            Request request = prepareDelete()
                    .setUri(uri)
                    .addHeader(FOO_HEADER, "bar")
                    .addHeader(DUPE_HEADER, "first")
                    .addHeader(DUPE_HEADER, "second")
                    .build();

            int statusCode = executeRequest(server, request, createStatusResponseHandler()).getStatusCode();
            assertThat(statusCode).isEqualTo(200);
            assertThat(server.servlet().getRequestMethod()).isEqualTo("DELETE");
            assertThat(server.servlet().getRequestUri()).isEqualTo(uri);
            assertThat(server.servlet().getRequestHeaders(FOO_HEADER)).isEqualTo(ImmutableList.of("bar"));
            assertThat(server.servlet().getRequestHeaders(DUPE_HEADER)).isEqualTo(ImmutableList.of("first", "second"));
            assertThat(server.servlet().getRequestHeaders(X_CUSTOM_FILTER_HEADER)).isEqualTo(ImmutableList.of("custom value"));
            assertThat(server.statusCounts().count(200)).isEqualTo(1);
        }
    }

    @Test
    public void testQueryMethod()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            URI uri = server.baseURI().resolve("/road/to/nowhere");
            byte[] body = {1, 2, 5};
            Request request = prepareQuery()
                    .setUri(uri)
                    .addHeader(FOO_HEADER, "bar")
                    .addHeader(DUPE_HEADER, "first")
                    .addHeader(DUPE_HEADER, "second")
                    .setBodyGenerator(StaticBodyGenerator.createStaticBodyGenerator(body))
                    .build();

            int statusCode = executeRequest(server, request, createStatusResponseHandler()).getStatusCode();
            assertThat(statusCode).isEqualTo(200);
            assertThat(server.servlet().getRequestMethod()).isEqualTo("QUERY");
            assertThat(server.servlet().getRequestUri()).isEqualTo(uri);
            assertThat(server.servlet().getRequestHeaders(FOO_HEADER)).isEqualTo(ImmutableList.of("bar"));
            assertThat(server.servlet().getRequestHeaders(DUPE_HEADER)).isEqualTo(ImmutableList.of("first", "second"));
            assertThat(server.servlet().getRequestHeaders(X_CUSTOM_FILTER_HEADER)).isEqualTo(ImmutableList.of("custom value"));
            assertThat(server.servlet().getRequestBytes()).isEqualTo(body);
            assertThat(server.statusCounts().count(200)).isEqualTo(1);
        }
    }

    @Test
    public void testErrorResponseBody()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            server.servlet().setResponseStatusCode(500);
            server.servlet().setResponseBody("body text");

            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            StringResponse response = executeRequest(server, request, createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(500);
            assertThat(response.getBody()).isEqualTo("body text");
        }
    }

    @Test
    public void testGetMethod()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            URI uri = server.baseURI().resolve("/road/to/nowhere?query");
            Request request = prepareGet()
                    .setUri(uri)
                    .addHeader(FOO_HEADER, "bar")
                    .addHeader(DUPE_HEADER, "first")
                    .addHeader(DUPE_HEADER, "second")
                    .build();

            int statusCode = executeRequest(server, request, createStatusResponseHandler()).getStatusCode();
            assertThat(statusCode).isEqualTo(200);
            assertThat(server.servlet().getRequestMethod()).isEqualTo("GET");
            if (server.servlet().getRequestUri().toString().endsWith("=")) {
                // todo jetty client rewrites the uri string for some reason
                assertThat(server.servlet().getRequestUri()).isEqualTo(new URI(uri + "="));
            }
            else {
                assertThat(server.servlet().getRequestUri()).isEqualTo(uri);
            }
            assertThat(server.servlet().getRequestHeaders(FOO_HEADER)).isEqualTo(ImmutableList.of("bar"));
            assertThat(server.servlet().getRequestHeaders(DUPE_HEADER)).isEqualTo(ImmutableList.of("first", "second"));
            assertThat(server.servlet().getRequestHeaders(X_CUSTOM_FILTER_HEADER)).isEqualTo(ImmutableList.of("custom value"));
            assertThat(server.statusCounts().count(200)).isEqualTo(1);
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testResponseHeadersCaseInsensitive()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            URI uri = server.baseURI().resolve("/road/to/nowhere");
            Request request = prepareGet()
                    .setUri(uri)
                    .build();

            Response response = executeRequest(server, request, new PassThroughResponseHandler());

            assertThat(response.getHeader("date")).isNotNull();
            assertThat(response.getHeader("DATE")).isNotNull();

            assertThat(response.getHeaders("date").size()).isEqualTo(1);
            assertThat(response.getHeaders("DATE").size()).isEqualTo(1);
        }
    }

    @Test
    public void testQuotedSpace()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            URI uri = server.baseURI().resolve("/road/to/nowhere?query=ab%20cd");
            Request request = prepareGet()
                    .setUri(uri)
                    .build();

            int statusCode = executeRequest(server, request, createStatusResponseHandler()).getStatusCode();
            assertThat(statusCode).isEqualTo(200);
            assertThat(server.servlet().getRequestMethod()).isEqualTo("GET");
            assertThat(server.servlet().getRequestUri()).isEqualTo(uri);
        }
    }

    @Test
    public void testKeepAlive()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer(); JettyHttpClient client = server.createClient(createClientConfig())) {
            URI uri = URI.create(server.baseURI().toASCIIString() + "/?remotePort=");
            Request request = prepareGet()
                    .setUri(uri)
                    .build();

            StatusResponse response1 = client.execute(request, createStatusResponseHandler());
            Thread.sleep(1000);
            StatusResponse response2 = client.execute(request, createStatusResponseHandler());
            Thread.sleep(1000);
            StatusResponse response3 = client.execute(request, createStatusResponseHandler());

            assertThat(response1.getHeader(REMOTE_PORT_HEADER)).isPresent();
            assertThat(response2.getHeader(REMOTE_PORT_HEADER)).isPresent();
            assertThat(response3.getHeader(REMOTE_PORT_HEADER)).isPresent();

            int port1 = Integer.parseInt(response1.getHeader(REMOTE_PORT_HEADER).orElseThrow());
            int port2 = Integer.parseInt(response2.getHeader(REMOTE_PORT_HEADER).orElseThrow());
            int port3 = Integer.parseInt(response3.getHeader(REMOTE_PORT_HEADER).orElseThrow());

            assertThat(port2).isEqualTo(port1);
            assertThat(port3).isEqualTo(port1);
            assertThat(port1).isBetween(1024, 65535);
        }
    }

    @Test
    public void testPostMethod()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            URI uri = server.baseURI().resolve("/road/to/nowhere");
            Request request = preparePost()
                    .setUri(uri)
                    .addHeader(FOO_HEADER, "bar")
                    .addHeader(DUPE_HEADER, "first")
                    .addHeader(DUPE_HEADER, "second")
                    .build();

            int statusCode = executeRequest(server, request, createStatusResponseHandler()).getStatusCode();
            assertThat(statusCode).isEqualTo(200);
            assertThat(server.servlet().getRequestMethod()).isEqualTo("POST");
            assertThat(server.servlet().getRequestUri()).isEqualTo(uri);
            assertThat(server.servlet().getRequestHeaders(FOO_HEADER)).isEqualTo(ImmutableList.of("bar"));
            assertThat(server.servlet().getRequestHeaders(DUPE_HEADER)).isEqualTo(ImmutableList.of("first", "second"));
            assertThat(server.servlet().getRequestHeaders(X_CUSTOM_FILTER_HEADER)).isEqualTo(ImmutableList.of("custom value"));
            assertThat(server.statusCounts().count(200)).isEqualTo(1);
        }
    }

    @Test
    public void testPutMethod()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            URI uri = server.baseURI().resolve("/road/to/nowhere");
            Request request = preparePut()
                    .setUri(uri)
                    .addHeader(FOO_HEADER, "bar")
                    .addHeader(DUPE_HEADER, "first")
                    .addHeader(DUPE_HEADER, "second")
                    .build();

            int statusCode = executeRequest(server, request, createStatusResponseHandler()).getStatusCode();
            assertThat(statusCode).isEqualTo(200);
            assertThat(server.servlet().getRequestMethod()).isEqualTo("PUT");
            assertThat(server.servlet().getRequestUri()).isEqualTo(uri);
            assertThat(server.servlet().getRequestHeaders(FOO_HEADER)).isEqualTo(ImmutableList.of("bar"));
            assertThat(server.servlet().getRequestHeaders(DUPE_HEADER)).isEqualTo(ImmutableList.of("first", "second"));
            assertThat(server.servlet().getRequestHeaders(X_CUSTOM_FILTER_HEADER)).isEqualTo(ImmutableList.of("custom value"));
            assertThat(server.statusCounts().count(200)).isEqualTo(1);
        }
    }

    @Test
    public void testPutMethodWithStaticBodyGenerator()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            URI uri = server.baseURI().resolve("/road/to/nowhere");
            byte[] body = {1, 2, 5};
            Request request = preparePut()
                    .setUri(uri)
                    .addHeader(FOO_HEADER, "bar")
                    .addHeader(DUPE_HEADER, "first")
                    .addHeader(DUPE_HEADER, "second")
                    .setBodyGenerator(StaticBodyGenerator.createStaticBodyGenerator(body))
                    .build();

            int statusCode = executeRequest(server, request, createStatusResponseHandler()).getStatusCode();
            assertThat(statusCode).isEqualTo(200);
            assertThat(server.servlet().getRequestMethod()).isEqualTo("PUT");
            assertThat(server.servlet().getRequestUri()).isEqualTo(uri);
            assertThat(server.servlet().getRequestHeaders(FOO_HEADER)).isEqualTo(ImmutableList.of("bar"));
            assertThat(server.servlet().getRequestHeaders(DUPE_HEADER)).isEqualTo(ImmutableList.of("first", "second"));
            assertThat(server.servlet().getRequestHeaders(X_CUSTOM_FILTER_HEADER)).isEqualTo(ImmutableList.of("custom value"));
            assertThat(server.servlet().getRequestBytes()).isEqualTo(body);
            assertThat(server.statusCounts().count(200)).isEqualTo(1);
        }
    }

    @Test
    public void testPutMethodWithFileBodyGenerator()
            throws Exception
    {
        byte[] contents = "hello world".getBytes(UTF_8);
        File testFile = Files.createTempFile("test", null).toFile();
        Files.write(testFile.toPath(), contents);

        try (CloseableTestHttpServer server = newServer()) {
            URI uri = server.baseURI().resolve("/road/to/nowhere");
            Request request = preparePut()
                    .setUri(uri)
                    .addHeader(CONTENT_TYPE, "x-test")
                    .setBodyGenerator(new FileBodyGenerator(testFile.toPath()))
                    .build();

            int statusCode = executeRequest(server, request, createStatusResponseHandler()).getStatusCode();
            assertThat(statusCode).isEqualTo(200);
            assertThat(server.servlet().getRequestMethod()).isEqualTo("PUT");
            assertThat(server.servlet().getRequestUri()).isEqualTo(uri);
            assertThat(server.servlet().getRequestHeaders(CONTENT_TYPE)).isEqualTo(ImmutableList.of("x-test"));
            assertThat(server.servlet().getRequestHeaders(CONTENT_LENGTH)).isEqualTo(ImmutableList.of(String.valueOf(contents.length)));
            assertThat(server.servlet().getRequestBytes()).isEqualTo(contents);
        }

        assertThat(testFile.delete()).isTrue();
    }

    @Test
    public void testReadTimeout()
            throws Exception
    {
        HttpClientConfig config = createClientConfig()
                .setIdleTimeout(new Duration(500, MILLISECONDS));

        try (CloseableTestHttpServer server = newServer()) {
            URI uri = URI.create(server.baseURI().toASCIIString() + "/?sleep=1000");
            Request request = prepareGet()
                    .setUri(uri)
                    .build();

            assertThatThrownBy(() -> executeRequest(server, config, request, new ExceptionResponseHandler()))
                    .isInstanceOfAny(IOException.class, TimeoutException.class);
        }
    }

    @Test
    public void testReadRequestTimeout()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            URI uri = URI.create(server.baseURI().toASCIIString() + "/?sleep=1000");
            Request request = prepareGet()
                    .setIdleTimeout(new Duration(500, MILLISECONDS))
                    .setUri(uri)
                    .build();

            assertThatThrownBy(() -> executeRequest(server, request, new ExceptionResponseHandler()))
                    .isInstanceOfAny(IOException.class, TimeoutException.class);
        }

        try (CloseableTestHttpServer server = newServer()) {
            URI uri = URI.create(server.baseURI().toASCIIString() + "/?sleep=1000");
            Request request = prepareGet()
                    .setRequestTimeout(new Duration(500, MILLISECONDS))
                    .setUri(uri)
                    .build();

            assertThatThrownBy(() -> executeRequest(server, request, new ExceptionResponseHandler()))
                    .isInstanceOfAny(IOException.class, TimeoutException.class);
        }
    }

    @Test
    @Timeout(30)
    public void testResetConnectionsOnFailure()
            throws Exception
    {
        assumeFalse(isProxied(), "the ports are those of the connections of the proxy");
        HttpClientConfig config = createClientConfig()
                .setResetConnectionsOnFailure(true);
        DelayedResponseServlet servletA = new DelayedResponseServlet();
        DelayedResponseServlet servletB = new DelayedResponseServlet();
        try (CloseableTestHttpServer serverA = newServerWithServlet(servletA);
                CloseableTestHttpServer serverB = newServerWithServlet(servletB);
                JettyHttpClient client = serverA.createClient(proxyConfig(config))) {
            try {
                Request slowRequestA = remotePortRequest(serverA, "remotePort=&delay=500");
                Request requestA = remotePortRequest(serverA, "remotePort=");
                Request requestB = remotePortRequest(serverB, "remotePort=");
                Request failingRequestA = fromRequest(requestA)
                        .setUri(serverA.baseURI().resolve("/?remotePort=&delay=5000"))
                        .setRequestTimeout(new Duration(200, MILLISECONDS))
                        .build();

                // Two overlapping requests leave an idle pooled connection to A besides the one that will fail.
                // HTTP/2 multiplexes both on a single connection. The requests barrier on the server,
                // so they overlap even when the submitting thread is slow.
                Request warmupA = remotePortRequest(serverA, "remotePort=&barrier=2");
                Future<StatusResponse> warmup1 = executeRequestInBackground(client, warmupA);
                Future<StatusResponse> warmup2 = executeRequestInBackground(client, warmupA);
                servletA.awaitHeldRequests(2);
                int portA1 = remotePort(warmup1.get());
                int portA2 = remotePort(warmup2.get());
                if (!config.isHttp2Enabled()) {
                    assertThat(portA2).isNotEqualTo(portA1);
                }
                long openConnections = client.getConnectionStats().getOpenConnectionCount();
                int portB = remotePort(executeRequest(client, requestB, createStatusResponseHandler()));
                // the number of connections counted for one pooled connection (TLS counts the SslConnection too)
                long connectionsPerPooledConnection = client.getConnectionStats().getOpenConnectionCount() - openConnections;

                assertThatThrownBy(() -> executeRequest(client, failingRequestA, new ExceptionResponseHandler()))
                        .isInstanceOf(TimeoutException.class);

                // the connections to A are closed, not only removed from the pool
                awaitOpenConnections(client, connectionsPerPooledConnection);

                // Every connection to A is replaced, while B keeps its connection
                Future<StatusResponse> replacement1 = executeRequestInBackground(client, slowRequestA);
                Future<StatusResponse> replacement2 = executeRequestInBackground(client, slowRequestA);
                ImmutableSet<Integer> newPortsA = ImmutableSet.of(remotePort(replacement1.get()), remotePort(replacement2.get()));
                assertThat(newPortsA).doesNotContainAnyElementsOf(ImmutableSet.of(portA1, portA2));
                assertThat(remotePort(executeRequest(client, requestB, createStatusResponseHandler()))).isEqualTo(portB);
                assertThat(client.getResetCount()).isEqualTo(1);
            }
            finally {
                servletA.release();
                servletB.release();
            }
        }
    }

    @Test
    @Timeout(30)
    public void testResetConnectionsOnFailureOnceForConcurrentFailures()
            throws Exception
    {
        HttpClientConfig config = createClientConfig()
                .setResetConnectionsOnFailure(true)
                .setMaxConnectionsPerServer(10);
        DelayedResponseServlet servlet = new DelayedResponseServlet();
        try (CloseableTestHttpServer server = newServerWithServlet(servlet);
                JettyHttpClient client = server.createClient(proxyConfig(config))) {
            // all five requests are held on their own connections before any failure fires,
            // so they share one reset generation. The controlled failure is the timeout of a
            // sixth request on its own connection, submitted only after all five arrived:
            // the reset closes the held connections and the five collateral failures, whose
            // stamps are stale by then, cannot start a second reset
            List<Future<StatusResponse>> futures = new ArrayList<>();
            try {
                for (int i = 1; i <= 5; i++) {
                    futures.add(executeRequestInBackground(client, heldRequest(server, new Duration(30, SECONDS))));
                }
                servlet.awaitHeldRequests(5);

                // a completed request leaves a pooled connection, so the failing request
                // starts without a fresh dial and its timeout is far more likely to fire
                // after the request was sent; on HTTP/2 it may share the connection with
                // the held requests
                executeRequest(client, remotePortRequest(server, "remotePort="), createStatusResponseHandler());

                Request failingRequest = fromRequest(remotePortRequest(server, "delay=5000"))
                        .setRequestTimeout(new Duration(500, MILLISECONDS))
                        .build();
                assertThatThrownBy(() -> executeRequest(client, failingRequest, createStatusResponseHandler()))
                        .hasRootCauseInstanceOf(TimeoutException.class);

                for (Future<StatusResponse> future : futures) {
                    assertThatThrownBy(future::get).isInstanceOf(ExecutionException.class);
                }
                assertThat(client.getResetCount()).isEqualTo(1);
            }
            finally {
                servlet.release();
            }
        }
    }

    @Test
    @Timeout(30)
    public void testResetConnectionsOnFailureClosesActiveHttp2Connection()
            throws Exception
    {
        assumeTrue(createClientConfig().isHttp2Enabled(), "HTTP/2 multiplexes the requests on the connection");
        HttpClientConfig config = createClientConfig()
                .setResetConnectionsOnFailure(true)
                .setMaxConnectionsPerServer(1);
        DelayedResponseServlet servlet = new DelayedResponseServlet();
        try (CloseableTestHttpServer server = newServerWithServlet(servlet);
                JettyHttpClient client = server.createClient(proxyConfig(config))) {
            try {
                Future<StatusResponse> failing = executeRequestInBackground(client, heldRequest(server, new Duration(2, SECONDS)));
                Future<StatusResponse> neighbor = executeRequestInBackground(client, heldRequest(server, new Duration(20, SECONDS)));
                // both streams are on the connection before the first one fails
                servlet.awaitHeldRequests(2);

                assertThatThrownBy(failing::get).isInstanceOf(ExecutionException.class);
                // the neighbor does not wait for its own timeout: the connection it shares with the failed request is closed
                long failed = System.nanoTime();
                assertThatThrownBy(neighbor::get)
                        .isInstanceOf(ExecutionException.class)
                        .hasRootCauseInstanceOf(ClosedChannelException.class);
                assertThat(nanosSince(failed)).isLessThan(new Duration(2, SECONDS));
                assertThat(client.getResetCount()).isEqualTo(1);
            }
            finally {
                servlet.release();
            }
        }
    }

    @Test
    @Timeout(30)
    public void testResetConnectionsOnFailureNotTriggeredByQueuedTimeout()
            throws Exception
    {
        assumeFalse(createClientConfig().isHttp2Enabled(), "HTTP/2 multiplexes the requests on the connection");
        HttpClientConfig config = createClientConfig()
                .setResetConnectionsOnFailure(true)
                .setMaxConnectionsPerServer(1);
        DelayedResponseServlet servlet = new DelayedResponseServlet();
        try (CloseableTestHttpServer server = newServerWithServlet(servlet);
                JettyHttpClient client = server.createClient(proxyConfig(config))) {
            try {
                int port = remotePort(executeRequest(client, remotePortRequest(server, "remotePort="), createStatusResponseHandler()));
                Future<StatusResponse> active = executeRequestInBackground(client, heldRequest(server, new Duration(10, SECONDS)));
                servlet.awaitHeldRequest();
                // the only connection is busy, so this request waits in the queue until it times out
                Future<StatusResponse> queued = executeRequestInBackground(client, heldRequest(server, new Duration(200, MILLISECONDS)));

                assertThatThrownBy(queued::get).isInstanceOf(ExecutionException.class);

                // a request that was not sent on a connection did not fail because of the connections to its origin
                assertThat(client.getResetCount()).isEqualTo(0);
                servlet.release();
                assertThat(active.get().getStatusCode()).isEqualTo(200);
                if (!isProxied()) {
                    assertThat(remotePort(executeRequest(client, remotePortRequest(server, "remotePort="), createStatusResponseHandler()))).isEqualTo(port);
                }
            }
            finally {
                servlet.release();
            }
        }
    }

    @Test
    @Timeout(30)
    public void testResetConnectionsOnFailureOfRequestSentAfterReset()
            throws Exception
    {
        HttpClientConfig config = createClientConfig()
                .setResetConnectionsOnFailure(true);
        DelayedResponseServlet servlet = new DelayedResponseServlet();
        try (CloseableTestHttpServer server = newServerWithServlet(servlet);
                JettyHttpClient client = server.createClient(proxyConfig(config))) {
            try {
                Request failingRequest = fromRequest(remotePortRequest(server, "remotePort="))
                        .setUri(server.baseURI().resolve("/?remotePort=&delay=5000"))
                        // the request timeout must fire after the request is sent, so it
                        // stays comfortably above the connection setup latency
                        .setRequestTimeout(new Duration(500, MILLISECONDS))
                        .build();

                for (int i = 0; i < 2; i++) {
                    // a pooled connection makes the request begin immediately on send;
                    // each reset empties the pool, so dial a fresh connection first
                    executeRequest(client, remotePortRequest(server, "remotePort="), createStatusResponseHandler());
                    // the request sent after the reset fails on a connection the reset did not close
                    assertThatThrownBy(() -> executeRequest(client, failingRequest, new ExceptionResponseHandler()))
                            .isInstanceOf(TimeoutException.class);
                }
                assertThat(client.getResetCount()).isEqualTo(2);
            }
            finally {
                servlet.release();
            }
        }
    }

    // Answers the requests after the "delay" parameter (milliseconds), or after release() for the requests
    // with a "hold" parameter. The waits ignore interrupts, so that a request is never answered early:
    // the server interrupts the servlet thread when the client closes its connection, and a thread of the
    // pool may serve the next request with the interrupt flag still set.
    public static final class DelayedResponseServlet
            extends HttpServlet
    {
        private final AtomicInteger held = new AtomicInteger();
        private final CountDownLatch release = new CountDownLatch(1);

        // Waits until the given number of held requests reached the server, so requests sent after them are really queued behind them
        public void awaitHeldRequests(int count)
                throws InterruptedException
        {
            long deadline = System.nanoTime() + SECONDS.toNanos(10);
            while (held.get() < count && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(held.get()).isGreaterThanOrEqualTo(count);
        }

        public void awaitHeldRequest()
                throws InterruptedException
        {
            awaitHeldRequests(1);
        }

        public void release()
        {
            release.countDown();
        }

        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response)
                throws IOException
        {
            boolean hold = request.getParameter("hold") != null;
            Integer barrier = request.getParameter("barrier") == null ? null : Integer.valueOf(request.getParameter("barrier"));
            if (hold || barrier != null) {
                held.incrementAndGet();
            }
            String delay = request.getParameter("delay");
            long waitUntil = System.nanoTime() + MILLISECONDS.toNanos(delay == null ? 0 : Long.parseLong(delay));
            long holdUntil = System.nanoTime() + SECONDS.toNanos(30);
            boolean waitBarrier = barrier != null;
            while (barrier == null && System.nanoTime() < waitUntil
                    || (!waitBarrier && hold && System.nanoTime() < holdUntil)
                    || (waitBarrier && held.get() < barrier && System.nanoTime() < holdUntil)) {
                if (awaitUninterruptibly(release, 10, MILLISECONDS)) {
                    break;
                }
            }
            Thread.interrupted();
            if (request.getParameter("remotePort") != null) {
                response.addHeader("remotePort", String.valueOf(request.getRemotePort()));
            }
        }
    }

    protected static Request heldRequest(CloseableTestHttpServer server, Duration timeout)
    {
        return fromRequest(remotePortRequest(server, "hold"))
                .setRequestTimeout(timeout)
                .build();
    }

    protected static Request remotePortRequest(CloseableTestHttpServer server, String query)
    {
        return prepareGet()
                .setUri(URI.create(server.baseURI().toASCIIString() + "/?" + query))
                .build();
    }

    protected static int remotePort(StatusResponse response)
    {
        return Integer.parseInt(response.getHeader(REMOTE_PORT_HEADER).orElseThrow());
    }

    @Test
    public void testResetConnectionsOnFailureNotTriggeredByStatusListenerException()
            throws Exception
    {
        HttpClientConfig config = createClientConfig()
                .setResetConnectionsOnFailure(true);
        try (CloseableTestHttpServer server = newServer();
                JettyHttpClient client = server.createClient(proxyConfig(config))) {
            Request request = remotePortRequest(server, "remotePort=");
            int port = remotePort(executeRequest(client, request, createStatusResponseHandler()));

            // the listener aborts the exchange with an IOException, which is not a transport failure
            server.servlet().setResponseStatusCode(TestingStatusListener.EXCEPTION_STATUS);
            assertThatThrownBy(() -> executeRequest(client, request, createStatusResponseHandler()))
                    .isInstanceOf(UncheckedIOException.class);

            assertThat(client.getResetCount()).isEqualTo(0);
            if (config.isHttp2Enabled()) {
                // the connection that delivered the response stays pooled
                server.servlet().setResponseStatusCode(200);
                assertThat(remotePort(executeRequest(client, request, createStatusResponseHandler()))).isEqualTo(port);
            }
        }
    }

    @Test
    @Timeout(30)
    public void testResetConnectionsOnFailureOfRedirectedRequest()
            throws Exception
    {
        assumeFalse(isProxied(), "the ports are those of the connections of the proxy");
        HttpClientConfig config = createClientConfig()
                .setResetConnectionsOnFailure(true);
        DelayedResponseServlet servletB = new DelayedResponseServlet();
        try (CloseableTestHttpServer serverA = newServer();
                CloseableTestHttpServer serverB = newServerWithServlet(servletB);
                JettyHttpClient client = serverA.createClient(proxyConfig(config))) {
            try {
                Request requestA = remotePortRequest(serverA, "remotePort=");
                Request requestB = remotePortRequest(serverB, "remotePort=");
                int portA = remotePort(executeRequest(client, requestA, createStatusResponseHandler()));
                int portB = remotePort(executeRequest(client, requestB, createStatusResponseHandler()));

                // A redirects to B, which does not answer in time
                Request redirectedRequest = fromRequest(requestA)
                        .setUri(serverA.baseURI().resolve("/?redirect=" + URLEncoder.encode(serverB.baseURI() + "/?remotePort=&delay=5000", UTF_8)))
                        .setRequestTimeout(new Duration(200, MILLISECONDS))
                        .build();
                assertThatThrownBy(() -> executeRequest(client, redirectedRequest, new ExceptionResponseHandler()))
                        .isInstanceOf(TimeoutException.class);

                // B is the origin that failed: its connections are replaced, while A keeps its connection
                if (config.isHttp2Enabled()) {
                    assertThat(remotePort(executeRequest(client, requestB, createStatusResponseHandler()))).isNotEqualTo(portB);
                }
                assertThat(remotePort(executeRequest(client, requestA, createStatusResponseHandler()))).isEqualTo(portA);
                assertThat(client.getResetCount()).isEqualTo(1);
            }
            finally {
                servletB.release();
            }
        }
    }

    @Test
    @Timeout(30)
    public void testResetConnectionsOnFailureOfRedirectedRequestThatIsNotAnswered()
            throws Exception
    {
        assumeFalse(isProxied(), "the ports are those of the connections of the proxy");
        // the client stops waiting for the headers of the request before the request times out
        HttpClientConfig config = createClientConfig()
                .setResetConnectionsOnFailure(true)
                .setMaxConnectionsPerServer(1)
                .setIdleTimeout(new Duration(1, SECONDS));
        DelayedResponseServlet servletB = new DelayedResponseServlet();
        try (CloseableTestHttpServer serverA = newServer();
                CloseableTestHttpServer serverB = newServerWithServlet(servletB);
                JettyHttpClient client = serverA.createClient(proxyConfig(config))) {
            try {
                Request requestA = remotePortRequest(serverA, "remotePort=");
                Request requestB = remotePortRequest(serverB, "remotePort=");
                int portA = remotePort(executeRequest(client, requestA, createStatusResponseHandler()));
                int portB = remotePort(executeRequest(client, requestB, createStatusResponseHandler()));

                // Requests to A keep its only connection busy, so that it is not closed as idle
                AtomicBoolean requesting = new AtomicBoolean(true);
                Future<?> requestsToA = executor.submit(() -> {
                    while (requesting.get()) {
                        assertThat(remotePort(executeRequest(client, requestA, createStatusResponseHandler()))).isEqualTo(portA);
                        Thread.sleep(5);
                    }
                    return null;
                });

                // A redirects to B, which does not answer
                Request redirectedRequest = fromRequest(requestA)
                        .setUri(serverA.baseURI().resolve("/?redirect=" + URLEncoder.encode(serverB.baseURI() + "/?remotePort=&delay=5000", UTF_8)))
                        .setRequestTimeout(new Duration(1500, MILLISECONDS))
                        .build();
                assertThatThrownBy(() -> executeRequest(client, redirectedRequest, new ExceptionResponseHandler()))
                        .isInstanceOf(TimeoutException.class);

                requesting.set(false);
                // every request to A was answered on the same connection
                requestsToA.get();

                // B is the origin that failed, not the origin of the request that was sent first
                if (config.isHttp2Enabled()) {
                    assertThat(remotePort(executeRequest(client, requestB, createStatusResponseHandler()))).isNotEqualTo(portB);
                }
                assertThat(client.getResetCount()).isEqualTo(1);
            }
            finally {
                servletB.release();
            }
        }
    }

    @Test
    public void testResetConnectionsOnFailureDisabled()
            throws Exception
    {
        HttpClientConfig config = createClientConfig();
        DelayedResponseServlet servlet = new DelayedResponseServlet();
        try (CloseableTestHttpServer server = newServerWithServlet(servlet);
                JettyHttpClient client = server.createClient(proxyConfig(config))) {
            try {
                Request request = remotePortRequest(server, "remotePort=");
                int port = remotePort(executeRequest(client, request, createStatusResponseHandler()));

                Request failingRequest = fromRequest(request)
                        .setUri(server.baseURI().resolve("/?remotePort=&delay=5000"))
                        .setRequestTimeout(new Duration(200, MILLISECONDS))
                        .build();
                assertThatThrownBy(() -> executeRequest(client, failingRequest, new ExceptionResponseHandler()))
                        .isInstanceOf(TimeoutException.class);

                assertThat(client.getResetCount()).isEqualTo(0);
                if (config.isHttp2Enabled()) {
                    // without the reset, the connection with the failed stream is reused
                    assertThat(remotePort(executeRequest(client, request, createStatusResponseHandler()))).isEqualTo(port);
                }
            }
            finally {
                servlet.release();
            }
        }
    }

    @Test
    public void testResetConnectionsOnFailureNotTriggeredByErrorResponse()
            throws Exception
    {
        HttpClientConfig config = createClientConfig()
                .setResetConnectionsOnFailure(true);
        try (CloseableTestHttpServer server = newServer();
                JettyHttpClient client = server.createClient(proxyConfig(config))) {
            Request request = remotePortRequest(server, "remotePort=");
            int port = remotePort(executeRequest(client, request, createStatusResponseHandler()));

            server.servlet().setResponseStatusCode(500);
            assertThat(executeRequest(client, request, createStatusResponseHandler()).getStatusCode()).isEqualTo(500);

            assertThat(client.getResetCount()).isEqualTo(0);
            if (config.isHttp2Enabled()) {
                assertThat(remotePort(executeRequest(client, request, createStatusResponseHandler()))).isEqualTo(port);
            }
        }
    }

    private Future<StatusResponse> executeRequestInBackground(JettyHttpClient client, Request request)
    {
        return executor.submit(() -> executeRequest(client, request, createStatusResponseHandler()));
    }

    private static void awaitOpenConnections(JettyHttpClient client, long expected)
            throws InterruptedException
    {
        long deadline = System.nanoTime() + SECONDS.toNanos(5);
        while (client.getConnectionStats().getOpenConnectionCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(client.getConnectionStats().getOpenConnectionCount()).isEqualTo(expected);
    }

    @Test
    public void testResponseBody()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            server.servlet().setResponseBody("body text");

            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            StringResponse response = executeRequest(server, request, createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getBody()).isEqualTo("body text");
        }
    }

    @Test
    public void testResponseBodyEmpty()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            String body = executeRequest(server, request, createStringResponseHandler()).getBody();
            assertThat(body).isEqualTo("");
        }
    }

    @Test
    public void testResponseHeader()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            server.servlet().addResponseHeader("foo", "bar");
            server.servlet().addResponseHeader("dupe", "first");
            server.servlet().addResponseHeader("dupe", "second");

            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            StatusResponse response = executeRequest(server, request, createStatusResponseHandler());

            assertThat(response.getHeaders(FOO_HEADER)).isEqualTo(ImmutableList.of("bar"));
            assertThat(response.getHeaders(DUPE_HEADER)).isEqualTo(ImmutableList.of("first", "second"));
        }
    }

    @Test
    public void testResponseStatusCode()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            server.servlet().setResponseStatusCode(543);
            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            int statusCode = executeRequest(server, request, createStatusResponseHandler()).getStatusCode();
            assertThat(statusCode).isEqualTo(543);
        }
    }

    @Test
    public void testExecuteStreaming()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            server.servlet().setResponseBody(LARGE_CONTENT);

            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            executeStreamingRequest(server, request).ifPresent(streamingResponse -> {
                try (streamingResponse) {
                    String responseString = new String(streamingResponse.getInputStream().readAllBytes(), UTF_8);
                    assertThat(responseString).isEqualTo(LARGE_CONTENT);
                }
                catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    @Test
    public void testRequestHeaders()
            throws Exception
    {
        String basic = "Basic dGVzdDphYmM=";
        String bearer = "Bearer testxyz";

        try (CloseableTestHttpServer server = newServer()) {
            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .addHeader(X_TEST_HEADER, "xtest1")
                    .addHeader(X_TEST_HEADER, "xtest2")
                    .setHeader(USER_AGENT, "testagent")
                    .addHeader(AUTHORIZATION, basic)
                    .addHeader(AUTHORIZATION, bearer)
                    .build();

            StatusResponse response = executeRequest(server, request, createStatusResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(server.servlet().getRequestHeaders(X_TEST_HEADER)).containsExactly("xtest1", "xtest2");
            assertThat(server.servlet().getRequestHeaders(USER_AGENT)).containsExactly("testagent");
            assertThat(server.servlet().getRequestHeaders(AUTHORIZATION)).containsExactly(basic, bearer);
        }
    }

    @Test
    public void testFollowRedirects()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            Request request = prepareGet()
                    .setUri(URI.create(server.baseURI().toASCIIString() + "/test?redirect=/redirect"))
                    .build();

            StatusResponse response = executeRequest(server, request, createStatusResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getHeader(LOCATION)).isEmpty();
            assertThat(server.servlet().getRequestUri()).isEqualTo(URI.create(server.baseURI().toASCIIString() + "/redirect"));

            request = Request.Builder.fromRequest(request)
                    .setFollowRedirects(false)
                    .build();

            response = executeRequest(server, request, createStatusResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(302);
            assertThat(response.getHeader(LOCATION)).hasValue("/redirect");
            assertThat(server.servlet().getRequestUri()).isEqualTo(request.getUri());
        }
    }

    @Test
    public void testThrowsUnexpectedResponseException()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            server.servlet().setResponseStatusCode(543);
            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            assertThatThrownBy(() -> executeRequest(server, request, new UnexpectedResponseStatusCodeHandler(200)))
                    .isInstanceOf(UnexpectedResponseException.class);
        }
    }

    @Test
    public void testCompressionIsDisabled()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            String body = executeRequest(server, request, createStringResponseHandler()).getBody();
            assertThat(body).isEqualTo("");
            assertThat(server.servlet().getRequestHeaders().containsKey(HeaderNames.ACCEPT_ENCODING)).isFalse();

            String json = "{\"fuite\":\"apple\",\"hello\":\"world\"}";
            assertThat(json.length()).isGreaterThanOrEqualTo(DEFAULT_MIN_GZIP_SIZE);

            server.servlet().setResponseBody(json);
            server.servlet().addResponseHeader(CONTENT_TYPE.toString(), "application/json");

            StringResponse response = executeRequest(server, request, createStringResponseHandler());
            assertThat(response.getHeader(CONTENT_TYPE)).hasValue("application/json");
            assertThat(response.getBody()).isEqualTo(json);
        }
    }

    @Test
    public void testLargeJsonResponse()
            throws Exception
    {
        JsonCodec<Map<String, String>> codec = mapJsonCodec(String.class, String.class);
        String json = codec.toJson(ImmutableMap.of("value", "x".repeat(320 * 1024)));

        try (CloseableTestHttpServer server = newServer()) {
            server.servlet().setResponseBody(json);
            server.servlet().addResponseHeader(CONTENT_TYPE.toString(), "application/json");
            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            JsonResponse<Map<String, String>> response = executeRequest(server, request, createFullJsonResponseHandler(codec));
            assertThat(response.hasValue()).isTrue();
            assertThat(response.getValue()).containsEntry("value", "x".repeat(320 * 1024));
            assertThat(response.getResponseSize()).isEqualTo(json.length());
            assertThat(response.getResponseBody()).isEqualTo(json);
        }
    }

    @Test
    public void testConnectNoRead()
            throws Exception
    {
        try (FakeServer fakeServer = new FakeServer(getScheme(), "localhost", 0, null, false)) {
            HttpClientConfig config = createClientConfig();
            config.setConnectTimeout(new Duration(5, SECONDS));
            config.setIdleTimeout(new Duration(10, MILLISECONDS));

            assertThatThrownBy(() -> executeRequest(fakeServer, config))
                    .isInstanceOfAny(IOException.class, TimeoutException.class);
        }
    }

    @Test
    public void testConnectNoReadClose()
            throws Exception
    {
        try (FakeServer fakeServer = new FakeServer(getScheme(), "localhost", 0, null, true)) {
            HttpClientConfig config = createClientConfig();
            config.setConnectTimeout(new Duration(500, MILLISECONDS));
            config.setIdleTimeout(new Duration(500, MILLISECONDS));

            assertThatThrownBy(() -> executeRequest(fakeServer, config))
                    .isInstanceOfAny(IOException.class, TimeoutException.class, IllegalStateException.class);
        }
    }

    @Test
    public void testConnectReadIncomplete()
            throws Exception
    {
        try (FakeServer fakeServer = new FakeServer(getScheme(), "localhost", 10, null, false)) {
            HttpClientConfig config = createClientConfig();
            config.setConnectTimeout(new Duration(5, SECONDS));
            config.setIdleTimeout(new Duration(10, MILLISECONDS));

            assertThatThrownBy(() -> executeRequest(fakeServer, config))
                    .isInstanceOfAny(IOException.class, TimeoutException.class);
        }
    }

    @Test
    public void testConnectReadIncompleteClose()
            throws Exception
    {
        try (FakeServer fakeServer = new FakeServer(getScheme(), "localhost", 10, null, true)) {
            HttpClientConfig config = createClientConfig();
            config.setConnectTimeout(new Duration(500, MILLISECONDS));
            config.setIdleTimeout(new Duration(500, MILLISECONDS));

            assertThatThrownBy(() -> executeRequest(fakeServer, config))
                    .isInstanceOfAny(IOException.class, TimeoutException.class, IllegalStateException.class);
        }
    }

    @Test
    public void testConnectReadRequestClose()
            throws Exception
    {
        try (FakeServer fakeServer = new FakeServer(getScheme(), "localhost", Long.MAX_VALUE, null, true)) {
            HttpClientConfig config = createClientConfig();
            config.setConnectTimeout(new Duration(5, SECONDS));
            config.setIdleTimeout(new Duration(5, SECONDS));

            assertThatThrownBy(() -> executeRequest(fakeServer, config))
                    .isInstanceOfAny(IOException.class, TimeoutException.class, IllegalStateException.class);
        }
    }

    @Test
    public void testConnectReadRequestWriteJunkHangup()
            throws Exception
    {
        try (FakeServer fakeServer = new FakeServer(getScheme(), "localhost", 10, "THIS\nIS\nJUNK\n\n".getBytes(UTF_8), false)) {
            HttpClientConfig config = createClientConfig();
            config.setConnectTimeout(new Duration(5, SECONDS));
            config.setIdleTimeout(new Duration(5, SECONDS));

            assertThatThrownBy(() -> executeRequest(fakeServer, config))
                    .isInstanceOfAny(Exception.class);
        }
    }

    @Test
    public void testHandlesUndeclaredThrowable()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            assertThatThrownBy(() -> executeRequest(server, request, new ThrowErrorResponseHandler()))
                    .isInstanceOfAny(CustomError.class);
        }
    }

    @Test
    public void testHttpStatusListenerException()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            server.servlet().setResponseStatusCode(TestingStatusListener.EXCEPTION_STATUS);

            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            assertThatThrownBy(() -> executeRequest(server, request, createStatusResponseHandler()))
                    .isInstanceOfAny(UncheckedIOException.class);
        }
    }

    @Test
    @Timeout(30)
    public void testTruncatedResponseBodyFails()
            throws Exception
    {
        // The server commits headers promising 100 bytes, writes a few and then aborts the
        // exchange (connection close on HTTP/1.1, stream reset on HTTP/2). The transport
        // failure must reach the caller instead of a "successful" response with an empty
        // or truncated body. The async client reports it through handleException; the
        // sync client delivers the headers and fails while the body is being read.
        try (CloseableTestHttpServer server = newServerWithServlet(new TruncatedResponseServlet())) {
            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();
            assertThatThrownBy(() -> executeRequest(server, request, new ReadBodyResponseHandler()))
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    @Timeout(30)
    public void testEarlyServerResponseIsDelivered()
            throws Exception
    {
        // The server commits a final response without reading the upload body and
        // tears down the exchange. The already-received response must still reach
        // the caller even though the upload could not finish, and the aborted upload
        // must not reset the connections of the origin the response came from.
        HttpClientConfig config = createClientConfig().setResetConnectionsOnFailure(true);
        try (CloseableTestHttpServer server = newServerWithServlet(new EarlyResponseServlet());
                JettyHttpClient client = server.createClient(proxyConfig(config))) {
            Request request = rejectingUploadRequest(server);
            StatusResponse response = executeRequest(client, request, createStatusResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(503);
            assertThat(client.getResetCount()).isEqualTo(0);
        }
    }

    @Test
    @Timeout(30)
    public void testUnsupportedProtocolVersionFailsTheFuture()
    {
        // Jetty resolves a request whose negotiated version has no transport to an
        // empty response placeholder; the future must fail with the request failure
        // instead of hanging on the version-less response
        HttpClientConfig config = createClientConfig().setHttp2Enabled(false);
        try (JettyHttpClient client = new JettyHttpClient("unsupported-version", config)) {
            Request request = prepareGet()
                    .setUri(URI.create("http://127.0.0.1:1/"))
                    .setVersion(HttpVersion.HTTP_2)
                    .build();
            HttpResponseFuture<StatusResponse> future = client.executeAsync(request, createStatusResponseHandler());
            assertThatThrownBy(() -> future.get(5, SECONDS)).isInstanceOf(ExecutionException.class);
        }
    }

    @Test
    @Timeout(30)
    public void testSharedConnectionStaysUsableAfterEarlyResponse()
            throws Exception
    {
        // Pinning the pool to a single connection forces the second request to either
        // reuse the same connection (HTTP/2 multiplexing) or use one freshly opened
        // by the pool after the previous one was closed (HTTP/1.1 abort path).
        HttpClientConfig config = createClientConfig().setMaxConnectionsPerServer(1);
        try (CloseableTestHttpServer server = newServerWithServlet(new EarlyResponseServlet())) {
            Request rejected = rejectingUploadRequest(server);
            Request regular = prepareGet()
                    .setUri(server.baseURI())
                    .build();

            assertThat(executeRequest(server, config, rejected, createStatusResponseHandler()).getStatusCode()).isEqualTo(503);
            assertThat(executeRequest(server, config, regular, createStatusResponseHandler()).getStatusCode()).isEqualTo(200);
        }
    }

    @Test
    @Timeout(30)
    public void testEarlyServerResponseAbortsUploadEarly()
            throws Exception
    {
        // The Expect header makes the client withhold the body until the server
        // acknowledges it; on a non-acknowledging early response the body source
        // must not be read at all, so the upload never goes on the wire.
        AtomicLong bytesPulled = new AtomicLong();
        InputStream source = new CountingInputStream(new ByteArrayInputStream(new byte[8 * 1024 * 1024]), bytesPulled);
        try (CloseableTestHttpServer server = newServerWithServlet(new EarlyResponseServlet())) {
            Request request = preparePost()
                    .setUri(server.baseURI())
                    .addHeader(HeaderNames.EXPECT, HttpHeaderValue.CONTINUE.asString())
                    .setBodyGenerator(streamingBodyGenerator(source))
                    .build();
            StatusResponse response = executeRequest(server, request, createStatusResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(503);
        }
        assertThat(bytesPulled.get()).isZero();
    }

    @Test
    @Timeout(30)
    public void testEarlyServerResponseLimitsUploadBuffering()
            throws Exception
    {
        // Without Expect: 100-continue the client starts streaming the body
        // immediately, so some bytes go on the wire before the server's early
        // response can stop the upload. The amount must still be bounded by
        // socket and protocol buffers — not the whole body. The exchange may
        // succeed (503 delivered) or fail depending on how the underlying
        // transport tears the connection down; that is not what this test asserts.
        int bodySize = 32 * 1024 * 1024;
        AtomicLong bytesPulled = new AtomicLong();
        InputStream source = new CountingInputStream(new ByteArrayInputStream(new byte[bodySize]), bytesPulled);
        try (CloseableTestHttpServer server = newServerWithServlet(new EarlyResponseServlet())) {
            Request request = preparePost()
                    .setUri(server.baseURI())
                    .setBodyGenerator(streamingBodyGenerator(source))
                    .build();
            try {
                executeRequest(server, request, createStatusResponseHandler());
            }
            catch (Exception ignored) {
                // Some transports surface the early-response teardown as a request failure.
            }
        }
        assertThat(bytesPulled.get()).isLessThan(bodySize);
    }

    protected static Request rejectingUploadRequest(CloseableTestHttpServer server)
    {
        // The Expect header makes the client withhold the body until the server
        // acknowledges it, so a non-acknowledging early response deterministically
        // exercises the post-headers request-side abort path on every transport.
        return preparePost()
                .setUri(server.baseURI())
                .addHeader(HeaderNames.EXPECT, HttpHeaderValue.CONTINUE.asString())
                .setBodyGenerator(streamingBodyGenerator(new ByteArrayInputStream(new byte[1024 * 1024])))
                .build();
    }

    @Test
    public void testHttpProtocolUsed()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            server.servlet().setResponseBody("Hello world ;)");
            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();
            HttpVersion version = executeRequest(server, request, new HttpVersionResponseHandler());
            if (createClientConfig().isHttp2Enabled()) {
                assertThat(version).isEqualTo(HttpVersion.HTTP_2);
            }
            else {
                assertThat(version).isEqualTo(HttpVersion.HTTP_1);
            }
        }
    }

    @Test
    public void testDowngradedHttpProtocolUsed()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            server.servlet().setResponseBody("Hello world ;)");
            Request request = prepareGet()
                    .setUri(server.baseURI())
                    .build();
            HttpVersion version = executeRequest(server, upgradeRequest(request, HttpVersion.HTTP_1), new HttpVersionResponseHandler());
            assertThat(version).isEqualTo(HttpVersion.HTTP_1);
        }
    }

    @Test
    @Timeout(value = 5, unit = SECONDS)
    public void testPipedLargeContent()
            throws Exception
    {
        testPiped(true);
    }

    @Test
    @Timeout(value = 5, unit = SECONDS)
    public void testPipedSmallContent()
            throws Exception
    {
        testPiped(false);
    }

    protected void testPiped(boolean largeContent)
            throws Exception
    {
        String content = largeContent ? LARGE_CONTENT : "hello".repeat(1000);

        var locals = new Object()
        {
            String putContent;
            CloseableTestHttpServer server;
        };

        try (JettyHttpClient httpClient = new JettyHttpClient("streaming-test", createClientConfig())) {
            HttpServlet pipeServlet = new HttpServlet()
            {
                @Override
                protected void service(HttpServletRequest request, HttpServletResponse response)
                {
                    try {
                        switch (request.getPathInfo()) {
                            case "/get" -> {
                                response.setIntHeader("Content-Length", content.length());
                                response.setStatus(200);
                                new ByteArrayInputStream(content.getBytes(UTF_8)).transferTo(response.getOutputStream());
                            }

                            case "/pipe" -> {
                                // pipe test is here:
                                // execute a request to get content and then use the input stream as an argument
                                // to stream another put request
                                Request pipeRequest = prepareGet()
                                        .setUri(locals.server.baseURI().resolve("get"))
                                        .build();
                                try (StreamingResponse streamingResponse = httpClient.executeStreaming(pipeRequest)) {
                                    Request putRequest = preparePut()
                                            .setUri(locals.server.baseURI().resolve("put"))
                                            .setBodyGenerator(streamingBodyGenerator(streamingResponse.getInputStream()))
                                            .build();
                                    executeRequest(locals.server, putRequest, createStatusResponseHandler());
                                    response.setStatus(204);
                                }
                            }

                            case "/put" -> {
                                try (InputStream stream = request.getInputStream()) {
                                    // save the PUT content into a local for validation after the test
                                    locals.putContent = new String(stream.readAllBytes(), UTF_8);
                                    response.setStatus(204);
                                }
                            }

                            default -> response.setStatus(500);
                        }
                    }
                    catch (Exception e) {
                        fail(e);
                    }
                }
            };

            try (CloseableTestHttpServer server = new CloseableTestHttpServer(getScheme(), new TestingHttpServer(keystore, pipeServlet), HashMultiset.create(), new EchoServlet())) {
                locals.server = server;

                Request request = preparePut().setUri(locals.server.baseURI().resolve("pipe")).build();
                executeRequest(server, request, createStatusResponseHandler());

                assertThat(locals.putContent).isEqualTo(content);
            }
        }
    }

    @Test
    public void testCancelAsyncExecute()
            throws Exception
    {
        SynchronousQueue<ListenableFuture<?>> requestFutureQueue = new SynchronousQueue<>();
        HttpServlet servlet = new HttpServlet()
        {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response)
                    throws ServletException
            {
                try {
                    requestFutureQueue.take().cancel(true);
                    response.getWriter().write("everything is fine");
                }
                catch (Exception e) {
                    throw new ServletException(e);
                }
            }
        };

        try (TestingHttpServer server = new TestingHttpServer(keystore, servlet);
                JettyHttpClient client = new JettyHttpClient(createClientConfig())) {
            Request request = prepareGet()
                    .setUri(server.baseURI().resolve("/a/path"))
                    .build();
            ListenableFuture<?> future = client.executeAsync(request, createStatusResponseHandler());
            requestFutureQueue.put(future);
            assertThatThrownBy(future::get)
                    .hasMessage("Task was cancelled.");
        }
    }

    @Test
    public void testExecuteAsyncGetState()
            throws Exception
    {
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch requestCanComplete = new CountDownLatch(1);
        HttpServlet servlet = new HttpServlet()
        {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response)
                    throws ServletException, IOException
            {
                try {
                    requestStarted.countDown();
                    assertThat(requestCanComplete.await(10, SECONDS)).as("requestCanComplete").isTrue();
                    response.getWriter().write("everything is fine");
                }
                catch (Exception e) {
                    throw new ServletException(e);
                }
            }
        };

        try (TestingHttpServer server = new TestingHttpServer(keystore, servlet);
                JettyHttpClient client = new JettyHttpClient(createClientConfig())) {
            Request request = prepareGet()
                    .setUri(server.baseURI().resolve("/a/path"))
                    .build();
            HttpResponseFuture<StringResponse> future = client.executeAsync(request, createStringResponseHandler());
            assertThat(requestStarted.await(10, SECONDS)).as("requestStarted").isTrue();
            assertThat(future.getState()).isEqualTo("WAITING_FOR_CONNECTION");
            requestCanComplete.countDown();
            assertThat(future.get().getBody()).isEqualTo("everything is fine");
            assertThat(future.getState()).isEqualTo("DONE");
        }
    }

    @Test
    public void testMaxContentLength()
            throws Exception
    {
        try (CloseableTestHttpServer server = newServer()) {
            // Must be all ASCII.
            String text = "Hello world!".repeat(1024 / 4); // ~3KB
            server.servlet().setResponseBody(text);

            // Response within limit
            Request request = prepareGet()
                    .setUri(server.baseURI().resolve("/a/path"))
                    .setMaxResponseContentLength(DataSize.of(text.length(), BYTE))
                    .build();
            StringResponse response = executeRequest(server, request, createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getBody()).isEqualTo(text);

            // Response exceeds limit
            Request limitedRequest = fromRequest(request)
                    .setMaxResponseContentLength(DataSize.of(text.length() - 1, BYTE))
                    .build();
            assertThatThrownBy(() -> executeRequest(server, limitedRequest, createStringResponseHandler()))
                    .rootCause()
                    .isInstanceOf(ResponseTooLargeException.class)
                    .hasMessageContaining("3071");

            // Streaming execution bypasses content limits
            executeStreamingRequest(server, limitedRequest).ifPresent(streamingResponse -> {
                try (streamingResponse) {
                    assertThat(new String(streamingResponse.getInputStream().readAllBytes(), US_ASCII)).isEqualTo(text);
                }
                catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    @Test
    public void testChunkedResponseWithoutContentLength()
            throws Exception
    {
        String text = "0123456789abcdef".repeat(20 * 1024);
        try (CloseableTestHttpServer server = newServerWithServlet(new PiecewiseResponseServlet(text.getBytes(US_ASCII), false))) {
            // Response within limit
            Request request = prepareGet()
                    .setUri(server.baseURI().resolve("/a/path"))
                    .setMaxResponseContentLength(DataSize.of(text.length(), BYTE))
                    .build();
            StringResponse response = executeRequest(server, request, createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getHeader(CONTENT_LENGTH)).isEmpty();
            assertThat(response.getBody()).isEqualTo(text);
            assertThat(executeRequest(server, request, new ReadBodyResponseHandler())).isEqualTo(text.getBytes(US_ASCII));

            // Response exceeds limit in the middle of the body
            int maxLength = text.length() - 1;
            Request limitedRequest = fromRequest(request)
                    .setMaxResponseContentLength(DataSize.of(maxLength, BYTE))
                    .build();
            assertThatThrownBy(() -> executeRequest(server, limitedRequest, createStringResponseHandler()))
                    .rootCause()
                    .isInstanceOf(ResponseTooLargeException.class)
                    .hasMessageContaining(String.valueOf(maxLength));
        }
    }

    @Test
    public void testLargeResponseWithContentLength()
            throws Exception
    {
        String text = "0123456789abcdef".repeat(64 * 1024);
        try (CloseableTestHttpServer server = newServerWithServlet(new PiecewiseResponseServlet(text.getBytes(US_ASCII), true))) {
            Request request = prepareGet()
                    .setUri(server.baseURI().resolve("/a/path"))
                    .setMaxResponseContentLength(DataSize.of(text.length(), BYTE))
                    .build();
            StringResponse response = executeRequest(server, request, createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getHeader(CONTENT_LENGTH)).contains(String.valueOf(text.length()));
            assertThat(response.getBody()).isEqualTo(text);
        }
    }

    private void executeExceptionRequest(HttpClientConfig config, Request request)
            throws Exception
    {
        try (JettyHttpClient client = new JettyHttpClient("test", config)) {
            client.execute(request, new CaptureExceptionResponseHandler());
            fail("expected exception");
        }
        catch (CapturedException e) {
            throwIfInstanceOf(e.getCause(), Exception.class);
            throwIfUnchecked(e.getCause());
            throw new RuntimeException(e.getCause());
        }
    }

    private void executeRequest(FakeServer fakeServer, HttpClientConfig config)
            throws Exception
    {
        // kick the fake server and wait for it to be ready to accept connections
        executor.execute(fakeServer);
        fakeServer.awaitReady();

        // timing based check to assure we don't hang
        long start = System.nanoTime();
        try {
            Request request = prepareGet()
                    .setUri(fakeServer.getUri())
                    .build();
            try (JettyHttpClient client = new JettyHttpClient("test", config)) {
                client.execute(request, new ExceptionResponseHandler());
            }
        }
        finally {
            assertThat(nanosSince(start)).as("Expected request to finish quickly").isLessThan(new Duration(1, SECONDS));
        }
    }

    private static class FakeServer
            implements Closeable, Runnable
    {
        private final ServerSocket serverSocket;
        private final long readBytes;
        private final byte[] writeBuffer;
        private final boolean closeConnectionImmediately;
        private final AtomicReference<Socket> connectionSocket = new AtomicReference<>();
        private final CountDownLatch ready = new CountDownLatch(1);
        private final String scheme;
        private final String host;

        private FakeServer(String scheme, String host, long readBytes, byte[] writeBuffer, boolean closeConnectionImmediately)
                throws Exception
        {
            this.scheme = scheme;
            this.host = host;
            this.writeBuffer = writeBuffer;
            this.readBytes = readBytes;
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getByName(host));
            this.closeConnectionImmediately = closeConnectionImmediately;
        }

        public URI getUri()
        {
            try {
                return new URI(scheme, null, host, serverSocket.getLocalPort(), "/", null, null);
            }
            catch (URISyntaxException e) {
                throw new IllegalStateException(e);
            }
        }

        public void awaitReady()
                throws InterruptedException
        {
            ready.await();
        }

        @Override
        public void run()
        {
            try {
                ready.countDown();
                Socket connectionSocket = serverSocket.accept();
                this.connectionSocket.set(connectionSocket);
                if (readBytes > 0) {
                    connectionSocket.setSoTimeout(5);
                    long bytesRead = 0;
                    try {
                        InputStream inputStream = connectionSocket.getInputStream();
                        while (bytesRead < readBytes) {
                            inputStream.read();
                            bytesRead++;
                        }
                    }
                    catch (SocketTimeoutException ignored) {
                    }
                }
                if (writeBuffer != null) {
                    connectionSocket.getOutputStream().write(writeBuffer);
                }
                // todo sleep here maybe
            }
            catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            finally {
                if (closeConnectionImmediately) {
                    closeQuietly(connectionSocket.get());
                }
            }
        }

        @Override
        public void close()
                throws IOException
        {
            closeQuietly(connectionSocket.get());
            serverSocket.close();
        }
    }

    public static class ExceptionResponseHandler
            implements ResponseHandler<Void, Exception>
    {
        @Override
        public Void handleException(Request request, Exception exception)
                throws Exception
        {
            throw exception;
        }

        @Override
        public Void handle(Request request, Response response)
        {
            throw new UnsupportedOperationException();
        }
    }

    public static class ReadBodyResponseHandler
            implements ResponseHandler<byte[], Exception>
    {
        @Override
        public byte[] handleException(Request request, Exception exception)
                throws Exception
        {
            throw exception;
        }

        @Override
        public byte[] handle(Request request, Response response)
                throws IOException
        {
            return response.getInputStream().readAllBytes();
        }
    }

    private static class PassThroughResponseHandler
            implements ResponseHandler<Response, RuntimeException>
    {
        @Override
        public Response handleException(Request request, Exception exception)
        {
            throw ResponseHandlerUtils.propagate(request, exception);
        }

        @Override
        public Response handle(Request request, Response response)
        {
            return response;
        }
    }

    private static class UnexpectedResponseStatusCodeHandler
            implements ResponseHandler<Integer, RuntimeException>
    {
        private final int expectedStatusCode;

        UnexpectedResponseStatusCodeHandler(int expectedStatusCode)
        {
            this.expectedStatusCode = expectedStatusCode;
        }

        @Override
        public Integer handleException(Request request, Exception exception)
        {
            throw ResponseHandlerUtils.propagate(request, exception);
        }

        @Override
        public Integer handle(Request request, Response response)
                throws RuntimeException
        {
            if (response.getStatusCode() != expectedStatusCode) {
                throw new UnexpectedResponseException(request, response);
            }
            return response.getStatusCode();
        }
    }

    public static class CaptureExceptionResponseHandler
            implements ResponseHandler<String, CapturedException>
    {
        @Override
        public String handleException(Request request, Exception exception)
                throws CapturedException
        {
            throw new CapturedException(exception);
        }

        @Override
        public String handle(Request request, Response response)
        {
            return null;
        }
    }

    public static class ThrowErrorResponseHandler
            implements ResponseHandler<String, Exception>
    {
        @Override
        public String handleException(Request request, Exception exception)
        {
            throw new UnsupportedOperationException("not yet implemented", exception);
        }

        @Override
        public String handle(Request request, Response response)
        {
            throw new CustomError();
        }
    }

    private static class CustomError
            extends Error {}

    public static class CapturedException
            extends Exception
    {
        public CapturedException(Exception exception)
        {
            super(exception);
        }
    }

    private static class DefaultOnExceptionResponseHandler
            implements ResponseHandler<Object, RuntimeException>
    {
        private final Object defaultObject;

        public DefaultOnExceptionResponseHandler(Object defaultObject)
        {
            this.defaultObject = defaultObject;
        }

        @Override
        public Object handleException(Request request, Exception exception)
                throws RuntimeException
        {
            return defaultObject;
        }

        @Override
        public Object handle(Request request, Response response)
                throws RuntimeException
        {
            throw new UnsupportedOperationException();
        }
    }

    protected static class HttpVersionResponseHandler
            implements ResponseHandler<HttpVersion, RuntimeException>
    {
        @Override
        public HttpVersion handleException(Request request, Exception exception)
                throws RuntimeException
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public HttpVersion handle(Request request, Response response)
                throws RuntimeException
        {
            return response.getHttpVersion();
        }
    }

    private static int findUnusedPort()
            throws IOException
    {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @SuppressWarnings("SocketOpenedButNotSafelyClosed")
    private static class BackloggedServer
            implements Closeable
    {
        private final List<Socket> clientSockets = new ArrayList<>();
        private final ServerSocket serverSocket;
        private final SocketAddress localSocketAddress;

        private BackloggedServer()
                throws IOException
        {
            this.serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            localSocketAddress = serverSocket.getLocalSocketAddress();

            // some systems like Linux have a large minimum backlog
            int i = 0;
            while (i <= 256) {
                if (!connect()) {
                    return;
                }
                i++;
            }
            abort("socket backlog is too large (%s connections accepted)".formatted(i));
        }

        @Override
        public void close()
        {
            for (Socket socket : clientSockets) {
                closeQuietly(socket);
            }
            closeQuietly(serverSocket);
        }

        private int getPort()
        {
            return serverSocket.getLocalPort();
        }

        private boolean connect()
                throws IOException
        {
            Socket socket = new Socket();
            clientSockets.add(socket);

            try {
                socket.connect(localSocketAddress, 5);
                return true;
            }
            catch (IOException e) {
                if (isConnectTimeout(e)) {
                    return false;
                }
                throw e;
            }
        }
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    private static void assertUnknownHost(String host)
    {
        try {
            InetAddress.getByName(host);
            fail("Expected UnknownHostException for host " + host);
        }
        catch (UnknownHostException e) {
            // expected
        }
    }

    private static boolean isConnectTimeout(Throwable t)
    {
        // Linux refuses connections immediately rather than queuing them
        return (t instanceof SocketTimeoutException) || (t instanceof SocketException);
    }

    public static <T, E extends Exception> T executeAsync(JettyHttpClient client, Request request, ResponseHandler<T, E> responseHandler)
            throws E
    {
        HttpResponseFuture<T> future = null;
        try {
            future = client.executeAsync(request, responseHandler);
        }
        catch (Exception e) {
            fail("Unexpected exception", e);
        }

        try {
            return future.get();
        }
        catch (InterruptedException e) {
            currentThread().interrupt();
            throw new RuntimeException(e);
        }
        catch (ExecutionException e) {
            throwIfUnchecked(e.getCause());

            if (e.getCause() instanceof Exception) {
                // the HTTP client and ResponseHandler interface enforces this
                throw AbstractHttpClientTest.<E>castThrowable(e.getCause());
            }

            // e.getCause() is some direct subclass of throwable
            throw new RuntimeException(e.getCause());
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Exception> E castThrowable(Throwable t)
    {
        return (E) t;
    }

    private String getScheme()
    {
        return keystore.isPresent() ? "https" : "http";
    }

    public record CloseableTestHttpServer(String scheme, TestingHttpServer server, Multiset<Integer> statusCounts, EchoServlet servlet)
            implements AutoCloseable
    {
        public CloseableTestHttpServer
        {
            requireNonNull(scheme, "scheme is null");
            requireNonNull(server, "server is null");
            requireNonNull(servlet, "servlet is null");
        }

        public URI baseURI()
        {
            return server.baseURI();
        }

        @Override
        public void close()
                throws Exception
        {
            server.close();
        }

        public JettyHttpClient createClient(HttpClientConfig config)
        {
            return new JettyHttpClient(UUID.randomUUID().toString(), config, ImmutableList.of(new TestingRequestFilter()), ImmutableSet.of(new TestingStatusListener(statusCounts)));
        }
    }

    protected CloseableTestHttpServer newServer()
    {
        try {
            EchoServlet servlet = new EchoServlet();
            return new CloseableTestHttpServer(getScheme(), new TestingHttpServer(keystore, servlet), HashMultiset.create(), servlet);
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    protected CloseableTestHttpServer newServerWithServlet(HttpServlet servlet)
    {
        try {
            return new CloseableTestHttpServer(getScheme(), new TestingHttpServer(keystore, servlet), HashMultiset.create(), new EchoServlet());
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final class CountingInputStream
            extends FilterInputStream
    {
        private final AtomicLong bytesRead;

        CountingInputStream(InputStream in, AtomicLong bytesRead)
        {
            super(in);
            this.bytesRead = requireNonNull(bytesRead, "bytesRead is null");
        }

        @Override
        public int read()
                throws IOException
        {
            int b = super.read();
            if (b >= 0) {
                bytesRead.incrementAndGet();
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length)
                throws IOException
        {
            int n = super.read(buffer, offset, length);
            if (n > 0) {
                bytesRead.addAndGet(n);
            }
            return n;
        }
    }

    public static final class TruncatedResponseServlet
            extends HttpServlet
    {
        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response)
                throws IOException
        {
            response.setStatus(200);
            response.setContentLength(100);
            response.getOutputStream().print("short");
            response.flushBuffer();
            // Throwing after the response is committed makes the container abort the
            // exchange rather than complete it, truncating the body on the wire.
            throw new IllegalStateException("simulated failure after commit");
        }
    }

    public static final class PiecewiseResponseServlet
            extends HttpServlet
    {
        private static final int PIECE_SIZE = 16 * 1024;

        private final byte[] body;
        private final boolean declareLength;

        public PiecewiseResponseServlet(byte[] body, boolean declareLength)
        {
            this.body = requireNonNull(body, "body is null");
            this.declareLength = declareLength;
        }

        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response)
                throws IOException
        {
            response.setStatus(200);
            if (declareLength) {
                response.setContentLength(body.length);
            }
            // Flushing after each piece commits the response before its length is known,
            // so without Content-Length the body is sent chunked.
            OutputStream output = response.getOutputStream();
            for (int offset = 0; offset < body.length; offset += PIECE_SIZE) {
                output.write(body, offset, Math.min(PIECE_SIZE, body.length - offset));
                response.flushBuffer();
            }
        }
    }

    public static final class EarlyResponseServlet
            extends HttpServlet
    {
        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response)
                throws IOException
        {
            // Reject any upload without reading the body. The early non-acknowledging
            // response aborts the in-flight request and lets the test inspect how
            // much of the upload was actually streamed before the abort kicked in.
            if ("POST".equals(request.getMethod())) {
                response.setStatus(503);
                response.getOutputStream().print("rejected");
                return;
            }
            response.setStatus(200);
            response.getOutputStream().print("ok");
        }
    }

    protected static void closeQuietly(Closeable closeable)
    {
        try {
            if (closeable != null) {
                closeable.close();
            }
        }
        catch (IOException | RuntimeException ignored) {
        }
    }
}
