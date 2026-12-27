package io.airlift.jaxrs.netty;

import io.airlift.http.server.HttpConfig;
import io.airlift.http.server.HttpHandler;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerConfig;
import io.airlift.http.server.HttpServerConfig.ProcessForwardedMode;
import io.airlift.http.server.HttpsConfig;
import io.airlift.http.server.netty.ForwardedHeaders;
import io.airlift.http.server.netty.NettyHttpServer;
import io.airlift.jaxrs.NonBlocking;
import io.airlift.jaxrs.RequestCancellation;
import io.airlift.jaxrs.netty.routing.JaxrsRouter;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaders;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.core.UriInfo;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.Socket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestNettyHttpEdgeCases
{
    public record PayloadDto(String value) {}

    @Path("/v1")
    public static class EdgeCaseResource
    {
        private final CountDownLatch streamRelease;
        private final CountDownLatch cancelStarted;
        private final CountDownLatch cancelObserved;
        private final AtomicBoolean completedCancelFlag;

        EdgeCaseResource(
                CountDownLatch streamRelease,
                CountDownLatch cancelStarted,
                CountDownLatch cancelObserved,
                AtomicBoolean completedCancelFlag)
        {
            this.streamRelease = streamRelease;
            this.cancelStarted = cancelStarted;
            this.cancelObserved = cancelObserved;
            this.completedCancelFlag = completedCancelFlag;
        }

        @GET
        @Path("/no-produces")
        public PayloadDto noProduces()
        {
            return new PayloadDto("ok");
        }

        @POST
        @Path("/upload")
        @Consumes(MediaType.TEXT_PLAIN)
        @Produces(MediaType.TEXT_PLAIN)
        public String upload(String body)
        {
            return "len:" + body.length();
        }

        @GET
        @Path("/files/{path: .*}")
        @Produces(MediaType.TEXT_PLAIN)
        public String files(@PathParam("path") String path)
        {
            return "file:" + path;
        }

        @GET
        @Path("/stream")
        @Produces("text/event-stream")
        public StreamingOutput stream()
        {
            return output -> {
                output.write("data: first\n\n".getBytes(StandardCharsets.UTF_8));
                output.flush();
                try {
                    streamRelease.await(15, TimeUnit.SECONDS);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                output.write("data: second\n\n".getBytes(StandardCharsets.UTF_8));
                output.flush();
            };
        }

        @GET
        @Path("/cancel-wait")
        @Produces(MediaType.TEXT_PLAIN)
        public String cancelWait(@Context RequestCancellation cancellation)
                throws InterruptedException
        {
            cancellation.onCancel(cancelObserved::countDown);
            cancelStarted.countDown();
            cancelObserved.await(5, TimeUnit.SECONDS);
            return "done";
        }

        @GET
        @Path("/cancel-normal")
        @Produces(MediaType.TEXT_PLAIN)
        public String cancelNormal(@Context RequestCancellation cancellation)
        {
            cancellation.onCancel(() -> completedCancelFlag.set(true));
            return "ok";
        }
    }

    private CountDownLatch streamRelease;
    private CountDownLatch cancelStarted;
    private CountDownLatch cancelObserved;
    private AtomicBoolean completedCancelFlag;
    private NettyHttpServer edgeServer;
    private HttpClient httpClient;

    @BeforeAll
    void setUp()
            throws Exception
    {
        streamRelease = new CountDownLatch(1);
        cancelStarted = new CountDownLatch(1);
        cancelObserved = new CountDownLatch(1);
        completedCancelFlag = new AtomicBoolean();
        EdgeCaseResource resource = new EdgeCaseResource(streamRelease, cancelStarted, cancelObserved, completedCancelFlag);

        edgeServer = createJaxrsServer(
                new HttpServerConfig()
                        .setHttpEnabled(true)
                        .setHttpsEnabled(false)
                        .setMinThreads(2)
                        .setMaxThreads(8)
                        .setMaxRequestBodySize(DataSize.ofBytes(64))
                        .setProcessForwarded(ProcessForwardedMode.REJECT),
                resource);
        edgeServer.start();
        httpClient = HttpClient.newHttpClient();
    }

    @AfterAll
    void tearDown()
    {
        streamRelease.countDown();
        if (edgeServer != null) {
            edgeServer.stop();
        }
    }

    private static NettyHttpServer createJaxrsServer(HttpServerConfig config, Object... resources)
    {
        JaxrsRouter router = JaxrsRouter.fromComponents(JsonMapper.builder().build(), List.of(resources));
        return new NettyHttpServer(
                config,
                Optional.of(new HttpConfig().setHttpPort(0)),
                Optional.empty(),
                HttpServer.ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "test",
                Optional.of(cfg -> new NettyJaxrsHandler(router, cfg)),
                Optional.empty(),
                List.of(),
                Optional.empty());
    }

    @Test
    void testMalformedContentTypeReturns400WithDateHeader()
            throws Exception
    {
        HttpResponse<String> badCt = httpClient.send(
                HttpRequest.newBuilder(edgeServer.getHttpUri().resolve("/v1/upload"))
                        .header("Content-Type", "not-a-valid-media-type")
                        .POST(HttpRequest.BodyPublishers.ofString("hi"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(badCt.statusCode()).isEqualTo(400);
        assertThat(badCt.headers().firstValue("date")).isPresent();
    }

    @Test
    void testStandardErrorStatusCodes()
            throws Exception
    {
        HttpResponse<String> notFound = httpClient.send(
                HttpRequest.newBuilder(edgeServer.getHttpUri().resolve("/v1/missing")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(notFound.statusCode()).isEqualTo(404);

        HttpResponse<String> notAllowed = httpClient.send(
                HttpRequest.newBuilder(edgeServer.getHttpUri().resolve("/v1/no-produces")).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(notAllowed.statusCode()).isEqualTo(405);
        assertThat(notAllowed.headers().firstValue("allow")).isPresent();

        HttpResponse<String> notAcceptable = httpClient.send(
                HttpRequest.newBuilder(edgeServer.getHttpUri().resolve("/v1/files/a.txt"))
                        .header("Accept", "application/xml")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(notAcceptable.statusCode()).isEqualTo(406);

        HttpResponse<String> unsupportedMedia = httpClient.send(
                HttpRequest.newBuilder(edgeServer.getHttpUri().resolve("/v1/upload"))
                        .header("Content-Type", "application/xml")
                        .POST(HttpRequest.BodyPublishers.ofString("<x/>"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unsupportedMedia.statusCode()).isEqualTo(415);
    }

    @Test
    void testContentLengthLimit()
            throws Exception
    {
        HttpResponse<String> underLimit = httpClient.send(
                HttpRequest.newBuilder(edgeServer.getHttpUri().resolve("/v1/upload"))
                        .header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString("x".repeat(60)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(underLimit.statusCode()).isEqualTo(200);
        assertThat(underLimit.body()).isEqualTo("len:60");

        HttpResponse<String> overLimit = httpClient.send(
                HttpRequest.newBuilder(edgeServer.getHttpUri().resolve("/v1/upload"))
                        .header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString("x".repeat(128)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(overLimit.statusCode()).isEqualTo(413);
    }

    @Test
    void testDefaultProducesCatchAllAndForwardedRejection()
            throws Exception
    {
        // No @Produces defaults to application/json even with Accept: text/html
        HttpResponse<String> noProduces = httpClient.send(
                HttpRequest.newBuilder(edgeServer.getHttpUri().resolve("/v1/no-produces"))
                        .header("Accept", "text/html")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(noProduces.statusCode()).isEqualTo(200);
        assertThat(noProduces.headers().firstValue("content-type")).contains("application/json");
        assertThat(noProduces.headers().firstValue("date")).isPresent();

        // Catch-all {path: .*} matches empty remainder
        HttpResponse<String> emptyCatchAll = httpClient.send(
                HttpRequest.newBuilder(edgeServer.getHttpUri().resolve("/v1/files")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(emptyCatchAll.statusCode()).isEqualTo(200);
        assertThat(emptyCatchAll.body()).isEqualTo("file:");

        // REJECT mode rejects arbitrary X-Forwarded-* headers
        HttpResponse<String> fwdPrefix = httpClient.send(
                HttpRequest.newBuilder(edgeServer.getHttpUri().resolve("/v1/no-produces"))
                        .header("X-Forwarded-Prefix", "/api")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(fwdPrefix.statusCode()).isEqualTo(406);
    }

    @Test
    void testLiveStreamingOutputFlushesBeforeRelease()
            throws Exception
    {
        ExecutorService streamReaderExec = Executors.newSingleThreadExecutor();
        try {
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            HttpResponse<InputStream> streamResponse = httpClient.sendAsync(
                            HttpRequest.newBuilder(edgeServer.getHttpUri().resolve("/v1/stream")).GET().build(),
                            HttpResponse.BodyHandlers.ofInputStream())
                    .get(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS);
            assertThat(streamResponse.statusCode()).isEqualTo(200);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(streamResponse.body(), StandardCharsets.UTF_8))) {
                assertThat(readLineBounded(streamReaderExec, reader, deadlineNanos)).isEqualTo("data: first");
                assertThat(readLineBounded(streamReaderExec, reader, deadlineNanos)).isEmpty();
                streamRelease.countDown();
                assertThat(readLineBounded(streamReaderExec, reader, deadlineNanos)).isEqualTo("data: second");
            }
        }
        finally {
            streamRelease.countDown();
            streamReaderExec.shutdownNow();
        }
    }

    @Test
    void testRequestCancellationBehavior()
            throws Exception
    {
        // Close after normal completion must NOT cancel
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), edgeServer.getHttpUri().getPort())) {
            OutputStream out = socket.getOutputStream();
            out.write("GET /v1/cancel-normal HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String resp = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(resp).contains("200 OK").contains("ok");
        }
        assertThat(completedCancelFlag.get()).isFalse();

        // Client disconnect mid-request MUST cancel
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), edgeServer.getHttpUri().getPort())) {
            OutputStream out = socket.getOutputStream();
            out.write("GET /v1/cancel-wait HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertThat(cancelStarted.await(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(cancelObserved.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void testWorkerPoolScalesPastMinThreadsDuringConcurrentSseStreams()
            throws Exception
    {
        CountDownLatch releaseSse = new CountDownLatch(1);
        HttpHandler sseHandler = (req, resp) -> {
            if ("/sse".equals(req.getRequestUri())) {
                resp.setContentType("text/event-stream");
                PrintWriter writer = resp.getWriter();
                writer.write("data: connected\n\n");
                writer.flush();
                try {
                    releaseSse.await(15, TimeUnit.SECONDS);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                writer.write("data: bye\n\n");
                writer.flush();
                return;
            }
            resp.setContentType("text/plain");
            resp.getWriter().write("pong");
        };

        // minThreads=2, maxThreads=8: 3 simultaneous SSE streams + 1 normal request must NOT deadlock!
        NettyHttpServer server = new NettyHttpServer(
                new HttpServerConfig()
                        .setHttpEnabled(true)
                        .setHttpsEnabled(false)
                        .setMinThreads(2)
                        .setMaxThreads(8),
                Optional.of(new HttpConfig().setHttpPort(0)),
                Optional.empty(),
                HttpServer.ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "test",
                Optional.empty(),
                Optional.empty(),
                List.of(),
                Optional.of(sseHandler));
        server.start();
        ExecutorService clients = Executors.newFixedThreadPool(4);
        ExecutorService readerPool = Executors.newCachedThreadPool();
        try {
            HttpClient client = HttpClient.newHttpClient();
            List<Future<BufferedReader>> sseStreams = List.of(
                    clients.submit(() -> openSse(client, server)),
                    clients.submit(() -> openSse(client, server)),
                    clients.submit(() -> openSse(client, server)));

            // All 3 SSE streams receive their first flushed event + 4th request completes under one shared 5s deadline
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (Future<BufferedReader> future : sseStreams) {
                BufferedReader reader = future.get(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS);
                assertThat(readLineBounded(readerPool, reader, deadlineNanos)).isEqualTo("data: connected");
            }

            // 4th concurrent request still completes promptly (proves pool scaled past minThreads=2)
            HttpResponse<String> ping = client.sendAsync(
                            HttpRequest.newBuilder(server.getHttpUri().resolve("/ping")).GET().build(),
                            HttpResponse.BodyHandlers.ofString())
                    .get(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS);
            assertThat(ping.statusCode()).isEqualTo(200);
            assertThat(ping.body()).isEqualTo("pong");

            releaseSse.countDown();
            for (Future<BufferedReader> future : sseStreams) {
                future.get().close();
            }
        }
        finally {
            releaseSse.countDown();
            readerPool.shutdownNow();
            clients.shutdownNow();
            server.stop();
        }
    }

    private static String readLineBounded(ExecutorService executor, BufferedReader reader, long deadlineNanos)
            throws Exception
    {
        return executor.submit(reader::readLine).get(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS);
    }

    private static long remainingNanos(long deadlineNanos)
    {
        long remaining = deadlineNanos - System.nanoTime();
        assertThat(remaining).as("deadline expired").isPositive();
        return remaining;
    }

    @Test
    void testReloadableSslContextHotReloadAndCorruptFallback(@TempDir java.nio.file.Path tempDir)
            throws Exception
    {
        java.nio.file.Path pemFile = tempDir.resolve("server.pem");
        writeSelfSignedPem(pemFile, "CN=cert-v1");

        HttpsConfig httpsConfig = new HttpsConfig()
                .setHttpsPort(0)
                .setKeystorePath(pemFile.toString())
                .setSslContextRefreshTime(new Duration(100, TimeUnit.MILLISECONDS));

        NettyHttpServer server = new NettyHttpServer(
                new HttpServerConfig()
                        .setHttpEnabled(false)
                        .setHttpsEnabled(true),
                Optional.empty(),
                Optional.of(httpsConfig),
                HttpServer.ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "test",
                Optional.empty(),
                Optional.empty(),
                List.of(),
                Optional.empty());
        server.start();
        try {
            assertThat(fetchServerCertSubject(server.getHttpsUri().getPort())).contains("CN=cert-v1");

            // Replace PEM with cert-v2 and wait for refresh
            writeSelfSignedPem(pemFile, "CN=cert-v2");
            CompletableFuture<String> reloaded = CompletableFuture.supplyAsync(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline) {
                    try {
                        String subject = fetchServerCertSubject(server.getHttpsUri().getPort());
                        if (subject.contains("CN=cert-v2")) {
                            return subject;
                        }
                        Thread.sleep(50);
                    }
                    catch (Exception ignored) {
                        // retry until refreshed certificate is served
                    }
                }
                return "";
            });
            assertThat(reloaded.get(6, TimeUnit.SECONDS)).contains("CN=cert-v2");

            // Corrupt PEM file -> wait until reload attempt counter advances, then verify server still serves cert-v2
            long attemptsBeforeCorrupt = server.getSslReloadAttemptCount();
            Files.writeString(pemFile, "not a valid pem file", StandardCharsets.UTF_8);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (server.getSslReloadAttemptCount() <= attemptsBeforeCorrupt && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            assertThat(server.getSslReloadAttemptCount()).isGreaterThan(attemptsBeforeCorrupt);
            assertThat(fetchServerCertSubject(server.getHttpsUri().getPort())).contains("CN=cert-v2");
        }
        finally {
            server.stop();
        }
    }

    private static BufferedReader openSse(HttpClient client, NettyHttpServer server)
            throws Exception
    {
        HttpResponse<InputStream> response = client.send(
                HttpRequest.newBuilder(server.getHttpUri().resolve("/sse")).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
    }

    private static String fetchServerCertSubject(int port)
            throws Exception
    {
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, new TrustManager[] {trustAll()}, new SecureRandom());
        try (SSLSocket socket = (SSLSocket) sslContext.getSocketFactory().createSocket("127.0.0.1", port)) {
            socket.startHandshake();
            SSLSession session = socket.getSession();
            X509Certificate cert = (X509Certificate) session.getPeerCertificates()[0];
            return cert.getSubjectX500Principal().getName();
        }
    }

    private static void writeSelfSignedPem(java.nio.file.Path pemFile, String subjectDn)
            throws Exception
    {
        KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        KeyPair keyPair = keyGen.generateKeyPair();
        Instant now = Instant.now();
        X500Name subject = new X500Name(subjectDn);
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                subject,
                BigInteger.valueOf(now.toEpochMilli()),
                Date.from(now.minus(1, ChronoUnit.HOURS)),
                Date.from(now.plus(1, ChronoUnit.DAYS)),
                subject,
                keyPair.getPublic());
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(keyPair.getPrivate());
        X509CertificateHolder holder = builder.build(signer);
        X509Certificate cert = new JcaX509CertificateConverter().getCertificate(holder);

        String pem = toPem("PRIVATE KEY", keyPair.getPrivate()) + toPem("CERTIFICATE", cert.getEncoded());
        Files.writeString(pemFile, pem, StandardCharsets.US_ASCII);
    }

    private static String toPem(String type, PrivateKey key)
    {
        return toPem(type, key.getEncoded());
    }

    private static String toPem(String type, byte[] der)
    {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    @Path("/v1/proxy-and-head")
    public static class ProxyAndHeadResource
    {
        @HEAD
        @Path("/status")
        @Produces(MediaType.APPLICATION_JSON)
        @NonBlocking
        public Response statusPingFast()
        {
            return Response.ok().build();
        }

        @HEAD
        @Path("/status-standard")
        @Produces(MediaType.APPLICATION_JSON)
        public Response statusPingStandard(@Context UriInfo uriInfo)
        {
            return Response.ok().header("X-Base-Uri", uriInfo.getBaseUri().toString()).build();
        }

        @GET
        @Path("/redirect")
        public Response redirect(@Context UriInfo uriInfo)
        {
            return Response.seeOther(uriInfo.getBaseUriBuilder().path("/ui/").build()).build();
        }
    }

    @Test
    void testForwardedPortOverrideAndDefaultPortStripping()
            throws Exception
    {
        // Unit checks on ForwardedHeaders
        HttpHeaders portOnly = new DefaultHttpHeaders()
                .add("Host", "127.0.0.1:41985")
                .add("X-Forwarded-Proto", "test")
                .add("X-Forwarded-Port", "123");
        ForwardedHeaders resolvedPortOnly = ForwardedHeaders.resolve(portOnly, false, ProcessForwardedMode.ACCEPT);
        assertThat(resolvedPortOnly.scheme()).isEqualTo("test");
        assertThat(resolvedPortOnly.host()).isEqualTo("127.0.0.1:123");

        HttpHeaders httpsDefaultPort = new DefaultHttpHeaders()
                .add("Host", "127.0.0.1:41985")
                .add("X-Forwarded-Proto", "https")
                .add("X-Forwarded-Host", "my-load-balancer.local")
                .add("X-Forwarded-Port", "443");
        ForwardedHeaders resolvedHttpsDefault = ForwardedHeaders.resolve(httpsDefaultPort, false, ProcessForwardedMode.ACCEPT);
        assertThat(resolvedHttpsDefault.scheme()).isEqualTo("https");
        assertThat(resolvedHttpsDefault.host()).isEqualTo("my-load-balancer.local");

        HttpHeaders httpDefaultPort = new DefaultHttpHeaders()
                .add("Host", "127.0.0.1:41985")
                .add("X-Forwarded-Proto", "http")
                .add("X-Forwarded-Host", "my-load-balancer.local")
                .add("X-Forwarded-Port", "80");
        assertThat(ForwardedHeaders.resolve(httpDefaultPort, false, ProcessForwardedMode.ACCEPT).host())
                .isEqualTo("my-load-balancer.local");

        HttpHeaders ipv6PortOverride = new DefaultHttpHeaders()
                .add("Host", "[::1]:41985")
                .add("X-Forwarded-Proto", "https")
                .add("X-Forwarded-Port", "443");
        assertThat(ForwardedHeaders.resolve(ipv6PortOverride, false, ProcessForwardedMode.ACCEPT).host())
                .isEqualTo("[::1]");

        // End-to-end redirect test
        NettyHttpServer server = createJaxrsServer(
                new HttpServerConfig()
                        .setHttpEnabled(true)
                        .setProcessForwarded(ProcessForwardedMode.ACCEPT),
                new ProxyAndHeadResource());
        server.start();
        try {
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();

            HttpResponse<String> portOverrideResp = client.send(
                    HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/proxy-and-head/redirect"))
                            .header("X-Forwarded-Proto", "test")
                            .header("X-Forwarded-Port", "123")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(portOverrideResp.statusCode()).isEqualTo(303);
            assertThat(portOverrideResp.headers().firstValue("location"))
                    .contains("test://127.0.0.1:123/ui/");

            HttpResponse<String> httpsDefaultResp = client.send(
                    HttpRequest.newBuilder(server.getHttpUri().resolve("/v1/proxy-and-head/redirect"))
                            .header("X-Forwarded-Proto", "https")
                            .header("X-Forwarded-Host", "my-load-balancer.local")
                            .header("X-Forwarded-Port", "443")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(httpsDefaultResp.statusCode()).isEqualTo(303);
            assertThat(httpsDefaultResp.headers().firstValue("location"))
                    .contains("https://my-load-balancer.local/ui/");
        }
        finally {
            server.stop();
        }
    }

    @Test
    void testHeadProducesContentTypeWithEmptyEntity()
            throws Exception
    {
        NettyHttpServer server = createJaxrsServer(
                new HttpServerConfig().setHttpEnabled(true),
                new ProxyAndHeadResource());
        server.start();
        try {
            for (String path : List.of("/v1/proxy-and-head/status", "/v1/proxy-and-head/status-standard")) {
                HttpResponse<String> response = httpClient.send(
                        HttpRequest.newBuilder(server.getHttpUri().resolve(path))
                                .HEAD()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.headers().firstValue("content-type")).contains(MediaType.APPLICATION_JSON);
                assertThat(response.body()).isEmpty();
            }
        }
        finally {
            server.stop();
        }
    }

    @Test
    void testForwardProxyAbsoluteFormRequestUri()
            throws Exception
    {
        HttpHandler proxyHandler = (req, resp) -> {
            resp.setContentType("text/plain");
            resp.getWriter().write(req.getRequestUri() + "|" + req.getQueryString());
        };
        NettyHttpServer server = new NettyHttpServer(
                new HttpServerConfig().setHttpEnabled(true),
                Optional.of(new HttpConfig().setHttpPort(0)),
                Optional.empty(),
                HttpServer.ClientCertificate.NONE,
                InetAddress.getLoopbackAddress(),
                "test",
                Optional.empty(),
                Optional.empty(),
                List.of(),
                Optional.of(proxyHandler));
        server.start();
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getHttpUri().getPort())) {
            OutputStream out = socket.getOutputStream();
            out.write(("GET http://rest-catalog.invalid:8181/v1/config?warehouse=test HTTP/1.1\r\n"
                    + "Host: rest-catalog.invalid:8181\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String resp = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(resp).contains("200 OK").contains("/v1/config|warehouse=test");
        }
        finally {
            server.stop();
        }
    }

    private static X509TrustManager trustAll()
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
