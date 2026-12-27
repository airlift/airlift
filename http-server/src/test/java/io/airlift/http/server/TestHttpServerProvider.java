/*
 * Copyright 2010 Proofpoint, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.http.server;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.net.HostAndPort;
import com.google.inject.Guice;
import com.google.inject.Injector;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.HttpClient.HttpResponseFuture;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.HttpUriBuilder;
import io.airlift.http.client.Request;
import io.airlift.http.client.Request.Builder;
import io.airlift.http.client.StatusResponseHandler.StatusResponse;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.http.client.netty.NettyHttpClient;
import io.airlift.http.server.HttpServer.ClientCertificate;
import io.airlift.log.Level;
import io.airlift.log.Logging;
import io.airlift.node.NodeConfig;
import io.airlift.node.NodeInfo;
import io.airlift.testing.TempFile;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;
import org.weakref.jmx.testing.TestingMBeanServer;

import javax.net.ssl.KeyManagerFactory;
import javax.security.auth.x500.X500Principal;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.URL;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Security;
import java.security.UnrecoverableKeyException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.stream.IntStream;

import static com.google.common.base.Throwables.throwIfUnchecked;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.io.MoreFiles.deleteRecursively;
import static com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE;
import static com.google.common.io.Resources.getResource;
import static com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly;
import static io.airlift.http.client.HeaderNames.FORWARDED;
import static io.airlift.http.client.HeaderNames.X_FORWARDED_FOR;
import static io.airlift.http.client.HeaderNames.X_FORWARDED_HOST;
import static io.airlift.http.client.HeaderNames.X_FORWARDED_PROTO;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.StatusResponseHandler.createStatusResponseHandler;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static io.airlift.http.server.HttpServerConfig.ProcessForwardedMode.ACCEPT;
import static io.airlift.http.server.HttpServerConfig.ProcessForwardedMode.IGNORE;
import static io.airlift.http.server.HttpServerConfig.ProcessForwardedMode.REJECT;
import static io.airlift.http.server.TestHttpServerInfo.closeChannels;
import static io.airlift.testing.Closeables.closeAll;
import static io.airlift.units.DataSize.Unit.KILOBYTE;
import static java.nio.file.Files.createTempDirectory;
import static java.util.Collections.list;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;
import static org.junit.jupiter.api.parallel.ExecutionMode.SAME_THREAD;

@TestInstance(PER_CLASS)
@Execution(SAME_THREAD)
@ParameterizedClass
@ValueSource(strings = {"jetty", "netty"})
public class TestHttpServerProvider
{
    private static final HeaderName X_PROTOCOL_HEADER = HeaderName.of("X-Protocol");
    private static final String AUTOMATIC_HTTPS_SHARED_SECRET = "shared-secret-with-sufficient-entropy-1234";

    @Parameter
    private String serverImplementation;

    private HttpServer server;
    private File tempDir;
    private File logFile;
    private NodeInfo nodeInfo;
    private HttpServerConfig config;
    private HttpConfig httpConfig;
    private HttpsConfig httpsConfig;
    private ClientCertificate clientCertificate;
    private Set<ServerFeature> serverFeatures;
    private HttpServerInfo httpServerInfo;

    @BeforeAll
    public void setupSuite()
    {
        Logging logging = Logging.initialize();
        logging.setLevel("io.airlift.http.server", Level.WARN);
    }

    @BeforeEach
    public void setup()
            throws IOException
    {
        tempDir = createTempDirectory(getClass().getSimpleName()).toFile();
        logFile = new File(tempDir, "http-request.log");
        config = new HttpServerConfig()
                .setImplementation(serverImplementation)
                .setLogPath(logFile.getAbsolutePath());
        httpConfig = new HttpConfig()
                .setHttpPort(0);
        httpsConfig = new HttpsConfig()
                .setHttpsPort(0);
        clientCertificate = ClientCertificate.NONE;
        serverFeatures = ServerFeature.defaults();
        nodeInfo = new NodeInfo(new NodeConfig()
                .setEnvironment("test")
                .setNodeInternalAddress("localhost"));
        httpServerInfo = createHttpServerInfo();
    }

    @AfterEach
    public void teardown()
            throws Exception
    {
        closeAll((server != null) ? (AutoCloseable) server::stop : null,
                () -> closeChannels(httpServerInfo),
                () -> deleteRecursively(tempDir.toPath(), ALLOW_INSECURE));
    }

    @Test
    public void testConnectorDefaults()
    {
        assertThat(config.isHttpEnabled()).isTrue();
        assertThat(httpServerInfo.getHttpUri()).isNotNull();
        assertThat(httpServerInfo.getHttpExternalUri()).isNotNull();
        assertThat(httpServerInfo.getHttpChannel()).isNotNull();
        assertThat(httpServerInfo.getHttpUri().getScheme()).isEqualTo(httpServerInfo.getHttpExternalUri().getScheme());
        assertThat(httpServerInfo.getHttpUri().getPort()).isEqualTo(httpServerInfo.getHttpExternalUri().getPort());
        assertThat(httpServerInfo.getHttpUri().getScheme()).isEqualTo("http");

        assertThat(config.isHttpsEnabled()).isFalse();
        assertThat(httpServerInfo.getHttpsUri()).isNull();
        assertThat(httpServerInfo.getHttpsExternalUri()).isNull();
        assertThat(httpServerInfo.getHttpsChannel()).isNull();
    }

    @Test
    public void testHttpDisabled()
    {
        config.setHttpEnabled(false);
        httpServerInfo = createHttpServerInfo();

        assertThat(httpServerInfo.getHttpUri()).isNull();
        assertThat(httpServerInfo.getHttpExternalUri()).isNull();
        assertThat(httpServerInfo.getHttpChannel()).isNull();

        assertThat(httpServerInfo.getHttpsUri()).isNull();
        assertThat(httpServerInfo.getHttpsExternalUri()).isNull();
        assertThat(httpServerInfo.getHttpsChannel()).isNull();
    }

    @Test
    public void testHttpsEnabled()
    {
        config.setHttpsEnabled(true);
        httpServerInfo = createHttpServerInfo();

        assertThat(httpServerInfo.getHttpUri()).isNotNull();
        assertThat(httpServerInfo.getHttpExternalUri()).isNotNull();
        assertThat(httpServerInfo.getHttpChannel()).isNotNull();
        assertThat(httpServerInfo.getHttpUri().getScheme()).isEqualTo(httpServerInfo.getHttpExternalUri().getScheme());
        assertThat(httpServerInfo.getHttpUri().getPort()).isEqualTo(httpServerInfo.getHttpExternalUri().getPort());
        assertThat(httpServerInfo.getHttpUri().getScheme()).isEqualTo("http");

        assertThat(httpServerInfo.getHttpsUri()).isNotNull();
        assertThat(httpServerInfo.getHttpsExternalUri()).isNotNull();
        assertThat(httpServerInfo.getHttpsChannel()).isNotNull();
        assertThat(httpServerInfo.getHttpsUri().getScheme()).isEqualTo(httpServerInfo.getHttpsExternalUri().getScheme());
        assertThat(httpServerInfo.getHttpsUri().getPort()).isEqualTo(httpServerInfo.getHttpsExternalUri().getPort());
        assertThat(httpServerInfo.getHttpsUri().getScheme()).isEqualTo("https");

        assertThat(httpServerInfo.getHttpUri().getPort()).isNotEqualTo(httpServerInfo.getHttpsUri().getPort());
    }

    @Test
    public void testHttp()
            throws Exception
    {
        createServer();
        server.start();

        try (NettyHttpClient httpClient = new NettyHttpClient(new HttpClientConfig().setHttp2Enabled(false))) {
            StatusResponse response = httpClient.execute(prepareGet().setUri(httpServerInfo.getHttpUri()).build(), createStatusResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getHeader(X_PROTOCOL_HEADER)).hasValue("HTTP/1.1");
        }

        try (NettyHttpClient httpClient = new NettyHttpClient(new HttpClientConfig().setHttp2Enabled(true))) {
            StatusResponse response = httpClient.execute(prepareGet().setUri(httpServerInfo.getHttpUri()).build(), createStatusResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getHeader(X_PROTOCOL_HEADER)).hasValue("HTTP/2.0");
        }
    }

    @Test
    @Timeout(30)
    public void testHttp2MaxEventsPerSecond()
            throws Exception
    {
        config.setHttp2MaxEventsPerSecond(10);
        int resets = 50;
        CountDownLatch started = new CountDownLatch(resets + 1);
        CountDownLatch release = new CountDownLatch(1);
        createServer((_, _) -> {
            started.countDown();
            awaitUninterruptibly(release);
        });

        try (NettyHttpClient httpClient = new NettyHttpClient(new HttpClientConfig().setHttp2Enabled(true).setMaxConnectionsPerServer(1))) {
            Request request = prepareGet().setUri(httpServerInfo.getHttpUri()).build();
            HttpResponseFuture<StatusResponse> pending = httpClient.executeAsync(request, createStatusResponseHandler());
            List<HttpResponseFuture<StatusResponse>> futures = IntStream.range(0, resets)
                    .mapToObj(_ -> httpClient.executeAsync(request, createStatusResponseHandler()))
                    .collect(toImmutableList());
            assertThat(started.await(10, SECONDS)).isTrue();

            // the flood of resets closes the connection, failing the request that shares it
            for (HttpResponseFuture<StatusResponse> future : futures) {
                future.cancel(true);
            }
            assertThatThrownBy(() -> pending.get(10, SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(UncheckedIOException.class)
                    .hasMessageContaining("Failed communicating with server");
        }
        finally {
            release.countDown();
        }
    }

    @Test
    @Timeout(30)
    public void testVirtualThreadHandlersAboveMaxThreads()
            throws Exception
    {
        int requests = 20;
        config.setMaxThreads(10);
        serverFeatures = ServerFeature.builder().withVirtualThreads(true).build();
        CountDownLatch started = new CountDownLatch(requests);
        CountDownLatch release = new CountDownLatch(1);
        createAndStartServer((_, response) -> {
            started.countDown();
            awaitUninterruptibly(release);
            response.setStatus(200);
        });

        try (NettyHttpClient httpClient = new NettyHttpClient(new HttpClientConfig().setHttp2Enabled(true).setMaxConnectionsPerServer(1))) {
            List<HttpResponseFuture<StatusResponse>> futures = IntStream.range(0, requests)
                    .mapToObj(_ -> httpClient.executeAsync(prepareGet().setUri(httpServerInfo.getHttpUri()).build(), createStatusResponseHandler()))
                    .collect(toImmutableList());
            try {
                assertThat(started.await(10, SECONDS)).isTrue();
            }
            finally {
                release.countDown();
            }
            for (HttpResponseFuture<StatusResponse> future : futures) {
                assertThat(future.get(10, SECONDS).getStatusCode()).isEqualTo(200);
            }
        }
    }

    @Test
    public void testMaxResponseHeaderSize()
            throws Exception
    {
        DataSize maxResponseHeaderSize = DataSize.of(64, KILOBYTE);
        String largeHeaderValue = "x".repeat(32 * 1024);

        config.setMaxResponseHeaderSize(maxResponseHeaderSize);
        createAndStartServer((_, response) -> {
            response.setHeader("X-Large", largeHeaderValue);
            response.setStatus(200);
        });

        assertMaxResponseHeaderSize(maxResponseHeaderSize, largeHeaderValue, false);
        assertMaxResponseHeaderSize(maxResponseHeaderSize, largeHeaderValue, true);
    }

    private void assertMaxResponseHeaderSize(DataSize maxResponseHeaderSize, String largeHeaderValue, boolean http2Enabled)
    {
        HttpClientConfig clientConfig = new HttpClientConfig()
                .setHttp2Enabled(http2Enabled)
                .setMaxResponseHeaderSize(maxResponseHeaderSize);
        try (NettyHttpClient httpClient = new NettyHttpClient(clientConfig)) {
            StatusResponse response = httpClient.execute(prepareGet().setUri(httpServerInfo.getHttpUri()).build(), createStatusResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getHeader(HeaderName.of("X-Large"))).hasValue(largeHeaderValue);
        }
    }

    @Test
    public void testMaxResponseHeaderSizeExceeded()
            throws Exception
    {
        String largeHeaderValue = "x".repeat(2 * 1024);

        config.setMaxResponseHeaderSize(DataSize.of(1, KILOBYTE));
        createAndStartServer((_, response) -> {
            response.setHeader("X-Large", largeHeaderValue);
            response.setStatus(200);
        });

        Request request = prepareGet().setUri(httpServerInfo.getHttpUri()).build();

        assertMaxResponseHeaderSizeExceeded(request, false);
        assertMaxResponseHeaderSizeExceeded(request, true);
    }

    private void assertMaxResponseHeaderSizeExceeded(Request request, boolean http2Enabled)
    {
        HttpClientConfig clientConfig = new HttpClientConfig()
                .setHttp2Enabled(http2Enabled)
                .setMaxResponseHeaderSize(DataSize.of(64, KILOBYTE));
        try (NettyHttpClient httpClient = new NettyHttpClient(clientConfig)) {
            if (http2Enabled) {
                // The server aborts the response when the oversized headers exceed maxResponseHeaderSize.
                // Over HTTP/2 this surfaces as a stream reset, but the exact terminal cause the client
                // observes is timing-dependent (e.g. the RST_STREAM reason "cancel_stream_error" or a
                // bare EOF), so only assert that the request fails to communicate with the server.
                assertThatThrownBy(() -> httpClient.execute(request, createStatusResponseHandler()))
                        .isInstanceOf(UncheckedIOException.class)
                        .hasMessageContaining("Failed communicating with server");
            }
            else {
                StatusResponse response = httpClient.execute(request, createStatusResponseHandler());

                assertThat(response.getStatusCode()).isEqualTo(500);
                assertThat(response.getHeader(HeaderName.of("X-Large"))).isEmpty();
            }
        }
    }

    @Test
    public void testHttps()
            throws Exception
    {
        config.setHttpEnabled(false)
                .setHttpsEnabled(true);
        httpsConfig
                .setKeystorePath(getResource("test.keystore.with.two.passwords").getPath())
                .setKeystorePassword("airlift")
                .setKeyManagerPassword("airliftkey")
                .setAutomaticHttpsSharedSecret(AUTOMATIC_HTTPS_SHARED_SECRET);

        createAndStartServer();
        assertThat(server.getHttpConnectionStats()).isNull();
        assertThat(server.getHttpsConnectionStats()).isNotNull();

        HttpClientConfig http1ClientConfig = new HttpClientConfig()
                .setHttp2Enabled(false)
                .setTrustStorePath(getResource("test.truststore").getPath())
                .setTrustStorePassword("airlift")
                .setAutomaticHttpsSharedSecret(AUTOMATIC_HTTPS_SHARED_SECRET);

        try (NettyHttpClient httpClient = createHttpClient(http1ClientConfig)) {
            verifyHttps(httpClient, "localhost");
            verifyHttps(httpClient, "127-0-0-1.ip");
            verifyHttps(httpClient, "x--1.ip");
        }
    }

    private void verifyHttps(NettyHttpClient httpClient, String name)
    {
        URI uri = URI.create("https://%s:%s".formatted(name, httpServerInfo.getHttpsUri().getPort()));
        StatusResponse response = httpClient.execute(prepareGet().setUri(uri).build(), createStatusResponseHandler());

        assertThat(response.getStatusCode()).isEqualTo(200);
        assertThat(response.getHeader(X_PROTOCOL_HEADER)).hasValue("HTTP/1.1");
    }

    @Test
    public void testFilter()
            throws Exception
    {
        createServer();
        server.start();

        try (NettyHttpClient client = new NettyHttpClient()) {
            StatusResponse response = client.execute(prepareGet().setUri(httpServerInfo.getHttpUri().resolve("/filter")).build(), createStatusResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(402);
        }
    }

    @Test
    public void testForwardedAccepted()
            throws Exception
    {
        config.setProcessForwarded(ACCEPT);
        ForwardedHandler handler = new ForwardedHandler();
        createServer(handler);
        server.start();

        assertForward(handler, Optional.of("unknown"), Optional.empty(), Optional.empty());
        assertForward(handler, Optional.of("https"), Optional.empty(), Optional.empty());

        assertForward(handler, Optional.empty(), Optional.of("example.com:1234"), Optional.empty());

        assertForward(handler, Optional.empty(), Optional.empty(), Optional.of("remote.example.com"));

        assertForward(handler, Optional.of("unknown"), Optional.of("example.com:1234"), Optional.of("remote.example.com"));
        assertForward(handler, Optional.of("https"), Optional.of("example.com:1234"), Optional.of("remote.example.com"));
    }

    @Test
    public void testForwardedRejecting()
            throws Exception
    {
        config.setProcessForwarded(REJECT);
        ForwardedHandler handler = new ForwardedHandler();
        createServer(handler);
        server.start();

        HttpUriBuilder uriBuilder = HttpUriBuilder.uriBuilderFrom(httpServerInfo.getHttpUri()).replacePath("/some/path");
        try (HttpClient client = new NettyHttpClient()) {
            Builder builder = prepareGet()
                    .setHeader(X_FORWARDED_PROTO, "https")
                    .setUri(uriBuilder.build());
            StringResponse response = client.execute(builder.build(), createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(406);

            response = client.execute(prepareGet().setHeader(FORWARDED, "for=10.0.0.1;proto=https").setUri(uriBuilder.build()).build(), createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(406);
        }
    }

    @Test
    public void testForwardedDropped()
            throws Exception
    {
        config.setProcessForwarded(IGNORE);
        ForwardedHandler handler = new ForwardedHandler();
        createServer(handler);
        server.start();

        HttpUriBuilder uriBuilder = HttpUriBuilder.uriBuilderFrom(httpServerInfo.getHttpUri()).replacePath("/some/path");
        try (HttpClient client = new NettyHttpClient()) {
            Builder builder = prepareGet()
                    .setHeader(X_FORWARDED_PROTO, "https")
                    .setHeader(FORWARDED, "for=10.0.0.1;proto=https")
                    .setUri(uriBuilder.build());
            StringResponse response = client.execute(builder.build(), createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(200);
        }

        assertThat(handler.getIsSecure()).isEqualTo(false);
        assertThat(handler.getForwardedHeader()).isNull();
    }

    private void assertForward(ForwardedHandler handler, Optional<String> proto, Optional<String> host, Optional<String> remoteHost)
    {
        handler.reset();

        HttpUriBuilder uriBuilder = HttpUriBuilder.uriBuilderFrom(httpServerInfo.getHttpUri()).replacePath("/some/path");
        try (HttpClient client = new NettyHttpClient()) {
            Builder builder = prepareGet()
                    .setUri(uriBuilder.build());
            proto.ifPresent(value -> builder.addHeader(X_FORWARDED_PROTO, value));
            host.ifPresent(value -> builder.addHeader(X_FORWARDED_HOST, value));
            remoteHost.ifPresent(value -> builder.addHeader(X_FORWARDED_FOR, value));
            StringResponse response = client.execute(builder.build(), createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(200);
        }

        proto.ifPresent(uriBuilder::scheme);
        host.map(HostAndPort::fromString).ifPresent(uriBuilder::hostAndPort);
        URI forwardedUri = uriBuilder.build();
        assertThat(handler.getRequestUrl()).isEqualTo(forwardedUri.toString());
        assertThat(handler.getScheme()).isEqualTo(forwardedUri.getScheme());
        assertThat(handler.getIsSecure()).isEqualTo((Boolean) forwardedUri.getScheme().equals("https"));

        remoteHost.ifPresent(value -> assertThat(handler.getRemoteAddress()).isEqualTo(value));
    }

    @Test
    public void testClientCertificateJava()
            throws Exception
    {
        config.setHttpEnabled(false)
                .setHttpsEnabled(true);
        httpsConfig.setKeystorePath(getResource("clientcert-java/server.keystore").getPath())
                .setKeystorePassword("airlift")
                .setAutomaticHttpsSharedSecret(AUTOMATIC_HTTPS_SHARED_SECRET);
        clientCertificate = ClientCertificate.REQUIRED;

        createAndStartServer(createCertTestHandler());

        HttpClientConfig clientConfig = new HttpClientConfig()
                .setKeyStorePath(getResource("clientcert-java/client.keystore").getPath())
                .setKeyStorePassword("airlift")
                .setTrustStorePath(getResource("clientcert-java/client.truststore").getPath())
                .setTrustStorePassword("airlift")
                .setAutomaticHttpsSharedSecret(AUTOMATIC_HTTPS_SHARED_SECRET);

        assertClientCertificateRequest(clientConfig, "localhost");
        assertClientCertificateRequest(clientConfig, "127-0-0-1.ip");
        assertClientCertificateRequest(clientConfig, "x--1.ip");
    }

    @Test
    public void testClientCertificatePem()
            throws Exception
    {
        config.setHttpEnabled(false)
                .setHttpsEnabled(true);
        httpsConfig
                .setKeystorePath(getResource("clientcert-pem/server.pem").getPath())
                .setKeystorePassword("airlift")
                .setTrustStorePath(getResource("clientcert-pem/ca.crt").getPath());
        clientCertificate = ClientCertificate.REQUIRED;

        createAndStartServer(createCertTestHandler());

        HttpClientConfig clientConfig = new HttpClientConfig()
                .setKeyStorePath(getResource("clientcert-pem/client.pem").getPath())
                .setKeyStorePassword("airlift")
                .setTrustStorePath(getResource("clientcert-pem/ca.crt").getPath());

        assertClientCertificateRequest(clientConfig, "localhost");
    }

    private void assertClientCertificateRequest(HttpClientConfig clientConfig, String name)
    {
        try (NettyHttpClient httpClient = createHttpClient(clientConfig)) {
            URI uri = URI.create("https://%s:%s".formatted(name, httpServerInfo.getHttpsUri().getPort()));
            StringResponse response = httpClient.execute(prepareGet().setUri(uri).build(), createStringResponseHandler());

            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getBody()).isEqualTo("CN=testing,OU=Client,O=Airlift,L=Palo Alto,ST=CA,C=US");
        }
    }

    private static HttpHandler createCertTestHandler()
    {
        return (request, response) -> {
            X509Certificate[] certs = request.getClientCertificates();
            if ((certs == null) || (certs.length == 0)) {
                throw new RuntimeException("No client certificate");
            }
            if (certs.length > 1) {
                throw new RuntimeException("Received multiple client certificates");
            }
            X509Certificate cert = certs[0];
            response.getWriter().write(cert.getSubjectX500Principal().getName());
            response.setStatus(200);
        };
    }

    @Test
    public void testShowStackTraceEnabled()
            throws Exception
    {
        config.setShowStackTrace(true);
        createServer(new ErrorHandler());
        server.start();

        try (HttpClient client = new NettyHttpClient()) {
            StringResponse response = client.execute(prepareGet().setUri(httpServerInfo.getHttpUri()).build(), createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(500);
            assertThat(response.getBody()).contains("test error", "ErrorHandler.java");
        }
    }

    @Test
    public void testExceptionDetailsHiddenByDefault()
            throws Exception
    {
        createServer(new ErrorHandler());
        server.start();

        try (HttpClient client = new NettyHttpClient()) {
            StringResponse response = client.execute(prepareGet().setUri(httpServerInfo.getHttpUri()).build(), createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(500);
            assertThat(response.getBody()).contains("Server Error").doesNotContain("RuntimeException", "test error", "ErrorHandler.java");
        }
    }

    @Test
    public void testSendErrorMessageShownByDefault()
            throws Exception
    {
        createAndStartServer((_, response) -> response.sendError(400, "message for the client"));

        try (HttpClient client = new NettyHttpClient()) {
            StringResponse response = client.execute(prepareGet().setUri(httpServerInfo.getHttpUri()).build(), createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(400);
            assertThat(response.getBody()).contains("message for the client");
        }
    }

    @Test
    public void testRequestLogging()
            throws Exception
    {
        config.setLogQueueSize(1);
        config.setLogImmediateFlush(true);
        config.setShowStackTrace(false);

        createServer(new ErrorHandler());
        server.start();

        int bodyLength;
        try (HttpClient client = new NettyHttpClient()) {
            StringResponse response = client.execute(prepareGet().setUri(httpServerInfo.getHttpUri()).build(), createStringResponseHandler());
            assertThat(response.getStatusCode()).isEqualTo(500);
            bodyLength = response.getBody().length();
        }

        assertThat(logFile).exists();
        // 339 is the size of the error body without the exception message and stack trace
        assertThat(logFile)
                .content()
                .hasLineCount(1)
                .matches(".*\t127.0.0.1\tGET\t/\tnull\tnull\t500\t0\t" + bodyLength + "\t\\d+\tHTTP/1.1\t\\d+\t\\d+\\s+");
    }

    @Test
    @Timeout(30)
    public void testStop()
            throws Exception
    {
        DummyHandler handler = new DummyHandler();
        createAndStartServer(handler);

        try (HttpClient client = new NettyHttpClient()) {
            URI uri = URI.create(httpServerInfo.getHttpUri().toASCIIString() + "/?sleep=50000");
            Request request = prepareGet().setUri(uri).build();
            HttpResponseFuture<?> future = client.executeAsync(request, createStatusResponseHandler());

            // wait until the handler starts processing the request
            handler.getSleeping().get(1, SECONDS);

            // stop server while the request is still active
            server.stop();

            // wait until the server is stopped
            server.join();

            // request should fail rather than sleeping the full duration
            assertThatThrownBy(() -> future.get(5, SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(UncheckedIOException.class)
                    .hasMessageContaining("Failed communicating with server");
        }
    }

    @Test
    public void testInsufficientThreadsHttp()
    {
        config.setMaxThreads(1);

        assertThatThrownBy(this::createAndStartServer)
                .hasMessageStartingWith("Insufficient configured threads: ");
    }

    @Test
    public void testInsufficientThreadsHttps()
    {
        config.setHttpEnabled(false)
                .setHttpsEnabled(true)
                .setMaxThreads(1);
        httpsConfig
                .setKeystorePath(getResource("test.keystore").getPath())
                .setKeystorePassword("airlift");

        assertThatThrownBy(this::createAndStartServer)
                .hasMessageStartingWith("Insufficient configured threads: ");
    }

    @Test
    public void testInsufficientPasswordToAccessKeystore()
    {
        config.setHttpEnabled(false)
                .setHttpsEnabled(true);
        httpsConfig
                .setKeystorePath(getResource("test.keystore.with.two.passwords").getPath())
                .setKeystorePassword("airlift");

        assertThatThrownBy(this::createAndStartServer)
                .hasRootCauseInstanceOf(UnrecoverableKeyException.class)
                .hasRootCauseMessage("Cannot recover key");
    }

    @Test
    public void testHttpsDaysUntilCertificateExpiration()
            throws Exception
    {
        config.setHttpEnabled(false)
                .setHttpsEnabled(true);
        httpsConfig
                .setKeystorePath(new File(getResource("test.keystore").toURI()).getAbsolutePath())
                .setKeystorePassword("airlift");

        createAndStartServer();

        // todo this should be positive but the certificate is expired
        assertThat(server.getDaysUntilCertificateExpiration()).isLessThan(0);
    }

    @Test
    public void testNoHttpsDaysUntilCertificateExpiration()
            throws Exception
    {
        config.setHttpEnabled(true);

        createAndStartServer();

        assertThat(server.getDaysUntilCertificateExpiration()).isNull();
    }

    @Test
    public void testInjectedSslContextDaysUntilCertificateExpiration()
            throws Exception
    {
        assumeTrue("netty".equals(serverImplementation));
        config.setImplementation("netty")
                .setHttpEnabled(false)
                .setHttpsEnabled(true);
        httpServerInfo = createHttpServerInfo();

        SslContext sslContext = createNettySslContextFromTestKeystore();
        Injector injector = Guice.createInjector(binder -> binder.bind(SslContext.class).toInstance(sslContext));
        createServer(new DummyHandler(), Optional.of(injector));

        assertThat(server.getDaysUntilCertificateExpiration()).isNull();
    }

    @Test
    public void testKeystoreReloading()
            throws Exception
    {
        try (TempFile tempFile = new TempFile()) {
            appendCertificate(tempFile.file(), "certificate-1");
            config.setHttpsEnabled(true)
                    .setHttpEnabled(false);
            httpsConfig
                    .setSslContextRefreshTime(new Duration(5, SECONDS))
                    .setKeystorePath(tempFile.file().getAbsolutePath())
                    .setKeystorePassword("airlift");
            createAndStartServer();
            assertEventually(() -> assertThat(server.getCertificates()).hasSize(1));
            appendCertificate(tempFile.file(), "certificate-2");
            assertEventually(() -> assertThat(server.getCertificates()).hasSize(2));
        }
    }

    @Test
    public void testBcfksKeystore()
            throws Exception
    {
        Security.addProvider(new BouncyCastleProvider());
        try (TempFile tempFile = new TempFile()) {
            convertJksToBcfks(getResource("test.keystore"), "airlift", tempFile.file());

            config.setHttpsEnabled(true)
                    .setHttpEnabled(false);
            httpsConfig
                    .setKeystorePath(tempFile.file().getAbsolutePath())
                    .setKeystorePassword("airlift")
                    .setKeystoreType("BCFKS");
            createAndStartServer();

            assertThat(server.getCertificates()).hasSize(1);
        }
    }

    @Test
    public void testBcfksTrustStore()
            throws Exception
    {
        Security.addProvider(new BouncyCastleProvider());
        try (TempFile tempFile = new TempFile()) {
            convertJksToBcfks(getResource("clientcert-java/client.truststore"), "airlift", tempFile.file());

            config.setHttpEnabled(false)
                    .setHttpsEnabled(true);
            httpsConfig.setKeystorePath(getResource("clientcert-java/server.keystore").getPath())
                    .setKeystorePassword("airlift")
                    .setTrustStorePath(tempFile.file().getAbsolutePath())
                    .setTrustStorePassword("airlift")
                    .setTrustStoreType("BCFKS")
                    .setAutomaticHttpsSharedSecret(AUTOMATIC_HTTPS_SHARED_SECRET);
            clientCertificate = ClientCertificate.REQUIRED;

            createAndStartServer(createCertTestHandler());

            HttpClientConfig clientConfig = new HttpClientConfig()
                    .setKeyStorePath(getResource("clientcert-java/client.keystore").getPath())
                    .setKeyStorePassword("airlift")
                    .setTrustStorePath(getResource("clientcert-java/client.truststore").getPath())
                    .setTrustStorePassword("airlift")
                    .setAutomaticHttpsSharedSecret(AUTOMATIC_HTTPS_SHARED_SECRET);

            assertClientCertificateRequest(clientConfig, "localhost");
        }
    }

    private static void convertJksToBcfks(URL jksResource, String password, File outputFile)
            throws Exception
    {
        KeyStore jksKeyStore = KeyStore.getInstance("JKS");
        char[] passwordChars = password.toCharArray();
        try (InputStream inputStream = jksResource.openStream()) {
            jksKeyStore.load(inputStream, passwordChars);
        }

        KeyStore bcfksKeyStore = KeyStore.getInstance("BCFKS", "BC");
        bcfksKeyStore.load(null, passwordChars);
        for (String alias : list(jksKeyStore.aliases())) {
            if (jksKeyStore.isKeyEntry(alias)) {
                bcfksKeyStore.setKeyEntry(alias, jksKeyStore.getKey(alias, passwordChars), passwordChars, jksKeyStore.getCertificateChain(alias));
            }
            else {
                bcfksKeyStore.setCertificateEntry(alias, jksKeyStore.getCertificate(alias));
            }
        }
        try (OutputStream outputStream = new FileOutputStream(outputFile)) {
            bcfksKeyStore.store(outputStream, passwordChars);
        }
    }

    private NettyHttpClient createHttpClient(HttpClientConfig config)
    {
        return new NettyHttpClient("test", config, ImmutableList.of(), Optional.of(nodeInfo.getEnvironment()), Optional.empty());
    }

    private void createAndStartServer()
            throws Exception
    {
        createAndStartServer(new DummyHandler());
    }

    private void createAndStartServer(HttpHandler handler)
            throws Exception
    {
        httpServerInfo = createHttpServerInfo();
        createServer(handler);
        server.start();
    }

    private void createServer()
    {
        createServer(new DummyHandler());
    }

    private void createServer(HttpHandler handler)
    {
        createServer(handler, Optional.empty());
    }

    private void createServer(HttpHandler handler, Optional<Injector> injector)
    {
        try {
            server = new HttpServer(
                    "test",
                    httpServerInfo,
                    nodeInfo,
                    config,
                    optionalHttpConfig(),
                    optionalHttpsConfig(),
                    Optional.of(handler),
                    ImmutableSet.of(new DummyFilter()),
                    ImmutableSet.of(),
                    serverFeatures,
                    clientCertificate,
                    Optional.of(new TestingMBeanServer()),
                    Optional.empty(),
                    injector,
                    Optional.empty());
            server.start();
        }
        catch (Exception e) {
            throwIfUnchecked(e);
            throw new RuntimeException(e);
        }
    }

    private HttpServerInfo createHttpServerInfo()
    {
        return new HttpServerInfo(config, optionalHttpConfig(), optionalHttpsConfig(), nodeInfo);
    }

    private Optional<HttpConfig> optionalHttpConfig()
    {
        return config.isHttpEnabled() ? Optional.of(this.httpConfig) : Optional.empty();
    }

    private Optional<HttpsConfig> optionalHttpsConfig()
    {
        return config.isHttpsEnabled() ? Optional.of(this.httpsConfig) : Optional.empty();
    }

    private static SslContext createNettySslContextFromTestKeystore()
            throws Exception
    {
        KeyStore keyStore = KeyStore.getInstance("JKS");
        char[] password = "airlift".toCharArray();
        try (InputStream inputStream = getResource("test.keystore").openStream()) {
            keyStore.load(inputStream, password);
        }

        KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, password);
        return SslContextBuilder.forServer(keyManagerFactory).build();
    }

    private static void appendCertificate(File keyStoreFile, String alias)
            throws Exception
    {
        KeyStore keyStore = KeyStore.getInstance("JKS");
        char[] password = "airlift".toCharArray();
        try (InputStream inStream = new FileInputStream(keyStoreFile)) {
            keyStore.load(inStream, password);
        }
        catch (EOFException ignored) { // reading an empty file produces EOFException
            keyStore.load(null, password);
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        PrivateKey privateKey = keyPair.getPrivate();

        X500Principal issuer = new X500Principal("CN=Airlift Test, OU=Airlift, O=Airlift, L=Palo Alto, ST=CA, C=US");
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                issuer,
                BigInteger.valueOf(System.currentTimeMillis()),
                Date.from(Instant.now()),
                Date.from(Instant.now().plus(365, ChronoUnit.DAYS)),
                issuer,
                keyPair.getPublic());
        ContentSigner signer = new JcaContentSignerBuilder("SHA256WithRSA").build(privateKey);
        X509CertificateHolder certHolder = builder.build(signer);
        Certificate cert = new JcaX509CertificateConverter().getCertificate(certHolder);

        keyStore.setKeyEntry(alias, privateKey, password, new Certificate[] {cert});
        try (OutputStream outStream = new FileOutputStream(keyStoreFile)) {
            keyStore.store(outStream, password);
        }
    }

    private static void assertEventually(Runnable assertion)
    {
        long start = System.nanoTime();
        Duration timeout = new Duration(30, SECONDS);
        while (!Thread.currentThread().isInterrupted()) {
            try {
                assertion.run();
                return;
            }
            catch (Exception | AssertionError e) {
                if (Duration.nanosSince(start).compareTo(timeout) > 0) {
                    throw e;
                }
            }
            try {
                //noinspection BusyWait
                Thread.sleep(50);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
        }
    }
}
