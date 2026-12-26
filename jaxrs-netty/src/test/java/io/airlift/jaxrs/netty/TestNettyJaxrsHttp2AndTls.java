package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpsConfig;
import io.airlift.http.server.netty.NettyHttpServer;
import io.airlift.jaxrs.NonBlocking;
import io.airlift.jaxrs.RequestCancellation;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolConfig.Protocol;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.StreamingOutput;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.Socket;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Version;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestNettyJaxrsHttp2AndTls
{
    private static final int MAX_BODY_BYTES = 4096;

    private NettyHttpServer server;
    private HttpClient tlsClient;
    private final CountDownLatch producerStarted = new CountDownLatch(1);
    private final CountDownLatch producerCancelled = new CountDownLatch(1);
    private final AtomicBoolean producerStopped = new AtomicBoolean();

    public record PingDto(String id, String mode) {}

    @Path("/v1/ping")
    public static class PingResource
    {
        private final CountDownLatch producerStarted;
        private final CountDownLatch producerCancelled;
        private final AtomicBoolean producerStopped;

        PingResource(CountDownLatch producerStarted, CountDownLatch producerCancelled, AtomicBoolean producerStopped)
        {
            this.producerStarted = producerStarted;
            this.producerCancelled = producerCancelled;
            this.producerStopped = producerStopped;
        }

        @GET
        @Path("/{id}")
        @NonBlocking
        @Produces(MediaType.APPLICATION_JSON)
        public PingDto ping(@PathParam("id") String id)
        {
            return new PingDto(id, "fast-path");
        }

        @POST
        @Path("/echo")
        @Consumes(MediaType.TEXT_PLAIN)
        @Produces(MediaType.TEXT_PLAIN)
        public String echoPost(String body)
        {
            return "post:" + body;
        }

        @PUT
        @Path("/echo")
        @Consumes(MediaType.TEXT_PLAIN)
        @Produces(MediaType.TEXT_PLAIN)
        public String echoPut(String body)
        {
            return "put:" + body;
        }

        @GET
        @Path("/stream-large")
        @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public StreamingOutput streamLarge()
        {
            byte[] block = "0123456789abcdef".repeat(1024).getBytes(StandardCharsets.US_ASCII); // 16 KiB
            return output -> {
                for (int i = 0; i < 128; i++) { // 2 MiB total
                    output.write(block);
                }
                output.flush();
            };
        }

        @GET
        @Path("/stream-throw")
        @Produces(MediaType.TEXT_PLAIN)
        public StreamingOutput streamThrow()
        {
            return output -> {
                output.write("partial-h2".getBytes(StandardCharsets.UTF_8));
                output.flush();
                throw new IOException("boom after h2 flush");
            };
        }

        @GET
        @Path("/stream-infinite")
        @Produces(MediaType.TEXT_PLAIN)
        public StreamingOutput streamInfinite(@Context RequestCancellation cancellation)
        {
            AtomicBoolean cancelled = new AtomicBoolean();
            cancellation.onCancel(() -> {
                cancelled.set(true);
                producerCancelled.countDown();
            });
            return output -> {
                byte[] chunk = "tick\n".repeat(256).getBytes(StandardCharsets.US_ASCII);
                producerStarted.countDown();
                try {
                    while (!cancelled.get()) {
                        output.write(chunk);
                        output.flush();
                        Thread.sleep(10);
                    }
                }
                catch (IOException | InterruptedException ignored) {
                    if (ignored instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                }
                finally {
                    producerStopped.set(true);
                }
            };
        }
    }

    @BeforeAll
    void setUp()
            throws Exception
    {
        KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        KeyPair keyPair = keyGen.generateKeyPair();
        X509Certificate cert = generateSelfSignedCert(keyPair);
        SslContext serverSslContext = buildServerSslContext(
                keyPair.getPrivate(),
                new X509Certificate[] {cert},
                true,
                true);

        JaxrsRouter router = JaxrsRouter.fromComponents(
                JsonMapper.builder().build(),
                List.of(new PingResource(producerStarted, producerCancelled, producerStopped)));
        this.server = new NettyHttpServer(
                new HttpServerConfig()
                        .setHttpEnabled(true)
                        .setHttpsEnabled(true)
                        .setMaxRequestBodySize(DataSize.ofBytes(MAX_BODY_BYTES)),
                Optional.of(new HttpConfig().setHttpPort(0)),
                Optional.of(new HttpsConfig().setHttpsPort(0)),
                HttpServer.ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "test",
                Optional.of(config -> new NettyJaxrsHandler(router, config)),
                Optional.of(serverSslContext),
                List.of(),
                Optional.empty());
        this.server.start();

        SSLContext clientSsl = SSLContext.getInstance("TLS");
        clientSsl.init(null, new TrustManager[] {trustAllManager()}, new SecureRandom());
        this.tlsClient = HttpClient.newBuilder()
                .sslContext(clientSsl)
                .version(Version.HTTP_2)
                .build();
    }

    @AfterAll
    void tearDown()
    {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void testCleartextHttp2Upgrade()
            throws Exception
    {
        HttpResponse<String> h2cResponse = tlsClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/ping/h2c"))
                        .version(Version.HTTP_2)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(h2cResponse.statusCode()).isEqualTo(200);
        assertThat(h2cResponse.version()).isEqualTo(Version.HTTP_2);
        assertThat(h2cResponse.body()).isEqualTo("{\"id\":\"h2c\",\"mode\":\"fast-path\"}");
    }

    @Test
    void testHttpsHttp2WithAlpnAndBoringSsl()
            throws Exception
    {
        assumeTrue(OpenSsl.isAvailable(), "OpenSSL native library unavailable");

        HttpResponse<String> h2Response = tlsClient.send(
                HttpRequest.newBuilder(server.getHttpsUri().resolve("/v1/ping/tls"))
                        .version(Version.HTTP_2)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(h2Response.statusCode()).isEqualTo(200);
        assertThat(h2Response.version()).isEqualTo(Version.HTTP_2);
        assertThat(h2Response.body()).isEqualTo("{\"id\":\"tls\",\"mode\":\"fast-path\"}");
    }

    @Test
    void testHttp2PostAndPutBodies()
            throws Exception
    {
        HttpResponse<String> post = tlsClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/ping/echo"))
                        .version(Version.HTTP_2)
                        .header("Content-Type", MediaType.TEXT_PLAIN)
                        .POST(HttpRequest.BodyPublishers.ofString("hello-h2"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(post.statusCode()).isEqualTo(200);
        assertThat(post.version()).isEqualTo(Version.HTTP_2);
        assertThat(post.body()).isEqualTo("post:hello-h2");

        HttpResponse<String> put = tlsClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/ping/echo"))
                        .version(Version.HTTP_2)
                        .header("Content-Type", MediaType.TEXT_PLAIN)
                        .PUT(HttpRequest.BodyPublishers.ofString("updated-h2"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(put.statusCode()).isEqualTo(200);
        assertThat(put.version()).isEqualTo(Version.HTTP_2);
        assertThat(put.body()).isEqualTo("put:updated-h2");
    }

    @Test
    void testHttp2OversizedBodyReturns413()
            throws Exception
    {
        String oversized = "x".repeat(MAX_BODY_BYTES * 2);
        HttpResponse<String> response = tlsClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/ping/echo"))
                        .version(Version.HTTP_2)
                        .header("Content-Type", MediaType.TEXT_PLAIN)
                        .POST(HttpRequest.BodyPublishers.ofString(oversized))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.version()).isEqualTo(Version.HTTP_2);
    }

    @Test
    @Timeout(20)
    void testHttp2LargeFlowControlledStreamingResponse()
            throws Exception
    {
        HttpResponse<byte[]> response = tlsClient.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/ping/stream-large"))
                        .version(Version.HTTP_2)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.version()).isEqualTo(Version.HTTP_2);
        assertThat(response.body()).hasSize(2 * 1024 * 1024);
    }

    @Test
    @Timeout(15)
    void testHttp2StreamingOutputThrowAfterFlushFailsClient()
    {
        HttpRequest request = HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/ping/stream-throw"))
                .version(Version.HTTP_2)
                .GET()
                .build();
        assertThatThrownBy(() -> tlsClient.send(request, HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);
    }

    @Test
    @Timeout(15)
    void testHttp2StreamResetCancelsProducer()
            throws Exception
    {
        HttpRequest request = HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/ping/stream-infinite"))
                .version(Version.HTTP_2)
                .GET()
                .build();
        CompletableFuture<HttpResponse<InputStream>> responseFuture = tlsClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> response = responseFuture.get(5, TimeUnit.SECONDS);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.version()).isEqualTo(Version.HTTP_2);
        assertThat(producerStarted.await(5, TimeUnit.SECONDS)).isTrue();
        // Close stream triggers HTTP/2 RST_STREAM
        response.body().close();
        assertThat(producerCancelled.await(5, TimeUnit.SECONDS)).isTrue();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!producerStopped.get() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(producerStopped.get()).isTrue();
    }

    @Path("/v1/slow")
    public static class SlowResource
    {
        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public String slow()
                throws InterruptedException
        {
            Thread.sleep(900);
            return "completed";
        }
    }

    @Test
    @Timeout(15)
    void testIdleTimeoutClosesIdleConnectionButNotActiveSlowHandler()
            throws Exception
    {
        JaxrsRouter slowRouter = JaxrsRouter.fromComponents(JsonMapper.builder().build(), List.of(new SlowResource()));
        NettyHttpServer idleServer = new NettyHttpServer(
                new HttpServerConfig()
                        .setHttpEnabled(true)
                        .setNetworkMaxIdleTime(new Duration(500, TimeUnit.MILLISECONDS)),
                Optional.of(new HttpConfig().setHttpPort(0)),
                Optional.empty(),
                HttpServer.ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "idle-test",
                Optional.of(config -> new NettyJaxrsHandler(slowRouter, config)),
                Optional.empty(),
                List.of(),
                Optional.empty());
        idleServer.start();
        try {
            // Active request lasting longer than max-idle-time (900ms > 500ms) must succeed
            HttpResponse<String> slowResponse = tlsClient.send(
                    HttpRequest.newBuilder(idleServer.getHttpUri().resolve("/v1/slow"))
                            .version(Version.HTTP_1_1)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(slowResponse.statusCode()).isEqualTo(200);
            assertThat(slowResponse.body()).isEqualTo("completed");

            // Idle connection with no in-flight request must be closed after max-idle-time
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), idleServer.getHttpUri().getPort())) {
                socket.setSoTimeout(3000);
                OutputStream out = socket.getOutputStream();
                out.write("GET /v1/slow HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                // Wait for the full response on the keep-alive socket
                byte[] buf = new byte[1024];
                int n = socket.getInputStream().read(buf);
                assertThat(n).isPositive();
                String first = new String(buf, 0, n, StandardCharsets.US_ASCII);
                if (!first.contains("completed")) {
                    int n2 = socket.getInputStream().read(buf);
                    assertThat(n2).isPositive();
                }
                // Now stay completely idle until server closes the socket
                assertThat(socket.getInputStream().read()).isEqualTo(-1);
            }
        }
        finally {
            idleServer.stop();
        }
    }

    private static SslContext buildServerSslContext(PrivateKey privateKey, X509Certificate[] certChain, boolean http2Enabled, boolean preferOpenSsl)
            throws Exception
    {
        SslProvider provider = (preferOpenSsl && OpenSsl.isAvailable()) ? SslProvider.OPENSSL : SslProvider.JDK;
        SslContextBuilder builder = SslContextBuilder.forServer(privateKey, certChain)
                .sslProvider(provider)
                .ciphers(null, SupportedCipherSuiteFilter.INSTANCE);
        if (http2Enabled) {
            builder.applicationProtocolConfig(new ApplicationProtocolConfig(
                    Protocol.ALPN,
                    SelectorFailureBehavior.NO_ADVERTISE,
                    SelectedListenerFailureBehavior.ACCEPT,
                    ApplicationProtocolNames.HTTP_2,
                    ApplicationProtocolNames.HTTP_1_1));
        }
        return builder.build();
    }

    private static X509Certificate generateSelfSignedCert(KeyPair keyPair)
            throws Exception
    {
        Instant now = Instant.now();
        X500Name subject = new X500Name("CN=localhost");
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                subject,
                BigInteger.valueOf(now.toEpochMilli()),
                Date.from(now.minus(1, ChronoUnit.HOURS)),
                Date.from(now.plus(1, ChronoUnit.DAYS)),
                subject,
                keyPair.getPublic());
        builder.addExtension(
                Extension.subjectAlternativeName,
                false,
                new GeneralNames(new GeneralName[] {
                        new GeneralName(GeneralName.iPAddress, "127.0.0.1"),
                        new GeneralName(GeneralName.dNSName, "localhost"),
                }));
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(keyPair.getPrivate());
        X509CertificateHolder holder = builder.build(signer);
        return new JcaX509CertificateConverter().getCertificate(holder);
    }

    private static X509TrustManager trustAllManager()
    {
        return new X509TrustManager()
        {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public X509Certificate[] getAcceptedIssuers()
            {
                return new X509Certificate[0];
            }
        };
    }
}
